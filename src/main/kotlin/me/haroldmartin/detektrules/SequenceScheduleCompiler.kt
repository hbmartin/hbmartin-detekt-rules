package me.haroldmartin.detektrules

import me.haroldmartin.detektrules.SequenceCallbacks.Compilation
import me.haroldmartin.detektrules.SequenceCallbacks.Element
import me.haroldmartin.detektrules.SequenceCallbacks.Output
import me.haroldmartin.detektrules.SequenceCallbacks.Producer
import me.haroldmartin.detektrules.SequenceCallbacks.Step
import org.jetbrains.kotlin.psi.KtConstantExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.resolve.BindingContext

@Suppress("UseDataClass")
private class Consumer(val step: Step, val downstream: Consumer?, val hasEffects: Boolean)
private data class ConsumerKey(val step: Step, val downstream: Consumer?, val hasEffects: Boolean)

// A cap is scoped to its producer. An outer cap remains active while an inner producer emits.
private data class Demand(
    val remaining: Map<Consumer, Int> = emptyMap(),
    val minimum: Map<Consumer, Int> = emptyMap(),
    val windows: Map<Consumer, Window> = emptyMap(),
    val seen: Map<Consumer, Set<SequenceKey>?> = emptyMap(),
    val removed: Set<Consumer> = emptySet(),
    val mayHaveRemoved: Set<Consumer> = emptySet(),
) {
    val isSatisfied get() = 0 in remaining.values
}

private data class Window(
    val open: List<List<KtExpression?>> = emptyList(),
    val untilStart: Int = 0,
    val candidates: Set<KtExpression?>? = null,
) {
    fun possibleMembers(): Set<KtExpression?> = candidates ?: open.flatten().toSet()

    fun advance(size: Int, stride: Int, value: KtExpression?): WindowAdvance {
        val opened = open + listOfNotNull(emptyList<KtExpression?>().takeIf { untilStart == 0 })
        val grown = opened.map { it + value }
        val ready = grown.firstOrNull()?.takeIf { it.size == size }
        val nextStart = if (untilStart == 0) stride - 1 else untilStart - 1
        return WindowAdvance(Window(grown.drop(if (ready == null) 0 else 1), nextStart), ready)
    }
}

private data class WindowAdvance(val pending: Window, val ready: List<KtExpression?>?)

private data class GroupMembers(val elements: List<KtExpression?>, val isExact: Boolean)


private data class Iteration(
    val hasEffects: Boolean = true,
    val isUnordered: Boolean = false,
    val isExhaustive: Boolean = false,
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
    ) : Request

    data class Finish(
        val consumer: Consumer?,
        val boundary: Consumer?,
        val iteration: Iteration,
        val demand: Demand,
    ) : Request

    data class Repeated(
        val candidates: List<KtExpression?>,
        val consumer: Consumer?,
        val iteration: Iteration,
        val demand: Demand,
        val members: GroupMembers? = null,
    ) : Request
}

// Paths with the same demand share future iteration.
private typealias Paths = Map<Demand, SequenceSchedule>

private const val MAX_EXACT_UNKNOWN_COUNT = 32
private const val UNKNOWN_REMAINING = -1
private const val MAX_DEMAND_STATES = 64

