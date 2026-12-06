package me.haroldmartin.detektrules

import org.jetbrains.kotlin.psi.KtFunction

internal data class CallbackTargets(val functions: Set<KtFunction>, val hasUnknown: Boolean)

internal val UNKNOWN_TARGET = CallbackTargets(emptySet(), true)

internal fun List<CallbackTargets>.combined(): CallbackTargets = if (isEmpty()) {
    UNKNOWN_TARGET
} else {
    CallbackTargets(flatMap { it.functions }.toSet(), any { it.hasUnknown })
}

internal fun CallbackTargets.schedule(schedules: CallbackSchedules<KtFunction>): CallbackSchedule<KtFunction> {
    val known = functions.map { schedules.invoke(it) }
    return schedules.choice(known + listOfNotNull(CallbackSchedule.Skip.takeIf { hasUnknown }))
}
