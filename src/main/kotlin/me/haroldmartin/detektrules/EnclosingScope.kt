package me.haroldmartin.detektrules

import com.intellij.psi.PsiElement
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtDeclaration
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtImportDirective
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.jetbrains.kotlin.psi.KtObjectDeclaration
import org.jetbrains.kotlin.psi.KtScript
import org.jetbrains.kotlin.psi.KtTypeAlias
import org.jetbrains.kotlin.psi.KtTypeParameter
import org.jetbrains.kotlin.psi.KtTypeParameterListOwner
import org.jetbrains.kotlin.psi.psiUtil.containingClassOrObject
import org.jetbrains.kotlin.psi.psiUtil.isAncestor
import org.jetbrains.kotlin.psi.psiUtil.isPrivate

// An element on the way from a type reference to its file, entered from its direct child.
internal class EnclosingScope(
    val element: PsiElement,
    private val child: PsiElement? = null,
    private val areTypeParametersVisible: Boolean = true,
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
    fun typesNamed(name: String): List<KtNamedDeclaration> = when (element) {
        is KtClassOrObject -> {
            val members = element.declarations + element.companionObjects.flatMap { it.declarations }
            element.visibleTypeParameters().filter { it.name == name } + members.typesNamed(name)
        }

        is KtBlockExpression -> {
            element.localClasses().typesNamed(name).asReversed()
        }

        is KtFile -> {
            element.importedOrDeclaredTypes(name)
        }

        is KtScript -> {
            element.declarations.typesNamed(name)
        }

        is KtTypeParameterListOwner -> {
            element.visibleTypeParameters().filter { it.name == name }
        }

        else -> {
            emptyList()
        }
    }

    private fun KtTypeParameterListOwner.visibleTypeParameters(): List<KtTypeParameter> =
        if (areTypeParametersVisible) typeParameters else emptyList()

    // The classes declared up to and including the statement that holds the reference, which may be a class itself.
    private fun KtBlockExpression.localClasses(): List<KtClassOrObject> =
        (statements.takeWhile { it !== child } + listOfNotNull(child)).filterIsInstance<KtClassOrObject>()
}

internal fun KtNamedDeclaration.nestedType(names: List<String>, reference: PsiElement): KtNamedDeclaration? =
    names.fold<String, KtNamedDeclaration?>(this) { current, name ->
        (current as? KtClassOrObject)?.visibleMemberType(name, reference)
    }

internal fun KtClassOrObject.visibleMemberType(name: String, reference: PsiElement): KtNamedDeclaration? {
    // The class around a companion object can see its private members.
    val privateScope = if ((this as? KtObjectDeclaration)?.isCompanion() == true) containingClassOrObject else this
    return declarations.typesNamed(name).firstOrNull {
        !it.isPrivate() || privateScope?.isAncestor(reference) == true
    }
}

// An explicit import comes before the file's own declarations. One from another file could be of any type, so it hides
// a declaration with the same name.
private fun KtFile.importedOrDeclaredTypes(name: String): List<KtNamedDeclaration> {
    val imports = importDirectives.filter { it.importedName?.asString() == name }
    val imported = imports.mapNotNull { importedType(it) }
    return if (imported.isEmpty() && imports.isNotEmpty()) emptyList() else imported + declarations.typesNamed(name)
}

// The type in this file that the import names.
private fun KtFile.importedType(directive: KtImportDirective): KtNamedDeclaration? {
    val packageSegments = packageFqName.pathSegments()
    val segments = directive.importedFqName?.pathSegments().orEmpty()
    val names = segments.drop(packageSegments.size).map { it.asString() }
    return names.firstOrNull()?.takeIf { segments.take(packageSegments.size) == packageSegments }?.let { name ->
        declarations.typesNamed(name).firstNotNullOfOrNull { it.nestedType(names.drop(1), reference = directive) }
    }
}

private fun List<KtDeclaration>.typesNamed(name: String): List<KtNamedDeclaration> =
    filterIsInstance<KtNamedDeclaration>()
        .filter { (it is KtClassOrObject || it is KtTypeAlias) && it.typeLookupName == name }

private val KtNamedDeclaration.typeLookupName: String?
    get() = name ?: "Companion".takeIf { (this as? KtObjectDeclaration)?.isCompanion() == true }

private val KtClassOrObject.hasOuterTypeParameters: Boolean
    get() = isLocal || (this as? KtClass)?.isInner() == true
