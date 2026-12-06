package me.haroldmartin.detektrules

import org.jetbrains.kotlin.cfg.pseudocode.Pseudocode
import org.jetbrains.kotlin.cfg.pseudocode.instructions.Instruction
import org.jetbrains.kotlin.cfg.pseudocode.instructions.KtElementInstruction
import org.jetbrains.kotlin.cfg.pseudocode.instructions.eval.CallInstruction
import org.jetbrains.kotlin.cfg.pseudocode.instructions.special.SubroutineEnterInstruction
import org.jetbrains.kotlin.descriptors.ValueParameterDescriptor
import org.jetbrains.kotlin.descriptors.VariableDescriptor
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.DescriptorToSourceUtils
import org.jetbrains.kotlin.resolve.calls.model.ResolvedCall

internal data class CollectionQuery(
    val factory: KtCallExpression,
    val use: KtExpression,
    val seed: CollectionContents,
    val isPublication: Boolean,
)

internal typealias CollectionRead = (CollectionQuery) -> CollectionContents?
private typealias CollectionBindings = Map<VariableDescriptor, Set<KtExpression>>

// Keep positions while they agree on every path. Widen to a set when iteration or a join can change the order.
internal data class CollectionContents(
    val elements: Set<KtExpression>,
    val ordered: List<KtExpression>?,
    val hasUnknown: Boolean = false,
) {
    companion object {
        fun ordered(elements: List<KtExpression>): CollectionContents =
            CollectionContents(elements.toSet(), elements.takeIf { it.size <= MAX_TRACKED_POSITIONS })
    }
}

