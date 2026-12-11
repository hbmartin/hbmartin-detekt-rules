@file:Suppress("TooManyFunctions")

package me.haroldmartin.detektrules

import org.jetbrains.kotlin.builtins.isBuiltinFunctionalType
import org.jetbrains.kotlin.builtins.isFunctionOrKFunctionTypeWithAnySuspendability
import org.jetbrains.kotlin.descriptors.ClassDescriptor
import org.jetbrains.kotlin.descriptors.PropertyDescriptor
import org.jetbrains.kotlin.psi.KtArrayAccessExpression
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtBreakExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtCallableReferenceExpression
import org.jetbrains.kotlin.psi.KtContinueExpression
import org.jetbrains.kotlin.psi.KtDeclarationWithBody
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtForExpression
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtFunctionLiteral
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtThisExpression
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.psi.psiUtil.isAncestor
import org.jetbrains.kotlin.psi.psiUtil.parents
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.DescriptorToSourceUtils
import org.jetbrains.kotlin.resolve.calls.model.ResolvedCall
import org.jetbrains.kotlin.resolve.calls.model.VariableAsFunctionResolvedCall
import org.jetbrains.kotlin.resolve.calls.util.getResolvedCall
import org.jetbrains.kotlin.resolve.calls.util.getType
import org.jetbrains.kotlin.resolve.descriptorUtil.fqNameSafe
import org.jetbrains.kotlin.resolve.sam.SamConstructorDescriptor
import org.jetbrains.kotlin.resolve.scopes.receivers.ExpressionReceiver
import org.jetbrains.kotlin.resolve.scopes.receivers.ImplicitReceiver
import org.jetbrains.kotlin.util.OperatorNameConventions

internal enum class CallbackTiming { DORMANT, SYNCHRONOUS, UNKNOWN }

internal fun ResolvedCall<*>.callbackTiming(context: BindingContext): CallbackTiming {
    val name = callbackName
    val count = if (name == REPEAT) repeatCount(context) else null
    val isEmptyRepeat = count != null && count <= 0
    val isPackaging = name in PACKAGING_CALLS || resultingDescriptor.original is SamConstructorDescriptor
    return when {
        isPackaging || name in DEFERRED_CALLS || isSequenceStage || isEmptyRepeat -> {
            CallbackTiming.DORMANT
        }
        hasDeclaredCallbackParameters || name in SYNCHRONOUS_CALLS -> {
            CallbackTiming.SYNCHRONOUS
        }
        else -> {
            CallbackTiming.UNKNOWN
        }
    }
}

internal fun ResolvedCall<*>.calledFunction(): KtNamedFunction? =
    DescriptorToSourceUtils.descriptorToDeclaration(resultingDescriptor.original) as? KtNamedFunction

internal fun ResolvedCall<*>.functionValue(): KtExpression? {
    val callee = (call.callElement as? KtCallExpression)?.calleeExpression
        .takeIf { this is VariableAsFunctionResolvedCall }
    val expression = (dispatchReceiver as? ExpressionReceiver)
        ?.takeIf { it.type.isFunctionOrKFunctionTypeWithAnySuspendability }
        ?.expression
    return (callee ?: expression).takeIf { resultingDescriptor.name == OperatorNameConventions.INVOKE }
}

internal fun ResolvedCall<*>.canRepeatCallback(context: BindingContext): Boolean = when (val name = callbackName) {
    REPEAT -> repeatCount(context)?.let { it > 1 } != false
    "kotlin.Array.<init>" -> true
    else -> hasDeclaredCallbackParameters && name !in SINGLE_INVOCATION_CALLS
}

private fun ResolvedCall<*>.repeatCount(context: BindingContext): Int? {
    val first = valueArgumentsByIndex?.firstOrNull()
    val argument = first?.run { arguments.singleOrNull() }
    return argument?.getArgumentExpression()?.integerValue(context)
}

internal fun ResolvedCall<*>.callbackArguments(context: BindingContext): List<KtExpression> {
    val hasDeclaredParameters = hasDeclaredCallbackParameters
    return valueArguments.flatMap { (parameter, argument) ->
        val type = parameter.original.type
        val isCallable = type.isBuiltinFunctionalType || type.fqNameString in COMPARATORS ||
            type.fqNameString?.startsWith("java.util.function.") == true
        argument.arguments.mapNotNull { it.getArgumentExpression() }
            .filter { (!hasDeclaredParameters || isCallable) && it.getType(context).canCarryCallback() }
    }
}

private val ResolvedCall<*>.hasDeclaredCallbackParameters: Boolean
    get() = callbackName.startsWith("kotlin.collections.") || callbackName.startsWith("kotlin.sequences.")

internal val ResolvedCall<*>.callbackName: String
    get() = resultingDescriptor.original.fqNameSafe.asString()

internal val ResolvedCall<*>.isSequenceStage: Boolean
    get() = callbackName.startsWith("kotlin.sequences.") && resultingDescriptor.returnType?.fqNameString == SEQUENCE

internal val ResolvedCall<*>.expressionReceiver: KtExpression?
    get() = ((extensionReceiver ?: dispatchReceiver) as? ExpressionReceiver)?.expression

internal fun ResolvedCall<*>.streamReceiver(context: BindingContext): KtExpression? {
    val implicit = (extensionReceiver ?: dispatchReceiver) as? ImplicitReceiver
    val enclosing = generateSequence(implicit?.declarationDescriptor) { descriptor ->
        val literal = DescriptorToSourceUtils.descriptorToDeclaration(descriptor) as? KtFunctionLiteral
        val scope = (literal?.parent as? KtLambdaExpression)?.argumentCall()?.run { first.getResolvedCall(context) }
        val receiver = scope?.extensionReceiver as? ImplicitReceiver
        receiver?.declarationDescriptor.takeIf { scope?.callbackName in IMPLICIT_RECEIVER_SCOPES }
    }
    return expressionReceiver ?: enclosing.firstNotNullOfOrNull { it.scopeReceiver(context) }
}

