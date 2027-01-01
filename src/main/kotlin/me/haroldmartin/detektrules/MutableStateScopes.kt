package me.haroldmartin.detektrules

import com.intellij.psi.PsiElement
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtAnonymousInitializer
import org.jetbrains.kotlin.psi.KtBackingField
import org.jetbrains.kotlin.psi.KtCallableDeclaration
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtDeclarationWithBody
import org.jetbrains.kotlin.psi.KtDestructuringDeclaration
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.jetbrains.kotlin.psi.KtObjectDeclaration
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtPrimaryConstructor
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.psiUtil.isAncestor
import org.jetbrains.kotlin.psi.psiUtil.isPrivate
import org.jetbrains.kotlin.psi.psiUtil.parents
import org.jetbrains.kotlin.psi.psiUtil.parentsWithSelf

// A local binding stays local even in a private function. A declaration's signature is checked
// separately from its body, so allowing local work never hides a mutable return type.
internal class MutableStateScopes(
    private val isPrivateAllowed: Boolean,
    val isLocalAllowed: Boolean,
    private val hasExposedOverrideResult: (KtCallableDeclaration) -> Boolean = { false },
) {
    fun allows(element: PsiElement): Boolean = when {
        !isLocalAllowed && !isPrivateAllowed -> false

        isLocalWork(element) -> isLocalAllowed

        isEffectivelyPrivate(element) -> isPrivateAllowed

        // Neither local nor private. What an object literal or a local class passes to its supertype is still a
        // temporary of the code that creates the object, so it counts as local work.
        else -> isLocalAllowed && element.parents.filterIsInstance<KtClassOrObject>()
            .firstOrNull { it.isUnnameableClass() }
            ?.declaresAsMember(element) == false
    }

    // A member is judged as a member of its class, wherever that class is declared. So the search for local work
    // ends at the class whose body or primary constructor declares the element. The arguments of an object
    // literal's supertype call are outside it and belong to the enclosing code.
    private fun isLocalWork(element: PsiElement): Boolean = element.parents
        .takeWhile { !it.declaresAsMember(element) }
        .any { it.containsLocalWork(element) }

    private fun PsiElement.declaresAsMember(element: PsiElement): Boolean = this is KtClassOrObject &&
        listOf(body, primaryConstructor).any { it?.isAncestor(element, strict = false) == true }

    private fun PsiElement.containsLocalWork(element: PsiElement): Boolean = when (this) {
        is KtDeclarationWithBody -> bodyExpression?.isAncestor(element, strict = false) == true &&
            (hasBlockBody() || !isPrivateAllowed || !isEffectivelyPrivate(this) || bindsLocally(element))

        is KtAnonymousInitializer -> body?.isAncestor(element, strict = false) == true

        else -> false
    }

    // An expression body or a lambda yields the value of the private declaration it belongs to. A `val`, `var` or
    // destructuring declared on the way is a local binding like one in a block body. Lambda and loop parameters
    // are not.
    private fun PsiElement.bindsLocally(element: PsiElement): Boolean = element.parentsWithSelf
        .takeWhile { it != this }
        .any { it.isLocalBinding() }

    private fun PsiElement.isLocalBinding(): Boolean = when (this) {
        is KtProperty -> isLocal
        is KtDestructuringDeclaration -> parent !is KtParameter
        else -> false
    }

    private fun isEffectivelyPrivate(element: PsiElement): Boolean {
        // A private constructor can declare a public property.
        val constructor = element.parents.filterIsInstance<KtParameter>().firstOrNull {
            it.hasValOrVar() && !it.isPrivate() && it.typeReference?.isAncestor(element, strict = false) == true
        }?.ownerFunction as? KtPrimaryConstructor
        val isDeclaredPrivate = element.parentsWithSelf.any {
            if (it is KtBackingField) true else it is KtNamedDeclaration && it != constructor && it.isPrivate()
        }
        // The innermost class that declares the element decides. An enclosing one only sees its own member around it.
        val owner = element.parents.filterIsInstance<KtClassOrObject>().firstOrNull { it.declaresAsMember(element) }
        return isDeclaredPrivate || owner?.grantsMemberPrivacy(element) == true
    }

    // An override can be reached through its supertype even when the implementing class cannot be named.
    private fun KtClassOrObject.grantsMemberPrivacy(element: PsiElement): Boolean {
        if (!isUnnameableClass()) return false
        val member = element.parentsWithSelf.takeWhile { it != this }
            .filterIsInstance<KtCallableDeclaration>()
            .firstOrNull { it.isOverrideIn(this) }
        val isNewResult = member != null && member.holdsResult(element) && hasExposedOverrideResult(member)
        return !isNewResult
    }

    private fun KtCallableDeclaration.isOverrideIn(owner: KtClassOrObject): Boolean {
        val constructor = owner.primaryConstructor
        val isConstructorProperty = this is KtParameter && hasValOrVar() && constructor != null &&
            ownerFunction == constructor
        return hasModifier(KtTokens.OVERRIDE_KEYWORD) && (parent == owner.body || isConstructorProperty)
    }

    // An override takes its receiver and parameters over from the supertype. Only its result can differ. The default
    // value of a constructor property belongs to the constructor.
    private fun KtCallableDeclaration.holdsResult(element: PsiElement): Boolean = if (this is KtParameter) {
        element == this || typeReference?.isAncestor(element, strict = false) == true
    } else {
        listOf(receiverTypeReference, valueParameterList, typeParameterList, typeConstraintList, modifierList)
            .none { it?.isAncestor(element, strict = false) == true }
    }

    private fun PsiElement.isUnnameableClass(): Boolean =
        this is KtClassOrObject && (isLocal || (this as? KtObjectDeclaration)?.isObjectLiteral() == true)
}
