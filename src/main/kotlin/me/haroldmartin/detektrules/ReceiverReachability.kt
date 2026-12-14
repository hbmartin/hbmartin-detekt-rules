package me.haroldmartin.detektrules

import org.jetbrains.kotlin.builtins.KotlinBuiltIns
import org.jetbrains.kotlin.descriptors.CallableDescriptor
import org.jetbrains.kotlin.descriptors.CallableMemberDescriptor
import org.jetbrains.kotlin.descriptors.ClassConstructorDescriptor
import org.jetbrains.kotlin.descriptors.ClassDescriptor
import org.jetbrains.kotlin.descriptors.DeclarationDescriptor
import org.jetbrains.kotlin.descriptors.DeclarationDescriptorWithVisibility
import org.jetbrains.kotlin.descriptors.DescriptorVisibilities
import org.jetbrains.kotlin.descriptors.FunctionDescriptor
import org.jetbrains.kotlin.descriptors.PropertyAccessorDescriptor
import org.jetbrains.kotlin.descriptors.PropertyDescriptor
import org.jetbrains.kotlin.descriptors.PropertyGetterDescriptor
import org.jetbrains.kotlin.descriptors.ReceiverParameterDescriptor
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.psi.KtAnonymousInitializer
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtCallableReferenceExpression
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtClassBody
import org.jetbrains.kotlin.psi.KtClassLiteralExpression
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtConstructorDelegationCall
import org.jetbrains.kotlin.psi.KtDeclaration
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtFunctionLiteral
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtObjectDeclaration
import org.jetbrains.kotlin.psi.KtObjectLiteralExpression
import org.jetbrains.kotlin.psi.KtOperationReferenceExpression
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPropertyAccessor
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtReferenceExpression
import org.jetbrains.kotlin.psi.KtSafeQualifiedExpression
import org.jetbrains.kotlin.psi.KtSecondaryConstructor
import org.jetbrains.kotlin.psi.KtSuperExpression
import org.jetbrains.kotlin.psi.KtSuperTypeCallEntry
import org.jetbrains.kotlin.psi.KtThisExpression
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.psi.psiUtil.getQualifiedExpressionForSelector
import org.jetbrains.kotlin.psi.psiUtil.isAncestor
import org.jetbrains.kotlin.psi.psiUtil.parents
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.DescriptorToSourceUtils
import org.jetbrains.kotlin.resolve.calls.model.ResolvedCall
import org.jetbrains.kotlin.resolve.calls.util.getResolvedCall
import org.jetbrains.kotlin.resolve.descriptorUtil.getAllSuperClassifiers
import org.jetbrains.kotlin.resolve.descriptorUtil.overriddenTreeAsSequence
import org.jetbrains.kotlin.resolve.scopes.receivers.ExpressionReceiver
import org.jetbrains.kotlin.resolve.scopes.receivers.ReceiverValue
import org.jetbrains.kotlin.resolve.scopes.receivers.SuperCallReceiverValue
import org.jetbrains.kotlin.types.error.ErrorUtils
import org.jetbrains.kotlin.types.expressions.DoubleColonLHS

@Suppress("TooManyFunctions")
internal class ReceiverReachability(private val context: BindingContext, private val uses: ReceiverValueUses) {
    @Suppress("AvoidMutableCollections")
    private val regions = mutableMapOf<KtElement, Region>()

    fun isDormant(element: KtElement, origin: KtExpression): Boolean {
        val enclosing = element.enclosingDeclarations()
        val intervening = enclosing.filterNot { it.isAncestor(origin, strict = false) }
        if (intervening.isEmpty()) return false
        val region = element.executionRegion()
        val current = origin.takeIf { it.isReachabilityDeclaration() }
        val executing = (origin.enclosingDeclarations() + listOfNotNull(current)).toSet()
        val reachable = regions.getOrPut(region) { buildRegion(region) }.reachableFrom(executing, origin)
        return intervening.any { it !in reachable }
    }

    // The receiver catalog is part of the graph: changing it also changes the cached resolution of `this` and
    // the downstream edges. Seed all compatible bodies with each discovered type that fits their receiver parameter
    // before rebuilding the graph.
    private tailrec fun buildRegion(root: KtElement, callerTypes: Set<ClassDescriptor> = emptySet()): Region {
        val region = Region(root, callerTypes)
        if (callerTypes.containsAll(region.additionalExtensionTypes)) return region
        return buildRegion(root, callerTypes + region.additionalExtensionTypes)
    }

    private data class UseSite(val target: ReachabilityFact, val prerequisites: Set<ReachabilityFact>)

    private enum class Access { READ, WRITE }

    private data class CallSite(
        val use: KtElement,
        val source: KtElement = use,
        val result: KtExpression? = null,
        val prerequisites: List<ReachabilityFact> = emptyList(),
        val isSuper: Boolean = false,
        val isResultDiscarded: Boolean = false,
    )

    private fun CallSite.requiring(needs: List<ReachabilityFact>): CallSite =
        if (needs.isEmpty()) this else copy(prerequisites = prerequisites + needs)

    private data class Invocation(
        val target: DeclarationDescriptor,
        val dispatch: ReceiverCandidate?,
        val extension: ReceiverCandidate?,
        val site: CallSite,
        val isNullExtension: Boolean = false,
    )

    private data class DelegateOperator(val descriptor: FunctionDescriptor, val receiver: ReceiverCandidate? = null)

    private sealed interface OwnerSlot {
        data class Return(val body: KtElement, val bindings: Set<ReachabilityActivation>) : OwnerSlot
        data class Field(val property: PropertyDescriptor) : OwnerSlot
    }

    private data class OwnerValue(val owner: ReceiverInstance, val slot: OwnerSlot) : ReachabilityFact

    private data class CallResult(
        val dispatch: ReceiverCandidate?,
        val extension: ReceiverCandidate?,
        val site: CallSite,
    )

    private data class FieldRead(val receiver: ReceiverInstance, val site: CallSite)

