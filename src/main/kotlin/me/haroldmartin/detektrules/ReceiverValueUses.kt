package me.haroldmartin.detektrules

import org.jetbrains.kotlin.descriptors.CallableMemberDescriptor
import org.jetbrains.kotlin.descriptors.DeclarationDescriptor
import org.jetbrains.kotlin.descriptors.PropertyDescriptor
import org.jetbrains.kotlin.descriptors.PropertySetterDescriptor
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtBinaryExpressionWithTypeRHS
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtCallableReferenceExpression
import org.jetbrains.kotlin.psi.KtClassLiteralExpression
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtIfExpression
import org.jetbrains.kotlin.psi.KtIsExpression
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtPostfixExpression
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtThisExpression
import org.jetbrains.kotlin.psi.KtTryExpression
import org.jetbrains.kotlin.psi.KtWhenExpression
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.psi.psiUtil.isAncestor
import org.jetbrains.kotlin.psi.psiUtil.parents
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.DescriptorToSourceUtils
import org.jetbrains.kotlin.resolve.DescriptorUtils
import org.jetbrains.kotlin.resolve.calls.model.ResolvedCall
import org.jetbrains.kotlin.resolve.calls.model.VariableAsFunctionResolvedCall
import org.jetbrains.kotlin.resolve.calls.util.getResolvedCall
import org.jetbrains.kotlin.resolve.calls.util.getType
import org.jetbrains.kotlin.resolve.descriptorUtil.fqNameSafe
import org.jetbrains.kotlin.types.KotlinType

internal enum class ReceiverUse { READ, READ_CALLBACK, READ_RESULT, WRITE, RETAINED }

@Suppress("TooManyFunctions")
internal class ReceiverValueUses(private val bindingContext: BindingContext) {
    @Suppress("AvoidMutableCollections")
    private val scopeReads = mutableMapOf<KtElement, Map<String, List<KtNameReferenceExpression>>>()

    @Suppress("AvoidMutableCollections")
    private val aliasReads = mutableMapOf<DeclarationDescriptor, List<KtNameReferenceExpression>>()

    @Suppress("AvoidMutableCollections")
    private val dormantFunctions = mutableMapOf<KtFunction, Boolean>()

    @Suppress("AvoidMutableCollections")
    private val setterEffects = mutableMapOf<Pair<PropertySetterDescriptor, Boolean>, Boolean>()

    fun use(expression: KtExpression): ReceiverUse? {
        val value = expression.wrappedValue()
        if (value.isObservation()) return null
        return when (val parent = value.parent) {
            is KtProperty -> {
                ReceiverUse.RETAINED.takeIf { !parent.isLocal || parent.isVar || parent.initializer != value }
            }
            is KtBlockExpression -> {
                ReceiverUse.RETAINED.takeIf { bindingContext[BindingContext.USED_AS_EXPRESSION, value] == true }
            }
            is KtQualifiedExpression -> {
                parent.receiverUse(value)
            }
            is KtBinaryExpression -> {
                ReceiverUse.RETAINED.takeUnless { parent.writtenTarget() == value }
            }
            is KtCallExpression -> {
                if (parent.calleeExpression == value) read(parent) else ReceiverUse.RETAINED
            }
            else -> {
                ReceiverUse.RETAINED
            }
        }
    }

    fun isInDormantFunction(element: KtElement, body: KtExpression, deferred: Set<KtFunction> = emptySet()): Boolean =
        element.parents.takeWhile { it != body }.filterIsInstance<KtFunction>().any { function ->
            function in deferred || dormantFunctions.getOrPut(function) { function.isDormant() }
        }

    private fun KtFunction.isDormant(): Boolean {
        val value = valueExpression.wrappedValue()
        val isDiscarded = value is KtLambdaExpression && value.parent is KtBlockExpression && value.isObservation()
        return isDiscarded || value.immutableInitializerBinding() != null && terminals(value).all { terminal ->
            terminal != null && (terminal.isObservation() || isAncestor(terminal, strict = false))
        }
    }

