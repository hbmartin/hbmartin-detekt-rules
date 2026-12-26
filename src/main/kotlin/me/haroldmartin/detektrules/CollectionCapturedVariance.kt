@file:OptIn(KaExperimentalApi::class)
@file:Suppress("TooManyFunctions")

package me.haroldmartin.detektrules

import org.jetbrains.kotlin.analysis.api.KaExperimentalApi
import org.jetbrains.kotlin.analysis.api.types.KaCapturedType
import org.jetbrains.kotlin.analysis.api.types.KaClassType
import org.jetbrains.kotlin.analysis.api.types.KaFunctionType
import org.jetbrains.kotlin.analysis.api.types.KaIntersectionType
import org.jetbrains.kotlin.analysis.api.types.KaStarTypeProjection
import org.jetbrains.kotlin.analysis.api.types.KaType
import org.jetbrains.kotlin.analysis.api.types.KaTypeArgumentWithVariance
import org.jetbrains.kotlin.analysis.api.types.KaTypeParameterType
import org.jetbrains.kotlin.analysis.api.types.KaTypeProjection
import org.jetbrains.kotlin.types.Variance

// Approximation polarity and bound-selection rules for contravariant (`in X`) and captured contravariant
// (`Captured(in X)`) arguments during type alignment and type-parameter projection.
internal class CollectionCapturedVariance(private val types: CollectionTypes) {
    enum class CapturedCoord { NONE, LOWER_MUTABLE_ROOT, LOWER_OPAQUE, UPPER, DROPPED }

    data class ActualStep(val owner: KaClassType, val projection: KaTypeProjection)

    data class ExpandedUpper(val bounds: List<KaType>, val expanded: Set<KaCapturedType>)

    data class CapturedWalkEnd(
        val type: KaType?,
        val inputPolarity: Variance,
        val targetPolarity: Variance,
        val isBlocked: Boolean,
        val isMutableRoot: Boolean,
    )

    fun matchesCoord(coord: CapturedCoord, isTargetLower: Boolean): Boolean = when (coord) {
        CapturedCoord.NONE -> true
        CapturedCoord.LOWER_MUTABLE_ROOT, CapturedCoord.LOWER_OPAQUE -> isTargetLower
        CapturedCoord.UPPER -> !isTargetLower
        CapturedCoord.DROPPED -> false
    }

    fun isSuffixCapturedSafe(
        actual: KaType?,
        suffix: List<Int>,
        inputPolarity: Variance,
        targetPolarity: Variance,
    ): Boolean = if (actual == null || suffix.isEmpty() || inputPolarity == targetPolarity) {
        true
    } else {
        val end = walkCapturedPath(
            actual = actual,
            path = suffix,
            inputPolarity = inputPolarity,
            targetPolarity = targetPolarity,
        )
        !end.isBlocked || end.isMutableRoot
    }

    // Walks `actual` along `path` under `inputPolarity` and `targetPolarity`, stopping if a nested `Captured(in X)`
    // is reached while the two polarities disagree (meaning its lower/upper bound selection flips in `template`).
    @Suppress("AvoidVarsExceptWithDelegate")
    fun walkCapturedPath(
        actual: KaType,
        path: List<Int>,
        inputPolarity: Variance,
        targetPolarity: Variance,
    ): CapturedWalkEnd {
        var current: KaType? = actual
        var inPol = inputPolarity
        var tgtPol = targetPolarity
        var isBlocked = false
        var isMutableRoot = false
        var step = 0
        var isActive = inPol != tgtPol
        while (step < path.size && isActive) {
            val index = path[step]
            val container = current?.let { types.expand(it.unwrap()) as? KaClassType }
            val projection = container?.run { allTypeArguments.getOrNull(index) }
            if (container == null || projection == null || projection is KaStarTypeProjection) {
                current = null
                isActive = false
            } else if (projection.isCapturedContravariant()) {
                isBlocked = true
                isMutableRoot = step == path.lastIndex &&
                    slotKeepsCapturedLower(owner = container, index = index, polarity = inPol) &&
                    projection.type?.let { types.isMutableCollection(contravariantCapturedLower(it)) } == true
                isActive = false
            } else {
                val variance = stepVariance(container, index)
                inPol = advancePolarity(outer = inPol, step = variance)
                tgtPol = advancePolarity(outer = tgtPol, step = variance)
                current = projection.type
                isActive = current != null && inPol != tgtPol
            }
            step++
        }
        return CapturedWalkEnd(
            type = current,
            inputPolarity = inPol,
            targetPolarity = tgtPol,
            isBlocked = isBlocked,
            isMutableRoot = isMutableRoot,
        )
    }

