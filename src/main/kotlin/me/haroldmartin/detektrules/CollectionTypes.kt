@file:OptIn(KaExperimentalApi::class)
@file:Suppress("TooManyFunctions")

package me.haroldmartin.detektrules

import org.jetbrains.kotlin.analysis.api.KaExperimentalApi
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.symbols.KaTypeAliasSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaTypeParameterSymbol
import org.jetbrains.kotlin.analysis.api.types.KaCapturedType
import org.jetbrains.kotlin.analysis.api.types.KaClassType
import org.jetbrains.kotlin.analysis.api.types.KaDefinitelyNotNullType
import org.jetbrains.kotlin.analysis.api.types.KaErrorType
import org.jetbrains.kotlin.analysis.api.types.KaFlexibleType
import org.jetbrains.kotlin.analysis.api.types.KaFunctionType
import org.jetbrains.kotlin.analysis.api.types.KaIntersectionType
import org.jetbrains.kotlin.analysis.api.types.KaStarTypeProjection
import org.jetbrains.kotlin.analysis.api.types.KaType
import org.jetbrains.kotlin.analysis.api.types.KaTypeArgumentWithVariance
import org.jetbrains.kotlin.analysis.api.types.KaTypeParameterType
import org.jetbrains.kotlin.analysis.api.types.KaTypeProjection
import org.jetbrains.kotlin.analysis.api.types.buildSubstitutor
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.types.Variance

// Semantic questions about types within a single analysis session. The caller chooses which
// declarations and written positions to inspect and where to report the results.
internal class CollectionTypes(internal val session: KaSession) {
    @Suppress("AvoidVarsExceptWithDelegate")
    var classifications = 0
        private set

    private val alignment = CollectionTypeAlignment(this)

    @Suppress("AvoidMutableCollections")
    private val starBoundsCache = mutableMapOf<StarBoundsKey, List<KaType>>()

    // Types with no mutable position, per set of skipped and star-aliased parameters. A type clean with neither
    // is clean for every set.
    @Suppress("AvoidMutableCollections")
    private val cleanTypes = mutableMapOf<CleanKey, MutableSet<KaType>>()

    @Suppress("AvoidMutableCollections")
    private val failedExposures = mutableSetOf<ExposureState>()

    fun isMutableCollection(type: KaType): Boolean {
        classifications++
        return classify(type)
    }

    // Flexible (platform) types from Java interop count only when both bounds are definitely mutable.
    private fun classify(type: KaType): Boolean = when (val expanded = type.expandAlias()) {
        is KaErrorType -> false
        is KaFlexibleType -> isMutableCollection(expanded.lowerBound) && isMutableCollection(expanded.upperBound)
        is KaIntersectionType -> expanded.conjuncts.any(::isMutableCollection)
        is KaDefinitelyNotNullType -> isMutableCollection(expanded.original)
        else -> expanded.hasMutableCollectionClassifier || hasMutableCollectionSupertype(expanded)
    }

    private fun hasMutableCollectionSupertype(type: KaType): Boolean = with(session) {
        type.allSupertypes.any(::isDefinitelyMutableClassifier)
    }

    private fun isDefinitelyMutableClassifier(type: KaType): Boolean = when (type) {
        is KaFlexibleType -> {
            type.lowerBound.hasMutableCollectionClassifier &&
                type.upperBound.hasMutableCollectionClassifier
        }

        is KaDefinitelyNotNullType -> {
            isDefinitelyMutableClassifier(type.original)
        }

        else -> {
            type.hasMutableCollectionClassifier
        }
    }

    fun exposesMutableAt(written: KaType, exposed: KaType, path: List<Int>, implicit: List<List<Int>>): Boolean {
        val prefixes = expandedPaths(written, path).take(MAX_COVERAGE_PATHS)
        val candidates = prefixes.asSequence()
            .flatMap { prefix -> sequenceOf(prefix) + implicit.asSequence().map { suffix -> prefix + suffix } }
            .take(MAX_EXPOSURE_PROBES)
        return candidates.any { candidate -> exposesMutable(written, exposed, candidate) }
    }

    data class TypePosition(
        val path: String,
        val type: KaType,
        val indices: List<Int>,
        val star: KaTypeParameterSymbol? = null,
    ) {
        constructor(path: String, type: KaType, index: Int) : this(path, type, listOf(index))
    }

    // Only a concrete argument has a written site. A star in an alias is still implicit
    // after substituting the alias's parameters into its expansion. Mutability inherited
    // solely from an already-written sibling argument does not create a second implicit site.
    fun implicitMutablePaths(
        type: KaClassType,
        writtenArgCount: Int? = null,
        limit: Int = MAX_MUTABLE_POSITIONS,
    ): List<List<Int>> {
        val written = type.abbreviation ?: type
        val isFullyWritten = written == type && type.allTypeArguments.withIndex().all { (index, argument) ->
            argument.type != null && (writtenArgCount == null || index < writtenArgCount)
        }
        if (isFullyWritten) return emptyList()
        val template = implicitTemplate(type, writtenArgCount)
        return mutableArguments(
            root = template.root,
            limit = limit,
            skipped = Skipped(
                prefixes = template.skipPrefixes,
                params = template.skippedParams,
                rootParams = template.skippedParams,
                starParams = template.starParams,
            ),
        ).map { it.indices }
    }

    // Star arguments whose upper bounds reference an explicitly written sibling argument at `index`.
    fun siblingStarPrefixes(type: KaClassType, index: Int): List<List<Int>> {
        val targetParam = templateParameter(type, index) ?: return emptyList()
        return buildList {
            type.allTypeArguments.forEachIndexed { starIndex, projection ->
                if (projection is KaStarTypeProjection) {
                    val starParam = templateParameter(type, starIndex)
                    if (starParam != null) {
                        starParam.upperBounds.forEach { bound ->
                            pathsToBounded(
                                type = bound,
                                parameter = targetParam,
                                followStars = true,
                                expandedStars = setOf(starParam),
                            ).paths.mapTo(this) { listOf(starIndex) + it }
                        }
                    }
                }
            }
        }
    }

    data class CappedImplicitCoverage(
        val excluded: Set<List<Int>>,
        val recovered: CoveredPositions,
        val isOverflow: Boolean = false,
    )

    // Explicit argument exclusions and recovered sibling star-bound coverage for a capped implicit type.
    // Every bound of a star shares its index, so leaving out one bound's path to an explicit argument also
    // uncovers any other bound's structure at that path; recover that structure without covering clean siblings,
    // non-mutable container roots, or positions excluded by other bounds of the star.
    // A missing exclusion would hide an explicit position, so an incomplete list overflows instead of being used.
    fun cappedImplicitCoverage(type: KaClassType, writtenArgCount: Int?): CappedImplicitCoverage {
        val template = implicitTemplate(type, writtenArgCount)
        val explicit = template.explicit
        return if (explicit.isOverflow) {
            CappedImplicitCoverage(emptySet(), CoveredPositions.EMPTY, isOverflow = true)
        } else if (template.skippedParams.isEmpty()) {
            CappedImplicitCoverage(explicit.paths.toSet(), CoveredPositions.EMPTY)
        } else {
            StarRecovery(template).collect()
        }
    }

    // The type whose implicit positions to collect. Its explicit arguments stay out by path (`skipPrefixes`) or as
    // unsubstituted parameters (`skippedParams`), star arguments to an alias stay in `starParams`, and `explicit`
    // lists the paths that lead to written arguments.
    private class ImplicitTemplate(
        val root: KaType,
        val skipPrefixes: List<List<Int>>,
        val skippedParams: Stars,
        val starParams: Stars,
        val writtenArgs: Map<KaTypeParameterSymbol, KaType>,
        findExplicit: () -> PathSearch,
    ) {
        val explicit by lazy(LazyThreadSafetyMode.NONE, findExplicit)
    }

