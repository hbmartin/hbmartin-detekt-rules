@file:OptIn(KaExperimentalApi::class)
@file:Suppress("TooManyFunctions")

package me.haroldmartin.detektrules

import org.jetbrains.kotlin.analysis.api.KaExperimentalApi
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.resolution.KaCallableReferenceCall
import org.jetbrains.kotlin.analysis.api.resolution.KaFunctionCall
import org.jetbrains.kotlin.analysis.api.resolution.KaImplicitInvokeCall
import org.jetbrains.kotlin.analysis.api.resolution.KaSimpleCall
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
import org.jetbrains.kotlin.analysis.api.types.KaFlexibleType
import org.jetbrains.kotlin.analysis.api.types.KaFunctionType
import org.jetbrains.kotlin.analysis.api.types.KaSubstitutor
import org.jetbrains.kotlin.analysis.api.types.KaType
import org.jetbrains.kotlin.analysis.api.types.KaTypeParameterType
import org.jetbrains.kotlin.analysis.api.types.buildSubstitutor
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
import org.jetbrains.kotlin.types.Variance
import java.util.IdentityHashMap
import java.util.TreeSet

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

    // Coverage an expression adds to what flows into it. `branchParts` splits a callback result without going
    // through `paths`, so without this each link of a callback chain would compute the links below it again.
    private val extras = IdentityHashMap<KtExpression, CoveredPositions>()
    private val splitExtras = IdentityHashMap<KtExpression, CoveredPositions>()
    private val branches = IdentityHashMap<KtExpression, List<CollectionTypeAlignment.Part>>()

    private val effectiveTypes = IdentityHashMap<KtExpression, KaType?>()

    fun record(element: KtElement) {
        sites.add(element)
        offsets.add(element.textRange.startOffset)
        paths.clear()
        extras.clear()
        splitExtras.clear()
        branches.clear()
    }

    fun remaining(value: KtExpression?, result: KaType): List<CollectionTypes.TypePosition> {
        val listed = types.mutableArgumentsChecked(result, isStoppingOnExhaustion = false)
        if (listed.positions.isEmpty() || value == null) return listed.positions
        val covered = if (value.isStandardLazyDelegate()) {
            coveredPaths(value)
        } else {
            types.alignParts(parts = branchParts(value), target = result, keepsTargetLower = false)
        }
        return uncovered(result, listed, covered)
    }

    fun remainingForEntry(entry: KtDestructuringDeclarationEntry, result: KaType): List<CollectionTypes.TypePosition> {
        val listed = types.mutableArgumentsChecked(result, isStoppingOnExhaustion = false)
        val destructuring = entry.parent as? KtDestructuringDeclaration
        val initializer = destructuring?.initializer
        val index = destructuring?.run { entries.indexOf(entry) } ?: -1
        val initType = initializer?.let(::expressionClassType)
        val isTuple = initType?.run { classId.asSingleFqName().asString() } in TUPLE_FQ_NAMES
        if (listed.positions.isEmpty() || initializer == null || !isTuple) return listed.positions
        val raw = coveredPaths(initializer).forChild(index)
        val covered = types.alignCovered(
            source = initType?.argumentType(index),
            target = result,
            covered = raw,
            keepsTargetLower = false,
        )
        return uncovered(result, listed, covered)
    }

    // The first collection stops at the cap, or lists only some positions when its budget runs out. If covered excludes
    // at least one of them then, collect again with the covered positions left out of the cap. When that runs out too
    // without finding anything, an uncovered position could still be missing, so report the covered ones again.
    private fun uncovered(
        result: KaType,
        listed: CollectionTypes.CollectedPositions,
        covered: CoveredPositions,
    ): List<CollectionTypes.TypePosition> {
        val positions = listed.positions
        val remaining = positions.filterNot { it.isCoveredBy(covered) }
        val isComplete = positions.size < MAX_MUTABLE_POSITIONS && !listed.isBudgetExhausted
        return if (isComplete || remaining.size == positions.size) {
            remaining
        } else {
            val again = types.mutableArgumentsChecked(result, covered = covered, isStoppingOnExhaustion = false)
            val found = (again.positions + remaining).distinctBy { it.indices to it.type }.take(MAX_MUTABLE_POSITIONS)
            if (found.isEmpty() && again.isBudgetExhausted) positions else found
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
            val receiver = (value as? KtQualifiedExpression)?.receiverExpression
            val (aligned, raw) = result.signatureSources().partition { isAligning || it == receiver }
            // `target` is the value's own type, and a top-level captured `in X` is read through its upper bound.
            add(types.alignParts(aligned.flatMap(::branchParts), target, keepsTargetLower = false))
            addAll(raw.map(::coveredPaths))
            val extra = extraPaths(value)
            add(if (isLazyDelegate && value is KtCallExpression) extra.forChild(0) else extra)
        }
        return CoveredPositions.merge(parts)
    }

    private fun branchParts(value: KtExpression): List<CollectionTypeAlignment.Part> =
        branches.getOrPut(value) { computeBranchParts(value) }

    // The coverage of a value, split into its branches and identity wrappers when their common type has several
    // conjuncts or is a top-level captured `in X`. Conjuncts share coordinates and a top-level capture splits upper vs.
    // lower coordinates by consumer, so aligning each branch straight to where the value goes preserves precision.
    // Links of a callback chain often repeat the same part, and aligning it once is enough.
    @Suppress("AvoidMutableCollections")
    private fun computeBranchParts(value: KtExpression): List<CollectionTypeAlignment.Part> = buildList {
        val pending = ArrayDeque(listOf(value))
        val seen = IdentityHashMap<KtExpression, Boolean>()
        while (pending.isNotEmpty()) {
            val current = pending.removeFirst()
            if (seen.put(current, true) != null) continue
            val cached = branches[current]
            if (cached != null) {
                addAll(cached)
            } else {
                expandBranchNode(current = current, pending = pending, parts = this)
            }
        }
    }.distinct()

    private fun expandBranchNode(
        current: KtExpression,
        pending: ArrayDeque<KtExpression>,
        parts: MutableList<CollectionTypeAlignment.Part>,
    ) {
        val type = effectiveType(current)
        // The receiver of an extension call sits outside the selector's text range.
        val outer = (current as? KtCallExpression)?.getQualifiedExpressionForSelector() ?: current
        if (type != null && containsSite(outer) && shouldSplitBranchType(type)) {
            splitBranchPart(current = current, type = type, pending = pending, parts = parts)
        } else {
            parts.add(CollectionTypeAlignment.Part(type, coveredPaths(current)))
        }
    }

    private fun shouldSplitBranchType(type: KaType): Boolean =
        types.hasConjuncts(type) || type.isCapturedContravariant()

    private fun splitBranchPart(
        current: KtExpression,
        type: KaType,
        pending: ArrayDeque<KtExpression>,
        parts: MutableList<CollectionTypeAlignment.Part>,
    ) {
        val result = flow.result(current)
        when {
            result.kind in SPLIT_RESULT_KINDS -> {
                if (current in sites) parts.add(CollectionTypeAlignment.Part(type, CoveredPositions.ROOT))
                pending.addAll(result.children)
            }

            result.kind == CollectionValueFlow.Kind.CALLBACK && !current.isStandardLazyDelegate() -> {
                if (current in sites) parts.add(CollectionTypeAlignment.Part(type, CoveredPositions.ROOT))
                val sources = result.signatureSources()
                val extra = splitExtraPaths(current, sources)
                if (!extra.isEmpty) parts.add(CollectionTypeAlignment.Part(type, extra))
                pending.addAll(sources)
            }

            current is KtQualifiedExpression -> {
                splitQualifiedPart(current = current, type = type, pending = pending, parts = parts)
            }

            else -> {
                parts.add(CollectionTypeAlignment.Part(type, coveredPaths(current)))
            }
        }
    }

    private fun splitQualifiedPart(
        current: KtQualifiedExpression,
        type: KaType,
        pending: ArrayDeque<KtExpression>,
        parts: MutableList<CollectionTypeAlignment.Part>,
    ) {
        val selector = current.selectorExpression
        val isIdentity = selector != null && flow.isIdentityReceiverSelector(selector)
        val isCallback = selector != null && flow.result(selector).kind == CollectionValueFlow.Kind.CALLBACK
        if (selector != null && (isIdentity || isCallback)) {
            if (current in sites) parts.add(CollectionTypeAlignment.Part(type, CoveredPositions.ROOT))
            if (isIdentity) pending.add(current.receiverExpression)
            if (isCallback) {
                pending.add(selector)
            } else {
                addIdentitySelectorPart(
                    selector = selector,
                    receiver = current.receiverExpression,
                    type = type,
                    parts = parts,
                )
            }
        } else {
            parts.add(CollectionTypeAlignment.Part(type, coveredPaths(current)))
        }
    }

    private fun addIdentitySelectorPart(
        selector: KtExpression,
        receiver: KtExpression,
        type: KaType,
        parts: MutableList<CollectionTypeAlignment.Part>,
    ) {
        if (selector is KtCallExpression) {
            if (selector in sites) parts.add(CollectionTypeAlignment.Part(type, CoveredPositions.ROOT))
            val extra = splitExtraPaths(selector, listOf(receiver))
            if (!extra.isEmpty) parts.add(CollectionTypeAlignment.Part(type, extra))
        } else {
            parts.add(CollectionTypeAlignment.Part(type, coveredPaths(selector)))
        }
    }

    // Coordinate space for an expression's coveredPaths: directly returned callbacks already align
    // to exposedType, and wrapper/block expressions share their inner expression's coordinate space.
    private fun effectiveType(expression: KtExpression): KaType? {
        if (effectiveTypes.containsKey(expression)) return effectiveTypes[expression]
        val chain = generateSequence(expression) { current ->
            if (effectiveTypes.containsKey(current)) null else effectiveTypeInner(current)
        }.toList()
        val last = chain.lastOrNull()
        val resolved = when {
            last == null -> null
            effectiveTypes.containsKey(last) -> effectiveTypes[last]
            else -> leafEffectiveType(last)
        }
        chain.forEach { effectiveTypes[it] = resolved }
        return resolved
    }

    private fun leafEffectiveType(expression: KtExpression): KaType? = when (expression) {
        is KtLambdaExpression -> {
            exposedType(expression) ?: with(flow.session) { expression.expressionType }
        }

        is KtNamedFunction -> {
            val exposed = if (expression.isFunctionValue) exposedType(expression) else null
            exposed ?: with(flow.session) { expression.expressionType }
        }

        else -> {
            with(flow.session) { expression.expressionType }
        }
    }

    private fun extraPaths(value: KtExpression): CoveredPositions = extras.getOrPut(value) { computeExtraPaths(value) }

    // For a call already being split into `splitSources`, skip identity-projected arguments that `branchParts`
    // enqueues directly so chains such as `also` and `fold` do not re-align every earlier link per step.
    private fun splitExtraPaths(value: KtExpression, splitSources: List<KtExpression>): CoveredPositions =
        if (value is KtCallExpression && splitSources.isNotEmpty()) {
            splitExtras.getOrPut(value) { callPaths(value, skipIdentityArgs = splitSources.toSet()) }
        } else {
            extraPaths(value)
        }

    private fun computeExtraPaths(value: KtExpression): CoveredPositions = when (value) {
        is KtCallExpression -> {
            callPaths(value)
        }

        is KtBinaryExpression -> {
            binaryPaths(value)
        }

        is KtBinaryExpressionWithTypeRHS -> {
            val castPaths = writtenPaths(value.right)
            val castType = value.right?.let(writtenType)
            types.alignCovered(
                source = castType,
                target = effectiveType(value),
                covered = castPaths,
                keepsTargetLower = false,
            )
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
            val coverage = types.cappedImplicitCoverage(classifier, argCount)
            if (coverage.isOverflow) {
                val longer = types.implicitMutablePaths(classifier, argCount, limit = MAX_COVERAGE_PATHS)
                CoveredPositions(exact = longer.toSet())
            } else {
                val prefix = CoveredPositions.Prefix(
                    path = emptyList(),
                    excluded = coverage.excluded,
                    holes = setOf(emptyList()),
                )
                CoveredPositions.merge(listOf(CoveredPositions(prefixes = listOf(prefix)), coverage.recovered))
            }
        }
    }

    private fun nestedWrittenPaths(
        reference: KtTypeReference,
        written: KaClassType,
        classifier: KaClassType?,
    ): CoveredPositions {
        val nested = reference.argumentTypeReferences().map(::writtenPaths)
        return withSiblingStars(classifier, types.argumentsCovered(written = written, covered = nested))
    }

    // The coverage of a type's written arguments, extended to the stars beside them.
    private fun withSiblingStars(type: KaClassType?, written: CoveredPositions): CoveredPositions = if (type == null) {
        written
    } else {
        CoveredPositions.merge(listOf(written, types.siblingStarCovered(type = type, written = written)))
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
                    val isInput = index < output
                    add(
                        types.alignCovered(
                            source = source,
                            target = target,
                            covered = written,
                            keepsTargetLower = isInput,
                            polarity = if (isInput) Variance.IN_VARIANCE else Variance.OUT_VARIANCE,
                        ).prepend(listOf(index)),
                    )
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
            val results = flow.resultExpressions(function).flatMap(::branchParts)
            add(
                types.alignParts(
                    parts = results,
                    target = returnTarget,
                    keepsTargetLower = false,
                ).prepend(listOf(output)),
            )
        }
        return CoveredPositions.merge(parts)
    }

    private fun callPaths(call: KtCallExpression, skipIdentityArgs: Set<KtExpression> = emptySet()): CoveredPositions =
        with(flow.session) {
            val resolved = call.resolveToCall()?.successfulFunctionCallOrNull() ?: return CoveredPositions.EMPTY
            val template = resolved.symbol.returnType
            val parts = buildList {
                addAll(callTypeArgumentPaths(call, resolved, template))
                addAll(callValueArgumentPaths(resolved = resolved, template = template, skip = skipIdentityArgs))
                val receiverPart = callReceiverPaths(
                    call = call,
                    resolved = resolved,
                    template = template,
                    skip = skipIdentityArgs,
                )
                if (receiverPart != null) add(receiverPart)
            }
            CoveredPositions.merge(parts)
        }

    private fun KaSession.callValueArgumentPaths(
        resolved: KaFunctionCall<*>,
        template: KaType,
        skip: Set<KtExpression>,
    ): List<CoveredPositions> = resolved.valueArgumentMapping.mapNotNull { (argument, parameter) ->
        val input = parameter.symbol.returnType
        if (argument in skip && isIdentityProjection(input, template)) {
            null
        } else {
            val isSpread = (argument.parent as? KtValueArgument)?.getSpreadElement() != null
            projectedArgumentPaths(
                argument = argument,
                input = input,
                expectedInput = parameter.returnType,
                template = template,
                isSpread = isSpread,
            )
        }
    }

    private fun KaSession.callReceiverPaths(
        call: KtCallExpression,
        resolved: KaFunctionCall<*>,
        template: KaType,
        skip: Set<KtExpression>,
    ): CoveredPositions? {
        val receiver = call.getQualifiedExpressionForSelector()?.receiverExpression
        val receiverInput = if (resolved is KaImplicitInvokeCall) null else receiverTemplateType(resolved)
        if (receiver == null || receiverInput == null) return null
        return if (receiver in skip && isIdentityProjection(receiverInput, template)) {
            null
        } else {
            projectedArgumentPaths(
                argument = receiver,
                input = receiverInput,
                expectedInput = expectedReceiverType(resolved),
                template = template,
            )
        }
    }

    private fun isIdentityProjection(input: KaType, template: KaType): Boolean {
        val inputParam = (types.expand(input.unwrap()) as? KaTypeParameterType)?.symbol
        val templateParam = (types.expand(template.unwrap()) as? KaTypeParameterType)?.symbol
        return inputParam != null && inputParam == templateParam
    }

    private fun callTypeArgumentPaths(
        call: KtCallExpression,
        resolved: KaFunctionCall<*>,
        template: KaType,
    ): List<CoveredPositions> = buildList {
        call.typeArguments.forEachIndexed { index, projection ->
            val variable = resolved.symbol.typeParameters.getOrNull(index)
            val written = if (variable != null) writtenPaths(projection.typeReference) else CoveredPositions.EMPTY
            if (variable != null && !written.isEmpty) {
                types.pathsToBounded(template, variable).paths.forEach { prefix -> add(written.prepend(prefix)) }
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
    ): CoveredPositions {
        if (!containsSite(argument) || !types.canProject(input, template)) return CoveredPositions.EMPTY
        val parts = branchParts(argument)
        return if (parts.all { it.covered.isEmpty }) {
            CoveredPositions.EMPTY
        } else {
            val samExpected = (expectedInput?.unwrap() as? KaClassType)?.takeIf { it !is KaFunctionType }
            val isSam = !isSpread && samExpected != null && isSamConverted(argument, expectedInput)
            val aligned = if (isSam) {
                samLambdaPaths(samExpected, argument, coveredPaths(argument))
            } else {
                alignArgumentCovered(parts = parts, input = input, expectedInput = expectedInput, isSpread = isSpread)
            }
            val base = types.projectCovered(
                input = input,
                covered = aligned,
                template = template,
                actualInput = expectedInput,
            )
            val upper = if (isSam) {
                CoveredPositions.EMPTY
            } else {
                projectCapturedUpperParts(
                    parts = parts,
                    input = input,
                    expectedInput = expectedInput,
                    template = template,
                    isSpread = isSpread,
                )
            }
            CoveredPositions.merge(listOf(base, upper))
        }
    }

    // When a bare type-parameter slot `v: S` receives a value that is already typed as `Captured(in X)` (and therefore
    // already carries upper-bound coverage), preserve its upper-bound coordinates into covariant/top-level `S`
    // positions of `template` without letting concrete lower-bound arguments cover those positions.
    private fun projectCapturedUpperParts(
        parts: List<CollectionTypeAlignment.Part>,
        input: KaType,
        expectedInput: KaType?,
        template: KaType,
        isSpread: Boolean = false,
    ): CoveredPositions {
        val aligned = alignCapturedUpperParts(
            parts = parts,
            input = input,
            expectedInput = expectedInput,
            isSpread = isSpread,
        )
        return if (aligned.isEmpty) {
            CoveredPositions.EMPTY
        } else {
            types.projectCovered(
                input = input,
                covered = aligned,
                template = template,
                actualInput = expectedInput,
                initialCoord = CollectionCapturedVariance.CapturedCoord.UPPER,
            )
        }
    }

    private fun alignCapturedUpperParts(
        parts: List<CollectionTypeAlignment.Part>,
        input: KaType,
        expectedInput: KaType?,
        isSpread: Boolean = false,
    ): CoveredPositions {
        val isBareCaptured = !isSpread &&
            types.expand(input.unwrap()) is KaTypeParameterType &&
            expectedInput?.isCapturedContravariant() == true
        val capturedParts = if (isBareCaptured) {
            parts.filter { !it.covered.isEmpty && it.source?.isCapturedContravariant() == true }
        } else {
            emptyList()
        }
        return if (capturedParts.isEmpty()) {
            CoveredPositions.EMPTY
        } else {
            types.alignParts(parts = capturedParts, target = expectedInput, keepsTargetLower = false)
        }
    }

    private fun alignArgumentCovered(
        parts: List<CollectionTypeAlignment.Part>,
        input: KaType,
        expectedInput: KaType?,
        isSpread: Boolean,
    ): CoveredPositions {
        val sources = if (isSpread) {
            parts.mapNotNull { part ->
                val elementType = (part.source?.let { types.expand(it.unwrap()) } as? KaClassType)?.argumentType(0)
                elementType?.let { CollectionTypeAlignment.Part(source = it, covered = part.covered.forChild(0)) }
            }
        } else {
            parts
        }
        // A dispatch receiver can be a subtype of the declared receiver. View it as the declared classifier, as
        // a substituted parameter type already is, so its paths reach the coordinates `input` projects from.
        val inputClass = types.expand(input.unwrap()) as? KaClassType
        val expected = if (inputClass != null) {
            types.supertypeView(expectedInput, inputClass.classId)
                ?: expectedInput.takeIf { it is KaFlexibleType }
        } else {
            expectedInput
        }
        return if (inputClass != null && expected == null) {
            CoveredPositions.EMPTY
        } else {
            types.alignParts(sources, expected)
        }
    }

    private fun KaSession.isSamConverted(argument: KtExpression, expectedInput: KaType): Boolean {
        val isSamRef = argument.isCallableReferenceExpression &&
            argument.expressionType?.isSubtypeOf(expectedInput) != true
        return argument.isFunctionValueExpression || isSamRef
    }

    private fun KaSession.samLambdaPaths(
        samType: KaClassType,
        argument: KtExpression,
        raw: CoveredPositions,
    ): CoveredPositions {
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
        val substitutor = samSubstitutor(samType)
        val actualFn = effectiveType(argument)?.unwrap() as? KaClassType
        val lastSlot = samSlots.lastIndex
        val parts = samSlots.mapIndexedNotNull { slotIndex, slotTemplate ->
            val slotRaw = raw.forChild(slotIndex)
            if (slotRaw.isEmpty) {
                null
            } else {
                projectSamSlot(
                    slotTemplate = slotTemplate,
                    expectedSlot = substitutor.substitute(slotTemplate),
                    actualSlot = actualFn?.argumentType(slotIndex),
                    slotRaw = slotRaw,
                    samTemplate = samTemplate,
                    isReturnSlot = slotIndex == lastSlot,
                )
            }
        }
        return CoveredPositions.merge(parts)
    }

    @Suppress("LongParameterList")
    private fun projectSamSlot(
        slotTemplate: KaType,
        expectedSlot: KaType,
        actualSlot: KaType?,
        slotRaw: CoveredPositions,
        samTemplate: KaType,
        isReturnSlot: Boolean,
    ): CoveredPositions {
        val polarity = if (isReturnSlot) Variance.OUT_VARIANCE else Variance.IN_VARIANCE
        val slotAligned = types.alignCovered(
            source = actualSlot,
            target = expectedSlot,
            covered = slotRaw,
            polarity = polarity,
        )
        val base = types.projectCovered(
            input = slotTemplate,
            covered = slotAligned,
            template = samTemplate,
            actualInput = expectedSlot,
            initialInputPolarity = polarity,
        )
        val isBareCapturedReturn = isReturnSlot &&
            types.expand(slotTemplate.unwrap()) is KaTypeParameterType &&
            expectedSlot.isCapturedContravariant()
        return if (isBareCapturedReturn) {
            val upperAligned = types.alignCovered(
                source = actualSlot,
                target = expectedSlot,
                covered = slotRaw,
                keepsTargetLower = false,
            )
            val upper = types.projectCovered(
                input = slotTemplate,
                covered = upperAligned,
                template = samTemplate,
                actualInput = expectedSlot,
                initialCoord = CollectionCapturedVariance.CapturedCoord.UPPER,
            )
            CoveredPositions.merge(listOf(base, upper))
        } else {
            base
        }
    }

    private fun binaryPaths(binary: KtBinaryExpression): CoveredPositions = with(flow.session) {
        val resolved = binary.resolveToCall()?.successfulFunctionCallOrNull() ?: return CoveredPositions.EMPTY
        val template = resolved.symbol.returnType
        val parts = buildList {
            val left = binary.left
            val leftInput = declaredReceiverType(resolved.symbol)
            val expectedLeft = expectedReceiverType(resolved)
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
        val expected = resolved?.let(::expectedReceiverType)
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
        val expected = call?.let(::expectedReceiverType)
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
        CallableReferencePaths().resolve(reference)

    private inner class CallableReferencePaths {
        // Resolve bound vs unbound directly via KaCallableReferenceCall rather than guessing by arity, align the
        // receiver to the callable's declared receiver classifier, and project into context, parameter, and return.
        fun resolve(reference: KtCallableReferenceExpression): CoveredPositions =
            with(flow.session) { resolveReference(reference) }

        private fun KaSession.resolveReference(reference: KtCallableReferenceExpression): CoveredPositions {
            val receiver = reference.receiverExpression ?: return CoveredPositions.EMPTY
            val call = reference.resolveCall()
            val input = call?.let { callableReceiverTemplate(it.symbol) }
            val refType = reference.expressionType?.unwrap() as? KaClassType
            return if (call == null || input == null || refType == null) {
                CoveredPositions.EMPTY
            } else {
                project(reference = reference, receiver = receiver, call = call, input = input, refType = refType)
            }
        }

        @Suppress("LongParameterList")
        private fun KaSession.project(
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
            val actualReceiverType = receiverSlotType
                ?: (call.extensionReceiver ?: call.dispatchReceiver)?.type
                ?: effectiveType(receiver)
            val unboundCovered = if (isUnbound) {
                writtenReceiverPaths(reference, receiver, receiverSlotType?.unwrap() as? KaClassType)
            } else {
                CoveredPositions.EMPTY
            }
            val receiverParts = if (isUnbound) {
                listOf(CollectionTypeAlignment.Part(actualReceiverType, unboundCovered))
            } else {
                branchParts(receiver)
            }
            val aligned = alignReceiver(
                call = call,
                actualReceiverType = actualReceiverType,
                input = input,
                parts = receiverParts,
                isBound = !isUnbound,
            )
            val actualInput = call.signature.receiverType ?: actualReceiverType
            val upperAligned = if (isUnbound) {
                CoveredPositions.EMPTY
            } else {
                alignCapturedUpperParts(parts = receiverParts, input = input, expectedInput = actualInput)
            }
            val slots = projectCallableSlots(
                call = call,
                refType = refType,
                input = input,
                aligned = aligned,
                upperAligned = upperAligned,
                actualInput = actualInput,
                contextCount = contextCount,
                paramStart = paramStart,
                returnSlot = returnSlot,
            )
            val unbound = if (isUnbound) listOf(unboundCovered.prepend(listOf(contextCount))) else emptyList()
            return CoveredPositions.merge(unbound + slots)
        }

        @Suppress("LongParameterList")
        private fun KaSession.projectCallableSlots(
            call: KaCallableReferenceCall<*, *>,
            refType: KaClassType,
            input: KaType,
            aligned: CoveredPositions,
            upperAligned: CoveredPositions,
            actualInput: KaType?,
            contextCount: Int,
            paramStart: Int,
            returnSlot: Int,
        ): List<CoveredPositions> = buildList {
            val contexts = (call.symbol as? KaFunctionSymbol)?.contextParameters.orEmpty()
            if (contexts.size == contextCount) {
                contexts.forEachIndexed { index, param ->
                    add(
                        projectSlotCovered(
                            input = input,
                            aligned = aligned,
                            upperAligned = upperAligned,
                            template = param.returnType,
                            actualInput = actualInput,
                            initialPolarity = Variance.IN_VARIANCE,
                        ).prepend(listOf(index)),
                    )
                }
            }
            val paramTemplates = callableParamTemplates(
                call = call,
                refType = refType,
                paramStart = paramStart,
                returnSlot = returnSlot,
            )
            paramTemplates.forEachIndexed { index, template ->
                add(
                    projectSlotCovered(
                        input = input,
                        aligned = aligned,
                        upperAligned = upperAligned,
                        template = template,
                        actualInput = actualInput,
                        initialPolarity = Variance.IN_VARIANCE,
                    ).prepend(listOf(paramStart + index)),
                )
            }
            add(
                projectSlotCovered(
                    input = input,
                    aligned = aligned,
                    upperAligned = upperAligned,
                    template = call.symbol.returnType,
                    actualInput = actualInput,
                    initialPolarity = Variance.OUT_VARIANCE,
                ).prepend(listOf(returnSlot)),
            )
        }

        @Suppress("LongParameterList")
        private fun projectSlotCovered(
            input: KaType,
            aligned: CoveredPositions,
            upperAligned: CoveredPositions,
            template: KaType,
            actualInput: KaType?,
            initialPolarity: Variance,
        ): CoveredPositions {
            val base = types.projectCovered(
                input = input,
                covered = aligned,
                template = template,
                actualInput = actualInput,
                initialPolarity = initialPolarity,
            )
            return if (upperAligned.isEmpty) {
                base
            } else {
                val upper = types.projectCovered(
                    input = input,
                    covered = upperAligned,
                    template = template,
                    actualInput = actualInput,
                    initialPolarity = initialPolarity,
                    initialCoord = CollectionCapturedVariance.CapturedCoord.UPPER,
                )
                CoveredPositions.merge(listOf(base, upper))
            }
        }

        private fun alignReceiver(
            call: KaCallableReferenceCall<*, *>,
            actualReceiverType: KaType?,
            input: KaType,
            parts: List<CollectionTypeAlignment.Part>,
            isBound: Boolean,
        ): CoveredPositions {
            val targetReceiver = call.signature.receiverType
            val inputClass = types.expand(input.unwrap()) as? KaClassType
            val expected = targetReceiver
                ?: if (isBound) inputClass?.let { types.supertypeView(actualReceiverType, it.classId) } else null
            return when {
                expected != null -> {
                    types.alignParts(parts, expected)
                }

                inputClass != null -> {
                    CoveredPositions.merge(
                        parts.map { types.alignToClassifier(it.source, inputClass.classId, it.covered) },
                    )
                }

                else -> {
                    CoveredPositions.merge(parts.map { it.covered })
                }
            }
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
            val nested = typeArgs.map { writtenPaths(it.typeReference) }
            val covered = written?.let { types.argumentsCovered(written = it, covered = nested) }
                ?: CoveredPositions.merge(nested.mapIndexed { index, paths -> paths.prepend(listOf(index)) })
            return withSiblingStars(expanded, covered)
        }
    }
}

private val ALIGNING_RESULT_KINDS = setOf(
    CollectionValueFlow.Kind.CAST,
    CollectionValueFlow.Kind.BRANCHES,
    CollectionValueFlow.Kind.CALLBACK,
)

// These yield one of their children unchanged, and add no coverage of their own besides a site on the whole value.
private val SPLIT_RESULT_KINDS = setOf(CollectionValueFlow.Kind.WRAPPER, CollectionValueFlow.Kind.BRANCHES)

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

private fun effectiveTypeInner(expression: KtExpression): KtExpression? = when (expression) {
    is KtParenthesizedExpression, is KtAnnotatedExpression, is KtLabeledExpression -> {
        KtPsiUtil.deparenthesizeOnce(expression)?.takeUnless { it == expression }
    }

    is KtBlockExpression -> {
        expression.statements.lastOrNull()
    }

    else -> {
        null
    }
}

// For extension receivers, `signature.receiverType` supplies the substituted declared receiver type (including
// nested subtype widenings like `List<Sub<A, B>>` -> `List<Super<B>>`), while dispatch receivers fall back to
// the receiver value's type which `projectedArgumentPaths` views as the declaring class.
private fun expectedReceiverType(call: KaSimpleCall<*, *>): KaType? = if (call.extensionReceiver != null) {
    call.signature.receiverType ?: call.extensionReceiver?.type
} else {
    call.dispatchReceiver?.type
}

private fun KaSession.samSubstitutor(samType: KaClassType): KaSubstitutor {
    val views = listOf(samType) + samType.allSupertypes.filterIsInstance<KaClassType>()
    return buildSubstitutor {
        views.forEach { view ->
            val template = view.symbol.defaultType as? KaClassType
            if (template != null) {
                val actualQualifiers = view.qualifiers.associateBy { it.symbol }
                template.qualifiers.forEach { qualifier ->
                    val actuals = actualQualifiers[qualifier.symbol]?.typeArguments.orEmpty()
                    qualifier.typeArguments.zip(actuals).forEach { (paramProjection, actualProjection) ->
                        val param = (paramProjection.type?.unwrap() as? KaTypeParameterType)?.symbol
                        val arg = actualProjection.type
                        if (param != null && arg != null) substitution(param, arg)
                    }
                }
            }
        }
    }
}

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
