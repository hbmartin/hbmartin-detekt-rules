@file:Suppress("TooManyFunctions")

package me.haroldmartin.detektrules

import me.haroldmartin.detektrules.CollectionTypes.PathSearch
import org.jetbrains.kotlin.analysis.api.symbols.KaTypeParameterSymbol
import org.jetbrains.kotlin.analysis.api.types.KaCapturedType
import org.jetbrains.kotlin.analysis.api.types.KaClassType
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
    fun exposesMutableAt(written: KaType, exposed: KaType, path: List<Int>, implicit: List<List<Int>>): Boolean {
        val prefixes = expandedPaths(written, path)
        val probes = prefixes.paths.size * (implicit.size + 1)
        val isImplicitCut = probes > 0 && implicit.size >= MAX_COVERAGE_PATHS
        return if (prefixes.isOverflow || isImplicitCut || probes > MAX_EXPOSURE_PROBES) {
            hasMutablePosition(exposed)
        } else {
            val walk = ExposureWalk(isCapExposed = true)
            prefixes.paths.asSequence()
                .flatMap { prefix -> sequenceOf(prefix) + implicit.asSequence().map { suffix -> prefix + suffix } }
                .any { exposesMutable(written = written, exposed = exposed, path = it, walk = walk) }
        }
    }

    private fun hasMutablePosition(type: KaType): Boolean = types.isMutableCollection(type) ||
        types.mutableArguments(type, limit = 1).isNotEmpty() ||
        types.hasMutableBound(type.unwrap()) ||
        types.classTypesOf(type).any(types::hasUninspectedMutableBound)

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
        return if (isAbsent) {
            PathSearch(emptyList())
        } else {
            PathSearch(
                paths = prefixes.paths.asSequence()
                    .flatMap { prefix -> suffixes.paths.asSequence().map { prefix + it } }
                    .take(MAX_COVERAGE_PATHS)
                    .toList(),
                isOverflow = prefixes.isOverflow || suffixes.isOverflow || count > MAX_COVERAGE_PATHS,
            )
        }
    }

    fun exposesMutable(written: KaType, exposed: KaType, path: List<Int>): Boolean =
        exposesMutable(written = written, exposed = exposed, path = path, walk = ExposureWalk(isCapExposed = false))

    private fun exposesMutable(written: KaType, exposed: KaType, path: List<Int>, walk: ExposureWalk): Boolean {
        val index = path.firstOrNull() ?: return types.isMutableCollection(exposed)
        val state = ExposureState(written = written, target = exposed, path = path, isTemplate = false)
        val failure = state to walk.isCapExposed
        return if (state in walk.visited || failure in failedExposures) {
            false
        } else {
            val nextWalk = walk + state
            val unwrapped = exposed.unwrap()
            val hasMutableBound = (unwrapped is KaCapturedType || unwrapped is KaTypeParameterType) &&
                with(types.session) { unwrapped.directSupertypes.toList() }.any { bound ->
                    exposesMutable(written = written, exposed = bound, path = path, walk = nextWalk)
                }
            val suffix = path.drop(1)
            val isExposed = hasMutableBound || types.classTypesOf(written).any { source ->
                types.classTypesOf(exposed).any { target ->
                    alignedPathExposesMutable(
                        written = source,
                        exposed = target,
                        path = listOf(index) + suffix,
                        walk = nextWalk,
                    )
                }
            }
            if (!isExposed && walk.visited.isEmpty()) failedExposures.add(failure)
            isExposed
        }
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
                walk.isCutExposed(widened, listOf(exposed)) || widened.paths.any { prefix ->
                    exposesMutable(written = wider, exposed = exposed, path = prefix + suffix, walk = walk)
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
        if (state in context.walk.visited) return false
        val nextContext = context.copy(walk = context.walk + state)
        val parameter = (template.unwrap() as? KaTypeParameterType)?.symbol
        return when {
            parameter != null -> {
                val projection = nextContext.arguments[parameter]
                val argument = if (projection is KaStarTypeProjection) instantiated else projection?.type
                argument?.let(::starBounds).orEmpty().any { bound ->
                    exposesMutable(written = written, exposed = bound, path = path, walk = nextContext.walk)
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
        val aligned = types.viewedAs(template, written.classId)
        return if (aligned == null) {
            // Contravariance can make the written classifier narrower at a nested level.
            val wider = types.supertypeWithClassifier(written, template.classId)
            val widened = types.widenedArgumentSearch(written, template.classId, index)
            // The template's own parameters have no mutable positions, so judge what they stand for.
            val exposed = context.arguments.values.mapNotNull { it.type } + listOfNotNull(instantiated)
            val isCut = context.walk.isCutExposed(widened, exposed)
            val isReached = wider != null && widened.paths.any { prefix ->
                templatePathExposesMutable(
                    written = wider,
                    template = template,
                    instantiated = instantiated,
                    path = prefix + suffix,
                    context = context,
                )
            }
            isCut || isReached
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

    // The states on the way to the current one, and what a path list cut short by a cap means. A report has to assume
    // that a missing path is exposed, while coverage must never be granted on that guess.
    private class ExposureWalk(val isCapExposed: Boolean, val visited: Set<ExposureState> = emptySet()) {
        operator fun plus(state: ExposureState): ExposureWalk =
            ExposureWalk(isCapExposed = isCapExposed, visited = visited + state)
    }

    private fun ExposureWalk.isCutExposed(search: PathSearch, exposed: List<KaType>): Boolean =
        isCapExposed && search.isOverflow && exposed.any(::hasMutablePosition)
}

// The most semantic exposure probes attempted for one written type reference in a function-value header.
private const val MAX_EXPOSURE_PROBES = MAX_COVERAGE_PATHS * 4
