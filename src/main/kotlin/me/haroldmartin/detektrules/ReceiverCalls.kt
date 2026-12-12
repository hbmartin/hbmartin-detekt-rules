@file:Suppress("TooManyFunctions")

package me.haroldmartin.detektrules

import org.jetbrains.kotlin.descriptors.ClassConstructorDescriptor
import org.jetbrains.kotlin.descriptors.ClassDescriptor
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.descriptors.PropertyAccessorDescriptor
import org.jetbrains.kotlin.descriptors.PropertyDescriptor
import org.jetbrains.kotlin.descriptors.VariableAccessorDescriptor
import org.jetbrains.kotlin.descriptors.VariableDescriptorWithAccessors
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtAnonymousInitializer
import org.jetbrains.kotlin.psi.KtArrayAccessExpression
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtCallableReferenceExpression
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtClassLiteralExpression
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtConstructorDelegationCall
import org.jetbrains.kotlin.psi.KtDestructuringDeclarationEntry
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtForExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtObjectLiteralExpression
import org.jetbrains.kotlin.psi.KtOperationReferenceExpression
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtSuperTypeCallEntry
import org.jetbrains.kotlin.psi.KtThisExpression
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.DescriptorToSourceUtils
import org.jetbrains.kotlin.resolve.calls.model.ResolvedCall
import org.jetbrains.kotlin.resolve.calls.util.getResolvedCall
import org.jetbrains.kotlin.resolve.scopes.receivers.ImplicitReceiver

internal fun <T> KtNameReferenceExpression.usedAccessors(
    getter: T?,
    setter: T?,
    bindingContext: BindingContext,
): List<T> {
    val reference = generateSequence<KtExpression>(this, KtExpression::outerValueWrapper).lastOrNull()
    val operation = reference?.parent as? KtExpression
    val write = operation?.takeIf { it.writtenTarget() == reference }
    val isAssignment = (write as? KtBinaryExpression)?.operationToken == KtTokens.EQ
    val isWriteBack = when (write) {
        null -> {
            false
        }
        is KtBinaryExpression -> {
            isAssignment || bindingContext[BindingContext.VARIABLE_REASSIGNMENT, write] == true ||
                write.operationReference.getResolvedCall(bindingContext) == null
        }
        else -> {
            true
        }
    }
    return listOfNotNull(getter.takeUnless { isAssignment }, setter.takeIf { isWriteBack })
}

// Resolve explicit calls and the compiler-inserted calls of Kotlin syntax at their execution sites.
internal fun KtExpression.receiverCalls(
    bindingContext: BindingContext,
    uses: ReceiverValueUses,
): Set<ResolvedCall<*>> = (sequenceOf(this) + collectDescendantsOfType<KtElement>().asSequence())
    .filterNot { uses.isInDormantFunction(it, this) }
    .flatMap { it.receiverCallsAt(bindingContext, uses) }
    .toSet()

internal fun KtElement.receiverCallsAt(bindingContext: BindingContext, uses: ReceiverValueUses) = when (this) {
    is KtCallExpression -> {
        val call = getResolvedCall(bindingContext)
        listOfNotNull(call) + call.localConstruction(bindingContext, uses, this)
    }
    is KtObjectLiteralExpression -> {
        objectDeclaration.constructionCalls(bindingContext, uses, this)
    }
    is KtCallableReferenceExpression -> {
        val constructor = callableReference.getResolvedCall(bindingContext).localConstructorClass()
        constructor?.let {
            constructorUses(bindingContext, uses).flatMap { site -> it.constructionCalls(bindingContext, uses, site) }
        }.orEmpty()
    }
    is KtClassLiteralExpression -> {
        reflectiveConstructionCalls(bindingContext, uses)
    }
    is KtProperty -> {
        listOfNotNull(providedDelegate(bindingContext)).takeIf { isLocal }.orEmpty()
    }
    is KtNameReferenceExpression -> {
        delegateCallsAtUse(bindingContext).filter { it.delegateUsesReceiver(bindingContext) }
    }
    is KtSuperTypeCallEntry, is KtConstructorDelegationCall -> {
        emptyList()
    }
    else -> {
        resolvedCallsAt(bindingContext)
    }
}

