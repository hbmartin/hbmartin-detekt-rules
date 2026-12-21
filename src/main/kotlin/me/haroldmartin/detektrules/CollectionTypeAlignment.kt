@file:OptIn(KaExperimentalApi::class)
@file:Suppress("TooManyFunctions")

package me.haroldmartin.detektrules

import org.jetbrains.kotlin.analysis.api.KaExperimentalApi
import org.jetbrains.kotlin.analysis.api.symbols.KaTypeParameterSymbol
import org.jetbrains.kotlin.analysis.api.types.KaCapturedType
import org.jetbrains.kotlin.analysis.api.types.KaClassType
import org.jetbrains.kotlin.analysis.api.types.KaDefinitelyNotNullType
import org.jetbrains.kotlin.analysis.api.types.KaFlexibleType
import org.jetbrains.kotlin.analysis.api.types.KaStarTypeProjection
import org.jetbrains.kotlin.analysis.api.types.KaType
import org.jetbrains.kotlin.analysis.api.types.KaTypeParameterType
import org.jetbrains.kotlin.analysis.api.types.KaTypeProjection
import org.jetbrains.kotlin.name.ClassId

// A prefix relative to one pair of types during alignment.
private typealias Slice = CoveredPositions.Prefix

// Aligns covered exact paths and capped implicit prefixes across subtype, supertype, star, and intersection views.
internal class CollectionTypeAlignment(private val types: CollectionTypes) {
    // Callback inputs can narrow and outputs can widen. Match through the declared
    // supertype in the appropriate direction before comparing nested positions.
    fun alignPositions(source: KaType?, target: KaType?, paths: List<List<Int>>): List<List<Int>> {
        if (paths.isEmpty() || source == null || target == null) return paths
        val sources = alignedContainers(source)
        val targets = alignedContainers(target)
        return if (sources.isEmpty() || targets.isEmpty()) {
            if (source == target) paths else paths.filter { it.isEmpty() }
        } else {
            sources.flatMap { sourceClass ->
                targets.flatMap { targetClass ->
                    alignClassPositions(source = sourceClass, target = targetClass, paths = paths)
                }
            }.distinct()
        }
    }

    fun alignCovered(source: KaType?, target: KaType?, covered: CoveredPositions): CoveredPositions {
        if (covered.isEmpty || source == null || target == null) return covered
        val aligner = SubtreeAligner()
        val targets = alignedContainers(target)
        val views = if (covered.prefixes.isEmpty() || source == target || targets.size <= 1) listOf(target) else targets
        val aligned = views.map { view ->
            val exact = alignPositions(source = source, target = view, paths = covered.exact.toList()).toSet()
            val prefixes = covered.prefixes.map { aligner.alignPrefix(source = source, target = view, prefix = it) }
            CoveredPositions.merge(listOf(CoveredPositions(exact = exact)) + prefixes)
        }
        return mergeConjuncts(views, aligned)
    }

    // The conjuncts of an intersection share coordinates, so a prefix aligned to one of them would also cover the
    // others. Leave out every position that another conjunct has and its own coverage does not reach. When there are
    // too many of those to list, drop the prefixes instead, since a missing one would hide a finding.
    private fun mergeConjuncts(conjuncts: List<KaType>, aligned: List<CoveredPositions>): CoveredPositions {
        if (conjuncts.size <= 1 || aligned.all { it.prefixes.isEmpty() }) return CoveredPositions.merge(aligned)
        val uncovered = conjuncts.zip(aligned) { conjunct, covered ->
            types.mutableArguments(conjunct, limit = MAX_COVERAGE_PATHS, covered = covered).map { it.indices }.toSet()
        }
        return CoveredPositions.merge(
            aligned.mapIndexed { index, covered ->
                val others = uncovered.filterIndexed { other, _ -> other != index }
                if (others.any { it.size >= MAX_COVERAGE_PATHS }) {
                    CoveredPositions(exact = covered.exact)
                } else {
                    covered.withHoles(others.flatten().toSet())
                }
            },
        )
    }

