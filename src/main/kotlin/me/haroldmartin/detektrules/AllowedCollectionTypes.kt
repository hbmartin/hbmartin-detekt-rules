package me.haroldmartin.detektrules

import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.symbols.KaClassKind
import org.jetbrains.kotlin.analysis.api.types.KaCapturedType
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
    // allowing `MutableCollection` does not allow `T : MutableList<Int>`. The same goes for a value read from a
    // projection, such as `Holder<out Buffer>` or `Holder<*>`, whose type has bounds and no class of its own.
    // MutableTypeShouldBePrivate reads its `allowedTypes` the same way, except that it also allows subtypes of any
    // `Mutable*` supertype it flags.
    fun allows(session: KaSession, written: KaType, expanded: KaType): Boolean =
        patterns.isNotEmpty() && allows(session = session, written = written, expanded = expanded, visited = emptySet())

    private fun allows(session: KaSession, written: KaType, expanded: KaType, visited: Set<KaType>): Boolean {
        val own = sequenceOf(written, written.abbreviation, expanded).mapNotNull { it?.classIdOrNull }
        val implemented = with(session) {
            mutabilitySupertypes(expanded)
                .takeIf { expanded.classIdOrNull?.isMutableNamed == false }
                .orEmpty()
                .filter { it.unwrap().expandedSymbol?.classKind == KaClassKind.INTERFACE }
                .mapNotNull { it.classIdOrNull }
                .filter { it.isMutableNamed }
        }
        return allowsBounds(session, expanded.unwrap(), visited) ||
            (own + implemented).any { classId -> matches.getOrPut(classId) { matchesName(classId) } }
    }

    private fun allowsBounds(session: KaSession, type: KaType, visited: Set<KaType>): Boolean = with(session) {
        val bounds = when (type) {
            in visited -> emptyList()
            is KaTypeParameterType -> type.symbol.upperBounds
            is KaCapturedType -> type.directSupertypes.toList()
            else -> emptyList()
        }
        val mutableBounds = bounds.filter { isDefinitelyMutableCollection(it) }
        mutableBounds.isNotEmpty() && mutableBounds.all { bound ->
            allows(session = session, written = bound, expanded = bound.fullyExpandedType, visited = visited + type)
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
