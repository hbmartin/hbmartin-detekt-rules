package me.haroldmartin.detektrules

import org.jetbrains.kotlin.analysis.api.KaIdeApi
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.components.KaWhenMissingCase
import org.jetbrains.kotlin.analysis.api.symbols.KaClassKind
import org.jetbrains.kotlin.analysis.api.symbols.KaClassSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaNamedClassSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaSymbolModality
import org.jetbrains.kotlin.analysis.api.symbols.KaSymbolOrigin
import org.jetbrains.kotlin.analysis.api.types.KaCapturedType
import org.jetbrains.kotlin.analysis.api.types.KaDefinitelyNotNullType
import org.jetbrains.kotlin.analysis.api.types.KaIntersectionType
import org.jetbrains.kotlin.analysis.api.types.KaType
import org.jetbrains.kotlin.analysis.api.types.KaTypeParameterType
import org.jetbrains.kotlin.name.StandardClassIds
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtWhenCondition
import org.jetbrains.kotlin.psi.KtWhenConditionIsPattern
import org.jetbrains.kotlin.psi.KtWhenExpression

// A `when` runs one of its branches every time when it has an `else`. One over a `Boolean`, an enum, or a sealed type
// does too, since it does not compile unless its branches cover every value. The compiler asks for that cover by the
// type that the subject has where the `when` stands. A smart cast to an enum or a sealed type brings the demand, as
// in `if (mode != null) when (mode) { }`, and one from a sealed type to an open class lifts it. A subject variable
// that names no type, as in `when (val found = find()) { }`, has the type of its value. A value from Java can be
// null without the compiler asking for a branch for that, but since Kotlin 2.0 the `when` then throws, so the block
// does not go on without a branch having run. A `when` without branches runs none.
// A subject of more than one type, as after `if (target is Marker)` or with `where T : Marker, T : Target`, does not
// always bring the demand, so there the branches have to cover one of its types by themselves.
internal fun KaSession.alwaysRunsBranch(expression: KtWhenExpression): Boolean = expression.entries.isNotEmpty() &&
    (expression.elseExpression != null || coversSubject(expression))

@OptIn(KaIdeApi::class)
private fun KaSession.coversSubject(expression: KtWhenExpression): Boolean {
    val subject = subjectTypeOf(expression)?.lowerBoundIfFlexible() ?: return false
    val missing by lazy(LazyThreadSafetyMode.NONE) { expression.computeMissingCases() }
    return anyCoverableClass(subject) { symbol, bound ->
        when {
            missing.isEmpty() -> true
            missing.any { isCaseOf(it, symbol) } -> false
            bound == Bound.UNCHECKED -> coversSealedType(expression, subject, symbol)
            else -> true
        }
    }
}

private fun KaSession.subjectTypeOf(expression: KtWhenExpression): KaType? {
    val variable = expression.subjectVariable
    val value = variable?.initializer.takeIf { variable?.typeReference == null }
    val subject = if (variable == null) expression.subjectExpression else value
    return subject?.let { effectiveTypeOf(it) } ?: variable?.returnType
}

// Whether a value that the branches leave out can be one of the class. `UnknownCase` stands for the values of a type
// that no list of branches can cover, such as an interface next to the sealed type. For a projected value the
// compiler can give only `UnknownCase`, so a bound that it does not enforce needs a separate check of the branches.
@OptIn(KaIdeApi::class)
private fun KaSession.isCaseOf(missing: KaWhenMissingCase, covered: KaClassSymbol): Boolean = when (missing) {
    is KaWhenMissingCase.TypeCase -> {
        val left = findClass(missing.classId)
        left == covered || left?.isSubClassOf(covered) == true
    }

    is KaWhenMissingCase.EnumEntryCase -> {
        missing.callableId.classId == covered.classId
    }

    is KaWhenMissingCase.BooleanCase -> {
        covered.classId == StandardClassIds.Boolean
    }

    is KaWhenMissingCase.UnknownCase -> {
        false
    }

    is KaWhenMissingCase.NullCase, is KaWhenMissingCase.ExpectTypeCase -> {
        true
    }
}

