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
            bodyFor(reference)?.reachingWrites(reference, variable.original, context).orEmpty()
        }

    fun evaluatesBefore(check: KtElement, use: KtElement, elvis: KtBinaryExpression): Boolean =
        bodyFor(check)?.evaluatesBefore(check, use, elvis) == true

    private fun bodyFor(element: KtElement): Body? = element.parents
        .takeWhile { (it as? KtClassOrObject)?.isLocal != false }
        .filterIsInstance<KtDeclaration>()
        .lastOrNull { it.hasPseudocodeFor(element) }
        ?.let { owner ->
            bodies.getOrPut(owner) {
                Body(PseudocodeUtil.generatePseudocode(owner, context, languageVersionSettings))
            }
        }

    private class Body(root: Pseudocode) {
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
            instruction.localDeclaration()?.let { it to instruction }
        }.groupBy({ it.first }, { it.second })

        // A lambda K1 does not inline, or a local function that is never called by name, runs some time after it is
        // declared: e.g. a `forEach` action, a stored handler, or a function passed on as `::install`.
        private val deferred = bodies.filter { body ->
            body in declarations && body !in inlineEntries && namedCalls[body.correspondingElement].isNullOrEmpty()
        }.toSet()

        fun reachingWrites(
            reference: KtNameReferenceExpression,
            variable: CallableDescriptor,
            context: BindingContext,
        ): Set<KtExpression> = buildSet {
            val writes = this
            buildSet<Instruction> {
                val walk = DeepRecursiveFunction<Instruction, Unit> { instruction ->
                    if (add(instruction)) {
                        val write = instruction.writeOf(variable, context)
                        when {
                            write != null -> {
                                writes.add(write)
                            }
                            // A deferred body can run after any write, so every write can reach a read inside it.
                            instruction is SubroutineEnterInstruction && instruction.owner in deferred -> {
                                writes.addAll(instructions.mapNotNull { it.writeOf(variable, context) })
                            }
                            else -> {
                                predecessors(instruction).forEach { callRecursive(it) }
                            }
                        }
                    }
                }
                byElement[reference].orEmpty().forEach { read -> predecessors(read).forEach { walk(it) } }
            }
        }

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
                        val incoming = predecessors(instruction, entersCalls = false)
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

        // Leaving a body continues before every place that runs it. Stepping over a local call instead of entering it
        // keeps a walk from leaving the callee through one of its other call sites.
        private fun predecessors(instruction: Instruction, entersCalls: Boolean = true): Collection<Instruction> =
            when (instruction) {
                is SubroutineEnterInstruction -> {
                    val body = instruction.owner
                    val runs = declarations[body].orEmpty().takeIf { body in deferred }.orEmpty() +
                        inlineEntries[body].orEmpty() + namedCalls[body.correspondingElement].orEmpty()
                    runs.flatMap { it.previousInstructions }
                }
                is CallInstruction -> {
                    val called = instruction.localDeclaration()?.takeIf { entersCalls }?.let(namedBodies::get)
                    called?.run { exitInstruction.previousInstructions.toList() } ?: instruction.previousInstructions
                }
                is InlinedLocalFunctionDeclarationInstruction -> {
                    val completed = instruction.body.exitInstruction.previousInstructions.toList()
                    val kind = instruction.kind
                    if (kind == EventOccurrencesRange.EXACTLY_ONCE || kind == EventOccurrencesRange.AT_LEAST_ONCE) {
                        completed
                    } else {
                        completed + instruction.previousInstructions
                    }
                }
                else -> {
                    instruction.previousInstructions
                }
            }

        private fun CallInstruction.localDeclaration(): KtElement? {
            val descriptor = resolvedCall.resultingDescriptor.original
            val declaration = DescriptorToSourceUtils.descriptorToDeclaration(descriptor) as? KtNamedFunction
            return declaration?.takeIf { it in namedBodies }
        }
    }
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
