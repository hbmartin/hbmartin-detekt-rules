package me.haroldmartin.detektrules

import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.symbols.KaClassKind
import org.jetbrains.kotlin.analysis.api.symbols.KaClassSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaEnumEntrySymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaFunctionSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaNamedFunctionSymbol
import org.jetbrains.kotlin.analysis.api.types.KaClassType
import org.jetbrains.kotlin.analysis.api.types.KaType
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtReturnExpression
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType

// Whether the expression has at least one element whenever it is evaluated: a call that never returns an empty result,
// a literal with elements, the entries of an enum that has some, or a read-only `val` that holds one of those.
internal fun KaSession.isKnownNonEmpty(expression: KtExpression?, depth: Int = 0): Boolean {
    val written = expression?.takeIf { depth < MAX_DEFINITION_DEPTH }?.let(KtPsiUtil::safeDeparenthesize)
    return written != null && (yieldsElements(written, depth) || holdsElements(written, depth))
}

private fun KaSession.yieldsElements(written: KtExpression, depth: Int): Boolean {
    val call = (written as? KtQualifiedExpression)?.selectorExpression ?: written
    val isNonEmptyString = (written.evaluate()?.value as? String)?.isNotEmpty() == true
    return isNonEmptyString || listsEnumEntries(written.expressionType) ||
        (call as? KtCallExpression)?.let { isNonEmptyCall(it, depth) } == true
}

// A read-only `val` keeps the elements it was given, while a mutable collection can lose them before it is read.
private fun KaSession.holdsElements(written: KtExpression, depth: Int): Boolean {
    val definition = definitionOf(written)
    val isFixed = written.expressionType?.let { hasFixedSize(it) } == true
    return definition != written && isFixed && isKnownNonEmpty(definition, depth + 1)
}

private fun KaSession.isNonEmptyCall(call: KtCallExpression, depth: Int): Boolean {
    val function = resolvedFunction(call)
    val name = function?.fqNameString
    return when {
        name in NON_EMPTY_RESULT_FQ_NAMES -> true
        name in LITERAL_FQ_NAMES -> call.valueArguments.any { !it.isSpread }
        name in IF_EMPTY_FQ_NAMES -> hasNonEmptyDefault(call, depth)
        else -> function != null && isEnumValues(function) && hasEntries(call.expressionType.elementType)
    }
}

// The result of `ifEmpty` has elements when the default that its lambda gives has them, and also when the lambda leaves
// the function without giving one. An earlier `return@ifEmpty` could give some other default, so it rules the lambda
// out.
private fun KaSession.hasNonEmptyDefault(call: KtCallExpression, depth: Int): Boolean {
    val argument = call.valueArguments.singleOrNull()?.getArgumentExpression()?.let(KtPsiUtil::safeDeparenthesize)
    val body = (argument as? KtLambdaExpression)?.bodyExpression
    val last = body?.run { statements.lastOrNull() }
    val labeledReturns = body?.collectDescendantsOfType<KtReturnExpression> { it.getTargetLabel() != null }.orEmpty()
    val returned = (last as? KtReturnExpression)?.takeIf { it in labeledReturns }?.returnedExpression
    val isLeaving = returned == null && alwaysExits(last)
    return labeledReturns.all { it == last } && (isLeaving || isKnownNonEmpty(returned ?: last, depth + 1))
}

// `EnumEntries` is sealed and only the compiler makes one, so a value of that type always lists every entry.
private fun KaSession.listsEnumEntries(type: KaType?): Boolean =
    type?.fqNameString == ENUM_ENTRIES_FQ_NAME && hasEntries(type.elementType)

// The `values()` that the compiler gives every enum class, or `enumValues<T>()`.
private fun KaSession.isEnumValues(function: KaFunctionSymbol): Boolean {
    val owner = (function as? KaNamedFunctionSymbol)
        ?.takeIf { it.isStatic && it.name.asString() == VALUES && it.valueParameters.isEmpty() }
        ?.containingDeclaration as? KaClassSymbol
    return function.fqNameString == ENUM_VALUES_FQ_NAME || owner?.classKind == KaClassKind.ENUM_CLASS
}

// An enum class can declare no entries at all. A type parameter, as in `enumValues<T>()`, names no class to look in.
private fun KaSession.hasEntries(type: KaType?): Boolean {
    val enum = type?.unwrap()?.expandedSymbol?.takeIf { it.classKind == KaClassKind.ENUM_CLASS }
    return enum?.run { staticDeclaredMemberScope.callables.any { it is KaEnumEntrySymbol } } == true
}

private val KaType?.elementType: KaType?
    get() = (this?.unwrap() as? KaClassType)?.typeArguments?.singleOrNull()?.type

private const val MAX_DEFINITION_DEPTH = 8

private const val VALUES = "values"

private const val ENUM_VALUES_FQ_NAME = "kotlin.enumValues"

private const val ENUM_ENTRIES_FQ_NAME = "kotlin.enums.EnumEntries"

// Functions whose result always has at least one element.
private val NON_EMPTY_RESULT_FQ_NAMES = setOf(
    "kotlin.text.split",
    "kotlin.text.Regex.split",
    "kotlin.text.lines",
)

// Functions that make a collection of their arguments. A spread argument can be empty, so it does not count as one.
private val LITERAL_FQ_NAMES = setOf(
    "kotlin.collections.listOf",
    "kotlin.collections.setOf",
    "kotlin.sequences.sequenceOf",
    "kotlin.arrayOf",
    "kotlin.booleanArrayOf",
    "kotlin.byteArrayOf",
    "kotlin.charArrayOf",
    "kotlin.doubleArrayOf",
    "kotlin.floatArrayOf",
    "kotlin.intArrayOf",
    "kotlin.longArrayOf",
    "kotlin.shortArrayOf",
)

private val IF_EMPTY_FQ_NAMES = setOf(
    "kotlin.collections.ifEmpty",
    "kotlin.sequences.ifEmpty",
    "kotlin.text.ifEmpty",
)
