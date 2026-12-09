package me.haroldmartin.detektrules

import org.jetbrains.kotlin.builtins.isFunctionOrKFunctionTypeWithAnySuspendability
import org.jetbrains.kotlin.descriptors.ClassDescriptor
import org.jetbrains.kotlin.descriptors.DeclarationDescriptor
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.descriptors.PropertyAccessorDescriptor
import org.jetbrains.kotlin.descriptors.PropertyDescriptor
import org.jetbrains.kotlin.descriptors.PropertyGetterDescriptor
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtCallableReferenceExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFunctionLiteral
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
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

internal class ReceiverAccessors(private val bindingContext: BindingContext) {
    private enum class Role { DISPATCH, EXTENSION }

    private sealed interface Effect {
        data object Exposes : Effect
        data class Accessor(val descriptor: PropertyAccessorDescriptor, val role: Role) : Effect
    }

    @Suppress("AvoidMutableCollections")
    private val accessorEffects = mutableMapOf<Effect.Accessor, Set<Effect>>()

    fun exposesReceiver(scope: KtFunctionLiteral): Boolean {
        val body = scope.bodyExpression ?: return false
        val scan = Scan(isAccessorBody = false) { declaration ->
            val owner = DescriptorToSourceUtils.descriptorToDeclaration(declaration) as? KtFunctionLiteral
            owner?.registrationScope(bindingContext) == scope
        }
        return reachesExposure(scan.effects(body))
    }

    // Each accessor contributes its local effects once per role, even if several paths reach it.
    @Suppress("AvoidMutableCollections")
    private fun reachesExposure(effects: Sequence<Effect>): Boolean {
        val pending = ArrayDeque(listOf(effects.iterator()))
        val seen = mutableSetOf<Effect.Accessor>()
        while (true) {
            val next = pending.lastOrNull() ?: break
            if (next.hasNext()) {
                val accessor = next.next() as? Effect.Accessor
                if (accessor == null || accessor !in seen && seen.size == MAX_ACCESSOR_STATES) return true
                if (seen.add(accessor)) {
                    val outgoing = accessorEffects.getOrPut(accessor) { accessor.effects().toSet() }
                    pending.addLast(outgoing.iterator())
                }
            } else {
                pending.removeLast()
            }
        }
        return false
    }

