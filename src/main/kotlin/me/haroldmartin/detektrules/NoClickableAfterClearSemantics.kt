package me.haroldmartin.detektrules

import com.intellij.psi.PsiElement
import dev.detekt.api.Config
import dev.detekt.api.Entity
import dev.detekt.api.Finding
import dev.detekt.api.RequiresAnalysisApi
import dev.detekt.api.Rule
import org.jetbrains.kotlin.analysis.api.KaExperimentalApi
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.symbols.name
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtLoopExpression
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtReturnExpression
import org.jetbrains.kotlin.psi.KtTryExpression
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
    return clickActionEffectOf(clearing.bodyExpression, clearing) == true && exits.all { isSetAt(it, clearing) }
}

// Whether a click action is set when this `return` leaves the clearing function. An `onClick` that it hands back
// decides, as in `return@clearAndSetSemantics onClick { collapse() }`. Otherwise the nearest `onClick` before it
// does, looking first in its own block and then in the blocks around that one, as in
// `if (expanded) { onClick { collapse() }; return@clearAndSetSemantics }`. A `finally` block that can unset the
// action runs after the `return` and undoes anything set before it.
private fun KaSession.isSetAt(exit: KtReturnExpression, clearing: KtFunction): Boolean {
    val around = exit.parentsWithSelf.takeWhile { it != clearing }.toList()
    val isClearedInFinally = around.filterIsInstance<KtTryExpression>().any { tryExpr ->
        val finallyBlock = tryExpr.finallyBlock?.takeIf { !it.isAncestor(exit) }
        finallyBlock != null && canUnsetClickAction(finallyBlock, clearing)
    }
    val isSet = clickActionEffectOf(exit.returnedExpression, clearing)
        ?: around.firstNotNullOfOrNull { effectOutOfOrder(it, exit, clearing) ?: effectBefore(it, clearing) }
    return !isClearedInFinally && isSet == true
}

// What leaving through this element can have done to the click action where the statements before the `return` do
// not tell. A loop can have run all of its body in an earlier pass, a `try` part of its block before a `catch`, a
// receiver runs before a selector such as `.also { return@... }`, and a nested lambda's block is not read at all.
private fun KaSession.effectOutOfOrder(element: PsiElement, exit: KtReturnExpression, clearing: KtFunction): Boolean? {
    val isCleared = when (element) {
        is KtLoopExpression, is KtTryExpression, is KtFunction -> canUnsetClickAction(element, clearing)

        is KtQualifiedExpression -> element.selectorExpression?.isAncestor(exit) == true &&
            canUnsetClickAction(element.receiverExpression, clearing)

        else -> false
    }
    return false.takeIf { isCleared }
}

// What the statements before this one in its block do to the click action. The block of a lambda inside the clearing
// function is not read: an `onClick` in it may not run, or may set the action of another receiver.
private fun KaSession.effectBefore(element: PsiElement, clearing: KtFunction): Boolean? {
    val block = (element.parent as? KtBlockExpression)?.takeIf { it.getStrictParentOfType<KtFunction>() == clearing }
    val earlier = block?.statements.orEmpty().takeWhile { it != element }
    return earlier.asReversed().firstNotNullOfOrNull { clickActionEffectOf(it, clearing) }
}

private const val CLEAR_SEMANTICS_FQ_NAME = "androidx.compose.ui.semantics.clearAndSetSemantics"

private val CLICK_MODIFIER_FQ_NAMES = setOf(
    "androidx.compose.foundation.clickable",
    "androidx.compose.foundation.combinedClickable",
    "androidx.compose.foundation.selection.selectable",
    "androidx.compose.foundation.selection.toggleable",
    "androidx.compose.foundation.selection.triStateToggleable",
)
