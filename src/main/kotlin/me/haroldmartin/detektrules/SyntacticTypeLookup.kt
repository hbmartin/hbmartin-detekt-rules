package me.haroldmartin.detektrules

import com.intellij.psi.PsiElement
import me.haroldmartin.detektrules.EnclosingScope.Access
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.jetbrains.kotlin.psi.KtObjectDeclaration
import org.jetbrains.kotlin.psi.KtSuperTypeCallEntry
import org.jetbrains.kotlin.psi.KtSuperTypeEntry
import org.jetbrains.kotlin.psi.KtTypeAlias
import org.jetbrains.kotlin.psi.KtUserType
import org.jetbrains.kotlin.psi.psiUtil.containingClassOrObject
import org.jetbrains.kotlin.psi.psiUtil.isAncestor
import org.jetbrains.kotlin.psi.psiUtil.isPrivate
import org.jetbrains.kotlin.psi.psiUtil.isProtected
import org.jetbrains.kotlin.psi.psiUtil.parentsWithSelf

/**
 * Resolves a [KtUserType] syntactically within the same file without type resolution.
 *
 * Unqualified names walk enclosing scopes respecting Kotlin's lexical visibility: local classes
 * declared earlier in an enclosing block, enclosing type parameters (stopping type-parameter lookup
 * at non-local, non-`inner` class/object boundaries), member classes/objects/typealiases (including
 * companion object members), member types inherited from superclasses, explicit imports, and the
 * declarations of the file or script. A class's own type parameters come before its members.
 *
 * Qualified names (such as `Screen.Tapped` or `Ui.Screen.Tapped`) look up the outermost qualifier
 * the same way and then step through nested classes, objects, companion objects, and typealiases
 * declared in the same file. Like Kotlin, the lookup skips a nearer declaration that has no such
 * nested type visible from here. Package-qualified references remain unresolved.
 *
 * A name imported from another file remains unresolved—for both plain and qualified references—even
 * if this file declares a type with that name, since nothing here shows what the imported symbol
 * declares. The same holds when another file may still supply or expose a type for the import: a
 * top-level name of this package that no type here has, a member name not found on a same-file type
 * (which could name a subpackage), or a protected type of this file used in a class whose
 * superclass this file doesn't declare. A superclass in another file is ignored for the same reason.
 */
internal fun KtUserType.resolveTypeInFile(): KtNamedDeclaration? = TypeLookup().resolve(this, EnclosingScope(this))

internal fun PsiElement.resolveUnqualifiedTypeInFile(name: String): KtNamedDeclaration? =
    TypeLookup().typesNamed(name, EnclosingScope(this)).firstOrNull()

// The state of one lookup, which can need further lookups to find superclasses.
private class TypeLookup {
    @Suppress("AvoidMutableCollections")
    private val superclasses = mutableMapOf<KtClassOrObject, List<KtClass>>()

    @Suppress("AvoidMutableCollections")
    private val supertypes = mutableMapOf<KtClassOrObject, List<KtClass>?>()

    @Suppress("AvoidMutableCollections")
    private val subclassesInQuestion = mutableSetOf<KtClassOrObject>()

    fun resolve(type: KtUserType, scope: EnclosingScope): KtNamedDeclaration? {
        val segments = type.qualifierSegments().orEmpty()
        val nestedNames = segments.drop(1)
        return segments.firstOrNull()?.let { name ->
            typesNamed(name, scope).firstNotNullOfOrNull { candidate ->
                candidate.nestedType(nestedNames) { owner, member -> accessTo(owner, member, reference = type) }
            }
        }
    }

    // Every type with this name in this scope and the ones around it, nearest first.
    fun typesNamed(name: String, scope: EnclosingScope): Sequence<KtNamedDeclaration> =
        generateSequence(scope) { it.outer() }.flatMap { enclosing ->
            val scopeTypes = enclosing.typesNamed(
                name = name,
                visibility = { owner, member -> accessTo(owner, member, reference = scope.element) },
                supertypes = ::supertypesOf,
            )
            scopeTypes.asSequence() + inheritedTypes(name, enclosing.element)
        }

    // Kotlin inherits nested types from superclasses, but not from interfaces or a superclass's companion object.
    private fun inheritedTypes(name: String, element: PsiElement): Sequence<KtNamedDeclaration> = sequence {
        if (element is KtClassOrObject) {
            yieldAll(
                superclassesOf(element).mapNotNull { superclass ->
                    superclass.visibleMemberType(name) { owner, member ->
                        accessTo(owner, member, reference = element)
                    }
                },
            )
        }
    }

    private fun accessTo(owner: KtClassOrObject, member: KtNamedDeclaration, reference: PsiElement): Access = when {
        member.isPrivate() -> {
            // The class around a companion object can see its private members.
            val privateScope = if ((owner as? KtObjectDeclaration)?.isCompanion() == true) {
                owner.containingClassOrObject
            } else {
                owner
            }
            if (privateScope?.isAncestor(reference) == true) Access.VISIBLE else Access.HIDDEN
        }

        member.isProtected() -> {
            protectedAccess(owner, reference)
        }

        else -> {
            Access.VISIBLE
        }
    }

