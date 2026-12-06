package me.haroldmartin.detektrules

import org.jetbrains.kotlin.cfg.pseudocode.Pseudocode
import org.jetbrains.kotlin.cfg.pseudocode.instructions.Instruction
import org.jetbrains.kotlin.cfg.pseudocode.instructions.KtElementInstruction
import org.jetbrains.kotlin.cfg.pseudocode.instructions.eval.CallInstruction
import org.jetbrains.kotlin.cfg.pseudocode.instructions.special.SubroutineEnterInstruction
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.calls.model.ResolvedCall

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

private fun CollectionContents.append(values: List<KtExpression>, hasUnresolvedElements: Boolean): CollectionContents {
    val order = ordered?.run { (this + values).takeIf { !hasUnresolvedElements && it.size <= MAX_TRACKED_POSITIONS } }
    return CollectionContents(elements + values, order, hasUnknown || hasUnresolvedElements)
}

private fun CollectionContents.replace(index: Int?, value: KtExpression): CollectionContents {
    val exact = ordered?.takeIf { index != null && index in it.indices }
    return if (exact == null || index == null) {
        append(listOf(value), false).copy(ordered = null)
    } else {
        CollectionContents.ordered(exact.mapIndexed { position, old -> if (position == index) value else old })
    }
}

private fun CollectionContents.removeAt(index: Int?): CollectionContents {
    val exact = ordered?.takeIf { index != null && index in it.indices }
    return exact?.let { values ->
        CollectionContents.ordered(values.filterIndexed { position, _ -> position != index })
    } ?: this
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
    private val allocations = mutableMapOf<KtCallExpression, ContentsFlow>()

    fun contentsAt(factory: KtCallExpression, use: KtExpression): CollectionContents? {
        val points = byElement[use].orEmpty().filterNot { it.dead }
        return if (points.isEmpty()) null else allocations.getOrPut(factory) { ContentsFlow(factory) }.before(points)
    }

    private sealed interface Point {
        data class Entry(val body: Pseudocode) : Point
        data class After(val instruction: Instruction, val entry: CollectionContents? = null) : Point
    }

    private data class Invocation(val schedule: CallbackSchedule<Pseudocode>, val value: CollectionContents)
    private data class Fact(val value: CollectionContents?)

    private inner class ContentsFlow(private val factory: KtCallExpression) {
        private val initial = factory.valueArguments.filter { it.getSpreadElement() == null }
            .mapNotNull { it.getArgumentExpression() }
        private val hasSpread = factory.valueArguments.any { it.getSpreadElement() != null }
        private val seed = EMPTY_CONTENTS.append(initial, hasSpread)
        private val facts = LocalFlowWorklist<Point, Fact>(Fact(null), ::evaluate)
        private val origins = mutableMapOf<KtExpression, Set<KtExpression>>()

        fun before(points: List<KtElementInstruction>): CollectionContents? {
            val incoming = points.flatMap { point -> point.localPredecessors().map { Point.After(it) } }
            return join(facts.resolve(incoming).mapNotNull(Fact::value))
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
                    before(Point.After(invocation.site), fact)?.let { apply(invocation.before, it, fact) }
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
            val changed = incoming?.let { if (call == null) it else transfer(call, it) }
            val scheduled = sites?.run { calls[instruction] } ?: CallbackSchedule.Skip
            return changed?.let { apply(scheduled, it, fact) }
        }

        private fun transfer(site: CallInstruction, incoming: CollectionContents): CollectionContents {
            if (site.element == factory) return seed
            val call = site.resolvedCall
            val receiver = call.expressionReceiver?.let(::allocationOrigins).orEmpty()
            val changed = if (factory in receiver) mutate(site, incoming) else incoming
            return if (receiver.size > 1) changed.join(incoming) else changed
        }

        private fun mutate(site: CallInstruction, incoming: CollectionContents): CollectionContents {
            val call = site.resolvedCall
            val arguments = call.arguments()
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
            val emitted = value?.takeIf { isBulk }?.let { sites?.collectionValues(it, use ?: it) }
            val values = emitted?.run { expressions.toList() } ?: listOfNotNull(value.takeUnless { isBulk })
            return incoming.append(values, emitted?.hasUnresolvedInput ?: isBulk)
        }

        private fun allocationOrigins(expression: KtExpression): Set<KtExpression> = origins.getOrPut(expression) {
            buildSet {
                val found = this
                val visited = mutableSetOf<KtExpression>()
                val visit = DeepRecursiveFunction<KtExpression, Unit> { source ->
                    val value = KtPsiUtil.deparenthesize(source) ?: source
                    if (visited.add(value)) {
                        val inputs = value.origins()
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

        private fun KtExpression.origins(): Collection<KtExpression> = when (this) {
            is KtNameReferenceExpression -> definitions(this).orEmpty()
            is KtQualifiedExpression -> listOfNotNull(selectorExpression)
            else -> emptyList()
        }

        @Suppress("AvoidVarsExceptWithDelegate")
        private fun apply(
            schedule: CallbackSchedule<Pseudocode>,
            input: CollectionContents,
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
                        fact[Point.After(node.body.exitInstruction, value)].value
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
private val BULK_INSERTIONS = setOf("addAll")
private val BULK_ARGUMENT_TYPES = setOf(
    "kotlin.collections.Iterable",
    "kotlin.collections.Collection",
    SEQUENCE,
    "kotlin.Array",
)
