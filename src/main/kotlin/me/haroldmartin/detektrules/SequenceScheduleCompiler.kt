@file:Suppress("TooManyFunctions")

package me.haroldmartin.detektrules

import me.haroldmartin.detektrules.SequenceCallbacks.Compilation
import me.haroldmartin.detektrules.SequenceCallbacks.Element
import me.haroldmartin.detektrules.SequenceCallbacks.Output
import me.haroldmartin.detektrules.SequenceCallbacks.Producer
import me.haroldmartin.detektrules.SequenceCallbacks.Step
import me.haroldmartin.detektrules.SequenceCallbacks.ZipTransformation
import org.jetbrains.kotlin.psi.KtConstantExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.resolve.BindingContext

@Suppress("UseDataClass")
private class Consumer(val step: Step, val downstream: Consumer?, val hasEffects: Boolean)
private data class ConsumerKey(val step: Step, val downstream: Consumer?, val hasEffects: Boolean)

// A cap is scoped to its producer. An outer cap remains active while an inner producer emits.
private data class Demand(
    val remaining: Map<Consumer, Remaining> = emptyMap(),
    val exhausted: Set<Consumer> = emptySet(),
    val windows: Map<Consumer, Window> = emptyMap(),
    val seen: Map<Consumer, Set<SequenceKey>?> = emptyMap(),
    val removed: Set<Consumer> = emptySet(),
    val mayHaveRemoved: Set<Consumer> = emptySet(),
    val reductionSeeds: Map<Consumer, Boolean> = emptyMap(),
    val replayWidened: Set<Consumer> = emptySet(),
) {
    val isSatisfied get() = exhausted.isNotEmpty()
}

private data class Remaining(val minimum: Int, val maximum: Int?) {
    companion object {
        fun exact(count: Int): Remaining = if (count == UNKNOWN_REMAINING) {
            Remaining(1, null)
        } else {
            Remaining(count, count)
        }
    }
}

private data class Window(
    val open: List<List<GroupMember>> = emptyList(),
    val untilStart: Int = 0,
    val candidates: Set<GroupMember>? = null,
)

private fun Window.possibleMembers(): Set<GroupMember> = candidates ?: open.flatten().toSet()

private fun Window.advance(size: Int, stride: Int, member: GroupMember): WindowAdvance {
    val opened = open + listOfNotNull(emptyList<GroupMember>().takeIf { untilStart == 0 })
    val grown = opened.map { it + member }
    val ready = grown.firstOrNull()?.takeIf { it.size == size }
    val nextStart = if (untilStart == 0) stride - 1 else untilStart - 1
    return WindowAdvance(Window(grown.drop(if (ready == null) 0 else 1), nextStart), ready)
}

private data class WindowAdvance(val pending: Window, val ready: List<GroupMember>?)

private data class GroupMember(
    val expression: KtExpression?,
    // Window members own their origins. Other wrappers retain origins on the request.
    val origins: SequenceOrigins? = null,
    val isOpaque: Boolean = false,
)

private fun GroupMember.capture(read: KtNameReferenceExpression): GroupMember {
    val value = expression
    return if (value == null || origins == null) this else copy(origins = origins.capture(read, setOf(value)))
}

private fun GroupMember.asElement(groupOrigins: SequenceOrigins): Element {
    val value = expression
    val source = origins ?: value?.let(groupOrigins::forValue) ?: SequenceOrigins(
        unresolvedInputs = groupOrigins.unresolvedMembers,
        hasUnrecordedInputs = groupOrigins.hasUnrecordedMembers,
    )
    // Each member is one element, even when its value is unknown.
    return Element(
        expression = value,
        isSpread = false,
        opaqueMembers = emptySet<KtExpression>().takeIf { isOpaque },
        origins = source,
    )
}

private data class GroupMembers(
    val positions: List<GroupMember>,
    val isExact: Boolean,
    val zipValue: ZipValue? = null,
)

private val GroupMembers.expressions get() = positions.mapNotNull(GroupMember::expression)

private fun GroupMembers.windowOrigins(): SequenceOrigins = positions.fold(SequenceOrigins.EMPTY) { collected, member ->
    collected + (member.origins?.asMembers() ?: SequenceOrigins.EMPTY)
}

private data class Iteration(
    val hasEffects: Boolean = true,
    val isUnordered: Boolean = false,
    val isExhaustive: Boolean = false,
    val unorderedBuffers: Set<Consumer> = emptySet(),
)

private sealed interface Request {
    data class Consume(
        val producer: Producer,
        val consumer: Consumer?,
        val iteration: Iteration,
        val demand: Demand,
        val boundary: Consumer? = null,
    ) : Request

    data class Emit(
        val value: KtExpression?,
        val consumer: Consumer?,
        val iteration: Iteration,
        val demand: Demand,
        val isUnresolvedInput: Boolean = true,
        val members: GroupMembers? = null,
        val origins: SequenceOrigins = SequenceOrigins.EMPTY,
        // The origins of a synthetic value already account for its possible sources.
        val hasRecordedSources: Boolean = false,
    ) : Request

    data class Finish(
        val consumer: Consumer?,
        val boundary: Consumer?,
        val iteration: Iteration,
        val demand: Demand,
    ) : Request

    data class Replay(
        val request: Repeated,
        val count: Int,
        val steps: ReplaySteps?,
        val isSummarized: Boolean = false,
    ) : Request

    data class RepeatFrontier(val request: Repeated, val live: Paths, val finished: Paths) : Request

    data class Repeated(
        val candidates: List<KtExpression?>,
        val consumer: Consumer?,
        val iteration: Iteration,
        val demand: Demand,
        val members: GroupMembers? = null,
        val beforeEach: SequenceSchedule = CallbackSchedule.Skip,
        val opaqueMembers: Set<KtExpression>? = null,
        val pairs: List<ZipValue> = emptyList(),
        val origins: SequenceOrigins = SequenceOrigins.EMPTY,
    ) : Request
}

@Suppress("AvoidMutableCollections")
private class ReplaySteps(private val hasBudget: Boolean) {
    val iterations = linkedSetOf<SequenceSchedule>()

    @Suppress("AvoidVarsExceptWithDelegate")
    private var remainingExact = MAX_EXACT_REPLAY_EMISSIONS

    fun spend(count: Int): Boolean {
        if (!hasBudget) return true
        val isAvailable = count <= remainingExact
        remainingExact = if (isAvailable) remainingExact - count else 0
        return isAvailable
    }
}

private fun Request.Replay.spend(count: Int): Boolean = isSummarized || steps?.spend(count) != false

// Paths with the same demand share future iteration.
private typealias Paths = Map<Demand, SequenceSchedule>

private const val MAX_EXACT_UNKNOWN_COUNT = 32
private const val MAX_EXACT_REPLAY_EMISSIONS = 1_024
private const val UNKNOWN_REMAINING = -1
private const val MAX_DEMAND_STATES = 64

