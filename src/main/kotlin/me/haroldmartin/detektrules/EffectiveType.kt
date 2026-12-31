package me.haroldmartin.detektrules

import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.types.KaType
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtPsiUtil

// The type an expression is known to have where it is evaluated, including smart casts even when the surrounding
// call did not need them.
internal fun KaSession.effectiveTypeOf(expression: KtExpression?, fallback: KaType): KaType {
    val plain = expression?.let(KtPsiUtil::safeDeparenthesize)
    return plain?.smartCastInfo?.smartCastType ?: plain?.expressionType ?: fallback
}

// The same for an expression that has no type to fall back on.
internal fun KaSession.effectiveTypeOf(expression: KtExpression): KaType? {
    val plain = KtPsiUtil.safeDeparenthesize(expression)
    return plain.smartCastInfo?.smartCastType ?: plain.expressionType
}

// Whether the expression cannot be null where it is evaluated. A type parameter is judged by its bounds, so a value
// of type `T : Job?` can be null. A value from Java counts as never null, as it does where Kotlin code uses it.
internal fun KaSession.isNeverNull(expression: KtExpression): Boolean =
    effectiveTypeOf(expression)?.let { !it.lowerBoundIfFlexible().isNullable } == true
