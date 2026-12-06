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

@Suppress("UseDataClass")
private class Consumer(val step: Step, val downstream: Consumer?, val hasEffects: Boolean)
private data class ConsumerKey(val step: Step, val downstream: Consumer?, val hasEffects: Boolean)

// A cap is scoped to its producer. An outer cap remains active while an inner producer emits.
private data class Demand(val remaining: Map<Consumer, Int> = emptyMap()) {
    val isSatisfied get() = 0 in remaining.values
}

private data class Iteration(
    val isSingle: Boolean,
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
    ) : Request

    data class Emit(
        val value: KtExpression?,
        val consumer: Consumer?,
        val iteration: Iteration,
        val demand: Demand,
        val isUnresolvedInput: Boolean = true,
    ) : Request

    data class Repeated(
        val candidates: List<KtExpression?>,
        val consumer: Consumer?,
        val iteration: Iteration,
        val demand: Demand,
    ) : Request
}

// Merge only paths with the same remaining demand. Their future iteration can then be shared.
private typealias Paths = Map<Demand, SequenceSchedule>

private const val MAX_EXACT_UNKNOWN_COUNT = 32
private const val UNKNOWN_REMAINING = -1

@Suppress("AvoidMutableCollections", "TooManyFunctions")
internal class SequenceScheduleCompiler(
    private val schedules: CallbackSchedules<KtFunction>,
    private val producer: (KtExpression) -> Producer,
) {
    private val consumers = mutableMapOf<ConsumerKey, Consumer>()
    private val compiled = mutableMapOf<Request, Paths>()
    private val active = mutableSetOf<KtExpression>()
    private val values = mutableSetOf<KtExpression?>()

    @Suppress("AvoidVarsExceptWithDelegate")
    private var cutoffs = 0

    @Suppress("AvoidVarsExceptWithDelegate")
    private var requests = 0

    fun compile(producer: Producer, step: Step?, mode: StreamIteration): Compilation {
        val iteration = Iteration(mode == StreamIteration.SINGLE, isExhaustive = mode == StreamIteration.EXHAUSTIVE)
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
                    is Request.Repeated -> repeat(request)
                }
                if (cutoffs == before) compiled[request] = result
                result
            }
        }
        val terminal = step?.let { consumer(it, null, iteration.hasEffects) }
        val result = visit(
            Request.Consume(producer = producer, consumer = terminal, iteration = iteration, demand = Demand()),
        )
        val materialized = MaterializedSequenceValues(values.filterNotNull().toSet(), null in values)
        return Compilation(schedules.choice(result.values), materialized, requests)
    }

    private fun consumer(step: Step, downstream: Consumer?, hasEffects: Boolean): Consumer =
        consumers.getOrPut(ConsumerKey(step, downstream, hasEffects)) { Consumer(step, downstream, hasEffects) }

    private suspend fun DeepRecursiveScope<Request, Paths>.consume(request: Request.Consume): Paths {
        val (producer, consumer, iteration) = request
        val demand = request.demand
        if (demand.isSatisfied) return pass(demand)
        return when (producer) {
            Producer.Unknown -> {
                callRecursive(request.repeating(listOf(null)))
            }
            is Producer.Values -> {
                val order = iteration.copy(isUnordered = iteration.isUnordered || producer.isMutable)
                emissions(producer.elements, request.copy(iteration = order))
            }
            is Producer.Alternatives -> {
                merge(producer.paths.map { callRecursive(request.copy(producer = it)) })
            }
            is Producer.Cyclic -> {
                consumeCycle(producer, request)
            }
            is Producer.Stage -> {
                val next = consumer(producer.step, consumer, iteration.hasEffects)
                val take = (producer.step as? Step.Take)?.count
                val required = take?.let { demand.copy(remaining = demand.remaining + (next to it)) } ?: demand
                val upstream = request.copy(producer = producer.upstream, consumer = next, demand = required)
                val result = callRecursive(upstream)
                if (take == null) {
                    result
                } else {
                    val withoutLimit = result.map { (left, schedule) ->
                        mapOf(left.copy(remaining = left.remaining - next) to schedule)
                    }
                    merge(withoutLimit)
                }
            }
            is Producer.Buffer -> {
                val emitted = request.copy(
                    producer = producer.upstream,
                    iteration = iteration.copy(hasEffects = false, isUnordered = true),
                )
                val downstream = callRecursive(emitted)
                if (iteration.hasEffects) {
                    val drain = callRecursive(
                        Request.Consume(
                            producer = producer.upstream,
                            consumer = null,
                            iteration = Iteration(isSingle = false),
                            demand = Demand(),
                        ),
                    )
                    val prefix = schedules.chain(schedules.choice(drain.values), schedules.repeat(producer.compare))
                    downstream.prepend(prefix)
                } else {
                    downstream
                }
            }
        }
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
                iteration = Iteration(isSingle = false),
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
        request.iteration.isUnordered || request.demand.remaining.isEmpty() && !request.iteration.isExhaustive -> {
            val candidates = elements.map { it.expression.takeUnless { _ -> it.isSpread } }
            callRecursive(request.repeating(candidates))
        }
        else -> {
            elements.fold(pass(request.demand)) { prefix, item ->
                merge(
                    prefix.map { (left, before) ->
                        val result = when {
                            left.isSatisfied -> pass(left)
                            item.isSpread -> callRecursive(request.copy(demand = left).repeating(listOf(null)))
                            else -> callRecursive(request.copy(demand = left).emitting(item.expression))
                        }
                        result.prepend(before)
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
        return if (request.iteration.isSingle) next else repeatEmissions(next, request)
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
        large: Map<Consumer, Int>,
    ): Paths {
        val widened = request.demand.copy(remaining = request.demand.remaining + large.mapValues { UNKNOWN_REMAINING })
        val paths = callRecursive(request.copy(demand = widened))
        return merge(
            paths.flatMap { (left, schedule) ->
                val stillOpen = left.copy(remaining = left.remaining + large)
                val exhausted = stillOpen.copy(remaining = stillOpen.remaining + large.mapValues { 0 })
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
                if (value != null || request.isUnresolvedInput) values.add(value)
                pass(demand)
            }
            is Step.Action -> {
                mapOf(demand to step.schedule.forElement(value.takeIf { iteration.isExhaustive }))
            }
            is Step.Take -> {
                val downstream = callRecursive(next)
                merge(downstream.map { (left, schedule) -> mapOf(afterEmission(left, consumer) to schedule) })
            }
            is Step.Preserve -> {
                val downstream = callRecursive(next)
                val selected = if (step.isFilter && !iteration.isSingle) {
                    merge(listOf(pass(demand), downstream))
                } else {
                    downstream
                }
                selected.prepend(step.schedule.takeIf { consumer.hasEffects } ?: CallbackSchedule.Skip)
            }
            is Step.Transform -> {
                transform(step, request, next)
            }
            Step.Flatten -> {
                flatten(value, consumer, next)
            }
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
            if (isNullDropping && next.value?.isNullLiteral() == true) {
                pass(next.demand)
            } else {
                callRecursive(next)
            }
        }
        Output.Unknown -> {
            val unresolved = next.copy(value = null, isUnresolvedInput = false)
            val emitted = callRecursive(unresolved)
            if (isNullDropping) merge(listOf(pass(next.demand), emitted)) else emitted
        }
        is Output.Value -> {
            callRecursive(next.copy(value = output.expression))
        }
    }

    private suspend fun DeepRecursiveScope<Request, Paths>.flatten(
        value: KtExpression?,
        consumer: Consumer,
        next: Request.Emit,
    ): Paths {
        val source = KtPsiUtil.deparenthesize(value)
        if (source == null || !active.add(source)) {
            if (source != null) cutoffs++
            return callRecursive(next.copy(value = null))
        }
        val nested = Request.Consume(
            producer = producer(source),
            consumer = next.consumer,
            iteration = next.iteration.copy(hasEffects = consumer.hasEffects),
            demand = next.demand,
        )
        val consumed = callRecursive(nested)
        active.remove(source)
        return consumed
    }

    private fun SequenceSchedule.forElement(value: KtExpression?): SequenceSchedule =
        if (value is KtConstantExpression && value.text.toIntOrNull() != null) {
            schedules.map(this) { schedules.invoke(it.body, it.isConsumedResult, value) }
        } else {
            this
        }

    private fun Request.Consume.repeating(candidates: List<KtExpression?>): Request.Repeated =
        Request.Repeated(candidates = candidates, consumer = consumer, iteration = iteration, demand = demand)

    private fun Request.Consume.emitting(value: KtExpression?): Request.Emit =
        Request.Emit(value = value, consumer = consumer, iteration = iteration, demand = demand)

    private fun Request.Repeated.emitting(value: KtExpression?): Request.Emit =
        Request.Emit(value = value, consumer = consumer, iteration = iteration, demand = demand)

    private fun afterEmission(demand: Demand, at: Consumer): Demand {
        val left = demand.remaining.getValue(at)
        return if (left == UNKNOWN_REMAINING) demand else demand.copy(remaining = demand.remaining + (at to left - 1))
    }

    private fun pass(demand: Demand): Paths = mapOf(demand to CallbackSchedule.Skip)

    private fun Paths.prepend(before: SequenceSchedule): Paths =
        mapValues { (_, schedule) -> schedules.chain(before, schedule) }

    private fun merge(paths: List<Paths>): Paths = paths
        .flatMap { it.entries }
        .groupBy({ it.key }, { it.value })
        .mapValues { (_, schedulesForDemand) -> schedules.choice(schedulesForDemand) }
}
