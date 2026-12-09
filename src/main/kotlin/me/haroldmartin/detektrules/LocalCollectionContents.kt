package me.haroldmartin.detektrules

import org.jetbrains.kotlin.cfg.pseudocode.Pseudocode
import org.jetbrains.kotlin.cfg.pseudocode.instructions.Instruction
import org.jetbrains.kotlin.cfg.pseudocode.instructions.KtElementInstruction
import org.jetbrains.kotlin.cfg.pseudocode.instructions.eval.CallInstruction
import org.jetbrains.kotlin.cfg.pseudocode.instructions.special.InlinedLocalFunctionDeclarationInstruction
import org.jetbrains.kotlin.cfg.pseudocode.instructions.special.SubroutineEnterInstruction
import org.jetbrains.kotlin.cfg.pseudocode.instructions.special.SubroutineExitInstruction
import org.jetbrains.kotlin.descriptors.DeclarationDescriptor
import org.jetbrains.kotlin.descriptors.ValueParameterDescriptor
import org.jetbrains.kotlin.descriptors.VariableDescriptor
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtThisExpression
import org.jetbrains.kotlin.psi.psiUtil.parents
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.DescriptorToSourceUtils
import org.jetbrains.kotlin.resolve.calls.model.ResolvedCall
import org.jetbrains.kotlin.resolve.calls.util.getResolvedCall
import org.jetbrains.kotlin.resolve.scopes.receivers.ExpressionReceiver
import org.jetbrains.kotlin.resolve.scopes.receivers.ImplicitReceiver

internal data class CollectionQuery(
    val factory: KtCallExpression,
    val use: KtExpression,
    val seed: CollectionContents,
    val isPublication: Boolean,
)

internal typealias CollectionRead = (CollectionQuery) -> CollectionContents?
private data class CollectionOrigin(val allocation: KtExpression, val isView: Boolean = false)
private typealias CollectionBindings = Map<DeclarationDescriptor, Set<CollectionOrigin>>

// Keep positions while they agree on every path. Widen to a set when iteration or a join can change the order.
// Opaque outputs can carry known nested values without contributing an expression for the output itself.
internal data class CollectionContents(
    val elements: Set<KtExpression>,
    val ordered: List<KtExpression>?,
    val hasUnknown: Boolean = false,
    val hasOpaqueOutput: Boolean = false,
    val nestedElements: Set<KtExpression> = emptySet(),
    val origins: SequenceOrigins = SequenceOrigins.EMPTY,
) {
    companion object {
        fun ordered(elements: List<KtExpression>): CollectionContents =
            CollectionContents(elements.toSet(), elements.takeIf { it.size <= MAX_TRACKED_POSITIONS })
    }
}

// The unknown contents have no recorded source.
internal fun CollectionContents.uncertain(): CollectionContents =
    copy(ordered = null, hasUnknown = true, origins = origins.copy(hasUnrecordedInputs = true))

private fun CollectionContents.join(other: CollectionContents): CollectionContents = if (this == other) {
    this
} else {
    CollectionContents(
        elements = elements + other.elements,
        ordered = ordered.takeIf { it == other.ordered },
        hasUnknown = hasUnknown || other.hasUnknown,
        hasOpaqueOutput = hasOpaqueOutput || other.hasOpaqueOutput,
        nestedElements = nestedElements + other.nestedElements,
        origins = origins + other.origins,
    )
}

private fun CollectionContents.insert(
    values: MaterializedSequenceValues,
    index: Int?,
    isIndexed: Boolean,
): CollectionContents {
    val existing = ordered
    val inserted = values.ordered
    val position = (if (isIndexed) index else existing?.size)?.takeIf { it in 0..(existing?.size ?: -1) }
    val exact = if (existing == null || inserted == null || position == null) {
        null
    } else {
        (existing.take(position) + inserted + existing.drop(position)).takeIf { it.size <= MAX_TRACKED_POSITIONS }
    }
    return CollectionContents(
        elements = elements + values.expressions,
        ordered = exact,
        hasUnknown = hasUnknown || values.hasUnresolvedInput,
        hasOpaqueOutput = hasOpaqueOutput || values.hasUnknownOutput,
        nestedElements = nestedElements + values.nestedExpressions,
        origins = origins + values.recordedOrigins,
    )
}

