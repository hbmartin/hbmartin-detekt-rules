package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.api.Entity
import dev.detekt.api.Finding
import dev.detekt.api.RequiresAnalysisApi
import dev.detekt.api.Rule
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.resolution.KaCompoundArrayAccessCall
import org.jetbrains.kotlin.analysis.api.resolution.successfulCallOrNull
import org.jetbrains.kotlin.analysis.api.resolution.successfulFunctionCallOrNull
import org.jetbrains.kotlin.analysis.api.resolution.successfulVariableAccessCall
import org.jetbrains.kotlin.analysis.api.resolution.symbol
import org.jetbrains.kotlin.analysis.api.symbols.KaPropertySymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaSymbolModality
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtArrayAccessExpression
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtUnaryExpression

/**
 * Reports reads from a `List`, an array, or a `CharSequence` (e.g. a `String`) at a constant index,
 * e.g. `args[0]`, since they throw `IndexOutOfBoundsException` when the collection is too short.
 * Prefer `getOrNull(index)`, or `firstOrNull()` for the first element, and handle the `null` case.
 * Indices computed at runtime, `Map` lookups, custom `get` operators, and writes are not reported,
 * nor are in-bounds indices into a string literal, a `const val`, or a local `val` or final property
 * with a default getter initialized with a constant string. Index `0` on the result of `split()` or
 * `lines()` is also exempt because these calls always return at least one element.
 *
 * <noncompliant>
 * val command = args[0]
 * val initial = name[0]
 * </noncompliant>
 *
 * <compliant>
 * val command = args.firstOrNull()
 * val option = args.getOrNull(1)
 * </compliant>
 */
class NoUncheckedIndexing(config: Config) :
    Rule(
        config,
        "Indexing a List, array, or CharSequence at a constant index throws " +
            "IndexOutOfBoundsException when it is too short. Prefer getOrNull(index) or firstOrNull() instead.",
    ),
    RequiresAnalysisApi {
    override fun visitArrayAccessExpression(expression: KtArrayAccessExpression) {
        super.visitArrayAccessExpression(expression)
        val index = analyzeWithSession(expression) { uncheckedConstantIndex(expression) } ?: return
        report(
            Finding(
                entity = Entity.from(expression),
                message = expression.suggestion(index),
            ),
        )
    }

    private fun KaSession.uncheckedConstantIndex(expression: KtArrayAccessExpression): Int? {
        val index = constantIndex(expression)
        val isUnchecked = index != null &&
            !isWritten(expression) &&
            isStdlibIndexedGet(expression) &&
            !hasInBoundsConstantString(expression, index) &&
            !(index == 0 && isOnNonEmptyResult(expression))
        return index.takeIf { isUnchecked }
    }

    // Literals, folded arithmetic, and `const val`s count as constant, but plain `val`s don't.
    private fun KaSession.constantIndex(expression: KtArrayAccessExpression): Int? =
        expression.indexExpressions.singleOrNull()?.let { KtPsiUtil.safeDeparenthesize(it).evaluate() }?.value as? Int

    // Matches the standard library `get` functions and their overrides, which excludes `Map` and custom operators.
    private fun KaSession.isStdlibIndexedGet(expression: KtArrayAccessExpression): Boolean {
        val function = expression.resolveToCall()?.successfulFunctionCallOrNull()?.symbol ?: return false
        return matchesOrOverrides(function, INDEXED_GET_FQ_NAMES)
    }

    private fun KaSession.hasInBoundsConstantString(expression: KtArrayAccessExpression, index: Int): Boolean {
        val receiver = KtPsiUtil.safeDeparenthesize(expression.arrayExpression ?: return false)
        val value = receiver.evaluate()?.value as? String ?: stableConstantValValue(receiver)
        return value != null && index in value.indices
    }

    // A plain `val` holds its initializer unless a custom getter or an override replaces it, so it counts when it
    // is local or a final property with the default getter, and its initializer is a literal or `const val`. A val
    // copied from another plain val doesn't count, since that one could have a getter.
    private fun KaSession.stableConstantValValue(receiver: KtExpression): String? {
        val reference = (receiver as? KtQualifiedExpression)?.selectorExpression ?: receiver
        val variable = (reference as? KtNameReferenceExpression)
            ?.resolveToCall()
            ?.run { successfulVariableAccessCall()?.symbol }
            ?.takeIf { it.isVal }
        val isStable = if (variable is KaPropertySymbol) {
            variable.modality == KaSymbolModality.FINAL && variable.getter?.isNotDefault != true
        } else {
            variable != null
        }
        val initializer = (variable?.psi as? KtProperty)?.initializer?.takeIf { isStable }
        return initializer?.let(KtPsiUtil::safeDeparenthesize)?.evaluate()?.value as? String
    }

    private fun KaSession.isOnNonEmptyResult(expression: KtArrayAccessExpression): Boolean {
        val array = expression.arrayExpression?.let(KtPsiUtil::safeDeparenthesize)
        val call = (array as? KtQualifiedExpression)?.selectorExpression ?: array
        val function = call?.resolveToCall()?.successfulFunctionCallOrNull()?.symbol
        return function?.fqNameString in NON_EMPTY_RESULT_FQ_NAMES
    }
}

