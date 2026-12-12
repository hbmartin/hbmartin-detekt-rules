package me.haroldmartin.detektrules

import org.jetbrains.kotlin.descriptors.CallableDescriptor
import org.jetbrains.kotlin.descriptors.CallableMemberDescriptor
import org.jetbrains.kotlin.descriptors.ClassConstructorDescriptor
import org.jetbrains.kotlin.descriptors.ClassDescriptor
import org.jetbrains.kotlin.descriptors.DeclarationDescriptor
import org.jetbrains.kotlin.descriptors.FunctionDescriptor
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.descriptors.PropertyAccessorDescriptor
import org.jetbrains.kotlin.descriptors.PropertyDescriptor
import org.jetbrains.kotlin.descriptors.PropertyGetterDescriptor
import org.jetbrains.kotlin.descriptors.PropertySetterDescriptor
import org.jetbrains.kotlin.descriptors.TypeParameterDescriptor
import org.jetbrains.kotlin.incremental.components.NoLookupLocation
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtDeclaration
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtObjectLiteralExpression
import org.jetbrains.kotlin.psi.KtPropertyAccessor
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtSecondaryConstructor
import org.jetbrains.kotlin.psi.KtSuperExpression
import org.jetbrains.kotlin.psi.KtThisExpression
import org.jetbrains.kotlin.psi.psiUtil.isAncestor
import org.jetbrains.kotlin.psi.psiUtil.parents
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.DescriptorToSourceUtils
import org.jetbrains.kotlin.resolve.calls.util.getResolvedCall
import org.jetbrains.kotlin.resolve.descriptorUtil.getAllSuperClassifiers
import org.jetbrains.kotlin.resolve.descriptorUtil.overriddenTreeAsSequence
import org.jetbrains.kotlin.resolve.scopes.receivers.ExpressionReceiver
import org.jetbrains.kotlin.resolve.scopes.receivers.ImplicitReceiver
import org.jetbrains.kotlin.resolve.scopes.receivers.ReceiverValue
import org.jetbrains.kotlin.resolve.scopes.receivers.SuperCallReceiverValue
import org.jetbrains.kotlin.types.KotlinType

// A body can execute with several different receivers. An edge using one receiver must be enabled by that
// invocation, even when another invocation has already made the declaration reachable.
internal data class ReachabilityActivation(
    val declaration: KtElement,
    val receiver: ClassDescriptor? = null,
    val isExtension: Boolean = false,
    val isEscaped: Boolean = false,
)

internal data class ReceiverCandidate(
    val type: ClassDescriptor,
    val prerequisites: List<ReachabilityActivation> = emptyList(),
) {
    constructor(type: ClassDescriptor, prerequisite: ReachabilityActivation) : this(type, listOf(prerequisite))
}