@Suppress("AvoidMutableCollections", "LargeClass")
internal class SequenceScheduleCompiler private constructor(
    private val context: BindingContext,
    private val schedules: CallbackSchedules<KtFunction>,
    private val hasElementOrigins: Boolean,
    private val producer: (KtExpression) -> Producer,
    private val zipSummaries: ZipSummaries,
    private val collectedPairs: PairCollector? = null,
) {
    private val consumers = mutableMapOf<ConsumerKey, Consumer>()
    private val compiled = mutableMapOf<Request, Paths>()
    private val active = mutableSetOf<KtExpression>()
    private val values = mutableSetOf<KtExpression?>()
    private val nestedValues = mutableSetOf<KtExpression>()
    private val unresolvedInputs = mutableSetOf<KtExpression>()
    private val unresolvedMembers = mutableSetOf<KtExpression>()
    private val receiverReads = mutableMapOf<KtExpression, MutableSet<KtNameReferenceExpression?>>()

    @Suppress("AvoidVarsExceptWithDelegate")
    private var hasUnknownOutput = false

    @Suppress("AvoidVarsExceptWithDelegate")
    private var hasUnrecordedInputs = false

    @Suppress("AvoidVarsExceptWithDelegate")
    private var hasUnrecordedMembers = false

    @Suppress("AvoidVarsExceptWithDelegate")
    private var cutoffs = 0

    @Suppress("AvoidVarsExceptWithDelegate")
    private var requests = 0

    @Suppress("AvoidVarsExceptWithDelegate")
    private var replayEmissions = 0

    @Suppress("AvoidVarsExceptWithDelegate")
    private var peakZipProbes = 0

    constructor(
        context: BindingContext,
        schedules: CallbackSchedules<KtFunction>,
        hasElementOrigins: Boolean = false,
        producer: (KtExpression) -> Producer,
    ) : this(
        context = context,
        schedules = schedules,
        hasElementOrigins = hasElementOrigins,
        producer = producer,
        zipSummaries = ZipSummaries(),
    )

    fun compile(producer: Producer, step: Step?, mode: StreamIteration): Compilation {
        if (mode == StreamIteration.CHECK_ONLY) return checkAvailability(producer)
        return compileConsumption(producer, step, mode)
    }

    private fun checkAvailability(producer: Producer): Compilation {
        val iterator = zipIterator(isExhaustive = true)
        val checks = iterator.open(producer, effects = true).flatMap { opened ->
            iterator.checkCursor(opened.cursor).map { checked -> schedules.chain(opened.effects, checked.effects) }
        }
        return Compilation(
            schedule = schedules.choice(checks),
            materialized = MaterializedSequenceValues(emptySet(), hasUnresolvedInput = false),
            requests = requests + iterator.requests,
            replayEmissions = replayEmissions,
            peakZipProbes = maxOf(peakZipProbes, iterator.peakProbes),
        )
    }

    private fun compileConsumption(producer: Producer, step: Step?, mode: StreamIteration): Compilation {
        val visit = DeepRecursiveFunction<Request, Paths> { request ->
            val cached = compiled[request]
            if (cached != null) {
                cached
            } else {
                requests++
                val before = cutoffs
                val result = when (request) {
                    is Request.Consume -> consume(request)
                    is Request.Emit -> emit(request)
                    is Request.Finish -> finish(request)
                    is Request.Repeated -> repeat(request)
                    is Request.Replay -> replay(request)
                    is Request.RepeatFrontier -> repeatFrontier(request)
                }
                if (cutoffs == before) compiled[request] = result
                result
            }
        }
        val result = visit(start(producer, step, mode))
        val materialized = MaterializedSequenceValues(
            expressions = values.filterNotNull().toSet(),
            hasUnresolvedInput = null in values,
            hasUnknownOutput = hasUnknownOutput,
            nestedExpressions = nestedValues.toSet(),
            origins = SequenceOrigins(
                unresolvedInputs = unresolvedInputs.toSet(),
                unresolvedMembers = unresolvedMembers.toSet(),
                receiverReads = receiverReads.filterValues { reads -> reads.any { it != null } }
                    .mapValues { it.value.toSet() },
                hasUnrecordedInputs = hasUnrecordedInputs,
                hasUnrecordedMembers = hasUnrecordedMembers,
            ),
        )
        return Compilation(
            schedule = schedules.choice(result.values),
            materialized = materialized,
            requests = requests,
            replayEmissions = replayEmissions,
            peakZipProbes = peakZipProbes,
            pairs = collectedPairs?.values().orEmpty(),
        )
    }

    private fun start(producer: Producer, step: Step?, mode: StreamIteration): Request.Consume {
        val iteration = Iteration(isExhaustive = mode == StreamIteration.EXHAUSTIVE)
        val action = step?.let { consumer(it, null, iteration.hasEffects) }
        val cap = when (mode) {
            StreamIteration.SINGLE -> {
                Step.Take(1)
            }
            StreamIteration.LOOP -> {
                Step.Take(UNKNOWN_REMAINING, isStoppingPrefix = true)
            }
            StreamIteration.CHECK_ONLY, StreamIteration.MAY_STOP, StreamIteration.EXHAUSTIVE -> {
                null
            }
        }
        val terminal = cap?.let { consumer(it, action, iteration.hasEffects) }
        val demand = terminal?.let { Demand().limit(it, cap.count) } ?: Demand()
        return Request.Consume(
            producer = producer,
            consumer = terminal ?: action,
            iteration = iteration,
            demand = demand,
        )
    }

    private fun consumer(step: Step, downstream: Consumer?, hasEffects: Boolean): Consumer =
        consumers.getOrPut(ConsumerKey(step, downstream, hasEffects)) { Consumer(step, downstream, hasEffects) }

    private suspend fun DeepRecursiveScope<Request, Paths>.consume(request: Request.Consume): Paths {
        val producer = request.producer
        val iteration = request.iteration
        val demand = request.demand
        if (demand.isSatisfied) return complete(pass(demand), request)
        return when (producer) {
            Producer.Unknown -> {
                complete(callRecursive(request.repeating(listOf(null))), request)
            }
            is Producer.Values -> {
                val order = iteration.copy(isUnordered = iteration.isUnordered || producer.isMutable)
                val ordered = request.copy(iteration = order)
                complete(emissions(producer.elements, ordered), ordered)
            }
            is Producer.Alternatives -> {
                merge(producer.paths.map { callRecursive(request.copy(producer = it)) })
            }
            is Producer.Concatenated -> {
                concatenate(producer, request)
            }
            is Producer.Zipped -> {
                consumeZip(producer, request)
            }
            is Producer.Snapshot -> {
                val snapshot = request.copy(
                    producer = producer.upstream,
                    iteration = iteration.copy(hasEffects = false),
                )
                callRecursive(snapshot)
            }
            is Producer.Cyclic -> {
                consumeCycle(producer, request)
            }
            is Producer.Stage -> {
                consumeStage(producer, request)
            }
            is Producer.Prefetch -> {
                prefetch(producer, request)
            }
            is Producer.Buffer -> {
                buffer(producer, request)
            }
        }
    }

    private suspend fun DeepRecursiveScope<Request, Paths>.consumeStage(
        producer: Producer.Stage,
        request: Request.Consume,
    ): Paths {
        val next = consumer(producer.step, request.consumer, request.iteration.hasEffects)
        val demand = request.demand
        val take = (producer.step as? Step.Take)?.count
        val required = take?.let { demand.limit(next, it) } ?: demand
        val upstream = request.copy(producer = producer.upstream, consumer = next, demand = required)
        val result = callRecursive(upstream)
        return if (take == null) {
            result
        } else {
            val withoutLimit = result.map { (left, schedule) ->
                left.release(next).associateWith { schedule }
            }
            merge(withoutLimit)
        }
    }

    private suspend fun DeepRecursiveScope<Request, Paths>.concatenate(
        producer: Producer.Concatenated,
        request: Request.Consume,
    ): Paths {
        val paths = producer.inputs.fold(pass(request.demand)) { accumulated, input ->
            merge(
                accumulated.map { (demand, prior) ->
                    val nested = request.copy(producer = input, demand = demand, boundary = request.consumer)
                    callRecursive(nested).prepend(prior)
                },
            )
        }
        return complete(paths, request)
    }

    private suspend fun DeepRecursiveScope<Request, Paths>.consumeZip(
        producer: Producer.Zipped,
        request: Request.Consume,
    ): Paths = if (request.iteration.isUnordered && !request.iteration.hasEffects) {
        val maximum = zipIterator(request.iteration.isExhaustive).maximum(producer)
        val candidates = zipSummary(producer, null, effects = false).pairs
        val unordered = request.repeating(emptyList()).copy(pairs = candidates)
        val paths = if (maximum == null) callRecursive(unordered) else replayBounded(unordered, maximum)
        complete(paths, request)
    } else {
        zip(producer, request)
    }

    private suspend fun DeepRecursiveScope<Request, Paths>.zip(
        producer: Producer.Zipped,
        request: Request.Consume,
    ): Paths {
        val iterator = zipIterator(request.iteration.isExhaustive)
        val hasEffects = request.iteration.hasEffects
        val started = iterator.openPair(producer.left, producer.right, hasEffects).map { (cursor, effects) ->
            ZipLane(left = cursor.left, right = cursor.right, demand = request.demand, before = effects)
        }
        val run = ZipRun(producer, request, iterator)
        val result = zipPaths(run, started)
        requests += iterator.requests
        peakZipProbes = maxOf(peakZipProbes, iterator.peakProbes)
        return complete(result, request)
    }

    private data class ZipLane(
        val left: SequenceZipIterator.Cursor,
        val right: SequenceZipIterator.Cursor,
        val demand: Demand,
        val before: SequenceSchedule,
    )

    private data class ZipRun(
        val producer: Producer.Zipped,
        val request: Request.Consume,
        val iterator: SequenceZipIterator,
    )

    private data class ZipRound(val live: List<ZipLane>, val finished: List<Paths>)

    // A lane holds the operand positions after the last pair. Reaching a downstream cap leaves
    // those positions untouched, even when a subsequent hasNext could execute callbacks.
    @Suppress("AvoidVarsExceptWithDelegate")
    private suspend fun DeepRecursiveScope<Request, Paths>.zipPaths(run: ZipRun, started: List<ZipLane>): Paths {
        val maximum = run.iterator.maximum(run.producer)
        val finished = buildList {
            var frontier = started
            var emitted = 0
            while (frontier.isNotEmpty() && emitted < MAX_TRACKED_POSITIONS && frontier.size <= MAX_DEMAND_STATES) {
                val remaining = maximum?.minus(emitted)
                val options = frontier.map { zipRound(run, it, remaining) }
                addAll(options.flatMap(ZipRound::finished))
                frontier = mergeZipLanes(options.flatMap(ZipRound::live))
                emitted++
            }
            val remaining = maximum?.minus(emitted)
            val byDemand = frontier.groupBy(ZipLane::demand)
            addAll(byDemand.values.map { alternatives -> widenZip(run, alternatives, remaining) })
        }
        return merge(finished)
    }

    private fun mergeZipLanes(lanes: List<ZipLane>): List<ZipLane> =
        lanes.groupBy { it.copy(before = CallbackSchedule.Skip) }.map { (lane, alternatives) ->
            lane.copy(before = schedules.choice(alternatives.map(ZipLane::before)))
        }

    private suspend fun DeepRecursiveScope<Request, Paths>.zipRound(
        run: ZipRun,
        lane: ZipLane,
        remaining: Int?,
    ): ZipRound {
        if (lane.demand.isSatisfied) return ZipRound(emptyList(), listOf(mapOf(lane.demand to lane.before)))
        val checks = run.iterator.checkPair(lane.left, lane.right)
        return if (remaining == 0 || checks.any(SequenceZipIterator.Probe::isWidened)) {
            ZipRound(emptyList(), listOf(widenZip(run, listOf(lane), remaining)))
        } else {
            val live = checks.flatMap { check ->
                val pair = check.ready
                val after = pair?.after as? SequenceZipIterator.Cursor.Zip
                if (pair == null || after == null) {
                    emptyList()
                } else {
                    val before = schedules.chain(lane.before, check.pullEffects(pair))
                    val input = run.request.copy(demand = lane.demand).emitting(null)
                    val result = callRecursive(input.withZipValue(pair.value)).prepend(before)
                    result.map { (demand, schedule) ->
                        ZipLane(left = after.left, right = after.right, demand = demand, before = schedule)
                    }
                }
            }
            val ended = checks.filter { it.ready == null }.map { schedules.chain(lane.before, it.effects) }
            val finished = mapOf(lane.demand to schedules.choice(ended)).takeIf { ended.isNotEmpty() }
            ZipRound(live, listOfNotNull(finished))
        }
    }

    private suspend fun DeepRecursiveScope<Request, Paths>.widenZip(
        run: ZipRun,
        lanes: List<ZipLane>,
        remaining: Int?,
    ): Paths {
        val demand = checkNotNull(lanes.firstOrNull()).demand
        if (demand.isSatisfied) return mapOf(demand to schedules.choice(lanes.map(ZipLane::before)))
        val checks = lanes.flatMap { lane ->
            run.iterator.checkPair(lane.left, lane.right).map { lane.before to it }
        }
        val finished = checks.filter { (_, check) -> check.ready == null || remaining == 0 }
            .map { (before, check) -> schedules.chain(before, check.effects) }
        val pulls = checks.mapNotNull { (before, check) ->
            val ready = check.ready
            val after = ready?.after as? SequenceZipIterator.Cursor.Zip
            if (ready == null || after == null || remaining == 0) {
                null
            } else {
                ZipPull(ready.value, after, schedules.chain(before, check.pullEffects(ready)))
            }
        }
        val continued = if (pulls.isEmpty()) {
            emptyMap()
        } else {
            repeatZip(run = run, demand = demand, remaining = remaining, pulls = pulls)
        }
        val ended = mapOf(demand to schedules.choice(finished)).takeIf { finished.isNotEmpty() }
        return merge(listOfNotNull(ended) + continued)
    }

    private data class ZipPull(
        val value: ZipValue,
        val after: SequenceZipIterator.Cursor.Zip,
        val effects: SequenceSchedule,
    )

    private fun SequenceZipIterator.Probe.pullEffects(ready: SequenceZipIterator.Ready): SequenceSchedule =
        schedules.chain(effects, ready.effects)

    // Use the live operand tails to summarize another pull. In particular, advancing a
    // staged operand can have effects that do not belong in a failed check.
    private suspend fun DeepRecursiveScope<Request, Paths>.repeatZip(
        run: ZipRun,
        demand: Demand,
        remaining: Int?,
        pulls: List<ZipPull>,
    ): Paths {
        val request = run.request
        val cap = remaining?.let { consumer(Step.Take(it), request.consumer, request.iteration.hasEffects) }
        val bounded = if (cap == null) demand else demand.limit(cap, remaining)
        val input = request.copy(consumer = cap ?: request.consumer, demand = bounded)
        val firstValue = pulls.map(ZipPull::value).summarizePairValues()
        val firstEffects = schedules.choice(pulls.map(ZipPull::effects))
        val firstPair = callRecursive(input.emitting(null).withZipValue(firstValue))
        val hasFurtherDemand = firstPair.keys.any { after -> after.releaseZipLimit(cap).any { !it.isSatisfied } }
        val tail = if (hasFurtherDemand) {
            pulls.map(ZipPull::after).distinct().map(run.iterator::summarizeTail)
        } else {
            emptyList()
        }
        val continuation = zipContinuation(tail)
        val continued = firstPair.map { (after, effects) ->
            val rest = continueZip(input.copy(demand = after), cap, continuation)
            rest.prepend(schedules.chain(firstEffects, effects))
        }
        return merge(continued)
    }

    private data class ZipContinuation(
        val value: ZipValue?,
        val first: SequenceSchedule,
        val repeated: SequenceSchedule,
        val firstStop: SequenceSchedule,
        val repeatedStop: SequenceSchedule,
        val exhausted: SequenceSchedule,
    )

    private fun zipContinuation(summaries: List<SequenceZipIterator.PullSummary>): ZipContinuation {
        val ready = summaries.filter { it.value != null }
        return ZipContinuation(
            value = ready.mapNotNull { it.value }.takeIf { it.isNotEmpty() }?.summarizePairValues(),
            first = schedules.choice(ready.map { schedules.chain(it.check, it.advance) }),
            repeated = schedules.choice(ready.map { schedules.chain(it.repeatCheck, it.advance) }),
            firstStop = schedules.choice(summaries.mapNotNull { it.stop }),
            repeatedStop = schedules.choice(summaries.mapNotNull { it.repeatStop }),
            exhausted = schedules.choice(summaries.map { it.stopAtMaximum }),
        )
    }

    // A deferred opening belongs to the first pull from that tail. Keep it out of
    // the schedule repeated for subsequent pairs.
    private suspend fun DeepRecursiveScope<Request, Paths>.continueZip(
        input: Request.Consume,
        cap: Consumer?,
        tail: ZipContinuation,
    ): Paths {
        val initial = pass(input.demand)
        val value = tail.value
        if (input.demand.isSatisfied || value == null) {
            return finishRepeatedZip(paths = initial, cap = cap, stopped = tail.firstStop, exhausted = tail.exhausted)
        }
        val repeat = input.repeating(listOf(null)).copy(
            members = value.group(),
            beforeEach = tail.repeated,
            origins = value.origins,
        )
        return if (tail.first == tail.repeated && tail.firstStop == tail.repeatedStop) {
            val result = callRecursive(repeat)
            finishRepeatedZip(paths = result, cap = cap, stopped = tail.repeatedStop, exhausted = tail.exhausted)
        } else {
            val first = callRecursive(input.emitting(null).withZipValue(value))
            val continued = first.map { (after, effects) ->
                val rest = if (after.isSatisfied) pass(after) else callRecursive(repeat.copy(demand = after))
                rest.prepend(schedules.chain(tail.first, effects))
            }
            val ended = finishRepeatedZip(
                paths = initial,
                cap = cap,
                stopped = tail.firstStop,
                exhausted = tail.exhausted,
            )
            val rest = finishRepeatedZip(
                paths = merge(continued),
                cap = cap,
                stopped = tail.repeatedStop,
                exhausted = tail.exhausted,
            )
            merge(listOf(ended, rest))
        }
    }

    private fun Demand.releaseZipLimit(cap: Consumer?): List<Demand> = if (cap == null) listOf(this) else release(cap)

    private fun finishRepeatedZip(
        paths: Paths,
        cap: Consumer?,
        stopped: SequenceSchedule,
        exhausted: SequenceSchedule,
    ): Paths = merge(
        paths.map { (after, schedule) ->
            val check = if (cap in after.exhausted) exhausted else stopped
            after.releaseZipLimit(cap).mapNotNull { released ->
                when {
                    released.isSatisfied -> released to schedule
                    check == CallbackSchedule.Pending -> null
                    else -> released to schedules.chain(schedule, check)
                }
            }.toMap()
        },
    )

    private fun ZipValue.group(): GroupMembers =
        GroupMembers(nested.map { GroupMember(it) }, isExact = pair.isNotEmpty(), zipValue = this)

    private fun Request.Emit.withZipValue(value: ZipValue): Request.Emit = copy(
        value = value.expression,
        isUnresolvedInput = value.isUnresolved,
        members = value.group().takeIf { value.nested.isNotEmpty() || value.pair.isNotEmpty() },
        origins = value.recordedOrigins(),
        hasRecordedSources = value.hasRecordedSources,
    )

    private fun zipIterator(isExhaustive: Boolean): SequenceZipIterator = SequenceZipIterator(
        context = context,
        schedules = schedules,
        bind = { schedule, value -> schedule.forElement(value, isExhaustive) },
        summarize = ::zipSummary,
        zipTransform = ::zipOutputs,
    )

    private class PairCollector {
        private val exact = linkedSetOf<ZipValue>()
        private val left = linkedSetOf<ZipValue>()
        private val right = linkedSetOf<ZipValue>()

        fun add(value: ZipValue) {
            if (exact.size <= MAX_TRACKED_POSITIONS) exact.add(value)
            value.pair.firstOrNull()?.let(left::add)
            value.pair.getOrNull(1)?.let(right::add)
        }

        fun values(): List<ZipValue> = if (exact.size <= MAX_TRACKED_POSITIONS) {
            exact.toList()
        } else {
            listOf(zippedValue(left.toList().summarizeValues(), right.toList().summarizeValues()))
        }
    }

    private data class ZipSummary(val producer: Producer, val take: Int?, val hasEffects: Boolean)

    private class ZipSummaries {
        val completed = mutableMapOf<ZipSummary, Compilation>()
        val active = mutableSetOf<ZipSummary>()

        @Suppress("AvoidVarsExceptWithDelegate")
        var cutoffs = 0
    }

    private fun zipSummary(producer: Producer, take: Int?, effects: Boolean): Compilation {
        val key = ZipSummary(producer, take, effects)
        return zipSummaries.completed[key] ?: if (zipSummaries.active.add(key)) {
            try {
                val before = zipSummaries.cutoffs
                val source = if (effects) producer else Producer.Snapshot(producer)
                val bounded = if (take == null) source else Producer.Stage(source, Step.Take(take))
                val summary = SequenceScheduleCompiler(
                    context = context,
                    schedules = schedules,
                    hasElementOrigins = hasElementOrigins,
                    producer = this.producer,
                    zipSummaries = zipSummaries,
                    collectedPairs = PairCollector().takeIf { producer is Producer.Zipped && !effects },
                ).compile(bounded, Step.Collect, StreamIteration.EXHAUSTIVE)
                requests += summary.requests
                replayEmissions += summary.replayEmissions
                peakZipProbes = maxOf(peakZipProbes, summary.peakZipProbes)
                if (before == zipSummaries.cutoffs) zipSummaries.completed[key] = summary else cutoffs++
                summary
            } finally {
                zipSummaries.active.remove(key)
            }
        } else {
            zipSummaries.cutoffs++
            Compilation(CallbackSchedule.Skip, MaterializedSequenceValues(emptySet(), hasUnresolvedInput = true), 0)
        }
    }

    private suspend fun DeepRecursiveScope<Request, Paths>.prefetch(
        producer: Producer.Prefetch,
        request: Request.Consume,
    ): Paths {
        val downstream = callRecursive(request.copy(producer = producer.upstream))
        if (!request.iteration.hasEffects) return downstream
        val effects = producer.inputs.map { drain(it) }.reduceOrNull(schedules::chain)
        return downstream.prepend(effects ?: CallbackSchedule.Skip)
    }

    private suspend fun DeepRecursiveScope<Request, Paths>.buffer(
        producer: Producer.Buffer,
        request: Request.Consume,
    ): Paths {
        val isUniform = producer.upstream.hasEquivalentPositions(context)
        val unordered = request.consumer.takeUnless { isUniform }
        val iteration = request.iteration.copy(
            hasEffects = false,
            isUnordered = request.iteration.isUnordered || !isUniform,
            unorderedBuffers = request.iteration.unorderedBuffers + listOfNotNull(unordered),
        )
        val downstream = callRecursive(request.copy(producer = producer.upstream, iteration = iteration))
        val before = if (request.iteration.hasEffects) {
            schedules.chain(drain(producer.upstream), schedules.repeat(producer.compare))
        } else {
            CallbackSchedule.Skip
        }
        return downstream.prepend(before)
    }

    private suspend fun DeepRecursiveScope<Request, Paths>.drain(producer: Producer): SequenceSchedule {
        val request = Request.Consume(
            producer = producer,
            consumer = null,
            iteration = Iteration(isExhaustive = true),
            demand = Demand(),
        )
        return schedules.choice(callRecursive(request).values)
    }

    private suspend fun DeepRecursiveScope<Request, Paths>.consumeCycle(
        producer: Producer.Cyclic,
        request: Request.Consume,
    ): Paths {
        val possible = merge(producer.paths.map { callRecursive(request.copy(producer = it)) })
        if (!request.iteration.hasEffects) return possible
        val loop = producer.paths.flatMap { path ->
            val drain = Request.Consume(
                producer = path,
                consumer = null,
                iteration = Iteration(isExhaustive = true),
                demand = Demand(),
            )
            callRecursive(drain).values
        }
        return possible.prepend(schedules.repeat(schedules.choice(loop)))
    }

    private suspend fun DeepRecursiveScope<Request, Paths>.emissions(
        elements: List<Element>,
        request: Request.Consume,
    ): Paths = when {
        elements.isEmpty() -> {
            pass(request.demand)
        }
        request.iteration.isUnordered || request.mayRepeat() -> {
            val payloads = elements.mapNotNull { it.opaqueMembers }
            val ordinary = if (payloads.isEmpty()) elements else elements.filter { it.opaqueMembers == null }
            val candidates = ordinary.map { it.expression.takeUnless { _ -> it.isSpread } }
            val nested = payloads.takeIf { it.isNotEmpty() }?.run { flatten().toSet() }
            val origins = elements.fold(SequenceOrigins.EMPTY) { result, element -> result + element.sourceOrigins() }
            callRecursive(request.repeating(candidates).copy(opaqueMembers = nested, origins = origins))
        }
        else -> {
            elements.fold(pass(request.demand)) { prefix, item ->
                merge(
                    prefix.map { (left, before) ->
                        val result = emitItem(item, request.copy(demand = left))
                        result.prepend(before)
                    },
                )
            }
        }
    }

    private suspend fun DeepRecursiveScope<Request, Paths>.emitItem(item: Element, request: Request.Consume): Paths =
        when {
            request.demand.isSatisfied -> {
                pass(request.demand)
            }
            item.isSpread -> {
                callRecursive(request.repeating(listOf(null)).copy(origins = item.sourceOrigins()))
            }
            else -> {
                val value = request.emitting(item.expression).withOpaqueMembers(item.opaqueMembers).copy(
                    origins = item.origins,
                )
                val emitted = callRecursive(value)
                if (item.isOptional) merge(listOf(emitted, pass(request.demand))) else emitted
            }
        }

    private suspend fun DeepRecursiveScope<Request, Paths>.replayBounded(
        request: Request.Repeated,
        maximum: Int,
    ): Paths {
        val steps = if (maximum > MAX_EXACT_UNKNOWN_COUNT) {
            ReplaySteps(hasBudget = maximum > MAX_TRACKED_POSITIONS)
        } else {
            null
        }
        val paths = callRecursive(Request.Replay(request, maximum, steps))
        if (steps == null) return paths
        val one = schedules.choice(steps.iterations)
        return paths.mapValues { (_, exact) ->
            val invoked = exact.invocations()
            if (invoked.isEmpty() || exact is CallbackSchedule.Repeat) {
                exact
            } else {
                val iteration = schedules.map(one) { invocation ->
                    if (invocation in invoked) invocation else CallbackSchedule.Skip
                }
                schedules.replay(exact, iteration, maximum)
            }
        }
    }

    // Divide the available positions into reusable segments. Even a rejected pair spends
    // one position, so its callbacks cannot repeat after the buffered input is exhausted.
    // Without a large counter, summarizing cannot simplify anything, so an exhausted budget
    // keeps the exact replay under the same key and reuses its memoized segments.
    private suspend fun DeepRecursiveScope<Request, Paths>.replay(request: Request.Replay): Paths {
        val (repeated, count) = request
        val demand = repeated.demand
        return when {
            count == 0 || demand.isSatisfied || repeated.pairs.isEmpty() -> {
                pass(demand)
            }
            !request.spend(1) && demand.hasLargeRemaining() -> {
                summarizeReplay(request)
            }
            else -> {
                replaySegment(request, replayEmission(repeated, request.steps))
            }
        }
    }

    private suspend fun DeepRecursiveScope<Request, Paths>.replaySegment(request: Request.Replay, one: Paths): Paths {
        val (repeated, count) = request
        val demand = repeated.demand
        return when {
            one.keys.all { it == demand } -> {
                val stationary = one[demand] ?: CallbackSchedule.Skip
                mapOf(demand to schedules.boundedRepeat(stationary, count))
            }
            count <= MAX_TRACKED_POSITIONS -> {
                replayFrontier(request, one)
            }
            else -> {
                val firstCount = count / 2
                val first = callRecursive(request.copy(count = firstCount))
                val paths = first.map { (remaining, schedule) ->
                    val next = repeated.copy(demand = remaining)
                    callRecursive(request.copy(request = next, count = count - firstCount)).prepend(schedule)
                }
                merge(paths, joinUnorderedWindows = true)
            }
        }
    }

    // Live states advance together in one shared frontier. Once the budget is spent, only a state
    // with a large counter leaves it for a summarized tail; the others keep their exact replay.
    @Suppress("AvoidVarsExceptWithDelegate")
    private suspend fun DeepRecursiveScope<Request, Paths>.replayFrontier(
        request: Request.Replay,
        first: Paths,
    ): Paths {
        val (repeated, count, steps) = request
        var frontier = merge(listOf(pass(repeated.demand), first), joinUnorderedWindows = true)
        var tails = emptyList<Paths>()
        for (position in 1 until count) {
            val live = frontier.filterKeys { demand -> !demand.isSatisfied }
            if (live.isEmpty()) break
            val summarized = if (request.spend(live.size)) emptyMap() else live.filterKeys { it.hasLargeRemaining() }
            tails = tails + summarized.map { (demand, before) ->
                summarizeReplayTail(request, demand, count - position).prepend(before)
            }
            val advanced = (live - summarized.keys).map { (demand, before) ->
                replayEmission(repeated.copy(demand = demand), steps).prepend(before)
            }
            frontier = merge(listOf(frontier - summarized.keys) + advanced, joinUnorderedWindows = true)
        }
        return merge(listOf(frontier) + tails, joinUnorderedWindows = true)
    }

    private suspend fun DeepRecursiveScope<Request, Paths>.summarizeReplayTail(
        request: Request.Replay,
        demand: Demand,
        remaining: Int,
    ): Paths = summarizeReplay(request.copy(request = request.request.copy(demand = demand), count = remaining))

    // Keep the raw position count. Canonicalize large downstream counters so equal
    // halves share work, with a possible stop only on a pair that reaches the cap.
    private suspend fun DeepRecursiveScope<Request, Paths>.summarizeReplay(request: Request.Replay): Paths {
        val repeated = request.request
        val demand = repeated.demand
        val large = demand.largeRemaining()
        val widened = demand.copy(
            remaining = demand.remaining + large.mapValues { Remaining.exact(UNKNOWN_REMAINING) },
            replayWidened = demand.replayWidened + large.keys,
        )
        val summarized = request.copy(request = repeated.copy(demand = widened), isSummarized = true)
        val paths = callRecursive(summarized)
        return merge(paths.map { (after, schedule) -> mapOf(after.restoreReplayCounts(large) to schedule) })
    }

    private suspend fun DeepRecursiveScope<Request, Paths>.replayEmission(
        request: Request.Repeated,
        steps: ReplaySteps?,
    ): Paths {
        replayEmissions++
        val paths = repeatedEmissions(request)
        steps?.run { iterations.add(schedules.choice(paths.values)) }
        return paths
    }

    private suspend fun DeepRecursiveScope<Request, Paths>.repeat(request: Request.Repeated): Paths {
        val demand = request.demand
        val large = demand.largeRemaining()
        return when {
            large.isNotEmpty() -> {
                widen(request, large)
            }
            demand.hasLargeCountSpace() -> {
                callRecursive(Request.RepeatFrontier(request, pass(demand), emptyMap()))
            }
            else -> {
                repeatEmissions(repeatedEmissions(request), request)
            }
        }
    }

    private suspend fun DeepRecursiveScope<Request, Paths>.repeatedEmissions(request: Request.Repeated): Paths {
        val candidates = request.candidates.map { callRecursive(request.emitting(it)) }
        val opaque = request.opaqueMembers?.let { members ->
            val value = request.emitting(null).withOpaqueMembers(members)
            callRecursive(value.copy(origins = value.origins.withoutInputs()))
        }
        val pairs = request.pairs.map { callRecursive(request.emitting(null).withZipValue(it)) }
        val alternatives = candidates + pairs + listOfNotNull(opaque)
        return merge(alternatives, joinUnorderedWindows = true).prepend(request.beforeEach)
    }

    // Merge all advancing paths before the next emission. A depth-first walk can visit every exact
    // counter combination before its returned paths reach a merge.
    private suspend fun DeepRecursiveScope<Request, Paths>.repeatFrontier(frontier: Request.RepeatFrontier): Paths {
        val choices = frontier.live.map { (demand, prefix) ->
            val options = repeatedEmissions(frontier.request.copy(demand = demand))
            val skipped = schedules.repeat(options[demand] ?: CallbackSchedule.Skip)
            val before = schedules.chain(prefix, skipped)
            val progressed = options.filterKeys { it != demand }.prepend(before)
            pass(demand).prepend(before) to progressed
        }
        val next = merge(choices.map { it.second }, joinUnorderedWindows = true)
        val finished = merge(
            listOf(frontier.finished, next.filterKeys { it.isSatisfied }) + choices.map { it.first },
            joinUnorderedWindows = true,
        )
        val live = next.filterKeys { !it.isSatisfied }
        return if (live.isEmpty()) finished else callRecursive(frontier.copy(live = live, finished = finished))
    }

    private suspend fun DeepRecursiveScope<Request, Paths>.repeatEmissions(
        next: Paths,
        request: Request.Repeated,
    ): Paths {
        val demand = request.demand
        val skipped = schedules.repeat(next[demand] ?: CallbackSchedule.Skip)
        val progressed = next.filterKeys { it != demand }
        val paths = progressed.map { (left, before) ->
            val rest = if (left.isSatisfied) pass(left) else callRecursive(request.copy(demand = left))
            rest.prepend(schedules.chain(skipped, before))
        }
        return merge(listOf(mapOf(demand to skipped)) + paths)
    }

    // Summarize large opaque runs without widening a smaller active limit on the same stream.
    private suspend fun DeepRecursiveScope<Request, Paths>.widen(
        request: Request.Repeated,
        large: Map<Consumer, Remaining>,
    ): Paths {
        val widened = request.demand.copy(
            remaining = request.demand.remaining + large.mapValues { Remaining.exact(UNKNOWN_REMAINING) },
        )
        val paths = callRecursive(request.copy(demand = widened))
        return merge(
            paths.flatMap { (left, schedule) ->
                val stillOpen = left.copy(
                    remaining = left.remaining + large,
                )
                val exhausted = large.keys.map { cap -> mapOf(stillOpen.stop(cap) to schedule) }
                listOf(mapOf(stillOpen to schedule)) + exhausted
            },
        )
    }

    @Suppress("CyclomaticComplexMethod")
    private suspend fun DeepRecursiveScope<Request, Paths>.emit(request: Request.Emit): Paths {
        val (value, consumer) = request
        val next = request.copy(consumer = consumer?.downstream)
        return when (val step = consumer?.step) {
            null -> {
                pass(request.demand)
            }
            Step.Collect -> {
                collect(request)
                pass(request.demand)
            }
            is Step.Action -> {
                terminalAction(step, consumer, request)
            }
            is Step.Capture -> {
                callRecursive(next.withCapture(step.read))
            }
            is Step.Find -> {
                terminalPredicate(step, consumer, next)
            }
            is Step.RunningReduce -> {
                runningReduce(step = step, consumer = consumer, request = request, next = next)
            }
            is Step.Take -> {
                val downstream = callRecursive(next)
                chargeTake(step, consumer, downstream)
            }
            is Step.Preserve -> {
                preserve(step, consumer, next)
            }
            is Step.Distinct -> {
                distinct(step, consumer, next)
            }
            is Step.FilterType -> {
                filter(step.accepts(next.value, context), next)
            }
            is Step.Predicate -> {
                filter(step.accepts(next.value, context), next)
            }
            is Step.Minus -> {
                minus(step, consumer, next)
            }
            is Step.Group -> {
                group(step = step, consumer = consumer, next = next)
            }
            Step.WithIndex -> {
                callRecursive(next.indexed())
            }
            is Step.Transform -> {
                transform(step, request, next)
            }
            is Step.ZipTransform -> {
                zipTransform(step, request, next)
            }
            Step.Flatten -> {
                flatten(value = value, consumer = consumer, next = next)
            }
        }
    }

    private fun terminalAction(step: Step.Action, consumer: Consumer, request: Request.Emit): Paths {
        val seed = step.initialAccumulator
        val action = step.schedule.forElement(request.value, request.iteration.isExhaustive)
        val bound = seed?.let { request.demand.accumulatorInput(consumer, it) }
        val demand = if (seed == null) request.demand else request.demand.afterReduction(consumer)
        return mapOf(demand to schedules.withAccumulator(action, bound, context))
    }

    private suspend fun DeepRecursiveScope<Request, Paths>.preserve(
        step: Step.Preserve,
        consumer: Consumer,
        next: Request.Emit,
    ): Paths {
        val downstream = callRecursive(next)
        val selected = if (step.isFilter) merge(listOf(pass(next.demand), downstream)) else downstream
        val effects = step.schedule.takeIf { consumer.hasEffects }
            ?.forElement(next.value, next.iteration.isExhaustive)
        return selected.prepend(effects ?: CallbackSchedule.Skip)
    }

    private fun chargeTake(step: Step.Take, consumer: Consumer, downstream: Paths): Paths = merge(
        downstream.flatMap { (left, schedule) ->
            val continued = left.afterEmission(consumer)
            val states = if (step.isStoppingPrefix) continued + left.stop(consumer) else continued
            listOf(states.associateWith { schedule })
        },
    )

    private fun Request.Emit.indexed(): Request.Emit {
        val group = members ?: GroupMembers(listOf(GroupMember(value)), isExact = true)
        return withGroup(group, demand).copy(origins = recordedOrigins().asMembers())
    }

    private fun Request.Emit.withCapture(read: KtNameReferenceExpression): Request.Emit {
        val retained = members?.expressions.orEmpty() + origins.unresolvedInputs + origins.unresolvedMembers
        val expressions = (retained + listOfNotNull(value)).toSet()
        val captured = members?.run { copy(positions = positions.map { it.capture(read) }) }
        return copy(members = captured, origins = origins.capture(read, expressions))
    }

    private fun terminalPredicate(step: Step.Find, consumer: Consumer, input: Request.Emit): Paths {
        val demand = input.demand
        val pair = input.members?.zipValue?.pair.orEmpty()
        val isAccepted = step.predicate.accepts(input.value, context, pair)
        val paths = when (isAccepted) {
            true -> pass(demand.stop(consumer))
            false -> pass(demand)
            null -> merge(listOf(pass(demand), pass(demand.stop(consumer))))
        }
        val effects = step.schedule.forElement(input.value, input.iteration.isExhaustive)
        return paths.prepend(effects)
    }

    private suspend fun DeepRecursiveScope<Request, Paths>.runningReduce(
        step: Step.RunningReduce,
        consumer: Consumer,
        request: Request.Emit,
        next: Request.Emit,
    ): Paths {
        val demand = next.demand
        val isSeeded = demand.reductionSeeds[consumer]
        val following = next.copy(demand = demand.afterReduction(consumer))
        val initial = step.initial
        return when {
            initial != null -> {
                transform(
                    step = step.operation,
                    request = request,
                    next = following,
                    accumulator = demand.accumulatorInput(consumer, initial),
                )
            }
            isSeeded == true -> {
                transform(step.operation, request, following)
            }
            isSeeded == null -> {
                callRecursive(following)
            }
            else -> {
                merge(listOf(callRecursive(following), transform(step.operation, request, following)))
            }
        }
    }

    private fun collect(request: Request.Emit) {
        request.members?.zipValue?.takeIf { it.pair.isNotEmpty() }?.let { collectedPairs?.add(it) }
        val members = request.members?.expressions.orEmpty()
        nestedValues.addAll(members)
        val origins = request.recordedOrigins()
        unresolvedInputs.addAll(origins.unresolvedInputs)
        unresolvedMembers.addAll(origins.unresolvedMembers)
        hasUnrecordedInputs = hasUnrecordedInputs || origins.hasUnrecordedInputs
        val isOpaque = request.value == null && !request.isUnresolvedInput
        hasUnrecordedMembers = hasUnrecordedMembers || origins.hasUnrecordedMembers
        if (hasElementOrigins) {
            val retained = members + origins.unresolvedInputs + origins.unresolvedMembers
            (retained + listOfNotNull(request.value)).forEach { value ->
                receiverReads.getOrPut(value, ::linkedSetOf).addAll(request.origins.receiverReads[value] ?: setOf(null))
            }
        }
        if (request.value != null || request.isUnresolvedInput) {
            values.add(request.value)
        } else {
            hasUnknownOutput = true
        }
    }

    private suspend fun DeepRecursiveScope<Request, Paths>.distinct(
        step: Step.Distinct,
        consumer: Consumer,
        next: Request.Emit,
    ): Paths {
        val demand = next.demand
        val key = next.value?.sequenceKey(context).takeIf { step.isIdentityKey && !next.iteration.isUnordered }
        val prior = demand.seen[consumer].orEmpty()
        val isWidened = demand.seen.containsKey(consumer) && demand.seen[consumer] == null
        val selected = when {
            key == null || isWidened || prior.size >= MAX_EXACT_UNKNOWN_COUNT -> {
                val possible = if (key == null) demand else demand.copy(seen = demand.seen + (consumer to null))
                merge(listOf(pass(possible), callRecursive(next.copy(demand = possible))))
            }
            key in prior -> {
                pass(demand)
            }
            else -> {
                val seen = prior + key
                val updated = demand.seen + (consumer to seen)
                callRecursive(next.copy(demand = demand.copy(seen = updated)))
            }
        }
        val effects = step.selector.takeIf { consumer.hasEffects }?.forElement(next.value, next.iteration.isExhaustive)
        return selected.prepend(effects ?: CallbackSchedule.Skip)
    }

    private suspend fun DeepRecursiveScope<Request, Paths>.filter(accepts: Boolean?, next: Request.Emit): Paths {
        return when (accepts) {
            true -> callRecursive(next)
            false -> pass(next.demand)
            null -> merge(listOf(pass(next.demand), callRecursive(next)))
        }
    }

    private suspend fun DeepRecursiveScope<Request, Paths>.transform(
        step: Step.Transform,
        request: Request.Emit,
        next: Request.Emit,
        accumulator: AccumulatorInput? = null,
    ): Paths {
        val hasEffects = request.consumer?.hasEffects == true
        val downstream = if (step.isFlattening) consumer(Step.Flatten, next.consumer, hasEffects) else next.consumer
        val following = next.copy(consumer = downstream)
        val paths = step.alternatives.map { alternative ->
            val outputs = alternative.results.map { outcome ->
                transformedOutput(outcome, following, step)
            }
            val invoked = alternative.invoke.takeIf {
                hasEffects
            }?.forElement(request.value, request.iteration.isExhaustive)
            merge(outputs).prepend(schedules.withAccumulator(invoked ?: CallbackSchedule.Skip, accumulator, context))
        }
        return merge(paths)
    }

    private suspend fun DeepRecursiveScope<Request, Paths>.zipTransform(
        step: Step.ZipTransform,
        request: Request.Emit,
        next: Request.Emit,
    ): Paths {
        val pair = request.members?.zipValue ?: ZipValue(isUnresolved = false)
        val alternatives = zipOutputs(step, pair, request.consumer?.hasEffects == true)
        return merge(
            alternatives.map { (value, effect) ->
                callRecursive(next.withZipValue(value)).prepend(effect)
            },
        )
    }

    private fun zipOutputs(
        step: Step.ZipTransform,
        pair: ZipValue,
        effects: Boolean,
    ): List<Pair<ZipValue, SequenceSchedule>> {
        val alternatives = step.alternatives.flatMap { transform ->
            val schedule = if (effects) transform.zipCall(pair.pair) else CallbackSchedule.Skip
            transform.zipResults(pair.pair).map { it to schedule }
        }
        if (alternatives.isNotEmpty() && !step.hasUnknown) return alternatives
        val origins = pair.pair.fold(SequenceOrigins.EMPTY) { sources, value ->
            sources + value.opaqueOutputOrigins(context, step.hasCallbackOutput)
        }
        val unknown = ZipValue(isUnresolved = false, origins = origins, hasRecordedSources = true)
        return alternatives + (unknown to CallbackSchedule.Skip)
    }

    private fun ZipTransformation.zipResults(pair: List<ZipValue>): List<ZipValue> = results.flatMap { result ->
        val parameter = (result as? KtNameReferenceExpression)?.referencedVariable(context)
        val slot = parameters.indexOfFirst { it != null && it.original == parameter?.original }
        val operand = pair.getOrNull(slot)
        when {
            slot < 0 -> listOf(ZipValue(result))
            operand == null -> listOf(ZipValue(isUnresolved = false))
            else -> operand.projections()
        }
    }.ifEmpty { listOf(ZipValue(isUnresolved = false)) }

    private fun ZipValue.projections(): List<ZipValue> {
        val remainder = copy(candidates = emptySet())
        val alternatives = when {
            isUnresolved && isOpaque -> {
                val unresolved = ZipValue(origins = origins.inputsOnly())
                val opaque = remainder.copy(isUnresolved = false, origins = origins.withoutInputs())
                listOf(unresolved, opaque)
            }
            candidates.isEmpty() || isOpaque || isUnresolved || nested.isNotEmpty() -> {
                listOf(remainder)
            }
            else -> {
                emptyList()
            }
        }
        return candidates.map { ZipValue(it, origins = origins.forValue(it)) } + alternatives
    }

    private fun ZipTransformation.zipCall(operands: List<ZipValue>): SequenceSchedule {
        val matched = parameters.zip(operands).mapNotNull { (parameter, operand) ->
            parameter?.let { it to operand }
        }
        val bindings = matched.mapNotNull { (parameter, operand) -> operand.expression?.let { parameter to it } }
        val possible = matched.mapNotNull { (parameter, operand) ->
            operand.candidates.takeIf { it.isNotEmpty() }?.let { parameter to it }
        }.toMap()
        val binding = bindings.firstOrNull()
        val dispatchReceiver = if (hasUnboundDispatchReceiver) operands.firstOrNull().receiverInput() else null
        val input = if (binding == null && possible.isEmpty() && dispatchReceiver == null) {
            null
        } else {
            CallbackInput(
                parameter = binding?.first,
                expression = binding?.second,
                additionalExpressions = bindings.drop(1).toMap(),
                possibleExpressions = possible,
                dispatchReceiver = dispatchReceiver,
            )
        }
        return schedules.invoke(
            body = target.body,
            isConsumedResult = true,
            input = input,
            origin = target.origin,
        )
    }

    private fun ZipValue?.receiverInput(): CallbackReceiverInput {
        val expressions = this?.candidates.orEmpty() + listOfNotNull(this?.expression)
        return CallbackReceiverInput(
            expressions = expressions,
            isUnknown = expressions.isEmpty() || this?.isUnresolved == true || this?.isOpaque == true,
        )
    }

    private suspend fun DeepRecursiveScope<Request, Paths>.transformedOutput(
        output: Output,
        next: Request.Emit,
        step: Step.Transform,
    ): Paths = when (output) {
        Output.Dropped -> {
            pass(next.demand)
        }
        Output.Input -> {
            nullableEmission(next, step.isNullDropping)
        }
        Output.Unknown -> {
            val inputs = next.members?.expressions.orEmpty() + listOfNotNull(next.value)
            val opaque = next.copy(
                value = null,
                isUnresolvedInput = false,
                members = null,
                origins = next.recordedOrigins().asOpaqueOutput(inputs, context, step.hasCallbackOutput),
                hasRecordedSources = true,
            )
            nullableEmission(opaque, step.isNullDropping)
        }
        is Output.Value -> {
            val emitted = next.copy(value = output.expression, members = null, origins = SequenceOrigins.EMPTY)
            nullableEmission(emitted, step.isNullDropping)
        }
    }

    private suspend fun DeepRecursiveScope<Request, Paths>.nullableEmission(
        next: Request.Emit,
        dropsNull: Boolean,
    ): Paths = when {
        !dropsNull -> callRecursive(next)
        next.value?.isNullLiteral() == true -> pass(next.demand)
        next.value.mayBeNull(context) -> merge(listOf(pass(next.demand), callRecursive(next)))
        else -> callRecursive(next)
    }

    private suspend fun DeepRecursiveScope<Request, Paths>.minus(
        step: Step.Minus,
        consumer: Consumer,
        next: Request.Emit,
    ): Paths {
        val demand = next.demand
        val isMatch = next.value?.sequenceKey(context)?.let { step.values?.contains(it) }
        val isRemoved = consumer in demand.removed
        if (isRemoved || step.values?.isEmpty() == true || isMatch == false) return callRecursive(next)

        val afterDrop = if (step.isSingle) demand.recordRemoval(consumer) else demand
        val isMaybeRemoved = consumer in demand.mayHaveRemoved
        return if (isMatch == true && !isMaybeRemoved) {
            pass(afterDrop)
        } else {
            val kept = if (isMatch == true) next.copy(demand = afterDrop) else next
            merge(listOf(pass(afterDrop), callRecursive(kept)))
        }
    }

    private suspend fun DeepRecursiveScope<Request, Paths>.group(
        step: Step.Group,
        consumer: Consumer,
        next: Request.Emit,
    ): Paths {
        val demand = next.demand
        val size = step.size
        val stride = step.stride
        val cursor = demand.windows[consumer] ?: Window()
        val boundedSize = size?.takeIf { it <= MAX_EXACT_UNKNOWN_COUNT }
        val isUnordered = next.iteration.isUnordered ||
            cursor.candidates != null
        val member = next.windowMember()
        return if (isUnordered || boundedSize == null || stride == null) {
            val candidates = cursor.possibleMembers() + member
            val after = demand.copy(windows = demand.windows + (consumer to Window(candidates = candidates)))
            val emitted = next.withWindow(GroupMembers(candidates.toList(), isExact = false), after)
            merge(listOf(pass(after), callRecursive(emitted)))
        } else {
            val (pending, ready) = cursor.advance(boundedSize, stride, member)
            val after = demand.copy(windows = demand.windows + (consumer to pending))
            if (ready == null) {
                pass(after)
            } else {
                callRecursive(next.withWindow(GroupMembers(ready, isExact = true), after))
            }
        }
    }

    private fun Request.Emit.windowMember(): GroupMember {
        val expression = value
        val isOpaque = expression == null && !isUnresolvedInput
        val source = when {
            isOpaque -> {
                val recorded = recordedOrigins().asMembers()
                recorded.copy(unresolvedMembers = recorded.unresolvedMembers + members?.expressions.orEmpty())
            }
            expression == null -> {
                val recorded = recordedOrigins()
                SequenceOrigins(
                    unresolvedInputs = recorded.unresolvedInputs + recorded.unresolvedMembers,
                    receiverReads = recorded.receiverReads,
                    hasUnrecordedInputs = recorded.hasUnrecordedInputs || recorded.hasUnrecordedMembers,
                )
            }
            hasElementOrigins -> {
                // Record a direct origin explicitly so joining it with a captured origin keeps both.
                val reads = origins.receiverReads[expression] ?: setOf(null)
                SequenceOrigins(receiverReads = mapOf(expression to reads))
            }
            else -> {
                SequenceOrigins.EMPTY
            }
        }
        return GroupMember(expression, source, isOpaque)
    }

    private fun Request.Emit.withWindow(group: GroupMembers, after: Demand): Request.Emit =
        withGroup(group, after).copy(origins = group.windowOrigins())

    private fun Request.Emit.withGroup(group: GroupMembers, after: Demand): Request.Emit =
        copy(value = null, isUnresolvedInput = false, members = group, demand = after, hasRecordedSources = true)

    private suspend fun DeepRecursiveScope<Request, Paths>.complete(paths: Paths, request: Request.Consume): Paths {
        if (!request.consumer.needsCompletion(request.boundary)) return paths
        val finished = paths.map { (demand, prior) ->
            val finish = Request.Finish(
                consumer = request.consumer,
                boundary = request.boundary,
                iteration = request.iteration,
                demand = demand,
            )
            callRecursive(finish).prepend(prior)
        }
        return merge(finished)
    }

    private suspend fun DeepRecursiveScope<Request, Paths>.finish(request: Request.Finish): Paths {
        val consumer = request.consumer
        val demand = request.demand
        if (consumer == null || consumer == request.boundary) return pass(demand)
        val hasPartialWindows = (consumer.step as? Step.Group)?.hasPartialWindows == true
        val window = demand.windows[consumer].takeIf { hasPartialWindows }
        val unknown = window?.candidates?.takeIf { it.isNotEmpty() }?.let {
            GroupMembers(it.toList(), isExact = false)
        }
        val groups = window?.open.orEmpty().map { GroupMembers(it, isExact = true) } + listOfNotNull(unknown)
        val released = demand.release(consumer).associate { state ->
            state.copy(
                windows = state.windows - consumer,
                seen = state.seen - consumer,
                removed = state.removed - consumer,
                mayHaveRemoved = state.mayHaveRemoved - consumer,
                reductionSeeds = state.reductionSeeds - consumer,
            ) to CallbackSchedule.Skip
        }
        val flushed = groups.fold<_, Paths>(released) { paths, group ->
            val options = paths.map { (left, earlier) ->
                val pending = request.pendingGroup(group, consumer.downstream, left)
                val emitted = if (left.isSatisfied) pass(left) else callRecursive(pending)
                emitted.prepend(earlier)
            }
            merge(options)
        }
        val completed = flushed.map { (left, prior) ->
            callRecursive(request.copy(consumer = consumer.downstream, demand = left)).prepend(prior)
        }
        return merge(completed)
    }

    private suspend fun DeepRecursiveScope<Request, Paths>.flatten(
        value: KtExpression?,
        consumer: Consumer,
        next: Request.Emit,
    ): Paths {
        val members = next.members
        if (members != null) {
            val grouped = Producer.Values(
                elements = members.positions.map { it.asElement(next.origins) },
                isMutable = !members.isExact,
            )
            return callRecursive(nestedRequest(grouped, consumer, next))
        }
        val source = KtPsiUtil.deparenthesize(value)
        return if (source == null || !active.add(source)) {
            if (source != null) cutoffs++
            callRecursive(next.copy(value = null))
        } else {
            val consumed = callRecursive(nestedRequest(producer(source), consumer, next))
            active.remove(source)
            consumed
        }
    }

    private fun SequenceSchedule.forElement(value: KtExpression?, isExhaustive: Boolean): SequenceSchedule {
        val isInteger = value is KtConstantExpression && value.text.toIntOrNull() != null
        val isRelevant = hasElementOrigins || isExhaustive && isInteger
        return if (value != null && isRelevant) {
            schedules.map(this) { invocation ->
                val input = invocation.input?.copy(expression = value)
                schedules.invoke(
                    body = invocation.body,
                    isConsumedResult = invocation.isConsumedResult,
                    input = input,
                    origin = invocation.origin,
                )
            }
        } else {
            this
        }
    }

    private fun Paths.prepend(before: SequenceSchedule): Paths =
        mapValues { (_, schedule) -> schedules.chain(before, schedule) }

    private fun merge(paths: List<Paths>, joinUnorderedWindows: Boolean = false): Paths =
        schedules.mergePaths(paths, joinUnorderedWindows)
}

