@file:OptIn(KaExperimentalApi::class)
@file:Suppress("TooManyFunctions")

package me.haroldmartin.detektrules

import org.jetbrains.kotlin.analysis.api.KaExperimentalApi
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.resolution.KaFunctionCall
import org.jetbrains.kotlin.analysis.api.resolution.successfulFunctionCallOrNull
import org.jetbrains.kotlin.analysis.api.resolution.successfulVariableAccessCall
import org.jetbrains.kotlin.analysis.api.resolution.symbol
import org.jetbrains.kotlin.analysis.api.symbols.KaClassSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaConstructorSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaFunctionSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaNamedFunctionSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaSymbolModality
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
    private val paths = IdentityHashMap<KtExpression, Set<Position>>()

    fun record(element: KtElement) {
        sites.add(element)
        offsets.add(element.textRange.startOffset)
        paths.clear()
    }

    fun remaining(value: KtExpression?, result: KaType): List<CollectionTypes.TypePosition> {
        val positions = types.mutableArguments(result)
        if (positions.isEmpty() || value == null) return positions
        val raw = coveredPaths(value).toList()
        val covered = if (value.isDelegateValue) {
            raw.toSet()
        } else {
            types.alignPositions(source = effectiveType(value), target = result, paths = raw).toSet()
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
        val raw = coveredPaths(initializer).mapNotNull { path ->
            path.takeIf { it.firstOrNull() == index }?.drop(1)
        }
        val covered = types.alignPositions(source = initType?.argumentType(index), target = result, paths = raw).toSet()
        return uncovered(result, positions, covered)
    }

    // The first collection stops at the cap. When it reaches the cap, a later position can still be uncovered, so
    // collect again with the covered positions left out of the cap.
    private fun uncovered(
        result: KaType,
        positions: List<CollectionTypes.TypePosition>,
        covered: Set<Position>,
    ): List<CollectionTypes.TypePosition> = if (positions.size < MAX_MUTABLE_POSITIONS) {
        positions.filterNot { it.indices in covered }
    } else {
        types.mutableArguments(result, covered = covered)
    }

    private fun expressionClassType(expression: KtExpression): KaClassType? =
        with(flow.session) { expression.expressionType?.unwrap() as? KaClassType }

    fun hasReturnSite(function: KtFunction): Boolean =
        flow.resultExpressions(function).any { emptyList<Int>() in coveredPaths(it) }

    // A large local body may have no findings at all. Avoid resolving its calls again.
    private fun containsSite(element: KtElement): Boolean {
        val range = element.textRange
        val first = offsets.ceiling(range.startOffset)
        return first != null && first < range.endOffset
    }

    private fun coveredPaths(value: KtExpression): Set<Position> {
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

    private fun computeCoveredPaths(value: KtExpression): Set<Position> = paths.getOrPut(value) {
        // The receiver of an extension call sits outside the selector's text range.
        val outer = (value as? KtCallExpression)?.getQualifiedExpressionForSelector() ?: value
        if (containsSite(outer)) collectPaths(value) else emptySet()
    }

    private fun collectPaths(value: KtExpression): Set<Position> = when {
        value is KtLambdaExpression -> callbackPaths(value.functionLiteral)

        value is KtNamedFunction && value.isFunctionValue -> callbackPaths(value)

        else -> buildSet {
            if (value in sites) add(emptyList())
            val result = flow.result(value)
            val valueType = effectiveType(value)
            val isAligning = !value.isDelegateValue && result.kind in ALIGNING_RESULT_KINDS
            result.signatureSources().forEach { source ->
                val raw = coveredPaths(source).toList()
                val aligned = if (isAligning) {
                    types.alignPositions(source = effectiveType(source), target = valueType, paths = raw)
                } else {
                    raw
                }
                addAll(aligned)
            }
            addAll(extraPaths(value, valueType))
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

    private fun extraPaths(value: KtExpression, valueType: KaType?): List<Position> = when (value) {
        is KtCallExpression -> {
            callPaths(value)
        }

        is KtBinaryExpression -> {
            binaryPaths(value)
        }

        is KtBinaryExpressionWithTypeRHS -> {
            val castPaths = writtenPaths(value.right)
            val castType = value.right?.let(writtenType)
            types.alignPositions(source = castType, target = valueType, paths = castPaths)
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
            emptyList()
        }
    }

    private fun writtenPaths(reference: KtTypeReference?): List<Position> {
        if (reference == null || !containsSite(reference)) return emptyList()
        val type = writtenType(reference)
        val classifier = type as? KaClassType
        return buildList {
            if (reference in sites) {
                if (type != null && types.isMutableCollection(type)) add(emptyList())
                if (classifier != null) addAll(types.implicitMutablePaths(classifier, reference.writtenUserArgCount()))
            }
            val written = classifier?.abbreviation ?: classifier
            if (written != null) addAll(nestedWrittenPaths(reference, written, classifier))
        }
    }

    private fun nestedWrittenPaths(
        reference: KtTypeReference,
        written: KaClassType,
        classifier: KaClassType?,
    ): List<Position> = buildList {
        reference.argumentTypeReferences().forEachIndexed { index, argument ->
            val nested = writtenPaths(argument)
            types.argumentPrefixes(written, index).forEach { prefix ->
                nested.mapTo(this) { prefix + it }
                val rootArg = prefix.singleOrNull()
                val starPrefixes = if (rootArg != null && classifier != null) {
                    types.siblingStarPrefixes(classifier, rootArg)
                } else {
                    emptyList()
                }
                starPrefixes.forEach { starPrefix -> nested.mapTo(this) { starPrefix + it } }
            }
        }
    }

    private fun callbackPaths(function: KtFunction): Set<Position> {
        val symbol = with(flow.session) { function.symbol } as? KaFunctionSymbol ?: return emptySet()
        val contexts = symbol.contextParameters.size
        val offset = contexts + if (symbol.receiverParameter == null) 0 else 1
        val exposed = exposedType(function.valueExpression)
        val output = exposed?.run { typeArguments.lastIndex } ?: offset + symbol.valueParameters.size
        return buildSet {
            fun slot(index: Int, reference: KtTypeReference?) {
                val written = writtenPaths(reference)
                val target = exposed?.argumentType(index)
                val source = reference?.let(writtenType)
                val positions = types.alignPositions(source, target, written)
                positions.mapTo(this) { listOf(index) + it }
            }

            function.contextParameters.forEachIndexed { index, parameter -> slot(index, parameter.typeReference) }
            slot(contexts, function.receiverTypeReference)
            function.valueParameters.forEachIndexed { index, parameter ->
                slot(offset + index, parameter.typeReference)
            }
            slot(output, function.typeReference)
            if (function.valueExpression in sites) add(listOf(output))
            val returnTarget = exposed?.argumentType(output)
            flow.resultExpressions(function).forEach { expression ->
                val aligned = types.alignPositions(
                    source = effectiveType(expression),
                    target = returnTarget,
                    paths = coveredPaths(expression).toList(),
                )
                aligned.mapTo(this) { listOf(output) + it }
            }
        }
    }

    private fun callPaths(call: KtCallExpression): List<Position> = with(flow.session) {
        val resolved = call.resolveToCall()?.successfulFunctionCallOrNull() ?: return emptyList()
        val template = resolved.symbol.returnType
        buildList {
            call.typeArguments.forEachIndexed { index, projection ->
                val variable = resolved.symbol.typeParameters.getOrNull(index)
                if (variable != null) {
                    val written = writtenPaths(projection.typeReference)
                    template.pathsTo(variable).forEach { prefix -> written.mapTo(this) { prefix + it } }
                }
            }
            resolved.valueArgumentMapping.forEach { (argument, parameter) ->
                val isSpread = (argument.parent as? KtValueArgument)?.getSpreadElement() != null
                addAll(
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
                addAll(
                    projectedArgumentPaths(
                        argument = receiver,
                        input = receiverInput,
                        expectedInput = expectedReceiver,
                        template = template,
                    ),
                )
            }
        }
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
    ): List<Position> {
        val rawPaths = coveredPaths(argument).toList()
        if (rawPaths.isEmpty()) return emptyList()
        val samExpected = (expectedInput?.unwrap() as? KaClassType)?.takeIf { it !is KaFunctionType }
        val aligned = if (!isSpread && argument.isFunctionValueExpression && samExpected != null) {
            samLambdaPaths(samExpected, rawPaths)
        } else {
            val paths = if (isSpread) {
                rawPaths.mapNotNull { path -> path.takeIf { it.firstOrNull() == 0 }?.drop(1) }
            } else {
                rawPaths
            }
            val argType = if (isSpread) {
                (argument.expressionType?.unwrap() as? KaClassType)?.argumentType(0)
            } else {
                argument.expressionType
            }
            types.alignPositions(source = argType, target = expectedInput, paths = paths)
        }
        return aligned.flatMap { path -> project(input, path, template) }
    }

    private fun KaSession.samLambdaPaths(samType: KaClassType, rawPaths: List<Position>): List<Position> {
        val samClass = samType.symbol as? KaClassSymbol
        val samMethod = samClass?.run {
            memberScope.callables
                .filterIsInstance<KaNamedFunctionSymbol>()
                .singleOrNull { it.modality == KaSymbolModality.ABSTRACT }
        }
        if (samClass == null || samMethod == null) return emptyList()
        val samSlots = samMethod.contextParameters.map { it.returnType } +
            listOfNotNull(samMethod.receiverParameter?.returnType) +
            samMethod.valueParameters.map { it.returnType } +
            samMethod.returnType
        val samTemplate = samClass.defaultType
        return rawPaths.flatMap { path ->
            val slot = path.firstOrNull()
            val slotTemplate = slot?.let(samSlots::getOrNull)
            if (slotTemplate == null) emptyList() else project(slotTemplate, path.drop(1), samTemplate)
        }
    }

    private fun binaryPaths(binary: KtBinaryExpression): List<Position> = with(flow.session) {
        val resolved = binary.resolveToCall()?.successfulFunctionCallOrNull() ?: return emptyList()
        val template = resolved.symbol.returnType
        buildList {
            val left = binary.left
            val leftInput = declaredReceiverType(resolved.symbol)
            val expectedLeft = (resolved.extensionReceiver ?: resolved.dispatchReceiver)?.type
            if (left != null && leftInput != null) {
                addAll(
                    projectedArgumentPaths(
                        argument = left,
                        input = leftInput,
                        expectedInput = expectedLeft,
                        template = template,
                    ),
                )
            }
            resolved.valueArgumentMapping.forEach { (argument, parameter) ->
                addAll(
                    projectedArgumentPaths(
                        argument = argument,
                        input = parameter.symbol.returnType,
                        expectedInput = parameter.returnType,
                        template = template,
                    ),
                )
            }
        }
    }

    private fun arrayAccessPaths(access: KtArrayAccessExpression): List<Position> =
        with(flow.session) { resolveArrayAccessPaths(access) }

    private fun KaSession.resolveArrayAccessPaths(access: KtArrayAccessExpression): List<Position> {
        val array = access.arrayExpression
        val resolved = access.resolveToCall()?.successfulFunctionCallOrNull()
        val input = resolved?.run { declaredReceiverType(symbol) }
        val expected = (resolved?.extensionReceiver ?: resolved?.dispatchReceiver)?.type
        return if (array == null || resolved == null || input == null) {
            emptyList()
        } else {
            projectedArgumentPaths(
                argument = array,
                input = input,
                expectedInput = expected,
                template = resolved.symbol.returnType,
            )
        }
    }

    private fun propertyAccessPaths(qualified: KtQualifiedExpression): List<Position> =
        with(flow.session) { resolvePropertyAccessPaths(qualified) }

    private fun KaSession.resolvePropertyAccessPaths(qualified: KtQualifiedExpression): List<Position> {
        val selector = qualified.selectorExpression as? KtNameReferenceExpression
        val call = selector?.resolveToCall()?.successfulVariableAccessCall()
        val input = call?.run { declaredReceiverType(symbol) }
        val expected = (call?.extensionReceiver ?: call?.dispatchReceiver)?.type
        return if (call == null || input == null) {
            emptyList()
        } else {
            projectedArgumentPaths(
                argument = qualified.receiverExpression,
                input = input,
                expectedInput = expected,
                template = call.symbol.returnType,
            )
        }
    }

    private fun callableReferencePaths(reference: KtCallableReferenceExpression): List<Position> =
        with(flow.session) { resolveCallableReferencePaths(reference) }

    // A reference's type lists its receiver (only when unbound), value parameters, and result. The arity tells the
    // two apart. Receiver positions reach the other slots through the declared receiver, as for `receiver.member`.
    private fun KaSession.resolveCallableReferencePaths(reference: KtCallableReferenceExpression): List<Position> {
        val receiver = reference.receiverExpression
        val symbol = resolvedCallable(reference)
        val input = symbol?.let { declaredReceiverType(it) }
        val outputs = symbol?.let { callable ->
            (callable as? KaFunctionSymbol)?.valueParameters.orEmpty().map { it.returnType } + callable.returnType
        }.orEmpty()
        val refType = reference.expressionType?.unwrap() as? KaClassType
        val offset = refType?.run { (typeArguments.size - outputs.size).takeIf { it in 0..1 } }
        return if (receiver == null || input == null || offset == null) {
            emptyList()
        } else {
            val isUnbound = offset == 1
            val receiverPaths = if (isUnbound) writtenReceiverPaths(receiver) else coveredPaths(receiver).toList()
            buildList {
                if (isUnbound) receiverPaths.mapTo(this) { listOf(0) + it }
                outputs.forEachIndexed { index, template ->
                    val slot = offset + index
                    receiverPaths.flatMap { project(input, it, template) }.mapTo(this) { listOf(slot) + it }
                }
            }
        }
    }

    // The written arguments of the type on the left of an unbound reference, in that type's coordinates.
    private fun writtenReceiverPaths(receiver: KtExpression): List<Position> {
        val typeCall = (receiver as? KtQualifiedExpression)?.selectorExpression as? KtCallExpression
            ?: receiver as? KtCallExpression
        return typeCall?.typeArguments.orEmpty().flatMapIndexed { index, projection ->
            writtenPaths(projection.typeReference).map { listOf(index) + it }
        }
    }
}

private val ALIGNING_RESULT_KINDS = setOf(
    CollectionValueFlow.Kind.CAST,
    CollectionValueFlow.Kind.BRANCHES,
    CollectionValueFlow.Kind.CALLBACK,
)

private val TUPLE_FQ_NAMES = setOf("kotlin.Pair", "kotlin.Triple")

// A delegate's value, even when the `lazy` call is parenthesized or package-qualified. Its paths stay in the
// coordinates of the delegated value rather than of `Lazy<T>`.
private val KtExpression.isDelegateValue: Boolean
    get() = generateSequence(this) { it.outerValueWrapper() }.lastOrNull()?.parent is KtPropertyDelegate

private val KtExpression.isFunctionValueExpression: Boolean
    get() = when (val expression = KtPsiUtil.deparenthesize(this)) {
        is KtLambdaExpression -> true
        is KtNamedFunction -> expression.name == null
        else -> false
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
