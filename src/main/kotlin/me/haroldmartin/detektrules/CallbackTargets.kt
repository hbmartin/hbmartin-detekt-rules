package me.haroldmartin.detektrules

import org.jetbrains.kotlin.descriptors.ClassDescriptor
import org.jetbrains.kotlin.descriptors.FunctionDescriptor
import org.jetbrains.kotlin.descriptors.PropertyDescriptor
import org.jetbrains.kotlin.descriptors.ValueParameterDescriptor
import org.jetbrains.kotlin.psi.KtCallableReferenceExpression
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.DescriptorToSourceUtils
import org.jetbrains.kotlin.resolve.calls.components.CallableReferenceAdaptation
import org.jetbrains.kotlin.resolve.calls.model.FakeKotlinCallArgumentForCallableReference
import org.jetbrains.kotlin.resolve.calls.model.ResolvedCall
import org.jetbrains.kotlin.resolve.calls.model.ResolvedCallArgument
import org.jetbrains.kotlin.resolve.calls.model.ResolvedCallableReferenceArgumentAtom
import org.jetbrains.kotlin.resolve.calls.model.VariableAsFunctionResolvedCall
import org.jetbrains.kotlin.resolve.calls.tower.NewCallableReferenceResolvedCall
import org.jetbrains.kotlin.resolve.calls.util.getResolvedCall
import org.jetbrains.kotlin.types.expressions.DoubleColonLHS

internal data class CallbackOrigin(
    val reference: KtCallableReferenceExpression? = null,
    val propertyReads: List<KtNameReferenceExpression> = emptyList(),
    val unknownPropertyReceivers: Set<ClassDescriptor> = emptySet(),
)

internal data class CallbackTarget(val body: KtFunction, val origin: CallbackOrigin? = null)

internal fun KtNameReferenceExpression.memberInitializerOwner(context: BindingContext): ClassDescriptor? {
    val property = referencedVariable(context) as? PropertyDescriptor
    val declaration = property?.let(DescriptorToSourceUtils::descriptorToDeclaration) as? KtProperty
    return declaration?.let { context[BindingContext.VARIABLE, it]?.containingDeclaration } as? ClassDescriptor
}

internal fun KtNameReferenceExpression.propertyAccess(context: BindingContext): ResolvedCall<*>? {
    val call = getResolvedCall(context)
    return (call as? VariableAsFunctionResolvedCall)?.variableCall ?: call
}

internal fun CallbackTarget.parameter(slot: Int, context: BindingContext): ValueParameterDescriptor? {
    val source = origin?.reference
    return if (source == null) {
        context[BindingContext.FUNCTION, body]?.run { valueParameters.getOrNull(slot)?.original }
    } else {
        source.boundParameter(slot, context)
    }
}

private fun KtCallableReferenceExpression.boundParameter(
    slot: Int,
    context: BindingContext,
): ValueParameterDescriptor? {
    val lhs = receiverExpression?.let { context[BindingContext.DOUBLE_COLON_LHS, it] }
    val resolved = callableReference.getResolvedCall(context)
    val descriptor = resolved?.resultingDescriptor as? FunctionDescriptor
    val index = if (lhs is DoubleColonLHS.Type) {
        (slot - 1).takeIf { slot > 0 && descriptor?.dispatchReceiverParameter != null }
    } else {
        slot
    } ?: return null
    val adaptation = resolved?.referenceAdaptation()
    val parameter = if (adaptation != null) {
        adaptation.mappedArguments.entries.singleOrNull { (_, argument) ->
            val value = argument.arguments.singleOrNull() as? FakeKotlinCallArgumentForCallableReference
            value?.index == index
        }?.key
    } else {
        descriptor?.run { valueParameters.getOrNull(index).takeIf { extensionReceiverParameter == null } }
    }
    return parameter?.takeIf { it.varargElementType == null }?.original
}

private fun ResolvedCall<*>.referenceAdaptation(): CallableReferenceAdaptation? {
    val resolved = this as? NewCallableReferenceResolvedCall<*>
    val atom = resolved?.resolvedAtom as? ResolvedCallableReferenceArgumentAtom
    return atom?.candidate?.callableReferenceAdaptation
}

internal fun ResolvedCall<*>.referenceDefaultIndexes(): List<Int> = referenceAdaptation()?.mappedArguments.orEmpty()
    .mapNotNull { (parameter, argument) -> parameter.index.takeIf { argument is ResolvedCallArgument.DefaultArgument } }

internal fun CallbackTarget.input(slot: Int, context: BindingContext): CallbackInput? {
    val parameter = parameter(slot, context)
    val hasUnboundMemberReceiver = slot == 0 && hasUnboundDispatchReceiver(context)
    return if (parameter != null || hasUnboundMemberReceiver) CallbackInput(parameter) else null
}

internal fun CallbackTarget.hasUnboundDispatchReceiver(context: BindingContext): Boolean {
    val reference = origin?.reference
    val lhs = reference?.receiverExpression?.let { context[BindingContext.DOUBLE_COLON_LHS, it] }
    val resolved = reference?.run { callableReference.getResolvedCall(context) }
    return lhs is DoubleColonLHS.Type && resolved?.run { resultingDescriptor.dispatchReceiverParameter } != null
}

internal data class CallbackTargets(val targets: Set<CallbackTarget>, val hasUnknown: Boolean) {
    val functions: Set<KtFunction> get() = targets.map { it.body }.toSet()
}

internal val UNKNOWN_TARGET = CallbackTargets(emptySet(), true)

internal fun List<CallbackTargets>.combined(): CallbackTargets = if (isEmpty()) {
    UNKNOWN_TARGET
} else {
    CallbackTargets(flatMap { it.targets }.toSet(), any { it.hasUnknown })
}

internal fun CallbackTargets.schedule(
    schedules: CallbackSchedules<KtFunction>,
    context: BindingContext,
    slot: Int? = null,
): CallbackSchedule<KtFunction> {
    val known = targets.map { target ->
        val input = slot?.let { target.input(it, context) }
        schedules.invoke(target.body, input = input, origin = target.origin)
    }
    return schedules.choice(known + listOfNotNull(CallbackSchedule.Skip.takeIf { hasUnknown }))
}