    // An `in` already declared on the parameter (such as `Cell<in T>`) binds `T` directly instead of capturing.
    fun stepInProjection(
        current: CapturedCoord,
        declaredArg: KaTypeProjection?,
        actualStep: ActualStep?,
        index: Int,
        inputPolarity: Variance,
    ): CapturedCoord {
        val actualArg = actualStep?.projection
        val argType = actualArg?.type
        val captured = (argType?.unwrap() as? KaCapturedType)?.takeIf { it.projection.isContravariant }
        val isUseSiteIn = captured == null &&
            actualArg?.isContravariant == true &&
            declaredArg?.isContravariant != true
        return when {
            captured != null -> {
                stepCapturedArg(
                    current = current,
                    captured = captured,
                    actualOwner = actualStep.owner,
                    index = index,
                    inputPolarity = inputPolarity,
                )
            }

            isUseSiteIn -> {
                val isMutable = argType?.let { types.isMutableCollection(contravariantCapturedLower(it)) } == true
                stepLowerCoord(current = current, isMutableRoot = isMutable)
            }

            current == CapturedCoord.LOWER_MUTABLE_ROOT -> {
                CapturedCoord.LOWER_OPAQUE
            }

            else -> {
                current
            }
        }
    }

    private fun stepCapturedArg(
        current: CapturedCoord,
        captured: KaCapturedType,
        actualOwner: KaClassType?,
        index: Int,
        inputPolarity: Variance,
    ): CapturedCoord {
        val isLower = actualOwner == null || slotKeepsCapturedLower(actualOwner, index, inputPolarity)
        return when {
            current != CapturedCoord.NONE -> CapturedCoord.DROPPED
            !isLower -> CapturedCoord.UPPER
            types.isMutableCollection(contravariantCapturedLower(captured)) -> CapturedCoord.LOWER_MUTABLE_ROOT
            else -> CapturedCoord.LOWER_OPAQUE
        }
    }

    private fun stepLowerCoord(current: CapturedCoord, isMutableRoot: Boolean): CapturedCoord = when {
        current != CapturedCoord.NONE -> CapturedCoord.DROPPED
        isMutableRoot -> CapturedCoord.LOWER_MUTABLE_ROOT
        else -> CapturedCoord.LOWER_OPAQUE
    }

    // When `input` is a bare type parameter whose `actual` is already `Captured(in X)` (such as a direct `v: S`
    // argument or SAM slot), `actual` only keeps `X`'s coordinates at positions of `template` keeping the lower bound.
    fun stepTopLevelCaptured(current: CapturedCoord, actual: KaType?): CapturedCoord {
        val captured = actual?.unwrap() as? KaCapturedType
        val lower = captured?.run { projection.takeIf { it.isContravariant }?.type }
        return when {
            current != CapturedCoord.NONE -> current
            lower == null -> CapturedCoord.NONE
            types.isMutableCollection(contravariantCapturedLower(lower)) -> CapturedCoord.LOWER_MUTABLE_ROOT
            else -> CapturedCoord.LOWER_OPAQUE
        }
    }

