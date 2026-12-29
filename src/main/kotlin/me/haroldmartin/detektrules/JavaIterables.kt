package me.haroldmartin.detektrules

import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.symbols.KaClassLikeSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaSymbolOrigin
import org.jetbrains.kotlin.analysis.api.types.KaClassType
import org.jetbrains.kotlin.analysis.api.types.KaType

// Kotlin maps `java.lang.Iterable` and `java.util.Iterator` to these two interfaces, so every Java class that can
// be iterated, e.g. `java.nio.file.Path`, has one of them as a supertype without being a collection. The interfaces
// Kotlin maps Java's collections to, e.g. `MutableCollection`, are not listed because a Java collection can be
// mutated through them.
private val JAVA_MAPPED_ITERATION_FQ_NAMES = setOf(
    "kotlin.collections.MutableIterable",
    "kotlin.collections.MutableIterator",
)

private val JAVA_ORIGINS = setOf(KaSymbolOrigin.JAVA_SOURCE, KaSymbolOrigin.JAVA_LIBRARY)

internal val KaType.isJavaMappedIteration: Boolean
    get() = fqNameString in JAVA_MAPPED_ITERATION_FQ_NAMES

internal val KaClassLikeSymbol.isJavaMappedIteration: Boolean
    get() = classId?.run { asSingleFqName().asString() } in JAVA_MAPPED_ITERATION_FQ_NAMES

// Whether any of the type's definitely mutable supertypes shows that it can be changed. `MutableIterable` and
// `MutableIterator` alone do so only when a Kotlin declaration names them.
internal fun KaSession.showsMutability(type: KaType, mutableSupertypes: List<KaType>): Boolean = when {
    mutableSupertypes.isEmpty() -> false
    mutableSupertypes.any { !it.isJavaMappedIteration } -> true
    else -> declaresMutableIteration(type)
}

// Whether a Kotlin declaration in the type's hierarchy, or a bound of the type itself, names `MutableIterable` or
// `MutableIterator`. When only a Java class does, the supertype comes from Kotlin's mapping and says nothing about
// mutability.
internal fun KaSession.declaresMutableIteration(type: KaType): Boolean =
    (sequenceOf(type) + type.allSupertypes).any { owner ->
        !owner.isJavaClass && owner.directSupertypes.any { it.isJavaMappedIteration }
    }

private val KaType.isJavaClass: Boolean
    get() = (unwrap() as? KaClassType)?.run { symbol.origin } in JAVA_ORIGINS