    @Suppress("TooManyFunctions", "AvoidMutableCollections", "LargeClass")
    private inner class Region(
        private val root: KtElement,
        callerExtensionTypes: Set<ClassDescriptor>,
    ) {
        val additionalExtensionTypes = mutableSetOf<ClassDescriptor>()
        private val elements = listOf(root) + root.collectDescendantsOfType<KtElement>()
        private val safeCalls = elements.filterIsInstance<KtSafeQualifiedExpression>().toSet()
        private val declarations = elements.filter { it.isReachabilityDeclaration() }.toSet()
        private val byDescriptor = declarations.filterIsInstance<KtDeclaration>().mapNotNull { declaration ->
            declaration.descriptor()?.let { it to declaration }
        }.toMap()

        private val extensionParameters = byDescriptor.mapNotNull { (descriptor, body) ->
            (descriptor as? CallableDescriptor)?.extensionReceiverParameter?.let { body to it }
        }.toMap()

        // An anonymous function has no name for an unresolved reference to match.
        private val byName = byDescriptor.values.filterIsInstance<KtNamedDeclaration>().mapNotNull { declaration ->
            declaration.name?.let { it to declaration }
        }.groupBy({ it.first }, { it.second })
        private val externalMembers = declarations.filterIsInstance<KtDeclaration>()
            .filter { it !is KtSecondaryConstructor && it.isCallableFromOutside() }
            .groupBy { it.classBodyOwner()?.descriptor() }
        private val referenceTerminals = elements.filterIsInstance<KtCallableReferenceExpression>()
            .filter { context[BindingContext.REFERENCE_TARGET, it.callableReference] is FunctionDescriptor }
            .associateWith { uses.referenceUseSites(it).toList() }
        private val referenceResults = referenceTerminals.flatMap { (reference, terminals) ->
            terminals.mapNotNull { terminal -> referenceResult(reference, terminal) }
        }.distinct()
        private val receiverDispatch = ReceiverDispatch(
            context = context,
            byDescriptor = byDescriptor,
            region = root,
            elements = elements,
            referenceResults = referenceResults,
            callerExtensionTypes = callerExtensionTypes,
        )
        private val prerequisites = mutableMapOf<KtElement, List<ReachabilityFact>>()
        private val invocationPaths = mutableMapOf<KtCallExpression, List<List<ReachabilityFact>>>()
        private val providedDelegates = mutableMapOf<KtProperty, List<KtExpression?>>()
        private val reflection = ReflectiveConstruction(context, uses)
        private val reachable = mutableMapOf<Set<ReachabilityFact>, Set<KtElement>>()
        private val escapingMembers = mutableMapOf<ClassDescriptor, List<KtDeclaration>>()

        // The local types whose escape exposes each member body to outside callers.
        private val exposingTypes: Map<KtElement, List<ClassDescriptor>> = byDescriptor.keys
            .filterIsInstance<ClassDescriptor>()
            .flatMap { type -> ownerMembers(type).map { member -> member to type } }
            .groupBy({ it.first }, { it.second })
        private val ownerValues = OwnerValues(
            declarations = declarations,
            byDescriptor = byDescriptor,
            receiverDispatch = receiverDispatch,
            guards = ::guards,
            escapeEvidence = ::ownerEscapeEvidence,
            escapedCallers = ::escapedCallers,
        )
        private val delegatedMembers = elements.filterIsInstance<KtProperty>().filter { property ->
            property.hasDelegate() && property.classBodyOwner()?.isLocalOwner() == true &&
                !property.hasModifier(KtTokens.PRIVATE_KEYWORD)
        }.groupBy { it.classBodyOwner()?.descriptor() }
        private val sites = buildSet {
            safeCalls.forEach { expression ->
                val needs = guards(expression)
                val receiver = expression.receiverExpression
                val origin = KtPsiUtil.safeDeparenthesize(receiver.stableOrigin(context))
                val paths = if ((origin as? KtThisExpression)?.receiverOwner(context) is ClassDescriptor) {
                    // Class `this` is non-null even when the analysis starts in the middle of a member.
                    listOf(emptyList())
                } else {
                    receiverDispatch.resolve(receiver).nonNullPaths
                }
                val alternatives = if (paths.any { it.isEmpty() }) listOf(emptyList()) else paths.distinct()
                alternatives.forEach { path ->
                    add(UseSite(SafeSelector(expression), (needs + path).toSet()))
                }
            }
            elements.forEach { element -> addAll(evidenceAt(element)) }
            addAll(escapedDelegateEvidence())
            addAll(ownerValues.derivedEvidence())
        }

        private val ready = sites.filter { it.prerequisites.isEmpty() }.map { it.target }
        private val dependents = sites.flatMap { site -> site.prerequisites.map { it to site } }
            .groupBy({ it.first }, { it.second })

        private val receiverBindings = dependents.keys.filterIsInstance<ReachabilityActivation>()
            .filter { it.hasReceiverBinding }
            .groupBy { it.declaration to it.isExtension }

        fun reachableFrom(executing: Set<KtElement>, origin: KtExpression): Set<KtElement> {
            val selectors = if (safeCalls.isEmpty()) emptyList() else safeSelectors(origin)
            val initial = buildSet<ReachabilityFact> {
                addAll(selectors)
                executing.mapTo(this, ::ReachabilityActivation)
            }
            return reachable.getOrPut(initial) {
                val traversal = Traversal(ready + selectors)
                // A caller can bind an inner body after an outer body's receiver is supplied.
                executing.sortedByDescending { it.textLength }.forEach(traversal::enter)
                traversal.reachedDeclarations()
            }
        }

        private inner class Traversal(initial: Collection<ReachabilityFact>) {
            private val pending = ArrayDeque(initial)
            private val remaining = mutableMapOf<UseSite, Int>()
            private val active = mutableSetOf<ReachabilityFact>()

            // The bodies that have a receiver from a call outside them, with whether it is the extension receiver.
            private val callerBound = initial.mapNotNullTo(mutableSetOf()) { it.boundBody() }

            init {
                drain()
            }

            private fun drain() {
                while (pending.isNotEmpty()) {
                    val fact = pending.removeFirst()
                    if (!active.add(fact)) continue
                    // Each site needs every prerequisite. Any live site can supply the target fact.
                    dependents[fact].orEmpty().forEach { site ->
                        val count = remaining.getOrPut(site) { site.prerequisites.size } - 1
                        remaining[site] = count
                        if (count == 0) supply(site)
                    }
                }
            }

            // A call that a body makes while it runs binds another invocation of it, not the one making the call.
            private fun supply(site: UseSite) {
                pending.addLast(site.target)
                val bound = site.target.boundBody()
                if (bound != null && ReachabilityActivation(bound.first) !in site.prerequisites) callerBound.add(bound)
            }

            // A body that is already executing runs on a receiver that its caller chose. Only what is reachable
            // before the body is assumed to run can show who that caller is. Without one, the receiver can be any.
            fun enter(body: KtElement) {
                val dispatch = body to false
                val extension = body to true
                val hasDispatchCaller = dispatch in callerBound
                val hasExtensionCaller = extension in callerBound
                pending.add(ReachabilityActivation(body))
                if (!hasDispatchCaller) pending.addAll(receiverBindings[dispatch].orEmpty())
                if (!hasExtensionCaller) {
                    pending.addAll(receiverBindings[extension].orEmpty())
                    pending.addAll(extensionBindings(body, instance = null, isNull = null))
                }
                drain()
            }

            fun reachedDeclarations(): Set<KtElement> = active.filterIsInstance<ReachabilityActivation>()
                .filter { it.receiver == null }
                .mapTo(mutableSetOf()) { it.declaration }
        }

        // The body that a fact supplies a receiver to, with whether it is the extension receiver.
        private fun ReachabilityFact.boundBody(): Pair<KtElement, Boolean>? = when (this) {
            is ReachabilityActivation -> (declaration to isExtension).takeIf { hasReceiverBinding }
            is ExtensionReceiverValue -> body to true
            else -> null
        }

        private fun evidenceAt(element: KtElement): List<UseSite> = when (element) {
            is KtCallableReferenceExpression -> {
                referenceEvidence(element)
            }
            is KtClassLiteralExpression -> {
                reflectiveEvidence(element)
            }
            is KtFunctionLiteral, is KtNamedFunction -> {
                val function = element as? KtFunction
                if (function != null && (function as? KtNamedFunction)?.name == null) {
                    uses.functionUseSites(function).flatMap { use ->
                        callbackPaths(use).asSequence().map { path ->
                            siteFor(function, use ?: function, prerequisites = path)
                        }
                    }.toList()
                } else {
                    unresolvedDeclaration(element)
                }
            }
            is KtObjectLiteralExpression -> {
                val owner = (element.objectDeclaration.descriptor() as? ClassDescriptor)
                    ?.let { receiverDispatch.instance(it, element) }
                val construction = execute(element.objectDeclaration, CallSite(element), dispatch = owner)
                construction + ownerValues.valueEvidence(owner, CallSite(element, result = element))
            }
            is KtThisExpression -> {
                thisEvidence(element)
            }
            else -> {
                unresolvedDeclaration(element) + callEvidence(element) + accessorEvidence(element)
            }
        }

        private fun callEvidence(element: KtElement): List<UseSite> {
            if (element is KtNameReferenceExpression && element.referencedVariable(context) is PropertyDescriptor) {
                return emptyList()
            }
            val site = CallSite(element, result = (element as? KtCallExpression)?.callValue())
            val conventions = element.conventionCallsAt(context)
            return if (conventions == null) {
                val calls = element.resolvedCallsAt(context).filterNot { ErrorUtils.isError(it.resultingDescriptor) }
                if (calls.isEmpty()) unresolvedReference(element) else calls.flatMap { resolvedEvidence(it, site) }
            } else {
                conventionSites(element, conventions, site)
            }
        }

        private fun conventionSites(
            element: KtElement,
            conventions: List<ConventionCall>,
            site: CallSite,
        ): List<UseSite> {
            val unresolved = unresolvedReference(element).takeIf { conventions.all { call -> call.resolved == null } }
            return conventions.flatMap { convention ->
                val call = convention.resolved
                when {
                    call == null -> conventionEvidence(site, convention.names)
                    element is KtProperty -> providerEvidence(element, call, site)
                    else -> resolvedEvidence(call, site)
                }
            } + unresolved.orEmpty()
        }

        private fun providerEvidence(property: KtProperty, call: ResolvedCall<*>, site: CallSite): List<UseSite> {
            val declaringClass = property.classBodyOwner()?.descriptor()
            val owners = declaringClass?.takeIf { property.receiverTypeReference == null }?.let {
                receiverDispatch.contextualReceivers(it, property)
            }.orEmpty()
            return if (owners.isEmpty()) {
                resolvedEvidence(call, site)
            } else {
                owners.flatMap { owner ->
                    val bound = site.copy(prerequisites = site.prerequisites + owner.prerequisites)
                    delegatedAccessorEvidence(delegate = call, owner = owner, site = bound, property = null)
                }
            }
        }

        private fun accessorEvidence(element: KtElement): List<UseSite> {
            val name = (element as? KtNameReferenceExpression)?.takeUnless {
                (it.parent as? KtCallableReferenceExpression)?.callableReference == it
            } ?: return emptyList()
            return name.propertyAccess(context)?.let { propertyAccessEvidence(name, it) }.orEmpty()
        }

        private fun propertyAccessEvidence(name: KtNameReferenceExpression, call: ResolvedCall<*>): List<UseSite> {
            val property = call.resultingDescriptor as? PropertyDescriptor ?: return emptyList()
            val dispatch = receiverDispatch.resolve(call.dispatchReceiver, name, call).withoutNull()
            val extension = receiverDispatch.resolveExtension(call, name)
            return if (dispatch.isImpossible || extension.isImpossible) {
                emptyList()
            } else {
                propertyEvidence(
                    property = property,
                    accesses = name.usedAccessors(Access.READ, Access.WRITE, context),
                    dispatch = dispatch,
                    extension = extension,
                    site = CallSite(
                        name,
                        result = name.getQualifiedExpressionForSelector() ?: name,
                        isSuper = call.dispatchReceiver.isSuperReceiver(),
                    ),
                )
            }
        }

        private fun propertyEvidence(
            property: PropertyDescriptor,
            accesses: List<Access>,
            dispatch: ReceiverResolution,
            extension: ReceiverResolution,
            site: CallSite,
        ): List<UseSite> = invocations(
            target = property,
            dispatch = dispatch,
            extension = extension,
            site = site,
        ).flatMap { invocation ->
            val implementation = invocation.target as? PropertyDescriptor
            val accessors = accesses.mapNotNull { access ->
                if (access == Access.READ) implementation?.getter else implementation?.setter
            }
            accessors.flatMap { accessor ->
                ownerValues.recordRead(
                    accessor = accessor,
                    dispatch = invocation.dispatch,
                    extension = invocation.extension,
                    site = invocation.site,
                )
                accessorEvidence(
                    accessor = accessor,
                    dispatch = invocation.dispatch,
                    extension = invocation.extension,
                    site = invocation.site,
                    isNullExtension = invocation.isNullExtension,
                )
            }
        }

        private fun accessorEvidence(
            accessor: PropertyAccessorDescriptor,
            dispatch: ReceiverCandidate?,
            extension: ReceiverCandidate?,
            site: CallSite,
            isNullExtension: Boolean,
        ): List<UseSite> {
            val convention = accessor.delegateConvention(context)
            val delegate = convention?.resolved
            val body = byDescriptor[accessor.original]
            val property = accessor.correspondingProperty
            return when {
                delegate != null -> {
                    val declaration = DescriptorToSourceUtils.descriptorToDeclaration(property.original) as? KtProperty
                    delegatedAccessorEvidence(
                        delegate = delegate,
                        owner = extension ?: dispatch,
                        site = site,
                        property = declaration,
                    )
                }
                convention != null -> {
                    conventionEvidence(site, convention.names)
                }
                body != null -> {
                    execute(
                        body = body,
                        site = site,
                        dispatch = dispatch?.instance,
                        extension = extension?.instance,
                        isNullExtension = isNullExtension,
                    )
                }
                property.isInRegion() || property.matchesOrOverrides(PASSIVE_OWNER_PROPERTIES) -> {
                    emptyList()
                }
                extension != null || accessor.runsAccessorCode() -> {
                    listOfNotNull(dispatch, extension).flatMap {
                        ownerEscapeEvidence(it.instance, site)
                    }
                }
                else -> {
                    emptyList()
                }
            }
        }

        private fun delegatedAccessorEvidence(
            delegate: ResolvedCall<*>,
            owner: ReceiverCandidate?,
            site: CallSite,
            property: KtProperty?,
        ): List<UseSite> {
            val operator = delegate.resultingDescriptor as? FunctionDescriptor
                ?: return resolvedEvidence(delegate, site)
            val provider = property?.delegateProvider(context)
            return if (property == null || provider == null) {
                delegateOperationEvidence(
                    delegate = delegate,
                    owner = owner,
                    site = site,
                    source = property?.delegateExpression,
                    operation = DelegateOperator(operator),
                )
            } else {
                providedDelegates.getOrPut(property) { property.providedDelegateOrigins(provider, context) }
                    .flatMap { source ->
                        providedAccessorEvidence(
                            delegate = delegate,
                            owner = owner,
                            site = site,
                            operator = operator,
                            source = source,
                        )
                    }
                    .distinct()
            }
        }

        private fun providedAccessorEvidence(
            delegate: ResolvedCall<*>,
            owner: ReceiverCandidate?,
            site: CallSite,
            operator: FunctionDescriptor,
            source: KtExpression?,
        ): List<UseSite> {
            val receiver = source?.takeIf { operator.dispatchReceiverParameter != null }?.let(::delegateReceiver)
            val implementations = receiver?.let { receiverDispatch.implementations(operator, it.type) }.orEmpty()
            return implementations.filterIsInstance<FunctionDescriptor>()
                .ifEmpty { listOf(operator) }
                .flatMap { implementation ->
                    delegateOperationEvidence(
                        delegate = delegate,
                        owner = owner,
                        site = site,
                        source = source,
                        operation = DelegateOperator(implementation, receiver),
                    )
                }
        }

        private fun delegateReceiver(origin: KtExpression): ReceiverCandidate? {
            val type = if (origin is KtObjectLiteralExpression) {
                origin.objectDeclaration.descriptor() as? ClassDescriptor
            } else {
                val constructor = origin.valueCall()?.resolvedDescriptor(context) as? ClassConstructorDescriptor
                constructor?.run { constructedClass.original }
            }
            val allocation = origin.valueCall()?.callValue() ?: origin
            return type?.let { ReceiverCandidate(receiverDispatch.instance(it, allocation)) }
        }

        private fun delegateOperationEvidence(
            delegate: ResolvedCall<*>,
            owner: ReceiverCandidate?,
            site: CallSite,
            source: KtExpression?,
            operation: DelegateOperator,
        ): List<UseSite> {
            val (operator, receiver) = operation
            val direct = if (receiver == null) {
                resolvedEvidence(delegate, site)
            } else {
                callableEvidence(
                    target = operator,
                    dispatch = ReceiverResolution(listOf(receiver)),
                    extension = receiverDispatch.resolveExtension(delegate, site.use),
                    site = site,
                )
            }
            val parameter = operator.valueParameters.firstOrNull()
            if (owner == null || parameter == null) return direct
            val externalBody = receiver?.let { DescriptorToSourceUtils.descriptorToDeclaration(operator.original) }
                ?.takeIf { it.containingFile == site.use.containingFile }
            val declaration = (byDescriptor[operator.original] ?: externalBody) as? KtNamedFunction
            val escapes = when {
                declaration != null -> {
                    declaration.collectDescendantsOfType<KtNameReferenceExpression> {
                        it.referencedVariable(context)?.original == parameter.original
                    }.flatMap { uses.ownerFlow(it).allEscapes }
                }
                operator.isPassiveStandardDelegate(source, context) -> {
                    emptyList()
                }
                else -> {
                    listOf(site.use)
                }
            }
            val needs = site.prerequisites + guards(site.use)
            return direct + escapes.flatMap { use ->
                ownerEscapeEvidence(owner.instance, site.copy(use = use, prerequisites = needs))
            }
        }

        private fun invokedDeclarations(descriptor: DeclarationDescriptor?): List<KtDeclaration> {
            val owner = (descriptor as? ClassConstructorDescriptor)?.run { byDescriptor[constructedClass.original] }
            return listOfNotNull(descriptor?.run { byDescriptor[original] }, owner)
        }

        private fun resolvedEvidence(call: ResolvedCall<*>, site: CallSite): List<UseSite> {
            val target = call.resultingDescriptor
            val dispatch = receiverDispatch.resolve(call.dispatchReceiver, site.use, call).withoutNull()
            val extension = receiverDispatch.resolveExtension(call, site.use)
            if (dispatch.isImpossible || extension.isImpossible) return emptyList()
            return if (target is ClassConstructorDescriptor) {
                constructionEvidence(target, site, dispatch.candidates)
            } else {
                callableEvidence(
                    target = target,
                    dispatch = dispatch,
                    extension = extension,
                    site = site.copy(isSuper = call.dispatchReceiver.isSuperReceiver()),
                )
            }
        }

        private fun invocations(
            target: DeclarationDescriptor,
            dispatch: ReceiverResolution,
            extension: ReceiverResolution,
            site: CallSite,
        ): List<Invocation> {
            val concrete = dispatch.candidates.flatMap { owner ->
                invocations(
                    target = target,
                    owner = owner,
                    extension = extension,
                    site = site.requiring(owner.prerequisites),
                )
            }
            return concrete + dispatch.unknownPaths.flatMap { path ->
                invocations(
                    target = target,
                    owner = null,
                    extension = extension,
                    site = site.requiring(path.prerequisites),
                )
            }
        }

        private fun invocations(
            target: DeclarationDescriptor,
            owner: ReceiverCandidate?,
            extension: ReceiverResolution,
            site: CallSite,
        ): List<Invocation> {
            val targets = (target as? CallableMemberDescriptor)?.let {
                receiverDispatch.implementations(it, owner?.type.takeUnless { site.isSuper })
            } ?: listOf(target)
            return targets.flatMap { implementation ->
                extension.candidates.map { receiver ->
                    Invocation(
                        target = implementation,
                        dispatch = owner,
                        extension = receiver,
                        site = site.requiring(receiver.prerequisites),
                    )
                } + extension.nullPaths.map { path ->
                    Invocation(
                        target = implementation,
                        dispatch = owner,
                        extension = null,
                        site = site.requiring(path),
                        isNullExtension = true,
                    )
                } + extension.unknownPaths.map { path ->
                    Invocation(
                        target = implementation,
                        dispatch = owner,
                        extension = null,
                        site = site.requiring(path.prerequisites),
                    )
                }
            }
        }

        private fun callableEvidence(
            target: DeclarationDescriptor,
            dispatch: ReceiverResolution,
            extension: ReceiverResolution,
            site: CallSite,
        ): List<UseSite> = invocations(
            target = target,
            dispatch = dispatch,
            extension = extension,
            site = site,
        ).flatMap(::invokedBodyEvidence)

        private fun invokedBodyEvidence(invocation: Invocation): List<UseSite> {
            val declaration = byDescriptor[invocation.target.original]
            val site = invocation.site
            val dispatch = invocation.dispatch
            val extension = invocation.extension
            return if (declaration == null) {
                listOfNotNull(dispatch, extension).flatMap { owner ->
                    ownerEscapeEvidence(owner.instance, site)
                }
            } else {
                if (declaration is KtNamedFunction) {
                    ownerValues.recordResult(
                        body = declaration,
                        dispatch = dispatch,
                        extension = extension,
                        site = site,
                    )
                }
                execute(
                    body = declaration,
                    site = site,
                    dispatch = dispatch?.instance,
                    extension = extension?.instance,
                    isNullExtension = invocation.isNullExtension,
                )
            }
        }

        private fun constructionEvidence(
            constructor: ClassConstructorDescriptor,
            site: CallSite,
            outers: List<ReceiverCandidate> = emptyList(),
        ): List<UseSite> {
            val owner = constructor.constructedClass.original
            val use = site.use
            val isDelegation = use is KtSuperTypeCallEntry || use is KtConstructorDelegationCall
            val receivers = if (isDelegation) {
                val enclosing = use.parents.filterIsInstance<KtClassOrObject>().firstOrNull()
                val enclosingOwner = enclosing?.descriptor() as? ClassDescriptor
                enclosingOwner?.let { receiverDispatch.contextualReceivers(it, use) }.orEmpty()
            } else {
                listOf(ReceiverCandidate(receiverDispatch.instance(owner, site.result)))
            }
            return receivers.flatMap { receiver ->
                val bound = site.copy(prerequisites = site.prerequisites + receiver.prerequisites)
                val direct = invokedDeclarations(constructor).flatMap {
                    execute(it, bound, dispatch = receiver.instance)
                }
                direct + if (isDelegation) {
                    if (byDescriptor[owner] == null) templateEvidence(owner, receiver.instance, bound) else emptyList()
                } else {
                    val outerBindings = outers.map { outer ->
                        val needs = bound.prerequisites + guards(use) + guards(site.source) + outer.prerequisites
                        UseSite(InnerOuter(receiver.instance, outer.instance), needs.toSet())
                    }
                    outerBindings + ownerValues.valueEvidence(receiver.instance, bound)
                }
            }
        }

        private fun templateEvidence(base: ClassDescriptor, owner: ReceiverInstance, site: CallSite): List<UseSite> {
            if (base.defaultType.fqNameString == "kotlin.Any") return emptyList()
            val hierarchy = base.getAllSuperClassifiers().map { it.original }.toSet()
            return ownerMembers(owner.type).filter { member ->
                val descriptor = member.descriptor() as? CallableMemberDescriptor
                descriptor?.run {
                    overriddenTreeAsSequence(false).any { it.containingDeclaration.original in hierarchy }
                } == true
            }.flatMap { member ->
                // The external base receives the template's result, so an owner the template returns escapes here.
                val call = site.copy(result = null)
                ownerValues.recordResult(
                    body = member,
                    dispatch = ReceiverCandidate(owner),
                    extension = null,
                    site = call,
                )
                execute(member, call, dispatch = owner)
            }
        }

        // A property reference runs the property's custom accessors, or its delegate's operators, when it is invoked.
        private fun referenceEvidence(reference: KtCallableReferenceExpression): List<UseSite> {
            val target = context[BindingContext.REFERENCE_TARGET, reference.callableReference]
            return when (target) {
                null -> {
                    unresolvedReference(reference.callableReference)
                }
                is PropertyDescriptor -> {
                    propertyReferenceEvidence(reference, target)
                }
                is CallableDescriptor -> {
                    callableReferenceEvidence(reference, target)
                }
                else -> {
                    emptyList()
                }
            }
        }

        private fun callableReferenceEvidence(
            reference: KtCallableReferenceExpression,
            target: CallableDescriptor,
        ): List<UseSite> = referenceTerminals[reference].orEmpty().flatMap { terminal ->
            callbackPaths(terminal).flatMap { path ->
                referenceInvocation(reference = reference, target = target, terminal = terminal, prerequisites = path)
            }
        }

        private fun callbackPaths(use: KtExpression?): List<List<ReachabilityFact>> {
            val invocation = use?.let(uses::invocation)?.valueCall() ?: use?.argumentCall()?.first
            return invocation?.let {
                invocationPaths.getOrPut(it) { receiverDispatch.invocationPaths(it) }
            } ?: listOf(emptyList())
        }

        private fun referenceResult(
            reference: KtCallableReferenceExpression,
            terminal: KtExpression?,
        ): ReferenceResult? {
            val invocation = terminal?.let(uses::invocation)?.valueCall() ?: return null
            val call = invocation.getResolvedCall(context)?.takeIf {
                it.functionValue() != null || invocation.returnsOnlyLambdaResult(context)
            }
            val target = context[BindingContext.REFERENCE_TARGET, reference.callableReference]
            val constructor = (target as? ClassConstructorDescriptor)?.run { constructedClass.original }
            val returnType = call?.run { resultingDescriptor.returnType }
            return call?.let {
                ReferenceResult(
                    expression = invocation.callValue(),
                    constructedClass = constructor,
                    hasOuter = constructor?.isInner == true,
                    isResultDiscarded = returnType != null && KotlinBuiltIns.isUnit(returnType),
                )
            }
        }

        private fun referenceInvocation(
            reference: KtCallableReferenceExpression,
            target: CallableDescriptor,
            terminal: KtExpression?,
            prerequisites: List<ReachabilityFact>,
        ): List<UseSite> {
            val tracked = referenceResult(reference, terminal)
            val result = tracked?.expression ?: terminal?.let(uses::invocation)
            val site = CallSite(
                use = terminal ?: reference,
                source = reference,
                result = result,
                prerequisites = prerequisites,
                isResultDiscarded = tracked?.isResultDiscarded == true,
            )
            return if (target is ClassConstructorDescriptor) {
                val call = reference.callableReference.getResolvedCall(context)
                // Only an inner constructor takes an outer instance. A nested one takes its first argument as a
                // parameter.
                val outer = reference.boundReceiver()?.let(receiverDispatch::resolve)
                    ?: terminal?.let(uses::invocation)
                        ?.takeIf { reference.receiverExpression != null && target.constructedClass.isInner }
                        ?.let { suppliedReceiver(it, terminal) }
                    ?: receiverDispatch.resolve(call?.dispatchReceiver, reference, call)
                val receivers = outer.withoutNull()
                if (receivers.isImpossible) emptyList() else constructionEvidence(target, site, receivers.candidates)
            } else {
                val (dispatch, extension) = referenceReceivers(reference, target, terminal) ?: return emptyList()
                callableEvidence(target = target, dispatch = dispatch, extension = extension, site = site)
            }
        }

        private fun propertyReferenceEvidence(
            reference: KtCallableReferenceExpression,
            property: PropertyDescriptor,
        ): List<UseSite> = uses.propertyReferenceUses(reference).flatMap { operation ->
            callbackPaths(operation.use).asSequence().flatMap { path ->
                propertyReferenceOperation(
                    reference = reference,
                    property = property,
                    operation = operation,
                    prerequisites = path,
                )
            }
        }.toList()

        private fun propertyReferenceOperation(
            reference: KtCallableReferenceExpression,
            property: PropertyDescriptor,
            operation: PropertyReferenceUse,
            prerequisites: List<ReachabilityFact>,
        ): List<UseSite> {
            val terminal = operation.use
            val (dispatch, extension) = referenceReceivers(reference, property, terminal) ?: return emptyList()
            val accesses = when (operation.kind) {
                ReceiverUse.WRITE -> listOf(Access.WRITE)
                ReceiverUse.RETAINED -> listOf(Access.READ, Access.WRITE)
                ReceiverUse.READ, ReceiverUse.READ_CALLBACK, ReceiverUse.READ_RESULT -> listOf(Access.READ)
            }
            val needs = prerequisites + operation.accessor?.let(::guards).orEmpty()
            val result = terminal?.let(uses::invocation)
            val site = CallSite(use = terminal ?: reference, source = reference, result = result, prerequisites = needs)
            return propertyEvidence(
                property = property,
                accesses = accesses,
                dispatch = dispatch,
                extension = extension,
                site = site,
            )
        }

        private fun referenceReceivers(
            reference: KtCallableReferenceExpression,
            target: CallableDescriptor,
            use: KtExpression?,
        ): Pair<ReceiverResolution, ReceiverResolution>? {
            val invocation = use?.let(uses::invocation) ?: use?.parent as? KtQualifiedExpression
            val bound = reference.boundReceiver()
            // Only a reference with a type on its left takes its receiver from the invocation. `::member` is bound to
            // an implicit receiver.
            val isUnbound = reference.receiverExpression != null && bound == null
            val input = bound?.let(receiverDispatch::resolve)
                ?: invocation?.takeIf { isUnbound }?.let { suppliedReceiver(it, use) }
            val resolved = reference.callableReference.getResolvedCall(context)
            // An extension that accepts a null receiver still runs on a value that is always null.
            val parameter = target.extensionReceiverParameter
            val actual = input?.let { receiverDispatch.extensionArgument(it, parameter) }
            val dispatch = receiverDispatch.resolve(resolved?.dispatchReceiver, reference, resolved).withoutNull()
            if (actual?.isImpossible == true || dispatch.isImpossible) return null
            return if (target.dispatchReceiverParameter != null && parameter == null) {
                memberReferenceReceivers(actual, dispatch, isUnbound)
            } else {
                val extension = parameter?.let { receiverParameter ->
                    actual ?: receiverDispatch.resolveExtensionReceiver(
                        receiver = resolved?.extensionReceiver,
                        use = reference,
                        parameter = receiverParameter,
                        call = resolved,
                    )
                }
                (dispatch to (extension ?: ReceiverResolution(emptyList())))
                    .takeUnless { extension?.isImpossible == true }
            }
        }

        private fun memberReferenceReceivers(
            actual: ReceiverResolution?,
            dispatch: ReceiverResolution,
            isUnbound: Boolean,
        ): Pair<ReceiverResolution, ReceiverResolution>? {
            // A retained unbound handle grants access to a callable, but supplies no instance to invoke it on.
            val owners = when {
                actual != null -> {
                    actual
                }
                isUnbound -> {
                    val escaped = dispatch.candidates.mapNotNull { candidate ->
                        escapedActivation(candidate.type)?.let { ReceiverCandidate(candidate.instance, listOf(it)) }
                    }
                    ReceiverResolution(escaped, unknownPaths = emptyList())
                }
                else -> {
                    dispatch
                }
            }
            return (owners to ReceiverResolution(emptyList())).takeUnless { isUnbound && owners.candidates.isEmpty() }
        }

        // A scope function passes its own receiver to the reference it is given. Other invocations pass their first
        // argument.
        private fun suppliedReceiver(invocation: KtExpression, handle: KtExpression?): ReceiverResolution? {
            val call = invocation.valueCall()
            val resolved = call?.getResolvedCall(context)
            val arguments = call?.valueArguments.orEmpty().mapNotNull { it.getArgumentExpression() }
            return if (resolved?.callbackName in EXACT_SCOPE_CALLS) {
                resolved?.extensionReceiver?.let { receiverDispatch.resolve(it, invocation, resolved) }
                    ?: arguments.firstOrNull { handle == null || !it.isAncestor(handle) }
                        ?.let(receiverDispatch::resolve)
            } else {
                arguments.firstOrNull()?.let(receiverDispatch::resolve)
            }
        }

        private fun KtCallableReferenceExpression.boundReceiver(): KtExpression? = receiverExpression?.takeUnless {
            this@ReceiverReachability.context[BindingContext.DOUBLE_COLON_LHS, it] is DoubleColonLHS.Type
        }

        private fun reflectiveEvidence(literal: KtClassLiteralExpression): List<UseSite> {
            val declaration = literal.localClass(context)?.takeIf { it in declarations } ?: return emptyList()
            val descriptor = declaration.descriptor() as? ClassDescriptor
            val targets = listOf(declaration) + descriptor?.constructors.orEmpty().mapNotNull {
                byDescriptor[it.original]
            }
            return reflection.potentialSites(literal).flatMap { site ->
                val use = site.use ?: literal
                val construction = CallSite(use, literal, site.instance)
                val instance = descriptor?.let { ReceiverInstance(it) }
                val escapes = ownerValues.valueEvidence(instance, construction)
                val constructed = instance?.let { owner ->
                    targets.flatMap { execute(it, construction, dispatch = owner) }
                }.orEmpty()
                constructed + escapes
            }
        }

        private fun unresolvedDeclaration(element: KtElement): List<UseSite> = listOfNotNull(
            element.takeIf { it in declarations && (it as? KtDeclaration)?.descriptor() == null }
                ?.let { siteFor(it, it) },
        )

        private fun unresolvedReference(element: KtElement): List<UseSite> {
            val reference = (element as? KtReferenceExpression)?.takeIf {
                context[BindingContext.REFERENCE_TARGET, it] == null
            }
            val name = when (reference) {
                is KtNameReferenceExpression -> {
                    val call = reference.parent as? KtCallExpression
                    val callable = reference.parent as? KtCallableReferenceExpression
                    reference.getReferencedName().takeIf {
                        call?.calleeExpression == reference || callable?.callableReference == reference
                    }
                }
                is KtOperationReferenceExpression -> {
                    val token = reference.getReferencedNameElement().node.elementType
                    reference.getReferencedName().takeIf { token == KtTokens.IDENTIFIER }
                }
                else -> {
                    null
                }
            }
            val visible = name?.let(byName::get).orEmpty().filter { it.isVisibleFrom(element) }
            return visible.flatMap { declaration ->
                val function = (declaration as? KtNamedFunction)?.descriptor() as? FunctionDescriptor
                if (function == null) {
                    listOf(siteFor(declaration, element))
                } else {
                    declaredEvidence(function, CallSite(element))
                }
            }
        }

        // A missing convention can still bind to a locally visible operator when analysis is incomplete.
        private fun conventionEvidence(site: CallSite, names: List<Name>): List<UseSite> =
            names.flatMap { name -> byName[name.asString()].orEmpty() }.flatMap { declaration ->
                val function = declaration.descriptor() as? FunctionDescriptor
                if (function?.isOperator == true && declaration.isVisibleFrom(site.use)) {
                    declaredEvidence(function, site)
                } else {
                    emptyList()
                }
            }

        // A call that did not resolve may run a candidate on any instance its declaration accepts. Its result is not
        // followed, so a value the candidate returns escapes there.
        private fun declaredEvidence(function: FunctionDescriptor, site: CallSite): List<UseSite> = callableEvidence(
            target = function,
            dispatch = receiverDispatch.declaredReceivers(function.dispatchReceiverParameter),
            extension = receiverDispatch.declaredReceivers(function.extensionReceiverParameter),
            site = site,
        )

        private fun KtDeclaration.isVisibleFrom(element: KtElement): Boolean =
            classBodyOwner() != null || parent.isAncestor(element, strict = false)

        // An instance that is not visible here may go anywhere, so it escapes where it is made.
        private fun escapedActivation(owner: ClassDescriptor): ReachabilityActivation? =
            escapedActivation(ReceiverInstance(owner.original))

        private fun escapedActivation(instance: ReceiverInstance): ReachabilityActivation? =
            receiverDispatch.escape(instance)

        // The type's escape exposes unbound handles and delegates. The instance's escape exposes the values its members
        // return, so a `return this` stays bound to the instance that escaped.
        private fun ownerEscapeEvidence(owner: ReceiverInstance, site: CallSite): List<UseSite> {
            val exposure = escapedActivation(owner.type) ?: return emptyList()
            val needs = (guards(site.use) + guards(site.source) + site.prerequisites).toSet()
            val escapes = listOfNotNull(exposure, escapedActivation(owner)).distinct().map { UseSite(it, needs) }
            return ownerMembers(owner.type).flatMap { execute(it, site, dispatch = owner) } + escapes
        }

        // Code that receives an escaped instance can call the members it exposes and keep what they return. A result
        // bound to one receiver needs the escape of that instance. Any other result needs only the escape of a type
        // that exposes the member, so it is forwarded once for each type rather than once for each allocation.
        private fun escapedCallers(slot: OwnerSlot.Return): List<CallResult> {
            val types = exposingTypes[slot.body].orEmpty()
            // An escaped caller supplies no extension receiver, so a result bound to one is not forwarded.
            val receivers = slot.bindings.map { if (it.isExtension) null else it.receiver }.distinct()
            val instances = if (receivers.isEmpty()) {
                types.map { ReceiverInstance(it) }
            } else {
                listOfNotNull(receivers.singleOrNull()).filter { it.type.original in types }
            }
            return instances.mapNotNull { instance ->
                escapedActivation(instance)?.let { escape ->
                    CallResult(ReceiverCandidate(instance), null, CallSite(slot.body, prerequisites = listOf(escape)))
                }
            }
        }

        // A delegated member property has no accessor declaration, but code that receives an escaped owner can still
        // read it. That runs the delegate's local operators, or the local candidates of an unresolved one.
        private fun escapedDelegateEvidence(): List<UseSite> = byDescriptor.keys.filterIsInstance<ClassDescriptor>()
            .mapNotNull { owner -> escapedActivation(owner)?.let { owner to it } }
            .flatMap { (owner, exposure) ->
                owner.getAllSuperClassifiers().flatMap { delegatedMembers[it.original].orEmpty() }.flatMap { property ->
                    val descriptor = (property.descriptor() as? PropertyDescriptor)?.takeIf { selected ->
                        receiverDispatch.implementations(selected, owner).any { it.original == selected.original }
                    }
                    val site = CallSite(property, prerequisites = listOf(exposure))
                    // Code outside the owner calls only the accessors it can see.
                    listOfNotNull(descriptor?.getter, descriptor?.setter)
                        .filter { it.isCallableFromOutside() }
                        .flatMap { escapedDelegateEvidence(it, site) }
                }
            }

        private fun escapedDelegateEvidence(accessor: PropertyAccessorDescriptor, site: CallSite): List<UseSite> {
            val convention = accessor.delegateConvention(context)
            val delegate = convention?.resolved
            val property = site.use as? KtProperty
            return when {
                delegate == null -> {
                    convention?.let { conventionEvidence(site, it.names) }.orEmpty()
                }
                property?.delegateProvider(context) != null -> {
                    delegatedAccessorEvidence(delegate = delegate, owner = null, site = site, property = property)
                }
                byDescriptor[delegate.resultingDescriptor.original] == null -> {
                    emptyList()
                }
                else -> {
                    resolvedEvidence(delegate, site)
                }
            }
        }

        // Code that receives an instance of a local class can call the members it can see. It cannot extend the class,
        // so it reaches a protected member only through the code of an external supertype that declares it.
        private fun KtDeclaration.isCallableFromOutside(): Boolean = when (val descriptor = descriptor()) {
            is CallableMemberDescriptor -> descriptor.isCallableFromOutside()
            is DeclarationDescriptorWithVisibility -> !DescriptorVisibilities.isPrivate(descriptor.visibility)
            else -> !hasModifier(KtTokens.PRIVATE_KEYWORD)
        }

        private fun CallableMemberDescriptor.isCallableFromOutside(): Boolean {
            return when {
                DescriptorVisibilities.isPrivate(visibility) -> {
                    false
                }
                visibility.normalize() == DescriptorVisibilities.PROTECTED -> {
                    overriddenTreeAsSequence(true).any { ancestor ->
                        val declaration = (ancestor as? PropertyAccessorDescriptor)?.correspondingProperty ?: ancestor
                        ancestor.kind.isReal && !declaration.isInRegion()
                    }
                }
                else -> {
                    true
                }
            }
        }

        // An escaped subclass exposes inherited implementations that are still callable on the instance.
        private fun ownerMembers(owner: ClassDescriptor): List<KtDeclaration> = escapingMembers.getOrPut(owner) {
            owner.getAllSuperClassifiers().flatMap { externalMembers[it.original].orEmpty() }.filter { member ->
                val descriptor = member.descriptor() as? CallableMemberDescriptor
                descriptor == null || receiverDispatch.implementations(descriptor, owner)
                    .any { it.original == descriptor.original }
            }.toList()
        }

        private fun thisEvidence(expression: KtThisExpression): List<UseSite> =
            receiverDispatch.receivers(expression).flatMap { receiver ->
                val site = CallSite(expression, result = expression, prerequisites = receiver.prerequisites)
                ownerValues.valueEvidence(receiver.instance, site, expression.receiverOwner(context))
            }

        private fun DeclarationDescriptor.isInRegion(): Boolean {
            val source = DescriptorToSourceUtils.descriptorToDeclaration(original)
            return source != null && root.isAncestor(source, strict = false)
        }

        private fun siteFor(
            target: KtElement,
            use: KtElement,
            prerequisites: List<ReachabilityFact> = emptyList(),
        ): UseSite = UseSite(ReachabilityActivation(target), (guards(use) + guards(target) + prerequisites).toSet())

        private fun execute(
            body: KtElement,
            site: CallSite,
            dispatch: ReceiverInstance? = null,
            extension: ReceiverInstance? = null,
            isNullExtension: Boolean? = null,
        ): List<UseSite> {
            val prerequisites = (guards(site.use) + guards(site.source) + guards(body) + site.prerequisites).toSet()
            return buildList {
                add(UseSite(ReachabilityActivation(body), prerequisites))
                dispatch?.let { add(UseSite(ReachabilityActivation(body, it), prerequisites)) }
                extensionBindings(body, extension, isNullExtension).forEach { add(UseSite(it, prerequisites)) }
            }
        }

        private fun extensionBindings(
            body: KtElement,
            instance: ReceiverInstance?,
            isNull: Boolean?,
        ): List<ReachabilityFact> {
            val parameter = extensionParameters[body]
            return when {
                instance != null && !ErrorUtils.isError(instance.type) -> {
                    listOf(extensionBinding(body, parameter, instance))
                }
                parameter == null -> {
                    emptyList()
                }
                else -> {
                    buildList {
                        if (isNull != true) add(ExtensionReceiverValue(body, isNull = false))
                        if (instance == null && isNull != false && parameter.acceptsNull()) {
                            add(ExtensionReceiverValue(body, isNull = true))
                        }
                    }
                }
            }
        }

        // A wider caller may reach the body after a smart cast. Resolving its `this` uses the body's bounds.
        private fun extensionBinding(
            body: KtElement,
            parameter: ReceiverParameterDescriptor?,
            instance: ReceiverInstance,
        ): ReachabilityFact {
            val type = instance.type
            if (parameter != null && !receiverDispatch.fitsExtensionReceiver(parameter, type)) {
                return ExtensionReceiverValue(body, isNull = false)
            }
            if (parameter != null && type !in byDescriptor &&
                !receiverDispatch.expectsExtensionReceiver(parameter, type)
            ) {
                additionalExtensionTypes.add(type)
            }
            return ReachabilityActivation(body, instance, isExtension = true)
        }

        private fun guards(element: KtElement): List<ReachabilityFact> = prerequisites.getOrPut(element) {
            val enclosing = element.enclosingDeclarations().filter { it in declarations }.map(::ReachabilityActivation)
            if (safeCalls.isEmpty()) enclosing else enclosing + safeSelectors(element)
        }

        // A qualifier evaluates its receiver even when the selector and its arguments are skipped.
        private fun safeSelectors(element: KtElement): List<SafeSelector> = element.parents
            .filterIsInstance<KtSafeQualifiedExpression>()
            .filter { it in safeCalls && it.selectorExpression?.isAncestor(element, strict = false) == true }
            .map(::SafeSelector)
            .toList()
    }