    // True when a `Captured(in X)` placed directly at `(owner, index)` under outer approximation `polarity` keeps its
    // lower bound `X` rather than approximating to its upper bound or collapsing to `Nothing`.
    fun slotKeepsCapturedLower(owner: KaClassType, index: Int, polarity: Variance): Boolean {
        val projection = owner.allTypeArguments.getOrNull(index)
        if (projection is KaStarTypeProjection) return false
        val step = stepVariance(owner, index)
        return when (polarity) {
            Variance.OUT_VARIANCE -> step != Variance.OUT_VARIANCE
            Variance.IN_VARIANCE -> step == Variance.OUT_VARIANCE
            Variance.INVARIANT -> false
        }
    }

    // Advances approximation polarity across one argument step:
    // - `OUT_VARIANCE`: supertype approximation (invariant args approximate as `out super(T)`, staying `OUT`).
    // - `IN_VARIANCE`: subtype approximation (invariant args containing captures collapse to `Nothing`, tracked here
    //   as `INVARIANT`).
    fun advancePolarity(outer: Variance, step: Variance): Variance = when (outer) {
        Variance.OUT_VARIANCE -> {
            if (step == Variance.IN_VARIANCE) Variance.IN_VARIANCE else Variance.OUT_VARIANCE
        }

        Variance.IN_VARIANCE -> {
            when (step) {
                Variance.OUT_VARIANCE -> Variance.IN_VARIANCE
                Variance.IN_VARIANCE -> Variance.OUT_VARIANCE
                Variance.INVARIANT -> Variance.INVARIANT
            }
        }

        Variance.INVARIANT -> {
            Variance.INVARIANT
        }
    }

    // True when a `Captured(in X)` at `base` in `template` (starting at `initialPolarity`) keeps its lower bound `X`
    // under Kotlin type approximation (`Cell<S>` -> `Cell<in X>`, `Cell<Cell<S>>` -> `Cell<out Cell<in X>>`,
    // `(Box<S>) -> Unit` -> `(Box<X>) -> Unit`, while `Cell<Box<S>>`, `((S) -> Unit) -> Unit`, and `(Cell<S>) -> Unit`
    // do not).
    @Suppress("AvoidVarsExceptWithDelegate")
    fun pathKeepsCapturedLower(
        template: KaType,
        base: List<Int>,
        initialPolarity: Variance = Variance.OUT_VARIANCE,
    ): Boolean {
        val lastIndex = base.lastOrNull() ?: return initialPolarity == Variance.IN_VARIANCE
        var current: KaType? = template
        var polarity = initialPolarity
        var step = 0
        while (step < base.lastIndex && current != null) {
            val container = types.expand(current.unwrap()) as? KaClassType
            val index = base[step]
            val projection = container?.run { allTypeArguments.getOrNull(index) }
            if (container == null || projection == null || projection is KaStarTypeProjection) {
                current = null
            } else {
                polarity = advancePolarity(outer = polarity, step = stepVariance(container, index))
                current = container.argumentType(index)
            }
            step++
        }
        val lastOwner = current?.let { types.expand(it.unwrap()) as? KaClassType }
        return lastOwner != null && slotKeepsCapturedLower(owner = lastOwner, index = lastIndex, polarity = polarity)
    }

    // Effective approximation polarity strictly inside the type reached at `base` in `template`.
    @Suppress("AvoidVarsExceptWithDelegate")
    fun pathPolarity(template: KaType, base: List<Int>, initialPolarity: Variance = Variance.OUT_VARIANCE): Variance {
        var current: KaType? = template
        var polarity = initialPolarity
        for (index in base) {
            val container = current?.let { types.expand(it.unwrap()) as? KaClassType } ?: break
            polarity = advancePolarity(outer = polarity, step = stepVariance(container, index))
            current = container.argumentType(index)
        }
        return polarity
    }

    fun stepVariance(container: KaClassType, index: Int): Variance {
        if (container is KaFunctionType) {
            return if (index == container.typeArguments.lastIndex) Variance.OUT_VARIANCE else Variance.IN_VARIANCE
        }
        val decl = types.templateParameter(container, index)?.variance ?: Variance.INVARIANT
        val use = (container.allTypeArguments.getOrNull(index) as? KaTypeArgumentWithVariance)?.variance
            ?: Variance.INVARIANT
        return when {
            use == Variance.INVARIANT -> decl
            decl == Variance.INVARIANT || decl == use -> use
            else -> Variance.INVARIANT
        }
    }

