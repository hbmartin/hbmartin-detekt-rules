package me.haroldmartin.detektrules

import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.resolution.successfulVariableAccessCall
import org.jetbrains.kotlin.analysis.api.resolution.symbol
import org.jetbrains.kotlin.analysis.api.symbols.KaKotlinPropertySymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaPropertySymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaSymbolModality
import org.jetbrains.kotlin.analysis.api.symbols.KaSyntheticJavaPropertySymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaVariableSymbol
import org.jetbrains.kotlin.analysis.api.types.KaFlexibleType
import org.jetbrains.kotlin.analysis.api.types.KaType
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtIsExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression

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

// The expression that a stable `val` was initialized with, or the expression itself when it is not such a name.
// Which object a property is read from does not matter here, since every one of them ran the same initializer.
internal fun KaSession.definitionOf(expression: KtExpression): KtExpression {
    val written = KtPsiUtil.safeDeparenthesize(expression)
    val name = (written as? KtQualifiedExpression)?.selectorExpression ?: written
    val initializer = (resolvedVariable(name)?.takeIf { it.isStableVal }?.psi as? KtProperty)?.initializer
    return initializer?.let(KtPsiUtil::safeDeparenthesize) ?: written
}

// The type that a value from Java is judged by. A list from Java is `(Mutable)List`, and it counts as the read-only
// `List` it can be used as, since nothing in the Kotlin code declares it mutable.
internal val KaType.declaredBound: KaType
    get() = (this as? KaFlexibleType)?.upperBound ?: this

// The type an expression is known to have where it is evaluated, including smart casts even when the surrounding
// call did not need them.
internal fun KaSession.effectiveTypeOf(expression: KtExpression?, fallback: KaType): KaType {
    val plain = expression?.let(KtPsiUtil::safeDeparenthesize)
    return plain?.smartCastInfo?.smartCastType ?: plain?.expressionType ?: fallback
}

// Types that dominating `is` checks, `when` patterns, and casts prove `target` implements, catching sibling
// intersection smart casts (such as `list is MutableCollection<*>` at `list[1]`) that K2 does not materialize on calls
// matching the base type.
internal fun KaSession.checkedTypesOf(element: KtElement, target: StableReference): Sequence<KaType> {
    val checked = dominatingConditions(element).mapNotNull { known ->
        (known.expression as? KtIsExpression)
            ?.takeIf { known.isMet != it.isNegated && stableReference(it.leftHandSide) == target }
            ?.typeReference
    }
    val matched = dominatingPatterns(element)
        .filter { known -> known.isMet != known.pattern.isNegated && isSubject(known.subject, target) }
        .mapNotNull { it.pattern.typeReference }
    val cast = dominatingCasts(element).filter { stableReference(it.left) == target }.mapNotNull { it.right }
    return (checked + matched + cast).map { it.type }
}

// `when (val named = list)` shows the type of both `named` and `list`.
private fun KaSession.isSubject(subject: KtExpression, target: StableReference): Boolean =
    stableReference(subject.subjectValue) == target || (subject as? KtProperty)?.symbol == target.variable

// The variable that a name refers to: a parameter, a local variable, or a property.
internal fun KaSession.resolvedVariable(expression: KtExpression?): KaVariableSymbol? =
    (expression as? KtNameReferenceExpression)?.resolveToCall()?.run { successfulVariableAccessCall()?.symbol }

// A plain `val` holds its initializer unless a custom getter, a delegate, an override, or an expect/external/Java
// getter replaces it.
internal val KaVariableSymbol.isStableVal: Boolean
    get() {
        val isDelegated = (this as? KaKotlinPropertySymbol)?.isDelegated == true ||
            (psi as? KtProperty)?.hasDelegate() == true
        val isDynamicProperty = this is KaPropertySymbol &&
            (modality != KaSymbolModality.FINAL || getter?.isNotDefault == true || isExpect || isExternal)
        val isReplaceable = this is KaSyntheticJavaPropertySymbol || isDynamicProperty
        return isVal && !isDelegated && !isReplaceable
    }
