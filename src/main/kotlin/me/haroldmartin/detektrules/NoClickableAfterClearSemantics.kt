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
import org.jetbrains.kotlin.analysis.api.types.KaCapturedType
import org.jetbrains.kotlin.analysis.api.types.KaDefinitelyNotNullType
import org.jetbrains.kotlin.analysis.api.types.KaIntersectionType
import org.jetbrains.kotlin.analysis.api.types.KaType
import org.jetbrains.kotlin.analysis.api.types.KaTypeParameterType
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtIfExpression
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
 * sealed type (including one from Java, since Kotlin 2.0 throws on an unhandled `null` rather than
 * skipping every branch). An `onClick` whose action can be null sets no action, and it takes none away:
 * since Compose 1.5 an `onClick` keeps the action of an earlier one when its own is null, so
 * `onClick { open() }; onClick(label = "Open", action = null)` leaves an action set. The block must
 * also not be able to return with no action set, as after `if (!enabled) return@clearAndSetSemantics`.
 * A return that follows an `onClick` of its own, as in
 * `if (expanded) { onClick { collapse() }; return@clearAndSetSemantics }`, leaves an action set, and
 * so does one that hands the call back, as in `return@clearAndSetSemantics onClick { collapse() }`.
 *
 * The rule reads one chain of calls. It does not follow a modifier that is held in a variable or
 * passed to `then(...)`. An `onClick` inside `run { }`, `apply { }`, or a loop may not run, so it is
 * not taken to set the action. One inside `try` counts when every `catch` block sets an action too,
 * and one in a `finally` block always does.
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
    return setsAction(clearing.bodyExpression, clearing) && exits.all { isSetAt(it, clearing) }
}

// Whether running the expression always sets a click action on the receiver of the clearing function. An `onClick`
// whose action can be null sets none, and it takes none away either: since Compose 1.5 an `onClick` keeps the action
// of an earlier one when its own is null. So one `onClick` with an action that always runs is enough, wherever in a
// block it stands. Under a condition it counts only when every branch sets an action and one of them always runs:
// an `if` without an `else` can skip its branch. A `return` first runs what it hands back.
private fun KaSession.setsAction(expression: KtExpression?, clearing: KtFunction): Boolean =
    when (val plain = expression?.let { KtPsiUtil.deparenthesize(it) }) {
        is KtBlockExpression -> plain.statements.any { setsAction(it, clearing) }
        is KtIfExpression -> setsAction(plain.then, clearing) && setsAction(plain.`else`, clearing)
        is KtWhenExpression -> alwaysRunsBranch(plain) && plain.entries.all { setsAction(it.expression, clearing) }
        is KtReturnExpression -> setsAction(plain.returnedExpression, clearing)
        is KtTryExpression -> setsActionInTry(plain, clearing)
        else -> plain?.valueCall()?.let { isOnClickWithAction(it, clearing) } == true
    }

// A `finally` block always runs. The block of a `try` can stop at any statement, and then a `catch` block runs or
// the exception leaves the clearing function, so the `try` sets an action when its block and every `catch` do.
private fun KaSession.setsActionInTry(expression: KtTryExpression, clearing: KtFunction): Boolean {
    val paths = sequenceOf(expression.tryBlock) + expression.catchClauses.asSequence().map { it.catchBody }
    return setsAction(expression.finallyBlock?.finalExpression, clearing) || paths.all { setsAction(it, clearing) }
}

// A `when` runs one of its branches every time when it has an `else`. One over a `Boolean`, an enum, or a sealed type
// does too, since it does not compile unless its branches cover every value. The compiler asks for that cover by the
// type that the subject has where the `when` stands. A smart cast to an enum or a sealed type brings the demand, as
// in `if (mode != null) when (mode) { }`, and one from a sealed type to an open class lifts it. A subject variable
// that names no type, as in `when (val found = find()) { }`, has the type of its value. A value from Java can be
// null without the compiler asking for a branch for that, but since Kotlin 2.0 the `when` then throws, so the block
// does not go on without a branch having run. A `when` without branches runs none.
private fun KaSession.alwaysRunsBranch(expression: KtWhenExpression): Boolean = expression.entries.isNotEmpty() &&
    (expression.elseExpression != null || subjectTypeOf(expression)?.let { isExhaustiveType(it) } == true)

private fun KaSession.subjectTypeOf(expression: KtWhenExpression): KaType? {
    val variable = expression.subjectVariable
    val value = variable?.initializer.takeIf { variable?.typeReference == null }
    val subject = if (variable == null) expression.subjectExpression else value
    return subject?.let { effectiveTypeOf(it) } ?: variable?.returnType
}

