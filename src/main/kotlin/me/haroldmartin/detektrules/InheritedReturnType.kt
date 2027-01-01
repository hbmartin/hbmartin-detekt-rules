package me.haroldmartin.detektrules

import org.jetbrains.kotlin.analysis.api.KaExperimentalApi
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.symbols.KaCallableSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaClassSymbol
import org.jetbrains.kotlin.analysis.api.types.KaType

// The return type that an overridden member has in the overriding class: `MutableList<Int>` for `fun next(): T` of
// `Source<T>` in a class that implements `Source<MutableList<Int>>`.
@OptIn(KaExperimentalApi::class)
internal fun KaSession.inheritedReturnType(owner: KaClassSymbol?, overridden: KaCallableSymbol): KaType {
    val declaring = overridden.containingDeclaration as? KaClassSymbol
    val substitutor = if (owner == null || declaring == null) {
        null
    } else {
        createInheritanceTypeSubstitutor(subClass = owner, superClass = declaring)
    }
    return substitutor?.substitute(overridden.returnType) ?: overridden.returnType
}
