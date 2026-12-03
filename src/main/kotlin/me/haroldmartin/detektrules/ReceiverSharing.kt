package me.haroldmartin.detektrules

import org.jetbrains.kotlin.builtins.getReturnTypeFromFunctionType
import org.jetbrains.kotlin.builtins.isBuiltinFunctionalType
import org.jetbrains.kotlin.descriptors.DeclarationDescriptor
import org.jetbrains.kotlin.descriptors.FunctionDescriptor
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtThisExpression
import org.jetbrains.kotlin.psi.ValueArgument
import org.jetbrains.kotlin.psi.psiUtil.getQualifiedExpressionForSelector
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.calls.model.ArgumentMatch
import org.jetbrains.kotlin.resolve.calls.util.getResolvedCall
import org.jetbrains.kotlin.resolve.descriptorUtil.fqNameSafe
import org.jetbrains.kotlin.resolve.scopes.receivers.ImplicitReceiver
import org.jetbrains.kotlin.types.TypeUtils

// This selector's result is its receiver, or a view backed by it, so the two are one collection.
internal fun KtExpression.sharesReceiver(bindingContext: BindingContext): Boolean {
    val descriptor = getResolvedCall(bindingContext)?.resultingDescriptor
    val isScopeFunction = descriptor?.extensionReceiverParameter != null &&
        descriptor.fqNameSafe.asString() in SCOPE_FUNCTION_FQ_NAMES
    return descriptor?.matchesOrOverrides(RECEIVER_SHARING_FQ_NAMES) == true ||
        isScopeFunction && (this as? KtCallExpression)?.lambdaMayReturnReceiver(bindingContext) == true
}

// The extension or lambda whose implicit receiver this call shares, e.g. `subList(0, 1)` inside
// `fun MutableList<Int>.trim()` or `list.run { ... }`.
internal fun KtExpression.sharedImplicitReceiver(bindingContext: BindingContext): DeclarationDescriptor? {
    val receiver = getResolvedCall(bindingContext)?.run { extensionReceiver ?: dispatchReceiver } as? ImplicitReceiver
    val isShared = receiver != null && getQualifiedExpressionForSelector() == null && sharesReceiver(bindingContext)
    return receiver?.declarationDescriptor.takeIf { isShared }
}

// A call such as `run`, `let`, `with`, or `getOrPut` returns what its lambda returns: the lambda's result
// is exactly the type parameter the call returns, unlike `lazy` (`Lazy<T>`) or `map` (`List<R>`).
internal fun KtCallExpression.returnsResultOf(argument: ValueArgument, bindingContext: BindingContext): Boolean {
    val resolvedCall = getResolvedCall(bindingContext)
    val parameterType = (resolvedCall?.getArgumentMapping(argument) as? ArgumentMatch)
        ?.run { valueParameter.original.type }
    val lambdaResult = parameterType?.takeIf { it.isBuiltinFunctionalType }?.getReturnTypeFromFunctionType()
    val typeParameter = resolvedCall?.run { resultingDescriptor.original.returnType }
        ?.let { TypeUtils.getTypeParameterDescriptorOrNull(it) }
    val lambdaTypeParameter = lambdaResult?.let { TypeUtils.getTypeParameterDescriptorOrNull(it) }
    return typeParameter != null && lambdaTypeParameter == typeParameter
}

// `let` and `run` share their receiver when some result of their lambda can be that receiver.
private fun KtCallExpression.lambdaMayReturnReceiver(bindingContext: BindingContext): Boolean {
    val literal = valueArguments.singleOrNull()?.lambdaLiteral()
    val function = literal?.let { bindingContext[BindingContext.FUNCTION, it] }
    return literal != null && function != null && literal.resultExpressions(bindingContext).asSequence()
        .flatMap { it.valueSources(bindingContext) }
        .any { it.refersToReceiverOf(function, bindingContext) }
}

// This is the lambda's parameter or receiver: `it`, a named parameter, `this`, or a call sharing the implicit receiver.
private fun KtExpression.refersToReceiverOf(function: FunctionDescriptor, bindingContext: BindingContext): Boolean {
    val target = when (this) {
        is KtNameReferenceExpression -> bindingContext[BindingContext.REFERENCE_TARGET, this]
        is KtThisExpression -> bindingContext[BindingContext.THIS_REFERENCE_TARGET, instanceReference]
        else -> null
    }
    val receivers = listOfNotNull(function.valueParameters.singleOrNull(), function.extensionReceiverParameter)
    return target != null && target in receivers || sharedImplicitReceiver(bindingContext) == function
}

private val SCOPE_FUNCTION_FQ_NAMES = setOf("kotlin.let", "kotlin.run")

private val RECEIVER_SHARING_FQ_NAMES = setOf(
    // Calls that return their receiver.
    "kotlin.apply",
    "kotlin.also",
    "kotlin.takeIf",
    "kotlin.takeUnless",
    "kotlin.collections.ifEmpty",
    "kotlin.collections.onEach",
    "kotlin.collections.onEachIndexed",
    // Views backed by their receiver.
    "kotlin.collections.MutableMap.keys",
    "kotlin.collections.MutableMap.values",
    "kotlin.collections.MutableMap.entries",
    "kotlin.collections.MutableIterable.iterator",
    "kotlin.collections.MutableList.listIterator",
    "kotlin.collections.MutableList.subList",
    "kotlin.collections.asReversed",
    "kotlin.collections.withDefault",
)
