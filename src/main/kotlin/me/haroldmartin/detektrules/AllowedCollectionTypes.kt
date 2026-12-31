package me.haroldmartin.detektrules

import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.types.KaClassType
import org.jetbrains.kotlin.analysis.api.types.KaType
import org.jetbrains.kotlin.analysis.api.types.KaTypeParameterType
import org.jetbrains.kotlin.name.ClassId

// The types that AvoidMutableCollections' `allowedTypes` takes out of its findings, for one file visit.
internal class AllowedCollectionTypes(private val patterns: List<Regex>) {
    @Suppress("AvoidMutableCollections")
    private val matches = mutableMapOf<ClassId, Boolean>()

    // Allowed by the name of its class or of the alias that it is written with. The `Mutable*` interfaces that a
    // class implements count only when its own class isn't named as one, so that allowing `MutableList` also allows a
    // class that implements it, while allowing `MutableCollection` doesn't allow `MutableList` and allowing `List`
    // matches nothing. A class that it extends does not count: allowing `Buffer` says nothing of
    // `SharedBuffer : Buffer()`. A type parameter is allowed when every mutable upper bound is allowed, so allowing
    // `SnapshotStateList` also allows `T : SnapshotStateList<String>` while allowing `MutableCollection` does not
    // allow `T : MutableList<Int>`. MutableTypeShouldBePrivate reads its `allowedTypes` the same way.
    fun allows(session: KaSession, written: KaType, expanded: KaType): Boolean =
        patterns.isNotEmpty() && allows(session = session, written = written, expanded = expanded, depth = 0)

    private fun allows(session: KaSession, written: KaType, expanded: KaType, depth: Int): Boolean {
        if (depth >= MAX_ALLOW_DEPTH) return false
        val own = sequenceOf(written, written.abbreviation, expanded).mapNotNull { it?.classIdOrNull }
        val unwrapped = expanded.unwrap()
        val isAllowedByBounds = unwrapped is KaTypeParameterType && allowsTypeParameter(session, unwrapped, depth)
        val implemented = with(session) { mutabilitySupertypes(expanded) }
            .takeUnless { unwrapped is KaTypeParameterType || expanded.classIdOrNull?.isMutableNamed == true }
            .orEmpty()
            .mapNotNull { it.classIdOrNull }
            .filter { it.isMutableNamed }
        return isAllowedByBounds ||
            (own + implemented).any { classId -> matches.getOrPut(classId) { matchesName(classId) } }
    }

    private fun allowsTypeParameter(session: KaSession, type: KaTypeParameterType, depth: Int): Boolean =
        with(session) {
            val mutableBounds = type.symbol.upperBounds.filter { isDefinitelyMutableCollection(it) }
            mutableBounds.isNotEmpty() && mutableBounds.all { bound ->
                allows(session = session, written = bound, expanded = bound.fullyExpandedType, depth = depth + 1)
            }
        }

    private fun matchesName(classId: ClassId): Boolean {
        val names = listOf(classId.shortClassName.asString(), classId.asSingleFqName().asString())
        return patterns.any { pattern -> names.any(pattern::matches) }
    }
}

private const val MAX_ALLOW_DEPTH = 8

private val KaType.classIdOrNull: ClassId?
    get() = (unwrap() as? KaClassType)?.classId

private val ClassId.isMutableNamed: Boolean
    get() = shortClassName.asString().startsWith("Mutable")
