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
    val origins: SequenceOrigins = SequenceOrigins.EMPTY,
    // The origins of a synthetic value already account for its possible sources.
    val hasRecordedSources: Boolean = false,
)

internal fun zippedValue(left: ZipValue, right: ZipValue): ZipValue = ZipValue(
    isUnresolved = false,
    nested = left.contained() + right.contained(),
    pair = listOf(left, right),
    origins = (left.recordedOrigins() + right.recordedOrigins()).asMembers(),
    hasRecordedSources = true,
)

internal fun List<ZipValue>.summarizePairValues(): ZipValue {
    val left = mapNotNull { it.pair.firstOrNull() }.summarizeValues()
    val right = mapNotNull { it.pair.getOrNull(1) }.summarizeValues()
    return zippedValue(left, right)
}

internal fun List<ZipValue>.summarizeValues(): ZipValue = distinct().singleOrNull() ?: ZipValue(
    isUnresolved = any(ZipValue::isUnresolved),
    nested = flatMap { it.nested }.toSet(),
    candidates = flatMap { it.candidates + listOfNotNull(it.expression) }.toSet(),
    isOpaque = any(ZipValue::isOpaque),
    origins = fold(SequenceOrigins.EMPTY) { result, value -> result + value.recordedOrigins() },
    hasRecordedSources = true,
)

