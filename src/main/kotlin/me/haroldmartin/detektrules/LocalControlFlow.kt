package me.haroldmartin.detektrules

import org.jetbrains.kotlin.cfg.pseudocode.Pseudocode
import org.jetbrains.kotlin.cfg.pseudocode.PseudocodeUtil
import org.jetbrains.kotlin.cfg.pseudocode.instructions.Instruction
import org.jetbrains.kotlin.cfg.pseudocode.instructions.KtElementInstruction
import org.jetbrains.kotlin.cfg.pseudocode.instructions.eval.CallInstruction
import org.jetbrains.kotlin.cfg.pseudocode.instructions.eval.WriteValueInstruction
import org.jetbrains.kotlin.cfg.pseudocode.instructions.jumps.ConditionalJumpInstruction
import org.jetbrains.kotlin.cfg.pseudocode.instructions.special.InlinedLocalFunctionDeclarationInstruction
import org.jetbrains.kotlin.cfg.pseudocode.instructions.special.LocalFunctionDeclarationInstruction
import org.jetbrains.kotlin.cfg.pseudocode.instructions.special.MarkInstruction
import org.jetbrains.kotlin.cfg.pseudocode.instructions.special.SubroutineEnterInstruction
import org.jetbrains.kotlin.config.LanguageVersionSettings
import org.jetbrains.kotlin.contracts.description.EventOccurrencesRange
import org.jetbrains.kotlin.descriptors.CallableDescriptor
import org.jetbrains.kotlin.descriptors.VariableDescriptor
import org.jetbrains.kotlin.psi.KtAnonymousInitializer
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtDeclaration
import org.jetbrains.kotlin.psi.KtDeclarationWithBody
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtSafeQualifiedExpression
import org.jetbrains.kotlin.psi.psiUtil.isAncestor
import org.jetbrains.kotlin.psi.psiUtil.parents
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.DescriptorToSourceUtils
import java.util.IdentityHashMap

