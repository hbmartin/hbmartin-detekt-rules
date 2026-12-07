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
import org.jetbrains.kotlin.resolve.calls.model.FakeKotlinCallArgumentForCallableReference
import org.jetbrains.kotlin.resolve.calls.model.ResolvedCall
import org.jetbrains.kotlin.resolve.calls.model.ResolvedCallableReferenceArgumentAtom
import org.jetbrains.kotlin.resolve.calls.model.VariableAsFunctionResolvedCall
import org.jetbrains.kotlin.resolve.calls.tower.NewCallableReferenceResolvedCall
import org.jetbrains.kotlin.resolve.calls.util.getResolvedCall
import org.jetbrains.kotlin.types.expressions.DoubleColonLHS

internal data class CallbackOrigin(
    val reference: KtCallableReferenceExpression? = null,
    val propertyReads: List<KtNameReferenceExpression> = emptyList(),
    val hasUnknownPropertyReceiver: Boolean = false,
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
    if (lhs is DoubleColonLHS.Type) return null
    val resolved = callableReference.getResolvedCall(context) as? NewCallableReferenceResolvedCall<*>
    val atom = resolved?.resolvedAtom as? ResolvedCallableReferenceArgumentAtom
    val adaptation = atom?.candidate?.callableReferenceAdaptation
    val descriptor = resolved?.resultingDescriptor as? FunctionDescriptor
    val parameter = if (adaptation != null) {
        adaptation.mappedArguments.entries.singleOrNull { (_, argument) ->
            val value = argument.arguments.singleOrNull() as? FakeKotlinCallArgumentForCallableReference
            value?.index == slot
        }?.key
    } else {
        descriptor?.run { valueParameters.getOrNull(slot).takeIf { extensionReceiverParameter == null } }
    }
    return parameter?.takeIf { it.varargElementType == null }?.original
}

internal fun CallbackTarget.input(slot: Int, context: BindingContext): CallbackInput? {
    val parameter = parameter(slot, context)
    val reference = origin?.reference
    val lhs = reference?.receiverExpression?.let { context[BindingContext.DOUBLE_COLON_LHS, it] }
    val resolved = reference?.run { callableReference.getResolvedCall(context) }
    val hasUnboundMemberReceiver = slot == 0 && lhs is DoubleColonLHS.Type &&
        resolved?.run { resultingDescriptor.dispatchReceiverParameter } != null
    return if (parameter != null || hasUnboundMemberReceiver) CallbackInput(parameter) else null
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
