package me.haroldmartin.detektrules

import org.jetbrains.kotlin.builtins.KotlinBuiltIns
import org.jetbrains.kotlin.descriptors.ClassDescriptor
import org.jetbrains.kotlin.descriptors.DeclarationDescriptor
import org.jetbrains.kotlin.descriptors.FunctionDescriptor
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtThisExpression
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.DescriptorToSourceUtils
import org.jetbrains.kotlin.resolve.calls.model.ResolvedCall

// Null is an opaque alternative. Source outside this file may have no body in this binding context.
internal fun KtProperty.providedDelegateOrigins(
    provider: ResolvedCall<*>,
    context: BindingContext,
): List<KtExpression?> {
    val function = provider.resultingDescriptor.original as? FunctionDescriptor ?: return listOf(null)
    val declaration = provider.providerBody(function)?.takeIf { it.containingFile == containingFile }
    val receiver = (function.extensionReceiverParameter ?: function.dispatchReceiverParameter)?.containingDeclaration
    return declaration?.let { body ->
        collectDelegateOrigins(
            results = body.resultExpressions(context),
            delegate = delegateExpression,
            receiver = receiver?.original,
            context = context,
        )
    } ?: listOf(null)
}

private fun ResolvedCall<*>.providerBody(function: FunctionDescriptor): KtNamedFunction? {
    val dispatchType = dispatchReceiver?.run { type.constructor.declarationDescriptor } as? ClassDescriptor
    val isStatic = function.dispatchReceiverParameter == null || function.modality == Modality.FINAL ||
        dispatchType?.modality == Modality.FINAL
    return if (isStatic) DescriptorToSourceUtils.descriptorToDeclaration(function) as? KtNamedFunction else null
}

@Suppress("AvoidMutableCollections")
private fun collectDelegateOrigins(
    results: List<KtExpression>,
    delegate: KtExpression?,
    receiver: DeclarationDescriptor?,
    context: BindingContext,
): List<KtExpression?> {
    val pending = ArrayDeque(results)
    val seen = mutableSetOf<KtExpression>()
    val origins = linkedSetOf<KtExpression?>()
    while (pending.isNotEmpty() && seen.size < MAX_DELEGATE_ORIGINS) {
        val origin = KtPsiUtil.safeDeparenthesize(pending.removeFirst().stableOrigin(context))
        if (!seen.add(origin) || context.getType(origin)?.let(KotlinBuiltIns::isNothing) == true) continue
        val parts = origin.resultParts()
        when {
            origin.isProviderReceiver(receiver, context) -> {
                if (delegate == null) origins.add(null) else pending.addLast(delegate)
            }
            parts.isNotEmpty() -> {
                pending.addAll(parts)
            }
            else -> {
                origins.add(origin)
            }
        }
    }
    if (pending.isNotEmpty()) origins.add(null)
    return origins.ifEmpty { setOf(null) }.toList()
}

private fun KtExpression.isProviderReceiver(receiver: DeclarationDescriptor?, context: BindingContext): Boolean =
    this is KtThisExpression && receiver != null && receiverOwner(context)?.original == receiver

private const val MAX_DELEGATE_ORIGINS = 64
