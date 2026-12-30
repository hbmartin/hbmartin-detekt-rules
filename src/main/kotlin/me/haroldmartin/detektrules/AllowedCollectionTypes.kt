package me.haroldmartin.detektrules

import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.types.KaClassType
import org.jetbrains.kotlin.analysis.api.types.KaType
import org.jetbrains.kotlin.name.ClassId

// The types that AvoidMutableCollections' `allowedTypes` takes out of its findings, for one file visit.
internal class AllowedCollectionTypes(private val patterns: List<Regex>) {
    @Suppress("AvoidMutableCollections")
    private val matches = mutableMapOf<ClassId, Boolean>()

    // Allowed by the name of its class or of the alias that it is written with. The mutable supertypes that it
    // implements count only when its own class isn't named `Mutable*`, so that allowing `MutableList` also allows a
    // class that implements it and allowing `SnapshotStateList` also allows a type parameter bounded by it, while
    // allowing `MutableCollection` doesn't allow `MutableList` and allowing `List` matches nothing.
    // MutableTypeShouldBePrivate reads its `allowedTypes` the same way.
    fun allows(session: KaSession, written: KaType, expanded: KaType): Boolean {
        if (patterns.isEmpty()) return false
        val own = sequenceOf(written, written.abbreviation, expanded).mapNotNull { it?.classIdOrNull }
        val implemented = with(session) {
            mutabilitySupertypes(expanded)
                .takeUnless { expanded.classIdOrNull?.isMutableNamed == true }
                .orEmpty()
                .filter { supertype ->
                    supertype.classIdOrNull?.isMutableNamed == true || isDefinitelyMutableClass(supertype)
                }
                .mapNotNull { it.classIdOrNull }
        }
        return (own + implemented).any { classId -> matches.getOrPut(classId) { matchesName(classId) } }
    }

    private fun matchesName(classId: ClassId): Boolean {
        val names = listOf(classId.shortClassName.asString(), classId.asSingleFqName().asString())
        return patterns.any { pattern -> names.any(pattern::matches) }
    }
}

private val KaType.classIdOrNull: ClassId?
    get() = (unwrap() as? KaClassType)?.classId

private val ClassId.isMutableNamed: Boolean
    get() = shortClassName.asString().startsWith("Mutable")
