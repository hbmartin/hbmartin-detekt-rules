@file:OptIn(KaExperimentalApi::class)
@file:Suppress("TooManyFunctions")

package me.haroldmartin.detektrules

import org.jetbrains.kotlin.analysis.api.KaExperimentalApi
import org.jetbrains.kotlin.analysis.api.symbols.KaTypeParameterSymbol
import org.jetbrains.kotlin.analysis.api.types.KaCapturedType
import org.jetbrains.kotlin.analysis.api.types.KaClassType
import org.jetbrains.kotlin.analysis.api.types.KaDefinitelyNotNullType
import org.jetbrains.kotlin.analysis.api.types.KaFlexibleType
import org.jetbrains.kotlin.analysis.api.types.KaFunctionType
import org.jetbrains.kotlin.analysis.api.types.KaStarTypeProjection
import org.jetbrains.kotlin.analysis.api.types.KaType
import org.jetbrains.kotlin.analysis.api.types.KaTypeArgumentWithVariance
import org.jetbrains.kotlin.analysis.api.types.KaTypeParameterType
import org.jetbrains.kotlin.analysis.api.types.KaTypeProjection
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.types.Variance

// A prefix relative to one pair of types during alignment.
private typealias Slice = CoveredPositions.Prefix

// Aligns covered exact paths and capped implicit prefixes across subtype, supertype, star, and intersection views.
internal class CollectionTypeAlignment(private val types: CollectionTypes) {
    @Suppress("AvoidMutableCollections")
    private val nestedConjuncts = mutableMapOf<KaType, Boolean>()

    // Coverage in the coordinates of `source`, such as one branch of an `if`.
    data class Part(val source: KaType?, val covered: CoveredPositions)

    fun alignCovered(source: KaType?, target: KaType?, covered: CoveredPositions): CoveredPositions =
        alignParts(listOf(Part(source, covered)), target)

    // Aligns every source of one value together. A conjunct can be covered by one branch or path and missed by another,
    // so its coverage is only complete after all of them have been combined.
    fun alignParts(parts: List<Part>, target: KaType?): CoveredPositions {
        val present = parts.filterNot { it.covered.isEmpty }
        if (present.isEmpty() || target == null) return CoveredPositions.merge(present.map { it.covered })
        val sources = present.mapNotNull { part ->
            part.source?.let { AlignedPart(source = it, covered = part.covered, aligners = Aligners()) }
        }
        return if (sources.isEmpty()) CoveredPositions.EMPTY else JointAligner().align(sources, target)
    }

    // True when an intersection or a star with several bounds is at `type` or anywhere below it.
    fun hasConjuncts(type: KaType): Boolean = alignedContainers(type).size > 1 || hasNestedConjuncts(type)

    private fun hasNestedConjuncts(type: KaType): Boolean = nestedConjuncts[type] ?: NestedConjuncts().find(type)

    // Bounded, since star bounds can keep growing. A missed conjunct only aligns its parts separately, which can
    // repeat a finding but never hides one.
    @Suppress("AvoidMutableCollections", "AvoidVarsExceptWithDelegate")
    private inner class NestedConjuncts {
        private val visited = mutableSetOf<KaType>()
        private var isExhausted = false

        // A complete search that finds nothing has cleared every type it visited.
        fun find(root: KaType): Boolean {
            val isFound = search(root)
            if (isFound) {
                nestedConjuncts[root] = true
            } else if (!isExhausted) {
                visited.associateWithTo(nestedConjuncts) { false }
            }
            return isFound
        }

        private fun search(type: KaType): Boolean = when {
            type in nestedConjuncts -> {
                nestedConjuncts[type] == true
            }

            type in visited -> {
                false
            }

            visited.size >= MAX_COVERAGE_PATHS -> {
                isExhausted = true
                false
            }

            else -> {
                visited.add(type)
                alignedContainers(type).any(::hasConjunctArgument)
            }
        }

        private fun hasConjunctArgument(container: KaClassType): Boolean =
            container.allTypeArguments.indices.any { index ->
                val bounds = types.projectionBounds(container, index)
                bounds.size > 1 || bounds.any { alignedContainers(it).size > 1 || search(it) }
            }
    }

    // The conjuncts of an intersection share coordinates, so coverage aligned to one of them would also cover the
    // others. Leave out every position that another conjunct has and its own coverage does not reach. When there are
    // too many of those to list, drop the coverage instead, since a missing one would hide a finding. The conjuncts can
    // be the bounds of `ownStars` or of a captured type, which `expandedStars` do not have to repeat.
    private fun mergeConjuncts(
        conjuncts: List<KaType>,
        aligned: List<CoveredPositions>,
        expandedStars: Set<KaTypeParameterSymbol> = emptySet(),
        ownStars: Set<KaTypeParameterSymbol> = emptySet(),
        expandedCaptured: Set<KaCapturedType> = emptySet(),
    ): CoveredPositions = if (conjuncts.size <= 1 || aligned.all { it.isEmpty }) {
        CoveredPositions.merge(aligned)
    } else {
        val skipped = CollectionTypes.Skipped(
            expandedStars = expandedStars + ownStars,
            ownStars = ownStars,
            expandedCaptured = expandedCaptured,
        )
        val uncovered = conjuncts.zip(aligned) { conjunct, covered ->
            types.uncoveredPositions(type = conjunct, covered = covered, skipped = skipped)
        }
        mergeUncovered(aligned = aligned, uncovered = uncovered.withRecurrences())
    }

    // `uncovered` holds what each conjunct in `aligned` has left. A subtree that was not searched only costs the
    // others their coverage from there on.
    private fun mergeUncovered(
        aligned: List<CoveredPositions>,
        uncovered: List<CollectionTypes.Uncovered>,
    ): CoveredPositions = CoveredPositions.merge(
        aligned.mapIndexed { index, covered ->
            val others = uncovered.filterIndexed { other, _ -> other != index }
            if (others.any { it.isOverflow }) {
                CoveredPositions.EMPTY
            } else {
                covered.without(
                    positions = others.flatMap { it.positions }.toSet(),
                    subtrees = others.flatMap { it.cutoffs }.toSet(),
                )
            }
        },
    )

    fun alignToClassifier(source: KaType?, target: ClassId, covered: CoveredPositions): CoveredPositions {
        if (covered.isEmpty || source == null) return covered
        val exactAligner = ExactAligner()
        val aligner = SubtreeAligner(exactAligner)
        val sources = alignedContainers(source)
        val pairs = sources.mapNotNull { container ->
            types.viewedAs(container, target)?.let { container to it }
        }
        val exact = pairs.flatMap { (sourceClass, targetClass) ->
            alignPathsToClassifierPair(
                sourceClass = sourceClass,
                targetClass = targetClass,
                paths = covered.exact.toList(),
                isFromIntersection = sources.size > 1,
                exactAligner = exactAligner,
            )
        }.toSet()
        val prefixes = pairs.flatMap { (sourceClass, targetClass) ->
            covered.prefixes.map { prefix ->
                aligner.alignPrefix(source = sourceClass, target = targetClass, prefix = prefix)
            }
        }
        return CoveredPositions.merge(listOf(CoveredPositions(exact = exact)) + prefixes)
    }

    private fun alignPathsToClassifierPair(
        sourceClass: KaClassType,
        targetClass: KaClassType,
        paths: List<List<Int>>,
        isFromIntersection: Boolean,
        exactAligner: ExactAligner,
    ): List<List<Int>> = when {
        sourceClass != targetClass -> {
            exactAligner.align(source = sourceClass, target = targetClass, paths = paths)
        }

        isFromIntersection -> {
            paths.filter { path -> typesAtPath(sourceClass, path).any(types::isMutableCollection) }
        }

        else -> {
            paths
        }
    }

    // The type viewed as its supertype with the given classifier, or the type itself when it has that classifier.
    fun supertypeView(type: KaType?, classifier: ClassId): KaClassType? =
        type?.let { alignedContainers(it).firstNotNullOfOrNull { container -> types.viewedAs(container, classifier) } }

