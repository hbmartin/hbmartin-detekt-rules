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
import org.jetbrains.kotlin.psi.KtDeclaration
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtIfExpression
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtReturnExpression
import org.jetbrains.kotlin.psi.KtThisExpression
import org.jetbrains.kotlin.psi.KtWhenExpression
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.psi.psiUtil.getQualifiedExpressionForSelector
import org.jetbrains.kotlin.psi.psiUtil.getStrictParentOfType
import org.jetbrains.kotlin.psi.psiUtil.parentsWithSelf

/**
 * Reports a Compose `clickable`, `combinedClickable`, `selectable`, `toggleable`, or
 * `triStateToggleable` modifier that comes after `clearAndSetSemantics` in the same modifier chain.
 * `clearAndSetSemantics` replaces the semantics of everything after it in the chain, including the
 * click action and the role that these modifiers add, so a screen reader or a switch can no longer
 * activate the element even though a tap still works. Put `clearAndSetSemantics` after the click
 * modifier, or set `onClick` and the role in its block: a chain whose `clearAndSetSemantics { }` calls
 * `onClick` as a statement of its own, with an action that cannot be null, is not reported. Under a
 * condition the call counts only when every branch makes it and one of them always runs: an `if`
 * with an `else`, or a `when` that has an `else` or goes over a `Boolean`, an enum, or a sealed type.
 * It does not count when the block can return before it with no action set, as after
 * `if (!enabled) return@clearAndSetSemantics`. A return that follows an `onClick` of its own, as in
 * `if (expanded) { onClick { collapse() }; return@clearAndSetSemantics }`, leaves an action set.
 *
 * The rule reads one chain of calls. It does not follow a modifier that is held in a variable or
 * passed to `then(...)`, and it does not look for an `onClick` inside `run { }`, `apply { }`, `try`,
 * or a loop.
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
// `clearAndSetSemantics { onClick { open(); true } }` puts back the click action that it cleared.
private fun KaSession.clearedClickModifier(call: KtCallExpression, earlier: List<KtCallExpression>): String? {
    val modifier = resolvedFunction(call)?.takeIf { it.fqNameString in CLICK_MODIFIER_FQ_NAMES }
    val clearing = modifier?.let {
        earlier.lastOrNull { before -> resolvedFunction(before)?.fqNameString == CLEAR_SEMANTICS_FQ_NAME }
    }
    val block = clearing?.run { valueArguments.singleOrNull()?.functionValue() }
    val isSetAgain = block != null && alwaysSetsAction(block.bodyExpression, clearing = block)
    return modifier?.name?.takeIf { clearing != null && !isSetAgain }?.asString()
}

// Whether running the expression sets a click action whichever way it goes. The call has to be a statement of its
// own: one under a condition sets nothing when the condition does not hold, unless every branch makes it and one of
// them always runs. Reading an argument of the call can leave the clearing function before the call is made.
private fun KaSession.alwaysSetsAction(expression: KtExpression?, clearing: KtFunction): Boolean =
    when (val plain = expression?.let { KtPsiUtil.deparenthesize(it) }) {
        is KtBlockExpression -> blockSetsAction(plain, clearing)
        is KtIfExpression -> allSet(listOf(plain.condition), branches = listOf(plain.then, plain.`else`), clearing)
        is KtWhenExpression -> whenSetsAction(plain, clearing)
        else -> plain?.callOnOwnReceiver()?.let { setsAction(it) } == true && !leavesUnset(plain, clearing)
    }

// A block sets the action in its first statement that does, unless a statement before that one can return from the
// clearing function with no action set, as the guard in `if (!enabled) return@clearAndSetSemantics` does.
private fun KaSession.blockSetsAction(block: KtBlockExpression, clearing: KtFunction): Boolean {
    val before = block.statements.takeWhile { !alwaysSetsAction(it, clearing) }
    return before.size < block.statements.size && before.none { leavesUnset(it, clearing) }
}

// Each branch has to set the action, and what picks the branch must not return from the clearing function first.
private fun KaSession.allSet(tested: List<KtElement?>, branches: List<KtExpression?>, clearing: KtFunction) =
    tested.none { leavesUnset(it, clearing) } && branches.all { alwaysSetsAction(it, clearing) }

// A `when` runs one of its branches every time when it has an `else`. One over a `Boolean`, an enum, or a sealed type
// does too, since it does not compile unless its branches cover every value. The type as written counts: a subject
// that a smart cast has narrowed can have a type that needs no such cover.
private fun KaSession.whenSetsAction(expression: KtWhenExpression, clearing: KtFunction): Boolean {
    val subject = expression.subjectExpression
    val type = subject?.takeIf { it !is KtDeclaration && it.smartCastInfo == null }?.expressionType
    val isEnumOrSealed = type?.expandedSymbol
        ?.run { classKind == KaClassKind.ENUM_CLASS || modality == KaSymbolModality.SEALED } == true
    val isExhaustive = expression.elseExpression != null || isEnumOrSealed || type?.fqNameString == BOOLEAN_FQ_NAME
    val tested = listOf(subject) + expression.entries.flatMap { it.conditions.toList() }
    return isExhaustive && allSet(tested, branches = expression.entries.map { it.expression }, clearing)
}

// Whether the code can return from the clearing function with no action set. A `return@forEach` in a lambda of its
// own leaves only that lambda, and the clearing function goes on. A return that comes after a statement which sets
// the action, in one of the clearing function's own blocks around it, leaves with the action set, as the one in
// `if (expanded) { onClick { collapse() }; return@clearAndSetSemantics }` does.
@OptIn(KaExperimentalApi::class)
private fun KaSession.leavesUnset(code: KtElement?, clearing: KtFunction): Boolean =
    code?.collectDescendantsOfType<KtReturnExpression>().orEmpty()
        .filter { it.resolveSymbol()?.psi == clearing }
        .any { exit -> exit.parentsWithSelf.takeWhile { it != code }.none { isAfterSetting(it, clearing) } }

// Whether a statement that comes before this one in its block sets the action. The block of a lambda inside the
// clearing function does not count: an `onClick` in `with(other) { }` sets the action of another receiver.
private fun KaSession.isAfterSetting(element: PsiElement, clearing: KtFunction): Boolean {
    val block = (element.parent as? KtBlockExpression)?.takeIf { it.getStrictParentOfType<KtFunction>() == clearing }
    return block?.statements.orEmpty().takeWhile { it != element }.any { alwaysSetsAction(it, clearing) }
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
