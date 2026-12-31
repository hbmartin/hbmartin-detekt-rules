@file:OptIn(KaExperimentalApi::class)
@file:Suppress("TooManyFunctions")

package me.haroldmartin.detektrules

import org.jetbrains.kotlin.analysis.api.KaExperimentalApi
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.symbols.KaClassLikeSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaTypeAliasSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaTypeParameterSymbol
import org.jetbrains.kotlin.analysis.api.types.KaCapturedType
import org.jetbrains.kotlin.analysis.api.types.KaClassType
import org.jetbrains.kotlin.analysis.api.types.KaDefinitelyNotNullType
import org.jetbrains.kotlin.analysis.api.types.KaDynamicType
import org.jetbrains.kotlin.analysis.api.types.KaErrorType
import org.jetbrains.kotlin.analysis.api.types.KaFlexibleType
import org.jetbrains.kotlin.analysis.api.types.KaFunctionType
import org.jetbrains.kotlin.analysis.api.types.KaIntersectionType
import org.jetbrains.kotlin.analysis.api.types.KaStarTypeProjection
import org.jetbrains.kotlin.analysis.api.types.KaSubstitutor
import org.jetbrains.kotlin.analysis.api.types.KaType
import org.jetbrains.kotlin.analysis.api.types.KaTypeArgumentWithVariance
import org.jetbrains.kotlin.analysis.api.types.KaTypeParameterType
import org.jetbrains.kotlin.analysis.api.types.KaTypeProjection
import org.jetbrains.kotlin.analysis.api.types.buildSubstitutor
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.types.Variance

// Semantic questions about types within a single analysis session. The caller chooses which
// declarations and written positions to inspect and where to report the results.
internal class CollectionTypes(internal val session: KaSession, private val allowed: AllowedCollectionTypes) {
    @Suppress("AvoidVarsExceptWithDelegate")
    var classifications = 0
        private set

    internal val alignment = CollectionTypeAlignment(this)
    private val exposure = CollectionExposure(this)
    private val argumentCoverage = CollectionArgumentCoverage(this)

    @Suppress("AvoidMutableCollections")
    private val starBoundsCache = mutableMapOf<StarBoundsKey, List<KaType>>()

    // Types with no mutable position, per set of skipped and star-aliased parameters. A type clean with neither
    // is clean for every set. A type can be clean and still hide a position behind a cutoff, so walks that track
    // cutoffs keep sets of their own.
    @Suppress("AvoidMutableCollections")
    private val cleanTypes = mutableMapOf<CleanKey, MutableSet<KaType>>()

    // Types known not to be clean, with the parameters that were skipped below them.
    @Suppress("AvoidMutableCollections")
    private val reachingTypes = mutableMapOf<CleanKey, MutableSet<Pair<KaType, Stars>>>()

    @Suppress("AvoidMutableCollections")
    private val provenSearches = mutableMapOf<CleanKey, CollectionReach.Proven>()

    @Suppress("AvoidMutableCollections")
    private val widenedSearches = mutableMapOf<WidenedKey, PathSearch>()

    @Suppress("AvoidMutableCollections")
    private val directMentions = mutableMapOf<Pair<KaType, KaTypeParameterSymbol>, Boolean>()

    @Suppress("AvoidMutableCollections")
    private val starOccurrenceSearches = mutableMapOf<StarOccurrenceKey, List<PathSearch>>()

    internal fun mentions(type: KaType, param: KaTypeParameterSymbol): Boolean =
        directMentions.getOrPut(type to param) {
            val search = pathsToBounded(type, param)
            search.paths.isNotEmpty() || search.isOverflow
        }

    fun isMutableCollection(type: KaType): Boolean {
        classifications++
        return classify(type)
    }

    // Flexible (platform) types from Java interop count only when both bounds are definitely mutable. A type that the
    // configuration allows by name doesn't count, though its type arguments are still looked at.
    private fun classify(type: KaType): Boolean = when (val expanded = type.expandAlias()) {
        is KaErrorType -> false
        is KaFlexibleType -> isMutableCollection(expanded.lowerBound) && isMutableCollection(expanded.upperBound)
        is KaIntersectionType -> expanded.conjuncts.any(::isMutableCollection)
        is KaDefinitelyNotNullType -> isMutableCollection(expanded.original)
        else -> with(session) { isDefinitelyMutableClass(expanded) } && !allowed.allows(session, type, expanded)
    }

    fun exposesMutableAt(
        written: KaType,
        exposed: KaType,
        path: List<Int>,
        implicit: List<List<Int>>,
        isImplicitOverflow: Boolean = false,
    ): Boolean = exposure.exposesMutableAt(
        written = written,
        exposed = exposed,
        path = path,
        implicit = implicit,
        isImplicitOverflow = isImplicitOverflow,
    )

    fun exposesMutable(written: KaType, exposed: KaType, path: List<Int>): Boolean =
        exposure.exposesMutable(written = written, exposed = exposed, path = path)

    data class TypePosition(
        val path: String,
        val type: KaType,
        val indices: List<Int>,
        val star: KaTypeParameterSymbol? = null,
        val starIndices: List<Int>? = null,
    ) {
        constructor(path: String, type: KaType, index: Int) : this(path, type, listOf(index))
    }

    internal data class ImplicitPathsResult(val paths: List<List<Int>>, val isBudgetExhausted: Boolean)

    // Only a concrete argument has a written site. A star in an alias is still implicit
    // after substituting the alias's parameters into its expansion. Mutability inherited
    // solely from an already-written sibling argument does not create a second implicit site.
    fun implicitMutablePaths(
        type: KaClassType,
        writtenArgCount: Int? = null,
        limit: Int = MAX_MUTABLE_POSITIONS,
    ): List<List<Int>> = implicitMutablePathsChecked(type, writtenArgCount, limit).paths

    internal fun implicitMutablePathsChecked(
        type: KaClassType,
        writtenArgCount: Int? = null,
        limit: Int = MAX_MUTABLE_POSITIONS,
    ): ImplicitPathsResult {
        val written = type.abbreviation ?: type
        val isFullyWritten = written == type && type.allTypeArguments.withIndex().all { (index, argument) ->
            argument.type != null && (writtenArgCount == null || index < writtenArgCount)
        }
        return if (isFullyWritten) {
            ImplicitPathsResult(paths = emptyList(), isBudgetExhausted = false)
        } else {
            val template = implicitTemplate(type, writtenArgCount)
            val collected = mutableArgumentsChecked(
                root = template.root,
                limit = limit,
                skipped = template.skipped,
                isStoppingOnExhaustion = false,
            )
            ImplicitPathsResult(
                paths = collected.positions.map { it.indices },
                isBudgetExhausted = collected.isBudgetExhausted,
            )
        }
    }

    fun siblingStarCovered(type: KaClassType, written: CoveredPositions): CoveredPositions =
        argumentCoverage.siblingStarCovered(type = type, written = written)

    fun argumentsCovered(written: KaClassType, covered: List<CoveredPositions>): CoveredPositions =
        argumentCoverage.argumentsCovered(written = written, covered = covered)

    // The paths to `param` in a declared bound of `star`. `substituted` are the parameters of the star's class that
    // stand for an argument there, unlike those of a star or a projected argument.
    internal fun pathsBelowStar(
        bound: KaType,
        param: KaTypeParameterSymbol,
        star: KaTypeParameterSymbol,
        substituted: Stars,
        isExcludingCutoffs: Boolean = false,
    ): PathSearch = PathFinder(
        parameter = param,
        isFollowingStars = true,
        isExcludingCutoffs = isExcludingCutoffs,
        starParams = emptySet(),
        substituted = substituted,
    ).search(bound, setOf(star))

    private fun starOccurrenceSearches(
        star: KaTypeParameterSymbol,
        param: KaTypeParameterSymbol,
        substituted: Stars,
    ): List<PathSearch> = starOccurrenceSearches.getOrPut(StarOccurrenceKey(star, param, substituted)) {
        star.upperBounds.map { bound ->
            pathsBelowStar(
                bound = bound,
                param = param,
                star = star,
                substituted = substituted,
                isExcludingCutoffs = true,
            )
        }
    }

    // The mutable positions of `type` that `covered` does not reach. Coverage of another type in the same coordinates
    // must leave them out. Occurrences of `skipped.params` have none, except for those in `skipped.openParams`.
    internal fun uncoveredPositions(
        type: KaType,
        covered: CoveredPositions = CoveredPositions.EMPTY,
        skipped: Skipped = Skipped(),
    ): Uncovered {
        val rootParam = (type.unwrap() as? KaTypeParameterType)?.symbol
        val isRootExpanded = rootParam in skipped.expandedStars || type.matchesCaptured(skipped.expandedCaptured)
        val isRootSkipped = !isRootExpanded && rootParam in skipped.params
        val isUninspected = !isRootExpanded && !isRootSkipped && exposure.hasUninspectedMutableBound(
            root = type,
            skippedParams = skipped.params,
            isTrackingCutoffs = true,
            expandedStars = skipped.expandedStars,
            expandedCaptured = skipped.expandedCaptured,
        )
        return when {
            isRootExpanded -> {
                val isRootOpen = isMutableCollection(type) && !covered.contains(emptyList())
                val root = setOf(emptyList<Int>())
                Uncovered(positions = if (isRootOpen) root else emptySet(), cutoffs = root)
            }

            isRootSkipped -> {
                skipped.openParams[rootParam] ?: Uncovered.NONE
            }

            isUninspected -> {
                Uncovered(isOverflow = true)
            }

            else -> {
                collectUncovered(type = type, covered = covered, skipped = skipped)
            }
        }
    }

