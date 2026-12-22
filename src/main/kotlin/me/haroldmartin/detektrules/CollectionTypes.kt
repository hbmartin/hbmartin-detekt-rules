@file:OptIn(KaExperimentalApi::class)
@file:Suppress("TooManyFunctions")

package me.haroldmartin.detektrules

import org.jetbrains.kotlin.analysis.api.KaExperimentalApi
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.symbols.KaClassLikeSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaTypeAliasSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaTypeParameterSymbol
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

    fun exposesMutableAt(written: KaType, exposed: KaType, path: List<Int>, implicit: List<List<Int>>): Boolean =
        exposure.exposesMutableAt(written = written, exposed = exposed, path = path, implicit = implicit)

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

    private fun writtenSiblings(type: KaClassType, written: CoveredPositions): List<WrittenSibling> =
        type.allTypeArguments.mapIndexedNotNull { index, projection ->
            val param = templateParameter(type, index)
            val argument = projection.type
            if (param == null || argument == null) {
                null
            } else {
                val covered = written.forChild(index)
                // A projected argument keeps its parameter in the star's bounds, where the declared bounds count too.
                val exposed = if (projection.isProjected) listOf(argument) + param.upperBounds else listOf(argument)
                WrittenSibling(param = param, covered = covered, isProjected = projection.isProjected) {
                    exposed.all { uncoveredPositions(it, covered).isEmpty }
                }
            }
        }

    // The bounds of a star share coordinates, so one bound must not cover what another has left. A fully covered
    // argument leaves nothing at any of its occurrences, while the others count with whatever they have uncovered.
    private fun starCovered(
        type: KaClassType,
        starIndex: Int,
        star: KaTypeParameterSymbol,
        siblings: List<WrittenSibling>,
    ): CoveredPositions {
        val aligned = star.upperBounds.map { bound ->
            CoveredPositions.merge(
                siblings.filterNot { it.covered.isEmpty }.flatMap { sibling ->
                    pathsBelowStar(bound, sibling.param, star).paths.map(sibling.covered::prepend)
                },
            )
        }
        if (aligned.size <= 1 || aligned.all { it.isEmpty }) return CoveredPositions.merge(aligned)
        val (full, partial) = siblings.partition { it.isFullyCovered }
        val skippedParams = full.map { it.param }.toSet()
        val hidden = exposingParams(
            unsubstituted = unsubstitutedParams(type),
            hidden = partial.filter { it.isProjected }.map { it.param }.toSet(),
        ) - star
        val bounds = starArgumentBounds(exposed = type, index = starIndex, unsubstituted = skippedParams)
        val uncovered = bounds.zip(aligned) { bound, covered -> uncoveredPositions(bound, covered, skippedParams) }
        return alignment.mergeUncovered(
            aligned = aligned,
            uncovered = uncovered.zip(star.upperBounds) { own, bound ->
                val searches = hidden.map { param -> pathsBelowStar(bound, param, star) }
                own.copy(
                    cutoffs = own.cutoffs + searches.flatMap { it.paths },
                    isOverflow = own.isOverflow || searches.any { it.isOverflow },
                )
            },
        )
    }

    private fun pathsBelowStar(bound: KaType, param: KaTypeParameterSymbol, star: KaTypeParameterSymbol): PathSearch =
        pathsToBounded(type = bound, parameter = param, followStars = true, expandedStars = setOf(star))

    // Arguments that stay parameters in the bounds of the class's stars.
    private fun unsubstitutedParams(type: KaClassType, starParams: Stars = emptySet()): Stars = buildSet {
        type.allTypeArguments.forEachIndexed { index, projection ->
            if (projection.isProjected || projection.isStar(starParams)) templateParameter(type, index)?.let(::add)
        }
    }

    // `hidden` and every other unsubstituted parameter whose bounds lead to one of them.
    private tailrec fun exposingParams(unsubstituted: Stars, hidden: Stars): Stars {
        val added = unsubstituted.filter { param ->
            param !in hidden && param.upperBounds.any { bound -> hidden.any { mentions(bound, it) } }
        }
        return if (added.isEmpty()) hidden else exposingParams(unsubstituted = unsubstituted, hidden = hidden + added)
    }

    private fun mentions(type: KaType, param: KaTypeParameterSymbol): Boolean {
        val search = pathsToBounded(type, param)
        return search.paths.isNotEmpty() || search.isOverflow
    }

    // The mutable positions of `type` that `covered` does not reach. Coverage of another type in the same coordinates
    // must leave them out. Occurrences of `skippedParams` have none.
    internal fun uncoveredPositions(
        type: KaType,
        covered: CoveredPositions = CoveredPositions.EMPTY,
        skippedParams: Stars = emptySet(),
    ): Uncovered {
        val isUninspected = exposure.hasUninspectedMutableBound(
            root = type,
            skippedParams = skippedParams,
            isTrackingCutoffs = true,
        )
        if (isUninspected) return Uncovered(isOverflow = true)
        val collector = PositionCollector(
            limit = MAX_COVERAGE_PATHS,
            skipped = Skipped(params = skippedParams),
            covered = covered,
            isTrackingCutoffs = true,
            budget = if (covered.isEmpty) VisitBudget() else null,
        )
        val listed = collector.collect(type)
        val isRootSkipped = (type.unwrap() as? KaTypeParameterType)?.symbol in skippedParams
        val positions = buildSet {
            if (!isRootSkipped && isMutableCollection(type) && !covered.contains(emptyList())) add(emptyList())
            listed.mapTo(this) { it.indices }
        }
        return Uncovered(
            positions = positions,
            cutoffs = collector.cutoffPaths,
            isOverflow = listed.size >= MAX_COVERAGE_PATHS || collector.isCutoffOverflow,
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
            val nested = if (nestedLimit > 0) {
                mutableArguments(
                    root = type,
                    limit = nestedLimit,
                    skipped = Skipped(params = params, starParams = template.starParams, expandedStars = route),
                ).map { it.indices }
            } else {
                emptyList()
            }
            val result = own + nested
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

    // One written argument of a class with stars. `isFullyCovered` walks the whole argument, and only a star with
    // several bounds needs it.
    private class WrittenSibling(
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
        argumentSearch(written = written, index = index, followStars = followStars).paths

    // An alias's parameter can occur at several positions in its expansion or can disappear entirely.
    internal fun argumentSearch(written: KaClassType, index: Int, followStars: Boolean = false): PathSearch {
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
                found.isCut ||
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

        // A type with too many paths keeps the first ones and is marked as cut, so the types around it still see them.
        // Its remaining arguments are searched anyway, because the memo needs every star they meet; an aborted search
        // never memoizes and stops immediately.
        private fun collectPaths(type: KaType, expandedStars: Stars): FoundPaths {
            val paths = linkedSetOf<List<Int>>()
            val cutoffs = linkedSetOf<List<Int>>()
            val met = mutableSetOf<KaTypeParameterSymbol>()
            var isCut = false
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
                        val hasAllPaths = appendPrefixed(index = index, source = found.paths, target = paths)
                        val hasAllCutoffs = appendPrefixed(index = index, source = found.cutoffs, target = cutoffs)
                        isCut = isCut || found.isCut || !hasAllPaths || !hasAllCutoffs
                    }
                }
            }
            return FoundPaths(paths = paths.toList(), cutoffs = cutoffs.toList(), met = met, isCut = isCut)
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
    // `isCut` marks lists that are missing some paths.
    private data class FoundPaths(
        val paths: List<List<Int>>,
        val cutoffs: List<List<Int>>,
        val met: Stars,
        val isCut: Boolean = false,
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
    )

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

    private data class LocalClean(val cutoffs: Set<Any>, val hasSkips: Boolean, val hasStarCutoff: Boolean)

    private data class WalkState(
        val ancestors: Set<KaType>,
        val expandedStars: Stars,
        val starOrigins: Map<KaTypeParameterSymbol, StarOrigin> = emptyMap(),
    )

    // Where a star was expanded, and the bounds it has there.
    private data class StarOrigin(val indices: List<Int>, val bounds: List<KaType>)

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
    @Suppress("AvoidMutableCollections", "AvoidVarsExceptWithDelegate")
    private inner class PositionCollector(
        private val limit: Int,
        private val skipped: Skipped,
        private val covered: CoveredPositions,
        private val isTrackingCutoffs: Boolean = false,
        private val budget: VisitBudget? = null,
    ) {
        private val output = mutableListOf<TypePosition>()
        private val alwaysClean = cleanTypes.getOrPut(CleanKey(isTrackingCutoffs)) { mutableSetOf() }
        private val cleanWithSkips = cleanTypes.getOrPut(
            CleanKey(
                isTrackingCutoffs = isTrackingCutoffs,
                skippedParams = skipped.params,
                starParams = skipped.starParams,
            ),
        ) { mutableSetOf() }
        private val runClean = mutableSetOf<KaType>()
        private val runCleanWithSkips = mutableSetOf<KaType>()
        private val localClean = mutableMapOf<KaType, MutableList<LocalClean>>()
        private val cutoffBudget = budget ?: if (isTrackingCutoffs) VisitBudget() else null
        private val cutTypes = mutableMapOf<KaType, Boolean>()
        private val hiddenPaths = linkedSetOf<List<Int>>()
        private var excluded = 0
        private var skips = 0
        private var starCutoffs = 0

        // Counts repeats, unlike the size of `hiddenPaths`, since two bounds of a star can be cut off at one path. The
        // walk stops on it too: the routes to one path can double with every class on the way.
        private var hiddenCutoffs = 0
        val cutoffPaths: Set<List<Int>> get() = hiddenPaths
        val isCutoffOverflow: Boolean get() = hiddenCutoffs > MAX_COVERAGE_PATHS
        var isBudgetExhausted = false
            private set

        fun collect(root: KaType): List<TypePosition> {
            val state = WalkState(ancestors = setOf(root), expandedStars = skipped.expandedStars)
            containerTypesOf(root).forEach { container ->
                visitContainer(
                    container = container,
                    parent = null,
                    state = state,
                    unsubstituted = skipped.rootParams,
                )
            }
            return output
        }

        private fun visit(position: TypePosition, state: WalkState): Set<Any> {
            val type = position.type
            val star = position.star
            val unwrappedParam = (type.unwrap() as? KaTypeParameterType)?.symbol
            return when {
                isStopped(position) -> {
                    emptySet()
                }

                unwrappedParam in skipped.params -> {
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
                    )
                }

                isKnownClean(type) -> {
                    emptySet()
                }

                budget?.isExhausted == true -> {
                    exhaustBudget(position.indices)
                }

                type in state.ancestors -> {
                    cutOff(position)
                    setOf(type)
                }

                star != null && star in state.expandedStars -> {
                    starCutoffs++
                    cutOff(position)
                    setOf(star)
                }

                else -> {
                    localCleanCutoffs(type = type, star = star, state = state)
                        ?: expand(position = position, state = state)
                }
            }
        }

        // The parameter is a position of its own when its bound is mutable. Only what lies below it is cut off.
        private fun handleFBoundCutoff(
            position: TypePosition,
            symbol: KaTypeParameterSymbol,
            origin: StarOrigin?,
        ): Set<Any> {
            if (isMutableCollection(position.type)) record(position.copy(starIndices = origin?.indices))
            starCutoffs++
            val isHiding = isTrackingCutoffs && (origin == null || origin.bounds.any(::hasMutableOrUninspected))
            if (isHiding) addCutoff(position.indices)
            return setOf(symbol)
        }

        private fun exhaustBudget(indices: List<Int>): Set<Any> {
            isBudgetExhausted = true
            starCutoffs++
            if (isTrackingCutoffs) addCutoff(indices)
            return setOf(BudgetCutoff)
        }

        private fun cutOff(position: TypePosition) {
            if (isTrackingCutoffs && hasMutableOrUninspected(position.type)) addCutoff(position.indices)
        }

        private fun addCutoff(indices: List<Int>) {
            hiddenCutoffs++
            hiddenPaths.add(indices)
        }

        private fun localCleanCutoffs(type: KaType, star: KaTypeParameterSymbol?, state: WalkState): Set<Any>? {
            val entries = localClean[type] ?: return null
            val path = state.ancestors + type
            val stars = star?.let { state.expandedStars + it } ?: state.expandedStars
            val hit = entries.firstOrNull { entry -> entry.cutoffs.all { it in path || it in stars } }
            return hit?.let { entry ->
                if (entry.hasSkips) skips++
                if (entry.hasStarCutoff) starCutoffs++
                if (star != null) entry.cutoffs - star else entry.cutoffs
            }
        }

        private fun hasMutableOrUninspected(type: KaType): Boolean =
            cutTypes.getOrPut(type) { hasUncoveredMutable(type, CoveredPositions.EMPTY) }

        // Fresh search without active star/ancestor cutoffs, sharing the caller's budget and failing closed on
        // exhaustion so branching polymorphic star cycles stay bounded.
        private fun hasUncoveredMutable(type: KaType, below: CoveredPositions): Boolean {
            val currentBudget = cutoffBudget
            return when {
                (type.unwrap() as? KaTypeParameterType)?.symbol in skipped.params -> {
                    false
                }

                currentBudget != null && !currentBudget.spend() -> {
                    true
                }

                isMutableCollection(type) && !below.contains(emptyList()) -> {
                    true
                }

                hasUninspectedMutableBound(type, skipped.params) -> {
                    true
                }

                else -> {
                    val nested = PositionCollector(
                        limit = 1,
                        skipped = Skipped(params = skipped.params, starParams = skipped.starParams),
                        covered = below,
                        budget = currentBudget,
                    )
                    nested.collect(type).isNotEmpty() || nested.isBudgetExhausted
                }
            }
        }

        private fun isStopped(position: TypePosition): Boolean {
            val isSkipped = skipped.prefixes.any { prefix -> position.indices.startsWithPrefix(prefix) }
            val isFull = output.size >= limit || isCutoffOverflow
            return isFull || isSkipped || position.type is KaErrorType
        }

        // Finding a type clean only because of its skipped parameters counts as a skip for the types around it.
        // Types whose cleanliness depended on a star cutoff stay scoped to this run so they never poison `cleanTypes`.
        private fun isKnownClean(type: KaType): Boolean = when (type) {
            in alwaysClean -> {
                true
            }

            in cleanWithSkips -> {
                skips++
                true
            }

            in runClean -> {
                starCutoffs++
                true
            }

            in runCleanWithSkips -> {
                skips++
                starCutoffs++
                true
            }

            else -> {
                false
            }
        }

        private fun expand(position: TypePosition, state: WalkState): Set<Any> {
            budget?.spend()
            val type = position.type
            val star = position.star
            val before = output.size
            val excludedBefore = excluded
            val skipsBefore = skips
            val starCutoffsBefore = starCutoffs
            val hiddenBefore = hiddenCutoffs
            if (isMutableCollection(type)) record(position)
            val nextState = state.copy(
                ancestors = state.ancestors + type,
                expandedStars = star?.let { state.expandedStars + it } ?: state.expandedStars,
            )
            val cutoffs = expandNested(position = position, type = type, state = nextState)
            val external = if (star != null) cutoffs - type - star else cutoffs - type
            val remainingCutoffs = cutoffs - type
            // A covered position is still mutable, and a star cutoff may skip sibling upper bounds of that star. A type
            // that hides one is walked again wherever it occurs, so that every path to it is cut off.
            val isLocallyClean = output.size == before &&
                excluded == excludedBefore &&
                hiddenCutoffs == hiddenBefore &&
                output.size < limit
            val hasActiveSkip = skipped.prefixes.any { prefix -> prefix.startsWithPrefix(position.indices) }
            if (isLocallyClean && !hasActiveSkip) {
                recordClean(
                    type = type,
                    remainingCutoffs = remainingCutoffs,
                    hasSkips = skips != skipsBefore,
                    hasStarCutoff = starCutoffs != starCutoffsBefore,
                )
            }
            return external
        }

        private fun recordClean(type: KaType, remainingCutoffs: Set<Any>, hasSkips: Boolean, hasStarCutoff: Boolean) {
            when {
                remainingCutoffs.isNotEmpty() -> {
                    val entries = localClean.getOrPut(type) { mutableListOf() }
                    if (entries.size < MAX_LOCAL_CLEAN_ENTRIES) {
                        entries.add(
                            LocalClean(
                                cutoffs = remainingCutoffs,
                                hasSkips = hasSkips,
                                hasStarCutoff = hasStarCutoff,
                            ),
                        )
                    }
                }

                hasStarCutoff -> {
                    (if (hasSkips) runCleanWithSkips else runClean).add(type)
                }

                else -> {
                    (if (hasSkips) cleanWithSkips else alwaysClean).add(type)
                }
            }
        }

        private fun record(position: TypePosition) {
            if (position.isCoveredBy(covered)) excluded++ else output.add(position)
        }

        private fun expandNested(position: TypePosition, type: KaType, state: WalkState): Set<Any> = buildSet {
            containerTypesOf(type).forEach { container ->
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

        // `computeStarArgumentBounds` leaves a projected argument as its parameter, so a star whose bounds use that
        // parameter also has the argument's mutable positions, which the expanded bounds do not show.
        private fun checkProjectedSiblings(container: KaClassType, indices: List<Int>) {
            val arguments = container.allTypeArguments
            val hidden = if (isTrackingCutoffs && arguments.any { it.isStar(skipped.starParams) }) {
                hiddenProjections(container, indices)
            } else {
                emptySet()
            }
            if (hidden.isEmpty()) return
            val exposing = exposingParams(
                unsubstituted = unsubstitutedParams(container, skipped.starParams),
                hidden = hidden,
            )
            arguments.forEachIndexed { index, projection ->
                val star = if (projection.isStar(skipped.starParams)) templateParameter(container, index) else null
                if (star in exposing) addCutoff(indices + index)
            }
        }

        private fun hiddenProjections(container: KaClassType, indices: List<Int>): Stars {
            val arguments = container.allTypeArguments
            return arguments.indices
                .filter { index ->
                    val argument = arguments[index]
                    (argument.isProjected || argument is KaStarTypeProjection) &&
                        isHidingProjection(container, index, indices + index)
                }
                .mapNotNull { templateParameter(container, it) }
                .toSet()
        }

        // A skipped parameter stands for an argument of the root. On a nested occurrence of the same class it is that
        // occurrence's own argument instead, and nothing else accounts for its declared bounds.
        private fun isHidingProjection(container: KaClassType, index: Int, indices: List<Int>): Boolean {
            val param = templateParameter(container, index)
            val declared = if (param != null && param in skipped.params) param.upperBounds else emptyList()
            val below = indices.fold(covered) { coverage, step -> coverage.forChild(step) }
            return container.argumentType(index)?.let { hasUncoveredMutable(it, below) } == true ||
                declared.any(::hasMutableOrUninspected)
        }

        private fun visitContainer(
            container: KaClassType,
            parent: TypePosition?,
            state: WalkState,
            unsubstituted: Stars,
        ): Set<Any> = buildSet {
            checkProjectedSiblings(container = container, indices = parent?.indices.orEmpty())
            val nextAncestors = state.ancestors + container
            if (parent != null && skipped.starParams.isNotEmpty() && container.usesStarParam(skipped.starParams)) {
                skips++
            }
            val children = container.positions(unsubstituted = unsubstituted, starParams = skipped.starParams)
            val containerStarBounds = if (children.any { it.star != null }) {
                children.filter { it.star != null }.groupBy({ it.star }, { it.type })
            } else {
                emptyMap()
            }
            children.forEach { child ->
                if (output.size < limit) {
                    val nested = childPosition(parent = parent, child = child)
                    val nextState = childWalkState(
                        state = state,
                        nextAncestors = nextAncestors,
                        child = nested,
                        containerStarBounds = containerStarBounds,
                    )
                    addAll(visit(position = nested, state = nextState))
                }
            }
        }

        private fun childPosition(parent: TypePosition?, child: TypePosition): TypePosition = if (parent == null) {
            child
        } else {
            TypePosition(
                path = "${parent.path} → ${child.path}",
                type = child.type,
                indices = parent.indices + child.indices,
                star = child.star,
            )
        }

        private fun childWalkState(
            state: WalkState,
            nextAncestors: Set<KaType>,
            child: TypePosition,
            containerStarBounds: Map<KaTypeParameterSymbol?, List<KaType>>,
        ): WalkState {
            val star = child.star
            val bounds = star?.takeIf { it !in state.expandedStars }?.let(containerStarBounds::get)
            return if (star != null && bounds != null) {
                val origin = StarOrigin(indices = child.indices, bounds = bounds)
                state.copy(ancestors = nextAncestors, starOrigins = state.starOrigins + (star to origin))
            } else {
                state.copy(ancestors = nextAncestors)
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

private typealias Stars = Set<KaTypeParameterSymbol>

internal fun KaTypeProjection.isStar(starParams: Set<KaTypeParameterSymbol>): Boolean =
    if (this is KaStarTypeProjection) {
        true
    } else {
        starParams.isNotEmpty() && (type?.unwrap() as? KaTypeParameterType)?.symbol in starParams
    }

// An `out` or `in` argument.
private val KaTypeProjection.isProjected: Boolean
    get() = this is KaTypeArgumentWithVariance && variance != Variance.INVARIANT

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
