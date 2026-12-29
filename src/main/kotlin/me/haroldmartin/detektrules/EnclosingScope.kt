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

// An element on the way from a type reference to its file, entered from its direct child.
internal class EnclosingScope(
    val element: PsiElement,
    private val child: PsiElement? = null,
    private val areTypeParametersVisible: Boolean = true,
) {
    // Whether a member can be used from a reference. UNKNOWN where that depends on a class this file doesn't declare.
    enum class Access { VISIBLE, HIDDEN, UNKNOWN }

    fun interface Visibility {
        fun accessTo(owner: KtClassOrObject, member: KtNamedDeclaration): Access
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
): KtNamedDeclaration? = declarations.typesNamed(name).firstOrNull {
    visibility.accessTo(owner = this, member = it) == EnclosingScope.Access.VISIBLE
}

// An explicit import comes before the file's own declarations. It hides a declaration with the same name unless this
// file shows that it names no type that can be used here.
private fun KtFile.importedOrDeclaredTypes(
    name: String,
    visibility: EnclosingScope.Visibility,
): List<KtNamedDeclaration> {
    val imports = importDirectives.filter { it.importedName?.asString() == name }.map { resolveImport(it, visibility) }
    val imported = imports.mapNotNull { it.first }
    val isEveryImportKnown = imports.all { it.second }
    return if (imported.isEmpty() && !isEveryImportKnown) {
        emptyList()
    } else {
        imported + topLevelDeclarations.typesNamed(name)
    }
}

// The visible type of this file that an import names, with whether this file shows everything the import can name.
// It doesn't for a name from another package, nor for a top-level name of this package that no type here has: another
// file can declare that type, even when this file has a function or property with the name.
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
    val owners = names.firstOrNull()?.let { topLevelDeclarations.typesNamed(it) }.orEmpty()
    val memberNames = names.drop(1)
    val type = owners.firstNotNullOfOrNull { it.nestedType(memberNames, visibility) }
    val possibleType = owners.firstNotNullOfOrNull { it.nestedType(memberNames, visibility.orUnknown()) }
    val isSureToNameNoType = possibleType == null && owners.any { it.hasMember(memberNames) }
    return type to (type != null || isSureToNameNoType)
}

// Whether this type has a member of any kind and visibility at the end of these names. An import can't name a type that
// an object inherits, so a name the object doesn't declare is taken for a function or property of a supertype, in
// this file or another. Where the type has no member, the import can go to a package with the type's name.
private fun KtNamedDeclaration.hasMember(names: List<String>): Boolean {
    val owner = nestedType(names.dropLast(1)) { _, _ -> EnclosingScope.Access.VISIBLE } as? KtClassOrObject
    val members = owner?.declarations.orEmpty().filterIsInstance<KtNamedDeclaration>()
    val isObjectWithSupertypes = owner is KtObjectDeclaration && owner.superTypeListEntries.isNotEmpty()
    return names.isNotEmpty() && (isObjectWithSupertypes || members.any { it.name == names.lastOrNull() })
}

// Counts a member as visible unless it is sure to be hidden.
private fun EnclosingScope.Visibility.orUnknown() = EnclosingScope.Visibility { owner, member ->
    accessTo(owner, member).takeIf { it == EnclosingScope.Access.HIDDEN } ?: EnclosingScope.Access.VISIBLE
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
