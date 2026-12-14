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
import org.jetbrains.kotlin.psi.KtCatchClause
import org.jetbrains.kotlin.psi.KtClassLiteralExpression
import org.jetbrains.kotlin.psi.KtContainerNodeForControlStructureBody
import org.jetbrains.kotlin.psi.KtDeclarationWithBody
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtFunctionLiteral
import org.jetbrains.kotlin.psi.KtIfExpression
import org.jetbrains.kotlin.psi.KtIsExpression
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtPostfixExpression
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPropertyAccessor
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtReturnExpression
import org.jetbrains.kotlin.psi.KtTryExpression
import org.jetbrains.kotlin.psi.KtWhenEntry
import org.jetbrains.kotlin.psi.KtWhenExpression
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.psi.psiUtil.isAncestor
import org.jetbrains.kotlin.psi.psiUtil.parents
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.DescriptorToSourceUtils
import org.jetbrains.kotlin.resolve.DescriptorUtils
import org.jetbrains.kotlin.resolve.bindingContextUtil.getTargetFunctionDescriptor
import org.jetbrains.kotlin.resolve.calls.model.ResolvedCall
import org.jetbrains.kotlin.resolve.calls.model.VariableAsFunctionResolvedCall
import org.jetbrains.kotlin.resolve.calls.util.getResolvedCall
import org.jetbrains.kotlin.resolve.calls.util.getType
import org.jetbrains.kotlin.resolve.descriptorUtil.fqNameSafe
import org.jetbrains.kotlin.types.KotlinType

internal enum class ReceiverUse { READ, READ_CALLBACK, READ_RESULT, WRITE, RETAINED }

internal data class PropertyReferenceUse(
    val use: KtExpression?,
    val kind: ReceiverUse,
    val accessor: KtQualifiedExpression? = null,
)

internal data class OwnerReturn(val body: KtDeclarationWithBody, val use: KtExpression)

internal data class OwnerStore(val property: PropertyDescriptor, val use: KtExpression, val isInitializer: Boolean)

internal data class OwnerFlow(
    val escapes: Set<KtExpression>,
    val returns: Set<OwnerReturn>,
    val stores: Set<OwnerStore>,
) {
    val allEscapes: Set<KtExpression> get() = escapes + returns.map { it.use }
}

private sealed interface OwnerUse {
    data class Forwards(val value: KtExpression) : OwnerUse
    data class Returns(val value: OwnerReturn) : OwnerUse
    data class Stores(val value: OwnerStore) : OwnerUse
    data class Escapes(val value: KtExpression) : OwnerUse
    data object Passive : OwnerUse
}

@Suppress("TooManyFunctions")
internal class ReceiverValueUses(private val bindingContext: BindingContext) {
    @Suppress("AvoidMutableCollections")
    private val scopeReads = mutableMapOf<KtElement, Map<String, List<KtNameReferenceExpression>>>()

    @Suppress("AvoidMutableCollections")
    private val aliasReads = mutableMapOf<DeclarationDescriptor, List<KtNameReferenceExpression>>()

    @Suppress("AvoidMutableCollections")
    private val dormantFunctions = mutableMapOf<KtFunction, Boolean>()

    private val reachability = ReceiverReachability(bindingContext, this)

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

    fun isInDormantCode(element: KtElement, origin: KtExpression): Boolean = reachability.isDormant(element, origin)

    fun functionUseSites(function: KtFunction): Sequence<KtExpression?> {
        val value = function.valueExpression.wrappedValue()
        return if (value.immutableInitializerBinding() != null) {
            referenceUseSites(value).filter { it == null || !function.isAncestor(it, strict = false) }
        } else {
            sequenceOf(value).filterNot { it.isObservation() }
        }
    }

    fun referenceUseSites(reference: KtExpression): Sequence<KtExpression?> =
        terminals(reference).filter { it == null || !it.isObservation() }

