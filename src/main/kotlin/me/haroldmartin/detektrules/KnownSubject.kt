package me.haroldmartin.detektrules

import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtWhenCondition
import org.jetbrains.kotlin.psi.KtWhenConditionWithExpression
import org.jetbrains.kotlin.psi.KtWhenEntry
import org.jetbrains.kotlin.psi.KtWhenExpression
import org.jetbrains.kotlin.psi.psiUtil.isAncestor
import org.jetbrains.kotlin.psi.psiUtil.parents

// The subject of an enclosing `when` and the conditions of the entry an element is in, one of which equals the subject.
internal data class KnownSubject(val subject: KtExpression, val candidates: List<KtExpression>)

// The entries of each enclosing `when` with a subject that the element is in the body or guard of. An `else` entry
// and an entry with an `in` or `is` condition say nothing about the subject's value.
internal fun dominatingSubjects(element: KtElement): Sequence<KnownSubject> =
    element.parents.filterIsInstance<KtWhenEntry>().mapNotNull { entry ->
        val subject = (entry.parent as? KtWhenExpression)?.subjectExpression
        val candidates = entry.conditions.map { it.plainExpression }
        val isKnown = entry.isMatchedBefore(element) && candidates.isNotEmpty() && null !in candidates
        subject?.takeIf { isKnown }?.let { KnownSubject(it.subjectValue, candidates.filterNotNull()) }
    }

// The body and the guard of an entry are evaluated only after one of its conditions matched.
internal fun KtWhenEntry.isMatchedBefore(element: KtElement): Boolean =
    expression?.isAncestor(element) == true || guard?.isAncestor(element) == true

internal val KtWhenCondition.plainExpression: KtExpression?
    get() = (this as? KtWhenConditionWithExpression)?.expression

// `when (val size = xs.size)` has the declaration as its subject.
internal val KtExpression.subjectValue: KtExpression
    get() = (this as? KtProperty)?.initializer ?: this
