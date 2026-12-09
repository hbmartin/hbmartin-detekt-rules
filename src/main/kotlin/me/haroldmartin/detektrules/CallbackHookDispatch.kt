package me.haroldmartin.detektrules

import org.jetbrains.kotlin.descriptors.ClassConstructorDescriptor
import org.jetbrains.kotlin.descriptors.ClassDescriptor
import org.jetbrains.kotlin.descriptors.DeclarationDescriptor
import org.jetbrains.kotlin.descriptors.FunctionDescriptor
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.descriptors.ValueParameterDescriptor
import org.jetbrains.kotlin.incremental.components.NoLookupLocation
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtCallableReferenceExpression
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
import org.jetbrains.kotlin.resolve.calls.model.ArgumentMatch
import org.jetbrains.kotlin.resolve.calls.model.DefaultValueArgument
import org.jetbrains.kotlin.resolve.calls.model.ResolvedCall
import org.jetbrains.kotlin.resolve.calls.util.getResolvedCall
import org.jetbrains.kotlin.resolve.calls.util.getType
import org.jetbrains.kotlin.resolve.descriptorUtil.overriddenTreeAsSequence
import org.jetbrains.kotlin.resolve.scopes.receivers.ExpressionReceiver
import org.jetbrains.kotlin.resolve.scopes.receivers.ImplicitReceiver
import org.jetbrains.kotlin.resolve.scopes.receivers.ReceiverValue
import org.jetbrains.kotlin.types.KotlinType
import org.jetbrains.kotlin.types.TypeSubstitutor
import org.jetbrains.kotlin.types.TypeUtils
import org.jetbrains.kotlin.types.Variance
import org.jetbrains.kotlin.types.checker.KotlinTypeChecker
import org.jetbrains.kotlin.types.expressions.DoubleColonLHS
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
    private val receiverTypes by lazy(LazyThreadSafetyMode.NONE) {
        val type = receiver.defaultType
        val arguments = (listOf(type) + TypeUtils.getAllSupertypes(type)).flatMap { supertype ->
            supertype.constructor.parameters.map { it.typeConstructor }.zip(supertype.arguments)
        }
        TypeSubstitutor.create(arguments.toMap())
    }

    private data class Invocation(
        val body: KtFunction,
        val owner: ClassDescriptor,
        val aliases: Set<ValueParameterDescriptor>,
        val propertyReceivers: Map<DeclarationDescriptor, Boolean> = emptyMap(),
        val unknownPropertyReceivers: Set<ClassDescriptor> = emptySet(),
        val defaults: Map<ValueParameterDescriptor, List<ValueParameterDescriptor>> = emptyMap(),
        val defaultExpression: KtExpression? = null,
    )

    fun reachedFrom(callable: List<FunctionDescriptor>): Set<KtFunction> {
        val visited = buildSet<Invocation> {
            val visit = DeepRecursiveFunction<Invocation, Unit> { invocation ->
                if (add(invocation)) {
                    invocation.targets().forEach { callRecursive(it) }
                }
            }
            callable.flatMap { it.implementations() }.flatMap(::entryInvocations).forEach { visit(it) }
        }
        return visited.filter { it.defaultExpression == null }.map { it.body }.toSet()
    }

    private fun entryInvocations(method: FunctionDescriptor): List<Invocation> {
        val aliases = method.valueParameters.filter { receiver.isCompatibleWith(it.type) }.map { it.original }.toSet()
        val defaults = method.valueParameters.mapNotNull { parameter ->
            val choices = method.defaultSources(parameter.index)
            (parameter.original to choices).takeIf { choices.isNotEmpty() }
        }.toMap()
        val entry = method.invocation(aliases)?.copy(defaults = defaults) ?: return emptyList()
        return listOf(entry) + defaults.values.flatten().mapNotNull { parameter ->
            entry.forDefault(parameter, entry.aliasesIn(parameter), entry.propertyReceivers)
        }
    }

    private fun Invocation.targets(): List<Invocation> {
        val expression = defaultExpression ?: body.bodyExpression ?: return emptyList()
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
                scheduled + virtualInvocations(call, resolved) +
                    evaluatedDefaults(resolved) + invokedDefaults(resolved)
            }
        }
    }

    private fun Invocation.scheduledInvocations(
        invocation: CallbackSchedule.Invoke<KtFunction>,
        call: ResolvedCall<*>,
    ): List<Invocation> {
        val function = invocation.body
        val input = invocation.input?.takeIf { it.canAlias(this) }?.parameter
        val additional = invocation.input?.additionalExpressions.orEmpty().filter { (parameter, expression) ->
            expression.mayAlias(this, parameter.type)
        }.keys
        val possible = invocation.input?.possibleExpressions.orEmpty().filter { (parameter, expressions) ->
            expressions.any { it.mayAlias(this, parameter.type) }
        }.keys
        val unknown = invocation.input?.unknownParameters.orEmpty().filter { receiver.isCompatibleWith(it.type) }
        val arguments = setOfNotNull(input) + additional + possible + unknown
        val captured = atOrigin(invocation.origin)
        val reference = invocation.origin?.reference
        if (reference != null) {
            return captured.referencedInvocations(
                source = reference,
                invocation = invocation,
                call = call,
                inputs = arguments,
            )
        }
        val isLocal = (function as? KtNamedFunction)?.isLocal == true
        return if (isLocal || function is KtFunctionLiteral) {
            listOf(
                nestedInvocation(function, call, arguments).copy(
                    propertyReceivers = captured.propertyReceivers,
                    unknownPropertyReceivers = captured.unknownPropertyReceivers,
                ),
            )
        } else {
            emptyList()
        }
    }

    private fun Invocation.atOrigin(origin: CallbackOrigin?): Invocation {
        val captures = origin?.propertyReads.orEmpty().fold(this) { scope, read -> scope.atProperty(read) }
        val uncertain = origin?.unknownPropertyReceivers.orEmpty()
        return captures.copy(
            propertyReceivers = captures.propertyReceivers - uncertain,
            unknownPropertyReceivers = captures.unknownPropertyReceivers + uncertain,
        )
    }

    private fun Invocation.referencedInvocations(
        source: KtCallableReferenceExpression,
        invocation: CallbackSchedule.Invoke<KtFunction>,
        call: ResolvedCall<*>,
        inputs: Set<ValueParameterDescriptor>,
    ): List<Invocation> {
        val reference = source.callableReference.getResolvedCall(context)
        val target = reference?.resultingDescriptor as? FunctionDescriptor
        if (reference == null || target == null) return emptyList()
        val unbound = source.receiverExpression?.let {
            context[BindingContext.DOUBLE_COLON_LHS, it] as? DoubleColonLHS.Type
        }
        val isLocal = (invocation.body as? KtNamedFunction)?.isLocal == true
        val isAliased = when {
            isLocal -> {
                true
            }
            unbound != null -> {
                unboundReceiverMayAlias(invocation.input, call, unbound.type)
            }
            else -> {
                reference.dispatchReceiver.canAlias(this)
            }
        }
        val activeDefaults = reference.referenceDefaultIndexes().map { target.defaultSources(it) }
        val callback = CallbackTarget(invocation.body, invocation.origin)
        val aliases = inputs + referenceAliases(callback, call)
        val evaluated = referenceDefaults(activeDefaults, aliases, isAliased)
        val invoked = if (isAliased) {
            referenceEntries(
                target = target,
                body = invocation.body,
                call = call,
                aliases = aliases,
                activeDefaults = activeDefaults,
            )
        } else {
            emptyList()
        }
        return invoked + evaluated
    }

    private fun Invocation.referenceEntries(
        target: FunctionDescriptor,
        body: KtFunction,
        call: ResolvedCall<*>,
        aliases: Set<ValueParameterDescriptor>,
        activeDefaults: List<List<ValueParameterDescriptor>>,
    ): List<Invocation> = if ((body as? KtNamedFunction)?.isLocal == true) {
        val entered = nestedInvocation(body, call, aliases)
        listOf(entered.copy(defaults = entered.bindDefaults(target, activeDefaults)))
    } else {
        effectiveTargets(target).mapNotNull { method ->
            val entered = method.invocation(method.aliasedParameters(aliases))
            entered?.copy(defaults = method.defaultBindings(activeDefaults))
        }
    }

    private fun Invocation.referenceDefaults(
        activeDefaults: List<List<ValueParameterDescriptor>>,
        aliases: Set<ValueParameterDescriptor>,
        isAliased: Boolean,
    ): List<Invocation> = activeDefaults.flatten().mapNotNull { parameter ->
        referenceDefault(
            parameter = parameter,
            activeDefaults = activeDefaults,
            aliases = aliases,
            isAliased = isAliased,
        )
    }

    private fun Invocation.referenceDefault(
        parameter: ValueParameterDescriptor,
        activeDefaults: List<List<ValueParameterDescriptor>>,
        aliases: Set<ValueParameterDescriptor>,
        isAliased: Boolean,
    ): Invocation? {
        val declaration = parameter.containingDeclaration as? FunctionDescriptor ?: return null
        val owner = declaration.containingDeclaration as? ClassDescriptor
        val receivers = propertyReceivers + listOfNotNull(owner?.let { it.original to isAliased })
        return forDefault(parameter, declaration.aliasedParameters(aliases), receivers)
            ?.copy(defaults = bindDefaults(declaration, activeDefaults))
    }

    private fun Invocation.unboundReceiverMayAlias(
        input: CallbackInput?,
        call: ResolvedCall<*>,
        type: KotlinType,
    ): Boolean {
        val dispatch = input?.dispatchReceiver
        return when {
            dispatch != null -> {
                dispatch.expressions.any { it.mayAlias(this, type) } ||
                    dispatch.isUnknown && receiver.isCompatibleWith(type)
            }
            input == null -> {
                referenceSlotMayAlias(call, slot = 0, type)
            }
            input.parameter == null -> {
                input.expression.mayAlias(this, type)
            }
            else -> {
                // The input binds a value parameter, so the receiver is another slot whose value is not described,
                // e.g. a fold accumulator that starts as the initial value and then becomes the hook's own result.
                receiver.isCompatibleWith(type)
            }
        }
    }

    private fun Invocation.referenceAliases(
        callback: CallbackTarget,
        call: ResolvedCall<*>,
    ): Set<ValueParameterDescriptor> {
        val slots = if (call.functionValue() != null) {
            call.valueArgumentsByIndex.orEmpty().size + if (call.extensionReceiver == null) 0 else 1
        } else {
            1
        }
        return (0 until slots).mapNotNull { slot ->
            callback.parameter(slot, context)?.takeIf { referenceSlotMayAlias(call, slot, it.type) }
        }.toSet()
    }

    private fun Invocation.referenceSlotMayAlias(call: ResolvedCall<*>, slot: Int, type: KotlinType): Boolean {
        val extension = call.extensionReceiver
        return when {
            call.functionValue() != null -> {
                if (extension != null && slot == 0) {
                    extension.mayAlias(this, type)
                } else {
                    val index = if (extension == null) slot else slot - 1
                    call.argumentAt(index)?.mayAlias(this, type) == true
                }
            }
            slot != 0 -> {
                false
            }
            call.callbackName == "kotlin.with" -> {
                call.argumentAt(0)?.mayAlias(this, type) == true
            }
            call.callbackName in REFERENCE_RECEIVER_SCOPES -> {
                extension?.mayAlias(this, type) == true
            }
            else -> {
                false
            }
        }
    }

    private fun FunctionDescriptor.aliasedParameters(
        aliases: Set<ValueParameterDescriptor>,
    ): Set<ValueParameterDescriptor> =
        valueParameters.filter { parameter -> aliases.any { it.index == parameter.index } }.map { it.original }.toSet()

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
        return copy(
            body = function,
            aliases = captured.toSet() + forwarded + arguments,
            defaults = target?.let { bindDefaults(it, call.activeDefaults()) } ?: defaults,
            defaultExpression = null,
        )
    }

    private fun Invocation.atProperty(read: KtNameReferenceExpression): Invocation {
        val owner = read.memberInitializerOwner(context) ?: return this
        val dispatch = read.propertyAccess(context)?.dispatchReceiver
        val isAlias = dispatch.mayAlias(this, owner.defaultType)
        return copy(
            propertyReceivers = propertyReceivers + (owner.original to isAlias),
            unknownPropertyReceivers = unknownPropertyReceivers - owner.original,
        )
    }

    private fun CallbackInput.canAlias(caller: Invocation): Boolean =
        parameter?.let { expression.mayAlias(caller, it.type) } == true

    private fun ReceiverValue?.mayAlias(caller: Invocation, fallbackType: KotlinType): Boolean = when (this) {
        is ImplicitReceiver -> declarationDescriptor.receiverMayAlias(caller, type)
        is ExpressionReceiver -> expression.mayAlias(caller, type)
        else -> receiver.isCompatibleWith(fallbackType)
    }

    private fun KtExpression?.mayAlias(caller: Invocation, fallbackType: KotlinType): Boolean {
        val value = KtPsiUtil.deparenthesize(this)?.stableOrigin(context)
        val type = value?.getType(context) ?: fallbackType
        if (value is KtThisExpression) {
            return value.receiverOwner(context)?.receiverMayAlias(caller, type) ?: receiver.isCompatibleWith(type)
        }
        return value.canAlias(caller) || !value.isFreshCallbackReceiver(context) && receiver.isCompatibleWith(type)
    }

    private fun ClassDescriptor.isCompatibleWith(type: KotlinType): Boolean =
        KotlinTypeChecker.DEFAULT.isSubtypeOf(defaultType, receiverTypes.safeSubstitute(type, Variance.INVARIANT))

    private fun DeclarationDescriptor.receiverMayAlias(caller: Invocation, type: KotlinType): Boolean =
        caller.propertyReceivers[original] ?: if (this is ClassDescriptor) {
            canAlias(caller)
        } else {
            scopeMayAlias(caller, type)
        }

    private fun DeclarationDescriptor.scopeMayAlias(
        caller: Invocation,
        type: KotlinType,
        scope: ResolvedCall<*>? = receiverScopeCall(context),
    ): Boolean {
        val explicit = scopeReceiver(context)
        return when {
            explicit != null -> {
                explicit.mayAlias(caller, type)
            }
            scope != null && scope.callbackName in RECEIVER_SCOPE_CALLS -> {
                scope.extensionReceiver.mayAlias(caller, type)
            }
            else -> {
                scope?.let { customScopeMayAlias(it, caller, type) } ?: receiver.isCompatibleWith(type)
            }
        }
    }

    // Narrow the receiver only when every use of the parameter is a direct, understood invocation. A helper without a
    // source body keeps the type check on purpose: `fun <T> T.within(other: T, block: T.() -> Unit)` has the same
    // block type as an `applyIf`-style helper but runs the block on `other`, so the signature cannot say which value.
    private fun DeclarationDescriptor.customScopeMayAlias(
        scope: ResolvedCall<*>,
        caller: Invocation,
        type: KotlinType,
    ): Boolean? {
        val target = scope.resultingDescriptor.original as? FunctionDescriptor
        val body = scope.calledFunction()?.bodyExpression
        if (target?.modality != Modality.FINAL || body == null) return null
        val parameter = scopeCallbackParameter(scope)
        val references = body.collectDescendantsOfType<KtNameReferenceExpression> {
            parameter != null && it.referencedVariable(context)?.original == parameter
        }
        val receivers = references.map { reference ->
            val invocation = (reference.parent as? KtCallExpression)
                ?.takeIf { it.calleeExpression == reference }
                ?.getResolvedCall(context)
            invocation?.takeIf { it.functionValue() == reference }?.let {
                forwardedScopeReceiver(invocation = it, helper = target, scope = scope, caller = caller, type = type)
            }
        }
        return receivers.takeIf { it.isNotEmpty() && null !in it }?.any { it == true }
    }

    private fun DeclarationDescriptor.scopeCallbackParameter(scope: ResolvedCall<*>): ValueParameterDescriptor? {
        val literal = DescriptorToSourceUtils.descriptorToDeclaration(this) as? KtFunctionLiteral
        val argument = (literal?.parent as? KtLambdaExpression)?.argumentCall()?.second
        return (argument?.let(scope::getArgumentMapping) as? ArgumentMatch)?.run { valueParameter.original }
    }

    // A plain call passes the receiver in slot zero. Receiver-style calls already have a receiver.
    private fun forwardedScopeReceiver(
        invocation: ResolvedCall<*>,
        helper: FunctionDescriptor,
        scope: ResolvedCall<*>,
        caller: Invocation,
        type: KotlinType,
    ): Boolean? {
        val forwarded = invocation.extensionReceiver
        val expression = when (forwarded) {
            is ExpressionReceiver -> forwarded.expression
            null -> invocation.argumentAt(0)
            else -> null
        }
        val source = helperReceiver(expression, (forwarded as? ImplicitReceiver)?.declarationDescriptor, context)
        val (value, owner) = generateSequence(source) { (_, declaration) ->
            declaration?.nestedHelperReceiver(context)
        }.take(MAX_ALIAS_STEPS + 1).lastOrNull() ?: source
        val parameter = (value as? KtNameReferenceExpression)?.referencedVariable(context)
            as? ValueParameterDescriptor
        val dispatchOwner = helper.containingDeclaration.takeIf { helper.dispatchReceiverParameter != null }
        return when {
            helper.extensionReceiverParameter != null && owner?.original == helper.original -> {
                scope.extensionReceiver.mayAlias(caller, type)
            }
            dispatchOwner != null && owner?.original == dispatchOwner.original -> {
                scope.dispatchReceiver.mayAlias(caller, type)
            }
            parameter?.run { containingDeclaration.original } == helper.original -> {
                scope.argumentAt(parameter.index)?.mayAlias(caller, type)
            }
            value.isFreshCallbackReceiver(context) -> {
                false
            }
            else -> {
                null
            }
        }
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
        call.valueArguments.filterValues { it is DefaultValueArgument }.keys.map { defaultSources(it.index) }

    private fun FunctionDescriptor.defaultSources(index: Int): List<ValueParameterDescriptor> =
        overriddenTreeAsSequence(true)
            .mapNotNull { it.valueParameters.getOrNull(index)?.original }
            .filter { it.declaresDefaultValue() }
            .distinct()
            .toList()

    private fun ResolvedCall<*>.activeDefaults(): List<List<ValueParameterDescriptor>> {
        val declaration = resultingDescriptor as? FunctionDescriptor
        return declaration?.activeDefaults(this).orEmpty()
    }

    private fun FunctionDescriptor.defaultBindings(
        active: List<List<ValueParameterDescriptor>>,
    ): Map<ValueParameterDescriptor, List<ValueParameterDescriptor>> {
        return active.mapNotNull { candidates ->
            val index = candidates.firstOrNull()?.index
            index?.let { valueParameters.getOrNull(it)?.original }
                ?.let { it to candidates }
        }.toMap()
    }

    private fun Invocation.bindDefaults(
        declaration: FunctionDescriptor,
        active: List<List<ValueParameterDescriptor>>,
    ): Map<ValueParameterDescriptor, List<ValueParameterDescriptor>> =
        defaults.filterKeys { it.containingDeclaration.original != declaration.original } +
            declaration.defaultBindings(active)

    private fun Invocation.evaluatedDefaults(call: ResolvedCall<*>): List<Invocation> {
        val target = call.resultingDescriptor as? FunctionDescriptor ?: return emptyList()
        return target.activeDefaults(call).flatten().mapNotNull { parameter -> evaluateDefault(parameter, call) }
    }

    private fun Invocation.evaluateDefault(parameter: ValueParameterDescriptor, call: ResolvedCall<*>): Invocation? {
        val declaration = parameter.containingDeclaration as? FunctionDescriptor ?: return null
        val declarationOwner = declaration.containingDeclaration as? ClassDescriptor
        val bindings = if (declarationOwner == null) {
            propertyReceivers
        } else {
            propertyReceivers + (declarationOwner.original to call.dispatchReceiver.canAlias(this))
        }
        return forDefault(parameter, call.forwardedAliases(declaration, this), bindings)?.copy(
            defaults = bindDefaults(declaration, call.activeDefaults()),
        )
    }

    private fun Invocation.forDefault(
        parameter: ValueParameterDescriptor,
        localAliases: Set<ValueParameterDescriptor>,
        receivers: Map<DeclarationDescriptor, Boolean>,
    ): Invocation? {
        val source = DescriptorToSourceUtils.descriptorToDeclaration(parameter) as? KtParameter
        val function = source?.run { parents.filterIsInstance<KtFunction>().firstOrNull() }
        val expression = source?.defaultValue
        val declaration = parameter.containingDeclaration
        val classOwner = declaration.containingDeclaration as? ClassDescriptor
        val enclosingAliases = aliases.filterNot { it.containingDeclaration.original == declaration.original }.toSet()
        return if (function == null || expression == null) {
            null
        } else {
            copy(
                body = function,
                owner = classOwner ?: owner,
                aliases = enclosingAliases + localAliases,
                propertyReceivers = receivers,
                defaultExpression = expression,
            )
        }
    }

    private fun Invocation.invokedDefaults(call: ResolvedCall<*>): List<Invocation> {
        val callee = call.functionValue() as? KtNameReferenceExpression
        val parameter = callee?.referencedVariable(context)?.original as? ValueParameterDescriptor ?: return emptyList()
        return defaults[parameter].orEmpty().flatMap { default ->
            val scope = forDefault(
                default,
                aliasesIn(default, parameter.containingDeclaration.original),
                propertyReceivers,
            )
            scope?.defaultExpression?.let { expression ->
                sources.targets(expression).targets.flatMap { target ->
                    val invocation = CallbackSchedule.Invoke(
                        body = target.body,
                        isConsumedResult = false,
                        input = null,
                        origin = target.origin,
                    )
                    scope.scheduledInvocations(invocation, call)
                }
            }.orEmpty()
        }
    }

    private fun Invocation.aliasesIn(
        default: ValueParameterDescriptor,
        declaration: DeclarationDescriptor? = context[BindingContext.FUNCTION, body]?.original,
    ): Set<ValueParameterDescriptor> {
        val indexes = aliases.filter { it.containingDeclaration.original == declaration }.map { it.index }.toSet()
        return default.containingDeclaration.valueParameters.filter { it.index in indexes }
            .map { it.original }
            .toSet()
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
        return methods.mapNotNull { method ->
            method.invocation(resolved.forwardedAliases(method, this))
                ?.copy(defaults = method.defaultBindings(resolved.activeDefaults()))
        }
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
                value.receiverOwner(context)?.canAlias(caller) == true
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
            this is ClassDescriptor && original in caller.unknownPropertyReceivers -> {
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
        val scope = receiverScopeCall(context) ?: return false
        val type = (this as? FunctionDescriptor)?.extensionReceiverParameter?.type
        return type != null && scopeMayAlias(caller, type, scope)
    }
}

private fun FunctionDescriptor.implementations(): List<FunctionDescriptor> = if (kind.isReal) {
    listOf(this).filter { modality != Modality.ABSTRACT }
} else {
    overriddenDescriptors.flatMap { it.implementations() }.distinct()
}

private val RECEIVER_SCOPE_CALLS = setOf("kotlin.apply", "kotlin.run", "kotlin.runCatching")
private val REFERENCE_RECEIVER_SCOPES =
    RECEIVER_SCOPE_CALLS + setOf("kotlin.let", "kotlin.also", "kotlin.takeIf", "kotlin.takeUnless")

internal fun KtExpression?.isFreshCallbackReceiver(context: BindingContext): Boolean =
    this is KtObjectLiteralExpression || this?.valueCall()?.getResolvedCall(context)?.resultingDescriptor is
        ClassConstructorDescriptor

private fun helperReceiver(
    expression: KtExpression?,
    implicitOwner: DeclarationDescriptor?,
    context: BindingContext,
): Pair<KtExpression?, DeclarationDescriptor?> {
    val value = KtPsiUtil.deparenthesize(expression)?.stableOrigin(context)
    return value to (implicitOwner ?: (value as? KtThisExpression)?.receiverOwner(context))
}

private fun DeclarationDescriptor.nestedHelperReceiver(
    context: BindingContext,
): Pair<KtExpression?, DeclarationDescriptor?>? {
    val explicit = scopeReceiver(context)
    val implicit = if (explicit == null) {
        receiverScopeCall(context)?.takeIf { it.callbackName in RECEIVER_SCOPE_CALLS }?.extensionReceiver
            as? ImplicitReceiver
    } else {
        null
    }
    return if (explicit == null && implicit == null) {
        null
    } else {
        helperReceiver(explicit, implicit?.declarationDescriptor, context)
    }
}

private fun DeclarationDescriptor.receiverScopeCall(context: BindingContext): ResolvedCall<*>? {
    val function = DescriptorToSourceUtils.descriptorToDeclaration(this) as? KtFunctionLiteral
    return (function?.parent as? KtLambdaExpression)?.argumentCall()?.run { first.getResolvedCall(context) }
}

private fun KtThisExpression.receiverOwner(context: BindingContext): DeclarationDescriptor? =
    context[BindingContext.THIS_REFERENCE_TARGET, instanceReference]?.containingDeclaration
