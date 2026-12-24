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
// ones cannot add a mutable position. It expands again only where a parameter is skipped that was not skipped there
// before, or the other way around. What a parameter leads to depends on nothing but that, so the combinations do not
// matter. That bounds the search by the size of the type and the declarations involved, not by the number of types that
// their stars can spell out, so unlike a listing of every position it has no budget.
internal class CollectionReach(private val types: CollectionTypes, private val skipped: CollectionTypes.Skipped) {
    // What earlier searches and walks found out: types that have a mutable position on some route, with the parameters
    // skipped there, and types that have none, always or only where all of `skipped.params` are skipped. A search can
    // start below a class that recurs with arguments of its own, where fewer are.
    data class Known(
        val reaching: Set<Pair<KaType, Set<KaTypeParameterSymbol>>> = emptySet(),
        val clean: Set<KaType> = emptySet(),
        val cleanWithSkips: Set<KaType> = emptySet(),
        val proven: Proven = Proven(),
    )

    // The types and stars that searches with the same `skipped` passed without finding anything.
    @Suppress("AvoidMutableCollections")
    class Proven {
        private val statuses = mutableMapOf<Any, Statuses>()

        operator fun get(key: Any): Statuses? = statuses[key]

        fun addAll(passed: Map<Any, Statuses>) = statuses.putAll(passed)
    }

    // The parameters that were skipped at some visit of one type or star, and those that were not at some visit.
    data class Statuses(val skipped: Set<KaTypeParameterSymbol>, val open: Set<KaTypeParameterSymbol>)

    // Every type in `visited` is clean where all of `skipped.params` are skipped when the searched one is clean.
    // `hasSkips` marks a result that holds only for skipped parameters. `route` holds the types on the way to where the
    // search ended early, which all lead there too.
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

    private data class StarKey(val star: KaTypeParameterSymbol, val unsubstituted: Set<KaTypeParameterSymbol>)

    @Suppress("AvoidMutableCollections", "AvoidVarsExceptWithDelegate")
    private inner class Search(
        private val isCuttingStars: Boolean = false,
        private val isStoppingWhenOpen: Boolean = false,
        private val known: Known = Known(),
    ) {
        private val queue = ArrayDeque<Step>()
        private val seen = mutableMapOf<Any, Statuses>()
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
                visit(step)
                last = step
            }
            val route = generateSequence(last?.takeIf { isStopped() }) { it.parent }
                .filter { it.params == params }
                .map { it.type }
                .toSet()
            if (!isStopped()) known.proven.addAll(seen)
            return Result(isClean = !isStopped(), visited = visited, route = route, hasSkips = hasSkips)
        }

        private fun isStopped(): Boolean {
            val isStoppedByOpen = isStoppingWhenOpen && isOpen
            return found != null || isStoppedByOpen
        }

        private fun visit(step: Step) {
            val type = step.type
            val isDefaultParams = step.params == skipped.params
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

                isDefaultParams && type in known.cleanWithSkips -> {
                    hasSkips = true
                }

                type !in known.clean && isNew(type, step.params) -> {
                    if (isDefaultParams) visited.add(type)
                    expand(step)
                }
            }
        }

        // Whether `key` can lead to something that it did not lead to at its other visits.
        private fun isNew(key: Any, params: Set<KaTypeParameterSymbol>): Boolean {
            val open = skipped.params - params
            val before = seen[key] ?: known.proven[key]
            val after = Statuses(
                skipped = before?.skipped.orEmpty() + params,
                open = before?.open.orEmpty() + open,
            )
            // An earlier search does not tell whether it skipped anything or hit a free parameter below.
            if (before != null && key !in seen) hasSkips = true
            seen[key] = after
            return after != before
        }

        private fun expand(step: Step) {
            if (step.type.isFreeBoundType()) {
                isOpen = true
                hasSkips = true
            }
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
            val containerUnsubstituted = unsubstituted - rootParams
            val parent = step.position?.takeIf { it.indices.isNotEmpty() }
            val children = types.positionsOf(container, skipped = skipped, unsubstituted = rootParams)
                .map { child -> child to childPosition(parent = parent, child = child) }
                .filterNot { (_, position) -> isLeftOut(position) }
            val starBounds = children.filter { (child, _) -> child.star != null }
                .groupBy({ (child, _) -> child.star }, { (child, _) -> child.type })
            val handledStars = mutableSetOf<Pair<KaTypeParameterSymbol, Int>>()
            children.forEach { (child, position) ->
                val star = child.star
                val slot = child.indices.firstOrNull()
                if (star == null || slot == null) {
                    queue.add(Step(type = child.type, position = position, params = step.params, parent = step))
                } else if (handledStars.add(star to slot)) {
                    enqueueStarSlot(
                        container = container,
                        parent = parent,
                        slot = slot,
                        star = star,
                        defaultBounds = starBounds[star].orEmpty(),
                        rootParams = rootParams,
                        unsubstituted = unsubstituted,
                        containerUnsubstituted = containerUnsubstituted,
                        step = step,
                    )
                }
            }
        }

        @Suppress("LongParameterList")
        private fun enqueueStarSlot(
            container: KaClassType,
            parent: CollectionTypes.TypePosition?,
            slot: Int,
            star: KaTypeParameterSymbol,
            defaultBounds: List<KaType>,
            rootParams: Set<KaTypeParameterSymbol>,
            unsubstituted: Set<KaTypeParameterSymbol>,
            containerUnsubstituted: Set<KaTypeParameterSymbol>,
            step: Step,
        ) {
            if (isCuttingStars && star in skipped.expandedStars) return
            val scopes = types.scopedStarBounds(
                container = container,
                slot = slot,
                star = star,
                unsubstituted = rootParams,
                containerUnsubstituted = containerUnsubstituted,
                skipped = skipped,
                activeSkipped = step.params,
                defaultBounds = defaultBounds,
            )
            val key = StarKey(star = star, unsubstituted = unsubstituted + rootParams)
            scopes.forEach { scoped ->
                if (isNew(key, scoped.skippedParams)) {
                    scoped.bounds.forEach { bound ->
                        val child = CollectionTypes.TypePosition(
                            path = "argument ${slot + 1}",
                            type = bound,
                            indices = listOf(slot),
                            star = star,
                        )
                        val position = childPosition(parent = parent, child = child)
                        if (!isLeftOut(position)) {
                            queue.add(
                                Step(type = bound, position = position, params = scoped.skippedParams, parent = step),
                            )
                        }
                    }
                }
            }
        }

        private fun isLeftOut(position: CollectionTypes.TypePosition): Boolean {
            val isBelowPrefix = isCuttingStars && skipped.prefixes.any { position.indices.startsWithPrefix(it) }
            if (isBelowPrefix) hasSkips = true
            return isBelowPrefix
        }
    }
}
