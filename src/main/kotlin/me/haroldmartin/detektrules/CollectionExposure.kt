@file:Suppress("TooManyFunctions")

package me.haroldmartin.detektrules

import me.haroldmartin.detektrules.CollectionTypes.PathSearch
import org.jetbrains.kotlin.analysis.api.symbols.KaTypeParameterSymbol
import org.jetbrains.kotlin.analysis.api.types.KaCapturedType
import org.jetbrains.kotlin.analysis.api.types.KaClassType
import org.jetbrains.kotlin.analysis.api.types.KaDefinitelyNotNullType
import org.jetbrains.kotlin.analysis.api.types.KaFlexibleType
import org.jetbrains.kotlin.analysis.api.types.KaIntersectionType
import org.jetbrains.kotlin.analysis.api.types.KaStarTypeProjection
import org.jetbrains.kotlin.analysis.api.types.KaType
import org.jetbrains.kotlin.analysis.api.types.KaTypeParameterType
import org.jetbrains.kotlin.analysis.api.types.KaTypeProjection

// Follows one written type argument into the exposed type and decides whether it stays mutable there.
internal class CollectionExposure(private val types: CollectionTypes) {
    @Suppress("AvoidMutableCollections")
    private val failedExposures = mutableSetOf<Pair<ExposureState, Boolean>>()

    // Past a cap some paths are never seen, and one of them could be exposed. Report the reference then, unless the
    // exposed type has no mutable position for it to reach.
    fun exposesMutableAt(
        written: KaType,
        exposed: KaType,
        path: List<Int>,
        implicit: List<List<Int>>,
        isImplicitOverflow: Boolean = false,
    ): Boolean {
        if (!hasMutablePosition(exposed)) return false
        val prefixes = expandedPaths(written, path)
        val probes = prefixes.paths.size * (implicit.size + 1)
        val isImplicitCut = probes > 0 && (isImplicitOverflow || implicit.size >= MAX_COVERAGE_PATHS)
        return if (prefixes.isOverflow || isImplicitCut || probes > MAX_EXPOSURE_PROBES) {
            true
        } else {
            val walk = ExposureWalk(isCapExposed = true)
            prefixes.paths.asSequence()
                .flatMap { prefix -> sequenceOf(prefix) + implicit.asSequence().map { suffix -> prefix + suffix } }
                .any { exposesMutable(written = written, exposed = exposed, path = it, walk = walk) }
        }
    }

    internal fun hasUninspectedMutableBound(
        root: KaType,
        skippedParams: Set<KaTypeParameterSymbol> = emptySet(),
        isTrackingCutoffs: Boolean = false,
        expandedStars: Set<KaTypeParameterSymbol> = emptySet(),
        expandedCaptured: Set<KaCapturedType> = emptySet(),
    ): Boolean = UninspectedBoundFinder(
        skippedParams = skippedParams,
        isTrackingCutoffs = isTrackingCutoffs,
        expandedCaptured = expandedCaptured,
    ).find(root, expandedStars)

    private fun hasMutablePosition(type: KaType): Boolean = types.isMutableCollection(type) ||
        types.mutableArgumentsChecked(type, limit = 1).let { it.positions.isNotEmpty() || it.isBudgetExhausted } ||
        hasUninspectedMutableBound(type)

    // Convert a path through written type arguments to paths through the expanded semantic type.
    private fun expandedPaths(type: KaType, path: List<Int>): PathSearch {
        val index = path.firstOrNull() ?: return PathSearch(listOf(emptyList()))
        val expanded = with(types.session) { type.lowerBoundIfFlexible() }
        val written = expanded.abbreviation ?: expanded as? KaClassType
        val argument = written?.argumentType(index)
        return if (written == null || argument == null) {
            PathSearch(emptyList())
        } else {
            expandedArgumentPaths(written = written, argument = argument, index = index, suffix = path.drop(1))
        }
    }

    private fun expandedArgumentPaths(
        written: KaClassType,
        argument: KaType,
        index: Int,
        suffix: List<Int>,
    ): PathSearch {
        val prefixes = types.argumentSearch(written, index)
        val suffixes = expandedPaths(argument, suffix)
        // An alias can drop its parameter, and then nothing below it exists.
        val isAbsent = listOf(prefixes, suffixes).any { it.paths.isEmpty() && !it.isOverflow }
        val count = prefixes.paths.size * suffixes.paths.size
        val isOverflow = prefixes.isOverflow || suffixes.isOverflow || count > MAX_COVERAGE_PATHS
        return when {
            isAbsent -> {
                PathSearch(emptyList())
            }

            isOverflow -> {
                PathSearch(emptyList(), isOverflow = true)
            }

            else -> {
                PathSearch(
                    paths = prefixes.paths.asSequence()
                        .flatMap { prefix -> suffixes.paths.asSequence().map { prefix + it } }
                        .toList(),
                )
            }
        }
    }