    fun alignToClassifier(source: KaType?, target: ClassId, covered: CoveredPositions): CoveredPositions {
        if (covered.isEmpty || source == null) return covered
        val exact = alignPathsToClassifier(source = source, target = target, paths = covered.exact.toList()).toSet()
        val aligner = SubtreeAligner()
        val pairs = alignedContainers(source).mapNotNull { container ->
            types.viewedAs(container, target)?.let { container to it }
        }
        val prefixes = pairs.flatMap { (sourceClass, targetClass) ->
            covered.prefixes.map { prefix ->
                aligner.alignPrefix(source = sourceClass, target = targetClass, prefix = prefix)
            }
        }
        return CoveredPositions.merge(listOf(CoveredPositions(exact = exact)) + prefixes)
    }

    // The type viewed as its supertype with the given classifier, or the type itself when it has that classifier.
    fun supertypeView(type: KaType?, classifier: ClassId): KaClassType? =
        type?.let { alignedContainers(it).firstNotNullOfOrNull { container -> types.viewedAs(container, classifier) } }

    fun projectCovered(input: KaType, covered: CoveredPositions, template: KaType): CoveredPositions {
        if (covered.isEmpty) return CoveredPositions.EMPTY
        val projector = PrefixProjector(template)
        val exact = buildSet { covered.exact.forEach { addAll(project(input, it, template)) } }
        val prefixes = covered.prefixes
            .asSequence()
            .flatMap { projector.project(input, it).asSequence() }
            .distinct()
            .take(MAX_COVERAGE_PATHS)
            .toList()
        return CoveredPositions.merge(listOf(CoveredPositions(exact = exact, prefixes = prefixes)))
    }

    // Covered paths follow expanded types, so expand each alias in the declared input before indexing its arguments.
    private tailrec fun project(input: KaType, path: List<Int>, template: KaType): List<List<Int>> = when (input) {
        is KaFlexibleType -> {
            project(input.lowerBound, path, template)
        }

        is KaDefinitelyNotNullType -> {
            project(input.original, path, template)
        }

        is KaTypeParameterType -> {
            types.pathsToBounded(template, input.symbol).paths.map { it + path }
        }

        else -> {
            val next = path.firstOrNull()?.let { (types.expand(input) as? KaClassType)?.argumentType(it) }
            if (next == null) emptyList() else project(next, path.drop(1), template)
        }
    }

    @Suppress("AvoidMutableCollections")
    private inner class PrefixProjector(private val template: KaType) {
        private val memo = mutableMapOf<Pair<KaType, CoveredPositions.Prefix>, List<CoveredPositions.Prefix>>()

        fun project(input: KaType, prefix: CoveredPositions.Prefix): List<CoveredPositions.Prefix> {
            val unwrapped = types.expand(input.unwrap())
            return memo.getOrPut(unwrapped to prefix) {
                when (unwrapped) {
                    is KaTypeParameterType -> {
                        types.pathsToBounded(template, unwrapped.symbol).paths.map { base ->
                            prefix.copy(path = base + prefix.path)
                        }
                    }

                    is KaClassType -> {
                        projectClass(unwrapped, prefix)
                    }

                    else -> {
                        emptyList()
                    }
                }
            }
        }

        private fun projectClass(type: KaClassType, prefix: CoveredPositions.Prefix): List<CoveredPositions.Prefix> {
            val nextIndex = prefix.path.firstOrNull()
            return if (nextIndex != null) {
                val next = type.argumentType(nextIndex)
                if (next == null) emptyList() else project(next, prefix.copy(path = prefix.path.drop(1)))
            } else {
                projectClassChildren(type, prefix)
            }
        }

        private fun projectClassChildren(
            type: KaClassType,
            prefix: CoveredPositions.Prefix,
        ): List<CoveredPositions.Prefix> = type.allTypeArguments
            .asSequence()
            .flatMapIndexed { index, argument ->
                val argType = argument.type
                val isExcluded = prefix.excluded.any { it.isEmpty() || it == listOf(index) }
                val child = CoveredPositions.Prefix(
                    path = emptyList(),
                    excluded = prefix.excluded.below(index),
                    holes = prefix.holes.below(index),
                )
                val projected = if (argType == null || isExcluded) emptyList() else project(argType, child)
                projected.asSequence()
            }
            .distinct()
            .take(MAX_COVERAGE_PATHS)
            .toList()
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
    ): List<KaType> {
        val index = path.firstOrNull() ?: return listOf(type)
        val rest = path.drop(1)
        return alignedContainers(type).flatMap { container ->
            val projection = container.allTypeArguments.getOrNull(index)
            val direct = projection?.type
            when {
                direct != null -> {
                    typesAtPath(type = direct, path = rest, expandedStars = expandedStars)
                }

                projection is KaStarTypeProjection -> {
                    expandStarAtPath(
                        container = container,
                        index = index,
                        rest = rest,
                        expandedStars = expandedStars,
                    )
                }

                else -> {
                    emptyList()
                }
            }
        }.distinct()
    }

