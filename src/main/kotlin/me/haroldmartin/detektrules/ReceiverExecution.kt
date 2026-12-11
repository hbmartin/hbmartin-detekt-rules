package me.haroldmartin.detektrules

import org.jetbrains.kotlin.descriptors.ClassConstructorDescriptor
import org.jetbrains.kotlin.descriptors.DeclarationDescriptor
import org.jetbrains.kotlin.descriptors.PropertyDescriptor
import org.jetbrains.kotlin.descriptors.VariableDescriptor
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtBinaryExpressionWithTypeRHS
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtCallableReferenceExpression
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtClassLiteralExpression
import org.jetbrains.kotlin.psi.KtConstructor
import org.jetbrains.kotlin.psi.KtDeclaration
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtForExpression
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtFunctionLiteral
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtObjectLiteralExpression
import org.jetbrains.kotlin.psi.KtPostfixExpression
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtSuperTypeCallEntry
import org.jetbrains.kotlin.psi.KtThisExpression
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.psi.psiUtil.parents
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.DescriptorToSourceUtils
import org.jetbrains.kotlin.resolve.DescriptorUtils
import org.jetbrains.kotlin.resolve.calls.model.ResolvedCall
import org.jetbrains.kotlin.resolve.calls.util.getResolvedCall
import org.jetbrains.kotlin.resolve.scopes.receivers.ExpressionReceiver
import org.jetbrains.kotlin.resolve.scopes.receivers.ReceiverValue
import org.jetbrains.kotlin.types.expressions.DoubleColonLHS