// Assignments and increments write through `set` rather than read through `get`, and so do augmented assignments,
// unless an `*Assign` operator such as `MutableList.plusAssign` mutates the element that `get` read.
private fun KaSession.isWritten(expression: KtArrayAccessExpression): Boolean {
    val access = generateSequence<KtExpression>(expression) { value ->
        value.outerValueWrapper()?.takeUnless { it is KtQualifiedExpression }
    }.lastOrNull() ?: expression
    return when (val parent = access.parent) {
        is KtBinaryExpression -> parent.left == access && isElementAssignment(parent)
        is KtUnaryExpression -> parent.operationToken in INCREMENTS
        else -> false
    }
}

private fun KaSession.isElementAssignment(assignment: KtBinaryExpression): Boolean = when (assignment.operationToken) {
    KtTokens.EQ -> true
    in KtTokens.AUGMENTED_ASSIGNMENTS -> isCompoundArrayAccess(assignment)
    else -> false
}

private fun KaSession.isCompoundArrayAccess(assignment: KtBinaryExpression): Boolean =
    assignment.resolveToCall()?.successfulCallOrNull<KaCompoundArrayAccessCall>() != null

private val INCREMENTS = setOf(KtTokens.PLUSPLUS, KtTokens.MINUSMINUS)

private val INDEXED_GET_FQ_NAMES = setOf(
    "kotlin.collections.List.get",
    "kotlin.CharSequence.get",
    "kotlin.Array.get",
    "kotlin.BooleanArray.get",
    "kotlin.ByteArray.get",
    "kotlin.CharArray.get",
    "kotlin.DoubleArray.get",
    "kotlin.FloatArray.get",
    "kotlin.IntArray.get",
    "kotlin.LongArray.get",
    "kotlin.ShortArray.get",
    "kotlin.UByteArray.get",
    "kotlin.UShortArray.get",
    "kotlin.UIntArray.get",
    "kotlin.ULongArray.get",
)

// Functions whose result always has at least one element.
private val NON_EMPTY_RESULT_FQ_NAMES = setOf(
    "kotlin.text.split",
    "kotlin.text.Regex.split",
    "kotlin.text.lines",
)

private fun KtArrayAccessExpression.suggestion(index: Int): String {
    val indexText = indexExpressions.singleOrNull()?.text ?: index.toString()
    return when {
        index < 0 -> "Index $indexText is always out of bounds in `$text`, did you mean .lastOrNull()?"
        index == 0 -> "Use .firstOrNull() or .getOrNull(0) instead of [0] in `$text`"
        else -> "Use .getOrNull($indexText) instead of [$indexText] in `$text`"
    }
}
