package me.haroldmartin.detektrules

import org.jetbrains.kotlin.builtins.KotlinBuiltIns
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
import org.jetbrains.kotlin.descriptors.ReceiverParameterDescriptor
import org.jetbrains.kotlin.descriptors.TypeParameterDescriptor
import org.jetbrains.kotlin.descriptors.ValueParameterDescriptor
import org.jetbrains.kotlin.incremental.components.NoLookupLocation
import org.jetbrains.kotlin.psi.KtBinaryExpressionWithTypeRHS
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtDeclaration
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFunctionLiteral
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtObjectLiteralExpression
import org.jetbrains.kotlin.psi.KtPropertyAccessor
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtSafeQualifiedExpression
import org.jetbrains.kotlin.psi.KtSecondaryConstructor
import org.jetbrains.kotlin.psi.KtSuperExpression
import org.jetbrains.kotlin.psi.KtThisExpression
import org.jetbrains.kotlin.psi.psiUtil.getQualifiedExpressionForSelector
import org.jetbrains.kotlin.psi.psiUtil.isAncestor
import org.jetbrains.kotlin.psi.psiUtil.parents
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.DescriptorToSourceUtils
import org.jetbrains.kotlin.resolve.calls.model.ResolvedCall
import org.jetbrains.kotlin.resolve.calls.util.getResolvedCall
import org.jetbrains.kotlin.resolve.descriptorUtil.getAllSuperClassifiers
import org.jetbrains.kotlin.resolve.descriptorUtil.overriddenTreeAsSequence
import org.jetbrains.kotlin.resolve.scopes.receivers.ExpressionReceiver
import org.jetbrains.kotlin.resolve.scopes.receivers.ImplicitReceiver
import org.jetbrains.kotlin.resolve.scopes.receivers.ReceiverValue
import org.jetbrains.kotlin.resolve.scopes.receivers.SuperCallReceiverValue
import org.jetbrains.kotlin.types.KotlinType
import org.jetbrains.kotlin.types.TypeUtils
import org.jetbrains.kotlin.types.error.ErrorUtils
import org.jetbrains.kotlin.types.isError
import org.jetbrains.kotlin.types.typeUtil.isTypeParameter

internal interface ReachabilityFact

internal data class ReceiverInstance(val type: ClassDescriptor, val allocation: KtExpression? = null)

internal data class InnerOuter(val inner: ReceiverInstance, val outer: ReceiverInstance) : ReachabilityFact

internal data class CallableResult(val expression: KtExpression, val instance: ReceiverInstance) : ReachabilityFact

internal data class ReferenceResult(
    val expression: KtExpression,
    val constructedClass: ClassDescriptor?,
    val hasOuter: Boolean,
    val isResultDiscarded: Boolean,
)

// A body can execute with several different receivers. An edge using one receiver must be enabled by that
// invocation, even when another invocation has already made the declaration reachable.
internal data class ReachabilityActivation(
    val declaration: KtElement,
    val receiver: ReceiverInstance? = null,
    val isExtension: Boolean = false,
    val isEscaped: Boolean = false,
) : ReachabilityFact

internal data class ReceiverCandidate(
    val instance: ReceiverInstance,
    val prerequisites: List<ReachabilityFact> = emptyList(),
) {
    val type: ClassDescriptor get() = instance.type

    constructor(type: ClassDescriptor, prerequisites: List<ReachabilityFact> = emptyList()) :
        this(ReceiverInstance(type), prerequisites)
}

internal data class ReceiverResolution(
    val candidates: List<ReceiverCandidate>,
    val isImpossible: Boolean = false,
)

private val NO_RECEIVER_VALUE = ReceiverResolution(emptyList(), isImpossible = true)

// A value that is always null still reaches a receiver parameter that accepts null.
internal fun ReceiverResolution.passedTo(parameter: ReceiverParameterDescriptor?): ReceiverResolution =
    if (isImpossible && parameter?.let { TypeUtils.isNullableType(it.type) } == true) {
        ReceiverResolution(emptyList())
    } else {
        this
    }

