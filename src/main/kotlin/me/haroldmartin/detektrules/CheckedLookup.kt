package me.haroldmartin.detektrules

import com.intellij.psi.PsiElement
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.jetbrains.kotlin.psi.KtObjectDeclaration

// Whether an object inherits the member that an import names can depend on that same import, as it does for
// `import com.example.Settings.value as Base` next to `object Settings : Base()`. So a lookup assumes that the object
// inherits the member. This checks each assumption on its own, and repeats the lookup without the wrong ones.
internal class CheckedLookup {
    // A member that an import looks for on an object.
    data class ObjectMember(val owner: KtObjectDeclaration, val name: String)

    @Suppress("AvoidMutableCollections")
    private val wrongAssumptions = mutableSetOf<ObjectMember>()

    @Suppress("AvoidMutableCollections")
    private val checked = mutableSetOf<ObjectMember>()

    tailrec fun resolve(segments: List<String>, reference: PsiElement): KtNamedDeclaration? {
        val lookup = TypeLookup(wrongAssumptions)
        val found = lookup.resolve(segments, reference, EnclosingScope(reference))
        checked.clear()
        lookup.assumptions.forEach(::check)
        return if (checked.none { it in wrongAssumptions }) found else resolve(segments, reference)
    }

    // Circular code asks about the same member again before the answer is known. It counts as inherited until then.
    private fun check(member: ObjectMember) {
        if (checked.add(member) && !isInherited(member)) wrongAssumptions.add(member)
    }

    // The members of a supertype in another file aren't known: a name is taken for one of them unless it's capitalized.
    // Then it's more likely a class in a package with the object's name.
    private tailrec fun isInherited(member: ObjectMember): Boolean {
        val lookup = TypeLookup(wrongAssumptions)
        val isCapitalized = member.name.firstOrNull()?.isUpperCase() == true
        val isInherited = lookup.supertypesOf(member.owner).any { it?.declaresCallable(member.name) ?: !isCapitalized }
        lookup.assumptions.forEach(::check)
        return if (lookup.assumptions.any { it in wrongAssumptions }) isInherited(member) else isInherited
    }

    // All classes and interfaces this object extends or implements, with null for any that this file doesn't declare.
    private fun TypeLookup.supertypesOf(owner: KtObjectDeclaration): Set<KtClass?> = buildSet {
        fun addSupertypesOf(type: KtClassOrObject) {
            val scope = EnclosingScope(type).outer() ?: return
            type.superTypeListEntries
                .map { entry -> entry.typeAsUserType?.let { resolveClass(it, scope) } }
                .forEach { supertype -> if (add(supertype) && supertype != null) addSupertypesOf(supertype) }
        }
        addSupertypesOf(owner)
    }
}