    private fun KtQualifiedExpression.receiverUse(value: KtExpression): ReceiverUse? {
        if (receiverExpression != value) return ReceiverUse.RETAINED
        val call = selectorExpression.getResolvedCall(bindingContext)
        val name = call.reflectiveMember()
        return if (selectorExpression is KtCallExpression) {
            when {
                name == "setter" || name == "set" -> ReceiverUse.WRITE
                name == "getter" || name in REFLECTIVE_READS || call?.functionValue() != null -> read(this)
                else -> ReceiverUse.RETAINED
            }
        } else {
            when (name) {
                "setter" -> handleUse(this, ReceiverUse.WRITE)
                "getter" -> handleUse(this, ReceiverUse.READ)
                "name" -> null
                null -> ReceiverUse.RETAINED.takeIf { selectorRunsCode(call) }
                else -> ReceiverUse.RETAINED
            }
        }
    }

    private fun handleUse(expression: KtExpression, accessor: ReceiverUse): ReceiverUse? = terminals(expression)
        .mapNotNull { value ->
            val call = value?.let(::invocation)
            when {
                value == null -> ReceiverUse.RETAINED
                call != null -> if (accessor == ReceiverUse.WRITE) ReceiverUse.WRITE else read(call)
                value.isObservation() -> null
                else -> ReceiverUse.RETAINED
            }
        }
        .maxOrNull()

    // A kept result that can carry a callback, such as a list of them, may be invoked later.
    private fun read(result: KtExpression): ReceiverUse {
        val isCallbackCarrier = result.getType(bindingContext).canCarryReflectedCallback()
        val hasCallbackUse = isCallbackCarrier && terminals(result).any { value ->
            value == null || !value.isObservation()
        }
        return if (hasCallbackUse) ReceiverUse.READ_CALLBACK else ReceiverUse.READ
    }

    fun invocation(expression: KtExpression): KtExpression? {
        val value = expression.wrappedValue()
        val argument = value.argumentCall()?.first
        if (argument?.getResolvedCall(bindingContext)?.callbackName in EXACT_SCOPE_CALLS) return argument
        return when (val parent = value.parent) {
            is KtCallExpression -> {
                parent.takeIf { it.calleeExpression == value }
            }
            is KtQualifiedExpression -> {
                parent.takeIf { qualified ->
                    val call = qualified.selectorExpression.getResolvedCall(bindingContext)
                    qualified.receiverExpression == value && qualified.selectorExpression is KtCallExpression &&
                        (call?.functionValue() != null || call.reflectiveMember() in REFLECTIVE_READS)
                }
            }
            else -> {
                null
            }
        }
    }

    private fun KtExpression.isObservation(): Boolean = when (val enclosing = parent) {
        is KtClassLiteralExpression -> {
            enclosing.receiverExpression == this
        }
        is KtIsExpression -> {
            enclosing.leftHandSide == this
        }
        is KtBinaryExpression -> {
            enclosing.operationToken in IDENTITY_TESTS
        }
        is KtBlockExpression -> {
            bindingContext[BindingContext.USED_AS_EXPRESSION, this] != true
        }
        is KtQualifiedExpression -> {
            val selector = enclosing.selectorExpression
            val call = selector.getResolvedCall(bindingContext)
            val isReferenceName = selector !is KtCallExpression && call.reflectiveMember() == "name"
            enclosing.receiverExpression == this && (isReferenceName || call.isCollectionObservation())
        }
        else -> {
            false
        }
    }

    private fun KtQualifiedExpression.selectorRunsCode(call: ResolvedCall<*>?): Boolean {
        if (call == null) return true
        val property = call.resultingDescriptor as? PropertyDescriptor
        val selector = selectorExpression as? KtNameReferenceExpression
        val isExtension = property?.extensionReceiverParameter != null
        return property != null && selector != null && !call.callbackName.startsWith("kotlin.") &&
            selector.usedAccessors(property.getter, property.setter, bindingContext).any { accessor ->
                accessor.runsAccessorCode() &&
                    (accessor !is PropertySetterDescriptor || setterUsesReceiver(accessor, isExtension))
            }
    }

    // Track the receiver as a value. Calls on a bare `this` are checked where receiver calls are attributed.
    fun exposesReceiverValue(expression: KtExpression): Boolean = terminals(expression).any { value ->
        when (val parent = value?.parent) {
            is KtQualifiedExpression -> {
                if (parent.receiverExpression == value) parent.selectorReachesReceiver(value) else mayUse(value)
            }
            is KtCallableReferenceExpression -> {
                if (parent.receiverExpression == value) {
                    terminals(parent).any(::mayUse)
                } else {
                    mayUse(value)
                }
            }
            else -> {
                mayUse(value)
            }
        }
    }

    fun mayUse(value: KtExpression?): Boolean = value == null || use(value) != null

