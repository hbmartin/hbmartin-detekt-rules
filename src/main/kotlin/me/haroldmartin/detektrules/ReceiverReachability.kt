package me.haroldmartin.detektrules

import org.jetbrains.kotlin.descriptors.ClassConstructorDescriptor
import org.jetbrains.kotlin.descriptors.ClassDescriptor
import org.jetbrains.kotlin.descriptors.DeclarationDescriptor
import org.jetbrains.kotlin.descriptors.PropertyDescriptor
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtAnonymousInitializer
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
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtExpression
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
import org.jetbrains.kotlin.psi.KtWhenEntry
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.psi.psiUtil.isAncestor
import org.jetbrains.kotlin.psi.psiUtil.parents
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.calls.util.getResolvedCall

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
        private val byName = byDescriptor.values.filterIsInstance<KtNamedDeclaration>().groupBy { it.name }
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
                    unresolvedDeclaration(element)
                }
            }
            is KtObjectLiteralExpression -> {
                ownerEscapeEvidence(element.objectDeclaration.descriptor(), element)
            }
            else -> {
                unresolvedDeclaration(element) + callEvidence(element) + accessorEvidence(element)
            }
        }

        private fun callEvidence(element: KtElement): List<UseSite> {
            val calls = element.resolvedCallsAt(context)
            return if (calls.isEmpty()) {
                unresolvedReference(element)
            } else {
                calls.flatMap { call ->
                    val constructor = call.resultingDescriptor as? ClassConstructorDescriptor
                    val direct = invokedDeclarations(call.resultingDescriptor).map { siteFor(it, element) }
                    val instance = (element as? KtCallExpression)?.callValue()
                    direct + ownerEscapeEvidence(constructor?.run { constructedClass.original }, instance)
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
                byDescriptor[accessor.original]?.let { siteFor(it, name) }
            }
        }

        private fun invokedDeclarations(descriptor: DeclarationDescriptor?): List<KtDeclaration> {
            val owner = (descriptor as? ClassConstructorDescriptor)?.run { byDescriptor[constructedClass.original] }
            return listOfNotNull(descriptor?.run { byDescriptor[original] }, owner)
        }

        private fun referenceEvidence(reference: KtCallableReferenceExpression): List<UseSite> {
            val target = context[BindingContext.REFERENCE_TARGET, reference.callableReference]
            val constructor = target as? ClassConstructorDescriptor
            val property = target as? PropertyDescriptor
            val targets = invokedDeclarations(target) + listOfNotNull(property?.getter, property?.setter)
                .mapNotNull { byDescriptor[it.original] }
            return if (targets.isEmpty()) {
                unresolvedReference(reference.callableReference)
            } else {
                uses.referenceUseSites(reference).flatMap { site ->
                    val instance = site?.let(uses::invocation)
                    targets.asSequence().map { siteFor(it, site ?: reference, reference) } +
                        ownerEscapeEvidence(constructor?.run { constructedClass.original }, instance).asSequence()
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
                targets.map { siteFor(it, site.use ?: literal, literal) } +
                    ownerEscapeEvidence(descriptor, site.instance)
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
            return byName[name].orEmpty().filter { declaration ->
                declaration.classBodyOwner() != null || declaration.parent.isAncestor(element, strict = false)
            }.map { siteFor(it, element) }
        }

        private fun ownerEscapeEvidence(descriptor: DeclarationDescriptor?, value: KtExpression?): List<UseSite> {
            val members = externalMembers[descriptor].orEmpty()
            if (descriptor == null || members.isEmpty() || value == null) return emptyList()
            return escapeSites(value).flatMap { site -> members.map { siteFor(it, site, value) } }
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

        private fun KtExpression.isOpaqueOwnerUse(): Boolean {
            val isBoundReference = (parent as? KtCallableReferenceExpression)?.receiverExpression == this
            if (isBoundReference || uses.observesOnly(this)) return false
            val access = (parent as? KtQualifiedExpression)?.takeIf { it.receiverExpression == this }
            return access == null || access.hasOpaqueSelector()
        }

        // A call through an inspectable selector has its own use site. A simple property read needs no escape.
        private fun KtQualifiedExpression.hasOpaqueSelector(): Boolean {
            val selector = selectorExpression
            val call = selector.getResolvedCall(this@ReceiverReachability.context)
            val descriptor = call?.run { resultingDescriptor.original }
            return selector is KtCallExpression && descriptor?.let(byDescriptor::get) == null &&
                descriptor !is ClassConstructorDescriptor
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
