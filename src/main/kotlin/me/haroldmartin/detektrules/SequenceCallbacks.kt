package me.haroldmartin.detektrules

import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtDeclarationWithBody
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.calls.model.ResolvedCall
import org.jetbrains.kotlin.resolve.calls.util.getResolvedCall

// Push each consumer to the point where its input is emitted. A nested producer has its own iteration.
@Suppress("AvoidMutableCollections")
internal class SequenceCallbacks(
    private val context: BindingContext,
    private val schedules: CallbackSchedules<KtFunction>,
    private val functions: (KtExpression) -> CallbackTargets,
    private val inputs: (KtExpression) -> Collection<KtExpression>,
) {
    private sealed interface Producer {
        data object Unknown : Producer
        class Values(val elements: List<KtExpression?>) : Producer
        class Alternatives(val paths: List<Producer>) : Producer
        class Stage(val upstream: Producer, val step: Step) : Producer
        class Buffer(val upstream: Producer, val compare: Schedule) : Producer
    }

    private sealed interface Step {
        class Action(val schedule: Schedule) : Step
        class Preserve(val schedule: Schedule, val isFilter: Boolean) : Step
        class Transform(val alternatives: List<Transformation>, val isFlattening: Boolean) : Step
        data object Flatten : Step
    }

    private data class Transformation(val invoke: Schedule, val results: List<KtExpression?>)

    @Suppress("UseDataClass")
    private class Consumer(val step: Step, val downstream: Consumer? = null, val hasEffects: Boolean = true)
    private data class Iteration(val isSingle: Boolean, val hasEffects: Boolean = true)

    private sealed interface Request {
        data class Consume(val producer: Producer, val consumer: Consumer?, val iteration: Iteration) : Request
        data class Emit(val value: KtExpression?, val consumer: Consumer?, val iteration: Iteration) : Request
    }

    private val producers = mutableMapOf<KtExpression, Producer>()

    fun consume(expression: KtExpression, action: Schedule, isSingle: Boolean): Schedule {
        val consumer = Consumer(Step.Action(action)).takeUnless { action == CallbackSchedule.Skip }
        val expanding = mutableSetOf<Pair<KtExpression, Consumer?>>()
        val compiled = mutableMapOf<Request, Schedule>()
        val visit = DeepRecursiveFunction<Request, Schedule> { request ->
            compiled[request] ?: when (request) {
                is Request.Consume -> consume(request)
                is Request.Emit -> emit(request, expanding)
            }.also { compiled[request] = it }
        }
        return visit(Request.Consume(producer(expression), consumer, Iteration(isSingle)))
    }

    private fun producer(expression: KtExpression): Producer {
        val seen = mutableSetOf<KtExpression>()
        val walk = DeepRecursiveFunction<KtExpression, Producer> { source ->
            val value = KtPsiUtil.deparenthesize(source) ?: source
            producers[value] ?: if (!seen.add(value)) {
                Producer.Unknown
            } else {
                val call = (value as? KtCallExpression)?.getResolvedCall(context)
                val result = if (call == null) {
                    alternatives(inputs(value).map { callRecursive(it) })
                } else {
                    produce(call, inputs(value))
                }
                producers[value] = result
                result
            }
        }
        return walk(expression)
    }

    private suspend fun DeepRecursiveScope<KtExpression, Producer>.produce(
        call: ResolvedCall<*>,
        sources: Collection<KtExpression>,
    ): Producer = when (call.callbackName) {
        in STREAM_FACTORIES -> {
            val arguments = call.valueArguments.values.flatMap { it.arguments }
            val elements = arguments.map { it.getArgumentExpression().takeIf { _ -> it.getSpreadElement() == null } }
            // A mutable collection can gain elements after it is made.
            Producer.Values(if (call.callbackName in MUTABLE_FACTORIES) elements + null else elements)
        }
        in STREAM_ADAPTERS -> {
            call.expressionReceiver?.let { callRecursive(it) } ?: Producer.Unknown
        }
        else -> {
            if (call.isSequenceStage) stage(call) else alternatives(sources.map { callRecursive(it) })
        }
    }

    private suspend fun DeepRecursiveScope<KtExpression, Producer>.stage(call: ResolvedCall<*>): Producer {
        val receiver = call.expressionReceiver?.let { callRecursive(it) } ?: Producer.Unknown
        val others = call.valueArguments.filterKeys { it.original.type.fqNameString == SEQUENCE }
            .values
            .flatMap { it.arguments }
            .mapNotNull { it.getArgumentExpression() }
        val sources = listOf(receiver) + others.map { callRecursive(it) }
        val upstream = alternatives(sources)
        return attach(call, upstream)
    }

    private fun attach(call: ResolvedCall<*>, upstream: Producer): Producer {
        val targets = call.callbackArguments(context).map(functions).combined()
        val name = call.callbackName
        val count = call.arguments().firstOrNull()?.integerValue(context)
        val action = targets.schedule(schedules)
        return when {
            name == "kotlin.sequences.take" && count != null && count <= 0 -> {
                Producer.Values(emptyList())
            }
            name in BUFFERED -> {
                val paths = (upstream as? Producer.Alternatives)?.paths ?: listOf(upstream)
                alternatives(paths.map { Producer.Buffer(it, action) })
            }
            name in TRANSFORM || name in FLAT_MAP -> {
                val modeled = targets.functions.map { body ->
                    val results = (body as? KtDeclarationWithBody)?.resultExpressions(context).orEmpty()
                    Transformation(schedules.invoke(body, isConsumedResult = true), results.ifEmpty { listOf(null) })
                }
                val unknown = Transformation(CallbackSchedule.Skip, listOf(null))
                val paths = modeled + listOfNotNull(unknown.takeIf { targets.hasUnknown || modeled.isEmpty() })
                Producer.Stage(upstream, Step.Transform(paths, name in FLAT_MAP))
            }
            name == "kotlin.sequences.flatten" -> {
                Producer.Stage(upstream, Step.Flatten)
            }
            else -> {
                Producer.Stage(upstream, Step.Preserve(action, name in FILTERS))
            }
        }
    }

    private suspend fun DeepRecursiveScope<Request, Schedule>.consume(request: Request.Consume): Schedule {
        val (producer, consumer, iteration) = request
        return when (producer) {
            Producer.Unknown -> {
                emissions(listOf(null), consumer, iteration)
            }
            is Producer.Values -> {
                emissions(producer.elements, consumer, iteration)
            }
            is Producer.Alternatives -> {
                schedules.choice(producer.paths.map { callRecursive(request.copy(producer = it)) })
            }
            is Producer.Stage -> {
                val next = Consumer(producer.step, consumer, iteration.hasEffects)
                callRecursive(Request.Consume(producer.upstream, next, iteration))
            }
            is Producer.Buffer -> {
                val emitted = Request.Consume(producer.upstream, consumer, iteration.copy(hasEffects = false))
                val downstream = callRecursive(emitted)
                if (iteration.hasEffects) {
                    val drain = callRecursive(Request.Consume(producer.upstream, null, Iteration(isSingle = false)))
                    schedules.chain(drain, schedules.chain(schedules.repeat(producer.compare), downstream))
                } else {
                    downstream
                }
            }
        }
    }

    private suspend fun DeepRecursiveScope<Request, Schedule>.emissions(
        values: List<KtExpression?>,
        consumer: Consumer?,
        iteration: Iteration,
    ): Schedule {
        val paths = values.map { callRecursive(Request.Emit(it, consumer, iteration)) }
        val step = schedules.choice(paths.ifEmpty { listOf(CallbackSchedule.Skip) })
        return if (iteration.isSingle) step else schedules.repeat(step)
    }

    private suspend fun DeepRecursiveScope<Request, Schedule>.emit(
        request: Request.Emit,
        expanding: MutableSet<Pair<KtExpression, Consumer?>>,
    ): Schedule {
        val (value, consumer, iteration) = request
        val next = request.copy(consumer = consumer?.downstream)
        return when (val step = consumer?.step) {
            null -> {
                CallbackSchedule.Skip
            }
            is Step.Action -> {
                step.schedule
            }
            is Step.Preserve -> {
                val downstream = callRecursive(next)
                val selected = if (step.isFilter && !iteration.isSingle) {
                    schedules.choice(listOf(CallbackSchedule.Skip, downstream))
                } else {
                    downstream
                }
                schedules.chain(step.schedule.takeIf { consumer.hasEffects } ?: CallbackSchedule.Skip, selected)
            }
            is Step.Transform -> {
                val paths = step.alternatives.map { alternative ->
                    val emitted = if (step.isFlattening) {
                        Consumer(Step.Flatten, next.consumer, consumer.hasEffects)
                    } else {
                        next.consumer
                    }
                    val paths = alternative.results.map { callRecursive(next.copy(value = it, consumer = emitted)) }
                    val outcome = schedules.choice(paths)
                    val invoke = alternative.invoke.takeIf { consumer.hasEffects } ?: CallbackSchedule.Skip
                    schedules.chain(invoke, outcome)
                }
                schedules.choice(paths)
            }
            Step.Flatten -> {
                val key = value?.let { it to next.consumer }
                if (key != null && expanding.add(key)) {
                    val nested = Request.Consume(
                        producer = producer(key.first),
                        consumer = next.consumer,
                        iteration = iteration.copy(hasEffects = consumer.hasEffects),
                    )
                    val consumed = callRecursive(nested)
                    expanding.remove(key)
                    consumed
                } else {
                    callRecursive(next.copy(value = null))
                }
            }
        }
    }

    private fun alternatives(paths: List<Producer>): Producer {
        val distinct = paths.distinct()
        return distinct.singleOrNull() ?: if (distinct.isEmpty()) {
            Producer.Unknown
        } else {
            Producer.Alternatives(distinct)
        }
    }
}