    private fun implicitTemplate(type: KaClassType, writtenArgCount: Int?): ImplicitTemplate {
        val written = type.abbreviation ?: type
        val alias = written.symbol as? KaTypeAliasSymbol
        return when {
            alias != null && written.allTypeArguments.isNotEmpty() -> {
                aliasImplicitTemplate(written, alias, writtenArgCount)
            }

            alias != null -> {
                ImplicitTemplate(
                    root = type,
                    skipPrefixes = emptyList(),
                    skippedParams = emptySet(),
                    starParams = emptySet(),
                    writtenArgs = emptyMap(),
                ) { PathSearch(emptyList()) }
            }

            else -> {
                classImplicitTemplate(type, writtenArgCount)
            }
        }
    }

    private fun classImplicitTemplate(type: KaClassType, writtenArgCount: Int?): ImplicitTemplate {
        val writtenIndices = type.allTypeArguments.mapIndexedNotNull { index, argument ->
            index.takeIf { argument.type != null && (writtenArgCount == null || index < writtenArgCount) }
        }
        val skipPrefixes = writtenIndices.map(::listOf)
        val writtenArgs = buildMap {
            writtenIndices.forEach { index ->
                val param = templateParameter(type, index)
                val arg = type.argumentType(index)
                if (param != null && arg != null) put(param, arg)
            }
        }
        val explicit = PathSearch(
            paths = skipPrefixes.take(MAX_COVERAGE_PATHS),
            isOverflow = skipPrefixes.size > MAX_COVERAGE_PATHS,
        )
        return ImplicitTemplate(
            root = type,
            skipPrefixes = skipPrefixes,
            skippedParams = writtenArgs.keys,
            starParams = emptySet(),
            writtenArgs = writtenArgs,
        ) { explicit }
    }

    // Every occurrence of a written argument stays its alias parameter, and star arguments stay in `starParams` so
    // star-projected aliases never need enumerated `skipPrefixes` to skip written arguments.
    private fun aliasImplicitTemplate(
        written: KaClassType,
        alias: KaTypeAliasSymbol,
        writtenArgCount: Int?,
    ): ImplicitTemplate = with(session) {
        val writtenArgs = buildMap {
            written.allTypeArguments.forEachIndexed { index, argument ->
                val isWritten = writtenArgCount == null || index < writtenArgCount
                val param = alias.typeParameters.getOrNull(index)
                val argType = argument.type
                if (isWritten && argType != null && param != null) put(param, argType)
            }
        }
        val starParams = aliasStarParams(written, alias)
        val skippedParams = writtenArgs.keys
        val substitutor = buildSubstitutor {
            written.allTypeArguments.forEachIndexed { index, argument ->
                val param = alias.typeParameters.getOrNull(index)
                val argType = argument.type
                val isSubstituted = param != null && param !in skippedParams && param !in starParams
                if (isSubstituted && argType != null) {
                    substitution(param, argType)
                }
            }
        }
        val root = substitutor.substitute(alias.expandedType).fullyExpandedType
        ImplicitTemplate(
            root = root,
            skipPrefixes = emptyList(),
            skippedParams = skippedParams,
            starParams = starParams,
            writtenArgs = writtenArgs,
        ) {
            skippedParams.map { pathsToBounded(root, it, starParams = starParams) }.combined()
        }
    }

    private fun aliasStarParams(written: KaClassType, alias: KaTypeAliasSymbol): Stars = buildSet {
        written.allTypeArguments.forEachIndexed { index, argument ->
            val param = alias.typeParameters.getOrNull(index)
            if (argument is KaStarTypeProjection && param != null) add(param)
        }
    }