internal fun ResolvedCall<*>.destinationInput(context: BindingContext): KtExpression? = streamReceiver(context)

private const val MAX_ADDITIONAL_HOOK_ORIGINS = 256
private const val MAX_HOOK_CAPTURE_DEPTH = 256

internal val IMPLICIT_RECEIVER_SCOPES = setOf("kotlin.apply", "kotlin.run", "kotlin.runCatching")

// A missing definition model means some target is unknown. An empty reaching set can still grow as calls resolve.
@Suppress("LongParameterList", "TooManyFunctions")
internal class CallbackSources(
    private val bindingContext: BindingContext,
    private val schedules: CallbackSchedules<KtFunction>,
    collectionContents: CollectionRead = { null },
    private val hasHookOrigins: Boolean = false,
    private val hasUnknownDefinition: (KtNameReferenceExpression) -> Boolean = { false },
    // Sharing the caller's receiver uses keeps its in-progress setter guard across nested receiver scans.
    private val receiverUses: ReceiverValueUses? = null,
    private val definitions: (KtNameReferenceExpression) -> Collection<KtExpression>?,
) {
    private enum class Search { VALUE, CONTAINED, COLLECTION, COLLECTION_CONTAINED }

    private data class LookupSite(val expression: KtExpression, val search: Search, val collectionUse: KtExpression?)

    private data class Lookup(
        val expression: KtExpression,
        val search: Search,
        val propertyReads: List<KtNameReferenceExpression> = emptyList(),
        val collections: Set<KtExpression> = emptySet(),
        val collectionUse: KtExpression? = null,
        val uncertainOwners: Set<ClassDescriptor>? = null,
    ) {
        val site get() = LookupSite(expression, search, collectionUse)
    }

    private data class LookupStep(
        val next: List<Lookup> = emptyList(),
        val target: CallbackTarget? = null,
        val hasUnknown: Boolean = false,
    )

    private val sequences = SequenceCallbacks(
        context = bindingContext,
        schedules = schedules,
        functions = { targets(it) },
        inputs = { it.sourceInputs(Search.VALUE).orEmpty() },
        collectionContents = collectionContents,
        hasElementOrigins = hasHookOrigins,
    )

    @Suppress("AvoidMutableCollections")
    private val readingDestinations = mutableSetOf<KtExpression>()

    @Suppress("AvoidMutableCollections")
    private val readingSelections = mutableSetOf<KtExpression>()
    private val mapUses by lazy(LazyThreadSafetyMode.NONE) { receiverUses ?: ReceiverValueUses(bindingContext) }

    fun functions(expression: KtExpression?): Set<KtFunction> =
        expression?.let { find(it, Search.VALUE).functions }.orEmpty()

    fun containedFunctions(expression: KtExpression?): Set<KtFunction> =
        expression?.let { find(it, Search.CONTAINED).functions }.orEmpty()

    fun collectedValues(call: ResolvedCall<*>): MaterializedSequenceValues? {
        val receiver = call.streamReceiver(bindingContext) ?: return null
        val use = call.call.callElement as? KtExpression ?: receiver
        return when {
            call.callbackName in COLLECTION_DESTINATIONS -> {
                destinationResult(call, use)
            }
            call.callbackName in MATERIALIZING_TERMINALS -> {
                sequences.collectedValues(receiver, call.takeLimit(bindingContext), use)
            }
            call.isEagerSequenceConcatenation -> {
                sequences.collectedValues(use, null, use)
            }
            else -> {
                null
            }
        }
    }

    private fun destinationResult(call: ResolvedCall<*>, use: KtExpression): MaterializedSequenceValues {
        if (!readingDestinations.add(use)) return sequences.cutOffMaterialization()
        return try {
            val before = call.destination()?.let { collectionValues(it, use) }
            val added = destinationValues(call, use)
            if (before == null) added else before.followedBy(added)
        } finally {
            readingDestinations.remove(use)
        }
    }

    fun destinationValues(call: ResolvedCall<*>, use: KtExpression): MaterializedSequenceValues =
        sequences.destinationValues(call, use)

    // A materializing call has already consumed its input. Aliases read its outputs without replaying its stages.
    fun collectionValues(expression: KtExpression, use: KtExpression = expression): MaterializedSequenceValues {
        val point = KtPsiUtil.deparenthesize(use)
        val values = collectionRoots(expression).map { leaf ->
            val call = leaf.getResolvedCall(bindingContext)
            val isResultRead = leaf == point || leaf == (point as? KtQualifiedExpression)?.selectorExpression
            val isAliasRead = call?.callbackName in MUTABLE_COLLECTION_COPIES ||
                call?.callbackName in COLLECTION_DESTINATIONS && !isResultRead
            call?.takeUnless { isAliasRead }?.let(::collectedValues) ?: sequences.collectedValues(leaf, null, use)
        }
        return MaterializedSequenceValues(
            expressions = values.flatMap { it.expressions }.toSet(),
            hasUnresolvedInput = values.any { it.hasUnresolvedInput },
            ordered = values.firstOrNull()?.ordered?.takeIf { order -> values.all { it.ordered == order } },
            hasUnknownOutput = values.any { it.hasUnknownOutput },
            nestedExpressions = values.flatMap { it.nestedExpressions }.toSet(),
            origins = values.fold(SequenceOrigins.EMPTY) { accumulated, value -> accumulated + value.recordedOrigins },
        )
    }

    fun retainedCopyElements(expression: KtExpression): Set<KtExpression>? {
        val roots = collectionRoots(expression)
        if (roots.any { it.getResolvedCall(bindingContext)?.callbackName !in MUTABLE_COLLECTION_COPIES }) return null
        val values = roots.map { sequences.publishedValues(it, expression) }
        val hasMissingOrigin = values.any { it.hasUnrecordedOrigin }
        return values.flatMap(MaterializedSequenceValues::retainedInputs).toSet().takeUnless { hasMissingOrigin }
    }

    private fun collectionRoots(expression: KtExpression): List<KtExpression> {
        val visited = buildSet<KtExpression> {
            val found = this
            val walk = DeepRecursiveFunction<KtExpression, Unit> { input ->
                val value = KtPsiUtil.deparenthesize(input) ?: input
                if (found.add(value)) {
                    val sources = value.collectionAliases()
                    sources.forEach { callRecursive(it) }
                }
            }
            walk(expression)
        }
        return visited.filter { it.collectionAliases().isEmpty() }.ifEmpty { listOf(expression) }
    }

    private fun KtExpression.collectionAliases(): Collection<KtExpression> = when (this) {
        is KtNameReferenceExpression -> definitions(this).orEmpty()
        is KtQualifiedExpression -> listOfNotNull(selectorExpression)
        else -> emptyList()
    }

    fun retainedArguments(call: ResolvedCall<*>): List<KtExpression> = call.arguments().flatMap { argument ->
        when {
            argument in call.eagerSequenceArguments() && call.retainsSequenceOperand() -> {
                val use = call.call.callElement as? KtExpression ?: argument
                collectionValues(argument, use).retainedInputs().toList()
            }
            argument in call.eagerSequenceArguments() -> {
                emptyList()
            }
            call.callbackName == "kotlin.collections.getOrPut" &&
                argument in call.callbackArguments(bindingContext) -> {
                targets(argument).functions.filterIsInstance<KtDeclarationWithBody>()
                    .flatMap { it.resultExpressions(bindingContext) }
            }
            else -> {
                listOf(argument)
            }
        }
    }

    fun schedule(
        call: ResolvedCall<*>,
        element: KtElement,
        ignoredArguments: Set<KtExpression> = emptySet(),
    ): CallbackSchedule<KtFunction> {
        val range = call.loopConsumption(element, bindingContext)
        val stages = if (range != null) {
            sequences.consume(range, CallbackSchedule.Skip, range.loopIteration())
        } else {
            terminalSchedule(call, element as? KtExpression, call.argumentTargets(ignoredArguments))
        }
        return schedules.chain(directSchedule(call), stages)
    }

    private fun terminalSchedule(
        call: ResolvedCall<*>,
        use: KtExpression?,
        callbacks: CallbackTargets,
    ): SequenceSchedule {
        val consumed = call.consumedStreams(bindingContext)
        val input = consumed.singleOrNull()
        val name = call.callbackName
        val hasArguments = call.resultingDescriptor.valueParameters.isNotEmpty()
        val mode = call.streamIteration()
        return when {
            input != null && name in SEARCH_TERMINALS && hasArguments -> {
                sequences.consumeUntilMatch(input, callbacks, use ?: input)
            }
            input != null && name in PER_ELEMENT_TERMINALS -> {
                perElementSchedule(call = call, input = input, callbacks = callbacks, use = use ?: input)
            }
            else -> {
                val limit = if (name in FIRST_ELEMENT_TERMINALS && !hasArguments) 1 else call.takeLimit(bindingContext)
                val upstream = consumed.map { source ->
                    sequences.consume(
                        expression = source,
                        action = CallbackSchedule.Skip,
                        mode = mode,
                        take = limit,
                        use = use ?: source,
                    )
                }
                val body = callbacks.schedule(schedules, bindingContext)
                val arguments = argumentSchedule(call, body)
                schedules.chain(upstream.reduceOrNull(schedules::chain) ?: CallbackSchedule.Skip, arguments)
            }
        }
    }

    private fun perElementSchedule(
        call: ResolvedCall<*>,
        input: KtExpression,
        callbacks: CallbackTargets,
        use: KtExpression,
    ): SequenceSchedule {
        val slot = call.callbackName.substringAfterLast('.').elementSlot()
        val body = callbacks.schedule(schedules, bindingContext, slot)
        val initial = call.argumentAt(0).takeIf { call.callbackName in SEEDED_FOLD_TERMINALS }
        return if (initial == null) {
            sequences.consume(expression = input, action = body, mode = call.streamIteration(), use = use)
        } else {
            val seed = callbacks.foldSeed(initial, slot - 1, bindingContext)
            sequences.consumeFold(expression = input, action = body, seed = seed, use = use)
        }
    }

    private fun argumentSchedule(
        call: ResolvedCall<*>,
        body: CallbackSchedule<KtFunction>,
    ): CallbackSchedule<KtFunction> {
        if (call.callbackName in EXACT_SCOPE_CALLS) return body
        val optional = schedules.choice(listOf(CallbackSchedule.Skip, body))
        return if (call.canRepeatCallback(bindingContext)) schedules.repeat(optional) else optional
    }

    fun iteration(range: KtExpression): CallbackSchedule<KtFunction> =
        if (bindingContext[BindingContext.LOOP_RANGE_NEXT_RESOLVED_CALL, range] != null) {
            sequences.consume(range, CallbackSchedule.Skip, range.loopIteration())
        } else {
            CallbackSchedule.Skip
        }

    private fun directSchedule(call: ResolvedCall<*>): CallbackSchedule<KtFunction> {
        val named = call.calledFunction()
        val callee = call.functionValue()
        return if (named != null) {
            schedules.invoke(named)
        } else {
            callee?.let { targets(it).schedule(schedules, bindingContext) } ?: CallbackSchedule.Skip
        }
    }

    private fun ResolvedCall<*>.argumentTargets(ignored: Set<KtExpression>): CallbackTargets =
        if (callbackTiming(bindingContext) == CallbackTiming.DORMANT) {
            UNKNOWN_TARGET
        } else {
            callbackArguments(bindingContext).filterNot { it in ignored }.map { targets(it) }.combined()
        }

    internal fun targets(expression: KtExpression): CallbackTargets = find(expression, Search.VALUE)

    // Each lookup is visited once for free. Only alternate paths to the same lookup spend the origin budget.
    private fun find(expression: KtExpression, search: Search): CallbackTargets {
        val start = Lookup(KtPsiUtil.deparenthesize(expression) ?: expression, search)
        val targets = walk(start)
        return CallbackTargets(targets.filterNotNull().toSet(), null in targets)
    }

    @Suppress("AvoidMutableCollections")
    private fun walk(start: Lookup): Set<CallbackTarget?> = buildSet {
        val budget = LookupBudget()
        val visited = mutableSetOf<Lookup>()
        val active = mutableSetOf<Lookup>()
        val found = this
        val visit = DeepRecursiveFunction<Lookup, Unit> { incoming ->
            val lookup = budget.normalize(incoming)
            when {
                lookup in active -> {
                    // Revisiting an exact lookup adds nothing new. A widened summary has dropped the collection
                    // history that would otherwise cut the cycle, so its revisit may stand for unseen values.
                    if (lookup.uncertainOwners != null) found.add(null)
                }
                visited.add(lookup) -> {
                    active.add(lookup)
                    val step = lookup.step()
                    step.target?.let(found::add)
                    if (step.hasUnknown) found.add(null)
                    step.next.forEach { callRecursive(it) }
                    active.remove(lookup)
                }
            }
        }
        visit(start)
    }

    // Unresolved definitions and cycle cutoffs contribute a possible unknown callback alongside known exits.
    private fun Lookup.step(): LookupStep {
        val step = followProperty()?.advance() ?: return LookupStep(hasUnknown = true)
        val read = expression as? KtNameReferenceExpression
        return if (read != null && hasUnknownDefinition(read)) step.copy(hasUnknown = true) else step
    }

    @Suppress("AvoidMutableCollections")
    private inner class LookupBudget {
        private val exact = mutableMapOf<LookupSite, MutableSet<Lookup>>()
        private val widened = mutableMapOf<LookupSite, Lookup>()

        @Suppress("AvoidVarsExceptWithDelegate")
        private var additionalOrigins = 0

        fun normalize(lookup: Lookup): Lookup {
            if (!hasHookOrigins) return lookup
            val site = lookup.site
            val previous = widened[site]
            val paths = exact[site]
            return when {
                previous != null -> {
                    previous.mergeOrigins(lookup).also { widened[site] = it }
                }
                lookup.uncertainOwners != null || paths != null && needsWidening(lookup, paths) -> {
                    val seed = lookup.copy(collections = emptySet(), uncertainOwners = lookup.uncertainOwners.orEmpty())
                    paths.orEmpty().fold(seed) { summary, path -> summary.mergeOrigins(path) }
                        .also { widened[site] = it }
                }
                else -> {
                    recordExact(site, lookup, paths)
                    lookup
                }
            }
        }

        private fun needsWidening(lookup: Lookup, paths: Set<Lookup>): Boolean =
            additionalOrigins >= MAX_ADDITIONAL_HOOK_ORIGINS && lookup !in paths

        private fun recordExact(site: LookupSite, lookup: Lookup, paths: MutableSet<Lookup>?) {
            if (paths == null) {
                exact[site] = mutableSetOf(lookup)
            } else if (paths.add(lookup)) {
                additionalOrigins++
            }
        }
    }

    // A summary follows the common capture prefix. Only owners of discarded reads become uncertain.
    // Collection history is dropped in both the key and transition. Active visits detect summary cycles.
    private fun Lookup.mergeOrigins(other: Lookup): Lookup {
        val common = propertyReads.zip(other.propertyReads).takeWhile { (left, right) -> left == right }.size
        val differing = propertyReads.drop(common) + other.propertyReads.drop(common)
        val owners = differing.mapNotNull { it.memberInitializerOwner(bindingContext)?.original }
        val uncertain = uncertainOwners.orEmpty() + other.uncertainOwners.orEmpty() + owners
        return copy(propertyReads = propertyReads.take(common)).withWidenedOwners(uncertain)
    }

    // Trailing captures of uncertain owners cannot refine the result or influence a later preserved capture.
    private fun Lookup.withWidenedOwners(owners: Set<ClassDescriptor>): Lookup {
        val last = propertyReads.lastOrNull()?.memberInitializerOwner(bindingContext)?.original
        val retained = if (last in owners) {
            propertyReads.dropLastWhile { it.memberInitializerOwner(bindingContext)?.original in owners }
        } else {
            propertyReads
        }
        return copy(propertyReads = retained, collections = emptySet(), uncertainOwners = owners)
    }

    private fun Lookup.followProperty(): Lookup? {
        val read = expression.takeIf { hasHookOrigins } as? KtNameReferenceExpression
        val property = read?.referencedVariable(bindingContext) as? PropertyDescriptor
        return when {
            read == null || property?.dispatchReceiverParameter == null -> {
                this
            }
            uncertainOwners != null -> {
                widenCapture(read)
            }
            read in propertyReads -> {
                null
            }
            read.usesCapturedReceiver(propertyReads.lastOrNull()) -> {
                this
            }
            propertyReads.size >= MAX_HOOK_CAPTURE_DEPTH -> {
                widenCapture(read)
            }
            else -> {
                copy(propertyReads = propertyReads + read)
            }
        }
    }

    // Distinct sites do not spend the alternate-origin budget, so cap their retained capture history separately.
    private fun Lookup.widenCapture(read: KtNameReferenceExpression): Lookup {
        val owner = read.memberInitializerOwner(bindingContext)?.original
        val owners = uncertainOwners.orEmpty()
        return if (uncertainOwners != null && (owner == null || owner in owners)) {
            this
        } else {
            withWidenedOwners(owners + listOfNotNull(owner))
        }
    }

    // Reading another property on the same lexical this keeps the capture already recorded for that class.
    private fun KtNameReferenceExpression.usesCapturedReceiver(previous: KtNameReferenceExpression?): Boolean {
        val owner = previous?.memberInitializerOwner(bindingContext)?.original ?: return false
        val dispatch = propertyAccess(bindingContext)?.dispatchReceiver
        val lexicalOwner = when (dispatch) {
            is ImplicitReceiver -> {
                dispatch.declarationDescriptor
            }
            is ExpressionReceiver -> {
                val self = KtPsiUtil.deparenthesize(dispatch.expression) as? KtThisExpression
                self?.let { bindingContext[BindingContext.THIS_REFERENCE_TARGET, it.instanceReference] }
                    ?.containingDeclaration
            }
            else -> {
                null
            }
        }
        return lexicalOwner?.original == owner && memberInitializerOwner(bindingContext)?.original == owner
    }

    private fun Lookup.advance(): LookupStep {
        if (search == Search.COLLECTION || search == Search.COLLECTION_CONTAINED) return collectionMembers()
        val collection = (expression as? KtNameReferenceExpression)?.iteratedCollection(bindingContext)
        return when {
            collection == null -> {
                valueStep()
            }
            collection in collections -> {
                LookupStep(hasUnknown = true)
            }
            else -> {
                val nested = if (uncertainOwners == null) copy(collections = collections + collection) else this
                if (hasHookOrigins) {
                    val mode = if (search == Search.CONTAINED) Search.COLLECTION_CONTAINED else Search.COLLECTION
                    val member = nested.copy(search = mode, collectionUse = collection)
                    LookupStep(next = listOf(member.withExpression(collection)))
                } else {
                    nested.expandElements(collectionValues(collection))
                }
            }
        }
    }

    private fun Lookup.valueStep(): LookupStep {
        val function = expression.callbackFunction(bindingContext)
        if (function != null) return LookupStep(target = CallbackTarget(function, origin()))
        val materialized = expression.selectedMapValues() ?: expression.selectedCollectionValues()
            ?: expression.takeIf { search == Search.CONTAINED }?.retainedCollectionValues()
        return if (materialized != null) {
            expandElements(materialized, excluding = expression)
        } else {
            val inputs = expression.sourceInputs(search)
            LookupStep(next = inputs.orEmpty().map { withExpression(it) }, hasUnknown = inputs == null)
        }
    }

    private fun KtExpression.selectedMapValues(): MaterializedSequenceValues? {
        val access = selectionCall()?.takeIf { it.resultingDescriptor.matchesOrOverrides(CALLBACK_MAP_GET) }
            ?: return null
        val key = access.argumentAt(0)?.constantMapKey()
        val entries = key?.let { access.expressionReceiver?.literalMapEntries() }
        return entries?.let {
            val value = entries.lastOrNull { entry -> entry.first == key }?.second
            MaterializedSequenceValues(
                expressions = setOfNotNull(value),
                hasUnresolvedInput = false,
                ordered = listOfNotNull(value),
            )
        }
    }

    // A literal read-only map provides precise keys while all aliases are used only for reads.
    private fun KtExpression.literalMapEntries(): List<Pair<MapKey, KtExpression>>? {
        val receiver = stableOrigin(bindingContext)
        val call = receiver.valueCall()?.takeIf { it.valueArguments.all { arg -> arg.getSpreadElement() == null } }
            ?.getResolvedCall(bindingContext)
            ?.takeIf { it.callbackName == "kotlin.collections.mapOf" }
            ?: return null
        val isReadOnly = mapUses.terminals(receiver).all { value ->
            value != null && (value.isMapLookupReceiver() || mapUses.use(value) == null)
        }
        val entries = call.arguments().map { it.constantMapEntry() }
        return entries.filterNotNull().takeIf { isReadOnly && it.size == entries.size }
    }

    private fun KtExpression.constantMapEntry(): Pair<MapKey, KtExpression>? {
        val pair = pairOperands(bindingContext).orEmpty()
        val key = pair.getOrNull(0)?.constantMapKey() ?: return null
        return pair.getOrNull(1)?.let { key to it }
    }

    private fun KtExpression.isMapLookupReceiver(): Boolean {
        val access = when (val enclosing = parent) {
            is KtArrayAccessExpression -> enclosing.takeIf { it.arrayExpression == this }
            is KtQualifiedExpression -> enclosing.selectorExpression.takeIf { enclosing.receiverExpression == this }
            else -> null
        }
        return access?.selectionCall()?.resultingDescriptor?.matchesOrOverrides(CALLBACK_MAP_GET) == true
    }

    private data class MapKey(val value: Any?)

    private fun KtExpression.constantMapKey(): MapKey? {
        val expression = KtPsiUtil.deparenthesize(this) ?: this
        val type = expression.getType(bindingContext) ?: return null
        return bindingContext[BindingContext.COMPILE_TIME_VALUE, expression]?.let { MapKey(it.getValue(type)) }
    }

    // Reuse the collection summary at the selector's use site, including materializations and local writes.
    private fun KtExpression.selectedCollectionValues(): MaterializedSequenceValues? {
        val selection = collectionSelection()?.takeIf { getType(bindingContext).canCarryCallback() } ?: return null
        return if (readingSelections.add(this)) {
            try {
                val values = if (selection.isSequenceFirst) {
                    sequences.collectedValues(selection.receiver, 1, this)
                } else {
                    collectionValues(selection.receiver, this)
                }
                values.select(selection)
            } finally {
                readingSelections.remove(this)
            }
        } else {
            null
        }
    }

    private fun MaterializedSequenceValues.select(selection: CollectionSelection): MaterializedSequenceValues {
        val positions = ordered.takeUnless { hasUnknownElements }
        val position = selection.position
        return when {
            selection.isSingle && positions != null && positions.size != 1 -> {
                MaterializedSequenceValues(emptySet(), hasUnresolvedInput = false, ordered = emptyList())
            }
            positions == null || position == null -> {
                this
            }
            else -> {
                val element = positions.getOrNull(if (selection.isFromEnd) positions.lastIndex else position)
                MaterializedSequenceValues(
                    expressions = setOfNotNull(element),
                    hasUnresolvedInput = false,
                    ordered = listOfNotNull(element),
                    origins = SequenceOrigins(receiverReads = origins.receiverReads.filterKeys { it == element }),
                )
            }
        }
    }

    private data class CollectionSelection(
        val receiver: KtExpression,
        val position: Int?,
        val isFromEnd: Boolean = false,
        val isSequenceFirst: Boolean = false,
        val isSingle: Boolean = false,
    )

    private fun KtExpression.selectionCall(): ResolvedCall<*>? = when (this) {
        is KtArrayAccessExpression -> bindingContext[BindingContext.INDEXED_LVALUE_GET, this]
            ?: getResolvedCall(bindingContext)
        is KtCallExpression -> getResolvedCall(bindingContext)
        else -> null
    }

    private fun KtExpression.collectionSelection(): CollectionSelection? {
        val call = selectionCall() ?: return null
        return call.expressionReceiver?.let { call.collectionSelectionFor(it) }
    }

    private fun ResolvedCall<*>.collectionSelectionFor(receiver: KtExpression): CollectionSelection? = when {
        resultingDescriptor.matchesOrOverrides(POSITIONAL_GETS) || callbackName in INDEXED_SELECTORS -> {
            CollectionSelection(receiver, argumentAt(0)?.integerValue(bindingContext))
        }
        callbackName in FIRST_SEQUENCE_SELECTORS && arguments().isEmpty() -> {
            CollectionSelection(receiver, 0, isSequenceFirst = true)
        }
        callbackName in SINGLE_ELEMENT_SELECTORS && arguments().isEmpty() -> {
            CollectionSelection(receiver, 0, isSingle = true)
        }
        callbackName in RANDOM_ELEMENT_SELECTORS -> {
            CollectionSelection(receiver, null)
        }
        callbackName in FIRST_SELECTORS -> {
            CollectionSelection(receiver, 0.takeIf { arguments().isEmpty() || hasTruePredicate() })
        }
        callbackName in LAST_SELECTORS -> {
            CollectionSelection(receiver, 0.takeIf { arguments().isEmpty() || hasTruePredicate() }, isFromEnd = true)
        }
        else -> {
            null
        }
    }

    private fun ResolvedCall<*>.hasTruePredicate(): Boolean {
        val predicate = argumentAt(0)?.run { stableOrigin(bindingContext).callbackFunction(bindingContext) }
        val returned = predicate?.run { resultExpressions(bindingContext).singleOrNull() }
        val result = returned?.run { resultParts().singleOrNull() ?: this }
        val type = result?.getType(bindingContext)
        return result != null && type != null &&
            bindingContext[BindingContext.COMPILE_TIME_VALUE, result]?.getValue(type) == true
    }

    private fun Lookup.collectionMembers(): LookupStep {
        val aliases = expression.collectionAliases().ifEmpty {
            expression.takeUnless { it is KtCallExpression }
                ?.callbackInputs(isContained = false, bindingContext)
                .orEmpty()
        }
        return if (aliases.isEmpty()) {
            expandElements(collectionValues(expression, collectionUse ?: expression))
        } else {
            LookupStep(next = aliases.map { withExpression(it) })
        }
    }

    private fun Lookup.expandElements(
        values: MaterializedSequenceValues,
        excluding: KtExpression? = null,
    ): LookupStep {
        val isContained = search == Search.CONTAINED || search == Search.COLLECTION_CONTAINED
        val nested = copy(search = if (isContained) Search.CONTAINED else Search.VALUE, collectionUse = null)
        val elements = if (isContained) {
            values.retainedInputs()
        } else {
            values.expressions + values.origins.unresolvedInputs
        }
        return LookupStep(
            next = elements.filter { it != excluding }.flatMap { value ->
                val reads = values.origins.receiverReads[value] ?: setOf(null)
                reads.mapNotNull { read ->
                    val captured = if (read == null || nested.propertyReads.lastOrNull() == read) {
                        nested
                    } else {
                        nested.withExpression(read).followProperty()
                    }
                    captured?.withExpression(value)
                }
            },
            hasUnknown = values.hasUnknownElements,
        )
    }

    private fun Lookup.origin(): CallbackOrigin? {
        val reference = expression as? KtCallableReferenceExpression
        val unknownReceivers = uncertainOwners.orEmpty()
        return CallbackOrigin(reference, propertyReads, unknownReceivers)
            .takeIf { reference != null || propertyReads.isNotEmpty() || unknownReceivers.isNotEmpty() }
    }

    private fun Lookup.withExpression(value: KtExpression): Lookup =
        copy(expression = KtPsiUtil.deparenthesize(value) ?: value)

    private fun KtExpression.retainedCollectionValues(): MaterializedSequenceValues? =
        if (this is KtNameReferenceExpression && readsLiveCollection()) {
            collectionValues(this)
        } else {
            valueResolvedCall()?.let(::collectedValues)
        }

    private fun KtExpression.sourceInputs(search: Search): Collection<KtExpression>? =
        if (this is KtNameReferenceExpression) {
            definitions(this)
        } else {
            val isContained = search == Search.CONTAINED
            valueResolvedCall()?.let { localCallOutputs(it, isContained) }
                ?: callbackInputs(isContained, bindingContext).takeIf { it.isNotEmpty() }
        }

    private fun KtExpression.valueResolvedCall(): ResolvedCall<*>? =
        takeIf { it is KtCallExpression || it is KtBinaryExpression }?.getResolvedCall(bindingContext)

    private fun KtExpression.readsLiveCollection(): Boolean {
        val type = getType(bindingContext)
        return type?.isOrExtendsAnyOf(MUTABLE_COLLECTION_TYPES) == true ||
            type?.isOrExtendsAnyOf(COLLECTION_RESULT_TYPES) == true && collectionRoots(this).all {
                it.getResolvedCall(bindingContext)?.callbackName in MUTABLE_COLLECTION_COPIES
            }
    }

    private fun localCallOutputs(call: ResolvedCall<*>, isContained: Boolean): Collection<KtExpression>? {
        val hasModeledReturn = isContained ||
            call.resultingDescriptor.returnType?.isOrExtendsAnyOf(COLLECTION_RESULT_TYPES) == true
        return call.calledFunction()?.takeIf { it.isLocal && hasModeledReturn }?.resultExpressions(bindingContext)
    }
}

