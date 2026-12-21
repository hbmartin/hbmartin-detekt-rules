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
internal class CollectionTypes(internal val session: KaSession) {
    @Suppress("AvoidVarsExceptWithDelegate")
    var classifications = 0
        private set

    private val alignment = CollectionTypeAlignment(this)

    @Suppress("AvoidMutableCollections")
    private val starBoundsCache = mutableMapOf<StarBoundsKey, List<KaType>>()

    @Suppress("AvoidMutableCollections")
    private val cleanTypes = mutableSetOf<KaType>()

    @Suppress("AvoidMutableCollections")
    private val failedExposures = mutableSetOf<ExposureState>()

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
        val template = implicitTemplate(type, writtenArgCount)
        return mutableArguments(
            root = template.root,
            limit = limit,
            skipPrefixes = template.skipPrefixes,
            skippedParams = template.skippedParams,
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
    fun siblingStarPrefixes(type: KaClassType, index: Int): List<List<Int>> {
        val targetParam = templateParameter(type, index) ?: return emptyList()
        return buildList {
            type.allTypeArguments.forEachIndexed { starIndex, projection ->
                if (projection is KaStarTypeProjection) {
                    templateParameter(type, starIndex)?.upperBounds.orEmpty().forEach { bound ->
                        pathsToBounded(bound, targetParam, followStars = true).paths.mapTo(this) {
                            listOf(starIndex) + it
                        }
                    }
                }
            }
        }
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
    fun cappedImplicitCoverage(type: KaClassType, writtenArgCount: Int?): CappedImplicitCoverage {
        val template = implicitTemplate(type, writtenArgCount)
        return if (template.isExplicitOverflow) {
            CappedImplicitCoverage(emptySet(), CoveredPositions.EMPTY, isOverflow = true)
        } else if (template.skippedParams.isEmpty()) {
            CappedImplicitCoverage(template.skipPrefixes.toSet(), CoveredPositions.EMPTY)
        } else {
            StarRecovery(template).collect()
        }
    }

    private data class ImplicitTemplate(
        val root: KaType,
        val skipPrefixes: List<List<Int>>,
        val skippedParams: Set<KaTypeParameterSymbol>,
        val isExplicitOverflow: Boolean = false,
    )

    private fun implicitTemplate(type: KaClassType, writtenArgCount: Int?): ImplicitTemplate {
        val written = type.abbreviation ?: type
        val alias = written.symbol as? KaTypeAliasSymbol
        val hasWrittenConcreteAliasArgs = alias != null &&
            written.allTypeArguments.isNotEmpty() &&
            written.allTypeArguments.none { it is KaStarTypeProjection }
        return if (hasWrittenConcreteAliasArgs) {
            aliasImplicitTemplate(written, alias, writtenArgCount)
        } else {
            val explicit = explicitWrittenPrefixes(type, writtenArgCount)
            val skippedParams = explicit.mapNotNull { it.singleOrNull() }
                .mapNotNull { templateParameter(type, it) }
                .toSet()
            ImplicitTemplate(root = type, skipPrefixes = explicit, skippedParams = skippedParams)
        }
    }

    private fun aliasImplicitTemplate(
        written: KaClassType,
        alias: KaTypeAliasSymbol,
        writtenArgCount: Int?,
    ): ImplicitTemplate = with(session) {
        val skippedParams = buildSet {
            written.allTypeArguments.forEachIndexed { index, argument ->
                val isWritten = writtenArgCount == null || index < writtenArgCount
                val param = alias.typeParameters.getOrNull(index)
                if (isWritten && argument.type != null && param != null) add(param)
            }
        }
        val substitutor = buildSubstitutor {
            written.allTypeArguments.forEachIndexed { index, argument ->
                val param = alias.typeParameters.getOrNull(index)
                val argType = argument.type
                if (param != null && param !in skippedParams && argType != null) substitution(param, argType)
            }
        }
        val root = substitutor.substitute(alias.expandedType).fullyExpandedType
        val searches = skippedParams.map { pathsToBounded(root, it, followStars = false) }
        ImplicitTemplate(
            root = root,
            skipPrefixes = searches.flatMap { it.paths }.distinct(),
            skippedParams = skippedParams,
            isExplicitOverflow = searches.any { it.isOverflow },
        )
    }

    @Suppress("AvoidMutableCollections", "AvoidVarsExceptWithDelegate")
    private inner class StarRecovery(private val template: ImplicitTemplate) {
        private var starBudget = MAX_MUTABLE_POSITIONS
        private var subtreeBudget = MAX_MUTABLE_POSITIONS
        private var isOverflow = false
        private val excluded = linkedSetOf<List<Int>>()
        private val recovered = mutableListOf<CoveredPositions>()

        fun collect(): CappedImplicitCoverage {
            excluded.addAll(template.skipPrefixes)
            collectStars(template.root, emptyList(), emptySet())
            return if (isOverflow) {
                CappedImplicitCoverage(emptySet(), CoveredPositions.EMPTY, isOverflow = true)
            } else {
                CappedImplicitCoverage(
                    excluded = excluded.toSet(),
                    recovered = CoveredPositions.mergeCapped(recovered),
                )
            }
        }

        private fun collectStars(type: KaType, prefix: List<Int>, visited: Set<KaType>) {
            if (isOverflow || starBudget <= 0 || type in visited) return
            if (template.skipPrefixes.any { prefix.startsWithPrefix(it) }) return
            starBudget--
            val nextVisited = visited + type
            containerTypesOf(type).forEach { container ->
                container.allTypeArguments.forEachIndexed { index, projection ->
                    val childPath = prefix + index
                    val childType = projection.type
                    if (childType != null) {
                        collectStars(childType, childPath, nextVisited)
                    } else if (projection is KaStarTypeProjection) {
                        recoverStar(container, index, childPath)
                    }
                }
            }
        }

        private fun recoverStar(owner: KaClassType, starIndex: Int, starPath: List<Int>) {
            val bounds = starArgumentBounds(owner, starIndex, template.skippedParams)
            val boundPaths = collectBoundPaths(bounds) ?: return
            val allStarExcluded = buildSet { boundPaths.forEach(::addAll) }
            allStarExcluded.forEach { path -> excluded.add(starPath + path) }
            if (excluded.size > MAX_MUTABLE_POSITIONS) {
                isOverflow = true
            } else if (allStarExcluded.isNotEmpty()) {
                boundPaths.forEachIndexed { boundIndex, paths ->
                    paths.forEach { path ->
                        recoverOtherBounds(
                            bounds = bounds,
                            boundIndex = boundIndex,
                            path = path,
                            starPath = starPath,
                            allStarExcluded = allStarExcluded,
                        )
                    }
                }
            }
        }

        private fun collectBoundPaths(bounds: List<KaType>): List<Set<List<Int>>>? = bounds.map { bound ->
            val searches = template.skippedParams.map { pathsToBounded(bound, it, followStars = true) }
            if (searches.any { it.isOverflow }) {
                isOverflow = true
                return null
            }
            searches.flatMap { it.paths }.toSet()
        }

        private fun recoverOtherBounds(
            bounds: List<KaType>,
            boundIndex: Int,
            path: List<Int>,
            starPath: List<Int>,
            allStarExcluded: Set<List<Int>>,
        ) {
            val crossExcluded = buildSet {
                allStarExcluded.forEach { rule ->
                    if (rule.size > path.size && rule.startsWithPrefix(path)) add(rule.drop(path.size))
                }
            }
            val others = bounds
                .asSequence()
                .filterIndexed { index, _ -> index != boundIndex }
                .flatMap { alignment.typesAtPath(it, path, template.skippedParams).asSequence() }
                .distinct()
                .toList()
            val fullPath = starPath + path
            others.forEach { other ->
                val sub = implicitSubtree(other, template.skippedParams, crossExcluded)
                if (!sub.isEmpty) recovered.add(sub.prepend(fullPath))
            }
        }

        // Recover one other bound's implicit positions at an excluded path, checking each argument independently
        // when capped so clean siblings and non-mutable container roots never hide explicit sibling positions.
        private fun implicitSubtree(
            type: KaType,
            params: Set<KaTypeParameterSymbol>,
            crossExcluded: Set<List<Int>>,
        ): CoveredPositions {
            val isSkipped = (type.unwrap() as? KaTypeParameterType)?.symbol in params || subtreeBudget <= 0
            if (isSkipped) return CoveredPositions.EMPTY
            subtreeBudget--
            val own = if (isMutableCollection(type) && emptyList<Int>() !in crossExcluded) {
                setOf(emptyList<Int>())
            } else {
                emptySet()
            }
            val positions = mutableArguments(root = type, skippedParams = params)
            return if (positions.size < MAX_MUTABLE_POSITIONS) {
                CoveredPositions(exact = own + positions.map { it.indices })
            } else {
                val argParts = containerTypesOf(type).flatMap { container ->
                    container.allTypeArguments.mapIndexed { index, argument ->
                        recoverCappedArgument(
                            container = container,
                            index = index,
                            argument = argument,
                            params = params,
                            crossExcluded = crossExcluded,
                        )
                    }
                }
                CoveredPositions.mergeCapped(listOf(CoveredPositions(exact = own)) + argParts)
            }
        }

        private fun recoverCappedArgument(
            container: KaClassType,
            index: Int,
            argument: KaTypeProjection,
            params: Set<KaTypeParameterSymbol>,
            crossExcluded: Set<List<Int>>,
        ): CoveredPositions {
            val childCross = buildSet {
                crossExcluded.forEach { rule -> if (rule.firstOrNull() == index) add(rule.drop(1)) }
            }
            val argTypes = argument.type?.let(::listOf) ?: starArgumentBounds(container, index, params)
            val parts = argTypes.map { argType ->
                recoverSingleArgument(argType = argType, params = params, childCross = childCross)
            }
            return CoveredPositions.mergeCapped(parts).prepend(listOf(index))
        }

        private fun recoverSingleArgument(
            argType: KaType,
            params: Set<KaTypeParameterSymbol>,
            childCross: Set<List<Int>>,
        ): CoveredPositions {
            if ((argType.unwrap() as? KaTypeParameterType)?.symbol in params) return CoveredPositions.EMPTY
            val argOwn = if (isMutableCollection(argType) && emptyList<Int>() !in childCross) {
                setOf(emptyList<Int>())
            } else {
                emptySet()
            }
            val positions = mutableArguments(root = argType, skippedParams = params)
            return if (positions.size < MAX_MUTABLE_POSITIONS) {
                CoveredPositions(exact = argOwn + positions.map { it.indices })
            } else {
                cappedArgPrefix(argType = argType, argOwn = argOwn, params = params, childCross = childCross)
            }
        }

        private fun cappedArgPrefix(
            argType: KaType,
            argOwn: Set<List<Int>>,
            params: Set<KaTypeParameterSymbol>,
            childCross: Set<List<Int>>,
        ): CoveredPositions {
            val searches = params.map { pathsToBounded(argType, it, followStars = true) }
            val paramExcluded = searches.flatMap { it.paths }.toSet()
            val isUnusable = searches.any { it.isOverflow } || emptyList<Int>() in paramExcluded
            return if (isUnusable) {
                CoveredPositions(exact = argOwn)
            } else {
                val combinedExcluded = buildSet {
                    addAll(paramExcluded)
                    childCross.forEach { if (it.isNotEmpty()) add(it) }
                }
                if (combinedExcluded.size > MAX_MUTABLE_POSITIONS) {
                    CoveredPositions(exact = argOwn)
                } else {
                    CoveredPositions(
                        prefixes = listOf(
                            CoveredPositions.Prefix(
                                path = emptyList(),
                                excluded = combinedExcluded,
                                isRootIncluded = argOwn.isNotEmpty(),
                            ),
                        ),
                    )
                }
            }
        }
    }

    fun argumentPrefixes(written: KaClassType, index: Int, followStars: Boolean = false): List<List<Int>> =
        (written.symbol as? KaTypeAliasSymbol)?.let { aliasExpandedPaths(it, index, followStars) }
            ?: listOf(listOf(index))

    fun alignPositions(source: KaType?, target: KaType?, paths: List<List<Int>>): List<List<Int>> =
        alignment.alignPositions(source = source, target = target, paths = paths)

    fun alignCovered(source: KaType?, target: KaType?, covered: CoveredPositions): CoveredPositions =
        alignment.alignCovered(source = source, target = target, covered = covered)

    fun alignToClassifier(source: KaType?, target: ClassId, covered: CoveredPositions): CoveredPositions =
        alignment.alignToClassifier(source = source, target = target, covered = covered)

    fun supertypeView(type: KaType?, classifier: ClassId): KaClassType? =
        alignment.supertypeView(type = type, classifier = classifier)

    fun projectCovered(input: KaType, covered: CoveredPositions, template: KaType): CoveredPositions =
        alignment.projectCovered(input = input, covered = covered, template = template)

    data class PathSearch(val paths: List<List<Int>>, val isOverflow: Boolean = false)

    // Bounded, memoized path search from `type` to `parameter`, optionally expanding star projection bounds.
    fun pathsToBounded(
        type: KaType,
        parameter: KaTypeParameterSymbol,
        limit: Int = MAX_MUTABLE_POSITIONS,
        followStars: Boolean = false,
    ): PathSearch {
        val raw = PathFinder(parameter = parameter, limit = limit, isFollowingStars = followStars)
            .find(type, emptySet())
        return PathSearch(paths = raw.take(limit), isOverflow = raw.size > limit)
    }

    @Suppress("AvoidMutableCollections", "AvoidVarsExceptWithDelegate")
    private inner class PathFinder(
        private val parameter: KaTypeParameterSymbol,
        private val limit: Int,
        private val isFollowingStars: Boolean,
    ) {
        private val memo = mutableMapOf<PathMemoKey, List<List<Int>>>()
        private val inProgress = mutableSetOf<PathMemoKey>()
        private var cycles = 0

        fun find(type: KaType, expandedStars: Set<KaTypeParameterSymbol>): List<List<Int>> {
            val unwrapped = type.unwrap()
            if (unwrapped is KaTypeParameterType) {
                return if (unwrapped.symbol == parameter) listOf(emptyList()) else emptyList()
            }
            val key = PathMemoKey(unwrapped, expandedStars)
            return memo[key] ?: compute(key)
        }

        private fun compute(key: PathMemoKey): List<List<Int>> {
            if (key in inProgress) {
                cycles++
                return emptyList()
            }
            inProgress.add(key)
            val cyclesBefore = cycles
            val result = collectPaths(key.type, key.expandedStars)
            inProgress.remove(key)
            if (cycles == cyclesBefore) memo[key] = result
            return result
        }

        private fun collectPaths(type: KaType, expandedStars: Set<KaTypeParameterSymbol>): List<List<Int>> =
            classTypesOf(type)
                .asSequence()
                .flatMap { classifier ->
                    classifier.allTypeArguments.asSequence().flatMapIndexed { index, argument ->
                        argumentSuffixes(
                            classifier = classifier,
                            index = index,
                            argument = argument,
                            expandedStars = expandedStars,
                        ).asSequence().map { listOf(index) + it }
                    }
                }
                .take(limit + 1)
                .toList()

        private fun argumentSuffixes(
            classifier: KaClassType,
            index: Int,
            argument: KaTypeProjection,
            expandedStars: Set<KaTypeParameterSymbol>,
        ): List<List<Int>> {
            val argType = argument.type
            return when {
                argType != null -> {
                    find(argType, expandedStars)
                }

                isFollowingStars && argument is KaStarTypeProjection -> {
                    starSuffixes(classifier, index, expandedStars)
                }

                else -> {
                    emptyList()
                }
            }
        }

        private fun starSuffixes(
            classifier: KaClassType,
            index: Int,
            expandedStars: Set<KaTypeParameterSymbol>,
        ): List<List<Int>> {
            val starParam = templateParameter(classifier, index)
            return if (starParam == null || starParam in expandedStars) {
                emptyList()
            } else {
                val nextStars = expandedStars + starParam
                starArgumentBounds(classifier, index)
                    .asSequence()
                    .flatMap { bound -> find(bound, nextStars).asSequence() }
                    .take(limit + 1)
                    .toList()
            }
        }
    }

    private data class PathMemoKey(val type: KaType, val expandedStars: Set<KaTypeParameterSymbol>)

    private data class StarBoundsKey(
        val exposed: KaClassType,
        val index: Int,
        val skippedParams: Set<KaTypeParameterSymbol>,
    )

    private fun KaType.expandAlias(): KaType =
        if (this is KaClassType && symbol is KaTypeAliasSymbol) with(session) { fullyExpandedType } else this

    internal fun containerTypesOf(type: KaType): List<KaClassType> = when (val expanded = type.expandAlias()) {
        is KaFlexibleType -> containerTypesOf(expanded.upperBound)
        is KaDefinitelyNotNullType -> containerTypesOf(expanded.original)
        is KaClassType -> listOf(expanded)
        is KaIntersectionType -> expanded.conjuncts.flatMap(::containerTypesOf)
        else -> emptyList()
    }

    private fun classTypesOf(type: KaType): List<KaClassType> = when (val expanded = type.unwrap().expandAlias()) {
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
        type.widenedArgumentPaths(superclass, index)

    // True when `target` contains a type-parameter or captured argument whose bounds include a mutable position
    // that `mutableArguments` does not inspect, which could cause `exposesMutable` to match the wrong slot.
    internal fun hasUninspectedMutableBound(target: KaClassType, visited: Set<KaType> = emptySet()): Boolean {
        if (target in visited) return false
        val nextVisited = visited + target
        return target.allTypeArguments.any { projection ->
            when (val arg = projection.type?.unwrap()) {
                is KaTypeParameterType, is KaCapturedType -> {
                    with(session) { arg.directSupertypes.toList() }.any { bound ->
                        isMutableCollection(bound) || mutableArguments(bound, limit = 1).isNotEmpty()
                    }
                }

                is KaClassType -> {
                    hasUninspectedMutableBound(arg, nextVisited)
                }

                else -> {
                    false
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
        skippedParams: Set<KaTypeParameterSymbol> = emptySet(),
        covered: CoveredPositions = CoveredPositions.EMPTY,
    ): List<TypePosition> = PositionCollector(
        limit = limit,
        skipPrefixes = skipPrefixes,
        skippedParams = skippedParams,
        covered = covered,
    ).collect(root)

    @Suppress("AvoidMutableCollections", "AvoidVarsExceptWithDelegate")
    private inner class PositionCollector(
        private val limit: Int,
        private val skipPrefixes: List<List<Int>>,
        private val skippedParams: Set<KaTypeParameterSymbol>,
        private val covered: CoveredPositions,
    ) {
        private val output = mutableListOf<TypePosition>()
        private var excluded = 0

        fun collect(root: KaType): List<TypePosition> {
            containerTypesOf(root).forEach { container ->
                container.positions(skippedParams).forEach { child ->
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

                (type.unwrap() as? KaTypeParameterType)?.symbol in skippedParams -> {
                    excluded++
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
            val isSkipped = skipPrefixes.any { prefix -> position.indices.startsWithPrefix(prefix) }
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
            val hasActiveSkip = skipPrefixes.any { prefix -> prefix.startsWithPrefix(position.indices) }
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
            containerTypesOf(type).forEach { container ->
                val containerAncestors = ancestors + container
                container.positions(skippedParams).forEach { child ->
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

    private fun KaClassType.positions(skippedParams: Set<KaTypeParameterSymbol> = emptySet()): List<TypePosition> =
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
                val bounds = projection.type?.let(::listOf) ?: starArgumentBounds(this, index, skippedParams)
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

    private fun aliasExpandedPaths(
        alias: KaTypeAliasSymbol,
        index: Int,
        followStars: Boolean = false,
    ): List<List<Int>> = alias.typeParameters.getOrNull(index)
        ?.let { pathsToBounded(alias.expandedType, it, followStars = followStars).paths }
        .orEmpty()

    internal fun exposesMutable(written: KaType, exposed: KaType, path: List<Int>): Boolean =
        exposesMutable(written = written, exposed = exposed, path = path, visited = emptySet())

    private fun exposesMutable(
        written: KaType,
        exposed: KaType,
        path: List<Int>,
        visited: Set<ExposureState>,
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
            val isExposed = hasMutableBound || classTypesOf(written).any { source ->
                classTypesOf(exposed).any { target ->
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
        skippedParams: Set<KaTypeParameterSymbol> = emptySet(),
    ): List<KaType> = starBoundsCache.getOrPut(StarBoundsKey(exposed, index, skippedParams)) {
        computeStarArgumentBounds(exposed, index, skippedParams)
    }

    private fun computeStarArgumentBounds(
        exposed: KaClassType,
        index: Int,
        skippedParams: Set<KaTypeParameterSymbol>,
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
        val parameter = template?.argumentType(index) as? KaTypeParameterType
        val supertype = parameter?.let { template.supertypeWithClassifier(superclass) }
        return if (parameter == null || supertype == null) {
            emptyList()
        } else {
            pathsToBounded(supertype, parameter.symbol, followStars = false).paths
        }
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
                classTypesOf(written).any { source ->
                    classTypesOf(template).any { target ->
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
            val instantiatedArgument = instantiated?.let(::classTypesOf).orEmpty().firstNotNullOfOrNull { type ->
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
        allSupertypes.flatMap(::classTypesOf).firstOrNull { it.classId == classId }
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