private typealias Schedule = CallbackSchedule<KtFunction>

private val STREAM_FACTORIES = ELEMENT_CONTAINER_FACTORIES + "kotlin.sequences.emptySequence"
private val MUTABLE_FACTORIES = setOf("arrayListOf", "hashSetOf", "linkedSetOf", "mutableListOf", "mutableSetOf")
    .map { "kotlin.collections.$it" }
    .toSet()
private val STREAM_ADAPTERS = setOf(
    "kotlin.sequences.asIterable",
    "kotlin.collections.asSequence",
    "kotlin.sequences.asSequence",
)
private val TRANSFORM = sequenceNames("map", "mapNotNull", "mapIndexed", "mapIndexedNotNull")
private val FLAT_MAP = sequenceNames("flatMap", "flatMapIndexed")
private val BUFFERED = sequenceNames("sorted", "sortedDescending", "sortedBy", "sortedByDescending", "sortedWith")
private val FILTERS = sequenceNames("filter", "filterNot", "filterIndexed", "filterNotNull", "drop", "dropWhile")

private fun sequenceNames(vararg names: String): Set<String> = names.map { "kotlin.sequences.$it" }.toSet()

// The lazy sources a call iterates now: the Sequence or Iterable receiver of an eager stdlib call, and any Sequence
// argument of a call that does not itself build a lazy pipeline.
internal fun ResolvedCall<*>.consumedStreams(context: BindingContext): List<KtExpression> {
    val name = callbackName
    val receiverType = resultingDescriptor.declaredReceiverType?.fqNameString
    val isLazy = isSequenceStage || name in DEFERRED_CALLS || name in PACKAGING_CALLS || name in LAZY_VIEWS
    val isReceiverConsumed = when {
        isLazy -> false
        name.startsWith("kotlin.sequences.") -> receiverType == SEQUENCE
        name.startsWith("kotlin.collections.") -> receiverType == ITERABLE && canConsumeIterable(context)
        else -> false
    }
    val arguments = valueArguments.filterKeys { it.original.type.fqNameString == SEQUENCE }
        .values
        .flatMap { it.arguments }
        .mapNotNull { it.getArgumentExpression() }
    return listOfNotNull(expressionReceiver.takeIf { isReceiverConsumed }) + arguments.takeUnless { isLazy }.orEmpty()
}

private fun ResolvedCall<*>.canConsumeIterable(context: BindingContext): Boolean {
    val count = arguments().firstOrNull()?.integerValue(context)
    return callbackName != "kotlin.collections.take" || count == null || count > 0
}

private const val ITERABLE = "kotlin.collections.Iterable"
private val LAZY_VIEWS = setOf(
    "kotlin.collections.Iterable.iterator",
    "kotlin.collections.asIterable",
    "kotlin.collections.asSequence",
    "kotlin.collections.withIndex",
    "kotlin.sequences.Sequence.iterator",
)
