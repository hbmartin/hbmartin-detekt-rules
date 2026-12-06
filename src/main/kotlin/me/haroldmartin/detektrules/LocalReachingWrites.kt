package me.haroldmartin.detektrules

import org.jetbrains.kotlin.cfg.pseudocode.Pseudocode
import org.jetbrains.kotlin.cfg.pseudocode.PseudocodeUtil
import org.jetbrains.kotlin.cfg.pseudocode.instructions.Instruction
import org.jetbrains.kotlin.cfg.pseudocode.instructions.eval.WriteValueInstruction
import org.jetbrains.kotlin.cfg.pseudocode.instructions.jumps.ConditionalJumpInstruction
import org.jetbrains.kotlin.cfg.pseudocode.instructions.special.SubroutineEnterInstruction
import org.jetbrains.kotlin.cfg.pseudocode.instructions.special.SubroutineExitInstruction
import org.jetbrains.kotlin.descriptors.CallableDescriptor
import org.jetbrains.kotlin.descriptors.VariableDescriptor
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtIfExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.resolve.BindingContext

private typealias CallBindings = Map<VariableDescriptor, Set<KtExpression>>

// Relative summaries are shared by callee and the function bindings it reads on entry, independently of caller stacks.
@Suppress("TooManyFunctions")
internal class LocalReachingWrites(
    private val root: Pseudocode,
    private val sites: LocalCallbackSites,
    private val context: BindingContext,
) {
    private sealed interface Incoming {
        data class After(
            val instruction: Instruction,
            val variable: CallableDescriptor,
            val bindings: CallBindings? = null,
            val element: KtExpression? = null,
        ) : Incoming

        data class Entry(val body: Pseudocode, val variable: CallableDescriptor) : Incoming
    }

    private sealed interface Subsequent {
        data class Before(val instruction: Instruction, val variable: CallableDescriptor) : Subsequent
        data class Continuation(val body: Pseudocode, val variable: CallableDescriptor) : Subsequent
    }

    private val definitions = LocalFlowWorklist<Incoming, WriteEffect>(UNREACHABLE, ::incoming)
    private val future = LocalFlowWorklist<Subsequent, WriteEffect>(UNREACHABLE, ::subsequent)

    @Suppress("AvoidMutableCollections")
    private val earlierEscapes = mutableMapOf<Instruction, Set<Instruction>>()

    fun before(instructions: List<Instruction>, variable: CallableDescriptor): Set<KtExpression> = buildSet {
        val correlated = instructions.filter { instruction ->
            val invocations = sites.entries[instruction.owner].orEmpty()
            invocations.isNotEmpty() && invocations.all { it.element != null } &&
                sites.escapeSites[instruction.owner].orEmpty().isEmpty()
        }
        correlated.forEach { addAll(elementWrites(it, variable)) }
        val ordinary = instructions - correlated.toSet()
        val entries = ordinary.flatMap { instruction ->
            listOf(Incoming.Entry(instruction.owner, variable)) +
                instruction.predecessors().map { Incoming.After(it, variable) }
        }
        val facts = entries.zip(definitions.resolve(entries)).toMap()
        ordinary.forEach { instruction ->
            val relative = before(Incoming.After(instruction, variable)) { facts.getValue(it) }
            addAll(facts.getValue(Incoming.Entry(instruction.owner, variable)).followedBy(relative).writes)
        }
    }

    private fun elementWrites(instruction: Instruction, variable: CallableDescriptor): Set<KtExpression> =
        sites.entries[instruction.owner].orEmpty().flatMap { invocation ->
            val access = Incoming.After(instruction, variable, element = invocation.element)
            val call = Incoming.After(invocation.site, variable)
            val before = definitions.resolve(predecessors(access)).fold(UNREACHABLE, WriteEffect::plus)
            val at = definitions.resolve(listOf(Incoming.Entry(call.instruction.owner, variable)) + predecessors(call))
            val available = at.firstOrNull()?.followedBy(at.drop(1).fold(UNREACHABLE, WriteEffect::plus)) ?: UNREACHABLE
            val prior = scheduleWrites(invocation.before, call)
            available.followedBy(prior).followedBy(before).writes
        }.toSet()

    private fun scheduleWrites(schedule: CallbackSchedule<Pseudocode>, call: Incoming.After): WriteEffect {
        val inputs = sites.inputsFor(schedule)
        val initial = inputs.associateWith { binding ->
            val access = call.copy(variable = binding)
            val prior = definitions.resolve(predecessors(access)).fold(UNREACHABLE, WriteEffect::plus)
            val entry = definitions.resolve(listOf(Incoming.Entry(call.instruction.owner, binding))).singleOrNull()
            entry?.run { followedBy(prior).writes }.orEmpty()
        }
        val reducer = CallEffects(sites) { invocation, variable, bindings ->
            val exit = Incoming.After(
                instruction = invocation.body.exitInstruction,
                variable = variable,
                bindings = bindings,
                element = invocation.element,
            )
            definitions.resolve(listOf(exit)).singleOrNull() ?: UNREACHABLE
        }
        return reducer.apply(schedule, call.variable, initial)
    }

    private fun incoming(node: Incoming, fact: FlowFacts<Incoming, WriteEffect>): WriteEffect = when (node) {
        is Incoming.After -> {
            if (node.instruction is SubroutineEnterInstruction) PASS else writeTransfer(node, fact)
        }
        is Incoming.Entry -> {
            if (node.body == root) PASS else entryWrites(node, fact)
        }
    }

    private fun writeTransfer(node: Incoming.After, fact: FlowFacts<Incoming, WriteEffect>): WriteEffect {
        val write = node.instruction.writeOf(node.variable, context)
        val preceding = before(node, fact)
        return if (!preceding.isReachable) {
            UNREACHABLE
        } else {
            val local = if (write == null) callEffect(node, fact) else WriteEffect(setOf(write), false)
            preceding.followedBy(local)
        }
    }

    private fun callEffect(node: Incoming.After, fact: FlowFacts<Incoming, WriteEffect>): WriteEffect {
        val (instruction, variable, bindings) = node
        val schedule = if (bindings.isNullOrEmpty()) {
            sites.calls[instruction]
        } else {
            sites.contextualSchedule(instruction) { read ->
                val binding = read.localFunctionBinding(context)
                val points = sites.readInstructions(read).filter { it.owner == instruction.owner }
                binding?.takeIf { points.isNotEmpty() }?.let {
                    points.flatMap { point -> actualWrites(node.copy(instruction = point, variable = binding), fact) }
                        .mapNotNull { write -> write.boundValue() }
                }
            }
        }
        return apply(schedule, node, fact)
    }

    private fun apply(
        schedule: CallbackSchedule<Pseudocode>?,
        node: Incoming.After,
        fact: FlowFacts<Incoming, WriteEffect>,
    ): WriteEffect {
        val inputs = schedule?.let(sites::inputsFor).orEmpty()
        return if (schedule == null || inputs.isEmpty()) {
            schedule.effect(
                invoke = { invocation -> fact[invocation.exit(node.variable, emptyMap())] },
                then = WriteEffect::followedBy,
            )
        } else {
            val initial = inputs.associateWith { actualWrites(node.copy(variable = it), fact) }
            val reducer = CallEffects(sites) { invocation, variable, bindings ->
                fact[invocation.exit(variable, bindings)]
            }
            reducer.apply(schedule, node.variable, initial)
        }
    }

    private fun CallbackSchedule.Invoke<Pseudocode>.exit(variable: CallableDescriptor, bindings: CallBindings) =
        Incoming.After(instruction = body.exitInstruction, variable = variable, bindings = bindings, element = element)

    private fun actualWrites(node: Incoming.After, fact: FlowFacts<Incoming, WriteEffect>): Set<KtExpression> {
        val reaching = before(node, fact)
        return if (reaching.hasPass) {
            val entry = node.bindings?.get(node.variable as? VariableDescriptor)
                ?: fact[Incoming.Entry(node.instruction.owner, node.variable)].writes
            reaching.writes + entry
        } else {
            reaching.writes
        }
    }

    private fun before(node: Incoming.After, fact: FlowFacts<Incoming, WriteEffect>): WriteEffect =
        predecessors(node).fold(UNREACHABLE) { result, previous -> result + fact[previous] }

    private fun predecessors(node: Incoming.After): List<Incoming.After> = node.instruction.predecessors()
        .filter { previous -> previous.allowsElement(node.instruction, node.element, context) }
        .map { node.copy(instruction = it) }

    private fun entryWrites(node: Incoming.Entry, fact: FlowFacts<Incoming, WriteEffect>): WriteEffect {
        val (body, variable) = node
        val called = sites.entries[body].orEmpty().fold(UNREACHABLE) { result, entry ->
            val call = Incoming.After(entry.site, variable)
            result + atSite(call, fact).followedBy(apply(entry.before, call, fact))
        }
        return sites.escapeSites[body].orEmpty().fold(called) { result, site ->
            val available = atSite(Incoming.After(site, variable), fact)
            if (!available.isReachable) result else result + available + WriteEffect(afterEscape(site, variable), false)
        }
    }

    private fun atSite(node: Incoming.After, fact: FlowFacts<Incoming, WriteEffect>): WriteEffect =
        fact[Incoming.Entry(node.instruction.owner, node.variable)].followedBy(before(node, fact))

    // A body that escaped earlier on the way here can run at any time after this escape too.
    private fun afterEscape(site: Instruction, variable: CallableDescriptor): Set<KtExpression> {
        val next = site.successors().map { Subsequent.Before(it, variable) }
        val escaped = sites.escapes[site].orEmpty() + escapesBefore(site).flatMap { sites.escapes[it].orEmpty() }
        val detached = escaped.distinct().map { Subsequent.Before(it.enterInstruction, variable) }
        val continuation = Subsequent.Continuation(site.owner, variable)
        val facts = (next + detached + continuation).let { it.zip(future.resolve(it)).toMap() }
        val remainder = next.fold(UNREACHABLE) { result, node -> result + facts.getValue(node) }
        val resumed = remainder.thenCollect(facts.getValue(continuation))
        return detached.fold(resumed.writes) { writes, node -> writes + facts.getValue(node).writes }
    }

    // A node pairs an instruction with whether the walk entered its body from a call site it has yet to pass.
    private fun escapesBefore(site: Instruction): Set<Instruction> = earlierEscapes.getOrPut(site) {
        val visited = buildSet<Pair<Instruction, Boolean>> {
            val visit = DeepRecursiveFunction<Pair<Instruction, Boolean>, Unit> { node ->
                if (add(node)) earlierNodes(node).forEach { callRecursive(it) }
            }
            site.predecessors().forEach { visit(it to false) }
        }
        visited.flatMap { (instruction, isNested) -> leftThrough(instruction, isNested) + instruction }
            .filter { it in sites.escapes }
            .toSet()
    }

    // Walk back into a local call's bodies from their exits. A body entered that way ends at its entry, since the walk
    // continues before its call site. A body the walk started in leaves before every site that calls or detaches it.
    private fun earlierNodes(node: Pair<Instruction, Boolean>): List<Pair<Instruction, Boolean>> {
        val (instruction, isNested) = node
        return when {
            !instruction.entersLocalBody() -> {
                sites.calls[instruction].exits() + instruction.predecessors().map { it to isNested }
            }
            isNested -> {
                emptyList()
            }
            else -> {
                val earlierAtSite = sites.entries[instruction.owner].orEmpty().flatMap { it.before.exits() }
                earlierAtSite + leftThrough(instruction, false).flatMap { it.predecessors() }.map { it to false }
            }
        }
    }

    // The sites a body leaves through when the walk reaches the entry of a body it started in.
    private fun leftThrough(instruction: Instruction, isNested: Boolean): List<Instruction> =
        if (instruction.entersLocalBody() && !isNested) {
            sites.entries[instruction.owner].orEmpty().map { it.site } + sites.escapeSites[instruction.owner].orEmpty()
        } else {
            emptyList()
        }

    private fun Instruction.entersLocalBody(): Boolean = this is SubroutineEnterInstruction && owner != root

    private fun subsequent(node: Subsequent, fact: FlowFacts<Subsequent, WriteEffect>): WriteEffect = when (node) {
        is Subsequent.Before -> {
            val instruction = node.instruction
            if (instruction is SubroutineExitInstruction) {
                if (instruction.isError) UNREACHABLE else PASS
            } else {
                futureTransfer(node, fact)
            }
        }
        is Subsequent.Continuation -> {
            sites.entries[node.body].orEmpty().fold(UNREACHABLE) { result, entry ->
                val suffix = entry.after.futureEffect(node.variable, fact)
                val local = suffix.thenCollect(afterSite(Subsequent.Before(entry.site, node.variable), fact))
                result + local.thenCollect(fact[Subsequent.Continuation(entry.site.owner, node.variable)])
            }
        }
    }

    private fun futureTransfer(node: Subsequent.Before, fact: FlowFacts<Subsequent, WriteEffect>): WriteEffect {
        val (instruction, variable) = node
        val call = sites.calls[instruction].futureEffect(variable, fact)
        val next = call.thenCollect(afterSite(node, fact))
        val detached = sites.escapes[instruction].orEmpty()
            .flatMap { fact[Subsequent.Before(it.enterInstruction, variable)].writes }
        return WriteEffect(next.writes + listOfNotNull(instruction.writeOf(variable, context)) + detached, next.hasPass)
    }

    private fun afterSite(node: Subsequent.Before, fact: FlowFacts<Subsequent, WriteEffect>): WriteEffect =
        node.instruction.successors().fold(UNREACHABLE) { result, next -> result + fact[node.copy(instruction = next)] }

    private fun CallbackSchedule<Pseudocode>?.futureEffect(
        variable: CallableDescriptor,
        fact: FlowFacts<Subsequent, WriteEffect>,
    ): WriteEffect = effect({ fact[Subsequent.Before(it.body.enterInstruction, variable)] }, WriteEffect::thenCollect)
}