    @Suppress("AvoidMutableCollections", "AvoidVarsExceptWithDelegate")
    private inner class StarRecovery(private val template: ImplicitTemplate) {
        private var starBudget = MAX_COVERAGE_PATHS
        private var subtreeBudget = MAX_COVERAGE_PATHS
        private var isOverflow = false
        private val excluded = linkedSetOf<List<Int>>()
        private val cutoffPaths = linkedSetOf<List<Int>>()
        private val explicitAtPath = mutableMapOf<List<Int>, MutableSet<KaType>>()
        private val otherBounds = linkedSetOf<OtherBound>()
        private val starTypes = mutableMapOf<KaType, Boolean>()
        private val finders = mutableMapOf<KaTypeParameterSymbol, PathFinder>()
        private val subtrees = mutableMapOf<SubtreeRecoveryKey, CoveredPositions>()
        private val explicitUncovered = mutableMapOf<KaType, ExplicitPositions>()

        // Collect every exclusion before recovering what they hide, since a nested star can share its coordinates
        // with another bound's explicit path.
        fun collect(): CappedImplicitCoverage {
            excluded.addAll(template.explicit.paths)
            collectStars(template.root, emptyList())
            val recovered = if (isOverflow) emptyList() else otherBounds.flatMap(::recover)
            return if (isOverflow) {
                CappedImplicitCoverage(emptySet(), CoveredPositions.EMPTY, isOverflow = true)
            } else {
                CappedImplicitCoverage(excluded = excluded.toSet(), recovered = CoveredPositions.merge(recovered))
            }
        }

        private fun spendBudget(): Boolean {
            if (starBudget > 0) starBudget-- else isOverflow = true
            return !isOverflow
        }

        private fun finderFor(param: KaTypeParameterSymbol): PathFinder = finders.getOrPut(param) {
            PathFinder(
                parameter = param,
                isFollowingStars = true,
                isExcludingCutoffs = true,
                starParams = template.starParams,
            )
        }

        // Only types that contain a star spend the budget, so a large star-free argument cannot use it up.
        private fun collectStars(type: KaType, prefix: List<Int>) {
            val isSkipped = template.skipPrefixes.any { prefix.startsWithPrefix(it) } || !hasStar(type)
            if (isSkipped || !spendBudget()) return
            containerTypesOf(type).forEach { container ->
                container.allTypeArguments.forEachIndexed { index, projection ->
                    val childPath = prefix + index
                    val isStar = projection.isStar(template.starParams)
                    val childType = if (isStar) null else projection.type
                    if (childType != null) {
                        collectStars(childType, childPath)
                    } else if (isStar) {
                        recoverStar(owner = container, starIndex = index, starPath = childPath, route = emptySet())
                    }
                }
            }
        }

        private fun hasStar(type: KaType): Boolean = starTypes.getOrPut(type) {
            containerTypesOf(type).any { container ->
                container.allTypeArguments.any { projection ->
                    projection.isStar(template.starParams) || projection.type?.let(::hasStar) == true
                }
            }
        }

        private fun recoverStar(owner: KaClassType, starIndex: Int, starPath: List<Int>, route: Stars) {
            val star = templateParameter(owner, starIndex)
            if (star == null || star in route || !spendBudget()) return
            val nextRoute = route + star
            val rootParams = if (starPath.size == 1) template.skippedParams else emptySet()
            val bounds = starArgumentBounds(
                exposed = owner,
                index = starIndex,
                unsubstituted = rootParams,
                starParams = template.starParams,
            )
            val boundSearches = bounds.map { bound -> searchBound(bound, nextRoute) }
            recordStarExclusions(starPath = starPath, boundSearches = boundSearches)
            if (isOverflow) return
            bounds.zip(boundSearches).forEachIndexed { boundIndex, (bound, boundSearch) ->
                val others = bounds.filterIndexed { index, _ -> index != boundIndex }
                boundSearch.explicitPaths.forEach { path ->
                    others.mapTo(otherBounds) {
                        OtherBound(bound = it, starPath = starPath, path = path, route = nextRoute)
                    }
                }
                recoverNestedStars(
                    type = bound,
                    prefix = starPath,
                    paths = boundSearch.explicitPaths,
                    route = nextRoute,
                )
            }
        }

        private fun searchBound(bound: KaType, route: Stars): BoundSearch {
            val perParam = template.skippedParams.map { param ->
                param to finderFor(param).search(type = bound, expandedStars = route)
            }
            val explicitPaths = perParam.flatMap { it.second.paths }.distinct()
            val cutoffs = perParam.flatMap { it.second.cutoffs }.distinct()
            val allExcluded = (explicitPaths + cutoffs).distinct()
            val isOverflow = perParam.any { it.second.isOverflow } || allExcluded.size > MAX_COVERAGE_PATHS
            return BoundSearch(
                perParam = perParam,
                explicitPaths = explicitPaths,
                cutoffs = cutoffs,
                allExcluded = allExcluded,
                isOverflow = isOverflow,
            )
        }

        private fun recordStarExclusions(starPath: List<Int>, boundSearches: List<BoundSearch>) {
            boundSearches.forEach { boundSearch ->
                boundSearch.allExcluded.mapTo(excluded) { starPath + it }
                boundSearch.cutoffs.mapTo(cutoffPaths) { starPath + it }
                boundSearch.perParam.forEach { (param, search) ->
                    val argType = template.writtenArgs[param]
                    if (argType != null) {
                        search.paths.forEach { path ->
                            explicitAtPath.getOrPut(starPath + path) { linkedSetOf() }.add(argType)
                        }
                    }
                }
            }
            isOverflow = isOverflow || boundSearches.any { it.isOverflow } || excluded.size > MAX_COVERAGE_PATHS
        }

        // An explicit path can cross more stars below this one. Each of them may have other bounds to recover too.
        private fun recoverNestedStars(type: KaType, prefix: List<Int>, paths: List<List<Int>>, route: Stars) {
            val byIndex = paths.filter { it.isNotEmpty() }.groupBy({ it.firstOrNull() }, { it.drop(1) })
            if (byIndex.isEmpty() || !hasStar(type)) return
            containerTypesOf(type).forEach { container ->
                container.allTypeArguments.forEachIndexed { index, projection ->
                    val nested = byIndex[index]
                    val isStar = projection.isStar(template.starParams)
                    val childType = if (isStar) null else projection.type
                    if (nested != null && childType != null) {
                        recoverNestedStars(type = childType, prefix = prefix + index, paths = nested, route = route)
                    } else if (nested != null && isStar) {
                        recoverStar(owner = container, starIndex = index, starPath = prefix + index, route = route)
                    }
                }
            }
        }

        private fun recover(other: OtherBound): List<CoveredPositions> {
            val fullPath = other.starPath + other.path
            val isUnderCutoff = (0..fullPath.size).any { len ->
                fullPath.subList(fromIndex = 0, toIndex = len) in cutoffPaths
            }
            val colliding = if (isUnderCutoff) null else collidingExplicitPositions(fullPath)
            return if (colliding == null) {
                emptyList()
            } else {
                val crossExcluded = buildSet {
                    excluded.forEach { rule ->
                        if (rule.size > fullPath.size && rule.startsWithPrefix(fullPath)) add(rule.drop(fullPath.size))
                    }
                }
                alignment.typesAtPath(
                    type = other.bound,
                    path = other.path,
                    expandedStars = other.route,
                    starParams = template.starParams,
                ).map { type ->
                    val key = SubtreeRecoveryKey(type = type, crossExcluded = crossExcluded, route = other.route)
                    val recovered = subtrees.getOrPut(key) { implicitSubtree(type, crossExcluded, other.route) }
                    recovered.without(colliding).prepend(fullPath)
                }
            }
        }

        // Mutable positions of any explicit argument at `fullPath` or an ancestor, shifted relative to `fullPath`.
        // Returns null if any such explicit argument overflowed the cap so the recovery is dropped instead.
        private fun collidingExplicitPositions(fullPath: List<Int>): Set<List<Int>>? {
            val positions = linkedSetOf<List<Int>>()
            val hasOverflow = (0..fullPath.size).any { len ->
                val suffix = fullPath.drop(len)
                explicitAtPath[fullPath.subList(fromIndex = 0, toIndex = len)].orEmpty().any { argType ->
                    val explicit = explicitPositions(argType)
                    explicit.positions.forEach { pos ->
                        if (pos.startsWithPrefix(suffix)) positions.add(pos.drop(suffix.size))
                    }
                    explicit.isOverflow
                }
            }
            return if (hasOverflow) null else positions
        }

        private fun explicitPositions(type: KaType): ExplicitPositions = explicitUncovered.getOrPut(type) {
            val args = mutableArguments(root = type, limit = MAX_COVERAGE_PATHS)
            val positions = buildSet {
                if (isMutableCollection(type)) add(emptyList())
                args.mapTo(this) { it.indices }
            }
            ExplicitPositions(positions = positions, isOverflow = args.size >= MAX_COVERAGE_PATHS)
        }

        // Recover one other bound's implicit positions at an excluded path, checking each argument independently
        // when capped so clean siblings and non-mutable container roots never hide explicit sibling positions.
        private fun implicitSubtree(type: KaType, crossExcluded: Set<List<Int>>, route: Stars): CoveredPositions {
            val params = template.skippedParams
            val isSkipped = (type.unwrap() as? KaTypeParameterType)?.symbol in params || subtreeBudget <= 0
            if (isSkipped) return CoveredPositions.EMPTY
            subtreeBudget--
            val own = if (isMutableCollection(type) && emptyList<Int>() !in crossExcluded) {
                setOf(emptyList<Int>())
            } else {
                emptySet()
            }
            val positions = mutableArguments(
                root = type,
                skipped = Skipped(
                    prefixes = crossExcluded.toList(),
                    params = params,
                    starParams = template.starParams,
                    expandedStars = route,
                ),
            )
            return if (positions.size < MAX_MUTABLE_POSITIONS) {
                CoveredPositions(exact = own + positions.map { it.indices })
            } else {
                val argParts = containerTypesOf(type).flatMap { container ->
                    container.allTypeArguments.mapIndexed { index, argument ->
                        recoverCappedArgument(
                            container = container,
                            index = index,
                            argument = argument,
                            crossExcluded = crossExcluded,
                            route = route,
                        )
                    }
                }
                CoveredPositions.merge(listOf(CoveredPositions(exact = own)) + argParts)
            }
        }

        private fun recoverCappedArgument(
            container: KaClassType,
            index: Int,
            argument: KaTypeProjection,
            crossExcluded: Set<List<Int>>,
            route: Stars,
        ): CoveredPositions {
            val childCross = crossExcluded.below(index)
            if (emptyList<Int>() in childCross) return CoveredPositions.EMPTY
            val isStar = argument.isStar(template.starParams)
            val argTypes = if (isStar) {
                val star = templateParameter(container, index)
                if (star == null || star in route) {
                    emptyList()
                } else {
                    starArgumentBounds(container, index, starParams = template.starParams)
                }
            } else {
                argument.type?.let(::listOf).orEmpty()
            }
            val nextRoute = if (isStar) {
                templateParameter(container, index)?.let { route + it } ?: route
            } else {
                route
            }
            val parts = argTypes.map { argType -> recoverSingleArgument(argType, childCross, nextRoute) }
            return CoveredPositions.merge(parts).prepend(listOf(index))
        }

        private fun recoverSingleArgument(
            argType: KaType,
            childCross: Set<List<Int>>,
            route: Stars,
        ): CoveredPositions {
            val params = template.skippedParams
            if ((argType.unwrap() as? KaTypeParameterType)?.symbol in params) return CoveredPositions.EMPTY
            val argOwn = if (isMutableCollection(argType) && emptyList<Int>() !in childCross) {
                setOf(emptyList<Int>())
            } else {
                emptySet()
            }
            val positions = mutableArguments(
                root = argType,
                skipped = Skipped(
                    prefixes = childCross.toList(),
                    params = params,
                    starParams = template.starParams,
                    expandedStars = route,
                ),
            )
            return if (positions.size < MAX_MUTABLE_POSITIONS) {
                CoveredPositions(exact = argOwn + positions.map { it.indices })
            } else {
                cappedArgPrefix(argType = argType, argOwn = argOwn, childCross = childCross, route = route)
            }
        }

        private fun cappedArgPrefix(
            argType: KaType,
            argOwn: Set<List<Int>>,
            childCross: Set<List<Int>>,
            route: Stars,
        ): CoveredPositions {
            val explicit = template.skippedParams
                .map { param -> finderFor(param).search(type = argType, expandedStars = route) }
                .combined()
            val combinedExcluded = buildSet {
                addAll(explicit.paths)
                addAll(explicit.cutoffs)
                childCross.forEach { if (it.isNotEmpty()) add(it) }
            }
            val hasRootExclusion = emptyList<Int>() in explicit.paths ||
                emptyList<Int>() in explicit.cutoffs ||
                emptyList<Int>() in childCross
            val isUnusable = explicit.isOverflow || hasRootExclusion || combinedExcluded.size > MAX_COVERAGE_PATHS
            return if (isUnusable) {
                CoveredPositions(exact = argOwn)
            } else {
                val holes = if (argOwn.isEmpty()) setOf(emptyList<Int>()) else emptySet()
                CoveredPositions(
                    prefixes = listOf(
                        CoveredPositions.Prefix(path = emptyList(), excluded = combinedExcluded, holes = holes),
                    ),
                )
            }
        }
    }

