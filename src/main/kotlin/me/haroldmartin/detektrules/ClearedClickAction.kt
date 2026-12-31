package me.haroldmartin.detektrules

import com.intellij.psi.PsiElement
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.resolution.symbol
import org.jetbrains.kotlin.analysis.api.symbols.KaClassKind
import org.jetbrains.kotlin.analysis.api.symbols.KaSymbolModality
import org.jetbrains.kotlin.analysis.api.types.KaFlexibleType
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtFunctionLiteral
import org.jetbrains.kotlin.psi.KtIfExpression
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtReturnExpression
import org.jetbrains.kotlin.psi.KtThisExpression
import org.jetbrains.kotlin.psi.KtWhenExpression
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.psi.psiUtil.getQualifiedExpressionForSelector
import org.jetbrains.kotlin.psi.psiUtil.isAncestor

// How the block of a `clearAndSetSemantics` call, the clearing function, leaves the click action that it cleared.

// What running the expression does to the click action of the clearing function's receiver: `true` when it always
// sets one, `false` when it can set one that is null, and `null` when it leaves the action as it was. Each `onClick`
// replaces the action, so the last one in a block decides, and a `return` first runs what it hands back. A call
// under a condition sets nothing when the condition does not hold.
internal fun KaSession.clickActionEffectOf(expression: KtExpression?, clearing: KtFunction): Boolean? =
    when (val plain = expression?.let { KtPsiUtil.deparenthesize(it) }) {
        is KtBlockExpression -> plain.statements.asReversed().firstNotNullOfOrNull { clickActionEffectOf(it, clearing) }
        is KtIfExpression -> combined(listOf(plain.then, plain.`else`), clearing, isExhaustive = true)
        is KtWhenExpression -> combined(plain.entries.map { it.expression }, clearing, alwaysRunsBranch(plain))
        is KtReturnExpression -> clickActionEffectOf(plain.returnedExpression, clearing)
        else -> plain?.let { effectOfOther(it, clearing) }
    }

// What branches do between them. One that can set a null action leaves it unsure. The action is set for sure only
// when every branch sets it and one of them always runs: an `if` without an `else` counts as a branch that does
// nothing, and a `when` without branches runs none. Otherwise the action stays as it was or is set, which changes
// nothing about whether there is one.
private fun KaSession.combined(branches: List<KtExpression?>, clearing: KtFunction, isExhaustive: Boolean): Boolean? {
    val effects = branches.map { clickActionEffectOf(it, clearing) }
    return when {
        false in effects -> false
        isExhaustive && effects.isNotEmpty() && effects.all { it == true } -> true
        else -> null
    }
}

// What an expression that is no block, condition, or `return` does. An `onClick` call decides by its action. An
// `onClick` inside anything else, such as `run { }`, `try`, or a loop, may not run, so it is not taken to set the
// action, but one in there that can set a null action leaves it unsure.
private fun KaSession.effectOfOther(expression: KtExpression, clearing: KtFunction): Boolean? =
    expression.valueCall()?.let { setsAction(it, clearing) }
        ?: false.takeIf { canUnsetClickAction(expression, clearing) }

// Whether an `onClick` at or inside the element can set a null action on the receiver of the clearing function.
internal fun KaSession.canUnsetClickAction(element: PsiElement, clearing: KtFunction): Boolean {
    val calls = listOfNotNull(element as? KtCallExpression) + element.collectDescendantsOfType<KtCallExpression>()
    return calls.any { setsAction(it, clearing) == false }
}

// A `when` runs one of its branches every time when it has an `else`. One over a non-platform `Boolean`, an enum, or
// a sealed type does too, since it does not compile unless its branches cover every value. The compiler asks for that
// cover by the type that the subject has where the `when` stands. A smart cast to an enum or a sealed type brings the
// demand, as in `if (mode != null) when (mode) { }`, and one from a sealed type to an open class lifts it. A subject
// variable that names no type, as in `when (val found = find()) { }`, has the type of its value.
private fun KaSession.alwaysRunsBranch(expression: KtWhenExpression): Boolean {
    val variable = expression.subjectVariable
    val value = variable?.initializer.takeIf { variable?.typeReference == null }
    val subject = if (variable == null) expression.subjectExpression else value
    val type = (subject?.expressionType?.let { effectiveTypeOf(subject, it) } ?: variable?.returnType)
        ?.takeIf { it !is KaFlexibleType }
    val isEnumOrSealed = type?.expandedSymbol
        ?.run { classKind == KaClassKind.ENUM_CLASS || modality == KaSymbolModality.SEALED } == true
    return expression.elseExpression != null || isEnumOrSealed || type?.fqNameString == BOOLEAN_FQ_NAME
}

