package me.haroldmartin.detektrules

import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.descriptors.ValueParameterDescriptor
import org.jetbrains.kotlin.psi.KtDeclarationWithBody
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.resolve.BindingContext

internal data class CallbackInput(
    val parameter: ValueParameterDescriptor?,
    val expression: KtExpression? = null,
    val additionalExpressions: Map<ValueParameterDescriptor, KtExpression> = emptyMap(),
    val possibleExpressions: Map<ValueParameterDescriptor, Set<KtExpression>> = emptyMap(),
    val dispatchReceiver: CallbackReceiverInput? = null,
    // Parameters that may hold a value nothing describes, e.g. a fold accumulator after its first call.
    val unknownParameters: Set<ValueParameterDescriptor> = emptySet(),
)

internal data class CallbackReceiverInput(val expressions: Set<KtExpression>, val isUnknown: Boolean)

internal data class FoldSeed(
    val expression: KtExpression,
    val slot: Int,
    val subsequent: CallbackReceiverInput,
)

internal fun FoldSeed.accumulatorInput(hasStarted: Boolean?): AccumulatorInput {
    val known = when (hasStarted) {
        null -> setOf(expression)
        true -> subsequent.expressions
        false -> subsequent.expressions + expression
    }
    return AccumulatorInput(slot, CallbackReceiverInput(known, hasStarted != null && subsequent.isUnknown))
}

// An identity result keeps either the seed or a result already returned by another iteration.
internal fun CallbackTargets.foldSeed(expression: KtExpression, slot: Int, context: BindingContext): FoldSeed {
    val sources = targets.map { it.accumulatorResults(slot, context) }
    val hasIdentityResult = sources.any { it?.hasIdentity == true }
    val seed = expression.takeIf { hasIdentityResult }
    val known = sources.filterNotNull().flatMap { it.fresh }.toSet() + listOfNotNull(seed)
    val hasUnknownResult = hasUnknown || sources.isEmpty() || sources.any { it == null || it.hasUnknown }
    return FoldSeed(expression, slot, CallbackReceiverInput(known, hasUnknownResult))
}

private data class AccumulatorResults(
    val hasIdentity: Boolean,
    val fresh: Set<KtExpression>,
    val hasUnknown: Boolean,
)

private fun CallbackTarget.accumulatorResults(slot: Int, context: BindingContext): AccumulatorResults? {
    val parameter = parameter(slot, context)
    val isConcrete = origin?.reference == null || context[BindingContext.FUNCTION, body]?.modality == Modality.FINAL
    val declaration = (body as? KtDeclarationWithBody)?.takeIf { isConcrete }
    if (parameter == null || declaration == null) return null
    val results = declaration.resultExpressions(context).flatMap(::outputExpressions).map { it.stableOrigin(context) }
    val (identity, other) = results.partition {
        (it as? KtNameReferenceExpression)?.referencedVariable(context)?.original == parameter.original
    }
    val fresh = other.filter { it.isFreshCallbackReceiver(context) }.toSet()
    return AccumulatorResults(identity.isNotEmpty(), fresh, results.isEmpty() || other.any { it !in fresh })
}
internal data class AccumulatorInput(val slot: Int, val receiver: CallbackReceiverInput)

internal fun CallbackSchedules<KtFunction>.withAccumulator(
    schedule: SequenceSchedule,
    accumulator: AccumulatorInput?,
    context: BindingContext,
): SequenceSchedule = if (accumulator == null) {
    schedule
} else {
    map(schedule) { invocation ->
        val target = CallbackTarget(invocation.body, invocation.origin)
        val parameter = target.parameter(accumulator.slot, context)
        val input = invocation.input ?: CallbackInput(parameter = null)
        val receiver = accumulator.receiver
        val bound = when {
            parameter != null && (receiver.expressions.isNotEmpty() || receiver.isUnknown) -> {
                val known = receiver.expressions.takeIf { it.isNotEmpty() }?.let { parameter to it }
                input.copy(
                    possibleExpressions = input.possibleExpressions + listOfNotNull(known),
                    unknownParameters = input.unknownParameters + setOfNotNull(parameter.takeIf { receiver.isUnknown }),
                )
            }
            accumulator.slot == 0 && target.hasUnboundDispatchReceiver(context) -> {
                input.copy(dispatchReceiver = accumulator.receiver)
            }
            else -> {
                invocation.input
            }
        }
        invoke(
            body = invocation.body,
            isConsumedResult = invocation.isConsumedResult,
            input = bound,
            origin = invocation.origin,
        )
    }
}

