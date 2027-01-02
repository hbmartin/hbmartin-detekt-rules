package me.haroldmartin.detektrules

import org.jetbrains.kotlin.analysis.api.KaExperimentalApi
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.contracts.description.KaContractCallsInPlaceContractEffectDeclaration
import org.jetbrains.kotlin.analysis.api.resolution.KaFunctionCall
import org.jetbrains.kotlin.analysis.api.resolution.symbol
import org.jetbrains.kotlin.analysis.api.symbols.KaFunctionSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaNamedFunctionSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaValueParameterSymbol
import org.jetbrains.kotlin.analysis.api.types.KaFunctionType
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtContainerNode
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtIfExpression
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtWhenEntry
import org.jetbrains.kotlin.psi.KtWhenExpression

// A branch of an `if`, a `when`, or an elvis is judged as the whole. Ordinary inline function parameters cannot
// escape, but a crossinline callback can be saved for later even by a function that returns a number.
internal fun KaSession.isCalledInPlace(expression: KtExpression): Boolean =
    runsCallback(expression, CallbackRequirement.EAGER)

// Compose warns about possible eager reads even when the helper can dispatch to another implementation.
internal fun KaSession.mayCallInPlace(expression: KtExpression): Boolean =
    runsCallback(expression, CallbackRequirement.POSSIBLY_EAGER)

// A callback can run eagerly and still be saved for later. Collection freshness requires that it cannot escape.
internal fun KaSession.isConfinedCallback(expression: KtExpression): Boolean =
    runsCallback(expression, CallbackRequirement.CONFINED)

internal enum class CallbackRequirement { EAGER, POSSIBLY_EAGER, CONFINED }

private fun KaSession.runsCallback(expression: KtExpression, requirement: CallbackRequirement): Boolean {
    val outer = expression.outermostResult
    val (call, argument) = outer.argumentCall() ?: return isCalledWhereWritten(outer)
    val resolved = resolvedFunctionCall(call)
    val parameter = resolved?.valueArgumentMapping?.get(argument.getArgumentExpression())?.symbol
    return resolved != null && parameter != null &&
        runsInCall(call = call, resolved = resolved, parameter = parameter, requirement = requirement)
}

private fun KaSession.runsInCall(
    call: KtCallExpression,
    resolved: KaFunctionCall<*>,
    parameter: KaValueParameterSymbol,
    requirement: CallbackRequirement,
): Boolean {
    val callee = resolved.symbol
    val isInline = (callee as? KaNamedFunctionSymbol)?.isInline == true && !parameter.isNoinline &&
        !parameter.isCrossinline && parameter.returnType.fullyExpandedType is KaFunctionType
    return isInline || callsInPlace(callee, parameter) || runsAtOnce(callee, parameter) ||
        comparatorRunsInCall(call, parameter, callee) || directlyInvokesParameter(resolved, parameter, requirement)
}

// `contract { callsInPlace(block) }` promises that the function calls `block` before it returns and never after. A
// class that inherits the function from a generic class has parameters of its own for it, as `StringRunner` has for
// `fun <R> execute(block: (X) -> R)` of `Runner<X>`. The contract names the parameter of the declaration, so that
// one is looked up by its position.
@OptIn(KaExperimentalApi::class)
private fun KaSession.callsInPlace(callee: KaFunctionSymbol, parameter: KaValueParameterSymbol): Boolean {
    val declared = callee.fakeOverrideOriginal as? KaNamedFunctionSymbol
    val named = declared?.run { valueParameters.getOrNull(callee.valueParameters.indexOf(parameter)) }
    val effects = declared?.contractEffects.orEmpty()
        .filterIsInstance<KaContractCallsInPlaceContractEffectDeclaration>()
    return named != null && effects.any { it.valueParameterReference.symbol == named }
}

// `{ query }()`, `(::Shown)()`, or `(::Shown).invoke()`. An extension named `invoke` need not call its receiver,
// however the call is written.
private fun KaSession.isCalledWhereWritten(function: KtExpression): Boolean {
    val direct = (function.parent as? KtCallExpression)?.takeIf { it.calleeExpression == function }
    val qualified = (function.parent as? KtQualifiedExpression)?.takeIf { it.receiverExpression == function }
    val call = direct ?: qualified?.selectorExpression as? KtCallExpression
    return call != null && isMemberInvoke(call)
}

private fun KaSession.isMemberInvoke(call: KtCallExpression): Boolean {
    val called = resolvedFunctionCall(call)?.symbol as? KaNamedFunctionSymbol
    return called?.run { name.asString() == INVOKE && !isExtension } == true
}

// The largest expression that has this one as its value: around parentheses and the like, and around the `if`, the
// `when`, or the elvis that this one is a branch of.
internal val KtExpression.outermostResult: KtExpression
    get() = generateSequence(this) { it.outerValueWrapper() ?: it.enclosingBranching() }.lastOrNull() ?: this

private fun KtExpression.enclosingBranching(): KtExpression? = when (val enclosing = parent) {
    is KtContainerNode -> (enclosing.parent as? KtIfExpression)?.takeIf { it.then == this || it.`else` == this }
    is KtWhenEntry -> enclosing.parent as? KtWhenExpression
    is KtBlockExpression -> enclosing.takeIf { it.statements.lastOrNull() == this }
    is KtBinaryExpression -> enclosing.takeIf { it.operationToken == KtTokens.ELVIS }
    else -> null
}

private const val INVOKE = "invoke"

internal val ARRAY_FQ_NAMES = setOf(
    "kotlin.Array",
    "kotlin.BooleanArray",
    "kotlin.ByteArray",
    "kotlin.CharArray",
    "kotlin.DoubleArray",
    "kotlin.FloatArray",
    "kotlin.IntArray",
    "kotlin.LongArray",
    "kotlin.ShortArray",
    "kotlin.UByteArray",
    "kotlin.UIntArray",
    "kotlin.ULongArray",
    "kotlin.UShortArray",
)
