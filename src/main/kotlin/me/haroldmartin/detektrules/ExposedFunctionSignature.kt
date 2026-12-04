package me.haroldmartin.detektrules

import org.jetbrains.kotlin.builtins.getReceiverTypeFromFunctionType
import org.jetbrains.kotlin.builtins.getReturnTypeFromFunctionType
import org.jetbrains.kotlin.builtins.getValueParameterTypesFromFunctionType
import org.jetbrains.kotlin.builtins.isBuiltinFunctionalType
import org.jetbrains.kotlin.descriptors.ClassConstructorDescriptor
import org.jetbrains.kotlin.descriptors.ValueParameterDescriptor
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtFunctionLiteral
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtTypeReference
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

internal fun KtExpression.exposesSignature(
    function: KtFunction,
    reference: KtTypeReference,
    exposedType: KotlinType,
    flow: MutableValueFlow,
): Boolean {
    val value = (function as? KtFunctionLiteral)?.parent as? KtLambdaExpression ?: function
    val functionType = value.getType(flow.bindingContext)
    val writtenType = reference.getAbbreviatedTypeOrType(flow.bindingContext)
    val exposed = exposedTypeOf(value, exposedType, flow)
    return functionType != null && writtenType != null && exposed?.isBuiltinFunctionalType == true &&
        KotlinTypeChecker.DEFAULT.isSubtypeOf(functionType.makeNotNullable(), exposed.makeNotNullable()) &&
        function.signatureSlot(reference, exposed)?.includes(writtenType) == true
}

// Walk the parts that can produce the result, narrowing the expected type when descending into a function or container.
private fun KtExpression.exposedTypeOf(
    value: KtExpression,
    expectedType: KotlinType,
    flow: MutableValueFlow,
): KotlinType? = when {
    this == value -> expectedType
    !isAncestor(value, strict = true) -> null
    else -> valueParts(flow).firstNotNullOfOrNull { it.exposedTypeOf(value, expectedType, flow) }
        ?: nestedResultParts(expectedType, flow.bindingContext).firstNotNullOfOrNull { (part, type) ->
            part.exposedTypeOf(value, type, flow)
        }
}

private fun KtExpression.nestedResultParts(
    expectedType: KotlinType,
    bindingContext: BindingContext,
): List<Pair<KtExpression, KotlinType>> = when (this) {
    is KtCallExpression -> {
        containerParts(expectedType, bindingContext)
    }
    is KtBinaryExpression, is KtQualifiedExpression -> {
        pairParts(expectedType, bindingContext)
    }
    else -> {
        val function = (this as? KtLambdaExpression)?.functionLiteral ?: this as? KtNamedFunction
        val returnType = expectedType.takeIf { it.isBuiltinFunctionalType }?.getReturnTypeFromFunctionType()
        if (function != null && returnType != null) {
            function.resultExpressions(bindingContext).map { it to returnType }
        } else {
            emptyList()
        }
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

private fun KtExpression.pairParts(
    expectedType: KotlinType,
    bindingContext: BindingContext,
): List<Pair<KtExpression, KotlinType>> {
    val selector = (this as? KtQualifiedExpression)?.selectorExpression as? KtCallExpression
    val call = (selector ?: this).getResolvedCall(bindingContext)
    val name = call?.run { resultingDescriptor.original.fqNameSafe.asString() }
    val parts = when {
        name != "kotlin.to" -> {
            emptyList()
        }
        this is KtBinaryExpression -> {
            listOf(left, right)
        }
        this is KtQualifiedExpression -> {
            val argument = selector?.valueArguments?.singleOrNull()?.getArgumentExpression()
            listOf(receiverExpression, argument)
        }
        else -> {
            emptyList()
        }
    }
    return parts.mapIndexedNotNull { index, expression ->
        val elementType = expectedType.typeArgument(index)
        if (expression != null && elementType != null) expression to elementType else null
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