    fun exposesMutable(written: KaType, exposed: KaType, path: List<Int>): Boolean =
        exposesMutable(written = written, exposed = exposed, path = path, walk = ExposureWalk(isCapExposed = false))

    private fun exposesMutable(written: KaType, exposed: KaType, path: List<Int>, walk: ExposureWalk): Boolean {
        val index = path.firstOrNull() ?: return types.isMutableCollection(exposed)
        val state = ExposureState(written = written, target = exposed, path = path, isTemplate = false)
        val failure = state to walk.isCapExposed
        return when {
            state in walk.visited -> {
                walk.cycleCuts++
                false
            }

            failure in failedExposures -> {
                false
            }

            walk.budget <= 0 -> {
                walk.isExhausted = true
                walk.isCapExposed && hasMutablePosition(exposed)
            }

            else -> {
                searchExposedState(
                    written = written,
                    exposed = exposed,
                    path = listOf(index) + path.drop(1),
                    state = state,
                    walk = walk,
                )
            }
        }
    }

    private fun searchExposedState(
        written: KaType,
        exposed: KaType,
        path: List<Int>,
        state: ExposureState,
        walk: ExposureWalk,
    ): Boolean {
        walk.budget--
        walk.visited.add(state)
        val cutsBefore = walk.cycleCuts
        val isExhaustedBefore = walk.isExhausted
        val unwrapped = exposed.unwrap()
        val hasMutableBound = (unwrapped is KaCapturedType || unwrapped is KaTypeParameterType) &&
            with(types.session) { unwrapped.directSupertypes.toList() }.any { bound ->
                exposesMutable(written = written, exposed = bound, path = path, walk = walk)
            }
        val isExposed = hasMutableBound || types.classTypesOf(written).any { source ->
            types.classTypesOf(exposed).any { target ->
                alignedPathExposesMutable(written = source, exposed = target, path = path, walk = walk)
            }
        }
        walk.visited.remove(state)
        val isMemoizable = !isExposed && !walk.isCut(cutsBefore, isExhaustedBefore)
        if (isMemoizable) failedExposures.add(state to walk.isCapExposed)
        return isExposed
    }

    private fun alignedPathExposesMutable(
        written: KaClassType,
        exposed: KaClassType,
        path: List<Int>,
        walk: ExposureWalk,
    ): Boolean {
        val index = path.firstOrNull() ?: return false
        val suffix = path.drop(1)
        return if (written.classId == exposed.classId) {
            sameClassifierExposesMutable(
                written = written,
                exposed = exposed,
                path = path,
                walk = walk,
            )
        } else {
            val wider = types.supertypeWithClassifier(written, exposed.classId)
            if (wider == null) {
                // A callback input can narrow. Follow the written argument through the exposed class's declaration.
                narrowedPathExposesMutable(written = written, exposed = exposed, path = path, walk = walk)
            } else {
                val widened = types.widenedArgumentSearch(written, exposed.classId, index)
                if (walk.isCapExposed && widened.isOverflow) {
                    hasMutablePosition(exposed)
                } else {
                    widened.paths.any { prefix ->
                        exposesMutable(written = wider, exposed = exposed, path = prefix + suffix, walk = walk)
                    }
                }
            }
        }
    }

    private fun sameClassifierExposesMutable(
        written: KaClassType,
        exposed: KaClassType,
        path: List<Int>,
        walk: ExposureWalk,
    ): Boolean {
        val index = path.firstOrNull() ?: return false
        val writtenBounds = types.projectionBounds(written, index)
        val exposedBounds = types.projectionBounds(exposed, index)
        val suffix = path.drop(1)
        return writtenBounds.any { argument ->
            exposedBounds.any { target ->
                exposesMutable(written = argument, exposed = target, path = suffix, walk = walk)
            }
        }
    }

