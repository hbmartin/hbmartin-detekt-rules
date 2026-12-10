package me.haroldmartin.detektrules

import org.jetbrains.kotlin.builtins.isBuiltinFunctionalType
import org.jetbrains.kotlin.cfg.pseudocode.Pseudocode
import org.jetbrains.kotlin.cfg.pseudocode.instructions.Instruction
import org.jetbrains.kotlin.cfg.pseudocode.instructions.KtElementInstruction
import org.jetbrains.kotlin.cfg.pseudocode.instructions.eval.CallInstruction
import org.jetbrains.kotlin.cfg.pseudocode.instructions.eval.WriteValueInstruction
import org.jetbrains.kotlin.cfg.pseudocode.instructions.jumps.ReturnValueInstruction
import org.jetbrains.kotlin.cfg.pseudocode.instructions.special.InlinedLocalFunctionDeclarationInstruction
import org.jetbrains.kotlin.contracts.description.EventOccurrencesRange
import org.jetbrains.kotlin.descriptors.VariableDescriptor
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.DescriptorToSourceUtils
import org.jetbrains.kotlin.resolve.calls.model.ResolvedCall
import org.jetbrains.kotlin.resolve.calls.util.getResolvedCall

internal data class LocalInvocation(
    val site: Instruction,
    val before: CallbackSchedule<Pseudocode>,
    val after: CallbackSchedule<Pseudocode>,
    val isConsumedResult: Boolean,
    val input: CallbackInput?,
)