// Resolve the call at the site without entering bodies or expanding construction.
internal fun KtElement.resolvedCallsAt(bindingContext: BindingContext): List<ResolvedCall<*>> = when (this) {
    is KtCallExpression, is KtOperationReferenceExpression, is KtSuperTypeCallEntry, is KtConstructorDelegationCall -> {
        listOfNotNull(getResolvedCall(bindingContext))
    }
    is KtArrayAccessExpression -> {
        listOfNotNull(
            bindingContext[BindingContext.INDEXED_LVALUE_GET, this],
            bindingContext[BindingContext.INDEXED_LVALUE_SET, this],
        )
    }
    is KtForExpression -> {
        loopRange?.let { range ->
            listOfNotNull(
                bindingContext[BindingContext.LOOP_RANGE_ITERATOR_RESOLVED_CALL, range],
                bindingContext[BindingContext.LOOP_RANGE_HAS_NEXT_RESOLVED_CALL, range],
                bindingContext[BindingContext.LOOP_RANGE_NEXT_RESOLVED_CALL, range],
            )
        }.orEmpty()
    }
    is KtDestructuringDeclarationEntry -> {
        val call = bindingContext[BindingContext.COMPONENT_RESOLVED_CALL, this]
        listOfNotNull(call.takeUnless { nameIdentifier?.text == "_" })
    }
    is KtProperty -> {
        val descriptor = delegateDescriptor(bindingContext)
        listOfNotNull(descriptor?.let { bindingContext[BindingContext.PROVIDE_DELEGATE_RESOLVED_CALL, it] })
    }
    is KtNameReferenceExpression -> {
        delegateCallsAtUse(bindingContext)
    }
    else -> {
        emptyList()
    }
}

internal fun PropertyAccessorDescriptor.runsAccessorCode(): Boolean =
    !isDefault || (DescriptorToSourceUtils.descriptorToDeclaration(correspondingProperty) as? KtProperty)
        ?.hasDelegate() == true

private fun KtProperty.providedDelegate(bindingContext: BindingContext): ResolvedCall<*>? =
    delegateDescriptor(bindingContext)?.run {
        val call = bindingContext[BindingContext.PROVIDE_DELEGATE_RESOLVED_CALL, this]
        call?.takeIf { it.delegateUsesReceiver(bindingContext) }
    }

internal fun KtProperty.delegateDescriptor(bindingContext: BindingContext): VariableDescriptorWithAccessors? =
    (bindingContext[BindingContext.VARIABLE, this] as? VariableDescriptorWithAccessors)?.takeIf { hasDelegate() }

private fun ResolvedCall<*>?.localConstruction(
    context: BindingContext,
    uses: ReceiverValueUses,
    expression: KtExpression,
): List<ResolvedCall<*>> = localConstructorClass()?.constructionCalls(context, uses, expression).orEmpty()

private fun ResolvedCall<*>?.localConstructorClass(): KtClass? {
    val constructor = this?.resultingDescriptor as? ClassConstructorDescriptor
    val source = constructor?.run { DescriptorToSourceUtils.descriptorToDeclaration(constructedClass) } as? KtClass
    return source?.takeIf { it.isLocal }
}

// A null site represents a constructor that may be invoked after the reference escapes.
@Suppress("AvoidMutableCollections")
private fun KtCallableReferenceExpression.constructorUses(
    context: BindingContext,
    uses: ReceiverValueUses,
): Set<KtExpression?> = buildSet {
    val pending = linkedSetOf<KtExpression>(this@constructorUses)
    val seen = mutableSetOf<KtExpression>()
    while (seen.size < MAX_CONSTRUCTOR_CARRIERS) {
        val carrier = pending.firstOrNull() ?: break
        pending.remove(carrier)
        seen.add(carrier)
        for (value in uses.terminals(carrier)) {
            val invocation = value?.let(uses::invocation)
            val packaging = value?.packagingCall(context)
            when {
                invocation != null -> add(invocation)
                packaging != null -> packaging.takeUnless(seen::contains)?.let(pending::add)
                uses.mayUse(value) -> add(null)
            }
        }
    }
    if (pending.isNotEmpty()) add(null)
}

