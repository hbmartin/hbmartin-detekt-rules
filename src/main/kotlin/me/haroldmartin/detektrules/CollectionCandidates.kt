package me.haroldmartin.detektrules

import com.intellij.psi.PsiElement
import dev.detekt.api.Entity
import dev.detekt.api.Finding
import org.jetbrains.kotlin.psi.KtBinaryExpressionWithTypeRHS
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtCallableDeclaration
import org.jetbrains.kotlin.psi.KtCallableReferenceExpression
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtConstructor
import org.jetbrains.kotlin.psi.KtDestructuringDeclarationEntry
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtIsExpression
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPropertyAccessor
import org.jetbrains.kotlin.psi.KtTypeAlias
import org.jetbrains.kotlin.psi.KtTypeReference
import org.jetbrains.kotlin.psi.KtWhenConditionIsPattern
import org.jetbrains.kotlin.psi.psiUtil.parents

// Only in-scope sites enter the file's candidate list. A suppressed binding still accounts
// for reads. A hidden producer cannot establish coverage. Detekt filters the final findings
// for the current rule instance, which can differ from the set of active IDs we have here.
internal class CollectionCandidates(private val suppressions: MutableCollectionSuppressions) {
    enum class Visibility { VISIBLE, ACCEPTED, HIDDEN }

    private data class Site(val finding: Finding, val call: KtCallExpression?, val visibility: Visibility)

    @Suppress("AvoidMutableCollections")
    private val sites = mutableListOf<Site>()

    fun record(element: KtElement, type: String, call: KtCallExpression? = null) {
        val finding = Finding(
            entity = Entity.from(element),
            message = "Mutable collection type $type used in ${element.text}",
        )
        sites.add(Site(finding, call, visibility(element)))
    }

    fun signature(declaration: KtCallableDeclaration, positions: List<String>) {
        val name = declaration.name ?: return
        if (positions.isNotEmpty()) {
            val message = "$name exposes mutable collections at ${positions.joinToString()}"
            val finding = Finding(entity = Entity.atName(declaration), message = message)
            sites.add(Site(finding, null, visibility(declaration)))
        }
    }

    // A hidden site, such as a suppressed function-value header type, cannot establish coverage for later uses.
    fun isHidden(element: KtElement): Boolean = visibility(element) == Visibility.HIDDEN

    private fun visibility(element: KtElement): Visibility = when {
        !suppressions.appliesTo(element) -> Visibility.VISIBLE

        element is KtCallableDeclaration && !element.isFunctionValue -> Visibility.ACCEPTED

        element is KtTypeReference && isDeclarationSignatureType(element) &&
            !suppressions.enclosesBinding(element) -> Visibility.ACCEPTED

        else -> Visibility.HIDDEN
    }

    // Only a type belonging directly to a declaration signature can be accepted by suppression.
    // Call type arguments, casts, type checks, callable references, and function-value headers hide only that site.
    private fun isDeclarationSignatureType(reference: KtTypeReference): Boolean {
        val owner = reference.parents.firstOrNull { parent ->
            parent is KtFunction ||
                parent is KtClassOrObject ||
                parent is KtCallExpression ||
                parent is KtBinaryExpressionWithTypeRHS ||
                parent is KtIsExpression ||
                parent is KtWhenConditionIsPattern ||
                parent is KtCallableReferenceExpression ||
                isSignatureOwner(parent)
        }
        return owner != null && isSignatureOwner(owner)
    }

    private fun isSignatureOwner(element: PsiElement): Boolean = when (element) {
        is KtFunction -> !element.isFunctionValue
        is KtClassOrObject -> !element.isLocal
        is KtDestructuringDeclarationEntry -> !element.isInParameter
        is KtProperty, is KtPropertyAccessor, is KtTypeAlias, is KtConstructor<*> -> true
        else -> false
    }

    fun calls(): Map<KtCallExpression, Visibility> = sites.mapNotNull { site ->
        site.call?.let { it to site.visibility }
    }.toMap()

    // Only evidence remaining after call selection can replace a signature finding.
    fun recordSelected(calls: Set<KtCallExpression>, signatures: CollectionSignatureSites) {
        for (site in sites) {
            if (site.visibility != Visibility.HIDDEN && (site.call == null || site.call in calls)) {
                signatures.record(site.finding.entity.ktElement)
            }
        }
    }

    fun selected(calls: Set<KtCallExpression>): List<Finding> = sites.asSequence()
        .filter { it.call == null || it.call in calls }
        .map { it.finding }
        .sortedWith(compareBy({ it.entity.location.source.line }, { it.entity.location.source.column }))
        .toList()
}
