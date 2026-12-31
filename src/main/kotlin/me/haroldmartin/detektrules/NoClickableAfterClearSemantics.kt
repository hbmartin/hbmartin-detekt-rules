package me.haroldmartin.detektrules

import com.intellij.psi.PsiElement
import dev.detekt.api.Config
import dev.detekt.api.Entity
import dev.detekt.api.Finding
import dev.detekt.api.RequiresAnalysisApi
import dev.detekt.api.Rule
import org.jetbrains.kotlin.analysis.api.KaExperimentalApi
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.resolution.symbol
import org.jetbrains.kotlin.analysis.api.symbols.KaClassKind
import org.jetbrains.kotlin.analysis.api.symbols.KaSymbolModality
import org.jetbrains.kotlin.analysis.api.symbols.name
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtIfExpression
import org.jetbrains.kotlin.psi.KtLoopExpression
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtReturnExpression
import org.jetbrains.kotlin.psi.KtThisExpression
import org.jetbrains.kotlin.psi.KtTryExpression
import org.jetbrains.kotlin.psi.KtWhenExpression
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.psi.psiUtil.getQualifiedExpressionForSelector
import org.jetbrains.kotlin.psi.psiUtil.getStrictParentOfType
import org.jetbrains.kotlin.psi.psiUtil.isAncestor
import org.jetbrains.kotlin.psi.psiUtil.parentsWithSelf

/**
 * Reports a Compose `clickable`, `combinedClickable`, `selectable`, `toggleable`, or
 * `triStateToggleable` modifier that comes after `clearAndSetSemantics` in the same modifier chain.
 * `clearAndSetSemantics` replaces the semantics of everything after it in the chain, including the
 * click action and the role that these modifiers add, so a screen reader or a switch can no longer
 * activate the element even though a tap still works. Put `clearAndSetSemantics` after the click
 * modifier, or set `onClick` and the role in its block: a chain whose `clearAndSetSemantics { }` calls
 * `onClick` on its own receiver as a statement of its own, with an action that cannot be null, is not
 * reported. Under a condition the call counts only when every branch makes it and one of them always
 * runs: an `if` with an `else`, or a `when` that has an `else` or goes over a `Boolean`, an enum, or a
 * sealed type. Each `onClick` replaces the action, so the last call counts: an `onClick` whose action
 * can be null undoes one before it. The block must also not be able to return with no action set, as
 * after `if (!enabled) return@clearAndSetSemantics`. A return that follows an `onClick` of its own, as
 * in `if (expanded) { onClick { collapse() }; return@clearAndSetSemantics }`, leaves an action set,
 * and so does one that hands the call back, as in `return@clearAndSetSemantics onClick { collapse() }`.
 *
 * The rule reads one chain of calls. It does not follow a modifier that is held in a variable or
 * passed to `then(...)`. An `onClick` inside `run { }`, `apply { }`, `try`, or a loop may not run, so
 * it is not taken to set the action, but one there whose action can be null still undoes an `onClick`
 * before it.
 *
 * <noncompliant>
 * Modifier.clearAndSetSemantics { contentDescription = label }.clickable(onClick = onOpen)
 * </noncompliant>
 *
 * <compliant>
 * Modifier.clickable(onClick = onOpen).clearAndSetSemantics { contentDescription = label }
 * </compliant>
 */
class NoClickableAfterClearSemantics(config: Config) :
    Rule(
        config,
        "clearAndSetSemantics clears the click action of a clickable modifier that comes after it, " +
            "so accessibility services cannot activate the element.",
    ),
    RequiresAnalysisApi {
    override fun visitCallExpression(expression: KtCallExpression) {
        super.visitCallExpression(expression)
        if (expression.getQualifiedExpressionForSelector() == null) return
        val name = analyzeWithSession(expression) { clearedClickModifier(expression) } ?: return
        report(
            Finding(
                entity = Entity.from(expression),
                message = "`$name` comes after `clearAndSetSemantics`, which clears the click action that it adds, " +
                    "so accessibility services cannot activate it. Put `clearAndSetSemantics` after `$name`, or " +
                    "set `onClick` in its block",
            ),
        )
    }
}

// `a.b().property.c()`: the calls before `c()` in its chain, nearest first. A link that is no call, such as an
// extension property of `Modifier`, is stepped over.
private fun KtCallExpression.earlierCalls(): Sequence<KtCallExpression> {
    val links = generateSequence(getQualifiedExpressionForSelector()?.receiverExpression) { link ->
        (KtPsiUtil.safeDeparenthesize(link) as? KtQualifiedExpression)?.receiverExpression
    }
    return links.mapNotNull { link ->
        val plain = KtPsiUtil.safeDeparenthesize(link)
        (plain as? KtQualifiedExpression)?.selectorExpression as? KtCallExpression ?: plain as? KtCallExpression
    }
}