// Reflection on a local class token constructs it where an invocation's result appears, or out of sight.
private fun KtClassLiteralExpression.reflectiveConstructionCalls(
    context: BindingContext,
    uses: ReceiverValueUses,
): List<ResolvedCall<*>> {
    val declaration = localClass(context) ?: return emptyList()
    return ReflectiveConstruction(context, uses).constructions(this)
        .flatMap { site -> declaration.constructionCalls(context, uses, site) }
}

private fun KtExpression.packagingCall(context: BindingContext): KtExpression? {
    val call = argumentCall()?.first
    if (call?.getResolvedCall(context)?.callbackName in PACKAGING_CALLS) return call
    val pair = parent as? KtBinaryExpression
    return pair?.takeIf { it.pairOperands(context)?.any { operand -> operand == this } == true }
}

private const val MAX_CONSTRUCTOR_CARRIERS = 64

// Object literals are constructed in place. A local class's supertype and member delegates run when it is constructed.
private fun KtClassOrObject.constructionCalls(
    context: BindingContext,
    uses: ReceiverValueUses,
    expression: KtExpression?,
): List<ResolvedCall<*>> {
    val isEscaping = expression == null || uses.terminals(expression).any { use ->
        use == null ||
            !uses.isInDormantCode(use, expression) && !use.isMemberPropertyReceiver() && uses.use(use) != null
    }
    return constructionHierarchy(context).flatMap { declaration ->
        val delegates = declaration.declarations.filterIsInstance<KtProperty>().flatMap { property ->
            val provide = listOfNotNull(property.providedDelegate(context))
            if (isEscaping) provide + property.delegateAccessorCalls(context) else provide
        }
        declaration.supertypeCalls(context) + delegates
    }
}

private fun KtExpression.isMemberPropertyReceiver(): Boolean {
    val access = parent as? KtQualifiedExpression
    return access?.receiverExpression == this && access.selectorExpression is KtNameReferenceExpression
}

private fun KtClassOrObject.constructionHierarchy(context: BindingContext): Set<KtClassOrObject> = buildSet {
    val walk = DeepRecursiveFunction<KtClassOrObject, Unit> { declaration ->
        if (add(declaration)) {
            declaration.supertypeCalls(context).mapNotNull { it.localConstructorClass() }.forEach { callRecursive(it) }
        }
    }
    walk(this@constructionHierarchy)
}

// A secondary constructor delegates to a supertype constructor, explicitly or not, or to another of its own class.
private fun KtClassOrObject.supertypeCalls(context: BindingContext): List<ResolvedCall<*>> {
    val entries = superTypeListEntries.filterIsInstance<KtSuperTypeCallEntry>()
    val delegations = secondaryConstructors.mapNotNull { it.getDelegationCallOrNull() }
    return (entries + delegations).mapNotNull { it.getResolvedCall(context) }
}

private fun KtProperty.delegateAccessorCalls(context: BindingContext): List<ResolvedCall<*>> {
    val variable = delegateDescriptor(context)
    return listOfNotNull(variable?.getter, variable?.setter).mapNotNull { it.delegateCall(context) }
}

private fun KtNameReferenceExpression.delegateCallsAtUse(context: BindingContext): List<ResolvedCall<*>> {
    val variable = referencedVariable(context) as? VariableDescriptorWithAccessors
    val isCallableReference = (parent as? KtCallableReferenceExpression)?.callableReference == this
    return variable?.takeUnless { isCallableReference }?.delegateCalls(context) { getter, setter ->
        usedAccessors(getter, setter, context)
    }.orEmpty()
}