// Interned nodes compare by identity. Child references in the table's keys never trigger recursive hashing.
@Suppress("UseDataClass")
internal sealed interface CallbackSchedule<out T> {
    data object Skip : CallbackSchedule<Nothing>
    data object Pending : CallbackSchedule<Nothing>
    class Invoke<T>(
        val body: T,
        val isConsumedResult: Boolean,
        val input: CallbackInput?,
        val origin: CallbackOrigin?,
    ) : CallbackSchedule<T>
    class Choice<T>(val options: List<CallbackSchedule<T>>) : CallbackSchedule<T>
    class Chain<T>(val before: CallbackSchedule<T>, val after: CallbackSchedule<T>) : CallbackSchedule<T>
    class Repeat<T>(val iteration: CallbackSchedule<T>, val maximum: Int?) : CallbackSchedule<T>

    // The exact graph is used for effects. The one-position summary bounds contextual invocation indexing.
    class Replay<T>(
        val exact: CallbackSchedule<T>,
        val iteration: CallbackSchedule<T>,
        val maximum: Int,
    ) : CallbackSchedule<T>
}

@Suppress("AvoidMutableCollections")
internal class CallbackSchedules<T : Any> {
    private data class CallKey<T>(
        val body: T,
        val isConsumedResult: Boolean,
        val input: CallbackInput?,
        val origin: CallbackOrigin?,
    )

    private data class ReplayKey<T>(
        val exact: CallbackSchedule<T>,
        val iteration: CallbackSchedule<T>,
        val maximum: Int,
    )

    private val calls = mutableMapOf<CallKey<T>, CallbackSchedule.Invoke<T>>()
    private val choices = mutableMapOf<Set<CallbackSchedule<T>>, CallbackSchedule.Choice<T>>()
    private val chains = mutableMapOf<Pair<CallbackSchedule<T>, CallbackSchedule<T>>, CallbackSchedule.Chain<T>>()
    private val repeats = mutableMapOf<Pair<CallbackSchedule<T>, Int?>, CallbackSchedule.Repeat<T>>()
    private val replays = mutableMapOf<ReplayKey<T>, CallbackSchedule.Replay<T>>()

    fun invoke(
        body: T,
        isConsumedResult: Boolean = false,
        input: CallbackInput? = null,
        origin: CallbackOrigin? = null,
    ): CallbackSchedule<T> {
        val key = CallKey(body = body, isConsumedResult = isConsumedResult, input = input, origin = origin)
        return calls.getOrPut(key) {
            CallbackSchedule.Invoke(
                body = body,
                isConsumedResult = isConsumedResult,
                input = input,
                origin = origin,
            )
        }
    }

    fun choice(options: Collection<CallbackSchedule<T>>): CallbackSchedule<T> {
        val paths = options.filterNot { it == CallbackSchedule.Pending }.toSet()
        return paths.singleOrNull() ?: if (paths.isEmpty()) {
            CallbackSchedule.Pending
        } else {
            choices.getOrPut(paths) { CallbackSchedule.Choice(paths.toList()) }
        }
    }

    fun chain(before: CallbackSchedule<T>, after: CallbackSchedule<T>): CallbackSchedule<T> = when {
        before == CallbackSchedule.Skip -> after
        after == CallbackSchedule.Skip -> before
        else -> chains.getOrPut(before to after) { CallbackSchedule.Chain(before, after) }
    }

    fun repeat(iteration: CallbackSchedule<T>): CallbackSchedule<T> = when (iteration) {
        CallbackSchedule.Skip, CallbackSchedule.Pending -> {
            CallbackSchedule.Skip
        }
        is CallbackSchedule.Repeat -> {
            if (iteration.maximum == null) iteration else internRepeat(iteration, maximum = null)
        }
        is CallbackSchedule.Invoke, is CallbackSchedule.Choice, is CallbackSchedule.Chain,
        is CallbackSchedule.Replay,
        -> {
            internRepeat(iteration, maximum = null)
        }
    }

    fun boundedRepeat(iteration: CallbackSchedule<T>, maximum: Int): CallbackSchedule<T> = when {
        maximum == 0 || iteration == CallbackSchedule.Skip || iteration == CallbackSchedule.Pending -> {
            CallbackSchedule.Skip
        }
        maximum == 1 -> {
            choice(listOf(CallbackSchedule.Skip, iteration))
        }
        else -> {
            internRepeat(iteration, maximum)
        }
    }

    private fun internRepeat(iteration: CallbackSchedule<T>, maximum: Int?): CallbackSchedule.Repeat<T> =
        repeats.getOrPut(iteration to maximum) { CallbackSchedule.Repeat(iteration, maximum) }

    fun replay(exact: CallbackSchedule<T>, iteration: CallbackSchedule<T>, maximum: Int): CallbackSchedule<T> {
        if (exact == CallbackSchedule.Skip || exact == CallbackSchedule.Pending) return exact
        val key = ReplayKey(exact, iteration, maximum)
        return replays.getOrPut(key) { CallbackSchedule.Replay(exact, iteration, maximum) }
    }

