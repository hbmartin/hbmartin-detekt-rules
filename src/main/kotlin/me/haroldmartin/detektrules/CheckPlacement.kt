package me.haroldmartin.detektrules

import org.jetbrains.kotlin.builtins.KotlinBuiltIns
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtCatchClause
import org.jetbrains.kotlin.psi.KtContainerNode
import org.jetbrains.kotlin.psi.KtDeclarationWithBody
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtIfExpression
import org.jetbrains.kotlin.psi.KtLoopExpression
import org.jetbrains.kotlin.psi.KtParenthesizedExpression
import org.jetbrains.kotlin.psi.KtPrefixExpression
import org.jetbrains.kotlin.psi.KtSafeQualifiedExpression
import org.jetbrains.kotlin.psi.KtTryExpression
import org.jetbrains.kotlin.psi.KtWhenCondition
import org.jetbrains.kotlin.psi.KtWhenConditionIsPattern
import org.jetbrains.kotlin.psi.KtWhenConditionWithExpression
import org.jetbrains.kotlin.psi.KtWhenEntry
import org.jetbrains.kotlin.psi.KtWhenExpression
import org.jetbrains.kotlin.psi.KtWhileExpression
import org.jetbrains.kotlin.psi.psiUtil.isAncestor
import org.jetbrains.kotlin.psi.psiUtil.parents
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.calls.util.getType

// Where a check of a reassigned variable can cover a later use. The use must be inside every branch, loop, and lambda
// the check is confined to, and the check must be inside every loop or lambda around the use that writes the variable,
// since those can run the write again before the use. When the check is part of an `if`, `while`, or `when`
// condition, the use must be reachable only after that condition ran the check.
internal class CheckPlacement(private val check: KtElement, private val flow: MutableValueFlow) {
    private val bindingContext = flow.bindingContext
    private val guard = check.guardAbove(BOTH)
    private val checkRegions = check.conditionalRegions()
    private val regions = guard?.run { owner.conditionalRegions() + setOfNotNull(owner as? KtWhileExpression) }
        ?: checkRegions

    fun covers(use: KtElement, useRegions: Set<KtElement>, writtenRepeats: Set<KtElement>): Boolean {
        // Offsets already put the check first. Inside the same condition, the use must also be inside every
        // short-circuited operand containing the check. The outcome of the whole condition is still unknown.
        val isWithinCondition = guard?.run { condition.isAncestor(use, strict = false) } == true
        val required = (if (isWithinCondition) checkRegions else regions).filterNot { it.isCompletedRegion(use) }
        return useRegions.containsAll(required) && required.containsAll(writtenRepeats) &&
            (isWithinCondition || guard == null || guard.admits(use, bindingContext))
    }

    // K1 carries a region's data flow past it when every way of leaving it early jumps away. For a try block, that
    // means no `finally` and every catch jumps away. For a safe call's selector, it means a null result takes a `?:`
    // that jumps away. A use inside the try or the `?:` can still follow an early exit.
    private fun KtElement.isCompletedRegion(use: KtElement): Boolean {
        val tryExpression = (parent as? KtTryExpression)?.takeIf { it.tryBlock == this }
        val safeCall = (parent as? KtSafeQualifiedExpression)?.takeIf { it.selectorExpression == this }
        val elvis = safeCall?.jumpingElvis()
        return when {
            tryExpression != null -> {
                !tryExpression.isAncestor(use, strict = true) && tryExpression.finallyBlock == null &&
                    tryExpression.catchClauses.all { it.catchBody.completesNever(bindingContext) }
            }
            elvis != null -> {
                !elvis.isAncestor(use, strict = true) && flow.controlFlow.evaluatesBefore(check, use, elvis)
            }
            else -> {
                false
            }
        }
    }