    // A member access counts when it can reach a callback on the receiver. Receiver calls are attributed only to a
    // bare `this`, so a call through an alias or a cast counts here.
    private fun KtQualifiedExpression.selectorReachesReceiver(receiver: KtExpression): Boolean {
        val selector = selectorExpression as? KtNameReferenceExpression
        val property = selector?.propertyAccess(bindingContext)?.resultingDescriptor as? PropertyDescriptor
        return if (selector != null && property != null) {
            canReachCallback(reference = selector, property = property, handle = null, context = bindingContext)
        } else {
            KtPsiUtil.deparenthesize(receiver) !is KtThisExpression
        }
    }

    private fun setterUsesReceiver(setter: PropertySetterDescriptor, isExtension: Boolean): Boolean {
        val key = setter.original to isExtension
        setterEffects[key]?.let { return it }
        // A recursive accessor can still reach the receiver.
        setterEffects[key] = true
        return setter.canUseAssignedReceiver(isExtension, bindingContext, this).also { setterEffects[key] = it }
    }

    // An immutable local only carries the original value to its reads. Null means the alias walk hit its bound.
    @Suppress("AvoidMutableCollections")
    fun terminals(expression: KtExpression): Sequence<KtExpression?> = sequence {
        val pending = ArrayDeque(listOf(expression))
        val seen = mutableSetOf<KtExpression>()
        while (pending.isNotEmpty() && seen.size < MAX_ALIASES) {
            val value = pending.removeLast().wrappedValue()
            if (!seen.add(value)) continue
            val binding = value.immutableInitializerBinding()
            val variable = binding?.let { bindingContext[BindingContext.VARIABLE, it] }
            if (binding == null || variable == null) {
                yield(value)
            } else {
                pending.addAll(binding.readsOf(variable.original))
            }
        }
        if (pending.any { it.wrappedValue() !in seen }) yield(null)
    }

    // Index each declaring scope once. Resolve only names of immutable locals that may carry an alias.
    private fun KtProperty.readsOf(variable: DeclarationDescriptor): List<KtNameReferenceExpression> {
        val scope = parent as? KtElement ?: return emptyList()
        return aliasReads.getOrPut(variable) {
            val byName = scopeReads.getOrPut(scope) {
                scope.collectDescendantsOfType<KtNameReferenceExpression>().groupBy { it.getReferencedName() }
            }
            byName[name].orEmpty().filter { it.referencedVariable(bindingContext)?.original == variable }
        }
    }
}

// A qualified extension property selects the extension receiver, even when the setter also has a dispatch receiver.
private fun PropertySetterDescriptor.canUseAssignedReceiver(
    isExtension: Boolean,
    context: BindingContext,
    uses: ReceiverValueUses,
): Boolean {
    val property = correspondingProperty.original
    val declaration = DescriptorToSourceUtils.descriptorToDeclaration(property) as? KtProperty
    val body = declaration?.setter?.bodyExpression ?: return true
    val owners = if (isExtension) setOf(property, original) else setOf(property.containingDeclaration.original)
    fun ResolvedCall<*>.usesReceiver(): Boolean =
        dispatchReceiver.receiverOwner(context) in owners || extensionReceiver.receiverOwner(context) in owners

    val receiverValues = listOfNotNull(body as? KtThisExpression) + body.collectDescendantsOfType<KtThisExpression>()
    val hasExposedValue = receiverValues.any { receiver ->
        receiver.receiverOwner(context)?.original in owners && !uses.isInDormantFunction(receiver, body) &&
            uses.exposesReceiverValue(receiver)
    }
    return hasExposedValue || body.receiverCalls(context, uses).any { it.usesReceiver() } ||
        body.setterPropertyUses(uses, context).any { it.usesReceiver() }
}

// Scalar backing fields and reference metadata do not give the setter access to a callback on the receiver.
private fun KtExpression.setterPropertyUses(uses: ReceiverValueUses, context: BindingContext) =
    (sequenceOfNotNull(this as? KtNameReferenceExpression) + collectDescendantsOfType<KtNameReferenceExpression>())
        .filterNot { uses.isInDormantFunction(it, this) }
        .mapNotNull { reference ->
            val handle = (reference.parent as? KtCallableReferenceExpression)
                ?.takeIf { it.callableReference == reference }
            val call = if (handle != null) reference.getResolvedCall(context) else reference.propertyAccess(context)
            val property = call?.resultingDescriptor as? PropertyDescriptor
            call?.takeIf {
                property != null && uses.canReachCallback(
                    reference = reference, property = property, handle = handle, context = context,
                )
            }
        }