    fun propertyReferenceUses(reference: KtCallableReferenceExpression): Sequence<PropertyReferenceUse> =
        referenceUseSites(reference).flatMap { terminal ->
            val accessor = (terminal?.parent as? KtQualifiedExpression)?.takeIf {
                it.receiverExpression == terminal && it.selectorExpression !is KtCallExpression
            }
            val accessorKind = when (accessor?.selectorExpression.getResolvedCall(bindingContext).reflectiveMember()) {
                GETTER_HANDLE -> ReceiverUse.READ
                SETTER_HANDLE -> ReceiverUse.WRITE
                else -> null
            }
            if (accessor != null && accessorKind != null) {
                terminals(accessor).filter { it == null || !observesOnly(it) }
                    .map { PropertyReferenceUse(it ?: accessor, accessorKind, accessor) }
            } else {
                val kind = if (terminal == null) ReceiverUse.RETAINED else use(terminal)
                listOfNotNull(kind?.let { PropertyReferenceUse(terminal, it) }).asSequence()
            }
        }

    fun observesOnly(expression: KtExpression): Boolean = expression.wrappedValue().isObservation()

    @Suppress("AvoidMutableCollections")
    fun ownerFlow(instance: KtExpression, localOwner: DeclarationDescriptor? = null): OwnerFlow {
        val pending = ArrayDeque(listOf(instance))
        val seen = mutableSetOf<KtExpression>()
        val escapes = mutableSetOf<KtExpression>()
        val returns = mutableSetOf<OwnerReturn>()
        val stores = mutableSetOf<OwnerStore>()
        while (pending.isNotEmpty() && seen.size < MAX_OWNER_VALUES) {
            val value = pending.removeFirst().takeIf(seen::add) ?: continue
            for (terminal in terminals(value)) {
                when (val use = terminal?.ownerUse(localOwner) ?: OwnerUse.Escapes(value)) {
                    is OwnerUse.Forwards -> pending.addLast(use.value)
                    is OwnerUse.Returns -> returns.add(use.value)
                    is OwnerUse.Stores -> stores.add(use.value)
                    is OwnerUse.Escapes -> escapes.add(use.value)
                    OwnerUse.Passive -> Unit
                }
            }
        }
        if (pending.any { it !in seen }) escapes.add(instance)
        return OwnerFlow(escapes, returns, stores)
    }

    private fun KtExpression.ownerUse(localOwner: DeclarationDescriptor?): OwnerUse {
        val carrier = branchResult()
        val body = returnedFrom()
        val store = localOwner?.let { selfStorage(it) }
        return when {
            carrier != null -> OwnerUse.Forwards(carrier)
            body != null -> OwnerUse.Returns(OwnerReturn(body, this))
            store != null -> OwnerUse.Stores(store)
            !isOpaqueOwnerUse() -> OwnerUse.Passive
            else -> OwnerUse.Escapes(this)
        }
    }

    private fun KtExpression.selfStorage(owner: DeclarationDescriptor): OwnerStore? = when (val storage = parent) {
        is KtProperty -> {
            val field = storage.takeIf {
                it.initializer == this && it.classBodyOwner()?.reachabilityDescriptor(bindingContext) == owner.original
            }?.reachabilityDescriptor(bindingContext) as? PropertyDescriptor
            field?.takeIf { it.getter?.runsAccessorCode() == false }?.let { OwnerStore(it, this, isInitializer = true) }
        }
        is KtBinaryExpression -> {
            storage.takeIf { it.operationToken == KtTokens.EQ && it.right == this }
                ?.ownField(owner)
                ?.let { OwnerStore(it, this, isInitializer = false) }
        }
        else -> {
            null
        }
    }

    private fun KtBinaryExpression.ownField(owner: DeclarationDescriptor): PropertyDescriptor? {
        val target = KtPsiUtil.deparenthesize(left)
        val selector = (target as? KtQualifiedExpression)?.selectorExpression ?: target
        val call = (selector as? KtNameReferenceExpression)?.propertyAccess(bindingContext)
        val property = call?.resultingDescriptor as? PropertyDescriptor
        return property?.takeIf { field ->
            field.setter?.runsAccessorCode() == false &&
                call.dispatchReceiver.receiverOwner(bindingContext) == owner.original
        }
    }

