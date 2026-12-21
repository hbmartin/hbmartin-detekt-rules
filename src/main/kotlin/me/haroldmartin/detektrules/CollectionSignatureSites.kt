@file:OptIn(KaExperimentalApi::class)
@file:Suppress("TooManyFunctions")

package me.haroldmartin.detektrules

import org.jetbrains.kotlin.analysis.api.KaExperimentalApi
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.resolution.KaCallableReferenceCall
import org.jetbrains.kotlin.analysis.api.resolution.KaFunctionCall
import org.jetbrains.kotlin.analysis.api.resolution.successfulFunctionCallOrNull
import org.jetbrains.kotlin.analysis.api.resolution.successfulVariableAccessCall
import org.jetbrains.kotlin.analysis.api.resolution.symbol
import org.jetbrains.kotlin.analysis.api.signatures.KaFunctionSignature
import org.jetbrains.kotlin.analysis.api.symbols.KaClassSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaConstructorSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaFunctionSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaNamedFunctionSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaSymbolModality
import org.jetbrains.kotlin.analysis.api.symbols.KaValueParameterSymbol
import org.jetbrains.kotlin.analysis.api.types.KaClassType
import org.jetbrains.kotlin.analysis.api.types.KaDefinitelyNotNullType
import org.jetbrains.kotlin.analysis.api.types.KaFlexibleType
import org.jetbrains.kotlin.analysis.api.types.KaFunctionType
import org.jetbrains.kotlin.analysis.api.types.KaType
import org.jetbrains.kotlin.analysis.api.types.KaTypeParameterType
import org.jetbrains.kotlin.psi.KtAnnotatedExpression
import org.jetbrains.kotlin.psi.KtArrayAccessExpression
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtBinaryExpressionWithTypeRHS
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtCallableReferenceExpression
import org.jetbrains.kotlin.psi.KtDestructuringDeclaration
import org.jetbrains.kotlin.psi.KtDestructuringDeclarationEntry
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtLabeledExpression
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtParenthesizedExpression
import org.jetbrains.kotlin.psi.KtPostfixExpression
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPropertyDelegate
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtTypeReference
import org.jetbrains.kotlin.psi.KtValueArgument
import org.jetbrains.kotlin.psi.psiUtil.getQualifiedExpressionForSelector
import java.util.IdentityHashMap
import java.util.TreeSet

private typealias Position = List<Int>