    @Suppress("NoCallbacksInFunctions")
    fun <R> map(
        schedule: CallbackSchedule<R>,
        transform: (CallbackSchedule.Invoke<R>) -> CallbackSchedule<T>,
    ): CallbackSchedule<T> = schedule.fold(
        skip = CallbackSchedule.Skip,
        pending = CallbackSchedule.Pending,
        invoke = transform,
        choice = ::choice,
        chain = ::chain,
        repeat = ::repeat,
        boundedRepeat = ::boundedRepeat,
        replay = ::replay,
    )
}

// Memoize by node identity within one evaluation. The trampoline advances child nodes without JVM recursion.
@Suppress("AvoidMutableCollections", "LongParameterList", "NamedArguments")
internal fun <T, R : Any> CallbackSchedule<T>.fold(
    skip: R,
    pending: R,
    invoke: (CallbackSchedule.Invoke<T>) -> R,
    choice: (List<R>) -> R,
    chain: (R, R) -> R,
    repeat: (R) -> R,
    boundedRepeat: (R, Int) -> R = { iteration, maximum ->
        iteration.foldBoundedRepeat(maximum = maximum, skip = skip, choice = choice, chain = chain)
    },
    replay: ((R, R, Int) -> R)? = null,
): R {
    val results = mutableMapOf<CallbackSchedule<T>, R>()
    val visit = DeepRecursiveFunction<CallbackSchedule<T>, R> { node ->
        results[node] ?: when (node) {
            CallbackSchedule.Skip -> {
                skip
            }
            CallbackSchedule.Pending -> {
                pending
            }
            is CallbackSchedule.Invoke -> {
                invoke(node)
            }
            is CallbackSchedule.Choice -> {
                choice(node.options.map { callRecursive(it) })
            }
            is CallbackSchedule.Chain -> {
                chain(callRecursive(node.before), callRecursive(node.after))
            }
            is CallbackSchedule.Repeat -> {
                val iteration = callRecursive(node.iteration)
                val maximum = node.maximum
                if (maximum == null) repeat(iteration) else boundedRepeat(iteration, maximum)
            }
            is CallbackSchedule.Replay -> {
                val exact = callRecursive(node.exact)
                replay?.invoke(exact, callRecursive(node.iteration), node.maximum) ?: exact
            }
        }.also { results[node] = it }
    }
    return visit(this)
}

// Each factor can skip an occurrence. Doubling shares the meaning of equal-sized prefixes.
@Suppress("AvoidVarsExceptWithDelegate")
private fun <R> R.foldBoundedRepeat(maximum: Int, skip: R, choice: (List<R>) -> R, chain: (R, R) -> R): R {
    var factor = choice(listOf(skip, this))
    var result = skip
    var remaining = maximum
    while (remaining > 0) {
        if (remaining % 2 != 0) result = chain(result, factor)
        remaining /= 2
        if (remaining > 0) factor = chain(factor, factor)
    }
    return result
}

@Suppress("AvoidVarsExceptWithDelegate")
internal inline fun <R> R.repeatToFixpoint(maximum: Int?, update: (R) -> R): R {
    var current = this
    var remaining = maximum
    do {
        val next = update(current)
        val isStable = next == current
        current = next
        remaining = remaining?.minus(1)
    } while (!isStable && remaining != 0)
    return current
}

// Exact replay schedules share subgraphs. Cache their transfer results without changing ordinary schedule evaluation.
@Suppress("AvoidMutableCollections", "AvoidVarsExceptWithDelegate")
internal class ReplayMemo<K, V : Any> {
    private var isEnabled = false
    private val values by lazy(LazyThreadSafetyMode.NONE) { mutableMapOf<K, V>() }

    fun enable() {
        isEnabled = true
    }

    operator fun get(key: K): V? = if (isEnabled) values[key] else null

    fun remember(key: K, value: V) {
        if (isEnabled) values[key] = value
    }
}

internal fun <T> CallbackSchedule<T>.invokedBodies(): Set<T> = invocations().map { it.body }.toSet()

internal fun <T> CallbackSchedule<T>.invocations(): Set<CallbackSchedule.Invoke<T>> = buildSet {
    val found = this
    buildSet<CallbackSchedule<T>> {
        val visit = DeepRecursiveFunction<CallbackSchedule<T>, Unit> { node ->
            if (add(node)) {
                when (node) {
                    CallbackSchedule.Skip, CallbackSchedule.Pending -> {
                        // A terminal node has no bodies to visit.
                    }
                    is CallbackSchedule.Invoke -> {
                        found.add(node)
                    }
                    is CallbackSchedule.Choice -> {
                        node.options.forEach { callRecursive(it) }
                    }
                    is CallbackSchedule.Chain -> {
                        callRecursive(node.before)
                        callRecursive(node.after)
                    }
                    is CallbackSchedule.Repeat -> {
                        callRecursive(node.iteration)
                    }
                    is CallbackSchedule.Replay -> {
                        callRecursive(node.exact)
                    }
                }
            }
        }
        visit(this@invocations)
    }
}