    // A `Captured(in X)` stands for an argument that `X` only bounds from below. Where a slot or position keeps the
    // lower bound, coordinates follow `X`; where a step reads the upper bound, alignment either drops nested coverage
    // (`isContravariantToCovariant`, `isWidenedInToOut`) or expands the capture's upper bounds.
    tailrec fun contravariantCapturedLower(type: KaType): KaType {
        val captured = type.unwrap() as? KaCapturedType
        val lower = captured?.run { projection.takeIf { it.isContravariant }?.type }
        return if (lower == null || lower == type) type else contravariantCapturedLower(lower)
    }

    fun contravariantCapturedUpper(type: KaType): List<KaType> = expandContravariantUpper(type).bounds

    // Recursively expands chained `Captured(in X)` upper bounds (such as `<A : Pair2<...>, B : A>`) and flattens any
    // intersection bounds reached along the chain so callers never receive an intermediate capture that would be
    // unwrapped back to its lower bound.
    fun expandContravariantUpper(type: KaType): ExpandedUpper {
        val captured = type.unwrap() as? KaCapturedType
        return if (captured?.run { projection.isContravariant } == true) {
            expandCapturedUpper(type = type, visited = emptySet())
        } else {
            ExpandedUpper(bounds = listOf(type), expanded = emptySet())
        }
    }

    private fun expandCapturedUpper(type: KaType, visited: Set<KaCapturedType>): ExpandedUpper =
        when (val unwrapped = type.unwrap()) {
            is KaCapturedType -> {
                if (unwrapped in visited || visited.size >= MAX_COVERAGE_PATHS) {
                    ExpandedUpper(bounds = emptyList(), expanded = visited)
                } else {
                    val supertypes = with(types.session) { unwrapped.directSupertypes.toList() }
                    combineExpandedUpper(candidates = supertypes, visited = visited + unwrapped)
                }
            }

            is KaIntersectionType -> {
                combineExpandedUpper(candidates = unwrapped.conjuncts, visited = visited)
            }

            else -> {
                ExpandedUpper(bounds = listOf(type), expanded = visited)
            }
        }

    private fun combineExpandedUpper(candidates: List<KaType>, visited: Set<KaCapturedType>): ExpandedUpper {
        val combined = candidates.fold(ExpandedUpper(bounds = emptyList(), expanded = visited)) { acc, next ->
            val part = expandCapturedUpper(type = next, visited = acc.expanded)
            ExpandedUpper(bounds = acc.bounds + part.bounds, expanded = part.expanded)
        }
        return combined.copy(bounds = combined.bounds.distinct())
    }

    fun alignedArgumentBounds(owner: KaClassType, index: Int, polarity: Variance): List<KaType> = alignedCapturedBounds(
        bounds = types.projectionBounds(owner, index),
        keepsLower = slotKeepsCapturedLower(owner, index, polarity),
    )

    fun alignedCapturedBounds(bounds: List<KaType>, keepsLower: Boolean): List<KaType> = if (keepsLower) {
        bounds.map(::contravariantCapturedLower)
    } else {
        bounds.flatMap(::contravariantCapturedUpper)
    }

    fun expandedCapturedFor(bounds: List<KaType>, keepsLower: Boolean): Set<KaCapturedType> = if (keepsLower) {
        emptySet()
    } else {
        bounds.flatMap { expandContravariantUpper(it).expanded }.toSet()
    }