private fun CallbackSchedules<KtFunction>.mergePaths(paths: List<Paths>, joinWindows: Boolean): Paths {
    val single = paths.singleOrNull()
    if (single != null && !joinWindows) return single
    val entries = paths.flatMap { it.entries }
    val partitions = entries.groupBy { it.key.isSatisfied }
    val merged = partitions.values.flatMap { partition ->
        demandGroups(partition, joinWindows).map { alternatives ->
            val demands = alternatives.map { it.key }.distinct()
            val demand = demands.singleOrNull() ?: joinDemands(demands)
            demand to choice(alternatives.map { it.value })
        }
    }
    return merged.groupBy({ it.first }, { it.second }).mapValues { (_, options) -> choice(options) }
}

private fun demandGroups(
    entries: List<Map.Entry<Demand, SequenceSchedule>>,
    joinUnorderedWindows: Boolean,
): Collection<List<Map.Entry<Demand, SequenceSchedule>>> {
    val exact = entries.groupBy { if (joinUnorderedWindows) it.key.withoutWindowCandidates() else it.key }
    if (exact.size <= MAX_DEMAND_STATES) return exact.values
    val counts = entries.groupBy { it.key.remaining to it.key.exhausted }
    val caps = entries.firstOrNull()?.run { key.remaining }.orEmpty()
    val downstream = caps.keys.firstOrNull { cap ->
        caps[cap]?.maximum != null &&
            generateSequence(cap.downstream) { it.downstream }.all { caps[it]?.maximum == null }
    }
    val byDownstream = entries.groupBy { it.key.remaining[downstream] }
    return when {
        counts.size <= MAX_DEMAND_STATES -> counts.values
        byDownstream.size <= MAX_DEMAND_STATES -> byDownstream.values
        else -> listOf(entries)
    }
}

