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
import org.jetbrains.kotlin.resolve.calls.model.VariableAsFunctionResolvedCall
import org.jetbrains.kotlin.resolve.calls.util.getResolvedCall
import org.jetbrains.kotlin.resolve.descriptorUtil.getAllSuperClassifiers
import org.jetbrains.kotlin.resolve.descriptorUtil.overriddenTreeAsSequence
import org.jetbrains.kotlin.resolve.scopes.receivers.ExpressionReceiver
import org.jetbrains.kotlin.resolve.scopes.receivers.ImplicitReceiver
import org.jetbrains.kotlin.resolve.scopes.receivers.ReceiverValue
import org.jetbrains.kotlin.resolve.scopes.receivers.SuperCallReceiverValue
import org.jetbrains.kotlin.types.IntersectionTypeConstructor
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
) : ReachabilityFact {
    val hasReceiverBinding: Boolean get() = receiver != null && !isEscaped
}

internal data class ReceiverCandidate(
    val instance: ReceiverInstance,
    val prerequisites: List<ReachabilityFact> = emptyList(),
    // A cast can use a dispatch type that is wider or more specific than the types its runtime check established.
    val runtimeBounds: Set<ClassDescriptor> = setOf(instance.type),
    val isDirectAllocation: Boolean = false,
) {
    val type: ClassDescriptor get() = instance.type

    constructor(type: ClassDescriptor, prerequisites: List<ReachabilityFact> = emptyList()) :
        this(ReceiverInstance(type), prerequisites)
}

internal data class UnknownReceiverPath(
    val prerequisites: List<ReachabilityFact> = emptyList(),
    val bounds: Set<ClassDescriptor> = emptySet(),
)

// Each path has its own prerequisites. An unknown receiver is non-null and satisfies every bound on its path.
// A missing path cannot produce a value, even for a nullable parameter.
internal data class ReceiverResolution(
    val candidates: List<ReceiverCandidate>,
    val nullPaths: List<List<ReachabilityFact>> = emptyList(),
    val unknownPaths: List<UnknownReceiverPath> = if (candidates.isEmpty() && nullPaths.isEmpty()) {
        listOf(UnknownReceiverPath())
    } else {
        emptyList()
    },
) {
    val isImpossible: Boolean get() = candidates.isEmpty() && nullPaths.isEmpty() && unknownPaths.isEmpty()
    val nonNullPaths: List<List<ReachabilityFact>>
        get() {
            val concrete = candidates.map(ReceiverCandidate::prerequisites)
            return if (unknownPaths.isEmpty()) {
                concrete
            } else {
                concrete + unknownPaths.map(UnknownReceiverPath::prerequisites)
            }
        }
}

internal fun ReceiverResolution.withoutNull(): ReceiverResolution = copy(nullPaths = emptyList())

private fun ReceiverResolution.requiring(prerequisites: List<ReachabilityFact>): ReceiverResolution =
    if (prerequisites.isEmpty()) {
        this
    } else {
        ReceiverResolution(
            candidates.map { it.copy(prerequisites = (it.prerequisites + prerequisites).distinct()) },
            nullPaths.map { (it + prerequisites).distinct() },
            unknownPaths.map { it.copy(prerequisites = (it.prerequisites + prerequisites).distinct()) },
        )
    }

internal fun List<ReceiverResolution>.mergeReceivers(): ReceiverResolution = ReceiverResolution(
    flatMap { it.candidates }.distinct(),
    flatMap { it.nullPaths }.distinct(),
    flatMap { it.unknownPaths }.distinct(),
)

internal fun ReceiverParameterDescriptor?.acceptsNull(): Boolean = this?.run { TypeUtils.isNullableType(type) } == true

private val UNKNOWN_RECEIVER_VALUE = ReceiverResolution(emptyList())
private val UNRESOLVED_RECEIVER_VALUE = UNKNOWN_RECEIVER_VALUE.copy(nullPaths = listOf(emptyList()))
internal val NO_RECEIVER_VALUE = ReceiverResolution(emptyList(), unknownPaths = emptyList())
private val NULL_RECEIVER_VALUE = ReceiverResolution(emptyList(), nullPaths = listOf(emptyList()))

