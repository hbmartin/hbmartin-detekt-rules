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

    // Allowed by the name of its class or of the alias that it is written with. The `Mutable*` interfaces that it
    // implements count only when its own class isn't named as one, so that allowing `MutableList` also allows a
    // class that implements it, while allowing `MutableCollection` doesn't allow `MutableList` and allowing `List`
    // matches nothing. A class that it extends does not count: allowing `Buffer` says nothing of
    // `SharedBuffer : Buffer()`. MutableTypeShouldBePrivate reads its `allowedTypes` the same way.
    fun allows(session: KaSession, written: KaType, expanded: KaType): Boolean = patterns.isNotEmpty() &&
        (isNamed(session, written, expanded) || allowsBound(session, expanded, BOUND_STEPS))

    private fun isNamed(session: KaSession, written: KaType, expanded: KaType): Boolean {
        val own = sequenceOf(written, written.abbreviation, expanded).mapNotNull { it?.classIdOrNull }
        val implemented = with(session) { mutabilitySupertypes(expanded) }
            .takeUnless { expanded.classIdOrNull?.isMutableNamed == true }
            .orEmpty()
            .mapNotNull { it.classIdOrNull }
            .filter { it.isMutableNamed }
        return (own + implemented).any { classId -> matches.getOrPut(classId) { matchesName(classId) } }
    }

    // A type parameter is allowed when one of its bounds is, as `T : SnapshotStateList<String>` is where
    // `SnapshotStateList` is allowed: it stands for a type that is. The steps keep bounds that go in a circle, which
    // only code that does not compile has, from being followed without end.
    private fun allowsBound(session: KaSession, type: KaType, steps: Int): Boolean {
        val parameter = type.unwrap() as? KaTypeParameterType
        val bounds = parameter?.run { symbol.upperBounds }.orEmpty().takeIf { steps > 0 }.orEmpty()
        return bounds.any { bound ->
            val expanded = with(session) { bound.fullyExpandedType }
            isNamed(session, bound, expanded) || allowsBound(session, expanded, steps - 1)
        }
    }

    private fun matchesName(classId: ClassId): Boolean {
        val names = listOf(classId.shortClassName.asString(), classId.asSingleFqName().asString())
        return patterns.any { pattern -> names.any(pattern::matches) }
    }
}

private val KaType.classIdOrNull: ClassId?
    get() = (unwrap() as? KaClassType)?.classId

// How many type parameters are followed from one to the one that bounds it, as from `T` in `<T : U, U : Buffer>`.
private const val BOUND_STEPS = 4

private val ClassId.isMutableNamed: Boolean
    get() = shortClassName.asString().startsWith("Mutable")