internal fun ZipValue.recordedOrigins(): SequenceOrigins {
    val recorded = origins.forUnresolved(isUnresolved && expression == null)
    val isUnlocated = isOpaque && !hasRecordedSources && nested.isEmpty() && origins.unresolvedMembers.isEmpty()
    return if (isUnlocated) recorded.copy(hasUnrecordedMembers = true) else recorded
}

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
        class Values(val elements: List<Element>, val index: Int = 0) : Cursor {
            val next by lazy(LazyThreadSafetyMode.NONE) { Values(elements, index + 1) }
        }
        class Staged(
            val source: Cursor,
            val step: Step,
            val hasEffects: Boolean,
            val remaining: Int? = (step as? Step.Take)?.count,
            val seen: Set<SequenceKey> = emptySet(),
            val isSeeded: Boolean = false,
        ) : Cursor
        class Append(val current: Cursor, val remaining: List<Producer>, val hasEffects: Boolean) : Cursor
        class Zip(val left: Cursor, val right: Cursor) : Cursor
        class Widened(val summary: PullSummary, val remaining: Int? = summary.maximum) : Cursor
        class Candidates(
            val values: List<ZipValue>,
            val check: SequenceSchedule = CallbackSchedule.Skip,
            val advance: SequenceSchedule = CallbackSchedule.Skip,
            val maximum: Int? = null,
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

    // A null stop is an impossible path. Skip is a possible stop with no effects.
    data class PullSummary(
        val value: ZipValue? = null,
        val check: SequenceSchedule = CallbackSchedule.Skip,
        val advance: SequenceSchedule = CallbackSchedule.Skip,
        val stop: SequenceSchedule? = CallbackSchedule.Skip,
        val maximum: Int? = null,
        val stopAtMaximum: SequenceSchedule = CallbackSchedule.Skip,
        val repeatCheck: SequenceSchedule = check,
        val repeatStop: SequenceSchedule? = stop,
    )

    private data class Open(val producer: Producer, val hasEffects: Boolean)
    private data class StagePosition(
        val source: Cursor,
        val step: Step,
        val hasEffects: Boolean,
        val remaining: Int?,
        val seen: Set<SequenceKey>,
        val isSeeded: Boolean,
    )

    private val openings = mutableMapOf<Open, List<Opened>>()
    private val probes = mutableMapOf<Cursor, List<Probe>>()
    private val widenedChecks = mutableMapOf<Cursor, List<Probe>>()
    private val summaries = mutableMapOf<Cursor, PullSummary>()
    private val activeChecks = mutableSetOf<Cursor>()
    private val counts = mutableMapOf<Producer, Int?>()
    private val stages = mutableMapOf<StagePosition, Cursor.Staged>()
    private val pairs = mutableMapOf<Pair<Cursor, Cursor>, Cursor.Zip>()

    @Suppress("AvoidVarsExceptWithDelegate")
    var requests = 0
        private set

    @Suppress("AvoidVarsExceptWithDelegate")
    var peakProbes = 0
        private set

    @Suppress("AvoidVarsExceptWithDelegate")
    private var exactChecks = 0

    private val open = DeepRecursiveFunction<Open, List<Opened>> { request ->
        openings[request] ?: initialize(request).also { options ->
            requests++
            openings[request] = options
        }
    }

    private val check = DeepRecursiveFunction<Cursor, List<Probe>> { cursor ->
        probes[cursor] ?: if (exactChecks >= MAX_EXACT_ZIP_CHECKS || !activeChecks.add(cursor)) {
            // A mandatory leaf needs no further lookahead or cache entry.
            cursor.mandatoryHead()?.let { head ->
                peakProbes = maxOf(peakProbes, 1)
                listOf(head)
            } ?: cursor.widenedProbes()
        } else {
            exactChecks++
            try {
                probe(cursor).also { options ->
                    requests++
                    peakProbes = maxOf(peakProbes, options.size)
                    probes[cursor] = options
                }
            } finally {
                activeChecks.remove(cursor)
            }
        }
    }

    private val describe = DeepRecursiveFunction<Cursor, PullSummary> { cursor ->
        summaries[cursor] ?: describeCursor(cursor).also { summaries[cursor] = it }
    }

    private val limit = DeepRecursiveFunction<Producer, Int?> { producer ->
        if (producer in counts) counts[producer] else upperBound(producer).also { counts[producer] = it }
    }

    fun open(producer: Producer, effects: Boolean): List<Opened> = open(Open(producer, effects))

    fun openPair(left: Producer, right: Producer, effects: Boolean): List<Pair<Cursor.Zip, SequenceSchedule>> =
        combineOpenings(open(left, effects), open(right, effects))

    fun checkCursor(cursor: Cursor): List<Probe> = check(cursor)

    fun checkPair(left: Cursor, right: Cursor): List<Probe> = check(pair(left, right))

    fun summarizePair(left: Cursor, right: Cursor): List<Probe> {
        val first = describe(left)
        if (first.value == null) return pairProbes(first, pair(first.residual(), Cursor.End))
        val second = describe(right)
        val phases = zipSummary(first, second)
        return pairProbes(phases, pair(first.residual(), second.residual()))
    }

    fun summarizeTail(cursor: Cursor.Zip): PullSummary = describe(cursor)

    private fun pairProbes(summary: PullSummary, after: Cursor.Zip): List<Probe> {
        val stopped = summary.stop?.let { Probe(null, it, isWidened = true) }
        val ready = summary.value?.let {
            Probe(Ready(it, after, summary.advance), summary.check, isWidened = true)
        }
        return listOfNotNull(stopped, ready)
    }

    private fun zipSummary(left: PullSummary, right: PullSummary): PullSummary {
        val leftValue = left.value ?: return left
        val rightValue = right.value
        val rightStop = right.stop?.let { schedules.chain(left.check, it) }
        val leftLimit = left.maximum
        val rightLimit = right.maximum
        val isLeftLimitFirst = leftLimit != null && (rightLimit == null || leftLimit <= rightLimit)
        val boundCheck = if (rightLimit == 0) left.check else left.repeatCheck
        val finalCheck = if (isLeftLimitFirst) left.stopAtMaximum else schedules.chain(boundCheck, right.stopAtMaximum)
        return PullSummary(
            value = rightValue?.let { zippedValue(leftValue, it) },
            check = schedules.chain(left.check, right.check),
            advance = schedules.chain(left.advance, right.advance),
            stop = joinedEffects(listOfNotNull(left.stop, rightStop)),
            maximum = listOfNotNull(leftLimit, rightLimit).minOrNull(),
            stopAtMaximum = finalCheck,
            repeatCheck = schedules.chain(left.repeatCheck, right.repeatCheck),
            repeatStop = joinedEffects(
                listOfNotNull(left.repeatStop, right.repeatStop?.let { schedules.chain(left.repeatCheck, it) }),
            ),
        )
    }

    private fun PullSummary.residual(): Cursor {
        val count = if (value == null) 0 else maximum?.run { (this - 1).coerceAtLeast(0) }
        return Cursor.Widened(copy(check = repeatCheck, stop = repeatStop), remaining = count)
    }

    private fun pair(left: Cursor, right: Cursor): Cursor.Zip =
        pairs.getOrPut(left to right) { Cursor.Zip(left, right) }

    fun maximum(producer: Producer): Int? = limit(producer)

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
        is Step.Group, is Step.ZipTransform, Step.WithIndex, Step.Collect, is Step.Find, is Step.RunningReduce,
        is Step.Capture,
        -> upstream
    }

    @Suppress("CyclomaticComplexMethod")
    private suspend fun DeepRecursiveScope<Open, List<Opened>>.initialize(request: Open): List<Opened> {
        val (producer, hasEffects) = request
        return when (producer) {
            Producer.Unknown -> {
                listOf(Opened(Cursor.Candidates(listOf(ZipValue()))))
            }
            is Producer.Values -> {
                listOf(Opened(valuesCursor(producer)))
            }
            is Producer.Alternatives -> {
                openAlternatives(request, producer.paths)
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
                combineOpenings(left, right).map { (cursor, effects) -> Opened(cursor, effects) }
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
    }

    private suspend fun DeepRecursiveScope<Open, List<Opened>>.openAlternatives(
        request: Open,
        inputs: List<Producer>,
    ): List<Opened> {
        val exact = mutableListOf<Opened>()
        val hasOverflow = inputs.any { input ->
            val openings = callRecursive(request.copy(producer = input))
            val isOverLimit = exact.size + openings.size > MAX_TRACKED_POSITIONS
            if (!isOverLimit) exact.addAll(openings)
            isOverLimit
        }
        return if (hasOverflow) listOf(Opened(approximate(request.producer, request.hasEffects))) else exact
    }

    private fun combineOpenings(left: List<Opened>, right: List<Opened>): List<Pair<Cursor.Zip, SequenceSchedule>> {
        return if (left.size.toLong() * right.size <= MAX_TRACKED_POSITIONS) {
            left.flatMap { a ->
                right.map { b -> pair(a.cursor, b.cursor) to schedules.chain(a.effects, b.effects) }
            }
        } else {
            val first = summarizeOpenings(left)
            val second = summarizeOpenings(right)
            listOf(pair(first.cursor, second.cursor) to schedules.chain(first.effects, second.effects))
        }
    }

    private fun summarizeOpenings(openings: List<Opened>): Opened {
        val summary = joinSummaries(openings.map { describe(it.cursor) })
        return Opened(Cursor.Widened(summary), schedules.choice(openings.map(Opened::effects)))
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
        val values = all.expressions.map { ZipValue(it, origins = all.origins.forValue(it)) } +
            listOfNotNull(
                ZipValue(origins = all.recordedOrigins.inputsOnly()).takeIf { all.hasUnresolvedInput },
            ) +
            listOfNotNull(
                ZipValue(
                    isUnresolved = false,
                    nested = all.nestedExpressions,
                    origins = all.origins.withoutInputs(),
                    hasRecordedSources = true,
                ).takeIf {
                    all.hasUnknownOutput || all.nestedExpressions.isNotEmpty()
                },
            )
        val prefix = if (effects) summarize(producer, 1, true).schedule else CallbackSchedule.Skip
        return Cursor.Candidates(values, check = prefix, maximum = maximum(producer))
    }

    private suspend fun DeepRecursiveScope<Cursor, List<Probe>>.probe(cursor: Cursor): List<Probe> = when (cursor) {
        Cursor.End -> {
            listOf(Probe(null))
        }
        is Cursor.Values -> {
            probeValue(cursor)
        }
        is Cursor.Candidates -> {
            probeCandidates(cursor)
        }
        is Cursor.Widened -> {
            cursor.widenedProbes()
        }
        is Cursor.Append -> {
            append(cursor)
        }
        is Cursor.Zip -> {
            zipProbes(cursor)
        }
        is Cursor.Staged -> {
            staged(cursor)
        }
    }

    private suspend fun DeepRecursiveScope<Cursor, List<Probe>>.probeValue(cursor: Cursor.Values): List<Probe> {
        val item = cursor.elements.getOrNull(cursor.index) ?: return listOf(Probe(null))
        val ready = cursor.readyElement(item)
        val later = if (item.isOptional) callRecursive(ready.after) else emptyList()
        return if (later.size >= MAX_TRACKED_POSITIONS) cursor.widenedProbes() else listOf(Probe(ready)) + later
    }

    private fun Cursor.Values.readyElement(item: Element): Ready = Ready(item.zipValue(), next)

    // This path preserves one guaranteed head without taking another exact-check slot.
    private class HeadBudget {
        @Suppress("AvoidVarsExceptWithDelegate")
        private var remaining = MAX_TRACKED_POSITIONS

        fun visit(): Boolean = remaining-- > 0
    }

    private fun Cursor.mandatoryHead(budget: HeadBudget = HeadBudget()): Probe? {
        if (!budget.visit()) return null
        return when (this) {
            Cursor.End -> {
                Probe(null)
            }
            is Cursor.Values -> {
                val item = elements.getOrNull(index)
                when {
                    item == null -> Probe(null)
                    item.isOptional -> null
                    else -> Probe(readyElement(item))
                }
            }
            is Cursor.Staged -> {
                stagedHead(budget)
            }
            is Cursor.Append -> {
                appendHead(budget)
            }
            is Cursor.Zip -> {
                val first = left.mandatoryHead(budget)
                if (first?.ready == null) first else right.mandatoryHead(budget)?.let { combineReady(first, it) }
            }
            is Cursor.Candidates, is Cursor.Widened -> {
                null
            }
        }
    }

    private fun Cursor.Staged.stagedHead(budget: HeadBudget): Probe? {
        if (remaining == 0) return Probe(null)
        val upstream = source.mandatoryHead(budget)
        val next = upstream?.ready
        return if (next == null) {
            upstream
        } else {
            stageOutcomes(this, next).singleOrNull()?.takeIf { it.isAccepted == true }?.asProbe(upstream)
        }
    }

    private fun Cursor.Append.appendHead(budget: HeadBudget): Probe? {
        val head = current.mandatoryHead(budget) ?: return null
        val ready = head.ready
        val input = remaining.firstOrNull()
        return when {
            ready != null -> {
                val after = if (ready.after === current) this else Cursor.Append(ready.after, remaining, hasEffects)
                head.copy(ready = ready.copy(after = after))
            }
            input == null -> {
                head
            }
            else -> {
                input.openHead(hasEffects, budget)?.let { opened ->
                    val rest = Cursor.Append(opened.cursor, remaining.drop(1), hasEffects)
                    rest.mandatoryHead(budget)?.after(schedules.chain(head.effects, opened.effects), widened = false)
                }
            }
        }
    }

    private fun Producer.openHead(hasEffects: Boolean, budget: HeadBudget): Opened? {
        if (!budget.visit()) return null
        val cached = openings[Open(this, hasEffects)]
        return cached?.singleOrNull() ?: when (this) {
            is Producer.Values, is Producer.Concatenated -> {
                open(this, hasEffects).singleOrNull()
            }
            is Producer.Stage -> {
                when {
                    (step as? Step.Take)?.count == 0 -> {
                        Opened(Cursor.End)
                    }
                    hasModeledPulls() -> {
                        upstream.openHead(hasEffects, budget)?.let { opened ->
                            opened.copy(cursor = Cursor.Staged(opened.cursor, step, hasEffects))
                        }
                    }
                    else -> {
                        null
                    }
                }
            }
            is Producer.Snapshot -> {
                upstream.openHead(hasEffects = false, budget)
            }
            is Producer.Alternatives, is Producer.Buffer, is Producer.Cyclic, is Producer.Prefetch, is Producer.Zipped,
            Producer.Unknown,
            -> {
                null
            }
        }
    }

    private fun probeCandidates(cursor: Cursor.Candidates): List<Probe> {
        return when {
            cursor.maximum == 0 -> {
                listOf(Probe(null, cursor.check))
            }
            cursor.values.size >= MAX_TRACKED_POSITIONS -> {
                cursor.widenedProbes()
            }
            else -> {
                val after = cursor.afterCandidate()
                listOf(Probe(null, cursor.check)) + cursor.values.map { value ->
                    Probe(Ready(value, after, cursor.advance), cursor.check)
                }
            }
        }
    }

    private fun Cursor.Candidates.afterCandidate(): Cursor = when (val count = maximum) {
        null -> this
        1 -> Cursor.End
        else -> Cursor.Candidates(values = values, check = check, advance = advance, maximum = count - 1)
    }

    private suspend fun DeepRecursiveScope<Cursor, List<Probe>>.zipProbes(cursor: Cursor.Zip): List<Probe> {
        val left = callRecursive(cursor.left)
        val leftReady = left.filter { it.ready != null }
        val right = if (leftReady.isEmpty()) emptyList() else callRecursive(cursor.right)
        val count = leftReady.size.toLong() * right.size + left.size - leftReady.size
        return if (count > MAX_TRACKED_POSITIONS) {
            val first = summarizeChecks(left)
            val second = summarizeChecks(right)
            pairProbes(zipSummary(first.phases, second.phases), pair(first.after, second.after))
        } else {
            left.flatMap { first ->
                if (first.ready == null) listOf(first) else right.map { combineReady(first, it) }
            }
        }
    }

    private fun combineReady(left: Probe, right: Probe): Probe {
        val first = left.ready
        val second = right.ready
        val ready = if (first == null || second == null) {
            null
        } else {
            Ready(
                value = zippedValue(first.value, second.value),
                after = pair(first.after, second.after),
                effects = schedules.chain(first.effects, second.effects),
            )
        }
        return Probe(ready, schedules.chain(left.effects, right.effects), left.isWidened || right.isWidened)
    }

    private data class SummarizedChecks(val phases: PullSummary, val after: Cursor)

    private fun summarizeChecks(options: List<Probe>): SummarizedChecks {
        val (ready, stopped) = options.partition { it.ready != null }
        val values = ready.mapNotNull(Probe::ready)
        val after = values.map(Ready::after).distinct()
        val tail = after.singleOrNull() ?: Cursor.Widened(joinSummaries(after.map { describe(it) }))
        return SummarizedChecks(
            phases = PullSummary(
                value = values.map(Ready::value).takeIf { it.isNotEmpty() }?.summarizeValues(),
                check = schedules.choice(ready.map(Probe::effects)),
                advance = schedules.choice(values.map(Ready::effects)),
                stop = joinedEffects(stopped.map(Probe::effects)),
            ),
            after = tail,
        )
    }

    private suspend fun DeepRecursiveScope<Cursor, List<Probe>>.append(cursor: Cursor.Append): List<Probe> {
        val result = ProbeBuffer()
        for (checked in callRecursive(cursor.current)) {
            val ready = checked.ready
            if (ready == null) {
                appendStopped(cursor, checked, result)
            } else {
                val after = if (ready.after === cursor.current) {
                    cursor
                } else {
                    Cursor.Append(ready.after, cursor.remaining, cursor.hasEffects)
                }
                result.add(checked.copy(ready = ready.copy(after = after)))
            }
            if (result.isFull) break
        }
        return result.finish(cursor)
    }

    private suspend fun DeepRecursiveScope<Cursor, List<Probe>>.appendStopped(
        cursor: Cursor.Append,
        checked: Probe,
        result: ProbeBuffer,
    ) {
        val head = cursor.remaining.firstOrNull()
        if (head == null) {
            result.add(checked)
        } else {
            for (opened in open(head, cursor.hasEffects)) {
                val rest = Cursor.Append(opened.cursor, cursor.remaining.drop(1), cursor.hasEffects)
                val before = schedules.chain(checked.effects, opened.effects)
                result.addAfter(callRecursive(rest), before, checked.isWidened)
                if (result.isFull) break
            }
        }
    }

    private fun ProbeBuffer.addAfter(options: List<Probe>, before: SequenceSchedule, widened: Boolean) {
        for (option in options) {
            if (!add(option.after(before, widened))) break
        }
    }

    private class ProbeBuffer {
        private val exact = linkedSetOf<Probe>()

        @Suppress("AvoidVarsExceptWithDelegate")
        var isFull = false
            private set

        fun add(probe: Probe): Boolean {
            if (exact.size == MAX_TRACKED_POSITIONS && probe !in exact) {
                isFull = true
            } else {
                exact.add(probe)
            }
            return !isFull
        }

        fun options(): List<Probe> = exact.toList()
    }

    private fun ProbeBuffer.finish(cursor: Cursor): List<Probe> = if (isFull) cursor.widenedProbes() else options()

    private data class StageOutcome(val next: Ready, val isLookahead: Boolean = false, val isAccepted: Boolean? = true)

    private class StageProbes {
        val paths = ProbeBuffer()
        val stationaryRejects = linkedSetOf<Probe>()
    }

    private suspend fun DeepRecursiveScope<Cursor, List<Probe>>.staged(cursor: Cursor.Staged): List<Probe> {
        if (cursor.remaining == 0) return listOf(Probe(null))
        val result = StageProbes()
        for (checked in callRecursive(cursor.source)) {
            val next = checked.ready
            if (next == null) {
                result.paths.add(checked)
            } else {
                addStageOutcomes(cursor = cursor, next = next, checked = checked, result = result)
            }
            if (result.paths.isFull) break
        }

        val options = result.paths.finish(cursor)
        val loop = schedules.repeat(schedules.choice(result.stationaryRejects.map(Probe::effects)))
        val isWidened = result.stationaryRejects.any(Probe::isWidened)
        return if (result.paths.isFull) options else options.map { it.after(loop, isWidened) }
    }

    private suspend fun DeepRecursiveScope<Cursor, List<Probe>>.addStageOutcomes(
        cursor: Cursor.Staged,
        next: Ready,
        checked: Probe,
        result: StageProbes,
    ) {
        for (outcome in stageOutcomes(cursor, next)) {
            val selected = outcome.asProbe(checked)
            if (outcome.isAccepted != false) result.paths.add(selected)
            if (outcome.isAccepted != true && !result.paths.isFull) {
                val after = outcome.next.after
                if (after === cursor) {
                    result.stationaryRejects.add(selected)
                } else {
                    result.paths.addAfter(callRecursive(after), selected.effects, selected.isWidened)
                }
            }
            if (result.paths.isFull) break
        }
    }

    private fun StageOutcome.asProbe(checked: Probe): Probe = if (isLookahead) {
        Probe(
            ready = next.copy(effects = CallbackSchedule.Skip),
            effects = schedules.chain(checked.effects, next.effects),
            isWidened = checked.isWidened,
        )
    } else {
        Probe(next, checked.effects, checked.isWidened)
    }

    @Suppress("CyclomaticComplexMethod")
    private fun stageOutcomes(cursor: Cursor.Staged, next: Ready): Sequence<StageOutcome> {
        val expression = next.value.expression
        val following = cursor.follow(next.after)
        return when (val step = cursor.step) {
            is Step.Take -> {
                val after = cursor.follow(next.after, remaining = cursor.remaining?.minus(1))
                sequenceOf(StageOutcome(next.copy(after = after)))
            }
            is Step.Preserve -> {
                val effect = action(step.schedule, expression, cursor.hasEffects)
                val advanced = next.copy(after = following, effects = schedules.chain(next.effects, effect))
                val isAccepted = if (step.isFilter) step.predicate?.accepts(expression, context) else true
                sequenceOf(StageOutcome(advanced, step.isFilter, isAccepted))
            }
            is Step.Transform -> {
                transformOutcomes(cursor = cursor, next = next, following = following, step = step)
            }
            is Step.Capture -> {
                val value = next.value
                val sources = value.contained() + value.origins.unresolvedInputs + value.origins.unresolvedMembers
                val origins = value.origins.capture(step.read, sources)
                sequenceOf(StageOutcome(next.copy(value = value.copy(origins = origins), after = following)))
            }
            is Step.RunningReduce -> {
                runningReduceOutcomes(cursor = cursor, next = next, step = step)
            }
            is Step.FilterType -> {
                sequenceOf(StageOutcome(next.copy(after = following), true, step.accepts(expression, context)))
            }
            is Step.Predicate -> {
                sequenceOf(StageOutcome(next.copy(after = following), true, step.accepts(expression, context)))
            }
            is Step.Distinct -> {
                sequenceOf(cursor.distinctOutcome(step, next))
            }
            is Step.Minus -> {
                sequenceOf(cursor.minusOutcome(step, next))
            }
            Step.WithIndex -> {
                val wrapped = next.value.indexed()
                sequenceOf(StageOutcome(next.copy(value = wrapped, after = following)))
            }
            is Step.ZipTransform -> {
                zipTransform(step, next.value, cursor.hasEffects).asSequence().map { (value, effect) ->
                    val advance = schedules.chain(next.effects, effect)
                    StageOutcome(next.copy(value = value, after = following, effects = advance))
                }
            }
            else -> {
                sequenceOf(StageOutcome(next.copy(after = following)))
            }
        }
    }

    private fun Cursor.Staged.distinctOutcome(step: Step.Distinct, next: Ready): StageOutcome {
        val expression = next.value.expression
        val key = expression?.sequenceKey(context).takeIf { step.isIdentityKey }
        val present = seen + listOfNotNull(key)
        val effect = action(step.selector, expression, hasEffects)
        val advance = schedules.chain(next.effects, effect)
        val after = follow(next.after, seen = present)
        val isAccepted = key?.let { it !in seen }
        val advanced = next.copy(after = after, effects = advance)
        return StageOutcome(advanced, isLookahead = true, isAccepted = isAccepted)
    }

    private fun Cursor.Staged.minusOutcome(step: Step.Minus, next: Ready): StageOutcome {
        val key = next.value.expression?.sequenceKey(context)
        val isPresent = key?.let { step.values?.contains(it) }
        val isAccepted = isPresent?.let { !it || step.isSingle && key in seen }
        val removed = seen + listOfNotNull(key.takeIf { isPresent == true })
        val after = follow(next.after, seen = removed)
        return StageOutcome(next.copy(after = after), isLookahead = true, isAccepted = isAccepted)
    }

    private fun ZipValue.indexed(): ZipValue =
        ZipValue(isUnresolved = false, nested = contained(), origins = recordedOrigins().asMembers())

    private fun runningReduceOutcomes(
        cursor: Cursor.Staged,
        next: Ready,
        step: Step.RunningReduce,
    ): Sequence<StageOutcome> {
        val following = cursor.follow(next.after, isSeeded = true)
        val initial = step.initial
        val accumulator = initial?.accumulatorInput(true.takeIf { cursor.isSeeded })
        return if (cursor.isSeeded || initial != null) {
            transformOutcomes(
                cursor = cursor,
                next = next,
                following = following,
                step = step.operation,
                accumulator = accumulator,
            ).map { it.copy(isLookahead = true) }
        } else {
            sequenceOf(StageOutcome(next.copy(after = following), isLookahead = true))
        }
    }

    private fun transformOutcomes(
        cursor: Cursor.Staged,
        next: Ready,
        following: Cursor.Staged,
        step: Step.Transform,
        accumulator: AccumulatorInput? = null,
    ): Sequence<StageOutcome> = step.alternatives.asSequence().flatMap { transform ->
        val invocation = action(transform.invoke, next.value.expression, cursor.hasEffects)
        val advance = schedules.chain(next.effects, schedules.withAccumulator(invocation, accumulator, context))
        transform.results.asSequence().map { output ->
            val value = output.zipValue(next.value, context, step.hasCallbackOutput)
            val result = next.copy(value = value, after = following, effects = advance)
            val isAccepted = if (step.isNullDropping) output.accepts(value) else true
            StageOutcome(result, step.isNullDropping, isAccepted)
        }
    }

    private fun Cursor.widenedProbes(): List<Probe> = widenedChecks.getOrPut(this) {
        val options = if (this is Cursor.Zip) {
            widenedPairProbes(this)
        } else {
            widenedValueProbes(this)
        }
        peakProbes = maxOf(peakProbes, options.size)
        options
    }

    private fun widenedPairProbes(cursor: Cursor.Zip): List<Probe> {
        val first = cursor.left.firstProbeSummary()
        if (first.phases.value == null) return pairProbes(first.phases, pair(first.after, Cursor.End))
        val second = cursor.right.firstProbeSummary()
        return pairProbes(zipSummary(first.phases, second.phases), pair(first.after, second.after))
    }

    private fun Cursor.firstProbeSummary(): SummarizedChecks {
        val head = mandatoryHead()
        return if (head == null) {
            val summary = describe(this)
            SummarizedChecks(summary, summary.residual())
        } else {
            val ready = head.ready
            val phases = PullSummary(
                value = ready?.value,
                check = head.effects,
                advance = ready?.effects ?: CallbackSchedule.Skip,
                stop = head.effects.takeIf { ready == null },
            )
            SummarizedChecks(phases, ready?.after ?: Cursor.End)
        }
    }

    private fun widenedValueProbes(cursor: Cursor): List<Probe> {
        val summary = describe(cursor)
        val stopped = summary.stop?.let { Probe(null, it, isWidened = true) }
        val ready = summary.value?.let { value ->
            val isStationary = cursor is Cursor.Widened && cursor.remaining == null
            val next = if (isStationary && summary.check == summary.repeatCheck && summary.stop == summary.repeatStop) {
                cursor
            } else {
                summary.residual()
            }
            Probe(Ready(value, next, summary.advance), summary.check, isWidened = true)
        }
        return listOfNotNull(stopped, ready)
    }

    private suspend fun DeepRecursiveScope<Cursor, PullSummary>.describeCursor(cursor: Cursor): PullSummary {
        return when (cursor) {
            Cursor.End -> {
                PullSummary(maximum = 0)
            }
            is Cursor.Values -> {
                val values = cursor.elements.drop(cursor.index).map(Element::zipValue)
                PullSummary(value = values.takeIf { it.isNotEmpty() }?.summarizeValues(), maximum = values.size)
            }
            is Cursor.Candidates -> {
                describeCandidates(cursor)
            }
            is Cursor.Widened -> {
                if (cursor.remaining == 0) {
                    val stop = cursor.summary.stopAtMaximum
                    PullSummary(stop = stop, maximum = 0, stopAtMaximum = stop)
                } else {
                    cursor.summary.copy(maximum = cursor.remaining)
                }
            }
            is Cursor.Zip -> {
                val left = callRecursive(cursor.left)
                if (left.value == null) left else zipSummary(left, callRecursive(cursor.right))
            }
            is Cursor.Append -> {
                describeAppend(cursor)
            }
            is Cursor.Staged -> {
                val source = if (cursor.remaining == 0) PullSummary(maximum = 0) else callRecursive(cursor.source)
                describeStage(cursor, source)
            }
        }
    }

    private fun describeCandidates(cursor: Cursor.Candidates): PullSummary {
        val value = cursor.values.takeIf { cursor.maximum != 0 && it.isNotEmpty() }?.summarizeValues()
        return PullSummary(
            value = value,
            check = cursor.check,
            advance = cursor.advance,
            stop = cursor.check,
            maximum = if (value == null) 0 else cursor.maximum,
            stopAtMaximum = if (value == null) cursor.check else CallbackSchedule.Skip,
        )
    }

    private suspend fun DeepRecursiveScope<Cursor, PullSummary>.describeAppend(cursor: Cursor.Append): PullSummary {
        val current = callRecursive(cursor.current)
        return cursor.remaining.fold(current) { before, producer ->
            val stop = before.stop
            if (stop == null) {
                before
            } else {
                val opened = open(producer, cursor.hasEffects)
                val boundedStop = if (before.value == null) stop else before.stopAtMaximum
                val alternatives = opened.map { input ->
                    callRecursive(input.cursor).appendAfter(
                        previousStop = stop,
                        previousRepeatStop = before.repeatStop,
                        previousBoundedStop = boundedStop,
                        opening = input.effects,
                    )
                }
                val appended = joinSummaries(alternatives)
                joinSummaries(listOf(before, appended)).copy(
                    stop = appended.stop,
                    maximum = sumBounds(before.maximum, appended.maximum),
                    stopAtMaximum = appended.stopAtMaximum,
                    repeatStop = appended.repeatStop,
                )
            }
        }
    }

    private fun PullSummary.appendAfter(
        previousStop: SequenceSchedule,
        previousRepeatStop: SequenceSchedule?,
        previousBoundedStop: SequenceSchedule,
        opening: SequenceSchedule,
    ): PullSummary {
        val before = schedules.chain(previousStop, opening)
        // An empty child opens during the final check because it never produces a ready value.
        val emptyStop = stop?.takeIf { value == null }
        val repeatEnd = if (emptyStop == null) {
            repeatStop
        } else {
            val repeatBefore = schedules.chain(previousRepeatStop ?: previousStop, opening)
            schedules.chain(repeatBefore, emptyStop)
        }
        return copy(
            check = schedules.chain(before, check),
            stop = stop?.let { schedules.chain(before, it) },
            maximum = if (emptyStop == null) maximum else 0,
            stopAtMaximum = emptyStop?.let {
                schedules.chain(schedules.chain(previousBoundedStop, opening), it)
            } ?: stopAtMaximum,
            repeatStop = repeatEnd,
        )
    }

    private fun sumBounds(left: Int?, right: Int?): Int? =
        if (left == null || right == null) null else (left.toLong() + right).takeIf { it <= Int.MAX_VALUE }?.toInt()

    private fun describeStage(cursor: Cursor.Staged, source: PullSummary): PullSummary {
        val value = source.value ?: return source
        val initial = stagePhases(cursor = cursor, source = source, value = value, check = source.check)
        val repeated = cursor.afterSeed(source.maximum)
        val steady = if (repeated === cursor && source.check == source.repeatCheck) {
            initial
        } else {
            stagePhases(cursor = repeated, source = source, value = value, check = source.repeatCheck)
        }
        val output = if (repeated === cursor) {
            steady.ready.value()
        } else {
            listOfNotNull(initial.ready.value(), steady.ready.value())
                .takeIf { it.isNotEmpty() }
                ?.summarizeValues()
        }
        val rejected = schedules.choice(steady.rejected)
        val hasMandatoryRejection = output == null && cursor.source.hasMandatorySingleton()
        val loop = if (hasMandatoryRejection) rejected else schedules.repeat(rejected)
        val repeatCheck = schedules.chain(loop, schedules.choice(steady.ready.checks))
        val repeatStop = source.repeatStop?.let { schedules.chain(loop, it) }
        val (check, stop) = when {
            initial === steady && source.stop == source.repeatStop -> {
                repeatCheck to repeatStop
            }
            repeated !== cursor -> {
                schedules.choice(initial.ready.checks) to source.stop
            }
            else -> {
                val firstRejection = schedules.choice(initial.rejected)
                val ready = schedules.choice(initial.ready.checks)
                val proceeded = schedules.chain(firstRejection, repeatCheck)
                val stopped = repeatStop?.let { schedules.chain(firstRejection, it) }
                schedules.choice(listOf(ready, proceeded)) to joinedEffects(listOfNotNull(source.stop, stopped))
            }
        }
        val (maximum, exhausted) = cursor.stageLimit(source, hasOutput = output != null, stop = stop)
        return PullSummary(
            value = output,
            check = check,
            advance = schedules.choice(steady.ready.advances),
            stop = stop,
            maximum = maximum,
            stopAtMaximum = exhausted,
            repeatCheck = repeatCheck,
            repeatStop = repeatStop,
        )
    }

    private fun Cursor.Staged.afterSeed(maximum: Int?): Cursor.Staged =
        if (step is Step.RunningReduce && !isSeeded && maximum != 1) {
            follow(source, isSeeded = true)
        } else {
            this
        }

    private fun Cursor.hasMandatorySingleton(): Boolean {
        val values = this as? Cursor.Values ?: return false
        return values.index == values.elements.lastIndex && values.elements.lastOrNull()?.isOptional == false
    }

    private fun Cursor.Staged.stageLimit(
        source: PullSummary,
        hasOutput: Boolean,
        stop: SequenceSchedule?,
    ): Pair<Int?, SequenceSchedule> {
        if (!hasOutput) return 0 to (stop ?: CallbackSchedule.Skip)
        val cap = remaining
        val upstream = source.maximum
        val maximum = listOfNotNull(step.upperBound(upstream), cap).minOrNull()
        val exhausted = if (cap != null && (upstream == null || cap <= upstream)) {
            CallbackSchedule.Skip
        } else {
            source.stopAtMaximum
        }
        return maximum to exhausted
    }

    private class StagePhases {
        val ready = PhaseValues()
        val rejected = linkedSetOf<SequenceSchedule>()

        fun add(option: Probe, isAccepted: Boolean?) {
            if (isAccepted != false) ready.add(option)
            if (isAccepted != true) rejected.add(option.effects)
        }
    }

    private fun stagePhases(
        cursor: Cursor.Staged,
        source: PullSummary,
        value: ZipValue,
        check: SequenceSchedule,
    ): StagePhases {
        val phases = StagePhases()
        val checked = Probe(null, check)
        val duplicates = if (source.maximum == 1) emptySet() else cursor.stageDuplicateKeys()
        for (candidate in value.possibleValues()) {
            val isRepeatedKey = candidate.mayRepeatKey(duplicates)
            val next = Ready(candidate, cursor.source, source.advance)
            for (outcome in stageOutcomes(cursor, next)) {
                val option = outcome.asProbe(checked)
                phases.add(option, outcome.isAccepted)
                if (isRepeatedKey) {
                    addRepeatedKeyOutcome(phases = phases, step = cursor.step, option = option, outcome = outcome)
                }
            }
        }
        return phases
    }

    private fun addRepeatedKeyOutcome(phases: StagePhases, step: Step, option: Probe, outcome: StageOutcome) {
        if (step is Step.Minus && outcome.isAccepted == false) {
            // The first match is skipped, but a later match can still be emitted.
            phases.ready.add(option.after(option.effects, widened = false))
        }
        if (step is Step.Distinct) phases.rejected.add(option.effects)
    }

    private fun Cursor.Staged.stageDuplicateKeys(): Set<SequenceKey>? {
        val distinct = step as? Step.Distinct
        val minus = step as? Step.Minus
        return when {
            distinct?.isIdentityKey == false -> null
            distinct != null || minus?.isSingle == true -> source.duplicateKeys()
            else -> emptySet()
        }
    }

    private fun ZipValue.mayRepeatKey(duplicates: Set<SequenceKey>?): Boolean = when {
        duplicates == null -> true
        duplicates.isEmpty() -> false
        else -> expression?.sequenceKey(context)?.let(duplicates::contains) != false
    }

    private fun Cursor.duplicateKeys(): Set<SequenceKey>? {
        val values = this as? Cursor.Values ?: return null
        val keys = values.elements.drop(values.index).map { it.expression?.sequenceKey(context) }
        return if (null in keys) {
            null
        } else {
            val counts = keys.filterNotNull().groupingBy { it }.eachCount()
            counts.filterValues { it > 1 }.keys
        }
    }

    private class PhaseValues {
        private val values = linkedSetOf<ZipValue>()
        val checks = linkedSetOf<SequenceSchedule>()
        val advances = linkedSetOf<SequenceSchedule>()

        fun add(probe: Probe) {
            val ready = probe.ready ?: return
            values.add(ready.value)
            checks.add(probe.effects)
            advances.add(ready.effects)
        }

        fun value(): ZipValue? = values.toList().takeIf { it.isNotEmpty() }?.summarizeValues()
    }

    private fun ZipValue.possibleValues(): Sequence<ZipValue> {
        return if (candidates.isEmpty()) {
            sequenceOf(this)
        } else {
            val unknown = copy(candidates = emptySet()).takeIf { isOpaque || isUnresolved || nested.isNotEmpty() }
            candidates.asSequence().map { ZipValue(it, origins = origins.forValue(it)) } + sequenceOfNotNull(unknown)
        }
    }

    private fun joinSummaries(parts: Collection<PullSummary>): PullSummary {
        val live = parts.filter { it.value != null }
        val values = live.mapNotNull(PullSummary::value)
        val maxima = parts.map(PullSummary::maximum)
        val maximum = maxima.filterNotNull().maxOrNull().takeIf { null !in maxima }
        // Shorter alternatives can stop earlier, but cannot exhaust this cursor at its maximum.
        val longest = if (maximum == null) parts else parts.filter { it.maximum == maximum }
        return PullSummary(
            value = values.takeIf { it.isNotEmpty() }?.summarizeValues(),
            check = schedules.choice(live.map(PullSummary::check)),
            advance = schedules.choice(live.map(PullSummary::advance)),
            stop = joinedEffects(parts.mapNotNull(PullSummary::stop)),
            maximum = maximum,
            stopAtMaximum = schedules.choice(longest.map(PullSummary::stopAtMaximum)).takeUnless {
                it == CallbackSchedule.Pending
            } ?: CallbackSchedule.Skip,
            repeatCheck = schedules.choice(live.map(PullSummary::repeatCheck)),
            repeatStop = joinedEffects(parts.mapNotNull(PullSummary::repeatStop)),
        )
    }

    private fun joinedEffects(effects: Collection<SequenceSchedule>): SequenceSchedule? =
        effects.takeIf { it.isNotEmpty() }?.let(schedules::choice)

    private fun Cursor.Staged.follow(
        after: Cursor,
        remaining: Int? = this.remaining,
        seen: Set<SequenceKey> = this.seen,
        isSeeded: Boolean = this.isSeeded,
    ): Cursor.Staged {
        val isStationary = after === source && remaining == this.remaining
        if (isStationary && seen == this.seen && isSeeded == this.isSeeded) return this
        val position = StagePosition(
            source = after,
            step = step,
            hasEffects = hasEffects,
            remaining = remaining,
            seen = seen,
            isSeeded = isSeeded,
        )
        return stages.getOrPut(position) {
            Cursor.Staged(
                source = after,
                step = step,
                hasEffects = hasEffects,
                remaining = remaining,
                seen = seen,
                isSeeded = isSeeded,
            )
        }
    }

    private fun action(schedule: SequenceSchedule, expression: KtExpression?, effects: Boolean): SequenceSchedule =
        if (effects) bind(schedule, expression) else CallbackSchedule.Skip

    private fun Probe.after(before: SequenceSchedule, widened: Boolean): Probe =
        if (before == CallbackSchedule.Skip && (!widened || isWidened)) {
            this
        } else {
            copy(effects = schedules.chain(before, effects), isWidened = isWidened || widened)
        }

    private fun Output.accepts(value: ZipValue): Boolean? = when {
        this == Output.Dropped || value.expression?.isNullLiteral() == true -> false
        value.expression.mayBeNull(context) -> null
        else -> true
    }
}

private const val MAX_EXACT_ZIP_CHECKS = MAX_TRACKED_POSITIONS * MAX_TRACKED_POSITIONS

private fun Element.zipValue(): ZipValue = ZipValue(
    expression = expression.takeUnless { isSpread },
    isUnresolved = expression == null && opaqueMembers == null || isSpread,
    nested = opaqueMembers.orEmpty(),
    hasRecordedSources = opaqueMembers != null,
    origins = if (isSpread && expression != null) {
        origins + SequenceOrigins(unresolvedInputs = setOf(expression))
    } else {
        origins
    },
)

internal fun ZipValue.opaqueOutputOrigins(context: BindingContext, hasCallbackOutput: Boolean): SequenceOrigins =
    recordedOrigins().asOpaqueOutput(contained(), context, hasCallbackOutput)

private fun Output.zipValue(input: ZipValue, context: BindingContext, hasCallbacks: Boolean): ZipValue = when (this) {
    Output.Input -> input
    is Output.Value -> ZipValue(expression)
    Output.Dropped -> ZipValue(isUnresolved = false)
    Output.Unknown -> ZipValue(
        isUnresolved = false,
        origins = input.opaqueOutputOrigins(context, hasCallbacks),
        hasRecordedSources = true,
    )
}