    private fun Effect.Accessor.effects(): Sequence<Effect> {
        val property = descriptor.correspondingProperty
        val declaration = DescriptorToSourceUtils.descriptorToDeclaration(property) as? KtProperty
        val receiver = when (role) {
            Role.DISPATCH -> property.dispatchReceiverParameter
            Role.EXTENSION -> property.extensionReceiverParameter
        }?.run { containingDeclaration.receiverOwner() }
        val scan = Scan { it == receiver }
        return when {
            declaration == null || receiver == null -> {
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

    private fun PropertyAccessorDescriptor.effectsAt(
        call: ResolvedCall<*>,
        property: PropertyDescriptor,
        roles: List<Role>,
    ): Sequence<Effect> {
        if (!property.hasKnownDispatch(call)) return sequenceOf(Effect.Exposes)
        val source = DescriptorUtils.unwrapFakeOverride(property).original
        val accessor = if (this is PropertyGetterDescriptor) source.getter else source.setter
        return when {
            accessor == null -> sequenceOf(Effect.Exposes)
            accessor.isDefault -> emptySequence()
            else -> roles.asSequence().map { Effect.Accessor(accessor.original, it) }
        }
    }

    private inner class Scan(
        private val isAccessorBody: Boolean = true,
        private val owns: (DeclarationDescriptor) -> Boolean,
    ) {
        fun effects(body: KtExpression, remaining: Int = MAX_ALIAS_STEPS): Sequence<Effect> = sequence {
            val hasBareThis = body.collectDescendantsOfType<KtThisExpression>().any { value ->
                value.receiverOwner(bindingContext)?.run { owns(receiverOwner()) } == true &&
                    !value.isReceiverExpression()
            }
            if (hasBareThis) {
                yield(Effect.Exposes)
            }
            val properties = body.collectDescendantsOfType<KtNameReferenceExpression> {
                it.parent !is KtCallableReferenceExpression
            }
            for (reference in properties) {
                yieldAll(reference.accessorEffects())
                if (reference.getType(bindingContext).canCarryCallback()) {
                    reference.valueUse(bindingContext)?.let { yieldAll(callableEffects(reference, it, remaining)) }
                }
            }
            for (reference in body.collectDescendantsOfType<KtCallableReferenceExpression>()) {
                reference.valueUse(bindingContext)?.let { yieldAll(callableEffects(reference, it, remaining)) }
            }
            val calls = body.collectDescendantsOfType<KtCallExpression>()
                .mapNotNull { it.getResolvedCall(bindingContext) }
            for (call in calls) yieldAll(call.effects(remaining))
        }

        private fun ResolvedCall<*>.effects(remaining: Int): Sequence<Effect> {
            val function = functionValue()
            if (isAccessorBody && function == null && usesReceiver()) return sequenceOf(Effect.Exposes)
            val scopeBlocks = if (callbackName in EXACT_SCOPE_CALLS) callbackArguments(bindingContext) else emptyList()
            val invoked = listOfNotNull(function) + scopeBlocks
            return invoked.asSequence().flatMap { callableEffects(it, Use.READ, remaining) }
        }

        fun delegateEffects(property: KtProperty): Sequence<Effect> {
            val call = property.standardLazyDelegate(bindingContext)?.valueCall()
            val initializer = call?.valueArguments?.singleOrNull { call.isLazyInitializer(it, bindingContext) }
                ?.getArgumentExpression()
            return initializer?.let { callableEffects(it, Use.READ) } ?: sequenceOf(Effect.Exposes)
        }

        private fun ReceiverValue?.isTracked(): Boolean = receiverOwner(bindingContext)?.let(owns) == true

        private fun ResolvedCall<*>.usesReceiver(): Boolean =
            dispatchReceiver.isTracked() || extensionReceiver.isTracked()

        private fun KtNameReferenceExpression.accessorEffects(): Sequence<Effect> {
            val call = propertyAccess(bindingContext)
            val property = call?.resultingDescriptor as? PropertyDescriptor
            return if (call == null || property == null) {
                emptySequence()
            } else {
                propertyEffects(call, property, usedAccessors(property, bindingContext))
            }
        }

        private fun propertyEffects(
            call: ResolvedCall<*>,
            property: PropertyDescriptor,
            accessors: List<PropertyAccessorDescriptor>,
        ): Sequence<Effect> = sequence {
            val roles = listOfNotNull(
                Role.DISPATCH.takeIf { call.dispatchReceiver.isTracked() },
                Role.EXTENSION.takeIf { call.extensionReceiver.isTracked() },
            )
            for (accessor in accessors) {
                if (roles.isNotEmpty()) yieldAll(accessor.effectsAt(call, property, roles))
            }
        }

        // A stored member lambda's lexical this is bound by the actual receiver of the property read.
        private fun callableEffects(
            expression: KtExpression,
            use: Use,
            remaining: Int = MAX_ALIAS_STEPS,
        ): Sequence<Effect> = when (val value = KtPsiUtil.deparenthesize(expression)) {
            is KtCallableReferenceExpression -> value.referenceEffects(use)
            is KtLambdaExpression -> value.bodyExpression?.let { effects(it, remaining) }.orEmpty()
            is KtQualifiedExpression -> value.selectorExpression?.let { callableEffects(it, use, remaining) }.orEmpty()
            is KtNameReferenceExpression -> value.initializerEffects(use, remaining)
            else -> emptySequence()
        }

        private fun KtNameReferenceExpression.initializerEffects(use: Use, remaining: Int): Sequence<Effect> {
            val access = propertyAccess(bindingContext)
            val property = access?.resultingDescriptor as? PropertyDescriptor
            val dispatch = access?.dispatchReceiver
            val initializer = stableInitializer(bindingContext)
            val memberOwner = property?.dispatchReceiverParameter?.run { containingDeclaration.receiverOwner() }
            val scan = when {
                memberOwner == null -> this@Scan
                dispatch.isTracked() -> Scan { it == memberOwner }
                else -> return emptySequence()
            }
            val isCallable = getType(bindingContext)?.isFunctionOrKFunctionTypeWithAnySuspendability == true
            // Registration flow already tracks mutable callback slots in the enclosing scope.
            val isOpaque = access?.usesReceiver() == true && (isAccessorBody || property?.isVar == false)
            return when {
                initializer != null && remaining > 0 -> scan.callableEffects(initializer, use, remaining - 1)
                (initializer != null || isOpaque) && (use != Use.RETAINED || isCallable) -> sequenceOf(Effect.Exposes)
                else -> emptySequence()
            }
        }

        private fun KtCallableReferenceExpression.referenceEffects(use: Use): Sequence<Effect> {
            val receiver = receiverExpression
            val lhs = receiver?.let { bindingContext[BindingContext.DOUBLE_COLON_LHS, it] }
            val call = callableReference.getResolvedCall(bindingContext)?.takeUnless { lhs is DoubleColonLHS.Type }
                ?: return emptySequence()
            val property = call.resultingDescriptor as? PropertyDescriptor
            return if (property == null) {
                sequenceOf(Effect.Exposes).filter { call.usesReceiver() }
            } else {
                val accessors = listOfNotNull(
                    property.getter.takeUnless { use == Use.WRITE },
                    property.setter.takeUnless { use == Use.READ },
                )
                propertyEffects(call, property, accessors)
            }
        }
    }
}

private enum class Use { READ, WRITE, RETAINED }

private fun KtExpression.valueUse(bindingContext: BindingContext): Use? {
    val value = generateSequence(this, KtExpression::outerValueWrapper).lastOrNull() ?: return null
    return when (val parent = value.parent) {
        is KtProperty -> Use.RETAINED.takeIf {
            !parent.isLocal || parent.isVar || parent.initializer != value
        }
        is KtBlockExpression -> Use.RETAINED.takeIf { bindingContext[BindingContext.USED_AS_EXPRESSION, value] == true }
        is KtQualifiedExpression -> parent.receiverUse(value, bindingContext)
        is KtBinaryExpression -> Use.RETAINED.takeUnless { parent.writtenTarget() == value }
        is KtCallExpression -> if (parent.calleeExpression == value) Use.READ else Use.RETAINED
        else -> Use.RETAINED
    }
}

private fun KtQualifiedExpression.receiverUse(value: KtExpression, bindingContext: BindingContext): Use? {
    if (receiverExpression != value) return Use.RETAINED
    val call = selectorExpression.getResolvedCall(bindingContext)
    val name = call?.callbackName.orEmpty()
    val isReflect = name.startsWith("kotlin.reflect.")
    return when {
        isReflect && name.endsWith(".set") -> Use.WRITE
        isReflect && name.endsWith(".get") || call?.functionValue() != null -> Use.READ
        selectorExpression is KtCallExpression -> Use.RETAINED
        else -> null
    }
}

private const val MAX_ACCESSOR_STATES = 64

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
        null -> false
        is KtBinaryExpression -> isAssignment || bindingContext[BindingContext.VARIABLE_REASSIGNMENT, write] == true ||
            write.operationReference.getResolvedCall(bindingContext) == null
        else -> true
    }
    return listOfNotNull(property.getter.takeUnless { isAssignment }, property.setter.takeIf { isWriteBack })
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