internal fun MaterializedSequenceValues.retainedInputs(): Set<KtExpression> =
    containedExpressions + origins.unresolvedInputs + origins.unresolvedMembers

private fun MaterializedSequenceValues.followedBy(next: MaterializedSequenceValues): MaterializedSequenceValues {
    val first = ordered
    val second = next.ordered
    return MaterializedSequenceValues(
        expressions = expressions + next.expressions,
        hasUnresolvedInput = hasUnresolvedInput || next.hasUnresolvedInput,
        ordered = if (first != null && second != null) first + second else null,
        hasUnknownOutput = hasUnknownOutput || next.hasUnknownOutput,
        nestedExpressions = nestedExpressions + next.nestedExpressions,
        origins = recordedOrigins + next.recordedOrigins,
    )
}

private fun ResolvedCall<*>.retainsSequenceOperand(): Boolean = callbackName in SEQUENCE_STORING_CALLS

private val CALLBACK_MAP_GET = setOf("kotlin.collections.Map.get")
private const val FIRST = "first"
private const val FIRST_OR_NULL = "firstOrNull"
private val FIRST_SEQUENCE_SELECTORS = sequenceNames(FIRST, FIRST_OR_NULL)
private val SINGLE_ELEMENT_SELECTORS = collectionNames("single", "singleOrNull")
private val RANDOM_ELEMENT_SELECTORS = collectionNames("random", "randomOrNull")
private val POSITIONAL_GETS = setOf("kotlin.collections.List.get", "kotlin.Array.get")
private val INDEXED_SELECTORS = collectionNames("elementAt", "elementAtOrNull", "getOrNull")
private val FIRST_COLLECTION_TERMINALS = collectionNames(FIRST, FIRST_OR_NULL)
private val FIRST_SELECTORS = FIRST_COLLECTION_TERMINALS + collectionNames("find")
private val LAST_SELECTORS = collectionNames("last", "lastOrNull", "findLast")

