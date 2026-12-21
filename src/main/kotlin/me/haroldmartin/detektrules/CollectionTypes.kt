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
internal class CollectionTypes(private val session: KaSession) {
    @Suppress("AvoidVarsExceptWithDelegate")
    var classifications = 0
        private set

    @Suppress("AvoidMutableCollections")
    private val starBoundsCache = mutableMapOf<Pair<KaClassType, Int>, List<KaType>>()

    @Suppress("AvoidMutableCollections")
    private val cleanTypes = mutableSetOf<KaType>()

    @Suppress("AvoidMutableCollections")
    private val failedExposures = mutableSetOf<ExposureState>()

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
    // after substituting the alias's parameters into its expansion. Mutability inherited
    // solely from an already-written sibling argument does not create a second implicit site.
    fun implicitMutablePaths(
        type: KaClassType,
        writtenArgCount: Int? = null,
        limit: Int = MAX_MUTABLE_POSITIONS,
    ): List<List<Int>> {
        val written = type.abbreviation ?: type
        val explicit = explicitWrittenPrefixes(type, writtenArgCount)
        if (written == type && explicit.size == type.allTypeArguments.size) return emptyList()
        val explicitRootArgs = explicit.mapNotNull { it.singleOrNull() }.toSet()
        return mutableArguments(
            root = type,
            limit = limit,
            skipPrefixes = explicit,
            unsubstitutedRootArgs = explicitRootArgs,
        ).map { it.indices }
    }

    fun explicitWrittenPrefixes(type: KaClassType, writtenArgCount: Int?): List<List<Int>> {
        val written = type.abbreviation ?: type
        return written.allTypeArguments.flatMapIndexed { index, argument ->
            val isWritten = writtenArgCount == null || index < writtenArgCount
            if (!isWritten || argument.type == null) emptyList() else argumentPrefixes(written, index)
        }
    }

    // Star arguments whose upper bounds reference an explicitly written sibling argument at `index`.
    fun siblingStarPrefixes(type: KaClassType, index: Int): List<List<Int>> = with(session) {
        val template = type.symbol.defaultType as? KaClassType ?: return emptyList()
        val targetParam = (template.argumentType(index)?.unwrap() as? KaTypeParameterType)?.symbol
            ?: return emptyList()
        buildList {
            type.allTypeArguments.forEachIndexed { starIndex, projection ->
                if (projection is KaStarTypeProjection) {
                    val starParam = (template.argumentType(starIndex)?.unwrap() as? KaTypeParameterType)?.symbol
                    starParam?.upperBounds.orEmpty().forEach { bound ->
                        bound.pathsTo(targetParam).mapTo(this) { listOf(starIndex) + it }
                    }
                }
            }
        }
    }

    data class SiblingStarCoverage(val excluded: List<List<Int>>, val recovered: CoveredPositions)

    // What a capped implicit prefix must leave out for explicit root arguments reached through star bounds, as
    // siblingStarPrefixes finds them. Every bound of a star shares its index, so leaving out one bound's path to
    // an explicit sibling also uncovers any other bound's structure at that path. Cover that structure again.
    fun siblingStarCoverage(type: KaClassType, explicitRootArgs: Set<Int>): SiblingStarCoverage {
        val params = explicitRootArgs.mapNotNull { type.templateParameter(it) }
        val parts = type.allTypeArguments.flatMapIndexed { starIndex, projection ->
            if (projection is KaStarTypeProjection && params.isNotEmpty()) {
                siblingStarParts(
                    type = type,
                    starIndex = starIndex,
                    explicitRootArgs = explicitRootArgs,
                    params = params,
                )
            } else {
                emptyList()
            }
        }
        return SiblingStarCoverage(
            excluded = parts.map { it.first },
            recovered = CoveredPositions.merge(parts.map { it.second }),
        )
    }

