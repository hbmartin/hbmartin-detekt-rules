package me.haroldmartin.detektrules

import com.intellij.psi.PsiElement
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtDeclaration
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.jetbrains.kotlin.psi.KtObjectDeclaration
import org.jetbrains.kotlin.psi.KtScript
import org.jetbrains.kotlin.psi.KtTypeAlias
import org.jetbrains.kotlin.psi.KtTypeParameter
import org.jetbrains.kotlin.psi.KtTypeParameterListOwner
import org.jetbrains.kotlin.psi.KtUserType
import org.jetbrains.kotlin.psi.psiUtil.containingClassOrObject
import org.jetbrains.kotlin.psi.psiUtil.isAncestor
import org.jetbrains.kotlin.psi.psiUtil.isPrivate

/**
 * Resolves a [KtUserType] syntactically within the same file without type resolution.
 *
 * Unqualified names walk enclosing scopes respecting Kotlin's lexical visibility: local classes
 * declared earlier in an enclosing block, enclosing type parameters (stopping type-parameter lookup
 * at non-local, non-`inner` class/object boundaries), member classes/objects/typealiases (including
 * companion object members), and the declarations of the file or script. A class's own type
 * parameters come before its members.
 *
 * Qualified names (such as `Screen.Tapped` or `Ui.Screen.Tapped`) look up the outermost qualifier
 * the same way and then step through nested classes, objects, companion objects, and typealiases
 * declared in the same file. Like Kotlin, the lookup skips a nearer declaration that has no such
 * nested type visible from here. Package-qualified references remain unresolved.
 */
internal fun KtUserType.resolveTypeInFile(): KtNamedDeclaration? {
    val segments = qualifierSegments().orEmpty()
    val nestedNames = segments.drop(1)
    return segments.firstOrNull()?.let { name ->
        typesInScope(name).firstNotNullOfOrNull { it.nestedType(nestedNames, reference = this) }
    }
}

internal fun PsiElement.resolveUnqualifiedTypeInFile(name: String): KtNamedDeclaration? =
    typesInScope(name).firstOrNull()

private fun KtUserType.qualifierSegments(): List<String>? {
    val reversed = generateSequence(this) { it.qualifier }.map { it.referencedName }.toList()
    return if (reversed.any { it == null }) null else reversed.filterNotNull().asReversed()
}

private fun KtNamedDeclaration.nestedType(names: List<String>, reference: PsiElement): KtNamedDeclaration? =
    names.fold<String, KtNamedDeclaration?>(this) { current, name ->
        (current as? KtClassOrObject)?.visibleMemberType(name, reference)
    }

private fun KtClassOrObject.visibleMemberType(name: String, reference: PsiElement): KtNamedDeclaration? {
    // The class around a companion object can see its private members.
    val privateScope = if ((this as? KtObjectDeclaration)?.isCompanion() == true) containingClassOrObject else this
    return declarations.types().firstOrNull {
        it.typeLookupName == name && (!it.isPrivate() || privateScope?.isAncestor(reference) == true)
    }
}

// Every type declared under this name in an enclosing scope, nearest first.
private fun PsiElement.typesInScope(name: String): Sequence<KtNamedDeclaration> =
    generateSequence(EnclosingScope(element = this, child = null, areTypeParametersVisible = true)) { it.outer() }
        .flatMap { it.types() }
        .filter { it.typeLookupName == name }

// An element on the way from a type reference to its file, entered from its direct child.
private class EnclosingScope(
    private val element: PsiElement,
    private val child: PsiElement?,
    private val areTypeParametersVisible: Boolean,
) {
    fun outer(): EnclosingScope? = element.parent?.let { parent ->
        EnclosingScope(
            element = parent,
            child = element,
            areTypeParametersVisible = areTypeParametersVisible &&
                (element !is KtClassOrObject || element.hasOuterTypeParameters),
        )
    }

    // In lookup order. A class isn't a scope for its own name: the scope that declares the class has it.
    fun types(): List<KtNamedDeclaration> = when (element) {
        is KtClassOrObject -> {
            element.visibleTypeParameters() + element.declarations.types() +
                element.companionObjects.flatMap { it.declarations.types() }
        }

        is KtBlockExpression -> {
            element.localClasses()
        }

        is KtFile, is KtScript -> {
            element.declarations.types()
        }

        is KtTypeParameterListOwner -> {
            element.visibleTypeParameters()
        }

        else -> {
            emptyList()
        }
    }

    private fun KtTypeParameterListOwner.visibleTypeParameters(): List<KtTypeParameter> =
        if (areTypeParametersVisible) typeParameters else emptyList()

    // The classes declared up to and including the statement that holds the reference, which may be a class itself.
    private fun KtBlockExpression.localClasses(): List<KtClassOrObject> =
        (statements.takeWhile { it !== child } + listOfNotNull(child)).filterIsInstance<KtClassOrObject>().asReversed()
}

private fun List<KtDeclaration>.types(): List<KtNamedDeclaration> =
    filterIsInstance<KtNamedDeclaration>().filter { it is KtClassOrObject || it is KtTypeAlias }

private val KtNamedDeclaration.typeLookupName: String?
    get() = name ?: "Companion".takeIf { (this as? KtObjectDeclaration)?.isCompanion() == true }

private val KtClassOrObject.hasOuterTypeParameters: Boolean
    get() = isLocal || (this as? KtClass)?.isInner() == true