@Suppress("AvoidMutableCollections", "TooManyFunctions")
internal class SequenceScheduleCompiler(
    private val context: BindingContext,
    private val schedules: CallbackSchedules<KtFunction>,
    private val producer: (KtExpression) -> Producer,
) {
    private val consumers = mutableMapOf<ConsumerKey, Consumer>()
    private val compiled = mutableMapOf<Request, Paths>()
    private val active = mutableSetOf<KtExpression>()
    private val values = mutableSetOf<KtExpression?>()
    private val nestedValues = mutableSetOf<KtExpression>()

    @Suppress("AvoidVarsExceptWithDelegate")
    private var hasUnknownOutput = false

    @Suppress("AvoidVarsExceptWithDelegate")
    private var cutoffs = 0

    @Suppress("AvoidVarsExceptWithDelegate")
    private var requests = 0

    fun compile(producer: Producer, step: Step?, mode: StreamIteration): Compilation {
        val iteration = Iteration(isExhaustive = mode == StreamIteration.EXHAUSTIVE)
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
                }
                if (cutoffs == before) compiled[request] = result
                result
            }
        }
        val action = step?.let { consumer(it, null, iteration.hasEffects) }
        val cap = when (mode) {
            StreamIteration.SINGLE -> {
                Step.Take(1)
            }
            StreamIteration.LOOP -> {
                Step.Take(UNKNOWN_REMAINING, isStoppingPrefix = true)
            }
            StreamIteration.MAY_STOP, StreamIteration.EXHAUSTIVE -> {
                null
            }
        }
        val terminal = cap?.let { consumer(it, action, iteration.hasEffects) }
        val activeLimit = terminal?.let { mapOf(it to cap.count) }.orEmpty()
        val demand = Demand(remaining = activeLimit)
        val request = Request.Consume(
            producer = producer,
            consumer = terminal ?: action,
            iteration = iteration,
            demand = demand,
        )
        val result = visit(request)
        val materialized = MaterializedSequenceValues(
            expressions = values.filterNotNull().toSet(),
            hasUnresolvedInput = null in values,
            hasUnknownOutput = hasUnknownOutput,
            nestedExpressions = nestedValues.toSet(),
        )
        return Compilation(schedules.choice(result.values), materialized, requests)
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
                val unordered = iteration.isUnordered && !producer.hasEquivalentPositions()
                val order = iteration.copy(isUnordered = unordered || producer.isMutable)
                val ordered = request.copy(iteration = order)
                complete(emissions(producer.elements, ordered), ordered)
            }
            is Producer.Alternatives -> {
                merge(producer.paths.map { callRecursive(request.copy(producer = it)) })
            }
            is Producer.Concatenated -> {
                concatenate(producer, request)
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

    private fun Producer.Values.hasEquivalentPositions(): Boolean {
        val key = elements.firstOrNull()?.expression?.sequenceKey(context)
        return key != null && elements.all { !it.isSpread && !it.isOptional && it.expression?.sequenceKey(context) == key }
    }

    private suspend fun DeepRecursiveScope<Request, Paths>.consumeStage(
        producer: Producer.Stage,
        request: Request.Consume,
    ): Paths {
        val next = consumer(producer.step, request.consumer, request.iteration.hasEffects)
        val demand = request.demand
        val take = (producer.step as? Step.Take)?.count
        val required = take?.let { demand.copy(remaining = demand.remaining + (next to it)) } ?: demand
        val upstream = request.copy(producer = producer.upstream, consumer = next, demand = required)
        val result = callRecursive(upstream)
        return if (take == null) {
            result
        } else {
            val withoutLimit = result.map { (left, schedule) ->
                mapOf(left.copy(remaining = left.remaining - next, minimum = left.minimum - next) to schedule)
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
        val iteration = request.iteration.copy(hasEffects = false, isUnordered = true)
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
            val candidates = elements.map { it.expression.takeUnless { _ -> it.isSpread } }
            callRecursive(request.repeating(candidates))
        }
        else -> {
            elements.fold(pass(request.demand)) { prefix, item ->
                merge(
                    prefix.map { (left, before) ->
                        val result = when {
                            left.isSatisfied -> {
                                pass(left)
                            }
                            item.isSpread -> {
                                callRecursive(request.copy(demand = left).repeating(listOf(null)))
                            }
                            else -> {
                                val emitted = callRecursive(request.copy(demand = left).emitting(item.expression))
                                if (item.isOptional) merge(listOf(emitted, pass(left))) else emitted
                            }
                        }
                        merge(listOf(result, stopPaths(left))).prepend(before)
                    },
                )
            }
        }
    }

    private suspend fun DeepRecursiveScope<Request, Paths>.repeat(request: Request.Repeated): Paths {
        val demand = request.demand
        val large = demand.remaining.filterValues { it > MAX_EXACT_UNKNOWN_COUNT }
        if (large.isNotEmpty()) {
            return widen(request, large)
        }
        val next = merge(request.candidates.map { callRecursive(request.emitting(it)) })
        return repeatEmissions(next, request)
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
        return merge(listOf(mapOf(demand to skipped), stopPaths(demand)) + paths)
    }

    // Summarize large opaque runs without widening a smaller active limit on the same stream.
    private suspend fun DeepRecursiveScope<Request, Paths>.widen(
        request: Request.Repeated,
        large: Map<Consumer, Int>,
    ): Paths {
        val widened = request.demand.copy(
            remaining = request.demand.remaining + large.mapValues { UNKNOWN_REMAINING },
            minimum = request.demand.minimum - large.keys,
        )
        val paths = callRecursive(request.copy(demand = widened))
        return merge(
            paths.flatMap { (left, schedule) ->
                val stillOpen = left.copy(
                    remaining = left.remaining + large,
                    minimum = left.minimum + request.demand.minimum.filterKeys { it in large },
                )
                val exhausted = stillOpen.copy(
                    remaining = stillOpen.remaining + large.mapValues { 0 },
                    minimum = stillOpen.minimum - large.keys,
                )
                listOf(mapOf(stillOpen to schedule), mapOf(exhausted to schedule))
            },
        )
    }

    private suspend fun DeepRecursiveScope<Request, Paths>.emit(request: Request.Emit): Paths {
        val (value, consumer, iteration) = request
        val demand = request.demand
        val next = request.copy(consumer = consumer?.downstream)
        return when (val step = consumer?.step) {
            null -> {
                pass(demand)
            }
            Step.Collect -> {
                collect(request)
                pass(demand)
            }
            is Step.Action -> {
                mapOf(demand to step.schedule.forElement(value.takeIf { iteration.isExhaustive }))
            }
            is Step.Take -> {
                val downstream = callRecursive(next)
                chargeTake(step, consumer, downstream)
            }
            is Step.Preserve -> {
                val downstream = callRecursive(next)
                val selected = if (step.isFilter) {
                    merge(listOf(pass(demand), downstream))
                } else {
                    downstream
                }
                selected.prepend(step.schedule.takeIf { consumer.hasEffects } ?: CallbackSchedule.Skip)
            }
            is Step.Distinct -> {
                distinct(step, consumer, next)
            }
            is Step.FilterType -> {
                filter(next.value.matchesType(step.type, context), next)
            }
            is Step.Predicate -> {
                filter(step.accepts(next.value, context), next)
            }
            is Step.Minus -> {
                minus(step, consumer, next)
            }
            is Step.Group -> {
                group(step = step, consumer = consumer, next = next, value = value)
            }
            is Step.Transform -> {
                transform(step, request, next)
            }
            Step.Flatten -> {
                flatten(value = value, consumer = consumer, next = next)
            }
        }
    }

    private fun chargeTake(step: Step.Take, consumer: Consumer, downstream: Paths): Paths = merge(
        downstream.flatMap { (left, schedule) ->
            val continued = mapOf(afterEmission(left, consumer) to schedule)
            if (step.isStoppingPrefix) {
                val stopped = stop(left, consumer)
                listOf(continued, mapOf(stopped to schedule))
            } else {
                listOf(continued)
            }
        },
    )

    private fun collect(request: Request.Emit) {
        nestedValues.addAll(request.members?.elements.orEmpty().filterNotNull())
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
        return selected.prepend(step.selector.takeIf { consumer.hasEffects } ?: CallbackSchedule.Skip)
    }

    private suspend fun DeepRecursiveScope<Request, Paths>.filter(
        accepts: Boolean?,
        next: Request.Emit,
    ): Paths {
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
    ): Paths {
        val hasEffects = request.consumer?.hasEffects == true
        val downstream = if (step.isFlattening) consumer(Step.Flatten, next.consumer, hasEffects) else next.consumer
        val following = next.copy(consumer = downstream)
        val paths = step.alternatives.map { alternative ->
            val outputs = alternative.results.map { outcome ->
                transformedOutput(outcome, following, step.isNullDropping)
            }
            val invoked = alternative.invoke.takeIf {
                hasEffects
            }?.forElement(request.value.takeIf { request.iteration.isExhaustive })
            merge(outputs).prepend(invoked ?: CallbackSchedule.Skip)
        }
        return merge(paths)
    }

    private suspend fun DeepRecursiveScope<Request, Paths>.transformedOutput(
        output: Output,
        next: Request.Emit,
        isNullDropping: Boolean,
    ): Paths = when (output) {
        Output.Dropped -> {
            pass(next.demand)
        }
        Output.Input -> {
            nullableEmission(next, isNullDropping)
        }
        Output.Unknown -> {
            nullableEmission(next.copy(value = null, isUnresolvedInput = false, members = null), isNullDropping)
        }
        is Output.Value -> {
            nullableEmission(next.copy(value = output.expression, members = null), isNullDropping)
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
        val key = next.value?.sequenceKey(context)
        return when {
            consumer in demand.removed || step.values?.isEmpty() == true -> {
                callRecursive(next)
            }
            key != null && step.values != null && key !in step.values -> {
                callRecursive(next)
            }
            else -> {
                val afterDrop = if (step.isSingle) {
                    demand.copy(removed = demand.removed + consumer, mayHaveRemoved = demand.mayHaveRemoved - consumer)
                } else {
                    demand
                }
                if (key == null || step.values == null || consumer in demand.mayHaveRemoved) {
                    val kept = if (consumer in demand.mayHaveRemoved && key != null && step.values != null) {
                        next.copy(demand = afterDrop)
                    } else {
                        next
                    }
                    merge(listOf(pass(afterDrop), callRecursive(kept)))
                } else {
                    pass(afterDrop)
                }
            }
        }
    }

    private suspend fun DeepRecursiveScope<Request, Paths>.group(
        step: Step.Group,
        consumer: Consumer,
        next: Request.Emit,
        value: KtExpression?,
    ): Paths {
        val demand = next.demand
        val size = step.size
        val stride = step.stride
        val cursor = demand.windows[consumer] ?: Window()
        val boundedSize = size?.takeIf { it <= MAX_EXACT_UNKNOWN_COUNT }
        val isUnordered = next.iteration.isUnordered ||
            cursor.candidates != null
        return if (isUnordered || boundedSize == null || stride == null) {
            val candidates = cursor.possibleMembers() + value
            val after = demand.copy(windows = demand.windows + (consumer to Window(candidates = candidates)))
            val emitted = next.withGroup(GroupMembers(candidates.toList(), isExact = false), after)
            merge(listOf(pass(after), callRecursive(emitted)))
        } else {
            val (pending, ready) = cursor.advance(boundedSize, stride, value)
            val after = demand.copy(windows = demand.windows + (consumer to pending))
            if (ready == null) pass(after) else callRecursive(next.withGroup(GroupMembers(ready, isExact = true), after))
        }
    }

    private fun Request.Emit.withGroup(group: GroupMembers, after: Demand): Request.Emit =
        copy(value = null, isUnresolvedInput = false, members = group, demand = after)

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
        val remaining = demand.copy(
            remaining = demand.remaining - consumer,
            minimum = demand.minimum - consumer,
            windows = demand.windows - consumer,
            seen = demand.seen - consumer,
            removed = demand.removed - consumer,
            mayHaveRemoved = demand.mayHaveRemoved - consumer,
        )
        val flushed = groups.fold(pass(remaining)) { paths, group ->
            val options = paths.map { (left, earlier) ->
                emitPendingGroup(group, request, consumer.downstream, left).prepend(earlier)
            }
            merge(options)
        }
        val completed = flushed.map { (left, prior) ->
            callRecursive(request.copy(consumer = consumer.downstream, demand = left)).prepend(prior)
        }
        return merge(completed)
    }

    private suspend fun DeepRecursiveScope<Request, Paths>.emitPendingGroup(
        group: GroupMembers,
        request: Request.Finish,
        consumer: Consumer?,
        demand: Demand,
    ): Paths {
        return when {
            demand.isSatisfied -> pass(demand)
            group.isExact -> {
                callRecursive(
                    Request.Emit(
                        value = null,
                        consumer = consumer,
                        iteration = request.iteration,
                        demand = demand,
                        isUnresolvedInput = false,
                        members = group,
                    ),
                )
            }
            else -> {
                callRecursive(
                    Request.Repeated(
                        candidates = listOf(null),
                        consumer = consumer,
                        iteration = request.iteration,
                        demand = demand,
                        members = group,
                    ),
                )
            }
        }
    }

    private suspend fun DeepRecursiveScope<Request, Paths>.flatten(
        value: KtExpression?,
        consumer: Consumer,
        next: Request.Emit,
    ): Paths {
        val members = next.members
        if (members != null) {
            val grouped = Producer.Values(
                elements = members.elements.map { Element(it, isSpread = false) },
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

    private fun nestedRequest(producer: Producer, consumer: Consumer, next: Request.Emit): Request.Consume =
        Request.Consume(
            producer = producer,
            consumer = next.consumer,
            iteration = next.iteration.copy(hasEffects = consumer.hasEffects),
            demand = next.demand,
            boundary = next.consumer,
        )

    private fun SequenceSchedule.forElement(value: KtExpression?): SequenceSchedule =
        if (value is KtConstantExpression && value.text.toIntOrNull() != null) {
            schedules.map(this) { schedules.invoke(it.body, it.isConsumedResult, value) }
        } else {
            this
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

    private fun Request.Repeated.emitting(value: KtExpression?): Request.Emit =
        Request.Emit(
            value = value,
            consumer = consumer,
            iteration = iteration,
            demand = demand,
            isUnresolvedInput = members == null,
            members = members,
        )

    private fun Request.Consume.mayRepeat(): Boolean =
        demand.remaining.isEmpty() && !iteration.isExhaustive && !consumer.needsCursor()

    private fun Consumer?.needsCursor(): Boolean = generateSequence(this) { it.downstream }.any {
        it.step is Step.Group || it.step is Step.Distinct || it.step is Step.Minus
    }

    private fun Consumer?.needsCompletion(boundary: Consumer?): Boolean =
        generateSequence(this) { it.downstream }.takeWhile { it != boundary }.any {
            it.step is Step.Group || it.step is Step.Distinct || it.step is Step.Minus
        }

    private fun afterEmission(demand: Demand, at: Consumer): Demand {
        val left = demand.remaining.getValue(at)
        val minimum = demand.minimum[at]
        val nextMinimum = if (minimum == null || left <= 1) {
            demand.minimum - at
        } else {
            demand.minimum + (at to (minimum - 1).coerceAtLeast(0))
        }
        return if (left == UNKNOWN_REMAINING) {
            demand
        } else {
            demand.copy(remaining = demand.remaining + (at to left - 1), minimum = nextMinimum)
        }
    }

    private fun pass(demand: Demand): Paths = mapOf(demand to CallbackSchedule.Skip)

    private fun Paths.prepend(before: SequenceSchedule): Paths =
        mapValues { (_, schedule) -> schedules.chain(before, schedule) }

    private fun stop(demand: Demand, consumer: Consumer): Demand =
        demand.copy(remaining = demand.remaining + (consumer to 0), minimum = demand.minimum - consumer)

    private fun stopPaths(demand: Demand): Paths =
        demand.minimum.filterValues { it == 0 }.keys.associate { stop(demand, it) to CallbackSchedule.Skip }

    private fun merge(paths: List<Paths>): Paths {
        val grouped = paths.asSequence().flatMap { it.entries.asSequence() }.groupBy({ it.key }, { it.value })
        if (grouped.size <= MAX_DEMAND_STATES) return grouped.mapValues { schedules.choice(it.value) }
        val counts = grouped.entries.groupBy { it.key.remaining }
        val widened = if (counts.size <= MAX_DEMAND_STATES) counts.values else listOf(grouped.entries.toList())
        return widened.associate { entries ->
            val demands = entries.map { it.key }
            joinDemands(demands) to schedules.choice(entries.flatMap { it.value })
        }
    }
}

private fun joinDemands(demands: List<Demand>): Demand {
    val limits = demands.flatMap { it.remaining.keys }.toSet()
    val remaining = limits.associateWith { key ->
        val counts = demands.map { it.remaining[key] ?: UNKNOWN_REMAINING }
        if (UNKNOWN_REMAINING in counts) UNKNOWN_REMAINING else counts.maxOrNull() ?: UNKNOWN_REMAINING
    }
    val minimum = limits.associateWith { key ->
        demands.mapNotNull { it.minimum[key] ?: it.remaining[key]?.takeIf { left -> left >= 0 } }
            .minOrNull()
            ?: UNKNOWN_REMAINING
    }.filter { (key, lower) -> lower >= 0 && lower != remaining[key] }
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
        minimum = minimum,
        windows = windows,
        seen = seen,
        removed = removed,
        mayHaveRemoved = maybe,
    )
}
