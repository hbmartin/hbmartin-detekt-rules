package me.haroldmartin.detektrules

import org.jetbrains.kotlin.cfg.pseudocode.Pseudocode
import org.jetbrains.kotlin.cfg.pseudocode.PseudocodeUtil
import org.jetbrains.kotlin.cfg.pseudocode.instructions.Instruction
import org.jetbrains.kotlin.cfg.pseudocode.instructions.eval.WriteValueInstruction
import org.jetbrains.kotlin.cfg.pseudocode.instructions.special.SubroutineEnterInstruction
import org.jetbrains.kotlin.cfg.pseudocode.instructions.special.SubroutineExitInstruction
import org.jetbrains.kotlin.descriptors.CallableDescriptor
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.resolve.BindingContext

// A body summary is relative to its own entry. Only reads in that body use the union of its callers' incoming writes.
@Suppress("TooManyFunctions")
internal class LocalReachingWrites(
    private val root: Pseudocode,
    private val sites: LocalCallbackSites,
    private val variable: CallableDescriptor,
    private val context: BindingContext,
) {
    private sealed interface Incoming {
        data class After(val instruction: Instruction) : Incoming
        data class Entry(val body: Pseudocode) : Incoming
    }

    private sealed interface Subsequent {
        data class Before(val instruction: Instruction) : Subsequent
        data class Continuation(val body: Pseudocode) : Subsequent
    }

    private val definitions = LocalFlowWorklist<Incoming, WriteEffect>(UNREACHABLE, ::incoming)
    private val future = LocalFlowWorklist<Subsequent, WriteEffect>(UNREACHABLE, ::subsequent)

    fun before(instructions: List<Instruction>): Set<KtExpression> = buildSet {
        val entries = instructions.flatMap { listOf(Incoming.Entry(it.owner)) + it.predecessors().map(Incoming::After) }
        val facts = entries.zip(definitions.resolve(entries)).toMap()
        instructions.forEach { instruction ->
            val relative = before(instruction) { facts.getValue(it) }
            addAll(facts.getValue(Incoming.Entry(instruction.owner)).followedBy(relative).writes)
        }
    }

    private fun incoming(node: Incoming, fact: FlowFacts<Incoming, WriteEffect>): WriteEffect = when (node) {
        is Incoming.After -> {
            val instruction = node.instruction
            if (instruction is SubroutineEnterInstruction) PASS else writeTransfer(instruction, fact)
        }
        is Incoming.Entry -> {
            if (node.body == root) PASS else entryWrites(node.body, fact)
        }
    }

    private fun writeTransfer(instruction: Instruction, fact: FlowFacts<Incoming, WriteEffect>): WriteEffect {
        val before = before(instruction, fact)
        val write = instruction.writeOf(variable, context)
        val local = if (write != null) {
            WriteEffect(setOf(write), false)
        } else {
            sites.calls[instruction].effect({ fact[Incoming.After(it.exitInstruction)] }, WriteEffect::followedBy)
        }
        return before.followedBy(local)
    }

    private fun before(instruction: Instruction, fact: FlowFacts<Incoming, WriteEffect>): WriteEffect =
        instruction.predecessors().fold(UNREACHABLE) { result, node -> result + fact[Incoming.After(node)] }

    private fun entryWrites(body: Pseudocode, fact: FlowFacts<Incoming, WriteEffect>): WriteEffect {
        val called = sites.entries[body].orEmpty().fold(UNREACHABLE) { result, entry ->
            val prefix = entry.before.effect({ fact[Incoming.After(it.exitInstruction)] }, WriteEffect::followedBy)
            result + atSite(entry.site, fact).followedBy(prefix)
        }
        return sites.escapeSites[body].orEmpty().fold(called) { result, site ->
            val available = atSite(site, fact)
            if (!available.isReachable) result else result + available + WriteEffect(afterEscape(site), false)
        }
    }

    private fun atSite(site: Instruction, fact: FlowFacts<Incoming, WriteEffect>): WriteEffect =
        fact[Incoming.Entry(site.owner)].followedBy(before(site, fact))

    private fun afterEscape(site: Instruction): Set<KtExpression> {
        val next = site.successors().map(Subsequent::Before)
        val detached = sites.escapes[site].orEmpty().map { Subsequent.Before(it.enterInstruction) }
        val continuation = Subsequent.Continuation(site.owner)
        val facts = (next + detached + continuation).let { it.zip(future.resolve(it)).toMap() }
        val remainder = next.fold(UNREACHABLE) { result, node -> result + facts.getValue(node) }
        val resumed = remainder.thenCollect(facts.getValue(continuation))
        return detached.fold(resumed.writes) { writes, node -> writes + facts.getValue(node).writes }
    }

    private fun subsequent(node: Subsequent, fact: FlowFacts<Subsequent, WriteEffect>): WriteEffect = when (node) {
        is Subsequent.Before -> {
            val instruction = node.instruction
            if (instruction is SubroutineExitInstruction) {
                if (instruction.isError) UNREACHABLE else PASS
            } else {
                futureTransfer(instruction, fact)
            }
        }
        is Subsequent.Continuation -> {
            sites.entries[node.body].orEmpty().fold(UNREACHABLE) { result, entry ->
                val suffix = entry.after.futureEffect(fact)
                val local = suffix.thenCollect(afterSite(entry.site, fact))
                result + local.thenCollect(fact[Subsequent.Continuation(entry.site.owner)])
            }
        }
    }

    private fun futureTransfer(instruction: Instruction, fact: FlowFacts<Subsequent, WriteEffect>): WriteEffect {
        val call = sites.calls[instruction].futureEffect(fact)
        val next = call.thenCollect(afterSite(instruction, fact))
        val detached = sites.escapes[instruction].orEmpty()
            .flatMap { fact[Subsequent.Before(it.enterInstruction)].writes }
        return WriteEffect(next.writes + listOfNotNull(instruction.writeOf(variable, context)) + detached, next.hasPass)
    }

    private fun afterSite(instruction: Instruction, fact: FlowFacts<Subsequent, WriteEffect>): WriteEffect =
        instruction.successors().fold(UNREACHABLE) { result, node -> result + fact[Subsequent.Before(node)] }

    private fun CallbackSchedule<Pseudocode>?.futureEffect(fact: FlowFacts<Subsequent, WriteEffect>): WriteEffect =
        effect({ fact[Subsequent.Before(it.enterInstruction)] }, WriteEffect::thenCollect)
}

