package me.haroldmartin.detektrules

import me.haroldmartin.detektrules.SequenceCallbacks.Element
import me.haroldmartin.detektrules.SequenceCallbacks.Output
import me.haroldmartin.detektrules.SequenceCallbacks.Producer
import me.haroldmartin.detektrules.SequenceCallbacks.Step
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.resolve.BindingContext

internal data class ZipValue(
    val expression: KtExpression? = null,
    val isUnresolved: Boolean = expression == null,
    val nested: Set<KtExpression> = emptySet(),
    val pair: List<ZipValue> = emptyList(),
    val candidates: Set<KtExpression> = emptySet(),
    val isOpaque: Boolean = expression == null && !isUnresolved,
)

internal fun zippedValue(left: ZipValue, right: ZipValue): ZipValue = ZipValue(
    isUnresolved = false,
    nested = left.contained() + right.contained(),
    pair = listOf(left, right),
)

internal fun List<ZipValue>.summarizePairValues(): ZipValue {
    val left = mapNotNull { it.pair.firstOrNull() }.summarizeValues()
    val right = mapNotNull { it.pair.getOrNull(1) }.summarizeValues()
    return zippedValue(left, right)
}

private fun List<ZipValue>.summarizeValues(): ZipValue = distinct().singleOrNull() ?: ZipValue(
    isUnresolved = any(ZipValue::isUnresolved),
    nested = flatMap { it.nested }.toSet(),
    candidates = flatMap { it.candidates + listOfNotNull(it.expression) }.toSet(),
    isOpaque = any(ZipValue::isOpaque),
)

private fun ZipValue.contained(): Set<KtExpression> = nested + candidates + listOfNotNull(expression)

