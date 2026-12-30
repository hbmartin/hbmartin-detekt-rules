package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.api.Entity
import dev.detekt.api.Finding
import dev.detekt.api.RequiresAnalysisApi
import dev.detekt.api.Rule
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.resolution.symbol
import org.jetbrains.kotlin.analysis.api.symbols.name
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtIfExpression
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtThisExpression
import org.jetbrains.kotlin.psi.KtWhenExpression
import org.jetbrains.kotlin.psi.psiUtil.getQualifiedExpressionForSelector

/**
 * Reports a Compose `clickable`, `combinedClickable`, `selectable`, `toggleable`, or
 * `triStateToggleable` modifier that comes after `clearAndSetSemantics` in the same modifier chain.
 * `clearAndSetSemantics` replaces the semantics of everything after it in the chain, including the
 * click action and the role that these modifiers add, so a screen reader or a switch can no longer
 * activate the element even though a tap still works. Put `clearAndSetSemantics` after the click
 * modifier, or set `onClick` and the role in its block: a chain whose `clearAndSetSemantics { }` calls
 * `onClick` as a statement of its own, with an action that cannot be null, is not reported. Under a
 * condition the call counts only when every branch of an `if` or a `when` with an `else` makes it.
 *
 * The rule reads one chain of calls. It does not follow a modifier that is held in a variable or
 * passed to `then(...)`.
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
        val earlier = expression.earlierCalls().toList()
        if (earlier.isEmpty()) return
        val name = analyzeWithSession(expression) { clearedClickModifier(expression, earlier) } ?: return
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

// `a.b().c()`: the calls before `c()` in its chain, nearest first.
private fun KtCallExpression.earlierCalls(): Sequence<KtCallExpression> =
    generateSequence(receiverCall()) { it.receiverCall() }

private fun KtCallExpression.receiverCall(): KtCallExpression? {
    val receiver = getQualifiedExpressionForSelector()?.run { KtPsiUtil.safeDeparenthesize(receiverExpression) }
    return (receiver as? KtQualifiedExpression)?.selectorExpression as? KtCallExpression
        ?: receiver as? KtCallExpression
}

// The name of the click modifier that `call` adds, when an earlier call clears what it adds. Compose collapses the
// semantics of a chain from its last modifier to its first, and each `clearAndSetSemantics` drops what was collected
// until then, so the first one in the chain decides what is left. `earlier` lists the nearest call first.
private fun KaSession.clearedClickModifier(call: KtCallExpression, earlier: List<KtCallExpression>): String? {
    val modifier = resolvedFunction(call)?.takeIf { it.fqNameString in CLICK_MODIFIER_FQ_NAMES }
    val clearing = modifier?.let {
        earlier.lastOrNull { before -> resolvedFunction(before)?.fqNameString == CLEAR_SEMANTICS_FQ_NAME }
    }
    val isCleared = clearing != null && !setsClickAction(clearing)
    return modifier?.name?.takeIf { isCleared }?.asString()
}

// `clearAndSetSemantics { onClick { open(); true } }` puts back the click action that it cleared. The call has to be a
// statement of the block itself: one under an `if` sets nothing when the condition does not hold.
private fun KaSession.setsClickAction(clearing: KtCallExpression): Boolean =
    alwaysSetsAction(clearing.valueArguments.singleOrNull()?.functionValue()?.bodyExpression)

// Whether running the expression sets a click action whichever way it goes. A block does when one of its own
// statements does. An `if` or a `when` does only with an `else` and when every branch does, since one of them
// always runs then.
private fun KaSession.alwaysSetsAction(expression: KtExpression?): Boolean =
    when (val plain = expression?.let { KtPsiUtil.deparenthesize(it) }) {
        is KtBlockExpression -> plain.statements.any { alwaysSetsAction(it) }
        is KtIfExpression -> alwaysSetsAction(plain.then) && alwaysSetsAction(plain.`else`)
        is KtWhenExpression -> plain.elseExpression != null && plain.entries.all { alwaysSetsAction(it.expression) }
        else -> plain?.callOnOwnReceiver()?.let { setsAction(it) } == true
    }

// `onClick { }` or `this.onClick { }`, which is the receiver of the block.
private fun KtExpression.callOnOwnReceiver(): KtCallExpression? {
    val plain = KtPsiUtil.deparenthesize(this)
    val onThis = (plain as? KtQualifiedExpression)?.takeIf { it.receiverExpression is KtThisExpression }
    return plain as? KtCallExpression ?: onThis?.selectorExpression as? KtCallExpression
}

// `onClick(action = null)` sets no action, and neither does an action that can be null whenever it is.
private fun KaSession.setsAction(call: KtCallExpression): Boolean {
    val onClick = resolvedFunctionCall(call)?.takeIf { it.symbol.fqNameString == ON_CLICK_FQ_NAME }
    val action = onClick?.run {
        valueArgumentMapping.entries.firstOrNull { it.value.symbol.name.asString() == ACTION_PARAMETER }?.key
    }
    return action?.expressionType?.let { !effectiveTypeOf(action, it).isMarkedNullable } == true
}

private const val ACTION_PARAMETER = "action"

private const val CLEAR_SEMANTICS_FQ_NAME = "androidx.compose.ui.semantics.clearAndSetSemantics"

private const val ON_CLICK_FQ_NAME = "androidx.compose.ui.semantics.onClick"

private val CLICK_MODIFIER_FQ_NAMES = setOf(
    "androidx.compose.foundation.clickable",
    "androidx.compose.foundation.combinedClickable",
    "androidx.compose.foundation.selection.selectable",
    "androidx.compose.foundation.selection.toggleable",
    "androidx.compose.foundation.selection.triStateToggleable",
)
