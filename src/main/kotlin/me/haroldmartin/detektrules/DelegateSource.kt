package me.haroldmartin.detektrules

import org.jetbrains.kotlin.builtins.isBuiltinFunctionalType
import org.jetbrains.kotlin.descriptors.FunctionDescriptor
import org.jetbrains.kotlin.descriptors.VariableDescriptorWithAccessors
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtTypeReference
import org.jetbrains.kotlin.psi.ValueArgument
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.calls.model.ArgumentMatch
import org.jetbrains.kotlin.resolve.calls.model.ResolvedCall
import org.jetbrains.kotlin.resolve.calls.util.getResolvedCall
import org.jetbrains.kotlin.resolve.descriptorUtil.fqNameSafe
import org.jetbrains.kotlin.types.KotlinType
import org.jetbrains.kotlin.types.checker.KotlinTypeChecker

// The full delegate expression is the reporting site, even if the factory call is qualified or wrapped.
internal fun KtProperty.standardLazyDelegate(bindingContext: BindingContext): KtExpression? =
    delegateExpression?.takeIf {
        it.valueCall()?.isLazyFactory(bindingContext) == true && usesStandardLazyGetter(bindingContext)
    }

private fun KtProperty.usesStandardLazyGetter(bindingContext: BindingContext): Boolean =
    delegateGetter(bindingContext)?.run {
        fqNameSafe.asString() == "kotlin.getValue" && declaredReceiverType?.fqNameString == "kotlin.Lazy"
    } == true

private fun KtProperty.delegateGetter(bindingContext: BindingContext): FunctionDescriptor? {
    val variable = bindingContext[BindingContext.VARIABLE, this] as? VariableDescriptorWithAccessors
    return variable?.takeUnless { hasProvidedDelegate(bindingContext) }
        ?.getter
        ?.let { bindingContext[BindingContext.DELEGATED_PROPERTY_RESOLVED_CALL, it] }
        ?.run { resultingDescriptor.original }
}

// A `provideDelegate` operator can replace the delegate expression's value with another delegate.
private fun KtProperty.hasProvidedDelegate(bindingContext: BindingContext): Boolean {
    val variable = bindingContext[BindingContext.VARIABLE, this] as? VariableDescriptorWithAccessors
    return variable != null && bindingContext[BindingContext.PROVIDE_DELEGATE_RESOLVED_CALL, variable] != null
}

// A standard delegate operator never keeps the instance that owns the delegated property. The `Lazy` and `Map`
// operators ignore it on any receiver. A `ReadWriteProperty` operator is passive only on the standard factory's own
// delegate, not on one that a provider returned in its place.
internal fun ResolvedCall<*>.isPassiveStandardDelegate(property: KtProperty?, bindingContext: BindingContext): Boolean {
    val operator = resultingDescriptor.original
    val name = operator.fqNameSafe.asString()
    val factory = property?.takeUnless { it.hasProvidedDelegate(bindingContext) }
        ?.delegateExpression
        ?.valueCall()
        ?.resolvedDescriptor(bindingContext)
    return name == "kotlin.getValue" && operator.declaredReceiverType?.fqNameString == "kotlin.Lazy" ||
        name in MAP_DELEGATE_OPERATORS ||
        operator.matchesOrOverrides(PROPERTY_DELEGATE_OPERATORS) &&
        factory?.run { original.fqNameSafe.asString() } in STANDARD_DELEGATE_FACTORIES
}

internal fun KtCallExpression.isLazyFactory(bindingContext: BindingContext): Boolean =
    resolvedDescriptor(bindingContext)?.run { original.fqNameSafe.asString() } == LAZY_FACTORY

internal fun KtCallExpression.isLazyInitializer(argument: ValueArgument, bindingContext: BindingContext): Boolean =
    (getResolvedCall(bindingContext)?.getArgumentMapping(argument) as? ArgumentMatch)
        ?.run { valueParameter.original.type.isBuiltinFunctionalType } == true