private fun ReceiverValueUses.canReachCallback(
    reference: KtNameReferenceExpression,
    property: PropertyDescriptor,
    handle: KtCallableReferenceExpression?,
    context: BindingContext,
): Boolean {
    if (handle != null) return terminals(handle).any(::mayUse)
    val accessors = reference.usedAccessors(property.getter, property.setter, context)
    val hasCallbackUse = property.type.canCarryReflectedCallback() && (
        accessors.any { it is PropertySetterDescriptor } || terminals(reference).any(::mayUse)
        )
    return accessors.any { it.runsAccessorCode() } || hasCallbackUse
}

private fun KtExpression.immutableInitializerBinding(): KtProperty? =
    (parent as? KtProperty)?.takeIf { it.isLocal && !it.isVar && it.initializer == this }

private fun KtExpression.wrappedValue(): KtExpression = generateSequence(this) { value ->
    value.outerValueWrapper() ?: when (val enclosing = value.parent) {
        is KtBinaryExpressionWithTypeRHS -> {
            enclosing.takeIf { it.left == value }
        }
        is KtPostfixExpression -> {
            enclosing.takeIf { it.baseExpression == value && it.operationToken == KtTokens.EXCLEXCL }
        }
        else -> {
            null
        }
    }
}.lastOrNull() ?: this

private fun ResolvedCall<*>?.reflectiveMember(): String? {
    val name = ((this as? VariableAsFunctionResolvedCall)?.variableCall ?: this)?.callbackName.orEmpty()
    return name.takeIf { it.startsWith("kotlin.reflect.") }?.substringAfterLast('.')
}

// A known container can only carry callbacks through its element, key, or value types.
private fun KotlinType?.canCarryReflectedCallback(depth: Int = MAX_ALIAS_STEPS): Boolean {
    if (!canCarryCallback()) return false
    return this == null || depth == 0 || fqNameString !in CALLBACK_CONTAINERS ||
        arguments.any { it.isStarProjection || it.type.canCarryReflectedCallback(depth - 1) }
}

private val CALLBACK_CONTAINERS = setOf(
    "kotlin.Array",
    "kotlin.collections.Iterable",
    "kotlin.collections.Collection",
    "kotlin.collections.MutableCollection",
    "kotlin.collections.List",
    "kotlin.collections.MutableList",
    "kotlin.collections.Set",
    "kotlin.collections.MutableSet",
    "kotlin.collections.Map",
    "kotlin.collections.MutableMap",
    "kotlin.sequences.Sequence",
)

private fun ResolvedCall<*>?.isCollectionObservation(): Boolean {
    val descriptor = this?.resultingDescriptor as? CallableMemberDescriptor ?: return false
    val implementation = DescriptorUtils.unwrapFakeOverride(descriptor)
    return implementation.fqNameSafe.asString().startsWith("kotlin.") &&
        descriptor.matchesOrOverrides(COLLECTION_OBSERVATIONS)
}

private val COLLECTION_OBSERVATIONS = setOf(
    "kotlin.Array.size",
    "kotlin.collections.Collection.size",
    "kotlin.collections.Collection.isEmpty",
    "kotlin.collections.Map.size",
    "kotlin.collections.Map.isEmpty",
)

private val IDENTITY_TESTS = setOf(KtTokens.EQEQEQ, KtTokens.EXCLEQEQEQ)

private val REFLECTIVE_READS = setOf("call", "callBy", "get", "invoke")

private const val MAX_ALIASES = 64

internal fun KtExpression.resultParts(): List<KtExpression> = when (this) {
    is KtBlockExpression -> listOfNotNull(statements.lastOrNull())
    is KtIfExpression -> listOfNotNull(then, `else`)
    is KtWhenExpression -> entries.mapNotNull { it.expression }
    is KtTryExpression -> listOf(tryBlock) + catchClauses.mapNotNull { it.catchBody }
    is KtBinaryExpressionWithTypeRHS -> listOf(left)
    is KtBinaryExpression -> listOfNotNull(left, right).takeIf { operationToken == KtTokens.ELVIS }.orEmpty()
    is KtPostfixExpression -> listOfNotNull(baseExpression).takeIf { operationToken == KtTokens.EXCLEXCL }.orEmpty()
    else -> emptyList()
}