    // True when `input` mentions a type parameter that `projectCovered` can map into `template`.
    @Suppress("AvoidMutableCollections")
    fun canProject(input: KaType, template: KaType): Boolean {
        val pending = ArrayDeque(listOf(input))
        val visited = mutableSetOf<KaType>()
        while (pending.isNotEmpty()) {
            val unwrapped = types.expand(pending.removeLast().unwrap())
            if (unwrapped is KaTypeParameterType) {
                if (types.pathsToBounded(template, unwrapped.symbol).paths.isNotEmpty()) return true
            } else if (unwrapped is KaClassType && visited.add(unwrapped)) {
                unwrapped.allTypeArguments.forEach { argument -> argument.type?.let(pending::addLast) }
            }
        }
        return false
    }

    private enum class InProjection { NONE, MUTABLE_ROOT, OPAQUE }

    fun projectCovered(
        input: KaType,
        covered: CoveredPositions,
        template: KaType,
        actualInput: KaType? = null,
        initialPolarity: Variance = Variance.OUT_VARIANCE,
    ): CoveredPositions {
        if (covered.isEmpty) return CoveredPositions.EMPTY
        val projector = PrefixProjector(template = template, initialPolarity = initialPolarity)
        val exact = covered.exact
            .asSequence()
            .flatMap { path ->
                project(
                    input = input,
                    actual = actualInput,
                    path = path,
                    template = template,
                    inProjection = InProjection.NONE,
                    initialPolarity = initialPolarity,
                ).asSequence()
            }
            .distinct()
            .take(MAX_COVERAGE_PATHS)
            .toSet()
        covered.prefixes.forEach {
            projector.project(input = input, actual = actualInput, prefix = it, inProjection = InProjection.NONE)
        }
        return CoveredPositions.merge(listOf(CoveredPositions(exact = exact), projector.result()))
    }

    // Covered paths follow expanded types, so expand each alias in the declared input before indexing its arguments.
    // Stepping through a contravariant (`in X`) argument of `actual` loses `X`'s nested structure when projected into
    // a covariant or invariant position of `template`, which captures the parameter's upper bound instead of `X`.
    @Suppress("LongParameterList")
    private tailrec fun project(
        input: KaType,
        actual: KaType?,
        path: List<Int>,
        template: KaType,
        inProjection: InProjection,
        initialPolarity: Variance,
    ): List<List<Int>> = when (input) {
        is KaFlexibleType -> {
            project(
                input = input.lowerBound,
                actual = actual,
                path = path,
                template = template,
                inProjection = inProjection,
                initialPolarity = initialPolarity,
            )
        }

        is KaDefinitelyNotNullType -> {
            project(
                input = input.original,
                actual = actual,
                path = path,
                template = template,
                inProjection = inProjection,
                initialPolarity = initialPolarity,
            )
        }

        is KaTypeParameterType -> {
            projectParamPaths(
                param = input.symbol,
                suffix = path,
                template = template,
                inProjection = inProjection,
                initialPolarity = initialPolarity,
            )
        }

        else -> {
            val index = path.firstOrNull()
            val inputClass = types.expand(input) as? KaClassType
            val next = index?.let { inputClass?.argumentType(it) }
            if (index == null || inputClass == null || next == null) {
                emptyList()
            } else {
                val declaredArg = inputClass.allTypeArguments.getOrNull(index)
                val actualArg = actualProjection(actual = actual, classId = inputClass.classId, index = index)
                val nextIn = stepInProjection(
                    current = inProjection,
                    declaredArg = declaredArg,
                    actualArg = actualArg,
                )
                project(
                    input = next,
                    actual = actualArg?.type,
                    path = path.drop(1),
                    template = template,
                    inProjection = nextIn,
                    initialPolarity = initialPolarity,
                )
            }
        }
    }

    private fun projectParamPaths(
        param: KaTypeParameterSymbol,
        suffix: List<Int>,
        template: KaType,
        inProjection: InProjection,
        initialPolarity: Variance,
    ): List<List<Int>> = types.pathsToBounded(template, param).paths.mapNotNull { base ->
        val isPreserved = inProjection == InProjection.NONE ||
            isContravariantPosition(template = template, base = base, initialPolarity = initialPolarity)
        when {
            isPreserved -> base + suffix
            inProjection == InProjection.MUTABLE_ROOT && suffix.isEmpty() -> base
            else -> null
        }
    }

    private fun actualProjection(actual: KaType?, classId: ClassId, index: Int): KaTypeProjection? {
        if (actual == null) return null
        return alignedContainers(actual).firstNotNullOfOrNull { container ->
            types.viewedAs(container, classId)?.run { allTypeArguments.getOrNull(index) }
        }
    }

    // An `in` already declared on the parameter (such as `Cell<in T>`) binds `T` directly instead of capturing.
    private fun stepInProjection(
        current: InProjection,
        declaredArg: KaTypeProjection?,
        actualArg: KaTypeProjection?,
    ): InProjection {
        val captured = actualArg?.run { type?.unwrap() as? KaCapturedType }
        val effective = when {
            actualArg?.isContravariant == true && declaredArg?.isContravariant != true -> actualArg
            captured != null && captured.projection.isContravariant -> captured.projection
            else -> null
        }
        return when {
            current != InProjection.NONE -> InProjection.OPAQUE
            effective == null -> InProjection.NONE
            effective.type?.let(types::isMutableCollection) == true -> InProjection.MUTABLE_ROOT
            else -> InProjection.OPAQUE
        }
    }

    // True when `base` reaches a strictly contravariant position in `template` (such as a function parameter), where
    // substituting `in X` keeps `X` instead of capturing the parameter's upper bound.
    @Suppress("AvoidVarsExceptWithDelegate")
    private fun isContravariantPosition(
        template: KaType,
        base: List<Int>,
        initialPolarity: Variance = Variance.OUT_VARIANCE,
    ): Boolean {
        var current: KaType? = template
        var polarity = initialPolarity
        var step = 0
        while (step < base.size && polarity != Variance.INVARIANT && current != null) {
            val container = types.expand(current.unwrap()) as? KaClassType
            if (container == null) {
                current = null
            } else {
                val index = base[step]
                polarity = combineVariance(outer = polarity, step = stepVariance(container, index))
                current = container.argumentType(index)
            }
            step++
        }
        return current != null && polarity == Variance.IN_VARIANCE
    }

    private fun stepVariance(container: KaClassType, index: Int): Variance {
        if (container is KaFunctionType) {
            return if (index == container.typeArguments.lastIndex) Variance.OUT_VARIANCE else Variance.IN_VARIANCE
        }
        val decl = types.templateParameter(container, index)?.variance ?: Variance.INVARIANT
        val use = (container.allTypeArguments.getOrNull(index) as? KaTypeArgumentWithVariance)?.variance
            ?: Variance.INVARIANT
        return when {
            use == Variance.INVARIANT -> decl
            decl == Variance.INVARIANT || decl == use -> use
            else -> Variance.INVARIANT
        }
    }

    private fun combineVariance(outer: Variance, step: Variance): Variance = when {
        outer == Variance.INVARIANT || step == Variance.INVARIANT -> Variance.INVARIANT
        outer == step -> Variance.OUT_VARIANCE
        else -> Variance.IN_VARIANCE
    }

    // A `Captured(in X)` stands for an argument that `X` only bounds from below. Positions below it are those of `X`
    // on both sides of an alignment, as they are below a written `in X`. Its upper bound has other coordinates, and a
    // step that reads it there (`isContravariantToCovariant`, `isWidenedInToOut`) drops them.
    private fun contravariantCapturedLower(type: KaType): KaType {
        val captured = type.unwrap() as? KaCapturedType
        return captured?.run { projection.takeIf { it.isContravariant }?.type } ?: type
    }

    // True when the argument at `index` is `in X` or a captured `in X`. An `in` on a parameter that is declared `in`
    // projects nothing: `Sink<in X>` is `Sink<X>`, which captures no bound to switch to.
    private fun isProjectedIn(owner: KaClassType, index: Int): Boolean {
        val projection = owner.allTypeArguments.getOrNull(index)
        val isRedundant = projection?.isContravariant == true &&
            types.templateParameter(owner, index)?.variance == Variance.IN_VARIANCE
        return projection?.isContravariantOrCaptured() == true && !isRedundant
    }

