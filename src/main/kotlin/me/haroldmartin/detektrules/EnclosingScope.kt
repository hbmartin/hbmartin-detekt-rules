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
import org.jetbrains.kotlin.psi.KtScript
import org.jetbrains.kotlin.psi.KtTypeAlias
import org.jetbrains.kotlin.psi.KtTypeParameter
import org.jetbrains.kotlin.psi.KtTypeParameterListOwner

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
// a declaration with the same name, while a non-type or inaccessible declaration in this file does not.
private fun KtFile.importedOrDeclaredTypes(
    name: String,
    visibility: EnclosingScope.Visibility,
): List<KtNamedDeclaration> {
    val imports = importDirectives.filter { it.importedName?.asString() == name }
    val resolved = imports.map { resolveImport(it, visibility) }
    val imported = resolved.mapNotNull { it.first }
    val hasExternalImport = resolved.any { !it.second }
    return if (imported.isEmpty() && hasExternalImport) {
        emptyList()
    } else {
        imported + topLevelDeclarations.typesNamed(name)
    }
}

// Resolves a same-file import, returning (visibleType, isSameFile).
private fun KtFile.resolveImport(
    directive: KtImportDirective,
    visibility: EnclosingScope.Visibility,
): Pair<KtNamedDeclaration?, Boolean> {
    val packageSegments = packageFqName.pathSegments()
    val segments = directive.importedFqName?.pathSegments().orEmpty()
    val names = segments.drop(packageSegments.size)
        .map { it.asString() }
        .takeIf { segments.take(packageSegments.size) == packageSegments }
        .orEmpty()
    val first = names.firstOrNull() ?: return null to false
    val topLevelTypes = topLevelDeclarations.typesNamed(first)
    val isSameFile = if (names.size > 1) {
        topLevelTypes.isNotEmpty()
    } else {
        topLevelTypes.isNotEmpty() || topLevelDeclarations.any { it is KtNamedDeclaration && it.name == first }
    }
    val target = topLevelTypes.firstNotNullOfOrNull { it.nestedType(names.drop(1), visibility) }
    return target to isSameFile
}

private val KtFile.topLevelDeclarations: List<KtDeclaration>
    get() = script?.declarations ?: declarations

private fun List<KtDeclaration>.typesNamed(name: String): List<KtNamedDeclaration> =
    filterIsInstance<KtNamedDeclaration>().filter { it.isTypeDeclaration && it.name == name }

private val KtNamedDeclaration.isTypeDeclaration: Boolean
    get() = when (this) {
        is KtEnumEntry -> false
        is KtClassOrObject, is KtTypeAlias -> true
        else -> false
    }

private val KtClassOrObject.hasOuterTypeParameters: Boolean
    get() = isLocal || (this as? KtClass)?.isInner() == true
