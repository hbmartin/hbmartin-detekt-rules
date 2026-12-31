package me.haroldmartin.detektrules

import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.symbols.KaClassKind
import org.jetbrains.kotlin.analysis.api.symbols.KaTypeParameterSymbol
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
    // matches nothing. A class that it extends does not count: allowing `Buffer` or `MutableBuffer` says nothing of
    // `SharedBuffer : Buffer()` or `SharedBuffer : MutableBuffer()`. A type parameter is allowed when every mutable
    // upper bound is allowed, so allowing `SnapshotStateList` also allows `T : SnapshotStateList<String>` while
    // allowing `MutableCollection` does not allow `T : MutableList<Int>`. MutableTypeShouldBePrivate reads its
    // `allowedTypes` the same way, except that it also allows subtypes of any `Mutable*` supertype it flags.
    fun allows(session: KaSession, written: KaType, expanded: KaType): Boolean =
        patterns.isNotEmpty() && allows(session = session, written = written, expanded = expanded, visited = emptySet())

    private fun allows(
        session: KaSession,
        written: KaType,
        expanded: KaType,
        visited: Set<KaTypeParameterSymbol>,
    ): Boolean {
        val own = sequenceOf(written, written.abbreviation, expanded).mapNotNull { it?.classIdOrNull }
        val unwrapped = expanded.unwrap()
        val isAllowedByBounds = unwrapped is KaTypeParameterType && allowsTypeParameter(session, unwrapped, visited)
        val implemented = with(session) {
            mutabilitySupertypes(expanded)
                .takeIf { expanded.classIdOrNull?.isMutableNamed == false }
                .orEmpty()
                .filter { it.unwrap().expandedSymbol?.classKind == KaClassKind.INTERFACE }
                .mapNotNull { it.classIdOrNull }
                .filter { it.isMutableNamed }
        }
        return isAllowedByBounds ||
            (own + implemented).any { classId -> matches.getOrPut(classId) { matchesName(classId) } }
    }

    private fun allowsTypeParameter(
        session: KaSession,
        type: KaTypeParameterType,
        visited: Set<KaTypeParameterSymbol>,
    ): Boolean = with(session) {
        val parameter = type.symbol.takeUnless { it in visited } ?: return false
        val next = visited + parameter
        val mutableBounds = parameter.upperBounds.filter { isDefinitelyMutableCollection(it) }
        mutableBounds.isNotEmpty() && mutableBounds.all { bound ->
            allows(session = session, written = bound, expanded = bound.fullyExpandedType, visited = next)
        }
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