private fun CallbackSchedule<Pseudocode>?.exits(): List<Pair<Instruction, Boolean>> =
    this?.invokedBodies().orEmpty().map { it.exitInstruction to true }

// Only prune a branch when a modeled literal emission fixes its integer comparison.
private fun Instruction.allowsElement(next: Instruction, element: KtExpression?, context: BindingContext): Boolean {
    val jump = this as? ConditionalJumpInstruction ?: return true
    val value = element?.integerValue(context)
    val function = owner.correspondingElement as? KtFunction
    val descriptor = function?.let { context[BindingContext.FUNCTION, it] }
    val parameter = descriptor?.run { valueParameters.lastOrNull() }
    val condition = when (val source = jump.element) {
        is KtIfExpression -> source.condition
        is KtExpression -> source
        else -> null
    }
    val isTaken = if (value != null && parameter != null) {
        condition?.compareElement(parameter, value, context)
    } else {
        null
    }
    return isTaken == null || next == if (isTaken) jump.nextOnTrue else jump.nextOnFalse
}

private fun KtExpression.compareElement(parameter: VariableDescriptor, value: Int, context: BindingContext): Boolean? {
    val comparison = KtPsiUtil.deparenthesize(this) as? KtBinaryExpression
    fun operand(expression: KtExpression?): Int? {
        val read = KtPsiUtil.deparenthesize(expression)
        val variable = (read as? KtNameReferenceExpression)?.referencedVariable(context)
        return if (variable?.original == parameter.original) value else read?.integerValue(context)
    }
    val left = operand(comparison?.left)
    val right = operand(comparison?.right)
    return when {
        left == null || right == null -> null
        comparison?.operationToken == KtTokens.EQEQ -> left == right
        comparison?.operationToken == KtTokens.EXCLEQ -> left != right
        else -> null
    }
}

