package me.haroldmartin.detektrules

import org.jetbrains.kotlin.cfg.pseudocode.Pseudocode
import org.jetbrains.kotlin.cfg.pseudocode.PseudocodeUtil
import org.jetbrains.kotlin.cfg.pseudocode.instructions.Instruction
import org.jetbrains.kotlin.cfg.pseudocode.instructions.KtElementInstruction
import org.jetbrains.kotlin.cfg.pseudocode.instructions.eval.CallInstruction
import org.jetbrains.kotlin.cfg.pseudocode.instructions.jumps.ConditionalJumpInstruction
import org.jetbrains.kotlin.cfg.pseudocode.instructions.special.InlinedLocalFunctionDeclarationInstruction
import org.jetbrains.kotlin.cfg.pseudocode.instructions.special.LocalFunctionDeclarationInstruction
import org.jetbrains.kotlin.cfg.pseudocode.instructions.special.MarkInstruction
import org.jetbrains.kotlin.cfg.pseudocode.instructions.special.SubroutineEnterInstruction
import org.jetbrains.kotlin.config.LanguageVersionSettings
import org.jetbrains.kotlin.contracts.description.EventOccurrencesRange
import org.jetbrains.kotlin.descriptors.CallableDescriptor
import org.jetbrains.kotlin.descriptors.EffectiveVisibility
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.descriptors.PropertyDescriptor
import org.jetbrains.kotlin.descriptors.VariableDescriptor
import org.jetbrains.kotlin.descriptors.effectiveVisibility
import org.jetbrains.kotlin.psi.KtAnonymousInitializer
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtDeclaration
import org.jetbrains.kotlin.psi.KtDeclarationWithBody
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtFunctionLiteral
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtSafeQualifiedExpression
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.psi.psiUtil.isAncestor
import org.jetbrains.kotlin.psi.psiUtil.parents
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.DescriptorToSourceUtils
import org.jetbrains.kotlin.resolve.calls.model.ResolvedCall
import org.jetbrains.kotlin.resolve.calls.util.getResolvedCall
import org.jetbrains.kotlin.resolve.descriptorUtil.overriddenTreeAsSequence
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

    @Suppress("AvoidMutableCollections")
    private val savedCalls = IdentityHashMap<KtFile, Map<KtFunctionLiteral, List<KtCallExpression>>>()

    @Suppress("AvoidMutableCollections")
    private val propertyReferences = IdentityHashMap<KtFile, Map<CallableDescriptor, List<KtNameReferenceExpression>>>()

    @Suppress("AvoidMutableCollections")
    private val openSavedBlocks = IdentityHashMap<KtFunctionLiteral, Boolean>()

    fun reachingWrites(reference: KtNameReferenceExpression, variable: VariableDescriptor): Set<KtExpression> =
        referenceWrites.getOrPut(reference) {
            bodyFor(reference)?.reachingWrites(reference, variable.original).orEmpty()
        }

    fun collectionContents(query: CollectionQuery): CollectionContents? = bodyFor(query.use)?.collectionContents(query)

    fun registrationRead(read: KtNameReferenceExpression, invocation: KtCallExpression? = null): RegistrationRead? {
        val access = read.propertyAccess(context)
        val property = access?.resultingDescriptor as? PropertyDescriptor
        val receiver = access?.dispatchReceiver?.scopeLiteral(context) ?: return null
        return when {
            property?.isVar != true -> null
            invocation != null -> bodyFor(invocation)?.registrationRead(read, invocation)
            else -> ordinaryRegistrationRead(read, receiver)
        }
    }

    private fun ordinaryRegistrationRead(
        read: KtNameReferenceExpression,
        receiver: KtFunctionLiteral,
    ): RegistrationRead? {
        val owner = receiver.registrationScope(context)
        val isSaved = (owner.parent as? KtLambdaExpression)?.argumentCall() == null
        val saved = owner.takeIf { isSaved }?.let { savedRegistrationRead(read, it) }
        return saved ?: bodyFor(read)?.registrationRead(read)
    }

    private fun savedRegistrationRead(read: KtNameReferenceExpression, receiver: KtFunctionLiteral): RegistrationRead? {
        val calls = savedCalls.getOrPut(read.containingKtFile) {
            read.containingKtFile.collectDescendantsOfType<KtCallExpression>().mapNotNull { call ->
                call.getResolvedCall(context)?.savedReceiverBlock(context)?.let { it to call }
            }.groupBy({ it.first }, { it.second })
        }[receiver].orEmpty()
        val values = calls.take(MAX_REGISTRATION_RECEIVER_CONTEXTS)
            .mapNotNull { bodyFor(it)?.registrationRead(read, it) }
        return values.takeIf { it.isNotEmpty() }?.let { reads ->
            RegistrationRead(
                values = reads.flatMap { it.values }.toSet(),
                hasUnknown = reads.size != calls.size || reads.any { it.hasUnknown } || isOpen(receiver, calls),
            )
        }
    }

    // A saved block is closed only when no code outside these runs can reach it: its property, followed through
    // every alias, is a plain val private to this file, and each reference is a run here or another such alias.
    private fun isOpen(receiver: KtFunctionLiteral, calls: List<KtCallExpression>): Boolean =
        openSavedBlocks.getOrPut(receiver) {
            val runs = calls.mapNotNull { call ->
                call.getResolvedCall(context)?.argumentAt(0)?.let { KtPsiUtil.deparenthesize(it) }
            }.toSet()
            receiver.owningProperty()?.let { reachesOutside(it, runs) } != false
        }

    // Walk the aliases of one saved block. Revisiting a val in a cycle adds no new reference.
    @Suppress("AvoidMutableCollections")
    private fun reachesOutside(owner: KtProperty, runs: Set<KtExpression>): Boolean {
        val visited = mutableSetOf<KtProperty>()
        val file = owner.containingKtFile
        val references = propertyReferences.getOrPut(file) { variableReferences(file) }
        val walk = DeepRecursiveFunction<KtProperty, Boolean> { property ->
            val descriptor = context[BindingContext.VARIABLE, property]
            when {
                !visited.add(property) -> {
                    false
                }
                descriptor == null || !property.isClosedAlias(descriptor) -> {
                    true
                }
                else -> {
                    references[descriptor.original].orEmpty().any { reference ->
                        val alias = reference.takeUnless { it in runs }?.aliasProperty()
                        reference !in runs && (alias == null || callRecursive(alias))
                    }
                }
            }
        }
        return walk(owner)
    }

    private fun variableReferences(file: KtFile): Map<CallableDescriptor, List<KtNameReferenceExpression>> =
        file.collectDescendantsOfType<KtNameReferenceExpression>()
            .mapNotNull { reference -> reference.referencedVariable(context)?.let { it.original to reference } }
            .groupBy({ it.first }, { it.second })

    fun evaluatesBefore(check: KtElement, use: KtElement, elvis: KtBinaryExpression): Boolean =
        bodyFor(check)?.evaluatesBefore(check, use, elvis) == true

    private fun bodyFor(element: KtElement): Body? = element.parents
        .takeWhile { (it as? KtClassOrObject)?.isLocal != false }
        .filterIsInstance<KtDeclaration>()
        .lastOrNull { it.hasPseudocodeFor(element) }
        ?.let { owner ->
            bodies.getOrPut(owner) {
                val root = PseudocodeUtil.generatePseudocode(owner, context, languageVersionSettings)
                Body(root, context, languageVersionSettings)
            }
        }

    private class Body(
        private val root: Pseudocode,
        private val context: BindingContext,
        languageVersionSettings: LanguageVersionSettings,
    ) {
        private val bodies = root.bodies(context, languageVersionSettings)
        private val instructions = bodies.flatMap { it.instructions }.filterIsInstance<KtElementInstruction>()
        private val byElement = instructions.groupBy { it.element }
        private val declarations = instructions.filterIsInstance<LocalFunctionDeclarationInstruction>()
            .groupBy { it.body }
        private val inlineEntries = instructions.filterIsInstance<InlinedLocalFunctionDeclarationInstruction>()
            .groupBy { it.body }
        private val namedCalls = instructions.filterIsInstance<CallInstruction>().mapNotNull { instruction ->
            instruction.resolvedCall.calledFunction()?.let { it to instruction }
        }.groupBy({ it.first }, { it.second })

        private val sourceSchedules = CallbackSchedules<KtFunction>()
        private val schedules = CallbackSchedules<Pseudocode>()
        private val analysis by lazy(LazyThreadSafetyMode.NONE) { resolveCalls() }

        // Start with only resolved declarations and literals. Unknown runtime targets permit a bypass, while a
        // local read with pending definitions contributes no path until a write can actually reach it.
        private tailrec fun resolveCalls(current: Analysis = Analysis(null)): Analysis {
            val sites = LocalCallbackSites(
                root = root,
                bodies = bodies,
                instructions = instructions,
                context = context,
                sourceSchedules = sourceSchedules,
                schedules = schedules,
                definitions = current::definitionsAt,
                hasUnknownDefinition = current::hasUnknownDefinition,
                collectionContents = current::collectionContents,
            )
            val previous = current.sites
            return if (previous?.calls == sites.calls && previous.escapes == sites.escapes) {
                current
            } else {
                resolveCalls(Analysis(sites))
            }
        }

        fun reachingWrites(reference: KtNameReferenceExpression, variable: CallableDescriptor): Set<KtExpression> =
            analysis.reachingWrites(reference, variable)

        fun collectionContents(query: CollectionQuery): CollectionContents? = analysis.collectionContents(query)

        fun registrationRead(read: KtNameReferenceExpression, invocation: KtCallExpression? = null): RegistrationRead? =
            analysis.registrationRead(read, invocation)

        private inner class Analysis(val sites: LocalCallbackSites?) {
            private val collections by lazy(LazyThreadSafetyMode.NONE) {
                LocalCollectionContents(
                    root = root,
                    sites = sites,
                    context = context,
                    byElement = byElement,
                    definitions = ::definitionsAt,
                )
            }

            private val summary by lazy(LazyThreadSafetyMode.NONE) {
                sites?.let { LocalReachingWrites(root, it, context) }
            }

            @Suppress("AvoidMutableCollections")
            private val definitions = IdentityHashMap<KtNameReferenceExpression, Collection<KtExpression>?>()

            @Suppress("AvoidMutableCollections")
            private val registrationReads = IdentityHashMap<KtNameReferenceExpression, RegistrationRead?>()

            fun registrationRead(
                read: KtNameReferenceExpression,
                invocation: KtCallExpression? = null,
            ): RegistrationRead? = if (invocation == null) {
                registrationReads.getOrPut(read) { sites?.run { registrations.targetReadAt(read) } }
            } else {
                sites?.run { registrations.targetReadAt(read, invocation) }
            }

            fun hasUnknownDefinition(read: KtNameReferenceExpression): Boolean =
                registrationRead(read)?.hasUnknown == true

            fun collectionContents(query: CollectionQuery): CollectionContents? = collections.contentsAt(query)

            fun reachingWrites(reference: KtNameReferenceExpression, variable: CallableDescriptor): Set<KtExpression> =
                summary?.before(byElement[reference].orEmpty(), variable).orEmpty()

            fun definitionsAt(read: KtNameReferenceExpression): Collection<KtExpression>? = definitions.getOrPut(read) {
                val variable = read.referencedVariable(context)
                val declaration = variable?.run { DescriptorToSourceUtils.descriptorToDeclaration(original) }
                val property = declaration as? KtProperty
                when {
                    variable == null || property?.isLocal != true -> {
                        registrationRead(read)?.values ?: read.modeledScopeInitializer()?.let(::listOf)
                    }
                    variable.isVar && property !in byElement -> {
                        null
                    }
                    variable.isVar -> {
                        reachingWrites(read, variable.original).mapNotNull { it.boundValue() }
                    }
                    else -> {
                        listOfNotNull(property.initializer)
                    }
                }
            }
        }

        private fun KtNameReferenceExpression.modeledScopeInitializer(): KtLambdaExpression? {
            val block = KtPsiUtil.deparenthesize(stableOrigin(this@Body.context)) as? KtLambdaExpression
            return block?.takeIf { value -> bodies.any { it.correspondingElement == value.functionLiteral } }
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
                val calls = analysis.sites?.run { entries[body] }.orEmpty()
                if (calls.isEmpty()) ordinaryEntry(body) else calls.flatMap { it.site.previousInstructions }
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

private fun Pseudocode.bodies(
    context: BindingContext,
    languageVersionSettings: LanguageVersionSettings,
): Set<Pseudocode> {
    val root = this
    return buildSet {
        val walk = DeepRecursiveFunction<Pseudocode, Unit> { body ->
            if (add(body)) {
                body.localDeclarations.forEach { callRecursive(it.body) }
                val savedBlocks = body.instructions.filterIsInstance<CallInstruction>()
                    .filter { it.resolvedCall.extensionReceiver?.scopeLiteral(context) != null }
                    .mapNotNull { it.resolvedCall.savedReceiverBlock(context) }
                    .distinct()
                for (block in savedBlocks) {
                    if (!body.correspondingElement.isAncestor(block, strict = false) &&
                        none { it.correspondingElement == block }
                    ) {
                        callRecursive(PseudocodeUtil.generatePseudocode(block, context, languageVersionSettings))
                    }
                }
            }
        }
        walk(root)
    }
}

internal fun ResolvedCall<*>.savedReceiverBlock(context: BindingContext): KtFunctionLiteral? {
    if (extensionReceiver == null || callbackName !in IMPLICIT_RECEIVER_SCOPES) return null
    val value = argumentAt(0)
    val block = KtPsiUtil.deparenthesize(value?.stableOrigin(context)) as? KtLambdaExpression
    return block?.functionLiteral
}

// The property this saved block initializes, through parentheses, labels and annotations.
private fun KtFunctionLiteral.owningProperty(): KtProperty? {
    val outer = generateSequence<KtExpression>(parent as? KtLambdaExpression) { it.wrappingExpression() }.lastOrNull()
    return (outer?.parent as? KtProperty)?.takeIf { it.initializer == outer }
}

// The property this reference initializes as an alias, through parentheses, labels, annotations and a qualifier.
private fun KtNameReferenceExpression.aliasProperty(): KtProperty? {
    val outer = generateSequence<KtExpression>(this) { current ->
        val qualified = current.parent as? KtQualifiedExpression
        qualified?.takeIf { it.selectorExpression == current } ?: current.wrappingExpression()
    }.lastOrNull()
    return (outer?.parent as? KtProperty)?.takeIf { it.initializer == outer }
}

private fun KtExpression.wrappingExpression(): KtExpression? =
    (parent as? KtExpression)?.takeIf { KtPsiUtil.deparenthesizeOnce(it) == this }

// A plain val that only this file can read.
private fun KtProperty.isClosedAlias(descriptor: VariableDescriptor): Boolean {
    val isPrivate = isLocal || descriptor is PropertyDescriptor &&
        descriptor.overriddenTreeAsSequence(useOriginal = false).filterIsInstance<PropertyDescriptor>()
            .all { it.effectiveVisibility() in CLOSED_ALIAS_VISIBILITIES }
    val isFinal = descriptor !is PropertyDescriptor || descriptor.modality == Modality.FINAL
    val isPlainVal = !isVar && getter == null && delegate == null
    return isPrivate && isFinal && isPlainVal
}

private val CLOSED_ALIAS_VISIBILITIES = setOf(
    EffectiveVisibility.PrivateInClass,
    EffectiveVisibility.PrivateInFile,
    EffectiveVisibility.Local,
)