// Evidence belongs to this file visit. An empty path denotes the value itself.
// Only selected sites and accepted written bindings can displace a name finding.
@Suppress("AvoidMutableCollections")
internal class CollectionSignatureSites(
    private val flow: CollectionValueFlow,
    private val types: CollectionTypes,
    private val writtenType: (KtTypeReference) -> KaType?,
    private val exposedType: (KtExpression) -> KaFunctionType?,
) {
    private val sites = mutableSetOf<KtElement>()
    private val offsets = TreeSet<Int>()
    private val paths = IdentityHashMap<KtExpression, CoveredPositions>()

    fun record(element: KtElement) {
        sites.add(element)
        offsets.add(element.textRange.startOffset)
        paths.clear()
    }

    fun remaining(value: KtExpression?, result: KaType): List<CollectionTypes.TypePosition> {
        val positions = types.mutableArguments(result)
        if (positions.isEmpty() || value == null) return positions
        val raw = coveredPaths(value)
        val covered = if (value.isStandardLazyDelegate()) {
            raw
        } else {
            types.alignCovered(source = effectiveType(value), target = result, covered = raw)
        }
        return uncovered(result, positions, covered)
    }

    fun remainingForEntry(entry: KtDestructuringDeclarationEntry, result: KaType): List<CollectionTypes.TypePosition> {
        val positions = types.mutableArguments(result)
        val destructuring = entry.parent as? KtDestructuringDeclaration
        val initializer = destructuring?.initializer
        val index = destructuring?.run { entries.indexOf(entry) } ?: -1
        val initType = initializer?.let(::expressionClassType)
        val isTuple = initType?.run { classId.asSingleFqName().asString() } in TUPLE_FQ_NAMES
        if (positions.isEmpty() || initializer == null || !isTuple) return positions
        val raw = coveredPaths(initializer).forChild(index)
        val covered = types.alignCovered(source = initType?.argumentType(index), target = result, covered = raw)
        return uncovered(result, positions, covered)
    }

    // The first collection stops at the cap. When it reaches the cap and covered excludes at least one of those
    // positions, collect again with the covered positions left out of the cap.
    private fun uncovered(
        result: KaType,
        positions: List<CollectionTypes.TypePosition>,
        covered: CoveredPositions,
    ): List<CollectionTypes.TypePosition> {
        val remaining = positions.filterNot { covered.contains(it.indices) }
        return if (positions.size < MAX_MUTABLE_POSITIONS || remaining.size == positions.size) {
            remaining
        } else {
            types.mutableArguments(result, covered = covered)
        }
    }

    private fun expressionClassType(expression: KtExpression): KaClassType? =
        with(flow.session) { expression.expressionType?.unwrap() as? KaClassType }

    fun hasReturnSite(function: KtFunction): Boolean =
        flow.resultExpressions(function).any { coveredPaths(it).contains(emptyList()) }

    // A standard `by lazy` delegate expression, even when parenthesized or package-qualified. Its paths stay in the
    // coordinates of the delegated value `T` rather than of `Lazy<T>`.
    private fun KtExpression.isStandardLazyDelegate(): Boolean {
        val delegate = generateSequence(this) { it.outerValueWrapper() }.lastOrNull()
        val property = (delegate?.parent as? KtPropertyDelegate)?.parent as? KtProperty
        return property != null && flow.standardLazyDelegate(property) == delegate
    }

    // A large local body may have no findings at all. Avoid resolving its calls again.
    private fun containsSite(element: KtElement): Boolean {
        val range = element.textRange
        val first = offsets.ceiling(range.startOffset)
        return first != null && first < range.endOffset
    }

    private fun coveredPaths(value: KtExpression): CoveredPositions {
        warmLinearChain(value)
        return computeCoveredPaths(value)
    }

    // Pre-populate deep single-child wrapper/qualified chains bottom-up so coveredPaths stays stack-safe.
    private fun warmLinearChain(root: KtExpression) {
        if (paths.containsKey(root)) return
        val chain = generateSequence(root) { current ->
            linearChild(current)?.takeUnless(paths::containsKey)
        }.toList()
        chain.asReversed().forEach(::computeCoveredPaths)
    }

    private fun linearChild(expression: KtExpression): KtExpression? = when (expression) {
        is KtParenthesizedExpression, is KtAnnotatedExpression, is KtLabeledExpression -> {
            KtPsiUtil.deparenthesizeOnce(expression)?.takeUnless { it == expression }
        }

        is KtPostfixExpression -> {
            expression.baseExpression
        }

        is KtBinaryExpressionWithTypeRHS -> {
            expression.left
        }

        is KtBlockExpression -> {
            expression.statements.lastOrNull()
        }

        is KtQualifiedExpression -> {
            expression.receiverExpression
        }

        else -> {
            null
        }
    }

    private fun computeCoveredPaths(value: KtExpression): CoveredPositions = paths.getOrPut(value) {
        // The receiver of an extension call sits outside the selector's text range.
        val outer = (value as? KtCallExpression)?.getQualifiedExpressionForSelector() ?: value
        if (containsSite(outer)) collectPaths(value) else CoveredPositions.EMPTY
    }

    private fun collectPaths(value: KtExpression): CoveredPositions = when {
        value is KtLambdaExpression -> callbackPaths(value.functionLiteral)
        value is KtNamedFunction && value.isFunctionValue -> callbackPaths(value)
        else -> collectExpressionPaths(value)
    }

    private fun collectExpressionPaths(value: KtExpression): CoveredPositions {
        val result = flow.result(value)
        val valueType = effectiveType(value)
        val isLazyDelegate = value.isStandardLazyDelegate()
        val target = if (isLazyDelegate) (valueType?.unwrap() as? KaClassType)?.argumentType(0) else valueType
        val isAligning = result.kind in ALIGNING_RESULT_KINDS
        val parts = buildList {
            if (value in sites) add(CoveredPositions(exact = setOf(emptyList())))
            result.signatureSources().forEach { source ->
                add(alignedSourcePaths(source = source, target = target, isAligning = isAligning))
            }
            val extra = extraPaths(value, valueType)
            add(if (isLazyDelegate && value is KtCallExpression) extra.forChild(0) else extra)
        }
        return CoveredPositions.merge(parts)
    }

    private fun alignedSourcePaths(source: KtExpression, target: KaType?, isAligning: Boolean): CoveredPositions {
        val raw = coveredPaths(source)
        return if (isAligning) {
            types.alignCovered(source = effectiveType(source), target = target, covered = raw)
        } else {
            raw
        }
    }

    // Coordinate space for an expression's coveredPaths: directly returned callbacks already align
    // to exposedType, and wrapper/block expressions share their inner expression's coordinate space.
    private fun effectiveType(expression: KtExpression): KaType? = when (expression) {
        is KtParenthesizedExpression, is KtAnnotatedExpression, is KtLabeledExpression -> {
            KtPsiUtil.deparenthesizeOnce(expression)?.takeUnless { it == expression }?.let(::effectiveType)
        }

        is KtLambdaExpression -> {
            exposedType(expression) ?: with(flow.session) { expression.expressionType }
        }

        is KtNamedFunction -> {
            val exposed = if (expression.isFunctionValue) exposedType(expression) else null
            exposed ?: with(flow.session) { expression.expressionType }
        }

        is KtBlockExpression -> {
            expression.statements.lastOrNull()?.let(::effectiveType)
        }

        else -> {
            with(flow.session) { expression.expressionType }
        }
    }

    private fun extraPaths(value: KtExpression, valueType: KaType?): CoveredPositions = when (value) {
        is KtCallExpression -> {
            callPaths(value)
        }

        is KtBinaryExpression -> {
            binaryPaths(value)
        }

        is KtBinaryExpressionWithTypeRHS -> {
            val castPaths = writtenPaths(value.right)
            val castType = value.right?.let(writtenType)
            types.alignCovered(source = castType, target = valueType, covered = castPaths)
        }

        is KtArrayAccessExpression -> {
            arrayAccessPaths(value)
        }

        is KtQualifiedExpression -> {
            propertyAccessPaths(value)
        }

        is KtCallableReferenceExpression -> {
            callableReferencePaths(value)
        }

        else -> {
            CoveredPositions.EMPTY
        }
    }

    private fun writtenPaths(reference: KtTypeReference?): CoveredPositions {
        if (reference == null || !containsSite(reference)) return CoveredPositions.EMPTY
        val type = writtenType(reference)
        val classifier = type as? KaClassType
        val parts = buildList {
            if (reference in sites) {
                if (type != null && types.isMutableCollection(type)) add(CoveredPositions(exact = setOf(emptyList())))
                if (classifier != null) add(implicitCovered(reference, classifier))
            }
            val written = classifier?.abbreviation ?: classifier
            if (written != null) add(nestedWrittenPaths(reference, written, classifier))
        }
        return CoveredPositions.merge(parts)
    }

    // When a reported implicit type hits the cap, represent its covered subtree by prefix rather than enumerating
    // leaves so uncovered positions past 64 are neither missed nor falsely reported on the enclosing declaration.
    private fun implicitCovered(reference: KtTypeReference, classifier: KaClassType): CoveredPositions {
        val argCount = reference.writtenUserArgCount()
        val implicit = types.implicitMutablePaths(classifier, argCount)
        return if (implicit.size < MAX_MUTABLE_POSITIONS) {
            CoveredPositions(exact = implicit.toSet())
        } else {
            val explicit = types.explicitWrittenPrefixes(classifier, argCount)
            val stars = types.siblingStarCoverage(classifier, explicit.mapNotNull { it.singleOrNull() }.toSet())
            val excluded = (explicit + stars.excluded).distinct()
            val prefix = CoveredPositions(prefixes = listOf(CoveredPositions.Prefix(emptyList(), excluded)))
            CoveredPositions.merge(listOf(prefix, stars.recovered))
        }
    }

    private fun nestedWrittenPaths(
        reference: KtTypeReference,
        written: KaClassType,
        classifier: KaClassType?,
    ): CoveredPositions {
        val parts = buildList {
            reference.argumentTypeReferences().forEachIndexed { index, argument ->
                val nested = writtenPaths(argument)
                if (!nested.isEmpty) {
                    types.argumentPrefixes(written, index).forEach { prefix ->
                        add(nested.prepend(prefix))
                        val rootArg = prefix.singleOrNull()
                        val starPrefixes = if (rootArg != null && classifier != null) {
                            types.siblingStarPrefixes(classifier, rootArg)
                        } else {
                            emptyList()
                        }
                        starPrefixes.forEach { starPrefix -> add(nested.prepend(starPrefix)) }
                    }
                }
            }
        }
        return CoveredPositions.merge(parts)
    }

    private fun callbackPaths(function: KtFunction): CoveredPositions {
        val symbol = with(flow.session) { function.symbol } as? KaFunctionSymbol ?: return CoveredPositions.EMPTY
        val contexts = symbol.contextParameters.size
        val offset = contexts + if (symbol.receiverParameter == null) 0 else 1
        val exposed = exposedType(function.valueExpression)
        val output = exposed?.run { typeArguments.lastIndex } ?: offset + symbol.valueParameters.size
        val parts = buildList {
            fun slot(index: Int, reference: KtTypeReference?) {
                val written = writtenPaths(reference)
                if (!written.isEmpty) {
                    val target = exposed?.argumentType(index)
                    val source = reference?.let(writtenType)
                    add(types.alignCovered(source = source, target = target, covered = written).prepend(listOf(index)))
                }
            }

            function.contextParameters.forEachIndexed { index, parameter -> slot(index, parameter.typeReference) }
            slot(contexts, function.receiverTypeReference)
            function.valueParameters.forEachIndexed { index, parameter ->
                slot(offset + index, parameter.typeReference)
            }
            slot(output, function.typeReference)
            if (function.valueExpression in sites) add(CoveredPositions(exact = setOf(listOf(output))))
            val returnTarget = exposed?.argumentType(output) ?: symbol.returnType
            flow.resultExpressions(function).forEach { expression ->
                val aligned = types.alignCovered(
                    source = effectiveType(expression),
                    target = returnTarget,
                    covered = coveredPaths(expression),
                )
                add(aligned.prepend(listOf(output)))
            }
        }
        return CoveredPositions.merge(parts)
    }

    private fun callPaths(call: KtCallExpression): CoveredPositions = with(flow.session) {
        val resolved = call.resolveToCall()?.successfulFunctionCallOrNull() ?: return CoveredPositions.EMPTY
        val template = resolved.symbol.returnType
        val parts = buildList {
            call.typeArguments.forEachIndexed { index, projection ->
                val variable = resolved.symbol.typeParameters.getOrNull(index)
                if (variable != null) {
                    val written = writtenPaths(projection.typeReference)
                    if (!written.isEmpty) {
                        template.pathsTo(variable).forEach { prefix -> add(written.prepend(prefix)) }
                    }
                }
            }
            resolved.valueArgumentMapping.forEach { (argument, parameter) ->
                val isSpread = (argument.parent as? KtValueArgument)?.getSpreadElement() != null
                add(
                    projectedArgumentPaths(
                        argument = argument,
                        input = parameter.symbol.returnType,
                        expectedInput = parameter.returnType,
                        template = template,
                        isSpread = isSpread,
                    ),
                )
            }
            val receiver = call.getQualifiedExpressionForSelector()?.receiverExpression
            val receiverInput = receiverTemplateType(resolved)
            val expectedReceiver = (resolved.extensionReceiver ?: resolved.dispatchReceiver)?.type
            if (receiver != null && receiverInput != null) {
                add(
                    projectedArgumentPaths(
                        argument = receiver,
                        input = receiverInput,
                        expectedInput = expectedReceiver,
                        template = template,
                    ),
                )
            }
        }
        CoveredPositions.merge(parts)
    }

    private fun KaSession.receiverTemplateType(resolved: KaFunctionCall<*>): KaType? {
        val symbol = resolved.symbol
        return if (symbol is KaConstructorSymbol && resolved.dispatchReceiver != null) {
            ((symbol.containingDeclaration as? KaClassSymbol)?.containingDeclaration as? KaClassSymbol)?.defaultType
        } else {
            declaredReceiverType(symbol)
        }
    }

    // Align the argument's coordinate space to the parameter's expected type (including SAM conversions
    // and subtype widening), then project through the first type parameter into the call's return template.
    @Suppress("LongParameterList")
    private fun KaSession.projectedArgumentPaths(
        argument: KtExpression,
        input: KaType,
        expectedInput: KaType?,
        template: KaType,
        isSpread: Boolean = false,
    ): CoveredPositions {
        val raw = coveredPaths(argument)
        if (raw.isEmpty) return CoveredPositions.EMPTY
        val samExpected = (expectedInput?.unwrap() as? KaClassType)?.takeIf { it !is KaFunctionType }
        val isSam = !isSpread && samExpected != null && isSamConverted(argument, expectedInput)
        val aligned = if (isSam) {
            samLambdaPaths(samExpected, raw)
        } else {
            val paths = if (isSpread) raw.forChild(0) else raw
            val argType = if (isSpread) {
                (argument.expressionType?.unwrap() as? KaClassType)?.argumentType(0)
            } else {
                argument.expressionType
            }
            // A receiver value can be a subtype of the declared receiver. View it as the declared classifier, as
            // a substituted parameter type already is, so its paths reach the coordinates `input` projects from.
            val expected = (input.unwrap() as? KaClassType)?.let { types.supertypeView(expectedInput, it.classId) }
            types.alignCovered(source = argType, target = expected ?: expectedInput, covered = paths)
        }
        return projectCovered(input, aligned, template)
    }

    private fun KaSession.isSamConverted(argument: KtExpression, expectedInput: KaType): Boolean {
        val isSamRef = argument.isCallableReferenceExpression &&
            argument.expressionType?.isSubtypeOf(expectedInput) != true
        return argument.isFunctionValueExpression || isSamRef
    }

    private fun KaSession.samLambdaPaths(samType: KaClassType, raw: CoveredPositions): CoveredPositions {
        val samClass = samType.symbol as? KaClassSymbol
        val samMethod = samClass?.run {
            memberScope.callables
                .filterIsInstance<KaNamedFunctionSymbol>()
                .singleOrNull { it.modality == KaSymbolModality.ABSTRACT }
        }
        if (samClass == null || samMethod == null) return CoveredPositions.EMPTY
        val samSlots = samMethod.contextParameters.map { it.returnType } +
            listOfNotNull(samMethod.receiverParameter?.returnType) +
            samMethod.valueParameters.map { it.returnType } +
            samMethod.returnType
        val samTemplate = samClass.defaultType
        val exact = buildSet {
            raw.exact.forEach { path ->
                val slotTemplate = path.firstOrNull()?.let(samSlots::getOrNull)
                if (slotTemplate != null) addAll(project(slotTemplate, path.drop(1), samTemplate))
            }
        }
        val prefixes = buildList {
            raw.prefixes.forEach { prefix ->
                val slotTemplate = prefix.path.firstOrNull()?.let(samSlots::getOrNull)
                if (slotTemplate != null) {
                    val dropped = CoveredPositions.Prefix(prefix.path.drop(1), prefix.excluded)
                    addAll(projectPrefix(slotTemplate, dropped, samTemplate))
                }
            }
        }
        return CoveredPositions(exact = exact, prefixes = prefixes.distinct())
    }

    private fun binaryPaths(binary: KtBinaryExpression): CoveredPositions = with(flow.session) {
        val resolved = binary.resolveToCall()?.successfulFunctionCallOrNull() ?: return CoveredPositions.EMPTY
        val template = resolved.symbol.returnType
        val parts = buildList {
            val left = binary.left
            val leftInput = declaredReceiverType(resolved.symbol)
            val expectedLeft = (resolved.extensionReceiver ?: resolved.dispatchReceiver)?.type
            if (left != null && leftInput != null) {
                add(
                    projectedArgumentPaths(
                        argument = left,
                        input = leftInput,
                        expectedInput = expectedLeft,
                        template = template,
                    ),
                )
            }
            resolved.valueArgumentMapping.forEach { (argument, parameter) ->
                add(
                    projectedArgumentPaths(
                        argument = argument,
                        input = parameter.symbol.returnType,
                        expectedInput = parameter.returnType,
                        template = template,
                    ),
                )
            }
        }
        CoveredPositions.merge(parts)
    }

    private fun arrayAccessPaths(access: KtArrayAccessExpression): CoveredPositions =
        with(flow.session) { resolveArrayAccessPaths(access) }

    private fun KaSession.resolveArrayAccessPaths(access: KtArrayAccessExpression): CoveredPositions {
        val array = access.arrayExpression
        val resolved = access.resolveToCall()?.successfulFunctionCallOrNull()
        val input = resolved?.run { declaredReceiverType(symbol) }
        val expected = (resolved?.extensionReceiver ?: resolved?.dispatchReceiver)?.type
        return if (array == null || resolved == null || input == null) {
            CoveredPositions.EMPTY
        } else {
            projectedArgumentPaths(
                argument = array,
                input = input,
                expectedInput = expected,
                template = resolved.symbol.returnType,
            )
        }
    }

    private fun propertyAccessPaths(qualified: KtQualifiedExpression): CoveredPositions =
        with(flow.session) { resolvePropertyAccessPaths(qualified) }

    private fun KaSession.resolvePropertyAccessPaths(qualified: KtQualifiedExpression): CoveredPositions {
        val selector = qualified.selectorExpression as? KtNameReferenceExpression
        val call = selector?.resolveToCall()?.successfulVariableAccessCall()
        val input = call?.run { declaredReceiverType(symbol) }
        val expected = (call?.extensionReceiver ?: call?.dispatchReceiver)?.type
        return if (call == null || input == null) {
            CoveredPositions.EMPTY
        } else {
            projectedArgumentPaths(
                argument = qualified.receiverExpression,
                input = input,
                expectedInput = expected,
                template = call.symbol.returnType,
            )
        }
    }

    private fun callableReferencePaths(reference: KtCallableReferenceExpression): CoveredPositions =
        with(flow.session) { resolveCallableReferencePaths(reference) }

    // Resolve bound vs unbound directly via KaCallableReferenceCall rather than guessing by arity, align the receiver
    // to the callable's declared receiver classifier, and project into context, parameter, and return slots.
    private fun KaSession.resolveCallableReferencePaths(reference: KtCallableReferenceExpression): CoveredPositions {
        val receiver = reference.receiverExpression ?: return CoveredPositions.EMPTY
        val call = reference.resolveCall()
        val input = call?.let { callableReceiverTemplate(it.symbol) }
        val refType = reference.expressionType?.unwrap() as? KaClassType
        return if (call == null || input == null || refType == null) {
            CoveredPositions.EMPTY
        } else {
            projectCallableReference(
                reference = reference,
                receiver = receiver,
                call = call,
                input = input,
                refType = refType,
            )
        }
    }

    @Suppress("LongParameterList")
    private fun KaSession.projectCallableReference(
        reference: KtCallableReferenceExpression,
        receiver: KtExpression,
        call: KaCallableReferenceCall<*, *>,
        input: KaType,
        refType: KaClassType,
    ): CoveredPositions {
        val isUnbound = call.extensionReceiver == null && call.dispatchReceiver == null
        val contextCount = (refType as? KaFunctionType)?.run { contextParameterTypes.size } ?: 0
        val paramStart = contextCount + if (isUnbound) 1 else 0
        val returnSlot = refType.typeArguments.lastIndex
        if (returnSlot < paramStart) return CoveredPositions.EMPTY
        val receiverSlotType = if (isUnbound) refType.argumentType(contextCount) else null
        val receiverCovered = if (isUnbound) {
            writtenReceiverPaths(reference, receiver, receiverSlotType?.unwrap() as? KaClassType)
        } else {
            coveredPaths(receiver)
        }
        val actualReceiverType = receiverSlotType
            ?: (call.extensionReceiver ?: call.dispatchReceiver)?.type
            ?: effectiveType(receiver)
        val inputClass = input.unwrap() as? KaClassType
        val aligned = if (inputClass != null) {
            types.alignToClassifier(source = actualReceiverType, target = inputClass.classId, covered = receiverCovered)
        } else {
            receiverCovered
        }
        val parts = buildList {
            if (isUnbound) add(receiverCovered.prepend(listOf(contextCount)))
            val contexts = (call.symbol as? KaFunctionSymbol)?.contextParameters.orEmpty()
            if (contexts.size == contextCount) {
                contexts.forEachIndexed { index, param ->
                    add(projectCovered(input, aligned, param.returnType).prepend(listOf(index)))
                }
            }
            val paramTemplates = callableParamTemplates(
                call = call,
                refType = refType,
                paramStart = paramStart,
                returnSlot = returnSlot,
            )
            paramTemplates.forEachIndexed { index, template ->
                add(projectCovered(input, aligned, template).prepend(listOf(paramStart + index)))
            }
            add(projectCovered(input, aligned, call.symbol.returnType).prepend(listOf(returnSlot)))
        }
        return CoveredPositions.merge(parts)
    }

    // The written arguments of the type on the left of an unbound reference, walking inner-to-outer qualifiers and
    // expanding typealias parameters and sibling star bounds into the expanded type's coordinates.
    private fun KaSession.writtenReceiverPaths(
        reference: KtCallableReferenceExpression,
        receiver: KtExpression,
        expanded: KaClassType?,
    ): CoveredPositions {
        val receiverType = reference.receiverType?.unwrap() as? KaClassType
        val written = receiverType?.abbreviation ?: receiverType
        val typeArgs = generateSequence(receiver) { (it as? KtQualifiedExpression)?.receiverExpression }
            .map { (it as? KtQualifiedExpression)?.selectorExpression ?: it }
            .flatMap { (it as? KtCallExpression)?.typeArguments.orEmpty() }
            .toList()
        val parts = buildList {
            typeArgs.forEachIndexed { index, projection ->
                val nested = writtenPaths(projection.typeReference)
                if (!nested.isEmpty) {
                    val prefixes = written?.let { types.argumentPrefixes(it, index) } ?: listOf(listOf(index))
                    prefixes.forEach { prefix ->
                        add(nested.prepend(prefix))
                        val rootArg = prefix.singleOrNull()
                        val starPrefixes = if (rootArg != null && expanded != null) {
                            types.siblingStarPrefixes(expanded, rootArg)
                        } else {
                            emptyList()
                        }
                        starPrefixes.forEach { starPrefix -> add(nested.prepend(starPrefix)) }
                    }
                }
            }
        }
        return CoveredPositions.merge(parts)
    }
}