// A read through a generic receiver, e.g. `Box<Int>().element`, resolves to a substituted copy. Delegate calls are
// recorded on the declaration's own accessors. By default both accessors count, as for a property reference.
internal fun VariableDescriptorWithAccessors.delegateCalls(
    context: BindingContext,
    accessors: (VariableAccessorDescriptor?, VariableAccessorDescriptor?) -> List<VariableAccessorDescriptor> =
        { getter, setter -> listOfNotNull(getter, setter) },
): List<ResolvedCall<*>> {
    val descriptor = this as? PropertyDescriptor
    val candidates = descriptor?.concreteImplementations()?.filterIsInstance<PropertyDescriptor>() ?: listOf(this)
    return candidates.flatMap { candidate ->
        val original = (candidate as? PropertyDescriptor)?.original ?: candidate
        val source = DescriptorToSourceUtils.descriptorToDeclaration(original) as? KtProperty
        if (source?.hasDelegate() == true) {
            accessors(original.getter, original.setter).mapNotNull {
                context[BindingContext.DELEGATED_PROPERTY_RESOLVED_CALL, it]
            }
        } else {
            emptyList()
        }
    }.distinct()
}

// An accessor with a source body that never uses either receiver cannot publish a registration receiver through it.
private fun ResolvedCall<*>.delegateUsesReceiver(context: BindingContext): Boolean {
    val function = calledFunction()
    val body = function?.bodyExpression ?: return true
    val instance = function.valueParameters.firstOrNull()?.let { context[BindingContext.VALUE_PARAMETER, it] }
    return (sequenceOf(body) + body.collectDescendantsOfType<KtElement>().asSequence()).any { element ->
        val reference = element as? KtNameReferenceExpression
        val call = reference?.propertyAccess(context) ?: element.getResolvedCall(context)
        element is KtThisExpression || (element as? KtProperty)?.hasDelegate() == true ||
            instance != null && reference?.referencedVariable(context) == instance ||
            call?.dispatchReceiver is ImplicitReceiver || call?.extensionReceiver is ImplicitReceiver
    }
}

private fun VariableAccessorDescriptor.delegateCall(context: BindingContext): ResolvedCall<*>? =
    context[BindingContext.DELEGATED_PROPERTY_RESOLVED_CALL, this]?.takeIf { it.delegateUsesReceiver(context) }

// A constructor with opaque initialization could have published its receiver before the scope call.
internal fun ClassConstructorDescriptor.isLocalConstruction(
    bindingContext: BindingContext,
    uses: ReceiverValueUses,
): Boolean {
    val declaration = DescriptorToSourceUtils.descriptorToDeclaration(constructedClass) as? KtClass ?: return false
    val isPlainClass = isPrimary && constructedClass.modality == Modality.FINAL &&
        declaration.superTypeListEntries.isEmpty()
    return isPlainClass && declaration.hasSimpleInitialization(constructedClass, bindingContext, uses)
}

private fun KtClass.hasSimpleInitialization(
    owner: ClassDescriptor,
    bindingContext: BindingContext,
    uses: ReceiverValueUses,
): Boolean {
    val members = declarations
    if (members.any { it is KtAnonymousInitializer }) return false
    val properties = members.filterIsInstance<KtProperty>()
    val initializerReads by lazy(LazyThreadSafetyMode.NONE) {
        properties.flatMap { listOfNotNull(it.initializer, it.delegateExpression) }
            .flatMap { expression ->
                val root = expression as? KtNameReferenceExpression
                listOfNotNull(root) + expression.collectDescendantsOfType<KtNameReferenceExpression>()
            }
            .mapNotNull { it.referencedVariable(bindingContext)?.original }
            .toSet()
    }
    val hasOpaqueInitializer = properties.any { property ->
        val delegate = property.delegateExpression
        val hasOpaqueDelegate = delegate != null && (
            property.standardLazyDelegate(bindingContext) == null ||
                ReceiverExecution(
                    bindingContext = bindingContext,
                    root = delegate,
                    owners = setOf(owner.original),
                    uses = uses,
                ).hasEffect()
            )
        val value = property.initializer
        val isUnreadPrivateValue = property.hasModifier(KtTokens.PRIVATE_KEYWORD) && !property.isVar &&
            bindingContext[BindingContext.VARIABLE, property]?.original !in initializerReads
        hasOpaqueDelegate || value != null && ReceiverExecution(
            bindingContext = bindingContext,
            root = value,
            owners = setOf(owner.original),
            uses = uses,
            unreadPrivateInitializer = value.takeIf { isUnreadPrivateValue },
        ).hasEffect()
    }
    return !hasOpaqueInitializer
}
