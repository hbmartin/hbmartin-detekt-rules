package me.haroldmartin.detektrules

import org.jetbrains.kotlin.cfg.pseudocode.Pseudocode
import org.jetbrains.kotlin.cfg.pseudocode.instructions.Instruction
import org.jetbrains.kotlin.cfg.pseudocode.instructions.special.SubroutineEnterInstruction
import org.jetbrains.kotlin.descriptors.VariableDescriptor
import org.jetbrains.kotlin.psi.KtExpression

// The writes that bodies published at a site can make to one value when they run later, under the receivers active at
// that site. hasWrites is false only when no site can write the value under any receivers. hasPublishableWrites is
// false when every such write waits for publication tracking, so a query without tracking can see none of them.
internal class EscapedWrites(
    val hasWrites: Boolean,
    val hasPublishableWrites: Boolean = hasWrites,
    private val writes: (Instruction, RegistrationReceivers, Boolean) -> Set<KtExpression>,
) {
    fun writtenAt(
        site: Instruction,
        receivers: RegistrationReceivers,
        hasPublicationTracking: Boolean,
    ): Set<KtExpression> = writes(site, receivers, hasPublicationTracking)

    companion object {
        fun fromMap(writes: Map<Instruction, Set<KtExpression>>): EscapedWrites =
            EscapedWrites(hasWrites = writes.isNotEmpty()) { site, _, _ -> writes[site].orEmpty() }
    }
}

