package me.haroldmartin.detektrules

import org.jetbrains.kotlin.builtins.getReturnTypeFromFunctionType
import org.jetbrains.kotlin.builtins.isBuiltinFunctionalType
import org.jetbrains.kotlin.descriptors.DeclarationDescriptor
import org.jetbrains.kotlin.descriptors.FunctionDescriptor
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPropertyDelegate
import org.jetbrains.kotlin.psi.KtThisExpression
import org.jetbrains.kotlin.psi.ValueArgument
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.psi.psiUtil.getQualifiedExpressionForSelector
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.calls.model.ArgumentMatch
import org.jetbrains.kotlin.resolve.calls.util.getResolvedCall
import org.jetbrains.kotlin.resolve.descriptorUtil.fqNameSafe
import org.jetbrains.kotlin.resolve.scopes.receivers.ImplicitReceiver
import org.jetbrains.kotlin.types.TypeUtils

// This selector's result is its receiver, or a view backed by it, so the two are one collection.
internal fun KtExpression.computeReceiverSharing(flow: MutableValueFlow): Boolean {
    val descriptor = getResolvedCall(flow.bindingContext)?.resultingDescriptor
    val isScopeFunction = descriptor?.extensionReceiverParameter != null &&
        descriptor.fqNameSafe.asString() in SCOPE_FUNCTION_FQ_NAMES
    return descriptor?.matchesOrOverrides(RECEIVER_SHARING_FQ_NAMES) == true ||
        isScopeFunction && (this as? KtCallExpression)?.lambdaMayReturnReceiver(flow) == true
}

// The extension or lambda whose implicit receiver this call shares, e.g. `subList(0, 1)` inside
// `fun MutableList<Int>.trim()` or `list.run { ... }`.
internal fun KtExpression.sharedImplicitReceiver(flow: MutableValueFlow): DeclarationDescriptor? {
    val receiver = getResolvedCall(flow.bindingContext)
        ?.run { (extensionReceiver ?: dispatchReceiver) as? ImplicitReceiver }
    val isShared = receiver != null && getQualifiedExpressionForSelector() == null && flow.sharesReceiver(this)
    return receiver?.declarationDescriptor.takeIf { isShared }
}

// A known forwarding call can return the result of a lambda whose result type matches the call's type parameter.
internal fun KtCallExpression.returnsResultOf(argument: ValueArgument, bindingContext: BindingContext): Boolean {
    val resolvedCall = getResolvedCall(bindingContext)?.takeIf {
        it.resultingDescriptor.original.fqNameSafe.asString() in RESULT_FORWARDING_FQ_NAMES
    } ?: return false
    val parameterType = (resolvedCall.getArgumentMapping(argument) as? ArgumentMatch)
        ?.run { valueParameter.original.type }
    val lambdaResult = parameterType?.takeIf { it.isBuiltinFunctionalType }?.getReturnTypeFromFunctionType()
    val typeParameter = resolvedCall.resultingDescriptor.original.returnType
        ?.let { TypeUtils.getTypeParameterDescriptorOrNull(it) }
    val lambdaTypeParameter = lambdaResult?.let { TypeUtils.getTypeParameterDescriptorOrNull(it) }
    return typeParameter != null && lambdaTypeParameter == typeParameter
}

// The value of this call, or of the property it delegates, is the result of the lambda passed as this argument.
internal fun KtCallExpression.yieldsResultOf(argument: ValueArgument, bindingContext: BindingContext): Boolean {
    val delegate = generateSequence<KtExpression>(this) { it.outerValueWrapper() }.lastOrNull()
    val property = (delegate?.parent as? KtPropertyDelegate)?.parent as? KtProperty
    return property != null && property.standardLazyDelegate(bindingContext) == delegate &&
        isLazyInitializer(argument, bindingContext) ||
        returnsResultOf(argument, bindingContext)
}

// `let` and `run` share their receiver when some result of their lambda can be that receiver.
private fun KtCallExpression.lambdaMayReturnReceiver(flow: MutableValueFlow): Boolean {
    val literal = valueArguments.singleOrNull()?.lambdaLiteral()
    val function = literal?.let { flow.bindingContext[BindingContext.FUNCTION, it] }
    return literal != null && function != null && literal.resultExpressions(flow.bindingContext).asSequence()
        .flatMap { it.valueSources(flow) }
        .any { it.refersToReceiverOf(function, flow) }
}

// This is the lambda's parameter or receiver: `it`, a named parameter, `this`, or a call sharing the implicit receiver.
private fun KtExpression.refersToReceiverOf(function: FunctionDescriptor, flow: MutableValueFlow): Boolean =
    directlyRefersToReceiverOf(function, flow.bindingContext) || sharedImplicitReceiver(flow) == function

private fun KtExpression.directlyRefersToReceiverOf(
    function: FunctionDescriptor,
    bindingContext: BindingContext,
): Boolean {
    val target = when (this) {
        is KtNameReferenceExpression -> bindingContext[BindingContext.REFERENCE_TARGET, this]
        is KtThisExpression -> bindingContext[BindingContext.THIS_REFERENCE_TARGET, instanceReference]
        else -> null
    }
    val receivers = listOfNotNull(function.valueParameters.singleOrNull(), function.extensionReceiverParameter)
    return target != null && target in receivers
}

