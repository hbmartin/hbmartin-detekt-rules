package me.haroldmartin.detektrules

import org.jetbrains.kotlin.builtins.isFunctionOrKFunctionTypeWithAnySuspendability
import org.jetbrains.kotlin.descriptors.ClassDescriptor
import org.jetbrains.kotlin.descriptors.DeclarationDescriptor
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.descriptors.PropertyAccessorDescriptor
import org.jetbrains.kotlin.descriptors.PropertyDescriptor
import org.jetbrains.kotlin.descriptors.PropertyGetterDescriptor
import org.jetbrains.kotlin.descriptors.PropertySetterDescriptor
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtArrayAccessExpression
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtCallableReferenceExpression
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFunctionLiteral
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtOperationReferenceExpression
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
import org.jetbrains.kotlin.resolve.calls.model.VariableAsFunctionResolvedCall
import org.jetbrains.kotlin.resolve.calls.util.getResolvedCall
import org.jetbrains.kotlin.resolve.calls.util.getType
import org.jetbrains.kotlin.resolve.scopes.receivers.ExpressionReceiver
import org.jetbrains.kotlin.resolve.scopes.receivers.ImplicitReceiver
import org.jetbrains.kotlin.resolve.scopes.receivers.ReceiverValue
import org.jetbrains.kotlin.types.expressions.DoubleColonLHS

internal class ReceiverAccessors(private val bindingContext: BindingContext) {
    private enum class Role { DISPATCH, EXTENSION }

    // The receiver a scan tracks: that of a registration scope, or the declaration a `this` is bound by.
    private sealed interface Owner {
        data class Scope(val literal: KtFunctionLiteral) : Owner
        data class Receiver(val descriptor: DeclarationDescriptor) : Owner
    }

    private sealed interface Effect {
        data object Exposes : Effect

        sealed interface State : Effect

        data class Accessor(val descriptor: PropertyAccessorDescriptor, val role: Role) : State

        // A stored function value, scanned with the receiver its body is bound to when it runs.
        data class Stored(val value: KtExpression, val owner: Owner, val isAccessorBody: Boolean, val use: Use) : State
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
        val scan = receiver?.let { Scan(Owner.Receiver(it)) }
        return when {
            declaration == null || scan == null -> {
                sequenceOf(Effect.Exposes)
            }
            declaration.hasDelegate() -> {
                scan.delegateEffects(declaration)
            }
            else -> {
                val accessor = if (descriptor is PropertyGetterDescriptor) declaration.getter else declaration.setter
                accessor?.bodyExpression?.let { scan.effects(it) } ?: sequenceOf(Effect.Exposes)
            }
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
    ): Sequence<Effect> {
        val property = correspondingProperty
        if (!property.hasKnownDispatch(call)) return sequenceOf(Effect.Exposes)
        val source = DescriptorUtils.unwrapFakeOverride(property).original
        val accessor = if (this is PropertyGetterDescriptor) source.getter else source.setter
        val isUnmodeledWrite = !isModeled && accessor is PropertySetterDescriptor && property.type.canCarryCallback()
        return when {
            accessor == null -> sequenceOf(Effect.Exposes)
            accessor.isDefault -> sequenceOf(Effect.Exposes).filter { isUnmodeledWrite }
            else -> roles.asSequence().map { Effect.Accessor(accessor.original, it) }
        }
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
                yieldAll(reference.accessorEffects())
                if (reference.getType(bindingContext).canCarryCallback()) {
                    reference.valueUse(bindingContext)?.let { yieldAll(callableEffects(reference, it)) }
                }
            }
            for (reference in body.collectDescendantsOfType<KtCallableReferenceExpression>()) {
                reference.valueUse(bindingContext)?.let { yieldAll(callableEffects(reference, it)) }
            }
            for (call in body.receiverCalls(bindingContext)) yieldAll(call.effects())
        }

        // Function values and scope blocks are followed where this body reads them, so a call adds only what it
        // does with the receiver. A function value given the receiver as its own `this` can do anything with it.
        private fun ResolvedCall<*>.effects(): Sequence<Effect> {
            val isPassed = if (functionValue() == null) {
                isAccessorBody && usesReceiver()
            } else {
                extensionReceiver.isTracked()
            }
            return sequenceOf(Effect.Exposes).filter { isPassed }
        }

        fun delegateEffects(property: KtProperty): Sequence<Effect> {
            val call = property.standardLazyDelegate(bindingContext)?.valueCall()
            val initializer = call?.valueArguments?.singleOrNull { call.isLazyInitializer(it, bindingContext) }
                ?.getArgumentExpression()
            return initializer?.let { callableEffects(it, Use.READ) } ?: sequenceOf(Effect.Exposes)
        }