// The name of the click modifier that `call` adds, when an earlier call clears what it adds. Compose collapses the
// semantics of a chain from its last modifier to its first, and each `clearAndSetSemantics` drops what was collected
// until then, so the first one in the chain decides what is left. The chain is walked only for a click modifier.
// `clearAndSetSemantics { onClick { open(); true } }` puts back the click action that it cleared.
private fun KaSession.clearedClickModifier(call: KtCallExpression): String? {
    val modifier = resolvedFunction(call)?.takeIf { it.fqNameString in CLICK_MODIFIER_FQ_NAMES }
    val clearing = modifier?.let {
        call.earlierCalls().lastOrNull { before -> resolvedFunction(before)?.fqNameString == CLEAR_SEMANTICS_FQ_NAME }
    }
    val block = clearing?.run { valueArguments.singleOrNull()?.functionValue() }
    val isSetAgain = block != null && leavesActionSet(block)
    return modifier?.name?.takeIf { clearing != null && !isSetAgain }?.asString()
}

// Whether the clearing function has set a click action however it ends: when it runs to its end, and at each
// `return` that leaves it. A `return@forEach` in a lambda of its own leaves only that lambda.
@OptIn(KaExperimentalApi::class)
private fun KaSession.leavesActionSet(clearing: KtFunction): Boolean {
    val exits = clearing.collectDescendantsOfType<KtReturnExpression>().filter { it.resolveSymbol()?.psi == clearing }
    return effectOf(clearing.bodyExpression, clearing) == true && exits.all { isSetAt(it, clearing) }
}

// What running the expression does to the click action of the clearing function's receiver: `true` when it always
// sets one, `false` when it can set one that is null, and `null` when it leaves the action as it was. Each `onClick`
// replaces the action, so the last one in a block decides, and a `return` first runs what it hands back. A call
// under a condition sets nothing when the condition does not hold.
private fun KaSession.effectOf(expression: KtExpression?, clearing: KtFunction): Boolean? =
    when (val plain = expression?.let { KtPsiUtil.deparenthesize(it) }) {
        is KtBlockExpression -> plain.statements.asReversed().firstNotNullOfOrNull { effectOf(it, clearing) }
        is KtIfExpression -> combined(listOf(plain.then, plain.`else`), clearing, isExhaustive = true)
        is KtWhenExpression -> combined(plain.entries.map { it.expression }, clearing, alwaysRunsBranch(plain))
        is KtReturnExpression -> effectOf(plain.returnedExpression, clearing)
        else -> plain?.let { effectOfOther(it, clearing) }
    }

