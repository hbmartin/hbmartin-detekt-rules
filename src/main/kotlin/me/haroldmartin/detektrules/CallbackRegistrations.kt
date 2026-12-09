package me.haroldmartin.detektrules

import org.jetbrains.kotlin.cfg.pseudocode.Pseudocode
import org.jetbrains.kotlin.cfg.pseudocode.PseudocodeUtil
import org.jetbrains.kotlin.cfg.pseudocode.instructions.Instruction
import org.jetbrains.kotlin.cfg.pseudocode.instructions.KtElementInstruction
import org.jetbrains.kotlin.cfg.pseudocode.instructions.eval.CallInstruction
import org.jetbrains.kotlin.cfg.pseudocode.instructions.eval.WriteValueInstruction
import org.jetbrains.kotlin.cfg.pseudocode.instructions.jumps.ReturnValueInstruction
import org.jetbrains.kotlin.cfg.pseudocode.instructions.special.SubroutineEnterInstruction
import org.jetbrains.kotlin.cfg.pseudocode.instructions.special.SubroutineExitInstruction
import org.jetbrains.kotlin.descriptors.ClassConstructorDescriptor
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.descriptors.PropertyDescriptor
import org.jetbrains.kotlin.descriptors.VariableDescriptor
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtAnonymousInitializer
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFunctionLiteral
import org.jetbrains.kotlin.psi.KtIfExpression
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtPostfixExpression
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtThisExpression
import org.jetbrains.kotlin.psi.KtWhenExpression
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.DescriptorToSourceUtils
import org.jetbrains.kotlin.resolve.calls.model.DefaultValueArgument
import org.jetbrains.kotlin.resolve.calls.model.ResolvedCall
import org.jetbrains.kotlin.resolve.calls.util.getResolvedCall
import org.jetbrains.kotlin.resolve.scopes.receivers.ExpressionReceiver
import org.jetbrains.kotlin.resolve.scopes.receivers.ImplicitReceiver
import org.jetbrains.kotlin.resolve.scopes.receivers.ReceiverValue

internal sealed interface RegistrationStorage
internal data class CallbackSlot(val owner: KtFunctionLiteral, val property: PropertyDescriptor) : RegistrationStorage
private data class LocalRegistration(val variable: VariableDescriptor) : RegistrationStorage

internal data class RegistrationReceiver(val owner: KtFunctionLiteral, val invocation: Instruction)
internal typealias RegistrationReceivers = Map<KtFunctionLiteral, RegistrationReceiver>
internal const val MAX_REGISTRATION_RECEIVER_CONTEXTS = 64

internal data class RegistrationPublication(
    val site: Instruction,
    val invocation: LocalInvocation?,
    val receivers: RegistrationReceivers,
    val isDetached: Boolean = false,
) {
    val input get() = invocation?.input
}

internal data class RegistrationContinuation(
    val call: LocalInvocation,
    val receivers: RegistrationReceivers,
    val enclosing: LocalInvocation?,
)

internal data class RegistrationRead(val values: Set<KtExpression>, val hasUnknown: Boolean)

// A local call into a body, with the receivers of the calling frame.
internal data class BodyCall(val invocation: LocalInvocation, val receivers: RegistrationReceivers)

// A site that publishes a body for a later, detached run, with the receivers that run starts from.
internal data class DetachedRun(val site: Instruction, val receivers: RegistrationReceivers)

private typealias RegistrationSchedule =
    (CallInstruction, KtNameReferenceExpression, RegistrationRead) -> CallbackSchedule<Pseudocode>?

internal data class RegistrationCopy(
    val destination: RegistrationStorage,
    val sources: Set<RegistrationStorage>,
    val isOverwrite: Boolean,
)