    // Check the exposed declaration's generic supertype for dependencies on its own and enclosing type parameters.
    private fun narrowedPathExposesMutable(
        written: KaClassType,
        exposed: KaClassType,
        path: List<Int>,
        walk: ExposureWalk,
    ): Boolean {
        val template = with(types.session) { exposed.symbol.defaultType as? KaClassType }
        val supertype = template?.let { types.supertypeWithClassifier(it, written.classId) } ?: return false
        val exposedQualifiers = exposed.qualifiers.associateBy { it.symbol }
        val arguments = template.qualifiers.flatMap { qualifier ->
            val projections = exposedQualifiers[qualifier.symbol]?.typeArguments.orEmpty()
            qualifier.typeArguments.zip(projections) { parameter, projection ->
                (parameter.type?.unwrap() as? KaTypeParameterType)?.let { it.symbol to projection }
            }.filterNotNull()
        }.toMap()
        // The instantiated supertype supplies the bounds of forwarded stars along the same occurrence path.
        val instantiated = if (arguments.values.any { it is KaStarTypeProjection }) {
            types.supertypeWithClassifier(exposed, written.classId)
        } else {
            null
        }
        return templatePathExposesMutable(
            written = written,
            template = supertype,
            instantiated = instantiated,
            path = path,
            context = NarrowedContext(arguments = arguments, walk = walk),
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
        val walk = context.walk
        return when {
            state in walk.visited -> {
                walk.cycleCuts++
                false
            }

            walk.budget <= 0 -> {
                walk.isExhausted = true
                val exposed = context.arguments.values.mapNotNull { it.type } + listOfNotNull(instantiated)
                walk.isCapExposed && exposed.any(::hasMutablePosition)
            }

            else -> {
                walk.budget--
                walk.visited.add(state)
                val isExposed = searchTemplateState(
                    written = written,
                    template = template,
                    instantiated = instantiated,
                    path = path,
                    context = context,
                )
                walk.visited.remove(state)
                isExposed
            }
        }
    }

    private fun searchTemplateState(
        written: KaType,
        template: KaType,
        instantiated: KaType?,
        path: List<Int>,
        context: NarrowedContext,
    ): Boolean {
        val parameter = (template.unwrap() as? KaTypeParameterType)?.symbol
        return when {
            parameter != null -> {
                val projection = context.arguments[parameter]
                val argument = if (projection is KaStarTypeProjection) instantiated else projection?.type
                argument?.let(::starBounds).orEmpty().any { bound ->
                    exposesMutable(written = written, exposed = bound, path = path, walk = context.walk)
                }
            }

            path.isEmpty() -> {
                false
            }

            else -> {
                types.classTypesOf(written).any { source ->
                    types.classTypesOf(template).any { target ->
                        alignedTemplateExposesMutable(
                            written = source,
                            template = target,
                            instantiated = instantiated,
                            path = path,
                            context = context,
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
        val aligned = types.viewedAs(template, written.classId)
        return if (aligned == null) {
            widenedTemplateExposesMutable(
                written = written,
                template = template,
                instantiated = instantiated,
                index = index,
                suffix = suffix,
                context = context,
            )
        } else {
            val argument = written.argumentType(index)
            val templateArgument = aligned.argumentType(index)
            val instantiatedArgument = instantiated?.let(types::classTypesOf).orEmpty().firstNotNullOfOrNull { type ->
                types.viewedAs(type, written.classId)?.argumentType(index)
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

    @Suppress("LongParameterList")
    private fun widenedTemplateExposesMutable(
        written: KaClassType,
        template: KaClassType,
        instantiated: KaType?,
        index: Int,
        suffix: List<Int>,
        context: NarrowedContext,
    ): Boolean {
        // Contravariance can make the written classifier narrower at a nested level.
        val wider = types.supertypeWithClassifier(written, template.classId) ?: return false
        val widened = types.widenedArgumentSearch(written, template.classId, index)
        // The template's own parameters have no mutable positions, so judge what they stand for.
        val exposed = context.arguments.values.mapNotNull { it.type } + listOfNotNull(instantiated)
        return if (context.walk.isCapExposed && widened.isOverflow) {
            exposed.any(::hasMutablePosition)
        } else {
            widened.paths.any { prefix ->
                templatePathExposesMutable(
                    written = wider,
                    template = template,
                    instantiated = instantiated,
                    path = prefix + suffix,
                    context = context,
                )
            }
        }
    }

    // A forwarded star reaches the path as a captured type, whose supertypes are the parameter's substituted bounds.
    // Walk those, since a captured type has no type arguments of its own, while preserving flexible platform types.
    private fun starBounds(type: KaType): List<KaType> = with(types.session) {
        val captured = type.unwrap() as? KaCapturedType
        if (captured != null) captured.directSupertypes.toList() else listOf(type)
    }

    private data class ExposureState(
        val written: KaType,
        val target: KaType,
        val path: List<Int>,
        val isTemplate: Boolean,
    )

    private data class NarrowedContext(
        val arguments: Map<KaTypeParameterSymbol, KaTypeProjection>,
        val walk: ExposureWalk,
    )

    // The active stack, budget, and cap semantics for one exposure walk. A report assumes a cut path may be exposed,
    // while coverage must never be granted on that guess.
    @Suppress("AvoidMutableCollections", "AvoidVarsExceptWithDelegate")
    private class ExposureWalk(val isCapExposed: Boolean) {
        val visited = mutableSetOf<ExposureState>()
        var budget = MAX_EXPOSURE_VISITS
        var cycleCuts = 0
        var isExhausted = false

        fun isCut(cutsBefore: Int, isExhaustedBefore: Boolean): Boolean =
            cycleCuts != cutsBefore || isExhausted != isExhaustedBefore
    }

    // `LISTED_BOUND`: inside a bound of a type parameter or captured type that `mutableArguments` already lists as
    // mutable. Its root is already accounted for, so only positions below it are left uninspected. Callers of
    // `hasUninspectedMutableBound` must still check `isMutableCollection(root)` for the root itself.
    private enum class BoundState {
        OUTSIDE,
        UNLISTED_BOUND,
        LISTED_BOUND,
    }

    // Finds type-parameter or captured bounds that reach a mutable position `mutableArguments` does not inspect,
    // traversing chained bounds, nested arguments, intersections, and stars with a shared memo so DAGs stay linear.
    // A skipped parameter stands for an argument the caller accounts for, so its declared bounds say nothing. With
    // `isTrackingCutoffs`, the caller also cuts off a star's parameter where it recurs inside its own bound.
    @Suppress("AvoidMutableCollections", "AvoidVarsExceptWithDelegate")
    private inner class UninspectedBoundFinder(
        skippedParams: Set<KaTypeParameterSymbol>,
        private val isTrackingCutoffs: Boolean,
        private val expandedCaptured: Set<KaCapturedType> = emptySet(),
    ) {
        private val skipped = CollectionTypes.Skipped(params = skippedParams)
        private val clean = mutableSetOf<Pair<KaType, BoundState>>()
        private val inProgress = mutableSetOf<Pair<KaType, BoundState>>()
        private val starExpansions = mutableMapOf<KaTypeParameterSymbol, Int>()
        private val rootStarExpansions = mutableMapOf<KaTypeParameterSymbol, Int>()
        private var budget = MAX_EXPOSURE_VISITS
        private var cutoffs = 0

        fun find(root: KaType, expandedStars: Set<KaTypeParameterSymbol> = emptySet()): Boolean =
            search(type = root, state = BoundState.OUTSIDE, expandedStars = expandedStars, rootStar = null)

        private fun search(
            type: KaType,
            state: BoundState,
            expandedStars: Set<KaTypeParameterSymbol>,
            rootStar: KaTypeParameterSymbol?,
        ): Boolean {
            val normalized = normalize(type)
            val key = normalized to state
            val param = (normalized as? KaTypeParameterType)?.symbol
            val isExpandedBound = param in expandedStars || normalized in expandedCaptured
            return when {
                param in skipped.params -> {
                    false
                }

                isTrackingCutoffs && state == BoundState.OUTSIDE && isExpandedBound -> {
                    cutoffs++
                    false
                }

                isMutableInBound(type, state) -> {
                    true
                }

                key in clean -> {
                    false
                }

                key in inProgress -> {
                    cutoffs++
                    false
                }

                budget <= 0 -> {
                    true
                }

                else -> {
                    expand(
                        raw = type,
                        type = normalized,
                        state = state,
                        expandedStars = expandedStars,
                        rootStar = rootStar,
                    )
                }
            }
        }

        private fun isMutableInBound(type: KaType, state: BoundState): Boolean {
            val isRootMutable = state == BoundState.UNLISTED_BOUND && types.isMutableCollection(type)
            return when {
                isRootMutable -> {
                    true
                }

                state == BoundState.OUTSIDE -> {
                    false
                }

                else -> {
                    val result = types.mutableArgumentsChecked(type, limit = 1, skipped = skipped)
                    result.positions.isNotEmpty() || result.isBudgetExhausted
                }
            }
        }

        private fun expand(
            raw: KaType,
            type: KaType,
            state: BoundState,
            expandedStars: Set<KaTypeParameterSymbol>,
            rootStar: KaTypeParameterSymbol?,
        ): Boolean {
            val key = type to state
            budget--
            inProgress.add(key)
            val cutoffsBefore = cutoffs
            val isFound = when (type) {
                is KaTypeParameterType, is KaCapturedType -> {
                    val isListedHere = state == BoundState.OUTSIDE && types.isMutableCollection(raw)
                    val boundState = if (state == BoundState.LISTED_BOUND || isListedHere) {
                        BoundState.LISTED_BOUND
                    } else {
                        BoundState.UNLISTED_BOUND
                    }
                    with(types.session) { type.directSupertypes.toList() }.any { bound ->
                        search(
                            type = bound,
                            state = boundState,
                            expandedStars = expandedStars,
                            rootStar = rootStar,
                        )
                    }
                }

                is KaIntersectionType -> {
                    val childState = if (state == BoundState.OUTSIDE) BoundState.UNLISTED_BOUND else state
                    type.conjuncts.any { conjunct ->
                        val nextState = if (conjunct.unwrap() is KaClassType) state else childState
                        search(
                            type = conjunct,
                            state = nextState,
                            expandedStars = expandedStars,
                            rootStar = rootStar,
                        )
                    }
                }

                is KaClassType -> {
                    searchClass(
                        type = type,
                        inBound = state != BoundState.OUTSIDE,
                        expandedStars = expandedStars,
                        rootStar = rootStar,
                    )
                }

                else -> {
                    false
                }
            }
            inProgress.remove(key)
            if (!isFound && cutoffs == cutoffsBefore) clean.add(key)
            return isFound
        }

        private fun searchClass(
            type: KaClassType,
            inBound: Boolean,
            expandedStars: Set<KaTypeParameterSymbol>,
            rootStar: KaTypeParameterSymbol?,
        ): Boolean {
            val argument = if (inBound) BoundState.UNLISTED_BOUND else BoundState.OUTSIDE
            return type.allTypeArguments.withIndex().any { (index, projection) ->
                if (projection is KaStarTypeProjection) {
                    searchStar(
                        type = type,
                        index = index,
                        argument = argument,
                        expandedStars = expandedStars,
                        rootStar = rootStar,
                    )
                } else {
                    projection.type?.let {
                        search(type = it, state = argument, expandedStars = expandedStars, rootStar = rootStar)
                    } == true
                }
            }
        }

        private fun searchStar(
            type: KaClassType,
            index: Int,
            argument: BoundState,
            expandedStars: Set<KaTypeParameterSymbol>,
            rootStar: KaTypeParameterSymbol?,
        ): Boolean {
            val star = types.templateParameter(type, index)
            if (star == null || star in expandedStars) {
                cutoffs++
                return false
            }
            val effectiveRoot = rootStar ?: star
            val starCount = starExpansions[star] ?: 0
            val rootCount = rootStarExpansions[effectiveRoot] ?: 0
            return if (starCount >= MAX_STAR_EXPANSIONS || rootCount >= MAX_STAR_EXPANSIONS) {
                true
            } else {
                starExpansions[star] = starCount + 1
                rootStarExpansions[effectiveRoot] = rootCount + 1
                val nextStars = expandedStars + star
                types.starArgumentBounds(type, index).any { bound ->
                    search(type = bound, state = argument, expandedStars = nextStars, rootStar = effectiveRoot)
                }
            }
        }

        private tailrec fun normalize(type: KaType): KaType = when (val expanded = types.expand(type)) {
            is KaFlexibleType -> normalize(expanded.upperBound)
            is KaDefinitelyNotNullType -> normalize(expanded.original)
            else -> expanded
        }
    }
}

// The most semantic exposure probes attempted for one written type reference in a function-value header.
private const val MAX_EXPOSURE_PROBES = MAX_COVERAGE_PATHS * 4

// The most states visited in one exposure or uninspected-bound search.
private const val MAX_EXPOSURE_VISITS = MAX_COVERAGE_PATHS * 4
