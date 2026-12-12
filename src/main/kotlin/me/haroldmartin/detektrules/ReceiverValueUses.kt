package me.haroldmartin.detektrules

import org.jetbrains.kotlin.descriptors.CallableMemberDescriptor
import org.jetbrains.kotlin.descriptors.ClassConstructorDescriptor
import org.jetbrains.kotlin.descriptors.DeclarationDescriptor
import org.jetbrains.kotlin.descriptors.PropertyDescriptor
import org.jetbrains.kotlin.descriptors.PropertySetterDescriptor
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtBinaryExpressionWithTypeRHS
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtCallableReferenceExpression
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtClassLiteralExpression
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtIfExpression
import org.jetbrains.kotlin.psi.KtIsExpression
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtOperationReferenceExpression
import org.jetbrains.kotlin.psi.KtPostfixExpression
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtReferenceExpression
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
    private val unusedDeclarations = mutableMapOf<KtNamedDeclaration, Boolean>()

    @Suppress("AvoidMutableCollections")
    private val setterEffects = mutableMapOf<Pair<PropertySetterDescriptor, Boolean>, Boolean>()

    fun use(expression: KtExpression, activeElements: Set<KtElement>? = null): ReceiverUse? {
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
                parent.receiverUse(value, activeElements)
            }
            is KtBinaryExpression -> {
                ReceiverUse.RETAINED.takeUnless { parent.writtenTarget() == value }
            }
            is KtCallExpression -> {
                if (parent.calleeExpression == value) read(parent, activeElements) else ReceiverUse.RETAINED
            }
            else -> {
                ReceiverUse.RETAINED
            }
        }
    }

    fun isInDormantFunction(element: KtElement, body: KtExpression): Boolean =
        element.parents.takeWhile { it != body }.filterIsInstance<KtFunction>().any { function ->
            function.isDormantFunction()
        }

    // The origin is already being evaluated. Only intervening scopes could prevent this use from running.
    fun isInDormantCode(element: KtElement, origin: KtExpression): Boolean =
        element.parents.takeWhile { !it.isAncestor(origin, strict = false) }.any { scope ->
            when (scope) {
                is KtNamedFunction -> {
                    if (scope.name == null) scope.isDormantFunction() else scope.isLocal && scope.isUnusedDeclaration()
                }
                is KtFunction -> {
                    scope.isDormantFunction()
                }
                is KtClass -> {
                    scope.isLocal && scope.isUnusedDeclaration()
                }
                else -> {
                    false
                }
            }
        }

    // A reference outside a declaration may call it, construct it, or expose it to another caller.
    // Operator conventions call a function without naming it, so an operator counts as used.
    // A class body member, such as an inner class, can be reached through any instance of its owner, even one that
    // left the owner's block, so it is judged only through its owner.
    private fun KtNamedDeclaration.isUnusedDeclaration(): Boolean = unusedDeclarations.getOrPut(this) {
        val descriptor = bindingContext[BindingContext.DECLARATION_TO_DESCRIPTOR, this]?.original
        val scope = (parent as? KtBlockExpression)?.takeUnless { hasModifier(KtTokens.OPERATOR_KEYWORD) }
        val declaredName = name
        if (descriptor == null || scope == null || declaredName == null) {
            false
        } else {
            scope.callersNamed(declaredName, isInfix = hasModifier(KtTokens.INFIX_KEYWORD))
                .filterNot { isAncestor(it, strict = false) }
                .none { read ->
                    val target = bindingContext[BindingContext.REFERENCE_TARGET, read]
                    val declaration = (target as? ClassConstructorDescriptor)?.constructedClass ?: target
                    declaration == null || declaration.original == descriptor
                }
        }
    }

    // An infix call names its function through an operation reference rather than a name reference.
    private fun KtBlockExpression.callersNamed(name: String, isInfix: Boolean): Sequence<KtReferenceExpression> {
        val infixCalls = if (isInfix) {
            collectDescendantsOfType<KtOperationReferenceExpression> { it.getReferencedName() == name }
        } else {
            emptyList()
        }
        return referencesNamed(name).asSequence() + infixCalls.asSequence()
    }

    private fun KtFunction.isDormantFunction(): Boolean = dormantFunctions.getOrPut(this) { isDormant() }

    private fun KtFunction.isDormant(): Boolean {
        val value = valueExpression.wrappedValue()
        val isDiscarded = value is KtLambdaExpression && value.parent is KtBlockExpression && value.isObservation()
        return isDiscarded || value.immutableInitializerBinding() != null && terminals(value).all { terminal ->
            terminal != null && (terminal.isObservation() || isAncestor(terminal, strict = false))
        }
    }

    private fun KtQualifiedExpression.receiverUse(value: KtExpression, activeElements: Set<KtElement>?): ReceiverUse? {
        if (receiverExpression != value) return ReceiverUse.RETAINED
        val call = selectorExpression.getResolvedCall(bindingContext)
        val name = call.reflectiveMember()
        return if (selectorExpression is KtCallExpression) {
            when {
                name == "setter" || name == "set" -> {
                    ReceiverUse.WRITE
                }
                name == "getter" || name in REFLECTIVE_READS || call?.functionValue() != null -> {
                    read(this, activeElements)
                }
                else -> {
                    ReceiverUse.RETAINED
                }
            }
        } else {
            when (name) {
                "setter" -> handleUse(this, ReceiverUse.WRITE, activeElements)
                "getter" -> handleUse(this, ReceiverUse.READ, activeElements)
                "name" -> null
                null -> ReceiverUse.RETAINED.takeIf { selectorRunsCode(call) }
                else -> ReceiverUse.RETAINED
            }
        }
    }

    private fun handleUse(
        expression: KtExpression,
        accessor: ReceiverUse,
        activeElements: Set<KtElement>?,
    ): ReceiverUse? = terminals(expression)
        .filter { it == null || activeElements?.contains(it) != false }
        .mapNotNull { value ->
            val call = value?.let(::invocation)
            when {
                value == null -> ReceiverUse.RETAINED
                call != null -> if (accessor == ReceiverUse.WRITE) ReceiverUse.WRITE else read(call, activeElements)
                value.isObservation() -> null
                else -> ReceiverUse.RETAINED
            }
        }
        .maxOrNull()

    // A kept result that can carry a callback, such as a list of them, may be invoked later.
    private fun read(result: KtExpression, activeElements: Set<KtElement>?): ReceiverUse {
        val isCallbackCarrier = result.getType(bindingContext).canCarryReflectedCallback()
        val hasCallbackUse = isCallbackCarrier && terminals(result).any { value ->
            value == null || activeElements?.contains(value) != false && !value.isObservation()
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
            val other = if (enclosing.left == this) enclosing.right else enclosing.left
            enclosing.operationToken in IDENTITY_TESTS ||
                enclosing.operationToken in EQUALITY_TESTS &&
                KtPsiUtil.deparenthesize(other)?.let(KtPsiUtil::isNullConstant) == true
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

    fun mayUse(value: KtExpression?): Boolean = value == null || use(value) != null

    fun valueEscapes(expression: KtExpression): Boolean {
        val value = expression.wrappedValue()
        val parent = value.parent
        return when {
            parent is KtQualifiedExpression && parent.receiverExpression == value -> false
            parent is KtCallableReferenceExpression && parent.receiverExpression == value -> false
            else -> use(value) != null
        }
    }

    fun referenceEffects(
        handle: KtCallableReferenceExpression,
        property: PropertyDescriptor?,
        activeElements: Set<KtElement>?,
        unreadPrivateInitializer: KtExpression?,
    ): Boolean = terminals(handle).any { terminal ->
        terminal == null || activeElements?.contains(terminal) != false && when (use(terminal, activeElements)) {
            null -> false
            ReceiverUse.RETAINED -> !terminal.isStoredIn(unreadPrivateInitializer)
            ReceiverUse.WRITE -> property?.setter?.let {
                it.runsAccessorCode() || property.type.canCarryReflectedCallback()
            } != false
            ReceiverUse.READ -> property == null || property.getter?.runsAccessorCode() != false
            ReceiverUse.READ_CALLBACK, ReceiverUse.READ_RESULT -> true
        }
    }

    private fun KtExpression.isStoredIn(initializer: KtExpression?): Boolean {
        if (initializer == null) return false
        val storage = generateSequence(wrappedValue()) { terminal ->
            val call = terminal.argumentCall()?.first
            call?.takeIf { it.getResolvedCall(bindingContext)?.callbackName in PACKAGING_CALLS }?.wrappedValue()
        }.take(MAX_ALIAS_STEPS)
        return storage.any { it == initializer.wrappedValue() }
    }

    fun propertyEffects(
        reference: KtNameReferenceExpression,
        property: PropertyDescriptor,
        activeElements: Set<KtElement>?,
    ): Boolean {
        val accessors = reference.usedAccessors(property.getter, property.setter, bindingContext)
        return accessors.any { it.runsAccessorCode() } || property.type.canCarryReflectedCallback() && (
            accessors.any { it is PropertySetterDescriptor } ||
                terminals(reference).any { terminal ->
                    terminal == null || activeElements?.contains(terminal) != false &&
                        !terminal.isLazySupplier() && use(terminal, activeElements) != null
                }
            )
    }

    // Reading a function value to install it as the standard lazy supplier does not call it.
    // The receiver scan follows the supplier when an initializer forces Lazy.value.
    private fun KtExpression.isLazySupplier(): Boolean = argumentCall()?.let { (call, argument) ->
        call.isLazyFactory(bindingContext) && call.isLazyInitializer(argument, bindingContext)
    } == true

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
            name?.let { scope.referencesNamed(it) }.orEmpty()
                .filter { it.referencedVariable(bindingContext)?.original == variable }
        }
    }

    private fun KtElement.referencesNamed(name: String): List<KtNameReferenceExpression> = scopeReads.getOrPut(this) {
        collectDescendantsOfType<KtNameReferenceExpression>().groupBy { it.getReferencedName() }
    }[name].orEmpty()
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
    return ReceiverExecution(bindingContext = context, root = body, owners = owners, uses = uses).hasEffect()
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
private val EQUALITY_TESTS = setOf(KtTokens.EQEQ, KtTokens.EXCLEQ)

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