    // Each path from one bound of the star to an explicit parameter, with the other bounds' structure at that path.
    // Those bounds keep the explicit parameters unsubstituted, as implicitMutablePaths reads them.
    private fun siblingStarParts(
        type: KaClassType,
        starIndex: Int,
        explicitRootArgs: Set<Int>,
        params: List<KaTypeParameterSymbol>,
    ): List<Pair<List<Int>, CoveredPositions>> {
        val declared = type.templateParameter(starIndex)?.upperBounds.orEmpty()
        val bounds = starArgumentBounds(type, starIndex, explicitRootArgs)
        return declared.flatMapIndexed { boundIndex, bound ->
            params.flatMap { bound.pathsTo(it) }.map { path ->
                val excluded = listOf(starIndex) + path
                val others = bounds.filterIndexed { index, _ -> index != boundIndex }
                    .mapNotNull { it.typeAtPath(path) }
                excluded to CoveredPositions.merge(others.map { implicitSubtree(it, params) }).prepend(excluded)
            }
        }
    }

    // A bound's implicit positions at an excluded path, relative to that path: exact below the cap, otherwise one
    // prefix per argument. Above the cap, an explicit position that collides with the bound's own structure below
    // one of those arguments stays covered.
    private fun implicitSubtree(type: KaType, params: List<KaTypeParameterSymbol>): CoveredPositions {
        val own = if (isMutableCollection(type)) setOf(emptyList<Int>()) else emptySet()
        val positions = mutableArguments(type)
        return if (positions.size < MAX_MUTABLE_POSITIONS) {
            CoveredPositions(exact = own + positions.map { it.indices })
        } else {
            val prefixes = type.containerTypes().flatMap { container ->
                container.allTypeArguments.mapIndexed { index, argument ->
                    val excluded = params.flatMap { argument.type?.pathsTo(it).orEmpty() }
                    CoveredPositions.Prefix(listOf(index), excluded)
                }
            }
            CoveredPositions(exact = own, prefixes = prefixes.distinct())
        }
    }

    fun argumentPrefixes(written: KaClassType, index: Int): List<List<Int>> =
        (written.symbol as? KaTypeAliasSymbol)?.let { aliasExpandedPaths(it, index) } ?: listOf(listOf(index))

    // Callback inputs can narrow and outputs can widen. Match through the declared
    // supertype in the appropriate direction before comparing nested positions.
    fun alignPositions(source: KaType?, target: KaType?, paths: List<List<Int>>): List<List<Int>> {
        if (paths.isEmpty() || source == null || target == null) return paths
        val sources = source.alignedContainers()
        val targets = target.alignedContainers()
        return if (sources.isEmpty() || targets.isEmpty()) {
            if (source == target) paths else paths.filter { it.isEmpty() }
        } else {
            sources.flatMap { sourceClass ->
                targets.flatMap { targetClass ->
                    alignClassPositions(source = sourceClass, target = targetClass, paths = paths)
                }
            }.distinct()
        }
    }

    fun alignCovered(source: KaType?, target: KaType?, covered: CoveredPositions): CoveredPositions {
        if (covered.isEmpty || source == null || target == null) return covered
        val exact = alignPositions(source = source, target = target, paths = covered.exact.toList()).toSet()
        val prefixes = covered.prefixes.map { alignPrefix(source = source, target = target, prefix = it) }
        return CoveredPositions.merge(listOf(CoveredPositions(exact = exact)) + prefixes)
    }

    fun alignToClassifier(source: KaType?, target: ClassId, covered: CoveredPositions): CoveredPositions {
        if (covered.isEmpty || source == null) return covered
        val exact = alignPathsToClassifier(source = source, target = target, paths = covered.exact.toList()).toSet()
        val targetRoot = supertypeView(source, target)
        val prefixes = covered.prefixes.map { prefix ->
            targetRoot?.let { alignPrefix(source = source, target = it, prefix = prefix) } ?: CoveredPositions.EMPTY
        }
        return CoveredPositions.merge(listOf(CoveredPositions(exact = exact)) + prefixes)
    }

    // The type viewed as its supertype with the given classifier, or the type itself when it has that classifier.
    fun supertypeView(type: KaType?, classifier: ClassId): KaClassType? =
        type?.run { alignedContainers().firstNotNullOfOrNull { it.viewedAs(classifier) } }

