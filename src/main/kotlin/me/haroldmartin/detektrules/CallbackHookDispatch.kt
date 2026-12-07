package me.haroldmartin.detektrules

import org.jetbrains.kotlin.descriptors.ClassConstructorDescriptor
import org.jetbrains.kotlin.descriptors.ClassDescriptor
import org.jetbrains.kotlin.descriptors.DeclarationDescriptor
import org.jetbrains.kotlin.descriptors.FunctionDescriptor
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.descriptors.ValueParameterDescriptor
import org.jetbrains.kotlin.incremental.components.NoLookupLocation
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtFunctionLiteral
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtObjectLiteralExpression
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtSuperExpression
import org.jetbrains.kotlin.psi.KtThisExpression
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.psi.psiUtil.getQualifiedExpressionForSelector
import org.jetbrains.kotlin.psi.psiUtil.parents
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.DescriptorToSourceUtils
import org.jetbrains.kotlin.resolve.calls.model.DefaultValueArgument
import org.jetbrains.kotlin.resolve.calls.model.ResolvedCall
import org.jetbrains.kotlin.resolve.calls.util.getResolvedCall
import org.jetbrains.kotlin.resolve.calls.util.getType
import org.jetbrains.kotlin.resolve.descriptorUtil.overriddenTreeAsSequence
import org.jetbrains.kotlin.resolve.scopes.receivers.ExpressionReceiver
import org.jetbrains.kotlin.resolve.scopes.receivers.ImplicitReceiver
import org.jetbrains.kotlin.resolve.scopes.receivers.ReceiverValue
import org.jetbrains.kotlin.types.KotlinType
import org.jetbrains.kotlin.types.checker.KotlinTypeChecker
import org.jetbrains.kotlin.types.typeUtil.replaceArgumentsWithStarProjections

internal fun protectedHooks(
    overrides: List<KtNamedFunction>,
    callable: List<FunctionDescriptor>,
    receiver: ClassDescriptor,
    context: BindingContext,
): Set<KtNamedFunction> {
    val reached = HookDispatch(receiver, context).reachedFrom(callable)
    return overrides.filter { it in reached }.toSet()
}

@Suppress("TooManyFunctions")
private class HookDispatch(private val receiver: ClassDescriptor, private val context: BindingContext) {
    private val sources = CallbackSources(context, CallbackSchedules(), hasHookOrigins = true) {
        it.stableInitializer(context)?.let(::listOf)
    }

    private data class Invocation(
        val body: KtFunction,
        val owner: ClassDescriptor,
        val aliases: Set<ValueParameterDescriptor>,
        val propertyReceivers: Map<DeclarationDescriptor, Boolean> = emptyMap(),
        val hasUnknownPropertyReceiver: Boolean = false,
    )

    fun reachedFrom(callable: List<FunctionDescriptor>): Set<KtFunction> {
        val visited = buildSet<Invocation> {
            val visit = DeepRecursiveFunction<Invocation, Unit> { invocation ->
                if (add(invocation)) {
                    invocation.targets().forEach { callRecursive(it) }
                }
            }
            callable.flatMap { it.implementations() }.forEach { method ->
                val aliases = method.valueParameters.filter { parameter ->
                    KotlinTypeChecker.DEFAULT.isSubtypeOf(receiver.defaultType, parameter.type)
                }.map { it.original }.toSet()
                method.invocation(aliases)?.let { visit(it) }
            }
        }
        return visited.map { it.body }.toSet()
    }

    private fun Invocation.targets(): List<Invocation> {
        val expression = body.bodyExpression ?: return emptyList()
        val calls = expression.collectDescendantsOfType<KtCallExpression>()
            .filter { call -> call.parents.filterIsInstance<KtFunction>().firstOrNull() == body } +
            listOfNotNull(expression as? KtCallExpression)
        return calls.distinct().flatMap { call ->
            val resolved = call.getResolvedCall(context)
            if (resolved == null) {
                emptyList()
            } else {
                val ignored = ignoredCallbackArguments(resolved)
                val scheduled = sources.schedule(resolved, call, ignored).invocations().flatMap {
                    scheduledInvocations(it, resolved)
                }
                scheduled + virtualInvocations(call, resolved)
            }
        }
    }

