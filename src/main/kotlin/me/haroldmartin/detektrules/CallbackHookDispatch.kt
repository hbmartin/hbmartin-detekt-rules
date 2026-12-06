package me.haroldmartin.detektrules

import org.jetbrains.kotlin.descriptors.ClassDescriptor
import org.jetbrains.kotlin.descriptors.DeclarationDescriptor
import org.jetbrains.kotlin.descriptors.FunctionDescriptor
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.incremental.components.NoLookupLocation
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtFunctionLiteral
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtSuperExpression
import org.jetbrains.kotlin.psi.KtThisExpression
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.psi.psiUtil.getQualifiedExpressionForSelector
import org.jetbrains.kotlin.psi.psiUtil.parents
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.DescriptorToSourceUtils
import org.jetbrains.kotlin.resolve.calls.util.getResolvedCall
import org.jetbrains.kotlin.resolve.descriptorUtil.overriddenTreeAsSequence
import org.jetbrains.kotlin.resolve.scopes.receivers.ExpressionReceiver
import org.jetbrains.kotlin.resolve.scopes.receivers.ImplicitReceiver

internal fun protectedHooks(
    overrides: List<KtNamedFunction>,
    callable: List<FunctionDescriptor>,
    receiver: ClassDescriptor,
    context: BindingContext,
): Set<KtNamedFunction> = buildSet {
    val visited = buildSet<FunctionDescriptor> {
        val visit = DeepRecursiveFunction<FunctionDescriptor, Unit> { descriptor ->
            if (add(descriptor.original)) {
                descriptor.virtualTargets(receiver, context).forEach { callRecursive(it) }
            }
        }
        callable.flatMap { it.implementations() }.forEach { visit(it) }
    }
    overrides.filterTo(this) { function ->
        context[BindingContext.FUNCTION, function]?.run { original in visited } == true
    }
}

private fun FunctionDescriptor.implementations(): List<FunctionDescriptor> = if (kind.isReal) {
    listOf(original).filter { modality != Modality.ABSTRACT }
} else {
    overriddenDescriptors.flatMap { it.implementations() }.distinct()
}

private fun FunctionDescriptor.virtualTargets(
    receiver: ClassDescriptor,
    context: BindingContext,
): List<FunctionDescriptor> {
    val function = DescriptorToSourceUtils.descriptorToDeclaration(original) as? KtNamedFunction
    val owner = containingDeclaration as? ClassDescriptor
    if (function == null || owner == null) return emptyList()
    val calls = function.bodyExpression?.collectDescendantsOfType<KtCallExpression>().orEmpty()
    return calls.filter { call ->
        call.parents.takeWhile { it != function }.filterIsInstance<KtFunction>().all {
            it is KtFunctionLiteral && it.isSynchronousArgument(context)
        }
    }.flatMap { it.virtualTargets(owner, receiver, context) }
}

private fun KtCallExpression.virtualTargets(
    owner: ClassDescriptor,
    receiver: ClassDescriptor,
    context: BindingContext,
): List<FunctionDescriptor> {
    val resolved = getResolvedCall(context)
    val target = resolved?.resultingDescriptor as? FunctionDescriptor ?: return emptyList()
    val dispatch = resolved.dispatchReceiver
    val explicit = (dispatch as? ExpressionReceiver)?.expression
    val isSuper = getQualifiedExpressionForSelector()?.receiverExpression is KtSuperExpression
    val ownerDeclaration = if (dispatch is ImplicitReceiver) {
        dispatch.declarationDescriptor
    } else {
        (explicit as? KtThisExpression)?.thisOwner(context)
    }
    return when {
        isSuper -> {
            target.implementations()
        }
        ownerDeclaration?.isCurrentReceiver(owner, context) == true -> {
            val signatures = target.overriddenTreeAsSequence(true).map { it.original }.toSet()
            val implementations = receiver.unsubstitutedMemberScope.getContributedFunctions(
                target.name,
                NoLookupLocation.FROM_IDE,
            ).filter { candidate ->
                candidate.overriddenTreeAsSequence(true).any { it.original in signatures }
            }
            implementations.ifEmpty { listOf(target) }.flatMap { it.implementations() }
        }
        else -> {
            emptyList()
        }
    }
}

private fun KtFunctionLiteral.isSynchronousArgument(context: BindingContext): Boolean {
    val (call, _) = (parent as? KtLambdaExpression)?.argumentCall() ?: return false
    return call.getResolvedCall(context)?.callbackTiming(context) == CallbackTiming.SYNCHRONOUS
}

private fun KtThisExpression.thisOwner(context: BindingContext): DeclarationDescriptor? =
    context[BindingContext.THIS_REFERENCE_TARGET, instanceReference]?.containingDeclaration

private fun DeclarationDescriptor.isCurrentReceiver(owner: ClassDescriptor, context: BindingContext): Boolean =
    generateSequence(this) { it.enclosingReceiver(context) }.any { it.original == owner.original }

private fun DeclarationDescriptor.enclosingReceiver(context: BindingContext): DeclarationDescriptor? {
    val source = scopeReceiver(context)
    val function = DescriptorToSourceUtils.descriptorToDeclaration(this) as? KtFunctionLiteral
    val scope = (function?.parent as? KtLambdaExpression)?.argumentCall()?.first
    val call = scope?.getResolvedCall(context)
    val implicit = call?.extensionReceiver as? ImplicitReceiver
    return (source as? KtThisExpression)?.thisOwner(context)
        ?: implicit?.declarationDescriptor.takeIf { call?.callbackName in RECEIVER_SCOPE_CALLS }
}

private val RECEIVER_SCOPE_CALLS = setOf("kotlin.apply", "kotlin.run")
