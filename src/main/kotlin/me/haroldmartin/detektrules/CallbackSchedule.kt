package me.haroldmartin.detektrules

// A call may run one of several bodies, or run stages in order when it consumes a lazy pipeline.
internal sealed interface CallbackSchedule<out T> {
    data object Skip : CallbackSchedule<Nothing>
    data object Pending : CallbackSchedule<Nothing>
    data class Invoke<T>(val body: T) : CallbackSchedule<T>
    data class Choice<T>(val options: List<CallbackSchedule<T>>) : CallbackSchedule<T>
    data class Chain<T>(val steps: List<CallbackSchedule<T>>) : CallbackSchedule<T>
    data class Repeat<T>(val iteration: CallbackSchedule<T>) : CallbackSchedule<T>
}

internal fun <T> chooseCallbacks(options: List<CallbackSchedule<T>>): CallbackSchedule<T> {
    val paths = options.filterNot { it == CallbackSchedule.Pending }.distinct()
    return paths.singleOrNull() ?: CallbackSchedule.Choice(paths).takeIf { paths.isNotEmpty() }
        ?: CallbackSchedule.Pending
}

internal fun <T> chainCallbacks(steps: List<CallbackSchedule<T>>): CallbackSchedule<T> {
    val calls = steps.filterNot { it == CallbackSchedule.Skip }
    return calls.singleOrNull() ?: CallbackSchedule.Chain(calls).takeIf { calls.isNotEmpty() }
        ?: CallbackSchedule.Skip
}

internal fun <T, R> CallbackSchedule<T>.mapBodies(transform: (T) -> CallbackSchedule<R>): CallbackSchedule<R> =
    when (this) {
        CallbackSchedule.Skip -> CallbackSchedule.Skip
        CallbackSchedule.Pending -> CallbackSchedule.Pending
        is CallbackSchedule.Invoke -> transform(body)
        is CallbackSchedule.Choice -> chooseCallbacks(options.map { it.mapBodies(transform) })
        is CallbackSchedule.Chain -> chainCallbacks(steps.map { it.mapBodies(transform) })
        is CallbackSchedule.Repeat -> CallbackSchedule.Repeat(iteration.mapBodies(transform))
    }