// Build K1's control flow only when a mutable reference or a conditional check needs it.
internal class LocalControlFlow(
    private val context: BindingContext,
    private val languageVersionSettings: LanguageVersionSettings,
) {
    @Suppress("AvoidMutableCollections")
    private val bodies = IdentityHashMap<KtDeclaration, Body>()

    @Suppress("AvoidMutableCollections")
    private val referenceWrites = IdentityHashMap<KtNameReferenceExpression, Set<KtExpression>>()

    fun reachingWrites(reference: KtNameReferenceExpression, variable: VariableDescriptor): Set<KtExpression> =
        referenceWrites.getOrPut(reference) {
            bodyFor(reference)?.reachingWrites(reference, variable.original).orEmpty()
        }

    fun evaluatesBefore(check: KtElement, use: KtElement, elvis: KtBinaryExpression): Boolean =
        bodyFor(check)?.evaluatesBefore(check, use, elvis) == true

    private fun bodyFor(element: KtElement): Body? = element.parents
        .takeWhile { (it as? KtClassOrObject)?.isLocal != false }
        .filterIsInstance<KtDeclaration>()
        .lastOrNull { it.hasPseudocodeFor(element) }
        ?.let { owner ->
            bodies.getOrPut(owner) {
                Body(PseudocodeUtil.generatePseudocode(owner, context, languageVersionSettings), context)
            }
        }

    private class Body(root: Pseudocode, private val context: BindingContext) {
        private val bodies = root.bodies()
        private val instructions = bodies.flatMap { it.instructions }.filterIsInstance<KtElementInstruction>()
        private val byElement = instructions.groupBy { it.element }
        private val declarations = instructions.filterIsInstance<LocalFunctionDeclarationInstruction>()
            .groupBy { it.body }
        private val inlineEntries = instructions.filterIsInstance<InlinedLocalFunctionDeclarationInstruction>()
            .groupBy { it.body }
        private val namedBodies = bodies.filter { it.correspondingElement is KtNamedFunction && it != root }
            .associateBy { it.correspondingElement }
        private val namedCalls = instructions.filterIsInstance<CallInstruction>().mapNotNull { instruction ->
            val called = instruction.resolvedCall.calledFunction()
            called?.takeIf { it in namedBodies }?.let { it to instruction }
        }.groupBy({ it.first }, { it.second })

        @Suppress("AvoidMutableCollections")
        private val rawDefinitions = IdentityHashMap<KtNameReferenceExpression, Collection<KtExpression>>()

        private val callbackSites by lazy(LazyThreadSafetyMode.NONE) {
            LocalCallbackSites(
                root = root,
                bodies = bodies,
                inlineEntries = inlineEntries,
                instructions = instructions,
                context = context,
            ) { read ->
                rawDefinitions.getOrPut(read) { ordinaryDefinitions(read) }
            }
        }

        private fun ordinaryDefinitions(read: KtNameReferenceExpression): Collection<KtExpression> {
            val variable = read.referencedVariable(context) ?: return emptyList()
            val property = DescriptorToSourceUtils.descriptorToDeclaration(variable.original) as? KtProperty
            return if (property?.isLocal == true && variable.isVar) {
                reachingWrites(read, variable.original, null).mapNotNull { it.boundValue() }
            } else {
                listOfNotNull(property?.takeIf { it.isLocal }?.initializer)
            }
        }

        fun reachingWrites(reference: KtNameReferenceExpression, variable: CallableDescriptor): Set<KtExpression> =
            reachingWrites(reference, variable, callbackSites)

        private fun reachingWrites(
            reference: KtNameReferenceExpression,
            variable: CallableDescriptor,
            sites: LocalCallbackSites?,
        ): Set<KtExpression> = buildSet {
            val writes = this
            buildSet<Position> {
                val walk = DeepRecursiveFunction<Position, Unit> { position ->
                    if (add(position)) {
                        val instruction = position.instruction
                        val write = instruction.writeOf(variable, context)
                        if (write != null) {
                            writes.add(write)
                        } else {
                            escapingEntries(position, sites).forEach { site ->
                                val subsequentWrites = callbackSites.writesAfterEscape(site)
                                    .mapNotNull { it.writeOf(variable, context) }
                                writes.addAll(subsequentWrites)
                                site.previousInstructions.forEach { callRecursive(Position(it)) }
                            }
                            writePredecessors(position, sites).forEach { callRecursive(it) }
                        }
                    }
                }
                val incoming = byElement[reference].orEmpty().flatMap { writePredecessors(Position(it), sites) }
                incoming.forEach { walk(it) }
            }
        }

        private fun escapingEntries(position: Position, sites: LocalCallbackSites?): List<KtElementInstruction> {
            val entry = position.instruction as? SubroutineEnterInstruction
            return sites?.run { escapeSites[entry?.owner] }?.takeIf { position.calls.isEmpty() }.orEmpty()
        }

        private fun writePredecessors(position: Position, sites: LocalCallbackSites?): List<Position> =
            when (val instruction = position.instruction) {
                is SubroutineEnterInstruction -> {
                    entryPredecessors(position, instruction.owner, sites)
                }
                is CallInstruction -> {
                    val calls = if (sites == null) {
                        val called = instruction.resolvedCall.calledFunction()?.let(namedBodies::get)
                        val invocation = called?.let {
                            LocalInvocation(call = instruction, body = it, isOptional = false, isRepeatable = false)
                        }
                        listOfNotNull(invocation)
                    } else {
                        sites.calls[instruction].orEmpty()
                    }
                    callPredecessors(position, calls)
                }
                else -> {
                    instruction.localPredecessors().map { position.copy(instruction = it) }
                }
            }

        private fun entryPredecessors(
            position: Position,
            body: Pseudocode,
            sites: LocalCallbackSites?,
        ): List<Position> {
            val current = position.calls.lastOrNull()?.takeIf { it.body == body }
            val native = inlineEntries[body].orEmpty().flatMap { it.previousInstructions }
            val ordinary = if (sites == null) ordinaryEntry(body) else native
            val calls = current?.let(::listOf) ?: sites?.run { entries[body] }.orEmpty()
            return ordinary.map { position.copy(instruction = it) } + calls.flatMap { invocation ->
                val caller = position.calls.dropLast(if (current != null) 1 else 0)
                val before = invocation.call.previousInstructions.map { Position(it, caller) }
                val repeated = if (invocation.isRepeatable) {
                    invocation.body.exitInstruction.previousInstructions.toList()
                } else {
                    emptyList()
                }
                before + repeated.map { Position(it, caller + invocation) }
            }
        }

        private fun callPredecessors(position: Position, calls: List<LocalInvocation>): List<Position> {
            val entered = calls.filterNot { it in position.calls }
            val completed = entered.flatMap { invocation ->
                invocation.body.exitInstruction.previousInstructions.map { Position(it, position.calls + invocation) }
            }
            val isOptional = entered.isEmpty() || entered.size != calls.size || calls.all { it.isOptional }
            return completed + position.instruction.previousInstructions
                .toList()
                .takeIf { isOptional }
                .orEmpty()
                .map { position.copy(instruction = it) }
        }

        private data class Position(val instruction: Instruction, val calls: List<LocalInvocation> = emptyList())

        fun evaluatesBefore(check: KtElement, use: KtElement, elvis: KtBinaryExpression): Boolean {
            val guards = byElement[check].orEmpty().filterNot { it is MarkInstruction }.toSet()
            val uses = byElement[use].orEmpty()
            val nullJumps = check.parents.takeWhile { it != elvis }
                .filterIsInstance<KtSafeQualifiedExpression>()
                .flatMap { byElement[it].orEmpty().filterIsInstance<ConditionalJumpInstruction>() }
                .toSet()
            val nullBranch = elvis.right
            val hasFlow = guards.isNotEmpty() && uses.isNotEmpty() && nullJumps.isNotEmpty()
            if (!hasFlow || nullBranch == null) return false
            buildSet<Instruction> {
                val bypassesCheck = DeepRecursiveFunction<Instruction, Boolean> { instruction ->
                    if (instruction in guards || !add(instruction)) {
                        false
                    } else {
                        val incoming = guardPredecessors(instruction)
                        val element = (instruction as? KtElementInstruction)?.element
                        val isNullBranch = element != null && nullBranch.isAncestor(element, strict = false)
                        // The null edge cannot continue through the Elvis expression's non-null exit.
                        // A use reachable from the fallback itself still has a path around the check.
                        incoming.isEmpty() || isNullBranch || incoming.any { previous ->
                            val isNullEdge = previous is ConditionalJumpInstruction && previous in nullJumps &&
                                previous.resolvedTarget == instruction
                            !isNullEdge && callRecursive(previous)
                        }
                    }
                }
                return uses.none { bypassesCheck(it) }
            }
        }

        private fun ordinaryEntry(body: Pseudocode): List<Instruction> {
            val inline = inlineEntries[body].orEmpty()
            val calls = namedCalls[body.correspondingElement].orEmpty()
            val declaration = declarations[body].orEmpty().takeIf { inline.isEmpty() && calls.isEmpty() }.orEmpty()
            return (inline + calls + declaration).flatMap { it.previousInstructions }
        }

        // For guard placement, step over local calls so the walk cannot leave through another call site.
        private fun guardPredecessors(instruction: Instruction): Collection<Instruction> =
            if (instruction is SubroutineEnterInstruction) {
                val body = instruction.owner
                val calls = callbackSites.entries[body].orEmpty()
                if (calls.isEmpty()) ordinaryEntry(body) else calls.flatMap { it.call.previousInstructions }
            } else {
                instruction.localPredecessors()
            }
    }
}