private fun CollectionContents.insertSet(
    values: MaterializedSequenceValues,
    context: BindingContext,
): CollectionContents {
    val existing = ordered
    val inserted = values.ordered
    val candidates = if (existing == null || inserted == null) null else existing + inserted
    val hasKnownKeys = candidates?.all { it.sequenceKey(context) != null } == true
    val hasUnknownElements = hasUnknown || hasOpaqueOutput || values.hasUnknownElements
    return if (!hasUnknownElements && hasKnownKeys) {
        CollectionContents.ordered(candidates.orEmpty().distinctBy { it.sequenceKey(context) })
            .copy(origins = origins + values.recordedOrigins)
    } else {
        insert(values.copy(ordered = null), index = null, isIndexed = false)
    }
}

private fun CollectionContents.replace(index: Int?, value: KtExpression): CollectionContents {
    val exact = ordered?.takeIf { index != null && index in it.indices }
    return if (exact == null || index == null) {
        copy(elements = elements + value, ordered = null)
    } else {
        CollectionContents.ordered(exact.mapIndexed { position, old -> if (position == index) value else old })
            .copy(origins = origins)
    }
}

private fun CollectionContents.removeAt(index: Int?): CollectionContents {
    val exact = ordered?.takeIf { index != null && index in it.indices }
    return exact?.let { values ->
        CollectionContents.ordered(values.filterIndexed { position, _ -> position != index }).copy(origins = origins)
    } ?: copy(ordered = null)
}

internal const val MAX_TRACKED_POSITIONS = 64

