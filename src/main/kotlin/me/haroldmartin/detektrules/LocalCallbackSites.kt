package me.haroldmartin.detektrules

import org.jetbrains.kotlin.cfg.pseudocode.Pseudocode
import org.jetbrains.kotlin.cfg.pseudocode.instructions.Instruction
import org.jetbrains.kotlin.cfg.pseudocode.instructions.KtElementInstruction
import org.jetbrains.kotlin.cfg.pseudocode.instructions.eval.CallInstruction
import org.jetbrains.kotlin.cfg.pseudocode.instructions.eval.WriteValueInstruction
import org.jetbrains.kotlin.cfg.pseudocode.instructions.jumps.ReturnValueInstruction
import org.jetbrains.kotlin.cfg.pseudocode.instructions.special.InlinedLocalFunctionDeclarationInstruction
import org.jetbrains.kotlin.contracts.description.EventOccurrencesRange
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.resolve.BindingContext

internal data class LocalInvocation(
    val site: Instruction,
    val before: CallbackSchedule<Pseudocode>,
    val after: CallbackSchedule<Pseudocode>,
)

// Each invocation has its own continuation. An escape enters a detached body with no return to the escape site.
internal class LocalCallbackSites(
    root: Pseudocode,
    bodies: Set<Pseudocode>,
    instructions: List<KtElementInstruction>,
    private val context: BindingContext,
    definitions: (KtNameReferenceExpression) -> Collection<KtExpression>?,
) {
    private val sources = CallbackSources(context, definitions)
    private val byFunction = bodies.associateBy { it.correspondingElement }
    private val inlineBodies = instructions.filterIsInstance<InlinedLocalFunctionDeclarationInstruction>()
        .groupBy { it.owner }
        .mapValues { (_, inline) -> inline.map { it.body.correspondingElement }.toSet() }

    val calls = instructions.mapNotNull { site ->
        val schedule = site.schedule()
        schedule.takeUnless { it == CallbackSchedule.Skip }?.let { site to it }
    }.toMap()
    val escapes = instructions.mapNotNull { site ->
        val escaped = site.escapedBodies()
        escaped.takeIf { it.isNotEmpty() }?.let { site to it }
    }.toMap()

    private val invocations = calls.flatMap { (site, schedule) -> schedule.invocations(site) }
    private val reachable = reachableBodies(root)
    val entries = invocations.filter { (_, invocation) -> invocation.site.owner in reachable }
        .groupBy({ it.first }, { it.second })
    val escapeSites = escapes.filterKeys { it.owner in reachable }
        .flatMap { (site, escaped) -> escaped.map { it to site } }
        .groupBy({ it.first }, { it.second })

    private fun reachableBodies(root: Pseudocode): Set<Pseudocode> = buildSet {
        val entered = invocations.map { (body, invocation) -> invocation.site.owner to body }
        val detached = escapes.flatMap { (site, escaped) -> escaped.map { site.owner to it } }
        val edges = (entered + detached).groupBy({ it.first }, { it.second })
        val visit = DeepRecursiveFunction<Pseudocode, Unit> { body ->
            if (add(body)) edges[body].orEmpty().forEach { callRecursive(it) }
        }
        visit(root)
    }

    private fun KtElementInstruction.schedule(): CallbackSchedule<Pseudocode> = when (this) {
        is CallInstruction -> {
            sources.schedule(resolvedCall, element).mapBodies { function ->
                val body = byFunction[function]?.takeUnless { function in inlineBodies[owner].orEmpty() }
                body?.let { CallbackSchedule.Invoke(it) } ?: CallbackSchedule.Skip
            }
        }
        is InlinedLocalFunctionDeclarationInstruction -> {
            val call = CallbackSchedule.Invoke(body)
            when (kind) {
                EventOccurrencesRange.EXACTLY_ONCE -> {
                    call
                }
                EventOccurrencesRange.AT_LEAST_ONCE, EventOccurrencesRange.MORE_THAN_ONCE -> {
                    chainCallbacks(listOf(call, CallbackSchedule.Repeat(call)))
                }
                EventOccurrencesRange.ZERO -> {
                    CallbackSchedule.Skip
                }
                EventOccurrencesRange.AT_MOST_ONCE -> {
                    chooseCallbacks(listOf(CallbackSchedule.Skip, call))
                }
                EventOccurrencesRange.UNKNOWN -> {
                    CallbackSchedule.Repeat(call)
                }
            }
        }
        else -> {
            CallbackSchedule.Skip
        }
    }

    private fun KtElementInstruction.escapedBodies(): List<Pseudocode> {
        val functions = when (this) {
            is CallInstruction -> {
                val call = resolvedCall
                val assignment = element as? KtBinaryExpression
                val retained = assignment?.escapingAssignmentOperand(context)
                when {
                    retained != null -> {
                        sources.containedFunctions(retained)
                    }
                    call.callbackTiming(context) == CallbackTiming.UNKNOWN -> {
                        call.callbackArguments(context).flatMap(sources::containedFunctions)
                    }
                    else -> {
                        emptyList()
                    }
                }
            }
            is ReturnValueInstruction -> {
                sources.containedFunctions(returnedValue.element as? KtExpression)
            }
            is WriteValueInstruction -> {
                sources.containedFunctions((element as? KtBinaryExpression)?.escapingAssignmentOperand(context))
            }
            else -> {
                emptyList()
            }
        }
        return functions.mapNotNull(byFunction::get).distinct()
    }
}

private fun CallbackSchedule<Pseudocode>.invocations(site: Instruction): List<Pair<Pseudocode, LocalInvocation>> =
    buildList {
        fun visit(
            schedule: CallbackSchedule<Pseudocode>,
            before: List<CallbackSchedule<Pseudocode>>,
            after: List<CallbackSchedule<Pseudocode>>,
        ) {
            when (schedule) {
                is CallbackSchedule.Invoke -> {
                    add(schedule.body to LocalInvocation(site, chainCallbacks(before), chainCallbacks(after)))
                }
                is CallbackSchedule.Choice -> {
                    schedule.options.forEach { visit(it, before, after) }
                }
                is CallbackSchedule.Chain -> {
                    schedule.steps.forEachIndexed { index, step ->
                        visit(step, before + schedule.steps.take(index), schedule.steps.drop(index + 1) + after)
                    }
                }
                is CallbackSchedule.Repeat -> {
                    visit(schedule.iteration, before + schedule, listOf(schedule) + after)
                }
                CallbackSchedule.Skip, CallbackSchedule.Pending -> {}
            }
        }
        visit(this@invocations, emptyList(), emptyList())
    }
