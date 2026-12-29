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
    // Whether a member can be used from a reference. UNKNOWN where that depends on a class this file doesn't declare.
    enum class Access { VISIBLE, HIDDEN, UNKNOWN }

    fun interface Visibility {
        fun accessTo(owner: KtClassOrObject, member: KtNamedDeclaration): Access
    }

    // Whether an object inherits a non-type member with this name from same-file supertypes.
    fun interface Supertypes {
        fun hasInheritedCallable(owner: KtObjectDeclaration, name: String): Boolean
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
    fun typesNamed(name: String, visibility: Visibility, supertypes: Supertypes): List<KtNamedDeclaration> =
        when (element) {
            is KtClassOrObject -> {
                val members = element.declarations + element.companionObjects.flatMap { it.declarations }
                element.visibleTypeParameters().filter { it.name == name } + members.typesNamed(name)
            }

            is KtBlockExpression -> {
                if (element.parent is KtScript) emptyList() else element.localClasses().typesNamed(name).asReversed()
            }

            is KtFile -> {
                element.importedOrDeclaredTypes(name, visibility, supertypes)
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

// Resolves a package-qualified type name (such as `com.example.Defaults`) against this file's top-level types.
internal fun KtFile.samePackageType(
    segments: List<String>,
    visibility: EnclosingScope.Visibility,
): KtNamedDeclaration? {
    val packageSegments = packageFqName.pathSegments().map { it.asString() }
    val names = segments.drop(packageSegments.size)
        .takeIf { packageSegments.isNotEmpty() && segments.take(packageSegments.size) == packageSegments }
        .orEmpty()
    val owners = names.firstOrNull()?.let { topLevelDeclarations.typesNamed(it) }.orEmpty()
    return owners.firstNotNullOfOrNull { it.nestedType(names.drop(1), visibility) }
}

// An explicit import comes before the file's own declarations. It hides a declaration with the same name unless this
// file shows that it names no type that can be used here.
private fun KtFile.importedOrDeclaredTypes(
    name: String,
    visibility: EnclosingScope.Visibility,
    supertypes: EnclosingScope.Supertypes,
): List<KtNamedDeclaration> {
    val imports = importDirectives
        .filter { it.importedName?.asString() == name }
        .map { resolveImport(it, visibility, supertypes) }
    val imported = imports.mapNotNull { it.first }
    val isEveryImportKnown = imports.all { it.second }
    return if (isEveryImportKnown) imported + topLevelDeclarations.typesNamed(name) else imported
}

// The visible type of this file that an import names, with whether this file shows everything the import can name.
// It doesn't for a name from another package, nor for a top-level name of this package that no type here has: another
// file can declare that type, even when this file has a function or property with the name.
private fun KtFile.resolveImport(
    directive: KtImportDirective,
    visibility: EnclosingScope.Visibility,
    supertypes: EnclosingScope.Supertypes,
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
    if (type != null) return type to true
    val isSureToNameNoType = owners.any { it.hasMember(memberNames, supertypes) } &&
        owners.all { it.nestedType(memberNames, visibility.orUnknown()) == null }
    return null to isSureToNameNoType
}

// Whether this type has a member at the end of these names: any declaration directly on the type, or a non-type
// member that an object (including a companion object) inherits from Any or from same-file supertypes. This is a
// syntactic heuristic—when no member is found here, the import may instead target a subpackage with the type's name.
private fun KtNamedDeclaration.hasMember(names: List<String>, supertypes: EnclosingScope.Supertypes): Boolean {
    val owner = nestedType(names.dropLast(1)) { _, _ -> EnclosingScope.Access.VISIBLE } as? KtClassOrObject
    val targetName = names.lastOrNull() ?: return false
    val hasDirectMember = owner?.declarations.orEmpty().any { it is KtNamedDeclaration && it.name == targetName }
    return if (hasDirectMember) {
        true
    } else {
        owner is KtObjectDeclaration &&
            (targetName in ANY_MEMBERS || supertypes.hasInheritedCallable(owner, targetName))
    }
}

private val ANY_MEMBERS = setOf("equals", "hashCode", "toString")

// Whether this class or interface declares an inheritable non-type member with this name.
internal fun KtClass.declaresCallable(name: String): Boolean =
    declarations.asSequence().filterIsInstance<KtNamedDeclaration>().any {
        !it.isTypeDeclaration && !it.isPrivate() && it.name == name
    } || primaryConstructorParameters.any {
        it.hasValOrVar() && !it.isPrivate() && it.name == name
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