// What branches do between them. One that can set a null action leaves it unsure. The action is set for sure only
// when every branch sets it and one of them always runs: an `if` without an `else` counts as a branch that does
// nothing, and a `when` without branches runs none. Otherwise the action stays as it was or is set, which changes
// nothing about whether there is one.
private fun KaSession.combined(branches: List<KtExpression?>, clearing: KtFunction, isExhaustive: Boolean): Boolean? {
    val effects = branches.map { effectOf(it, clearing) }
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
    expression.valueCall()?.let { setsAction(it, clearing) } ?: false.takeIf { canUnsetAction(expression, clearing) }

// Whether an `onClick` anywhere in the element can set a null action on the receiver of the clearing function.
private fun KaSession.canUnsetAction(element: PsiElement, clearing: KtFunction): Boolean =
    element.collectDescendantsOfType<KtCallExpression>().any { setsAction(it, clearing) == false }

// A `when` runs one of its branches every time when it has an `else`. One over a `Boolean`, an enum, or a sealed type
// does too, since it does not compile unless its branches cover every value. The compiler asks for that cover by the
// type that the subject has where the `when` stands. A smart cast to an enum or a sealed type brings the demand, as
// in `if (mode != null) when (mode) { }`, and one from a sealed type to an open class lifts it. A subject variable
// that names no type, as in `when (val found = find()) { }`, has the type of its value.
private fun KaSession.alwaysRunsBranch(expression: KtWhenExpression): Boolean {
    val variable = expression.subjectVariable
    val value = variable?.initializer.takeIf { variable?.typeReference == null }
    val subject = if (variable == null) expression.subjectExpression else value
    val type = subject?.expressionType?.let { effectiveTypeOf(subject, it) } ?: variable?.returnType
    val isEnumOrSealed = type?.expandedSymbol
        ?.run { classKind == KaClassKind.ENUM_CLASS || modality == KaSymbolModality.SEALED } == true
    return expression.elseExpression != null || isEnumOrSealed || type?.fqNameString == BOOLEAN_FQ_NAME
}

// Whether a click action is set when this `return` leaves the clearing function. An `onClick` that it hands back
// decides, as in `return@clearAndSetSemantics onClick { collapse() }`. Otherwise the nearest `onClick` before it
// does, looking first in its own block and then in the blocks around that one, as in
// `if (expanded) { onClick { collapse() }; return@clearAndSetSemantics }`. With none before it, as in
// `if (!enabled) return@clearAndSetSemantics`, the return leaves with no action.
private fun KaSession.isSetAt(exit: KtReturnExpression, clearing: KtFunction): Boolean {
    val around = exit.parentsWithSelf.takeWhile { it != clearing }
    val effect = effectOf(exit.returnedExpression, clearing)
        ?: around.firstNotNullOfOrNull { effectOutOfOrder(it, clearing) ?: effectBefore(it, clearing) }
    return effect == true
}

// What leaving through this element can have done to the click action where the statements before the `return` do
// not tell. A loop can have run all of its body in an earlier pass, a `try` part of its block before a `catch`, and
// the block of a lambda is not read at all. An `onClick` in one of them that can set a null action leaves it unsure.
private fun KaSession.effectOutOfOrder(element: PsiElement, clearing: KtFunction): Boolean? {
    val isReadInOrder = element !is KtLoopExpression && element !is KtTryExpression && element !is KtFunction
    return false.takeIf { !isReadInOrder && canUnsetAction(element, clearing) }
}

// What the statements before this one in its block do to the click action. The block of a lambda inside the clearing
// function is not read: an `onClick` in it may not run, or may set the action of another receiver.
private fun KaSession.effectBefore(element: PsiElement, clearing: KtFunction): Boolean? {
    val block = (element.parent as? KtBlockExpression)?.takeIf { it.getStrictParentOfType<KtFunction>() == clearing }
    val earlier = block?.statements.orEmpty().takeWhile { it != element }
    return earlier.asReversed().firstNotNullOfOrNull { effectOf(it, clearing) }
}

// Whether an `onClick` call sets a click action on the receiver of the clearing function, and `null` for any other
// call. `onClick(action = null)` sets no action, and neither does an action that can be null whenever it is. A call
// on the receiver of a lambda inside the clearing function, as in `run { onClick(action = null) }`, is not known to
// be on the same receiver: it is never taken to set an action, and always taken to be able to unset one.
private fun KaSession.setsAction(call: KtCallExpression, clearing: KtFunction): Boolean? {
    val onClick = resolvedFunctionCall(call)?.takeIf { it.symbol.fqNameString == ON_CLICK_FQ_NAME }
    val owner = onClick?.let { receiverOwnerOf(call) }
    val action = onClick?.argumentFor(ACTION_PARAMETER)
    val isNeverNull = action?.expressionType?.let { !effectiveTypeOf(action, it).isMarkedNullable } == true
    val isInside = owner != null && owner != clearing && clearing.isAncestor(owner)
    return if (owner == clearing) isNeverNull else false.takeIf { isInside && !isNeverNull }
}

// The function or class whose receiver the call is made on: the nearest one that has an `onClick` when no receiver is
// written, or the one that a written `this` stands for, as `decorate` in `this@decorate.onClick { }`. `null` for any
// other receiver, as in `other.onClick { }`.
private fun KaSession.receiverOwnerOf(call: KtCallExpression): PsiElement? {
    val written = call.getQualifiedExpressionForSelector()?.run { KtPsiUtil.safeDeparenthesize(receiverExpression) }
    val onThis = (written as? KtThisExpression)?.let { thisReceiverOwner(it) }
    val owner = if (written == null) implicitReceiverOf(call) else onThis
    return owner?.psi
}

private const val ACTION_PARAMETER = "action"

private const val BOOLEAN_FQ_NAME = "kotlin.Boolean"

private const val CLEAR_SEMANTICS_FQ_NAME = "androidx.compose.ui.semantics.clearAndSetSemantics"

private const val ON_CLICK_FQ_NAME = "androidx.compose.ui.semantics.onClick"

private val CLICK_MODIFIER_FQ_NAMES = setOf(
    "androidx.compose.foundation.clickable",
    "androidx.compose.foundation.combinedClickable",
    "androidx.compose.foundation.selection.selectable",
    "androidx.compose.foundation.selection.toggleable",
    "androidx.compose.foundation.selection.triStateToggleable",
)
