package me.haroldmartin.detektrules

import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.resolution.successfulVariableAccessCall
import org.jetbrains.kotlin.analysis.api.resolution.symbol
import org.jetbrains.kotlin.analysis.api.symbols.KaPropertySymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaSymbolModality
import org.jetbrains.kotlin.analysis.api.symbols.KaVariableSymbol
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPsiUtil

// A bare name that always yields the value it was first given: a parameter, a local `val`, or a final `val` property
// with the default getter. `owner` is the implicit receiver that a member property is read from, so that the same
// property of two different objects is not taken for one value.
internal data class StableReference(val variable: KaVariableSymbol, val owner: KaSymbol?)

internal fun KaSession.stableReference(expression: KtExpression?): StableReference? {
    val reference = expression?.let(KtPsiUtil::safeDeparenthesize) as? KtNameReferenceExpression
    val variable = resolvedVariable(reference)?.takeIf { it.isStableVal }
    return if (reference != null && variable != null) {
        StableReference(variable, implicitReceiverOf(reference))
    } else {
        null
    }
}

// The variable that a name refers to: a parameter, a local variable, or a property.
internal fun KaSession.resolvedVariable(expression: KtExpression?): KaVariableSymbol? =
    (expression as? KtNameReferenceExpression)?.resolveToCall()?.run { successfulVariableAccessCall()?.symbol }

// A plain `val` holds its initializer unless a custom getter, a delegate, or an override replaces it.
internal val KaVariableSymbol.isStableVal: Boolean
    get() {
        val isDelegated = (psi as? KtProperty)?.hasDelegate() == true
        val isReplaceable = this is KaPropertySymbol &&
            (modality != KaSymbolModality.FINAL || getter?.isNotDefault == true)
        return isVal && !isDelegated && !isReplaceable
    }
