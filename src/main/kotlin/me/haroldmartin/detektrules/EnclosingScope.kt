package me.haroldmartin.detektrules

import com.intellij.psi.PsiElement
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtDeclaration
import org.jetbrains.kotlin.psi.KtEnumEntry
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtImportDirective
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.jetbrains.kotlin.psi.KtObjectDeclaration
import org.jetbrains.kotlin.psi.KtScript
import org.jetbrains.kotlin.psi.KtTypeAlias
import org.jetbrains.kotlin.psi.KtTypeParameter
import org.jetbrains.kotlin.psi.KtTypeParameterListOwner
import org.jetbrains.kotlin.psi.psiUtil.isPrivate

// An element on the way from a type reference to its file, entered from its direct child.
internal class EnclosingScope(
    val element: PsiElement,
    private val child: PsiElement? = null,
    private val areTypeParametersVisible: Boolean = true,
) {
    fun interface Visibility {
        fun isVisible(owner: KtClassOrObject, member: KtNamedDeclaration): Boolean
    }

    fun outer(): EnclosingScope? = element.parent?.let { parent ->
        EnclosingScope(
            element = parent,
            child = element,
            areTypeParametersVisible = areTypeParametersVisible &&
                (element !is KtClassOrObject || element.hasOuterTypeParameters),
        )
    }

    // In lookup order. A class isn't a scope for its own name: the scope that declares the class has it.
    fun typesNamed(name: String, visibility: Visibility): List<KtNamedDeclaration> = when (element) {
        is KtClassOrObject -> {
            val members = element.declarations + element.companionObjects.flatMap { it.declarations }
            element.visibleTypeParameters().filter { it.name == name } + members.typesNamed(name)
        }

        is KtBlockExpression -> {
            if (element.parent is KtScript) emptyList() else element.localClasses().typesNamed(name).asReversed()
        }

        is KtFile -> {
            element.importedOrDeclaredTypes(name, visibility)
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

internal fun KtNamedDeclaration.nestedType(
    names: List<String>,
    visibility: EnclosingScope.Visibility,
): KtNamedDeclaration? = names.fold<String, KtNamedDeclaration?>(this) { current, name ->
    (current as? KtClassOrObject)?.visibleMemberType(name, visibility)
}

internal fun KtClassOrObject.visibleMemberType(
    name: String,
    visibility: EnclosingScope.Visibility,
): KtNamedDeclaration? = declarations.typesNamed(name).firstOrNull { visibility.isVisible(owner = this, member = it) }

// An explicit import comes before the file's own declarations. One from another file could be of any type, so it hides
// a declaration with the same name.
private fun KtFile.importedOrDeclaredTypes(
    name: String,
    visibility: EnclosingScope.Visibility,
): List<KtNamedDeclaration> {
    val imports = importDirectives.filter { it.importedName?.asString() == name }
    val imported = imports.mapNotNull { importedType(it, visibility) }
    return if (imported.isEmpty() && imports.isNotEmpty()) {
        emptyList()
    } else {
        imported + topLevelDeclarations.typesNamed(name)
    }
}

// The type in this file that the import names.
private fun KtFile.importedType(
    directive: KtImportDirective,
    visibility: EnclosingScope.Visibility,
): KtNamedDeclaration? {
    val packageSegments = packageFqName.pathSegments()
    val segments = directive.importedFqName?.pathSegments().orEmpty()
    val names = segments.drop(packageSegments.size).map { it.asString() }
    return names.firstOrNull()?.takeIf { segments.take(packageSegments.size) == packageSegments }?.let { name ->
        topLevelDeclarations.typesNamed(name).firstNotNullOfOrNull { target ->
            target.nestedType(names.drop(1)) { owner, member ->
                !member.isPrivate() && visibility.isVisible(owner = owner, member = member)
            }
        }
    }
}

private val KtFile.topLevelDeclarations: List<KtDeclaration>
    get() = script?.declarations ?: declarations

private fun List<KtDeclaration>.typesNamed(name: String): List<KtNamedDeclaration> =
    filterIsInstance<KtNamedDeclaration>().filter { it.isTypeDeclaration && it.typeLookupName == name }

private val KtNamedDeclaration.isTypeDeclaration: Boolean
    get() = when (this) {
        is KtEnumEntry -> false
        is KtClassOrObject, is KtTypeAlias -> true
        else -> false
    }

private val KtNamedDeclaration.typeLookupName: String?
    get() = name ?: "Companion".takeIf { (this as? KtObjectDeclaration)?.isCompanion() == true }

private val KtClassOrObject.hasOuterTypeParameters: Boolean
    get() = isLocal || (this as? KtClass)?.isInner() == true