@Suppress("AvoidMutableCollections")
internal class ReceiverDispatch(
    private val context: BindingContext,
    private val byDescriptor: Map<DeclarationDescriptor, KtDeclaration>,
    localClasses: List<KtClassOrObject>,
    private val region: KtElement,
) {
    private val declarations = byDescriptor.values.toSet()
    private val localReceivers = localClasses.mapNotNull { it.reachabilityDescriptor(context) as? ClassDescriptor }
        .flatMap { receiver -> receiver.getAllSuperClassifiers().map { it.original to receiver } }
        .groupBy({ it.first }, { it.second })
    private val implementations =
        mutableMapOf<Pair<CallableMemberDescriptor, ClassDescriptor?>, List<CallableMemberDescriptor>>()
    private val expressionReceivers = mutableMapOf<KtExpression, List<ReceiverCandidate>>()

    fun implementations(target: CallableMemberDescriptor, owner: ClassDescriptor?): List<CallableMemberDescriptor> =
        implementations.getOrPut(target.original to owner) {
            when (target) {
                is PropertyGetterDescriptor -> implementations(target.correspondingProperty, owner)
                    .mapNotNull { (it as? PropertyDescriptor)?.getter }
                is PropertySetterDescriptor -> implementations(target.correspondingProperty, owner)
                    .mapNotNull { (it as? PropertyDescriptor)?.setter }
                else -> memberImplementations(target, owner)
            }
        }

    private fun memberImplementations(
        target: CallableMemberDescriptor,
        owner: ClassDescriptor?,
    ): List<CallableMemberDescriptor> {
        val isVirtual = target.dispatchReceiverParameter != null && target.modality != Modality.FINAL
        val matches = if (owner != null && isVirtual) {
            val signatures = target.overriddenTreeAsSequence(true).map { it.original }.toSet()
            val scope = owner.unsubstitutedMemberScope
            val candidates = if (target is PropertyDescriptor) {
                scope.getContributedVariables(target.name, NoLookupLocation.FROM_IDE)
            } else {
                scope.getContributedFunctions(target.name, NoLookupLocation.FROM_IDE)
            }
            candidates.filter { candidate ->
                candidate.overriddenTreeAsSequence(true).any { it.original in signatures }
            }
        } else {
            emptyList()
        }
        return matches.ifEmpty { listOf(target) }.flatMap { it.concreteImplementations() }.distinctBy { it.original }
    }

    fun receivers(receiver: ReceiverValue?, use: KtElement): List<ReceiverCandidate> = when (receiver) {
        is SuperCallReceiverValue -> {
            val owner = receiver.thisType.constructor.declarationDescriptor as? ClassDescriptor
            owner?.let { contextualReceivers(it, use) }.orEmpty()
        }
        is ExpressionReceiver -> {
            receivers(receiver.expression)
        }
        is ImplicitReceiver -> {
            contextualReceivers(receiver.declarationDescriptor.original, use, receiver.type.receiverBounds())
        }
        else -> {
            possibleReceivers(receiver?.type.receiverBounds())
        }
    }

    fun receivers(expression: KtExpression): List<ReceiverCandidate> {
        expressionReceivers[expression]?.let { return it }
        val origin = expression.stableOrigin(context)
        val bounds = context.getType(expression).receiverBounds()
        // Calls can consult the receiver of another call while resolving its result.
        expressionReceivers[expression] = staticReceivers(bounds)
        return expressionReceivers(origin, bounds).also { expressionReceivers[expression] = it }
    }

    private fun expressionReceivers(origin: KtExpression, bounds: List<ClassDescriptor>): List<ReceiverCandidate> =
        when (origin) {
            is KtThisExpression -> {
                origin.receiverOwner(context)?.let { contextualReceivers(it, origin, bounds) }.orEmpty()
            }
            is KtSuperExpression -> {
                val owner = origin.parents.filterIsInstance<KtClassOrObject>().firstOrNull()
                    ?.reachabilityDescriptor(context)
                owner?.let { contextualReceivers(it, origin) }.orEmpty()
            }
            is KtObjectLiteralExpression -> {
                val owner = origin.objectDeclaration.reachabilityDescriptor(context) as? ClassDescriptor
                listOfNotNull(owner?.let(::ReceiverCandidate))
            }
            else -> {
                valueReceivers(origin, bounds)
            }
        }

    private fun valueReceivers(origin: KtExpression, bounds: List<ClassDescriptor>): List<ReceiverCandidate> {
        val selector = (origin as? KtQualifiedExpression)?.selectorExpression ?: origin
        val call = selector.getResolvedCall(context)
        val target = call?.resultingDescriptor
        return when (target) {
            is ClassConstructorDescriptor -> listOf(ReceiverCandidate(target.constructedClass.original))
            is FunctionDescriptor, is PropertyDescriptor -> {
                val dispatch = call.dispatchReceiver
                val owners = receivers(dispatch, origin)
                // External results cannot introduce an instance from the region that has yet to be exposed.
                owners.ifEmpty { listOf(null) }.flatMap { owner ->
                    resultReceivers(target as CallableDescriptor, owner, bounds, dispatch.isSuperReceiver())
                }
            }
            else -> possibleReceivers(bounds)
        }.distinct()
    }

    private fun resultReceivers(
        target: CallableDescriptor,
        owner: ReceiverCandidate?,
        bounds: List<ClassDescriptor>,
        isSuper: Boolean,
    ): List<ReceiverCandidate> {
        val targets = (target as? CallableMemberDescriptor)?.let {
            implementations(it, owner?.type.takeUnless { isSuper })
        } ?: listOf(target)
        val candidates = targets.ifEmpty { listOf(target) }.flatMap { implementation ->
            if (implementation.isImplementedInRegion()) {
                possibleReceivers((bounds + implementation.returnType.receiverBounds()).distinct())
            } else {
                staticReceivers(bounds)
            }
        }
        return candidates.map { receiver ->
            receiver.copy(prerequisites = (receiver.prerequisites + owner?.prerequisites.orEmpty()).distinct())
        }
    }

    private fun CallableDescriptor.isImplementedInRegion(): Boolean {
        val source = DescriptorToSourceUtils.descriptorToDeclaration(original)
        return source != null && region.isAncestor(source, strict = false)
    }

    fun contextualReceivers(
        owner: DeclarationDescriptor,
        use: KtElement,
        bounds: List<ClassDescriptor> = listOfNotNull(owner as? ClassDescriptor),
    ): List<ReceiverCandidate> {
        val isExtension = owner !is ClassDescriptor
        val body = use.parents.filterIsInstance<KtDeclaration>().filter { it in declarations }.firstOrNull { ancestor ->
            val descriptor = ancestor.reachabilityDescriptor(context)
            val property = (descriptor as? PropertyAccessorDescriptor)?.correspondingProperty
            descriptor == owner.original || property?.original == owner.original ||
                !isExtension && ancestor.classBodyOwner()?.reachabilityDescriptor(context) == owner.original
        }
        val candidates = possibleReceivers(bounds)
        return if (body == null) {
            candidates
        } else {
            candidates.map { ReceiverCandidate(it.type, ReachabilityActivation(body, it.type, isExtension)) }
        }
    }

    private fun possibleReceivers(bounds: List<ClassDescriptor>): List<ReceiverCandidate> {
        // A candidate for an intersection must satisfy each bound.
        val local = bounds.firstOrNull()?.let { localReceivers[it] }.orEmpty().filter { receiver ->
            bounds.drop(1).all { receiver in localReceivers[it].orEmpty() }
        }
        return (local + bounds).distinct().map { candidate ->
            ReceiverCandidate(candidate, listOfNotNull(byDescriptor[candidate]?.let { ReachabilityActivation(it) }))
        }
    }

    private fun staticReceivers(bounds: List<ClassDescriptor>): List<ReceiverCandidate> =
        bounds.map { ReceiverCandidate(it) }

    private fun KotlinType?.receiverBounds(): List<ClassDescriptor> = buildSet {
        val pending = ArrayDeque(listOfNotNull(this@receiverBounds))
        val visited = mutableSetOf<TypeParameterDescriptor>()
        while (pending.isNotEmpty()) {
            when (val descriptor = pending.removeFirst().constructor.declarationDescriptor) {
                is ClassDescriptor -> add(descriptor.original)
                is TypeParameterDescriptor -> if (visited.add(descriptor.original)) {
                    pending.addAll(descriptor.upperBounds)
                }
            }
        }
    }.toList()
}

internal fun CallableMemberDescriptor.concreteImplementations(): List<CallableMemberDescriptor> = if (kind.isReal) {
    listOf(this).filter { modality != Modality.ABSTRACT }
} else {
    overriddenDescriptors.flatMap { it.concreteImplementations() }
}

internal fun KtDeclaration.reachabilityDescriptor(context: BindingContext): DeclarationDescriptor? = when (this) {
    is KtPropertyAccessor -> context[BindingContext.PROPERTY_ACCESSOR, this]
    is KtSecondaryConstructor -> context[BindingContext.CONSTRUCTOR, this]
    else -> context[BindingContext.DECLARATION_TO_DESCRIPTOR, this]
}?.original