// Summaries are relative to the contents on entry, so a local helper only affects the paths that call it.
@Suppress("AvoidMutableCollections", "LongParameterList", "TooManyFunctions")
internal class LocalCollectionContents(
    private val root: Pseudocode,
    private val sites: LocalCallbackSites?,
    private val context: BindingContext,
    private val byElement: Map<KtElement, List<KtElementInstruction>>,
    private val definitions: (KtNameReferenceExpression) -> Collection<KtExpression>?,
) {
    private val allocations = mutableMapOf<Pair<KtCallExpression, CollectionContents>, ContentsFlow>()
    private val callbackSources = sites?.sources

    fun contentsAt(query: CollectionQuery): CollectionContents? {
        val (factory, use, seed) = query
        val points = byElement[use].orEmpty().filterNot { it.dead }
        val initial = seed.copy(ordered = seed.ordered?.takeIf { it.size <= MAX_TRACKED_POSITIONS })
        return if (points.isEmpty()) {
            null
        } else {
            val flow = allocations.getOrPut(factory to initial) { ContentsFlow(factory, initial) }
            if (query.isPublication) flow.publishedContents(points) else flow.before(points)
        }
    }

    private sealed interface Point {
        data class Entry(val body: Pseudocode) : Point
        data class After(
            val instruction: Instruction,
            val entry: CollectionContents? = null,
            val bindings: CollectionBindings = emptyMap(),
        ) : Point
    }

    private data class Invocation(val schedule: CallbackSchedule<Pseudocode>, val value: CollectionContents)
    private data class Fact(val value: CollectionContents?)

    private inner class ContentsFlow(private val factory: KtCallExpression, private val seed: CollectionContents) {
        private val isSet = factory.getResolvedCall(context)?.resultingDescriptor?.returnType
            ?.isOrExtendsAnyOf(SET_RESULT_TYPES) == true
        private val facts = LocalFlowWorklist<Point, Fact>(Fact(null), ::evaluate)
        private val origins = mutableMapOf<Pair<KtExpression, CollectionBindings>, Set<CollectionOrigin>>()
        private val laterWrites = mutableMapOf<Instruction, List<Point.After>>()

        fun before(points: List<KtElementInstruction>): CollectionContents? {
            val incoming = points.flatMap { point -> point.localPredecessors().map { Point.After(it) } }
            return join(facts.resolve(incoming).mapNotNull(Fact::value))
        }

        fun publishedContents(points: List<KtElementInstruction>): CollectionContents? {
            val changes = points.map { Point.After(it) } + points.flatMap(::laterChanges)
            val written = facts.resolve(changes).mapNotNull(Fact::value)
            return join(listOfNotNull(before(points)) + written) ?: seed.uncertain()
        }

        private fun laterChanges(point: Instruction): List<Point.After> = laterWrites.getOrPut(point) {
            val later = buildSet {
                val reached = this
                val visit = DeepRecursiveFunction<Instruction, Unit> { instruction ->
                    if (reached.add(instruction)) {
                        continuations(instruction).forEach { callRecursive(it) }
                    }
                }
                continuations(point).forEach { visit(it) }
            }
            later.filterIsInstance<KtElementInstruction>()
                .filter { it is CallInstruction || sites?.run { it in calls } == true }
                .map { Point.After(it) }
        }

        private fun continuations(instruction: Instruction): List<Instruction> =
            if (instruction is SubroutineExitInstruction && !instruction.isError) {
                sites?.run { entries[instruction.owner] }.orEmpty().flatMap { it.site.localSuccessors() }
            } else {
                instruction.localSuccessors()
            }

        private fun evaluate(point: Point, fact: FlowFacts<Point, Fact>): Fact = Fact(
            when (point) {
                is Point.Entry -> entry(point.body, fact)
                is Point.After -> after(point, fact)
            },
        )

        private fun entry(body: Pseudocode, fact: FlowFacts<Point, Fact>): CollectionContents? {
            if (body == root) return EMPTY_CONTENTS
            val entries = sites?.run { entries[body] }.orEmpty()
            val synchronous = entries.mapNotNull { invocation ->
                val caller = Point.After(invocation.site)
                before(caller, fact)?.let {
                    apply(schedule = invocation.before, input = it, caller = caller, fact = fact)
                }
            }
            val escaped = sites?.run { escapeSites[body] }.orEmpty().mapNotNull { site ->
                val atEscape = before(Point.After(site), fact)
                val later = laterChanges(site).mapNotNull { fact[it].value }
                join(listOfNotNull(atEscape) + later)?.uncertain()
            }
            return join(synchronous + escaped)
        }

        private fun before(point: Point.After, fact: FlowFacts<Point, Fact>): CollectionContents? =
            join(point.instruction.localPredecessors().mapNotNull { fact[point.copy(instruction = it)].value })

        private fun after(point: Point.After, fact: FlowFacts<Point, Fact>): CollectionContents? {
            val instruction = point.instruction
            val incoming = if (instruction is SubroutineEnterInstruction) {
                point.entry ?: fact[Point.Entry(instruction.owner)].value
            } else {
                before(point, fact)
            }
            val call = instruction as? CallInstruction
            val changed = incoming?.let { if (call == null) it else transfer(call, it, point.bindings) }
            val scheduled = sites?.run { calls[instruction] } ?: CallbackSchedule.Skip
            return changed?.let { apply(schedule = scheduled, input = it, caller = point, fact = fact) }
        }

        private fun transfer(
            site: CallInstruction,
            incoming: CollectionContents,
            bindings: CollectionBindings,
        ): CollectionContents {
            if (site.element == factory) return seed
            val call = site.resolvedCall
            val receiver = receiverOrigins(site, bindings)
            val target = call.destination()?.let { collectionOrigins(it, bindings) }.orEmpty()
            val hasReceiverOrigin = receiver.any { it.allocation == factory }
            return when {
                target.any { it.allocation == factory } -> {
                    val changed = insertDestination(site, incoming)
                    if (changed == incoming || target.size == 1 && target.none { it.isView }) {
                        changed
                    } else {
                        incoming.join(changed).copy(ordered = null)
                    }
                }
                hasReceiverOrigin && call.modelsMutation() -> {
                    mutateReceiver(site, incoming, receiver)
                }
                call.isOpaque() && (hasReceiverOrigin || call.receivesAllocation(bindings)) -> {
                    incoming.uncertain()
                }
                else -> {
                    incoming
                }
            }
        }

        private fun receiverOrigins(site: CallInstruction, bindings: CollectionBindings): Set<CollectionOrigin> =
            when (val receiver = site.resolvedCall.extensionReceiver ?: site.resolvedCall.dispatchReceiver) {
                is ExpressionReceiver -> {
                    collectionOrigins(receiver.expression, bindings)
                }
                is ImplicitReceiver -> {
                    val descriptor = receiver.declarationDescriptor.original
                    bindings[descriptor] ?: sites?.run { entries[site.owner] }.orEmpty().flatMap { invocation ->
                        bindingsAt(Point.After(invocation.site), site.owner)[descriptor].orEmpty()
                    }.toSet()
                }
                else -> {
                    emptySet()
                }
            }

        private fun mutateReceiver(
            site: CallInstruction,
            incoming: CollectionContents,
            origins: Set<CollectionOrigin>,
        ): CollectionContents {
            val changed = mutate(site, incoming)
            val isView = origins.any { it.allocation == factory && it.isView }
            val joined = incoming.join(changed)
            return when {
                isView -> joined.copy(ordered = null)
                origins.size == 1 -> changed
                else -> joined
            }
        }

        private fun ResolvedCall<*>.isCollectionView(): Boolean =
            callbackName in COLLECTION_VIEWS || resultingDescriptor.matchesOrOverrides(COLLECTION_VIEWS)

        private fun ResolvedCall<*>.modelsMutation(): Boolean =
            resultingDescriptor.isRetainingOperation || resultingDescriptor.matchesOrOverrides(MUTATING_MEMBERS) ||
                callbackName in MUTATING_EXTENSIONS

        private fun ResolvedCall<*>.isOpaque(): Boolean =
            !callbackName.startsWith("kotlin.") && calledFunction()?.isLocal != true

        private fun ResolvedCall<*>.receivesAllocation(bindings: CollectionBindings): Boolean =
            arguments().any { collectionOrigins(it, bindings).any { origin -> origin.allocation == factory } }

        private fun bindingsAt(caller: Point.After, body: Pseudocode): CollectionBindings {
            val call = caller.instruction.collectionCall() ?: return caller.bindings
            val bindings = if (call.calledFunction() == body.correspondingElement) {
                val parameters = call.valueArguments.mapNotNull { (parameter, argument) ->
                    val value = argument.arguments.singleOrNull()?.getArgumentExpression()
                    value?.let { parameter.original to collectionOrigins(it, caller.bindings) }
                }.toMap()
                parameters
            } else {
                scopeBindings(call, body, caller.bindings)
            }
            return caller.bindings + bindings
        }

        private fun Instruction.collectionCall(): ResolvedCall<*>? = when (this) {
            is CallInstruction -> {
                resolvedCall
            }
            is InlinedLocalFunctionDeclarationInstruction -> {
                body.correspondingElement.parents
                    .filterIsInstance<KtCallExpression>()
                    .firstOrNull()
                    ?.getResolvedCall(context)
            }
            else -> {
                null
            }
        }

        private fun scopeBindings(
            call: ResolvedCall<*>,
            body: Pseudocode,
            bindings: CollectionBindings,
        ): CollectionBindings {
            val source = call.scopeSource()
            val function = (body.correspondingElement as? KtFunction)?.let { context[BindingContext.FUNCTION, it] }
            val implicit = (call.extensionReceiver ?: call.dispatchReceiver) as? ImplicitReceiver
            val existing = implicit?.run { bindings[declarationDescriptor.original] }
            val scoped = source?.let { collectionOrigins(it, bindings) }
                ?: existing.takeIf { call.callbackName in SCOPED_COLLECTION_CALLS }.orEmpty()
            return if (function == null || scoped.isEmpty()) {
                emptyMap()
            } else {
                (listOf(function.original) + function.valueParameters.map { it.original }).associateWith { scoped }
            }
        }

        private fun insertDestination(site: CallInstruction, incoming: CollectionContents): CollectionContents {
            val call = site.resolvedCall
            val use = site.element as? KtExpression
            val output = use?.let { callbackSources?.destinationValues(call, it) }
                ?: MaterializedSequenceValues(emptySet(), hasUnresolvedInput = true)
            return insertValues(incoming = incoming, output = output, index = null, isIndexed = false)
        }

        private fun insertValues(
            incoming: CollectionContents,
            output: MaterializedSequenceValues,
            index: Int?,
            isIndexed: Boolean,
        ): CollectionContents = when {
            output.ordered?.isEmpty() == true -> incoming
            isSet -> incoming.insertSet(output, context)
            else -> incoming.insert(output, index, isIndexed)
        }

        private fun mutate(site: CallInstruction, incoming: CollectionContents): CollectionContents {
            val call = site.resolvedCall
            val arguments = call.valueArgumentsByIndex.orEmpty()
                .flatMap { argument -> argument.arguments.mapNotNull { it.getArgumentExpression() } }
            return when {
                call.resultingDescriptor.matchesOrOverrides(CLEAR_OPERATIONS) -> {
                    EMPTY_CONTENTS
                }
                call.resultingDescriptor.matchesOrOverrides(SET_OPERATIONS) -> {
                    arguments.lastOrNull()?.let { incoming.replace(arguments.firstOrNull()?.integerValue(context), it) }
                        ?: incoming
                }
                call.resultingDescriptor.matchesOrOverrides(REMOVE_AT_OPERATIONS) -> {
                    incoming.removeAt(arguments.firstOrNull()?.integerValue(context))
                }
                call.callbackName in FILL_OPERATIONS -> {
                    fill(incoming, arguments)
                }
                call.resultingDescriptor.isRetainingOperation -> {
                    val use = site.element as? KtExpression
                    insert(call = call, value = arguments.lastOrNull(), use = use, incoming = incoming)
                }
                else -> {
                    removeOrReorder(call, incoming, arguments)
                }
            }
        }

        private fun fill(incoming: CollectionContents, arguments: List<KtExpression>): CollectionContents {
            val value = arguments.firstOrNull() ?: return incoming.uncertain()
            val positions = incoming.ordered
            return if (arguments.size == 1 && positions != null) {
                CollectionContents.ordered(positions.map { value })
            } else {
                incoming.copy(elements = incoming.elements + value, ordered = null)
            }
        }

        private fun removeOrReorder(
            call: ResolvedCall<*>,
            incoming: CollectionContents,
            arguments: List<KtExpression>,
        ): CollectionContents {
            val descriptor = call.resultingDescriptor
            return when {
                call.callbackName in REVERSE_OPERATIONS -> {
                    val ordered = incoming.ordered?.takeIf { arguments.isEmpty() }
                    ordered?.let { CollectionContents.ordered(it.asReversed()) } ?: incoming.copy(ordered = null)
                }
                call.callbackName in REMOVE_FIRST_OPERATIONS || descriptor.matchesOrOverrides(REMOVE_FIRST_MEMBERS) -> {
                    incoming.removeAt(0)
                }
                call.callbackName in REMOVE_LAST_OPERATIONS || descriptor.matchesOrOverrides(REMOVE_LAST_MEMBERS) -> {
                    incoming.removeAt(incoming.ordered?.lastIndex)
                }
                descriptor.matchesOrOverrides(REMOVE_ELEMENT_OPERATIONS) -> {
                    removeElement(incoming, arguments.singleOrNull())
                }
                else -> {
                    incoming.copy(ordered = null)
                }
            }
        }

        private fun removeElement(incoming: CollectionContents, value: KtExpression?): CollectionContents {
            val removed = value?.sequenceKey(context)
            val values = incoming.ordered
            val keys = values?.map { it.sequenceKey(context) }
            return if (removed == null || keys == null || keys.any { it == null }) {
                incoming.copy(ordered = null)
            } else {
                val index = keys.indexOf(removed)
                if (index < 0) incoming else incoming.removeAt(index)
            }
        }

        private fun insert(
            call: ResolvedCall<*>,
            value: KtExpression?,
            use: KtExpression?,
            incoming: CollectionContents,
        ): CollectionContents {
            val isBulk = call.callbackName.substringAfterLast('.') in BULK_INSERTIONS ||
                call.valueArguments.keys.any { it.original.type.fqNameString in BULK_ARGUMENT_TYPES }
            val emitted = if (isBulk) {
                value?.let { callbackSources?.collectionValues(it, use ?: it) }
                    ?: MaterializedSequenceValues(emptySet(), hasUnresolvedInput = true)
            } else {
                val individual = listOfNotNull(value)
                MaterializedSequenceValues(individual.toSet(), false, individual)
            }
            val isIndexed = call.hasInsertionIndex()
            val parameter = call.valueArgumentsByIndex?.firstOrNull()
            val first = parameter?.run { arguments.singleOrNull() }
            val index = first?.run { getArgumentExpression()?.integerValue(context) }
            return insertValues(incoming = incoming, output = emitted, index = index, isIndexed = isIndexed)
        }

        private fun collectionOrigins(expression: KtExpression, bindings: CollectionBindings): Set<CollectionOrigin> =
            origins.getOrPut(expression to bindings) {
                buildSet {
                    val found = this
                    val visited = mutableSetOf<CollectionOrigin>()
                    val visit = DeepRecursiveFunction<CollectionOrigin, Unit> { (source, throughView) ->
                        val value = KtPsiUtil.deparenthesize(source) ?: source
                        val call = (value as? KtCallExpression)?.getResolvedCall(context)
                        val isView = throughView || call?.isCollectionView() == true
                        if (visited.add(CollectionOrigin(value, isView))) {
                            val bound = value.boundOrigins(bindings)
                            val inputs = value.origins()
                            if (bound != null) {
                                bound.forEach { found.add(it.copy(isView = isView || it.isView)) }
                            } else if (inputs.isEmpty()) {
                                found.add(CollectionOrigin(value, isView))
                            } else {
                                inputs.forEach { callRecursive(CollectionOrigin(it, isView)) }
                            }
                        }
                    }
                    visit(CollectionOrigin(expression))
                }
            }

        private fun KtExpression.boundOrigins(bindings: CollectionBindings): Set<CollectionOrigin>? {
            val bindingContext = this@LocalCollectionContents.context
            val descriptor = when (this) {
                is KtNameReferenceExpression -> referencedVariable(bindingContext)
                is KtThisExpression -> bindingContext[BindingContext.THIS_REFERENCE_TARGET, instanceReference]
                    ?.containingDeclaration
                else -> null
            }
            return descriptor?.run { bindings[original] }
        }

        private fun KtExpression.origins(): Collection<KtExpression> = when (this) {
            is KtNameReferenceExpression -> {
                val variable = referencedVariable(this@LocalCollectionContents.context)?.original as? VariableDescriptor
                definitions(this).orEmpty().ifEmpty { argumentsFor(variable) }
            }
            is KtQualifiedExpression -> {
                listOfNotNull(selectorExpression)
            }
            is KtCallExpression -> {
                val call = getResolvedCall(this@LocalCollectionContents.context)
                when {
                    call == null -> {
                        emptyList()
                    }
                    call.callbackName in COLLECTION_RECEIVER_RESULTS || call.isCollectionView() -> {
                        listOfNotNull(call.expressionReceiver)
                    }
                    call.callbackName in COLLECTION_DESTINATIONS -> {
                        listOfNotNull(call.destination())
                    }
                    else -> {
                        emptyList()
                    }
                }
            }
            else -> {
                emptyList()
            }
        }

        private fun argumentsFor(variable: VariableDescriptor?): Collection<KtExpression> {
            val parameter = variable as? ValueParameterDescriptor ?: return emptyList()
            val function = DescriptorToSourceUtils.descriptorToDeclaration(parameter.containingDeclaration)
            val matching = sites?.entries.orEmpty().filterKeys { it.correspondingElement == function }
            return matching.flatMap { (_, invocations) ->
                invocations.flatMap { invocation ->
                    val call = invocation.site.collectionCall()
                    val actual = call?.valueArguments.orEmpty().filterKeys { it.original == parameter.original }
                    val explicit = actual.values.flatMap { argument ->
                        argument.arguments.mapNotNull { it.getArgumentExpression() }
                    }
                    explicit + listOfNotNull(call?.scopeSource())
                }
            }
        }

        @Suppress("AvoidVarsExceptWithDelegate")
        private fun apply(
            schedule: CallbackSchedule<Pseudocode>,
            input: CollectionContents,
            caller: Point.After,
            fact: FlowFacts<Point, Fact>,
        ): CollectionContents? {
            val replayed = ReplayMemo<Invocation, CollectionContents>()
            val evaluate = DeepRecursiveFunction<Invocation, CollectionContents?> { invocation ->
                val (node, value) = invocation
                replayed[invocation] ?: when (node) {
                    CallbackSchedule.Skip -> {
                        value
                    }
                    CallbackSchedule.Pending -> {
                        null
                    }
                    is CallbackSchedule.Invoke -> {
                        fact[Point.After(node.body.exitInstruction, value, bindingsAt(caller, node.body))].value
                    }
                    is CallbackSchedule.Choice -> {
                        join(node.options.mapNotNull { callRecursive(Invocation(it, value)) })
                    }
                    is CallbackSchedule.Chain -> {
                        val next = callRecursive(Invocation(node.before, value))
                        next?.let { callRecursive(Invocation(node.after, it)) }
                    }
                    is CallbackSchedule.Replay -> {
                        replayed.enable()
                        callRecursive(Invocation(node.exact, value))
                    }
                    is CallbackSchedule.Repeat -> {
                        value.repeatToFixpoint(node.maximum) { iteration ->
                            callRecursive(Invocation(node.iteration, iteration))?.join(iteration) ?: iteration
                        }
                    }
                }.also { result ->
                    if (result != null) replayed.remember(invocation, result)
                }
            }
            return evaluate(Invocation(schedule, input))
        }
    }
}

