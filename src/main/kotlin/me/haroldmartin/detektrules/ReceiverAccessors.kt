package me.haroldmartin.detektrules

import org.jetbrains.kotlin.builtins.KotlinBuiltIns
import org.jetbrains.kotlin.builtins.isFunctionOrKFunctionTypeWithAnySuspendability
import org.jetbrains.kotlin.descriptors.ClassDescriptor
import org.jetbrains.kotlin.descriptors.DeclarationDescriptor
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.descriptors.PropertyAccessorDescriptor
import org.jetbrains.kotlin.descriptors.PropertyDescriptor
import org.jetbrains.kotlin.descriptors.PropertyGetterDescriptor
import org.jetbrains.kotlin.descriptors.PropertySetterDescriptor
import org.jetbrains.kotlin.psi.KtCallableReferenceExpression
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtFunctionLiteral
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtSuperExpression
import org.jetbrains.kotlin.psi.KtThisExpression
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.DescriptorToSourceUtils
import org.jetbrains.kotlin.resolve.DescriptorUtils
import org.jetbrains.kotlin.resolve.calls.model.ResolvedCall
import org.jetbrains.kotlin.resolve.calls.util.getResolvedCall
import org.jetbrains.kotlin.resolve.calls.util.getType
import org.jetbrains.kotlin.resolve.scopes.receivers.ExpressionReceiver
import org.jetbrains.kotlin.resolve.scopes.receivers.ImplicitReceiver
import org.jetbrains.kotlin.resolve.scopes.receivers.ReceiverValue
import org.jetbrains.kotlin.types.expressions.DoubleColonLHS

