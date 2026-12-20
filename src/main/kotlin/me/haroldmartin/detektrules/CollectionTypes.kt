@file:OptIn(KaExperimentalApi::class)
@file:Suppress("TooManyFunctions")

package me.haroldmartin.detektrules

import org.jetbrains.kotlin.analysis.api.KaExperimentalApi
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.renderer.types.impl.KaTypeRendererForSource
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
internal class CollectionTypes(private val session: KaSession) {
    @Suppress("AvoidVarsExceptWithDelegate")
    var classifications = 0
        private set

    fun isMutableCollection(type: KaType): Boolean {
        classifications++
        return classify(type)
    }

    // Flexible (platform) types from Java interop count only when both bounds are definitely mutable.
    private fun classify(type: KaType): Boolean = when (type) {
        is KaErrorType -> false
        is KaFlexibleType -> isMutableCollection(type.lowerBound) && isMutableCollection(type.upperBound)
        is KaIntersectionType -> type.conjuncts.any(::isMutableCollection)
        is KaDefinitelyNotNullType -> isMutableCollection(type.original)
        else -> type.hasMutableCollectionClassifier || hasMutableCollectionSupertype(type)
    }

    private fun hasMutableCollectionSupertype(type: KaType): Boolean = with(session) {
        type.allSupertypes.any { it.lowerBoundIfFlexible().hasMutableCollectionClassifier }
    }

    fun exposesMutableAt(written: KaType, exposed: KaType, path: List<Int>, implicit: List<List<Int>>): Boolean =
        expandedPaths(written, path).any { prefix ->
            exposesMutable(written, exposed, prefix) ||
                implicit.any { suffix -> exposesMutable(written, exposed, prefix + suffix) }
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
    // after substituting the alias's parameters into its expansion.
    fun implicitMutablePaths(type: KaClassType): List<List<Int>> {
        val written = type.abbreviation ?: type
        val explicit = written.allTypeArguments.flatMapIndexed { index, argument ->
            if (argument.type == null) emptyList() else argumentPrefixes(written, index)
        }
        if (written == type && explicit.size == type.allTypeArguments.size) return emptyList()
        return mutableArguments(type).map { it.indices }.filter { path ->
            explicit.none { prefix -> path.take(prefix.size) == prefix }
        }
    }

    fun argumentPrefixes(written: KaClassType, index: Int): List<List<Int>> =
        (written.symbol as? KaTypeAliasSymbol)?.let { aliasExpandedPaths(it, index) } ?: listOf(listOf(index))

    // Callback inputs can narrow and outputs can widen. Match through the declared
    // supertype in the appropriate direction before comparing nested positions.
    fun alignPositions(source: KaType?, target: KaType?, paths: List<List<Int>>): List<List<Int>> {
        if (source !is KaClassType || target !is KaClassType || source.classId == target.classId) {
            return paths
        }
        // A narrowed input may also reorder arguments inside a contravariant parent.
        // Reuse the semantic exposure check when only one nested position can match.
        val nested = paths.filter { it.isNotEmpty() }
        val single = target.takeIf { nested.isNotEmpty() }?.let { mutableArguments(it).singleOrNull() }
        return if (single != null && nested.any { exposesMutable(written = source, exposed = target, path = it) }) {
            paths.filter { it.isEmpty() } + listOf(single.indices)
        } else {
            projectPositions(source, target, paths)
        }
    }

    private fun projectPositions(source: KaClassType, target: KaClassType, paths: List<List<Int>>): List<List<Int>> {
        val wider = source.supertypeWithClassifier(target.classId)
        return buildList {
            if (emptyList<Int>() in paths) add(emptyList())
            if (wider != null) {
                paths.forEach { path ->
                    val prefixes = path.firstOrNull()?.let { source.widenedArgumentPaths(target.classId, it) }
                    prefixes.orEmpty().mapTo(this) { prefix -> prefix + path.drop(1) }
                }
            } else {
                target.allTypeArguments.indices.forEach { index ->
                    target.widenedArgumentPaths(source.classId, index).forEach { prefix ->
                        paths.filter { it.take(prefix.size) == prefix }.forEach { path ->
                            add(listOf(index) + path.drop(prefix.size))
                        }
                    }
                }
            }
        }
    }

    // Each occurrence has its own path, even when two slots have the same type. Only inspect
    // concrete arguments of the resolved signature, never members of the referenced classes.
    fun mutableArguments(root: KaClassType): List<TypePosition> =
        root.positions().flatMap { mutablePositions(it, setOf(root), emptySet()) }

    private fun mutablePositions(
        position: TypePosition,
        ancestors: Set<KaType>,
        expandedStars: Set<KaTypeParameterSymbol>,
    ): List<TypePosition> {
        val type = position.type
        // On incomplete code a bound can grow on every substitution, e.g. K<List<A>, *>.
        // Stop at the same parameter on this path even if the instantiated type changed.
        if (type is KaErrorType || type in ancestors || position.star in expandedStars) return emptyList()
        return buildList {
            if (isMutableCollection(type)) add(position)
            if (type is KaClassType) {
                val path = ancestors + type
                val stars = position.star?.let { expandedStars + it } ?: expandedStars
                type.positions().forEach { child ->
                    val nested = TypePosition(
                        path = "${position.path} → ${child.path}",
                        type = child.type,
                        indices = position.indices + child.indices,
                        star = child.star,
                    )
                    addAll(mutablePositions(nested, path, stars))
                }
            }
        }
    }

    private fun KaClassType.positions(): List<TypePosition> = if (this is KaFunctionType) {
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
            val star = if (projection is KaStarTypeProjection) starParameter(index) else null
            val bounds = projection.type?.let(::listOf) ?: starArgumentBounds(this, index)
            bounds.map {
                TypePosition(path = "argument ${index + 1}", type = it, indices = listOf(index), star = star)
            }
        }
    }

