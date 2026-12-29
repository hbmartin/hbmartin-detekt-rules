package me.haroldmartin.detektrules

import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtWhenConditionIsPattern
import org.jetbrains.kotlin.psi.KtWhenEntry
import org.jetbrains.kotlin.psi.KtWhenExpression
import org.jetbrains.kotlin.psi.psiUtil.parents

// An `is` pattern of an enclosing `when` and whether its subject is known to match it.
internal data class KnownPattern(val subject: KtExpression, val pattern: KtWhenConditionIsPattern, val isMet: Boolean)

// The patterns of each enclosing `when` that are known where the element is evaluated. The pattern of the element's own
// entry was met, unless the entry lists several, and those of earlier entries were not. An earlier entry with a guard
// says nothing, since the guard can be what failed.
internal fun dominatingPatterns(element: KtElement): Sequence<KnownPattern> =
    element.parents.filterIsInstance<KtWhenEntry>().flatMap { entry ->
        val enclosing = entry.parent as? KtWhenExpression
        val own = entry.conditions.singleOrNull()?.takeIf { entry.isMatchedBefore(element) }
        val failed = enclosing?.entries.orEmpty().asSequence()
            .takeWhile { it != entry }
            .filter { it.guard == null }
            .flatMap { it.conditions.asSequence() }
        val known = failed.map { it to false } + listOfNotNull(own).map { it to true }
        known.mapNotNull { (condition, isMet) ->
            val pattern = condition as? KtWhenConditionIsPattern
            val subject = enclosing?.subjectExpression
            if (pattern != null && subject != null) KnownPattern(subject, pattern, isMet) else null
        }
    }