        private fun ReceiverValue?.isTracked(): Boolean = receiverOwner(bindingContext)?.let { owner.owns(it) } == true

        private fun ResolvedCall<*>.usesReceiver(): Boolean =
            dispatchReceiver.isTracked() || extensionReceiver.isTracked()

        private fun KtNameReferenceExpression.accessorEffects(): Sequence<Effect> {
            val call = propertyAccess(bindingContext)
            val property = call?.resultingDescriptor as? PropertyDescriptor
            return if (call == null || property == null) {
                emptySequence()
            } else {
                propertyEffects(call, usedAccessors(property, bindingContext), isModeled = !isAccessorBody)
            }
        }

        private fun propertyEffects(
            call: ResolvedCall<*>,
            accessors: List<PropertyAccessorDescriptor>,
            isModeled: Boolean,
        ): Sequence<Effect> = sequence {
            val roles = listOfNotNull(
                Role.DISPATCH.takeIf { call.dispatchReceiver.isTracked() },
                Role.EXTENSION.takeIf { call.extensionReceiver.isTracked() },
            )
            for (accessor in accessors) {
                if (roles.isNotEmpty()) yieldAll(accessor.effectsAt(call, roles, isModeled))
            }
        }

        fun callableEffects(expression: KtExpression, use: Use): Sequence<Effect> {
            val value = KtPsiUtil.deparenthesize(expression)
            val selector = (value as? KtQualifiedExpression)?.selectorExpression
            return when {
                value is KtCallableReferenceExpression -> value.referenceEffects(use)
                value is KtLambdaExpression -> value.bodyExpression?.let { effects(it) }.orEmpty()
                selector is KtNameReferenceExpression -> selector.initializerEffects(use)
                value is KtNameReferenceExpression -> value.initializerEffects(use)
                // A call, `if`, or anonymous function can produce a function whose body it contains.
                else -> value?.let { effects(it) }.orEmpty()
            }
        }

        // A stored member lambda's lexical this is bound by the actual receiver of the property read.
        private fun KtNameReferenceExpression.initializerEffects(use: Use): Sequence<Effect> {
            val access = propertyAccess(bindingContext)
            val property = access?.resultingDescriptor as? PropertyDescriptor
            val dispatch = access?.dispatchReceiver
            val initializer = stableInitializer(bindingContext)
            val memberOwner = property?.dispatchReceiverParameter?.run { containingDeclaration.receiverOwner() }
            val target = when {
                memberOwner == null -> owner
                dispatch.isTracked() -> Owner.Receiver(memberOwner)
                else -> return emptySequence()
            }
            val isCallable = getType(bindingContext)?.isFunctionOrKFunctionTypeWithAnySuspendability == true
            // Registration flow already tracks mutable callback slots in the enclosing scope.
            val isOpaque = access?.usesReceiver() == true && (isAccessorBody || property?.isVar == false)
            return when {
                initializer != null -> {
                    val stored = Effect.Stored(
                        value = initializer,
                        owner = target,
                        isAccessorBody = memberOwner != null || isAccessorBody,
                        use = use,
                    )
                    sequenceOf(stored)
                }
                isOpaque && (use != Use.RETAINED || isCallable) -> {
                    sequenceOf(Effect.Exposes)
                }
                else -> {
                    emptySequence()
                }
            }
        }

        private fun KtCallableReferenceExpression.referenceEffects(use: Use): Sequence<Effect> {
            val receiver = receiverExpression
            val lhs = receiver?.let { bindingContext[BindingContext.DOUBLE_COLON_LHS, it] }
            val call = callableReference.getResolvedCall(bindingContext)?.takeUnless { lhs is DoubleColonLHS.Type }
                ?: return emptySequence()
            val property = call.resultingDescriptor as? PropertyDescriptor
            // A kept bound reference can later run any accessor of its receiver, or hand the receiver back.
            return if (property == null || use == Use.RETAINED) {
                sequenceOf(Effect.Exposes).filter { call.usesReceiver() }
            } else {
                val accessor = if (use == Use.WRITE) property.setter else property.getter
                propertyEffects(call, listOfNotNull(accessor), isModeled = false)
            }
        }
    }
}

private enum class Use { READ, WRITE, RETAINED }