// Strong overwrites apply only to ordinary setters on a receiver kept private until the scope call returns.
@Suppress("LargeClass", "LongParameterList", "TooManyFunctions")
internal class CallbackRegistrations(
    instructions: Collection<Instruction>,
    private val bindingContext: BindingContext,
    private val entries: Map<Pseudocode, List<LocalInvocation>>,
    private val escapes: Map<Pseudocode, List<Instruction>>,
    private val calls: Map<KtElementInstruction, CallbackSchedule<Pseudocode>>,
    private val registrationSchedule: RegistrationSchedule? = null,
    private val earlierWrites: ((EscapedWrites) -> EarlierCallbackWrites)? = null,
) {
    private data class Scope(val constructor: ResolvedCall<*>?)

    private val localBodies = instructions.map { it.owner.correspondingElement }.toSet()

    @Suppress("AvoidMutableCollections")
    private val scopes = mutableMapOf<KtFunctionLiteral, Scope>()
    private val writeReceivers = instructions.filterIsInstance<WriteValueInstruction>()
        .mapNotNull { site -> propertyReceiver(site.writeTarget(), isRead = false)?.let { site to it } }
        .toMap()
    private val writes = writeReceivers.filterValues { scope(it.owner).constructor != null }
    private val savedOwners = entries.filter { (body, callers) ->
        callers.any { savedBlock(it.site) == body.correspondingElement }
    }.keys.map { it.correspondingElement }.toSet()
    private val dynamicallyWritten = writeReceivers.values.filter { it.owner in savedOwners }
        .map { it.property }
        .toSet()
    private val isUntracked = writes.isEmpty() && dynamicallyWritten.isEmpty()
    private val copies = if (isUntracked) {
        emptyMap()
    } else {
        instructions.mapNotNull { site ->
            storageWrite(site, emptyMap())?.let { site to it }
        }.toMap()
    }
    private val exposed = if (isUntracked) {
        emptyMap()
    } else {
        instructions.mapNotNull { site ->
            publishedBy(site, emptyMap()).takeIf { it.isNotEmpty() }?.let { site to it }
        }.toMap()
    }
    private val overwritten = writes.values.groupingBy { it }
        .eachCount()
        .filterValues { it > 1 }
        .keys

    private data class ReceiverContext(val receivers: RegistrationReceivers?)

    private class ReceiverBudget {
        @Suppress("AvoidVarsExceptWithDelegate")
        private var visited = 0
        val isWidened get() = visited > MAX_REGISTRATION_RECEIVER_CONTEXTS

        fun enter(): Boolean {
            visited++
            return !isWidened
        }
    }
    private data class Survival(
        val instruction: Instruction,
        val storage: RegistrationStorage,
        val receivers: RegistrationReceivers,
    )
    private data class TargetRead(
        val instruction: Instruction,
        val slot: CallbackSlot,
        val isRelative: Boolean = false,
        val input: CallbackInput? = null,
        val boundReceivers: RegistrationReceivers = emptyMap(),
        val startsAfter: Instruction? = null,
        val publicationCaller: LocalInvocation? = null,
        val hasDetachedPublication: Boolean = false,
    )
    private val visibility = LocalFlowWorklist<Survival, Boolean>(false, ::survives)
    private val reaching = LocalFlowWorklist<TargetRead, WriteEffect>(UNREACHABLE, ::reachingValues)
    private val escapeBodies = escapes.flatMap { (body, sites) -> sites.map { it to body } }
        .groupBy({ it.first }, { it.second })
    private sealed interface Later {
        val slot: CallbackSlot

        data class Before(
            val instruction: Instruction,
            override val slot: CallbackSlot,
            val input: CallbackInput? = null,
            val boundReceivers: RegistrationReceivers = emptyMap(),
        ) : Later

        data class Continuation(
            val body: Pseudocode,
            override val slot: CallbackSlot,
            val caller: LocalInvocation?,
            val receivers: RegistrationReceivers,
        ) : Later
    }

    private val future = LocalFlowWorklist<Later, WriteEffect>(UNREACHABLE, ::futureValues)

    @Suppress("AvoidMutableCollections")
    private val earlier = mutableMapOf<CallbackSlot, EarlierCallbackWrites>()

    @Suppress("AvoidMutableCollections")
    private val boundEscapedWrites =
        mutableMapOf<Triple<CallbackSlot, Instruction, RegistrationReceivers>, Set<KtExpression>>()
    private val reads = instructions.filterIsInstance<KtElementInstruction>().groupBy { it.element }

    fun slotAt(site: Instruction, receivers: RegistrationReceivers = emptyMap()): CallbackSlot? =
        writes[site] ?: writeReceivers[site]?.resolve(receivers)

    fun copyAt(site: Instruction, receivers: RegistrationReceivers = emptyMap()): RegistrationCopy? =
        if (receivers.isEmpty()) copies[site] else storageWrite(site, receivers)

    fun publishedAt(site: Instruction, receivers: RegistrationReceivers = emptyMap()): Set<RegistrationStorage> =
        if (receivers.isEmpty()) exposed[site].orEmpty() else publishedBy(site, receivers)

    fun canPublish(site: Instruction, receivers: RegistrationReceivers = emptyMap()): Boolean {
        val slot = slotAt(site, receivers)
        if (slot != null) return canPublishAfter(site, slot, receivers)
        val owner = writeReceivers[site]?.run { owner.takeIf { it in savedOwners } }
        val contexts = owner?.let { receiverContexts(it) }.orEmpty().filter { it.matches(receivers) }
        return contexts.isEmpty() || contexts.any { context -> canPublishIn(site, context, receivers) }
    }

    private fun ReceiverContext.matches(active: RegistrationReceivers): Boolean =
        receivers.orEmpty().all { (literal, bound) -> active[literal]?.let { it == bound } != false }

    private fun canPublishIn(site: Instruction, context: ReceiverContext, receivers: RegistrationReceivers): Boolean {
        val bound = context.receivers?.let { receivers + it } ?: return true
        return slotAt(site, bound)?.let { canPublishAfter(site, it, bound) } != false
    }

    fun canPublishAfter(
        site: Instruction,
        storage: RegistrationStorage,
        receivers: RegistrationReceivers = emptyMap(),
    ): Boolean = canSkipVisibilityWalk(storage, receivers) ||
        visibility.resolve(site.localSuccessors().map { Survival(it, storage, receivers) }).any { it }

    fun canPublishFrom(
        site: Instruction,
        storage: RegistrationStorage,
        receivers: RegistrationReceivers = emptyMap(),
    ): Boolean = canSkipVisibilityWalk(storage, receivers) ||
        visibility.resolve(listOf(Survival(site, storage, receivers))).any { it }

    private fun canSkipVisibilityWalk(storage: RegistrationStorage, receivers: RegistrationReceivers): Boolean =
        receivers.isEmpty() && storage is CallbackSlot && storage !in overwritten &&
            storage.property !in dynamicallyWritten

    fun publishesOnExit(site: Instruction, storage: RegistrationStorage, hasDetachedEntry: Boolean = true): Boolean {
        val exit = site as? SubroutineExitInstruction
        val slot = storage as? CallbackSlot
        val isOwningExit = site.owner.correspondingElement == slot?.owner
        val isDetachedExit = hasDetachedEntry && escapes[site.owner].orEmpty().isNotEmpty()
        return exit?.isError == false && slot != null && (isOwningExit || isDetachedExit)
    }

    private fun survives(point: Survival, fact: FlowFacts<Survival, Boolean>): Boolean {
        val (instruction, storage, receivers) = point
        val copy = copyAt(instruction, receivers)
        return when {
            storage in publishedAt(instruction, receivers) || publishesOnExit(instruction, storage) -> {
                true
            }
            instruction is SubroutineExitInstruction -> {
                !instruction.isError && survivesReturn(point, fact)
            }
            copy?.destination == storage && copy.isOverwrite && storage !in copy.sources -> {
                false
            }
            else -> {
                survivalSuccessors(point).any { next ->
                    fact[next] || copy?.takeIf { storage in it.sources }
                        ?.let { fact[next.copy(storage = it.destination)] } == true
                }
            }
        }
    }

    private fun survivalSuccessors(point: Survival): List<Survival> {
        val saved = savedBlock(point.instruction)
        val call = (point.instruction as? KtElementInstruction)?.let(calls::get) as? CallbackSchedule.Invoke
        val body = call?.run {
            body.takeIf { saved != null && it.correspondingElement == saved && saved !in point.receivers }
        }
        val receivers = body?.let { bindReceivers(point.instruction, it.correspondingElement, point.receivers) }
        return if (body != null && receivers != null && receivers != point.receivers) {
            listOf(point.copy(instruction = body.enterInstruction, receivers = receivers))
        } else {
            point.instruction.localSuccessors().map { point.copy(instruction = it) }
        }
    }

    private fun survivesReturn(point: Survival, fact: FlowFacts<Survival, Boolean>): Boolean =
        callsInto(point.instruction.owner, point.receivers).any { (invocation, outer) ->
            invocation.site.localSuccessors().any { fact[point.copy(instruction = it, receivers = outer)] }
        }

    // The local calls that can enter this body under these receivers. A body bound to one saved-block run is entered
    // only from that run, and a selected caller narrows the calls to that one.
    fun callsInto(
        body: Pseudocode,
        receivers: RegistrationReceivers,
        selected: LocalInvocation? = null,
    ): List<BodyCall> {
        val bound = body.literal()?.let(receivers::get)
        val outer = callerReceivers(body, receivers)
        return entries[body].orEmpty()
            .filter { (bound == null || it.site == bound.invocation) && (selected == null || it == selected) }
            .map { BodyCall(it, outer) }
    }

    // The sites that publish this body, each starting a detached run of it. The run is not inside the saved-block run
    // that may have bound this body, so the publishing site sees the body's own binding dropped.
    fun detachedRuns(body: Pseudocode, receivers: RegistrationReceivers): List<DetachedRun> {
        val outer = callerReceivers(body, receivers)
        return escapes[body].orEmpty().map { DetachedRun(it, outer) }
    }

    // The bodies this site publishes for a later run. A published body keeps the receivers active where it was made.
    private fun escapedRuns(
        site: Instruction,
        receivers: RegistrationReceivers,
    ): List<Pair<Pseudocode, RegistrationReceivers>> = escapeBodies[site].orEmpty().map { it to receivers }

    // The slot writes the bodies published at this site can make when they run later.
    private fun escapedWrites(
        site: Instruction,
        slot: CallbackSlot,
        receivers: RegistrationReceivers,
    ): Set<KtExpression> {
        val runs = escapedRuns(site, receivers).map { (body, bound) ->
            Later.Before(body.enterInstruction, slot, boundReceivers = bound)
        }
        // Track a stored writer until the caller actually publishes or overwrites it. The visibility walk
        // cannot see publications performed inside ordinary scheduled calls.
        val hasTrackedStorage = copyAt(site, receivers) != null
        return if (runs.isEmpty() || !hasTrackedStorage && !canPublish(site, receivers)) {
            emptySet()
        } else {
            future.resolve(runs).flatMap { it.writes }.toSet()
        }
    }

    // Leaving a body drops its own saved-block binding.
    private fun callerReceivers(body: Pseudocode, receivers: RegistrationReceivers): RegistrationReceivers =
        receivers - listOfNotNull(body.literal())

    private fun Pseudocode.literal(): KtFunctionLiteral? = correspondingElement as? KtFunctionLiteral

    private fun storageWrite(site: Instruction, receivers: RegistrationReceivers): RegistrationCopy? = when (site) {
        is WriteValueInstruction -> {
            val variable = PseudocodeUtil.extractVariableDescriptorIfAny(site, bindingContext)
            val target = slotAt(site, receivers) ?: variable?.localStorage()
            val value = (site.element as? KtExpression)?.boundValue()
            target?.let { RegistrationCopy(it, sources(value, receivers), isOverwrite = true) }
        }
        is CallInstruction -> {
            val call = site.resolvedCall
            if (call.resultingDescriptor.isRetainingOperation) {
                storage(
                    call.expressionReceiver,
                    receivers,
                )?.let { RegistrationCopy(it, retainedSources(call, receivers), isOverwrite = false) }
            } else {
                null
            }
        }
        else -> {
            null
        }
    }

    private fun publishedBy(site: Instruction, receivers: RegistrationReceivers): Set<RegistrationStorage> =
        when (site) {
            is WriteValueInstruction -> {
                val value = (site.element as? KtBinaryExpression)?.takeIf { it.operationToken == KtTokens.EQ }
                if (slotAt(site, receivers) == null && storage(value?.left, receivers) == null) {
                    sources(value?.right, receivers)
                } else {
                    emptySet()
                }
            }
            is ReturnValueInstruction -> {
                val body = site.owner
                if (entries[body].orEmpty().isEmpty() || escapes[body].orEmpty().isNotEmpty()) {
                    sources(site.returnedValue.element as? KtExpression, receivers)
                } else {
                    emptySet()
                }
            }
            is CallInstruction -> {
                callPublication(site.resolvedCall, receivers)
            }
            else -> {
                emptySet()
            }
        }

    private fun callPublication(call: ResolvedCall<*>, receivers: RegistrationReceivers): Set<RegistrationStorage> =
        when {
            call.resultingDescriptor.isRetainingOperation -> {
                val destination = storage(call.expressionReceiver, receivers)
                if (destination == null) retainedSources(call, receivers) else emptySet()
            }
            call.functionValue() != null -> {
                emptySet()
            }
            !call.callbackName.startsWith("kotlin.") && call.calledFunction()?.isLocal != true -> {
                retainedSources(call, receivers) + sources(call.expressionReceiver, receivers)
            }
            else -> {
                emptySet()
            }
        }

    private fun sources(expression: KtExpression?, receivers: RegistrationReceivers): Set<RegistrationStorage> =
        buildSet {
            val visit = DeepRecursiveFunction<KtExpression, Unit> { value ->
                val unwrapped = KtPsiUtil.deparenthesize(value) ?: value
                storage(unwrapped, receivers)?.let(::add)
                val inputs = when (unwrapped) {
                    is KtPostfixExpression -> listOfNotNull(
                        unwrapped.baseExpression.takeIf {
                            unwrapped.operationToken == KtTokens.EXCLEXCL
                        },
                    )
                    is KtBlockExpression -> listOfNotNull(unwrapped.statements.lastOrNull())
                    is KtIfExpression -> listOfNotNull(unwrapped.then, unwrapped.`else`)
                    is KtWhenExpression -> unwrapped.entries.mapNotNull { it.expression }
                    is KtQualifiedExpression -> listOfNotNull(unwrapped.selectorExpression)
                    is KtBinaryExpression -> if (unwrapped.operationToken == KtTokens.ELVIS) {
                        listOfNotNull(unwrapped.left, unwrapped.right)
                    } else {
                        packagingInputs(unwrapped.operationReference.getResolvedCall(bindingContext))
                    }
                    else -> packagingInputs(unwrapped.getResolvedCall(bindingContext))
                }
                inputs.forEach { callRecursive(it) }
            }
            if (expression != null) visit(expression)
        }

    private fun packagingInputs(call: ResolvedCall<*>?): List<KtExpression> =
        if (call != null && (call.callbackName in PACKAGING_CALLS || call.callbackName in COLLECTION_CONCATENATIONS)) {
            call.arguments() + listOfNotNull(call.expressionReceiver)
        } else {
            emptyList()
        }

    private fun retainedSources(call: ResolvedCall<*>, receivers: RegistrationReceivers): Set<RegistrationStorage> =
        call.arguments().flatMap { sources(it, receivers) }.toSet()

    private fun storage(expression: KtExpression?, receivers: RegistrationReceivers): RegistrationStorage? {
        val value = KtPsiUtil.deparenthesize(expression)
        return propertyReceiver(value, isRead = true)?.resolve(receivers)
            ?: (value as? KtNameReferenceExpression)?.referencedVariable(bindingContext)?.localStorage()
    }

    private fun VariableDescriptor.localStorage(): RegistrationStorage? {
        val declaration = DescriptorToSourceUtils.descriptorToDeclaration(original) as? KtProperty
        return LocalRegistration(original as? VariableDescriptor ?: this)
            .takeIf { declaration?.isLocal == true && type.canCarryCallback() }
    }

    fun targetReadAt(expression: KtNameReferenceExpression, invocation: KtCallExpression? = null): RegistrationRead? {
        val target = propertyReceiver(expression, isRead = true) ?: return null
        val sites = readSites(expression)
        val contexts = receiverContexts(target.owner, invocation = invocation)
        val resolved = contexts.mapNotNull { it.receivers }.mapNotNull { readTarget(target, sites, it) }
        return resolved.takeIf { it.isNotEmpty() }?.let { values ->
            RegistrationRead(
                values = values.flatMap { it.values }.toSet(),
                hasUnknown = contexts.any { it.receivers == null } || values.any { it.hasUnknown },
            )
        }
    }

    private fun readSites(expression: KtNameReferenceExpression): List<KtElementInstruction> {
        val directCall = (expression.parent as? KtCallExpression)?.takeIf { it.calleeExpression == expression }
        return reads[expression].orEmpty().ifEmpty {
            directCall?.let(reads::get).orEmpty().filterIsInstance<CallInstruction>()
        }
    }

    private fun readTarget(
        target: CallbackSlot,
        sites: List<KtElementInstruction>,
        receivers: RegistrationReceivers,
    ): RegistrationRead? {
        val storage = target.resolve(receivers) ?: return null
        val points = sites.flatMap { instruction ->
            instruction.previousInstructions.filter { it.owner == instruction.owner }
                .map { TargetRead(it, storage, boundReceivers = receivers) }
        }
        val effect = reaching.resolve(points).fold(UNREACHABLE, WriteEffect::plus)
        val active = if (effect.isReachable) {
            val earlier = earlier(storage)
            sites.flatMap { earlier?.activeBefore(it, receivers).orEmpty() }
        } else {
            emptyList()
        }
        val initial = if (effect.hasPass) storage.initialValue() else null
        return if (effect.isReachable) {
            RegistrationRead(
                values = (effect.writes + active).mapNotNull { it.boundValue() }.toSet() + listOfNotNull(initial),
                hasUnknown = effect.hasPass && initial == null,
            )
        } else {
            null
        }
    }

    private fun receiverContexts(
        owner: KtFunctionLiteral,
        seen: Set<KtFunctionLiteral> = emptySet(),
        invocation: KtCallExpression? = null,
        budget: ReceiverBudget = ReceiverBudget(),
    ): List<ReceiverContext> = when {
        scope(owner).constructor != null -> {
            listOfNotNull(ReceiverContext(emptyMap()).takeIf { invocation == null })
        }
        owner in seen || seen.size >= MAX_ALIAS_STEPS -> {
            listOf(ReceiverContext(null))
        }
        else -> {
            val candidates = receiverInvocations(owner, invocation)
            val contexts = candidates.takeWhile { budget.enter() }
                .flatMap { contextsAt(site = it, literal = owner, seen = seen + owner, budget = budget).asSequence() }
                .distinct()
                .toList()
            if (budget.isWidened) contexts + ReceiverContext(null) else contexts
        }
    }

    private fun receiverInvocations(owner: KtFunctionLiteral, invocation: KtCallExpression?): Sequence<Instruction> =
        entries.asSequence().filter { it.key.correspondingElement == owner }
            .flatMap { it.value.asSequence() }
            .map { it.site }
            .distinct()
            .filter { invocation == null || (it as? KtElementInstruction)?.element == invocation }

    private fun contextsAt(
        site: Instruction,
        literal: KtFunctionLiteral,
        seen: Set<KtFunctionLiteral>,
        budget: ReceiverBudget = ReceiverBudget(),
    ): List<ReceiverContext> {
        val call = (site as? CallInstruction)?.resolvedCall
        val receiver = call?.run { extensionReceiver?.scopeLiteral(bindingContext)?.registrationScope() }
        val contexts = receiver?.let { receiverContexts(it, seen, budget = budget) }.orEmpty()
        return contexts.ifEmpty { listOf(ReceiverContext(null)) }.map { context ->
            val bindings = context.receivers?.run { bindReceivers(site, literal, this).takeIf { literal in it } }
            ReceiverContext(bindings)
        }
    }

    private fun CallbackSlot.initialValue(): KtExpression? {
        val call = scopes[owner]?.constructor ?: return null
        val declaration = DescriptorToSourceUtils.descriptorToDeclaration(property.original)
        return when (declaration) {
            is KtParameter -> {
                call.constructorValue(declaration)
            }
            is KtProperty -> {
                val initializer = declaration.initializer
                val reference = KtPsiUtil.deparenthesize(initializer) as? KtNameReferenceExpression
                val parameter = reference?.referencedVariable(bindingContext)
                    ?.let { DescriptorToSourceUtils.descriptorToDeclaration(it.original) } as? KtParameter
                if (parameter == null) initializer else call.constructorValue(parameter) ?: initializer
            }
            else -> {
                null
            }
        }
    }

    private fun ResolvedCall<*>.constructorValue(declaration: KtParameter): KtExpression? {
        val parameter = valueArguments.keys.firstOrNull {
            DescriptorToSourceUtils.descriptorToDeclaration(it.original) == declaration
        }
        val argument = valueArguments[parameter]
        return if (argument is DefaultValueArgument) {
            declaration.defaultValue
        } else {
            argument?.arguments?.singleOrNull()?.getArgumentExpression()
        }
    }

    private fun reachingValues(point: TargetRead, fact: FlowFacts<TargetRead, WriteEffect>): WriteEffect {
        val (instruction, slot) = point
        return when {
            instruction == point.startsAfter -> {
                PASS
            }
            instruction is SubroutineEnterInstruction -> {
                reachingEntry(point, fact)
            }
            else -> {
                val preceding = before(point, fact)
                val write = (instruction as? KtElementInstruction)?.element as? KtExpression
                val local = if (write != null && writesSlot(instruction, slot, point.boundReceivers)) {
                    WriteEffect(setOf(write), false)
                } else {
                    callEffect(callSchedule(point, fact), point, fact)
                }
                preceding.followedBy(local)
            }
        }
    }

    private fun callSchedule(
        point: TargetRead,
        fact: FlowFacts<TargetRead, WriteEffect>,
    ): CallbackSchedule<Pseudocode>? {
        val instruction = point.instruction as? KtElementInstruction ?: return null
        val call = instruction as? CallInstruction
        val reference = call?.run { resolvedCall.functionValue() } as? KtNameReferenceExpression
        return if (registrationSchedule == null || call == null || reference == null) {
            calls[instruction]
        } else {
            contextualCallee(reference, point, fact)
                ?.let { registrationSchedule(call, reference, it) }
                ?: calls[instruction]
        }
    }

    // Read the callee in this activation through the current worklist so another registry's writer cannot run here.
    private fun contextualCallee(
        reference: KtNameReferenceExpression,
        point: TargetRead,
        fact: FlowFacts<TargetRead, WriteEffect>,
    ): RegistrationRead? {
        val slot = propertyReceiver(reference, isRead = true)
            ?.takeIf { it.owner in point.boundReceivers }
            ?.resolve(point.boundReceivers)
            ?: return null
        val sites = readSites(reference).filter { it.owner == point.instruction.owner }
            .ifEmpty { listOf(point.instruction) }
        val effect = sites.fold(UNREACHABLE) { joined, site ->
            val read = point.copy(instruction = site, slot = slot, isRelative = false, startsAfter = null)
            joined + before(read, fact)
        }
        val initial = if (effect.hasPass) slot.initialValue() else null
        val values = effect.writes.mapNotNull { it.boundValue() }.toSet() + listOfNotNull(initial)
        return RegistrationRead(values, effect.hasPass && initial == null)
    }

    private fun reachingEntry(point: TargetRead, fact: FlowFacts<TargetRead, WriteEffect>): WriteEffect {
        val body = point.instruction.owner
        val callers = callsInto(body, point.boundReceivers, point.publicationCaller)
        val runs = detachedRuns(body, point.boundReceivers)
        return when {
            point.startsAfter != null -> {
                UNREACHABLE
            }
            point.hasDetachedPublication -> {
                detachedEntry(point, runs, fact)
            }
            point.isRelative || callers.isEmpty() && runs.isEmpty() -> {
                PASS
            }
            else -> {
                val called = callers.fold(UNREACHABLE) { result, call ->
                    val site = point.copy(
                        instruction = call.invocation.site,
                        input = null,
                        boundReceivers = call.receivers,
                        publicationCaller = null,
                    )
                    result + before(site, fact).followedBy(callEffect(call.invocation.before, site, fact))
                }
                if (point.publicationCaller == null) called + detachedEntry(point, runs, fact) else called
            }
        }
    }

    private fun detachedEntry(
        point: TargetRead,
        runs: List<DetachedRun>,
        fact: FlowFacts<TargetRead, WriteEffect>,
    ): WriteEffect = runs.flatMap { publications(it.site, it.receivers) }.fold(UNREACHABLE) { result, publication ->
        result + publicationEffect(point, publication, fact)
    }

    private fun publications(site: Instruction, receivers: RegistrationReceivers): List<RegistrationPublication> {
        val literal = site.owner.literal()
        val callers = callsInto(site.owner, receivers).map { it.invocation }
        val contexts = callers.flatMap { call ->
            if (literal != null && savedBlock(call.site) == literal) {
                contextsAt(call.site, literal, emptySet()).map { context ->
                    RegistrationPublication(site, call, receivers + context.receivers.orEmpty())
                }
            } else {
                listOf(RegistrationPublication(site, call, receivers))
            }
        }
        val detached = RegistrationPublication(
            site = site,
            invocation = null,
            receivers = receivers - listOfNotNull(literal),
            isDetached = true,
        ).takeIf { escapes[site.owner].orEmpty().isNotEmpty() }
        val viable = contexts + listOfNotNull(detached)
        return viable.ifEmpty { listOf(RegistrationPublication(site, null, receivers)) }
            .filter { canPublish(it.site, it.receivers) }
    }

    private fun publicationEffect(
        point: TargetRead,
        publication: RegistrationPublication,
        fact: FlowFacts<TargetRead, WriteEffect>,
    ): WriteEffect {
        val site = publication.site
        val atPublication = point.copy(
            instruction = site,
            input = publication.input,
            boundReceivers = publication.receivers,
            publicationCaller = publication.invocation,
            hasDetachedPublication = publication.isDetached,
        )
        val available = before(atPublication, fact)
        return if (!available.isReachable) {
            UNREACHABLE
        } else {
            val continuations = retainedContinuations(publication, point.slot.owner)
            if (continuations != null) {
                retainedEffect(
                    point = atPublication,
                    publication = publication,
                    continuations = continuations,
                    fact = fact,
                )
            } else {
                available + WriteEffect(laterWrites(publication, point.slot), false)
            }
        }
    }

    private fun retainedContinuations(
        publication: RegistrationPublication,
        owner: KtFunctionLiteral,
    ): List<RegistrationContinuation>? =
        if (!publication.isDetached && slotAt(publication.site, publication.receivers)?.owner == owner) {
            continuationsToOwner(
                body = publication.site.owner,
                selected = publication.invocation,
                receivers = publication.receivers,
                owner = owner,
                depth = 0,
            )
        } else {
            null
        }

    // A private assignment may live in a different pseudocode body. Unresolved or deep caller chains use the
    // conservative publication path when we cannot reach the owner through the tracked frames.
    private fun continuationsToOwner(
        body: Pseudocode,
        selected: LocalInvocation?,
        receivers: RegistrationReceivers,
        owner: KtFunctionLiteral,
        depth: Int,
    ): List<RegistrationContinuation>? = when {
        body.correspondingElement == owner -> {
            emptyList()
        }
        depth >= MAX_ALIAS_STEPS -> {
            null
        }
        else -> {
            val call = selected ?: callsInto(body, receivers).singleOrNull()?.invocation
            val outer = callerReceivers(body, receivers)
            call?.let { invocation ->
                continuationFrom(
                    call = invocation,
                    receivers = outer,
                    owner = owner,
                    depth = depth,
                )
            }
        }
    }

    private fun continuationFrom(
        call: LocalInvocation,
        receivers: RegistrationReceivers,
        owner: KtFunctionLiteral,
        depth: Int,
    ): List<RegistrationContinuation>? {
        val rest = continuationsToOwner(
            body = call.site.owner,
            selected = null,
            receivers = receivers,
            owner = owner,
            depth = depth + 1,
        ) ?: return null
        return listOf(RegistrationContinuation(call, receivers, rest.firstOrNull()?.call)) + rest
    }

    private fun retainedEffect(
        point: TargetRead,
        publication: RegistrationPublication,
        continuations: List<RegistrationContinuation>,
        fact: FlowFacts<TargetRead, WriteEffect>,
    ): WriteEffect {
        val after = fact[point].followedBy(throughExit(point, fact))
        val completed = continuations.fold(after) { incoming, continuation ->
            val resumed = point.copy(
                instruction = continuation.call.site,
                input = continuation.enclosing?.input,
                boundReceivers = continuation.receivers,
                publicationCaller = continuation.enclosing,
            )
            val suffix = callEffect(continuation.call.after, resumed, fact).followedBy(throughExit(resumed, fact))
            incoming.followedBy(suffix)
        }
        val pending = earlier(point.slot)?.retainedAtExit(publication, continuations).orEmpty()
        return completed + WriteEffect(pending, false)
    }

    private fun throughExit(point: TargetRead, fact: FlowFacts<TargetRead, WriteEffect>): WriteEffect =
        fact[point.copy(instruction = point.instruction.owner.exitInstruction, startsAfter = point.instruction)]

    private fun laterWrites(publication: RegistrationPublication, slot: CallbackSlot): Set<KtExpression> {
        val (site, caller, receivers) = publication
        val next = site.localSuccessors().map {
            Later.Before(instruction = it, slot = slot, input = publication.input, boundReceivers = receivers)
        }
        val continuation = Later.Continuation(body = site.owner, slot = slot, caller = caller, receivers = receivers)
            .takeUnless { publication.isDetached }
        val facts = future.resolve(next + listOfNotNull(continuation))
        val withinBody = facts.take(next.size).fold(UNREACHABLE, WriteEffect::plus)
        val later = collectWrites(withinBody, facts.getOrNull(next.size) ?: UNREACHABLE)
        return later.writes + earlier(slot)?.before(publication).orEmpty()
    }

    private fun earlier(slot: CallbackSlot): EarlierCallbackWrites? =
        if (escapeBodies.isEmpty() || earlierWrites == null ||
            writeReceivers.values.none { it.property == slot.property }
        ) {
            null
        } else {
            earlier.getOrPut(slot) {
                val unbound = escapeBodies.keys.associateWith { escapedWrites(it, slot, emptyMap()) }
                    .filterValues { it.isNotEmpty() }
                // A body run as a saved block reaches its registry only through the receivers bound at the site.
                val isDynamic = slot.property in dynamicallyWritten
                val hasWrites = unbound.isNotEmpty() || isDynamic
                // Without publication tracking, an unbound write counts only where the site can publish it.
                val hasPublishableWrites = isDynamic || unbound.keys.any { canPublish(it) }
                val writes = EscapedWrites(hasWrites, hasPublishableWrites) { site, receivers, hasPublicationTracking ->
                    val candidates = if (receivers.isEmpty()) {
                        unbound[site].orEmpty()
                    } else {
                        boundEscapedWrites.getOrPut(Triple(slot, site, receivers)) {
                            escapedWrites(site, slot, receivers)
                        }
                    }
                    candidates.takeIf {
                        it.isEmpty() || hasPublicationTracking || canPublish(site, receivers)
                    }.orEmpty()
                }
                earlierWrites.invoke(writes)
            }
        }

    private fun futureValues(point: Later, fact: FlowFacts<Later, WriteEffect>): WriteEffect = when (point) {
        is Later.Before -> {
            val instruction = point.instruction
            if (instruction is SubroutineExitInstruction) {
                if (instruction.isError) UNREACHABLE else PASS
            } else {
                val effects = futureEffect((instruction as? KtElementInstruction)?.let(calls::get), point, fact)
                val detached = escapedRuns(instruction, point.boundReceivers)
                    .takeIf { canPublish(instruction, point.boundReceivers) }
                    .orEmpty()
                    .flatMap { (body, receivers) ->
                        fact[Later.Before(body.enterInstruction, point.slot, boundReceivers = receivers)].writes
                    }
                val assignment = ((instruction as? WriteValueInstruction)?.element as? KtExpression)
                    .takeIf { writesSlot(instruction, point.slot, point.boundReceivers) }
                val next = collectWrites(effects, afterSite(point, fact))
                next.copy(writes = next.writes + listOfNotNull(assignment) + detached)
            }
        }
        is Later.Continuation -> {
            callsInto(point.body, point.receivers, point.caller).fold(UNREACHABLE) { result, call ->
                val site = Later.Before(call.invocation.site, point.slot, boundReceivers = call.receivers)
                val resumed = collectWrites(futureEffect(call.invocation.after, site, fact), afterSite(site, fact))
                val outer = point.copy(body = call.invocation.site.owner, caller = null, receivers = call.receivers)
                result + collectWrites(resumed, fact[outer])
            }
        }
    }

    private fun afterSite(point: Later.Before, fact: FlowFacts<Later, WriteEffect>): WriteEffect =
        point.instruction.localSuccessors().filter {
            point.instruction.allowsElement(it, point.input, bindingContext)
        }.fold(UNREACHABLE) { result, successor -> result + fact[point.copy(instruction = successor)] }

    private fun futureEffect(
        schedule: CallbackSchedule<Pseudocode>?,
        point: Later.Before,
        fact: FlowFacts<Later, WriteEffect>,
    ): WriteEffect = schedule.effect(
        invoke = { invocation ->
            val receivers = bindReceivers(
                site = point.instruction,
                literal = invocation.body.correspondingElement,
                receivers = point.boundReceivers,
            )
            val entry = Later.Before(
                instruction = invocation.body.enterInstruction,
                slot = point.slot,
                input = invocation.input,
                boundReceivers = receivers,
            )
            fact[entry]
        },
        then = ::collectWrites,
    )

    private fun collectWrites(first: WriteEffect, second: WriteEffect): WriteEffect =
        if (first.hasPass) WriteEffect(first.writes + second.writes, second.hasPass) else first

    private fun before(point: TargetRead, fact: FlowFacts<TargetRead, WriteEffect>): WriteEffect =
        point.instruction.previousInstructions.filter {
            it.owner == point.instruction.owner && it.allowsElement(point.instruction, point.input, bindingContext)
        }.fold(UNREACHABLE) { found, previous -> found + fact[point.copy(instruction = previous)] }

    private fun callEffect(
        schedule: CallbackSchedule<Pseudocode>?,
        point: TargetRead,
        fact: FlowFacts<TargetRead, WriteEffect>,
    ): WriteEffect = schedule.effect(
        invoke = { invocation ->
            val receivers = bindReceivers(
                site = point.instruction,
                literal = invocation.body.correspondingElement,
                receivers = point.boundReceivers,
            )
            val exit = point.copy(
                instruction = invocation.body.exitInstruction,
                isRelative = true,
                input = invocation.input,
                boundReceivers = receivers,
                startsAfter = null,
                publicationCaller = null,
                hasDetachedPublication = false,
            )
            fact[exit]
        },
        then = WriteEffect::followedBy,
    )

    private fun writesSlot(site: Instruction, slot: CallbackSlot, receivers: RegistrationReceivers): Boolean =
        slotAt(site, receivers) == slot

    fun bindReceivers(site: Instruction, literal: KtElement, receivers: RegistrationReceivers): RegistrationReceivers {
        val call = (site as? CallInstruction)?.resolvedCall
        val saved = savedBlock(site)?.takeIf { it == literal }
        val receiver = call?.extensionReceiver?.scopeLiteral(bindingContext)?.registrationScope()
        val owner = receivers[receiver]?.owner ?: receiver
        return if (saved != null && owner != null && scope(owner).constructor != null) {
            receivers + (saved to RegistrationReceiver(owner, site))
        } else {
            receivers
        }
    }

    private fun savedBlock(site: Instruction): KtFunctionLiteral? =
        (site as? CallInstruction)?.run { resolvedCall.savedReceiverBlock(bindingContext) }

    private fun WriteValueInstruction.writeTarget(): KtExpression? =
        (element as? KtBinaryExpression)?.takeIf { it.operationToken == KtTokens.EQ }?.left

    private fun scope(owner: KtFunctionLiteral): Scope = scopes.getOrPut(owner) { Scope(owner.freshConstructor()) }

    private fun CallbackSlot.resolve(receivers: RegistrationReceivers): CallbackSlot? {
        val boundOwner = receivers[owner]?.owner ?: owner
        return copy(owner = boundOwner).takeIf { scope(boundOwner).constructor != null }
    }

    private fun propertyReceiver(expression: KtExpression?, isRead: Boolean): CallbackSlot? {
        val value = KtPsiUtil.deparenthesize(expression)
        val selector = if (value is KtQualifiedExpression) value.selectorExpression else value
        val access = (selector as? KtNameReferenceExpression)?.propertyAccess(bindingContext)
        val property = (access?.resultingDescriptor as? PropertyDescriptor)?.takeIf {
            it.isOrdinarySetter() && (!isRead || it.getter?.isDefault == true)
        }
        val owner = access?.dispatchReceiver?.scopeLiteral(bindingContext)?.registrationScope()
        return if (owner != null && property != null) CallbackSlot(owner, property.original) else null
    }

    private fun KtFunctionLiteral.registrationScope(): KtFunctionLiteral = registrationScope(bindingContext)

    private fun KtFunctionLiteral.freshConstructor(): ResolvedCall<*>? {
        val descriptor = bindingContext[BindingContext.FUNCTION, this] ?: return null
        val source = descriptor.scopeReceiver(bindingContext)
        val call = source?.valueCall()?.getResolvedCall(bindingContext)
        val constructor = call?.resultingDescriptor as? ClassConstructorDescriptor
        return call.takeIf { constructor?.isLocalConstruction(bindingContext) == true && !exposesReceiver(emptySet()) }
    }

    private fun KtFunctionLiteral.exposesReceiver(visited: Set<KtFunctionLiteral>): Boolean = when {
        this in visited -> false
        this !in localBodies || visited.size >= MAX_ALIAS_STEPS -> true
        else -> bodyExposesReceiver(visited + this)
    }

    private fun KtFunctionLiteral.bodyExposesReceiver(seen: Set<KtFunctionLiteral>): Boolean {
        val resolvedCalls = bodyExpression?.collectDescendantsOfType<KtCallExpression>().orEmpty()
            .mapNotNull { it.getResolvedCall(bindingContext) }
        val isLeakedByCall = resolvedCalls.any { call ->
            val dispatch = call.dispatchReceiver?.scopeLiteral(bindingContext)?.registrationScope()
            val extension = call.extensionReceiver?.scopeLiteral(bindingContext)?.registrationScope()
            dispatch == this || call.invokesCapturedInitializer(this) ||
                extension == this && call.exposesScopeReceiver(seen)
        }
        val isLeakedByThis = bodyExpression?.collectDescendantsOfType<KtThisExpression>().orEmpty().any { value ->
            val target = bindingContext[BindingContext.THIS_REFERENCE_TARGET, value.instanceReference]
            val owner = target?.run { DescriptorToSourceUtils.descriptorToDeclaration(containingDeclaration) }
            (owner as? KtFunctionLiteral)?.registrationScope() == this && !value.isQualifiedReceiver()
        }
        return isLeakedByCall || isLeakedByThis ||
            bodyExpression?.collectDescendantsOfType<KtNameReferenceExpression>().orEmpty().any { read ->
                read.customGetterReceiver() == this
            }
    }

    private fun KtNameReferenceExpression.customGetterReceiver(): KtFunctionLiteral? {
        val access = propertyAccess(bindingContext) ?: return null
        val getter = (access.resultingDescriptor as? PropertyDescriptor)?.getter
        return if (getter?.isDefault == false && !isSetterOnly()) {
            access.dispatchReceiver?.scopeLiteral(bindingContext)?.registrationScope()
        } else {
            null
        }
    }

    private fun KtNameReferenceExpression.isSetterOnly(): Boolean {
        val property = generateSequence<KtExpression>(this, KtExpression::outerValueWrapper).lastOrNull()
        val assignment = property?.parent as? KtBinaryExpression
        return assignment?.operationToken == KtTokens.EQ && assignment.left == property
    }

    private fun ResolvedCall<*>.invokesCapturedInitializer(owner: KtFunctionLiteral): Boolean {
        val scopeBlocks = if (callbackName in EXACT_SCOPE_CALLS) callbackArguments(bindingContext) else emptyList()
        val invoked = listOfNotNull(functionValue()) + scopeBlocks
        return invoked.any { it.capturesInitializerOf(owner) }
    }

    private fun KtExpression.capturesInitializerOf(owner: KtFunctionLiteral): Boolean =
        generateSequence(KtPsiUtil.deparenthesize(this)) { value ->
            KtPsiUtil.deparenthesize(value.stableInitializer(bindingContext))
        }.take(MAX_ALIAS_STEPS).any { value ->
            val selector = (value as? KtQualifiedExpression)?.selectorExpression ?: value
            val reference = selector as? KtNameReferenceExpression
            val access = reference?.propertyAccess(bindingContext)
            val property = access?.resultingDescriptor as? PropertyDescriptor
            val receiver = access?.dispatchReceiver?.scopeLiteral(bindingContext)?.registrationScope()
            val initializer = reference?.stableOrigin(bindingContext)
            property?.isVar == false && receiver == owner &&
                (initializer !is KtLambdaExpression || initializer.capturesPropertyReceiver())
        }

    private fun KtLambdaExpression.capturesPropertyReceiver(): Boolean =
        usesReceiver(bindingContext) || collectDescendantsOfType<KtNameReferenceExpression>().any {
            it.propertyAccess(bindingContext)?.dispatchReceiver is ImplicitReceiver
        }

    private fun ResolvedCall<*>.exposesScopeReceiver(visited: Set<KtFunctionLiteral>): Boolean {
        if (callbackName !in IMPLICIT_RECEIVER_SCOPES) return true
        val block = KtPsiUtil.deparenthesize(argumentAt(0)?.stableOrigin(bindingContext)) as? KtLambdaExpression
        return block == null || block.functionLiteral.exposesReceiver(visited)
    }
}