    // True when `source` has a contravariant (`in` / captured `in`) argument at `sourceIndex` aligning into a target
    // slot that switches to the upper bound (use-site `out`/`*`, declaration-site `out`, or `IN * IN = OUT`).
    private fun isContravariantToCovariant(
        source: KaClassType,
        sourceIndex: Int,
        target: KaClassType,
        targetIndex: Int,
        polarity: Variance,
    ): Boolean {
        val isSourceIn = isProjectedIn(source, sourceIndex)
        val targetProjection = target.allTypeArguments.getOrNull(targetIndex)
        val isTargetKeptIn = targetProjection?.keepsLowerBound() == true
        val step = stepVariance(target, targetIndex)
        val nextTargetPolarity = combineVariance(outer = polarity, step = step)
        val isInvariantOut = polarity == Variance.INVARIANT && step == Variance.OUT_VARIANCE
        val isTargetCovariant = targetProjection?.isCovariantOrStar == true ||
            nextTargetPolarity == Variance.OUT_VARIANCE ||
            isInvariantOut
        return isSourceIn && !isTargetKeptIn && isTargetCovariant
    }

    // True when widening a contravariant (`in` / captured `in`) argument of `source` into supertype `wider` at
    // `widerPath` approximates it to its upper bound instead of keeping the contravariant projection or lower bound.
    private fun isWidenedInToOut(
        source: KaClassType,
        sourceIndex: Int,
        wider: KaClassType,
        widerPath: List<Int>,
        polarity: Variance,
    ): Boolean {
        val isSourceIn = isProjectedIn(source, sourceIndex)
        val targetIndex = widerPath.lastOrNull()
        if (!isSourceIn || targetIndex == null) return false
        val targetProjection = typesAtPath(wider, widerPath.dropLast(1))
            .flatMap(::alignedContainers)
            .firstNotNullOfOrNull { it.allTypeArguments.getOrNull(targetIndex) }
        return targetProjection?.keepsLowerBound() != true &&
            !isContravariantPosition(template = wider, base = widerPath, initialPolarity = polarity)
    }

    private data class PrefixProjectKey(
        val input: KaType,
        val actual: KaType?,
        val prefix: Slice,
        val inProjection: InProjection,
    )

    // Projects capped prefixes into `template` in a single bounded DAG pass, stopping once the shared visit budget
    // or output cap is reached so branching generic alias trees never expand exponentially.
    @Suppress("AvoidMutableCollections", "AvoidVarsExceptWithDelegate")
    private inner class PrefixProjector(private val template: KaType, private val initialPolarity: Variance) {
        private val visited = mutableSetOf<PrefixProjectKey>()
        private val exact = linkedSetOf<List<Int>>()
        private val prefixes = linkedSetOf<Slice>()
        private var budget = MAX_ALIGN_TOTAL_VISITS
        private val isFull: Boolean
            get() = budget <= 0 ||
                WHOLE_SLICE in prefixes ||
                prefixes.size + exact.size >= MAX_COVERAGE_PATHS

        fun result(): CoveredPositions = CoveredPositions(exact = exact.toSet(), prefixes = prefixes.toList())

        fun project(input: KaType, actual: KaType?, prefix: Slice, inProjection: InProjection) {
            if (isFull || emptyList<Int>() in prefix.excluded) return
            val unwrapped = types.expand(input.unwrap())
            val key = PrefixProjectKey(input = unwrapped, actual = actual, prefix = prefix, inProjection = inProjection)
            if (!visited.add(key)) return
            budget--
            if (unwrapped is KaTypeParameterType) {
                projectParam(param = unwrapped.symbol, prefix = prefix, inProjection = inProjection)
            } else if (unwrapped is KaClassType) {
                projectClass(type = unwrapped, actual = actual, prefix = prefix, inProjection = inProjection)
            }
        }

        private fun projectParam(param: KaTypeParameterSymbol, prefix: Slice, inProjection: InProjection) {
            val isRootCovered = prefix.isRootCovered()
            for (base in types.pathsToBounded(template, param).paths) {
                if (isFull) break
                val isPreserved = inProjection == InProjection.NONE ||
                    isContravariantPosition(template = template, base = base, initialPolarity = initialPolarity)
                when {
                    isPreserved -> prefixes.add(prefix.copy(path = base + prefix.path))
                    inProjection == InProjection.MUTABLE_ROOT && isRootCovered -> exact.add(base)
                }
            }
        }

        private fun projectClass(type: KaClassType, actual: KaType?, prefix: Slice, inProjection: InProjection) {
            val nextIndex = prefix.path.firstOrNull()
            if (nextIndex != null) {
                val next = type.argumentType(nextIndex) ?: return
                val declaredArg = type.allTypeArguments.getOrNull(nextIndex)
                val actualArg = actualProjection(actual = actual, classId = type.classId, index = nextIndex)
                val nextIn = stepInProjection(current = inProjection, declaredArg = declaredArg, actualArg = actualArg)
                project(
                    input = next,
                    actual = actualArg?.type,
                    prefix = prefix.copy(path = prefix.path.drop(1)),
                    inProjection = nextIn,
                )
            } else {
                projectClassChildren(type = type, actual = actual, prefix = prefix, inProjection = inProjection)
            }
        }

        private fun projectClassChildren(
            type: KaClassType,
            actual: KaType?,
            prefix: Slice,
            inProjection: InProjection,
        ) {
            for ((index, argument) in type.allTypeArguments.withIndex()) {
                if (isFull) break
                val argType = argument.type
                val isExcluded = prefix.excluded.any { it.isEmpty() || it == listOf(index) }
                if (argType != null && !isExcluded) {
                    val child = CoveredPositions.Prefix(
                        path = emptyList(),
                        excluded = prefix.excluded.below(index),
                        holes = prefix.holes.below(index),
                    )
                    val actualArg = actualProjection(actual = actual, classId = type.classId, index = index)
                    val nextIn = stepInProjection(
                        current = inProjection,
                        declaredArg = argument,
                        actualArg = actualArg,
                    )
                    project(input = argType, actual = actualArg?.type, prefix = child, inProjection = nextIn)
                }
            }
        }
    }

    fun alignedContainers(type: KaType, visited: Set<KaType> = emptySet()): List<KaClassType> {
        val base = if (type is KaFlexibleType) type.upperBound else type
        val expanded = with(types.session) { base.unwrap().fullyExpandedType }
        return if (expanded is KaCapturedType) {
            if (expanded in visited) {
                emptyList()
            } else {
                val nextVisited = visited + expanded
                with(types.session) { expanded.directSupertypes.toList() }.flatMap {
                    alignedContainers(it, nextVisited)
                }
            }
        } else {
            types.containerTypesOf(expanded)
        }
    }

    // All types reachable at `path` across both concrete arguments and star projection upper bounds.
    fun typesAtPath(
        type: KaType,
        path: List<Int>,
        expandedStars: Set<KaTypeParameterSymbol> = emptySet(),
        starParams: Set<KaTypeParameterSymbol> = emptySet(),
    ): List<KaType> = typesAtPathWithStars(
        type = type,
        path = path,
        expandedStars = expandedStars,
        starParams = starParams,
    ).map { it.first }

    // All types reachable at `path`, paired with the stars expanded along every route that reached each type.
    // Level-by-level deduplication keeps multi-bound star diamonds linear instead of exponential.
    @Suppress("AvoidVarsExceptWithDelegate")
    fun typesAtPathWithStars(
        type: KaType,
        path: List<Int>,
        expandedStars: Set<KaTypeParameterSymbol> = emptySet(),
        starParams: Set<KaTypeParameterSymbol> = emptySet(),
    ): List<Pair<KaType, Set<KaTypeParameterSymbol>>> {
        var frontier: Map<KaType, Set<KaTypeParameterSymbol>> = mapOf(type to expandedStars)
        var budget = MAX_PATH_TYPE_VISITS
        for (index in path) {
            frontier = buildMap {
                for ((current, stars) in frontier) {
                    if (budget <= 0) break
                    budget--
                    stepPathFrontier(
                        current = current,
                        index = index,
                        stars = stars,
                        starParams = starParams,
                    ).forEach { (child, nextStars) ->
                        merge(child, nextStars) { left, right -> left intersect right }
                    }
                }
            }
            if (frontier.isEmpty() || budget <= 0) break
        }
        return frontier.entries.map { (reached, stars) -> reached to stars }
    }