    // A prefix covers the whole subtree at its root, while an exact path covers only its own position.
    private fun alignPrefix(source: KaType, target: KaType, prefix: CoveredPositions.Prefix): CoveredPositions =
        SubtreeAligner().alignPath(source = source, target = target, path = prefix.path, excluded = prefix.excluded)

    // Equal types share coordinates, so a prefix carries over unchanged. Otherwise follow its root one argument at a
    // time, then split the subtree per source argument and align each one as an enumerated implicit path would be,
    // covering a mutable argument's own position exactly. The root and any target argument with no source
    // counterpart, such as a subclass's extra argument or a supertype's fixed structure, stay uncovered. Past the
    // budget the rest of the subtree also stays uncovered, which can duplicate a finding but never drop one.
    @Suppress("AvoidMutableCollections", "AvoidVarsExceptWithDelegate")
    private inner class SubtreeAligner {
        private var budget = MAX_MUTABLE_POSITIONS
        private val memo = mutableMapOf<SubtreeKey, CoveredPositions>()

        fun alignPath(source: KaType, target: KaType, path: List<Int>, excluded: List<List<Int>>): CoveredPositions {
            val index = path.firstOrNull()
            val rest = path.drop(1)
            return when {
                source == target -> {
                    prefixAt(path, excluded)
                }

                index == null -> {
                    align(source = source, target = target, excluded = excluded)
                }

                else -> {
                    CoveredPositions.merge(
                        source.alignedContainers().flatMap { steps(it, target, index) }.map { step ->
                            val nested = step.types?.let { (sourceArg, targetArg) ->
                                alignPath(source = sourceArg, target = targetArg, path = rest, excluded = excluded)
                            }
                            step.place(nested, star = prefixAt(rest, excluded))
                        },
                    )
                }
            }
        }

        private fun align(source: KaType, target: KaType, excluded: List<List<Int>>): CoveredPositions = when {
            emptyList<Int>() in excluded -> {
                CoveredPositions.EMPTY
            }

            source == target -> {
                prefixAt(emptyList(), excluded)
            }

            else -> {
                memo.getOrPut(SubtreeKey(source, target, excluded)) { split(source, target, excluded) }
            }
        }

        private fun split(source: KaType, target: KaType, excluded: List<List<Int>>): CoveredPositions {
            budget--
            return if (budget < 0) {
                CoveredPositions.EMPTY
            } else {
                CoveredPositions.merge(
                    source.alignedContainers().flatMap { container ->
                        container.allTypeArguments.indices.map { index ->
                            child(container = container, target = target, index = index, excluded = excluded)
                        }
                    },
                )
            }
        }

        private fun child(
            container: KaClassType,
            target: KaType,
            index: Int,
            excluded: List<List<Int>>,
        ): CoveredPositions {
            if (listOf(index) in excluded) return CoveredPositions.EMPTY
            val childExcluded = excluded.mapNotNull { rule -> rule.takeIf { it.firstOrNull() == index }?.drop(1) }
            return CoveredPositions.merge(
                steps(container, target, index).map { step ->
                    val nested = step.types?.let { (sourceArg, targetArg) ->
                        val own = if (isMutableCollection(sourceArg)) CoveredPositions.ROOT else CoveredPositions.EMPTY
                        val below = align(source = sourceArg, target = targetArg, excluded = childExcluded)
                        CoveredPositions.merge(listOf(own, below))
                    }
                    step.place(nested, star = prefixAt(emptyList(), childExcluded))
                },
            )
        }

        // Where one source argument lands in the target. A star's coordinates come from its bounds, so a star
        // carries over only where the target has a star with the same bounds.
        private fun steps(container: KaClassType, target: KaType, index: Int): List<Step> {
            val sourceArg = container.argumentType(index)
            val paths = alignPositions(source = container, target = target, paths = listOf(listOf(index)))
            return paths.map { path ->
                val targetArg = target.typeAtPath(path)
                val types = if (sourceArg != null && targetArg != null) sourceArg to targetArg else null
                val isStar = sourceArg == null && targetArg == null &&
                    hasSameStar(container = container, index = index, target = target, path = path)
                Step(path = path, types = types, isStar = isStar)
            }
        }

        private fun Step.place(nested: CoveredPositions?, star: CoveredPositions): CoveredPositions =
            (nested ?: star.takeIf { isStar } ?: CoveredPositions.EMPTY).prepend(path)

        private fun hasSameStar(container: KaClassType, index: Int, target: KaType, path: List<Int>): Boolean {
            val bounds = starArgumentBounds(container, index)
            val targetIndex = path.lastOrNull()
            val parents = target.typeAtPath(path.dropLast(1))?.alignedContainers().orEmpty()
            return targetIndex != null && bounds.isNotEmpty() && parents.any { parent ->
                parent.allTypeArguments.getOrNull(targetIndex) is KaStarTypeProjection &&
                    starArgumentBounds(parent, targetIndex) == bounds
            }
        }

        private fun prefixAt(path: List<Int>, excluded: List<List<Int>>): CoveredPositions =
            CoveredPositions(prefixes = listOf(CoveredPositions.Prefix(path, excluded)))
    }