    // A class sees the protected members of its superclasses, and so do the classes inside it.
    private fun protectedAccess(owner: KtClassOrObject, reference: PsiElement): Access {
        val subclasses = reference.parentsWithSelf.filterIsInstance<KtClassOrObject>().toList()
        return when {
            owner.isAncestor(reference) || subclasses.any { owner in superclassesOf(it) } -> Access.VISIBLE
            owner.canHaveSubclasses() && subclasses.any(::hasSuperclassOutOfSight) -> Access.UNKNOWN
            else -> Access.HIDDEN
        }
    }

    // A superclass that this file doesn't declare could extend any class in it. Circular code asks about the same
    // class again before the answer is known.
    private fun hasSuperclassOutOfSight(subclass: KtClassOrObject): Boolean = subclassesInQuestion.add(subclass) &&
        findSuperclassOutOfSight(subclass).also { subclassesInQuestion.remove(subclass) }

    private fun findSuperclassOutOfSight(subclass: KtClassOrObject): Boolean {
        val last = superclassesOf(subclass).lastOrNull() ?: subclass
        val scope = last.takeUnless { (it as? KtClass)?.isInterface() == true }?.let { EnclosingScope(it).outer() }
        return scope != null && last.possibleSuperclassTypes().any { resolveClass(it, scope) == null }
    }

    // All classes and interfaces this type extends or implements, or null where this file doesn't declare them all.
    private fun supertypesOf(type: KtClassOrObject): List<KtClass>? {
        val scope = EnclosingScope(type).outer()
        if (type in supertypes || scope == null) return supertypes[type]
        // An import of an object's member, or circular code, asks for the same type again before the answer is known.
        supertypes[type] = null
        val entries = type.superTypeListEntries
        val known = entries.asSequence()
            .map { entry -> entry.typeAsUserType?.let { resolveClass(it, scope) } }
            .map { supertype -> supertype?.let(::supertypesOf)?.plus(supertype) }
            .takeWhile { it != null }
            .filterNotNull()
            .toList()
        val found = known.flatten().distinct().takeIf { known.size == entries.size }
        // An unknown answer can come from such a question, so it isn't kept.
        if (found == null) supertypes.remove(type) else supertypes[type] = found
        return found
    }

    // Nearest first, as far as this file declares them.
    private fun superclassesOf(subclass: KtClassOrObject): List<KtClass> =
        superclasses[subclass] ?: findSuperclasses(subclass)

    private fun findSuperclasses(subclass: KtClassOrObject): List<KtClass> {
        val scope = subclass.takeUnless { (it as? KtClass)?.isInterface() == true }?.let { EnclosingScope(it).outer() }
            ?: return emptyList()
        // Circular code asks for the same class again before the answer is known.
        superclasses[subclass] = emptyList()
        val superclass = subclass.possibleSuperclassTypes().firstNotNullOfOrNull { type ->
            resolveClass(type, scope)?.takeUnless { it.isInterface() || it == subclass }
        }
        val found = (listOfNotNull(superclass) + superclass?.let(::superclassesOf).orEmpty())
            .filterNot { it == subclass }
        superclasses[subclass] = found
        return found
    }

    private tailrec fun resolveClass(
        type: KtUserType,
        scope: EnclosingScope,
        followed: Set<KtTypeAlias> = emptySet(),
    ): KtClass? {
        val declaration = resolve(type, scope)
        val alias = (declaration as? KtTypeAlias)?.takeUnless { it in followed }
        val target = alias?.getTypeReference()?.typeElement as? KtUserType
        return if (alias == null || target == null) {
            declaration as? KtClass
        } else {
            resolveClass(target, EnclosingScope(target), followed + alias)
        }
    }
}

private fun KtUserType.qualifierSegments(): List<String>? {
    val reversed = generateSequence(this) { it.qualifier }.map { it.referencedName }.toList()
    return if (reversed.any { it == null }) null else reversed.filterNotNull().asReversed()
}

// Only an expect class, or a non-enum class whose constructors are all secondary, can name its superclass without
// calling it. Elsewhere (including `by` delegates and enums) an uncalled type is an interface, even if this file
// has a class with the same name.
private fun KtClassOrObject.possibleSuperclassTypes(): List<KtUserType> {
    if ((this as? KtClass)?.isEnum() == true) return emptyList()
    val calls = superTypeListEntries.filterIsInstance<KtSuperTypeCallEntry>()
    val hasOnlySecondaryConstructors = secondaryConstructors.isNotEmpty() && primaryConstructor == null
    val uncalled = if (hasOnlySecondaryConstructors || isExpect()) {
        superTypeListEntries.filterIsInstance<KtSuperTypeEntry>()
    } else {
        emptyList()
    }
    return calls.ifEmpty { uncalled }.mapNotNull { it.typeAsUserType }
}

// A final class has no subclasses, in this file or another.
private fun KtClassOrObject.canHaveSubclasses(): Boolean =
    hasModifier(KtTokens.OPEN_KEYWORD) || hasModifier(KtTokens.ABSTRACT_KEYWORD) || hasModifier(KtTokens.SEALED_KEYWORD)

// The members of an expect class are expect declarations without the modifier.
private fun KtClassOrObject.isExpect(): Boolean =
    parentsWithSelf.filterIsInstance<KtClassOrObject>().any { it.hasModifier(KtTokens.EXPECT_KEYWORD) }
