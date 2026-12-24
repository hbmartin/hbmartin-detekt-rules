@file:OptIn(KaExperimentalApi::class)

package me.haroldmartin.detektrules

import org.jetbrains.kotlin.analysis.api.KaExperimentalApi
import org.jetbrains.kotlin.analysis.api.symbols.KaTypeAliasSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaTypeParameterSymbol
import org.jetbrains.kotlin.analysis.api.types.KaClassType
import org.jetbrains.kotlin.analysis.api.types.KaStarTypeProjection
import org.jetbrains.kotlin.analysis.api.types.KaType

// Where a type's written arguments occur again, in the bounds of its stars or in the expansion of its alias, their
// coverage counts there too. Bounds of one star share coordinates, so a covered position of an argument can have the
// same path as an uncovered one that another bound leads to, also in a star nested further down. Both searches here
// therefore keep every argument as its parameter: what an argument has left is then known at each occurrence, and
// everything else that is mutable is not covered by an argument at all.
internal class CollectionArgumentCoverage(private val types: CollectionTypes) {
    // One written argument of a class or alias, as its parameter.
    private data class Argument(
        val param: KaTypeParameterSymbol,
        val type: KaType,
        val covered: CoveredPositions,
        val isProjected: Boolean,
    )

    // Coverage of the type's stars by its written arguments, which the bounds of those stars can mention. `written` is
    // the coverage of all of them, since several can reach one position of a star through different bounds.
    fun siblingStarCovered(type: KaClassType, written: CoveredPositions): CoveredPositions {
        val arguments = type.allTypeArguments.mapIndexedNotNull { index, projection ->
            val param = types.templateParameter(type, index)
            val argument = projection.type
            if (param == null || argument == null) {
                null
            } else {
                Argument(
                    param = param,
                    type = argument,
                    covered = written.forChild(index),
                    isProjected = projection.isProjected,
                )
            }
        }
        if (arguments.all { it.covered.isEmpty }) return CoveredPositions.EMPTY
        val stars = type.allTypeArguments.mapIndexedNotNull { index, projection ->
            val star = if (projection is KaStarTypeProjection) types.templateParameter(type, index) else null
            star?.let { index to it }
        }
        val open = lazy(LazyThreadSafetyMode.NONE) { openParams(arguments, stars.map { it.second }) }
        return CoveredPositions.merge(
            stars.map { (index, star) ->
                starCovered(star = star, arguments = arguments, open = open).prepend(listOf(index))
            },
        )
    }

    // The coverage of a type's written arguments, one per argument, in the coordinates of its expanded type.
    fun argumentsCovered(written: KaClassType, covered: List<CoveredPositions>): CoveredPositions {
        val alias = written.symbol as? KaTypeAliasSymbol
        return if (alias == null) {
            CoveredPositions.merge(covered.mapIndexed { index, nested -> nested.prepend(listOf(index)) })
        } else {
            aliasCovered(written = written, alias = alias, covered = covered)
        }
    }

    private fun aliasCovered(
        written: KaClassType,
        alias: KaTypeAliasSymbol,
        covered: List<CoveredPositions>,
    ): CoveredPositions {
        val arguments = written.allTypeArguments.mapIndexedNotNull { index, projection ->
            val param = alias.typeParameters.getOrNull(index)
            val argument = projection.type
            if (param == null || argument == null) {
                null
            } else {
                Argument(
                    param = param,
                    type = argument,
                    covered = covered.getOrNull(index) ?: CoveredPositions.EMPTY,
                    isProjected = projection.isProjected,
                )
            }
        }
        val starParams = aliasStarParams(written, alias)
        val root = alias.expandedType
        val searches = arguments.withCoverage().associate { argument ->
            argument.param to types.pathsToBounded(
                type = root,
                parameter = argument.param,
                followStars = true,
                starParams = starParams,
            )
        }
        val occurrences = arguments.coveredAt(searches)
        return if (occurrences.isEmpty || searches.values.none { it.hasConjuncts }) {
            occurrences
        } else {
            val skipped = CollectionTypes.Skipped(
                params = arguments.map { it.param }.toSet(),
                openParams = uncoveredArguments(arguments),
                starParams = starParams,
                projectedParams = types.aliasProjectedParams(written, alias),
            )
            occurrences.without(listOf(types.uncoveredPositions(type = root, skipped = skipped)))
        }
    }

    private fun starCovered(
        star: KaTypeParameterSymbol,
        arguments: List<Argument>,
        open: Lazy<Map<KaTypeParameterSymbol, CollectionTypes.Uncovered>>,
    ): CoveredPositions {
        val bounds = star.upperBounds
        val substituted = arguments.filterNot { it.isProjected }.map { it.param }.toSet()
        val searches = bounds.map { bound ->
            arguments.withCoverage().associate { argument ->
                argument.param to types.pathsBelowStar(
                    bound = bound,
                    param = argument.param,
                    star = star,
                    substituted = substituted,
                )
            }
        }
        val covered = CoveredPositions.merge(searches.map { arguments.coveredAt(it) })
        // With a single bound at every step, no other type can have the path of a covered position.
        val isShared = bounds.size > 1 || searches.any { found -> found.values.any { it.hasConjuncts } }
        return if (covered.isEmpty || !isShared) {
            covered
        } else {
            val params = open.value.keys + arguments.map { it.param }
            covered.without(uncoveredBounds(star = star, params = params, open = open.value).withRecurrences())
        }
    }