// Each invocation has its own continuation. An escape enters a detached body with no return to the escape site.
@Suppress("LongParameterList")
internal class LocalCallbackSites(
    root: Pseudocode,
    bodies: Set<Pseudocode>,
    instructions: List<KtElementInstruction>,
    private val context: BindingContext,
    private val sourceSchedules: CallbackSchedules<KtFunction>,
    private val schedules: CallbackSchedules<Pseudocode>,
    private val definitions: (KtNameReferenceExpression) -> Collection<KtExpression>?,
    private val collectionContents: CollectionRead,
    private val hasUnknownDefinition: (KtNameReferenceExpression) -> Boolean = { false },
) {
    val sources = CallbackSources(
        bindingContext = context,
        schedules = sourceSchedules,
        collectionContents = collectionContents,
        hasUnknownDefinition = hasUnknownDefinition,
        definitions = definitions,
    )
    private val byFunction = bodies.associateBy { it.correspondingElement }
    private val inlineBodies = instructions.filterIsInstance<InlinedLocalFunctionDeclarationInstruction>()
        .groupBy { it.owner }
        .mapValues { (_, inline) -> inline.map { it.body.correspondingElement }.toSet() }

    val calls = instructions.mapNotNull { site ->
        val schedule = site.schedule()
        schedule.takeUnless { it == CallbackSchedule.Skip }?.let { site to it }
    }.toMap()
    private val invocations = calls.flatMap { (site, schedule) -> schedules.invocations(schedule, site) }
    private val consumedReturns = invocations.groupBy({ it.first }, { it.second })
        .filterValues { entries -> entries.all { it.isConsumedResult } }
        .keys
    private val possibleEscapes = instructions.mapNotNull { site ->
        val escaped = site.escapedBodies()
        escaped.takeIf { it.isNotEmpty() }?.let { site to it }
    }.toMap()
    private val externallyRetained = possibleEscapes.filterKeys { site ->
        site !is ReturnValueInstruction || site.owner !in consumedReturns
    }.values.flatten().toSet()
    val escapes = possibleEscapes.filterKeys { site ->
        site !is ReturnValueInstruction || site.owner !in consumedReturns || site.owner in externallyRetained
    }
    val bindingContext: BindingContext get() = context
    private val reachable = reachableBodies(root)
    val entries = invocations.filter { (_, invocation) -> invocation.site.owner in reachable }
        .groupBy({ it.first }, { it.second })
    val escapeSites = escapes.filterKeys { it.owner in reachable }
        .flatMap { (site, escaped) -> escaped.map { it to site } }
        .groupBy({ it.first }, { it.second })

    val registrations = CallbackRegistrations(
        instructions = instructions,
        bindingContext = context,
        entries = entries,
        escapes = escapeSites,
        calls = calls,
        sources = sources,
        registrationSchedule = { instruction, target, read ->
            contextualSchedule(
                instruction = instruction,
                unknownDefinition = { if (it == target) read.hasUnknown else hasUnknownDefinition(it) },
            ) { reference ->
                read.values.takeIf { reference == target }
            }
        },
        earlierWrites = { writes -> earlierWrites(root, writes) },
    )

    private val writesByReference = instructions.groupBy { it.element }
    private val targetReads = instructions.filterIsInstance<CallInstruction>()
        .groupBy { it.owner }
        .mapValues { (_, calls) -> collectTargetReads(calls) }
    private val callees = invocations.groupBy({ it.second.site.owner }, { it.first })
    private val dependencies = LocalFlowWorklist<Pseudocode, Set<VariableDescriptor>>(emptySet()) { body, fact ->
        targetReads[body].orEmpty() + callees[body].orEmpty().flatMap { fact[it] }
    }

    @Suppress("AvoidMutableCollections")
    private val scheduleInputs = mutableMapOf<CallbackSchedule<Pseudocode>, Set<VariableDescriptor>>()

    fun inputsFor(schedule: CallbackSchedule<Pseudocode>): Set<VariableDescriptor> =
        scheduleInputs.getOrPut(schedule) { dependencies.resolve(schedule.invokedBodies()).flatten().toSet() }

    fun inputsFor(body: Pseudocode): Set<VariableDescriptor> =
        dependencies.resolve(listOf(body)).singleOrNull().orEmpty()

    private fun earlierWrites(root: Pseudocode, writes: EscapedWrites): EarlierCallbackWrites = EarlierCallbackWrites(
        root = root,
        sites = this,
        registrations = registrations,
        writes = writes,
    ) { _, _, _ -> emptyMap() }

    private fun collectTargetReads(calls: List<CallInstruction>): Set<VariableDescriptor> = buildSet {
        val reader = CallbackSources(
            bindingContext = context,
            schedules = sourceSchedules,
            collectionContents = collectionContents,
            hasUnknownDefinition = hasUnknownDefinition,
        ) { expression ->
            expression.localFunctionBinding(context)?.let(::add)
            definitions(expression)
        }
        calls.forEach { instruction ->
            val call = instruction.resolvedCall
            if (call.calledFunction() == null) call.functionValue()?.let(reader::targets)
            if (call.consumesStream(instruction.element, context)) {
                reader.schedule(call, instruction.element)
            } else if (call.callbackTiming(context) != CallbackTiming.DORMANT) {
                call.callbackArguments(context).forEach { reader.targets(it) }
            }
        }
    }

    fun readInstructions(reference: KtNameReferenceExpression): List<Instruction> =
        writesByReference[reference].orEmpty()

    @Suppress("NoCallbacksInFunctions")
    fun contextualSchedule(
        instruction: Instruction,
        unknownDefinition: (KtNameReferenceExpression) -> Boolean = hasUnknownDefinition,
        override: (KtNameReferenceExpression) -> Collection<KtExpression>?,
    ): CallbackSchedule<Pseudocode>? {
        val site = instruction as? CallInstruction ?: return calls[instruction]
        val call = site.resolvedCall
        val hasContextualTargets = call.functionValue() != null || call.callbackArguments(context).isNotEmpty() ||
            call.consumesStream(site.element, context)
        return if (hasContextualTargets) {
            val contextual = CallbackSources(
                bindingContext = context,
                schedules = sourceSchedules,
                collectionContents = collectionContents,
                hasUnknownDefinition = unknownDefinition,
            ) { read ->
                override(read) ?: definitions(read)
            }
            site.scheduleWith(contextual)
        } else {
            calls[instruction]
        }
    }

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
            scheduleWith(sources)
        }
        is InlinedLocalFunctionDeclarationInstruction -> {
            val call = schedules.invoke(body)
            when (kind) {
                EventOccurrencesRange.EXACTLY_ONCE -> {
                    call
                }
                EventOccurrencesRange.AT_LEAST_ONCE, EventOccurrencesRange.MORE_THAN_ONCE -> {
                    schedules.chain(call, schedules.repeat(call))
                }
                EventOccurrencesRange.ZERO -> {
                    CallbackSchedule.Skip
                }
                EventOccurrencesRange.AT_MOST_ONCE -> {
                    schedules.choice(listOf(CallbackSchedule.Skip, call))
                }
                EventOccurrencesRange.UNKNOWN -> {
                    schedules.repeat(call)
                }
            }
        }
        else -> {
            CallbackSchedule.Skip
        }
    }

    private fun CallInstruction.scheduleWith(source: CallbackSources): CallbackSchedule<Pseudocode> =
        schedules.map(source.schedule(resolvedCall, element)) { invocation ->
            val function = invocation.body
            val body = byFunction[function]?.takeUnless { function in inlineBodies[owner].orEmpty() }
            body?.let { schedules.invoke(it, invocation.isConsumedResult, invocation.input) } ?: CallbackSchedule.Skip
        }

    private fun KtElementInstruction.escapedBodies(): List<Pseudocode> {
        val functions = when (this) {
            is CallInstruction -> {
                val call = resolvedCall
                val assignment = element as? KtBinaryExpression
                val retained = assignment?.escapingAssignmentInputs(context, sources)
                when {
                    retained != null -> {
                        retained.flatMap(sources::containedFunctions)
                    }
                    // A local collection's elements escape only with the collection, which CONTAINED search follows.
                    call.resultingDescriptor.isRetainingOperation && !call.hasLocalReceiver(context) -> {
                        sources.retainedArguments(call).flatMap(sources::containedFunctions)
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
                val retained = (element as? KtBinaryExpression)?.escapingAssignmentInputs(context, sources)
                retained.orEmpty().flatMap(sources::containedFunctions)
            }
            else -> {
                emptyList()
            }
        }
        return functions.mapNotNull(byFunction::get).distinct()
    }
}

private fun KtBinaryExpression.escapingAssignmentInputs(
    context: BindingContext,
    sources: CallbackSources,
): List<KtExpression>? {
    val operand = escapingAssignmentOperand(context) ?: return null
    val operator = operationReference.getResolvedCall(context)
    return if (operator != null && operand in operator.eagerSequenceArguments()) {
        sources.retainedArguments(operator)
    } else {
        listOf(operand)
    }
}

internal fun KtNameReferenceExpression.localFunctionBinding(context: BindingContext): VariableDescriptor? =
    referencedVariable(context)?.takeIf { variable ->
        val property = DescriptorToSourceUtils.descriptorToDeclaration(variable.original) as? KtProperty
        property?.isLocal == true && variable.isVar && variable.type.isBuiltinFunctionalType
    }?.original as? VariableDescriptor

private data class InvocationPath(
    val node: CallbackSchedule<Pseudocode>,
    val before: CallbackSchedule<Pseudocode> = CallbackSchedule.Skip,
    val after: CallbackSchedule<Pseudocode> = CallbackSchedule.Skip,
)

private fun CallbackSchedules<Pseudocode>.invocations(
    schedule: CallbackSchedule<Pseudocode>,
    site: Instruction,
): List<Pair<Pseudocode, LocalInvocation>> = buildList {
    val entries = this
    buildSet<InvocationPath> {
        val visit = DeepRecursiveFunction<InvocationPath, Unit> { path ->
            val (node, before, after) = path
            if (add(path)) {
                when (node) {
                    is CallbackSchedule.Invoke -> {
                        val invocation = LocalInvocation(
                            site = site,
                            before = before,
                            after = after,
                            isConsumedResult = node.isConsumedResult,
                            input = node.input,
                        )
                        entries.add(node.body to invocation)
                    }
                    is CallbackSchedule.Choice -> {
                        node.options.forEach { callRecursive(path.copy(node = it)) }
                    }
                    is CallbackSchedule.Chain -> {
                        callRecursive(InvocationPath(node.before, before, chain(node.after, after)))
                        callRecursive(InvocationPath(node.after, chain(before, node.before), after))
                    }
                    is CallbackSchedule.Repeat -> {
                        val other = node.maximum?.let { boundedRepeat(node.iteration, it - 1) } ?: node
                        callRecursive(InvocationPath(node.iteration, chain(before, other), chain(other, after)))
                    }
                    is CallbackSchedule.Replay -> {
                        val other = boundedRepeat(node.iteration, node.maximum - 1)
                        callRecursive(InvocationPath(node.iteration, chain(before, other), chain(other, after)))
                    }
                    CallbackSchedule.Skip, CallbackSchedule.Pending -> {
                        // A terminal node has no invocations to index.
                    }
                }
            }
        }
        visit(InvocationPath(schedule))
    }
}

internal fun ResolvedCall<*>.hasLocalReceiver(context: BindingContext): Boolean {
    val receiver = KtPsiUtil.deparenthesize(expressionReceiver) as? KtNameReferenceExpression
    val variable = receiver?.referencedVariable(context)
    val declaration = variable?.let(DescriptorToSourceUtils::descriptorToDeclaration) as? KtProperty
    return declaration?.isLocal == true
}
