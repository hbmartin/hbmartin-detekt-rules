package me.haroldmartin.detektrules

import org.jetbrains.kotlin.descriptors.CallableMemberDescriptor
import org.jetbrains.kotlin.descriptors.CallableDescriptor
import org.jetbrains.kotlin.descriptors.ClassConstructorDescriptor
import org.jetbrains.kotlin.descriptors.ClassDescriptor
import org.jetbrains.kotlin.descriptors.DeclarationDescriptor
import org.jetbrains.kotlin.descriptors.PropertyAccessorDescriptor
import org.jetbrains.kotlin.descriptors.PropertyDescriptor
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.psi.KtAnonymousInitializer
import org.jetbrains.kotlin.psi.KtArrayAccessExpression
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtCallableReferenceExpression
import org.jetbrains.kotlin.psi.KtCatchClause
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtClassBody
import org.jetbrains.kotlin.psi.KtClassLiteralExpression
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtContainerNodeForControlStructureBody
import org.jetbrains.kotlin.psi.KtConstructorDelegationCall
import org.jetbrains.kotlin.psi.KtDeclaration
import org.jetbrains.kotlin.psi.KtDestructuringDeclaration
import org.jetbrains.kotlin.psi.KtDestructuringDeclarationEntry
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtForExpression
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtFunctionLiteral
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtObjectDeclaration
import org.jetbrains.kotlin.psi.KtObjectLiteralExpression
import org.jetbrains.kotlin.psi.KtOperationReferenceExpression
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPropertyAccessor
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtReferenceExpression
import org.jetbrains.kotlin.psi.KtReturnExpression
import org.jetbrains.kotlin.psi.KtSecondaryConstructor
import org.jetbrains.kotlin.psi.KtSuperExpression
import org.jetbrains.kotlin.psi.KtSuperTypeCallEntry
import org.jetbrains.kotlin.psi.KtThisExpression
import org.jetbrains.kotlin.psi.KtUnaryExpression
import org.jetbrains.kotlin.psi.KtWhenEntry
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.psi.psiUtil.isAncestor
import org.jetbrains.kotlin.psi.psiUtil.parents
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.DescriptorToSourceUtils
import org.jetbrains.kotlin.resolve.DescriptorUtils
import org.jetbrains.kotlin.resolve.calls.model.ResolvedCall
import org.jetbrains.kotlin.resolve.calls.util.getResolvedCall
import org.jetbrains.kotlin.resolve.descriptorUtil.getAllSuperClassifiers
import org.jetbrains.kotlin.resolve.descriptorUtil.overriddenTreeAsSequence
import org.jetbrains.kotlin.resolve.scopes.receivers.ReceiverValue
import org.jetbrains.kotlin.resolve.scopes.receivers.ExpressionReceiver
import org.jetbrains.kotlin.resolve.scopes.receivers.SuperCallReceiverValue
import org.jetbrains.kotlin.types.error.ErrorUtils
import org.jetbrains.kotlin.types.expressions.DoubleColonLHS
import org.jetbrains.kotlin.types.expressions.OperatorConventions
import org.jetbrains.kotlin.util.OperatorNameConventions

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
        val reachable = regions.getOrPut(region) { Region(region) }.reachableFrom(executing)
        return intervening.any { it !in reachable }
    }

    private data class UseSite(val target: ReachabilityActivation, val prerequisites: Set<ReachabilityActivation>)

    private enum class Access { READ, WRITE }

    private data class CallSite(
        val use: KtElement,
        val source: KtElement = use,
        val result: KtExpression? = null,
        val prerequisites: List<ReachabilityActivation> = emptyList(),
    )

    private data class ReturnedReceiver(val body: KtNamedFunction, val source: KtElement, val receiver: ReceiverCandidate)

    private data class CallResult(
        val body: KtNamedFunction,
        val dispatch: ReceiverCandidate?,
        val extension: ReceiverCandidate?,
        val use: KtElement,
        val source: KtElement,
        val value: KtExpression?,
    )

    @Suppress("TooManyFunctions", "AvoidMutableCollections")
    private inner class Region(private val root: KtElement) {
        private val elements = listOf(root) + root.collectDescendantsOfType<KtElement>()
        private val declarations = elements.filter { it.isReachabilityDeclaration() }.toSet()
        private val byDescriptor = declarations.filterIsInstance<KtDeclaration>().mapNotNull { declaration ->
            declaration.descriptor()?.let { it to declaration }
        }.toMap()

        // An anonymous function has no name for an unresolved reference to match.
        private val byName = byDescriptor.values.filterIsInstance<KtNamedDeclaration>().mapNotNull { declaration ->
            declaration.name?.let { it to declaration }
        }.groupBy({ it.first }, { it.second })
        private val externalMembers = declarations.filterIsInstance<KtDeclaration>()
            .filter { it !is KtSecondaryConstructor && !it.hasModifier(KtTokens.PRIVATE_KEYWORD) }
            .filterNot { it is KtPropertyAccessor && it.property.hasModifier(KtTokens.PRIVATE_KEYWORD) }
            .groupBy { it.classBodyOwner()?.descriptor() }
        private val receiverDispatch = ReceiverDispatch(
            context,
            byDescriptor,
            elements.filterIsInstance<KtClassOrObject>().filter { it.isLocalOwner() },
        )
        private val prerequisites = mutableMapOf<KtElement, List<ReachabilityActivation>>()
        private val reflection = ReflectiveConstruction(context, uses)
        private val reachable = mutableMapOf<Set<KtElement>, Set<KtElement>>()
        private val returnedReceivers = mutableListOf<ReturnedReceiver>()
        private val callResults = mutableListOf<CallResult>()
        private val escapingMembers = mutableMapOf<ClassDescriptor, List<KtDeclaration>>()
        private val sites = buildSet {
            elements.forEach { element -> addAll(evidenceAt(element)) }
            val returns = returnedReceivers.groupBy { it.body }
            // Only the call that receives this return value can forward it to another use.
            callResults.toList().forEach { call ->
                for (result in returns[call.body].orEmpty()) {
                    val receiver = if (result.receiver.prerequisite?.extension == true) call.extension else call.dispatch
                    if (result.receiver.type != receiver?.type && result.receiver.type != call.extension?.type) continue
                    addAll(ownerEscapeEvidence(result.receiver.type, call.value, call.use, call.source,
                        guards(result.source) + listOfNotNull(receiver?.prerequisite, result.receiver.prerequisite)))
                }
            }
        }
        private val ready = sites.filter { it.prerequisites.isEmpty() }.map { it.target }
        private val dependents = sites.flatMap { site -> site.prerequisites.map { it to site } }
            .groupBy({ it.first }, { it.second })

        // Every use needs all its enclosing declarations. A declaration needs any one reachable use.
        // A cycle only starts running when a use outside the cycle makes a member reachable.
        fun reachableFrom(executing: Set<KtElement>): Set<KtElement> = reachable.getOrPut(executing) {
            val pending = ArrayDeque(ready + executing.map { ReachabilityActivation(it) })
            val remaining = mutableMapOf<UseSite, Int>()
            val active = buildSet {
                while (pending.isNotEmpty()) {
                    val declaration = pending.removeFirst()
                    if (!add(declaration)) continue
                    val enabled = dependents[declaration].orEmpty().filter { site ->
                        val count = remaining.getOrPut(site) { site.prerequisites.size } - 1
                        remaining[site] = count
                        count == 0
                    }
                    pending.addAll(enabled.map { it.target })
                }
            }
            active.mapTo(mutableSetOf()) { it.declaration }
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
                    uses.functionUseSites(function).map { site -> siteFor(function, site ?: function) }.toList()
                } else {
                    unresolvedDeclaration(element)
                }
            }
            is KtObjectLiteralExpression -> {
                val owner = element.objectDeclaration.descriptor() as? ClassDescriptor
                val construction = execute(element.objectDeclaration, owner, null, element, element, emptyList())
                construction + ownerEscapeEvidence(owner, element, element)
            }
            is KtThisExpression -> {
                thisEvidence(element)
            }
            else -> {
                    unresolvedDeclaration(element) + callEvidence(element) + accessorEvidence(element)
            }
        }

        // A call on a receiver of a missing type may resolve to an error descriptor rather than to nothing.
        private fun callEvidence(element: KtElement): List<UseSite> {
            if (element is KtNameReferenceExpression && element.referencedVariable(context) is PropertyDescriptor) {
                return emptyList()
            }
            val calls = element.resolvedCallsAt(context).filterNot { ErrorUtils.isError(it.resultingDescriptor) }
            return if (calls.isEmpty()) {
                unresolvedReference(element) + conventionEvidence(element)
            } else {
                calls.flatMap { call ->
                    val instance = (element as? KtCallExpression)?.callValue()
                    resolvedEvidence(call, CallSite(element, result = instance))
                }
            }
        }

        private fun accessorEvidence(element: KtElement): List<UseSite> {
            val name = (element as? KtNameReferenceExpression)?.takeUnless {
                (it.parent as? KtCallableReferenceExpression)?.callableReference == it
            } ?: return emptyList()
            val call = name.propertyAccess(context) ?: return emptyList()
            val property = call.resultingDescriptor as? PropertyDescriptor ?: return emptyList()
            return propertyEvidence(
                property,
                name.usedAccessors(Access.READ, Access.WRITE, context),
                receiverDispatch.receivers(call.dispatchReceiver, name),
                receiverDispatch.receivers(call.extensionReceiver, name),
                CallSite(name),
                call.dispatchReceiver.isSuperReceiver(),
            )
        }

        private fun propertyEvidence(
            property: PropertyDescriptor,
            accesses: List<Access>,
            dispatch: List<ReceiverCandidate>,
            extension: List<ReceiverCandidate>,
            site: CallSite,
            isSuper: Boolean = false,
        ): List<UseSite> = buildList {
            for (owner in dispatch.ifEmpty { listOf(null) }) {
                val implementations = receiverDispatch.implementations(property, owner?.type.takeUnless { isSuper })
                for (implementation in implementations.filterIsInstance<PropertyDescriptor>()) {
                    for (receiver in extension.ifEmpty { listOf(null) }) {
                        val needs = site.prerequisites + listOfNotNull(owner?.prerequisite, receiver?.prerequisite)
                        val accessSite = site.copy(prerequisites = needs)
                        for (access in accesses) {
                            val accessor = if (access == Access.READ) implementation.getter else implementation.setter
                            if (accessor != null) addAll(accessorEvidence(accessor, owner, receiver, accessSite))
                        }
                    }
                }
            }
        }

        private fun accessorEvidence(
            accessor: PropertyAccessorDescriptor,
            dispatch: ReceiverCandidate?,
            extension: ReceiverCandidate?,
            site: CallSite,
        ): List<UseSite> {
            val delegate = context[BindingContext.DELEGATED_PROPERTY_RESOLVED_CALL, accessor.original]
            val body = byDescriptor[accessor.original]
            val property = accessor.correspondingProperty
            return when {
                delegate != null -> delegatedAccessorEvidence(delegate, extension ?: dispatch, site)
                body != null -> execute(body, dispatch?.type, extension?.type, site.use, site.source, site.prerequisites)
                property.isInRegion() || property.matchesOrOverrides(PASSIVE_OWNER_PROPERTIES) -> emptyList()
                extension != null || accessor.runsAccessorCode() -> {
                    listOfNotNull(dispatch, extension).flatMap {
                        ownerEscapeEvidence(it.type, null, site.use, site.source, site.prerequisites)
                    }
                }
                else -> emptyList()
            }
        }

        private fun delegatedAccessorEvidence(
            delegate: ResolvedCall<*>,
            owner: ReceiverCandidate?,
            site: CallSite,
        ): List<UseSite> {
            val direct = resolvedEvidence(delegate, site)
            val parameter = delegate.resultingDescriptor.valueParameters.firstOrNull() ?: return direct
            if (owner == null) return direct
            val declaration = byDescriptor[delegate.resultingDescriptor.original] as? KtNamedFunction
            val escapes = if (declaration == null) {
                listOf(site.use)
            } else {
                declaration.collectDescendantsOfType<KtNameReferenceExpression> {
                    it.referencedVariable(context)?.original == parameter.original
                }.flatMap { escapeSites(it) }
            }
            return direct + escapes.flatMap {
                ownerEscapeEvidence(owner.type, null, it, site.source, site.prerequisites + guards(site.use))
            }
        }

        private fun invokedDeclarations(descriptor: DeclarationDescriptor?): List<KtDeclaration> {
            val owner = (descriptor as? ClassConstructorDescriptor)?.run { byDescriptor[constructedClass.original] }
            return listOfNotNull(descriptor?.run { byDescriptor[declared()] }, owner)
        }

        private fun resolvedEvidence(call: ResolvedCall<*>, site: CallSite): List<UseSite> {
            val target = call.resultingDescriptor
            if (target is ClassConstructorDescriptor) {
                return constructionEvidence(target, site.use, site.source, site.result)
            }
            val dispatch = call.dispatchReceiver
            return callableEvidence(
                target,
                receiverDispatch.receivers(dispatch, site.use),
                receiverDispatch.receivers(call.extensionReceiver, site.use),
                site,
                dispatch.isSuperReceiver(),
            )
        }

        private fun callableEvidence(
            target: DeclarationDescriptor,
            dispatch: List<ReceiverCandidate>,
            extension: List<ReceiverCandidate>,
            site: CallSite,
            isSuper: Boolean = false,
        ): List<UseSite> = buildList {
            for (owner in dispatch.ifEmpty { listOf(null) }) {
                val targets = (target as? CallableMemberDescriptor)?.let {
                    receiverDispatch.implementations(it, owner?.type.takeUnless { isSuper })
                } ?: listOf(target)
                for (implementation in targets) {
                    val declaration = byDescriptor[implementation.original]
                    for (receiver in extension.ifEmpty { listOf(null) }) {
                        val needs = site.prerequisites + listOfNotNull(owner?.prerequisite, receiver?.prerequisite)
                        if (declaration == null) {
                            for (opaque in listOfNotNull(owner, receiver)) {
                                addAll(ownerEscapeEvidence(opaque.type, null, site.use, site.source, needs))
                            }
                        } else {
                            addAll(execute(declaration, owner?.type, receiver?.type, site.use, site.source, needs))
                            if (declaration is KtNamedFunction) {
                                callResults.add(CallResult(declaration, owner, receiver, site.use, site.source, site.result))
                            }
                        }
                    }
                }
            }
        }

        private fun constructionEvidence(
            constructor: ClassConstructorDescriptor,
            use: KtElement,
            source: KtElement,
            value: KtExpression?,
        ): List<UseSite> {
            val owner = constructor.constructedClass.original
            val delegation = use is KtSuperTypeCallEntry || use is KtConstructorDelegationCall
            val receivers = if (delegation) {
                val enclosing = use.parents.filterIsInstance<KtClassOrObject>().firstOrNull()
                val enclosingOwner = enclosing?.descriptor() as? ClassDescriptor
                enclosingOwner?.let { receiverDispatch.contextualReceivers(it, use) }.orEmpty()
            } else {
                listOf(ReceiverCandidate(owner))
            }
            return receivers.flatMap { receiver ->
                val needs = listOfNotNull(receiver.prerequisite)
                val direct = invokedDeclarations(constructor).flatMap {
                    execute(it, receiver.type, null, use, source, needs)
                }
                when {
                    delegation && byDescriptor[owner] == null -> {
                        direct + templateEvidence(owner, receiver.type, use, needs)
                    }
                    delegation -> direct
                    else -> direct + ownerEscapeEvidence(owner, value, use, source, needs)
                }
            }
        }

        private fun templateEvidence(
            base: ClassDescriptor,
            owner: ClassDescriptor,
            use: KtElement,
            needs: List<ReachabilityActivation>,
        ): List<UseSite> {
            if (base.defaultType.fqNameString == "kotlin.Any") return emptyList()
            val hierarchy = base.getAllSuperClassifiers().map { it.original }.toSet()
            return ownerMembers(owner).flatMap { member ->
                val descriptor = member.descriptor() as? CallableMemberDescriptor
                val canDispatch = descriptor?.overriddenTreeAsSequence(false)?.any {
                    it.containingDeclaration.original in hierarchy
                } == true
                if (canDispatch) execute(member, owner, null, use, use, needs) else emptyList()
            }
        }

        // A property reference runs the property's custom accessors, or its delegate's operators, when it is invoked.
        private fun referenceEvidence(reference: KtCallableReferenceExpression): List<UseSite> {
            val target = context[BindingContext.REFERENCE_TARGET, reference.callableReference]
            return when (target) {
                null -> unresolvedReference(reference.callableReference)
                is PropertyDescriptor -> propertyReferenceEvidence(reference, target)
                is CallableDescriptor -> uses.referenceUseSites(reference).flatMap { terminal ->
                    val result = terminal?.let(uses::invocation)
                    val use = terminal ?: reference
                    if (target is ClassConstructorDescriptor) {
                        constructionEvidence(target, use, reference, result)
                    } else {
                        val (dispatch, extension) = referenceReceivers(reference, target, terminal)
                        callableEvidence(target, dispatch, extension, CallSite(use, reference, result))
                    }.asSequence()
                }.toList()
                else -> emptyList()
            }
        }

        private fun propertyReferenceEvidence(
            reference: KtCallableReferenceExpression,
            property: PropertyDescriptor,
        ): List<UseSite> = uses.propertyReferenceUses(reference).flatMap { operation ->
            val terminal = operation.use
            val (dispatch, extension) = referenceReceivers(reference, property, terminal)
            val accesses = when (operation.kind) {
                ReceiverUse.WRITE -> listOf(Access.WRITE)
                ReceiverUse.RETAINED -> listOf(Access.READ, Access.WRITE)
                else -> listOf(Access.READ)
            }
            val needs = operation.accessor?.let(::guards).orEmpty()
            propertyEvidence(property, accesses, dispatch, extension, CallSite(terminal ?: reference, reference,
                prerequisites = needs)).asSequence()
        }.toList()

        private fun referenceReceivers(
            reference: KtCallableReferenceExpression,
            target: CallableDescriptor,
            use: KtExpression?,
        ): Pair<List<ReceiverCandidate>, List<ReceiverCandidate>> {
            val invocation = use?.let(uses::invocation) ?: use?.parent as? KtQualifiedExpression
            val input = reference.boundReceiver() ?: invocation?.valueCall()?.valueArguments?.firstOrNull()
                ?.getArgumentExpression()
            val resolved = reference.callableReference.getResolvedCall(context)
            val actual = input?.let(receiverDispatch::receivers)
            val dispatch = if (target.dispatchReceiverParameter != null && target.extensionReceiverParameter == null) {
                actual ?: receiverDispatch.receivers(resolved?.dispatchReceiver, reference)
            } else {
                receiverDispatch.receivers(resolved?.dispatchReceiver, reference)
            }
            val extension = if (target.extensionReceiverParameter != null) {
                actual ?: receiverDispatch.receivers(resolved?.extensionReceiver, reference)
            } else {
                emptyList()
            }
            return dispatch to extension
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
                val escapes = ownerEscapeEvidence(
                    descriptor = descriptor,
                    value = site.instance,
                    use = use,
                    source = literal,
                )
                val constructed = descriptor?.let { owner ->
                    targets.flatMap { execute(it, owner, null, use, literal, emptyList()) }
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
            return name?.let(byName::get).orEmpty().filter { it.isVisibleFrom(element) }.map { siteFor(it, element) }
        }

        // A convention call that does not resolve, e.g. on a type missing from the classpath, may still run a local
        // operator of the same name.
        private fun conventionEvidence(element: KtElement): List<UseSite> =
            element.conventionNames(context).flatMap { name -> byName[name].orEmpty() }.mapNotNull { declaration ->
                declaration.takeIf { it.hasModifier(KtTokens.OPERATOR_KEYWORD) && it.isVisibleFrom(element) }
                    ?.let { siteFor(it, element) }
            }

        private fun KtDeclaration.isVisibleFrom(element: KtElement): Boolean =
            classBodyOwner() != null || parent.isAncestor(element, strict = false)

        // An instance that is not visible here may go anywhere, so it escapes where it is made.
        private fun ownerEscapeEvidence(
            descriptor: DeclarationDescriptor?,
            value: KtExpression?,
            use: KtElement?,
            source: KtElement? = use,
            needs: List<ReachabilityActivation> = emptyList(),
        ): List<UseSite> {
            val owner = descriptor as? ClassDescriptor ?: return emptyList()
            val members = ownerMembers(owner)
            val escapes = when {
                members.isEmpty() -> emptyList()
                value != null -> escapeSites(value).map { it to value }
                else -> listOfNotNull(use?.to(source ?: use))
            }
            return escapes.flatMap { (site, from) ->
                members.flatMap { execute(it, owner, null, site, from, guards(source ?: from) + needs) }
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

        private fun thisEvidence(expression: KtThisExpression): List<UseSite> = buildList {
            val owner = expression.receiverOwner(context)
            for (receiver in receiverDispatch.receivers(expression)) {
                val sites = escapeSites(expression, ignore = { terminal ->
                    val property = terminal.parent as? KtProperty
                    property?.classBodyOwner()?.descriptor() == owner && owner != null
                }) { body, terminal ->
                    returnedReceivers.add(ReturnedReceiver(body, terminal, receiver))
                }
                for (site in sites) {
                    addAll(ownerEscapeEvidence(receiver.type, null, site, expression, listOfNotNull(receiver.prerequisite)))
                }
            }
        }

        private fun escapeSites(
            instance: KtExpression,
            ignore: (KtExpression) -> Boolean = { false },
            returned: ((KtNamedFunction, KtExpression) -> Unit)? = null,
        ): Set<KtExpression> = buildSet {
            val pending = ArrayDeque(listOf(instance))
            val seen = mutableSetOf<KtExpression>()
            while (pending.isNotEmpty() && seen.size < MAX_OWNER_VALUES) {
                val value = pending.removeFirst().takeIf(seen::add) ?: continue
                for (terminal in uses.terminals(value)) {
                    val carrier = terminal?.branchResult()
                    val body = terminal?.returnedFrom()
                    if (carrier != null) {
                        pending.addLast(carrier)
                    } else if (body != null && returned != null) {
                        returned(body, terminal)
                    } else if (terminal != null && ignore(terminal)) {
                        continue
                    } else {
                        escapedOwnerSite(value, terminal)?.let(::add)
                    }
                }
            }
            if (pending.any { it !in seen }) add(instance)
        }

        private fun escapedOwnerSite(value: KtExpression, terminal: KtExpression?): KtExpression? =
            if (terminal == null) value else terminal.takeIf { it.isOpaqueOwnerUse() }

        private fun KtExpression.returnedFrom(): KtNamedFunction? {
            val parent = parent
            return when (parent) {
                is KtNamedFunction -> parent.takeIf { it.bodyExpression == this }
                is KtReturnExpression -> {
                    val label = parent.getTargetLabel()
                    if (label == null) {
                        parent.parents.filterIsInstance<KtNamedFunction>().firstOrNull()
                    } else {
                        this@ReceiverReachability.context[BindingContext.LABEL_TARGET, label] as? KtNamedFunction
                    }
                }
                else -> null
            }
        }

        // Calls and references have their own evidence, where dispatch and the lifetime of the handle are known.
        private fun KtExpression.isOpaqueOwnerUse(): Boolean {
            val reference = (parent as? KtCallableReferenceExpression)?.takeIf { it.receiverExpression == this }
            val access = (parent as? KtQualifiedExpression)?.takeIf { it.receiverExpression == this }
            return when {
                reference != null -> false
                uses.observesOnly(this) -> {
                    false
                }
                else -> {
                    access == null || access.hasOpaqueSelector()
                }
            }
        }

        // A resolved selector has its own use site, where the operation and actual receivers are available.
        private fun KtQualifiedExpression.hasOpaqueSelector(): Boolean {
            val selector = selectorExpression as? KtCallExpression ?: return false
            return selector.getResolvedCall(this@ReceiverReachability.context) == null
        }

        private fun DeclarationDescriptor.isInRegion(): Boolean {
            val source = DescriptorToSourceUtils.descriptorToDeclaration(declared())
            return source != null && root.isAncestor(source, strict = false)
        }

        private fun KtExpression.branchResult(): KtExpression? {
            val enclosing = when (val direct = parent) {
                is KtContainerNodeForControlStructureBody, is KtWhenEntry, is KtCatchClause -> direct.parent
                else -> direct
            }
            if (enclosing is KtFunctionLiteral && enclosing.bodyExpression == this) return enclosing.forwardedResult()
            val value = enclosing as? KtExpression
            return value?.takeIf {
                this in it.resultParts() && (it !is KtBlockExpression || !uses.observesOnly(this))
            }
        }

        private fun KtFunctionLiteral.forwardedResult(): KtExpression? {
            val (call, argument) = (parent as? KtLambdaExpression)?.argumentCall() ?: return null
            val bindingContext = this@ReceiverReachability.context
            return call.takeIf {
                it.returnsOnlyLambdaResult(bindingContext) && it.returnsResultOf(argument, bindingContext)
            }?.callValue()
        }

        private fun siteFor(target: KtElement, use: KtElement, source: KtElement = use): UseSite =
            execute(target, null, null, use, source, emptyList()).single()

        private fun execute(
            body: KtElement,
            dispatch: ClassDescriptor?,
            extension: ClassDescriptor?,
            use: KtElement,
            source: KtElement,
            needs: List<ReachabilityActivation>,
        ): List<UseSite> {
            val prerequisites = (guards(use) + guards(source) + guards(body) + needs).toSet()
            return buildList {
                add(UseSite(ReachabilityActivation(body), prerequisites))
                dispatch?.let { add(UseSite(ReachabilityActivation(body, it), prerequisites)) }
                extension?.let { add(UseSite(ReachabilityActivation(body, it, extension = true), prerequisites)) }
            }
        }

        private fun guards(element: KtElement): List<ReachabilityActivation> = prerequisites.getOrPut(element) {
            element.enclosingDeclarations().filter { it in declarations }.map { ReachabilityActivation(it) }
        }
    }

    private fun KtDeclaration.descriptor(): DeclarationDescriptor? = reachabilityDescriptor(this@ReceiverReachability.context)
}

private fun ReceiverValue?.isSuperReceiver(): Boolean =
    this is SuperCallReceiverValue || (this as? ExpressionReceiver)?.expression is KtSuperExpression

private val PASSIVE_OWNER_PROPERTIES = setOf("kotlin.jvm.javaClass")

// A call through a subclass or a generic receiver resolves to a copy. The graph indexes the source declaration.
private fun DeclarationDescriptor.declared(): DeclarationDescriptor =
    ((this as? CallableMemberDescriptor)?.let(DescriptorUtils::unwrapFakeOverride) ?: this).original

// The operator names a convention call at this site would use. Only sites whose calls did not resolve are asked.
private fun KtElement.conventionNames(context: BindingContext): List<String> = when (this) {
    is KtOperationReferenceExpression -> {
        operationNames()
    }
    is KtArrayAccessExpression -> {
        listOf(OperatorNameConventions.GET, OperatorNameConventions.SET)
    }
    is KtForExpression -> {
        listOf(OperatorNameConventions.ITERATOR, OperatorNameConventions.HAS_NEXT, OperatorNameConventions.NEXT)
    }
    is KtDestructuringDeclarationEntry -> {
        val index = (parent as? KtDestructuringDeclaration)?.entries.orEmpty().indexOf(this)
        val isSkipped = index < 0 || nameIdentifier?.text == "_"
        listOf(Name.identifier("component${index + 1}")).takeUnless { isSkipped }.orEmpty()
    }
    is KtProperty -> {
        val getter = delegateDescriptor(context)?.getter
        val isUnresolved = getter != null && context[BindingContext.DELEGATED_PROPERTY_RESOLVED_CALL, getter] == null
        DELEGATE_OPERATORS.takeIf { isUnresolved }.orEmpty()
    }
    is KtCallExpression -> {
        listOf(OperatorNameConventions.INVOKE)
    }
    else -> {
        emptyList()
    }
}.map { it.asString() }

// Identity, short-circuit and equality operators never call a local operator: `equals` is always an override.
private fun KtOperationReferenceExpression.operationNames(): List<Name> {
    val isUnary = parent is KtUnaryExpression
    val token = operationSignTokenType
    val counterpart = token?.let { OperatorConventions.ASSIGNMENT_OPERATION_COUNTERPARTS[it] }
    return listOfNotNull(token, counterpart)
        .filterNot { it in OperatorConventions.NOT_OVERLOADABLE || it in OperatorConventions.EQUALS_OPERATIONS }
        .mapNotNull { OperatorConventions.getNameForOperationSymbol(it, isUnary, !isUnary) }
}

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

private fun KtCallExpression.callValue(): KtExpression =
    (parent as? KtQualifiedExpression)?.takeIf { it.selectorExpression == this } ?: this

private const val MAX_OWNER_VALUES = 64

private val DELEGATE_OPERATORS = listOf(
    OperatorNameConventions.GET_VALUE,
    OperatorNameConventions.SET_VALUE,
    OperatorNameConventions.PROVIDE_DELEGATE,
)
