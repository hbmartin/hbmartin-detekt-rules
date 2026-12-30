package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.api.Entity
import dev.detekt.api.Finding
import dev.detekt.api.RequiresAnalysisApi
import dev.detekt.api.Rule
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.symbols.name
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.psiUtil.getQualifiedExpressionForSelector

/**
 * Reports a Compose `clickable`, `combinedClickable`, `selectable`, `toggleable`, or
 * `triStateToggleable` modifier that comes after `clearAndSetSemantics` in the same modifier chain.
 * `clearAndSetSemantics` replaces the semantics of everything after it in the chain, including the
 * click action and the role that these modifiers add, so a screen reader or a switch can no longer
 * activate the element even though a tap still works. Put `clearAndSetSemantics` after the click
 * modifier, or set `onClick` and the role in its block.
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

// The name of the click modifier that `call` adds, when one of the earlier calls clears what it adds.
private fun KaSession.clearedClickModifier(call: KtCallExpression, earlier: List<KtCallExpression>): String? =
    resolvedFunction(call)?.takeIf { it.fqNameString in CLICK_MODIFIER_FQ_NAMES }
        ?.takeIf { earlier.any { before -> resolvedFunction(before)?.fqNameString == CLEAR_SEMANTICS_FQ_NAME } }
        ?.name
        ?.asString()

private const val CLEAR_SEMANTICS_FQ_NAME = "androidx.compose.ui.semantics.clearAndSetSemantics"

private val CLICK_MODIFIER_FQ_NAMES = setOf(
    "androidx.compose.foundation.clickable",
    "androidx.compose.foundation.combinedClickable",
    "androidx.compose.foundation.selection.selectable",
    "androidx.compose.foundation.selection.toggleable",
    "androidx.compose.foundation.selection.triStateToggleable",
)
