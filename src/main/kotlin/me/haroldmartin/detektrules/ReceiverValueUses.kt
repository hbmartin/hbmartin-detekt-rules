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
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtIfExpression
import org.jetbrains.kotlin.psi.KtIsExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtPostfixExpression
import org.jetbrains.kotlin.psi.KtProperty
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

internal class ReceiverValueUses(private val bindingContext: BindingContext) {
    @Suppress("AvoidMutableCollections")
    private val scopeReads = mutableMapOf<KtElement, Map<String, List<KtNameReferenceExpression>>>()

    @Suppress("AvoidMutableCollections")
    private val aliasReads = mutableMapOf<DeclarationDescriptor, List<KtNameReferenceExpression>>()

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

    fun isInDormantFunction(write: KtExpression, body: KtExpression): Boolean =
        write.parents.takeWhile { it != body }.filterIsInstance<KtFunction>().any { function ->
            val value = function.valueExpression.wrappedValue()
            val hasBinding = value.immutableInitializerBinding() != null
            hasBinding && terminals(value).all { terminal ->
                terminal != null && function.isAncestor(terminal, strict = false)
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
        return property != null && selector != null && !call.callbackName.startsWith("kotlin.") &&
            selector.usedAccessors(property.getter, property.setter, bindingContext).any { accessor ->
                accessor.runsAccessorCode() &&
                    (accessor !is PropertySetterDescriptor || accessor.canUseAssignedReceiver(bindingContext))
            }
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

// An extension setter's receiver belongs to its property, and a member setter's to its class. Either can be used
// through `this`, an implicit call, or an implicit property read such as `callback` in `set(value) { callback() }`.
private fun PropertySetterDescriptor.canUseAssignedReceiver(context: BindingContext): Boolean {
    val property = correspondingProperty.original
    val declaration = DescriptorToSourceUtils.descriptorToDeclaration(property) as? KtProperty
    val body = declaration?.setter?.bodyExpression ?: return true
    val memberOwner = property.containingDeclaration.original.takeIf { property.dispatchReceiverParameter != null }
    val owners = setOfNotNull(property, original, memberOwner)
    val hasReceiverReference = (listOf(body) + body.collectDescendantsOfType<KtThisExpression>())
        .filterIsInstance<KtThisExpression>()
        .any { it.receiverOwner(context)?.original in owners }
    val propertyReads = body.collectDescendantsOfType<KtNameReferenceExpression>().mapNotNull {
        it.propertyAccess(context)
    }
    return hasReceiverReference || (body.receiverCalls(context) + propertyReads).any { call ->
        listOf(call.dispatchReceiver, call.extensionReceiver).any { it.receiverOwner(context) in owners }
    }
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