    private fun stepPathFrontier(
        current: KaType,
        index: Int,
        stars: Set<KaTypeParameterSymbol>,
        starParams: Set<KaTypeParameterSymbol>,
    ): List<Pair<KaType, Set<KaTypeParameterSymbol>>> = buildList {
        alignedContainers(current).forEach { container ->
            val projection = container.allTypeArguments.getOrNull(index)
            val isStar = projection != null && projection.isStar(starParams)
            val direct = if (isStar) null else projection?.type
            if (direct != null) {
                add(direct to stars)
            } else if (isStar) {
                val starParam = types.templateParameter(container, index)
                if (starParam != null && starParam !in stars) {
                    val nextStars = stars + starParam
                    types.starArgumentBounds(container, index, starParams = starParams).forEach { bound ->
                        add(bound to nextStars)
                    }
                }
            }
        }
    }

    // Each part keeps its own budgets, so many branches cannot use up each other's.
    private inner class Aligners {
        private val exact = ExactAligner()
        private val subtree = SubtreeAligner(exact)

        fun align(
            source: KaType,
            target: KaType,
            covered: CoveredPositions,
            polarity: Variance = Variance.OUT_VARIANCE,
        ): CoveredPositions {
            val exactPaths = exact.align(
                source = source,
                target = target,
                paths = covered.exact.toList(),
                polarity = polarity,
            ).toSet()
            val prefixes = covered.prefixes.map {
                subtree.alignPrefix(source = source, target = target, prefix = it, polarity = polarity)
            }
            return CoveredPositions.merge(listOf(CoveredPositions(exact = exactPaths)) + prefixes)
        }
    }

    private inner class AlignedPart(
        val source: KaType,
        val covered: CoveredPositions,
        private val aligners: Aligners,
    ) {
        fun alignTo(target: KaType, polarity: Variance = Variance.OUT_VARIANCE): CoveredPositions =
            aligners.align(source = source, target = target, covered = covered, polarity = polarity)

        fun with(source: KaType, covered: CoveredPositions): AlignedPart =
            AlignedPart(source = source, covered = covered, aligners = aligners)
    }

    // Walks the target down to its conjuncts with all parts, and all their exact and capped coverage, in step. That way
    // no part is filtered against a conjunct that another one covers. Types without conjuncts align part by part.
    @Suppress("AvoidMutableCollections", "AvoidVarsExceptWithDelegate")
    private inner class JointAligner {
        private var budget = MAX_COVERAGE_PATHS
        private var cuts = 0
        private val memo = mutableMapOf<JointKey, CoveredPositions>()

        fun align(
            parts: List<AlignedPart>,
            target: KaType,
            expandedStars: Set<KaTypeParameterSymbol> = emptySet(),
            polarity: Variance = Variance.OUT_VARIANCE,
        ): CoveredPositions {
            val key = JointKey(
                parts = parts.map { it.source to it.covered },
                target = target,
                expandedStars = expandedStars,
                polarity = polarity,
            )
            return memo[key] ?: alignUncached(
                key = key,
                parts = parts,
                target = target,
                expandedStars = expandedStars,
                polarity = polarity,
            )
        }

        private fun alignUncached(
            key: JointKey,
            parts: List<AlignedPart>,
            target: KaType,
            expandedStars: Set<KaTypeParameterSymbol>,
            polarity: Variance,
        ): CoveredPositions {
            val cutsBefore = cuts
            val (same, others) = parts.partition { it.source == target }
            val shared = CoveredPositions.merge(same.map { it.alignTo(target, polarity) })
            val views = alignedContainers(target)
            val view = views.singleOrNull()
            val hasNested = view != null && hasNestedConjuncts(target)
            val result = when {
                others.isEmpty() -> {
                    shared
                }

                views.size > 1 -> {
                    alignConjuncts(
                        parts = others,
                        conjuncts = views,
                        shared = shared,
                        expandedStars = expandedStars,
                        expandedCaptured = setOfNotNull(target.unwrap() as? KaCapturedType),
                        polarity = polarity,
                    )
                }

                view != null && hasNested && budget > 0 -> {
                    budget--
                    CoveredPositions.merge(
                        listOf(
                            shared,
                            alignArguments(
                                parts = others,
                                target = view,
                                expandedStars = expandedStars,
                                polarity = polarity,
                            ),
                        ),
                    )
                }

                else -> {
                    if (hasNested) cuts++
                    CoveredPositions.merge(listOf(shared) + others.map { it.alignTo(target, polarity) })
                }
            }
            if (cuts == cutsBefore) memo[key] = result
            return result
        }

        // `shared` already holds for every conjunct.
        @Suppress("LongParameterList")
        private fun alignConjuncts(
            parts: List<AlignedPart>,
            conjuncts: List<KaType>,
            shared: CoveredPositions,
            expandedStars: Set<KaTypeParameterSymbol>,
            ownStars: Set<KaTypeParameterSymbol> = emptySet(),
            expandedCaptured: Set<KaCapturedType> = emptySet(),
            polarity: Variance = Variance.OUT_VARIANCE,
        ): CoveredPositions {
            val aligned = conjuncts.map { conjunct ->
                CoveredPositions.merge(
                    listOf(
                        shared,
                        align(
                            parts = parts,
                            target = conjunct,
                            expandedStars = expandedStars,
                            polarity = polarity,
                        ),
                    ),
                )
            }
            return mergeConjuncts(
                conjuncts = conjuncts,
                aligned = aligned,
                expandedStars = expandedStars,
                ownStars = ownStars,
                expandedCaptured = expandedCaptured,
            )
        }

        private fun alignArguments(
            parts: List<AlignedPart>,
            target: KaClassType,
            expandedStars: Set<KaTypeParameterSymbol>,
            polarity: Variance,
        ): CoveredPositions {
            val views = parts.associateWith { viewAs(part = it, target = target, polarity = polarity) }
            val separate = views.filterValues { it == null }.keys.map { it.alignTo(target, polarity) }
            val viewed = views.values.filterNotNull()
            if (viewed.isEmpty()) return CoveredPositions.merge(separate)
            val isRootCovered = types.isMutableCollection(target) &&
                viewed.any { it.covered.contains(emptyList()) && types.isMutableCollection(it.source) }
            val root = if (isRootCovered) CoveredPositions.ROOT else CoveredPositions.EMPTY
            val nested = target.allTypeArguments.indices.map { index ->
                alignArgument(
                    parts = viewed,
                    target = target,
                    index = index,
                    expandedStars = expandedStars,
                    polarity = polarity,
                ).prepend(listOf(index))
            }
            return CoveredPositions.merge(separate + root + nested)
        }

        // The part in the coordinates of the target's class, or null when its source only narrows to that class.
        private fun viewAs(part: AlignedPart, target: KaClassType, polarity: Variance): AlignedPart? {
            val containers = alignedContainers(part.source)
            val single = containers.singleOrNull()
            return when {
                single != null && single.classId == target.classId -> {
                    part.with(source = single, covered = part.covered)
                }

                single != null -> {
                    types.supertypeWithClassifier(single, target.classId)
                        ?.let { part.with(source = it, covered = part.alignTo(it, polarity)) }
                }

                else -> {
                    val wider = containers.firstNotNullOfOrNull { types.viewedAs(it, target.classId) }
                    wider?.let { view ->
                        part.with(
                            source = view,
                            covered = alignToClassifier(part.source, target.classId, part.covered),
                        )
                    }
                }
            }
        }

        private fun alignArgument(
            parts: List<AlignedPart>,
            target: KaClassType,
            index: Int,
            expandedStars: Set<KaTypeParameterSymbol>,
            polarity: Variance,
        ): CoveredPositions {
            val targetProjection = target.allTypeArguments.getOrNull(index)
            val isStar = targetProjection is KaStarTypeProjection
            val star = if (isStar) types.templateParameter(target, index) else null
            val targetBounds = types.projectionBounds(target, index).map(::contravariantCapturedLower)
            val nextPolarity = combineVariance(outer = polarity, step = stepVariance(target, index))
            val children = parts.mapNotNull { part ->
                argumentPart(
                    part = part,
                    target = target,
                    index = index,
                    polarity = polarity,
                )
            }
            val (same, others) = children.partition { it.bounds == targetBounds }
            val shared = CoveredPositions.merge(same.map(::sameBounds))
            val sources = others.flatMap { child ->
                child.bounds.map { child.owner.with(source = it, covered = child.covered) }
            }
            // A star expands once per route. Below a repeated one, the parts align separately.
            val stars = if (star == null) expandedStars else expandedStars + star
            val isRepeated = star != null && star in expandedStars
            return when {
                sources.isEmpty() -> {
                    shared
                }

                isRepeated -> {
                    val aligned = targetBounds.map { bound ->
                        CoveredPositions.merge(listOf(shared) + sources.map { it.alignTo(bound, nextPolarity) })
                    }
                    mergeConjuncts(
                        conjuncts = targetBounds,
                        aligned = aligned,
                        expandedStars = stars,
                        ownStars = setOf(star),
                    )
                }

                else -> {
                    alignConjuncts(
                        parts = sources,
                        conjuncts = targetBounds,
                        shared = shared,
                        expandedStars = stars,
                        ownStars = setOfNotNull(star),
                        polarity = nextPolarity,
                    )
                }
            }
        }

        private fun argumentPart(
            part: AlignedPart,
            target: KaClassType,
            index: Int,
            polarity: Variance,
        ): ArgumentPart? {
            val covered = part.covered.forChild(index)
            val source = part.source as? KaClassType
            val bounds = source?.let { types.projectionBounds(it, index).map(::contravariantCapturedLower) }
            val isInToOut = source != null && isContravariantToCovariant(
                source = source,
                sourceIndex = index,
                target = target,
                targetIndex = index,
                polarity = polarity,
            )
            val isMutableRoot = bounds?.any(types::isMutableCollection) == true
            val effective = when {
                !isInToOut -> {
                    covered
                }

                covered.contains(emptyList()) && isMutableRoot -> {
                    CoveredPositions.ROOT
                }

                else -> {
                    CoveredPositions.EMPTY
                }
            }
            return if (effective.isEmpty || bounds == null) null else ArgumentPart(part, bounds, effective)
        }

        private fun sameBounds(child: ArgumentPart): CoveredPositions =
            if (child.bounds.any(types::isMutableCollection)) {
                child.covered
            } else {
                child.covered.without(setOf(emptyList()))
            }
    }