    // True when the argument at `index` is a captured `in X` or a non-redundant use-site `in X`. A plain `in X` on a
    // parameter declared `in` (`Sink<in X>`) does not introduce a projection during structural matching, unless `X`
    // itself is already a captured `in` projection from an enclosing type.
    fun isProjectedIn(owner: KaClassType, index: Int): Boolean {
        val projection = owner.allTypeArguments.getOrNull(index) ?: return false
        val isUseSiteIn = projection.isContravariant &&
            types.templateParameter(owner, index)?.variance != Variance.IN_VARIANCE
        return projection.isCapturedContravariant() || isUseSiteIn
    }

    // Concrete `in Y` is already denotable and keeps `Y`'s coordinates at any polarity; a captured `in Y` only keeps
    // `Y` when the target slot keeps the lower bound under `polarity`.
    fun keepsTargetLowerBound(target: KaClassType, targetIndex: Int, polarity: Variance): Boolean {
        val projection = target.allTypeArguments.getOrNull(targetIndex) ?: return false
        return when {
            projection.isCapturedContravariant() -> slotKeepsCapturedLower(target, targetIndex, polarity)
            projection.isContravariant -> true
            else -> false
        }
    }

    // True when `source` has a contravariant (`in` / lower-bound captured `in`) argument at `sourceIndex` aligning
    // into a target slot that switches away from its lower bound (star projection, covariant slot at `OUT`,
    // `IN * IN = OUT`, or a captured source entering a slot that drops lower bounds).
    fun isContravariantToCovariant(
        source: KaClassType,
        sourceIndex: Int,
        target: KaClassType,
        targetIndex: Int,
        polarity: Variance,
    ): Boolean {
        val sourceProjection = source.allTypeArguments.getOrNull(sourceIndex)
        val isSourceIn = if (sourceProjection?.isCapturedContravariant() == true) {
            slotKeepsCapturedLower(source, sourceIndex, polarity)
        } else {
            isProjectedIn(source, sourceIndex)
        }
        val targetProjection = target.allTypeArguments.getOrNull(targetIndex)
        val isTargetKeptIn = keepsTargetLowerBound(target, targetIndex, polarity)
        val step = stepVariance(target, targetIndex)
        val isCovariantStep = step == polarity && polarity != Variance.INVARIANT
        val isCapturedDrop = sourceProjection?.isCapturedContravariant() == true &&
            !slotKeepsCapturedLower(target, targetIndex, polarity)
        val isTargetUpper = targetProjection is KaStarTypeProjection || isCovariantStep || isCapturedDrop
        return isSourceIn && !isTargetKeptIn && isTargetUpper
    }

    // True when widening a contravariant (`in` / captured `in`) argument of `source` into supertype `wider` at
    // `widerPath` approximates it to its upper bound instead of keeping the contravariant projection or lower bound.
    fun isWidenedInToOut(
        source: KaClassType,
        sourceIndex: Int,
        wider: KaClassType,
        widerPath: List<Int>,
        polarity: Variance,
    ): Boolean = isProjectedIn(source, sourceIndex) &&
        widerPath.isNotEmpty() &&
        !pathKeepsCapturedLower(template = wider, base = widerPath, initialPolarity = polarity)
}

internal fun KaType.isCapturedContravariant(): Boolean =
    (unwrap() as? KaCapturedType)?.run { projection.isContravariant } == true

internal fun KaTypeProjection.isCapturedContravariant(): Boolean = type?.isCapturedContravariant() == true

internal fun CollectionTypes.alignCapturedUpperParts(
    parts: List<CollectionTypeAlignment.Part>,
    input: KaType,
    expectedInput: KaType?,
    isSpread: Boolean = false,
): CoveredPositions {
    val isBareCaptured = !isSpread &&
        expand(input.unwrap()) is KaTypeParameterType &&
        expectedInput?.isCapturedContravariant() == true
    val capturedParts = if (isBareCaptured) {
        parts.filter { !it.covered.isEmpty && it.source?.isCapturedContravariant() == true }
    } else {
        emptyList()
    }
    return if (capturedParts.isEmpty()) {
        CoveredPositions.EMPTY
    } else {
        alignParts(parts = capturedParts, target = expectedInput, keepsTargetLower = false)
    }
}