// A Java platform type is judged by its lower bound, since from Kotlin 2.0 a `when` over it throws on null.
private fun KaSession.isExhaustiveType(type: KaType, depth: Int = 0): Boolean {
    if (depth >= MAX_TYPE_DEPTH) return false
    return when (val expanded = type.lowerBoundIfFlexible().fullyExpandedType) {
        is KaDefinitelyNotNullType -> {
            isExhaustiveType(expanded.original, depth + 1)
        }

        is KaIntersectionType -> {
            expanded.conjuncts.any { isExhaustiveType(it, depth + 1) }
        }

        is KaTypeParameterType -> {
            expanded.symbol.upperBounds.any { isExhaustiveType(it, depth + 1) }
        }

        is KaCapturedType -> {
            expanded.directSupertypes.any { isExhaustiveType(it, depth + 1) }
        }

        else -> {
            val isEnumOrSealed = expanded.expandedSymbol
                ?.run { classKind == KaClassKind.ENUM_CLASS || modality == KaSymbolModality.SEALED } == true
            isEnumOrSealed || expanded.fqNameString == BOOLEAN_FQ_NAME
        }
    }
}

// Whether a click action is set when this `return` leaves the clearing function: by an `onClick` that it hands back,
// as in `return@clearAndSetSemantics onClick { collapse() }`, or by one that runs before it leaves, in its own block
// or around that one, as in `if (expanded) { onClick { collapse() }; return@clearAndSetSemantics }`. With none, as in
// `if (!enabled) return@clearAndSetSemantics`, the return leaves with no action.
private fun KaSession.isSetAt(exit: KtReturnExpression, clearing: KtFunction): Boolean =
    setsAction(exit.returnedExpression, clearing) ||
        exit.parentsWithSelf.takeWhile { it != clearing }.any { isSetAround(it, exit, clearing) }

// Whether the click action is set by a statement before this one in its block, or by the `finally` block of this
// `try`, which runs when the `return` leaves through it. The block of a lambda inside the clearing function is not
// read: an `onClick` in it may not run, or may set the action of another receiver.
private fun KaSession.isSetAround(element: PsiElement, exit: KtReturnExpression, clearing: KtFunction): Boolean {
    val block = (element.parent as? KtBlockExpression)?.takeIf { it.getStrictParentOfType<KtFunction>() == clearing }
    val isSetBefore = block?.statements.orEmpty().takeWhile { it != element }.any { setsAction(it, clearing) }
    val passed = (element as? KtTryExpression)?.finallyBlock?.finalExpression?.takeUnless { it.isAncestor(exit) }
    return isSetBefore || setsAction(passed, clearing)
}

// Whether the call is an `onClick` on the receiver of the clearing function with an action that cannot be null.
// `onClick(action = null)` sets no action, and neither does an action that can be null whenever it is. A call on
// another receiver, as in `other.onClick { }` or `this@decorate.onClick { }`, sets the action of that one, and one
// on the receiver of a lambda inside the clearing function, as in `run { onClick { } }`, may not run.
private fun KaSession.isOnClickWithAction(call: KtCallExpression, clearing: KtFunction): Boolean {
    val onClick = resolvedFunctionCall(call)?.takeIf { it.symbol.fqNameString == ON_CLICK_FQ_NAME }
    val action = onClick?.argumentFor(ACTION_PARAMETER)
    val written = call.getQualifiedExpressionForSelector()?.run { KtPsiUtil.safeDeparenthesize(receiverExpression) }
    val onThis = (written as? KtThisExpression)?.let { thisReceiverOwner(it) }
    val owner = if (written == null) implicitReceiverOf(call) else onThis
    return action != null && isNeverNull(action) && owner?.psi == clearing
}

private const val ACTION_PARAMETER = "action"

private const val BOOLEAN_FQ_NAME = "kotlin.Boolean"

private const val CLEAR_SEMANTICS_FQ_NAME = "androidx.compose.ui.semantics.clearAndSetSemantics"

private const val MAX_TYPE_DEPTH = 8

private const val ON_CLICK_FQ_NAME = "androidx.compose.ui.semantics.onClick"

private val CLICK_MODIFIER_FQ_NAMES = setOf(
    "androidx.compose.foundation.clickable",
    "androidx.compose.foundation.combinedClickable",
    "androidx.compose.foundation.selection.selectable",
    "androidx.compose.foundation.selection.toggleable",
    "androidx.compose.foundation.selection.triStateToggleable",
)