    private fun Invocation.scheduledInvocations(
        invocation: CallbackSchedule.Invoke<KtFunction>,
        call: ResolvedCall<*>,
    ): List<Invocation> {
        val function = invocation.body
        val input = invocation.input?.takeIf { it.canAlias(this) }?.parameter
        val arguments = setOfNotNull(input)
        val origin = invocation.origin
        val captures = origin?.propertyReads.orEmpty().fold(this) { scope, read -> scope.atProperty(read) }
        val captured = if (origin?.hasUnknownPropertyReceiver == true) {
            captures.copy(hasUnknownPropertyReceiver = true, propertyReceivers = emptyMap())
        } else {
            captures
        }
        val isLocal = (function as? KtNamedFunction)?.isLocal == true
        return if (isLocal || function is KtFunctionLiteral) {
            listOf(
                nestedInvocation(function, call, arguments).copy(
                    propertyReceivers = captured.propertyReceivers,
                    hasUnknownPropertyReceiver = captured.hasUnknownPropertyReceiver,
                ),
            )
        } else {
            val source = invocation.origin?.reference
            val reference = source?.run { callableReference.getResolvedCall(this@HookDispatch.context) }
            val target = reference?.resultingDescriptor as? FunctionDescriptor
            if (target == null || !reference.dispatchReceiver.canAlias(captured)) {
                emptyList()
            } else {
                effectiveTargets(target).mapNotNull { method ->
                    val aliases = method.valueParameters.filter {
                        input?.index == it.index
                    }.map { it.original }.toSet()
                    method.invocation(aliases)
                }
            }
        }
    }

    private fun Invocation.nestedInvocation(
        function: KtFunction,
        call: ResolvedCall<*>,
        arguments: Set<ValueParameterDescriptor>,
    ): Invocation {
        val enclosing = function.parents.filterIsInstance<KtFunction>()
            .mapNotNull { context[BindingContext.FUNCTION, it]?.original }
            .toSet()
        val captured = aliases.filter { it.containingDeclaration.original in enclosing }
        val target = context[BindingContext.FUNCTION, function].takeIf { function == call.calledFunction() }
        val forwarded = target?.let { call.forwardedAliases(it, this) }.orEmpty()
        return copy(body = function, aliases = captured.toSet() + forwarded + arguments)
    }

    private fun Invocation.atProperty(read: KtNameReferenceExpression): Invocation {
        val owner = read.memberInitializerOwner(context) ?: return this
        val dispatch = read.propertyAccess(context)?.dispatchReceiver
        val isAlias = when (dispatch) {
            is ImplicitReceiver -> {
                val source = dispatch.declarationDescriptor.scopeReceiver(context)
                if (source == null) dispatch.canAlias(this) else source.mayAlias(this, dispatch.type)
            }
            is ExpressionReceiver -> {
                dispatch.expression.mayAlias(this, dispatch.type)
            }
            else -> {
                KotlinTypeChecker.DEFAULT.isSubtypeOf(receiver.defaultType, owner.defaultType)
            }
        }
        return copy(propertyReceivers = propertyReceivers + (owner.original to isAlias))
    }

    private fun CallbackInput.canAlias(caller: Invocation): Boolean = expression.mayAlias(caller, parameter.type)

    private fun KtExpression?.mayAlias(caller: Invocation, fallbackType: KotlinType): Boolean {
        val value = KtPsiUtil.deparenthesize(this)?.stableOrigin(context)
        val isDistinct = value is KtObjectLiteralExpression || value is KtThisExpression ||
            value?.valueCall()?.getResolvedCall(context)?.resultingDescriptor is ClassConstructorDescriptor
        val type = value?.getType(context) ?: fallbackType
        val isCompatible = KotlinTypeChecker.DEFAULT.isSubtypeOf(receiver.defaultType, type)
        return value.canAlias(caller) || !isDistinct && isCompatible
    }

    private fun Invocation.ignoredCallbackArguments(call: ResolvedCall<*>): Set<KtExpression> {
        val target = call.resultingDescriptor as? FunctionDescriptor
        if (target == null || call.callbackTiming(context) != CallbackTiming.UNKNOWN) return emptySet()
        val implementations = when {
            target.modality == Modality.FINAL -> target.implementations()
            call.dispatchReceiver.canAlias(this) -> effectiveTargets(target)
            else -> emptyList()
        }
        return if (implementations.isEmpty()) {
            emptySet()
        } else {
            val defaults = target.activeDefaults(call)
            call.valueArguments.flatMap { (parameter, argument) ->
                val index = parameter.index
                val isUnused = implementations.all { it.ignoresParameter(index) } &&
                    defaults.none { candidates -> candidates.isEmpty() || candidates.any { it.defaultMayRead(index) } }
                argument.arguments.mapNotNull { it.getArgumentExpression() }.takeIf { isUnused }.orEmpty()
            }.toSet()
        }
    }

    private fun FunctionDescriptor.activeDefaults(call: ResolvedCall<*>): List<List<ValueParameterDescriptor>> =
        call.valueArguments.filterValues { it is DefaultValueArgument }.keys.map { omitted ->
            overriddenTreeAsSequence(true)
                .mapNotNull { it.valueParameters.getOrNull(omitted.index)?.original }
                .filter { it.declaresDefaultValue() }
                .distinct()
                .toList()
        }

    private fun ValueParameterDescriptor.defaultMayRead(callbackIndex: Int): Boolean {
        val source = DescriptorToSourceUtils.descriptorToDeclaration(this) as? KtParameter
        val parameter = containingDeclaration.valueParameters.getOrNull(callbackIndex)?.original
        val value = source?.defaultValue
        return value == null || parameter == null || value.readsParameter(parameter)
    }