    private fun expandStarAtPath(
        container: KaClassType,
        index: Int,
        rest: List<Int>,
        expandedStars: Set<KaTypeParameterSymbol>,
    ): List<KaType> {
        val starParam = types.templateParameter(container, index)
        return if (starParam == null || starParam in expandedStars) {
            emptyList()
        } else {
            val nextStars = expandedStars + starParam
            types.starArgumentBounds(container, index).flatMap { bound ->
                typesAtPath(type = bound, path = rest, expandedStars = nextStars)
            }
        }
    }

    private fun alignPathsToClassifier(source: KaType, target: ClassId, paths: List<List<Int>>): List<List<Int>> =
        alignedContainers(source).flatMap { sourceClass ->
            when {
                sourceClass.classId == target -> {
                    paths
                }

                types.supertypeWithClassifier(sourceClass, target) != null -> {
                    widenClassPaths(sourceClass, target, paths)
                }

                else -> {
                    emptyList()
                }
            }
        }.distinct()

    private fun alignClassPositions(
        source: KaClassType,
        target: KaClassType,
        paths: List<List<Int>>,
    ): List<List<Int>> {
        if (source.classId == target.classId) return alignSameClassifier(source, target, paths)
        val projected = projectPositions(source, target, paths)
        val nested = paths.filter { it.isNotEmpty() }
        return if (nested.isEmpty() || projected.any { it.isNotEmpty() }) {
            projected
        } else {
            // A narrowed input may also reorder arguments inside a contravariant parent. Reuse the semantic exposure
            // check when only one nested position can match and no uninspected type-parameter/captured bound could.
            val single = if (types.hasUninspectedMutableBound(target)) {
                null
            } else {
                types.mutableArguments(target, limit = 2).singleOrNull()
            }
            if (single != null && nested.any { types.exposesMutable(written = source, exposed = target, path = it) }) {
                paths.filter { it.isEmpty() } + listOf(single.indices)
            } else {
                projected
            }
        }
    }

    private fun alignSameClassifier(
        source: KaClassType,
        target: KaClassType,
        paths: List<List<Int>>,
    ): List<List<Int>> = paths.flatMap { path ->
        val index = path.firstOrNull()
        val suffix = path.drop(1)
        if (index == null || suffix.isEmpty()) {
            listOf(path)
        } else {
            alignSlotSuffix(source = source, target = target, index = index, suffix = suffix)
        }
    }

    private fun alignSlotSuffix(
        source: KaClassType,
        target: KaClassType,
        index: Int,
        suffix: List<Int>,
    ): List<List<Int>> {
        val sourceBounds = types.projectionBounds(source, index)
        val targetBounds = types.projectionBounds(target, index)
        val isTrivial = sourceBounds.isEmpty() || targetBounds.isEmpty() || sourceBounds == targetBounds
        return if (isTrivial) {
            listOf(listOf(index) + suffix)
        } else {
            sourceBounds.flatMap { src ->
                targetBounds.flatMap { tgt -> alignPositions(source = src, target = tgt, paths = listOf(suffix)) }
            }.map { listOf(index) + it }
        }
    }

    private fun projectPositions(source: KaClassType, target: KaClassType, paths: List<List<Int>>): List<List<Int>> {
        val wider = types.supertypeWithClassifier(source, target.classId)
        return if (wider != null) {
            alignSameClassifier(wider, target, widenClassPaths(source, target.classId, paths))
        } else {
            projectNarrowedPositions(source, target, paths)
        }
    }

    private fun widenClassPaths(source: KaClassType, target: ClassId, paths: List<List<Int>>): List<List<Int>> =
        buildList {
            if (emptyList<Int>() in paths) add(emptyList())
            paths.forEach { path ->
                val prefixes = path.firstOrNull()?.let { types.widenedArgumentPaths(source, target, it) }
                prefixes.orEmpty().mapTo(this) { prefix -> prefix + path.drop(1) }
            }
        }