private val SEQUENCE_STORING_CALLS = setOf(
    "kotlin.collections.addAll",
    "kotlin.collections.plus",
    "kotlin.collections.plusAssign",
    "kotlin.collections.putAll",
)

internal fun ResolvedCall<*>.consumesStream(element: KtElement, context: BindingContext): Boolean =
    loopConsumption(element, context) != null || consumedStreams(context).isNotEmpty()

private fun KtExpression.loopIteration(): StreamIteration {
    val loop = parents.filterIsInstance<KtForExpression>().firstOrNull { it.loopRange == this }
    val body = loop?.body
    val last = (body as? KtBlockExpression)?.run { statements.lastOrNull() } ?: body
    val finalBreak = last as? KtBreakExpression
    val hasBackEdge = finalBreak == null || finalBreak.getTargetLabel() != null ||
        body?.collectDescendantsOfType<KtContinueExpression>().orEmpty().isNotEmpty()
    return if (hasBackEdge) StreamIteration.LOOP else StreamIteration.SINGLE
}

private fun ResolvedCall<*>.loopConsumption(element: KtElement, context: BindingContext): KtExpression? {
    val loop = element.takeIf { resultingDescriptor.matchesOrOverrides(ITERATOR_NEXT) }
        ?.run { parents.filterIsInstance<KtForExpression>().firstOrNull() }
    return loop?.loopRange?.takeIf { context[BindingContext.LOOP_RANGE_NEXT_RESOLVED_CALL, it] == this }
}