private fun Instruction.predecessors(): List<Instruction> = previousInstructions.filter { it.owner == owner }
private fun Instruction.successors(): List<Instruction> = nextInstructions.filter { it.owner == owner }
private fun Instruction.writeOf(variable: CallableDescriptor, context: BindingContext): KtExpression? =
    (this as? WriteValueInstruction)?.takeIf {
        PseudocodeUtil.extractVariableDescriptorIfAny(it, context)?.original == variable
    }?.element as? KtExpression

// Normal summaries keep only the last writes of returning paths. Escape summaries keep every reachable future write.
private data class WriteEffect(val writes: Set<KtExpression>, val hasPass: Boolean) {
    val isReachable: Boolean get() = hasPass || writes.isNotEmpty()
}

private operator fun WriteEffect.plus(other: WriteEffect): WriteEffect =
    if (this == other) this else WriteEffect(writes + other.writes, hasPass || other.hasPass)

private fun WriteEffect.followedBy(next: WriteEffect): WriteEffect = if (isReachable && next.isReachable) {
    WriteEffect(next.writes + writes.takeIf { next.hasPass }.orEmpty(), hasPass && next.hasPass)
} else {
    UNREACHABLE
}

private fun WriteEffect.thenCollect(next: WriteEffect): WriteEffect =
    if (hasPass) WriteEffect(writes + next.writes, next.hasPass) else this

private fun CallbackSchedule<Pseudocode>?.effect(
    invoke: (Pseudocode) -> WriteEffect,
    then: (WriteEffect, WriteEffect) -> WriteEffect,
): WriteEffect = when (this) {
    null, CallbackSchedule.Skip -> PASS
    CallbackSchedule.Pending -> UNREACHABLE
    is CallbackSchedule.Invoke -> invoke(body)
    is CallbackSchedule.Choice -> options.fold(UNREACHABLE) { result, step -> result + step.effect(invoke, then) }
    is CallbackSchedule.Chain -> steps.fold(PASS) { result, step -> then(result, step.effect(invoke, then)) }
    is CallbackSchedule.Repeat -> PASS + iteration.effect(invoke, then)
}

private val UNREACHABLE = WriteEffect(emptySet(), false)
private val PASS = WriteEffect(emptySet(), true)