@Suppress("AvoidMutableCollections", "TooManyFunctions")
internal class ReceiverDispatch(
    private val context: BindingContext,
    private val byDescriptor: Map<DeclarationDescriptor, KtDeclaration>,
    private val region: KtElement,
    elements: List<KtElement>,
    referenceResults: List<ReferenceResult>,
    callerExtensionTypes: Set<ClassDescriptor>,
) {
    private val declarations = byDescriptor.values.toSet()
    private val localReceivers = byDescriptor.keys.filterIsInstance<ClassDescriptor>()
        .flatMap { receiver ->
            receiver.getAllSuperClassifiers().filterIsInstance<ClassDescriptor>().map { it.original to receiver }
        }
        .groupBy({ it.first }, { it.second })
    private val localRuntimeReceivers: Map<ClassDescriptor, List<ClassDescriptor>> by lazy(LazyThreadSafetyMode.NONE) {
        byDescriptor.keys.filterIsInstance<ClassDescriptor>()
            .flatMap { receiver -> jvmSupertypes(receiver).map { it to receiver } }
            .groupBy({ it.first }, { it.second })
    }
    private val externalExtensionReceivers by lazy(LazyThreadSafetyMode.NONE) {
        val expressionTypes = elements.asSequence().filterIsInstance<KtExpression>()
            .flatMap { context.getType(it).receiverBounds().asSequence() }
        (expressionTypes + callerExtensionTypes)
            .filterNot { it in byDescriptor || ErrorUtils.isError(it) }
            .distinct()
            .flatMap { receiver -> jvmSupertypes(receiver).asSequence().map { it to receiver } }
            .groupBy({ it.first }, { it.second })
    }
    private val extensionCandidates = mutableMapOf<List<ClassDescriptor>, List<ReceiverCandidate>>()
    private val castTypes = ReceiverCastTypes(context)
    private val casts = ReceiverCasts(
        context = context,
        castTypes = castTypes,
        isLocalClass = { it in byDescriptor },
        exposedReceivers = ::exposedCastReceivers,
        classSupertypes = { it.supertypes() },
    )
    private val implementations =
        mutableMapOf<Pair<CallableMemberDescriptor, ClassDescriptor?>, List<CallableMemberDescriptor>>()
    private val receiversByExpression = mutableMapOf<KtExpression, ReceiverResolution>()
    private val implicitChecksByCall =
        mutableMapOf<Triple<KtElement, ResolvedCall<*>?, ReceiverValue>, List<KotlinType>>()
    private val supertypesByClass = mutableMapOf<ClassDescriptor, Set<ClassDescriptor>>()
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

    private fun ClassDescriptor.supertypes(): Set<ClassDescriptor> = supertypesByClass.getOrPut(original) {
        getAllSuperClassifiers().filterIsInstance<ClassDescriptor>().map { it.original }.toSet()
    }

    private fun jvmSupertypes(receiver: ClassDescriptor): Set<ClassDescriptor> =
        casts.run { receiver.runtimeSupertypes(ReceiverTypeCheck.JVM) }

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

    // The call, when known, records the smart casts of an implicit receiver.
    fun resolve(receiver: ReceiverValue?, use: KtElement, call: ResolvedCall<*>? = null): ReceiverResolution =
        when (receiver) {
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
                implicitReceivers(receiver, use, call)
            }
            else -> {
                possibleValue(receiver.type.receiverBounds(), receiver.type)
            }
        }

    // A smart cast of an implicit receiver narrows the instances that can reach the call, as it does for `this`.
    private fun implicitReceivers(
        receiver: ImplicitReceiver,
        use: KtElement,
        call: ResolvedCall<*>?,
    ): ReceiverResolution {
        val checks = implicitChecksByCall.getOrPut(Triple(use, call, receiver.original)) {
            castTypes.implicitChecks(use, call, receiver)
        }
        val resolution = contextualResolution(
            receiver.declarationDescriptor.original,
            use,
            receiver.type.receiverBounds(),
        )
        return casts.afterTypeChecks(resolution, checks)
    }

    fun receivers(expression: KtExpression): List<ReceiverCandidate> = resolve(expression).candidates

    fun resolveExtensionReceiver(
        receiver: ReceiverValue?,
        use: KtElement,
        parameter: ReceiverParameterDescriptor,
        call: ResolvedCall<*>? = null,
    ): ReceiverResolution = extensionArgument(
        receiver?.let { resolve(it, use, call) } ?: UNRESOLVED_RECEIVER_VALUE,
        parameter,
    )

    fun extensionArgument(
        resolution: ReceiverResolution,
        parameter: ReceiverParameterDescriptor?,
    ): ReceiverResolution {
        val value = if (parameter.acceptsNull()) resolution else resolution.withoutNull()
        val type = parameter?.type ?: return value
        val bounds = type.extensionReceiverBounds()
        return if (bounds.isEmpty() || ErrorUtils.containsErrorType(type) || bounds.any(ErrorUtils::isError)) {
            value
        } else {
            value.copy(
                candidates = value.candidates.filterNot { candidate ->
                    casts.cannotMeetBounds(candidate, bounds, check = ReceiverTypeCheck.JVM)
                },
                unknownPaths = value.unknownPaths.filterNot { path ->
                    path.bounds.any { casts.cannotMeetBounds(it, bounds, check = ReceiverTypeCheck.JVM) }
                },
            )
        }
    }

    // A safe qualifier checks its explicit receiver. An implicit extension receiver still has its own nullability.
    fun resolveExtension(call: ResolvedCall<*>, use: KtElement): ReceiverResolution {
        val parameter = call.resultingDescriptor.extensionReceiverParameter
        val extension = call.extensionReceiver ?: return parameter?.let { resolveExtensionReceiver(null, use, it) }
            ?: UNKNOWN_RECEIVER_VALUE
        val resolution = extensionArgument(resolve(extension, use, call), parameter)
        val element = call.call.callElement as? KtExpression
        val qualifier = (element?.getQualifiedExpressionForSelector() ?: element) as? KtSafeQualifiedExpression
        val explicitReceiver = (extension as? ExpressionReceiver)?.expression
        val safeReceiver = qualifier?.receiverExpression
        return if (explicitReceiver != null && safeReceiver != null &&
            KtPsiUtil.safeDeparenthesize(explicitReceiver) == KtPsiUtil.safeDeparenthesize(safeReceiver)
        ) {
            resolution.withoutNull()
        } else {
            resolution
        }
    }

    // A function-valued property is read before the synthetic invoke starts evaluating its arguments.
    fun invocationPaths(expression: KtCallExpression): List<List<ReachabilityFact>> {
        val call = expression.getResolvedCall(context) ?: return listOf(emptyList())
        return receiverPaths(call, expression).alsoRequiring(variableReadPaths(call, expression))
    }

    private fun receiverPaths(call: ResolvedCall<*>, use: KtElement): List<List<ReachabilityFact>> {
        val dispatch = resolve(call.dispatchReceiver, use, call).nonNullPaths
        val extension = resolveExtension(call, use)
        return dispatch.alsoRequiring(extension.nonNullPaths + extension.nullPaths)
    }

    private fun variableReadPaths(call: ResolvedCall<*>, use: KtElement): List<List<ReachabilityFact>> =
        (call as? VariableAsFunctionResolvedCall)?.run { receiverPaths(variableCall, use) } ?: listOf(emptyList())

    private fun List<List<ReachabilityFact>>.alsoRequiring(
        other: List<List<ReachabilityFact>>,
    ): List<List<ReachabilityFact>> = when {
        isEmpty() || other.isEmpty() -> emptyList()
        any { it.isEmpty() } -> other.distinct()
        other.any { it.isEmpty() } -> distinct()
        else -> flatMap { left -> other.map { right -> (left + right).distinct() } }.distinct()
    }

    fun resolve(expression: KtExpression): ReceiverResolution {
        receiversByExpression[expression]?.let { return it }
        val origin = KtPsiUtil.safeDeparenthesize(expression.stableOrigin(context))
        val type = castTypes.valueType(expression, origin)
        // Find candidates by their JVM types, then apply any collection marker checks.
        val bounds = type.receiverBounds().map { it.readOnlyCollection() ?: it }.distinct()
        // Calls can consult the receiver of another call while resolving its result.
        receiversByExpression[expression] = ReceiverResolution(staticReceivers(bounds)).withPossibleNull(type)
        val resolution = when (origin) {
            is KtSafeQualifiedExpression -> {
                safeCallReceivers(origin, bounds)
            }
            is KtThisExpression -> {
                origin.receiverOwner(context)?.let { contextualResolution(it, origin, bounds) }
                    ?: UNRESOLVED_RECEIVER_VALUE
            }
            is KtSuperExpression -> {
                val owner = origin.parents.filterIsInstance<KtClassOrObject>().firstOrNull()
                    ?.reachabilityDescriptor(context)
                owner?.let { contextualResolution(it, origin) } ?: ReceiverResolution(emptyList())
            }
            is KtObjectLiteralExpression -> {
                val owner = origin.objectDeclaration.reachabilityDescriptor(context) as? ClassDescriptor
                val candidate = owner?.let { ReceiverCandidate(instance(it, origin), isDirectAllocation = true) }
                ReceiverResolution(listOfNotNull(candidate))
            }
            else -> {
                valueReceivers(origin, bounds)
            }
        }
        val checked = casts.afterTypeChecks(resolution, castTypes.checkedTypes(expression))
        receiversByExpression[expression] = checked
        return checked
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
                val instance = instance(target.constructedClass.original, allocation)
                val candidate = ReceiverCandidate(instance, isDirectAllocation = true)
                ReceiverResolution(listOf(candidate))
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
            casts.resolve(origin, resolve(origin.left))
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
        val left = expression.left?.let(::resolve) ?: UNRESOLVED_RECEIVER_VALUE
        val right = expression.right?.let(::resolve) ?: NO_RECEIVER_VALUE
        val fallback = left.nullPaths.map(right::requiring)
        return (listOf(left.withoutNull()) + fallback).mergeReceivers()
    }

    private fun possibleValue(bounds: List<ClassDescriptor>, type: KotlinType?): ReceiverResolution =
        ReceiverResolution(possibleReceivers(bounds)).withPossibleNull(type)

    private fun ReceiverResolution.withPossibleNull(type: KotlinType?): ReceiverResolution =
        if (type == null || type.isError || TypeUtils.isNullableType(type)) {
            copy(nullPaths = NULL_RECEIVER_VALUE.nullPaths)
        } else {
            this
        }

    private fun callResultReceivers(
        call: ResolvedCall<out CallableDescriptor>,
        origin: KtExpression,
        bounds: List<ClassDescriptor>,
    ): ReceiverResolution {
        val dispatch = call.dispatchReceiver
        val owners = resolve(dispatch, origin, call).withoutNull()
        val extension = resolveExtension(call, origin)
        val extensionPaths = (extension.nonNullPaths + extension.nullPaths)
            .alsoRequiring(variableReadPaths(call, origin))
        if (owners.isImpossible || extensionPaths.isEmpty()) return NO_RECEIVER_VALUE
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
                    receiver.copy(prerequisites = (receiver.prerequisites + path.prerequisites).distinct())
                }
            }
        }
        val tracked = callableResultReceivers(origin, bounds)
        val candidates = (tracked + ownedResults + unknownResults).distinct()
        val isNullable = target.returnType?.let { it.isError || TypeUtils.isNullableType(it) } != false
        val result = ReceiverResolution(
            candidates,
            nullPaths = if (isNullable) owners.nonNullPaths.distinct() else emptyList(),
            unknownPaths = if (candidates.isEmpty()) {
                owners.nonNullPaths.distinct().map { UnknownReceiverPath(it) }
            } else {
                emptyList()
            },
        )
        return result.requiringAny(extensionPaths)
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
                val paths = receiverPaths(call, use)
                when {
                    paths.isEmpty() -> {
                        NO_RECEIVER_VALUE
                    }
                    call.hasUnitScopeResult() -> {
                        val bounds = call.resultingDescriptor.returnType.receiverBounds()
                        val result = ReceiverResolution(staticReceivers(bounds))
                        result.requiringAny(paths)
                    }
                    else -> {
                        call.lambdaResults()?.run { map(::resolve).mergeReceivers().requiringAny(paths) }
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
                    outer.copy(prerequisites = (receiver.prerequisites + outer.prerequisites).distinct())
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
        // Only a call of a named body supplies its receiver. A lambda gets its receiver from the code that calls it,
        // which for a scope function is the value it was given.
        return when {
            body is KtFunctionLiteral -> {
                scopeInput(body) ?: ReceiverResolution(possibleReceivers(bounds))
            }
            body == null || body is KtNamedFunction && body.name == null -> {
                ReceiverResolution(possibleReceivers(bounds))
            }
            else -> {
                boundReceivers(body = body, owner = owner, bounds = bounds, isExtension = isExtension)
            }
        }
    }

    private fun boundReceivers(
        body: KtDeclaration,
        owner: DeclarationDescriptor,
        bounds: List<ClassDescriptor>,
        isExtension: Boolean,
    ): ReceiverResolution {
        val bodyDescriptor = body.reachabilityDescriptor(context) as? CallableDescriptor
        val callable = bodyDescriptor ?: owner as? CallableDescriptor
        val parameter = callable?.extensionReceiverParameter
        val extensionBounds = parameter?.run { type.extensionReceiverBounds() } ?: bounds
        val candidates = if (isExtension) extensionReceivers(extensionBounds) else possibleReceivers(bounds)
        val bound = candidates.flatMap { candidate ->
            instances(candidate.type).map { instance ->
                val activation = ReachabilityActivation(body, instance, isExtension)
                ReceiverCandidate(instance, listOf(activation))
            }
        }
        if (!isExtension) return ReceiverResolution(bound)
        val nullPath = listOf(ExtensionReceiverValue(body, isNull = true))
        val unknown = UnknownReceiverPath(
            prerequisites = listOf(ExtensionReceiverValue(body, isNull = false)),
            bounds = extensionBounds.filterNot(ErrorUtils::isError)
                .map(ClassDescriptor::jvmEquivalent)
                .toSet(),
        )
        return ReceiverResolution(
            bound,
            nullPaths = listOf(nullPath).takeIf { parameter.acceptsNull() }.orEmpty(),
            unknownPaths = listOf(unknown),
        )
    }

    private fun extensionReceivers(bounds: List<ClassDescriptor>): List<ReceiverCandidate> =
        extensionCandidates.getOrPut(bounds) {
            val runtimeBounds = bounds.map(ClassDescriptor::jvmEquivalent)
            val external = externalExtensionReceivers[runtimeBounds.firstOrNull()].orEmpty()
                .filter { it.meetsRuntimeBounds(runtimeBounds) }
            val local = localRuntimeReceivers.matchingAll(runtimeBounds)
            val declared = possibleReceivers(bounds, local).filter { it.type.meetsRuntimeBounds(runtimeBounds) }
            (declared + external.map { ReceiverCandidate(it) }).distinct()
        }

    // A concrete extension receiver has every normalized bound in its JVM ancestry.
    private fun ClassDescriptor.meetsRuntimeBounds(bounds: List<ClassDescriptor>): Boolean =
        bounds.isNotEmpty() && jvmSupertypes(this).containsAll(bounds)

    // Whether a body with this receiver parameter has a candidate for a receiver of this type. A call can bind a type
    // that no expression in the region has, such as that of a value made outside it.
    fun expectsExtensionReceiver(parameter: ReceiverParameterDescriptor, type: ClassDescriptor): Boolean =
        extensionReceivers(parameter.type.extensionReceiverBounds()).any { it.type == type }

    // Whether a caller's receiver type can become a candidate once the region knows it. A value whose tracked type is
    // wider than the parameter, such as one that is smart cast at the call, never can.
    fun fitsExtensionReceiver(parameter: ReceiverParameterDescriptor, type: ClassDescriptor): Boolean =
        type.meetsRuntimeBounds(parameter.type.extensionReceiverBounds().map(ClassDescriptor::jvmEquivalent))

    // The instances that a call can supply to this receiver parameter when its own receiver did not resolve.
    fun declaredReceivers(parameter: ReceiverParameterDescriptor?): ReceiverResolution =
        parameter?.run { possibleValue(type.receiverBounds(), type) } ?: UNKNOWN_RECEIVER_VALUE

    private fun exposedCastReceivers(bounds: List<ClassDescriptor>, check: ReceiverTypeCheck): List<ReceiverCandidate> {
        val local = if (bounds.isEmpty()) {
            emptyList()
        } else {
            byDescriptor.keys.filterIsInstance<ClassDescriptor>().filterNot { localClass ->
                casts.cannotMeetBounds(source = localClass, targets = bounds, isExact = true, check = check)
            }
        }
        return possibleReceivers(bounds, local).withEscapeEvidence()
    }

    // The instances that external code can hand back: a value of an external type, or a local instance that has
    // already escaped to it.
    private fun exposedReceivers(bounds: List<ClassDescriptor>): List<ReceiverCandidate> =
        possibleReceivers(bounds).withEscapeEvidence()

    private fun List<ReceiverCandidate>.withEscapeEvidence(): List<ReceiverCandidate> = map { candidate ->
        val escape = escape(ReceiverInstance(candidate.type))
        escape?.let { candidate.copy(prerequisites = listOf(it)) } ?: candidate
    }

    private fun possibleReceivers(
        bounds: List<ClassDescriptor>,
        local: List<ClassDescriptor> = localReceivers.matchingAll(bounds),
    ): List<ReceiverCandidate> {
        val external = bounds.filterNot { it in byDescriptor }
        return (local + external).distinct().map { candidate ->
            ReceiverCandidate(candidate, listOfNotNull(byDescriptor[candidate]?.let { ReachabilityActivation(it) }))
        }
    }

    // A local candidate for an intersection must satisfy each bound.
    private fun Map<ClassDescriptor, List<ClassDescriptor>>.matchingAll(
        bounds: List<ClassDescriptor>,
    ): List<ClassDescriptor> {
        val first = bounds.firstOrNull() ?: return emptyList()
        val remaining = bounds.drop(1)
        return get(first).orEmpty().filter { receiver -> remaining.all { receiver in get(it).orEmpty() } }
    }
}