private fun Instruction.predecessors(): List<Instruction> = previousInstructions.filter { it.owner == owner }
private fun Instruction.successors(): List<Instruction> = nextInstructions.filter { it.owner == owner }
private fun Instruction.writeOf(variable: CallableDescriptor, context: BindingContext): KtExpression? =
    (this as? WriteValueInstruction)?.takeIf {
        PseudocodeUtil.extractVariableDescriptorIfAny(it, context)?.original == variable
    }?.element as? KtExpression

// Normal summaries keep only the last writes of returning paths. Escape summaries keep every reachable future write.
internal data class WriteEffect(val writes: Set<KtExpression>, val hasPass: Boolean) {
    val isReachable: Boolean get() = hasPass || writes.isNotEmpty()
}

internal operator fun WriteEffect.plus(other: WriteEffect): WriteEffect =
    if (this == other) this else WriteEffect(writes + other.writes, hasPass || other.hasPass)

internal fun WriteEffect.followedBy(next: WriteEffect): WriteEffect = if (isReachable && next.isReachable) {
    WriteEffect(next.writes + writes.takeIf { next.hasPass }.orEmpty(), hasPass && next.hasPass)
} else {
    UNREACHABLE
}

private fun WriteEffect.thenCollect(next: WriteEffect): WriteEffect =
    if (hasPass) WriteEffect(writes + next.writes, next.hasPass) else this

private fun CallbackSchedule<Pseudocode>?.effect(
    invoke: (CallbackSchedule.Invoke<Pseudocode>) -> WriteEffect,
    then: (WriteEffect, WriteEffect) -> WriteEffect,
): WriteEffect = this?.fold(
    skip = PASS,
    pending = UNREACHABLE,
    invoke = invoke,
    choice = { it.fold(UNREACHABLE, WriteEffect::plus) },
    chain = then,
    repeat = { PASS + it },
) ?: PASS

internal val UNREACHABLE = WriteEffect(emptySet(), false)
internal val PASS = WriteEffect(emptySet(), true)