    private fun List<Argument>.withCoverage(): List<Argument> = filterNot { it.covered.isEmpty }

    // The coverage of every argument at each place where its parameter occurs.
    private fun List<Argument>.coveredAt(
        searches: Map<KaTypeParameterSymbol, CollectionTypes.PathSearch>,
    ): CoveredPositions = CoveredPositions.merge(
        flatMap { argument -> searches[argument.param]?.paths.orEmpty().map(argument.covered::prepend) },
    )

    private fun CoveredPositions.without(uncovered: List<CollectionTypes.Uncovered>): CoveredPositions =
        if (uncovered.any { it.isOverflow }) {
            CoveredPositions.EMPTY
        } else {
            without(
                positions = uncovered.flatMap { it.positions }.toSet(),
                subtrees = uncovered.flatMap { it.cutoffs }.toSet(),
            )
        }

    private fun uncoveredArguments(arguments: List<Argument>): Map<KaTypeParameterSymbol, CollectionTypes.Uncovered> =
        arguments
            .associate { it.param to types.uncoveredPositions(type = it.type, covered = it.covered) }
            .filterValues { !it.isEmpty }

    // The parameters that have something left wherever they occur in the bound of a star. A written argument has what
    // its own coverage does not reach. A star has the implicit positions of its bounds, and a projected argument, which
    // stays a parameter there as well, has both. Where one of those two leads to another that has something left, what
    // it hides is not listed.
    private fun openParams(
        arguments: List<Argument>,
        stars: List<KaTypeParameterSymbol>,
    ): Map<KaTypeParameterSymbol, CollectionTypes.Uncovered> {
        val left = uncoveredArguments(arguments)
        val byParam = arguments.associateBy { it.param }
        val projected = arguments.filter { it.isProjected }.map { it.param }
        val unsubstituted = (stars + projected).toSet()
        val params = unsubstituted + arguments.map { it.param }
        val concrete = left - unsubstituted
        val own = unsubstituted.associateWith { param ->
            val covered = if (byParam[param]?.run { covered.contains(emptyList()) } == true) {
                CoveredPositions.ROOT
            } else {
                CoveredPositions.EMPTY
            }
            val bounds = uncoveredBounds(
                star = param,
                params = params,
                open = concrete,
                covered = covered,
            ).withRecurrences()
            (bounds + listOfNotNull(left[param])).combined()
        }.filterValues { !it.isEmpty }
        val hiding = exposingParams(unsubstituted = unsubstituted, hidden = own.keys)
        return concrete + hiding.associateWith { param ->
            val isLeading = param.upperBounds.any { bound -> hiding.any { it != param && types.mentions(bound, it) } }
            own[param]?.takeUnless { isLeading } ?: CollectionTypes.Uncovered.ALL
        }
    }

    private fun exposingParams(
        unsubstituted: Set<KaTypeParameterSymbol>,
        hidden: Set<KaTypeParameterSymbol>,
    ): Set<KaTypeParameterSymbol> =
        if (hidden.isEmpty()) hidden else types.exposingParams(unsubstituted = unsubstituted, hidden = hidden)

    // What each declared bound of `star` has left with every other parameter in place.
    private fun uncoveredBounds(
        star: KaTypeParameterSymbol,
        params: Set<KaTypeParameterSymbol>,
        open: Map<KaTypeParameterSymbol, CollectionTypes.Uncovered>,
        covered: CoveredPositions = CoveredPositions.EMPTY,
    ): List<CollectionTypes.Uncovered> {
        val skipped = CollectionTypes.Skipped(
            params = params - star,
            openParams = open - star,
            expandedStars = setOf(star),
            ownStars = setOf(star),
        )
        return star.upperBounds.map { bound ->
            types.uncoveredPositions(type = bound, covered = covered, skipped = skipped)
        }
    }
}

// Where the type that all these bounds belong to occurs again, it has everything that they have left together. It is
// repeated once, and cut off where it occurs again inside of that.
internal fun List<CollectionTypes.Uncovered>.withRecurrences(): List<CollectionTypes.Uncovered> {
    if (all { it.isEmpty }) return this
    val left = combined()
    val nested = left.cutoffs + left.recurrences + left.dependents
    return map { own ->
        val cutoffs = own.cutoffs + own.dependents
        val repeated = own.recurrences.size * (left.positions.size + nested.size)
        if (left.isOverflow || repeated > MAX_COVERAGE_PATHS) {
            own.copy(cutoffs = cutoffs + own.recurrences)
        } else {
            own.copy(
                positions = own.positions + own.recurrences.flatMap { path -> left.positions.map { path + it } },
                cutoffs = cutoffs + own.recurrences.flatMap { path -> nested.map { path + it } },
            )
        }
    }
}

private fun List<CollectionTypes.Uncovered>.combined(): CollectionTypes.Uncovered = CollectionTypes.Uncovered(
    positions = flatMap { it.positions }.toSet(),
    cutoffs = flatMap { it.cutoffs }.toSet(),
    recurrences = flatMap { it.recurrences }.toSet(),
    dependents = flatMap { it.dependents }.toSet(),
    isOverflow = any { it.isOverflow },
)
