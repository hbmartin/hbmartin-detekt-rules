package me.haroldmartin.detektrules

import org.jetbrains.kotlin.descriptors.CallableMemberDescriptor
import org.jetbrains.kotlin.descriptors.ClassConstructorDescriptor
import org.jetbrains.kotlin.descriptors.ClassDescriptor
import org.jetbrains.kotlin.descriptors.DeclarationDescriptor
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
import org.jetbrains.kotlin.psi.KtObjectLiteralExpression
import org.jetbrains.kotlin.psi.KtOperationReferenceExpression
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPropertyAccessor
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtReferenceExpression
import org.jetbrains.kotlin.psi.KtSecondaryConstructor
import org.jetbrains.kotlin.psi.KtThisExpression
import org.jetbrains.kotlin.psi.KtUnaryExpression
import org.jetbrains.kotlin.psi.KtWhenEntry
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.psi.psiUtil.isAncestor
import org.jetbrains.kotlin.psi.psiUtil.parents
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.DescriptorToSourceUtils
import org.jetbrains.kotlin.resolve.DescriptorUtils
import org.jetbrains.kotlin.resolve.OverridingUtil
import org.jetbrains.kotlin.resolve.calls.model.ResolvedCall
import org.jetbrains.kotlin.resolve.calls.util.getResolvedCall
import org.jetbrains.kotlin.resolve.descriptorUtil.getAllSuperClassifiers
import org.jetbrains.kotlin.resolve.scopes.receivers.ImplicitReceiver
import org.jetbrains.kotlin.types.error.ErrorUtils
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

    private data class UseSite(val target: KtElement, val prerequisites: Set<KtElement>)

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
        private val hasAccessors = declarations.any { it is KtPropertyAccessor }
        private val externalMembers = declarations.filterIsInstance<KtDeclaration>()
            .filter { it !is KtSecondaryConstructor && !it.hasModifier(KtTokens.PRIVATE_KEYWORD) }
            .filterNot { it is KtPropertyAccessor && it.property.hasModifier(KtTokens.PRIVATE_KEYWORD) }
            .groupBy { it.classBodyOwner()?.descriptor() }
        private val prerequisites = mutableMapOf<KtElement, List<KtElement>>()
        private val reflection = ReflectiveConstruction(context, uses)
        private val reachable = mutableMapOf<Set<KtElement>, Set<KtElement>>()
        private val sites = buildSet {
            elements.forEach { element -> addAll(evidenceAt(element)) }
        }
        private val ready = sites.filter { it.prerequisites.isEmpty() }.map { it.target }
        private val dependents = sites.flatMap { site -> site.prerequisites.map { it to site } }
            .groupBy({ it.first }, { it.second })

        // Every use needs all its enclosing declarations. A declaration needs any one reachable use.
        // A cycle only starts running when a use outside the cycle makes a member reachable.
        fun reachableFrom(executing: Set<KtElement>): Set<KtElement> = reachable.getOrPut(executing) {
            val pending = ArrayDeque(ready + executing)
            val remaining = mutableMapOf<UseSite, Int>()
            buildSet {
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
                    unresolvedDeclaration(element) + overrideEvidence(element)
                }
            }
            is KtObjectLiteralExpression -> {
                ownerEscapeEvidence(element.objectDeclaration.descriptor(), element, element)
            }
            is KtThisExpression -> {
                val owner = context.getType(element)?.run { constructor.declarationDescriptor }
                ownerEscapeEvidence(owner, element, element)
            }
            else -> {
                unresolvedDeclaration(element) + overrideEvidence(element) + callEvidence(element) +
                    accessorEvidence(element)
            }
        }

        // A call on a receiver of a missing type may resolve to an error descriptor rather than to nothing.
        private fun callEvidence(element: KtElement): List<UseSite> {
            val calls = element.resolvedCallsAt(context).filterNot { ErrorUtils.isError(it.resultingDescriptor) }
            return if (calls.isEmpty()) {
                unresolvedReference(element) + conventionEvidence(element)
            } else {
                calls.flatMap { call ->
                    val constructor = call.resultingDescriptor as? ClassConstructorDescriptor
                    val direct = invokedDeclarations(call.resultingDescriptor).map { siteFor(it, element) }
                    // A supertype entry or a delegation call builds an instance its subclass exposes.
                    val instance = (element as? KtCallExpression)?.callValue()
                    direct + ownerEscapeEvidence(constructor?.run { constructedClass.original }, instance, null) +
                        implicitReceiverEvidence(call, element)
                }
            }
        }

        private fun accessorEvidence(element: KtElement): List<UseSite> {
            val name = (element as? KtNameReferenceExpression)?.takeIf { hasAccessors }?.takeUnless {
                (it.parent as? KtCallableReferenceExpression)?.callableReference == it
            } ?: return emptyList()
            val call = name.propertyAccess(context)
            val property = call?.resultingDescriptor as? PropertyDescriptor
            return property?.run { name.usedAccessors(getter, setter, context) }.orEmpty().mapNotNull { accessor ->
                byDescriptor[accessor.declared()]?.let { siteFor(it, name) }
            }
        }

        private fun invokedDeclarations(descriptor: DeclarationDescriptor?): List<KtDeclaration> {
            val owner = (descriptor as? ClassConstructorDescriptor)?.run { byDescriptor[constructedClass.original] }
            return listOfNotNull(descriptor?.run { byDescriptor[declared()] }, owner)
        }

        // A property reference runs the property's custom accessors, or its delegate's operators, when it is invoked.
        private fun referenceEvidence(reference: KtCallableReferenceExpression): List<UseSite> {
            val target = context[BindingContext.REFERENCE_TARGET, reference.callableReference]
            val constructor = target as? ClassConstructorDescriptor
            val property = target as? PropertyDescriptor
            val accessors = listOfNotNull(property?.getter, property?.setter).mapNotNull { byDescriptor[it.declared()] }
            val delegates = property?.delegateCalls(context).orEmpty().flatMap {
                invokedDeclarations(it.resultingDescriptor)
            }
            val targets = invokedDeclarations(target) + accessors + delegates
            return if (targets.isEmpty()) {
                unresolvedReference(reference.callableReference)
            } else {
                uses.referenceUseSites(reference).flatMap { site ->
                    val instance = site?.let(uses::invocation)
                    val use = site ?: reference
                    val escapes = ownerEscapeEvidence(
                        descriptor = constructor?.run { constructedClass.original },
                        value = instance,
                        use = use,
                        source = reference,
                    )
                    targets.asSequence().map { siteFor(it, use, reference) } + escapes.asSequence()
                }.toList()
            }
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
                targets.map { siteFor(it, use, literal) } + escapes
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

        // A virtual call reaches an override once its owner exists and the base member can run. A base member outside
        // the region may run at any time, even from the supertype's constructor.
        private fun overrideEvidence(element: KtElement): List<UseSite> {
            val member = (element as? KtDeclaration)?.takeIf { it in declarations && it.classBodyOwner() != null }
            val overridden = (member?.descriptor() as? CallableMemberDescriptor)?.overriddenDescriptors.orEmpty()
                .flatMap { OverridingUtil.getOverriddenDeclarations(it) }
                .map { it.original }
                .distinct()
            val bases = overridden.mapNotNull { byDescriptor[it] }
            return when {
                member == null || overridden.isEmpty() -> emptyList()
                bases.size < overridden.size -> listOf(siteFor(member, member))
                else -> bases.map { base -> UseSite(member, (guards(member) + base).toSet()) }
            }
        }

        // A call outside the region that receives an owner implicitly, such as `also {}` in an initializer, may keep
        // the owner.
        private fun implicitReceiverEvidence(call: ResolvedCall<*>, element: KtElement): List<UseSite> {
            val isOutside = byDescriptor[call.resultingDescriptor.declared()] == null
            val owners = listOfNotNull(call.dispatchReceiver, call.extensionReceiver)
                .filterIsInstance<ImplicitReceiver>()
                .mapNotNull { it.type.constructor.declarationDescriptor }
            return owners.takeIf { isOutside }.orEmpty().flatMap { ownerEscapeEvidence(it, null, element) }
        }

        // An instance that is not visible here may go anywhere, so it escapes where it is made.
        private fun ownerEscapeEvidence(
            descriptor: DeclarationDescriptor?,
            value: KtExpression?,
            use: KtElement?,
            source: KtElement? = use,
        ): List<UseSite> {
            val members = ownerMembers(descriptor)
            val escapes = when {
                members.isEmpty() -> emptyList()
                value != null -> escapeSites(value).map { it to value }
                else -> listOfNotNull(use?.to(source ?: use))
            }
            return escapes.flatMap { (site, from) -> members.map { siteFor(it, site, from) } }
        }

        // An instance of a subclass also exposes the members it inherits from local superclasses.
        private fun ownerMembers(descriptor: DeclarationDescriptor?): List<KtDeclaration> {
            val classes = (descriptor as? ClassDescriptor)?.run { getAllSuperClassifiers().toList() }
                ?: listOfNotNull(descriptor)
            return classes.flatMap { externalMembers[it.original].orEmpty() }
        }

        private fun escapeSites(instance: KtExpression): Set<KtExpression> = buildSet {
            val pending = ArrayDeque(listOf(instance))
            val seen = mutableSetOf<KtExpression>()
            while (pending.isNotEmpty() && seen.size < MAX_OWNER_VALUES) {
                val value = pending.removeFirst().takeIf(seen::add) ?: continue
                for (terminal in uses.terminals(value)) {
                    val carrier = terminal?.branchResult()
                    if (carrier != null) {
                        pending.addLast(carrier)
                    } else {
                        escapedOwnerSite(value, terminal)?.let(::add)
                    }
                }
            }
            if (pending.any { it !in seen }) add(instance)
        }

        private fun escapedOwnerSite(value: KtExpression, terminal: KtExpression?): KtExpression? =
            if (terminal == null) value else terminal.takeIf { it.isOpaqueOwnerUse() }

        // A bound reference to a callable in this region has its own use sites. One outside it may keep its receiver.
        private fun KtExpression.isOpaqueOwnerUse(): Boolean {
            val reference = (parent as? KtCallableReferenceExpression)?.takeIf { it.receiverExpression == this }
            val access = (parent as? KtQualifiedExpression)?.takeIf { it.receiverExpression == this }
            val bindingContext = this@ReceiverReachability.context
            return when {
                reference != null -> {
                    bindingContext[BindingContext.REFERENCE_TARGET, reference.callableReference]?.isInRegion() != true
                }
                uses.observesOnly(this) -> {
                    false
                }
                else -> {
                    access == null || access.hasOpaqueSelector()
                }
            }
        }

        // A call through an inspectable selector has its own use site. A read of a property outside the region runs
        // code that can keep the receiver only through an extension receiver or a custom or delegated getter.
        private fun KtQualifiedExpression.hasOpaqueSelector(): Boolean {
            val selector = selectorExpression
            val descriptor = selector.getResolvedCall(this@ReceiverReachability.context)?.resultingDescriptor
            val property = descriptor as? PropertyDescriptor
            return when {
                descriptor is ClassConstructorDescriptor || descriptor?.isInRegion() == true -> {
                    false
                }
                property != null -> {
                    property.extensionReceiverParameter != null || property.getter?.runsAccessorCode() != false
                }
                else -> {
                    selector is KtCallExpression
                }
            }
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
            UseSite(target, (guards(use) + guards(source) + guards(target)).toSet())

        private fun guards(element: KtElement): List<KtElement> = prerequisites.getOrPut(element) {
            element.enclosingDeclarations().filter { it in declarations }
        }
    }

    private fun KtDeclaration.descriptor(): DeclarationDescriptor? {
        val bindingContext = this@ReceiverReachability.context
        return when (this) {
            is KtPropertyAccessor -> bindingContext[BindingContext.PROPERTY_ACCESSOR, this]
            is KtSecondaryConstructor -> bindingContext[BindingContext.CONSTRUCTOR, this]
            else -> bindingContext[BindingContext.DECLARATION_TO_DESCRIPTOR, this]
        }?.original
    }
}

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
    else -> false
}

private fun KtElement.classBodyOwner(): KtClassOrObject? {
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
