@file:OptIn(KaExperimentalApi::class)
@file:Suppress("TooManyFunctions")

package me.haroldmartin.detektrules

import org.jetbrains.kotlin.analysis.api.KaExperimentalApi
import org.jetbrains.kotlin.analysis.api.symbols.KaFunctionSymbol
import org.jetbrains.kotlin.analysis.api.types.KaClassType
import org.jetbrains.kotlin.analysis.api.types.KaFunctionType
import org.jetbrains.kotlin.analysis.api.types.KaType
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
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtParenthesizedExpression
import org.jetbrains.kotlin.psi.KtPostfixExpression
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPropertyDelegate
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtTypeReference
import org.jetbrains.kotlin.psi.psiUtil.getQualifiedExpressionForSelector
import org.jetbrains.kotlin.types.Variance
import java.util.IdentityHashMap
import java.util.TreeSet

// Evidence belongs to this file visit. An empty path denotes the value itself.
// Only selected sites and accepted written bindings can displace a name finding.
@Suppress("AvoidMutableCollections")
internal class CollectionSignatureSites(
    internal val flow: CollectionValueFlow,
    internal val types: CollectionTypes,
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
    internal val calls = CollectionCallSites(this)
    private val callableReferences = CollectionCallableReferenceSites(this)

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
    fun containsSite(element: KtElement): Boolean {
        val range = element.textRange
        val first = offsets.ceiling(range.startOffset)
        return first != null && first < range.endOffset
    }

    fun coveredPaths(value: KtExpression): CoveredPositions {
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

    fun branchParts(value: KtExpression): List<CollectionTypeAlignment.Part> =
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
    fun effectiveType(expression: KtExpression): KaType? {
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
            splitExtras.getOrPut(value) { calls.callPaths(value, skipIdentityArgs = splitSources.toSet()) }
        } else {
            extraPaths(value)
        }

    private fun computeExtraPaths(value: KtExpression): CoveredPositions = when (value) {
        is KtCallExpression -> {
            calls.callPaths(value)
        }

        is KtBinaryExpression -> {
            calls.binaryPaths(value)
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
            calls.arrayAccessPaths(value)
        }

        is KtQualifiedExpression -> {
            calls.propertyAccessPaths(value)
        }

        is KtCallableReferenceExpression -> {
            callableReferences.resolve(value)
        }

        else -> {
            CoveredPositions.EMPTY
        }
    }

    fun writtenPaths(reference: KtTypeReference?): CoveredPositions {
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
    fun withSiblingStars(type: KaClassType?, written: CoveredPositions): CoveredPositions = if (type == null) {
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

private val TUPLE_FQ_NAMES = setOf("kotlin.Pair", "kotlin.Triple")