    // Another bound of a star at `starPath`, whose structure at `path` the exclusion of an explicit argument hides.
    private data class OtherBound(val bound: KaType, val starPath: List<Int>, val path: List<Int>, val route: Stars)

    private data class BoundSearch(
        val perParam: List<Pair<KaTypeParameterSymbol, PathSearch>>,
        val explicitPaths: List<List<Int>>,
        val cutoffs: List<List<Int>>,
        val allExcluded: List<List<Int>>,
        val isOverflow: Boolean,
    )

    private data class SubtreeRecoveryKey(val type: KaType, val crossExcluded: Set<List<Int>>, val route: Stars)

    private data class ExplicitPositions(val positions: Set<List<Int>>, val isOverflow: Boolean)

    fun argumentPrefixes(written: KaClassType, index: Int, followStars: Boolean = false): List<List<Int>> =
        argumentSearch(written = written, index = index, followStars = followStars).paths

    // An alias's parameter can occur at several positions in its expansion or can disappear entirely.
    private fun argumentSearch(written: KaClassType, index: Int, followStars: Boolean = false): PathSearch {
        val alias = written.symbol as? KaTypeAliasSymbol
        val parameter = alias?.run { typeParameters.getOrNull(index) }
        val starParams = if (alias != null && followStars) aliasStarParams(written, alias) else emptySet()
        return when {
            alias == null -> PathSearch(listOf(listOf(index)))

            parameter == null -> PathSearch(emptyList())

            else -> pathsToBounded(
                type = alias.expandedType,
                parameter = parameter,
                followStars = followStars,
                starParams = starParams,
            )
        }
    }

    fun alignCovered(source: KaType?, target: KaType?, covered: CoveredPositions): CoveredPositions =
        alignment.alignCovered(source = source, target = target, covered = covered)

    fun alignToClassifier(source: KaType?, target: ClassId, covered: CoveredPositions): CoveredPositions =
        alignment.alignToClassifier(source = source, target = target, covered = covered)

    fun supertypeView(type: KaType?, classifier: ClassId): KaClassType? =
        alignment.supertypeView(type = type, classifier = classifier)

    fun projectCovered(input: KaType, covered: CoveredPositions, template: KaType): CoveredPositions =
        alignment.projectCovered(input = input, covered = covered, template = template)

    // Paths to one or more parameters, plus any star-cutoff paths when excluding uninspected recursive stars.
    // An overflowed search lists only some of them, so its paths can add coverage but must not be the only exclusions.
    data class PathSearch(
        val paths: List<List<Int>>,
        val cutoffs: List<List<Int>> = emptyList(),
        val isOverflow: Boolean = false,
    )

    private fun List<PathSearch>.combined(): PathSearch {
        val paths = flatMap { it.paths }.distinct()
        val cutoffs = flatMap { it.cutoffs }.distinct()
        val isOverflow = any { it.isOverflow } || paths.size > MAX_COVERAGE_PATHS || cutoffs.size > MAX_COVERAGE_PATHS
        return PathSearch(paths = paths, cutoffs = cutoffs, isOverflow = isOverflow)
    }

    // Bounded, memoized path search from `type` to `parameter`, optionally expanding star projection bounds.
    // `expandedStars` are the stars already expanded on the way to `type`.
    fun pathsToBounded(
        type: KaType,
        parameter: KaTypeParameterSymbol,
        followStars: Boolean = false,
        expandedStars: Stars = emptySet(),
        starParams: Stars = emptySet(),
    ): PathSearch = PathFinder(
        parameter = parameter,
        isFollowingStars = followStars,
        isExcludingCutoffs = false,
        starParams = starParams,
    ).search(type, expandedStars)