private val ALIGNING_RESULT_KINDS = setOf(
    CollectionValueFlow.Kind.CAST,
    CollectionValueFlow.Kind.BRANCHES,
    CollectionValueFlow.Kind.CALLBACK,
)

private val TUPLE_FQ_NAMES = setOf("kotlin.Pair", "kotlin.Triple")

private val KtExpression.isFunctionValueExpression: Boolean
    get() = when (val expression = KtPsiUtil.deparenthesize(this)) {
        is KtLambdaExpression -> true
        is KtNamedFunction -> expression.name == null
        else -> false
    }

private val KtExpression.isCallableReferenceExpression: Boolean
    get() = KtPsiUtil.deparenthesize(this) is KtCallableReferenceExpression

private fun KaSession.callableParamTemplates(
    call: KaCallableReferenceCall<*, *>,
    refType: KaClassType,
    paramStart: Int,
    returnSlot: Int,
): List<KaType> {
    val valueParams = (call.symbol as? KaFunctionSymbol)?.valueParameters.orEmpty()
    val slotCount = returnSlot - paramStart
    val varargCount = valueParams.count { it.isVararg }
    return when {
        varargCount == 0 && valueParams.size == slotCount -> {
            valueParams.map { it.returnType }
        }

        varargCount == 0 && valueParams.count { !it.hasDefaultValue } == slotCount -> {
            valueParams.filterNot { it.hasDefaultValue }.map { it.returnType }
        }

        varargCount == 1 && valueParams.none { it.hasDefaultValue } -> {
            varargParamTemplates(
                call = call,
                valueParams = valueParams,
                refType = refType,
                paramStart = paramStart,
                slotCount = slotCount,
            )
        }

        else -> {
            emptyList()
        }
    }
}