// Whether an `onClick` call sets a click action on the receiver of the clearing function, and `null` for any other
// call. `onClick(action = null)` sets no action, and neither does an action that can be null whenever it is. A call
// on the receiver of a lambda inside the clearing function, as in `run { onClick { open() } }`, may not run, so it is
// never taken to set an action. It is taken to be able to unset one wherever that receiver can be the same one.
private fun KaSession.setsAction(call: KtCallExpression, clearing: KtFunction): Boolean? {
    val onClick = resolvedFunctionCall(call)?.takeIf { it.symbol.fqNameString == ON_CLICK_FQ_NAME }
    val owner = onClick?.let { receiverOwnerOf(call) }
    val isNeverNull = onClick?.argumentFor(ACTION_PARAMETER)?.let { isNeverNull(it) } == true
    return if (owner == clearing) isNeverNull else false.takeIf { !isNeverNull && canBringReceiverOf(clearing, owner) }
}

// Whether the receiver that `owner` brings can be the one of the clearing function. `run` and `apply` hand their
// lambda the value they are called on, and `with` the value it is given, so `run { }` and `with(this) { }` bring the
// same receiver and `with(other) { }` brings another. What any other function hands its lambda is not known, so its
// lambda is taken to be able to bring the same one.
private tailrec fun KaSession.canBringReceiverOf(clearing: KtFunction, owner: PsiElement?): Boolean {
    val isInside = owner != null && owner != clearing && clearing.isAncestor(owner)
    val scope = ((owner as? KtFunctionLiteral)?.parent as? KtLambdaExpression)?.argumentCall()?.first
    val handing = scope?.let { resolvedFunctionCall(it) }
    val name = handing?.run { symbol.fqNameString }
    val handed = when (name) {
        WITH_FQ_NAME -> handing.argumentFor(RECEIVER_PARAMETER)?.let { thisOwnerOf(it) }
        in SELF_SCOPE_FQ_NAMES -> scope?.let { receiverOwnerOf(it) }
        else -> null
    }
    return when {
        !isInside -> owner == clearing
        name == WITH_FQ_NAME || name in SELF_SCOPE_FQ_NAMES -> canBringReceiverOf(clearing, handed)
        else -> true
    }
}

// The function or class whose receiver the call is made on: the nearest one that has the function when no receiver
// is written, or the one that a written `this` stands for, as `decorate` in `this@decorate.onClick { }`. `null` for
// any other receiver, as in `other.onClick { }`.
private fun KaSession.receiverOwnerOf(call: KtCallExpression): PsiElement? {
    val written = call.getQualifiedExpressionForSelector()?.receiverExpression
    return if (written == null) implicitReceiverOf(call)?.psi else thisOwnerOf(written)
}

// The function or class whose receiver this expression is, when it is a `this`.
private fun KaSession.thisOwnerOf(expression: KtExpression): PsiElement? =
    (KtPsiUtil.safeDeparenthesize(expression) as? KtThisExpression)?.let { thisReceiverOwner(it) }?.psi

private const val ACTION_PARAMETER = "action"

private const val BOOLEAN_FQ_NAME = "kotlin.Boolean"

private const val ON_CLICK_FQ_NAME = "androidx.compose.ui.semantics.onClick"

private const val RECEIVER_PARAMETER = "receiver"

private const val WITH_FQ_NAME = "kotlin.with"

// Scope functions that hand their lambda the value they are called on.
private val SELF_SCOPE_FQ_NAMES = setOf("kotlin.apply", "kotlin.run")