    @Suppress("AvoidMutableCollections", "AvoidVarsExceptWithDelegate")
    private inner class PathFinder(
        private val parameter: KaTypeParameterSymbol,
        private val isFollowingStars: Boolean,
        private val isExcludingCutoffs: Boolean,
        private val starParams: Stars,
    ) {
        // Results per type, reused on every route that agrees on the stars that search met.
        private val memo = mutableMapOf<KaType, MutableList<PathMemoEntry>>()
        private val inProgress = mutableSetOf<KaType>()
        private var visitBudget = MAX_PATH_VISITS
        private var lookupBudget = MAX_PATH_LOOKUPS
        private var pathWorkBudget = MAX_PATH_WORK
        private var isAborted = false
        private var cycleCuts = 0

        fun search(type: KaType, expandedStars: Stars): PathSearch {
            if (isAborted) return PathSearch(paths = emptyList(), isOverflow = true)
            val found = find(type, expandedStars)
            val isOverflow = isAborted ||
                found.paths.size > MAX_COVERAGE_PATHS ||
                found.cutoffs.size > MAX_COVERAGE_PATHS
            return PathSearch(
                paths = found.paths.take(MAX_COVERAGE_PATHS),
                cutoffs = found.cutoffs.take(MAX_COVERAGE_PATHS),
                isOverflow = isOverflow,
            )
        }

        // A star expands only once per route, so a result depends on the route only through the stars it met. Reuse it
        // on every route that agrees on those, bounded by visit, lookup, and path-materialization budgets.
        private fun find(type: KaType, expandedStars: Stars): FoundPaths {
            val unwrapped = type.unwrap()
            return when {
                isAborted -> {
                    FoundPaths.NONE
                }

                unwrapped is KaTypeParameterType -> {
                    if (unwrapped.symbol == parameter) FoundPaths.HERE else FoundPaths.NONE
                }

                unwrapped in inProgress -> {
                    cycleCuts++
                    if (isExcludingCutoffs) {
                        FoundPaths(paths = emptyList(), cutoffs = listOf(emptyList()), met = emptySet())
                    } else {
                        FoundPaths.NONE
                    }
                }

                else -> {
                    lookup(unwrapped, expandedStars) ?: compute(unwrapped, expandedStars)
                }
            }
        }

        private fun lookup(type: KaType, expandedStars: Stars): FoundPaths? {
            val entries = memo[type] ?: return null
            var match: FoundPaths? = null
            var index = 0
            while (match == null && index < entries.size) {
                if (lookupBudget <= 0) {
                    isAborted = true
                    match = FoundPaths.NONE
                } else {
                    lookupBudget--
                    val entry = entries[index]
                    if (agrees(met = entry.met, blocked = entry.blocked, expandedStars = expandedStars)) {
                        match = entry.result
                    }
                    index++
                }
            }
            return match
        }

        private fun agrees(met: Stars, blocked: Stars, expandedStars: Stars): Boolean =
            expandedStars.containsAll(blocked) && met.all { it !in expandedStars || it in blocked }

        private fun compute(type: KaType, expandedStars: Stars): FoundPaths {
            if (visitBudget <= 0) {
                isAborted = true
                return FoundPaths.NONE
            }
            visitBudget--
            inProgress.add(type)
            val cutsBefore = cycleCuts
            val found = collectPaths(type, expandedStars)
            inProgress.remove(type)
            if (!isAborted && cycleCuts == cutsBefore) {
                memo.getOrPut(type) { mutableListOf() }
                    .add(PathMemoEntry(met = found.met, blocked = found.met intersect expandedStars, result = found))
            }
            return found
        }

        private fun collectPaths(type: KaType, expandedStars: Stars): FoundPaths {
            val paths = linkedSetOf<List<Int>>()
            val cutoffs = linkedSetOf<List<Int>>()
            val met = mutableSetOf<KaTypeParameterSymbol>()
            containerTypesOf(type).forEach { classifier ->
                classifier.allTypeArguments.forEachIndexed { index, argument ->
                    if (!isAborted) {
                        val nested = argumentPaths(
                            classifier = classifier,
                            index = index,
                            argument = argument,
                            expandedStars = expandedStars,
                        )
                        appendNested(
                            index = index,
                            nested = nested,
                            paths = paths,
                            cutoffs = cutoffs,
                            met = met,
                        )
                    }
                }
            }
            return FoundPaths(paths = paths.toList(), cutoffs = cutoffs.toList(), met = met)
        }

        @Suppress("LongParameterList")
        private fun appendNested(
            index: Int,
            nested: List<FoundPaths>,
            paths: MutableSet<List<Int>>,
            cutoffs: MutableSet<List<Int>>,
            met: MutableSet<KaTypeParameterSymbol>,
        ) {
            nested.forEach { found ->
                if (!isAborted) {
                    met.addAll(found.met)
                    appendPrefixed(index = index, source = found.paths, target = paths)
                    appendPrefixed(index = index, source = found.cutoffs, target = cutoffs)
                }
            }
        }

        private fun appendPrefixed(index: Int, source: List<List<Int>>, target: MutableSet<List<Int>>) {
            for (suffix in source) {
                if (pathWorkBudget <= 0 || target.size > MAX_COVERAGE_PATHS) {
                    isAborted = true
                    break
                }
                pathWorkBudget--
                target.add(listOf(index) + suffix)
            }
        }

        private fun argumentPaths(
            classifier: KaClassType,
            index: Int,
            argument: KaTypeProjection,
            expandedStars: Stars,
        ): List<FoundPaths> {
            val isStar = argument.isStar(starParams)
            val argType = if (isStar) null else argument.type
            val star = if (isFollowingStars && isStar) templateParameter(classifier, index) else null
            return when {
                argType != null -> {
                    listOf(find(argType, expandedStars))
                }

                star == null -> {
                    emptyList()
                }

                else -> {
                    starArgumentPaths(
                        classifier = classifier,
                        index = index,
                        star = star,
                        expandedStars = expandedStars,
                    )
                }
            }
        }

        private fun starArgumentPaths(
            classifier: KaClassType,
            index: Int,
            star: KaTypeParameterSymbol,
            expandedStars: Stars,
        ): List<FoundPaths> = if (star in expandedStars) {
            val cutoffs = if (isExcludingCutoffs) listOf(emptyList<Int>()) else emptyList()
            listOf(FoundPaths(paths = emptyList(), cutoffs = cutoffs, met = setOf(star)))
        } else {
            val nextStars = expandedStars + star
            val bounds = starArgumentBounds(classifier, index, starParams = starParams)
            buildList {
                add(FoundPaths(paths = emptyList(), cutoffs = emptyList(), met = setOf(star)))
                for (bound in bounds) {
                    if (isAborted) break
                    add(find(bound, nextStars))
                }
            }
        }
    }

    // The paths and star-cutoff paths found below a type, and the stars that search met (expanded or not).
    private data class FoundPaths(val paths: List<List<Int>>, val cutoffs: List<List<Int>>, val met: Stars) {
        companion object {
            val NONE = FoundPaths(paths = emptyList(), cutoffs = emptyList(), met = emptySet())
            val HERE = FoundPaths(paths = listOf(emptyList()), cutoffs = emptyList(), met = emptySet())
        }
    }

    private data class PathMemoEntry(val met: Stars, val blocked: Stars, val result: FoundPaths)

    private data class CleanKey(val skippedParams: Stars, val starParams: Stars)

    private data class StarBoundsKey(
        val exposed: KaClassType,
        val index: Int,
        val unsubstituted: Stars,
        val starParams: Stars,
    )

    internal fun expand(type: KaType): KaType = type.expandAlias()

    private fun KaType.expandAlias(): KaType =
        if (this is KaClassType && symbol is KaTypeAliasSymbol) with(session) { fullyExpandedType } else this

    internal fun containerTypesOf(type: KaType): List<KaClassType> = when (val expanded = type.expandAlias()) {
        is KaFlexibleType -> containerTypesOf(expanded.upperBound)
        is KaDefinitelyNotNullType -> containerTypesOf(expanded.original)
        is KaClassType -> listOf(expanded)
        is KaIntersectionType -> expanded.conjuncts.flatMap(::containerTypesOf)
        else -> emptyList()
    }

    private fun classTypesOf(type: KaType): List<KaClassType> = when (val expanded = type.unwrap().expandAlias()) {
        is KaClassType -> listOf(expanded)
        is KaIntersectionType -> expanded.conjuncts.flatMap(::classTypesOf)
        else -> emptyList()
    }

    internal fun templateParameter(type: KaClassType, index: Int): KaTypeParameterSymbol? =
        type.templateParameter(index)

    internal fun viewedAs(type: KaClassType, classifier: ClassId): KaClassType? = type.viewedAs(classifier)

    internal fun supertypeWithClassifier(type: KaType, classId: ClassId): KaClassType? =
        type.supertypeWithClassifier(classId)

    internal fun widenedArgumentPaths(type: KaClassType, superclass: ClassId, index: Int): List<List<Int>> =
        type.widenedArgumentPaths(superclass, index)