    // A use may forward, store or capture the callback. Only a parameter with no reads can be skipped.
    private fun FunctionDescriptor.ignoresParameter(index: Int): Boolean {
        val function = DescriptorToSourceUtils.descriptorToDeclaration(original) as? KtNamedFunction
        val body = function?.bodyExpression
        val parameter = valueParameters.getOrNull(index)?.original
        return body != null && parameter != null && !body.readsParameter(parameter)
    }

    private fun KtExpression.readsParameter(parameter: ValueParameterDescriptor): Boolean {
        val references = if (this is KtNameReferenceExpression) {
            listOf(this)
        } else {
            collectDescendantsOfType<KtNameReferenceExpression>()
        }
        return references.any { it.referencedVariable(this@HookDispatch.context)?.original == parameter }
    }

    private fun Invocation.virtualInvocations(call: KtCallExpression, resolved: ResolvedCall<*>): List<Invocation> {
        val target = resolved.resultingDescriptor as? FunctionDescriptor ?: return emptyList()
        val isSuper = call.getQualifiedExpressionForSelector()?.receiverExpression is KtSuperExpression
        val methods = when {
            isSuper -> target.implementations()
            resolved.dispatchReceiver.canAlias(this) -> effectiveTargets(target)
            else -> emptyList()
        }
        return methods.mapNotNull { method -> method.invocation(resolved.forwardedAliases(method, this)) }
    }

    private fun effectiveTargets(target: FunctionDescriptor): List<FunctionDescriptor> {
        val signatures = target.overriddenTreeAsSequence(true).map { it.original }.toSet()
        val implementations = receiver.unsubstitutedMemberScope.getContributedFunctions(
            target.name,
            NoLookupLocation.FROM_IDE,
        ).filter { candidate ->
            candidate.overriddenTreeAsSequence(true).any { it.original in signatures }
        }
        return implementations.ifEmpty { listOf(target) }.flatMap { it.implementations() }
    }

    private fun FunctionDescriptor.invocation(aliases: Set<ValueParameterDescriptor>): Invocation? {
        val function = DescriptorToSourceUtils.descriptorToDeclaration(original) as? KtNamedFunction
        val owner = containingDeclaration as? ClassDescriptor
        return if (function == null || owner == null) null else Invocation(function, owner, aliases)
    }

    private fun ResolvedCall<*>.forwardedAliases(
        target: FunctionDescriptor,
        caller: Invocation,
    ): Set<ValueParameterDescriptor> = target.valueParameters.filter {
        argumentAt(it.index).canAlias(caller)
    }.map { it.original }.toSet()

    private fun ReceiverValue?.canAlias(caller: Invocation): Boolean = when (this) {
        is ImplicitReceiver -> declarationDescriptor.canAlias(caller)
        is ExpressionReceiver -> expression.canAlias(caller)
        else -> false
    }

    private fun KtExpression?.canAlias(caller: Invocation): Boolean =
        when (val value = KtPsiUtil.deparenthesize(this)?.stableOrigin(context)) {
            is KtThisExpression -> {
                val target = context[BindingContext.THIS_REFERENCE_TARGET, value.instanceReference]
                target?.run { containingDeclaration.canAlias(caller) } == true
            }
            is KtNameReferenceExpression -> {
                value.referencedVariable(context)?.original in caller.aliases
            }
            else -> {
                false
            }
        }

    private fun DeclarationDescriptor.canAlias(caller: Invocation): Boolean {
        val isCapturedAlias = caller.propertyReceivers[original]
        return when {
            isCapturedAlias != null -> {
                isCapturedAlias
            }
            caller.hasUnknownPropertyReceiver && this is ClassDescriptor -> {
                KotlinTypeChecker.DEFAULT.isSubtypeOf(
                    receiver.defaultType,
                    defaultType.replaceArgumentsWithStarProjections(),
                )
            }
            original == caller.owner.original -> {
                true
            }
            else -> {
                isScopeAlias(caller)
            }
        }
    }

    private fun DeclarationDescriptor.isScopeAlias(caller: Invocation): Boolean {
        val source = scopeReceiver(context)
        val function = DescriptorToSourceUtils.descriptorToDeclaration(this) as? KtFunctionLiteral
        val scope = (function?.parent as? KtLambdaExpression)?.argumentCall()?.run { first.getResolvedCall(context) }
        val enclosing = scope?.extensionReceiver as? ImplicitReceiver
        val isImplicitScopeAlias = scope?.callbackName in RECEIVER_SCOPE_CALLS && enclosing?.canAlias(caller) == true
        return source.canAlias(caller) || isImplicitScopeAlias
    }
}

private fun FunctionDescriptor.implementations(): List<FunctionDescriptor> = if (kind.isReal) {
    listOf(original).filter { modality != Modality.ABSTRACT }
} else {
    overriddenDescriptors.flatMap { it.implementations() }.distinct()
}

private val RECEIVER_SCOPE_CALLS = setOf("kotlin.apply", "kotlin.run")