    private fun renderQualified(type: KaType): String = with(session) {
        type.render(KaTypeRendererForSource.WITH_QUALIFIED_NAMES, Variance.INVARIANT)
    }

    // Convert a path through written type arguments to paths through the expanded semantic type. An alias's
    // parameter can occur at several positions in its expansion or can disappear entirely.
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
        return prefixes.flatMap { prefix -> suffixes.map { prefix + it } }
    }

    private fun aliasExpandedPaths(alias: KaTypeAliasSymbol, index: Int): List<List<Int>> =
        alias.typeParameters.getOrNull(index)?.let { alias.expandedType.pathsTo(it) }.orEmpty()

    private fun exposesMutable(
        written: KaType,
        exposed: KaType,
        path: List<Int>,
        visited: Set<ExposureState> = emptySet(),
    ): Boolean {
        val index = path.firstOrNull() ?: return isMutableCollection(exposed)
        val state = ExposureState(
            written = renderQualified(written),
            target = renderQualified(exposed),
            path = path,
            isTemplate = false,
        )
        return if (state in visited) {
            false
        } else {
            val nextVisited = visited + state
            val unwrapped = exposed.unwrap()
            val hasMutableBound = (unwrapped is KaCapturedType || unwrapped is KaTypeParameterType) &&
                with(session) { unwrapped.directSupertypes.toList() }.any { bound ->
                    exposesMutable(written = written, exposed = bound, path = path, visited = nextVisited)
                }
            val suffix = path.drop(1)
            hasMutableBound || written.classTypes().any { source ->
                exposed.classTypes().any { target ->
                    alignedPathExposesMutable(
                        written = source,
                        exposed = target,
                        path = listOf(index) + suffix,
                        visited = nextVisited,
                    )
                }
            }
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
        val index = path.firstOrNull()
        val argument = index?.let(written::argumentType) ?: return false
        val suffix = path.drop(1)
        return when (val projection = exposed.allTypeArguments.getOrNull(index)) {
            is KaStarTypeProjection -> starArgumentBounds(exposed, index).any { bound ->
                exposesMutable(written = argument, exposed = bound, path = suffix, visited = visited)
            }

            is KaTypeArgumentWithVariance -> exposesMutable(
                written = argument,
                exposed = projection.type,
                path = suffix,
                visited = visited,
            )

            null -> false
        }
    }

    private fun KaClassType.starParameter(index: Int): KaTypeParameterSymbol? = with(session) {
        val template = symbol.defaultType as? KaClassType
        (template?.argumentType(index)?.unwrap() as? KaTypeParameterType)?.symbol
    }

    private fun starArgumentBounds(exposed: KaClassType, index: Int): List<KaType> = with(session) {
        val template = exposed.symbol.defaultType as? KaClassType ?: return emptyList()
        val parameter = (template.argumentType(index)?.unwrap() as? KaTypeParameterType)?.symbol ?: return emptyList()
        val exposedQualifiers = exposed.qualifiers.associateBy { it.symbol }
        val substitutor = buildSubstitutor {
            template.qualifiers.forEach { qualifier ->
                val projections = exposedQualifiers[qualifier.symbol]?.typeArguments.orEmpty()
                qualifier.typeArguments.zip(projections).forEach { (paramProjection, actualProjection) ->
                    val paramSymbol = (paramProjection.type?.unwrap() as? KaTypeParameterType)?.symbol
                    val actualType = actualProjection.type
                    if (paramSymbol != null && actualType != null) substitution(paramSymbol, actualType)
                }
            }
        }
        parameter.upperBounds.map { substitutor.substitute(it) }
    }

    // Project the occurrence before substituting actual types. A fixed supertype argument has no dependency on
    // the written argument, even if the two types are equal.
    private fun KaClassType.widenedArgumentPaths(superclass: ClassId, index: Int): List<List<Int>> {
        val template = with(session) { symbol.defaultType as? KaClassType }
        val parameter = template?.argumentType(index) as? KaTypeParameterType ?: return emptyList()
        return template.supertypeWithClassifier(superclass)?.pathsTo(parameter.symbol).orEmpty()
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
            written = renderQualified(written),
            target = renderQualified(template),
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
                written.classTypes().any { source ->
                    template.classTypes().any { target ->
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
            val instantiatedArgument = instantiated?.classTypes().orEmpty().firstNotNullOfOrNull { type ->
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
        allSupertypes.flatMap { it.classTypes() }.firstOrNull { it.classId == classId }
    }

    private data class ExposureState(
        val written: String,
        val target: String,
        val path: List<Int>,
        val isTemplate: Boolean,
    )

    private data class NarrowedContext(
        val arguments: Map<KaTypeParameterSymbol, KaTypeProjection>,
        val visited: Set<ExposureState>,
    )
}

private tailrec fun KaType.unwrap(): KaType = when (this) {
    is KaFlexibleType -> lowerBound.unwrap()
    is KaDefinitelyNotNullType -> original.unwrap()
    else -> this
}

// The class types an exposed type is made of.
private fun KaType.classTypes(): List<KaClassType> = when (val type = unwrap()) {
    is KaClassType -> listOf(type)
    is KaIntersectionType -> type.conjuncts.flatMap { it.classTypes() }
    else -> emptyList()
}

internal fun KaType.pathsTo(parameter: KaTypeParameterSymbol): List<List<Int>> {
    val type = unwrap()
    return if (type is KaTypeParameterType) {
        if (type.symbol == parameter) listOf(emptyList()) else emptyList()
    } else {
        type.classTypes().flatMap { classifier ->
            classifier.allTypeArguments.flatMapIndexed { index, argument ->
                argument.type?.pathsTo(parameter).orEmpty().map { listOf(index) + it }
            }
        }
    }
}

private val KaClassType.allTypeArguments: List<KaTypeProjection>
    get() = if (this is KaFunctionType) typeArguments else qualifiers.asReversed().flatMap { it.typeArguments }

internal fun KaClassType.argumentType(index: Int): KaType? = allTypeArguments.getOrNull(index)?.type

// A type parameter of a mutable class, such as MutableEntry.value's V, is not itself a mutable classifier.
private val KaType.hasMutableCollectionClassifier: Boolean
    get() {
        val classId = (this as? KaClassType)?.classId ?: return false
        val fqName = classId.asSingleFqName().asString()
        return fqName.startsWith("kotlin.collections.") && "Mutable" in fqName
    }