    // True when `target` contains a type-parameter or captured argument whose bounds include a mutable position
    // that `mutableArguments` does not inspect, which could cause `exposesMutable` to match the wrong slot.
    internal fun hasUninspectedMutableBound(target: KaClassType, visited: Set<KaType> = emptySet()): Boolean {
        if (target in visited) return false
        val nextVisited = visited + target
        return target.allTypeArguments.any { projection ->
            when (val arg = projection.type?.unwrap()) {
                is KaTypeParameterType, is KaCapturedType -> {
                    with(session) { arg.directSupertypes.toList() }.any { bound ->
                        isMutableCollection(bound) || mutableArguments(bound, limit = 1).isNotEmpty()
                    }
                }

                is KaClassType -> {
                    hasUninspectedMutableBound(arg, nextVisited)
                }

                else -> {
                    false
                }
            }
        }
    }

    // Each occurrence has its own path, even when two slots have the same type. Only inspect
    // concrete arguments of the resolved signature, never members of the referenced classes.
    // A covered position is left out of the result and does not count toward the limit.
    fun mutableArguments(
        root: KaType,
        limit: Int = MAX_MUTABLE_POSITIONS,
        skipped: Skipped = Skipped(),
        covered: CoveredPositions = CoveredPositions.EMPTY,
    ): List<TypePosition> = PositionCollector(limit = limit, skipped = skipped, covered = covered).collect(root)

    // Positions to leave out: everything below `prefixes`, and every occurrence of `params`. Star bounds of the root
    // keep `rootParams` as parameters. A nested occurrence of the same class has arguments of its own.
    data class Skipped(
        val prefixes: List<List<Int>> = emptyList(),
        val params: Stars = emptySet(),
        val rootParams: Stars = emptySet(),
        val starParams: Stars = emptySet(),
        val expandedStars: Stars = emptySet(),
    )

    private data class LocalClean(val cutoffs: Set<Any>, val hasSkips: Boolean)

    @Suppress("AvoidMutableCollections", "AvoidVarsExceptWithDelegate")
    private inner class PositionCollector(
        private val limit: Int,
        private val skipped: Skipped,
        private val covered: CoveredPositions,
    ) {
        private val output = mutableListOf<TypePosition>()
        private val alwaysClean =
            cleanTypes.getOrPut(CleanKey(skippedParams = emptySet(), starParams = emptySet())) { mutableSetOf() }
        private val cleanWithSkips = cleanTypes
            .getOrPut(CleanKey(skippedParams = skipped.params, starParams = skipped.starParams)) { mutableSetOf() }
        private val localClean = mutableMapOf<KaType, MutableList<LocalClean>>()
        private var excluded = 0
        private var skips = 0

        fun collect(root: KaType): List<TypePosition> {
            containerTypesOf(root).forEach { container ->
                val children = container.positions(unsubstituted = skipped.rootParams, starParams = skipped.starParams)
                children.forEach { child ->
                    if (output.size < limit) visit(child, setOf(root, container), skipped.expandedStars)
                }
            }
            return output
        }

        private fun visit(position: TypePosition, ancestors: Set<KaType>, expandedStars: Stars): Set<Any> {
            val type = position.type
            val star = position.star
            return when {
                isTerminated(position) -> {
                    emptySet()
                }

                (type.unwrap() as? KaTypeParameterType)?.symbol in skipped.params -> {
                    skips++
                    emptySet()
                }

                covered.coversSubtree(position.indices) -> {
                    excluded++
                    emptySet()
                }

                type in ancestors -> {
                    setOf(type)
                }

                star != null && star in expandedStars -> {
                    setOf(star)
                }

                else -> {
                    localCleanCutoffs(type = type, star = star, ancestors = ancestors, expandedStars = expandedStars)
                        ?: expand(position, ancestors, expandedStars)
                }
            }
        }

        private fun localCleanCutoffs(
            type: KaType,
            star: KaTypeParameterSymbol?,
            ancestors: Set<KaType>,
            expandedStars: Stars,
        ): Set<Any>? {
            val entries = localClean[type] ?: return null
            val path = ancestors + type
            val stars = star?.let { expandedStars + it } ?: expandedStars
            val hit = entries.firstOrNull { entry -> entry.cutoffs.all { it in path || it in stars } }
            return hit?.let { entry ->
                if (entry.hasSkips) skips++
                if (star != null) entry.cutoffs - star else entry.cutoffs
            }
        }

        private fun isTerminated(position: TypePosition): Boolean {
            val isSkipped = skipped.prefixes.any { prefix -> position.indices.startsWithPrefix(prefix) }
            return output.size >= limit || isSkipped || position.type is KaErrorType || isKnownClean(position.type)
        }

        // Finding a type clean only because of its skipped parameters counts as a skip for the types around it.
        private fun isKnownClean(type: KaType): Boolean {
            val isCleanWithSkips = type !in alwaysClean && type in cleanWithSkips
            if (isCleanWithSkips) skips++
            return isCleanWithSkips || type in alwaysClean
        }

        private fun expand(position: TypePosition, ancestors: Set<KaType>, expandedStars: Stars): Set<Any> {
            val type = position.type
            val star = position.star
            val before = output.size
            val excludedBefore = excluded
            val skipsBefore = skips
            if (isMutableCollection(type)) record(position)
            val path = ancestors + type
            val stars = star?.let { expandedStars + it } ?: expandedStars
            val cutoffs = expandNested(position = position, type = type, ancestors = path, expandedStars = stars)
            val external = if (star != null) cutoffs - type - star else cutoffs - type
            val remainingCutoffs = cutoffs - type
            // A covered position is still mutable, and a star cutoff may skip sibling upper bounds of that star.
            val isLocallyClean = output.size == before && excluded == excludedBefore && output.size < limit
            val hasActiveSkip = skipped.prefixes.any { prefix -> prefix.startsWithPrefix(position.indices) }
            if (isLocallyClean && !hasActiveSkip) {
                recordClean(type = type, remainingCutoffs = remainingCutoffs, hasSkips = skips != skipsBefore)
            }
            return external
        }

        private fun recordClean(type: KaType, remainingCutoffs: Set<Any>, hasSkips: Boolean) {
            if (remainingCutoffs.isEmpty()) {
                (if (hasSkips) cleanWithSkips else alwaysClean).add(type)
            } else {
                val entries = localClean.getOrPut(type) { mutableListOf() }
                if (entries.size < MAX_LOCAL_CLEAN_ENTRIES) {
                    entries.add(LocalClean(cutoffs = remainingCutoffs, hasSkips = hasSkips))
                }
            }
        }

        private fun record(position: TypePosition) {
            if (covered.contains(position.indices)) excluded++ else output.add(position)
        }

        private fun expandNested(
            position: TypePosition,
            type: KaType,
            ancestors: Set<KaType>,
            expandedStars: Stars,
        ): Set<Any> = buildSet {
            containerTypesOf(type).forEach { container ->
                val containerAncestors = ancestors + container
                if (skipped.starParams.isNotEmpty() && container.usesStarParam(skipped.starParams)) skips++
                container.positions(starParams = skipped.starParams).forEach { child ->
                    if (output.size < limit) {
                        val nested = TypePosition(
                            path = "${position.path} → ${child.path}",
                            type = child.type,
                            indices = position.indices + child.indices,
                            star = child.star,
                        )
                        addAll(visit(nested, containerAncestors, expandedStars))
                    }
                }
            }
        }
    }

    private fun KaClassType.usesStarParam(starParams: Stars): Boolean = allTypeArguments.any { projection ->
        projection !is KaStarTypeProjection && projection.isStar(starParams)
    }