@Suppress("LongParameterList")
private fun KaSession.varargParamTemplates(
    call: KaCallableReferenceCall<*, *>,
    valueParams: List<KaValueParameterSymbol>,
    refType: KaClassType,
    paramStart: Int,
    slotCount: Int,
): List<KaType> {
    val fixedCount = valueParams.size - 1
    val varargIndex = valueParams.indexOfFirst { it.isVararg }
    val varargParam = if (slotCount < fixedCount) null else valueParams.getOrNull(varargIndex)
    if (varargParam == null) return emptyList()
    val isArraySlot = slotCount == valueParams.size && isUnadaptedVararg(
        call = call,
        refType = refType,
        slotIndex = paramStart + varargIndex,
        varargIndex = varargIndex,
    )
    return if (isArraySlot) {
        val arrayTemplate = varargParam.varargArrayType ?: varargParam.returnType
        valueParams.mapIndexed { index, param -> if (index == varargIndex) arrayTemplate else param.returnType }
    } else {
        val expandedCount = slotCount - fixedCount
        buildList {
            valueParams.forEachIndexed { index, param ->
                if (index == varargIndex) {
                    repeat(expandedCount) { add(param.returnType) }
                } else {
                    add(param.returnType)
                }
            }
        }
    }
}

private fun KaSession.isUnadaptedVararg(
    call: KaCallableReferenceCall<*, *>,
    refType: KaClassType,
    slotIndex: Int,
    varargIndex: Int,
): Boolean {
    if ((refType as? KaFunctionType)?.isReflectType == true) return true
    val slotType = refType.argumentType(slotIndex)
    val elemType = (call.signature as? KaFunctionSignature<*>)?.valueParameters?.getOrNull(varargIndex)?.returnType
    return slotType != null && elemType != null && !slotType.isSubtypeOf(elemType)
}

