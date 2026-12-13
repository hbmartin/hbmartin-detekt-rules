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
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtBinaryExpression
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
import org.jetbrains.kotlin.psi.KtPostfixExpression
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

internal data class SafeSelector(val expression: KtSafeQualifiedExpression) : ReachabilityFact

internal data class ExtensionReceiverValue(val body: KtElement, val isNull: Boolean) : ReachabilityFact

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

// Each path has its own prerequisites. A missing path cannot produce a value, even for a nullable parameter.
internal data class ReceiverResolution(
    val candidates: List<ReceiverCandidate>,
    val nullPaths: List<List<ReachabilityFact>> = emptyList(),
    val unknownPaths: List<List<ReachabilityFact>> = if (candidates.isEmpty() && nullPaths.isEmpty()) {
        listOf(emptyList())
    } else {
        emptyList()
    },
) {
    val isImpossible: Boolean get() = candidates.isEmpty() && nullPaths.isEmpty() && unknownPaths.isEmpty()
    val nonNullPaths: List<List<ReachabilityFact>>
        get() = if (candidates.isEmpty()) unknownPaths else candidates.map { it.prerequisites } + unknownPaths
}

internal fun ReceiverResolution.withoutNull(): ReceiverResolution = copy(nullPaths = emptyList())

internal fun ReceiverResolution.passedTo(parameter: ReceiverParameterDescriptor?): ReceiverResolution =
    if (parameter.acceptsNull()) this else withoutNull()

private fun ReceiverResolution.requiring(prerequisites: List<ReachabilityFact>): ReceiverResolution =
    if (prerequisites.isEmpty()) {
        this
    } else {
        ReceiverResolution(
            candidates.map { it.copy(prerequisites = (it.prerequisites + prerequisites).distinct()) },
            nullPaths.map { (it + prerequisites).distinct() },
            unknownPaths.map { (it + prerequisites).distinct() },
        )
    }

internal fun ReceiverParameterDescriptor?.acceptsNull(): Boolean = this?.run { TypeUtils.isNullableType(type) } == true