    private fun KaClassType.positions(
        unsubstituted: Stars = emptySet(),
        starParams: Stars = emptySet(),
    ): List<TypePosition> = if (this is KaFunctionType) {
        buildList {
            contextParameterTypes.forEachIndexed { index, type ->
                add(TypePosition("context ${index + 1}", type, size))
            }
            receiverType?.let { add(TypePosition("receiver", it, size)) }
            parameterTypes.forEachIndexed { index, type -> add(TypePosition("parameter ${index + 1}", type, size)) }
            add(TypePosition("return", returnType, size))
        }
    } else {
        allTypeArguments.flatMapIndexed { index, projection ->
            val isStar = projection.isStar(starParams)
            val star = if (isStar) templateParameter(index) else null
            val bounds = if (isStar) {
                starArgumentBounds(
                    exposed = this,
                    index = index,
                    unsubstituted = unsubstituted,
                    starParams = starParams,
                )
            } else {
                projection.type?.let(::listOf).orEmpty()
            }
            bounds.map {
                TypePosition(path = "argument ${index + 1}", type = it, indices = listOf(index), star = star)
            }
        }
    }

    // Convert a path through written type arguments to paths through the expanded semantic type.
    private fun expandedPaths(type: KaType, path: List<Int>): List<List<Int>> {
        val index = path.firstOrNull() ?: return listOf(emptyList())
        val expanded = with(session) { type.lowerBoundIfFlexible() }
        val written = expanded.abbreviation ?: expanded as? KaClassType
        val argument = written?.argumentType(index)
        return argument?.let {
            expandedArgumentPaths(written = written, argument = it, index = index, suffix = path.drop(1))
        }.orEmpty()
    }

    private fun expandedArgumentPaths(
        written: KaClassType,
        argument: KaType,
        index: Int,
        suffix: List<Int>,
    ): List<List<Int>> {
        val prefixes = argumentPrefixes(written, index)
        val suffixes = expandedPaths(argument, suffix)
        return prefixes.asSequence()
            .flatMap { prefix -> suffixes.asSequence().map { prefix + it } }
            .take(MAX_COVERAGE_PATHS)
            .toList()
    }

    internal fun exposesMutable(written: KaType, exposed: KaType, path: List<Int>): Boolean =
        exposesMutable(written = written, exposed = exposed, path = path, visited = emptySet())

    private fun exposesMutable(
        written: KaType,
        exposed: KaType,
        path: List<Int>,
        visited: Set<ExposureState>,
    ): Boolean {
        val index = path.firstOrNull() ?: return isMutableCollection(exposed)
        val state = ExposureState(written = written, target = exposed, path = path, isTemplate = false)
        return if (state in visited || state in failedExposures) {
            false
        } else {
            val nextVisited = visited + state
            val unwrapped = exposed.unwrap()
            val hasMutableBound = (unwrapped is KaCapturedType || unwrapped is KaTypeParameterType) &&
                with(session) { unwrapped.directSupertypes.toList() }.any { bound ->
                    exposesMutable(written = written, exposed = bound, path = path, visited = nextVisited)
                }
            val suffix = path.drop(1)
            val isExposed = hasMutableBound || classTypesOf(written).any { source ->
                classTypesOf(exposed).any { target ->
                    alignedPathExposesMutable(
                        written = source,
                        exposed = target,
                        path = listOf(index) + suffix,
                        visited = nextVisited,
                    )
                }
            }
            if (!isExposed && visited.isEmpty()) failedExposures.add(state)
            isExposed
        }
    }

    private fun alignedPathExposesMutable(
        written: KaClassType,
        exposed: KaClassType,
        path: List<Int>,
        visited: Set<ExposureState>,
    ): Boolean {
        val index = path.firstOrNull() ?: return false
        val suffix = path.drop(1)
        return if (written.classId == exposed.classId) {
            sameClassifierExposesMutable(
                written = written,
                exposed = exposed,
                path = path,
                visited = visited,
            )
        } else {
            val wider = written.supertypeWithClassifier(exposed.classId)
            if (wider == null) {
                // A callback input can narrow. Follow the written argument through the exposed class's declaration.
                narrowedPathExposesMutable(written = written, exposed = exposed, path = path, visited = visited)
            } else {
                written.widenedArgumentPaths(exposed.classId, index).any { prefix ->
                    exposesMutable(
                        written = wider,
                        exposed = exposed,
                        path = prefix + suffix,
                        visited = visited,
                    )
                }
            }
        }
    }

    private fun sameClassifierExposesMutable(
        written: KaClassType,
        exposed: KaClassType,
        path: List<Int>,
        visited: Set<ExposureState>,
    ): Boolean {
        val index = path.firstOrNull() ?: return false
        val writtenBounds = projectionBounds(written, index)
        val exposedBounds = projectionBounds(exposed, index)
        val suffix = path.drop(1)
        return writtenBounds.any { argument ->
            exposedBounds.any { target ->
                exposesMutable(written = argument, exposed = target, path = suffix, visited = visited)
            }
        }
    }

    internal fun projectionBounds(owner: KaClassType, index: Int): List<KaType> =
        when (val projection = owner.allTypeArguments.getOrNull(index)) {
            is KaStarTypeProjection -> starArgumentBounds(owner, index)
            is KaTypeArgumentWithVariance -> listOf(projection.type)
            null -> emptyList()
        }

    private fun KaClassType.templateParameter(index: Int): KaTypeParameterSymbol? = with(session) {
        val template = symbol.defaultType as? KaClassType
        (template?.argumentType(index)?.unwrap() as? KaTypeParameterType)?.symbol
    }

    internal fun starArgumentBounds(
        exposed: KaClassType,
        index: Int,
        unsubstituted: Stars = emptySet(),
        starParams: Stars = emptySet(),
    ): List<KaType> = starBoundsCache.getOrPut(
        StarBoundsKey(exposed = exposed, index = index, unsubstituted = unsubstituted, starParams = starParams),
    ) {
        computeStarArgumentBounds(
            exposed = exposed,
            index = index,
            unsubstituted = unsubstituted,
            starParams = starParams,
        )
    }

    private fun computeStarArgumentBounds(
        exposed: KaClassType,
        index: Int,
        unsubstituted: Stars,
        starParams: Stars,
    ): List<KaType> = with(session) {
        val template = exposed.symbol.defaultType as? KaClassType ?: return emptyList()
        val parameter = (template.argumentType(index)?.unwrap() as? KaTypeParameterType)?.symbol ?: return emptyList()
        val exposedQualifiers = exposed.qualifiers.associateBy { it.symbol }
        val substitutor = buildSubstitutor {
            template.qualifiers.forEach { qualifier ->
                val projections = exposedQualifiers[qualifier.symbol]?.typeArguments.orEmpty()
                qualifier.typeArguments.zip(projections).forEach { (paramProjection, actualProjection) ->
                    val paramSymbol = (paramProjection.type?.unwrap() as? KaTypeParameterType)?.symbol
                    val isInvariant = actualProjection is KaTypeArgumentWithVariance &&
                        actualProjection.variance == Variance.INVARIANT &&
                        !actualProjection.isStar(starParams)
                    if (paramSymbol != null && paramSymbol !in unsubstituted && isInvariant) {
                        substitution(paramSymbol, actualProjection.type)
                    }
                }
            }
        }
        parameter.upperBounds.map { substitutor.substitute(it) }
    }

    // Project the occurrence before substituting actual types. A fixed supertype argument has no dependency on
    // the written argument, even if the two types are equal.
    private fun KaClassType.widenedArgumentPaths(superclass: ClassId, index: Int): List<List<Int>> {
        val template = with(session) { symbol.defaultType as? KaClassType }
        val parameter = template?.argumentType(index) as? KaTypeParameterType
        val supertype = parameter?.let { template.supertypeWithClassifier(superclass) }
        return if (parameter == null || supertype == null) {
            emptyList()
        } else {
            pathsToBounded(supertype, parameter.symbol, followStars = false).paths
        }
    }

