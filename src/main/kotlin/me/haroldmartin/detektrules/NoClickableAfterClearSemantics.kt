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
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.psi.psiUtil.getQualifiedExpressionForSelector

/**
 * Reports a Compose `clickable`, `combinedClickable`, `selectable`, `toggleable`, or
 * `triStateToggleable` modifier that comes after `clearAndSetSemantics` in the same modifier chain.
 * `clearAndSetSemantics` replaces the semantics of everything after it in the chain, including the
 * click action and the role that these modifiers add, so a screen reader or a switch can no longer
 * activate the element even though a tap still works. Put `clearAndSetSemantics` after the click
 * modifier, or set `onClick` and the role in its block: a chain whose `clearAndSetSemantics { }` sets
 * `onClick` is not reported.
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

// `a.b().prop.c()`: the calls before `c()` in its qualified chain, nearest first, stepping over property links.
private fun KtCallExpression.earlierCalls(): Sequence<KtCallExpression> {
    val first = getQualifiedExpressionForSelector()?.receiverExpression
    return generateSequence(first) { receiver ->
        (KtPsiUtil.safeDeparenthesize(receiver) as? KtQualifiedExpression)?.receiverExpression
    }.mapNotNull { receiver ->
        val plain = KtPsiUtil.safeDeparenthesize(receiver)
        (plain as? KtQualifiedExpression)?.selectorExpression as? KtCallExpression ?: plain as? KtCallExpression
    }
}

// The name of the click modifier that `call` adds, when an earlier call clears what it adds. Compose collapses the
// semantics of a chain from its last modifier to its first, and each `clearAndSetSemantics` drops what was collected
// until then, so the first one in the chain decides what is left. `earlierCalls()` lists the nearest call first.
private fun KaSession.clearedClickModifier(call: KtCallExpression): String? {
    val modifier = resolvedFunction(call)?.takeIf { it.fqNameString in CLICK_MODIFIER_FQ_NAMES } ?: return null
    val clearing = call.earlierCalls()
        .lastOrNull { before -> resolvedFunction(before)?.fqNameString == CLEAR_SEMANTICS_FQ_NAME }
    val isCleared = clearing != null && !setsClickAction(clearing)
    return modifier.name?.run { asString().takeIf { isCleared } }
}

// `clearAndSetSemantics { onClick { open(); true } }` puts back the click action that it cleared.
private fun KaSession.setsClickAction(clearing: KtCallExpression): Boolean =
    clearing.valueArguments.singleOrNull()?.functionValue()?.bodyExpression
        ?.collectDescendantsOfType<KtCallExpression>()
        .orEmpty()
        .any { resolvedFunction(it)?.fqNameString == ON_CLICK_FQ_NAME }

private const val CLEAR_SEMANTICS_FQ_NAME = "androidx.compose.ui.semantics.clearAndSetSemantics"

private const val ON_CLICK_FQ_NAME = "androidx.compose.ui.semantics.onClick"

private val CLICK_MODIFIER_FQ_NAMES = setOf(
    "androidx.compose.foundation.clickable",
    "androidx.compose.foundation.combinedClickable",
    "androidx.compose.foundation.selection.selectable",
    "androidx.compose.foundation.selection.toggleable",
    "androidx.compose.foundation.selection.triStateToggleable",
)
