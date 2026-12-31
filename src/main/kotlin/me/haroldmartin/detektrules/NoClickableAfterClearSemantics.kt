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
 * Each `onClick` replaces the action, so the last call counts: an `onClick` whose action can be null
 * undoes one before it. The block must also not be able to return with no action set, as after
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
    return effectOf(clearing.bodyExpression) == true && exits.all { isSetAt(it, clearing) }
}

// What running the expression does to the click action: `true` when it always sets one, `false` when it can set one
// that is null, and `null` when it leaves the action as it was. Each `onClick` replaces the action, so the last one
// in a block decides. The call has to be a statement of its own, and one under a condition sets nothing when the
// condition does not hold.
private fun KaSession.effectOf(expression: KtExpression?): Boolean? =
    when (val plain = expression?.let { KtPsiUtil.deparenthesize(it) }) {
        is KtBlockExpression -> plain.statements.asReversed().firstNotNullOfOrNull { effectOf(it) }
        is KtIfExpression -> combined(listOf(plain.then, plain.`else`).map { effectOf(it) }, isExhaustive = true)
        is KtWhenExpression -> combined(plain.entries.map { effectOf(it.expression) }, alwaysRunsBranch(plain))
        else -> plain?.callOnOwnReceiver()?.let { setsAction(it) }
    }

// What branches do between them. One that can set a null action leaves it unsure. The action is set for sure only
// when every branch sets it and one of them always runs: an `if` without an `else` counts as a branch that does
// nothing. Otherwise the action stays as it was or is set, which changes nothing about whether there is one.
private fun combined(effects: List<Boolean?>, isExhaustive: Boolean): Boolean? = when {
    false in effects -> false
    isExhaustive && effects.all { it == true } -> true
    else -> null
}

// A `when` runs one of its branches every time when it has an `else`. One over a `Boolean`, an enum, or a sealed type
// does too, since it does not compile unless its branches cover every value. The type as written counts: a subject
// that a smart cast has narrowed can have a type that needs no such cover.
private fun KaSession.alwaysRunsBranch(expression: KtWhenExpression): Boolean {
    val subject = expression.subjectExpression
    val type = subject?.takeIf { it !is KtDeclaration && it.smartCastInfo == null }?.expressionType
    val isEnumOrSealed = type?.expandedSymbol
        ?.run { classKind == KaClassKind.ENUM_CLASS || modality == KaSymbolModality.SEALED } == true
    return expression.elseExpression != null || isEnumOrSealed || type?.fqNameString == BOOLEAN_FQ_NAME
}

// Whether a click action is set when this `return` leaves the clearing function. The nearest `onClick` before it
// decides, looking first in its own block and then in the blocks around that one, as in
// `if (expanded) { onClick { collapse() }; return@clearAndSetSemantics }`. With none before it, as in
// `if (!enabled) return@clearAndSetSemantics`, the return leaves with no action.
private fun KaSession.isSetAt(exit: KtReturnExpression, clearing: KtFunction): Boolean =
    exit.parentsWithSelf.takeWhile { it != clearing }.firstNotNullOfOrNull { effectBefore(it, clearing) } == true

// What the statements before this one in its block do to the click action. The block of a lambda inside the clearing
// function does not count: an `onClick` in `with(other) { }` sets the action of another receiver.
private fun KaSession.effectBefore(element: PsiElement, clearing: KtFunction): Boolean? {
    val block = (element.parent as? KtBlockExpression)?.takeIf { it.getStrictParentOfType<KtFunction>() == clearing }
    val earlier = block?.statements.orEmpty().takeWhile { it != element }
    return earlier.asReversed().firstNotNullOfOrNull { effectOf(it) }
}

// `onClick { }` or `this.onClick { }`, which is the receiver of the block.
private fun KtExpression.callOnOwnReceiver(): KtCallExpression? {
    val plain = KtPsiUtil.deparenthesize(this)
    val onThis = (plain as? KtQualifiedExpression)?.takeIf { it.receiverExpression is KtThisExpression }
    return plain as? KtCallExpression ?: onThis?.selectorExpression as? KtCallExpression
}

// Whether an `onClick` call sets a click action, and `null` for any other call. `onClick(action = null)` sets no
// action, and neither does an action that can be null whenever it is.
private fun KaSession.setsAction(call: KtCallExpression): Boolean? {
    val onClick = resolvedFunctionCall(call)?.takeIf { it.symbol.fqNameString == ON_CLICK_FQ_NAME }
    val action = onClick?.run {
        valueArgumentMapping.entries.firstOrNull { it.value.symbol.name.asString() == ACTION_PARAMETER }?.key
    }
    val isNeverNull = action?.expressionType?.let { !effectiveTypeOf(action, it).isMarkedNullable } == true
    return onClick?.let { isNeverNull }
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