// Scope functions that return their receiver, and those that return their lambda's result.
private val RECEIVER_RESULT_SCOPES = setOf("kotlin.also", "kotlin.apply")
private val LAMBDA_RESULT_SCOPES = setOf("kotlin.let", "kotlin.run", "kotlin.with")

internal fun ResolvedCall<*>.hasUnitScopeResult(): Boolean =
    callbackName in LAMBDA_RESULT_SCOPES && resultingDescriptor.returnType?.let(KotlinBuiltIns::isUnit) == true

private fun staticReceivers(bounds: List<ClassDescriptor>): List<ReceiverCandidate> =
    bounds.map { ReceiverCandidate(it) }

// Additional bounds of a type parameter are not part of the JVM receiver signature.
private fun KotlinType.extensionReceiverBounds(): List<ClassDescriptor> {
    val parameter = constructor.declarationDescriptor as? TypeParameterDescriptor
    val intersection = constructor as? IntersectionTypeConstructor
    return when {
        parameter != null -> parameter.erasedUpperBound().receiverBounds()
        intersection != null -> intersection.supertypes.flatMap { it.extensionReceiverBounds() }.distinct()
        else -> receiverBounds()
    }
}

@Suppress("AvoidMutableCollections")
internal fun KotlinType?.receiverBounds(): List<ClassDescriptor> {
    val pending = ArrayDeque(listOfNotNull(this))
    val visited = mutableSetOf<TypeParameterDescriptor>()
    return buildSet {
        while (pending.isNotEmpty()) {
            val constructor = pending.removeFirst().constructor
            when (val descriptor = constructor.declarationDescriptor) {
                is ClassDescriptor -> add(descriptor.original)
                is TypeParameterDescriptor -> if (visited.add(descriptor.original)) {
                    pending.addAll(descriptor.upperBounds)
                }
                null -> if (constructor is IntersectionTypeConstructor) {
                    pending.addAll(constructor.supertypes)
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
