package me.haroldmartin.detektrules

import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtTypeReference
import org.jetbrains.kotlin.psi.KtWhenConditionIsPattern
import org.jetbrains.kotlin.psi.KtWhenEntry
import org.jetbrains.kotlin.psi.KtWhenExpression
import org.jetbrains.kotlin.psi.psiUtil.isAncestor
import org.jetbrains.kotlin.psi.psiUtil.parents

// A type fact from an enclosing or earlier exiting `when`: `subject` is known to match at least one of `types`.
internal data class KnownPattern(val subject: KtExpression, val types: List<KtTypeReference>)

// The type facts from each enclosing `when` and each earlier exiting `when` statement that hold where the element is
// evaluated. For the element's own entry, every condition must be a positive `is` pattern (one of which matched). For
// earlier entries without a guard, every `!is` condition failed, so its type holds on its own. An earlier entry with a
// guard says nothing, since the guard can be what failed.
internal fun KaSession.dominatingPatterns(element: KtElement): Sequence<KnownPattern> =
    element.parents.flatMap { ancestor ->
        when (ancestor) {
            is KtWhenEntry -> entryPatterns(ancestor, element)
            is KtBlockExpression -> earlierWhenPatterns(ancestor, element)
            else -> emptySequence()
        }
    }

private fun entryPatterns(entry: KtWhenEntry, element: KtElement): Sequence<KnownPattern> {
    val enclosing = entry.parent as? KtWhenExpression
    val subject = enclosing?.subjectExpression
    return if (subject == null) {
        emptySequence()
    } else {
        val own = entry.takeIf { it.isMatchedBefore(element) }
            ?.positivePatternTypes()
            ?.let { sequenceOf(KnownPattern(subject, it)) }
            .orEmpty()
        val failed = enclosing.entries.asSequence()
            .takeWhile { it != entry }
            .failedNegatedPatterns(subject)
        own + failed
    }
}

// Statements after `when (x) { !is T -> return; ... }` run only when none of the leading exiting entries matched.
private fun KaSession.earlierWhenPatterns(block: KtBlockExpression, element: KtElement): Sequence<KnownPattern> =
    block.statements.asSequence()
        .takeWhile { !it.isAncestor(element) }
        .mapNotNull { KtPsiUtil.safeDeparenthesize(it) as? KtWhenExpression }
        .flatMap { whenExpression ->
            val subject = whenExpression.subjectExpression
            if (subject == null) {
                emptySequence()
            } else {
                whenExpression.entries.asSequence()
                    .takeWhile { alwaysExits(it.expression) }
                    .failedNegatedPatterns(subject)
            }
        }

private fun Sequence<KtWhenEntry>.failedNegatedPatterns(subject: KtExpression): Sequence<KnownPattern> =
    filter { it.guard == null }
        .flatMap { it.conditions.asSequence() }
        .mapNotNull { condition ->
            val pattern = condition as? KtWhenConditionIsPattern
            pattern?.takeIf { it.isNegated }?.typeReference?.let { KnownPattern(subject, listOf(it)) }
        }

private fun KtWhenEntry.positivePatternTypes(): List<KtTypeReference>? {
    val types = conditions.map { condition ->
        (condition as? KtWhenConditionIsPattern)?.takeUnless { it.isNegated }?.typeReference
    }
    return types.filterNotNull().takeIf { it.isNotEmpty() && null !in types }
}