private fun projectCovered(input: KaType, covered: CoveredPositions, template: KaType): CoveredPositions {
    if (covered.isEmpty) return CoveredPositions.EMPTY
    val exact = buildSet { covered.exact.forEach { addAll(project(input, it, template)) } }
    val prefixes = buildList {
        covered.prefixes.forEach { addAll(projectPrefix(input, it, template)) }
    }
    return CoveredPositions(exact = exact, prefixes = prefixes.distinct())
}

private tailrec fun project(input: KaType, path: Position, template: KaType): List<Position> = when (input) {
    is KaFlexibleType -> {
        project(input.lowerBound, path, template)
    }

    is KaDefinitelyNotNullType -> {
        project(input.original, path, template)
    }

    is KaTypeParameterType -> {
        template.pathsTo(input.symbol).map { it + path }
    }

    else -> {
        val next = path.firstOrNull()?.let { (input as? KaClassType)?.argumentType(it) }
        if (next == null) emptyList() else project(next, path.drop(1), template)
    }
}

private fun projectPrefix(
    input: KaType,
    prefix: CoveredPositions.Prefix,
    template: KaType,
): List<CoveredPositions.Prefix> = when (val unwrapped = input.unwrap()) {
    is KaTypeParameterType -> {
        template.pathsTo(unwrapped.symbol).map { base -> CoveredPositions.Prefix(base + prefix.path, prefix.excluded) }
    }

    is KaClassType -> {
        val nextIndex = prefix.path.firstOrNull()
        if (nextIndex != null) {
            val next = unwrapped.argumentType(nextIndex)
            val rest = CoveredPositions.Prefix(prefix.path.drop(1), prefix.excluded)
            if (next == null) emptyList() else projectPrefix(next, rest, template)
        } else {
            projectClassPrefix(unwrapped, prefix.excluded, template)
        }
    }

    else -> {
        emptyList()
    }
}

private fun projectClassPrefix(
    type: KaClassType,
    excluded: List<Position>,
    template: KaType,
): List<CoveredPositions.Prefix> = type.allTypeArguments.flatMapIndexed { index, argument ->
    val argType = argument.type
    val isExcluded = excluded.any { it.isEmpty() || it == listOf(index) }
    if (argType == null || isExcluded) {
        emptyList()
    } else {
        val childExcluded = excluded.mapNotNull { it.takeIf { e -> e.firstOrNull() == index }?.drop(1) }
        projectPrefix(argType, CoveredPositions.Prefix(emptyList(), childExcluded), template)
    }
}