    // Check the exposed declaration's generic supertype for dependencies on its own and enclosing type parameters.
    private fun narrowedPathExposesMutable(
        written: KaClassType,
        exposed: KaClassType,
        path: List<Int>,
        visited: Set<ExposureState>,
    ): Boolean {
        val template = with(session) { exposed.symbol.defaultType as? KaClassType }
        val supertype = template?.supertypeWithClassifier(written.classId) ?: return false
        val exposedQualifiers = exposed.qualifiers.associateBy { it.symbol }
        val arguments = template.qualifiers.flatMap { qualifier ->
            val projections = exposedQualifiers[qualifier.symbol]?.typeArguments.orEmpty()
            qualifier.typeArguments.zip(projections) { parameter, projection ->
                (parameter.type?.unwrap() as? KaTypeParameterType)?.let { it.symbol to projection }
            }.filterNotNull()
        }.toMap()
        // The instantiated supertype supplies the bounds of forwarded stars along the same occurrence path.
        val instantiated = if (arguments.values.any { it is KaStarTypeProjection }) {
            exposed.supertypeWithClassifier(written.classId)
        } else {
            null
        }
        return templatePathExposesMutable(
            written = written,
            template = supertype,
            instantiated = instantiated,
            path = path,
            context = NarrowedContext(arguments = arguments, visited = visited),
        )
    }

    // A path that ends inside the template lands on a fixed argument, which has no dependency on the written one.
    private fun templatePathExposesMutable(
        written: KaType,
        template: KaType,
        instantiated: KaType?,
        path: List<Int>,
        context: NarrowedContext,
    ): Boolean {
        val state = ExposureState(
            written = written,
            target = template,
            path = path,
            isTemplate = true,
        )
        if (state in context.visited) return false
        val nextContext = context.copy(visited = context.visited + state)
        val parameter = (template.unwrap() as? KaTypeParameterType)?.symbol
        return when {
            parameter != null -> {
                val projection = nextContext.arguments[parameter]
                val argument = if (projection is KaStarTypeProjection) instantiated else projection?.type
                argument?.let(::starBounds).orEmpty().any { bound ->
                    exposesMutable(written = written, exposed = bound, path = path, visited = nextContext.visited)
                }
            }

            path.isEmpty() -> {
                false
            }

            else -> {
                classTypesOf(written).any { source ->
                    classTypesOf(template).any { target ->
                        alignedTemplateExposesMutable(
                            written = source,
                            template = target,
                            instantiated = instantiated,
                            path = path,
                            context = nextContext,
                        )
                    }
                }
            }
        }
    }

    private fun alignedTemplateExposesMutable(
        written: KaClassType,
        template: KaClassType,
        instantiated: KaType?,
        path: List<Int>,
        context: NarrowedContext,
    ): Boolean {
        val index = path.firstOrNull() ?: return false
        val suffix = path.drop(1)
        val aligned = template.viewedAs(written.classId)
        return if (aligned == null) {
            // Contravariance can make the written classifier narrower at a nested level.
            val wider = written.supertypeWithClassifier(template.classId)
            wider != null && written.widenedArgumentPaths(template.classId, index).any { prefix ->
                templatePathExposesMutable(
                    written = wider,
                    template = template,
                    instantiated = instantiated,
                    path = prefix + suffix,
                    context = context,
                )
            }
        } else {
            val argument = written.argumentType(index)
            val templateArgument = aligned.argumentType(index)
            val instantiatedArgument = instantiated?.let(::classTypesOf).orEmpty().firstNotNullOfOrNull { type ->
                type.viewedAs(written.classId)?.argumentType(index)
            }
            argument != null && templateArgument != null &&
                templatePathExposesMutable(
                    written = argument,
                    template = templateArgument,
                    instantiated = instantiatedArgument,
                    path = suffix,
                    context = context,
                )
        }
    }

    // A forwarded star reaches the path as a captured type, whose supertypes are the parameter's substituted bounds.
    // Walk those, since a captured type has no type arguments of its own, while preserving flexible platform types.
    private fun starBounds(type: KaType): List<KaType> = with(session) {
        val captured = type.unwrap() as? KaCapturedType
        if (captured != null) captured.directSupertypes.toList() else listOf(type)
    }

    private fun KaClassType.viewedAs(classifier: ClassId): KaClassType? =
        takeIf { it.classId == classifier } ?: supertypeWithClassifier(classifier)

    private fun KaType.supertypeWithClassifier(classId: ClassId): KaClassType? = with(session) {
        allSupertypes.flatMap(::classTypesOf).firstOrNull { it.classId == classId }
    }

    private data class ExposureState(
        val written: KaType,
        val target: KaType,
        val path: List<Int>,
        val isTemplate: Boolean,
    )

    private data class NarrowedContext(
        val arguments: Map<KaTypeParameterSymbol, KaTypeProjection>,
        val visited: Set<ExposureState>,
    )
}

// The most positions one collection reports, which bounds the work on exponentially expanding types.
internal const val MAX_MUTABLE_POSITIONS = 64

// The most paths one coverage or exclusion list keeps. It is larger than the reporting limit because these paths decide
// whether a position is reported at all. Dropping coverage past it can only duplicate a finding, but a dropped
// exclusion could hide one, so an exclusion list that overflows is never used.
internal const val MAX_COVERAGE_PATHS = 1024

// The most types one path search expands, for bounds whose stars all reach each other.
private const val MAX_PATH_VISITS = 4096

// The most memo entries checked across one path search, preventing quadratic scans on large star sets.
private const val MAX_PATH_LOOKUPS = MAX_PATH_VISITS * 16

// The most prefixed path entries materialized in one path search, bounding memory on deep chains.
private const val MAX_PATH_WORK = MAX_COVERAGE_PATHS * 64

// The most active-cutoff clean entries stored per type inside a single PositionCollector run.
private const val MAX_LOCAL_CLEAN_ENTRIES = 16

// The most semantic exposure probes attempted for one written type reference in a function-value header.
private const val MAX_EXPOSURE_PROBES = MAX_COVERAGE_PATHS * 4

private typealias Stars = Set<KaTypeParameterSymbol>

internal fun KaTypeProjection.isStar(starParams: Set<KaTypeParameterSymbol>): Boolean =
    if (this is KaStarTypeProjection) {
        true
    } else {
        starParams.isNotEmpty() && (type?.unwrap() as? KaTypeParameterType)?.symbol in starParams
    }

internal tailrec fun KaType.unwrap(): KaType = when (this) {
    is KaFlexibleType -> lowerBound.unwrap()
    is KaDefinitelyNotNullType -> original.unwrap()
    else -> this
}

internal val KaClassType.allTypeArguments: List<KaTypeProjection>
    get() = if (this is KaFunctionType) typeArguments else qualifiers.asReversed().flatMap { it.typeArguments }

internal fun KaClassType.argumentType(index: Int): KaType? = allTypeArguments.getOrNull(index)?.type

// A type parameter of a mutable class, such as MutableEntry.value's V, is not itself a mutable classifier.
private val KaType.hasMutableCollectionClassifier: Boolean
    get() {
        val classId = (this as? KaClassType)?.classId ?: return false
        val fqName = classId.asSingleFqName().asString()
        return fqName.startsWith("kotlin.collections.") && "Mutable" in fqName
    }