internal fun KtCallExpression.returnsUnchangedReceiver(bindingContext: BindingContext): Boolean =
    resolvedDescriptor(bindingContext)?.run { original.fqNameSafe.asString() } in UNCHANGED_RECEIVER_SCOPE_FUNCTIONS

internal fun KtCallExpression.returnsOnlyLambdaResult(bindingContext: BindingContext): Boolean =
    resolvedDescriptor(bindingContext)?.run { original.fqNameSafe.asString() } in EXHAUSTIVE_LAMBDA_RESULTS

// An extension let/run cannot return its input, and an also/apply lambda cannot store anything on it, when the lambda
// never references that input. Destructuring a lambda parameter reads the input's components.
internal fun KtCallExpression.ignoresScopeReceiver(bindingContext: BindingContext): Boolean {
    val descriptor = resolvedDescriptor(bindingContext)?.original
    val literal = valueArguments.singleOrNull()?.lambdaLiteral()
        ?.takeIf { lambda -> lambda.valueParameters.all { it.destructuringDeclaration == null } }
    val function = literal?.let { bindingContext[BindingContext.FUNCTION, it] }
    val isScopeFunction = descriptor?.extensionReceiverParameter != null &&
        descriptor.fqNameSafe.asString() in IGNORABLE_RECEIVER_SCOPE_FUNCTIONS
    return isScopeFunction &&
        literal != null && function != null && literal.collectDescendantsOfType<KtExpression>().none { expression ->
            expression.directlyRefersToReceiverOf(function, bindingContext) ||
                expression.getResolvedCall(bindingContext)?.run {
                    (extensionReceiver as? ImplicitReceiver)?.declarationDescriptor == function ||
                        (dispatchReceiver as? ImplicitReceiver)?.declarationDescriptor == function
                } == true
        }
}

private val SCOPE_FUNCTION_FQ_NAMES = setOf("kotlin.let", "kotlin.run")

private val EXHAUSTIVE_LAMBDA_RESULTS = SCOPE_FUNCTION_FQ_NAMES + "kotlin.with"

private val UNCHANGED_RECEIVER_SCOPE_FUNCTIONS = setOf("kotlin.apply", "kotlin.also")

private val IGNORABLE_RECEIVER_SCOPE_FUNCTIONS = SCOPE_FUNCTION_FQ_NAMES + UNCHANGED_RECEIVER_SCOPE_FUNCTIONS

private val RESULT_FORWARDING_FQ_NAMES = SCOPE_FUNCTION_FQ_NAMES + setOf(
    // Standard library.
    "kotlin.with",
    "kotlin.synchronized",
    "kotlin.use",
    "kotlin.io.use",
    "kotlin.io.useLines",
    "kotlin.io.path.useLines",
    "kotlin.collections.ifEmpty",
    "kotlin.collections.getOrPut",
    "kotlin.collections.getOrElse",
    "kotlin.collections.elementAtOrElse",
    "kotlin.collections.fold",
    "kotlin.collections.foldIndexed",
    "kotlin.collections.foldRight",
    "kotlin.collections.foldRightIndexed",
    "kotlin.collections.reduce",
    "kotlin.collections.reduceIndexed",
    "kotlin.collections.reduceOrNull",
    "kotlin.collections.reduceIndexedOrNull",
    "kotlin.collections.reduceRight",
    "kotlin.collections.reduceRightIndexed",
    "kotlin.collections.reduceRightOrNull",
    "kotlin.collections.reduceRightIndexedOrNull",
    "kotlin.sequences.elementAtOrElse",
    "kotlin.sequences.fold",
    "kotlin.sequences.foldIndexed",
    "kotlin.sequences.reduce",
    "kotlin.sequences.reduceIndexed",
    "kotlin.sequences.reduceOrNull",
    "kotlin.sequences.reduceIndexedOrNull",
    "kotlin.text.ifEmpty",
    "kotlin.text.ifBlank",
    "kotlin.text.fold",
    "kotlin.text.foldIndexed",
    "kotlin.text.foldRight",
    "kotlin.text.foldRightIndexed",
    "kotlin.concurrent.withLock",
    "kotlin.concurrent.read",
    "kotlin.concurrent.write",
    "kotlin.concurrent.getOrSet",
    "kotlin.getOrElse",
    "kotlin.fold",
    // kotlinx.coroutines.
    "kotlinx.coroutines.withContext",
    "kotlinx.coroutines.coroutineScope",
    "kotlinx.coroutines.supervisorScope",
    "kotlinx.coroutines.withTimeout",
    "kotlinx.coroutines.withTimeoutOrNull",
    "kotlinx.coroutines.runBlocking",
    "kotlinx.coroutines.runInterruptible",
    "kotlinx.coroutines.sync.withLock",
    "kotlinx.coroutines.sync.withPermit",
)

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
