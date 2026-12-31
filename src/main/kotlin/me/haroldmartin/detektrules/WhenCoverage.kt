package me.haroldmartin.detektrules

import org.jetbrains.kotlin.analysis.api.KaIdeApi
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.components.KaWhenMissingCase
import org.jetbrains.kotlin.analysis.api.symbols.KaClassKind
import org.jetbrains.kotlin.analysis.api.symbols.KaClassSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaSymbolModality
import org.jetbrains.kotlin.analysis.api.types.KaCapturedType
import org.jetbrains.kotlin.analysis.api.types.KaDefinitelyNotNullType
import org.jetbrains.kotlin.analysis.api.types.KaIntersectionType
import org.jetbrains.kotlin.analysis.api.types.KaType
import org.jetbrains.kotlin.analysis.api.types.KaTypeParameterType
import org.jetbrains.kotlin.name.StandardClassIds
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
    val coverable = subjectTypeOf(expression)?.let { coverableClasses(it) }.orEmpty()
    return coverable.any { covered -> expression.computeMissingCases().none { isCaseOf(it, covered) } }
}

private fun KaSession.subjectTypeOf(expression: KtWhenExpression): KaType? {
    val variable = expression.subjectVariable
    val value = variable?.initializer.takeIf { variable?.typeReference == null }
    val subject = if (variable == null) expression.subjectExpression else value
    return subject?.let { effectiveTypeOf(it) } ?: variable?.returnType
}

// Whether a value that the branches leave out can be one of the class. `UnknownCase` stands for the values of a type
// that no list of branches can cover, such as an interface next to the sealed type. The compiler gives nothing else for
// a projected value, as in `when (holder.value)` with a `Holder<out Target>`, so there the type alone decides.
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

// The enum and sealed classes, and `Boolean`, among the types that a value of this type has. A Java platform type is
// judged by its lower bound, since from Kotlin 2.0 a `when` over it throws on null.
private fun KaSession.coverableClasses(type: KaType, depth: Int = 0): List<KaClassSymbol> {
    if (depth >= MAX_TYPE_DEPTH) return emptyList()
    return when (val expanded = type.lowerBoundIfFlexible().fullyExpandedType) {
        is KaDefinitelyNotNullType -> coverableClasses(expanded.original, depth + 1)
        is KaIntersectionType -> expanded.conjuncts.flatMap { coverableClasses(it, depth + 1) }
        is KaTypeParameterType -> expanded.symbol.upperBounds.flatMap { coverableClasses(it, depth + 1) }
        is KaCapturedType -> expanded.directSupertypes.flatMap { coverableClasses(it, depth + 1) }.toList()
        else -> listOfNotNull(expanded.expandedSymbol?.takeIf { it.isCoverable })
    }
}

private val KaClassSymbol.isCoverable: Boolean
    get() = classKind == KaClassKind.ENUM_CLASS || modality == KaSymbolModality.SEALED ||
        classId == StandardClassIds.Boolean

private const val MAX_TYPE_DEPTH = 8