internal fun KtCallExpression.hasEmptyDestinationInput(value: KtExpression, flow: MutableValueFlow): Boolean {
    val call = getResolvedCall(flow.bindingContext)
    val target = call?.destination()
    return target != null && !target.isAncestor(value, strict = false) &&
        flow.callbackSources.destinationValues(call, this).ordered?.isEmpty() == true
}

internal fun ResolvedCall<*>.argumentAt(index: Int): KtExpression? =
    valueArgumentsByIndex?.getOrNull(index)?.arguments?.singleOrNull()?.getArgumentExpression()

internal fun ResolvedCall<*>.destination(): KtExpression? =
    argumentAt(0).takeIf { callbackName in COLLECTION_DESTINATIONS }

internal fun ResolvedCall<*>.arguments(): List<KtExpression> =
    valueArguments.values.flatMap { it.arguments }.mapNotNull { it.getArgumentExpression() }

internal const val SEQUENCE = "kotlin.sequences.Sequence"
private const val REPEAT = "kotlin.repeat"
internal val PACKAGING_CALLS = ELEMENT_CONTAINER_FACTORIES + TUPLE_CONSTRUCTORS + MAP_FACTORIES +
    setOf("kotlin.lazyOf", "kotlin.to", "kotlin.Result.Companion.success")
