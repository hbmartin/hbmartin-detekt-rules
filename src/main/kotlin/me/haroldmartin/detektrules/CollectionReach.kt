@file:OptIn(KaExperimentalApi::class)

package me.haroldmartin.detektrules

import org.jetbrains.kotlin.analysis.api.KaExperimentalApi
import org.jetbrains.kotlin.analysis.api.symbols.KaTypeParameterSymbol
import org.jetbrains.kotlin.analysis.api.types.KaClassType
import org.jetbrains.kotlin.analysis.api.types.KaErrorType
import org.jetbrains.kotlin.analysis.api.types.KaType
import org.jetbrains.kotlin.analysis.api.types.KaTypeParameterType

// Finds the nearest mutable position of a type. Each star expands once for each set of parameters it leaves open,
// whatever its other arguments are. Those arguments are positions of their own, so expanding the star with different
// ones cannot add a mutable position. That bounds the search by the size of the type and the declarations involved, not
// by the number of types that their stars can spell out, so unlike a listing of every position it has no budget.
internal class CollectionReach(private val types: CollectionTypes, private val skipped: CollectionTypes.Skipped) {
    // What earlier searches and walks found out: types that have a mutable position on some route, with the parameters
    // skipped there, and types that have none, always or only where all of `skipped.params` are skipped. A search can
    // start below a class that recurs with arguments of its own, where fewer are.
    data class Known(
        val reaching: Set<Pair<KaType, Set<KaTypeParameterSymbol>>> = emptySet(),
        val clean: Set<KaType> = emptySet(),
        val cleanWithSkips: Set<KaType> = emptySet(),
    )

    // Every type in `visited` is clean when the searched one is. `hasSkips` marks a result that holds only for these
    // skipped parameters. `route` holds the types on the way to where the search ended early, which all lead there too.
    data class Result(val isClean: Boolean, val visited: Set<KaType>, val route: Set<KaType>, val hasSkips: Boolean)

    // The nearest position below `root`, leaving out what a walk with the same `skipped` leaves out.
    fun findBelow(root: KaType): CollectionTypes.TypePosition? {
        val search = Search(isCuttingStars = true)
        search.run(root = root, params = skipped.params, isRootListed = false)
        return search.found
    }

    // Whether `type` itself or anything below it is mutable, on any route. With `isStoppingWhenOpen`, a type whose
    // result depends on where it occurs does not count as clean either.
    fun search(type: KaType, params: Set<KaTypeParameterSymbol>, isStoppingWhenOpen: Boolean, known: Known): Result =
        Search(isStoppingWhenOpen = isStoppingWhenOpen, known = known)
            .run(root = type, params = params, isRootListed = true)

    private data class Step(
        val type: KaType,
        val position: CollectionTypes.TypePosition?,
        val params: Set<KaTypeParameterSymbol>,
        val parent: Step?,
    )

    private data class StarKey(
        val star: KaTypeParameterSymbol,
        val unsubstituted: Set<KaTypeParameterSymbol>,
        val params: Set<KaTypeParameterSymbol>,
    )

    @Suppress("AvoidMutableCollections", "AvoidVarsExceptWithDelegate")
    private inner class Search(
        private val isCuttingStars: Boolean = false,
        private val isStoppingWhenOpen: Boolean = false,
        private val known: Known = Known(),
    ) {
        private val queue = ArrayDeque<Step>()
        private val seenTypes = mutableSetOf<Pair<KaType, Set<KaTypeParameterSymbol>>>()
        private val seenStars = mutableSetOf<StarKey>()
        private val visited = mutableSetOf<KaType>()
        var found: CollectionTypes.TypePosition? = null
            private set
        private var hasSkips = false
        private var isOpen = false

        fun run(root: KaType, params: Set<KaTypeParameterSymbol>, isRootListed: Boolean): Result {
            val rootPosition = CollectionTypes.TypePosition(path = "", type = root, indices = emptyList())
            val position = rootPosition.takeIf { isRootListed }
            queue.add(Step(type = root, position = position, params = params, parent = null))
            var last: Step? = null
            while (queue.isNotEmpty() && !isStopped()) {
                val step = queue.removeFirst()
                visit(step = step, isDefaultParams = step.params == params)
                last = step
            }
            val route = generateSequence(last?.takeIf { isStopped() }) { it.parent }
                .filter { it.params == params }
                .map { it.type }
                .toSet()
            return Result(isClean = !isStopped(), visited = visited, route = route, hasSkips = hasSkips)
        }

        private fun isStopped(): Boolean {
            val isStoppedByOpen = isStoppingWhenOpen && isOpen
            return found != null || isStoppedByOpen
        }

        private fun visit(step: Step, isDefaultParams: Boolean) {
            val type = step.type
            val param = (type.unwrap() as? KaTypeParameterType)?.symbol
            when {
                type is KaErrorType -> {
                    isOpen = true
                }

                param in step.params && param !in skipped.expandedStars -> {
                    hasSkips = true
                    if (param in skipped.openParams) found = step.position
                }

                type to step.params in known.reaching -> {
                    found = step.position
                }

                step.params == skipped.params && type in known.cleanWithSkips -> {
                    hasSkips = true
                }

                type !in known.clean && seenTypes.add(type to step.params) -> {
                    if (isDefaultParams) visited.add(type)
                    expand(step)
                }
            }
        }

        private fun expand(step: Step) {
            if (step.type.isFreeBoundType()) isOpen = true
            if (step.position != null && types.isMutableCollection(step.type)) {
                found = step.position
            } else {
                types.containerTypesOf(step.type).forEach { container ->
                    recordContext(container)
                    enqueueChildren(container, step)
                }
            }
        }

        private fun recordContext(container: KaClassType) {
            container.allTypeArguments.forEach { argument ->
                val isAliasProjected = argument.isProjectedParam(skipped.projectedParams)
                if (isAliasProjected || argument.isStarParam(skipped.starParams)) hasSkips = true
                if (isAliasProjected || argument.isProjected) isOpen = true
            }
        }

        private fun enqueueChildren(container: KaClassType, step: Step) {
            val rootParams = if (step.position == null) skipped.rootParams else emptySet()
            val unsubstituted = types.unsubstitutedParams(
                type = container,
                starParams = skipped.starParams,
                projectedParams = skipped.projectedParams,
            )
            val children = types.positionsOf(container, skipped = skipped, unsubstituted = rootParams)
            val starParams = step.params - (unsubstituted - rootParams)
            val fresh = children.mapNotNull { it.star }.toSet().filter { star ->
                val isCut = isCuttingStars && star in skipped.expandedStars
                val key = StarKey(star = star, unsubstituted = unsubstituted + rootParams, params = starParams)
                !isCut && seenStars.add(key)
            }
            val parent = step.position?.takeIf { it.indices.isNotEmpty() }
            children.filter { it.star == null || it.star in fresh }.forEach { child ->
                val position = childPosition(parent = parent, child = child)
                if (isCuttingStars && skipped.prefixes.any { position.indices.startsWithPrefix(it) }) {
                    hasSkips = true
                } else {
                    val params = if (child.star == null) step.params else starParams
                    queue.add(Step(type = child.type, position = position, params = params, parent = step))
                }
            }
        }
    }
}