    private fun collectUncovered(type: KaType, covered: CoveredPositions, skipped: Skipped): Uncovered {
        val collector = PositionCollector(
            limit = MAX_COVERAGE_PATHS,
            skipped = skipped,
            covered = covered,
            isTrackingCutoffs = true,
            budget = VisitBudget(),
            isStoppingOnExhaustion = true,
        )
        val listed = collector.collect(type)
        val positions = buildSet {
            if (isMutableCollection(type) && !covered.contains(emptyList())) add(emptyList())
            listed.mapTo(this) { it.indices }
        }
        return collector.cutoffLog.settle(
            positions = positions,
            isOverflow = listed.size >= MAX_COVERAGE_PATHS || collector.isBudgetExhausted,
        )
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
        val skipped: Skipped,
        val writtenArgs: Map<KaTypeParameterSymbol, KaType>,
        findExplicit: () -> PathSearch,
    ) {
        val skipPrefixes: List<List<Int>> get() = skipped.prefixes
        val skippedParams: Stars get() = skipped.params
        val starParams: Stars get() = skipped.starParams
        val projectedParams: Stars get() = skipped.projectedParams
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
                    skipped = Skipped(),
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
                val projection = type.allTypeArguments.getOrNull(index)
                val param = templateParameter(type, index)
                val arg = projection?.type
                val isHiddenUpperBound = projection?.isProjected == true &&
                    arg != null &&
                    !isMutableCollection(arg) &&
                    param?.upperBounds.orEmpty().any(::isMutableCollection)
                if (param != null && arg != null && !isHiddenUpperBound) put(param, arg)
            }
        }
        val explicit = PathSearch(
            paths = skipPrefixes.take(MAX_COVERAGE_PATHS),
            isOverflow = skipPrefixes.size > MAX_COVERAGE_PATHS,
        )
        return ImplicitTemplate(
            root = type,
            skipped = Skipped(
                prefixes = skipPrefixes,
                params = writtenArgs.keys,
                rootParams = writtenArgs.keys,
            ),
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
        val projectedParams = aliasProjectedParams(written, alias)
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
            skipped = Skipped(
                params = skippedParams,
                rootParams = skippedParams,
                starParams = starParams,
                projectedParams = projectedParams,
            ),
            writtenArgs = writtenArgs,
        ) {
            skippedParams.map { pathsToBounded(root, it, starParams = starParams) }.combined()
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
        private val cutoffBounds = linkedSetOf<OtherBound>()
        private var cutoffBudget = MAX_PATH_VISITS
        private var explicitWalkBudget = MAX_PATH_VISITS
        private val typesByPath = mutableMapOf<List<Int>, TypesAtPath>()
        private val expandedStarBounds = mutableMapOf<KaTypeParameterSymbol, MutableSet<KaType>>()
        private val starTypes = mutableMapOf<KaType, Boolean>()
        private val finders = mutableMapOf<KaTypeParameterSymbol, PathFinder>()
        private val substitutedParams = containerTypesOf(template.root)
            .flatMap { substitutedParams(type = it, unsubstituted = unsubstitutedParams(it)) }
            .toSet() intersect template.skippedParams
        private val subtrees = mutableMapOf<SubtreeRecoveryKey, CoveredPositions>()
        private val explicitUncovered = mutableMapOf<KaType, Uncovered>()

        // Collect every exclusion before recovering what they hide, since a nested star can share its coordinates
        // with another bound's explicit path.
        fun collect(): CappedImplicitCoverage {
            excluded.addAll(template.explicit.paths)
            collectStars(template.root, emptyList())
            return if (isOverflow) {
                CappedImplicitCoverage(emptySet(), CoveredPositions.EMPTY, isOverflow = true)
            } else {
                val recovered = otherBounds.flatMap(::recover) + cutoffBounds.map(::recoverAtCutoff)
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
                substituted = substitutedParams,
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
                projectedParams = template.projectedParams,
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
                boundSearch.cutoffs.forEach { path ->
                    others.mapTo(cutoffBounds) {
                        OtherBound(bound = it, starPath = starPath, path = path, route = nextRoute)
                    }
                }
                recoverNestedStars(
                    type = bound,
                    prefix = starPath,
                    paths = boundSearch.allExcluded,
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
            return if (colliding == null || colliding.isOverflow) {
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
                    recovered.without(positions = colliding.positions, subtrees = colliding.cutoffs).prepend(fullPath)
                }
            }
        }

        // The explicit paths below a cutoff are not listed, so a prefix there could hide one. Recover the other bound's
        // own positions one by one instead, leaving out those that a written argument reaches.
        private fun recoverAtCutoff(other: OtherBound): CoveredPositions {
            if (cutoffBudget <= 0) return CoveredPositions.EMPTY
            cutoffBudget--
            val fullPath = other.starPath + other.path
            val targets = alignment.typesAtPathWithStars(
                type = other.bound,
                path = other.path,
                expandedStars = other.route,
                starParams = template.starParams,
            )
            val positions = targets.flatMap { (type, route) -> implicitPositions(type, route) }
            return CoveredPositions(exact = positions.map { fullPath + it }.filterNot(::isExplicit).toSet())
        }

        private fun implicitPositions(type: KaType, route: Stars): List<List<Int>> {
            val params = template.skippedParams - route
            val budget = minOf(a = MAX_COVERAGE_PATHS, b = cutoffBudget)
            if (budget <= 0 || (type.unwrap() as? KaTypeParameterType)?.symbol in params) return emptyList()
            val own = if (isMutableCollection(type)) listOf(emptyList<Int>()) else emptyList()
            val nestedLimit = (budget - own.size).coerceAtLeast(0)
            val collected = if (nestedLimit > 0) {
                mutableArgumentsChecked(
                    root = type,
                    limit = nestedLimit,
                    skipped = Skipped(
                        params = params,
                        starParams = template.starParams,
                        projectedParams = template.projectedParams,
                        expandedStars = route,
                    ),
                )
            } else {
                CollectedPositions(positions = emptyList(), isBudgetExhausted = false)
            }
            val result = if (collected.isBudgetExhausted) emptyList() else own + collected.positions.map { it.indices }
            cutoffBudget -= maxOf(a = 1, b = result.size)
            return result
        }

        // True when a written argument at `position` or above it has a mutable type there, or when checking overflows.
        private fun isExplicit(position: List<Int>): Boolean = (0..position.size).any { depth ->
            val reached = typesAlong(position.take(depth))
            reached.isOverflow || reached.types.any { type ->
                val param = (type.unwrap() as? KaTypeParameterType)?.symbol
                val arg = param?.let(template.writtenArgs::get)
                arg != null && reachesMutableAt(arg, position.drop(depth))
            }
        }

        // Every type at a path from the root. Recursive stars expand as often as the path passes through them,
        // bounded by a shared work budget that fails closed on overflow.
        private fun typesAlong(path: List<Int>): TypesAtPath = typesByPath.getOrPut(path) {
            val index = path.lastOrNull()
            if (index == null) {
                TypesAtPath(listOf(template.root))
            } else {
                val parent = typesAlong(path.dropLast(1))
                if (parent.isOverflow) {
                    TypesAtPath.OVERFLOW
                } else {
                    stepTypesAlong(
                        parents = parent.types,
                        index = index,
                        rootParams = if (path.size == 1) template.skippedParams else emptySet(),
                        starParams = template.starParams,
                    )
                }
            }
        }

        private fun stepTypesAlong(
            parents: List<KaType>,
            index: Int,
            rootParams: Stars,
            starParams: Stars,
        ): TypesAtPath {
            val owners = expandWalkContainers(parents) ?: return TypesAtPath.OVERFLOW
            val next = linkedSetOf<KaType>()
            var isOverflow = false
            for (owner in owners) {
                if (explicitWalkBudget <= 0) {
                    isOverflow = true
                    break
                }
                explicitWalkBudget--
                collectStepTargets(
                    owner = owner,
                    index = index,
                    rootParams = rootParams,
                    starParams = starParams,
                    target = next,
                )
            }
            explicitWalkBudget -= next.size
            return if (isOverflow || explicitWalkBudget < 0) TypesAtPath.OVERFLOW else TypesAtPath(next.toList())
        }

        private fun collectStepTargets(
            owner: KaClassType,
            index: Int,
            rootParams: Stars,
            starParams: Stars,
            target: MutableSet<KaType>,
        ) {
            val projection = owner.allTypeArguments.getOrNull(index)
            if (projection?.isStar(starParams) == true) {
                val bounds = starArgumentBounds(
                    exposed = owner,
                    index = index,
                    unsubstituted = rootParams,
                    starParams = starParams,
                    projectedParams = template.projectedParams,
                )
                templateParameter(owner, index)?.let { star ->
                    expandedStarBounds.getOrPut(star) { linkedSetOf() }.addAll(bounds)
                }
                target.addAll(bounds)
            } else {
                projection?.type?.let(target::add)
            }
        }

        // Expands class containers, captured bounds, and non-written type parameter bounds (such as F-bounded stars).
        private fun expandWalkContainers(types: List<KaType>): List<KaClassType>? {
            val result = linkedSetOf<KaClassType>()
            val seen = mutableSetOf<KaType>()
            val queue = ArrayDeque(types)
            while (queue.isNotEmpty()) {
                if (explicitWalkBudget <= 0) return null
                explicitWalkBudget--
                val current = queue.removeFirst()
                if (!seen.add(current)) continue
                val unwrapped = current.unwrap()
                if (unwrapped is KaTypeParameterType && unwrapped.symbol !in template.writtenArgs) {
                    queue.addAll(expandedStarBounds[unwrapped.symbol].orEmpty())
                    queue.addAll(with(session) { unwrapped.directSupertypes.toList() })
                } else {
                    result.addAll(alignment.alignedContainers(current))
                }
            }
            return result.toList()
        }

        // Follows one written argument along `path`, unrolling any recursive stars inside it under the shared budget.
        private fun reachesMutableAt(root: KaType, path: List<Int>): Boolean {
            var current = listOf(root)
            var isOverflow = false
            var depth = 0
            while (depth < path.size && !isOverflow && current.isNotEmpty()) {
                val step = stepTypesAlong(
                    parents = current,
                    index = path[depth],
                    rootParams = emptySet(),
                    starParams = emptySet(),
                )
                isOverflow = step.isOverflow
                current = step.types
                depth++
            }
            return isOverflow || current.any(::isMutableCollection)
        }

        // Mutable positions of any explicit argument at `fullPath` or an ancestor, shifted relative to `fullPath`.
        // They overflow when any such argument does, and the recovery is dropped then.
        private fun collidingExplicitPositions(fullPath: List<Int>): Uncovered {
            val colliding = (0..fullPath.size).flatMap { len ->
                val suffix = fullPath.drop(len)
                explicitAtPath[fullPath.subList(fromIndex = 0, toIndex = len)].orEmpty().map { argType ->
                    explicitUncovered.getOrPut(argType) { uncoveredPositions(argType) }.below(suffix)
                }
            }
            return Uncovered(
                positions = colliding.flatMap { it.positions }.toSet(),
                cutoffs = colliding.flatMap { it.cutoffs }.toSet(),
                isOverflow = colliding.any { it.isOverflow },
            )
        }

        // Recover one other bound's implicit positions at an excluded path, checking each argument independently
        // when capped so clean siblings and non-mutable container roots never hide explicit sibling positions.
        private fun implicitSubtree(type: KaType, crossExcluded: Set<List<Int>>, route: Stars): CoveredPositions {
            val params = template.skippedParams - route
            val isSkipped = (type.unwrap() as? KaTypeParameterType)?.symbol in params || subtreeBudget <= 0
            if (isSkipped) return CoveredPositions.EMPTY
            subtreeBudget--
            val own = if (isMutableCollection(type) && emptyList<Int>() !in crossExcluded) {
                setOf(emptyList<Int>())
            } else {
                emptySet()
            }
            val collected = mutableArgumentsChecked(
                root = type,
                skipped = Skipped(
                    prefixes = crossExcluded.toList(),
                    params = params,
                    starParams = template.starParams,
                    projectedParams = template.projectedParams,
                    expandedStars = route,
                ),
            )
            return when {
                collected.isBudgetExhausted -> {
                    CoveredPositions.EMPTY
                }

                collected.positions.size < MAX_MUTABLE_POSITIONS -> {
                    CoveredPositions(exact = own + collected.positions.map { it.indices })
                }

                else -> {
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
                    starArgumentBounds(
                        exposed = container,
                        index = index,
                        starParams = template.starParams,
                        projectedParams = template.projectedParams,
                    )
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
            val params = template.skippedParams - route
            if ((argType.unwrap() as? KaTypeParameterType)?.symbol in params) return CoveredPositions.EMPTY
            val argOwn = if (isMutableCollection(argType) && emptyList<Int>() !in childCross) {
                setOf(emptyList<Int>())
            } else {
                emptySet()
            }
            val collected = mutableArgumentsChecked(
                root = argType,
                skipped = Skipped(
                    prefixes = childCross.toList(),
                    params = params,
                    starParams = template.starParams,
                    projectedParams = template.projectedParams,
                    expandedStars = route,
                ),
            )
            return when {
                collected.isBudgetExhausted -> {
                    CoveredPositions.EMPTY
                }

                collected.positions.size < MAX_MUTABLE_POSITIONS -> {
                    CoveredPositions(exact = argOwn + collected.positions.map { it.indices })
                }

                else -> {
                    cappedArgPrefix(argType = argType, argOwn = argOwn, childCross = childCross, route = route)
                }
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

    // What a type's own coverage does not reach: single positions, and the subtrees at `cutoffs`, where the search
    // stopped above a mutable position it did not list. An overflowed result is missing some of them. At `recurrences`
    // the type that all these bounds belong to occurs again, with whatever they have left together. At `dependents`
    // another type hides it, so everything there is cut off when they have anything left.
    internal data class Uncovered(
        val positions: Set<List<Int>> = emptySet(),
        val cutoffs: Set<List<Int>> = emptySet(),
        val recurrences: Set<List<Int>> = emptySet(),
        val dependents: Set<List<Int>> = emptySet(),
        val isOverflow: Boolean = false,
    ) {
        val isEmpty: Boolean
            get() = positions.isEmpty() && cutoffs.isEmpty() && !isOverflow

        companion object {
            val NONE = Uncovered()

            // Everything from the root on.
            val ALL = Uncovered(cutoffs = setOf(emptyList()))
        }
    }

    // The same relative to `path`. Below a cutoff nothing was searched, so there the whole subtree is cut off.
    private fun Uncovered.below(path: List<Int>): Uncovered = copy(
        positions = positions.filter { it.startsWithPrefix(path) }.map { it.drop(path.size) }.toSet(),
        cutoffs = cutoffs.filter { it.startsWithPrefix(path) || path.startsWithPrefix(it) }
            .map { it.drop(path.size) }
            .toSet(),
    )

    // An alias's parameter can occur at several positions in its expansion or can disappear entirely.
    internal fun argumentSearch(written: KaClassType, index: Int): PathSearch {
        val alias = written.symbol as? KaTypeAliasSymbol
        val parameter = alias?.run { typeParameters.getOrNull(index) }
        return when {
            alias == null -> PathSearch(listOf(listOf(index)))
            parameter == null -> PathSearch(emptyList())
            else -> pathsToBounded(type = alias.expandedType, parameter = parameter)
        }
    }

    fun alignCovered(
        source: KaType?,
        target: KaType?,
        covered: CoveredPositions,
        keepsTargetLower: Boolean = true,
        polarity: Variance = Variance.OUT_VARIANCE,
    ): CoveredPositions = alignment.alignCovered(
        source = source,
        target = target,
        covered = covered,
        keepsTargetLower = keepsTargetLower,
        polarity = polarity,
    )

    fun alignParts(
        parts: List<CollectionTypeAlignment.Part>,
        target: KaType?,
        keepsTargetLower: Boolean = true,
        polarity: Variance = Variance.OUT_VARIANCE,
    ): CoveredPositions = alignment.alignParts(
        parts = parts,
        target = target,
        keepsTargetLower = keepsTargetLower,
        polarity = polarity,
    )

    fun hasConjuncts(type: KaType): Boolean = alignment.hasConjuncts(type)

    fun alignToClassifier(source: KaType?, target: ClassId, covered: CoveredPositions): CoveredPositions =
        alignment.alignToClassifier(source = source, target = target, covered = covered)

    fun supertypeView(type: KaType?, classifier: ClassId): KaClassType? =
        alignment.supertypeView(type = type, classifier = classifier)

    fun canProject(input: KaType, template: KaType): Boolean = alignment.canProject(input = input, template = template)

    @Suppress("LongParameterList")
    fun projectCovered(
        input: KaType,
        covered: CoveredPositions,
        template: KaType,
        actualInput: KaType? = null,
        initialPolarity: Variance = Variance.OUT_VARIANCE,
        initialCoord: CollectionCapturedVariance.CapturedCoord = CollectionCapturedVariance.CapturedCoord.NONE,
        initialInputPolarity: Variance = Variance.OUT_VARIANCE,
    ): CoveredPositions = alignment.projectCovered(
        input = input,
        covered = covered,
        template = template,
        actualInput = actualInput,
        initialPolarity = initialPolarity,
        initialCoord = initialCoord,
        initialInputPolarity = initialInputPolarity,
    )

    // Paths to one or more parameters, plus any star-cutoff paths when excluding uninspected recursive stars.
    // An overflowed search lists only some of them, so its paths can add coverage but must not be the only exclusions.
    // With `hasConjuncts`, one leads through a star with several bounds, where another bound can share it.
    data class PathSearch(
        val paths: List<List<Int>>,
        val cutoffs: List<List<Int>> = emptyList(),
        val isOverflow: Boolean = false,
        val hasConjuncts: Boolean = false,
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
    private class PathContext {
        val memos = mutableMapOf<KaTypeParameterSymbol, MutableMap<KaType, MutableList<PathMemoEntry>>>()

        // Whether a normalized type names a parameter, in what is written there or in the declared bounds of its stars.
        val naming = mutableMapOf<Pair<KaTypeParameterSymbol, KaType>, Boolean>()
        var namingBudget = MAX_PATH_VISITS

        // The types on the current route, as a walk of the mutable positions sees them. Shared by all finders.
        val ancestors = mutableSetOf<KaType>()
        var visitBudget = MAX_PATH_VISITS
        var lookupBudget = MAX_PATH_LOOKUPS
        var pathWorkBudget = MAX_PATH_WORK
        var isAborted = false
        var cycleCuts = 0
    }

    // Finds `parameter` in a template, where a type can recur without being the same type: the parameters of a class
    // stand for other arguments each time. `PositionCollector` stops only at the same type, so every template comes
    // with its `concrete` form, which has the arguments that the collector sees. In that form the `substituted`
    // parameters of the root are marked, because the same parameters occur unsubstituted further down.
    @Suppress("AvoidMutableCollections", "AvoidVarsExceptWithDelegate", "LongParameterList")
    private inner class PathFinder(
        private val parameter: KaTypeParameterSymbol,
        private val isFollowingStars: Boolean,
        private val isExcludingCutoffs: Boolean,
        private val starParams: Stars,
        private val substituted: Stars = emptySet(),
        private val context: PathContext = PathContext(),
    ) {
        // Results per template type, reused on every route that agrees on the stars that search met. Entries are only
        // stored when `cycleCuts` did not change, so each memoized result is independent of `concrete` and `ancestors`.
        private val memo = context.memos.getOrPut(parameter) { mutableMapOf() }

        fun search(type: KaType, expandedStars: Stars): PathSearch {
            if (context.isAborted) return PathSearch(paths = emptyList(), isOverflow = true)
            val concrete = if (isFollowingStars) markArguments(type, substituted) else type
            val found = find(type = type, concrete = concrete, expandedStars = expandedStars)
            val isOverflow = context.isAborted ||
                found.isCut ||
                found.paths.size > MAX_COVERAGE_PATHS ||
                found.cutoffs.size > MAX_COVERAGE_PATHS
            return PathSearch(
                paths = found.paths.take(MAX_COVERAGE_PATHS),
                cutoffs = found.cutoffs.take(MAX_COVERAGE_PATHS),
                isOverflow = isOverflow,
                hasConjuncts = found.hasConjuncts,
            )
        }

        // A star expands only once per route, so a result depends on the route only through the stars it met. Reuse it
        // on every route that agrees on those, bounded by visit, lookup, and path-materialization budgets.
        private fun find(type: KaType, concrete: KaType, expandedStars: Stars): FoundPaths {
            val unwrapped = type.unwrap()
            val ancestor = concrete.unwrap()
            return when {
                context.isAborted -> {
                    FoundPaths.NONE
                }

                unwrapped is KaTypeParameterType -> {
                    if (unwrapped.symbol == parameter) FoundPaths.HERE else FoundPaths.NONE
                }

                ancestor in context.ancestors -> {
                    context.cycleCuts++
                    if (isExcludingCutoffs && namesParameter(unwrapped)) {
                        FoundPaths(paths = emptyList(), cutoffs = listOf(emptyList()), met = emptySet())
                    } else {
                        FoundPaths.NONE
                    }
                }

                else -> {
                    lookup(unwrapped, expandedStars)
                        ?: compute(type = unwrapped, concrete = ancestor, expandedStars = expandedStars)
                }
            }
        }

        private fun lookup(type: KaType, expandedStars: Stars): FoundPaths? {
            val entries = memo[type] ?: return null
            var match: FoundPaths? = null
            var index = 0
            while (match == null && index < entries.size) {
                if (context.lookupBudget <= 0) {
                    context.isAborted = true
                    match = FoundPaths.NONE
                } else {
                    context.lookupBudget--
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

        private fun compute(type: KaType, concrete: KaType, expandedStars: Stars): FoundPaths {
            if (context.visitBudget <= 0) {
                context.isAborted = true
                return FoundPaths.NONE
            }
            context.visitBudget--
            context.ancestors.add(concrete)
            val cutsBefore = context.cycleCuts
            val found = collectPaths(type = type, concrete = concrete, expandedStars = expandedStars)
            context.ancestors.remove(concrete)
            if (!context.isAborted && context.cycleCuts == cutsBefore) {
                memo.getOrPut(type) { mutableListOf() }
                    .add(PathMemoEntry(met = found.met, blocked = found.met intersect expandedStars, result = found))
            }
            return found
        }

        // A type with too many paths keeps the first ones and is marked as cut, so the types around it still see them.
        // Its remaining arguments are searched anyway, because the memo needs every star they meet; an aborted search
        // never memoizes and stops immediately.
        private fun collectPaths(type: KaType, concrete: KaType, expandedStars: Stars): FoundPaths {
            val paths = linkedSetOf<List<Int>>()
            val cutoffs = linkedSetOf<List<Int>>()
            val met = mutableSetOf<KaTypeParameterSymbol>()
            var isCut = false
            var hasConjuncts = false
            for (container in templateContainers(type = type, concrete = concrete)) {
                if (context.isAborted) break
                if (!isUnrelatedStarContainer(container.template)) {
                    for (index in container.template.allTypeArguments.indices) {
                        if (context.isAborted) break
                        val nested = argumentPaths(container = container, index = index, expandedStars = expandedStars)
                        nested.forEach { found ->
                            met.addAll(found.met)
                            hasConjuncts = hasConjuncts || found.hasConjuncts
                            val hasAllPaths = appendPrefixed(index = index, source = found.paths, target = paths)
                            val hasAllCutoffs = appendPrefixed(index = index, source = found.cutoffs, target = cutoffs)
                            isCut = isCut || found.isCut || !hasAllPaths || !hasAllCutoffs
                        }
                    }
                }
            }
            return FoundPaths(
                paths = paths.toList(),
                cutoffs = cutoffs.toList(),
                met = met,
                isCut = isCut,
                hasConjuncts = hasConjuncts,
            )
        }

        private fun isUnrelatedStarContainer(template: KaClassType): Boolean = isFollowingStars &&
            template.allTypeArguments.any { it.isStar(starParams) } &&
            !namesParameter(template)

        // False when the target filled up or the work budget ran out before every suffix was added.
        private fun appendPrefixed(index: Int, source: List<List<Int>>, target: MutableSet<List<Int>>): Boolean {
            var added = 0
            while (added < source.size && hasRoom(target)) {
                context.pathWorkBudget--
                target.add(listOf(index) + source[added])
                added++
            }
            return added == source.size
        }

        private fun hasRoom(target: Set<List<Int>>): Boolean {
            if (context.pathWorkBudget <= 0) context.isAborted = true
            return !context.isAborted && target.size <= MAX_COVERAGE_PATHS
        }

        // Substitution keeps the structure of a type, except where it replaces a parameter or collapses identical
        // intersection conjuncts. Skip synthetic argument markers and match concrete containers in order by symbol.
        private fun templateContainers(type: KaType, concrete: KaType): List<TemplateContainer> {
            val templates = containerTypesOf(type)
            if (concrete === type || templates.isEmpty()) {
                return templates.map { TemplateContainer(template = it, concrete = it) }
            }
            val concretes = containerTypesOf(concrete).filterNot(KaClassType::isArgumentMarker)
            var cursor = 0
            return templates.map { template ->
                val next = (cursor..<concretes.size).firstOrNull { concretes[it].symbol == template.symbol }
                val match = if (next != null) {
                    cursor = next + 1
                    concretes[next]
                } else {
                    concretes.firstOrNull { it.symbol == template.symbol }
                }
                TemplateContainer(template = template, concrete = match ?: template)
            }
        }

        private fun argumentPaths(container: TemplateContainer, index: Int, expandedStars: Stars): List<FoundPaths> {
            val argument = container.template.allTypeArguments.getOrNull(index)
            val isStar = argument?.isStar(starParams) == true
            val argType = if (isStar) null else argument?.type
            val star = if (isFollowingStars && isStar) templateParameter(container.template, index) else null
            return when {
                argType != null -> {
                    listOf(
                        findArgument(
                            type = argType,
                            container = container,
                            index = index,
                            expandedStars = expandedStars,
                        ),
                    )
                }

                star == null -> {
                    emptyList()
                }

                else -> {
                    starArgumentPaths(container = container, index = index, star = star, expandedStars = expandedStars)
                }
            }
        }

        private fun findArgument(
            type: KaType,
            container: TemplateContainer,
            index: Int,
            expandedStars: Stars,
        ): FoundPaths = find(
            type = type,
            concrete = container.concrete.argumentType(index) ?: type,
            expandedStars = expandedStars,
        )

        private fun starArgumentPaths(
            container: TemplateContainer,
            index: Int,
            star: KaTypeParameterSymbol,
            expandedStars: Stars,
        ): List<FoundPaths> {
            val met = FoundPaths.NONE.copy(met = setOf(star))
            if (star in expandedStars) {
                val hasCutoff = isExcludingCutoffs && namesParameter(container.template)
                return listOf(if (hasCutoff) met.copy(cutoffs = listOf(emptyList())) else met)
            }
            val bounds = starArgumentBounds(
                exposed = container.template,
                index = index,
                starParams = starParams,
                shadowed = parameter,
            )
            val concretes = starArgumentBounds(exposed = container.concrete, index = index, starParams = starParams)
            val substituted = bounds.zip(concretes) { bound, concrete ->
                if (context.isAborted) {
                    met
                } else {
                    find(type = bound, concrete = concrete, expandedStars = expandedStars + star)
                }
            }
            val declaredBounds = star.upperBounds.zip(concretes)
            val projected = if (context.isAborted) {
                emptyList()
            } else {
                projectedPaths(
                    container = container,
                    star = star,
                    bounds = declaredBounds,
                    expandedStars = expandedStars,
                )
            }
            val nestedStars = if (isExcludingCutoffs && !context.isAborted) {
                nestedStarCutoffs(
                    container = container,
                    star = star,
                    bounds = declaredBounds,
                    hasSubstitutedHit = bounds.zip(substituted).any { (bound, found) ->
                        reachesParameter(bound, found)
                    },
                    expandedStars = expandedStars,
                )
            } else {
                emptyList()
            }
            return (projected + nestedStars + substituted + met).map { found ->
                val isShared = bounds.size > 1 && isHit(found)
                found.copy(hasConjuncts = found.hasConjuncts || isShared)
            }
        }

        // A projected sibling (`Inner<out A, *>`) stays its own parameter in the star's bounds. When that argument
        // reaches `parameter`, so does each occurrence of the sibling's parameter there. That is no position of its
        // own, so a search for the paths to exclude cuts it off instead. `bounds` has the star's declared bounds, each
        // with its concrete form.
        private fun projectedPaths(
            container: TemplateContainer,
            star: KaTypeParameterSymbol,
            bounds: List<Pair<KaType, KaType>>,
            expandedStars: Stars,
        ): List<FoundPaths> {
            val classifier = container.template
            val arguments = classifier.allTypeArguments
            if (arguments.none { it.isProjected }) return emptyList()
            val unsubstituted = unsubstitutedParams(type = classifier, starParams = starParams)
            val searches = arguments.mapIndexedNotNull { argIndex, argument ->
                val argType = if (argument.isProjected) argument.type else null
                val param = argType?.let { templateParameter(classifier, argIndex) }
                val isMentioned = param != null && star in exposingStars(unsubstituted, setOf(param))
                if (param != null && isMentioned && !context.isAborted) {
                    ProjectedSearch(
                        param = param,
                        argType = argType,
                        isContravariant = argument.isContravariant,
                        found = findArgument(
                            type = argType,
                            container = container,
                            index = argIndex,
                            expandedStars = expandedStars,
                        ),
                    )
                } else {
                    null
                }
            }
            val met = searches.map { FoundPaths.NONE.copy(met = it.found.met) }
            val hits = searches.filter { search ->
                if (isExcludingCutoffs) reachesParameter(search.argType, search.found) else isHit(search.found)
            }
            val stars = expandedStars + star
            return when {
                context.isAborted -> {
                    emptyList()
                }

                hits.isEmpty() -> {
                    met
                }

                isExcludingCutoffs -> {
                    val hidden = exposingParams(unsubstituted = unsubstituted, hidden = hits.map { it.param }.toSet())
                    met + findHiddenParams(params = hidden, bounds = bounds, stars = stars)
                }

                else -> {
                    met + hits.filterNot { it.isContravariant }.flatMap { hit ->
                        bounds.map { (bound, concrete) ->
                            finderFor(hit.param).find(bound, concrete, stars).followedBy(hit.found)
                        }
                    }
                }
            }
        }

        // When excluding cutoffs, an invariant argument reaching `parameter` can also be hidden behind an unsubstituted
        // star parameter (a sibling star or self-recurring `star`) mentioned in `star`'s bounds.
        private fun nestedStarCutoffs(
            container: TemplateContainer,
            star: KaTypeParameterSymbol,
            bounds: List<Pair<KaType, KaType>>,
            hasSubstitutedHit: Boolean,
            expandedStars: Stars,
        ): List<FoundPaths> {
            val arguments = container.template.allTypeArguments
            val hasInvariant = arguments.any { !it.isProjected && !it.isStar(starParams) }
            val met = mutableListOf<FoundPaths>()
            val hidden = mutableSetOf<KaTypeParameterSymbol>()
            if (hasSubstitutedHit && star.upperBounds.any { mentions(it, star) }) hidden.add(star)
            if (hasInvariant) {
                val unsubstituted = unsubstitutedParams(type = container.template, starParams = starParams)
                arguments.forEachIndexed { argIndex, argument ->
                    val checked = invariantStarSearch(
                        container = container,
                        argIndex = argIndex,
                        argument = argument,
                        star = star,
                        unsubstituted = unsubstituted,
                        expandedStars = expandedStars,
                    )
                    if (checked != null) {
                        met.add(FoundPaths.NONE.copy(met = checked.first))
                        hidden.addAll(checked.second)
                    }
                }
            }
            return if (context.isAborted || hidden.isEmpty()) {
                met
            } else {
                met + findHiddenParams(params = hidden, bounds = bounds, stars = expandedStars + star)
            }
        }

        // The stars that the search of an invariant argument met, and the parameters in the bounds of `star` that stand
        // for something with that argument in it, if the argument leads to `parameter`.
        @Suppress("LongParameterList")
        private fun invariantStarSearch(
            container: TemplateContainer,
            argIndex: Int,
            argument: KaTypeProjection,
            star: KaTypeParameterSymbol,
            unsubstituted: Stars,
            expandedStars: Stars,
        ): Pair<Stars, List<KaTypeParameterSymbol>>? {
            val isInvariant = !argument.isProjected && !argument.isStar(starParams)
            val argType = if (isInvariant) argument.type else null
            val param = argType?.let { templateParameter(container.template, argIndex) }
            val reaching = if (param == null) emptySet() else reachingUnsubstitutedStars(unsubstituted, param)
            val mentioned = reaching.filter { target -> star.upperBounds.any { mentions(it, target) } }
            return if (argType != null && mentioned.isNotEmpty() && !context.isAborted) {
                val found = findArgument(
                    type = argType,
                    container = container,
                    index = argIndex,
                    expandedStars = expandedStars,
                )
                found.met to if (reachesParameter(argType, found)) mentioned else emptyList()
            } else {
                null
            }
        }

        // A cutoff alone can stand where a type or star that is being searched occurs again, which adds no way to
        // `parameter`. So when the search found nothing else, whether `type` names `parameter` decides.
        private fun reachesParameter(type: KaType, found: FoundPaths): Boolean = when {
            context.isAborted || found.isCut || found.paths.isNotEmpty() -> true
            found.cutoffs.isEmpty() -> false
            else -> namesParameter(type)
        }

        // Whether `parameter` is written in `type`, or in the declared bounds of its stars and of theirs. A type leads
        // to `parameter` in no other way, because substitution only puts the arguments of that same type into those
        // bounds. A bound can also name a parameter of its own class that an argument stands for, which keeps a
        // cutoff and never drops one. Bounded by `context.namingBudget`, failing closed on exhaustion.
        private fun namesParameter(type: KaType): Boolean =
            context.naming[parameter to normalizeForNaming(type)] ?: NameSearch().find(type)

        private tailrec fun normalizeForNaming(type: KaType): KaType = when {
            type is KaDefinitelyNotNullType -> normalizeForNaming(type.original)
            type is KaClassType && type.symbol is KaTypeAliasSymbol -> normalizeForNaming(type.expandAlias())
            else -> type
        }

        @Suppress("AvoidMutableCollections", "AvoidVarsExceptWithDelegate")
        private inner class NameSearch {
            private val seen = mutableSetOf<KaType>()
            private var isExhausted = false

            // A complete search that finds nothing clears every type it visited; an exhausted one fails closed without
            // caching.
            fun find(root: KaType): Boolean {
                val isNamed = visit(root)
                if (!isExhausted) {
                    if (isNamed) {
                        context.naming[parameter to normalizeForNaming(root)] = true
                    } else {
                        seen.forEach { context.naming[parameter to it] = false }
                    }
                }
                return isNamed
            }

            private fun visit(type: KaType): Boolean {
                val unwrapped = normalizeForNaming(type)
                val isCached = context.naming[parameter to unwrapped]
                return when {
                    unwrapped is KaTypeParameterType -> {
                        unwrapped.symbol == parameter
                    }

                    isCached != null -> {
                        isCached
                    }

                    !seen.add(unwrapped) -> {
                        false
                    }

                    context.namingBudget <= 0 -> {
                        isExhausted = true
                        true
                    }

                    else -> {
                        context.namingBudget--
                        visitChildren(unwrapped)
                    }
                }
            }

            private fun visitChildren(unwrapped: KaType): Boolean = when (unwrapped) {
                is KaFlexibleType -> visit(unwrapped.lowerBound) || visit(unwrapped.upperBound)
                is KaIntersectionType -> unwrapped.conjuncts.any(::visit)
                else -> containerTypesOf(unwrapped).any(::visitContainer)
            }

            private fun visitContainer(container: KaClassType): Boolean =
                container.allTypeArguments.withIndex().any { (index, argument) ->
                    if (argument.isStar(starParams)) {
                        templateParameter(container, index)?.upperBounds.orEmpty().any(::visit)
                    } else {
                        argument.type?.let(::visit) == true
                    }
                }
        }

        private fun reachingUnsubstitutedStars(unsubstituted: Stars, param: KaTypeParameterSymbol): Stars {
            val direct = unsubstituted.filter { candidate ->
                candidate.upperBounds.any { mentions(it, param) }
            }.toSet()
            return if (direct.isEmpty()) emptySet() else exposingParams(unsubstituted = unsubstituted, hidden = direct)
        }

        private fun findHiddenParams(
            params: Stars,
            bounds: List<Pair<KaType, KaType>>,
            stars: Stars,
        ): List<FoundPaths> = params.flatMap { param ->
            bounds.mapNotNull { (bound, concrete) ->
                if (mentions(bound, param)) finderFor(param).findHidden(bound, concrete, stars) else null
            }
        }

        // Shares the memos, ancestors, and budgets of this search through `context`.
        private fun finderFor(param: KaTypeParameterSymbol): PathFinder = PathFinder(
            parameter = param,
            isFollowingStars = isFollowingStars,
            isExcludingCutoffs = isExcludingCutoffs,
            starParams = starParams,
            context = context,
        )

        private fun FoundPaths.followedBy(next: FoundPaths): FoundPaths {
            val isLarge = paths.size * next.paths.size > MAX_COVERAGE_PATHS
            return FoundPaths(
                paths = if (isLarge) emptyList() else paths.flatMap { path -> next.paths.map { path + it } },
                cutoffs = emptyList(),
                met = met,
                isCut = isCut || next.isCut || isLarge,
                hasConjuncts = hasConjuncts || next.hasConjuncts,
            )
        }

        // Every path to `parameter` as a cutoff, or one cutoff at the root when some of them are missing.
        private fun findHidden(type: KaType, concrete: KaType, expandedStars: Stars): FoundPaths {
            val found = find(type = type, concrete = concrete, expandedStars = expandedStars)
            val cutoffs = if (found.isCut || context.isAborted) {
                listOf(emptyList())
            } else {
                (found.paths + found.cutoffs).distinct()
            }
            return FoundPaths(paths = emptyList(), cutoffs = cutoffs, met = found.met)
        }

        private fun isHit(found: FoundPaths): Boolean =
            found.paths.isNotEmpty() || found.cutoffs.isNotEmpty() || found.isCut || context.isAborted
    }

    // A class type in a template, and the same type with the arguments that a walk of the mutable positions sees.
    private data class TemplateContainer(val template: KaClassType, val concrete: KaClassType)

    // Marks every occurrence of `params` in `type`, so that none equals an unsubstituted parameter. Pairing `dynamic`
    // with `param` prevents collisions with user-written bounds (such as `() -> T` / `Function0<T>`) while preserving
    // structural equality across substitution and nullability updates. Substitution visits a shared type each time
    // that it occurs, so a type with too many of them stays as it is.
    private fun markArguments(type: KaType, params: Stars): KaType = with(session) {
        if (params.isEmpty() || !type.hasAtMost(MAX_MARKED_TYPES)) {
            type
        } else {
            val sentinel = typeCreator.dynamicType()
            val markers = buildSubstitutor {
                params.forEach { param ->
                    val marker = typeCreator.classType(ARGUMENT_MARKER) {
                        invariantTypeArgument(sentinel)
                        invariantTypeArgument(param.defaultType)
                    }
                    substitution(param, marker)
                }
            }
            markers.substitute(type)
        }
    }

    // What a projected argument has, with the parameter that stands for it in the bounds of its siblings.
    private data class ProjectedSearch(
        val param: KaTypeParameterSymbol,
        val argType: KaType,
        val isContravariant: Boolean,
        val found: FoundPaths,
    )

    // The paths and star-cutoff paths found below a type, and the stars that search met (expanded or not).
    // `isCut` marks lists that are missing some paths.
    private data class FoundPaths(
        val paths: List<List<Int>>,
        val cutoffs: List<List<Int>>,
        val met: Stars,
        val isCut: Boolean = false,
        val hasConjuncts: Boolean = false,
    ) {
        companion object {
            val NONE = FoundPaths(paths = emptyList(), cutoffs = emptyList(), met = emptySet())
            val HERE = FoundPaths(paths = listOf(emptyList()), cutoffs = emptyList(), met = emptySet())
        }
    }

    private data class PathMemoEntry(val met: Stars, val blocked: Stars, val result: FoundPaths)

    private data class CleanKey(
        val isTrackingCutoffs: Boolean,
        val isGround: Boolean = false,
        val skippedParams: Stars = emptySet(),
        val openParams: Stars = emptySet(),
        val starParams: Stars = emptySet(),
        val projectedParams: Stars = emptySet(),
    )

    private data class StarBoundsKey(
        val exposed: KaClassType,
        val index: Int,
        val unsubstituted: Stars,
        val starParams: Stars,
        val projectedParams: Stars = emptySet(),
        val shadowed: KaTypeParameterSymbol? = null,
    )

    private data class StarOccurrenceKey(
        val star: KaTypeParameterSymbol,
        val param: KaTypeParameterSymbol,
        val substituted: Stars,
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

    internal fun classTypesOf(type: KaType): List<KaClassType> = when (val expanded = type.unwrap().expandAlias()) {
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
        widenedArgumentSearch(type, superclass, index).paths

    // True when `root` is or contains a type-parameter or captured type whose transitive bounds reach a mutable
    // position that `mutableArguments` does not inspect.
    internal fun hasUninspectedMutableBound(root: KaType, skippedParams: Stars = emptySet()): Boolean =
        exposure.hasUninspectedMutableBound(root = root, skippedParams = skippedParams)

    internal data class CollectedPositions(val positions: List<TypePosition>, val isBudgetExhausted: Boolean)

    // Each occurrence has its own path, even when two slots have the same type. Only inspect
    // concrete arguments of the resolved signature, never members of the referenced classes.
    // A covered position is left out of the result and does not count toward the limit. A walk that runs out of budget
    // lists only some positions. Unless it stops there, it still lists one if there are any, so no positions means
    // that there are none, as long as nothing is covered.
    internal fun mutableArgumentsChecked(
        root: KaType,
        limit: Int = MAX_MUTABLE_POSITIONS,
        skipped: Skipped = Skipped(),
        covered: CoveredPositions = CoveredPositions.EMPTY,
        isStoppingOnExhaustion: Boolean = true,
    ): CollectedPositions {
        val collector = PositionCollector(
            limit = limit,
            skipped = skipped,
            covered = covered,
            budget = VisitBudget(),
            isStoppingOnExhaustion = isStoppingOnExhaustion,
        )
        val listed = collector.collect(root)
        val isMissingAll = listed.isEmpty() && collector.isBudgetExhausted && !isStoppingOnExhaustion
        val nearest = if (isMissingAll && covered.isEmpty) CollectionReach(this, skipped).findBelow(root) else null
        return CollectedPositions(
            positions = nearest?.let(::listOf) ?: listed,
            isBudgetExhausted = collector.isBudgetExhausted,
        )
    }

    // Positions to leave out: everything below `prefixes`, and every occurrence of `params`. Star bounds of the root
    // keep `rootParams` as parameters. A nested occurrence of the same class has arguments of its own. `openParams` are
    // the ones in `params` that still have something to report wherever they occur. `ownStars` are the ones in
    // `expandedStars` whose own bounds are being walked.
    @Suppress("LongParameterList")
    data class Skipped(
        val prefixes: List<List<Int>> = emptyList(),
        val params: Stars = emptySet(),
        val openParams: Map<KaTypeParameterSymbol, Uncovered> = emptyMap(),
        val rootParams: Stars = emptySet(),
        val starParams: Stars = emptySet(),
        val projectedParams: Stars = emptySet(),
        val expandedStars: Stars = emptySet(),
        val ownStars: Stars = emptySet(),
        val expandedCaptured: Set<KaCapturedType> = emptySet(),
    )

    private fun Skipped.withoutExpandedParams(): Skipped {
        val effectiveParams = params - expandedStars
        return if (effectiveParams.size == params.size) {
            this
        } else {
            copy(
                params = effectiveParams,
                openParams = openParams.filterKeys { it in effectiveParams },
            )
        }
    }

    // A class type with a projected or star argument, and which of its parameters have their argument in the bounds of
    // its stars (`substituted`) or stay parameters there (`unsubstituted`).
    private data class ProjectionSite(
        val container: KaClassType,
        val indices: List<Int>,
        val activeSkipped: Stars,
        val unsubstituted: Stars,
        val substituted: Stars,
    )

    // One projected or star argument of a container, as its slot index and template parameter.
    internal data class ProjectedArg(val index: Int, val param: KaTypeParameterSymbol)

    private data class LocalClean(val cutoffs: Set<Any>, val hasSkips: Boolean, val hasStarCutoff: Boolean)

    internal data class FBoundClean(
        val symbol: KaTypeParameterSymbol,
        val bounds: List<KaType>,
        val skippedParams: Stars = emptySet(),
    )

    // Where a star was expanded, the bounds it has there, and the parameters still skipped in that scope.
    internal data class StarOrigin(
        val indices: List<Int>,
        val bounds: List<KaType>,
        val skippedParams: Stars = emptySet(),
    )

    internal data class WalkState(
        val expandedStars: Stars,
        val skippedParams: Stars = emptySet(),
        val starOrigins: Map<KaTypeParameterSymbol, StarOrigin> = emptyMap(),
        val rootStar: KaTypeParameterSymbol? = null,
    )

    internal data class StarShadowing(val shadowed: Stars, val ambiguous: Stars)

    internal data class ScopedStarBounds(val bounds: List<KaType>, val skippedParams: Stars, val shadowed: Stars)

    private data class CheckKey(val type: KaType, val covered: CoveredPositions, val activeSkipped: Stars)

    @Suppress("AvoidMutableCollections", "AvoidVarsExceptWithDelegate")
    private class VisitBudget {
        private var remaining = MAX_PATH_VISITS
        private val activeChecks = mutableSetOf<CheckKey>()
        var cycleCuts = 0
            private set
        var isExhausted = false
            private set

        fun spend(): Boolean {
            val hasBudget = remaining > 0
            if (hasBudget) remaining-- else isExhausted = true
            return hasBudget
        }

        fun checkCycle(key: CheckKey): Boolean? = when {
            key in activeChecks -> {
                cycleCuts++
                false
            }

            activeChecks.size >= MAX_CUTOFF_CHECK_DEPTH || !spend() -> {
                true
            }

            else -> {
                null
            }
        }

        fun enterCheck(key: CheckKey) {
            activeChecks.add(key)
        }

        fun exitCheck(key: CheckKey) {
            activeChecks.remove(key)
        }
    }

    private fun hasNestedUncoveredMutable(
        type: KaType,
        below: CoveredPositions,
        skipped: Skipped,
        budget: VisitBudget?,
        key: CheckKey,
    ): Boolean {
        budget?.enterCheck(key)
        val nested = PositionCollector(
            limit = 1,
            skipped = skipped,
            covered = below,
            isTrackingCutoffs = true,
            budget = budget,
            isStoppingOnExhaustion = true,
        )
        val isOpen = nested.collect(type).isNotEmpty() || nested.isBudgetExhausted
        val isHidden = !isOpen &&
            nested.cutoffLog.settle(positions = emptySet(), isOverflow = false).let { hidden ->
                hidden.cutoffs.isNotEmpty() || hidden.isOverflow
            }
        budget?.exitCheck(key)
        return isOpen || isHidden
    }

    private data object BudgetCutoff

    // What a cutoff hides: a mutable position, nothing, or just what the star being walked has left itself.
    private enum class Hiding { MUTABLE, RECURRING, NOTHING }

    // With `isTrackingCutoffs`, the walk also keeps each subtree where a cutoff or a projected sibling of a star hides
    // a mutable position, which the collected list then leaves out.
    @Suppress("AvoidMutableCollections", "AvoidVarsExceptWithDelegate", "LongParameterList")
    private inner class PositionCollector(
        private val limit: Int,
        skipped: Skipped,
        private val covered: CoveredPositions,
        private val isTrackingCutoffs: Boolean = false,
        private val budget: VisitBudget? = null,
        private val isStoppingOnExhaustion: Boolean = false,
    ) {
        private val skipped = skipped.withoutExpandedParams()
        private val output = mutableListOf<TypePosition>()
        private val alwaysClean =
            cleanTypes.getOrPut(CleanKey(isTrackingCutoffs = isTrackingCutoffs, isGround = true)) { mutableSetOf() }
        private val cleanKey = CleanKey(
            isTrackingCutoffs = isTrackingCutoffs,
            skippedParams = this.skipped.params,
            openParams = this.skipped.openParams.keys,
            starParams = this.skipped.starParams,
            projectedParams = this.skipped.projectedParams,
        )
        private val cleanWithSkips = cleanTypes.getOrPut(cleanKey) { mutableSetOf() }
        private val runClean = mutableSetOf<KaType>()
        private val runCleanWithSkips = mutableSetOf<KaType>()
        private val localClean = mutableMapOf<KaType, MutableList<LocalClean>>()
        private val pathClean = mutableSetOf<Pair<KaType, List<Int>>>()
        private val ancestors = mutableSetOf<KaType>()
        private val starExpansions = mutableMapOf<KaTypeParameterSymbol, Int>()
        private val rootStarExpansions = mutableMapOf<KaTypeParameterSymbol, Int>()
        private val cutoffBudget = budget ?: if (isTrackingCutoffs) VisitBudget() else null
        private val cutTypes = mutableMapOf<KaType, Boolean>()
        private val scopedCutTypes = mutableMapOf<Pair<KaType, Stars>, Boolean>()
        private val starMentions = mutableMapOf<Pair<KaType, KaTypeParameterSymbol>, Boolean>()
        val cutoffLog = CollectionCutoffs()
        private val siblingChecker = SiblingProjectionChecker()
        private val reach = CollectionReach(this@CollectionTypes, this.skipped)
        private val reaching = reachingTypes.getOrPut(cleanKey) { mutableSetOf() }
        private val known = CollectionReach.Known(
            reaching = reaching,
            clean = alwaysClean,
            cleanWithSkips = cleanWithSkips,
            proven = provenSearches.getOrPut(cleanKey) { CollectionReach.Proven() },
        )
        private var expansions = 0
        private var excluded = 0
        private var skips = 0
        private var starCutoffs = 0
        private var freeTypeParams = 0
        private var isStarCapped = false
        val isBudgetExhausted: Boolean get() = isStarCapped || budget?.isExhausted == true
        private val isEarlyExhausted: Boolean get() = isStoppingOnExhaustion && isBudgetExhausted
        private val isBudgetStopped: Boolean get() = budget?.isExhausted == true || isEarlyExhausted
        private val isDone: Boolean get() = output.size >= limit || cutoffLog.isOverflow || isBudgetStopped
        private val checkCycleCuts: Int get() = cutoffBudget?.cycleCuts ?: 0

        fun collect(root: KaType): List<TypePosition> {
            val state = WalkState(
                expandedStars = skipped.expandedStars,
                skippedParams = skipped.params,
            )
            ancestors.add(root)
            containerTypesOf(root).forEach { container ->
                if (!isDone) {
                    visitContainer(
                        container = container,
                        parent = null,
                        state = state,
                        unsubstituted = skipped.rootParams,
                    )
                }
            }
            ancestors.remove(root)
            return output
        }

        private fun visit(position: TypePosition, state: WalkState): Set<Any> {
            val type = position.type
            val unwrapped = type.unwrap()
            val unwrappedParam = (unwrapped as? KaTypeParameterType)?.symbol
            val isSkippedParam = unwrappedParam in state.skippedParams && unwrappedParam !in state.expandedStars
            val isPathClean = state.skippedParams == skipped.params && type to position.indices in pathClean
            return when {
                isStopped(position) -> {
                    emptySet()
                }

                isSkippedParam -> {
                    skips++
                    skipped.openParams[unwrappedParam]?.let { recordOpen(position, it) }
                    emptySet()
                }

                covered.coversSubtree(position.indices) -> {
                    excluded++
                    emptySet()
                }

                unwrappedParam != null && unwrappedParam in state.expandedStars -> {
                    handleFBoundCutoff(
                        position = position,
                        symbol = unwrappedParam,
                        origin = state.starOrigins[unwrappedParam],
                        state = state,
                    )
                }

                type.matchesCaptured(skipped.expandedCaptured) -> {
                    handleCapturedCutoff(position, type)
                }

                isKnownClean(type, state) -> {
                    emptySet()
                }

                isPathClean -> {
                    excluded++
                    emptySet()
                }

                isOutOfReach(type, state) -> {
                    emptySet()
                }

                else -> {
                    visitActive(position, state)
                }
            }
        }

        // The argument that a skipped parameter stands for still has these positions, wherever the parameter occurs.
        private fun recordOpen(position: TypePosition, open: Uncovered) {
            open.positions.forEach { record(position.copy(indices = position.indices + it)) }
            val subtrees = if (open.isOverflow) setOf(emptyList()) else open.cutoffs
            subtrees.forEach { subtree ->
                val path = position.indices + subtree
                when {
                    !isTrackingCutoffs -> record(position.copy(indices = path))
                    covered.coversSubtree(path) -> excluded++
                    else -> cutoffLog.addCutoff(path)
                }
            }
        }

        // True when nothing below `type` is mutable, however often its stars expand. The walk would find that out too,
        // but it could run out of budget first, since a star tree can spell out a new type at every branch. With
        // cutoffs, that says nothing about a type that contains a parameter or projection. A small walk never gets
        // there, so only one that has already expanded many types looks ahead.
        private fun isOutOfReach(type: KaType, state: WalkState): Boolean =
            expansions >= LOOKAHEAD_START && type to state.skippedParams !in reaching && searchReach(type, state)

        private fun searchReach(type: KaType, state: WalkState): Boolean {
            val result = reach.search(
                type = type,
                params = state.skippedParams,
                isStoppingWhenOpen = isTrackingCutoffs,
                known = known,
            )
            if (result.isClean) {
                if (result.hasSkips) skips++
                (if (result.hasSkips) cleanWithSkips else alwaysClean).addAll(result.visited)
            } else {
                result.route.mapTo(reaching) { it to state.skippedParams }
            }
            return result.isClean
        }

        // The captured type whose bounds these are.
        private fun handleCapturedCutoff(position: TypePosition, type: KaType): Set<Any> {
            if (!isTrackingCutoffs && isMutableCollection(type)) record(position)
            starCutoffs++
            if (isTrackingCutoffs) cutoffLog.addRecurrence(position.indices)
            val matched = type.matchedCaptured(skipped.expandedCaptured)
            return if (matched != null) setOf(matched) else emptySet()
        }

        private fun visitActive(position: TypePosition, state: WalkState): Set<Any> {
            val type = position.type
            val star = position.star
            return when {
                isStarExhausted(star = star, rootStar = state.rootStar) -> {
                    exhaustBudget(position.indices)
                }

                type in ancestors -> {
                    cutOff(position, state) + type
                }

                star != null && star in state.expandedStars -> {
                    starCutoffs++
                    cutOff(position, state) + star
                }

                else -> {
                    localCleanCutoffs(type = type, star = star, state = state)
                        ?: if (budget?.spend() == false) {
                            recordBudgetCutoff(position.indices)
                        } else {
                            expand(position = position, state = state)
                        }
                }
            }
        }

        private fun isStarExhausted(star: KaTypeParameterSymbol?, rootStar: KaTypeParameterSymbol?): Boolean =
            if (star == null) {
                false
            } else {
                val starCap = MAX_STAR_EXPANSIONS +
                    minOf(a = output.size + excluded, b = MAX_COVERAGE_PATHS) * STAR_EXPANSIONS_PER_POSITION
                val starCount = starExpansions[star] ?: 0
                val rootCount = rootStarExpansions[rootStar ?: star] ?: 0
                starCount >= starCap || rootCount >= starCap
            }

        // The parameter is a position of its own when its bound is mutable. Only what lies below it is cut off.
        private fun handleFBoundCutoff(
            position: TypePosition,
            symbol: KaTypeParameterSymbol,
            origin: StarOrigin?,
            state: WalkState,
        ): Set<Any> {
            val isOwn = symbol in skipped.ownStars
            if (!isOwn && isMutableCollection(position.type)) record(position.copy(starIndices = origin?.indices))
            starCutoffs++
            val isHiding = isTrackingCutoffs && recordRecurrence(
                indices = position.indices,
                isOwn = isOwn,
                origin = origin,
                state = state,
            )
            return if (isTrackingCutoffs && !isHiding && origin != null) {
                buildSet {
                    add(
                        FBoundClean(
                            symbol = symbol,
                            bounds = origin.bounds,
                            skippedParams = origin.skippedParams,
                        ),
                    )
                    origin.bounds.forEach { bound ->
                        addAll(referencedOriginTokens(type = bound, state = state, excluding = symbol))
                    }
                }
            } else {
                setOf(symbol)
            }
        }

        // Whether the star that recurs here can have something left. That is settled at the end of the walk.
        private fun recordRecurrence(
            indices: List<Int>,
            isOwn: Boolean,
            origin: StarOrigin?,
            state: WalkState,
        ): Boolean {
            val isHiding = isOwn ||
                origin == null ||
                hidingOf(types = origin.bounds, state = state, activeSkipped = origin.skippedParams) != Hiding.NOTHING
            when {
                isOwn -> cutoffLog.addRecurrence(indices)
                origin == null -> cutoffLog.addCutoff(indices)
                isHiding -> cutoffLog.addStarRecurrence(path = indices, starPath = origin.indices)
            }
            return isHiding
        }

        private fun exhaustBudget(indices: List<Int>): Set<Any> {
            isStarCapped = true
            return recordBudgetCutoff(indices)
        }

        private fun recordBudgetCutoff(indices: List<Int>): Set<Any> {
            starCutoffs++
            if (isTrackingCutoffs) cutoffLog.addCutoff(indices)
            return setOf(BudgetCutoff)
        }

        private fun cutOff(position: TypePosition, state: WalkState): Set<Any> {
            if (!isTrackingCutoffs) return emptySet()
            val hiding = hidingOf(types = listOf(position.type), state = state, activeSkipped = state.skippedParams)
            addHidden(position.indices, hiding)
            return if (hiding == Hiding.NOTHING) {
                referencedOriginTokens(type = position.type, state = state)
            } else {
                emptySet()
            }
        }

        private fun addHidden(indices: List<Int>, hiding: Hiding) = when (hiding) {
            Hiding.MUTABLE -> cutoffLog.addCutoff(indices)
            Hiding.RECURRING -> cutoffLog.addDependent(indices)
            Hiding.NOTHING -> Unit
        }

        // What `types` hide directly or via an expanded star whose origin bounds hide something.
        private fun hidingOf(types: List<KaType>, state: WalkState, activeSkipped: Stars): Hiding = when {
            types.any { hasMutableOrUninspected(it, activeSkipped) } -> Hiding.MUTABLE
            types.any { mentionsAny(it, hidingExpandedStars(state)) } -> Hiding.MUTABLE
            types.any { mentionsAny(it, transitiveHidingStars(state, skipped.ownStars)) } -> Hiding.RECURRING
            else -> Hiding.NOTHING
        }

        private fun mentionsAny(type: KaType, stars: Stars): Boolean = stars.any { mentionsStar(type, it) }

        private fun hidingExpandedStars(state: WalkState): Stars {
            val direct = (state.expandedStars - skipped.ownStars).filter { star ->
                val origin = state.starOrigins[star]
                origin == null || origin.bounds.any { hasMutableOrUninspected(it, origin.skippedParams) }
            }.toSet()
            return if (direct.isEmpty()) emptySet() else transitiveHidingStars(state, direct)
        }

        private tailrec fun transitiveHidingStars(state: WalkState, hiding: Stars): Stars {
            val added = state.expandedStars.filter { star ->
                star !in hiding && state.starOrigins[star]?.bounds.orEmpty().any { bound ->
                    hiding.any { mentionsStar(bound, it) }
                }
            }
            return if (added.isEmpty()) hiding else transitiveHidingStars(state, hiding + added)
        }

        private fun mentionsStar(type: KaType, star: KaTypeParameterSymbol): Boolean =
            starMentions.getOrPut(type to star) {
                val search = pathsToBounded(
                    type = type,
                    parameter = star,
                    followStars = true,
                    starParams = skipped.starParams,
                )
                search.paths.isNotEmpty() || search.isOverflow
            }

        private fun referencedOriginTokens(
            type: KaType,
            state: WalkState,
            excluding: KaTypeParameterSymbol? = null,
        ): Set<Any> {
            val direct = state.expandedStars.filter { star -> mentionsStar(type, star) }.toSet()
            val allReached = if (direct.isEmpty()) emptySet() else transitiveReferencedStars(state, direct)
            return buildSet {
                allReached.forEach { star ->
                    val origin = if (star != excluding) state.starOrigins[star] else null
                    if (origin != null) {
                        add(FBoundClean(symbol = star, bounds = origin.bounds, skippedParams = origin.skippedParams))
                    }
                }
            }
        }

        private tailrec fun transitiveReferencedStars(state: WalkState, reached: Stars): Stars {
            val added = reached.flatMap { star ->
                state.starOrigins[star]?.bounds.orEmpty().flatMap { bound ->
                    state.expandedStars.filter { other -> other !in reached && mentionsStar(bound, other) }
                }
            }
            return if (added.isEmpty()) reached else transitiveReferencedStars(state, reached + added)
        }

        private fun localCleanCutoffs(type: KaType, star: KaTypeParameterSymbol?, state: WalkState): Set<Any>? {
            val entries = localClean[type] ?: return null
            val stars = star?.let { state.expandedStars + it } ?: state.expandedStars
            val isDefaultSkips = state.skippedParams == skipped.params
            val hit = entries.firstOrNull { entry ->
                (!entry.hasSkips || isDefaultSkips) &&
                    entry.cutoffs.all {
                        cutoffMatches(cutoff = it, type = type, ancestors = ancestors, stars = stars, state = state)
                    }
            }
            return hit?.let { entry ->
                if (entry.hasSkips) skips++
                if (entry.hasStarCutoff) starCutoffs++
                stripStarCutoff(entry.cutoffs, star)
            }
        }

        private fun hasMutableOrUninspected(type: KaType, activeSkipped: Stars = skipped.params): Boolean {
            val isDefault = activeSkipped == skipped.params
            val isCached = if (isDefault) cutTypes[type] else scopedCutTypes[type to activeSkipped]
            if (isCached != null) return isCached
            val cutsBefore = checkCycleCuts
            val isFound = hasUncoveredMutable(type, CoveredPositions.EMPTY, activeSkipped)
            if (isFound || checkCycleCuts == cutsBefore) {
                if (isDefault) cutTypes[type] = isFound else scopedCutTypes[type to activeSkipped] = isFound
            }
            return isFound
        }

        // Fresh search without active star/ancestor cutoffs, sharing the caller's budget and failing closed on
        // exhaustion so branching polymorphic star cycles stay bounded. What a cutoff or a projected sibling hides
        // inside `type` counts as well, such as the bound behind a nested `in` slot.
        private fun hasUncoveredMutable(
            type: KaType,
            below: CoveredPositions,
            activeSkipped: Stars = skipped.params,
        ): Boolean {
            val param = (type.unwrap() as? KaTypeParameterType)?.symbol
            val key = CheckKey(type = type, covered = below, activeSkipped = activeSkipped)
            val isShortCut = if (param in activeSkipped) param in skipped.openParams else cutoffBudget?.checkCycle(key)
            return isShortCut ?: when {
                isMutableCollection(type) && !below.contains(emptyList()) -> true
                hasUninspectedMutableBound(type, activeSkipped) -> true
                isCleanByReach(type, activeSkipped) -> false
                else -> runNestedCheck(type = type, below = below, activeSkipped = activeSkipped, key = key)
            }
        }

        private fun isCleanByReach(type: KaType, activeSkipped: Stars): Boolean =
            activeSkipped.all { it in skipped.params } &&
                type to activeSkipped !in reaching &&
                searchReach(type, WalkState(expandedStars = emptySet(), skippedParams = activeSkipped))

        private fun runNestedCheck(
            type: KaType,
            below: CoveredPositions,
            activeSkipped: Stars,
            key: CheckKey,
        ): Boolean = hasNestedUncoveredMutable(
            type = type,
            below = below,
            skipped = Skipped(
                params = activeSkipped,
                openParams = skipped.openParams.filterKeys { it in activeSkipped },
                starParams = skipped.starParams,
                projectedParams = skipped.projectedParams,
            ),
            budget = cutoffBudget,
            key = key,
        )

        private fun isStopped(position: TypePosition): Boolean {
            val isSkipped = skipped.prefixes.any { prefix -> position.indices.startsWithPrefix(prefix) }
            return isDone || isSkipped || position.type is KaErrorType
        }

        // Finding a type clean only because of its skipped parameters counts as a skip for the types around it.
        // Types whose cleanliness depended on a star cutoff stay scoped to this run so they never poison `cleanTypes`.
        private fun isKnownClean(type: KaType, state: WalkState): Boolean {
            val isDefaultSkips = state.skippedParams == skipped.params
            return when {
                type in alwaysClean -> {
                    true
                }

                isDefaultSkips && type in cleanWithSkips -> {
                    skips++
                    true
                }

                type in runClean -> {
                    starCutoffs++
                    true
                }

                isDefaultSkips && type in runCleanWithSkips -> {
                    skips++
                    starCutoffs++
                    true
                }

                else -> {
                    false
                }
            }
        }

        private fun expand(position: TypePosition, state: WalkState): Set<Any> {
            expansions++
            val type = position.type
            val star = position.star
            if (star != null) recordStarExpansion(star = star, rootStar = state.rootStar)
            val before = output.size
            val excludedBefore = excluded
            val skipsBefore = skips
            val starCutoffsBefore = starCutoffs
            val hiddenBefore = cutoffLog.count
            val freeBefore = freeTypeParams
            val checkCutsBefore = checkCycleCuts
            if (type.isFreeBoundType()) {
                if (isTrackingCutoffs) freeTypeParams++ else skips++
            }
            if (isMutableCollection(type)) record(position)
            val nextState = star?.let {
                state.copy(expandedStars = state.expandedStars + it, rootStar = state.rootStar ?: it)
            } ?: state
            val isNewAncestor = ancestors.add(type)
            val cutoffs = expandNested(position = position, type = type, state = nextState)
            if (isNewAncestor) ancestors.remove(type)
            val isClean = isCleanExpansion(
                before = before,
                hiddenBefore = hiddenBefore,
                freeBefore = freeBefore,
                checkCutsBefore = checkCutsBefore,
            )
            if (isClean && !isDone) {
                recordExpandedClean(
                    position = position,
                    remainingCutoffs = cutoffs - type,
                    hasExcluded = excluded != excludedBefore,
                    hasSkips = skips != skipsBefore,
                    hasStarCutoff = starCutoffs != starCutoffsBefore,
                    isDefaultSkips = state.skippedParams == skipped.params,
                )
            }
            return stripStarCutoff(cutoffs - type, star)
        }

        private fun isCleanExpansion(before: Int, hiddenBefore: Int, freeBefore: Int, checkCutsBefore: Int): Boolean =
            output.size == before &&
                cutoffLog.count == hiddenBefore &&
                freeTypeParams == freeBefore &&
                checkCycleCuts == checkCutsBefore

        private fun recordStarExpansion(star: KaTypeParameterSymbol, rootStar: KaTypeParameterSymbol?) {
            starExpansions[star] = (starExpansions[star] ?: 0) + 1
            val effectiveRoot = rootStar ?: star
            rootStarExpansions[effectiveRoot] = (rootStarExpansions[effectiveRoot] ?: 0) + 1
        }

        // A covered position is still mutable, and a star cutoff may skip sibling upper bounds of that star. A type
        // that hides one is walked again wherever it occurs, so that every path to it is cut off.
        @Suppress("LongParameterList")
        private fun recordExpandedClean(
            position: TypePosition,
            remainingCutoffs: Set<Any>,
            hasExcluded: Boolean,
            hasSkips: Boolean,
            hasStarCutoff: Boolean,
            isDefaultSkips: Boolean,
        ) {
            val hasActiveSkip = skipped.prefixes.any { prefix -> prefix.startsWithPrefix(position.indices) }
            if (!hasExcluded && !hasActiveSkip) {
                recordClean(
                    type = position.type,
                    remainingCutoffs = remainingCutoffs,
                    hasSkips = hasSkips,
                    hasStarCutoff = hasStarCutoff,
                    isDefaultSkips = isDefaultSkips,
                )
            } else if (remainingCutoffs.isEmpty() && isDefaultSkips && pathClean.size < MAX_PATH_CLEAN_ENTRIES) {
                pathClean.add(position.type to position.indices)
            }
        }

        private fun recordClean(
            type: KaType,
            remainingCutoffs: Set<Any>,
            hasSkips: Boolean,
            hasStarCutoff: Boolean,
            isDefaultSkips: Boolean,
        ) {
            val hasContext = hasSkips || remainingCutoffs.isNotEmpty()
            val isNonDefault = !isDefaultSkips && hasContext
            if (BudgetCutoff in remainingCutoffs || isNonDefault) return
            when {
                remainingCutoffs.isNotEmpty() -> {
                    addLocalClean(
                        type = type,
                        entry = LocalClean(
                            cutoffs = remainingCutoffs,
                            hasSkips = hasSkips,
                            hasStarCutoff = hasStarCutoff,
                        ),
                    )
                }

                hasStarCutoff -> {
                    (if (hasSkips) runCleanWithSkips else runClean).add(type)
                }

                else -> {
                    (if (hasSkips) cleanWithSkips else alwaysClean).add(type)
                }
            }
        }

        private fun addLocalClean(type: KaType, entry: LocalClean) {
            val entries = localClean.getOrPut(type) { mutableListOf() }
            if (entry !in entries) {
                if (entries.size >= MAX_LOCAL_CLEAN_ENTRIES) entries.removeFirstOrNull()
                entries.add(entry)
            }
        }

        private fun record(position: TypePosition) {
            if (position.isCoveredBy(covered)) excluded++ else output.add(position)
        }

        private fun expandNested(position: TypePosition, type: KaType, state: WalkState): Set<Any> = buildSet {
            containerTypesOf(type).forEach { container ->
                if (!isDone) {
                    addAll(
                        visitContainer(
                            container = container,
                            parent = position,
                            state = state,
                            unsubstituted = emptySet(),
                        ),
                    )
                }
            }
        }

        // `computeStarArgumentBounds` leaves a projected or star argument as its parameter, so a sibling star (or
        // contravariant `in` slot) whose bounds use that parameter can hide mutable positions not shown in its bounds.
        private fun unsubstitutedParams(container: KaClassType): Stars = unsubstitutedParams(
            type = container,
            starParams = skipped.starParams,
            projectedParams = skipped.projectedParams,
        )

        // Cuts off what a projected argument or its parameter's own bound hides, only at the places in the sibling's
        // bounds where that parameter occurs. Everything else there comes from other arguments and keeps their
        // coverage.
        private inner class SiblingProjectionChecker {
            fun check(container: KaClassType, indices: List<Int>, activeSkipped: Stars) {
                val arguments = container.allTypeArguments
                val hasTarget = arguments.any { it.isStar(skipped.starParams) || it.isContravariant }
                if (!isTrackingCutoffs || !hasTarget) return
                val unsubstituted = unsubstitutedParams(container)
                val targets = targetSlots(container, arguments, skipped.starParams)
                val targetParams = targets.map { it.first }.toSet()
                val candidates = projectionCandidates(container, arguments, skipped)
                    .filter { (index, param) ->
                        arguments[index].isContravariant ||
                            exposingStars(unsubstituted = unsubstituted, hidden = setOf(param))
                                .any { it in targetParams }
                    }
                if (candidates.isEmpty()) return
                val site = ProjectionSite(
                    container = container,
                    indices = indices,
                    activeSkipped = activeSkipped,
                    unsubstituted = unsubstituted,
                    substituted = substitutedParams(container, unsubstituted),
                )
                val hidingBounds = hidingBoundParams(
                    container = container,
                    candidates = candidates,
                    unsubstituted = unsubstituted,
                    activeSkipped = activeSkipped,
                )
                val hidingArguments = candidates.filter { (index, param) ->
                    val argument = arguments[index]
                    param !in hidingBounds &&
                        (argument.isProjected || argument.isProjectedParam(skipped.projectedParams))
                }
                targets.forEach { (param, slotIndex) ->
                    val isHiddenIn = arguments[slotIndex].isContravariant &&
                        param in hidingBounds &&
                        isUncoveredContravariant(
                            container = container,
                            slotIndex = slotIndex,
                            slotParam = param,
                            slotPath = indices + slotIndex,
                            unsubstituted = unsubstituted,
                            activeSkipped = activeSkipped,
                        )
                    val offsets = if (isHiddenIn) {
                        WHOLE_SLOT
                    } else {
                        hiddenOffsets(
                            site = site,
                            target = param,
                            slotIndex = slotIndex,
                            hidingBounds = hidingBounds,
                            hidingArguments = hidingArguments,
                        )
                    }
                    cutoffLog.addCutoffs(offsets.map { indices + slotIndex + it })
                }
            }

            private fun hiddenOffsets(
                site: ProjectionSite,
                target: KaTypeParameterSymbol,
                slotIndex: Int,
                hidingBounds: Stars,
                hidingArguments: List<ProjectedArg>,
            ): List<List<Int>> {
                val reachingBounds = reachingParams(site = site, target = target, hidden = hidingBounds)
                val isContravariant = site.container.allTypeArguments.getOrNull(slotIndex)?.isContravariant == true
                return if (isContravariant) {
                    val isHiding = reachingBounds.isNotEmpty() || hidingArguments.any { projected ->
                        isHidingContravariantArg(site = site, projected = projected, target = target)
                    }
                    if (isHiding) WHOLE_SLOT else emptyList()
                } else {
                    val offsets = collectHiddenOffsets(
                        site = site,
                        target = target,
                        slotIndex = slotIndex,
                        reachingBounds = reachingBounds,
                        hidingArguments = hidingArguments,
                    )
                    when {
                        offsets.isEmpty() -> emptyList()
                        isWholeSlot(offsets) -> WHOLE_SLOT
                        else -> withRecurrences(site = site, target = target, offsets = offsets)
                    }
                }
            }

            // The slot of an `in` argument has that argument's own structure, not that of the bounds, so check
            // directly whether a projected sibling reaching `target` hides something its own coverage does not reach.
            // Reads or covariant widenings out of the `in` slot drop nested coordinates separately during alignment.
            private fun isHidingContravariantArg(
                site: ProjectionSite,
                projected: ProjectedArg,
                target: KaTypeParameterSymbol,
            ): Boolean {
                val reaching = reachingParams(site = site, target = target, hidden = setOf(projected.param))
                val argType = if (reaching.isEmpty()) null else site.container.argumentType(projected.index)
                return argType != null && hidesUncovered(site = site, index = projected.index, argType = argType)
            }

            private fun hidesAny(site: ProjectionSite, argType: KaType): Boolean =
                mentionsAny(argType, skipped.ownStars) || hasMutableOrUninspected(argType, site.activeSkipped)

            // Whether the projected argument at `index` has something that its own coverage does not reach, also
            // behind a cutoff of its own. A covered argument is covered wherever its parameter stands for it.
            private fun hidesUncovered(site: ProjectionSite, index: Int, argType: KaType): Boolean {
                val below = coveredBelow(site.indices + index)
                return when {
                    below.isEmpty -> hidesAny(site = site, argType = argType)
                    mentionsAny(argType, skipped.ownStars) -> true
                    else -> hasUncoveredMutable(argType, below, site.activeSkipped)
                }
            }

            private fun coveredBelow(path: List<Int>): CoveredPositions =
                path.fold(covered) { coverage, step -> coverage.forChild(step) }

            private fun collectHiddenOffsets(
                site: ProjectionSite,
                target: KaTypeParameterSymbol,
                slotIndex: Int,
                reachingBounds: Stars,
                hidingArguments: List<ProjectedArg>,
            ): Set<List<Int>> = buildSet {
                if (reachingBounds.isNotEmpty()) {
                    addAll(occurrences(site = site, target = target, params = reachingBounds))
                }
                for (projected in hidingArguments) {
                    if (isWholeSlot(this)) break
                    val reaching = reachingParams(site = site, target = target, hidden = setOf(projected.param))
                    val argType = if (reaching.isEmpty()) null else site.container.argumentType(projected.index)
                    if (argType != null) {
                        addAll(
                            hiddenByArgument(
                                site = site,
                                argType = argType,
                                projected = projected,
                                target = target,
                                slotIndex = slotIndex,
                                reaching = reaching,
                            ),
                        )
                    }
                }
            }

            private fun isWholeSlot(offsets: Set<List<Int>>): Boolean =
                emptyList<Int>() in offsets || offsets.size > MAX_SLOT_CUTOFFS

            // Where `target` recurs in its own bounds, it hides the same as in its slot.
            private fun withRecurrences(
                site: ProjectionSite,
                target: KaTypeParameterSymbol,
                offsets: Set<List<Int>>,
            ): List<List<Int>> {
                val searches = occurrenceSearches(site, target, target)
                val all = offsets + searches.flatMap { it.paths + it.cutoffs }
                val isPrecise = !isWholeSlot(all) && searches.none { it.isOverflow }
                return if (isPrecise) all.toList() else WHOLE_SLOT
            }

            // The parameters in the bounds of `target` that are or lead to one of `hidden`, except its own.
            private fun reachingParams(site: ProjectionSite, target: KaTypeParameterSymbol, hidden: Stars): Stars {
                val isReached = target in exposingStars(unsubstituted = site.unsubstituted, hidden = hidden)
                return if (isReached) {
                    exposingParams(unsubstituted = site.unsubstituted, hidden = hidden) - target
                } else {
                    emptySet()
                }
            }

            // Where `params` occur in the bounds of `target`, or the whole slot when that is not known in full.
            private fun occurrences(
                site: ProjectionSite,
                target: KaTypeParameterSymbol,
                params: Stars,
            ): List<List<Int>> {
                val offsets = linkedSetOf<List<Int>>()
                var isWhole = false
                for (param in params) {
                    val searches = occurrenceSearches(site, target, param)
                    if (searches.any { it.isOverflow }) {
                        isWhole = true
                    } else {
                        searches.forEach { search ->
                            offsets.addAll(search.paths)
                            offsets.addAll(search.cutoffs)
                        }
                        isWhole = isWholeSlot(offsets)
                    }
                    if (isWhole) break
                }
                return if (isWhole || offsets.isEmpty()) WHOLE_SLOT else offsets.toList()
            }

            private fun occurrenceSearches(
                site: ProjectionSite,
                target: KaTypeParameterSymbol,
                param: KaTypeParameterSymbol,
            ): List<PathSearch> = starOccurrenceSearches(star = target, param = param, substituted = site.substituted)

            @Suppress("LongParameterList")
            private fun isUncoveredContravariant(
                container: KaClassType,
                slotIndex: Int,
                slotParam: KaTypeParameterSymbol,
                slotPath: List<Int>,
                unsubstituted: Stars,
                activeSkipped: Stars,
            ): Boolean = if (!covered.contains(slotPath)) {
                true
            } else {
                scopedStarBounds(
                    container = container,
                    slot = slotIndex,
                    star = slotParam,
                    unsubstituted = emptySet(),
                    containerUnsubstituted = unsubstituted,
                    skipped = skipped,
                    activeSkipped = activeSkipped,
                ).any { scoped ->
                    scoped.bounds.any { bound ->
                        hasUncoveredMutable(bound, CoveredPositions.ROOT, scoped.skippedParams) ||
                            mentionsAny(bound, skipped.ownStars)
                    }
                }
            }

            private fun hidingBoundParams(
                container: KaClassType,
                candidates: List<ProjectedArg>,
                unsubstituted: Stars,
                activeSkipped: Stars,
            ): Stars = candidates.filter { (index, param) ->
                scopedStarBounds(
                    container = container,
                    slot = index,
                    star = param,
                    unsubstituted = emptySet(),
                    containerUnsubstituted = unsubstituted,
                    skipped = skipped,
                    activeSkipped = activeSkipped,
                ).any { scoped ->
                    scoped.bounds.any {
                        hasMutableOrUninspected(it, scoped.skippedParams) || mentionsAny(it, skipped.ownStars)
                    }
                }
            }.map { it.param }.toSet()

            // Where `target` leads to something that the coverage of the `projected` argument does not reach.
            @Suppress("LongParameterList")
            private fun hiddenByArgument(
                site: ProjectionSite,
                argType: KaType,
                projected: ProjectedArg,
                target: KaTypeParameterSymbol,
                slotIndex: Int,
                reaching: Stars,
            ): List<List<Int>> {
                val (index, param) = projected
                val isMentioningOwn = mentionsAny(argType, skipped.ownStars)
                val hidingAny = lazy(LazyThreadSafetyMode.NONE) {
                    isMentioningOwn || hasMutableOrUninspected(argType, site.activeSkipped)
                }
                val searches = if (isMentioningOwn || covered.isEmpty) {
                    emptyList()
                } else {
                    occurrenceSearches(site, target, param)
                }
                val hasIndirect = (reaching - param).any { mid -> target.upperBounds.any { mentions(it, mid) } }
                val hasCut = searches.any { it.isOverflow || it.cutoffs.isNotEmpty() }
                return if (hasIndirect || hasCut || searches.all { it.paths.isEmpty() }) {
                    if (hidingAny.value) occurrences(site = site, target = target, params = reaching) else emptyList()
                } else {
                    val direct = uncoveredDirectOffsets(
                        site = site,
                        argType = argType,
                        slotIndex = slotIndex,
                        searches = searches,
                        hidingAny = hidingAny,
                    )
                    val isRecurring = direct.isEmpty() &&
                        target.upperBounds.any { mentions(it, target) } &&
                        hidesUncovered(site = site, index = index, argType = argType)
                    val recurring = if (isRecurring) {
                        uncoveredRecurrences(site = site, target = target, slotIndex = slotIndex)
                    } else {
                        emptyList()
                    }
                    direct + recurring
                }
            }

            private fun uncoveredDirectOffsets(
                site: ProjectionSite,
                argType: KaType,
                slotIndex: Int,
                searches: List<PathSearch>,
                hidingAny: Lazy<Boolean>,
            ): List<List<Int>> = searches.asSequence().flatMap { it.paths }.distinct().filter { offset ->
                val below = coveredBelow(site.indices + slotIndex + offset)
                if (below.isEmpty) hidingAny.value else hasUncoveredMutable(argType, below, site.activeSkipped)
            }.toList()

            private fun uncoveredRecurrences(
                site: ProjectionSite,
                target: KaTypeParameterSymbol,
                slotIndex: Int,
            ): List<List<Int>> {
                val searches = occurrenceSearches(site, target, target)
                val paths = searches.flatMap { it.paths + it.cutoffs }.distinct()
                return if (searches.any { it.isOverflow } || paths.isEmpty()) {
                    WHOLE_SLOT
                } else {
                    paths.filterNot { offset -> covered.coversSubtree(site.indices + slotIndex + offset) }
                }
            }
        }

        private fun visitContainer(
            container: KaClassType,
            parent: TypePosition?,
            state: WalkState,
            unsubstituted: Stars,
        ): Set<Any> {
            if (!isDone) {
                siblingChecker.check(
                    container = container,
                    indices = parent?.indices.orEmpty(),
                    activeSkipped = state.skippedParams,
                )
            }
            if (isDone) return emptySet()
            val hasStarParam = skipped.starParams.isNotEmpty() && container.usesStarParam(skipped.starParams)
            val hasProjectedParam = skipped.projectedParams.isNotEmpty() &&
                container.usesProjectedParam(skipped.projectedParams)
            if (parent != null && (hasStarParam || hasProjectedParam)) skips++
            val children = container.positions(
                unsubstituted = unsubstituted,
                starParams = skipped.starParams,
                projectedParams = skipped.projectedParams,
            )
            return visitContainerChildren(
                container = container,
                parent = parent,
                state = state,
                unsubstituted = unsubstituted,
                children = children,
            )
        }

        private fun visitContainerChildren(
            container: KaClassType,
            parent: TypePosition?,
            state: WalkState,
            unsubstituted: Stars,
            children: List<TypePosition>,
        ): Set<Any> = buildSet {
            val steps = containerWalkSteps(
                container = container,
                parent = parent,
                state = state,
                unsubstituted = unsubstituted,
                skipped = skipped,
                children = children,
            )
            val isNewContainer = ancestors.add(container)
            steps.forEach { (nested, nextState) ->
                if (!isDone) addAll(visit(position = nested, state = nextState))
            }
            if (isNewContainer) ancestors.remove(container)
        }
    }

    private fun KaClassType.usesStarParam(starParams: Stars): Boolean =
        allTypeArguments.any { it.isStarParam(starParams) }

    private fun KaClassType.usesProjectedParam(projectedParams: Stars): Boolean = allTypeArguments.any { projection ->
        projection.isProjectedParam(projectedParams)
    }

    internal fun positionsOf(type: KaClassType, skipped: Skipped, unsubstituted: Stars): List<TypePosition> =
        type.positions(
            unsubstituted = unsubstituted,
            starParams = skipped.starParams,
            projectedParams = skipped.projectedParams,
        )

    private fun KaClassType.positions(
        unsubstituted: Stars = emptySet(),
        starParams: Stars = emptySet(),
        projectedParams: Stars = emptySet(),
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
                    projectedParams = projectedParams,
                )
            } else {
                projection.type?.let(::listOf).orEmpty()
            }
            bounds.map {
                TypePosition(path = "argument ${index + 1}", type = it, indices = listOf(index), star = star)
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

    // A star or projected argument leaves its parameter in the bounds. With `shadowed`, that parameter is left out of
    // them when it is one of those, so that every occurrence that remains comes from another argument.
    @Suppress("LongParameterList")
    internal fun starArgumentBounds(
        exposed: KaClassType,
        index: Int,
        unsubstituted: Stars = emptySet(),
        starParams: Stars = emptySet(),
        projectedParams: Stars = emptySet(),
        shadowed: KaTypeParameterSymbol? = null,
    ): List<KaType> = starBoundsCache.getOrPut(
        StarBoundsKey(
            exposed = exposed,
            index = index,
            unsubstituted = unsubstituted,
            starParams = starParams,
            projectedParams = projectedParams,
            shadowed = shadowed?.takeIf {
                it in unsubstitutedParams(type = exposed, starParams = starParams, projectedParams = projectedParams)
            },
        ),
    ) {
        computeStarArgumentBounds(
            exposed = exposed,
            index = index,
            unsubstituted = unsubstituted,
            starParams = starParams,
            projectedParams = projectedParams,
            maskedInner = shadowed?.let(::setOf).orEmpty(),
        )
    }

    @Suppress("LongParameterList")
    internal fun computeStarArgumentBounds(
        exposed: KaClassType,
        index: Int,
        unsubstituted: Stars = emptySet(),
        starParams: Stars = emptySet(),
        projectedParams: Stars = emptySet(),
        maskedInner: Stars = emptySet(),
        maskedOuter: Stars = emptySet(),
    ): List<KaType> = with(session) {
        val template = exposed.symbol.defaultType as? KaClassType ?: return emptyList()
        val parameter = (template.argumentType(index)?.unwrap() as? KaTypeParameterType)?.symbol ?: return emptyList()
        val exposedQualifiers = exposed.qualifiers.associateBy { it.symbol }
        val outerMasker = if (maskedOuter.isEmpty()) {
            null
        } else {
            buildSubstitutor { maskedOuter.forEach { substitution(it, builtinTypes.nullableAny) } }
        }
        val substitutor = buildSubstitutor {
            template.qualifiers.forEach { qualifier ->
                val projections = exposedQualifiers[qualifier.symbol]?.typeArguments.orEmpty()
                qualifier.typeArguments.zip(projections).forEach { (paramProjection, actualProjection) ->
                    val paramSymbol = (paramProjection.type?.unwrap() as? KaTypeParameterType)?.symbol
                    val actualType = actualSubstitutionType(
                        paramSymbol = paramSymbol,
                        actualProjection = actualProjection,
                        starParams = starParams,
                        projectedParams = projectedParams,
                        maskedInner = maskedInner,
                        outerMasker = outerMasker,
                    )
                    if (paramSymbol != null && paramSymbol !in unsubstituted && actualType != null) {
                        substitution(paramSymbol, actualType)
                    }
                }
            }
        }
        parameter.upperBounds.map { substitutor.substitute(it) }
    }

    // Project the occurrence before substituting actual types. A fixed supertype argument has no dependency on
    // the written argument, even if the two types are equal.
    internal fun widenedArgumentSearch(type: KaClassType, superclass: ClassId, index: Int): PathSearch =
        widenedSearches.getOrPut(WidenedKey(subclass = type.symbol, superclass = superclass, index = index)) {
            val template = with(session) { type.symbol.defaultType as? KaClassType }
            val parameter = template?.argumentType(index) as? KaTypeParameterType
            val supertype = parameter?.let { template.supertypeWithClassifier(superclass) }
            if (parameter == null || supertype == null) {
                PathSearch(emptyList())
            } else {
                pathsToBounded(supertype, parameter.symbol, followStars = false)
            }
        }

    private fun KaClassType.viewedAs(classifier: ClassId): KaClassType? =
        takeIf { it.classId == classifier } ?: supertypeWithClassifier(classifier)

    private fun KaType.supertypeWithClassifier(classId: ClassId): KaClassType? = with(session) {
        allSupertypes.flatMap(::classTypesOf).firstOrNull { it.classId == classId }
    }

    private data class WidenedKey(val subclass: KaClassLikeSymbol, val superclass: ClassId, val index: Int)

    private data class TypesAtPath(val types: List<KaType>, val isOverflow: Boolean = false) {
        companion object {
            val OVERFLOW = TypesAtPath(emptyList(), isOverflow = true)
        }
    }
}

private fun cutoffMatches(
    cutoff: Any,
    type: KaType,
    ancestors: Set<KaType>,
    stars: Stars,
    state: CollectionTypes.WalkState,
): Boolean = if (cutoff is CollectionTypes.FBoundClean) {
    val origin = state.starOrigins[cutoff.symbol]
    cutoff.symbol in stars &&
        origin?.bounds == cutoff.bounds &&
        origin.skippedParams == cutoff.skippedParams
} else {
    cutoff == type || cutoff in ancestors || cutoff in stars
}

private fun stripStarCutoff(cutoffs: Set<Any>, star: KaTypeParameterSymbol?): Set<Any> = if (star == null) {
    cutoffs
} else {
    cutoffs.filterNot { cutoff ->
        when (cutoff) {
            star -> true
            is CollectionTypes.FBoundClean -> cutoff.symbol == star
            else -> false
        }
    }.toSet()
}

private fun CollectionTypes.targetSlots(
    container: KaClassType,
    arguments: List<KaTypeProjection>,
    starParams: Stars,
): List<Pair<KaTypeParameterSymbol, Int>> = arguments.indices.mapNotNull { index ->
    val arg = arguments[index]
    val param = if (arg.isStar(starParams) || arg.isContravariant) templateParameter(container, index) else null
    param?.let { it to index }
}

private fun CollectionTypes.projectionCandidates(
    container: KaClassType,
    arguments: List<KaTypeProjection>,
    skipped: CollectionTypes.Skipped,
): List<CollectionTypes.ProjectedArg> = arguments.indices.mapNotNull { index ->
    val arg = arguments[index]
    val isAliasParam = arg.isStar(skipped.starParams) || arg.isProjectedParam(skipped.projectedParams)
    val param = if (arg.isProjected || isAliasParam) templateParameter(container, index) else null
    param?.let { CollectionTypes.ProjectedArg(index = index, param = it) }
}

internal fun childPosition(
    parent: CollectionTypes.TypePosition?,
    child: CollectionTypes.TypePosition,
): CollectionTypes.TypePosition = if (parent == null) {
    child
} else {
    CollectionTypes.TypePosition(
        path = "${parent.path} → ${child.path}",
        type = child.type,
        indices = parent.indices + child.indices,
        star = child.star,
    )
}

@Suppress("LongParameterList")
private fun KaSession.actualSubstitutionType(
    paramSymbol: KaTypeParameterSymbol?,
    actualProjection: KaTypeProjection,
    starParams: Stars,
    projectedParams: Stars,
    maskedInner: Stars,
    outerMasker: KaSubstitutor?,
): KaType? {
    val isOpen = actualProjection.isProjected ||
        actualProjection.isStar(starParams) ||
        actualProjection.isProjectedParam(projectedParams)
    return when {
        !isOpen -> actualProjection.type?.let { outerMasker?.substitute(it) ?: it }
        paramSymbol in maskedInner -> builtinTypes.nullableAny
        else -> null
    }
}

// Whether `type` nests at most `limit` types, counting a shared one each time that it occurs.
private fun KaType.hasAtMost(limit: Int): Boolean = countTypes(limit) <= limit

private fun KaType.countTypes(limit: Int): Int = when (this) {
    is KaFlexibleType -> {
        val lower = lowerBound.countTypes(limit)
        if (lower > limit) lower else lower + upperBound.countTypes(limit - lower)
    }

    is KaDefinitelyNotNullType -> {
        original.countTypes(limit)
    }

    is KaIntersectionType -> {
        conjuncts.fold(1) { count, conjunct ->
            if (count > limit) count else count + conjunct.countTypes(limit - count)
        }
    }

    is KaClassType -> {
        allTypeArguments.fold(1) { count, argument ->
            if (count > limit) count else count + (argument.type?.countTypes(limit - count) ?: 0)
        }
    }

    else -> {
        1
    }
}

private fun KaClassType.isArgumentMarker(): Boolean =
    classId == ARGUMENT_MARKER && allTypeArguments.firstOrNull()?.type is KaDynamicType

@Suppress("LongParameterList")
private fun CollectionTypes.containerWalkSteps(
    container: KaClassType,
    parent: CollectionTypes.TypePosition?,
    state: CollectionTypes.WalkState,
    unsubstituted: Stars,
    skipped: CollectionTypes.Skipped,
    children: List<CollectionTypes.TypePosition>,
): List<Pair<CollectionTypes.TypePosition, CollectionTypes.WalkState>> {
    val hasStars = children.any { it.star != null }
    val containerUnsubstituted = if (hasStars) {
        unsubstitutedParams(
            type = container,
            starParams = skipped.starParams,
            projectedParams = skipped.projectedParams,
        ) - unsubstituted
    } else {
        emptySet()
    }
    return children.groupBy { it.indices }.values.flatMap { group ->
        val first = group.firstOrNull()
        val star = first?.star
        val slot = first?.run { indices.firstOrNull() }
        if (star == null || slot == null) {
            group.map { child -> childPosition(parent = parent, child = child) to state }
        } else {
            starSlotWalkSteps(
                container = container,
                parent = parent,
                state = state,
                slot = slot,
                star = star,
                defaultBounds = group.map { it.type },
                unsubstituted = unsubstituted,
                containerUnsubstituted = containerUnsubstituted,
                skipped = skipped,
            )
        }
    }
}

@Suppress("LongParameterList")
private fun CollectionTypes.starSlotWalkSteps(
    container: KaClassType,
    parent: CollectionTypes.TypePosition?,
    state: CollectionTypes.WalkState,
    slot: Int,
    star: KaTypeParameterSymbol,
    defaultBounds: List<KaType>,
    unsubstituted: Stars,
    containerUnsubstituted: Stars,
    skipped: CollectionTypes.Skipped,
): List<Pair<CollectionTypes.TypePosition, CollectionTypes.WalkState>> = scopedStarBounds(
    container = container,
    slot = slot,
    star = star,
    unsubstituted = unsubstituted,
    containerUnsubstituted = containerUnsubstituted,
    skipped = skipped,
    activeSkipped = state.skippedParams,
    defaultBounds = defaultBounds,
).flatMap { scoped ->
    scoped.bounds.map { bound ->
        val child = CollectionTypes.TypePosition(
            path = "argument ${slot + 1}",
            type = bound,
            indices = listOf(slot),
            star = star,
        )
        val nested = childPosition(parent = parent, child = child)
        val nextState = childWalkState(
            state = state,
            child = nested,
            bounds = scoped.bounds,
            skippedParams = scoped.skippedParams,
            shadowed = scoped.shadowed,
        )
        nested to nextState
    }
}

// Separates shadowed parameters of `container` from outer parameters forwarded through invariant sibling arguments.
// When a parameter appears in both roles inside `star`'s bounds, splits into an inner pass (masking forwarded outer
// occurrences) and, if the outer parameter still has uncovered positions, an outer pass (masking inner occurrences).
@Suppress("LongParameterList")
internal fun CollectionTypes.scopedStarBounds(
    container: KaClassType,
    slot: Int,
    star: KaTypeParameterSymbol,
    unsubstituted: Stars,
    containerUnsubstituted: Stars,
    skipped: CollectionTypes.Skipped,
    activeSkipped: Stars,
    defaultBounds: List<KaType>? = null,
): List<CollectionTypes.ScopedStarBounds> {
    val shadowing = starShadowing(
        container = container,
        star = star,
        containerUnsubstituted = containerUnsubstituted,
        skipped = skipped,
        activeSkipped = activeSkipped,
    )
    val bounds = defaultBounds ?: starArgumentBounds(
        exposed = container,
        index = slot,
        unsubstituted = unsubstituted,
        starParams = skipped.starParams,
        projectedParams = skipped.projectedParams,
    )
    return if (shadowing.ambiguous.isEmpty()) {
        listOf(
            CollectionTypes.ScopedStarBounds(
                bounds = bounds,
                skippedParams = activeSkipped - shadowing.shadowed,
                shadowed = shadowing.shadowed,
            ),
        )
    } else {
        splitAmbiguousStarBounds(
            container = container,
            slot = slot,
            star = star,
            unsubstituted = unsubstituted,
            containerUnsubstituted = containerUnsubstituted,
            skipped = skipped,
            activeSkipped = activeSkipped,
            shadowing = shadowing,
        )
    }
}

@Suppress("LongParameterList")
private fun CollectionTypes.splitAmbiguousStarBounds(
    container: KaClassType,
    slot: Int,
    star: KaTypeParameterSymbol,
    unsubstituted: Stars,
    containerUnsubstituted: Stars,
    skipped: CollectionTypes.Skipped,
    activeSkipped: Stars,
    shadowing: CollectionTypes.StarShadowing,
): List<CollectionTypes.ScopedStarBounds> {
    val innerBounds = computeStarArgumentBounds(
        exposed = container,
        index = slot,
        unsubstituted = unsubstituted,
        starParams = skipped.starParams,
        projectedParams = skipped.projectedParams,
        maskedOuter = shadowing.ambiguous,
    )
    val innerScope = CollectionTypes.ScopedStarBounds(
        bounds = innerBounds,
        skippedParams = activeSkipped - shadowing.shadowed,
        shadowed = shadowing.shadowed,
    )
    val hasOpenAmbiguous = shadowing.ambiguous.any { it in skipped.openParams }
    return if (!hasOpenAmbiguous) {
        listOf(innerScope)
    } else {
        val purelyShadowed = shadowing.shadowed - shadowing.ambiguous
        val maskedInner = exposingParams(
            unsubstituted = containerUnsubstituted,
            hidden = shadowing.ambiguous,
        ) - star
        val outerBounds = computeStarArgumentBounds(
            exposed = container,
            index = slot,
            unsubstituted = unsubstituted,
            starParams = skipped.starParams,
            projectedParams = skipped.projectedParams,
            maskedInner = maskedInner,
        )
        val outerScope = CollectionTypes.ScopedStarBounds(
            bounds = outerBounds,
            skippedParams = activeSkipped - purelyShadowed,
            shadowed = purelyShadowed,
        )
        listOf(innerScope, outerScope)
    }
}

private fun CollectionTypes.starShadowing(
    container: KaClassType,
    star: KaTypeParameterSymbol,
    containerUnsubstituted: Stars,
    skipped: CollectionTypes.Skipped,
    activeSkipped: Stars,
): CollectionTypes.StarShadowing {
    if (containerUnsubstituted.isEmpty()) {
        return CollectionTypes.StarShadowing(shadowed = emptySet(), ambiguous = emptySet())
    }
    val shadowed = reachedInStar(reached = setOf(star), pool = containerUnsubstituted)
    val ambiguous = forwardedParams(
        container = container,
        skipped = skipped,
        candidates = shadowed intersect activeSkipped,
    )
    return CollectionTypes.StarShadowing(shadowed = shadowed, ambiguous = ambiguous)
}

private tailrec fun CollectionTypes.reachedInStar(reached: Stars, pool: Stars): Stars {
    val added = pool.filter { candidate ->
        candidate !in reached && reached.any { current -> current.upperBounds.any { mentions(it, candidate) } }
    }
    return if (added.isEmpty()) reached else reachedInStar(reached = reached + added, pool = pool)
}

private fun CollectionTypes.forwardedParams(
    container: KaClassType,
    skipped: CollectionTypes.Skipped,
    candidates: Stars,
): Stars {
    if (candidates.isEmpty()) return emptySet()
    val invariantArgs = container.allTypeArguments.mapNotNull { projection ->
        val isOpen = projection.isProjected ||
            projection.isStar(skipped.starParams) ||
            projection.isProjectedParam(skipped.projectedParams)
        if (isOpen) null else projection.type
    }
    return if (invariantArgs.isEmpty()) {
        emptySet()
    } else {
        candidates.filter { param ->
            invariantArgs.any { arg -> mentionsViaStars(type = arg, param = param, starParams = skipped.starParams) }
        }.toSet()
    }
}

private fun CollectionTypes.mentionsViaStars(type: KaType, param: KaTypeParameterSymbol, starParams: Stars): Boolean {
    val search = pathsToBounded(type = type, parameter = param, followStars = true, starParams = starParams)
    return search.paths.isNotEmpty() || search.isOverflow
}

private fun childWalkState(
    state: CollectionTypes.WalkState,
    child: CollectionTypes.TypePosition,
    bounds: List<KaType>,
    skippedParams: Stars,
    shadowed: Stars,
): CollectionTypes.WalkState {
    val star = child.star
    val cleared = if (star == null) shadowed else shadowed - star
    val remainingOrigins = if (cleared.isEmpty()) state.starOrigins else state.starOrigins - cleared
    val nextOrigins = if (star != null && star !in state.expandedStars) {
        val origin = CollectionTypes.StarOrigin(
            indices = child.indices,
            bounds = bounds,
            skippedParams = skippedParams,
        )
        remainingOrigins + (star to origin)
    } else {
        remainingOrigins
    }
    return state.copy(skippedParams = skippedParams, starOrigins = nextOrigins)
}

// Arguments that stay parameters in the bounds of the class's stars.
internal fun CollectionTypes.unsubstitutedParams(
    type: KaClassType,
    starParams: Stars = emptySet(),
    projectedParams: Stars = emptySet(),
): Stars = buildSet {
    type.allTypeArguments.forEachIndexed { index, projection ->
        val isUnsubstituted = projection.isProjected ||
            projection.isStar(starParams) ||
            projection.isProjectedParam(projectedParams)
        if (isUnsubstituted) templateParameter(type, index)?.let(::add)
    }
}

// The other parameters of `type`, which have its argument in the bounds of its stars.
private fun CollectionTypes.substitutedParams(type: KaClassType, unsubstituted: Stars): Stars =
    type.allTypeArguments.indices.mapNotNull { templateParameter(type, it) }.toSet() - unsubstituted

private fun CollectionTypes.exposingStars(unsubstituted: Stars, hidden: Stars): Stars {
    val direct = unsubstituted.filter { param ->
        param.upperBounds.any { bound -> hidden.any { it != param && mentions(bound, it) } }
    }.toSet()
    return if (direct.isEmpty()) emptySet() else exposingParams(unsubstituted = unsubstituted, hidden = direct)
}

// `hidden` and every other unsubstituted parameter whose bounds lead to one of them.
internal tailrec fun CollectionTypes.exposingParams(unsubstituted: Stars, hidden: Stars): Stars {
    val added = unsubstituted.filter { param ->
        param !in hidden && param.upperBounds.any { bound -> hidden.any { mentions(bound, it) } }
    }
    return if (added.isEmpty()) hidden else exposingParams(unsubstituted = unsubstituted, hidden = hidden + added)
}

internal fun aliasStarParams(written: KaClassType, alias: KaTypeAliasSymbol): Stars = buildSet {
    written.allTypeArguments.forEachIndexed { index, argument ->
        val param = alias.typeParameters.getOrNull(index)
        if (argument is KaStarTypeProjection && param != null) add(param)
    }
}

internal fun CollectionTypes.aliasProjectedParams(written: KaClassType, alias: KaTypeAliasSymbol): Stars = buildSet {
    written.allTypeArguments.forEachIndexed { index, argument ->
        val param = alias.typeParameters.getOrNull(index)
        val isHidden = argument.isProjected && argument.type?.let(::isMutableCollection) != true
        if (isHidden && param != null) add(param)
    }
}

// The coverage of a type's written arguments, extended to the stars beside them.
internal fun CollectionTypes.withSiblingStars(type: KaClassType?, written: CoveredPositions): CoveredPositions =
    if (type == null) {
        written
    } else {
        CoveredPositions.merge(listOf(written, siblingStarCovered(type = type, written = written)))
    }

internal fun KaType.isFreeBoundType(): Boolean = when (val base = unwrap()) {
    is KaTypeParameterType, is KaCapturedType -> true
    is KaIntersectionType -> base.conjuncts.any(KaType::isFreeBoundType)
    else -> false
}

private fun KaType.matchesCaptured(captured: Set<KaCapturedType>): Boolean =
    captured.isNotEmpty() && matchedCaptured(captured) != null

private fun KaType.matchedCaptured(captured: Set<KaCapturedType>): KaCapturedType? {
    val lower = unwrap() as? KaCapturedType
    val upper = (this as? KaFlexibleType)?.run { upperBound.unwrap() as? KaCapturedType }
    return when {
        lower != null && lower in captured -> lower
        upper != null && upper in captured -> upper
        else -> null
    }
}

// A star's parameter that recurs in its own bound has `starIndices`, the position of that star. It stands for the same
// type, so coverage of the star counts for it too.
internal fun CollectionTypes.TypePosition.isCoveredBy(covered: CoveredPositions): Boolean =
    covered.contains(indices) || starIndices?.let(covered::contains) == true

// The most positions one collection reports, which bounds the work on exponentially expanding types.
internal const val MAX_MUTABLE_POSITIONS = 64

// The most paths one coverage or exclusion list keeps. It is larger than the reporting limit because these paths decide
// whether a position is reported at all. Dropping coverage past it can only duplicate a finding, but a dropped
// exclusion could hide one, so an exclusion list that overflows is never used.
internal const val MAX_COVERAGE_PATHS = 1024

// The most types one path search expands, for bounds whose stars all reach each other.
private const val MAX_PATH_VISITS = 4096

// The deepest nested cutoff-hiding check before failing closed, preventing stack exhaustion on recursive star cycles.
private const val MAX_CUTOFF_CHECK_DEPTH = 32

// The most nested types in a bound whose arguments one path search tells apart from unsubstituted parameters.
private const val MAX_MARKED_TYPES = 256

// Stands around an argument in the concrete form of a bound, paired with `dynamic` so user bounds never match it.
private val ARGUMENT_MARKER = ClassId.fromString("kotlin/Pair")

// The most places in the bounds of one star that are cut off one by one. With more, the whole star is.
private const val MAX_SLOT_CUTOFFS = 16

private val WHOLE_SLOT = listOf(emptyList<Int>())

// The most memo entries checked across one path search, preventing quadratic scans on large star sets.
private const val MAX_PATH_LOOKUPS = MAX_PATH_VISITS * 16

// The most prefixed path entries materialized in one path search, bounding memory on deep chains.
private const val MAX_PATH_WORK = MAX_COVERAGE_PATHS * 64

// The most active-cutoff clean entries stored per type inside a single PositionCollector run.
private const val MAX_LOCAL_CLEAN_ENTRIES = 16

// The most path-specific clean entries cached inside a single PositionCollector run.
private const val MAX_PATH_CLEAN_ENTRIES = MAX_PATH_VISITS * 4

// The most distinct expansions of one star parameter (or one root star) inside a single bounded search,
// plus additional room for each mutable position discovered (up to MAX_COVERAGE_PATHS, including covered
// positions) so deep mutable star DAGs reach the prefix-coverage cap cleanly.
internal const val MAX_STAR_EXPANSIONS = 64

// Types that a walk expands before it starts to look ahead for branches without a mutable position. Below the cap for
// one star, so that a clean star tree cannot use that up first.
private const val LOOKAHEAD_START = MAX_STAR_EXPANSIONS / 2

private const val STAR_EXPANSIONS_PER_POSITION = 4

private typealias Stars = Set<KaTypeParameterSymbol>

// An argument that is the parameter of an alias given `*`.
internal fun KaTypeProjection.isStarParam(starParams: Set<KaTypeParameterSymbol>): Boolean =
    this !is KaStarTypeProjection && isStar(starParams)

internal fun KaTypeProjection.isStar(starParams: Set<KaTypeParameterSymbol>): Boolean =
    if (this is KaStarTypeProjection) {
        true
    } else {
        starParams.isNotEmpty() && (type?.unwrap() as? KaTypeParameterType)?.symbol in starParams
    }

// An argument that is the parameter of an alias, which the alias's own argument projects.
internal fun KaTypeProjection.isProjectedParam(projectedParams: Stars): Boolean =
    projectedParams.isNotEmpty() && (type?.unwrap() as? KaTypeParameterType)?.symbol in projectedParams

// An `out` or `in` argument.
internal val KaTypeProjection.isProjected: Boolean
    get() = this is KaTypeArgumentWithVariance && variance != Variance.INVARIANT

internal val KaTypeProjection.isContravariant: Boolean
    get() = this is KaTypeArgumentWithVariance && variance == Variance.IN_VARIANCE

internal val KaTypeProjection.isCovariantOrStar: Boolean
    get() = when (this) {
        is KaStarTypeProjection -> true
        is KaTypeArgumentWithVariance -> variance == Variance.OUT_VARIANCE
    }

internal tailrec fun KaType.unwrap(): KaType = when (this) {
    is KaFlexibleType -> lowerBound.unwrap()
    is KaDefinitelyNotNullType -> original.unwrap()
    else -> this
}

internal val KaClassType.allTypeArguments: List<KaTypeProjection>
    get() = if (this is KaFunctionType) typeArguments else qualifiers.asReversed().flatMap { it.typeArguments }

internal fun KaClassType.argumentType(index: Int): KaType? = allTypeArguments.getOrNull(index)?.type

// Whether `type` is definitely a mutable collection regardless of `allowedTypes`, used for Java parameter checks.
internal fun KaSession.isDefinitelyMutableCollection(type: KaType): Boolean =
    when (val expanded = type.fullyExpandedType) {
        is KaErrorType -> {
            false
        }

        is KaFlexibleType -> {
            isDefinitelyMutableCollection(expanded.lowerBound) && isDefinitelyMutableCollection(expanded.upperBound)
        }

        is KaIntersectionType -> {
            expanded.conjuncts.any(::isDefinitelyMutableCollection)
        }

        is KaDefinitelyNotNullType -> {
            isDefinitelyMutableCollection(expanded.original)
        }

        else -> {
            isDefinitelyMutableClass(expanded)
        }
    }

internal fun KaSession.isDefinitelyMutableClass(type: KaType): Boolean =
    type.hasMutableCollectionClassifier || mutabilitySupertypes(type).any(::isDefinitelyMutableClassifier)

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

// A type parameter of a mutable class, such as MutableEntry.value's V, is not itself a mutable classifier.
private val KaType.hasMutableCollectionClassifier: Boolean
    get() {
        val classId = (this as? KaClassType)?.classId ?: return false
        val fqName = classId.asSingleFqName().asString()
        return fqName.startsWith("kotlin.collections.") && "Mutable" in fqName
    }
