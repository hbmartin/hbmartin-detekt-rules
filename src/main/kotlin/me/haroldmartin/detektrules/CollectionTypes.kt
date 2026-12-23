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

    internal val alignment = CollectionTypeAlignment(this)
    private val exposure = CollectionExposure(this)

    @Suppress("AvoidMutableCollections")
    private val starBoundsCache = mutableMapOf<StarBoundsKey, List<KaType>>()

    // Types with no mutable position, per set of skipped and star-aliased parameters. A type clean with neither
    // is clean for every set. A type can be clean and still hide a position behind a cutoff, so walks that track
    // cutoffs keep sets of their own.
    @Suppress("AvoidMutableCollections")
    private val cleanTypes = mutableMapOf<CleanKey, MutableSet<KaType>>()

    @Suppress("AvoidMutableCollections")
    private val widenedSearches = mutableMapOf<WidenedKey, PathSearch>()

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

    // Coverage of the type's stars by its written arguments, which the bounds of those stars can mention. `written` is
    // the coverage of all of them, since several can reach one position of a star through different bounds.
    fun siblingStarCovered(type: KaClassType, written: CoveredPositions): CoveredPositions {
        val siblings = writtenSiblings(type, written)
        if (siblings.all { it.covered.isEmpty }) return CoveredPositions.EMPTY
        return CoveredPositions.merge(
            type.allTypeArguments.mapIndexedNotNull { index, projection ->
                val star = if (projection is KaStarTypeProjection) templateParameter(type, index) else null
                star?.let {
                    starCovered(type = type, starIndex = index, star = it, siblings = siblings).prepend(listOf(index))
                }
            },
        )
    }

    @Suppress("LongParameterList")
    internal fun pathsBelowStar(
        bound: KaType,
        param: KaTypeParameterSymbol,
        star: KaTypeParameterSymbol,
        followMultiBoundStars: Boolean = false,
        isExcludingCutoffs: Boolean = false,
        multiBoundSkipped: Stars? = null,
    ): PathSearch = PathFinder(
        parameter = param,
        isFollowingStars = true,
        isExcludingCutoffs = isExcludingCutoffs,
        starParams = emptySet(),
        isFollowingMultiBoundStars = followMultiBoundStars,
        multiBoundSkipped = multiBoundSkipped,
    ).search(bound, setOf(star))

    // The mutable positions of `type` that `covered` does not reach. Coverage of another type in the same coordinates
    // must leave them out. Occurrences of `skippedParams` have none.
    internal fun uncoveredPositions(
        type: KaType,
        covered: CoveredPositions = CoveredPositions.EMPTY,
        skippedParams: Stars = emptySet(),
        expandedStars: Stars = emptySet(),
        expandedCaptured: Set<KaCapturedType> = emptySet(),
    ): Uncovered {
        val rootParam = (type.unwrap() as? KaTypeParameterType)?.symbol
        val isRootExpanded = rootParam in expandedStars || type.matchesCaptured(expandedCaptured)
        val isUninspected = !isRootExpanded && exposure.hasUninspectedMutableBound(
            root = type,
            skippedParams = skippedParams,
            isTrackingCutoffs = true,
            expandedStars = expandedStars,
            expandedCaptured = expandedCaptured,
        )
        return when {
            isRootExpanded -> {
                val rootPos = if (isMutableCollection(type) && !covered.contains(emptyList())) {
                    setOf(emptyList<Int>())
                } else {
                    emptySet()
                }
                Uncovered(positions = rootPos, cutoffs = setOf(emptyList()))
            }

            isUninspected -> {
                Uncovered(isOverflow = true)
            }

            else -> {
                collectUncovered(
                    type = type,
                    covered = covered,
                    skippedParams = skippedParams,
                    expandedStars = expandedStars,
                    expandedCaptured = expandedCaptured,
                    isRootSkipped = rootParam in skippedParams,
                )
            }
        }
    }

    @Suppress("LongParameterList")
    private fun collectUncovered(
        type: KaType,
        covered: CoveredPositions,
        skippedParams: Stars,
        expandedStars: Stars,
        expandedCaptured: Set<KaCapturedType>,
        isRootSkipped: Boolean,
    ): Uncovered {
        val collector = PositionCollector(
            limit = MAX_COVERAGE_PATHS,
            skipped = Skipped(
                params = skippedParams,
                expandedStars = expandedStars,
                expandedCaptured = expandedCaptured,
            ),
            covered = covered,
            isTrackingCutoffs = true,
            budget = VisitBudget(),
            isStoppingOnExhaustion = true,
        )
        val listed = collector.collect(type)
        val positions = buildSet {
            if (!isRootSkipped && isMutableCollection(type) && !covered.contains(emptyList())) add(emptyList())
            listed.mapTo(this) { it.indices }
        }
        val isRootFree = !isRootSkipped && type.isFreeBoundType()
        return Uncovered(
            positions = positions,
            cutoffs = collector.cutoffPaths,
            isOverflow = listed.size >= MAX_COVERAGE_PATHS ||
                collector.isCutoffOverflow ||
                collector.isBudgetExhausted,
            hasFreeTypeParams = isRootFree || collector.hasFreeTypeParams,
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
            val params = template.skippedParams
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
            val params = template.skippedParams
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
            val params = template.skippedParams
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

    // One written argument of a class with stars. `isFullyCovered` walks the whole argument, and only a star with
    // several bounds needs it.
    internal class WrittenSibling(
        val param: KaTypeParameterSymbol,
        val covered: CoveredPositions,
        val isProjected: Boolean,
        findFullyCovered: () -> Boolean,
    ) {
        val isFullyCovered by lazy(LazyThreadSafetyMode.NONE, findFullyCovered)
    }

    // What a type's own coverage does not reach: single positions, and the subtrees at `cutoffs`, where the search
    // stopped above a mutable position it did not list. An overflowed result is missing some of them.
    internal data class Uncovered(
        val positions: Set<List<Int>> = emptySet(),
        val cutoffs: Set<List<Int>> = emptySet(),
        val isOverflow: Boolean = false,
        val hasFreeTypeParams: Boolean = false,
    ) {
        val isEmpty: Boolean
            get() = positions.isEmpty() && cutoffs.isEmpty() && !isOverflow
    }

    // The same relative to `path`. Below a cutoff nothing was searched, so there the whole subtree is cut off.
    private fun Uncovered.below(path: List<Int>): Uncovered = copy(
        positions = positions.filter { it.startsWithPrefix(path) }.map { it.drop(path.size) }.toSet(),
        cutoffs = cutoffs.filter { it.startsWithPrefix(path) || path.startsWithPrefix(it) }
            .map { it.drop(path.size) }
            .toSet(),
    )

    fun argumentPrefixes(written: KaClassType, index: Int, followStars: Boolean = false): List<List<Int>> =
        argumentSearch(
            written = written,
            index = index,
            followStars = followStars,
            followMultiBoundStars = false,
        ).paths

    // An alias's parameter can occur at several positions in its expansion or can disappear entirely.
    internal fun argumentSearch(
        written: KaClassType,
        index: Int,
        followStars: Boolean = false,
        followMultiBoundStars: Boolean = true,
    ): PathSearch {
        val alias = written.symbol as? KaTypeAliasSymbol
        val parameter = alias?.run { typeParameters.getOrNull(index) }
        val starParams = if (alias != null && followStars) aliasStarParams(written, alias) else emptySet()
        return when {
            alias == null -> PathSearch(listOf(listOf(index)))

            parameter == null -> PathSearch(emptyList())

            else -> PathFinder(
                parameter = parameter,
                isFollowingStars = followStars,
                isExcludingCutoffs = false,
                starParams = starParams,
                isFollowingMultiBoundStars = followMultiBoundStars,
            ).search(alias.expandedType, emptySet())
        }
    }

    fun alignCovered(source: KaType?, target: KaType?, covered: CoveredPositions): CoveredPositions =
        alignment.alignCovered(source = source, target = target, covered = covered)

    fun alignParts(parts: List<CollectionTypeAlignment.Part>, target: KaType?): CoveredPositions =
        alignment.alignParts(parts = parts, target = target)

    fun hasConjuncts(type: KaType): Boolean = alignment.hasConjuncts(type)

    fun alignToClassifier(source: KaType?, target: ClassId, covered: CoveredPositions): CoveredPositions =
        alignment.alignToClassifier(source = source, target = target, covered = covered)

    fun supertypeView(type: KaType?, classifier: ClassId): KaClassType? =
        alignment.supertypeView(type = type, classifier = classifier)

    fun canProject(input: KaType, template: KaType): Boolean = alignment.canProject(input = input, template = template)

    fun projectCovered(input: KaType, covered: CoveredPositions, template: KaType): CoveredPositions =
        alignment.projectCovered(input = input, covered = covered, template = template)

    // Paths to one or more parameters, plus any star-cutoff paths when excluding uninspected recursive stars.
    // An overflowed search lists only some of them, so its paths can add coverage but must not be the only exclusions.
    data class PathSearch(
        val paths: List<List<Int>>,
        val cutoffs: List<List<Int>> = emptyList(),
        val isOverflow: Boolean = false,
        val hasBlockedMultiBound: Boolean = false,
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

    @Suppress("AvoidMutableCollections", "AvoidVarsExceptWithDelegate", "LongParameterList")
    private inner class PathFinder(
        private val parameter: KaTypeParameterSymbol,
        private val isFollowingStars: Boolean,
        private val isExcludingCutoffs: Boolean,
        private val starParams: Stars,
        private val isFollowingMultiBoundStars: Boolean = true,
        private val multiBoundSkipped: Stars? = null,
    ) {
        // Results per type, reused on every route that agrees on the stars that search met.
        private val memo = mutableMapOf<KaType, MutableList<PathMemoEntry>>()
        private val cleanMultiBounds = mutableMapOf<Pair<KaClassType, Int>, Boolean>()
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
                found.isCut ||
                found.paths.size > MAX_COVERAGE_PATHS ||
                found.cutoffs.size > MAX_COVERAGE_PATHS
            return PathSearch(
                paths = found.paths.take(MAX_COVERAGE_PATHS),
                cutoffs = found.cutoffs.take(MAX_COVERAGE_PATHS),
                isOverflow = isOverflow,
                hasBlockedMultiBound = found.hasBlockedMultiBound,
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

        // A type with too many paths keeps the first ones and is marked as cut, so the types around it still see them.
        // Its remaining arguments are searched anyway, because the memo needs every star they meet; an aborted search
        // never memoizes and stops immediately.
        private fun collectPaths(type: KaType, expandedStars: Stars): FoundPaths {
            val paths = linkedSetOf<List<Int>>()
            val cutoffs = linkedSetOf<List<Int>>()
            val met = mutableSetOf<KaTypeParameterSymbol>()
            var isCut = false
            var hasBlockedMultiBound = false
            for (classifier in containerTypesOf(type)) {
                if (isAborted) break
                val args = classifier.allTypeArguments
                for (index in args.indices) {
                    if (isAborted) break
                    val nested = argumentPaths(
                        classifier = classifier,
                        index = index,
                        argument = args[index],
                        expandedStars = expandedStars,
                    )
                    nested.forEach { found ->
                        met.addAll(found.met)
                        hasBlockedMultiBound = hasBlockedMultiBound || found.hasBlockedMultiBound
                        val hasAllPaths = appendPrefixed(index = index, source = found.paths, target = paths)
                        val hasAllCutoffs = appendPrefixed(index = index, source = found.cutoffs, target = cutoffs)
                        isCut = isCut || found.isCut || !hasAllPaths || !hasAllCutoffs
                    }
                }
            }
            return FoundPaths(
                paths = paths.toList(),
                cutoffs = cutoffs.toList(),
                met = met,
                isCut = isCut,
                hasBlockedMultiBound = hasBlockedMultiBound,
            )
        }

        // False when the target filled up or the work budget ran out before every suffix was added.
        private fun appendPrefixed(index: Int, source: List<List<Int>>, target: MutableSet<List<Int>>): Boolean {
            var added = 0
            while (added < source.size && hasRoom(target)) {
                pathWorkBudget--
                target.add(listOf(index) + source[added])
                added++
            }
            return added == source.size
        }

        private fun hasRoom(target: Set<List<Int>>): Boolean {
            if (pathWorkBudget <= 0) isAborted = true
            return !isAborted && target.size <= MAX_COVERAGE_PATHS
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
        ): List<FoundPaths> {
            val isShadowed = !isExcludingCutoffs &&
                !isFollowingMultiBoundStars &&
                parameter in unsubstitutedParams(classifier, starParams)
            return when {
                star in expandedStars -> {
                    val cutoffs = if (isExcludingCutoffs) listOf(emptyList<Int>()) else emptyList()
                    listOf(FoundPaths(paths = emptyList(), cutoffs = cutoffs, met = setOf(star)))
                }

                isShadowed -> {
                    listOf(FoundPaths(paths = emptyList(), cutoffs = emptyList(), met = setOf(star)))
                }

                else -> {
                    expandStarArgumentBounds(
                        classifier = classifier,
                        index = index,
                        star = star,
                        expandedStars = expandedStars,
                    )
                }
            }
        }

        private fun expandStarArgumentBounds(
            classifier: KaClassType,
            index: Int,
            star: KaTypeParameterSymbol,
            expandedStars: Stars,
        ): List<FoundPaths> {
            val bounds = starArgumentBounds(classifier, index, starParams = starParams)
            val nextStars = expandedStars + star
            val projectedCutoff = if (isExcludingCutoffs) {
                projectedStarCutoff(classifier = classifier, star = star, expandedStars = expandedStars)
            } else {
                null
            }
            val isBlocked = !isFollowingMultiBoundStars &&
                bounds.size > 1 &&
                !isCleanMultiBound(classifier = classifier, index = index, bounds = bounds, star = star)
            val marker = FoundPaths(
                paths = emptyList(),
                cutoffs = emptyList(),
                met = setOf(star),
                hasBlockedMultiBound = isBlocked,
            )
            return when {
                projectedCutoff != null -> {
                    listOf(projectedCutoff)
                }

                isBlocked -> {
                    listOf(marker)
                }

                else -> {
                    buildList {
                        add(marker)
                        for (bound in bounds) {
                            if (isAborted) break
                            add(find(bound, nextStars))
                        }
                    }
                }
            }
        }

        // A projected sibling (`Inner<out A, *>`) stays unsubstituted in `star`'s bounds, so when that argument reaches
        // `parameter`, `star` itself hides `parameter` behind a cutoff.
        private fun projectedStarCutoff(
            classifier: KaClassType,
            star: KaTypeParameterSymbol,
            expandedStars: Stars,
        ): FoundPaths? {
            val unsubstituted = unsubstitutedParams(classifier, starParams)
            val met = mutableSetOf(star)
            var isHit = false
            classifier.allTypeArguments.forEachIndexed { argIndex, argument ->
                val argType = if (!isAborted && argument.isProjected) argument.type else null
                val argParam = argType?.let { templateParameter(classifier, argIndex) }
                val isReachingStar = argParam != null && star in exposingStars(unsubstituted, setOf(argParam))
                if (argType != null && isReachingStar) {
                    val found = find(argType, expandedStars)
                    met.addAll(found.met)
                    if (isFoundCutoff(found)) isHit = true
                }
            }
            return if (isHit) FoundPaths(paths = emptyList(), cutoffs = listOf(emptyList()), met = met) else null
        }

        private fun isFoundCutoff(found: FoundPaths): Boolean {
            val isIncomplete = found.isCut || isAborted
            return found.paths.isNotEmpty() || found.cutoffs.isNotEmpty() || isIncomplete
        }

        private fun isCleanMultiBound(
            classifier: KaClassType,
            index: Int,
            bounds: List<KaType>,
            star: KaTypeParameterSymbol,
        ): Boolean {
            val skipped = multiBoundSkipped ?: return false
            val activeSkipped = skipped - unsubstitutedParams(classifier, starParams)
            return cleanMultiBounds.getOrPut(classifier to index) {
                bounds.all { bound ->
                    val uncovered = uncoveredPositions(
                        type = bound,
                        skippedParams = activeSkipped,
                        expandedStars = setOf(star),
                    )
                    uncovered.isEmpty && !uncovered.hasFreeTypeParams
                }
            }
        }
    }

    // The paths and star-cutoff paths found below a type, and the stars that search met (expanded or not).
    // `isCut` marks lists that are missing some paths.
    private data class FoundPaths(
        val paths: List<List<Int>>,
        val cutoffs: List<List<Int>>,
        val met: Stars,
        val isCut: Boolean = false,
        val hasBlockedMultiBound: Boolean = false,
    ) {
        companion object {
            val NONE = FoundPaths(paths = emptyList(), cutoffs = emptyList(), met = emptySet())
            val HERE = FoundPaths(paths = listOf(emptyList()), cutoffs = emptyList(), met = emptySet())
        }
    }

    private data class PathMemoEntry(val met: Stars, val blocked: Stars, val result: FoundPaths)

    private data class CleanKey(
        val isTrackingCutoffs: Boolean,
        val skippedParams: Stars = emptySet(),
        val starParams: Stars = emptySet(),
        val projectedParams: Stars = emptySet(),
    )

    private data class StarBoundsKey(
        val exposed: KaClassType,
        val index: Int,
        val unsubstituted: Stars,
        val starParams: Stars,
        val projectedParams: Stars = emptySet(),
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
    // A covered position is left out of the result and does not count toward the limit.
    fun mutableArguments(
        root: KaType,
        limit: Int = MAX_MUTABLE_POSITIONS,
        skipped: Skipped = Skipped(),
        covered: CoveredPositions = CoveredPositions.EMPTY,
    ): List<TypePosition> = mutableArgumentsChecked(
        root = root,
        limit = limit,
        skipped = skipped,
        covered = covered,
        isStoppingOnExhaustion = false,
    ).positions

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
        return CollectedPositions(positions = collector.collect(root), isBudgetExhausted = collector.isBudgetExhausted)
    }

    // Positions to leave out: everything below `prefixes`, and every occurrence of `params`. Star bounds of the root
    // keep `rootParams` as parameters. A nested occurrence of the same class has arguments of its own.
    @Suppress("LongParameterList")
    data class Skipped(
        val prefixes: List<List<Int>> = emptyList(),
        val params: Stars = emptySet(),
        val rootParams: Stars = emptySet(),
        val starParams: Stars = emptySet(),
        val projectedParams: Stars = emptySet(),
        val expandedStars: Stars = emptySet(),
        val expandedCaptured: Set<KaCapturedType> = emptySet(),
    )

    private data class LocalClean(val cutoffs: Set<Any>, val hasSkips: Boolean, val hasStarCutoff: Boolean)

    internal data class FBoundClean(val symbol: KaTypeParameterSymbol, val bounds: List<KaType>)

    // Where a star was expanded, and the bounds it has there.
    internal data class StarOrigin(val indices: List<Int>, val bounds: List<KaType>)

    internal data class WalkState(
        val expandedStars: Stars,
        val skippedParams: Stars = emptySet(),
        val starOrigins: Map<KaTypeParameterSymbol, StarOrigin> = emptyMap(),
        val rootStar: KaTypeParameterSymbol? = null,
    )

    @Suppress("AvoidVarsExceptWithDelegate")
    private class VisitBudget {
        private var remaining = MAX_PATH_VISITS

        val isExhausted: Boolean get() = remaining <= 0

        fun spend(): Boolean {
            val hasBudget = remaining > 0
            if (hasBudget) remaining--
            return hasBudget
        }
    }

    private data object BudgetCutoff

    // With `isTrackingCutoffs`, `cutoffPaths` holds each subtree where a cutoff or a projected sibling of a star hides
    // a mutable position, which the collected list then leaves out.
    @Suppress("AvoidMutableCollections", "AvoidVarsExceptWithDelegate", "LongParameterList")
    private inner class PositionCollector(
        private val limit: Int,
        private val skipped: Skipped,
        private val covered: CoveredPositions,
        private val isTrackingCutoffs: Boolean = false,
        private val budget: VisitBudget? = null,
        private val isStoppingOnExhaustion: Boolean = false,
    ) {
        private val output = mutableListOf<TypePosition>()
        private val alwaysClean = cleanTypes.getOrPut(CleanKey(isTrackingCutoffs)) { mutableSetOf() }
        private val cleanWithSkips = cleanTypes.getOrPut(
            CleanKey(
                isTrackingCutoffs = isTrackingCutoffs,
                skippedParams = skipped.params,
                starParams = skipped.starParams,
                projectedParams = skipped.projectedParams,
            ),
        ) { mutableSetOf() }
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
        private val hiddenPaths = linkedSetOf<List<Int>>()
        private val siblingChecker = SiblingProjectionChecker()
        private var excluded = 0
        private var skips = 0
        private var starCutoffs = 0
        private var freeTypeParams = 0

        // Counts repeats, unlike the size of `hiddenPaths`, since two bounds of a star can be cut off at one path. The
        // walk stops on it too: the routes to one path can double with every class on the way.
        private var hiddenCutoffs = 0
        val cutoffPaths: Set<List<Int>> get() = hiddenPaths
        val isCutoffOverflow: Boolean get() = hiddenCutoffs > MAX_COVERAGE_PATHS
        val hasFreeTypeParams: Boolean get() = freeTypeParams > 0
        var isBudgetExhausted = false
            private set
        private val isEarlyExhausted: Boolean get() = isStoppingOnExhaustion && isBudgetExhausted
        private val isBudgetStopped: Boolean get() = budget?.isExhausted == true || isEarlyExhausted
        private val isDone: Boolean get() = output.size >= limit || isCutoffOverflow || isBudgetStopped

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

                else -> {
                    visitActive(position, state)
                }
            }
        }

        private fun handleCapturedCutoff(position: TypePosition, type: KaType): Set<Any> {
            if (isMutableCollection(type)) record(position)
            starCutoffs++
            if (isTrackingCutoffs) addCutoff(position.indices)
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
                        ?: expand(position = position, state = state)
                }
            }
        }

        private fun isStarExhausted(star: KaTypeParameterSymbol?, rootStar: KaTypeParameterSymbol?): Boolean = when {
            budget?.isExhausted == true -> {
                true
            }

            star == null -> {
                false
            }

            else -> {
                val starCap = MAX_STAR_EXPANSIONS +
                    minOf(a = output.size, b = MAX_MUTABLE_POSITIONS) * STAR_EXPANSIONS_PER_POSITION
                val starCount = starExpansions[star] ?: 0
                val rootCount = rootStarExpansions[rootStar ?: star] ?: 0
                starCount >= starCap || rootCount >= starCap
            }
        }

        // The parameter is a position of its own when its bound is mutable. Only what lies below it is cut off.
        private fun handleFBoundCutoff(
            position: TypePosition,
            symbol: KaTypeParameterSymbol,
            origin: StarOrigin?,
            state: WalkState,
        ): Set<Any> {
            if (isMutableCollection(position.type)) record(position.copy(starIndices = origin?.indices))
            starCutoffs++
            val isHiding = isTrackingCutoffs && (origin == null || isHidingOrigin(origin, state))
            if (isHiding) addCutoff(position.indices)
            return if (isTrackingCutoffs && !isHiding && origin != null) {
                buildSet {
                    add(FBoundClean(symbol = symbol, bounds = origin.bounds))
                    origin.bounds.forEach { bound ->
                        addAll(referencedOriginTokens(type = bound, state = state, excluding = symbol))
                    }
                }
            } else {
                setOf(symbol)
            }
        }

        private fun exhaustBudget(indices: List<Int>): Set<Any> {
            isBudgetExhausted = true
            starCutoffs++
            if (isTrackingCutoffs) addCutoff(indices)
            return setOf(BudgetCutoff)
        }

        private fun cutOff(position: TypePosition, state: WalkState): Set<Any> {
            if (!isTrackingCutoffs) return emptySet()
            return if (isHidingType(position.type, state)) {
                addCutoff(position.indices)
                emptySet()
            } else {
                referencedOriginTokens(type = position.type, state = state)
            }
        }

        private fun isHidingOrigin(origin: StarOrigin, state: WalkState): Boolean =
            origin.bounds.any { isHidingType(it, state) }

        // True when `type` hides a mutable position directly or via an expanded star whose origin bounds hide one.
        private fun isHidingType(type: KaType, state: WalkState): Boolean {
            if (hasMutableOrUninspected(type)) return true
            val hidingStars = hidingExpandedStars(state)
            return hidingStars.any { star -> mentionsStar(type, star) }
        }

        private fun hidingExpandedStars(state: WalkState): Stars {
            if (state.expandedStars.isEmpty()) return emptySet()
            val direct = state.expandedStars.filter { star ->
                val origin = state.starOrigins[star]
                origin == null || origin.bounds.any(::hasMutableOrUninspected)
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
                    if (origin != null) add(FBoundClean(symbol = star, bounds = origin.bounds))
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

        private fun addCutoff(indices: List<Int>) {
            hiddenCutoffs++
            hiddenPaths.add(indices)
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

        private fun hasMutableOrUninspected(type: KaType, activeSkipped: Stars = skipped.params): Boolean =
            if (activeSkipped == skipped.params) {
                cutTypes.getOrPut(type) { hasUncoveredMutable(type, CoveredPositions.EMPTY, activeSkipped) }
            } else {
                scopedCutTypes.getOrPut(type to activeSkipped) {
                    hasUncoveredMutable(type, CoveredPositions.EMPTY, activeSkipped)
                }
            }

        // Fresh search without active star/ancestor cutoffs, sharing the caller's budget and failing closed on
        // exhaustion so branching polymorphic star cycles stay bounded.
        private fun hasUncoveredMutable(
            type: KaType,
            below: CoveredPositions,
            activeSkipped: Stars = skipped.params,
        ): Boolean {
            val currentBudget = cutoffBudget
            return when {
                (type.unwrap() as? KaTypeParameterType)?.symbol in activeSkipped -> {
                    false
                }

                currentBudget != null && !currentBudget.spend() -> {
                    true
                }

                isMutableCollection(type) && !below.contains(emptyList()) -> {
                    true
                }

                hasUninspectedMutableBound(type, activeSkipped) -> {
                    true
                }

                else -> {
                    val nested = PositionCollector(
                        limit = 1,
                        skipped = Skipped(
                            params = activeSkipped,
                            starParams = skipped.starParams,
                            projectedParams = skipped.projectedParams,
                        ),
                        covered = below,
                        budget = currentBudget,
                        isStoppingOnExhaustion = true,
                    )
                    nested.collect(type).isNotEmpty() || nested.isBudgetExhausted
                }
            }
        }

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
            budget?.spend()
            val type = position.type
            val star = position.star
            if (star != null) recordStarExpansion(star = star, rootStar = state.rootStar)
            val before = output.size
            val excludedBefore = excluded
            val skipsBefore = skips
            val starCutoffsBefore = starCutoffs
            val hiddenBefore = hiddenCutoffs
            val freeBefore = freeTypeParams
            if (isTrackingCutoffs && type.isFreeBoundType()) freeTypeParams++
            if (isMutableCollection(type)) record(position)
            val nextState = star?.let {
                state.copy(expandedStars = state.expandedStars + it, rootStar = state.rootStar ?: it)
            } ?: state
            val isNewAncestor = ancestors.add(type)
            val cutoffs = expandNested(position = position, type = type, state = nextState)
            if (isNewAncestor) ancestors.remove(type)
            val isCleanOutputs = output.size == before &&
                hiddenCutoffs == hiddenBefore &&
                freeTypeParams == freeBefore
            if (isCleanOutputs && !isDone) {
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
        private inner class SiblingProjectionChecker {
            fun check(container: KaClassType, indices: List<Int>, activeSkipped: Stars) {
                val arguments = container.allTypeArguments
                val hasTarget = arguments.any { it.isStar(skipped.starParams) || it.isContravariant }
                if (!isTrackingCutoffs || !hasTarget) return
                val unsubstituted = unsubstitutedParams(container, skipped.starParams)
                val targets = targetSlots(container, arguments, skipped.starParams)
                val targetParams = targets.map { it.first }.toSet()
                val candidates = projectionCandidates(container, arguments, skipped.starParams)
                    .filter { (index, param) ->
                        arguments[index].isContravariant ||
                            exposingStars(unsubstituted = unsubstituted, hidden = setOf(param))
                                .any { it in targetParams }
                    }
                if (candidates.isEmpty()) return
                val effectiveSkipped = activeSkipped - unsubstituted
                val hidingBounds = hidingBoundParams(container, candidates, effectiveSkipped)
                val cutoffTargets = exposingStars(unsubstituted = unsubstituted, hidden = hidingBounds).toMutableSet()
                collectProjectedArgCutoffs(
                    container = container,
                    candidates = candidates,
                    hidingBounds = hidingBounds,
                    unsubstituted = unsubstituted,
                    targets = targets,
                    indices = indices,
                    activeSkipped = activeSkipped,
                    cutoffTargets = cutoffTargets,
                )
                targets.forEach { (param, slotIndex) ->
                    val isHiddenIn = arguments[slotIndex].isContravariant &&
                        param in hidingBounds &&
                        isUncoveredContravariant(
                            container = container,
                            slotIndex = slotIndex,
                            slotPath = indices + slotIndex,
                            effectiveSkipped = effectiveSkipped,
                        )
                    if (param in cutoffTargets || isHiddenIn) addCutoff(indices + slotIndex)
                }
            }

            private fun isUncoveredContravariant(
                container: KaClassType,
                slotIndex: Int,
                slotPath: List<Int>,
                effectiveSkipped: Stars,
            ): Boolean {
                val below = slotPath.fold(covered) { coverage, step -> coverage.forChild(step) }
                if (below.isEmpty) return true
                return starArgumentBounds(
                    exposed = container,
                    index = slotIndex,
                    unsubstituted = emptySet(),
                    starParams = skipped.starParams,
                    projectedParams = skipped.projectedParams,
                ).any { hasUncoveredMutable(it, below, effectiveSkipped) }
            }

            private fun hidingBoundParams(
                container: KaClassType,
                candidates: List<Pair<Int, KaTypeParameterSymbol>>,
                activeSkipped: Stars,
            ): Stars = candidates.filter { (index, _) ->
                val bounds = starArgumentBounds(
                    exposed = container,
                    index = index,
                    unsubstituted = emptySet(),
                    starParams = skipped.starParams,
                    projectedParams = skipped.projectedParams,
                )
                bounds.any { hasMutableOrUninspected(it, activeSkipped) }
            }.map { it.second }.toSet()

            @Suppress("LongParameterList")
            private fun collectProjectedArgCutoffs(
                container: KaClassType,
                candidates: List<Pair<Int, KaTypeParameterSymbol>>,
                hidingBounds: Stars,
                unsubstituted: Stars,
                targets: List<Pair<KaTypeParameterSymbol, Int>>,
                indices: List<Int>,
                activeSkipped: Stars,
                cutoffTargets: MutableSet<KaTypeParameterSymbol>,
            ) {
                val arguments = container.allTypeArguments
                candidates.forEach { (index, param) ->
                    val argType = if (param !in hidingBounds && arguments[index].isProjected) {
                        container.argumentType(index)
                    } else {
                        null
                    }
                    if (argType != null) {
                        val reaching = exposingStars(unsubstituted = unsubstituted, hidden = setOf(param))
                        targets.forEach { (targetParam, targetIndex) ->
                            val isCandidate = targetParam in reaching && targetParam !in cutoffTargets
                            val isHiding = isCandidate && isArgHidingInStar(
                                argType = argType,
                                param = param,
                                star = targetParam,
                                starPath = indices + targetIndex,
                                reaching = reaching,
                                activeSkipped = activeSkipped,
                            )
                            if (isHiding) cutoffTargets.add(targetParam)
                        }
                    }
                }
            }

            @Suppress("LongParameterList")
            private fun isArgHidingInStar(
                argType: KaType,
                param: KaTypeParameterSymbol,
                star: KaTypeParameterSymbol,
                starPath: List<Int>,
                reaching: Stars,
                activeSkipped: Stars,
            ): Boolean {
                if (covered.isEmpty) return hasMutableOrUninspected(argType, activeSkipped)
                val searches = star.upperBounds.map { bound ->
                    pathsBelowStar(
                        bound = bound,
                        param = param,
                        star = star,
                        followMultiBoundStars = true,
                        isExcludingCutoffs = true,
                    )
                }
                val hasIndirect = (reaching - star).any { mid -> star.upperBounds.any { mentions(it, mid) } }
                val hasCut = searches.any { it.isOverflow || it.cutoffs.isNotEmpty() }
                val hasMissingPath = hasIndirect || hasCut || searches.all { it.paths.isEmpty() }
                return if (hasMissingPath) {
                    hasMutableOrUninspected(argType, activeSkipped)
                } else {
                    searches.flatMap { it.paths }.any { offset ->
                        val below = (starPath + offset).fold(covered) { coverage, step -> coverage.forChild(step) }
                        if (below.isEmpty) {
                            hasMutableOrUninspected(argType, activeSkipped)
                        } else {
                            hasUncoveredMutable(argType, below, activeSkipped)
                        }
                    }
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
            val containerStarBounds = children.filter { it.star != null }.groupBy({ it.star }, { it.type })
            val containerUnsubstituted = if (containerStarBounds.isNotEmpty()) {
                unsubstitutedParams(container, skipped.starParams) - unsubstituted
            } else {
                emptySet()
            }
            val isNewContainer = ancestors.add(container)
            children.forEach { child ->
                if (!isDone) {
                    val nested = childPosition(parent = parent, child = child)
                    val nextState = childWalkState(
                        state = state,
                        child = nested,
                        containerStarBounds = containerStarBounds,
                        shadowed = if (child.star != null) containerUnsubstituted else emptySet(),
                    )
                    addAll(visit(position = nested, state = nextState))
                }
            }
            if (isNewContainer) ancestors.remove(container)
        }
    }

    private fun KaClassType.usesStarParam(starParams: Stars): Boolean = allTypeArguments.any { projection ->
        projection !is KaStarTypeProjection && projection.isStar(starParams)
    }

    private fun KaClassType.usesProjectedParam(projectedParams: Stars): Boolean = allTypeArguments.any { projection ->
        projection.isProjectedParam(projectedParams)
    }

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

    internal fun starArgumentBounds(
        exposed: KaClassType,
        index: Int,
        unsubstituted: Stars = emptySet(),
        starParams: Stars = emptySet(),
        projectedParams: Stars = emptySet(),
    ): List<KaType> = starBoundsCache.getOrPut(
        StarBoundsKey(
            exposed = exposed,
            index = index,
            unsubstituted = unsubstituted,
            starParams = starParams,
            projectedParams = projectedParams,
        ),
    ) {
        computeStarArgumentBounds(
            exposed = exposed,
            index = index,
            unsubstituted = unsubstituted,
            starParams = starParams,
            projectedParams = projectedParams,
        )
    }

    private fun computeStarArgumentBounds(
        exposed: KaClassType,
        index: Int,
        unsubstituted: Stars,
        starParams: Stars,
        projectedParams: Stars,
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
                        !actualProjection.isStar(starParams) &&
                        !actualProjection.isProjectedParam(projectedParams)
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
    cutoff.symbol in stars && state.starOrigins[cutoff.symbol]?.bounds == cutoff.bounds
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
    starParams: Stars,
): List<Pair<Int, KaTypeParameterSymbol>> = arguments.indices.mapNotNull { index ->
    val arg = arguments[index]
    val param = if (arg.isProjected || arg.isStar(starParams)) templateParameter(container, index) else null
    param?.let { index to it }
}

private fun childPosition(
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

private fun childWalkState(
    state: CollectionTypes.WalkState,
    child: CollectionTypes.TypePosition,
    containerStarBounds: Map<KaTypeParameterSymbol?, List<KaType>>,
    shadowed: Stars,
): CollectionTypes.WalkState {
    val star = child.star
    val bounds = star?.takeIf { it !in state.expandedStars }?.let(containerStarBounds::get)
    val cleared = if (star == null) shadowed else shadowed - star
    val remainingOrigins = if (cleared.isEmpty()) state.starOrigins else state.starOrigins - cleared
    val nextOrigins = if (star != null && bounds != null) {
        remainingOrigins + (star to CollectionTypes.StarOrigin(indices = child.indices, bounds = bounds))
    } else {
        remainingOrigins
    }
    val nextSkipped = if (shadowed.isEmpty()) state.skippedParams else state.skippedParams - shadowed
    return state.copy(skippedParams = nextSkipped, starOrigins = nextOrigins)
}

private fun CollectionTypes.writtenSiblings(
    type: KaClassType,
    written: CoveredPositions,
): List<CollectionTypes.WrittenSibling> = type.allTypeArguments.mapIndexedNotNull { index, projection ->
    val param = templateParameter(type, index)
    val argument = projection.type
    if (param == null || argument == null) {
        null
    } else {
        val covered = written.forChild(index)
        // A projected argument keeps its parameter in the star's bounds, where substituted bounds count too.
        val exposed = if (projection.isProjected) {
            listOf(argument) + starArgumentBounds(exposed = type, index = index)
        } else {
            listOf(argument)
        }
        CollectionTypes.WrittenSibling(param = param, covered = covered, isProjected = projection.isProjected) {
            exposed.all { uncoveredPositions(it, covered).isEmpty }
        }
    }
}

// The bounds of a star share coordinates, so one bound must not cover what another has left. A fully covered
// argument leaves nothing at any of its occurrences, while the others count with whatever they have uncovered.
private fun CollectionTypes.starCovered(
    type: KaClassType,
    starIndex: Int,
    star: KaTypeParameterSymbol,
    siblings: List<CollectionTypes.WrittenSibling>,
): CoveredPositions {
    val coveredSiblings = siblings.filterNot { it.covered.isEmpty }
    val initial = star.upperBounds.map { bound ->
        coveredSiblings.map { sibling ->
            sibling to pathsBelowStar(bound = bound, param = sibling.param, star = star)
        }
    }
    val hasBlockedMultiBound = initial.any { results -> results.any { it.second.hasBlockedMultiBound } }
    val initialAligned = initial.map { results ->
        CoveredPositions.merge(
            results.flatMap { (sibling, search) -> search.paths.map(sibling.covered::prepend) },
        )
    }
    val isSingleOrEmpty = initialAligned.size <= 1 || initialAligned.all { it.isEmpty }
    if (!hasBlockedMultiBound && isSingleOrEmpty) return CoveredPositions.merge(initialAligned)
    val (full, partial) = siblings.partition { it.isFullyCovered }
    val skippedParams = full.map { it.param }.toSet()
    val aligned = if (hasBlockedMultiBound && skippedParams.isNotEmpty()) {
        starCoveredBounds(
            type = type,
            starIndex = starIndex,
            star = star,
            coveredSiblings = coveredSiblings,
            skippedParams = skippedParams,
        )
    } else {
        initialAligned
    }
    return if (aligned.size <= 1 || aligned.all { it.isEmpty }) {
        CoveredPositions.merge(aligned)
    } else {
        mergeStarUncovered(
            type = type,
            starIndex = starIndex,
            star = star,
            aligned = aligned,
            skippedParams = skippedParams,
            partial = partial,
        )
    }
}

@Suppress("LongParameterList")
private fun CollectionTypes.mergeStarUncovered(
    type: KaClassType,
    starIndex: Int,
    star: KaTypeParameterSymbol,
    aligned: List<CoveredPositions>,
    skippedParams: Stars,
    partial: List<CollectionTypes.WrittenSibling>,
): CoveredPositions {
    val hiddenProjected = partial.filter { it.isProjected }.map { it.param }.toSet()
    val hidden = exposingParams(
        unsubstituted = unsubstitutedParams(type),
        hidden = hiddenProjected + hidingSiblingStars(type, starIndex),
    ) - star
    val bounds = starArgumentBounds(exposed = type, index = starIndex, unsubstituted = skippedParams)
    val uncovered = bounds.zip(aligned) { bound, covered ->
        uncoveredPositions(
            type = bound,
            covered = covered,
            skippedParams = skippedParams,
            expandedStars = setOf(star),
        )
    }
    return alignment.mergeUncovered(
        aligned = aligned,
        uncovered = uncovered.zip(star.upperBounds) { own, bound ->
            val searches = hidden.map { param ->
                pathsBelowStar(
                    bound = bound,
                    param = param,
                    star = star,
                    followMultiBoundStars = true,
                    isExcludingCutoffs = true,
                )
            }
            own.copy(
                cutoffs = own.cutoffs + searches.flatMap { it.paths + it.cutoffs },
                isOverflow = own.isOverflow || searches.any { it.isOverflow },
            )
        },
    )
}

private fun CollectionTypes.starCoveredBounds(
    type: KaClassType,
    starIndex: Int,
    star: KaTypeParameterSymbol,
    coveredSiblings: List<CollectionTypes.WrittenSibling>,
    skippedParams: Stars,
): List<CoveredPositions> {
    val fullBounds = starArgumentBounds(exposed = type, index = starIndex, unsubstituted = skippedParams)
    return star.upperBounds.zip(fullBounds) { declaredBound, substitutedBound ->
        CoveredPositions.merge(
            coveredSiblings.flatMap { sibling ->
                val isFull = sibling.param in skippedParams
                val searchBound = if (isFull) substitutedBound else declaredBound
                val safeSkipped = if (isFull) skippedParams else null
                pathsBelowStar(
                    bound = searchBound,
                    param = sibling.param,
                    star = star,
                    multiBoundSkipped = safeSkipped,
                ).paths.map(sibling.covered::prepend)
            },
        )
    }
}

private fun CollectionTypes.hidingSiblingStars(type: KaClassType, starIndex: Int): Stars =
    type.allTypeArguments.mapIndexedNotNull { index, projection ->
        val param = if (index != starIndex && projection is KaStarTypeProjection) {
            templateParameter(type, index)
        } else {
            null
        }
        val isHiding = param != null && starArgumentBounds(exposed = type, index = index).any { bound ->
            !uncoveredPositions(bound).isEmpty
        }
        param?.takeIf { isHiding }
    }.toSet()

private fun CollectionTypes.unsubstitutedParams(type: KaClassType, starParams: Stars = emptySet()): Stars = buildSet {
    type.allTypeArguments.forEachIndexed { index, projection ->
        if (projection.isProjected || projection.isStar(starParams)) templateParameter(type, index)?.let(::add)
    }
}

private fun CollectionTypes.exposingStars(unsubstituted: Stars, hidden: Stars): Stars {
    val direct = unsubstituted.filter { param ->
        param.upperBounds.any { bound -> hidden.any { it != param && mentions(bound, it) } }
    }.toSet()
    return if (direct.isEmpty()) emptySet() else exposingParams(unsubstituted = unsubstituted, hidden = direct)
}

private tailrec fun CollectionTypes.exposingParams(unsubstituted: Stars, hidden: Stars): Stars {
    val added = unsubstituted.filter { param ->
        param !in hidden && param.upperBounds.any { bound -> hidden.any { mentions(bound, it) } }
    }
    return if (added.isEmpty()) hidden else exposingParams(unsubstituted = unsubstituted, hidden = hidden + added)
}

private fun CollectionTypes.mentions(type: KaType, param: KaTypeParameterSymbol): Boolean {
    val search = pathsToBounded(type, param)
    return search.paths.isNotEmpty() || search.isOverflow
}

private fun aliasStarParams(written: KaClassType, alias: KaTypeAliasSymbol): Stars = buildSet {
    written.allTypeArguments.forEachIndexed { index, argument ->
        val param = alias.typeParameters.getOrNull(index)
        if (argument is KaStarTypeProjection && param != null) add(param)
    }
}

private fun CollectionTypes.aliasProjectedParams(written: KaClassType, alias: KaTypeAliasSymbol): Stars = buildSet {
    written.allTypeArguments.forEachIndexed { index, argument ->
        val param = alias.typeParameters.getOrNull(index)
        val isHidden = argument.isProjected && argument.type?.let(::isMutableCollection) != true
        if (isHidden && param != null) add(param)
    }
}

private fun KaType.isFreeBoundType(): Boolean = when (val base = unwrap()) {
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

// The most memo entries checked across one path search, preventing quadratic scans on large star sets.
private const val MAX_PATH_LOOKUPS = MAX_PATH_VISITS * 16

// The most prefixed path entries materialized in one path search, bounding memory on deep chains.
private const val MAX_PATH_WORK = MAX_COVERAGE_PATHS * 64

// The most active-cutoff clean entries stored per type inside a single PositionCollector run.
private const val MAX_LOCAL_CLEAN_ENTRIES = 16

// The most path-specific clean entries cached inside a single PositionCollector run.
private const val MAX_PATH_CLEAN_ENTRIES = MAX_PATH_VISITS * 4

// The most distinct expansions of one star parameter (or one root star) inside a single bounded search,
// plus additional room for each mutable position discovered (up to MAX_MUTABLE_POSITIONS) so deep mutable
// star DAGs reach the prefix-coverage cap cleanly.
internal const val MAX_STAR_EXPANSIONS = 64

private const val STAR_EXPANSIONS_PER_POSITION = 4

private typealias Stars = Set<KaTypeParameterSymbol>

internal fun KaTypeProjection.isStar(starParams: Set<KaTypeParameterSymbol>): Boolean =
    if (this is KaStarTypeProjection) {
        true
    } else {
        starParams.isNotEmpty() && (type?.unwrap() as? KaTypeParameterType)?.symbol in starParams
    }

private fun KaTypeProjection.isProjectedParam(projectedParams: Stars): Boolean =
    projectedParams.isNotEmpty() && (type?.unwrap() as? KaTypeParameterType)?.symbol in projectedParams

// An `out` or `in` argument.
private val KaTypeProjection.isProjected: Boolean
    get() = this is KaTypeArgumentWithVariance && variance != Variance.INVARIANT

private val KaTypeProjection.isContravariant: Boolean
    get() = this is KaTypeArgumentWithVariance && variance == Variance.IN_VARIANCE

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