    @Suppress("AvoidMutableCollections")
    private inner class OwnerValues(
        private val declarations: Set<KtElement>,
        private val byDescriptor: Map<DeclarationDescriptor, KtDeclaration>,
        private val receiverDispatch: ReceiverDispatch,
        private val guards: (KtElement) -> List<ReachabilityFact>,
        private val escapeEvidence: (ReceiverInstance, CallSite) -> List<UseSite>,
        private val escapedCallers: (OwnerSlot.Return) -> List<CallResult>,
    ) {
        private val callResults = mutableMapOf<KtElement, MutableSet<CallResult>>()
        private val fieldReads = mutableMapOf<PropertyDescriptor, MutableSet<FieldRead>>()
        private val pendingValues = ArrayDeque<OwnerValue>()

        fun derivedEvidence(): List<UseSite> = buildList {
            // Each port can pass a particular owner on only once. Its incoming edges retain their own guards.
            val seen = mutableSetOf<OwnerValue>()
            while (pendingValues.isNotEmpty()) {
                val value = pendingValues.removeFirst()
                if (seen.add(value)) addAll(forwardOwnerValue(value))
            }
        }

        fun recordRead(
            accessor: PropertyAccessorDescriptor,
            dispatch: ReceiverCandidate?,
            extension: ReceiverCandidate?,
            site: CallSite,
        ) {
            if (accessor !is PropertyGetterDescriptor) return
            val body = byDescriptor[accessor.original]
            if (body != null) {
                recordResult(body = body, dispatch = dispatch, extension = extension, site = site)
            } else if (dispatch != null && extension == null && !accessor.runsAccessorCode()) {
                val read = FieldRead(dispatch.instance, site)
                fieldReads.getOrPut(accessor.correspondingProperty.original) { linkedSetOf() }.add(read)
            }
        }

        fun recordResult(
            body: KtElement,
            dispatch: ReceiverCandidate?,
            extension: ReceiverCandidate?,
            site: CallSite,
        ) {
            callResults.getOrPut(body) { linkedSetOf() }.add(CallResult(dispatch, extension, site))
        }

        fun valueEvidence(
            owner: ReceiverInstance?,
            site: CallSite,
            localOwner: DeclarationDescriptor? = null,
        ): List<UseSite> {
            if (owner == null || owner.type !in byDescriptor || site.isResultDiscarded) return emptyList()
            val result = site.result
            return if (result == null) {
                escapeEvidence(owner, site)
            } else {
                val flow = uses.ownerFlow(result, localOwner)
                val bound = site.copy(prerequisites = site.prerequisites + guards(site.use) + guards(site.source))
                val callableValue = result.takeIf(receiverDispatch::tracksCallableResult)?.let {
                    UseSite(CallableResult(it, owner), bound.prerequisites.toSet())
                }
                listOfNotNull(callableValue) + flow.escapes.flatMap { escapeEvidence(owner, bound.copy(use = it)) } +
                    flow.returns.flatMap { returnedOwnerEvidence(owner, it, bound) } +
                    flow.stores.flatMap { storedOwnerEvidence(owner, it, bound) }
            }
        }

        private fun returnedOwnerEvidence(
            owner: ReceiverInstance,
            returned: OwnerReturn,
            site: CallSite,
        ): List<UseSite> {
            val (body, use) = returned
            if (body !in declarations) return escapeEvidence(owner, site.copy(use = use))
            val bindings = site.prerequisites.filterIsInstance<ReachabilityActivation>().filter {
                it.declaration == body && it.hasReceiverBinding
            }.toSet()
            val slot = OwnerSlot.Return(body, bindings)
            return listOf(ownerValueSite(owner, slot, site.prerequisites + guards(use)))
        }

        private fun storedOwnerEvidence(owner: ReceiverInstance, store: OwnerStore, site: CallSite): List<UseSite> {
            val (field, use, isInitializer) = store
            val properties = if (isInitializer) {
                listOf(field)
            } else {
                receiverDispatch.implementations(field, owner.type).filterIsInstance<PropertyDescriptor>()
            }
            return properties.flatMap { property ->
                if (property.getter?.runsAccessorCode() == false && property.setter?.runsAccessorCode() != true) {
                    val slot = OwnerSlot.Field(property.original)
                    listOf(ownerValueSite(owner, slot, site.prerequisites + guards(use)))
                } else {
                    escapeEvidence(owner, site.copy(use = use))
                }
            }
        }

        private fun ownerValueSite(
            owner: ReceiverInstance,
            slot: OwnerSlot,
            prerequisites: List<ReachabilityFact>,
        ): UseSite {
            val value = OwnerValue(owner, slot)
            pendingValues.addLast(value)
            return UseSite(value, prerequisites.toSet())
        }

        private fun forwardOwnerValue(value: OwnerValue): List<UseSite> {
            val owner = value.owner
            val inputs = when (val slot = value.slot) {
                is OwnerSlot.Return -> (callResults[slot.body].orEmpty() + escapedCallers(slot)).filter { call ->
                    slot.bindings.all { binding ->
                        val receiver = if (binding.isExtension) call.extension else call.dispatch
                        receiver?.instance == binding.receiver
                    }
                }.map { it.site }
                is OwnerSlot.Field -> fieldReads[slot.property].orEmpty().filter { read ->
                    val allocation = read.receiver.allocation
                    read.receiver.type == owner.type &&
                        (allocation == null || owner.allocation == null || allocation == owner.allocation)
                }.map { it.site }
            }
            return inputs.flatMap { site ->
                valueEvidence(owner, site.copy(prerequisites = site.prerequisites + value))
            }
        }
    }