private fun nestedRequest(producer: Producer, consumer: Consumer, next: Request.Emit): Request.Consume {
    // A nested traversal keeps its own order unless a downstream buffer reorders its outputs.
    val buffers = next.iteration.unorderedBuffers
    val isReordered = buffers.isNotEmpty() && generateSequence(next.consumer) { it.downstream }.any { it in buffers }
    return Request.Consume(
        producer = producer,
        consumer = next.consumer,
        iteration = next.iteration.copy(hasEffects = consumer.hasEffects, isUnordered = isReordered),
        demand = next.demand,
        boundary = next.consumer,
    )
}

private fun Request.Consume.repeating(candidates: List<KtExpression?>): Request.Repeated {
    return Request.Repeated(
        candidates = candidates,
        consumer = consumer,
        iteration = iteration.copy(isUnordered = true),
        demand = demand,
    )
}

private fun Request.Consume.emitting(value: KtExpression?): Request.Emit =
    Request.Emit(value = value, consumer = consumer, iteration = iteration, demand = demand)

private fun Request.Repeated.emitting(value: KtExpression?): Request.Emit = Request.Emit(
    value = value,
    consumer = consumer,
    iteration = iteration,
    demand = demand,
    isUnresolvedInput = members == null,
    members = members,
    origins = value?.let(origins::forValue) ?: origins,
    hasRecordedSources = members != null,
)

