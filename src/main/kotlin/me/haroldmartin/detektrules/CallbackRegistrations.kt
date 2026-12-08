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

internal data class RegistrationRead(val values: Set<KtExpression>, val hasUnknown: Boolean)

internal data class RegistrationCopy(
    val destination: RegistrationStorage,
    val sources: Set<RegistrationStorage>,
    val isOverwrite: Boolean,
)

// Strong overwrites apply only to ordinary setters on a receiver kept private until the scope call returns.
@Suppress("TooManyFunctions")
internal class CallbackRegistrations(
    instructions: Collection<Instruction>,
    private val bindingContext: BindingContext,
    private val entries: Map<Pseudocode, List<LocalInvocation>>,
    private val escapes: Map<Pseudocode, List<Instruction>>,
    private val calls: Map<KtElementInstruction, CallbackSchedule<Pseudocode>>,
    private val earlierWrites: ((Map<Instruction, Set<KtExpression>>) -> EarlierCallbackWrites)? = null,
) {
    private data class Scope(val constructor: ResolvedCall<*>?)

    private val localBodies = instructions.map { it.owner.correspondingElement }.toSet()

    @Suppress("AvoidMutableCollections")
    private val scopes = mutableMapOf<KtFunctionLiteral, Scope>()
    private val writeReceivers = instructions.filterIsInstance<WriteValueInstruction>()
        .mapNotNull { site -> propertyReceiver(site.writeTarget(), isRead = false)?.let { site to it } }
        .toMap()
    private val writes = writeReceivers.filterValues { scope(it.owner).constructor != null }
    private val copies = if (writes.isEmpty()) {
        emptyMap()
    } else {
        instructions.mapNotNull { site ->
            storageWrite(site)?.let { site to it }
        }.toMap()
    }
    private val exposed = if (writes.isEmpty()) {
        emptyMap()
    } else {
        instructions.mapNotNull { site ->
            publishedBy(site).takeIf { it.isNotEmpty() }?.let { site to it }
        }.toMap()
    }
    private val overwritten = writes.values.groupingBy { it }
        .eachCount()
        .filterValues { it > 1 }
        .keys

    private data class Survival(val instruction: Instruction, val storage: RegistrationStorage)
    private data class TargetRead(
        val instruction: Instruction,
        val slot: CallbackSlot,
        val isRelative: Boolean = false,
        val input: CallbackInput? = null,
        val boundReceivers: Set<KtFunctionLiteral> = emptySet(),
        val startsAfter: Instruction? = null,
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
            val boundReceivers: Set<KtFunctionLiteral> = emptySet(),
        ) : Later

        data class Continuation(val body: Pseudocode, override val slot: CallbackSlot) : Later
    }

    private val future = LocalFlowWorklist<Later, WriteEffect>(UNREACHABLE, ::futureValues)

    @Suppress("AvoidMutableCollections")
    private val earlier = mutableMapOf<CallbackSlot, EarlierCallbackWrites>()
    private val reads = instructions.filterIsInstance<KtElementInstruction>().groupBy { it.element }

    fun slotAt(site: Instruction): CallbackSlot? = writes[site]
    fun copyAt(site: Instruction): RegistrationCopy? = copies[site]
    fun publishedAt(site: Instruction): Set<RegistrationStorage> = exposed[site].orEmpty()

    fun canPublish(site: Instruction): Boolean = slotAt(site)?.let { canPublishAfter(site, it) } != false

    fun canPublishAfter(site: Instruction, storage: RegistrationStorage): Boolean =
        storage is CallbackSlot && storage !in overwritten || follows(site, storage)

    private fun follows(site: Instruction, storage: RegistrationStorage): Boolean =
        visibility.resolve(site.localSuccessors().map { Survival(it, storage) }).any { it }

    fun publishesOnExit(site: Instruction, storage: RegistrationStorage, hasDetachedEntry: Boolean = true): Boolean {
        val exit = site as? SubroutineExitInstruction
        val slot = storage as? CallbackSlot
        val isOwningExit = site.owner.correspondingElement == slot?.owner
        val isDetachedExit = hasDetachedEntry && escapes[site.owner].orEmpty().isNotEmpty()
        return exit?.isError == false && slot != null && (isOwningExit || isDetachedExit)
    }

    private fun survives(point: Survival, fact: FlowFacts<Survival, Boolean>): Boolean {
        val (instruction, storage) = point
        val copy = copyAt(instruction)
        return when {
            storage in publishedAt(instruction) || publishesOnExit(instruction, storage) -> {
                true
            }
            instruction is SubroutineExitInstruction -> {
                !instruction.isError && entries[instruction.owner].orEmpty().any { invocation ->
                    invocation.site.localSuccessors().any { fact[point.copy(instruction = it)] }
                }
            }
            copy?.destination == storage && copy.isOverwrite && storage !in copy.sources -> {
                false
            }
            else -> {
                instruction.localSuccessors().any { next ->
                    fact[point.copy(instruction = next)] ||
                        copy?.takeIf { storage in it.sources }?.let { fact[Survival(next, it.destination)] } == true
                }
            }
        }
    }

    private fun storageWrite(site: Instruction): RegistrationCopy? = when (site) {
        is WriteValueInstruction -> {
            val variable = PseudocodeUtil.extractVariableDescriptorIfAny(site, bindingContext)
            val target = writes[site] ?: variable?.localStorage()
            val value = (site.element as? KtExpression)?.boundValue()
            target?.let { RegistrationCopy(it, sources(value), isOverwrite = true) }
        }
        is CallInstruction -> {
            val call = site.resolvedCall
            if (call.resultingDescriptor.isRetainingOperation) {
                storage(
                    call.expressionReceiver,
                )?.let { RegistrationCopy(it, retainedSources(call), isOverwrite = false) }
            } else {
                null
            }
        }
        else -> {
            null
        }
    }

    private fun publishedBy(site: Instruction): Set<RegistrationStorage> = when (site) {
        is WriteValueInstruction -> {
            val value = (site.element as? KtBinaryExpression)?.takeIf { it.operationToken == KtTokens.EQ }
            if (site !in writes && storage(value?.left) == null) sources(value?.right) else emptySet()
        }
        is ReturnValueInstruction -> {
            val body = site.owner
            if (entries[body].orEmpty().isEmpty() || escapes[body].orEmpty().isNotEmpty()) {
                sources(site.returnedValue.element as? KtExpression)
            } else {
                emptySet()
            }
        }
        is CallInstruction -> {
            callPublication(site.resolvedCall)
        }
        else -> {
            emptySet()
        }
    }

    private fun callPublication(call: ResolvedCall<*>): Set<RegistrationStorage> = when {
        call.resultingDescriptor.isRetainingOperation -> {
            if (storage(call.expressionReceiver) == null) retainedSources(call) else emptySet()
        }
        call.functionValue() != null -> {
            emptySet()
        }
        !call.callbackName.startsWith("kotlin.") && call.calledFunction()?.isLocal != true -> {
            retainedSources(call) + sources(call.expressionReceiver)
        }
        else -> {
            emptySet()
        }
    }

    private fun sources(expression: KtExpression?): Set<RegistrationStorage> = buildSet {
        val visit = DeepRecursiveFunction<KtExpression, Unit> { value ->
            val unwrapped = KtPsiUtil.deparenthesize(value) ?: value
            storage(unwrapped)?.let(::add)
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

    private fun retainedSources(call: ResolvedCall<*>): Set<RegistrationStorage> =
        call.arguments().flatMap(::sources).toSet()

    private fun storage(expression: KtExpression?): RegistrationStorage? {
        val value = KtPsiUtil.deparenthesize(expression)
        return slot(value, isRead = true)
            ?: (value as? KtNameReferenceExpression)?.referencedVariable(bindingContext)?.localStorage()
    }

    private fun VariableDescriptor.localStorage(): RegistrationStorage? {
        val declaration = DescriptorToSourceUtils.descriptorToDeclaration(original) as? KtProperty
        return LocalRegistration(original as? VariableDescriptor ?: this)
            .takeIf { declaration?.isLocal == true && type.canCarryCallback() }
    }

    fun targetReadAt(expression: KtNameReferenceExpression): RegistrationRead? {
        val storage = slot(expression, isRead = true) ?: return null
        val read = reads[expression].orEmpty()
        val directCall = (expression.parent as? KtCallExpression)?.takeIf { it.calleeExpression == expression }
        val sites = read.ifEmpty { directCall?.let(reads::get).orEmpty().filterIsInstance<CallInstruction>() }
        val points = sites.flatMap { instruction ->
            instruction.previousInstructions.filter { it.owner == instruction.owner }
                .map { TargetRead(it, storage) }
        }
        val effect = reaching.resolve(points).fold(UNREACHABLE, WriteEffect::plus)
        val active = if (effect.isReachable) {
            val earlier = earlier(storage)
            sites.flatMap { earlier?.activeBefore(it).orEmpty() }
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
                    callEffect((instruction as? KtElementInstruction)?.let(calls::get), point, fact)
                }
                preceding.followedBy(local)
            }
        }
    }

    private fun reachingEntry(point: TargetRead, fact: FlowFacts<TargetRead, WriteEffect>): WriteEffect {
        val body = point.instruction.owner
        val callers = entries[body].orEmpty()
        val sites = escapes[body].orEmpty()
        return when {
            point.startsAfter != null -> {
                UNREACHABLE
            }
            point.isRelative || callers.isEmpty() && sites.isEmpty() -> {
                PASS
            }
            else -> {
                val called = callers.fold(UNREACHABLE) { result, caller ->
                    val site = point.copy(instruction = caller.site, input = null)
                    result + before(site, fact).followedBy(callEffect(caller.before, site, fact))
                }
                called + detachedEntry(point, sites, fact)
            }
        }
    }

    private fun detachedEntry(
        point: TargetRead,
        sites: List<Instruction>,
        fact: FlowFacts<TargetRead, WriteEffect>,
    ): WriteEffect = sites.filter(::canPublish).fold(UNREACHABLE) { result, site ->
        val atPublication = point.copy(instruction = site, input = null)
        val available = before(atPublication, fact)
        if (!available.isReachable) {
            result
        } else {
            val isRetained = slotAt(site)?.owner == point.slot.owner &&
                site.owner.correspondingElement == point.slot.owner
            val seed = if (isRetained) {
                val suffix = fact[atPublication.copy(instruction = site.owner.exitInstruction, startsAfter = site)]
                fact[atPublication].followedBy(suffix)
            } else {
                available
            }
            result + seed + WriteEffect(laterWrites(site, point.slot, isRetained), false)
        }
    }

    private fun laterWrites(site: Instruction, slot: CallbackSlot, isRetained: Boolean): Set<KtExpression> {
        val earlier = earlier(slot)
        if (isRetained) {
            // The slot becomes externally callable when its owning scope returns.
            return earlier?.before(site.owner.exitInstruction).orEmpty()
        }
        val next = site.localSuccessors().map { Later.Before(it, slot) }
        val continuation = Later.Continuation(site.owner, slot)
        val facts = future.resolve(next + continuation)
        val withinBody = facts.dropLast(1).fold(UNREACHABLE, WriteEffect::plus)
        val later = collectWrites(withinBody, facts.lastOrNull() ?: UNREACHABLE)
        return later.writes + earlier?.before(site).orEmpty()
    }

    private fun earlier(slot: CallbackSlot): EarlierCallbackWrites? =
        if (escapeBodies.isEmpty() || earlierWrites == null ||
            writeReceivers.values.none { it.property == slot.property }
        ) {
            null
        } else {
            earlier.getOrPut(slot) {
                val mutations = escapeBodies.filterKeys(::canPublish).mapValues { (_, bodies) ->
                    future.resolve(bodies.map { Later.Before(it.enterInstruction, slot) })
                        .flatMap { it.writes }
                        .toSet()
                }.filterValues { it.isNotEmpty() }
                earlierWrites.invoke(mutations)
            }
        }

    private fun futureValues(point: Later, fact: FlowFacts<Later, WriteEffect>): WriteEffect = when (point) {
        is Later.Before -> {
            val instruction = point.instruction
            if (instruction is SubroutineExitInstruction) {
                if (instruction.isError) UNREACHABLE else PASS
            } else {
                val effects = futureEffect((instruction as? KtElementInstruction)?.let(calls::get), point, fact)
                val detached = escapeBodies[instruction].orEmpty()
                    .takeIf { canPublish(instruction) }
                    .orEmpty()
                    .flatMap { fact[Later.Before(it.enterInstruction, point.slot)].writes }
                val assignment = ((instruction as? WriteValueInstruction)?.element as? KtExpression)
                    .takeIf { writesSlot(instruction, point.slot, point.boundReceivers) }
                val next = collectWrites(effects, afterSite(point, fact))
                next.copy(writes = next.writes + listOfNotNull(assignment) + detached)
            }
        }
        is Later.Continuation -> {
            entries[point.body].orEmpty().fold(UNREACHABLE) { result, caller ->
                val site = Later.Before(caller.site, point.slot)
                val resumed = collectWrites(futureEffect(caller.after, site, fact), afterSite(site, fact))
                result + collectWrites(resumed, fact[point.copy(body = caller.site.owner)])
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
            val receiver = boundReceiver(
                site = point.instruction,
                body = invocation.body,
                slot = point.slot,
                bound = point.boundReceivers,
            )
            val entry = Later.Before(
                instruction = invocation.body.enterInstruction,
                slot = point.slot,
                input = invocation.input,
                boundReceivers = point.boundReceivers + listOfNotNull(receiver),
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
            val receiver = boundReceiver(
                site = point.instruction,
                body = invocation.body,
                slot = point.slot,
                bound = point.boundReceivers,
            )
            val exit = point.copy(
                instruction = invocation.body.exitInstruction,
                isRelative = true,
                input = invocation.input,
                boundReceivers = point.boundReceivers + listOfNotNull(receiver),
                startsAfter = null,
            )
            fact[exit]
        },
        then = WriteEffect::followedBy,
    )

    private fun writesSlot(site: Instruction, slot: CallbackSlot, bound: Set<KtFunctionLiteral>): Boolean {
        val target = writeReceivers[site]
        return writes[site] == slot || target?.property == slot.property && target.owner in bound
    }

    private fun boundReceiver(
        site: Instruction,
        body: Pseudocode,
        slot: CallbackSlot,
        bound: Set<KtFunctionLiteral>,
    ): KtFunctionLiteral? {
        val call = (site as? CallInstruction)?.resolvedCall ?: return null
        val receiver = call.extensionReceiver?.scopeLiteral(bindingContext)?.registrationScope()
        return (body.correspondingElement as? KtFunctionLiteral)?.takeIf {
            call.callbackName in IMPLICIT_RECEIVER_SCOPES && (receiver == slot.owner || receiver in bound)
        }
    }

    private fun WriteValueInstruction.writeTarget(): KtExpression? =
        (element as? KtBinaryExpression)?.takeIf { it.operationToken == KtTokens.EQ }?.left

    private fun scope(owner: KtFunctionLiteral): Scope = scopes.getOrPut(owner) { Scope(owner.freshConstructor()) }

    private fun slot(expression: KtExpression?, isRead: Boolean): CallbackSlot? =
        propertyReceiver(expression, isRead)?.takeIf { scope(it.owner).constructor != null }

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

    private tailrec fun KtFunctionLiteral.registrationScope(): KtFunctionLiteral {
        val argument = (parent as? KtLambdaExpression)?.argumentCall()
        val call = argument?.run { first.getResolvedCall(bindingContext) }
        val outer = call?.takeIf { it.callbackName in IMPLICIT_RECEIVER_SCOPES }
            ?.run { extensionReceiver?.scopeLiteral(bindingContext) }
        return if (outer == null || outer == this) this else outer.registrationScope()
    }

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
        return isLeakedByCall || isLeakedByThis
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