internal val DEFERRED_CALLS = setOf("kotlin.lazy", "kotlin.sequences.asIterable", "kotlin.sequences.iterator")
private val SYNCHRONOUS_CALLS = setOf(
    "kotlin.Array.<init>", "kotlin.also", "kotlin.apply", "kotlin.let", REPEAT, "kotlin.run",
    "kotlin.runCatching", "kotlin.synchronized", "kotlin.with",
)
internal val EXACT_SCOPE_CALLS = IMPLICIT_RECEIVER_SCOPES + setOf("kotlin.also", "kotlin.let", "kotlin.with")
private val SINGLE_INVOCATION_CALLS = setOf(
    "kotlin.collections.elementAtOrElse",
    "kotlin.collections.getOrElse",
    "kotlin.collections.getOrPut",
    "kotlin.collections.ifEmpty",
    "kotlin.collections.MutableMap.compute",
    "kotlin.collections.MutableMap.computeIfAbsent",
    "kotlin.collections.MutableMap.computeIfPresent",
    "kotlin.collections.MutableMap.merge",
)
private const val FOLD_INDEXED = "foldIndexed"
private const val FOR_EACH_INDEXED = "forEachIndexed"

internal fun String.elementSlot(): Int = when (this) {
    FOLD_INDEXED, "runningFoldIndexed", "scanIndexed", "runningReduceIndexed" -> 2
    "fold", FOR_EACH_INDEXED, "mapIndexed", "mapIndexedNotNull", "flatMapIndexed",
    "mapIndexedTo", "mapIndexedNotNullTo", "filterIndexed", "onEachIndexed", "runningFold", "scan", "runningReduce",
    -> 1
    else -> 0
}