    // One type argument of a part, with every bound it can have.
    private data class ArgumentPart(val owner: AlignedPart, val bounds: List<KaType>, val covered: CoveredPositions)

    // Callback inputs can narrow and outputs can widen. Match through the declared supertype in the appropriate
    // direction before comparing nested positions, with cycle detection, budget, and conjunct filtering.
    @Suppress("AvoidMutableCollections", "AvoidVarsExceptWithDelegate")
    private inner class ExactAligner {
        private val inProgress = mutableSetOf<ExactKey>()
        private var budget = MAX_COVERAGE_PATHS

        fun align(
            source: KaType,
            target: KaType,
            paths: List<List<Int>>,
            polarity: Variance = Variance.OUT_VARIANCE,
        ): List<List<Int>> {
            if (paths.isEmpty()) return emptyList()
            val sources = alignedContainers(source)
            val targets = alignedContainers(target)
            return when {
                sources.isEmpty() || targets.isEmpty() -> {
                    alignUnstructured(source = source, target = target, paths = paths)
                }

                source == target -> {
                    filterAtRoot(listOf(source), paths)
                }

                targets.size > 1 -> {
                    val aligned = targets.map { view ->
                        CoveredPositions(
                            exact = alignToView(
                                sources = sources,
                                target = view,
                                paths = paths,
                                polarity = polarity,
                            ).toSet(),
                        )
                    }
                    mergeConjuncts(
                        conjuncts = targets,
                        aligned = aligned,
                        expandedCaptured = setOfNotNull(target.unwrap() as? KaCapturedType),
                    ).exact.toList()
                }

                else -> {
                    val view = targets.firstOrNull()
                    if (view == null) {
                        emptyList()
                    } else {
                        alignToView(sources = sources, target = view, paths = paths, polarity = polarity)
                    }
                }
            }
        }

        private fun alignUnstructured(source: KaType, target: KaType, paths: List<List<Int>>): List<List<Int>> = when {
            source == target -> filterAtRoot(listOf(source), paths)
            types.isMutableCollection(source) && types.isMutableCollection(target) -> paths.filter { it.isEmpty() }
            else -> emptyList()
        }

        private fun alignToView(
            sources: List<KaClassType>,
            target: KaClassType,
            paths: List<List<Int>>,
            polarity: Variance,
        ): List<List<Int>> = sources.flatMap { sourceClass ->
            alignClasses(source = sourceClass, target = target, paths = paths, polarity = polarity)
        }.distinct()

        private fun alignClasses(
            source: KaClassType,
            target: KaClassType,
            paths: List<List<Int>>,
            polarity: Variance,
        ): List<List<Int>> {
            val key = ExactKey(source = source, target = target, paths = paths, polarity = polarity)
            return if (key in inProgress || budget <= 0) {
                emptyList()
            } else {
                budget--
                inProgress.add(key)
                val result = alignClassPositions(source = source, target = target, paths = paths, polarity = polarity)
                inProgress.remove(key)
                result
            }
        }

        private fun alignClassPositions(
            source: KaClassType,
            target: KaClassType,
            paths: List<List<Int>>,
            polarity: Variance,
        ): List<List<Int>> {
            if (source.classId == target.classId) {
                return alignSameClassifier(source = source, target = target, paths = paths, polarity = polarity)
            }
            val projected = projectPositions(source = source, target = target, paths = paths, polarity = polarity)
            val nested = paths.filter { path ->
                path.isNotEmpty() && typesAtPath(source, path).any(types::isMutableCollection)
            }
            return if (nested.isEmpty() || projected.any { it.isNotEmpty() }) {
                projected
            } else {
                fallbackSingleMatch(source = source, target = target, paths = paths, nested = nested) ?: projected
            }
        }

        // A narrowed input may also reorder arguments inside a contravariant parent. Reuse the semantic exposure
        // check when only one nested position can match and no uninspected bound could.
        private fun fallbackSingleMatch(
            source: KaClassType,
            target: KaClassType,
            paths: List<List<Int>>,
            nested: List<List<Int>>,
        ): List<List<Int>>? {
            val single = if (types.hasUninspectedMutableBound(target)) {
                null
            } else {
                val collected = types.mutableArgumentsChecked(target, limit = 2)
                if (collected.isBudgetExhausted) null else collected.positions.singleOrNull()
            }
            val isMatch = single != null &&
                nested.any { types.exposesMutable(written = source, exposed = target, path = it) }
            return if (isMatch) {
                val root = if (emptyList<Int>() in paths && types.isMutableCollection(source)) {
                    listOf(emptyList<Int>())
                } else {
                    emptyList()
                }
                root + listOf(single.indices)
            } else {
                null
            }
        }

        private fun alignSameClassifier(
            source: KaClassType,
            target: KaClassType,
            paths: List<List<Int>>,
            polarity: Variance = Variance.OUT_VARIANCE,
        ): List<List<Int>> = buildList {
            if (emptyList<Int>() in paths && types.isMutableCollection(source)) add(emptyList())
            val byIndex = paths.filter { it.isNotEmpty() }.groupBy({ it.firstOrNull() }, { it.drop(1) })
            byIndex.forEach { (index, suffixes) ->
                if (index != null) {
                    alignClassifierIndex(
                        source = source,
                        target = target,
                        index = index,
                        suffixes = suffixes,
                        polarity = polarity,
                    ).mapTo(this) { listOf(index) + it }
                }
            }
        }

        private fun alignClassifierIndex(
            source: KaClassType,
            target: KaClassType,
            index: Int,
            suffixes: List<List<Int>>,
            polarity: Variance,
        ): List<List<Int>> {
            val nextPolarity = combineVariance(outer = polarity, step = stepVariance(source, index))
            val sourceBounds = types.projectionBounds(source, index).map(::contravariantCapturedLower)
            val targetBounds = types.projectionBounds(target, index).map(::contravariantCapturedLower)
            val targetProjection = target.allTypeArguments.getOrNull(index)
            val targetStar = if (targetProjection is KaStarTypeProjection) {
                types.templateParameter(target, index)
            } else {
                null
            }
            val isInToOut = isContravariantToCovariant(
                source = source,
                sourceIndex = index,
                target = target,
                targetIndex = index,
                polarity = polarity,
            )
            val isMutableRoot = sourceBounds.any(types::isMutableCollection)
            val effectiveSuffixes = when {
                !isInToOut -> {
                    suffixes
                }

                emptyList<Int>() in suffixes && isMutableRoot -> {
                    listOf(emptyList())
                }

                else -> {
                    emptyList()
                }
            }
            return alignBounds(
                sourceBounds = sourceBounds,
                targetBounds = targetBounds,
                suffixes = effectiveSuffixes,
                targetStar = targetStar,
                polarity = nextPolarity,
            )
        }

        private fun alignBounds(
            sourceBounds: List<KaType>,
            targetBounds: List<KaType>,
            suffixes: List<List<Int>>,
            targetStar: KaTypeParameterSymbol? = null,
            polarity: Variance = Variance.OUT_VARIANCE,
        ): List<List<Int>> = when {
            sourceBounds.isEmpty() || targetBounds.isEmpty() -> {
                emptyList()
            }

            sourceBounds == targetBounds -> {
                filterAtRoot(sourceBounds, suffixes)
            }

            targetBounds.size > 1 -> {
                val aligned = targetBounds.map { tgt ->
                    val exact = sourceBounds.flatMap { src ->
                        align(source = src, target = tgt, paths = suffixes, polarity = polarity)
                    }.toSet()
                    CoveredPositions(exact = exact)
                }
                mergeConjuncts(
                    conjuncts = targetBounds,
                    aligned = aligned,
                    ownStars = setOfNotNull(targetStar),
                ).exact.toList()
            }

            else -> {
                val tgt = targetBounds.firstOrNull()
                if (tgt == null) {
                    emptyList()
                } else {
                    sourceBounds.flatMap { src ->
                        align(source = src, target = tgt, paths = suffixes, polarity = polarity)
                    }.distinct()
                }
            }
        }

        private fun filterAtRoot(sourceBounds: List<KaType>, suffixes: List<List<Int>>): List<List<Int>> =
            if (emptyList<Int>() !in suffixes || sourceBounds.any(types::isMutableCollection)) {
                suffixes
            } else {
                suffixes.filter { it.isNotEmpty() }
            }

        private fun projectPositions(
            source: KaClassType,
            target: KaClassType,
            paths: List<List<Int>>,
            polarity: Variance,
        ): List<List<Int>> {
            val wider = types.supertypeWithClassifier(source, target.classId)
            return if (wider != null) {
                alignSameClassifier(
                    source = wider,
                    target = target,
                    paths = widenClassPaths(source = source, wider = wider, paths = paths, polarity = polarity),
                    polarity = polarity,
                )
            } else {
                projectNarrowedPositions(source = source, target = target, paths = paths, polarity = polarity)
            }
        }

        private fun widenClassPaths(
            source: KaClassType,
            wider: KaClassType,
            paths: List<List<Int>>,
            polarity: Variance,
        ): List<List<Int>> = buildList {
            if (emptyList<Int>() in paths && types.isMutableCollection(source)) add(emptyList())
            paths.forEach { path ->
                val index = path.firstOrNull()
                if (index != null) {
                    val suffix = path.drop(1)
                    val isRootMutable = suffix.isEmpty() &&
                        types.projectionBounds(source, index)
                            .map(::contravariantCapturedLower)
                            .any(types::isMutableCollection)
                    types.widenedArgumentPaths(source, wider.classId, index).forEach { prefix ->
                        val isInToOut = isWidenedInToOut(
                            source = source,
                            sourceIndex = index,
                            wider = wider,
                            widerPath = prefix,
                            polarity = polarity,
                        )
                        if (!isInToOut) {
                            add(prefix + suffix)
                        } else if (isRootMutable && typesAtPath(wider, prefix).any(types::isMutableCollection)) {
                            add(prefix)
                        }
                    }
                }
            }
        }

        private fun projectNarrowedPositions(
            source: KaClassType,
            target: KaClassType,
            paths: List<List<Int>>,
            polarity: Variance,
        ): List<List<Int>> {
            val widerTarget = types.supertypeWithClassifier(target, source.classId) ?: return emptyList()
            val onWider = if (source == widerTarget) {
                paths
            } else {
                alignSameClassifier(source = source, target = widerTarget, paths = paths, polarity = polarity)
            }
            return projectFromWider(widerTarget = widerTarget, target = target, paths = onWider, polarity = polarity)
        }

        fun projectFromWider(
            widerTarget: KaClassType,
            target: KaClassType,
            paths: List<List<Int>>,
            polarity: Variance = Variance.OUT_VARIANCE,
        ): List<List<Int>> = buildList {
            if (emptyList<Int>() in paths && types.isMutableCollection(widerTarget)) add(emptyList())
            target.allTypeArguments.indices.forEach { index ->
                val targetBounds = types.projectionBounds(target, index).map(::contravariantCapturedLower)
                val targetStar = if (target.allTypeArguments.getOrNull(index) is KaStarTypeProjection) {
                    types.templateParameter(target, index)
                } else {
                    null
                }
                val nextPolarity = combineVariance(outer = polarity, step = stepVariance(target, index))
                types.widenedArgumentPaths(target, widerTarget.classId, index).forEach { prefix ->
                    val suffixes = paths.filter { it.startsWithPrefix(prefix) }.map { it.drop(prefix.size) }
                    if (suffixes.isNotEmpty()) {
                        val sourceBounds = typesAtPath(widerTarget, prefix).map(::contravariantCapturedLower)
                        alignBounds(
                            sourceBounds = sourceBounds,
                            targetBounds = targetBounds,
                            suffixes = suffixes,
                            targetStar = targetStar,
                            polarity = nextPolarity,
                        ).mapTo(this) { listOf(index) + it }
                    }
                }
            }
        }
    }