private fun Instruction.localPredecessors(): Collection<Instruction> =
    if (this is InlinedLocalFunctionDeclarationInstruction) {
        val completed = body.exitInstruction.previousInstructions.toList()
        if (kind == EventOccurrencesRange.EXACTLY_ONCE || kind == EventOccurrencesRange.AT_LEAST_ONCE) {
            completed
        } else {
            completed + previousInstructions
        }
    } else {
        previousInstructions
    }

// K1 builds a non-local property's accessors apart from its initializer and delegate.
private fun KtDeclaration.hasPseudocodeFor(element: KtElement): Boolean = when (this) {
    is KtDeclarationWithBody, is KtAnonymousInitializer -> true
    is KtProperty -> !isLocal && accessors.none { it.isAncestor(element, strict = false) }
    else -> false
}

private fun Instruction.writeOf(variable: CallableDescriptor, context: BindingContext): KtExpression? =
    (this as? WriteValueInstruction)?.takeIf {
        PseudocodeUtil.extractVariableDescriptorIfAny(it, context)?.original == variable
    }?.element as? KtExpression

private fun Pseudocode.bodies(): Set<Pseudocode> {
    val root = this
    return buildSet {
        val walk = DeepRecursiveFunction<Pseudocode, Unit> { body ->
            if (add(body)) body.localDeclarations.forEach { callRecursive(it.body) }
        }
        walk(root)
    }
}
