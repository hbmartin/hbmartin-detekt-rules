package me.haroldmartin.detektrules

import org.jetbrains.kotlin.cfg.pseudocode.Pseudocode
import org.jetbrains.kotlin.descriptors.CallableDescriptor
import org.jetbrains.kotlin.descriptors.VariableDescriptor
import org.jetbrains.kotlin.psi.KtExpression

private typealias Bindings = Map<VariableDescriptor, Set<KtExpression>>

// Only invocations whose bodies read function bindings need contextual evaluation.
internal class CallEffects(
    private val sites: LocalCallbackSites,
    private val exit: (CallbackSchedule.Invoke<Pseudocode>, CallableDescriptor, Bindings) -> WriteEffect,
) {
    private data class Flow(val effect: WriteEffect, val bindings: Bindings)

    private data class Step(val schedule: CallbackSchedule<Pseudocode>, val input: Flow)

    @Suppress("AvoidMutableCollections", "AvoidVarsExceptWithDelegate")
    fun apply(schedule: CallbackSchedule<Pseudocode>, variable: CallableDescriptor, bindings: Bindings): WriteEffect {
        val results = mutableMapOf<Step, Flow>()
        val walk = DeepRecursiveFunction<Step, Flow> { step ->
            val (node, input) = step
            results[step] ?: when (node) {
                CallbackSchedule.Skip -> {
                    input
                }
                CallbackSchedule.Pending -> {
                    BOTTOM
                }
                is CallbackSchedule.Invoke -> {
                    invoke(node, variable, input)
                }
                is CallbackSchedule.Choice -> {
                    node.options.fold(BOTTOM) { state, option -> state.join(callRecursive(Step(option, input))) }
                }
                is CallbackSchedule.Chain -> {
                    val before = callRecursive(Step(node.before, input))
                    callRecursive(Step(node.after, before))
                }
                is CallbackSchedule.Repeat -> {
                    var current = input
                    do {
                        val next = current.join(callRecursive(Step(node.iteration, current)))
                        val isStable = next == current
                        current = next
                    } while (!isStable)
                    current
                }
            }.also { results[step] = it }
        }
        return walk(Step(schedule, Flow(PASS, bindings))).effect
    }

    private fun invoke(call: CallbackSchedule.Invoke<Pseudocode>, variable: CallableDescriptor, input: Flow): Flow {
        val required = sites.inputsFor(call.body)
        val bindings = input.bindings.filterKeys { it in required }
        val effects = input.effect.followedBy(exit(call, variable, bindings))
        return if (effects.isReachable) {
            val outgoing = input.bindings.mapValues { (binding, incoming) ->
                val write = exit(call, binding, bindings)
                write.writes + incoming.takeIf { write.hasPass }.orEmpty()
            }
            Flow(effects, outgoing)
        } else {
            BOTTOM
        }
    }

    private fun Flow.join(other: Flow): Flow = when {
        !effect.isReachable -> {
            other
        }
        !other.effect.isReachable || this == other -> {
            this
        }
        else -> {
            val joined = bindings.mapValues { (binding, value) -> value + other.bindings[binding].orEmpty() }
            Flow(effect + other.effect, joined)
        }
    }

    private companion object {
        val BOTTOM = Flow(UNREACHABLE, emptyMap())
    }
}