private fun Request.Emit.recordedOrigins(): SequenceOrigins {
    val recorded = origins.forUnresolved(value == null && isUnresolvedInput)
    val isUnlocated = value == null && !isUnresolvedInput && !hasRecordedSources &&
        members?.expressions.isNullOrEmpty() && origins.unresolvedMembers.isEmpty()
    return if (isUnlocated) recorded.copy(hasUnrecordedMembers = true) else recorded
}

private fun Element.sourceOrigins(): SequenceOrigins =
    if (isSpread && expression != null) origins + SequenceOrigins(unresolvedInputs = setOf(expression)) else origins

private fun Request.Emit.withOpaqueMembers(known: Set<KtExpression>?): Request.Emit = if (known == null) {
    this
} else {
    copy(
        members = GroupMembers(known.map { GroupMember(it) }, isExact = false),
        isUnresolvedInput = false,
        hasRecordedSources = true,
    )
}

private fun Request.Consume.mayRepeat(): Boolean =
    demand.remaining.isEmpty() && !iteration.isExhaustive && !consumer.needsCompletion(null)

private fun Demand.afterReduction(consumer: Consumer): Demand =
    copy(reductionSeeds = reductionSeeds + (consumer to true))

private fun Demand.accumulatorInput(consumer: Consumer, initial: FoldSeed): AccumulatorInput =
    initial.accumulatorInput(reductionSeeds[consumer])