    private data class Step(val path: List<Int>, val types: Pair<KaType, KaType>?, val isStar: Boolean)

    private data class SubtreeKey(val source: KaType, val target: KaType, val excluded: List<List<Int>>)

    private tailrec fun KaType.typeAtPath(path: List<Int>): KaType? {
        val index = path.firstOrNull() ?: return this
        val next = alignedContainers().firstNotNullOfOrNull { it.argumentType(index) }
        return next?.typeAtPath(path.drop(1))
    }

    private fun alignPathsToClassifier(source: KaType, target: ClassId, paths: List<List<Int>>): List<List<Int>> =
        source.alignedContainers().flatMap { sourceClass ->
            when {
                sourceClass.classId == target -> paths
                sourceClass.supertypeWithClassifier(target) != null -> widenClassPaths(sourceClass, target, paths)
                else -> emptyList()
            }
        }.distinct()

    private fun KaType.alignedContainers(): List<KaClassType> {
        val base = if (this is KaFlexibleType) upperBound else this
        val expanded = with(session) { base.unwrap().fullyExpandedType }
        return if (expanded is KaCapturedType) {
            with(session) { expanded.directSupertypes.toList() }.flatMap { it.alignedContainers() }
        } else {
            expanded.containerTypes()
        }
    }

    private fun alignClassPositions(
        source: KaClassType,
        target: KaClassType,
        paths: List<List<Int>>,
    ): List<List<Int>> {
        if (source.classId == target.classId) return alignSameClassifier(source, target, paths)
        // A narrowed input may also reorder arguments inside a contravariant parent.
        // Reuse the semantic exposure check when only one nested position can match.
        val nested = paths.filter { it.isNotEmpty() }
        val single = target.takeIf { nested.isNotEmpty() }?.let { mutableArguments(it, limit = 2).singleOrNull() }
        return if (single != null && nested.any { exposesMutable(written = source, exposed = target, path = it) }) {
            paths.filter { it.isEmpty() } + listOf(single.indices)
        } else {
            projectPositions(source, target, paths)
        }
    }

    private fun alignSameClassifier(
        source: KaClassType,
        target: KaClassType,
        paths: List<List<Int>>,
    ): List<List<Int>> = paths.flatMap { path ->
        val index = path.firstOrNull()
        val suffix = path.drop(1)
        val sourceArg = index?.let(source::argumentType)
        val targetArg = index?.let(target::argumentType)
        val isRecursive = index != null && suffix.isNotEmpty() && sourceArg != null && targetArg != null
        if (isRecursive) {
            alignPositions(source = sourceArg, target = targetArg, paths = listOf(suffix)).map { listOf(index) + it }
        } else {
            listOf(path)
        }
    }

    private fun projectPositions(source: KaClassType, target: KaClassType, paths: List<List<Int>>): List<List<Int>> {
        val wider = source.supertypeWithClassifier(target.classId)
        return if (wider != null) {
            alignSameClassifier(wider, target, widenClassPaths(source, target.classId, paths))
        } else {
            projectNarrowedPositions(source, target, paths)
        }
    }

