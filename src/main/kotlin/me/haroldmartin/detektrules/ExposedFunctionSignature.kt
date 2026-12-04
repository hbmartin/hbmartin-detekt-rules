package me.haroldmartin.detektrules

import org.jetbrains.kotlin.builtins.getReceiverTypeFromFunctionType
import org.jetbrains.kotlin.builtins.getReturnTypeFromFunctionType
import org.jetbrains.kotlin.builtins.getValueParameterTypesFromFunctionType
import org.jetbrains.kotlin.builtins.isBuiltinFunctionalType
import org.jetbrains.kotlin.descriptors.ClassConstructorDescriptor
import org.jetbrains.kotlin.descriptors.ValueParameterDescriptor
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtFunctionLiteral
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
// this result, is exposed if the narrowest type the walk reached includes the function value's type.
internal fun KtExpression?.exposesSignature(
    function: KtFunction,
    reference: KtTypeReference,
    exposedType: KotlinType,
    flow: MutableValueFlow,
): Boolean {
    val value = (function as? KtFunctionLiteral)?.parent as? KtLambdaExpression ?: function
    val functionType = value.getType(flow.bindingContext)
    val writtenType = reference.getAbbreviatedTypeOrType(flow.bindingContext)
    val exposure = this?.exposureOf(value, exposedType, flow) ?: Exposure.Opaque(exposedType)
    return functionType != null && writtenType != null && when (exposure) {
        is Exposure.Reached -> {
            exposure.exposes(
                function = function,
                reference = reference,
                functionType = functionType,
                writtenType = writtenType,
            )
        }
        is Exposure.Opaque -> {
            exposure.exposes(
                function = function,
                reference = reference,
                functionType = functionType,
                writtenType = writtenType,
            )
        }
        Exposure.Discarded -> {
            false
        }
    }
}

// How a function value reaches a declaration's result, found by walking down from that result.
private sealed interface Exposure {
    // The walk reached the function value, expecting this type there.
    class Reached(val type: KotlinType) : Exposure {
        // The function value fits the expected function type, whose slot for the written type includes it.
        fun exposes(
            function: KtFunction,
            reference: KtTypeReference,
            functionType: KotlinType,
            writtenType: KotlinType,
        ): Boolean = type.isBuiltinFunctionalType &&
            KotlinTypeChecker.DEFAULT.isSubtypeOf(functionType.makeNotNullable(), type.makeNotNullable()) &&
            function.signatureSlot(reference, type)?.includes(writtenType) == true
    }

    // The function value is inside a call or operator the walk cannot follow, which produces this type.
    class Opaque(private val type: KotlinType) : Exposure {
        fun exposes(
            function: KtFunction,
            reference: KtTypeReference,
            functionType: KotlinType,
            writtenType: KotlinType,
        ): Boolean = type.signatureTypes().any { candidate ->
            Reached(candidate).exposes(
                function = function,
                reference = reference,
                functionType = functionType,
                writtenType = writtenType,
            )
        }

        private fun KotlinType.signatureTypes(): Sequence<KotlinType> = sequenceOf(this) + arguments.asSequence()
            .filterNot { it.isStarProjection }
            .flatMap { it.type.signatureTypes() }
    }

    // The function value is in a statement or condition whose value never becomes the result.
    data object Discarded : Exposure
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
            val pair = pairOperands(flow.bindingContext)
            val routes = if (pair != null) {
                pair.mapIndexedNotNull { index, part -> expectedType.typeArgument(index)?.let { part?.to(it) } }
            } else {
                valueParts(flow).map { it to expectedType } + nestedResultParts(expectedType, flow.bindingContext)
            }
            val exposures = routes.mapNotNull { (part, type) -> part.exposureOf(value, type, flow) }
            exposures.firstOrNull { it is Exposure.Reached }
                ?: exposures.firstOrNull { it is Exposure.Opaque }
                ?: exposures.firstOrNull()
                ?: if (pair != null || discardsUnreached(value, flow)) {
                    Exposure.Discarded
                } else {
                    Exposure.Opaque(expectedType)
                }
        }
    }

// Blocks and branches select their result. Scope functions can also prove that an input is discarded: an also/apply
// lambda that never touches its receiver, or a let/run whose lambda result cannot be its receiver.
private fun KtExpression.discardsUnreached(value: KtExpression, flow: MutableValueFlow): Boolean = when (this) {
    is KtBlockExpression, is KtIfExpression, is KtWhenExpression, is KtTryExpression -> {
        true
    }
    is KtCallExpression -> {
        returnsUnchangedReceiver(flow.bindingContext) && ignoresScopeReceiver(flow.bindingContext)
    }
    is KtQualifiedExpression -> {
        val selector = selectorExpression as? KtCallExpression
        receiverExpression.isAncestor(value, strict = false) &&
            selector?.returnsOnlyLambdaResult(flow.bindingContext) == true &&
            selector.ignoresScopeReceiver(flow.bindingContext)
    }
    else -> {
        false
    }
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

// Map an argument to the particular slot it supplies. Matching another argument's type cannot expose this value.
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

private fun KotlinType.includes(type: KotlinType): Boolean =
    KotlinTypeChecker.DEFAULT.equalTypes(makeNotNullable(), type.makeNotNullable()) ||
        arguments.any { !it.isStarProjection && it.type.includes(type) }

private val ELEMENT_CONTAINER_FACTORIES = setOf(
    "kotlin.arrayOf",
    "kotlin.collections.arrayListOf",
    "kotlin.collections.hashSetOf",
    "kotlin.collections.linkedSetOf",
    "kotlin.collections.listOf",
    "kotlin.collections.listOfNotNull",
    "kotlin.collections.mutableListOf",
    "kotlin.collections.setOf",
    "kotlin.collections.mutableSetOf",
    "kotlin.sequences.sequenceOf",
)

private val TUPLE_CONSTRUCTORS = setOf("kotlin.Pair.<init>", "kotlin.Triple.<init>")
private val MAP_FACTORIES = setOf(
    "kotlin.collections.hashMapOf",
    "kotlin.collections.linkedMapOf",
    "kotlin.collections.mapOf",
    "kotlin.collections.mutableMapOf",
)