private fun Demand.hasLargeCountSpace(): Boolean {
    val finite = remaining.values.mapNotNull { it.maximum }.filter { it > 0 }
    val bound = MAX_DEMAND_STATES.toLong() + 1
    val combinations = finite.fold(1L) { product, count -> (product * (count.toLong() + 1)).coerceAtMost(bound) }
    return finite.size > 1 && combinations >= bound
}

private fun Demand.largeRemaining(): Map<Consumer, Remaining> =
    remaining.filterValues { count -> count.maximum?.let { it > MAX_EXACT_UNKNOWN_COUNT } == true }

private fun Demand.hasLargeRemaining(): Boolean = largeRemaining().isNotEmpty()

private fun Demand.restoreReplayCounts(large: Map<Consumer, Remaining>): Demand = if (large.isEmpty()) {
    this
} else {
    copy(
        remaining = remaining.mapValues { (consumer, count) ->
            val originalMaximum = large[consumer]?.maximum
            if (originalMaximum != null && count.maximum == null) count.copy(maximum = originalMaximum) else count
        },
        replayWidened = replayWidened - large.keys,
    )
}

private fun Consumer?.needsCompletion(boundary: Consumer?): Boolean =
    generateSequence(this) { it.downstream }.takeWhile { it != boundary }.any { consumer ->
        consumer.step is Step.Group || consumer.step is Step.Distinct || consumer.step is Step.Minus ||
            consumer.step is Step.RunningReduce
    }

