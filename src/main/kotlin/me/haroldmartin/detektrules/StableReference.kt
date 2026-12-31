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
import org.jetbrains.kotlin.analysis.api.types.KaIntersectionType
import org.jetbrains.kotlin.analysis.api.types.KaType
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtBinaryExpressionWithTypeRHS
import org.jetbrains.kotlin.psi.KtDotQualifiedExpression
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtIsExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtPostfixExpression
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtThisExpression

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

// `value!!` and `value ?: return` yield `value` itself wherever the code goes on. So does `value ?: handler?.fail()`
// where it is not null, since a fallback of type `Nothing?` has no other value to give.
internal tailrec fun KaSession.withoutNullChecks(expression: KtExpression): KtExpression {
    val plain = KtPsiUtil.safeDeparenthesize(expression)
    val isElvis = plain is KtBinaryExpression && plain.operationToken == KtTokens.ELVIS
    val inner = when {
        plain is KtPostfixExpression && plain.operationToken == KtTokens.EXCLEXCL -> plain.baseExpression
        plain is KtBinaryExpression && isElvis && yieldsNoValue(plain.right) -> plain.left
        else -> null
    }
    return if (inner == null) plain else withoutNullChecks(inner)
}

// `isNothingType` holds for `Nothing?` as well.
private fun KaSession.yieldsNoValue(fallback: KtExpression?): Boolean =
    alwaysExits(fallback) || fallback?.expressionType?.isNothingType == true

// Like `isOrExtendsAnyOf`, but judges each flexible type (including conjuncts of an intersection type) by its upper
// bound, so a Java platform `(Mutable)List` or `(Mutable)Map` counts as read-only unless Kotlin declares it mutable.
internal fun KaSession.declaredIsOrExtendsAnyOf(type: KaType, fqNames: Set<String>): Boolean =
    (type as? KaIntersectionType)?.run { conjuncts.any { declaredIsOrExtendsAnyOf(it, fqNames) } }
        ?: isOrExtendsAnyOf(type.declaredBound, fqNames)

// The type that a value from Java is judged by. A list from Java is `(Mutable)List`, and it counts as the read-only
// `List` it can be used as, since nothing in the Kotlin code declares it mutable.
private val KaType.declaredBound: KaType
    get() = (this as? KaFlexibleType)?.upperBound ?: this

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

// Whether dominating `is` checks, `when` patterns, or casts prove `target` implements any of `fqNames`, catching
// sibling intersection smart casts (such as `list is MutableCollection<*>` at `list[1]`) that K2 does not materialize
// on calls matching the base type.
internal fun KaSession.isCheckedAsAnyOf(
    element: KtElement,
    target: StableReference,
    fqNames: Set<String>,
    conditions: List<KnownCondition>,
): Boolean {
    val checked = conditions.asSequence().mapNotNull { known ->
        (known.expression as? KtIsExpression)
            ?.takeIf { known.isMet != it.isNegated && checkedReference(it.leftHandSide) == target }
            ?.typeReference
            ?.let(::listOf)
    }
    val matched = dominatingPatterns(element)
        .filter { isSubject(it.subject, target) }
        .map { it.types }
    val cast = dominatingCasts(element, conditions)
        .filter { checkedReference(castTarget(it.left)) == target }
        .mapNotNull { it.right?.let(::listOf) }
    return (checked + matched + cast).any { alternatives ->
        alternatives.all { declaredIsOrExtendsAnyOf(it.type, fqNames) }
    }
}

// Peels chained unsafe `as` casts and null checks (e.g. `(list as Collection<*>) as MutableCollection<*>` or
// `list!! as MutableCollection<*>`). Never peels `as?`, since `(list as? Other) as MutableCollection<*>?` succeeds
// as `null` without proving `list` is mutable.
private tailrec fun KaSession.castTarget(expression: KtExpression?): KtExpression? {
    val plain = expression?.let { withoutNullChecks(it) }
    val cast = (plain as? KtBinaryExpressionWithTypeRHS)
        ?.takeIf { it.operationReference.getReferencedNameElementType() == KtTokens.AS_KEYWORD }
    return if (cast != null) castTarget(cast.left) else plain
}

// `when (val named = list)` shows the type of both `named` and `list`, and `when (list ?: return)` shows `list`.
private fun KaSession.isSubject(subject: KtExpression, target: StableReference): Boolean =
    checkedReference(subject.subjectValue) == target || (subject as? KtProperty)?.symbol == target.variable

// Unwraps null checks (`list!!`, `list ?: return`) and explicit `this.prop` so type checks on them match bare `prop`.
private fun KaSession.checkedReference(expression: KtExpression?): StableReference? {
    val plain = expression?.let { withoutNullChecks(it) }
    val qualified = plain as? KtDotQualifiedExpression
    val receiver = qualified?.run { KtPsiUtil.safeDeparenthesize(receiverExpression) } as? KtThisExpression
    val variable = qualified?.takeIf { receiver != null }
        ?.let { resolvedVariable(it.selectorExpression) }
        ?.takeIf { it.isStableVal }
    return if (receiver != null && variable != null) {
        StableReference(variable = variable, owner = thisReceiverOwner(receiver))
    } else {
        stableReference(plain)
    }
}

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