    // Equal types share coordinates, so a prefix carries over unchanged. Otherwise expand through the classifier
    // mapping with memoization, cycle detection, and a hard cap on both expanded nodes and materialized entries so
    // DAGs cannot blow up memory. Target positions with no source counterpart stay uncovered, and past the budget
    // remaining coverage is dropped, so worst case is a duplicate finding rather than a missed one. All prefixes share
    // the budget and the memo, but each is left enough of the budget to align on its own. The memo keeps no result that
    // a cycle or the budget cut short.
    @Suppress("AvoidMutableCollections", "AvoidVarsExceptWithDelegate")
    private inner class SubtreeAligner(private val exactAligner: ExactAligner) {
        private var budget = MAX_COVERAGE_PATHS
        private var totalBudget = MAX_ALIGN_TOTAL_VISITS
        private val memo = mutableMapOf<SubtreeKey, CoveredPositions>()
        private val inProgress = mutableSetOf<SubtreeKey>()
        private var cuts = 0

        fun alignPrefix(
            source: KaType,
            target: KaType,
            prefix: Slice,
            polarity: Variance = Variance.OUT_VARIANCE,
        ): CoveredPositions {
            budget = minOf(a = totalBudget, b = maxOf(a = budget, b = MAX_MUTABLE_POSITIONS))
            return alignPath(source = source, target = target, slice = prefix, polarity = polarity)
        }

        private fun alignPath(
            source: KaType,
            target: KaType,
            slice: Slice,
            polarity: Variance = Variance.OUT_VARIANCE,
        ): CoveredPositions = when {
            emptyList<Int>() in slice.excluded -> {
                CoveredPositions.EMPTY
            }

            source == target -> {
                CoveredPositions(prefixes = listOf(rootSafe(source, slice)))
            }

            else -> {
                val key = SubtreeKey(source = source, target = target, slice = slice, polarity = polarity)
                memo[key] ?: expandMemoized(key)
            }
        }

        private fun rootSafe(source: KaType, slice: Slice): Slice =
            if (slice.path.isEmpty() && emptyList<Int>() !in slice.holes && !types.isMutableCollection(source)) {
                slice.copy(holes = slice.holes + listOf(emptyList()))
            } else {
                slice
            }

        private fun expandMemoized(key: SubtreeKey): CoveredPositions =
            if (key in inProgress || budget <= 0 || totalBudget <= 0) {
                cuts++
                CoveredPositions.EMPTY
            } else {
                budget--
                totalBudget--
                inProgress.add(key)
                val cutsBefore = cuts
                val expanded = expandKey(key)
                inProgress.remove(key)
                if (cuts == cutsBefore) memo[key] = expanded
                expanded
            }

        private fun expandKey(key: SubtreeKey): CoveredPositions {
            val isRootEligible = key.slice.path.isEmpty() && emptyList<Int>() !in key.slice.holes
            val sources = alignedContainers(key.source)
            val targets = alignedContainers(key.target)
            return if (sources.isEmpty() || targets.isEmpty()) {
                val isRootMutable = isRootEligible &&
                    types.isMutableCollection(key.source) &&
                    types.isMutableCollection(key.target)
                if (isRootMutable) CoveredPositions.ROOT else CoveredPositions.EMPTY
            } else {
                val children = targets.map { target ->
                    CoveredPositions.merge(
                        sources.map { sourceClass ->
                            alignClassSubtree(
                                source = sourceClass,
                                target = target,
                                slice = key.slice,
                                isRootEligible = isRootEligible,
                                polarity = key.polarity,
                            )
                        },
                    )
                }
                mergeConjuncts(
                    conjuncts = targets,
                    aligned = children,
                    expandedCaptured = setOfNotNull(key.target.unwrap() as? KaCapturedType),
                )
            }
        }

        private fun alignClassSubtree(
            source: KaClassType,
            target: KaClassType,
            slice: Slice,
            isRootEligible: Boolean,
            polarity: Variance,
        ): CoveredPositions {
            val isSame = source.classId == target.classId
            val isWidening = !isSame && types.supertypeWithClassifier(source, target.classId) != null
            val isNarrowing = !isSame && !isWidening && types.supertypeWithClassifier(target, source.classId) != null
            val isRelated = isSame || isWidening || isNarrowing
            val isBothMutable = types.isMutableCollection(source) && types.isMutableCollection(target)
            val own = if (isRootEligible && isRelated && isBothMutable) {
                CoveredPositions.ROOT
            } else {
                CoveredPositions.EMPTY
            }
            val nested = when {
                isSame -> {
                    alignSameClassifierSubtree(
                        source = source,
                        target = target,
                        slice = slice,
                        polarity = polarity,
                    )
                }

                isWidening -> {
                    alignWidenedSubtree(source = source, target = target, slice = slice, polarity = polarity)
                }

                isNarrowing -> {
                    alignNarrowedSubtree(source = source, target = target, slice = slice, polarity = polarity)
                }

                else -> {
                    CoveredPositions.EMPTY
                }
            }
            return CoveredPositions.merge(listOf(own, nested))
        }

        private fun alignSameClassifierSubtree(
            source: KaClassType,
            target: KaClassType,
            slice: Slice,
            polarity: Variance,
        ): CoveredPositions {
            val indices = childIndices(source, slice)
            val parts = indices.mapNotNull { index ->
                slice.child(index)?.let { child ->
                    val isInToOut = isContravariantToCovariant(
                        source = source,
                        sourceIndex = index,
                        target = target,
                        targetIndex = index,
                        polarity = polarity,
                    )
                    alignProjectionStep(
                        step = ProjectionStep(
                            sourceOwner = source,
                            sourceIndex = index,
                            target = target,
                            targetPath = listOf(index),
                            isInToOut = isInToOut,
                        ),
                        slice = child,
                        polarity = polarity,
                    )
                }
            }
            return CoveredPositions.merge(parts)
        }

        private fun alignWidenedSubtree(
            source: KaClassType,
            target: KaClassType,
            slice: Slice,
            polarity: Variance,
        ): CoveredPositions {
            val wider = types.supertypeWithClassifier(source, target.classId) ?: return CoveredPositions.EMPTY
            val parts = childIndices(source, slice).flatMap { index ->
                val child = slice.child(index)
                if (child == null) {
                    emptyList()
                } else {
                    types.widenedArgumentPaths(source, target.classId, index).map { widerPath ->
                        val isInToOut = isWidenedInToOut(
                            source = source,
                            sourceIndex = index,
                            wider = wider,
                            widerPath = widerPath,
                            polarity = polarity,
                        )
                        alignProjectionStep(
                            step = ProjectionStep(
                                sourceOwner = source,
                                sourceIndex = index,
                                target = wider,
                                targetPath = widerPath,
                                isInToOut = isInToOut,
                            ),
                            slice = child,
                            polarity = polarity,
                        )
                    }
                }
            }
            val onWider = CoveredPositions.merge(parts)
            return if (wider == target || onWider.isEmpty) {
                onWider
            } else {
                alignCoveredBetween(source = wider, target = target, covered = onWider, polarity = polarity)
            }
        }

        private fun alignCoveredBetween(
            source: KaClassType,
            target: KaClassType,
            covered: CoveredPositions,
            polarity: Variance,
        ): CoveredPositions {
            val exact = exactAligner.align(
                source = source,
                target = target,
                paths = covered.exact.toList(),
                polarity = polarity,
            ).toSet()
            val prefixes = covered.prefixes.map {
                alignPath(source = source, target = target, slice = it, polarity = polarity)
            }
            return CoveredPositions.merge(listOf(CoveredPositions(exact = exact)) + prefixes)
        }

        private fun childIndices(source: KaClassType, slice: Slice): List<Int> =
            (slice.path.firstOrNull()?.let(::listOf) ?: source.allTypeArguments.indices.toList())
                .filter { it in source.allTypeArguments.indices }

        private fun alignNarrowedSubtree(
            source: KaClassType,
            target: KaClassType,
            slice: Slice,
            polarity: Variance,
        ): CoveredPositions {
            val widerTarget = types.supertypeWithClassifier(target, source.classId) ?: return CoveredPositions.EMPTY
            val onWider = if (source == widerTarget) {
                CoveredPositions(prefixes = listOf(slice))
            } else {
                alignPath(source = source, target = widerTarget, slice = slice, polarity = polarity)
            }
            return if (onWider.isEmpty) {
                CoveredPositions.EMPTY
            } else {
                val exactPart = if (onWider.exact.isEmpty()) {
                    CoveredPositions.EMPTY
                } else {
                    CoveredPositions(
                        exact = exactAligner.projectFromWider(
                            widerTarget = widerTarget,
                            target = target,
                            paths = onWider.exact.toList(),
                            polarity = polarity,
                        ).toSet(),
                    )
                }
                val prefixParts = onWider.prefixes.flatMap { widerSlice ->
                    projectNarrowedSlice(
                        widerTarget = widerTarget,
                        target = target,
                        slice = widerSlice,
                        polarity = polarity,
                    )
                }
                CoveredPositions.merge(listOf(exactPart) + prefixParts)
            }
        }

        private fun projectNarrowedSlice(
            widerTarget: KaClassType,
            target: KaClassType,
            slice: Slice,
            polarity: Variance,
        ): List<CoveredPositions> = target.allTypeArguments.indices.flatMap { targetIndex ->
            types.widenedArgumentPaths(target, widerTarget.classId, targetIndex).mapNotNull { sourcePrefix ->
                alignNarrowedMatch(
                    source = widerTarget,
                    target = target,
                    targetIndex = targetIndex,
                    sourcePrefix = sourcePrefix,
                    slice = slice,
                    polarity = polarity,
                )
            }
        }

        @Suppress("LongParameterList")
        private fun alignNarrowedMatch(
            source: KaClassType,
            target: KaClassType,
            targetIndex: Int,
            sourcePrefix: List<Int>,
            slice: Slice,
            polarity: Variance,
        ): CoveredPositions? {
            val sourceIndex = sourcePrefix.lastOrNull()
            val child = sourceIndex?.let { sliceForNarrowing(slice = slice, sourcePrefix = sourcePrefix) }
            return if (sourceIndex == null || child == null) {
                null
            } else {
                val sourceOwners = typesAtPath(source, sourcePrefix.dropLast(1)).flatMap { alignedContainers(it) }
                val parts = sourceOwners.map { owner ->
                    val isInToOut = isContravariantToCovariant(
                        source = owner,
                        sourceIndex = sourceIndex,
                        target = target,
                        targetIndex = targetIndex,
                        polarity = polarity,
                    )
                    alignProjectionStep(
                        step = ProjectionStep(
                            sourceOwner = owner,
                            sourceIndex = sourceIndex,
                            target = target,
                            targetPath = listOf(targetIndex),
                            isInToOut = isInToOut,
                        ),
                        slice = child,
                        polarity = polarity,
                    )
                }
                CoveredPositions.merge(parts)
            }
        }

        private fun alignProjectionStep(
            step: ProjectionStep,
            slice: Slice,
            polarity: Variance = Variance.OUT_VARIANCE,
        ): CoveredPositions {
            val nextPolarity = combineVariance(
                outer = polarity,
                step = stepVariance(step.sourceOwner, step.sourceIndex),
            )
            val sourceArg = step.sourceOwner.argumentType(step.sourceIndex)?.let(::contravariantCapturedLower)
            val targetProjection = targetProjectionAt(step.target, step.targetPath)
            val targetArg = typesAtPath(step.target, step.targetPath).singleOrNull()
                ?.takeIf { targetProjection !is KaStarTypeProjection }
                ?.let(::contravariantCapturedLower)
            val result = when {
                step.isInToOut -> {
                    alignContravariantRoot(sourceArg = sourceArg, step = step, slice = slice)
                }

                sourceArg != null && targetArg != null -> {
                    alignPath(source = sourceArg, target = targetArg, slice = slice, polarity = nextPolarity)
                }

                sourceArg == null && targetArg == null -> {
                    alignStarToStar(step = step, slice = slice)
                }

                sourceArg == null && targetArg != null -> {
                    alignStarToConcrete(step = step, targetArg = targetArg, slice = slice)
                }

                sourceArg != null -> {
                    alignConcreteToStar(sourceArg = sourceArg, step = step, slice = slice)
                }

                else -> {
                    CoveredPositions.EMPTY
                }
            }
            return result.prepend(step.targetPath)
        }

        private fun alignContravariantRoot(sourceArg: KaType?, step: ProjectionStep, slice: Slice): CoveredPositions {
            val isSourceMutable = slice.isRootCovered() && sourceArg != null && types.isMutableCollection(sourceArg)
            val isTargetMutable = isSourceMutable &&
                typesAtPath(step.target, step.targetPath).any(types::isMutableCollection)
            return if (isTargetMutable) CoveredPositions.ROOT else CoveredPositions.EMPTY
        }

        private fun alignStarToStar(step: ProjectionStep, slice: Slice): CoveredPositions {
            val sourceBounds = types.starArgumentBounds(step.sourceOwner, step.sourceIndex)
            val targetBounds = starBoundsAt(step.target, step.targetPath)
            val singleSource = sourceBounds.singleOrNull()
            val singleTarget = targetBounds.singleOrNull()
            return when {
                sourceBounds.isEmpty() || targetBounds.isEmpty() -> {
                    CoveredPositions.EMPTY
                }

                targetBounds.all { it in sourceBounds || isCleanBound(it) } -> {
                    CoveredPositions(prefixes = listOf(slice))
                }

                singleSource != null && singleTarget != null -> {
                    alignPath(source = singleSource, target = singleTarget, slice = slice)
                }

                else -> {
                    CoveredPositions.EMPTY
                }
            }
        }

        private fun alignStarToConcrete(step: ProjectionStep, targetArg: KaType, slice: Slice): CoveredPositions {
            val sourceBounds = types.starArgumentBounds(step.sourceOwner, step.sourceIndex)
            return CoveredPositions.merge(
                sourceBounds.map { bound -> alignPath(source = bound, target = targetArg, slice = slice) },
            )
        }

        private fun alignConcreteToStar(sourceArg: KaType, step: ProjectionStep, slice: Slice): CoveredPositions {
            val targetBounds = starBoundsAt(step.target, step.targetPath)
            return if (targetBounds.isEmpty()) {
                CoveredPositions.EMPTY
            } else {
                val aligned = targetBounds.map { bound ->
                    alignPath(source = sourceArg, target = bound, slice = slice)
                }
                mergeConjuncts(
                    conjuncts = targetBounds,
                    aligned = aligned,
                    ownStars = starParamsAt(step.target, step.targetPath),
                )
            }
        }

        private fun starParamsAt(target: KaClassType, path: List<Int>): Set<KaTypeParameterSymbol> {
            val targetIndex = path.lastOrNull() ?: return emptySet()
            val parents = typesAtPath(target, path.dropLast(1)).flatMap { alignedContainers(it) }
            return parents.mapNotNull { parent ->
                if (parent.allTypeArguments.getOrNull(targetIndex) is KaStarTypeProjection) {
                    types.templateParameter(parent, targetIndex)
                } else {
                    null
                }
            }.toSet()
        }

        private fun isCleanBound(bound: KaType): Boolean = !types.isMutableCollection(bound) &&
            types.mutableArgumentsChecked(bound, limit = 1).let { it.positions.isEmpty() && !it.isBudgetExhausted } &&
            !types.hasUninspectedMutableBound(bound)

        private fun starBoundsAt(target: KaClassType, path: List<Int>): List<KaType> {
            val targetIndex = path.lastOrNull() ?: return emptyList()
            val parents = typesAtPath(target, path.dropLast(1)).flatMap { alignedContainers(it) }
            val withArg = parents.filter { it.allTypeArguments.getOrNull(targetIndex) != null }
            return if (withArg.isNotEmpty() &&
                withArg.all { it.allTypeArguments.getOrNull(targetIndex) is KaStarTypeProjection }
            ) {
                withArg.flatMap { types.starArgumentBounds(it, targetIndex) }.distinct()
            } else {
                emptyList()
            }
        }

        private fun targetProjectionAt(target: KaClassType, path: List<Int>): KaTypeProjection? =
            path.lastOrNull()?.let { targetIndex ->
                typesAtPath(target, path.dropLast(1))
                    .flatMap { alignedContainers(it) }
                    .firstNotNullOfOrNull { it.allTypeArguments.getOrNull(targetIndex) }
            }

        private fun sliceForNarrowing(slice: Slice, sourcePrefix: List<Int>): Slice? = when {
            sourcePrefix.startsWithPrefix(slice.path) -> {
                val rel = sourcePrefix.drop(slice.path.size)
                if (slice.excluded.any { rel.startsWithPrefix(it) }) {
                    null
                } else {
                    rel.fold(slice.copy(path = emptyList())) { below, index ->
                        below.copy(excluded = below.excluded.below(index), holes = below.holes.below(index))
                    }
                }
            }

            slice.path.startsWithPrefix(sourcePrefix) -> {
                slice.copy(path = slice.path.drop(sourcePrefix.size))
            }

            else -> {
                null
            }
        }
    }