internal class ReceiverAccessors(
    private val bindingContext: BindingContext,
    private val sources: CallbackSources,
    scheduledCalls: () -> Map<KtElement, Set<KtElement>>,
) {
    private enum class Role { DISPATCH, EXTENSION }

    private val valueUses = ReceiverValueUses(bindingContext)
    private val scheduledCalls by lazy(LazyThreadSafetyMode.NONE, scheduledCalls)
    private val localValues = LocalValues()

    // The receiver a scan tracks: that of a registration scope, or the declaration a `this` is bound by.
    private sealed interface Owner {
        data class Scope(val literal: KtFunctionLiteral) : Owner
        data class Receiver(val descriptor: DeclarationDescriptor) : Owner
    }

    private sealed interface Effect {
        data object Exposes : Effect

        sealed interface State : Effect

        data class Accessor(
            val descriptor: PropertyAccessorDescriptor,
            val role: Role,
            val hasResultUse: Boolean,
        ) : State

        // A stored function value, scanned with the receiver its body is bound to when it runs.
        data class Stored(
            val value: KtExpression,
            val owner: Owner,
            val isAccessorBody: Boolean,
            val use: ReceiverUse,
        ) : State
    }

    @Suppress("AvoidMutableCollections")
    private val stateEffects = mutableMapOf<Effect.State, Set<Effect>>()

    fun exposesReceiver(scope: KtFunctionLiteral): Boolean {
        val body = scope.bodyExpression ?: return false
        return reachesExposure(Scan(Owner.Scope(scope), isAccessorBody = false).effects(body))
    }

    // Each state contributes its local effects once, even if several paths reach it.
    @Suppress("AvoidMutableCollections")
    private fun reachesExposure(effects: Sequence<Effect>): Boolean {
        val pending = ArrayDeque(listOf(effects.iterator()))
        val seen = mutableSetOf<Effect.State>()
        while (true) {
            val next = pending.lastOrNull() ?: break
            if (next.hasNext()) {
                val state = next.next() as? Effect.State
                if (state == null || state !in seen && seen.size == MAX_STATES) return true
                if (seen.add(state)) {
                    val outgoing = stateEffects.getOrPut(state) { state.localEffects().toSet() }
                    pending.addLast(outgoing.iterator())
                }
            } else {
                pending.removeLast()
            }
        }
        return false
    }

    private fun Effect.State.localEffects(): Sequence<Effect> = when (this) {
        is Effect.Accessor -> bodyEffects()
        is Effect.Stored -> Scan(owner, isAccessorBody).callableEffects(value, use)
    }

    private fun Effect.Accessor.bodyEffects(): Sequence<Effect> {
        val property = descriptor.correspondingProperty
        val declaration = DescriptorToSourceUtils.descriptorToDeclaration(property) as? KtProperty
        val receiver = when (role) {
            Role.DISPATCH -> property.dispatchReceiverParameter
            Role.EXTENSION -> property.extensionReceiverParameter
        }?.run { containingDeclaration.receiverOwner() }
        return if (declaration == null || receiver == null) {
            sequenceOf(Effect.Exposes)
        } else {
            declarationEffects(declaration, Scan(Owner.Receiver(receiver)))
        }
    }

    private fun Effect.Accessor.declarationEffects(declaration: KtProperty, scan: Scan): Sequence<Effect> = when {
        declaration.hasDelegate() -> {
            scan.delegateEffects(declaration) + sequenceOf(Effect.Exposes).filter { hasResultUse }
        }
        descriptor.isDefault -> {
            scan.resultEffects(listOfNotNull(declaration.initializer.takeUnless { declaration.isVar }))
        }
        else -> {
            val accessor = if (descriptor is PropertyGetterDescriptor) declaration.getter else declaration.setter
            val effects = accessor?.bodyExpression?.let { scan.effects(it) } ?: sequenceOf(Effect.Exposes)
            val results = accessor?.resultExpressions(bindingContext).orEmpty()
            effects + if (hasResultUse) scan.resultEffects(results) else emptySequence()
        }
    }

    private fun Owner.owns(declaration: DeclarationDescriptor): Boolean = when (this) {
        is Owner.Scope -> {
            val function = DescriptorToSourceUtils.descriptorToDeclaration(declaration) as? KtFunctionLiteral
            function?.registrationScope(bindingContext) == literal
        }
        is Owner.Receiver -> {
            declaration == descriptor
        }
    }

    // The registration flow sees only the direct writes of its own scope. Any other write to a callback slot, from an
    // accessor, a stored function, or through reflection, replaces the slot behind its back.
    private fun PropertyAccessorDescriptor.effectsAt(
        call: ResolvedCall<*>,
        roles: List<Role>,
        isModeled: Boolean,
        hasResultUse: Boolean,
    ): Sequence<Effect> {
        val property = correspondingProperty
        if (!property.hasKnownDispatch(call)) return sequenceOf(Effect.Exposes)
        val source = DescriptorUtils.unwrapFakeOverride(property).original
        val accessor = if (this is PropertyGetterDescriptor) source.getter else source.setter
        val isUnmodeledWrite = !isModeled && accessor is PropertySetterDescriptor && property.type.canCarryCallback()
        return when {
            accessor == null -> sequenceOf(Effect.Exposes)
            !accessor.runsAccessorCode() && !hasResultUse -> sequenceOf(Effect.Exposes).filter { isUnmodeledWrite }
            else -> roles.asSequence().map { Effect.Accessor(accessor.original, it, hasResultUse) }
        }
    }

    private fun Owner.tracks(value: ReceiverValue?): Boolean =
        value.receiverOwner(bindingContext)?.let { owns(it) } == true

    private fun Owner.isUsedBy(call: ResolvedCall<*>): Boolean =
        tracks(call.dispatchReceiver) || tracks(call.extensionReceiver)

    // Function values and scope blocks are followed where this body reads them, so a call adds only what it
    // does with the receiver. A function value given the receiver as its own `this` can do anything with it.
    private fun ResolvedCall<*>.argumentEffects(owner: Owner, isAccessorBody: Boolean): Sequence<Effect> {
        val isPassed = if (functionValue() == null) {
            isAccessorBody && owner.isUsedBy(this)
        } else {
            owner.tracks(extensionReceiver)
        }
        return sequenceOf(Effect.Exposes).filter { isPassed }
    }

    private inner class Scan(private val owner: Owner, private val isAccessorBody: Boolean = true) {
        fun effects(body: KtExpression): Sequence<Effect> = sequence {
            val hasBareThis = body.collectDescendantsOfType<KtThisExpression>().any { value ->
                value.receiverOwner(bindingContext)?.run { owner.owns(receiverOwner()) } == true &&
                    !value.isReceiverExpression()
            }
            if (hasBareThis) {
                yield(Effect.Exposes)
            }
            // The callable of a reference is handled with the reference; its receiver is an ordinary read.
            val properties = body.collectDescendantsOfType<KtNameReferenceExpression> {
                (it.parent as? KtCallableReferenceExpression)?.callableReference != it
            }
            for (reference in properties) {
                yieldAll(reference.accessorEffects(body))
                if (reference.getType(bindingContext).canCarryCallback()) {
                    valueUses.use(reference)?.let { yieldAll(callableEffects(reference, it)) }
                }
            }
            for (reference in body.collectDescendantsOfType<KtCallableReferenceExpression>()) {
                valueUses.use(reference)?.let { yieldAll(callableEffects(reference, it)) }
            }
            for (call in body.receiverCalls(bindingContext)) yieldAll(call.argumentEffects(owner, isAccessorBody))
        }

        fun delegateEffects(property: KtProperty): Sequence<Effect> {
            val call = property.standardLazyDelegate(bindingContext)?.valueCall()
            val initializer = call?.valueArguments?.singleOrNull { call.isLazyInitializer(it, bindingContext) }
                ?.getArgumentExpression()
            return initializer?.let { callableEffects(it, ReceiverUse.READ) } ?: sequenceOf(Effect.Exposes)
        }

        private fun KtNameReferenceExpression.accessorEffects(body: KtExpression): Sequence<Effect> {
            val call = propertyAccess(bindingContext)
            val property = call?.resultingDescriptor as? PropertyDescriptor
            return if (call == null || property == null) {
                emptySequence()
            } else {
                val accessors = usedAccessors(property.getter, property.setter, bindingContext)
                val hasSetter = accessors.any { it is PropertySetterDescriptor }
                val hasCallbackSetter = property.type.canCarryCallback() && hasSetter
                val isModeled = !isAccessorBody || hasCallbackSetter && valueUses.isInDormantFunction(this, body)
                propertyEffects(call, accessors, isModeled = isModeled)
            }
        }

        private fun propertyEffects(
            call: ResolvedCall<*>,
            accessors: List<PropertyAccessorDescriptor>,
            isModeled: Boolean,
            hasResultUse: Boolean = false,
        ): Sequence<Effect> = sequence {
            val roles = listOfNotNull(
                Role.DISPATCH.takeIf { owner.tracks(call.dispatchReceiver) },
                Role.EXTENSION.takeIf { owner.tracks(call.extensionReceiver) },
            )
            for (accessor in accessors) {
                if (roles.isNotEmpty()) {
                    yieldAll(
                        accessor.effectsAt(
                            call = call,
                            roles = roles,
                            isModeled = isModeled,
                            hasResultUse = hasResultUse,
                        ),
                    )
                }
            }
        }

        fun resultEffects(results: List<KtExpression>): Sequence<Effect> = if (results.isEmpty()) {
            sequenceOf(Effect.Exposes)
        } else {
            results.asSequence().map { result ->
                Effect.Stored(
                    value = result,
                    owner = owner,
                    isAccessorBody = isAccessorBody,
                    use = ReceiverUse.READ_RESULT,
                )
            }
        }

        fun callableEffects(expression: KtExpression, use: ReceiverUse): Sequence<Effect> {
            val value = KtPsiUtil.deparenthesize(expression)
            val selector = (value as? KtQualifiedExpression)?.selectorExpression
            return when {
                use == ReceiverUse.READ_RESULT && value.neverCompletes(bindingContext) -> emptySequence()
                value is KtCallableReferenceExpression -> value.referenceEffects(use)
                value is KtLambdaExpression -> value.bodyExpression?.let { effects(it) }.orEmpty()
                value is KtNamedFunction -> value.bodyExpression?.let { effects(it) }.orEmpty()
                selector is KtNameReferenceExpression -> selector.initializerEffects(use)
                value is KtNameReferenceExpression -> value.initializerEffects(use)
                use == ReceiverUse.READ_RESULT -> resultEffects(value?.resultParts().orEmpty())
                // A call or conditional can produce a function whose body it contains.
                else -> value?.let { effects(it) }.orEmpty()
            }
        }

        // A stored member lambda's lexical this is bound by the actual receiver of the property read.
        private fun KtNameReferenceExpression.initializerEffects(use: ReceiverUse): Sequence<Effect> {
            val access = propertyAccess(bindingContext)
            val property = access?.resultingDescriptor as? PropertyDescriptor
            val dispatch = access?.dispatchReceiver
            val initializer = stableInitializer(bindingContext)
            val memberOwner = property?.dispatchReceiverParameter?.run { containingDeclaration.receiverOwner() }
            val target = when {
                memberOwner == null -> owner
                owner.tracks(dispatch) -> Owner.Receiver(memberOwner)
                else -> return emptySequence()
            }
            return if (initializer != null) {
                val stored = Effect.Stored(
                    value = initializer,
                    owner = target,
                    isAccessorBody = memberOwner != null || isAccessorBody,
                    use = use,
                )
                if (stored.isAccessorBody) sequenceOf(stored) else localValues.effects(stored, this)
            } else {
                opaqueInitializerEffects(access, property, use)
            }
        }

        private fun KtNameReferenceExpression.opaqueInitializerEffects(
            access: ResolvedCall<*>?,
            property: PropertyDescriptor?,
            use: ReceiverUse,
        ): Sequence<Effect> {
            val isCallable = getType(bindingContext)?.isFunctionOrKFunctionTypeWithAnySuspendability == true
            // Registration flow already tracks mutable callback slots in the enclosing scope.
            val isOpaque = access?.let { owner.isUsedBy(it) } == true && (isAccessorBody || property?.isVar == false)
            val isExposed = use == ReceiverUse.READ_RESULT || isOpaque && (use != ReceiverUse.RETAINED || isCallable)
            return sequenceOf(Effect.Exposes).filter { isExposed }
        }

        private fun KtCallableReferenceExpression.referenceEffects(use: ReceiverUse): Sequence<Effect> {
            val receiver = receiverExpression
            val lhs = receiver?.let { bindingContext[BindingContext.DOUBLE_COLON_LHS, it] }
            val call = callableReference.getResolvedCall(bindingContext)?.takeUnless { lhs is DoubleColonLHS.Type }
                ?: return emptySequence()
            val property = call.resultingDescriptor as? PropertyDescriptor
            // A kept bound reference can later run any accessor of its receiver, or hand the receiver back.
            return if (property == null || use == ReceiverUse.RETAINED) {
                sequenceOf(Effect.Exposes).filter { owner.isUsedBy(call) }
            } else {
                val accessor = if (use == ReceiverUse.WRITE) property.setter else property.getter
                propertyEffects(
                    call = call,
                    accessors = listOfNotNull(accessor),
                    isModeled = false,
                    hasResultUse = use == ReceiverUse.READ_CALLBACK,
                )
            }
        }
    }

    // A local function value, made in the scope that reads it, as the registration flow sees it.
    private inner class LocalValues {
        // The flow models a target's writes only where it schedules that target. When it cannot name every target of
        // an invoked value, e.g. one picked by `single()`, the value's own expression is scanned as unmodeled.
        fun effects(stored: Effect.Stored, reference: KtNameReferenceExpression): Sequence<Effect> {
            val caller = valueUses.invocation(reference)?.valueCall()
            val lookup = caller?.let { sources.targets(reference) }
            val unscheduled = lookup?.functions.orEmpty().asSequence()
                .filterNot { scheduledCalls.includes(caller, it) }
                .map { stored.copy(value = it.valueExpression, isAccessorBody = true) }
            val unresolved = sequenceOf(stored.copy(isAccessorBody = true)).filter { lookup?.hasUnknown == true }
            val resolvedInitializer = generateSequence(stored.value) { it.stableLocalInitializer(bindingContext) }
                .take(MAX_ALIAS_STEPS)
                .lastOrNull()
            val origin = resolvedInitializer ?: stored.value
            return sequenceOf(stored.copy(value = origin)) + unscheduled + unresolved +
                producedEffects(stored, origin, caller)
        }

        // Inspect factory results through the same value wrappers and aliases that the flow follows.
        private fun producedEffects(stored: Effect.Stored, value: KtExpression, caller: KtElement?): Sequence<Effect> =
            value.resultOrigins(bindingContext).flatMap { expression ->
                val call = expression.valueCall()?.getResolvedCall(bindingContext)
                if (call == null || !call.resultingDescriptor.returnType.canCarryCallback()) {
                    emptySequence()
                } else {
                    val factories = call.callbackFactoryResult(bindingContext)?.let(::listOf)
                        ?: call.argumentResults(bindingContext)
                    factories.asSequence().flatMap { stored.factoryEffects(call, it, caller) }
                }
            }

        private fun Effect.Stored.factoryEffects(
            call: ResolvedCall<*>,
            factory: FactoryResult,
            caller: KtElement?,
        ): Sequence<Effect> {
            val supplier = factory.supplier
            val body = supplier?.bodyExpression
            val isSupplierModeled = scheduledCalls.includes(call.call.callElement, supplier)
            val produce = if (body == null) emptySequence() else Scan(owner, !isSupplierModeled).effects(body)
            return produce + factory.results.asSequence().flatMap { it.resultOrigins(bindingContext) }.map { result ->
                val target = result.callbackFunction(bindingContext)
                val isModeled = scheduledCalls.includes(caller, target)
                copy(value = result, isAccessorBody = !isModeled)
            }
        }
    }
}