// Check each possible delegate against a factory and getter that establish how it supplies the property's value.
internal fun KtProperty.isCoveredByDelegate(
    flow: MutableValueFlow,
    reportableType: (KtTypeReference) -> KotlinType?,
    isReportedSource: (KtExpression) -> Boolean,
): Boolean {
    val bindingContext = flow.bindingContext
    val type = bindingContext[BindingContext.VARIABLE, this]?.type ?: return false
    val hasReadWriteGetter = delegateGetter(bindingContext)?.matchesOrOverrides(READ_WRITE_GETTERS) == true
    val acceptedFactories = when {
        usesStandardLazyGetter(bindingContext) -> LAZY_FACTORIES
        hasReadWriteGetter -> PROPERTY_FACTORIES
        else -> emptySet()
    }
    return acceptedFactories.isNotEmpty() && delegateExpression?.allValueOriginsCovered(flow) { origin ->
        origin.valueCall()?.isCoveredFactory(
            flow = flow,
            acceptedFactories = acceptedFactories,
            propertyType = type,
            reportableType = reportableType,
            isReportedSource = isReportedSource,
        ) == true
    } == true
}

private fun KtCallExpression.isCoveredFactory(
    flow: MutableValueFlow,
    acceptedFactories: Set<String>,
    propertyType: KotlinType,
    reportableType: (KtTypeReference) -> KotlinType?,
    isReportedSource: (KtExpression) -> Boolean,
): Boolean {
    val bindingContext = flow.bindingContext
    val call = getResolvedCall(bindingContext)
    val name = call?.run { resultingDescriptor.original.fqNameSafe.asString() }
    val typeArgument = typeArguments.singleOrNull()?.typeReference?.let(reportableType)
    val valueArgument = call?.valueArgumentsByIndex?.firstOrNull()
        ?.arguments
        ?.singleOrNull()
        ?.getArgumentExpression()
    return name in acceptedFactories && when {
        typeArgument != null && KotlinTypeChecker.DEFAULT.isSubtypeOf(propertyType, typeArgument) -> {
            true
        }
        name == LAZY_FACTORY -> {
            val results = lazyResults(bindingContext)
            results.isNotEmpty() && results.all { it.allValueOriginsCovered(flow, isCovered = isReportedSource) }
        }
        else -> {
            valueArgument?.allValueOriginsCovered(flow, isCovered = isReportedSource) == true
        }
    }
}

private fun KtCallExpression.lazyResults(bindingContext: BindingContext): List<KtExpression> = valueArguments
    .filter { isLazyInitializer(it, bindingContext) }
    .mapNotNull { it.lambdaLiteral() }
    .flatMap { it.resultExpressions(bindingContext) }
    .filter { it.canSupplyValue(bindingContext) }

private const val LAZY_FACTORY = "kotlin.lazy"

private val MAP_DELEGATE_OPERATORS = setOf(
    "kotlin.collections.getValue",
    "kotlin.collections.getVar",
    "kotlin.collections.setValue",
)

private val PROPERTY_DELEGATE_OPERATORS = setOf(
    "kotlin.properties.ReadOnlyProperty.getValue",
    "kotlin.properties.ReadWriteProperty.getValue",
    "kotlin.properties.ReadWriteProperty.setValue",
)

private val STANDARD_DELEGATE_FACTORIES = setOf(
    "kotlin.properties.Delegates.notNull",
    "kotlin.properties.Delegates.observable",
    "kotlin.properties.Delegates.vetoable",
)

private val LAZY_FACTORIES = setOf(LAZY_FACTORY, "kotlin.lazyOf")

private val PROPERTY_FACTORIES = setOf("kotlin.properties.Delegates.observable", "kotlin.properties.Delegates.notNull")

private val READ_WRITE_GETTERS = setOf(
    "kotlin.properties.ReadWriteProperty.getValue",
    "kotlin.properties.ReadOnlyProperty.getValue",
)