private enum class Bound { ORDINARY, PROJECTED, UNCHECKED }

// Use upper bounds for reads, including for `in` projections where the type argument is a lower bound.
private fun KaSession.anyCoverableClass(
    type: KaType,
    bound: Bound = Bound.ORDINARY,
    depth: Int = 0,
    matches: (KaClassSymbol, Bound) -> Boolean,
): Boolean {
    if (depth >= MAX_TYPE_DEPTH) return false
    val expanded = type.lowerBoundIfFlexible().fullyExpandedType
    val bounds = when (expanded) {
        is KaCapturedType -> expanded.directSupertypes.toList()
        is KaTypeParameterType -> expanded.symbol.upperBounds
        is KaDefinitelyNotNullType -> listOf(expanded.original)
        is KaIntersectionType -> expanded.conjuncts
        else -> null
    }
    return if (bounds == null) {
        val symbol = expanded.expandedSymbol
        symbol != null && symbol.isCoverable && matches(symbol, bound)
    } else {
        bounds.withIndex().any { (index, upper) ->
            anyCoverableClass(
                type = upper,
                bound = bound.forUpperBound(expanded, upper, index),
                depth = depth + 1,
                matches = matches,
            )
        }
    }
}

// For `Holder<out T>` the compiler judges by the first bound on T. For a star the bounds are on the capture
// itself. A smart cast such as `h.value is OpenItem` can leave the capture alongside `OpenItem` in an intersection.
// That capture no longer guarantees a branch will run. Other conjuncts keep their own evidence.
private fun Bound.forUpperBound(type: KaType, upper: KaType, index: Int): Bound = when {
    this == Bound.UNCHECKED -> Bound.UNCHECKED
    type is KaIntersectionType && upper is KaCapturedType -> Bound.UNCHECKED
    type is KaCapturedType || this == Bound.PROJECTED -> if (index == 0) Bound.PROJECTED else Bound.UNCHECKED
    else -> Bound.ORDINARY
}

private val KaClassSymbol.isCoverable: Boolean
    get() = classKind == KaClassKind.ENUM_CLASS || modality == KaSymbolModality.SEALED ||
        classId == StandardClassIds.Boolean

// The Analysis API can omit inheritors outside the analyzed sources. Only use this proof for a local, nonempty
// hierarchy. A guard can fail, and `is Special` does not cover its open parent `OpenItem`.
private fun KaSession.coversSealedType(expression: KtWhenExpression, subject: KaType, symbol: KaClassSymbol): Boolean {
    if (symbol !is KaNamedClassSymbol || symbol.modality != KaSymbolModality.SEALED || !isSourceClass(symbol)) {
        return false
    }
    val children = symbol.sealedClassInheritors
    val conditions = expression.entries.filter { it.guard == null }.flatMap { it.conditions.asList() }
    val hasNull = conditions.any { it.plainExpression?.let(KtPsiUtil::isNullConstant) == true }
    val covered = conditions.mapNotNull { coveredClass(it) }.toSet()
    val areCovered = children.isNotEmpty() && children.all { isSourceClass(it) && it in covered }
    return areCovered && (!subject.isNullable || hasNull)
}

private fun KaSession.isSourceClass(symbol: KaNamedClassSymbol): Boolean =
    symbol.origin == KaSymbolOrigin.SOURCE && symbol.containingModule == useSiteModule &&
        !symbol.isExpect && !symbol.isActual

private fun KaSession.coveredClass(condition: KtWhenCondition): KaClassSymbol? =
    if (condition is KtWhenConditionIsPattern) {
        if (condition.isNegated) null else condition.typeReference?.run { type.expandedSymbol }
    } else {
        val value = condition.plainExpression?.let { valueIdentity(it) }
        (value as? ValueIdentity.Singleton)?.symbol as? KaClassSymbol
    }

private const val MAX_TYPE_DEPTH = 8