// Project the graph onto callbacks that can write the value being read. Reuse the reaching facts across readers.
@Suppress("LongParameterList", "TooManyFunctions")
internal class EarlierCallbackWrites(
    private val root: Pseudocode,
    private val sites: LocalCallbackSites,
    private val registrations: CallbackRegistrations,
    private val writes: EscapedWrites,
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
        val observedPublications: Set<KtExpression> = emptySet(),
    )

    private sealed interface Point {
        data class Entry(
            val body: Pseudocode,
            val receivers: RegistrationReceivers,
            val caller: LocalInvocation?,
            val hasDetachedPublication: Boolean,
            val hasPublicationTracking: Boolean,
        ) : Point

        data class After(
            val instruction: Instruction,
            val seed: Reaching? = null,
            val bindings: CallBindings? = null,
            val input: CallbackInput? = null,
            val receivers: RegistrationReceivers = emptyMap(),
            val caller: LocalInvocation? = null,
            val startsAt: Instruction? = null,
            val hasDetachedPublication: Boolean = false,
            val isResumingAfterCall: Boolean = false,
            val hasPublicationTracking: Boolean = false,
        ) : Point

        data class Publications(val frame: After) : Point

        data class Resume(val continuation: RegistrationContinuation, val seed: Reaching) : Point
    }

    private data class Invocation(
        val schedule: CallbackSchedule<Pseudocode>,
        val state: Reaching,
        val call: Point.After,
    )

    private val facts = LocalFlowWorklist<Point, Reaching>(BOTTOM, ::evaluate)

    fun before(site: Instruction): Set<KtExpression> = before(RegistrationPublication(site, null, emptyMap()))

    fun before(publication: RegistrationPublication): Set<KtExpression> {
        val (site, _, receivers) = publication
        val state = reachingBefore(publication.point())
        val written = registrations.slotAt(site, receivers)
        val live = state.pending.filterKeys { it != written && registrations.canPublishAfter(site, it, receivers) }
        return state.detached + live.values.flatten()
    }

    // Seed only paths containing this publication and carry pending writers through its callers to the owning exit.
    // A writer still pending there, such as one stored in an outer registry, counts if its storage outlives the exit.
    fun retainedAtExit(
        publication: RegistrationPublication,
        continuations: List<RegistrationContinuation>,
    ): Set<KtExpression> {
        val anchor = publication.point().copy(hasPublicationTracking = true)
        val seed = reachingBefore(anchor).copy(observedPublications = emptySet())
        val start = anchor to throughExit(anchor, seed)
        val (frame, state) = continuations.fold(start) { (_, previous), continuation ->
            resume(continuation, previous)
        }
        return publishedFromExit(mapOf(frame to state), depth = 0)
    }

    private fun resume(continuation: RegistrationContinuation, state: Reaching): Pair<Point.After, Reaching> {
        val point = continuation.point()
        if (!state.isReachable) return point to state
        val seed = state.copy(observedPublications = emptySet())
        val resumed = facts.resolve(listOf(Point.Resume(continuation, seed))).singleOrNull() ?: BOTTOM
        val outcome = throughExit(point, resumed, isResumingAfterCall = true)
        return point to outcome.withPublications(state.observedPublications)
    }

    // Join the normal states that resume at the same call before walking the next level of callers.
    private fun publishedFromExit(level: Map<Point.After, Reaching>, depth: Int): Set<KtExpression> {
        val steps = level.map { (frame, state) -> exitStep(frame, state, depth) }
        val next = steps.flatMap { it.resumed }
            .groupBy({ (outer, _) -> outer }, { (_, resumed) -> resumed })
            .mapValues { (_, states) -> states.fold(BOTTOM) { joined, state -> joined.join(state) } }
        val published = steps.flatMap { it.published }.toSet()
        return if (next.isEmpty()) published else published + publishedFromExit(next, depth + 1)
    }

    private data class ExitStep(val published: Set<KtExpression>, val resumed: List<Pair<Point.After, Reaching>>)

    private fun exitStep(frame: Point.After, state: Reaching, depth: Int): ExitStep {
        val published = state.detached + state.observedPublications
        if (!state.isReachable || state.pending.isEmpty()) return ExitStep(published, emptyList())
        val callers = registrations.callsInto(frame.instruction.owner, frame.receivers, frame.caller)
        val isLast = depth >= MAX_ALIAS_STEPS || callers.isEmpty() || frame.hasDetachedPublication
        val resumed = callers.takeUnless { isLast }.orEmpty().map { (call, receivers) ->
            resume(RegistrationContinuation(call, receivers, null), state)
        }
        val observed = resumed.flatMap { (_, after) -> after.observedPublications }
        val surviving = if (isLast) survivingAt(frame, state) else emptySet()
        return ExitStep(published + observed + surviving, resumed.filter { (_, after) -> after.isReachable })
    }

    // A writer still pending at the frame's exit counts if its storage can be published after that exit.
    private fun survivingAt(frame: Point.After, state: Reaching): Set<KtExpression> {
        val exit = frame.instruction.owner.exitInstruction
        val surviving = state.pending.filterKeys { registrations.canPublishFrom(exit, it, frame.receivers) }
        return surviving.values.flatten().toSet()
    }

    private fun throughExit(anchor: Point.After, seed: Reaching, isResumingAfterCall: Boolean = false): Reaching {
        val exit = anchor.copy(
            instruction = anchor.instruction.owner.exitInstruction,
            seed = seed,
            startsAt = anchor.instruction,
            isResumingAfterCall = isResumingAfterCall,
            hasPublicationTracking = true,
        )
        val (normal, publications) = facts.resolve(listOf(exit, Point.Publications(exit)))
        return normal.withPublications(publications.observedPublications)
    }

    // A publication can survive even if its path never reaches either exit, as with an infinite loop.
    private fun publications(frame: Point.After, fact: FlowFacts<Point, Reaching>): Reaching = BOTTOM.withPublications(
        buildSet {
            frame.instruction.owner.instructions.forEach { instruction ->
                val state = fact[frame.copy(instruction = instruction)]
                addAll(state.detached)
                addAll(state.observedPublications)
            }
        },
    )

    fun activeBefore(site: Instruction, receivers: RegistrationReceivers = emptyMap()): Set<KtExpression> =
        reachingBefore(Point.After(site, receivers = receivers)).detached

    private fun RegistrationPublication.point(): Point.After = Point.After(
        instruction = site,
        input = input,
        receivers = receivers,
        caller = invocation,
        hasDetachedPublication = isDetached,
    )

    private fun RegistrationContinuation.point(): Point.After = Point.After(
        instruction = call.site,
        input = enclosing?.input,
        receivers = receivers,
        caller = enclosing,
    )

    private fun reachingBefore(point: Point.After): Reaching = if (!point.mayReachWrites()) {
        BOTTOM
    } else {
        facts.resolve(predecessors(point)).fold(BOTTOM) { joined, next -> joined.join(next) }
    }

    private fun Point.After.mayReachWrites(): Boolean =
        if (hasPublicationTracking) writes.hasWrites else writes.hasPublishableWrites

    private fun evaluate(point: Point, fact: FlowFacts<Point, Reaching>): Reaching = when (point) {
        is Point.Entry -> {
            enter(point, fact)
        }
        is Point.After -> {
            after(point, fact)
        }
        is Point.Publications -> {
            publications(point.frame, fact)
        }
        is Point.Resume -> {
            val continuation = point.continuation
            val caller = continuation.point().copy(hasPublicationTracking = true)
            val after = apply(schedule = continuation.call.after, value = point.seed, caller = caller, fact = fact)
            transfer(caller, after)
        }
    }

    private fun enter(point: Point.Entry, fact: FlowFacts<Point, Reaching>): Reaching = when {
        point.body == root -> {
            Reaching()
        }
        point.hasDetachedPublication -> {
            detachedEntry(point, fact)
        }
        else -> {
            val called = entered(point, fact)
            if (point.caller == null) called.join(detachedEntry(point, fact)) else called
        }
    }

    private fun after(point: Point.After, fact: FlowFacts<Point, Reaching>): Reaching {
        val incoming = incoming(point, fact)
        val result = if (incoming.isReachable) {
            val after = apply(schedule = select(point), value = incoming, caller = point, fact = fact)
            transfer(point, after)
        } else {
            BOTTOM
        }
        // The selected callback and the rest of its call already ran on the seeded path.
        return if (point.instruction == point.startsAt && point.isResumingAfterCall) {
            result.join(point.seed ?: BOTTOM)
        } else {
            result
        }
    }

    private fun incoming(point: Point.After, fact: FlowFacts<Point, Reaching>): Reaching = when {
        point.instruction == point.startsAt && !point.isResumingAfterCall -> {
            (point.seed ?: BOTTOM).join(before(point, fact))
        }
        point.instruction !is SubroutineEnterInstruction -> {
            before(point, fact)
        }
        point.startsAt != null -> {
            BOTTOM
        }
        else -> {
            val entry = Point.Entry(
                body = point.instruction.owner,
                receivers = point.receivers,
                caller = point.caller,
                hasDetachedPublication = point.hasDetachedPublication,
                hasPublicationTracking = point.hasPublicationTracking,
            )
            point.seed ?: fact[entry]
        }
    }

    private fun entered(point: Point.Entry, fact: FlowFacts<Point, Reaching>): Reaching =
        registrations.callsInto(point.body, point.receivers, point.caller).fold(BOTTOM) { joined, entry ->
            val call = Point.After(
                instruction = entry.invocation.site,
                receivers = entry.receivers,
                hasPublicationTracking = point.hasPublicationTracking,
            )
            joined.join(
                apply(schedule = entry.invocation.before, value = before(call, fact), caller = call, fact = fact),
            )
        }

    // The callback can run after its owner is published. Preserve sibling writers from the path that retained it.
    private fun detachedEntry(point: Point.Entry, fact: FlowFacts<Point, Reaching>): Reaching =
        registrations.detachedRuns(point.body, point.receivers).fold(BOTTOM) { joined, (site, receivers) ->
            val state = before(Point.After(site, receivers = receivers), fact)
            if (!state.isReachable || !registrations.canPublish(site, receivers)) {
                joined
            } else {
                val replaced = registrations.slotAt(site, receivers)
                val live = state.pending.filterKeys { target ->
                    target != replaced && registrations.canPublishAfter(site, target, receivers)
                }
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
        val copy = registrations.copyAt(instruction, point.receivers)
        val stored = writes.writtenAt(instruction, point.receivers, point.hasPublicationTracking) +
            copy?.sources.orEmpty().flatMap { incoming.pending[it].orEmpty() }
        val exposed = registrations.publishedAt(instruction, point.receivers).flatMap { incoming.pending[it].orEmpty() }
        val detached = incoming.detached + exposed
        val state = if (copy == null) {
            incoming.copy(detached = detached + stored)
        } else {
            val target = copy.destination
            val previous = incoming.pending[target].orEmpty().takeUnless { copy.isOverwrite }.orEmpty()
            val kept = stored + previous
            val pending = if (kept.isEmpty()) incoming.pending - target else incoming.pending + (target to kept)
            incoming.copy(detached = detached, pending = pending)
        }
        val published = state.pending.filterKeys {
            registrations.publishesOnExit(instruction, it, hasDetachedEntry = point.seed == null)
        }
        return if (published.isEmpty()) {
            state
        } else {
            state.copy(detached = state.detached + published.values.flatten(), pending = state.pending - published.keys)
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
                    if (call.hasPublicationTracking) {
                        BOTTOM.withPublications(state.detached + state.observedPublications)
                    } else {
                        BOTTOM
                    }
                }
                is CallbackSchedule.Invoke -> {
                    invokeScheduled(invocation, node, fact)
                }
                is CallbackSchedule.Choice -> {
                    node.options.fold(BOTTOM) { joined, option ->
                        joined.join(callRecursive(Invocation(option, state, call)))
                    }
                }
                is CallbackSchedule.Chain -> {
                    val earlier = callRecursive(Invocation(node.before, state, call))
                    if (earlier.isReachable) callRecursive(Invocation(node.after, earlier, call)) else earlier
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

    private fun invokeScheduled(
        invocation: Invocation,
        node: CallbackSchedule.Invoke<Pseudocode>,
        fact: FlowFacts<Point, Reaching>,
    ): Reaching {
        val (_, state, call) = invocation
        val bindings = callBindings(call.instruction, sites.inputsFor(node.body), call.bindings)
        val receivers = registrations.bindReceivers(call.instruction, node.body.correspondingElement, call.receivers)
        val exit = Point.After(
            instruction = node.body.exitInstruction,
            seed = state.copy(observedPublications = emptySet()),
            bindings = bindings,
            input = node.input,
            receivers = receivers,
            hasPublicationTracking = call.hasPublicationTracking,
        )
        val normal = fact[exit]
        return if (call.hasPublicationTracking) {
            val publications = fact[Point.Publications(exit)].observedPublications
            normal.withPublications(publications + state.observedPublications)
        } else {
            normal
        }
    }

    private fun Reaching.join(other: Reaching): Reaching {
        val normal = when {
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
                copy(detached = detached + other.detached, pending = registrations)
            }
        }
        return normal.withPublications(observedPublications + other.observedPublications)
    }

    private fun Reaching.withPublications(publications: Set<KtExpression>): Reaching =
        if (publications.isEmpty()) this else copy(observedPublications = observedPublications + publications)

    private companion object {
        val BOTTOM = Reaching(isReachable = false)
    }
}
