package me.haroldmartin.detektrules

import org.jetbrains.kotlin.builtins.getReceiverTypeFromFunctionType
import org.jetbrains.kotlin.builtins.getReturnTypeFromFunctionType
import org.jetbrains.kotlin.builtins.getValueParameterTypesFromFunctionType
import org.jetbrains.kotlin.builtins.isBuiltinFunctionalType
import org.jetbrains.kotlin.descriptors.ClassConstructorDescriptor
import org.jetbrains.kotlin.descriptors.ValueParameterDescriptor
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtIfExpression
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtTryExpression
import org.jetbrains.kotlin.psi.KtTypeReference
import org.jetbrains.kotlin.psi.KtWhenExpression
import org.jetbrains.kotlin.psi.psiUtil.isAncestor
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.bindingContextUtil.getAbbreviatedTypeOrType
import org.jetbrains.kotlin.resolve.calls.model.ArgumentMatch
import org.jetbrains.kotlin.resolve.calls.model.ResolvedCall
import org.jetbrains.kotlin.resolve.calls.util.getResolvedCall
import org.jetbrains.kotlin.resolve.calls.util.getType
import org.jetbrains.kotlin.resolve.descriptorUtil.fqNameSafe
import org.jetbrains.kotlin.types.KotlinType
import org.jetbrains.kotlin.types.KotlinTypeFactory
import org.jetbrains.kotlin.types.TypeAttributes
import org.jetbrains.kotlin.types.checker.KotlinTypeChecker
import org.jetbrains.kotlin.types.typeUtil.makeNotNullable

// Whether this result, of a declaration whose inferred type is the exposed type, can return the function value
// with the written type in the given slot of its signature. A value the walk cannot follow, or that is outside
// this result, is exposed if the narrowest type the walk reached includes the function value's type. The walk looks
// for the carrier: the function value itself, or a reference that holds it.
internal fun KtExpression?.exposesSignature(
    function: KtFunction,
    reference: KtTypeReference,
    exposedType: KotlinType,
    flow: MutableValueFlow,
    carrier: KtExpression = function.valueExpression,
): Boolean {
    val functionType = function.valueExpression.getType(flow.bindingContext)
    val writtenType = reference.getAbbreviatedTypeOrType(flow.bindingContext)
    if (functionType == null || writtenType == null) return false
    val exposure = this?.exposureOf(carrier, exposedType, flow) ?: Exposure.Opaque(exposedType)
    return exposure.exposes(
        CallbackSignature(
            function = function,
            reference = reference,
            functionType = functionType,
            writtenType = writtenType,
        ),
    )
}

internal class CallbackSignature(
    private val function: KtFunction,
    private val reference: KtTypeReference,
    private val functionType: KotlinType,
    private val writtenType: KotlinType,
) {
    fun fits(type: KotlinType): Boolean = type.isBuiltinFunctionalType &&
        KotlinTypeChecker.DEFAULT.isSubtypeOf(functionType.makeNotNullable(), type.makeNotNullable()) &&
        function.signatureSlot(reference, type)?.includes(writtenType) == true

    fun canBeExposedBy(type: KotlinType): Boolean =
        fits(type) || type.arguments.any { !it.isStarProjection && canBeExposedBy(it.type) }

    private fun KotlinType.includes(type: KotlinType): Boolean =
        KotlinTypeChecker.DEFAULT.equalTypes(makeNotNullable(), type.makeNotNullable()) ||
            arguments.any { !it.isStarProjection && it.type.includes(type) }
}

// How a function value reaches a declaration's result, found by walking down from that result.
private sealed interface Exposure {
    fun exposes(signature: CallbackSignature): Boolean

    // The walk reached the function value, expecting this type there.
    class Reached(val type: KotlinType) : Exposure {
        // The function value fits the expected function type, whose slot for the written type includes it.
        override fun exposes(signature: CallbackSignature): Boolean = signature.fits(type)
    }

    class Stored(
        private val type: KotlinType,
        private val block: ScopeCallbackFlow,
        private val value: KtExpression,
    ) : Exposure {
        override fun exposes(signature: CallbackSignature): Boolean =
            signature.canBeExposedBy(type) && block.stores(value, signature)
    }

    // The function value is inside a call or operator the walk cannot follow, which produces this type.
    class Opaque(private val type: KotlinType) : Exposure {
        override fun exposes(signature: CallbackSignature): Boolean = signature.canBeExposedBy(type)
    }

    // The function value is in a statement or condition whose value never becomes the result.
    data object Discarded : Exposure {
        override fun exposes(signature: CallbackSignature): Boolean = false
    }
}

// Walk the parts that can produce the result, narrowing the expected type when descending into a function or container.
// Several routes can contain the value, e.g. both the selector and the pair in `1.to { ... }`: the most exact one wins.
private fun KtExpression.exposureOf(value: KtExpression, expectedType: KotlinType, flow: MutableValueFlow): Exposure? =
    when {
        this == value -> {
            Exposure.Reached(expectedType)
        }
        !isAncestor(value, strict = true) -> {
            null
        }
        else -> {
            val block = (this as? KtCallExpression)?.receiverBlock(value, flow)
            val exposures = resultRoutes(expectedType, flow).mapNotNull { (part, type) ->
                part.exposureOf(value, type, flow)
            }
            exposures.firstOrNull { it is Exposure.Reached }
                ?: block?.let { Exposure.Stored(expectedType, it, value) }
                ?: exposures.firstOrNull { it is Exposure.Stored }
                ?: exposures.firstOrNull { it is Exposure.Opaque }
                ?: exposures.firstOrNull()
                ?: if (pairOperands(flow.bindingContext) != null || discardsUnreached(value, flow)) {
                    Exposure.Discarded
                } else {
                    Exposure.Opaque(expectedType)
                }
        }
    }

