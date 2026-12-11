package me.haroldmartin.detektrules

import org.jetbrains.kotlin.descriptors.DeclarationDescriptor
import org.jetbrains.kotlin.descriptors.PropertyDescriptor
import org.jetbrains.kotlin.descriptors.VariableDescriptor
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtBinaryExpressionWithTypeRHS
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtCallableReferenceExpression
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtForExpression
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtPostfixExpression
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtThisExpression
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.psi.psiUtil.parents
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.DescriptorToSourceUtils
import org.jetbrains.kotlin.resolve.calls.model.ResolvedCall
import org.jetbrains.kotlin.resolve.calls.util.getResolvedCall
import org.jetbrains.kotlin.resolve.scopes.receivers.ExpressionReceiver
import org.jetbrains.kotlin.resolve.scopes.receivers.ReceiverValue
import org.jetbrains.kotlin.types.expressions.DoubleColonLHS

// Constructing or assigning a receiver runs the entry body and its scheduled calls. Merely keeping a closure
// does not run its body. A scope block gets its receiver from this invocation, even when the block is a local val.
internal class ReceiverExecution(
    private val bindingContext: BindingContext,
    private val root: KtExpression,
    private val owners: Set<DeclarationDescriptor>,
    private val uses: ReceiverValueUses = ReceiverValueUses(bindingContext),
    private val unreadPrivateInitializer: KtExpression? = null,
) {
    private data class Entry(val body: KtExpression, val owners: Set<DeclarationDescriptor>)

    @Suppress("AvoidMutableCollections")
    private val elements = mutableMapOf<KtExpression, List<KtElement>>()

    @Suppress("AvoidMutableCollections")
    private val localWrites = mutableMapOf<KtElement, Map<DeclarationDescriptor, List<KtExpression>>>()

    private val schedules = CallbackSchedules<KtFunction>()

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

    private fun KtExpression.executionElements(): List<KtElement> = elements.getOrPut(this) {
        listOf(this) + collectDescendantsOfType<KtElement> { element ->
            element.parents.takeWhile { it != this }.none { it is KtFunction }
        }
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

        fun invokedEntries(): List<Entry> = sites.flatMap { site ->
            when (site) {
                is KtCallExpression -> {
                    site.getResolvedCall(bindingContext)?.entriesAt(site).orEmpty()
                }
                is KtForExpression -> {
                    site.loopRange?.run { sources.iteration(this).invokedBodies().mapNotNull(::entryFor) }.orEmpty()
                }
                is KtBinaryExpression -> {
                    val consumed = site.getResolvedCall(bindingContext)
                        ?.takeIf { it.consumedStreams(bindingContext).isNotEmpty() }
                        ?.entriesAt(site)
                        .orEmpty()
                    val published = site.escapingAssignmentOperand(bindingContext)?.run {
                        sources.containedFunctions(this).mapNotNull(::entryFor)
                    }.orEmpty()
                    consumed + published
                }
                is KtNameReferenceExpression -> {
                    site.forcedLazySupplier()?.let(sources::functions).orEmpty().mapNotNull(::entryFor)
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

        private fun ResolvedCall<*>.entriesAt(site: KtElement): List<Entry> {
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
            return (scheduled + retained.flatMap(sources::containedFunctions)).mapNotNull { function ->
                val receiver = bindingContext[BindingContext.FUNCTION, function]?.original
                val isBound = scope != null && tracks(scope) && function.isScopeBody()
                entryFor(function, receiver.takeIf { isBound })
            }
        }

        private fun entryFor(function: KtFunction, receiver: DeclarationDescriptor? = null): Entry? {
            val isInspectable = function !is KtNamedFunction || function.name == null || function.isLocal
            val body = function.bodyExpression?.takeIf { isInspectable && it.containingFile == root.containingFile }
            val descriptor = bindingContext[BindingContext.FUNCTION, function]?.original
            return body?.let { Entry(it, entry.owners - setOfNotNull(descriptor) + listOfNotNull(receiver)) }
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

        private fun owns(call: ResolvedCall<*>?): Boolean =
            tracks(call?.dispatchReceiver) || tracks(call?.extensionReceiver)

        private fun tracks(receiver: ReceiverValue?): Boolean =
            receiver.receiverOwner(bindingContext) in entry.owners ||
                receiver is ExpressionReceiver && tracks(receiver.expression)

        private fun tracks(expression: KtExpression): Boolean {
            val origin = expression.receiverOrigin() ?: return true
            return (origin as? KtThisExpression)?.receiverOwner(bindingContext)?.original in entry.owners
        }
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
private val LAZY_VALUE_PROPERTIES = setOf("kotlin.Lazy.value")
