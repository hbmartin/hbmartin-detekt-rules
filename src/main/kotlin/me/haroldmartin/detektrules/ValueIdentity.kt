package me.haroldmartin.detektrules

import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.base.KaConstantValue
import org.jetbrains.kotlin.analysis.api.symbols.KaClassSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaEnumEntrySymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaNamedClassSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaSymbol
import org.jetbrains.kotlin.idea.references.KtReference
import org.jetbrains.kotlin.psi.KtDotQualifiedExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtPsiUtil
import kotlin.reflect.KClass

// What two expressions have to share to be certain to yield equal values.
internal sealed interface ValueIdentity {
    // A compile-time constant. `1` and `1L` are not equal, so the kind of constant is part of it.
    data class Constant(val kind: KClass<*>, val value: Any?) : ValueIdentity

    // An enum entry or an object, which is the same value however it is qualified.
    data class Singleton(val symbol: KaSymbol) : ValueIdentity

    // A parameter, a local `val`, or a final `val` property, read by its bare name.
    data class Stable(val reference: StableReference) : ValueIdentity
}

// Null for anything that could yield a different value the next time it is evaluated, such as a call.
internal fun KaSession.valueIdentity(expression: KtExpression): ValueIdentity? {
    val written = KtPsiUtil.safeDeparenthesize(expression)
    val constant = written.evaluate()?.takeUnless { it is KaConstantValue.ErrorValue }
    val singleton = singletonSymbol((written as? KtDotQualifiedExpression)?.selectorExpression ?: written)
    return when {
        constant != null -> ValueIdentity.Constant(kind = constant::class, value = constant.value)
        singleton != null -> ValueIdentity.Singleton(singleton)
        else -> stableReference(written)?.let(ValueIdentity::Stable)
    }
}

private fun KaSession.singletonSymbol(name: KtExpression): KaSymbol? {
    val symbol = (name as? KtNameReferenceExpression)
        ?.run { references.filterIsInstance<KtReference>().firstOrNull() }
        ?.resolveToSymbol()
    val resolved = (symbol as? KaNamedClassSymbol)?.companionObject ?: symbol
    val isSingleton = resolved is KaEnumEntrySymbol || (resolved as? KaClassSymbol)?.run { classKind.isObject } == true
    return resolved.takeIf { isSingleton }
}
