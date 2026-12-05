package me.haroldmartin.detektrules

import org.jetbrains.kotlin.cfg.pseudocode.Pseudocode
import org.jetbrains.kotlin.cfg.pseudocode.instructions.Instruction
import org.jetbrains.kotlin.cfg.pseudocode.instructions.KtElementInstruction
import org.jetbrains.kotlin.cfg.pseudocode.instructions.eval.CallInstruction
import org.jetbrains.kotlin.cfg.pseudocode.instructions.eval.WriteValueInstruction
import org.jetbrains.kotlin.cfg.pseudocode.instructions.jumps.ReturnValueInstruction
import org.jetbrains.kotlin.cfg.pseudocode.instructions.special.InlinedLocalFunctionDeclarationInstruction
import org.jetbrains.kotlin.cfg.pseudocode.instructions.special.SubroutineExitInstruction
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.resolve.BindingContext
import java.util.IdentityHashMap

internal data class LocalInvocation(
    val call: CallInstruction,
    val body: Pseudocode,
    val isOptional: Boolean,
    val isRepeatable: Boolean,
)

// Map callable bodies to the instructions that can enter them now or share them with a later caller.
internal class LocalCallbackSites(
    root: Pseudocode,
    bodies: Set<Pseudocode>,
    private val inlineEntries: Map<Pseudocode, List<InlinedLocalFunctionDeclarationInstruction>>,
    instructions: List<KtElementInstruction>,
    private val context: BindingContext,
    definitions: (KtNameReferenceExpression) -> Collection<KtExpression>,
) {
    private val sources = CallbackSources(context, definitions)
    private val byFunction = bodies.associateBy { it.correspondingElement }
    private val invocations = instructions.filterIsInstance<CallInstruction>()
        .flatMap { it.invocations() }
        .filterNot { it.body in inlineEntries }
        .distinct()
    private val potentialEscapes = instructions.mapNotNull { site ->
        val escaped = site.escapedFunctions().mapNotNull(byFunction::get)
        escaped.takeIf { it.isNotEmpty() }?.let { site to it }
    }.toMap()
    private val reachable = reachableBodies(root)

    private val reachableCalls = invocations.filter { it.call.owner in reachable }
    val calls = reachableCalls.groupBy { it.call }
    val entries = reachableCalls.groupBy { it.body }
    private val escapes = potentialEscapes.filterKeys { it.owner in reachable }
    val escapeSites = escapes.flatMap { (site, escaped) -> escaped.map { it to site } }
        .groupBy({ it.first }, { it.second })

    @Suppress("AvoidMutableCollections")
    private val afterEscapes = IdentityHashMap<KtElementInstruction, Set<WriteValueInstruction>>()

    private fun reachableBodies(root: Pseudocode): Set<Pseudocode> = buildSet {
        val called = invocations.groupBy({ it.call.owner }, { it.body })
        val escaped = potentialEscapes.entries.groupBy({ it.key.owner }, { it.value })
        val inline = inlineEntries.values.flatten().groupBy({ it.owner }, { it.body })
        val walk = DeepRecursiveFunction<Pseudocode, Unit> { body ->
            if (add(body)) {
                val next = called[body].orEmpty() + escaped[body].orEmpty().flatten() + inline[body].orEmpty()
                next.forEach { callRecursive(it) }
            }
        }
        walk(root)
    }

    fun writesAfterEscape(site: KtElementInstruction): Set<WriteValueInstruction> = afterEscapes.getOrPut(site) {
        findSubsequentWrites(site)
    }

    private fun findSubsequentWrites(site: KtElementInstruction): Set<WriteValueInstruction> = buildSet {
        val writes = this
        buildSet<Position> {
            val walk = DeepRecursiveFunction<Position, Unit> { position ->
                if (add(position)) {
                    (position.instruction as? WriteValueInstruction)?.let(writes::add)
                    (writeSuccessors(position) + escapedBodies(position.instruction)).forEach { callRecursive(it) }
                }
            }
            site.nextInstructions.forEach { walk(Position(it)) }
            escapedBodies(site).forEach { walk(it) }
        }
    }

    private fun escapedBodies(instruction: Instruction): List<Position> =
        escapes[instruction].orEmpty().map { Position(it.enterInstruction, detachedBody = it) }

    private fun writeSuccessors(position: Position): List<Position> {
        val instruction = position.instruction
        val next = instruction.nextInstructions.map { position.copy(instruction = it) }
        return when (instruction) {
            is CallInstruction -> {
                val invocations = calls[instruction].orEmpty().filterNot { it in position.calls }
                next + invocations.map { invocation ->
                    position.copy(instruction = invocation.body.enterInstruction, calls = position.calls + invocation)
                }
            }
            is InlinedLocalFunctionDeclarationInstruction -> {
                next + position.copy(instruction = instruction.body.enterInstruction)
            }
            is SubroutineExitInstruction -> {
                next + resumedCalls(position, instruction)
            }
            else -> {
                next
            }
        }
    }

    private fun resumedCalls(position: Position, exit: SubroutineExitInstruction): List<Position> {
        val body = exit.owner
        if (exit.isError || body == position.detachedBody) return emptyList()
        val invoked = position.calls.lastOrNull()?.takeIf { it.body == body }
        val calls = invoked?.let { listOf(it.call) } ?: entries[body].orEmpty().map { it.call }
        val frames = if (invoked != null) position.calls.dropLast(1) else position.calls
        return (inlineEntries[body].orEmpty() + calls).flatMap { it.nextInstructions }
            .map { position.copy(instruction = it, calls = frames) }
    }

    private data class Position(
        val instruction: Instruction,
        val calls: List<LocalInvocation> = emptyList(),
        val detachedBody: Pseudocode? = null,
    )

    private fun CallInstruction.invocations(): List<LocalInvocation> {
        val direct = sources.directInvocations(resolvedCall).mapNotNull(byFunction::get).map { body ->
            LocalInvocation(call = this, body = body, isOptional = false, isRepeatable = false)
        }
        val callbacks = sources.argumentInvocations(resolvedCall).mapNotNull(byFunction::get).map { body ->
            LocalInvocation(
                call = this,
                body = body,
                isOptional = true,
                isRepeatable = resolvedCall.canRepeatCallback(context),
            )
        }
        return direct + callbacks
    }

    private fun KtElementInstruction.escapedFunctions(): Collection<KtFunction> = when (this) {
        is CallInstruction -> {
            val call = resolvedCall
            if (call.callbackTiming(context) == CallbackTiming.UNKNOWN) {
                call.callbackArguments(context).flatMap(sources::containedFunctions)
            } else {
                emptyList()
            }
        }
        is ReturnValueInstruction -> {
            sources.containedFunctions(returnedValue.element as? KtExpression)
        }
        is WriteValueInstruction -> {
            val assignment = element as? KtBinaryExpression
            val value = assignment?.right?.takeIf {
                assignment.operationToken == KtTokens.EQ && assignment.localBinding(context) == null
            }
            sources.containedFunctions(value)
        }
        else -> {
            emptyList()
        }
    }
}