    private data class ExactKey(
        val source: KaClassType,
        val target: KaClassType,
        val paths: List<List<Int>>,
        val polarity: Variance,
    )

    private data class ProjectionStep(
        val sourceOwner: KaClassType,
        val sourceIndex: Int,
        val target: KaClassType,
        val targetPath: List<Int>,
        val isInToOut: Boolean,
    )

    private data class SubtreeKey(val source: KaType, val target: KaType, val slice: Slice, val polarity: Variance)

    private data class JointKey(
        val parts: List<Pair<KaType, CoveredPositions>>,
        val target: KaType,
        val expandedStars: Set<KaTypeParameterSymbol>,
        val polarity: Variance,
    )
}

private fun KaTypeProjection.isContravariantOrCaptured(): Boolean =
    isContravariant || (type?.unwrap() as? KaCapturedType)?.run { projection.isContravariant } == true

// An `in Y`, or an invariant captured `in Y`, which approximates to one. An `out` or `*` reads the upper bound
// instead, whatever it holds.
private fun KaTypeProjection.keepsLowerBound(): Boolean = !isCovariantOrStar && isContravariantOrCaptured()

private fun Slice.isRootCovered(): Boolean =
    path.isEmpty() && emptyList<Int>() !in excluded && emptyList<Int>() !in holes

private val WHOLE_SLICE = CoveredPositions.Prefix(emptyList())

private const val MAX_ALIGN_TOTAL_VISITS = MAX_COVERAGE_PATHS * 8

private const val MAX_PATH_TYPE_VISITS = MAX_COVERAGE_PATHS * 4