    private fun widenClassPaths(source: KaClassType, target: ClassId, paths: List<List<Int>>): List<List<Int>> =
        buildList {
            if (emptyList<Int>() in paths) add(emptyList())
            paths.forEach { path ->
                val prefixes = path.firstOrNull()?.let { source.widenedArgumentPaths(target, it) }
                prefixes.orEmpty().mapTo(this) { prefix -> prefix + path.drop(1) }
            }
        }

    private fun projectNarrowedPositions(
        source: KaClassType,
        target: KaClassType,
        paths: List<List<Int>>,
    ): List<List<Int>> = buildList {
        if (emptyList<Int>() in paths) add(emptyList())
        target.allTypeArguments.indices.forEach { index ->
            val targetArg = target.argumentType(index)
            target.widenedArgumentPaths(source.classId, index).forEach { prefix ->
                val sourceArg = source.argumentAtPath(prefix)
                paths.filter { it.take(prefix.size) == prefix }.forEach { path ->
                    val suffix = path.drop(prefix.size)
                    val aligned = if (suffix.isEmpty() || sourceArg == null || targetArg == null) {
                        listOf(suffix)
                    } else {
                        alignPositions(source = sourceArg, target = targetArg, paths = listOf(suffix))
                    }
                    aligned.mapTo(this) { listOf(index) + it }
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
        skipPrefixes: List<List<Int>> = emptyList(),
        unsubstitutedRootArgs: Set<Int> = emptySet(),
        covered: CoveredPositions = CoveredPositions.EMPTY,
    ): List<TypePosition> = PositionCollector(limit, skipPrefixes, covered).collect(root, unsubstitutedRootArgs)

    @Suppress("AvoidMutableCollections", "AvoidVarsExceptWithDelegate")
    private inner class PositionCollector(
        private val limit: Int,
        private val skipPrefixes: List<List<Int>>,
        private val covered: CoveredPositions,
    ) {
        private val output = mutableListOf<TypePosition>()
        private var excluded = 0

        fun collect(root: KaType, unsubstitutedRootArgs: Set<Int>): List<TypePosition> {
            root.containerTypes().forEach { container ->
                container.positions(unsubstitutedRootArgs).forEach { child ->
                    if (output.size < limit) visit(child, setOf(root, container), emptySet())
                }
            }
            return output
        }

        private fun visit(
            position: TypePosition,
            ancestors: Set<KaType>,
            expandedStars: Set<KaTypeParameterSymbol>,
        ): Set<Any> {
            val type = position.type
            val star = position.star
            return when {
                isTerminated(position) -> {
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
                    expand(position, ancestors, expandedStars)
                }
            }
        }

        private fun isTerminated(position: TypePosition): Boolean {
            val isSkipped = skipPrefixes.any { prefix -> position.indices.take(prefix.size) == prefix }
            return output.size >= limit || isSkipped || position.type is KaErrorType || position.type in cleanTypes
        }

        private fun expand(
            position: TypePosition,
            ancestors: Set<KaType>,
            expandedStars: Set<KaTypeParameterSymbol>,
        ): Set<Any> {
            val type = position.type
            val star = position.star
            val before = output.size
            val excludedBefore = excluded
            if (isMutableCollection(type)) record(position)
            val path = ancestors + type
            val stars = star?.let { expandedStars + it } ?: expandedStars
            val cutoffs = expandNested(position = position, type = type, ancestors = path, expandedStars = stars)
            val external = if (star != null) cutoffs - type - star else cutoffs - type
            // A covered position is still mutable, and a star cutoff may skip sibling upper bounds of that star.
            val isClean = output.size == before && excluded == excludedBefore && (cutoffs - type).isEmpty() &&
                output.size < limit
            val hasActiveSkip = skipPrefixes.any { prefix -> prefix.take(position.indices.size) == position.indices }
            if (isClean && !hasActiveSkip) cleanTypes.add(type)
            return external
        }

        private fun record(position: TypePosition) {
            if (covered.contains(position.indices)) excluded++ else output.add(position)
        }

        private fun expandNested(
            position: TypePosition,
            type: KaType,
            ancestors: Set<KaType>,
            expandedStars: Set<KaTypeParameterSymbol>,
        ): Set<Any> = buildSet {
            type.containerTypes().forEach { container ->
                val containerAncestors = ancestors + container
                container.positions().forEach { child ->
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

    private fun KaClassType.positions(unsubstitutedArgs: Set<Int> = emptySet()): List<TypePosition> =
        if (this is KaFunctionType) {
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
                val star = if (projection is KaStarTypeProjection) templateParameter(index) else null
                val bounds = projection.type?.let(::listOf) ?: starArgumentBounds(this, index, unsubstitutedArgs)
                bounds.map {
                    TypePosition(path = "argument ${index + 1}", type = it, indices = listOf(index), star = star)
                }
            }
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
            val isExposed = hasMutableBound || written.classTypes().any { source ->
                exposed.classTypes().any { target ->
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

    private fun projectionBounds(owner: KaClassType, index: Int): List<KaType> =
        when (val projection = owner.allTypeArguments.getOrNull(index)) {
            is KaStarTypeProjection -> starArgumentBounds(owner, index)
            is KaTypeArgumentWithVariance -> listOf(projection.type)
            null -> emptyList()
        }

    private fun KaClassType.templateParameter(index: Int): KaTypeParameterSymbol? = with(session) {
        val template = symbol.defaultType as? KaClassType
        (template?.argumentType(index)?.unwrap() as? KaTypeParameterType)?.symbol
    }

    private fun starArgumentBounds(
        exposed: KaClassType,
        index: Int,
        unsubstitutedArgs: Set<Int> = emptySet(),
    ): List<KaType> = if (unsubstitutedArgs.isEmpty()) {
        starBoundsCache.getOrPut(exposed to index) { computeStarArgumentBounds(exposed, index, emptySet()) }
    } else {
        computeStarArgumentBounds(exposed, index, unsubstitutedArgs)
    }

    private fun computeStarArgumentBounds(
        exposed: KaClassType,
        index: Int,
        unsubstitutedArgs: Set<Int>,
    ): List<KaType> = with(session) {
        val template = exposed.symbol.defaultType as? KaClassType ?: return emptyList()
        val parameter = (template.argumentType(index)?.unwrap() as? KaTypeParameterType)?.symbol ?: return emptyList()
        val skippedParams = unsubstitutedArgs.mapNotNull { argIndex ->
            (template.argumentType(argIndex)?.unwrap() as? KaTypeParameterType)?.symbol
        }.toSet()
        val exposedQualifiers = exposed.qualifiers.associateBy { it.symbol }
        val substitutor = buildSubstitutor {
            template.qualifiers.forEach { qualifier ->
                val projections = exposedQualifiers[qualifier.symbol]?.typeArguments.orEmpty()
                qualifier.typeArguments.zip(projections).forEach { (paramProjection, actualProjection) ->
                    val paramSymbol = (paramProjection.type?.unwrap() as? KaTypeParameterType)?.symbol
                    val isInvariant = actualProjection is KaTypeArgumentWithVariance &&
                        actualProjection.variance == Variance.INVARIANT
                    if (paramSymbol != null && paramSymbol !in skippedParams && isInvariant) {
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

internal tailrec fun KaType.unwrap(): KaType = when (this) {
    is KaFlexibleType -> lowerBound.unwrap()
    is KaDefinitelyNotNullType -> original.unwrap()
    else -> this
}

// Container types inspected for nested mutable arguments. Flexible types use upperBound so only
// definitely-mutable nested arguments qualify.
private fun KaType.containerTypes(): List<KaClassType> = when (this) {
    is KaFlexibleType -> upperBound.containerTypes()
    is KaDefinitelyNotNullType -> original.containerTypes()
    is KaClassType -> listOf(this)
    is KaIntersectionType -> conjuncts.flatMap { it.containerTypes() }
    else -> emptyList()
}

private tailrec fun KaType.argumentAtPath(path: List<Int>): KaType? {
    val index = path.firstOrNull() ?: return this
    val next = (unwrap() as? KaClassType)?.argumentType(index)
    return next?.argumentAtPath(path.drop(1))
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