    // Only named functions and accessors have their calls recorded. An anonymous function's result is not followed,
    // so a returned owner escapes there.
    private fun KtExpression.returnedFrom(): KtDeclarationWithBody? {
        val enclosing = parent
        val body = when (enclosing) {
            is KtNamedFunction, is KtPropertyAccessor -> {
                (enclosing as? KtDeclarationWithBody)?.takeIf { it.bodyExpression == this }
            }
            is KtReturnExpression -> {
                val target = enclosing.getTargetFunctionDescriptor(bindingContext)
                target?.let(DescriptorToSourceUtils::descriptorToDeclaration) as? KtDeclarationWithBody
            }
            else -> {
                null
            }
        }
        return body?.takeIf { it is KtNamedFunction && it.name != null || it is KtPropertyAccessor }
    }

    // Calls and resolved references have their own evidence, where dispatch and the lifetime of the handle are known.
    private fun KtExpression.isOpaqueOwnerUse(): Boolean {
        val reference = (parent as? KtCallableReferenceExpression)?.takeIf { handle ->
            val target = bindingContext[BindingContext.REFERENCE_TARGET, handle.callableReference]
            handle.receiverExpression == this && target != null
        }
        val invoke = (parent as? KtCallExpression)?.takeIf { call ->
            call.calleeExpression == this && call.getResolvedCall(bindingContext) is VariableAsFunctionResolvedCall
        }
        val access = (parent as? KtQualifiedExpression)?.takeIf { it.receiverExpression == this }
        return reference == null && invoke == null && !observesOnly(this) &&
            (access == null || access.hasOpaqueSelector())
    }

    // A resolved selector has its own use site, where the operation and actual receivers are available.
    private fun KtQualifiedExpression.hasOpaqueSelector(): Boolean {
        val selector = selectorExpression as? KtCallExpression ?: return false
        return selector.getResolvedCall(bindingContext) == null
    }

    private fun KtExpression.branchResult(): KtExpression? {
        val enclosing = when (val direct = parent) {
            is KtContainerNodeForControlStructureBody, is KtWhenEntry, is KtCatchClause -> direct.parent
            else -> direct
        }
        if (enclosing is KtFunctionLiteral && enclosing.bodyExpression == this) return enclosing.forwardedResult()
        val value = enclosing as? KtExpression
        return value?.takeIf {
            this in it.resultParts() && (it !is KtBlockExpression || !observesOnly(this))
        }
    }

    private fun KtFunctionLiteral.forwardedResult(): KtExpression? {
        val call = scopeResultCall() ?: return null
        return call.takeUnless { it.getResolvedCall(bindingContext)?.hasUnitScopeResult() == true }
            ?.callValue()
    }

    private fun KtFunctionLiteral.scopeResultCall(): KtCallExpression? {
        val (call, argument) = (parent as? KtLambdaExpression)?.argumentCall() ?: return null
        return call.takeIf {
            it.returnsOnlyLambdaResult(bindingContext) && it.returnsResultOf(argument, bindingContext)
        }
    }

    private fun KtFunctionLiteral.discardsScopeResult(expression: KtExpression): Boolean =
        bodyExpression == expression &&
            scopeResultCall()?.getResolvedCall(bindingContext)?.hasUnitScopeResult() == true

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
                name == SETTER_HANDLE || name == "set" -> {
                    ReceiverUse.WRITE
                }
                name == GETTER_HANDLE || name in REFLECTIVE_READS || call?.functionValue() != null -> {
                    read(this, activeElements)
                }
                else -> {
                    ReceiverUse.RETAINED
                }
            }
        } else {
            when (name) {
                SETTER_HANDLE -> handleUse(this, ReceiverUse.WRITE, activeElements)
                GETTER_HANDLE -> handleUse(this, ReceiverUse.READ, activeElements)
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
        is KtFunctionLiteral -> {
            enclosing.discardsScopeResult(this)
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

private const val GETTER_HANDLE = "getter"
private const val SETTER_HANDLE = "setter"

private const val MAX_ALIASES = 64
private const val MAX_OWNER_VALUES = 64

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
