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
        val exact = alignPositions(source = source, target = target, paths = covered.exact.toList()).toSet()
        val aligner = SubtreeAligner()
        val prefixes = covered.prefixes.map { aligner.alignPrefix(source = source, target = target, prefix = it) }
        return CoveredPositions.merge(listOf(CoveredPositions(exact = exact)) + prefixes)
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
            .take(MAX_MUTABLE_POSITIONS)
            .toList()
        return CoveredPositions.merge(listOf(CoveredPositions(exact = exact, prefixes = prefixes)))
    }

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
            val next = path.firstOrNull()?.let { (input as? KaClassType)?.argumentType(it) }
            if (next == null) emptyList() else project(next, path.drop(1), template)
        }
    }

    @Suppress("AvoidMutableCollections")
    private inner class PrefixProjector(private val template: KaType) {
        private val memo = mutableMapOf<Pair<KaType, CoveredPositions.Prefix>, List<CoveredPositions.Prefix>>()

        fun project(input: KaType, prefix: CoveredPositions.Prefix): List<CoveredPositions.Prefix> {
            val unwrapped = input.unwrap()
            return memo.getOrPut(unwrapped to prefix) {
                when (unwrapped) {
                    is KaTypeParameterType -> {
                        types.pathsToBounded(template, unwrapped.symbol).paths.map { base ->
                            CoveredPositions.Prefix(
                                path = base + prefix.path,
                                excluded = prefix.excluded,
                                isRootIncluded = prefix.isRootIncluded,
                            )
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
                val rest = CoveredPositions.Prefix(
                    path = prefix.path.drop(1),
                    excluded = prefix.excluded,
                    isRootIncluded = prefix.isRootIncluded,
                )
                if (next == null) emptyList() else project(next, rest)
            } else {
                projectClassChildren(type, prefix.excluded)
            }
        }

        private fun projectClassChildren(type: KaClassType, excluded: Set<List<Int>>): List<CoveredPositions.Prefix> =
            type.allTypeArguments
                .asSequence()
                .flatMapIndexed { index, argument ->
                    projectClassChild(argument.type, index, excluded).asSequence()
                }
                .distinct()
                .take(MAX_MUTABLE_POSITIONS)
                .toList()

        private fun projectClassChild(
            argType: KaType?,
            index: Int,
            excluded: Set<List<Int>>,
        ): List<CoveredPositions.Prefix> {
            val isExcluded = excluded.any { it.isEmpty() || it == listOf(index) }
            return if (argType == null || isExcluded) {
                emptyList()
            } else {
                val childExcluded = buildSet {
                    excluded.forEach { rule -> if (rule.firstOrNull() == index) add(rule.drop(1)) }
                }
                val child = CoveredPositions.Prefix(
                    path = emptyList(),
                    excluded = childExcluded,
                    isRootIncluded = true,
                )
                project(argType, child)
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
        skippedParams: Set<KaTypeParameterSymbol> = emptySet(),
        expandedStars: Set<KaTypeParameterSymbol> = emptySet(),
    ): List<KaType> {
        val index = path.firstOrNull() ?: return listOf(type)
        val rest = path.drop(1)
        return alignedContainers(type).flatMap { container ->
            val projection = container.allTypeArguments.getOrNull(index)
            val direct = projection?.type
            when {
                direct != null -> {
                    typesAtPath(
                        type = direct,
                        path = rest,
                        skippedParams = skippedParams,
                        expandedStars = expandedStars,
                    )
                }

                projection is KaStarTypeProjection -> {
                    expandStarAtPath(
                        container = container,
                        index = index,
                        rest = rest,
                        skippedParams = skippedParams,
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
        skippedParams: Set<KaTypeParameterSymbol>,
        expandedStars: Set<KaTypeParameterSymbol>,
    ): List<KaType> {
        val starParam = types.templateParameter(container, index)
        return if (starParam == null || starParam in expandedStars) {
            emptyList()
        } else {
            val nextStars = expandedStars + starParam
            types.starArgumentBounds(container, index, skippedParams).flatMap { bound ->
                typesAtPath(
                    type = bound,
                    path = rest,
                    skippedParams = skippedParams,
                    expandedStars = nextStars,
                )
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
    // remaining coverage is dropped, so worst case is a duplicate finding rather than a missed one.
    @Suppress("AvoidMutableCollections", "AvoidVarsExceptWithDelegate")
    private inner class SubtreeAligner {
        private var budget = MAX_MUTABLE_POSITIONS
        private val memo = mutableMapOf<SubtreeKey, CoveredPositions>()
        private val inProgress = mutableSetOf<SubtreeKey>()
        private var cycleDepth = 0

        fun alignPrefix(source: KaType, target: KaType, prefix: CoveredPositions.Prefix): CoveredPositions = alignPath(
            source = source,
            target = target,
            slice = ChildSlice(
                rest = prefix.path,
                excluded = prefix.excluded,
                isRootIncluded = prefix.isRootIncluded,
            ),
        )

        private fun alignPath(source: KaType, target: KaType, slice: ChildSlice): CoveredPositions = when {
            emptyList<Int>() in slice.excluded -> {
                CoveredPositions.EMPTY
            }

            source == target -> {
                prefixAt(slice)
            }

            else -> {
                val key = SubtreeKey(source = source, target = target, slice = slice)
                memo[key] ?: expandMemoized(key)
            }
        }

        private fun expandMemoized(key: SubtreeKey): CoveredPositions = when {
            key in inProgress -> {
                cycleDepth++
                CoveredPositions.EMPTY
            }

            budget <= 0 -> {
                CoveredPositions.EMPTY
            }

            else -> {
                budget--
                inProgress.add(key)
                val cyclesBefore = cycleDepth
                val expanded = expandKey(key)
                inProgress.remove(key)
                if (cycleDepth == cyclesBefore) memo[key] = expanded
                expanded
            }
        }

        private fun expandKey(key: SubtreeKey): CoveredPositions {
            val isRootMutable = key.slice.rest.isEmpty() && key.slice.isRootIncluded &&
                types.isMutableCollection(key.source)
            val own = if (isRootMutable) CoveredPositions.ROOT else CoveredPositions.EMPTY
            val targetContainers = alignedContainers(key.target)
            if (targetContainers.isEmpty()) return own
            val children = alignedContainers(key.source).flatMap { sourceClass ->
                targetContainers.map { targetClass ->
                    alignClassSubtree(
                        source = sourceClass,
                        target = targetClass,
                        allTargets = targetContainers,
                        slice = key.slice,
                    )
                }
            }
            return CoveredPositions.mergeCapped(listOf(own) + children)
        }

        private fun alignClassSubtree(
            source: KaClassType,
            target: KaClassType,
            allTargets: List<KaClassType>,
            slice: ChildSlice,
        ): CoveredPositions = when {
            source.classId == target.classId -> {
                alignSameClassifierSubtree(
                    source = source,
                    target = target,
                    allTargets = allTargets,
                    slice = slice,
                )
            }

            types.supertypeWithClassifier(source, target.classId) != null -> {
                alignWidenedSubtree(
                    source = source,
                    target = target,
                    allTargets = allTargets,
                    slice = slice,
                )
            }

            types.supertypeWithClassifier(target, source.classId) != null -> {
                alignNarrowedSubtree(
                    source = source,
                    target = target,
                    allTargets = allTargets,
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
            allTargets: List<KaClassType>,
            slice: ChildSlice,
        ): CoveredPositions {
            val indices = slice.rest.firstOrNull()?.let(::listOf) ?: source.allTypeArguments.indices.toList()
            val parts = indices.mapNotNull { index ->
                sliceForChild(slice, index)?.let { child ->
                    alignProjectionStep(
                        step = ProjectionStep(
                            sourceOwner = source,
                            sourceIndex = index,
                            target = target,
                            targetPath = listOf(index),
                            allTargets = allTargets,
                        ),
                        slice = child,
                    )
                }
            }
            return CoveredPositions.mergeCapped(parts)
        }

        private fun alignWidenedSubtree(
            source: KaClassType,
            target: KaClassType,
            allTargets: List<KaClassType>,
            slice: ChildSlice,
        ): CoveredPositions {
            val indices = slice.rest.firstOrNull()?.let(::listOf) ?: source.allTypeArguments.indices.toList()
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
                                allTargets = allTargets,
                            ),
                            slice = child,
                        )
                    }
                }
            }
            return CoveredPositions.mergeCapped(parts)
        }

        private fun alignNarrowedSubtree(
            source: KaClassType,
            target: KaClassType,
            allTargets: List<KaClassType>,
            slice: ChildSlice,
        ): CoveredPositions {
            val parts = target.allTypeArguments.indices.flatMap { targetIndex ->
                types.widenedArgumentPaths(target, source.classId, targetIndex).mapNotNull { sourcePrefix ->
                    alignNarrowedMatch(
                        source = source,
                        target = target,
                        allTargets = allTargets,
                        targetIndex = targetIndex,
                        sourcePrefix = sourcePrefix,
                        slice = slice,
                    )
                }
            }
            return CoveredPositions.mergeCapped(parts)
        }

        @Suppress("LongParameterList")
        private fun alignNarrowedMatch(
            source: KaClassType,
            target: KaClassType,
            allTargets: List<KaClassType>,
            targetIndex: Int,
            sourcePrefix: List<Int>,
            slice: ChildSlice,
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
                            allTargets = allTargets,
                        ),
                        slice = child,
                    )
                }
                CoveredPositions.mergeCapped(parts)
            }
        }

        private fun alignProjectionStep(step: ProjectionStep, slice: ChildSlice): CoveredPositions {
            if (hasDisagreeingConjunct(step = step, isRootIncluded = slice.isRootIncluded)) {
                return CoveredPositions.EMPTY
            }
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

        // Flat coordinates share `targetPath` across all conjuncts of a KaIntersectionType. Refuse to place
        // prefix coverage when another conjunct has an uncovered mutable position that the prefix would match.
        private fun hasDisagreeingConjunct(step: ProjectionStep, isRootIncluded: Boolean): Boolean {
            if (step.allTargets.size <= 1) return false
            val targetTypes = typesAtPath(step.target, step.targetPath)
            return step.allTargets.any { other ->
                other != step.target &&
                    targetProjectionAt(other, step.targetPath) != null &&
                    typesAtPath(other, step.targetPath).any { otherType ->
                        otherType !in targetTypes && !isCleanForPrefix(otherType, isRootIncluded)
                    }
            }
        }

        private fun isCleanForPrefix(type: KaType, isRootIncluded: Boolean): Boolean =
            (!isRootIncluded || !types.isMutableCollection(type)) && types.mutableArguments(type, limit = 1).isEmpty()

        private fun alignStarToStar(step: ProjectionStep, slice: ChildSlice): CoveredPositions {
            val sourceBounds = types.starArgumentBounds(step.sourceOwner, step.sourceIndex)
            val targetBounds = starBoundsAt(step.target, step.targetPath)
            val singleSource = sourceBounds.singleOrNull()
            val singleTarget = targetBounds.singleOrNull()
            return when {
                sourceBounds.isEmpty() || targetBounds.isEmpty() -> {
                    CoveredPositions.EMPTY
                }

                targetBounds.all { it in sourceBounds || isCleanBound(it) } -> {
                    prefixAt(slice)
                }

                singleSource != null && singleTarget != null -> {
                    alignPath(source = singleSource, target = singleTarget, slice = slice)
                }

                else -> {
                    CoveredPositions.EMPTY
                }
            }
        }

        private fun alignStarToConcrete(step: ProjectionStep, targetArg: KaType, slice: ChildSlice): CoveredPositions {
            val sourceBounds = types.starArgumentBounds(step.sourceOwner, step.sourceIndex)
            return CoveredPositions.mergeCapped(
                sourceBounds.map { bound -> alignPath(source = bound, target = targetArg, slice = slice) },
            )
        }

        private fun alignConcreteToStar(sourceArg: KaType, step: ProjectionStep, slice: ChildSlice): CoveredPositions {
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

        private fun sliceForChild(slice: ChildSlice, index: Int): ChildSlice? = if (slice.rest.isNotEmpty()) {
            ChildSlice(rest = slice.rest.drop(1), excluded = slice.excluded, isRootIncluded = slice.isRootIncluded)
        } else if (listOf(index) in slice.excluded) {
            null
        } else {
            val childExcluded = buildSet {
                slice.excluded.forEach { rule -> if (rule.firstOrNull() == index) add(rule.drop(1)) }
            }
            ChildSlice(rest = emptyList(), excluded = childExcluded, isRootIncluded = true)
        }

        private fun sliceForNarrowing(slice: ChildSlice, sourcePrefix: List<Int>): ChildSlice? = when {
            sourcePrefix.startsWithPrefix(slice.rest) -> {
                val rel = sourcePrefix.drop(slice.rest.size)
                if (slice.excluded.any { rel.startsWithPrefix(it) }) {
                    null
                } else {
                    val childExcluded = buildSet {
                        slice.excluded.forEach { rule -> if (rule.startsWithPrefix(rel)) add(rule.drop(rel.size)) }
                    }
                    ChildSlice(
                        rest = emptyList(),
                        excluded = childExcluded,
                        isRootIncluded = slice.isRootIncluded || rel.isNotEmpty(),
                    )
                }
            }

            slice.rest.startsWithPrefix(sourcePrefix) -> {
                ChildSlice(
                    rest = slice.rest.drop(sourcePrefix.size),
                    excluded = slice.excluded,
                    isRootIncluded = slice.isRootIncluded,
                )
            }

            else -> {
                null
            }
        }

        private fun prefixAt(slice: ChildSlice): CoveredPositions = if (emptyList<Int>() in slice.excluded) {
            CoveredPositions.EMPTY
        } else {
            CoveredPositions(
                prefixes = listOf(
                    CoveredPositions.Prefix(
                        path = slice.rest,
                        excluded = slice.excluded,
                        isRootIncluded = slice.isRootIncluded,
                    ),
                ),
            )
        }
    }

    private data class ProjectionStep(
        val sourceOwner: KaClassType,
        val sourceIndex: Int,
        val target: KaClassType,
        val targetPath: List<Int>,
        val allTargets: List<KaClassType>,
    )

    private data class ChildSlice(val rest: List<Int>, val excluded: Set<List<Int>>, val isRootIncluded: Boolean)

    private data class SubtreeKey(val source: KaType, val target: KaType, val slice: ChildSlice)
}