private fun Instruction.localPredecessors(): List<Instruction> = previousInstructions.filter { it.owner == owner }

private fun join(values: List<CollectionContents>): CollectionContents? = values.reduceOrNull(CollectionContents::join)

private val EMPTY_CONTENTS = CollectionContents.ordered(emptyList())
private val CLEAR_OPERATIONS = setOf(
    "kotlin.collections.MutableCollection.clear",
    "kotlin.collections.MutableList.clear",
)
private val SET_OPERATIONS = setOf("kotlin.collections.MutableList.set", "kotlin.Array.set")
private val REMOVE_ELEMENT_OPERATIONS = setOf("kotlin.collections.MutableCollection.remove")
private val FILL_OPERATIONS = setOf("kotlin.collections.fill", "kotlin.fill", "kotlin.Array.fill")
private val REVERSE_OPERATIONS = setOf("kotlin.collections.reverse", "kotlin.reverse")
private val REMOVE_FIRST_OPERATIONS = setOf("kotlin.collections.removeFirst", "kotlin.collections.removeFirstOrNull")
private val REMOVE_LAST_OPERATIONS = setOf("kotlin.collections.removeLast", "kotlin.collections.removeLastOrNull")
private val REMOVE_FIRST_MEMBERS = setOf(
    "java.util.SequencedCollection.removeFirst",
    "java.util.List.removeFirst",
    "kotlin.collections.MutableList.removeFirst",
)
private val REMOVE_LAST_MEMBERS = setOf(
    "java.util.SequencedCollection.removeLast",
    "java.util.List.removeLast",
    "kotlin.collections.MutableList.removeLast",
)
private val MUTATING_MEMBERS = CLEAR_OPERATIONS + SET_OPERATIONS + REMOVE_ELEMENT_OPERATIONS +
    REMOVE_FIRST_MEMBERS + REMOVE_LAST_MEMBERS + setOf(
        "kotlin.collections.MutableList.removeAt",
        "kotlin.collections.MutableCollection.removeAll",
        "kotlin.collections.MutableCollection.retainAll",
        "kotlin.collections.MutableIterator.remove",
        "kotlin.collections.MutableListIterator.remove",
        "java.util.Collection.removeIf",
        "java.util.List.sort",
    )
