package me.haroldmartin.detektrules

import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtTypeReference
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.calls.util.getType
import org.jetbrains.kotlin.types.KotlinType
import org.jetbrains.kotlin.types.checker.KotlinTypeChecker

// A delegated property's value is covered by what its delegate is built from: a standard lazy initializer's result
// that is a reported origin, or a reported argument or reportable type argument whose type includes the property's
// type, e.g. `lazyOf(mutableListOf(1))` or `Delegates.notNull<MutableList<Int>>()`.
internal fun KtProperty.isCoveredByDelegate(
    flow: MutableValueFlow,
    reportableType: (KtTypeReference) -> KotlinType?,
    isReportedOrigin: (KtExpression) -> Boolean,
): Boolean {
    val type = flow.bindingContext[BindingContext.VARIABLE, this]?.type ?: return false
    return delegateCalls(flow).any { call ->
        call.lazyInitializerResults(this, flow.bindingContext).any(isReportedOrigin) ||
            call.valueArguments.asSequence()
                .mapNotNull { it.getArgumentExpression() }
                .filter { it.getType(flow.bindingContext)?.let { argument -> type.isSubtypeOf(argument) } == true }
                .any(isReportedOrigin) ||
            call.typeArguments.mapNotNull { it.typeReference }
                .mapNotNull(reportableType)
                .any { type.isSubtypeOf(it) }
    }
}

// The calls a property's delegate can come from, through stable vals, wrappers, and calls that return their receiver,
// e.g. `lazy { ... }` in `by lazy { ... }.also { }`, or in `by backing` where `val backing = lazy { ... }`.
private fun KtProperty.delegateCalls(flow: MutableValueFlow): Sequence<KtCallExpression> =
    delegateExpression?.run { stableOrigin(flow.bindingContext).valueSources(flow).mapNotNull { it.valueCall() } }
        .orEmpty()

// The results of this `lazy` call's initializer, when it is the property's delegate through Kotlin's standard getter.
private fun KtCallExpression.lazyInitializerResults(
    property: KtProperty,
    bindingContext: BindingContext,
): Sequence<KtExpression> = valueArguments.asSequence()
    .filter { isLazyFactory(bindingContext) && property.usesStandardLazyGetter(bindingContext) }
    .filter { isLazyInitializer(it, bindingContext) }
    .mapNotNull { it.lambdaLiteral() }
    .flatMap { it.resultExpressions(bindingContext).asSequence() }

private fun KotlinType.isSubtypeOf(supertype: KotlinType): Boolean =
    KotlinTypeChecker.DEFAULT.isSubtypeOf(this, supertype)