private fun KtExpression.valueUse(bindingContext: BindingContext): Use? {
    val value = generateSequence(this, KtExpression::outerValueWrapper).lastOrNull() ?: return null
    return when (val parent = value.parent) {
        is KtProperty -> {
            Use.RETAINED.takeIf { !parent.isLocal || parent.isVar || parent.initializer != value }
        }
        is KtBlockExpression -> {
            Use.RETAINED.takeIf { bindingContext[BindingContext.USED_AS_EXPRESSION, value] == true }
        }
        is KtQualifiedExpression -> {
            parent.receiverUse(value, bindingContext)
        }
        is KtBinaryExpression -> {
            Use.RETAINED.takeUnless { parent.writtenTarget() == value }
        }
        is KtCallExpression -> {
            if (parent.calleeExpression == value) Use.READ else Use.RETAINED
        }
        else -> {
            Use.RETAINED
        }
    }
}

// A reflective selector says which accessor of the referenced property can run; `ref.setter(v)` is named by the
// `setter` property it invokes.
private fun KtQualifiedExpression.receiverUse(value: KtExpression, bindingContext: BindingContext): Use? {
    if (receiverExpression != value) return Use.RETAINED
    val call = selectorExpression.getResolvedCall(bindingContext)
    val name = ((call as? VariableAsFunctionResolvedCall)?.variableCall ?: call)?.callbackName.orEmpty()
    val isReflect = name.startsWith("kotlin.reflect.")
    val member = name.substringAfterLast('.')
    return when {
        isReflect && member in REFLECTIVE_WRITES -> Use.WRITE
        isReflect && member in REFLECTIVE_READS || call?.functionValue() != null -> Use.READ
        isReflect || selectorExpression is KtCallExpression -> Use.RETAINED
        else -> null
    }
}

private val REFLECTIVE_WRITES = setOf("set", "setter")
private val REFLECTIVE_READS = setOf("call", "callBy", "get", "getter", "invoke")

private const val MAX_STATES = 64

private fun PropertyDescriptor.hasKnownDispatch(call: ResolvedCall<*>): Boolean {
    val dispatch = call.dispatchReceiver
    val staticClass = dispatch?.run { type.constructor.declarationDescriptor } as? ClassDescriptor
    val explicit = (dispatch as? ExpressionReceiver)?.expression
    return modality == Modality.FINAL || dispatchReceiverParameter == null ||
        staticClass?.modality == Modality.FINAL || explicit is KtSuperExpression
}

private fun KtNameReferenceExpression.usedAccessors(
    property: PropertyDescriptor,
    bindingContext: BindingContext,
): List<PropertyAccessorDescriptor> {
    val reference = generateSequence<KtExpression>(this, KtExpression::outerValueWrapper).lastOrNull()
    val operation = reference?.parent as? KtExpression
    val write = operation?.takeIf { it.writtenTarget() == reference }
    val isAssignment = (write as? KtBinaryExpression)?.operationToken == KtTokens.EQ
    val isWriteBack = when (write) {
        null -> {
            false
        }
        is KtBinaryExpression -> {
            isAssignment || bindingContext[BindingContext.VARIABLE_REASSIGNMENT, write] == true ||
                write.operationReference.getResolvedCall(bindingContext) == null
        }
        else -> {
            true
        }
    }
    return listOfNotNull(property.getter.takeUnless { isAssignment }, property.setter.takeIf { isWriteBack })
}

// The calls an element makes: ordinary calls, and the operator, infix, and indexing calls that conventions run,
// any of which can be a member extension called on an implicit receiver.
internal fun KtElement.receiverCalls(bindingContext: BindingContext): List<ResolvedCall<*>> {
    val calls = collectDescendantsOfType<KtCallExpression>() +
        collectDescendantsOfType<KtOperationReferenceExpression>()
    val indexed = collectDescendantsOfType<KtArrayAccessExpression>().flatMap { access ->
        listOfNotNull(
            bindingContext[BindingContext.INDEXED_LVALUE_GET, access],
            bindingContext[BindingContext.INDEXED_LVALUE_SET, access],
        )
    }
    return calls.mapNotNull { it.getResolvedCall(bindingContext) } + indexed
}

internal fun KtThisExpression.receiverOwner(bindingContext: BindingContext): DeclarationDescriptor? =
    bindingContext[BindingContext.THIS_REFERENCE_TARGET, instanceReference]?.containingDeclaration

private fun DeclarationDescriptor.receiverOwner(): DeclarationDescriptor =
    (this as? PropertyAccessorDescriptor)?.run { correspondingProperty.original } ?: original

private fun ReceiverValue?.receiverOwner(bindingContext: BindingContext): DeclarationDescriptor? = when (this) {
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