// The cursor separates iterator initialization, lookahead, and consumption of a ready value.
@Suppress("AvoidMutableCollections", "TooManyFunctions", "LargeClass")
internal class SequenceZipIterator(
    private val context: BindingContext,
    private val schedules: CallbackSchedules<KtFunction>,
    private val bind: (SequenceSchedule, KtExpression?) -> SequenceSchedule,
    private val summarize: (Producer, Int?, Boolean) -> SequenceCallbacks.Compilation,
    private val zipTransform: (Step.ZipTransform, ZipValue, Boolean) -> List<Pair<ZipValue, SequenceSchedule>>,
) {
    // State identity avoids recursive hashing for chains of stages.
    @Suppress("UseDataClass")
    sealed interface Cursor {
        data object End : Cursor
        class Values(val elements: List<Element>, val index: Int = 0) : Cursor
        class Staged(
            val source: Cursor,
            val step: Step,
            val hasEffects: Boolean,
            val remaining: Int? = (step as? Step.Take)?.count,
            val seen: Set<SequenceKey> = emptySet(),
        ) : Cursor
        class Append(val current: Cursor, val remaining: List<Producer>, val hasEffects: Boolean) : Cursor
        class Zip(val left: Cursor, val right: Cursor) : Cursor
        class Candidates(
            val values: List<ZipValue>,
            val check: SequenceSchedule = CallbackSchedule.Skip,
            val advance: SequenceSchedule = CallbackSchedule.Skip,
        ) : Cursor
    }

    data class Opened(val cursor: Cursor, val effects: SequenceSchedule = CallbackSchedule.Skip)

    data class Ready(
        val value: ZipValue,
        val after: Cursor,
        val effects: SequenceSchedule = CallbackSchedule.Skip,
    )

    data class Probe(
        val ready: Ready?,
        val effects: SequenceSchedule = CallbackSchedule.Skip,
        val isWidened: Boolean = false,
    )

    private data class Open(val producer: Producer, val hasEffects: Boolean)
    private data class StagePosition(
        val source: Cursor,
        val step: Step,
        val hasEffects: Boolean,
        val remaining: Int?,
        val seen: Set<SequenceKey>,
    )

    private val openings = mutableMapOf<Open, List<Opened>>()
    private val probes = mutableMapOf<Cursor, List<Probe>>()
    private val counts = mutableMapOf<Producer, Int?>()
    private val stages = mutableMapOf<StagePosition, Cursor.Staged>()
    private val pairs = mutableMapOf<Pair<Cursor, Cursor>, Cursor.Zip>()

    @Suppress("AvoidVarsExceptWithDelegate")
    var requests = 0
        private set

    private val open = DeepRecursiveFunction<Open, List<Opened>> { request ->
        openings[request] ?: initialize(request).also { options ->
            requests++
            openings[request] = options
        }
    }

    private val check = DeepRecursiveFunction<Cursor, List<Probe>> { cursor ->
        probes[cursor] ?: probe(cursor).also { options ->
            requests++
            probes[cursor] = options
        }
    }

    private val limit = DeepRecursiveFunction<Producer, Int?> { producer ->
        if (producer in counts) counts[producer] else upperBound(producer).also { counts[producer] = it }
    }

    private val lookahead = DeepRecursiveFunction<Producer, SequenceSchedule> { producer ->
        when (producer) {
            is Producer.Stage -> {
                when {
                    (producer.step as? Step.Take)?.count == 0 -> CallbackSchedule.Skip
                    producer.step.doesLookahead() -> summarize(producer, 1, true).schedule.possibleEffects()
                    else -> callRecursive(producer.upstream)
                }
            }
            is Producer.Alternatives -> {
                schedules.choice(producer.paths.map { callRecursive(it) })
            }
            is Producer.Concatenated -> {
                schedules.choice(producer.inputs.map { callRecursive(it) })
            }
            is Producer.Zipped -> {
                val left = callRecursive(producer.left)
                schedules.choice(listOf(left, schedules.chain(left, callRecursive(producer.right))))
            }
            is Producer.Prefetch -> {
                callRecursive(producer.upstream)
            }
            is Producer.Cyclic -> {
                summarize(producer, 1, true).schedule.possibleEffects()
            }
            is Producer.Values, is Producer.Buffer, is Producer.Snapshot, Producer.Unknown -> {
                CallbackSchedule.Skip
            }
        }
    }

    fun open(producer: Producer, effects: Boolean): List<Opened> = open(Open(producer, effects))

    fun checkPair(left: Cursor, right: Cursor): List<Probe> {
        val checks = check(left)
        val leftReady = checks.filter { it.ready != null }
        val leftStopped = checks.filter { it.ready == null }
        val rightChecks = if (leftReady.isEmpty()) emptyList() else check(right)
        val combinations = leftReady.size.toLong() * rightChecks.size + leftStopped.size
        return if (combinations <= MAX_TRACKED_POSITIONS) {
            check(pair(left, right))
        } else {
            leftStopped + summarizePair(leftReady, rightChecks)
        }
    }

    private fun summarizePair(left: List<Probe>, right: List<Probe>): List<Probe> {
        val leftProbe = schedules.choice(left.map(Probe::effects))
        val (rightReady, rightStopped) = right.partition { it.ready != null }
        val failed = schedules.chain(leftProbe, schedules.choice(rightStopped.map(Probe::effects)))
        val leftConsumed = schedules.choice(left.mapNotNull { it.ready?.effects })
        val rightConsumed = schedules.choice(rightReady.mapNotNull { it.ready?.effects })
        val consumed = schedules.chain(leftConsumed, rightConsumed)
        val leftValue = left.mapNotNull { it.ready?.value }.summarizeValues()
        val rightValue = rightReady.mapNotNull { it.ready?.value }.summarizeValues()
        val ready = Ready(zippedValue(leftValue, rightValue), Cursor.End, consumed)
        val probed = schedules.chain(leftProbe, schedules.choice(rightReady.map(Probe::effects)))
        return listOfNotNull(
            Probe(null, failed).takeIf { rightStopped.isNotEmpty() },
            Probe(ready, probed, isWidened = true).takeIf { left.isNotEmpty() && rightReady.isNotEmpty() },
        )
    }

    private fun pair(left: Cursor, right: Cursor): Cursor.Zip =
        pairs.getOrPut(left to right) { Cursor.Zip(left, right) }

    fun maximum(producer: Producer): Int? = limit(producer)

    // After widening a zip suffix, preserve a possible final hasNext without introducing any
    // next-only effects from the operands' outer stages.
    fun failedCheck(producer: Producer.Zipped): SequenceSchedule {
        val left = lookahead(producer.left)
        val right = lookahead(producer.right)
        return schedules.choice(listOf(left, schedules.chain(left, right)))
    }

    private fun SequenceSchedule.possibleEffects(): SequenceSchedule = schedules.repeat(schedules.choice(invocations()))

    private fun Step.doesLookahead(): Boolean = when (this) {
        is Step.Preserve -> isFilter
        is Step.Transform -> isFlattening || isNullDropping
        is Step.Distinct, is Step.FilterType, is Step.Predicate, is Step.Group, is Step.Minus, Step.Flatten -> true
        is Step.Action, is Step.Take, is Step.ZipTransform, Step.Collect, Step.WithIndex -> false
    }

    private suspend fun DeepRecursiveScope<Producer, Int?>.upperBound(producer: Producer): Int? = when (producer) {
        is Producer.Values -> {
            producer.elements.size.takeUnless { producer.isMutable || producer.elements.any(Element::isSpread) }
        }
        is Producer.Stage -> {
            producer.step.upperBound(callRecursive(producer.upstream))
        }
        is Producer.Alternatives -> {
            val bounds = producer.paths.map { callRecursive(it) }
            bounds.filterNotNull().maxOrNull().takeIf { null !in bounds }
        }
        is Producer.Concatenated -> {
            val sizes = producer.inputs.map { callRecursive(it) }
            val total = sizes.filterNotNull().sumOf(Int::toLong)
            total.toInt().takeIf { null !in sizes && total <= Int.MAX_VALUE }
        }
        is Producer.Zipped -> {
            listOfNotNull(callRecursive(producer.left), callRecursive(producer.right)).minOrNull()
        }
        is Producer.Buffer -> {
            callRecursive(producer.upstream)
        }
        is Producer.Prefetch -> {
            callRecursive(producer.upstream)
        }
        is Producer.Snapshot -> {
            callRecursive(producer.upstream)
        }
        is Producer.Cyclic, Producer.Unknown -> {
            null
        }
    }

    private fun Step.upperBound(upstream: Int?): Int? = when (this) {
        is Step.Take -> listOfNotNull(count, upstream).minOrNull()
        is Step.Transform -> upstream.takeUnless { isFlattening }
        Step.Flatten -> null
        is Step.Action, is Step.Preserve, is Step.Distinct, is Step.FilterType, is Step.Predicate, is Step.Minus,
        is Step.Group, is Step.ZipTransform, Step.WithIndex, Step.Collect,
        -> upstream
    }

    @Suppress("CyclomaticComplexMethod")
    private suspend fun DeepRecursiveScope<Open, List<Opened>>.initialize(request: Open): List<Opened> {
        val (producer, hasEffects) = request
        val options = when (producer) {
            Producer.Unknown -> {
                listOf(Opened(Cursor.Candidates(listOf(ZipValue()))))
            }
            is Producer.Values -> {
                listOf(Opened(valuesCursor(producer)))
            }
            is Producer.Alternatives -> {
                producer.paths.flatMap { callRecursive(request.copy(producer = it)) }
            }
            is Producer.Concatenated -> {
                listOf(Opened(Cursor.Append(Cursor.End, producer.inputs, hasEffects)))
            }
            is Producer.Snapshot -> {
                callRecursive(Open(producer.upstream, false))
            }
            is Producer.Stage -> {
                openStage(producer, hasEffects)
            }
            is Producer.Zipped -> {
                val left = callRecursive(Open(producer.left, hasEffects))
                val right = callRecursive(Open(producer.right, hasEffects))
                left.flatMap { a ->
                    right.map { b -> Opened(pair(a.cursor, b.cursor), schedules.chain(a.effects, b.effects)) }
                }
            }
            is Producer.Buffer -> {
                openBuffer(producer, hasEffects)
            }
            is Producer.Prefetch -> {
                openPrefetch(producer, hasEffects)
            }
            is Producer.Cyclic -> {
                listOf(Opened(approximate(producer, hasEffects)))
            }
        }
        return if (options.size <= MAX_TRACKED_POSITIONS) options else listOf(Opened(approximate(producer, hasEffects)))
    }

    private suspend fun DeepRecursiveScope<Open, List<Opened>>.openStage(
        producer: Producer.Stage,
        hasEffects: Boolean,
    ): List<Opened> = when {
        (producer.step as? Step.Take)?.count == 0 -> {
            listOf(Opened(Cursor.End))
        }
        producer.hasModeledPulls() -> {
            callRecursive(Open(producer.upstream, hasEffects)).map {
                it.copy(cursor = Cursor.Staged(it.cursor, producer.step, hasEffects))
            }
        }
        else -> {
            listOf(Opened(approximate(producer, hasEffects)))
        }
    }

    private suspend fun DeepRecursiveScope<Open, List<Opened>>.openBuffer(
        producer: Producer.Buffer,
        hasEffects: Boolean,
    ): List<Opened> {
        val initial = if (hasEffects) {
            val upstream = summarize(producer.upstream, null, true).schedule
            schedules.chain(upstream, schedules.repeat(producer.compare))
        } else {
            CallbackSchedule.Skip
        }
        return if (producer.upstream.hasEquivalentPositions(context)) {
            callRecursive(Open(producer.upstream, false)).map { it.copy(effects = initial) }
        } else {
            listOf(Opened(approximate(producer.upstream, false), initial))
        }
    }

    private suspend fun DeepRecursiveScope<Open, List<Opened>>.openPrefetch(
        producer: Producer.Prefetch,
        hasEffects: Boolean,
    ): List<Opened> {
        val initial = if (hasEffects) {
            val inputs = producer.inputs.map { summarize(it, null, true).schedule }
            inputs.reduceOrNull(schedules::chain) ?: CallbackSchedule.Skip
        } else {
            CallbackSchedule.Skip
        }
        return callRecursive(Open(producer.upstream, hasEffects)).map {
            it.copy(effects = schedules.chain(initial, it.effects))
        }
    }

    private fun Producer.Stage.hasModeledPulls(): Boolean = when (val operation = step) {
        is Step.Transform -> !operation.isFlattening
        is Step.Group, Step.Flatten -> false
        else -> true
    }

    private fun valuesCursor(producer: Producer.Values): Cursor {
        val values = producer.elements
        return if (producer.isMutable || values.any(Element::isSpread)) {
            Cursor.Candidates(values.map(Element::zipValue).distinct())
        } else {
            Cursor.Values(values)
        }
    }

    private fun approximate(producer: Producer, effects: Boolean): Cursor {
        val all = summarize(producer, null, false).materialized
        val values = all.expressions.map { ZipValue(it) } +
            listOfNotNull(ZipValue().takeIf { all.hasUnresolvedInput }) +
            listOfNotNull(
                ZipValue(isUnresolved = false, nested = all.nestedExpressions).takeIf {
                    all.hasUnknownOutput || all.nestedExpressions.isNotEmpty()
                },
            )
        val prefix = if (effects) summarize(producer, 1, true).schedule else CallbackSchedule.Skip
        return Cursor.Candidates(values, check = prefix)
    }

    private suspend fun DeepRecursiveScope<Cursor, List<Probe>>.probe(cursor: Cursor): List<Probe> = when (cursor) {
        Cursor.End -> {
            listOf(Probe(null))
        }
        is Cursor.Values -> {
            val item = cursor.elements.getOrNull(cursor.index)
            if (item == null) {
                listOf(Probe(null))
            } else {
                val remainder = Cursor.Values(cursor.elements, cursor.index + 1)
                val ready = Probe(Ready(item.zipValue(), remainder))
                if (item.isOptional) listOf(ready) + callRecursive(remainder) else listOf(ready)
            }
        }
        is Cursor.Candidates -> {
            listOf(Probe(null, cursor.check)) + cursor.values.map { value ->
                Probe(Ready(value, cursor, cursor.advance), cursor.check)
            }
        }
        is Cursor.Append -> {
            append(cursor)
        }
        is Cursor.Zip -> {
            callRecursive(cursor.left).flatMap { left ->
                val a = left.ready
                if (a == null) {
                    listOf(left)
                } else {
                    callRecursive(cursor.right).map { right ->
                        val ready = right.ready?.let { b ->
                            Ready(
                                value = zippedValue(a.value, b.value),
                                after = pair(a.after, b.after),
                                effects = schedules.chain(a.effects, b.effects),
                            )
                        }
                        Probe(ready, schedules.chain(left.effects, right.effects))
                    }
                }
            }
        }
        is Cursor.Staged -> {
            staged(cursor)
        }
    }

    private suspend fun DeepRecursiveScope<Cursor, List<Probe>>.append(cursor: Cursor.Append): List<Probe> =
        callRecursive(cursor.current).flatMap { checked ->
            val next = checked.ready
            val head = cursor.remaining.firstOrNull()
            when {
                next != null -> {
                    val after = Cursor.Append(next.after, cursor.remaining, cursor.hasEffects)
                    listOf(checked.copy(ready = next.copy(after = after)))
                }
                head == null -> {
                    listOf(checked)
                }
                else -> {
                    open(head, cursor.hasEffects).flatMap { opened ->
                        val rest = Cursor.Append(opened.cursor, cursor.remaining.drop(1), cursor.hasEffects)
                        callRecursive(rest).map { it.after(schedules.chain(checked.effects, opened.effects)) }
                    }
                }
            }
        }

    private suspend fun DeepRecursiveScope<Cursor, List<Probe>>.staged(cursor: Cursor.Staged): List<Probe> =
        if (cursor.remaining == 0) {
            listOf(Probe(null))
        } else {
            callRecursive(cursor.source).flatMap { checked ->
                val next = checked.ready
                if (next == null) listOf(checked) else stageValue(cursor, next).map { it.after(checked.effects) }
            }
        }

    @Suppress("CyclomaticComplexMethod")
    private suspend fun DeepRecursiveScope<Cursor, List<Probe>>.stageValue(
        cursor: Cursor.Staged,
        next: Ready,
    ): List<Probe> {
        val expression = next.value.expression
        val following = cursor.follow(next.after)
        return when (val step = cursor.step) {
            is Step.Take -> {
                val remaining = cursor.remaining
                val isWide = remaining != null && remaining > MAX_TRACKED_POSITIONS && next.after === cursor.source
                val after = cursor.follow(next.after, if (isWide) remaining else remaining?.minus(1))
                listOf(Probe(next.copy(after = after)))
            }
            is Step.Preserve -> {
                val action = action(step.schedule, expression, cursor.hasEffects)
                val advanced = next.copy(after = following, effects = schedules.chain(next.effects, action))
                if (step.isFilter) {
                    select(cursor, advanced, step.predicate?.accepts(expression, context))
                } else {
                    listOf(Probe(advanced))
                }
            }
            is Step.Transform -> {
                transformValue(cursor = cursor, next = next, following = following, step = step)
            }
            is Step.FilterType -> {
                select(cursor, next.copy(after = following), step.accepts(expression, context))
            }
            is Step.Predicate -> {
                select(cursor, next.copy(after = following), step.accepts(expression, context))
            }
            is Step.Distinct -> {
                val key = expression?.sequenceKey(context).takeIf { step.isIdentityKey }
                val seen = cursor.seen + listOfNotNull(key)
                val action = action(step.selector, expression, cursor.hasEffects)
                val advance = schedules.chain(next.effects, action)
                val after = cursor.follow(next.after, seen = seen)
                select(cursor, next.copy(after = after, effects = advance), key?.let { it !in cursor.seen })
            }
            is Step.Minus -> {
                val key = expression?.sequenceKey(context)
                val isPresent = key?.let { step.values?.contains(it) }
                val isAccepted = isPresent?.let { !it || step.isSingle && key in cursor.seen }
                val removed = cursor.seen + listOfNotNull(key.takeIf { isPresent == true })
                select(cursor, next.copy(after = cursor.follow(next.after, seen = removed)), isAccepted)
            }
            Step.WithIndex -> {
                val wrapped = ZipValue(isUnresolved = false, nested = next.value.nested + listOfNotNull(expression))
                listOf(Probe(next.copy(value = wrapped, after = following)))
            }
            is Step.ZipTransform -> {
                zipTransform(step, next.value, cursor.hasEffects).map { (value, effect) ->
                    Probe(next.copy(value = value, after = following, effects = schedules.chain(next.effects, effect)))
                }
            }
            else -> {
                listOf(Probe(next.copy(after = following)))
            }
        }
    }

    private suspend fun DeepRecursiveScope<Cursor, List<Probe>>.transformValue(
        cursor: Cursor.Staged,
        next: Ready,
        following: Cursor.Staged,
        step: Step.Transform,
    ): List<Probe> = step.alternatives.flatMap { transform ->
        val invocation = action(transform.invoke, next.value.expression, cursor.hasEffects)
        val advance = schedules.chain(next.effects, invocation)
        transform.results.flatMap { output ->
            val value = output.zipValue(next.value)
            val result = next.copy(value = value, after = following, effects = advance)
            if (step.isNullDropping) select(cursor, result, output.accepts(value)) else listOf(Probe(result))
        }
    }

    private suspend fun DeepRecursiveScope<Cursor, List<Probe>>.select(
        cursor: Cursor.Staged,
        next: Ready,
        accepts: Boolean?,
    ): List<Probe> {
        val ready = Probe(next.copy(effects = CallbackSchedule.Skip), next.effects)
        val rejected = if (accepts == true) {
            emptyList()
        } else if (next.after === cursor) {
            val skipped = schedules.repeat(next.effects)
            listOf(Probe(null, skipped), ready.after(skipped)).take(if (accepts == false) 1 else 2)
        } else {
            callRecursive(next.after).map { it.after(next.effects) }
        }
        return listOfNotNull(ready.takeIf { accepts != false }) + rejected
    }

    private fun Cursor.Staged.follow(
        after: Cursor,
        remaining: Int? = this.remaining,
        seen: Set<SequenceKey> = this.seen,
    ): Cursor.Staged = if (after === source && remaining == this.remaining && seen == this.seen) {
        this
    } else {
        val position = StagePosition(
            source = after,
            step = step,
            hasEffects = hasEffects,
            remaining = remaining,
            seen = seen,
        )
        stages.getOrPut(position) {
            Cursor.Staged(source = after, step = step, hasEffects = hasEffects, remaining = remaining, seen = seen)
        }
    }

    private fun action(schedule: SequenceSchedule, expression: KtExpression?, effects: Boolean): SequenceSchedule =
        if (effects) bind(schedule, expression) else CallbackSchedule.Skip

    private fun Probe.after(before: SequenceSchedule): Probe = copy(effects = schedules.chain(before, effects))

    private fun Output.accepts(value: ZipValue): Boolean? = when {
        this == Output.Dropped || value.expression?.isNullLiteral() == true -> false
        value.expression.mayBeNull(context) -> null
        else -> true
    }
}

private fun Element.zipValue(): ZipValue = ZipValue(
    expression = expression.takeUnless { isSpread },
    isUnresolved = expression == null && opaqueMembers == null || isSpread,
    nested = opaqueMembers.orEmpty(),
)

private fun Output.zipValue(input: ZipValue): ZipValue = when (this) {
    Output.Input -> input
    is Output.Value -> ZipValue(expression)
    Output.Dropped, Output.Unknown -> ZipValue(isUnresolved = false)
}