private fun Demand.limit(consumer: Consumer, count: Int): Demand = if (count == 0) {
    stop(consumer)
} else {
    copy(remaining = remaining + (consumer to Remaining.exact(count)))
}

private fun Demand.afterEmission(consumer: Consumer): List<Demand> {
    val left = remaining.getValue(consumer)
    val maximum = left.maximum
    return when {
        maximum == null && consumer in replayWidened -> {
            listOf(this, stop(consumer))
        }
        maximum == null -> {
            listOf(this)
        }
        else -> {
            val continuing = Remaining((left.minimum - 1).coerceAtLeast(1), maximum - 1)
            val next = copy(remaining = remaining + (consumer to continuing))
            listOfNotNull(next.takeIf { maximum > 1 }, stop(consumer).takeIf { left.minimum <= 1 })
        }
    }
}

private fun pass(demand: Demand): Paths = mapOf(demand to CallbackSchedule.Skip)

private fun Demand.stop(consumer: Consumer): Demand =
    copy(remaining = remaining + (consumer to Remaining.exact(0)), exhausted = exhausted + consumer)

// A widened stopped state guarantees that some cap in exhausted is zero. Releasing one of
// those caps can permit progress, but only when every remaining cap also admits a positive count.
private fun Demand.release(consumer: Consumer): List<Demand> {
    val state = copy(
        remaining = remaining - consumer,
        exhausted = exhausted - consumer,
        replayWidened = replayWidened - consumer,
    )
    return if (consumer !in exhausted || state.exhausted.isEmpty()) {
        listOf(state)
    } else {
        val live = state.copy(
            remaining = state.remaining.mapValues { (_, count) ->
                count.copy(minimum = count.minimum.coerceAtLeast(1))
            },
            exhausted = emptySet(),
        )
        listOfNotNull(state, live.takeIf { state.remaining.values.none { count -> count.maximum == 0 } })
    }
}