    private fun KtDeclaration.descriptor(): DeclarationDescriptor? =
        reachabilityDescriptor(this@ReceiverReachability.context)
}

internal fun ReceiverValue?.isSuperReceiver(): Boolean =
    this is SuperCallReceiverValue || (this as? ExpressionReceiver)?.expression is KtSuperExpression

private val PASSIVE_OWNER_PROPERTIES = setOf("kotlin.jvm.javaClass")

private fun KtElement.executionRegion(): KtElement {
    val enclosing = sequenceOf(this) + parents.filterIsInstance<KtElement>()
    return enclosing.lastOrNull { it is KtFunction || it is KtProperty || it is KtAnonymousInitializer }
        ?: containingKtFile
}

private fun KtElement.enclosingDeclarations(): List<KtElement> =
    parents.filterIsInstance<KtElement>().filter { it.isReachabilityDeclaration() }.toList()

private fun KtElement.isReachabilityDeclaration(): Boolean = when (this) {
    is KtNamedFunction -> name == null || isLocal || classBodyOwner()?.isLocalOwner() == true
    is KtFunctionLiteral -> true
    is KtSecondaryConstructor, is KtPropertyAccessor -> classBodyOwner()?.isLocalOwner() == true
    is KtClass -> isLocal
    is KtObjectDeclaration -> parent is KtObjectLiteralExpression
    else -> false
}

internal fun KtElement.classBodyOwner(): KtClassOrObject? {
    val member = (this as? KtPropertyAccessor)?.property ?: this
    return (member.parent as? KtClassBody)?.parent as? KtClassOrObject
}

private fun KtClassOrObject.isLocalOwner(): Boolean = (this as? KtClass)?.isLocal == true ||
    parent is KtObjectLiteralExpression

internal fun KtCallExpression.callValue(): KtExpression =
    (parent as? KtQualifiedExpression)?.takeIf { it.selectorExpression == this } ?: this