private fun Map<KtElement, Set<KtElement>>.includes(call: KtElement?, function: KtFunction?): Boolean =
    call != null && function != null && call in get(function).orEmpty()

private const val MAX_STATES = 64

// A branch that throws or returns, e.g. `error()`, produces no result.
private fun KtExpression?.neverCompletes(bindingContext: BindingContext): Boolean =
    this?.getType(bindingContext)?.let(KotlinBuiltIns::isNothing) == true

private fun PropertyDescriptor.hasKnownDispatch(call: ResolvedCall<*>): Boolean {
    val dispatch = call.dispatchReceiver
    val staticClass = dispatch?.run { type.constructor.declarationDescriptor } as? ClassDescriptor
    val explicit = (dispatch as? ExpressionReceiver)?.expression
    return modality == Modality.FINAL || dispatchReceiverParameter == null ||
        staticClass?.modality == Modality.FINAL || explicit is KtSuperExpression
}

internal fun KtThisExpression.receiverOwner(bindingContext: BindingContext): DeclarationDescriptor? =
    bindingContext[BindingContext.THIS_REFERENCE_TARGET, instanceReference]?.containingDeclaration

private fun DeclarationDescriptor.receiverOwner(): DeclarationDescriptor =
    (this as? PropertyAccessorDescriptor)?.run { correspondingProperty.original } ?: original

internal fun ReceiverValue?.receiverOwner(bindingContext: BindingContext): DeclarationDescriptor? = when (this) {
    is ImplicitReceiver -> {
        declarationDescriptor.receiverOwner()
    }
    is ExpressionReceiver -> {
        val self = KtPsiUtil.deparenthesize(expression) as? KtThisExpression
        self?.run { receiverOwner(bindingContext)?.receiverOwner() }
    }
    else -> {
        null
    }
}

private fun KtThisExpression.isReceiverExpression(): Boolean {
    val value = generateSequence<KtExpression>(this, KtExpression::outerValueWrapper).lastOrNull()
    return when (val parent = value?.parent) {
        is KtQualifiedExpression -> parent.receiverExpression == value
        is KtCallableReferenceExpression -> parent.receiverExpression == value
        else -> false
    }
}