// Repeated unordered inputs share their possible members before exploring another emission.
private fun Demand.withoutWindowCandidates(): Demand = if (windows.isEmpty()) {
    this
} else {
    copy(
        windows = windows.mapValues { (_, window) ->
            if (window.candidates != null) Window(candidates = emptySet()) else window
        },
    )
}

private fun Demand.recordRemoval(consumer: Consumer): Demand =
    copy(removed = removed + consumer, mayHaveRemoved = mayHaveRemoved - consumer)

private fun Request.Finish.pendingGroup(group: GroupMembers, consumer: Consumer?, demand: Demand): Request =
    if (group.isExact) {
        Request.Emit(
            value = null,
            consumer = consumer,
            iteration = iteration,
            demand = demand,
            isUnresolvedInput = false,
            members = group,
            origins = group.windowOrigins(),
            hasRecordedSources = true,
        )
    } else {
        Request.Repeated(
            candidates = listOf(null),
            consumer = consumer,
            iteration = iteration,
            demand = demand,
            members = group,
            origins = group.windowOrigins(),
        )
    }

private fun joinDemands(demands: List<Demand>): Demand {
    val caps = demands.flatMap { it.remaining.keys }.toSet()
    val remaining = caps.associateWith { cap ->
        val counts = demands.map { it.remaining[cap] ?: Remaining.exact(UNKNOWN_REMAINING) }
        val upper = counts.mapNotNull { it.maximum }
        val maximum = upper.maxOrNull().takeIf { upper.size == counts.size }
        Remaining(counts.minOf { it.minimum }, maximum)
    }
    val windows = demands.flatMap { it.windows.keys }.toSet().associateWith { key ->
        val options = demands.map { it.windows[key] }.distinct()
        options.singleOrNull() ?: Window(candidates = options.filterNotNull().flatMap { it.possibleMembers() }.toSet())
    }
    val seen = demands.flatMap { it.seen.keys }.toSet().associateWith { key ->
        val isUnknown = demands.any { demand -> key in demand.seen && demand.seen[key] == null }
        val known = demands.map { it.seen[key].orEmpty() }.distinct().singleOrNull()
        known.takeUnless { isUnknown }
    }
    val removed = demands.map { it.removed }.reduceOrNull(Set<Consumer>::intersect).orEmpty()
    val maybe = demands.flatMap { it.removed + it.mayHaveRemoved }.toSet() - removed
    return Demand(
        remaining = remaining,
        exhausted = demands.flatMap { it.exhausted }.toSet(),
        windows = windows,
        seen = seen,
        removed = removed,
        mayHaveRemoved = maybe,
        reductionSeeds = demands.flatMap { it.reductionSeeds.keys }.toSet().associateWith { consumer ->
            demands.all { it.reductionSeeds[consumer] == true }
        },
        replayWidened = demands.flatMap { it.replayWidened }.toSet(),
    )
}