    private fun projectNarrowedPositions(
        source: KaClassType,
        target: KaClassType,
        paths: List<List<Int>>,
    ): List<List<Int>> = buildList {
        if (emptyList<Int>() in paths) add(emptyList())
        target.allTypeArguments.indices.forEach { index ->
            val targetBounds = types.projectionBounds(target, index)
            types.widenedArgumentPaths(target, source.classId, index).forEach { prefix ->
                val sourceBounds = typesAtPath(source, prefix)
                paths.filter { it.startsWithPrefix(prefix) }.forEach { path ->
                    val suffix = path.drop(prefix.size)
                    val aligned = alignNarrowedSuffix(sourceBounds, targetBounds, suffix)
                    aligned.mapTo(this) { listOf(index) + it }
                }
            }
        }
    }

    private fun alignNarrowedSuffix(
        sourceBounds: List<KaType>,
        targetBounds: List<KaType>,
        suffix: List<Int>,
    ): List<List<Int>> = when {
        suffix.isEmpty() -> {
            listOf(suffix)
        }

        sourceBounds.isEmpty() || targetBounds.isEmpty() || sourceBounds == targetBounds -> {
            listOf(suffix)
        }

        else -> {
            sourceBounds.flatMap { src ->
                targetBounds.flatMap { tgt -> alignPositions(source = src, target = tgt, paths = listOf(suffix)) }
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
    private inner class SubtreeAligner {
        private var budget = MAX_COVERAGE_PATHS
        private val memo = mutableMapOf<SubtreeKey, CoveredPositions>()
        private val inProgress = mutableSetOf<SubtreeKey>()
        private var cuts = 0

        fun alignPrefix(source: KaType, target: KaType, prefix: Slice): CoveredPositions {
            budget = maxOf(a = budget, b = MAX_MUTABLE_POSITIONS)
            return alignPath(source = source, target = target, slice = prefix)
        }

        private fun alignPath(source: KaType, target: KaType, slice: Slice): CoveredPositions = when {
            emptyList<Int>() in slice.excluded -> {
                CoveredPositions.EMPTY
            }

            source == target -> {
                CoveredPositions(prefixes = listOf(slice))
            }

            else -> {
                val key = SubtreeKey(source = source, target = target, slice = slice)
                memo[key] ?: expandMemoized(key)
            }
        }

        private fun expandMemoized(key: SubtreeKey): CoveredPositions = if (key in inProgress || budget <= 0) {
            cuts++
            CoveredPositions.EMPTY
        } else {
            budget--
            inProgress.add(key)
            val cutsBefore = cuts
            val expanded = expandKey(key)
            inProgress.remove(key)
            if (cuts == cutsBefore) memo[key] = expanded
            expanded
        }

        private fun expandKey(key: SubtreeKey): CoveredPositions {
            val isRootMutable = key.slice.path.isEmpty() && emptyList<Int>() !in key.slice.holes &&
                types.isMutableCollection(key.source)
            val own = if (isRootMutable) CoveredPositions.ROOT else CoveredPositions.EMPTY
            val sources = alignedContainers(key.source)
            val targets = alignedContainers(key.target)
            val children = targets.map { target ->
                CoveredPositions.merge(
                    sources.map { alignClassSubtree(source = it, target = target, slice = key.slice) },
                )
            }
            return CoveredPositions.merge(listOf(own, mergeConjuncts(targets, children)))
        }

        private fun alignClassSubtree(source: KaClassType, target: KaClassType, slice: Slice): CoveredPositions = when {
            source.classId == target.classId -> {
                alignSameClassifierSubtree(
                    source = source,
                    target = target,
                    slice = slice,
                )
            }

            types.supertypeWithClassifier(source, target.classId) != null -> {
                alignWidenedSubtree(
                    source = source,
                    target = target,
                    slice = slice,
                )
            }

            types.supertypeWithClassifier(target, source.classId) != null -> {
                alignNarrowedSubtree(
                    source = source,
                    target = target,
                    slice = slice,
                )
            }

            else -> {
                CoveredPositions.EMPTY
            }
        }

        private fun alignSameClassifierSubtree(
            source: KaClassType,
            target: KaClassType,
            slice: Slice,
        ): CoveredPositions {
            val indices = slice.path.firstOrNull()?.let(::listOf) ?: source.allTypeArguments.indices.toList()
            val parts = indices.mapNotNull { index ->
                sliceForChild(slice, index)?.let { child ->
                    alignProjectionStep(
                        step = ProjectionStep(
                            sourceOwner = source,
                            sourceIndex = index,
                            target = target,
                            targetPath = listOf(index),
                        ),
                        slice = child,
                    )
                }
            }
            return CoveredPositions.merge(parts)
        }

        private fun alignWidenedSubtree(source: KaClassType, target: KaClassType, slice: Slice): CoveredPositions {
            val indices = slice.path.firstOrNull()?.let(::listOf) ?: source.allTypeArguments.indices.toList()
            val parts = indices.flatMap { index ->
                val child = sliceForChild(slice, index)
                if (child == null) {
                    emptyList()
                } else {
                    types.widenedArgumentPaths(source, target.classId, index).map { targetPath ->
                        alignProjectionStep(
                            step = ProjectionStep(
                                sourceOwner = source,
                                sourceIndex = index,
                                target = target,
                                targetPath = targetPath,
                            ),
                            slice = child,
                        )
                    }
                }
            }
            return CoveredPositions.merge(parts)
        }

        private fun alignNarrowedSubtree(source: KaClassType, target: KaClassType, slice: Slice): CoveredPositions {
            val parts = target.allTypeArguments.indices.flatMap { targetIndex ->
                types.widenedArgumentPaths(target, source.classId, targetIndex).mapNotNull { sourcePrefix ->
                    alignNarrowedMatch(
                        source = source,
                        target = target,
                        targetIndex = targetIndex,
                        sourcePrefix = sourcePrefix,
                        slice = slice,
                    )
                }
            }
            return CoveredPositions.merge(parts)
        }

        @Suppress("LongParameterList")
        private fun alignNarrowedMatch(
            source: KaClassType,
            target: KaClassType,
            targetIndex: Int,
            sourcePrefix: List<Int>,
            slice: Slice,
        ): CoveredPositions? {
            val sourceIndex = sourcePrefix.lastOrNull()
            val child = sourceIndex?.let { sliceForNarrowing(slice = slice, sourcePrefix = sourcePrefix) }
            return if (sourceIndex == null || child == null) {
                null
            } else {
                val sourceOwners = typesAtPath(source, sourcePrefix.dropLast(1)).flatMap { alignedContainers(it) }
                val parts = sourceOwners.map { owner ->
                    alignProjectionStep(
                        step = ProjectionStep(
                            sourceOwner = owner,
                            sourceIndex = sourceIndex,
                            target = target,
                            targetPath = listOf(targetIndex),
                        ),
                        slice = child,
                    )
                }
                CoveredPositions.merge(parts)
            }
        }

        private fun alignProjectionStep(step: ProjectionStep, slice: Slice): CoveredPositions {
            val sourceArg = step.sourceOwner.argumentType(step.sourceIndex)
            val targetArg = typesAtPath(step.target, step.targetPath).singleOrNull()?.takeIf {
                targetProjectionAt(step.target, step.targetPath) !is KaStarTypeProjection
            }
            val result = when {
                sourceArg != null && targetArg != null -> {
                    alignPath(source = sourceArg, target = targetArg, slice = slice)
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
            val single = targetBounds.filterNot(::isCleanBound).singleOrNull()
            return if (single != null) {
                alignPath(source = sourceArg, target = single, slice = slice)
            } else {
                CoveredPositions.EMPTY
            }
        }

        private fun isCleanBound(bound: KaType): Boolean =
            !types.isMutableCollection(bound) && types.mutableArguments(bound, limit = 1).isEmpty()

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

        private fun sliceForChild(slice: Slice, index: Int): Slice? = when {
            slice.path.isNotEmpty() -> {
                slice.copy(path = slice.path.drop(1))
            }

            listOf(index) in slice.excluded -> {
                null
            }

            else -> {
                slice.copy(excluded = slice.excluded.below(index), holes = slice.holes.below(index))
            }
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

    private data class ProjectionStep(
        val sourceOwner: KaClassType,
        val sourceIndex: Int,
        val target: KaClassType,
        val targetPath: List<Int>,
    )

    private data class SubtreeKey(val source: KaType, val target: KaType, val slice: Slice)
}