internal tailrec fun KtFunctionLiteral.registrationScope(context: BindingContext): KtFunctionLiteral {
    val argument = (parent as? KtLambdaExpression)?.argumentCall()
    val call = argument?.run { first.getResolvedCall(context) }
    val outer = call?.takeIf { it.callbackName in IMPLICIT_RECEIVER_SCOPES }
        ?.run { extensionReceiver?.scopeLiteral(context) }
    return if (outer == null || outer == this) this else outer.registrationScope(context)
}

private fun KtExpression.isQualifiedReceiver(): Boolean = (parent as? KtQualifiedExpression)?.receiverExpression == this

internal fun Instruction.localSuccessors(): List<Instruction> = nextInstructions.filter { it.owner == owner }

private fun PropertyDescriptor.isOrdinarySetter(): Boolean = modality == Modality.FINAL && setter?.isDefault == true

// A constructor with opaque initialization could have published its receiver before the scope call.
private fun ClassConstructorDescriptor.isLocalConstruction(bindingContext: BindingContext): Boolean {
    val declaration = DescriptorToSourceUtils.descriptorToDeclaration(constructedClass) as? KtClass ?: return false
    val hasCustomInitializer = declaration.declarations.any { member ->
        member is KtAnonymousInitializer || (member as? KtProperty)?.run {
            val delegate = delegateExpression
            val hasOpaqueDelegate = delegate != null &&
                (standardLazyDelegate(bindingContext) == null || delegate.usesReceiver(bindingContext))
            val value = KtPsiUtil.deparenthesize(initializer)
            hasOpaqueDelegate || value != null && value !is KtLambdaExpression && value.usesReceiver(bindingContext)
        } == true
    }
    val isPlainClass = declaration.superTypeListEntries.isEmpty() && !hasCustomInitializer
    return isPrimary && constructedClass.modality == Modality.FINAL && isPlainClass
}

private fun KtExpression.usesReceiver(bindingContext: BindingContext): Boolean {
    val hasThis = this is KtThisExpression || collectDescendantsOfType<KtThisExpression>().isNotEmpty()
    val hasReceiverCall = (listOf(this) + collectDescendantsOfType<KtCallExpression>()).any {
        it.getResolvedCall(bindingContext)?.dispatchReceiver is ImplicitReceiver
    }
    return hasThis || hasReceiverCall
}

internal fun ReceiverValue.scopeLiteral(bindingContext: BindingContext): KtFunctionLiteral? = when (this) {
    is ImplicitReceiver -> {
        DescriptorToSourceUtils.descriptorToDeclaration(declarationDescriptor) as? KtFunctionLiteral
    }
    is ExpressionReceiver -> {
        val reference = (expression as? KtThisExpression)?.instanceReference
        val target = reference?.let { bindingContext[BindingContext.THIS_REFERENCE_TARGET, it] }
        target?.run { DescriptorToSourceUtils.descriptorToDeclaration(containingDeclaration) } as? KtFunctionLiteral
    }
    else -> {
        null
    }
}
