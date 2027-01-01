package me.haroldmartin.detektrules

import com.intellij.psi.PsiElement
import org.jetbrains.kotlin.psi.KtAnonymousInitializer
import org.jetbrains.kotlin.psi.KtBackingField
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtDeclarationWithBody
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.jetbrains.kotlin.psi.KtObjectDeclaration
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtPrimaryConstructor
import org.jetbrains.kotlin.psi.psiUtil.isAncestor
import org.jetbrains.kotlin.psi.psiUtil.isPrivate
import org.jetbrains.kotlin.psi.psiUtil.parents
import org.jetbrains.kotlin.psi.psiUtil.parentsWithSelf

// A local binding stays local even in a private function. A declaration's signature is checked
// separately from its body, so allowing local work never hides a mutable return type.
internal class MutableStateScopes(private val isPrivateAllowed: Boolean, val isLocalAllowed: Boolean) {
    fun allows(element: PsiElement): Boolean = when {
        !isLocalAllowed && !isPrivateAllowed -> false
        element.parents.any { it.containsLocalWork(element) } -> isLocalAllowed
        else -> isPrivateAllowed && isEffectivelyPrivate(element)
    }

    private fun PsiElement.containsLocalWork(element: PsiElement): Boolean = when (this) {
        is KtClassOrObject -> isLocal || (this as? KtObjectDeclaration)?.isObjectLiteral() == true

        is KtDeclarationWithBody -> bodyExpression?.isAncestor(element, strict = false) == true &&
            (hasBlockBody() || !isPrivateAllowed || !isEffectivelyPrivate(this))

        is KtAnonymousInitializer -> body?.isAncestor(element, strict = false) == true

        else -> false
    }

    private fun isEffectivelyPrivate(element: PsiElement): Boolean {
        // A private constructor can declare a public property.
        val constructor = element.parents.filterIsInstance<KtParameter>().firstOrNull {
            it.hasValOrVar() && !it.isPrivate() && it.typeReference?.isAncestor(element, strict = false) == true
        }?.ownerFunction as? KtPrimaryConstructor
        return element.parentsWithSelf.any {
            if (it is KtBackingField) true else it is KtNamedDeclaration && it != constructor && it.isPrivate()
        }
    }
}