internal fun KtExpression.resultRoutes(type: KotlinType, flow: MutableValueFlow): List<Pair<KtExpression, KotlinType>> =
    pairOperands(flow.bindingContext)?.mapIndexedNotNull { index, part ->
        type.typeArgument(index)?.let { part?.to(it) }
    } ?: valueParts(flow).map { it to type } + nestedResultParts(type, flow.bindingContext)

// Blocks and branches select their result. A scope block can also discard a callback that does not reach its result
// or the receiver it returns.
private fun KtExpression.discardsUnreached(value: KtExpression, flow: MutableValueFlow): Boolean = when (this) {
    is KtBlockExpression, is KtIfExpression, is KtWhenExpression, is KtTryExpression -> {
        true
    }
    is KtQualifiedExpression -> {
        val selector = selectorExpression as? KtCallExpression
        val discardsReceiver = receiverExpression.isAncestor(value, strict = false) &&
            selector?.returnsOnlyLambdaResult(flow.bindingContext) == true &&
            (selector.ignoresScopeReceiver(flow.bindingContext) || discardsPairComponent(value, selector, flow))
        discardsReceiver || selector?.hasEmptyDestinationInput(value, flow) == true
    }
    is KtCallExpression -> {
        hasEmptyDestinationInput(value, flow)
    }
    is KtBinaryExpression -> {
        val operation = operationReference.getResolvedCall(flow.bindingContext)?.resultingDescriptor
        right?.isAncestor(value, strict = false) == true && operation?.isRemovingOperation == true
    }
    else -> {
        false
    }
}

private fun KtCallExpression.hasEmptyDestinationInput(value: KtExpression, flow: MutableValueFlow): Boolean {
    val call = getResolvedCall(flow.bindingContext)
    val target = call?.destination()
    return target != null && !target.isAncestor(value, strict = false) &&
        flow.callbackSources().destinationValues(call, this).ordered?.isEmpty() == true
}

private fun KtExpression.nestedResultParts(
    expectedType: KotlinType,
    bindingContext: BindingContext,
): List<Pair<KtExpression, KotlinType>> {
    if (this is KtCallExpression) return containerParts(expectedType, bindingContext)
    val function = (this as? KtLambdaExpression)?.functionLiteral ?: this as? KtNamedFunction
    val returnType = expectedType.takeIf { it.isBuiltinFunctionalType }?.getReturnTypeFromFunctionType()
    return if (function != null && returnType != null) {
        function.resultExpressions(bindingContext).map { it to returnType }
    } else {
        emptyList()
    }
}

// Map an argument to the particular type slot it initializes.
private fun KtCallExpression.containerParts(
    expectedType: KotlinType,
    bindingContext: BindingContext,
): List<Pair<KtExpression, KotlinType>> {
    val call = getResolvedCall(bindingContext) ?: return emptyList()
    val name = call.resultingDescriptor.original.fqNameSafe.asString()
    return valueArguments.mapNotNull { argument ->
        val expression = argument.getArgumentExpression()
        val parameter = (call.getArgumentMapping(argument) as? ArgumentMatch)?.run { valueParameter.original }
        val type = when {
            name in ELEMENT_CONTAINER_FACTORIES -> expectedType.typeArgument(0)
            name in MAP_FACTORIES -> expression?.expectedMapEntryType(expectedType, bindingContext)
            name in TUPLE_CONSTRUCTORS -> parameter?.run { expectedType.typeArgument(index) }
            else -> parameter?.let { call.constructorPropertyType(it, expectedType, bindingContext) }
        }
        if (expression != null && type != null) expression to type else null
    }
}

private fun ResolvedCall<*>.constructorPropertyType(
    parameter: ValueParameterDescriptor,
    expectedType: KotlinType,
    bindingContext: BindingContext,
): KotlinType? {
    val constructor = (resultingDescriptor as? ClassConstructorDescriptor)?.takeIf { it.isPrimary }
    val owner = constructor?.containingDeclaration
    val property = bindingContext[BindingContext.VALUE_PARAMETER_AS_PROPERTY, parameter]
    val index = owner?.run { declaredTypeParameters.indexOf(parameter.type.constructor.declarationDescriptor) }
    return index?.takeIf { property != null && expectedType.constructor.declarationDescriptor == owner.original }
        ?.let(expectedType::typeArgument)
}

private fun KtExpression.expectedMapEntryType(expectedType: KotlinType, bindingContext: BindingContext): KotlinType? =
    getType(bindingContext)?.takeIf { it.fqNameString == "kotlin.Pair" && expectedType.arguments.size == 2 }
        ?.let { entryType ->
            KotlinTypeFactory.simpleType(
                attributes = TypeAttributes.Empty,
                constructor = entryType.constructor,
                arguments = expectedType.arguments,
                nullable = false,
            )
        }

private fun KtFunction.signatureSlot(reference: KtTypeReference, exposed: KotlinType): KotlinType? {
    val index = valueParameters.indexOfFirst { it.typeReference?.isAncestor(reference, strict = false) == true }
    val isReceiver = receiverTypeReference?.isAncestor(reference, strict = false) == true
    return when {
        index >= 0 -> exposed.getValueParameterTypesFromFunctionType().getOrNull(index)?.type
        isReceiver -> exposed.getReceiverTypeFromFunctionType()
        typeReference?.isAncestor(reference, strict = false) == true -> exposed.getReturnTypeFromFunctionType()
        else -> null
    }
}

private fun KotlinType.typeArgument(index: Int): KotlinType? =
    arguments.getOrNull(index)?.takeUnless { it.isStarProjection }?.type