private val MUTATING_EXTENSIONS = FILL_OPERATIONS + REVERSE_OPERATIONS + setOf(
    "removeAll", "retainAll", "removeFirst", "removeFirstOrNull", "removeLast", "removeLastOrNull",
    "sort", "sortWith", "sortBy", "sortByDescending", "sortDescending", "shuffle", "minusAssign",
).map { "kotlin.collections.$it" }
private val COLLECTION_VIEWS = setOf(
    "kotlin.collections.MutableList.subList",
    "kotlin.collections.List.subList",
    "kotlin.collections.MutableList.listIterator",
    "kotlin.collections.List.listIterator",
    "kotlin.collections.MutableCollection.iterator",
    "kotlin.collections.Iterable.iterator",
)
private val SCOPED_COLLECTION_CALLS = COLLECTION_RECEIVER_RESULTS + setOf("kotlin.let", "kotlin.run")

private fun ResolvedCall<*>.scopeSource(): KtExpression? = when (callbackName) {
    "kotlin.with" -> argumentAt(0)
    BUILD_LIST -> call.callElement as? KtExpression
    in SCOPED_COLLECTION_CALLS -> expressionReceiver
    else -> null
}

private val REMOVE_AT_OPERATIONS = setOf("kotlin.collections.MutableList.removeAt")
private fun ResolvedCall<*>.hasInsertionIndex(): Boolean {
    val parameters = resultingDescriptor.original.valueParameters
    val operation = resultingDescriptor.name.asString()
    return operation in INDEXED_INSERTIONS && parameters.size == 2 &&
        parameters.firstOrNull()?.run { type.fqNameString } == "kotlin.Int"
}

private val INDEXED_INSERTIONS = setOf("add", "addAll")
private val BULK_INSERTIONS = setOf("addAll")
private val BULK_ARGUMENT_TYPES = setOf(
    "kotlin.collections.Iterable",
    "kotlin.collections.Collection",
    SEQUENCE,
    "kotlin.Array",
)