private fun CollectionContents.join(other: CollectionContents): CollectionContents = if (this == other) {
    this
} else {
    CollectionContents(
        elements = elements + other.elements,
        ordered = ordered.takeIf { it == other.ordered },
        hasUnknown = hasUnknown || other.hasUnknown,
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
    return CollectionContents(elements + values.expressions, exact, hasUnknown || values.hasUnknownElements)
}

private fun CollectionContents.replace(index: Int?, value: KtExpression): CollectionContents {
    val exact = ordered?.takeIf { index != null && index in it.indices }
    return if (exact == null || index == null) {
        copy(elements = elements + value, ordered = null)
    } else {
        CollectionContents.ordered(exact.mapIndexed { position, old -> if (position == index) value else old })
    }
}

private fun CollectionContents.removeAt(index: Int?): CollectionContents {
    val exact = ordered?.takeIf { index != null && index in it.indices }
    return exact?.let { values ->
        CollectionContents.ordered(values.filterIndexed { position, _ -> position != index })
    } ?: copy(ordered = null)
}

private const val MAX_TRACKED_POSITIONS = 64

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
        private val facts = LocalFlowWorklist<Point, Fact>(Fact(null), ::evaluate)
        private val origins = mutableMapOf<Pair<KtExpression, CollectionBindings>, Set<KtExpression>>()

        fun before(points: List<KtElementInstruction>): CollectionContents? {
            val incoming = points.flatMap { point -> point.localPredecessors().map { Point.After(it) } }
            return join(facts.resolve(incoming).mapNotNull(Fact::value))
        }

        fun publishedContents(points: List<KtElementInstruction>): CollectionContents? {
            val later = buildSet {
                val reached = this
                val visit = DeepRecursiveFunction<Instruction, Unit> { instruction ->
                    if (reached.add(instruction)) {
                        instruction.localSuccessors().forEach { callRecursive(it) }
                    }
                }
                points.forEach { visit(it) }
            }
            val changes = later.filterIsInstance<CallInstruction>().map { Point.After(it) }
            val written = facts.resolve(changes).mapNotNull(Fact::value)
            return join(listOfNotNull(before(points)) + written)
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
            return join(
                entries.mapNotNull { invocation ->
                    val caller = Point.After(invocation.site)
                    before(caller, fact)?.let {
                        apply(schedule = invocation.before, input = it, caller = caller, fact = fact)
                    }
                },
            )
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
            val receiver = call.expressionReceiver?.let { allocationOrigins(it, bindings) }.orEmpty()
            return when {
                call.isOpaque() && (factory in receiver || call.receivesAllocation(bindings)) -> {
                    incoming.copy(ordered = null, hasUnknown = true)
                }
                factory in receiver && receiver.size == 1 -> {
                    mutate(site, incoming)
                }
                factory in receiver -> {
                    incoming.join(mutate(site, incoming))
                }
                else -> {
                    incoming
                }
            }
        }

        private fun ResolvedCall<*>.isOpaque(): Boolean =
            !callbackName.startsWith("kotlin.") && calledFunction()?.isLocal != true

        private fun ResolvedCall<*>.receivesAllocation(bindings: CollectionBindings): Boolean =
            arguments().any { factory in allocationOrigins(it, bindings) }

        private fun bindingsAt(caller: Point.After, body: Pseudocode): CollectionBindings {
            val call = (caller.instruction as? CallInstruction)?.resolvedCall
            if (call?.calledFunction() != body.correspondingElement) return caller.bindings
            val parameters = call.valueArguments.mapNotNull { (parameter, argument) ->
                val value = argument.arguments.singleOrNull()?.getArgumentExpression()
                value?.let { parameter.original to allocationOrigins(it, caller.bindings) }
            }.toMap()
            return caller.bindings + parameters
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
                call.resultingDescriptor.isRetainingOperation -> {
                    val use = site.element as? KtExpression
                    insert(call = call, value = arguments.lastOrNull(), use = use, incoming = incoming)
                }
                else -> {
                    incoming
                }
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
                value?.let { sites?.collectionValues(it, use ?: it) } ?: MaterializedSequenceValues(emptySet(), true)
            } else {
                val individual = listOfNotNull(value)
                MaterializedSequenceValues(individual.toSet(), false, individual)
            }
            val isIndexed = call.hasInsertionIndex()
            val parameter = call.valueArgumentsByIndex?.firstOrNull()
            val first = parameter?.run { arguments.singleOrNull() }
            val index = first?.run { getArgumentExpression()?.integerValue(context) }
            return incoming.insert(values = emitted, index = index, isIndexed = isIndexed)
        }

        private fun allocationOrigins(expression: KtExpression, bindings: CollectionBindings): Set<KtExpression> =
            origins.getOrPut(expression to bindings) {
                buildSet {
                    val found = this
                    val visited = mutableSetOf<KtExpression>()
                    val visit = DeepRecursiveFunction<KtExpression, Unit> { source ->
                        val value = KtPsiUtil.deparenthesize(source) ?: source
                        if (visited.add(value)) {
                            val inputs = value.origins(bindings)
                            if (inputs.isEmpty()) {
                                found.add(value)
                            } else {
                                inputs.forEach { callRecursive(it) }
                            }
                        }
                    }
                    visit(expression)
                }
            }

        private fun KtExpression.origins(bindings: CollectionBindings): Collection<KtExpression> = when (this) {
            is KtNameReferenceExpression -> {
                val variable = referencedVariable(this@LocalCollectionContents.context)?.original as? VariableDescriptor
                bindings[variable] ?: definitions(this).orEmpty().ifEmpty { argumentsFor(variable) }
            }
            is KtQualifiedExpression -> {
                listOfNotNull(selectorExpression)
            }
            else -> {
                emptyList()
            }
        }

        private fun argumentsFor(variable: VariableDescriptor?): Collection<KtExpression> {
            val parameter = variable as? ValueParameterDescriptor ?: return emptyList()
            val function = DescriptorToSourceUtils.descriptorToDeclaration(parameter.containingDeclaration)
            val matching = sites?.entries.orEmpty().filterKeys { it.correspondingElement == function }
            val callers = matching.values.flatten()
            return callers.flatMap { invocation ->
                val call = (invocation.site as? CallInstruction)?.resolvedCall
                val actual = call?.valueArguments.orEmpty().filterKeys { it.original == parameter.original }
                actual.values.flatMap { argument -> argument.arguments.mapNotNull { it.getArgumentExpression() } }
            }
        }

        @Suppress("AvoidVarsExceptWithDelegate")
        private fun apply(
            schedule: CallbackSchedule<Pseudocode>,
            input: CollectionContents,
            caller: Point.After,
            fact: FlowFacts<Point, Fact>,
        ): CollectionContents? {
            val evaluate = DeepRecursiveFunction<Invocation, CollectionContents?> { (node, value) ->
                when (node) {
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
                    is CallbackSchedule.Repeat -> {
                        var iteration = value
                        do {
                            val applied = callRecursive(Invocation(node.iteration, iteration))
                            val next = applied?.join(iteration) ?: iteration
                            val isStable = next == iteration
                            iteration = next
                        } while (!isStable)
                        iteration
                    }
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
private val SET_OPERATIONS = setOf("kotlin.collections.MutableList.set")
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
