package me.haroldmartin.detektrules

import com.intellij.psi.PsiElement
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtClassBody
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtDeclaration
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.jetbrains.kotlin.psi.KtObjectDeclaration
import org.jetbrains.kotlin.psi.KtTypeAlias
import org.jetbrains.kotlin.psi.KtTypeParameterListOwner
import org.jetbrains.kotlin.psi.KtUserType

/**
 * Resolves a [KtUserType] syntactically within the same file without type resolution.
 *
 * Unqualified names walk enclosing scopes respecting Kotlin's lexical visibility: local classes
 * declared earlier in an enclosing block, member classes/objects/typealiases (including companion
 * object members), and enclosing type parameters (stopping type-parameter lookup at non-local,
 * non-`inner` class/object boundaries).
 *
 * Qualified names (such as `Screen.Tapped` or `Ui.Screen.Tapped`) resolve the outermost qualifier
 * in lexical scope and then step through nested classes, objects, companion objects, and
 * typealiases declared in the same file. Package-qualified references remain unresolved.
 */
internal fun KtUserType.resolveTypeInFile(): KtNamedDeclaration? {
    val segments = qualifierSegments() ?: return null
    val first = segments.firstOrNull()?.let { resolveUnqualifiedTypeInFile(it) }
    return first?.let { initial ->
        segments.drop(1).fold<String, KtNamedDeclaration?>(initial) { current, segment ->
            (current as? KtClassOrObject)?.memberType(segment)
        }
    }
}

private fun KtUserType.qualifierSegments(): List<String>? {
    val reversed = generateSequence(this) { it.qualifier }.map { it.referencedName }.toList()
    return if (reversed.any { it == null }) null else reversed.filterNotNull().asReversed()
}

internal fun PsiElement.resolveUnqualifiedTypeInFile(name: String): KtNamedDeclaration? =
    findTypeInEnclosingScopes(child = this, current = parent, name = name, areTypeParametersAllowed = true)

private tailrec fun findTypeInEnclosingScopes(
    child: PsiElement,
    current: PsiElement?,
    name: String,
    areTypeParametersAllowed: Boolean,
): KtNamedDeclaration? {
    if (current == null) return null
    val found = current.declaredTypeFor(child, name, areTypeParametersAllowed)
    return found ?: findTypeInEnclosingScopes(
        child = current,
        current = current.parent,
        name = name,
        areTypeParametersAllowed = areTypeParametersAllowed &&
            (current !is KtClassOrObject || current.hasOuterTypeParameters),
    )
}

private fun PsiElement.declaredTypeFor(
    child: PsiElement,
    name: String,
    areTypeParametersAllowed: Boolean,
): KtNamedDeclaration? = when (this) {
    is KtClassBody -> null
    is KtClassOrObject -> classScopedType(child, name, areTypeParametersAllowed)
    is KtBlockExpression -> localClassBefore(child, name)
    is KtFile -> declarations.firstTypeNamed(name)
    is KtTypeParameterListOwner -> typeParameters.takeIf { areTypeParametersAllowed }?.firstOrNull { it.name == name }
    else -> null
}

private fun KtClassOrObject.classScopedType(
    child: PsiElement,
    name: String,
    areTypeParametersAllowed: Boolean,
): KtNamedDeclaration? {
    val typeParam = typeParameters.takeIf { areTypeParametersAllowed }?.firstOrNull { it.name == name }
    val member = declarations.firstTypeNamed(name)
    val companionMember = companionObjects.firstNotNullOfOrNull { it.declarations.firstTypeNamed(name) }
    val primary = if (child is KtClassBody) member ?: typeParam else typeParam ?: member
    return primary ?: companionMember ?: takeIf { it.typeLookupName == name }
}

private fun KtClassOrObject.memberType(name: String): KtNamedDeclaration? = declarations.firstTypeNamed(name)

private fun KtBlockExpression.localClassBefore(child: PsiElement, name: String): KtClassOrObject? = statements
    .takeWhile { it !== child }
    .filterIsInstance<KtClassOrObject>()
    .lastOrNull { it.name == name }

private fun List<KtDeclaration>.firstTypeNamed(name: String): KtNamedDeclaration? =
    firstNotNullOfOrNull { declaration ->
        val typeDeclaration = when (declaration) {
            is KtClassOrObject -> declaration
            is KtTypeAlias -> declaration
            else -> null
        }
        typeDeclaration?.takeIf { it.typeLookupName == name }
    }

private val KtNamedDeclaration.typeLookupName: String?
    get() = name ?: "Companion".takeIf { (this as? KtObjectDeclaration)?.isCompanion() == true }

private val KtClassOrObject.hasOuterTypeParameters: Boolean
    get() = isLocal || (this as? KtClass)?.isInner() == true
