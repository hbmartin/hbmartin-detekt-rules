package me.haroldmartin.detektrules

import org.jetbrains.kotlin.psi.KtExpression

// Interned nodes compare by identity. Child references in the table's keys never trigger recursive hashing.
@Suppress("UseDataClass")
internal sealed interface CallbackSchedule<out T> {
    data object Skip : CallbackSchedule<Nothing>
    data object Pending : CallbackSchedule<Nothing>
    class Invoke<T>(
        val body: T,
        val isConsumedResult: Boolean,
        val element: KtExpression?,
    ) : CallbackSchedule<T>
    class Choice<T>(val options: List<CallbackSchedule<T>>) : CallbackSchedule<T>
    class Chain<T>(val before: CallbackSchedule<T>, val after: CallbackSchedule<T>) : CallbackSchedule<T>
    class Repeat<T>(val iteration: CallbackSchedule<T>) : CallbackSchedule<T>
}

@Suppress("AvoidMutableCollections")
internal class CallbackSchedules<T : Any> {
    private val calls = mutableMapOf<Triple<T, Boolean, KtExpression?>, CallbackSchedule.Invoke<T>>()
    private val choices = mutableMapOf<Set<CallbackSchedule<T>>, CallbackSchedule.Choice<T>>()
    private val chains = mutableMapOf<Pair<CallbackSchedule<T>, CallbackSchedule<T>>, CallbackSchedule.Chain<T>>()
    private val repeats = mutableMapOf<CallbackSchedule<T>, CallbackSchedule.Repeat<T>>()

    fun invoke(body: T, isConsumedResult: Boolean = false, element: KtExpression? = null): CallbackSchedule<T> =
        calls.getOrPut(Triple(body, isConsumedResult, element)) {
            CallbackSchedule.Invoke(body, isConsumedResult, element)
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
            iteration
        }
        is CallbackSchedule.Invoke, is CallbackSchedule.Choice, is CallbackSchedule.Chain -> {
            repeats.getOrPut(iteration) { CallbackSchedule.Repeat(iteration) }
        }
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
): R {
    val results = mutableMapOf<CallbackSchedule<T>, R>()
    val visit = DeepRecursiveFunction<CallbackSchedule<T>, R> { node ->
        results[node] ?: when (node) {
            CallbackSchedule.Skip -> skip
            CallbackSchedule.Pending -> pending
            is CallbackSchedule.Invoke -> invoke(node)
            is CallbackSchedule.Choice -> choice(node.options.map { callRecursive(it) })
            is CallbackSchedule.Chain -> chain(callRecursive(node.before), callRecursive(node.after))
            is CallbackSchedule.Repeat -> repeat(callRecursive(node.iteration))
        }.also { results[node] = it }
    }
    return visit(this)
}

internal fun <T> CallbackSchedule<T>.invokedBodies(): Set<T> = buildSet {
    val found = this
    buildSet<CallbackSchedule<T>> {
        val visit = DeepRecursiveFunction<CallbackSchedule<T>, Unit> { node ->
            if (add(node)) {
                when (node) {
                    CallbackSchedule.Skip, CallbackSchedule.Pending -> {
                        // A terminal node has no bodies to visit.
                    }
                    is CallbackSchedule.Invoke -> {
                        found.add(node.body)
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
                }
            }
        }
        visit(this@invokedBodies)
    }
}
