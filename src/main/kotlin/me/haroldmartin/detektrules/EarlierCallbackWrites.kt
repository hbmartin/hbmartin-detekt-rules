package me.haroldmartin.detektrules

import org.jetbrains.kotlin.cfg.pseudocode.Pseudocode
import org.jetbrains.kotlin.cfg.pseudocode.instructions.Instruction
import org.jetbrains.kotlin.cfg.pseudocode.instructions.special.SubroutineEnterInstruction
import org.jetbrains.kotlin.descriptors.VariableDescriptor
import org.jetbrains.kotlin.psi.KtExpression

// Project the graph onto callbacks that can write the value being read. Reuse the reaching facts across readers.
@Suppress("LongParameterList", "TooManyFunctions")
internal class EarlierCallbackWrites(
    private val root: Pseudocode,
    private val sites: LocalCallbackSites,
    private val registrations: CallbackRegistrations,
    private val writes: Map<Instruction, Set<KtExpression>>,
    private val callBindings: (
        Instruction,
        Set<VariableDescriptor>,
        CallBindings?,
    ) -> CallBindings,
) {
    private data class Reaching(
        val detached: Set<KtExpression> = emptySet(),
        val pending: Map<RegistrationStorage, Set<KtExpression>> = emptyMap(),
        val isReachable: Boolean = true,
    )

    private sealed interface Point {
        data class Entry(val body: Pseudocode) : Point
        data class After(
            val instruction: Instruction,
            val seed: Reaching? = null,
            val bindings: CallBindings? = null,
            val input: CallbackInput? = null,
        ) : Point
    }

    private data class Invocation(
        val schedule: CallbackSchedule<Pseudocode>,
        val state: Reaching,
        val call: Point.After,
    )

    private val facts = LocalFlowWorklist<Point, Reaching>(BOTTOM, ::evaluate)

    fun before(site: Instruction): Set<KtExpression> {
        val state = reachingBefore(site)
        val written = registrations.slotAt(site)
        val live = state.pending.filterKeys { it != written && registrations.canPublishAfter(site, it) }
        return state.detached + live.values.flatten()
    }

    fun activeBefore(site: Instruction): Set<KtExpression> = reachingBefore(site).detached

    private fun reachingBefore(site: Instruction): Reaching = if (writes.isEmpty()) {
        BOTTOM
    } else {
        facts.resolve(predecessors(Point.After(site))).fold(BOTTOM) { joined, next -> joined.join(next) }
    }

    private fun evaluate(point: Point, fact: FlowFacts<Point, Reaching>): Reaching = when (point) {
        is Point.Entry -> {
            if (point.body == root) {
                Reaching()
            } else {
                entered(point.body, fact).join(detachedEntry(point.body, fact))
            }
        }
        is Point.After -> {
            val instruction = point.instruction
            val incoming = if (instruction is SubroutineEnterInstruction) {
                point.seed ?: fact[Point.Entry(instruction.owner)]
            } else {
                before(point, fact)
            }
            if (!incoming.isReachable) {
                BOTTOM
            } else {
                val schedule = select(point)
                val after = apply(schedule = schedule, value = incoming, caller = point, fact = fact)
                transfer(point, after)
            }
        }
    }

    private fun entered(body: Pseudocode, fact: FlowFacts<Point, Reaching>): Reaching =
        sites.entries[body].orEmpty().fold(BOTTOM) { joined, invocation ->
            val call = Point.After(invocation.site)
            joined.join(apply(schedule = invocation.before, value = before(call, fact), caller = call, fact = fact))
        }

    // The callback can run after its owner is published. Preserve sibling writers from the path that retained it.
    private fun detachedEntry(body: Pseudocode, fact: FlowFacts<Point, Reaching>): Reaching =
        sites.escapeSites[body].orEmpty().fold(BOTTOM) { joined, site ->
            val state = before(Point.After(site), fact)
            if (!state.isReachable || !registrations.canPublish(site)) {
                joined
            } else {
                val replaced = registrations.slotAt(site)
                val live = state.pending.filterKeys { it != replaced && registrations.canPublishAfter(site, it) }
                joined.join(Reaching(detached = state.detached + live.values.flatten()))
            }
        }

    private fun predecessors(point: Point.After): List<Point.After> = point.instruction.previousInstructions
        .asSequence()
        .filter { it.owner == point.instruction.owner }
        .filter { it.allowsElement(point.instruction, point.input, sites.bindingContext) }
        .map { point.copy(instruction = it) }
        .toList()

    private fun before(point: Point.After, fact: FlowFacts<Point, Reaching>): Reaching =
        predecessors(point).fold(BOTTOM) { joined, entry -> joined.join(fact[entry]) }

    private fun select(point: Point.After): CallbackSchedule<Pseudocode>? = if (point.bindings.isNullOrEmpty()) {
        sites.calls[point.instruction]
    } else {
        sites.contextualSchedule(point.instruction) { read ->
            val variable = read.localFunctionBinding(sites.bindingContext)
            val instructions = sites.readInstructions(read).filter { it.owner == point.instruction.owner }
            instructions.takeIf { variable != null && it.isNotEmpty() }?.flatMap { instruction ->
                val variables = setOfNotNull(variable)
                callBindings(instruction, variables, point.bindings)[variable].orEmpty()
                    .mapNotNull { it.boundValue() }
            }
        }
    }

    private fun transfer(point: Point.After, incoming: Reaching): Reaching {
        if (!incoming.isReachable) return incoming
        val instruction = point.instruction
        val copy = registrations.copyAt(instruction)
        val stored = writes[instruction].orEmpty() + copy?.sources.orEmpty().flatMap { incoming.pending[it].orEmpty() }
        val exposed = registrations.publishedAt(instruction).flatMap { incoming.pending[it].orEmpty() }
        val detached = incoming.detached + exposed
        val state = if (copy == null) {
            incoming.copy(detached = detached + stored)
        } else {
            val target = copy.destination
            val previous = incoming.pending[target].orEmpty().takeUnless { copy.isOverwrite }.orEmpty()
            val kept = stored + previous
            val pending = if (kept.isEmpty()) incoming.pending - target else incoming.pending + (target to kept)
            Reaching(detached = detached, pending = pending)
        }
        val published = state.pending.filterKeys {
            registrations.publishesOnExit(instruction, it, hasDetachedEntry = point.seed == null)
        }
        return if (published.isEmpty()) {
            state
        } else {
            Reaching(state.detached + published.values.flatten(), state.pending - published.keys)
        }
    }

    private fun apply(
        schedule: CallbackSchedule<Pseudocode>?,
        value: Reaching,
        caller: Point.After,
        fact: FlowFacts<Point, Reaching>,
    ): Reaching {
        val replayed = ReplayMemo<Invocation, Reaching>()
        val evaluate = DeepRecursiveFunction<Invocation, Reaching> { invocation ->
            val (node, state, call) = invocation
            replayed[invocation] ?: when (node) {
                CallbackSchedule.Skip -> {
                    state
                }
                CallbackSchedule.Pending -> {
                    BOTTOM
                }
                is CallbackSchedule.Invoke -> {
                    val bindings = callBindings(call.instruction, sites.inputsFor(node.body), call.bindings)
                    val exit = Point.After(
                        instruction = node.body.exitInstruction,
                        seed = state,
                        bindings = bindings,
                        input = node.input,
                    )
                    fact[exit]
                }
                is CallbackSchedule.Choice -> {
                    node.options.fold(BOTTOM) { joined, option ->
                        joined.join(callRecursive(Invocation(option, state, call)))
                    }
                }
                is CallbackSchedule.Chain -> {
                    val earlier = callRecursive(Invocation(node.before, state, call))
                    if (earlier.isReachable) callRecursive(Invocation(node.after, earlier, call)) else BOTTOM
                }
                is CallbackSchedule.Replay -> {
                    replayed.enable()
                    callRecursive(Invocation(node.exact, state, call))
                }
                is CallbackSchedule.Repeat -> {
                    state.repeatToFixpoint(node.maximum) { iteration ->
                        iteration.join(callRecursive(Invocation(node.iteration, iteration, call)))
                    }
                }
            }.also { replayed.remember(invocation, it) }
        }
        return if (schedule == null || !value.isReachable) value else evaluate(Invocation(schedule, value, caller))
    }

    private fun Reaching.join(other: Reaching): Reaching = when {
        !isReachable -> {
            other
        }
        !other.isReachable || this == other -> {
            this
        }
        else -> {
            val registrations = (pending.keys + other.pending.keys).associateWith {
                pending[it].orEmpty() + other.pending[it].orEmpty()
            }
            Reaching(detached + other.detached, registrations)
        }
    }

    private companion object {
        val BOTTOM = Reaching(isReachable = false)
    }
}