// Constructing or assigning a receiver runs the entry body and its scheduled calls. Merely keeping a closure
// does not run its body. A scope block gets its receiver from this invocation, even when the block is a local val.
// A closure the schedules do not show running is still entered unless ReceiverClosureFlow shows it stays dormant.
@Suppress("TooManyFunctions")
internal class ReceiverExecution(
    private val bindingContext: BindingContext,
    private val root: KtExpression,
    private val owners: Set<DeclarationDescriptor>,
    private val uses: ReceiverValueUses = ReceiverValueUses(bindingContext),
    private val unreadPrivateInitializer: KtExpression? = null,
) {
    private data class Entry(val body: KtElement, val owners: Set<DeclarationDescriptor>)

    @Suppress("AvoidMutableCollections")
    private val elements = mutableMapOf<KtElement, List<KtElement>>()

    @Suppress("AvoidMutableCollections")
    private val stored = mutableMapOf<KtProperty, List<KtDeclaration>>()

    @Suppress("AvoidMutableCollections")
    private val localWrites = mutableMapOf<KtElement, Map<DeclarationDescriptor, List<KtExpression>>>()

    private val schedules = CallbackSchedules<KtFunction>()
    private val flow = ReceiverClosureFlow(bindingContext, uses)
    private val construction = LocalClassConstruction(bindingContext, root.containingFile)
    private val reflection = ReflectiveConstruction(bindingContext, uses)

    @Suppress("AvoidMutableCollections")
    private val entries by lazy(LazyThreadSafetyMode.NONE) {
        val visited = mutableSetOf<Entry>()
        val pending = ArrayDeque(listOf(Entry(root, owners)))
        while (pending.isNotEmpty() && visited.size < MAX_RECEIVER_ENTRIES) {
            val entry = pending.removeLast()
            if (visited.add(entry)) pending.addAll(Scan(entry).invokedEntries())
        }
        visited.takeIf { pending.all { entry -> entry in visited } }
    }

    private val activeElements by lazy(LazyThreadSafetyMode.NONE) {
        entries.orEmpty().flatMap { it.body.executionElements() }.toSet()
    }

    fun hasEffect(): Boolean {
        val value = KtPsiUtil.deparenthesize(root)
        if (value is KtLambdaExpression || value is KtNamedFunction) return false
        return entries?.any { Scan(it).hasEffect() } != false
    }

    // Code a body runs where it is written. Functions run when called, and a local class's initialization runs when
    // an instance is constructed, so both are entered from their call sites. Object literals run in place.
    private fun KtElement.executionElements(): List<KtElement> = elements.getOrPut(this) {
        listOf(this) + collectDescendantsOfType<KtElement> { element ->
            element.parents.takeWhile { it != this }.none { it is KtFunction || it is KtClass }
        }
    }

    // Resolve retained member contents only when the read can run them. Passive aliases are common in class
    // initializers and would otherwise walk the same prefixes independently for each property.
    private fun KtElement.activeFunctionValues(owners: Set<DeclarationDescriptor>): List<KtDeclaration> {
        val local = localFunctionValues().filter { (value, _) -> flow.reach(value, root) == ClosureReach.ACTIVE }
        val stored = storedRead(owners)?.takeIf { (read, _) -> flow.reach(read, root) == ClosureReach.ACTIVE }
        return local.flatMap { (_, functions) -> functions } + stored?.let { (_, member) -> storedFunctions(member) }
            .orEmpty()
    }

    // Function values that a site creates itself, without reading another member. A local class constructor
    // reference stands for the constructor, or for the class when the constructor is implicit.
    private fun KtElement.localFunctionValues(): List<Pair<KtExpression, List<KtDeclaration>>> = when (this) {
        is KtFunctionLiteral -> {
            listOf(valueExpression to listOf(this))
        }
        is KtNamedFunction -> {
            listOfNotNull((this to listOf(this)).takeIf { name == null })
        }
        is KtObjectLiteralExpression -> {
            listOf(this to exposedMethods(bindingContext))
        }
        is KtCallExpression -> {
            listOfNotNull(localInstanceMethods()?.let { this to it })
        }
        is KtCallableReferenceExpression -> {
            val call = callableReference.getResolvedCall(bindingContext)
            val local = call?.calledFunction()?.takeIf { it.isLocal }
            val constructor = (call?.resultingDescriptor as? ClassConstructorDescriptor)?.takeIf(construction::isLocal)
            val constructed = constructor?.let(DescriptorToSourceUtils::descriptorToDeclaration) as? KtDeclaration
            listOfNotNull(local?.let { this to listOf(it) }, constructed?.let { this to listOf(it) })
        }
        else -> {
            emptyList()
        }
    }

    // A read or reference of a plain stored own member. Accessor and delegate code is checked as an effect.
    private fun KtElement.storedRead(owners: Set<DeclarationDescriptor>): Pair<KtExpression, KtProperty>? {
        val call = when (this) {
            is KtCallableReferenceExpression -> {
                callableReference.getResolvedCall(bindingContext)
            }
            is KtNameReferenceExpression -> {
                val isHandle = (parent as? KtCallableReferenceExpression)?.callableReference == this
                propertyAccess(bindingContext).takeUnless { isHandle }
            }
            else -> {
                null
            }
        }
        val property = (call?.resultingDescriptor as? PropertyDescriptor)?.original
        val declaration = property?.let(DescriptorToSourceUtils::descriptorToDeclaration) as? KtProperty
        val isPlain = declaration?.getter == null && declaration?.hasDelegate() == false &&
            declaration.containingFile == root.containingFile && call.isOwnedBy(owners)
        val read = this as? KtExpression
        return if (read == null || declaration == null || !isPlain) null else read to declaration
    }

    // The function values a member keeps from its initializer, through the members that initializer keeps in turn.
    // The worklist expands each member once and follows only reads an initializer keeps as its value.
    @Suppress("AvoidMutableCollections")
    internal fun storedFunctions(member: KtProperty): List<KtDeclaration> = stored.getOrPut(member) {
        val visited = mutableSetOf<KtProperty>()
        val pending = ArrayDeque(listOf(member))
        buildList {
            while (pending.isNotEmpty()) {
                val property = pending.removeLast()
                val initializer = property.initializer?.takeIf { visited.add(property) } ?: continue
                val elements = initializer.executionElements()
                elements.flatMap { it.localFunctionValues() }
                    .filter { (value, _) -> flow.reach(value, initializer) == ClosureReach.STORED }
                    .forEach { (_, functions) -> addAll(functions) }
                elements.mapNotNull { it.storedRead(owners) }
                    .filter { (read, _) -> flow.reach(read, initializer) == ClosureReach.STORED }
                    .forEach { (_, next) -> pending.add(next) }
            }
        }
    }

    // Code that receives a local class instance can call the methods it overrides. Direct calls follow other members.
    private fun KtCallExpression.localInstanceMethods(): List<KtFunction>? {
        val constructor = getResolvedCall(bindingContext)?.resultingDescriptor as? ClassConstructorDescriptor
        val source = constructor?.run { DescriptorToSourceUtils.descriptorToDeclaration(constructedClass) }
        val declaration = (source as? KtClass)?.takeIf { it.isLocal && it.containingFile == root.containingFile }
        val overrides = declaration?.declarations.orEmpty().filterIsInstance<KtNamedFunction>().filter {
            bindingContext[BindingContext.FUNCTION, it]?.run { overriddenDescriptors.isNotEmpty() } == true
        }
        return overrides.takeIf { it.isNotEmpty() }
    }

    @Suppress("TooManyFunctions")
    private inner class Scan(private val entry: Entry) {
        private val sources = CallbackSources(
            bindingContext = bindingContext,
            schedules = schedules,
            definitions = ::definition,
            receiverUses = uses,
        )
        private val sites get() = entry.body.executionElements()

        fun invokedEntries(): List<Entry> {
            val modeled = modeledEntries()
            val entered = modeled.map { it.body }.toSet()
            return modeled + unmodeledEntries().filter { it.body !in entered }
        }

        // The schedules skip targets they cannot resolve. A function value they do not enter still runs unless the
        // flow shows it is dropped, kept only as the stored value, or packaged by a dormant call. This gives up only
        // the precision of a schedule that proves a consumed container never runs, such as an empty sequence.
        private fun unmodeledEntries(): List<Entry> = sites.asSequence()
            .flatMap { it.activeFunctionValues(entry.owners) }
            .flatMap { entriesFor(it) }
            .toList()

        private fun modeledEntries(): List<Entry> = sites.flatMap { site ->
            when (site) {
                is KtCallExpression -> {
                    site.getResolvedCall(bindingContext)?.entriesAt(site).orEmpty()
                }
                is KtForExpression -> {
                    site.loopRange?.run { sources.iteration(this).invokedBodies().flatMap(::entriesFor) }.orEmpty()
                }
                is KtBinaryExpression -> {
                    val consumed = site.getResolvedCall(bindingContext)
                        ?.takeIf { it.consumedStreams(bindingContext).isNotEmpty() }
                        ?.entriesAt(site)
                        .orEmpty()
                    val published = site.escapingAssignmentOperand(bindingContext)?.run {
                        sources.containedFunctions(this).flatMap(::entriesFor)
                    }.orEmpty()
                    consumed + published
                }
                is KtNameReferenceExpression -> {
                    site.forcedLazySupplier()?.let(sources::functions).orEmpty().flatMap(::entriesFor)
                }
                is KtClassLiteralExpression -> {
                    construction.code(site, reflection).map { Entry(it, entry.owners) }
                }
                is KtSuperTypeCallEntry -> {
                    val constructed = site.getResolvedCall(bindingContext)?.let(construction::code).orEmpty()
                    constructed.map { Entry(it, entry.owners) }
                }
                else -> {
                    emptyList()
                }
            }
        }

        fun hasEffect(): Boolean = sites.any { site ->
            when (site) {
                is KtThisExpression -> {
                    tracks(site) && uses.valueEscapes(site)
                }
                is KtNameReferenceExpression -> {
                    site.hasNameEffect()
                }
                is KtCallableReferenceExpression -> {
                    site.hasReferenceEffect() || site.receiverCallsAt(bindingContext, uses).any { it.hasEffect() }
                }
                else -> {
                    site.receiverCallsAt(bindingContext, uses).any { it.hasEffect() }
                }
            }
        }

        // Own stable member values and local values can provide callback bodies. A member read on a different
        // instance cannot bind its stored callback's lexical this to the receiver being scanned.
        private fun definition(read: KtNameReferenceExpression): Collection<KtExpression>? {
            val variable = read.referencedVariable(bindingContext)
            val property = variable as? PropertyDescriptor
            val isOwnOrLocal = property?.dispatchReceiverParameter == null || owns(read.propertyAccess(bindingContext))
            val candidates = if (variable?.isVar == true && property == null) {
                variable.localValues()
            } else {
                listOfNotNull(read.stableInitializer(bindingContext))
            }
            return candidates.takeIf { isOwnOrLocal && it.isNotEmpty() }
        }

        // Other analyses treat Result.success as an unknown call that may keep its argument anywhere. Here it only
        // wraps the value, and ReceiverClosureFlow enters the value where the Result is unwrapped.
        private fun ResolvedCall<*>.entriesAt(site: KtElement): List<Entry> {
            if (callbackName == RESULT_SUCCESS) return emptyList()
            val scope = scopeReceiver()
            val scheduled = sources.schedule(this, site).invokedBodies()
            val retained = when {
                resultingDescriptor.isRetainingOperation && !hasLocalReceiver(bindingContext) -> {
                    sources.retainedArguments(this)
                }
                callbackTiming(bindingContext) == CallbackTiming.UNKNOWN -> {
                    callbackArguments(bindingContext)
                }
                else -> {
                    emptyList()
                }
            }
            val called = calledFunction()
            val defaults = if (resultingDescriptor is ClassConstructorDescriptor) {
                emptyList()
            } else {
                omittedDefaults(root.containingFile).map { Entry(it.expression, entry.owners - it.owner) }
            }
            val constructed = construction.code(this).map { Entry(it, entry.owners) }
            val calls = scheduled.map { it to (it != called) } +
                retained.flatMap(sources::containedFunctions).map { it to true }
            val bodies = calls.flatMap { (function, withDefaults) ->
                val descriptor = bindingContext[BindingContext.FUNCTION, function]?.original
                val isBound = scope != null && tracks(scope) && function.isScopeBody()
                entriesFor(function, descriptor.takeIf { isBound }, withDefaults = withDefaults)
            }
            return defaults + constructed + bodies
        }

        // A constructor or implicitly constructed local class runs its construction. Other targets are functions.
        private fun entriesFor(
            target: KtDeclaration,
            receiver: DeclarationDescriptor? = null,
            withDefaults: Boolean = true,
        ): List<Entry> {
            val constructor = when (target) {
                is KtConstructor<*> -> bindingContext[BindingContext.CONSTRUCTOR, target]
                is KtClass -> bindingContext[BindingContext.CLASS, target]?.unsubstitutedPrimaryConstructor
                else -> null
            } as? ClassConstructorDescriptor
            val function = (target as? KtFunction)?.takeIf { constructor == null }
            return constructor?.let { construction.code(it).map { code -> Entry(code, entry.owners) } }
                ?: function?.let { functionEntries(it, receiver, withDefaults) }.orEmpty()
        }

        // Lambdas, local functions, and members of objects and local classes. Other members are effects.
        // The call that runs a function supplies the defaults it leaves out. Without that call, as for a reference or
        // an escaped object, any default may run.
        private fun functionEntries(
            function: KtFunction,
            receiver: DeclarationDescriptor?,
            withDefaults: Boolean,
        ): List<Entry> {
            val descriptor = bindingContext[BindingContext.FUNCTION, function]?.original
            val isInspectable = descriptor != null && DescriptorUtils.isLocal(descriptor) &&
                function.containingFile == root.containingFile
            if (!isInspectable) return emptyList()
            val owners = entry.owners - descriptor + listOfNotNull(receiver)
            val defaults = descriptor.takeIf { withDefaults }?.localDefaults(root.containingFile).orEmpty()
            return listOfNotNull(function.bodyExpression?.let { Entry(it, owners) }) +
                defaults.map { Entry(it.expression, owners - it.owner) }
        }

        private fun KtFunction.isScopeBody(): Boolean = this !is KtNamedFunction || name == null

        private fun ResolvedCall<*>.scopeReceiver(): ReceiverValue? =
            extensionReceiver.takeIf { callbackName in IMPLICIT_RECEIVER_SCOPES }

        private fun ResolvedCall<*>.hasEffect(): Boolean {
            if (!owns(this)) return false
            val scope = scopeReceiver()
            val targets = if (tracks(scope)) argumentAt(0)?.let(sources::targets) else null
            return targets == null || targets.hasUnknown ||
                targets.functions.isEmpty() || targets.functions.any { !it.isScopeBody() }
        }

        private fun KtNameReferenceExpression.hasNameEffect(): Boolean {
            if ((parent as? KtCallableReferenceExpression)?.callableReference == this) return false
            val call = propertyAccess(bindingContext)
            val property = call?.resultingDescriptor as? PropertyDescriptor
            return tracks(this) && uses.valueEscapes(this) ||
                property != null && owns(call) && uses.propertyEffects(this, property, activeElements) ||
                hasUnknownLazyEffect() || receiverCallsAt(bindingContext, uses).any { it.hasEffect() }
        }

        private fun KtCallableReferenceExpression.hasReferenceEffect(): Boolean {
            val receiver = receiverExpression
            if (receiver != null && bindingContext[BindingContext.DOUBLE_COLON_LHS, receiver] is DoubleColonLHS.Type) {
                return false
            }
            val call = callableReference.getResolvedCall(bindingContext)
            return (owns(call) || receiver != null && tracks(receiver)) &&
                uses.referenceEffects(
                    handle = this,
                    property = call?.resultingDescriptor as? PropertyDescriptor,
                    activeElements = activeElements,
                    unreadPrivateInitializer = unreadPrivateInitializer,
                )
        }

        private fun KtNameReferenceExpression.forcedLazySupplier(): KtExpression? {
            val call = propertyAccess(bindingContext)?.takeIf {
                it.resultingDescriptor.matchesOrOverrides(LAZY_VALUE_PROPERTIES)
            }
            val factory = call?.expressionReceiver?.receiverOrigin()?.valueCall()
            return factory?.takeIf { it.isLazyFactory(bindingContext) }
                ?.run { valueArguments.singleOrNull { isLazyInitializer(it, bindingContext) } }
                ?.getArgumentExpression()
        }

        private fun KtNameReferenceExpression.hasUnknownLazyEffect(): Boolean {
            val supplier = KtPsiUtil.deparenthesize(forcedLazySupplier()) ?: return false
            val read = (supplier as? KtQualifiedExpression)?.selectorExpression ?: supplier
            val access = (read as? KtNameReferenceExpression)?.propertyAccess(bindingContext)
            return owns(access) && sources.targets(supplier).hasUnknown
        }

        private fun owns(call: ResolvedCall<*>?): Boolean = call.isOwnedBy(entry.owners)

        private fun tracks(receiver: ReceiverValue?): Boolean = receiver.isOwnedBy(entry.owners)

        private fun tracks(expression: KtExpression): Boolean = expression.isOwnedBy(entry.owners)
    }

    private fun ResolvedCall<*>?.isOwnedBy(owners: Set<DeclarationDescriptor>): Boolean =
        this?.dispatchReceiver.isOwnedBy(owners) || this?.extensionReceiver.isOwnedBy(owners)

    private fun ReceiverValue?.isOwnedBy(owners: Set<DeclarationDescriptor>): Boolean =
        receiverOwner(bindingContext) in owners || this is ExpressionReceiver && expression.isOwnedBy(owners)

    private fun KtExpression.isOwnedBy(owners: Set<DeclarationDescriptor>): Boolean {
        val origin = receiverOrigin() ?: return true
        return (origin as? KtThisExpression)?.receiverOwner(bindingContext)?.original in owners
    }

    // Without enclosing pseudocode, every write in a mutable local's lexical scope is a possible callable value.
    private fun VariableDescriptor.localValues(): List<KtExpression> {
        val declaration = DescriptorToSourceUtils.descriptorToDeclaration(original) as? KtProperty
        val scope = declaration?.parent as? KtElement
        val writes = scope?.let { localScope ->
            localWrites.getOrPut(localScope) {
                localScope.collectDescendantsOfType<KtBinaryExpression>().mapNotNull { assignment ->
                    val target: DeclarationDescriptor? = assignment.localBinding(bindingContext)?.original
                    val value = assignment.boundValue()
                    if (target == null || value == null) null else target to value
                }.groupBy({ (target, _) -> target }, { (_, value) -> value })
            }
        }
        return listOfNotNull(declaration?.initializer) + writes?.get(original).orEmpty()
    }

    // Only immutable local aliases represent the same receiver. Casts and non-null assertions preserve identity.
    private fun KtExpression.receiverOrigin(): KtExpression? = generateSequence(this) { expression ->
        when (val value = KtPsiUtil.deparenthesize(expression)) {
            is KtBinaryExpressionWithTypeRHS -> {
                value.left
            }
            is KtPostfixExpression -> {
                value.baseExpression.takeIf { value.operationToken == KtTokens.EXCLEXCL }
            }
            is KtNameReferenceExpression -> {
                val variable = value.referencedVariable(bindingContext)
                val declaration = variable?.let(DescriptorToSourceUtils::descriptorToDeclaration) as? KtProperty
                value.stableInitializer(bindingContext).takeIf { declaration?.isLocal == true }
            }
            else -> {
                value.takeIf { it != expression }
            }
        }
    }.take(MAX_RECEIVER_ALIASES + 1).toList().run {
        lastOrNull().takeIf { size <= MAX_RECEIVER_ALIASES }
    }
}

private const val MAX_RECEIVER_ENTRIES = 64
private const val MAX_RECEIVER_ALIASES = 64