private val UNKNOWN_RECEIVER_VALUE = ReceiverResolution(emptyList())
private val NO_RECEIVER_VALUE = ReceiverResolution(emptyList(), unknownPaths = emptyList())
private val NULL_RECEIVER_VALUE = ReceiverResolution(emptyList(), nullPaths = listOf(emptyList()))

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
    private val unresolvedAncestry = mutableMapOf<ClassDescriptor, Boolean>()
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
        null -> {
            UNKNOWN_RECEIVER_VALUE
        }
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
            ReceiverResolution(possibleReceivers(receiver.type.receiverBounds()))
        }
    }

    fun receivers(expression: KtExpression): List<ReceiverCandidate> = resolve(expression).candidates

    // A safe qualifier checks its explicit receiver. An implicit extension receiver still has its own nullability.
    fun resolveExtension(call: ResolvedCall<*>, use: KtElement): ReceiverResolution {
        val extension = call.extensionReceiver ?: return UNKNOWN_RECEIVER_VALUE
        val resolution = resolve(extension, use)
        val element = call.call.callElement as? KtExpression
        val qualifier = (element?.getQualifiedExpressionForSelector() ?: element) as? KtSafeQualifiedExpression
        val explicitReceiver = (extension as? ExpressionReceiver)?.expression
        val safeReceiver = qualifier?.receiverExpression
        return if (explicitReceiver != null && safeReceiver != null &&
            KtPsiUtil.safeDeparenthesize(explicitReceiver) == KtPsiUtil.safeDeparenthesize(safeReceiver)
        ) {
            resolution.withoutNull()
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
            is KtSafeQualifiedExpression -> {
                safeCallReceivers(origin, bounds)
            }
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

    private fun safeCallReceivers(
        origin: KtSafeQualifiedExpression,
        bounds: List<ClassDescriptor>,
    ): ReceiverResolution {
        val receiver = resolve(origin.receiverExpression)
        val skipped = NO_RECEIVER_VALUE.copy(nullPaths = receiver.nullPaths)
        val result = if (receiver.nonNullPaths.isEmpty()) {
            NO_RECEIVER_VALUE
        } else {
            valueReceivers(origin, bounds).requiring(listOf(SafeSelector(origin)))
        }
        return listOf(skipped, result).mergeReceivers()
    }

    private fun valueReceivers(origin: KtExpression, bounds: List<ClassDescriptor>): ReceiverResolution {
        branchReceivers(origin)?.let { return it }
        val selector = (origin as? KtQualifiedExpression)?.selectorExpression ?: origin
        val call = selector.getResolvedCall(context)
        val target = call?.resultingDescriptor
        return when {
            target is ClassConstructorDescriptor -> {
                val allocation = (selector as? KtCallExpression)?.callValue() ?: origin
                ReceiverResolution(listOf(ReceiverCandidate(instance(target.constructedClass.original, allocation))))
            }
            target is FunctionDescriptor || target is PropertyDescriptor -> {
                scopeResult(call, origin) ?: callResultReceivers(call, origin, bounds)
            }
            target is ValueParameterDescriptor -> {
                parameterReceivers(target) ?: possibleValue(bounds, target.type)
            }
            else -> {
                possibleValue(bounds, context.getType(origin))
            }
        }
    }

    // K1 resolves several value wrappers and branches as calls.
    private fun branchReceivers(origin: KtExpression): ReceiverResolution? = when {
        KtPsiUtil.isNullConstant(origin) -> {
            NULL_RECEIVER_VALUE
        }
        origin is KtBinaryExpressionWithTypeRHS -> {
            castReceivers(origin)
        }
        origin is KtPostfixExpression && origin.operationToken == KtTokens.EXCLEXCL -> {
            origin.baseExpression?.run { resolve(this).withoutNull() } ?: NO_RECEIVER_VALUE
        }
        origin is KtBinaryExpression && origin.operationToken == KtTokens.ELVIS -> {
            elvisReceivers(origin)
        }
        else -> {
            val branches = origin.resultParts()
            if (branches.isEmpty()) null else branches.map(::resolve).mergeReceivers()
        }
    }

    private fun elvisReceivers(expression: KtBinaryExpression): ReceiverResolution {
        val left = expression.left?.let(::resolve) ?: ReceiverResolution(emptyList())
        val right = expression.right?.let(::resolve) ?: NO_RECEIVER_VALUE
        val fallback = (left.nullPaths + left.unknownPaths).map(right::requiring)
        return (listOf(left.withoutNull()) + fallback).mergeReceivers()
    }

    private fun List<ReceiverResolution>.mergeReceivers(): ReceiverResolution = ReceiverResolution(
        flatMap { it.candidates }.distinct(),
        flatMap { it.nullPaths }.distinct(),
        flatMap { it.unknownPaths }.distinct(),
    )

    private fun possibleValue(bounds: List<ClassDescriptor>, type: KotlinType?): ReceiverResolution =
        ReceiverResolution(possibleReceivers(bounds)).copy(
            nullPaths = NULL_RECEIVER_VALUE.nullPaths.takeIf { type?.let(TypeUtils::isNullableType) == true }.orEmpty(),
        )

    private fun callResultReceivers(
        call: ResolvedCall<out CallableDescriptor>,
        origin: KtExpression,
        bounds: List<ClassDescriptor>,
    ): ReceiverResolution {
        val dispatch = call.dispatchReceiver
        val owners = resolve(dispatch, origin).withoutNull()
        val extension = resolveExtension(call, origin)
        if (owners.isImpossible || extension.isImpossible) return NO_RECEIVER_VALUE
        val target = call.resultingDescriptor
        val isSuper = dispatch.isSuperReceiver()
        val ownedResults = owners.candidates.flatMap { owner ->
            resultReceivers(target = target, owner = owner, bounds = bounds, isSuper = isSuper)
        }
        val unknownResults = if (owners.unknownPaths.isEmpty()) {
            emptyList()
        } else {
            val candidates = resultReceivers(target = target, owner = null, bounds = bounds, isSuper = isSuper)
            candidates.flatMap { receiver ->
                owners.unknownPaths.map { path ->
                    receiver.copy(prerequisites = (receiver.prerequisites + path).distinct())
                }
            }
        }
        val tracked = callableResultReceivers(origin, bounds)
        val candidates = (tracked + ownedResults + unknownResults).distinct()
        val isNullable = target.returnType?.let(TypeUtils::isNullableType) == true
        val result = ReceiverResolution(
            candidates,
            nullPaths = if (isNullable) owners.nonNullPaths.distinct() else emptyList(),
            unknownPaths = if (candidates.isEmpty()) owners.nonNullPaths.distinct() else emptyList(),
        )
        val extensionPaths = extension.nonNullPaths + extension.nullPaths
        return if (extensionPaths.any { it.isEmpty() }) {
            result
        } else {
            extensionPaths.distinct().map(result::requiring).mergeReceivers()
        }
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
                call.extensionReceiver?.let { resolveExtension(call, use) }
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
            in EXACT_SCOPE_CALLS -> resolved?.extensionReceiver?.let { resolveExtension(resolved, call) }
            else -> null
        }
    }

    // The first parameter of a scope function's lambda, such as `it` in `let`, is the value that the call passes.
    private fun parameterReceivers(parameter: ValueParameterDescriptor): ReceiverResolution? {
        val declaration = DescriptorToSourceUtils.descriptorToDeclaration(parameter.containingDeclaration)
        val literal = (declaration as? KtFunctionLiteral)?.takeIf { parameter.index == 0 }
        return literal?.let(::scopeInput)
    }

    // Local candidates are exact instances. An external candidate can also stand for an exposed subtype.
    private fun castReceivers(cast: KtBinaryExpressionWithTypeRHS): ReceiverResolution {
        val target = cast.right?.let { context[BindingContext.TYPE, it] } ?: context.getType(cast)
        val allBounds = target.receiverBounds()
        val targets = allBounds.filterNot(ErrorUtils::isError)
        val isTargetUnresolved = targets.size != allBounds.size || target?.isError == true
        val operands = resolve(cast.left)
        val isSafe = cast.operationReference.getReferencedNameElementType() == KtTokens.AS_SAFE
        val isNullPreserved = isSafe || isTargetUnresolved || target?.let(TypeUtils::isNullableType) == true
        val passthrough = NO_RECEIVER_VALUE.copy(
            nullPaths = operands.nullPaths.takeIf { isNullPreserved }.orEmpty(),
            unknownPaths = operands.unknownPaths,
        )
        val outcomes = operands.candidates.map { operand ->
            castCandidate(
                operand = operand,
                targets = targets,
                isTargetUnresolved = isTargetUnresolved,
                isSafe = isSafe,
            )
        }
        return (outcomes + passthrough).mergeReceivers()
    }

    private fun castCandidate(
        operand: ReceiverCandidate,
        targets: List<ClassDescriptor>,
        isTargetUnresolved: Boolean,
        isSafe: Boolean,
    ): ReceiverResolution {
        val supertypes = operand.type.supertypes()
        // A safe cast that is not an upcast can fail, even when the operand may pass.
        val failure = listOf(operand.prerequisites).takeIf { isSafe }.orEmpty()
        return when {
            targets.all { it in supertypes } -> {
                ReceiverResolution(listOf(operand))
            }
            operand.type in byDescriptor -> {
                val hasFinalMismatch = targets.any { it !in supertypes && it.modality == Modality.FINAL }
                when {
                    !hasFinalMismatch && (isTargetUnresolved || operand.type.hasUnresolvedSupertype(supertypes)) -> {
                        ReceiverResolution(listOf(operand), nullPaths = failure)
                    }
                    isSafe -> {
                        NULL_RECEIVER_VALUE.requiring(operand.prerequisites)
                    }
                    else -> {
                        NO_RECEIVER_VALUE
                    }
                }
            }
            else -> {
                val narrowed = exposedReceivers(targets).filter { operand.type in it.type.supertypes() }
                    .map { it.copy(prerequisites = (it.prerequisites + operand.prerequisites).distinct()) }
                val possible = if (isTargetUnresolved || operand.type.hasUnresolvedSupertype(supertypes)) {
                    (narrowed + operand).distinct()
                } else {
                    narrowed
                }
                ReceiverResolution(
                    possible,
                    nullPaths = failure,
                    unknownPaths = listOf(operand.prerequisites).takeIf { possible.isEmpty() }.orEmpty(),
                )
            }
        }
    }

    // K1 drops unresolved supertypes from the descriptor, but leaves their error types in the source list.
    private fun ClassDescriptor.hasUnresolvedSupertype(supertypes: Set<ClassDescriptor>): Boolean =
        unresolvedAncestry.getOrPut(this) {
            supertypes.any { type ->
                val declaration = DescriptorToSourceUtils.descriptorToDeclaration(type) as? KtClassOrObject
                declaration?.superTypeListEntries.orEmpty().any { entry ->
                    entry.typeReference?.let { context[BindingContext.TYPE, it] }?.isError == true
                }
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
                if (isExtension) {
                    val nullPath = listOf(ExtensionReceiverValue(body, isNull = true))
                    val unknownPath = listOf(ExtensionReceiverValue(body, isNull = false))
                    val bodyDescriptor = body.reachabilityDescriptor(context) as? CallableDescriptor
                    val callable = bodyDescriptor ?: owner as? CallableDescriptor
                    val parameter = callable?.extensionReceiverParameter
                    ReceiverResolution(
                        bound,
                        nullPaths = listOf(nullPath).takeIf { parameter.acceptsNull() }.orEmpty(),
                        unknownPaths = listOf(unknownPath),
                    )
                } else {
                    ReceiverResolution(bound)
                }
            }
        }
    }

    // The instances that a call can supply to this receiver parameter when its own receiver did not resolve.
    fun declaredReceivers(parameter: ReceiverParameterDescriptor?): ReceiverResolution =
        possibleValue(parameter?.type.receiverBounds(), parameter?.type)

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