@Suppress("AvoidMutableCollections", "TooManyFunctions")
internal class ReceiverDispatch(
    private val context: BindingContext,
    private val byDescriptor: Map<DeclarationDescriptor, KtDeclaration>,
    localClasses: List<KtClassOrObject>,
    private val region: KtElement,
    elements: List<KtElement>,
    referenceResults: List<ReferenceResult>,
) {
    private val declarations = byDescriptor.values.toSet()
    private val localReceivers = localClasses.mapNotNull { it.reachabilityDescriptor(context) as? ClassDescriptor }
        .flatMap { receiver -> receiver.getAllSuperClassifiers().map { it.original to receiver } }
        .groupBy({ it.first }, { it.second })
    private val implementations =
        mutableMapOf<Pair<CallableMemberDescriptor, ClassDescriptor?>, List<CallableMemberDescriptor>>()
    private val receiversByExpression = mutableMapOf<KtExpression, ReceiverResolution>()
    private val callableResults = referenceResults.filterNot { it.isResultDiscarded }.map { it.expression }.toSet()
    private val allocationsWithOuter = referenceResults.filter { it.hasOuter }.mapTo(mutableSetOf()) { it.expression }
    private val directAllocations = elements.mapNotNull { element ->
        when (element) {
            is KtCallExpression -> {
                val call = element.getResolvedCall(context)
                val constructor = call?.resultingDescriptor as? ClassConstructorDescriptor
                constructor?.let { target ->
                    val allocation = element.callValue()
                    if (call.dispatchReceiver != null) allocationsWithOuter.add(allocation)
                    target.constructedClass.original to allocation
                }
            }
            is KtObjectLiteralExpression -> {
                val owner = element.objectDeclaration.reachabilityDescriptor(context) as? ClassDescriptor
                owner?.let { it to element }
            }
            else -> {
                null
            }
        }
    }
    private val referenceAllocations = referenceResults.mapNotNull { result ->
        result.constructedClass?.let { it to result.expression }
    }
    private val allocations = (directAllocations + referenceAllocations)
        .filter { it.first in byDescriptor }
        .distinct()
        .groupBy({ it.first }, { it.second })

    fun instance(type: ClassDescriptor, allocation: KtExpression?): ReceiverInstance =
        ReceiverInstance(type, allocation?.takeIf { it in allocations[type].orEmpty() })

    // The escape of one instance. For an instance made outside the region it is the escape of its type.
    fun escape(instance: ReceiverInstance): ReachabilityActivation? =
        byDescriptor[instance.type.original]?.let { ReachabilityActivation(it, instance, isEscaped = true) }

    // The instances of a type that a body can receive: one per allocation in the region, and one made elsewhere.
    fun instances(type: ClassDescriptor): List<ReceiverInstance> =
        listOf(ReceiverInstance(type)) + allocations[type].orEmpty().map { ReceiverInstance(type, it) }

    fun tracksCallableResult(expression: KtExpression): Boolean = expression in callableResults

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

    fun resolve(receiver: ReceiverValue?, use: KtElement): ReceiverResolution = when (receiver) {
        is SuperCallReceiverValue -> {
            val owner = receiver.thisType.constructor.declarationDescriptor as? ClassDescriptor
            owner?.let { contextualResolution(it, use) } ?: ReceiverResolution(emptyList())
        }
        is ExpressionReceiver -> {
            resolve(receiver.expression)
        }
        is ImplicitReceiver -> {
            contextualResolution(receiver.declarationDescriptor.original, use, receiver.type.receiverBounds())
        }
        else -> {
            ReceiverResolution(possibleReceivers(receiver?.type.receiverBounds()))
        }
    }

    fun receivers(expression: KtExpression): List<ReceiverCandidate> = resolve(expression).candidates

    // An ordinary extension call can accept null. A safe call still requires a non-null receiver.
    fun resolveExtension(call: ResolvedCall<*>, use: KtElement): ReceiverResolution {
        val resolution = resolve(call.extensionReceiver, use)
        val element = call.call.callElement
        val qualifier = (element as? KtExpression)?.getQualifiedExpressionForSelector() ?: element
        return if (qualifier is KtSafeQualifiedExpression) {
            resolution
        } else {
            resolution.passedTo(call.resultingDescriptor.extensionReceiverParameter)
        }
    }

    fun resolve(expression: KtExpression): ReceiverResolution {
        receiversByExpression[expression]?.let { return it }
        val origin = KtPsiUtil.safeDeparenthesize(expression.stableOrigin(context))
        val bounds = context.getType(expression).receiverBounds()
        // Calls can consult the receiver of another call while resolving its result.
        receiversByExpression[expression] = ReceiverResolution(staticReceivers(bounds))
        val resolution = when (origin) {
            is KtThisExpression -> {
                origin.receiverOwner(context)?.let { contextualResolution(it, origin, bounds) }
                    ?: ReceiverResolution(emptyList())
            }
            is KtSuperExpression -> {
                val owner = origin.parents.filterIsInstance<KtClassOrObject>().firstOrNull()
                    ?.reachabilityDescriptor(context)
                owner?.let { contextualResolution(it, origin) } ?: ReceiverResolution(emptyList())
            }
            is KtObjectLiteralExpression -> {
                val owner = origin.objectDeclaration.reachabilityDescriptor(context) as? ClassDescriptor
                ReceiverResolution(listOfNotNull(owner?.let { ReceiverCandidate(instance(it, origin)) }))
            }
            else -> {
                valueReceivers(origin, bounds)
            }
        }
        receiversByExpression[expression] = resolution
        return resolution
    }

    private fun valueReceivers(origin: KtExpression, bounds: List<ClassDescriptor>): ReceiverResolution {
        val selector = (origin as? KtQualifiedExpression)?.selectorExpression ?: origin
        val call = selector.getResolvedCall(context)
        val target = call?.resultingDescriptor
        val cast = origin as? KtBinaryExpressionWithTypeRHS
        // K1 resolves `if`, `when`, `?:` and `!!` as calls, but their value is one of their branches.
        val branches = origin.resultParts()
        return when {
            cast != null -> {
                castReceivers(cast)
            }
            branches.isNotEmpty() -> {
                branches.map(::resolve).mergeReceivers()
            }
            target is ClassConstructorDescriptor -> {
                val allocation = (selector as? KtCallExpression)?.callValue() ?: origin
                ReceiverResolution(listOf(ReceiverCandidate(instance(target.constructedClass.original, allocation))))
            }
            target is FunctionDescriptor || target is PropertyDescriptor -> {
                scopeResult(call, origin) ?: callResultReceivers(call, origin, bounds)
            }
            target is ValueParameterDescriptor -> {
                parameterReceivers(target) ?: ReceiverResolution(possibleReceivers(bounds))
            }
            else -> {
                ReceiverResolution(possibleReceivers(bounds))
            }
        }
    }

    private fun List<ReceiverResolution>.mergeReceivers(): ReceiverResolution =
        if (isNotEmpty() && all { it.isImpossible }) {
            NO_RECEIVER_VALUE
        } else {
            ReceiverResolution(flatMap { it.candidates }.distinct())
        }

    private fun callResultReceivers(
        call: ResolvedCall<out CallableDescriptor>,
        origin: KtExpression,
        bounds: List<ClassDescriptor>,
    ): ReceiverResolution {
        val dispatch = call.dispatchReceiver
        val owners = resolve(dispatch, origin)
        if (owners.isImpossible || resolveExtension(call, origin).isImpossible) return NO_RECEIVER_VALUE
        // External results cannot introduce an instance from the region that has yet to be exposed.
        val candidates = owners.candidates.ifEmpty { listOf(null) }.flatMap { owner ->
            resultReceivers(
                target = call.resultingDescriptor,
                owner = owner,
                bounds = bounds,
                isSuper = dispatch.isSuperReceiver(),
            )
        }
        return ReceiverResolution((callableResultReceivers(origin, bounds) + candidates).distinct())
    }

    private fun callableResultReceivers(origin: KtExpression, bounds: List<ClassDescriptor>): List<ReceiverCandidate> {
        val result = origin.valueCall()?.run { callValue().takeIf(::tracksCallableResult) } ?: return emptyList()
        return possibleReceivers(bounds).filter { it.type in byDescriptor }.flatMap { candidate ->
            instances(candidate.type).map { instance ->
                ReceiverCandidate(instance, listOf(CallableResult(result, instance)))
            }
        }
    }

    // The value that a scope function returns: its receiver, or the result of its lambda. Null for any other call.
    private fun scopeResult(call: ResolvedCall<out CallableDescriptor>, use: KtElement): ReceiverResolution? =
        when (call.callbackName) {
            in RECEIVER_RESULT_SCOPES -> {
                call.extensionReceiver?.let { resolve(it, use) }
            }
            in LAMBDA_RESULT_SCOPES -> {
                when {
                    resolveExtension(call, use).isImpossible -> {
                        NO_RECEIVER_VALUE
                    }
                    call.hasUnitScopeResult() -> {
                        ReceiverResolution(staticReceivers(call.resultingDescriptor.returnType.receiverBounds()))
                    }
                    else -> {
                        call.lambdaResults()?.run { map(::resolve).mergeReceivers() }
                    }
                }
            }
            else -> {
                null
            }
        }

    // The values that the lambda a call takes last can produce, or null when that argument is not a lambda.
    private fun ResolvedCall<*>.lambdaResults(): List<KtExpression>? {
        val argument = valueArgumentsByIndex?.lastOrNull()?.arguments.orEmpty().singleOrNull()
        return argument?.lambdaLiteral()?.resultExpressions(context)
    }

    // The value that a scope function passes to its lambda, as the lambda's receiver or as its parameter. Null for any
    // other call, which can pass its lambda anything.
    private fun scopeInput(literal: KtFunctionLiteral): ReceiverResolution? {
        val (call, argument) = (literal.parent as? KtLambdaExpression)?.argumentCall() ?: return null
        val resolved = call.getResolvedCall(context)
        val receiverArguments = resolved?.valueArgumentsByIndex?.firstOrNull()?.arguments
        val first = receiverArguments.orEmpty().singleOrNull()
        return when (resolved?.callbackName) {
            "kotlin.with" -> first?.takeUnless { it == argument }?.getArgumentExpression()?.let(::resolve)
            in EXACT_SCOPE_CALLS -> resolved?.extensionReceiver?.let { resolve(it, call) }
            else -> null
        }
    }

    // The first parameter of a scope function's lambda, such as `it` in `let`, is the value that the call passes.
    private fun parameterReceivers(parameter: ValueParameterDescriptor): ReceiverResolution? {
        val declaration = DescriptorToSourceUtils.descriptorToDeclaration(parameter.containingDeclaration)
        val literal = (declaration as? KtFunctionLiteral)?.takeIf { parameter.index == 0 }
        return literal?.let(::scopeInput)
    }

    // A cast passes on only the operand's instances of its own type, which can be narrower than the operand's type and
    // than the type of a variable that holds the result. A local candidate has exactly its type, so the cast fails on
    // any other. An operand of a wider external type can be any instance of the cast's type that external code has.
    // A type that does not resolve can be any type, so a cast that involves one can pass the operand on.
    private fun castReceivers(cast: KtBinaryExpressionWithTypeRHS): ReceiverResolution {
        val targets = context.getType(cast).receiverBounds()
        val isTargetUnresolved = targets.any(ErrorUtils::isError)
        val operands = resolve(cast.left)
        if (operands.isImpossible) return NO_RECEIVER_VALUE
        val candidates = operands.candidates.flatMap { operand ->
            val supertypes = operand.type.supertypes()
            when {
                targets.all { it in supertypes } || isTargetUnresolved || operand.type.hasUnresolvedSupertype() -> {
                    listOf(operand)
                }
                operand.type in byDescriptor -> {
                    emptyList()
                }
                else -> {
                    exposedReceivers(targets).filter { operand.type in it.type.supertypes() }.map { receiver ->
                        receiver.copy(prerequisites = (receiver.prerequisites + operand.prerequisites).distinct())
                    }
                }
            }
        }
        return if (candidates.isEmpty() && operands.candidates.isNotEmpty() &&
            operands.candidates.all { it.type in byDescriptor }
        ) {
            NO_RECEIVER_VALUE
        } else {
            ReceiverResolution(candidates.distinct())
        }
    }

    // K1 leaves a supertype that does not resolve, and every type above it, out of a class's descriptor. Only the
    // supertype list of the class's source shows that the hierarchy is incomplete.
    private fun ClassDescriptor.hasUnresolvedSupertype(): Boolean = supertypes().any { type ->
        val declaration = DescriptorToSourceUtils.descriptorToDeclaration(type) as? KtClassOrObject
        declaration?.superTypeListEntries.orEmpty().any { entry ->
            entry.typeReference?.let { context[BindingContext.TYPE, it] }?.isError == true
        }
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
            when {
                implementation.isImplementedInRegion() -> {
                    possibleReceivers((bounds + implementation.returnType.receiverBounds()).distinct())
                }
                // A generic result, such as that of `first`, can be a value that the call received from the region.
                // External code can only have a local instance that has escaped to it.
                implementation.original.returnType?.isTypeParameter() == true -> {
                    exposedReceivers(bounds)
                }
                else -> {
                    staticReceivers(bounds)
                }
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
    ): List<ReceiverCandidate> = contextualResolution(owner, use, bounds).candidates

    private fun contextualResolution(
        owner: DeclarationDescriptor,
        use: KtElement,
        bounds: List<ClassDescriptor> = listOfNotNull(owner as? ClassDescriptor),
    ): ReceiverResolution {
        val inner = (owner as? ClassDescriptor)?.let { use.innerClassOf(it) }
        val unbound = enclosingReceivers(owner, use, bounds)
        return if (inner == null) {
            unbound
        } else {
            ReceiverResolution(outerReceivers(inner = inner, use = use, bounds = bounds, unbound = unbound.candidates))
        }
    }

    // An outer receiver used inside an inner class is the instance that built the receiving inner instance. An inner
    // instance made outside the region can have any of them.
    private fun outerReceivers(
        inner: ClassDescriptor,
        use: KtElement,
        bounds: List<ClassDescriptor>,
        unbound: List<ReceiverCandidate>,
    ): List<ReceiverCandidate> {
        val outers = possibleReceivers(bounds).flatMap { instances(it.type) }
        // The construction site establishes each association. A use only requires the association, so nested
        // constructions can share it without expanding all the paths that establish it.
        return contextualReceivers(inner, use).flatMap { receiver ->
            if (receiver.instance.allocation in allocationsWithOuter) {
                outers.map { outer ->
                    ReceiverCandidate(outer, receiver.prerequisites + InnerOuter(receiver.instance, outer))
                }
            } else {
                unbound.map { outer ->
                    ReceiverCandidate(outer.instance, (receiver.prerequisites + outer.prerequisites).distinct())
                }
            }
        }
    }

    // The inner class through which a use inside it reaches this outer class, when it is declared directly in it.
    private fun KtElement.innerClassOf(owner: ClassDescriptor): ClassDescriptor? {
        val nearest = parents.filterIsInstance<KtClassOrObject>().firstOrNull()
        val inner = (nearest as? KtClass)?.takeIf { it.isInner() }
        val enclosing = inner?.parents.orEmpty().filterIsInstance<KtClassOrObject>().firstOrNull()
        val bindings = this@ReceiverDispatch.context
        val descriptor = inner?.reachabilityDescriptor(bindings) as? ClassDescriptor
        return descriptor?.takeIf { enclosing?.reachabilityDescriptor(bindings) == owner.original }
    }

    private fun enclosingReceivers(
        owner: DeclarationDescriptor,
        use: KtElement,
        bounds: List<ClassDescriptor>,
    ): ReceiverResolution {
        val isExtension = owner !is ClassDescriptor
        // A member's receiver is the instance it was called on. A use in an inner class that reaches this class
        // through another class or object uses the receiver of this class's own body.
        val body = use.parents.filterIsInstance<KtDeclaration>().filter { it in declarations }.firstOrNull { ancestor ->
            val descriptor = ancestor.reachabilityDescriptor(context)
            val property = (descriptor as? PropertyAccessorDescriptor)?.correspondingProperty
            descriptor == owner.original || property?.original == owner.original ||
                !isExtension && ancestor !is KtClassOrObject &&
                ancestor.classBodyOwner()?.reachabilityDescriptor(context) == owner.original
        }
        val candidates = possibleReceivers(bounds)
        // Only a call of a named body supplies its receiver. A lambda gets its receiver from the code that calls it,
        // which for a scope function is the value it was given.
        val isAnonymous = body is KtFunctionLiteral || body is KtNamedFunction && body.name == null
        return when {
            body is KtFunctionLiteral -> {
                scopeInput(body) ?: ReceiverResolution(candidates)
            }
            body == null || isAnonymous -> {
                ReceiverResolution(candidates)
            }
            else -> {
                val bound = candidates.flatMap { candidate ->
                    instances(candidate.type).map { instance ->
                        val activation = ReachabilityActivation(body, instance, isExtension)
                        ReceiverCandidate(instance, listOf(activation))
                    }
                }
                ReceiverResolution(bound)
            }
        }
    }

    // The instances that a call can supply to this receiver parameter when its own receiver did not resolve.
    fun declaredReceivers(parameter: ReceiverParameterDescriptor?): List<ReceiverCandidate> =
        possibleReceivers(parameter?.type.receiverBounds())

    // The instances that external code can hand back: a value of an external type, or a local instance that has
    // already escaped to it.
    private fun exposedReceivers(bounds: List<ClassDescriptor>): List<ReceiverCandidate> =
        possibleReceivers(bounds).map { candidate ->
            val escape = escape(ReceiverInstance(candidate.type))
            escape?.let { ReceiverCandidate(candidate.instance, listOf(it)) } ?: candidate
        }

    private fun possibleReceivers(bounds: List<ClassDescriptor>): List<ReceiverCandidate> {
        val first = bounds.firstOrNull() ?: return emptyList()
        val remaining = bounds.drop(1)
        // A local candidate for an intersection must satisfy each bound.
        val local = localReceivers[first].orEmpty().filter { receiver ->
            remaining.all { receiver in localReceivers[it].orEmpty() }
        }
        val external = bounds.filterNot { it in byDescriptor }
        return (local + external).distinct().map { candidate ->
            ReceiverCandidate(candidate, listOfNotNull(byDescriptor[candidate]?.let { ReachabilityActivation(it) }))
        }
    }
}

// Scope functions that return their receiver, and those that return their lambda's result.
private val RECEIVER_RESULT_SCOPES = setOf("kotlin.also", "kotlin.apply")
private val LAMBDA_RESULT_SCOPES = setOf("kotlin.let", "kotlin.run", "kotlin.with")

internal fun ResolvedCall<*>.hasUnitScopeResult(): Boolean =
    callbackName in LAMBDA_RESULT_SCOPES && resultingDescriptor.returnType?.let(KotlinBuiltIns::isUnit) == true

private fun ClassDescriptor.supertypes(): Set<ClassDescriptor> =
    getAllSuperClassifiers().filterIsInstance<ClassDescriptor>().map { it.original }.toSet()

private fun staticReceivers(bounds: List<ClassDescriptor>): List<ReceiverCandidate> =
    bounds.map { ReceiverCandidate(it) }

@Suppress("AvoidMutableCollections")
private fun KotlinType?.receiverBounds(): List<ClassDescriptor> {
    val pending = ArrayDeque(listOfNotNull(this))
    val visited = mutableSetOf<TypeParameterDescriptor>()
    return buildSet {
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