private val FIRST_ELEMENT_TERMINALS = FIRST_SEQUENCE_SELECTORS + FIRST_COLLECTION_TERMINALS
private val ANY_TERMINALS = sequenceNames("any") + collectionNames("any")
private val SEARCH_TERMINALS = FIRST_ELEMENT_TERMINALS + ANY_TERMINALS
private fun ResolvedCall<*>.streamIteration(): StreamIteration = when {
    callbackName in ANY_TERMINALS && resultingDescriptor.valueParameters.isEmpty() -> StreamIteration.CHECK_ONLY
    isExhaustiveSequenceConsumption -> StreamIteration.EXHAUSTIVE
    else -> StreamIteration.MAY_STOP
}

private fun collectionNames(vararg names: String): Set<String> = names.map { "kotlin.collections.$it" }.toSet()

private val SEEDED_FOLD_TERMINALS = sequenceNames("fold", FOLD_INDEXED) +
    collectionNames("fold", FOLD_INDEXED, "runningFold", "runningFoldIndexed", "scan", "scanIndexed")

private val PER_ELEMENT_TERMINALS = sequenceNames("forEach", FOR_EACH_INDEXED) +
    collectionNames("forEach", FOR_EACH_INDEXED, "map", "mapNotNull", "mapIndexed", "filter") +
    COLLECTION_DESTINATIONS + SEEDED_FOLD_TERMINALS

private val MUTABLE_COLLECTION_TYPES = setOf(
    "kotlin.collections.MutableCollection",
    "kotlin.collections.MutableList",
    "kotlin.collections.MutableSet",
    "kotlin.Array",
)

private val COLLECTION_RESULT_TYPES = setOf("kotlin.collections.Iterable", "kotlin.Array", SEQUENCE)

private val MATERIALIZING_TERMINALS = MUTABLE_COLLECTION_COPIES + setOf(
    "kotlin.collections.take",
    "kotlin.sequences.toList",
    "kotlin.sequences.toMutableList",
    "kotlin.sequences.toSet",
    "kotlin.sequences.toMutableSet",
    "kotlin.sequences.toHashSet",
)

private val COMPARATORS = setOf("kotlin.Comparator", "java.util.Comparator")

private val ITERATOR_NEXT = setOf("kotlin.collections.Iterator.next")