    // The `?:` that jumps away when this safe call, or a later safe call on its result, is null. A non-null left
    // operand means each of those safe calls ran its selector.
    private fun KtSafeQualifiedExpression.jumpingElvis(): KtBinaryExpression? {
        val operand = generateSequence<KtExpression>(this) { current ->
            when (val enclosing = current.parent) {
                is KtParenthesizedExpression -> enclosing
                is KtSafeQualifiedExpression -> enclosing.takeIf { it.receiverExpression == current }
                else -> null
            }
        }.lastOrNull() ?: this
        val elvis = (operand.parent as? KtBinaryExpression)?.takeIf { it.operationToken == KtTokens.ELVIS }
        return elvis?.takeIf { it.left == operand && it.right.completesNever(bindingContext) }
    }
}

// A condition a check is part of, and the outcomes of that condition under which the check ran: only `true` for `b` in
// `a && b`, and only `false` for `b` in `a || b`.
private class ConditionGuard(val owner: KtElement, val condition: KtElement, val outcomes: Set<Boolean>) {
    fun admits(use: KtElement, bindingContext: BindingContext): Boolean {
        val reaching = when (owner) {
            is KtIfExpression -> owner.outcomesReaching(use, bindingContext)
            is KtWhileExpression -> owner.outcomesReaching(use)
            is KtWhenEntry -> owner.outcomesReaching(use)
            else -> null
        }
        return reaching != null && outcomes.containsAll(reaching)
    }
}

// A check confined to a branch, loop, or lambda cannot cover a changed value after the branches rejoin or outside it.
// A try block can end early at an exception, but a `finally` block always runs before the code after it.
internal fun KtElement.conditionalRegions(): Set<KtElement> = parents.mapNotNull { parent ->
    when (parent) {
        is KtIfExpression -> {
            listOfNotNull(parent.then, parent.`else`).firstOrNull { it.isAncestor(this, strict = false) }
        }
        is KtTryExpression -> {
            parent.tryBlock.takeIf { it.isAncestor(this, strict = false) }
        }
        is KtSafeQualifiedExpression -> {
            parent.selectorExpression?.takeIf { it.isAncestor(this, strict = false) }
        }
        is KtWhenEntry, is KtLoopExpression, is KtCatchClause, is KtDeclarationWithBody -> {
            parent
        }
        is KtBinaryExpression -> {
            parent.right?.takeIf {
                parent.operationToken in CONDITIONAL_RIGHT_OPERANDS && it.isAncestor(this, strict = false)
            }
        }
        else -> {
            null
        }
    }
}.toSet()

private val CONDITIONAL_RIGHT_OPERANDS = setOf(KtTokens.ANDAND, KtTokens.OROR, KtTokens.ELVIS)

// Walk up from a check through the parentheses, negations, and short-circuit operators of the condition it is part of,
// tracking the outcomes under which it ran.
private tailrec fun KtElement.guardAbove(outcomes: Set<Boolean>): ConditionGuard? {
    val enclosing = parent
    return when {
        enclosing is KtParenthesizedExpression -> {
            enclosing.guardAbove(outcomes)
        }
        enclosing is KtPrefixExpression && enclosing.operationToken == KtTokens.EXCL -> {
            enclosing.guardAbove(outcomes.map { !it }.toSet())
        }
        enclosing is KtBinaryExpression && enclosing.operationToken in SHORT_CIRCUIT_OPERATORS -> {
            val isAnd = enclosing.operationToken == KtTokens.ANDAND
            enclosing.guardAbove(shortCircuitOutcomes(isAnd, isLeft = enclosing.left == this, outcomes))
        }
        else -> {
            conditionRoot(outcomes)
        }
    }
}

private val SHORT_CIRCUIT_OPERATORS = setOf(KtTokens.ANDAND, KtTokens.OROR)

