package me.haroldmartin.detektrules

import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.resolution.symbol
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtBreakExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtContinueExpression
import org.jetbrains.kotlin.psi.KtDotQualifiedExpression
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtIfExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtPrefixExpression
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtReturnExpression
import org.jetbrains.kotlin.psi.KtScript
import org.jetbrains.kotlin.psi.KtThrowExpression
import org.jetbrains.kotlin.psi.KtWhenEntry
import org.jetbrains.kotlin.psi.KtWhenExpression
import org.jetbrains.kotlin.psi.psiUtil.isAncestor
import org.jetbrains.kotlin.psi.psiUtil.parents

// A condition that is met, or not met, whenever control reaches some element.
internal data class KnownCondition(val expression: KtExpression, val isMet: Boolean)

// The conditions known where the element is evaluated. A check can stand in three places: an earlier operand of
// `&&` or `||`, an enclosing branch of `if` or `when`, and an earlier statement of an enclosing block that leaves
// the block unless the condition is met. Compound conditions are split where each part is known on its own.
internal fun KaSession.dominatingConditions(element: KtElement): Sequence<KnownCondition> =
    element.parents.flatMap { ancestor ->
        when (ancestor) {
            is KtBinaryExpression -> operandConditions(ancestor, element)
            is KtIfExpression -> branchConditions(ancestor, element)
            is KtWhenEntry -> entryConditions(ancestor, element)
            is KtBlockExpression -> earlierStatementConditions(ancestor, element)
            else -> emptySequence()
        }
    }

// Earlier statements in `block` before `element`. In a `.kts` script, a top-level function, class, or property
// accessor can be called from above its declaration, so earlier script statements do not dominate its body.
internal fun earlierStatementsIn(block: KtBlockExpression, element: KtElement): Sequence<KtExpression> {
    val holder = if (block.parent is KtScript) block.statements.firstOrNull { it.isAncestor(element) } else null
    val isHoisted = when (holder) {
        is KtNamedFunction, is KtClassOrObject -> true
        is KtProperty -> holder.accessors.any { it.isAncestor(element) }
        else -> false
    }
    return if (isHoisted) emptySequence() else block.statements.asSequence().takeWhile { !it.isAncestor(element) }
}

// Whether evaluating the expression always leaves the block it is in, as `return`, `throw`, and `error()` do. A safe
// call such as `handler?.fail()` has type `Nothing?`, since the code goes on when the receiver is null.
internal fun KaSession.alwaysExits(expression: KtExpression?): Boolean {
    val last = if (expression is KtBlockExpression) expression.statements.lastOrNull() else expression
    val isJump = JUMPS.any { it.isInstance(last) }
    return isJump || last?.expressionType?.run { isNothingType && !isMarkedNullable } == true
}

private val JUMPS = listOf(
    KtReturnExpression::class,
    KtThrowExpression::class,
    KtBreakExpression::class,
    KtContinueExpression::class,
)

private val REQUIREMENT_FQ_NAMES = setOf("kotlin.require", "kotlin.check")

private const val REQUIREMENT_VALUE_PARAMETER = "value"

// The right operand of `&&` is evaluated only when the left one was met, and that of `||` only when it was not.
private fun operandConditions(binary: KtBinaryExpression, element: KtElement): Sequence<KnownCondition> {
    val isRight = binary.right?.isAncestor(element) == true
    return when {
        !isRight -> emptySequence()
        binary.operationToken == KtTokens.ANDAND -> simpleConditions(binary.left, isMet = true)
        binary.operationToken == KtTokens.OROR -> simpleConditions(binary.left, isMet = false)
        else -> emptySequence()
    }
}

private fun branchConditions(branch: KtIfExpression, element: KtElement): Sequence<KnownCondition> = when {
    branch.then?.isAncestor(element) == true -> simpleConditions(branch.condition, isMet = true)
    branch.`else`?.isAncestor(element) == true -> simpleConditions(branch.condition, isMet = false)
    else -> emptySequence()
}

// In a `when` without a subject, an entry is reached only after every earlier condition failed, and its body only
// after its own condition was met. In a `when` with a subject, an entry's `if` guard holds inside its body.
private fun entryConditions(entry: KtWhenEntry, element: KtElement): Sequence<KnownCondition> {
    val isBody = entry.expression?.isAncestor(element) == true
    val guard = entry.guard?.getExpression().takeIf { isBody }
    val enclosing = (entry.parent as? KtWhenExpression)?.takeIf { it.subjectExpression == null }
    val failed = enclosing?.entries.orEmpty().asSequence()
        .takeWhile { it != entry }
        .flatMap { it.conditions.asSequence() }
        .flatMap { simpleConditions(it.plainExpression, isMet = false) }
    val own = entry.conditions.singleOrNull()?.plainExpression.takeIf { enclosing != null && isBody }
    return failed + simpleConditions(own, isMet = true) + simpleConditions(guard, isMet = true)
}

// Statements after `if (c) return` run only when `c` was not met, and those after `require(c)` only when it was.
private fun KaSession.earlierStatementConditions(block: KtBlockExpression, element: KtElement) =
    earlierStatementsIn(block, element).flatMap { statement ->
        when (val plain = KtPsiUtil.safeDeparenthesize(statement)) {
            is KtIfExpression -> exitConditions(plain)
            is KtCallExpression -> requiredConditions(plain)
            is KtDotQualifiedExpression -> qualifiedRequiredConditions(plain)
            else -> emptySequence()
        }
    }

private fun KaSession.exitConditions(guard: KtIfExpression): Sequence<KnownCondition> = when {
    alwaysExits(guard.then) -> {
        val elseIf = guard.`else`?.let(KtPsiUtil::safeDeparenthesize) as? KtIfExpression
        simpleConditions(guard.condition, isMet = false) + elseIf?.let { exitConditions(it) }.orEmpty()
    }

    alwaysExits(guard.`else`) -> {
        simpleConditions(guard.condition, isMet = true)
    }

    else -> {
        emptySequence()
    }
}

private fun KaSession.qualifiedRequiredConditions(qualified: KtDotQualifiedExpression): Sequence<KnownCondition> =
    (qualified.selectorExpression as? KtCallExpression)?.let { requiredConditions(it) }.orEmpty()

private fun KaSession.requiredConditions(call: KtCallExpression): Sequence<KnownCondition> {
    val resolved = resolvedFunctionCall(call)?.takeIf { it.symbol.fqNameString in REQUIREMENT_FQ_NAMES }
    return simpleConditions(resolved?.argumentFor(REQUIREMENT_VALUE_PARAMETER), isMet = true)
}

// When `a && b` is met, both are, and when `a || b` is not met, neither is. The other two cases say nothing about
// either part, so they stay whole.
private fun simpleConditions(condition: KtExpression?, isMet: Boolean): Sequence<KnownCondition> {
    val expression = condition?.let(KtPsiUtil::safeDeparenthesize)
    val splitToken = if (isMet) KtTokens.ANDAND else KtTokens.OROR
    return when {
        expression is KtPrefixExpression && expression.operationToken == KtTokens.EXCL -> {
            simpleConditions(expression.baseExpression, !isMet)
        }

        expression is KtBinaryExpression && expression.operationToken == splitToken -> {
            simpleConditions(expression.left, isMet) + simpleConditions(expression.right, isMet)
        }

        expression != null -> {
            sequenceOf(KnownCondition(expression, isMet))
        }

        else -> {
            emptySequence()
        }
    }
}