// The `if` or `while` whose condition this is, or the entry of a subject-less `when` it is a condition of. An `is`
// pattern is a condition of its entry whatever the subject.
private fun KtElement.conditionRoot(outcomes: Set<Boolean>): ConditionGuard? {
    val owner = (parent as? KtContainerNode)?.parent
    val condition = this as? KtWhenConditionIsPattern ?: parent as? KtWhenConditionWithExpression
    val entry = (condition?.parent as? KtWhenEntry)?.takeIf { entry ->
        condition is KtWhenConditionIsPattern || (entry.parent as? KtWhenExpression)?.subjectExpression == null
    }
    return when {
        owner is KtIfExpression && owner.condition == this -> {
            ConditionGuard(owner, this, outcomes)
        }
        owner is KtWhileExpression && owner.condition == this -> {
            ConditionGuard(owner, this, outcomes)
        }
        condition != null && entry != null -> {
            ConditionGuard(entry, condition, entry.conditionOutcomes(condition, outcomes))
        }
        else -> {
            null
        }
    }
}

// The outcomes of `a && b` or `a || b` under which an operand ran, from those under which it ran within the operand.
// The left operand always runs, but alone it decides the result as `false` for `&&` or `true` for `||`, so the operand
// that ran is known only for the other result. The right operand runs only when the left one did not decide.
private fun shortCircuitOutcomes(isAnd: Boolean, isLeft: Boolean, outcomes: Set<Boolean>): Set<Boolean> =
    outcomes.filter { it == isAnd || isLeft && outcomes.size == BOTH.size }.toSet()

// An entry matches when any of its conditions does, so a condition after the first runs only if the earlier ones
// failed, as in `a || b`.
private fun KtWhenEntry.conditionOutcomes(condition: KtWhenCondition, outcomes: Set<Boolean>): Set<Boolean> =
    if (conditions.size == 1) {
        outcomes
    } else {
        shortCircuitOutcomes(isAnd = false, isLeft = conditions.indexOf(condition) == 0, outcomes)
    }

// The outcomes of an `if` condition on the paths to a use: those of its branch, or, after the `if`, those whose branch
// can complete.
private fun KtIfExpression.outcomesReaching(use: KtElement, bindingContext: BindingContext): Set<Boolean> = when {
    then?.isAncestor(use, strict = false) == true -> TRUE_ONLY
    `else`?.isAncestor(use, strict = false) == true -> FALSE_ONLY
    isAncestor(use, strict = true) -> BOTH
    then.completesNever(bindingContext) -> FALSE_ONLY
    `else`.completesNever(bindingContext) -> TRUE_ONLY
    else -> BOTH
}

// A loop body runs only after its condition held. A use after the loop may follow a `break`, so it is not traced.
private fun KtWhileExpression.outcomesReaching(use: KtElement): Set<Boolean>? = when {
    body?.isAncestor(use, strict = false) == true -> TRUE_ONLY
    condition?.isAncestor(use, strict = false) == true -> BOTH
    else -> null
}

// An entry's body runs only after its conditions matched, and a later entry only after they failed. Code after the
// `when` can follow an earlier entry instead, so it is not traced.
private fun KtWhenEntry.outcomesReaching(use: KtElement): Set<Boolean>? {
    val later = (parent as? KtWhenExpression)?.entries.orEmpty().dropWhile { it != this }.drop(1)
    return when {
        expression?.isAncestor(use, strict = false) == true -> TRUE_ONLY
        isAncestor(use, strict = true) -> BOTH
        later.any { it.isAncestor(use, strict = false) } -> FALSE_ONLY
        else -> null
    }
}

// A branch that always jumps away, e.g. `return` or `throw`, or a block that ends with one.
private fun KtExpression?.completesNever(bindingContext: BindingContext): Boolean {
    val last = (this as? KtBlockExpression)?.run { statements.lastOrNull() } ?: this
    return last?.getType(bindingContext)?.let(KotlinBuiltIns::isNothing) == true
}

private val BOTH = setOf(true, false)

private val TRUE_ONLY = setOf(true)

private val FALSE_ONLY = setOf(false)
