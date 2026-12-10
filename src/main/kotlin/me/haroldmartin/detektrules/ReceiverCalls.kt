@file:Suppress("TooManyFunctions")

package me.haroldmartin.detektrules

import org.jetbrains.kotlin.descriptors.ClassConstructorDescriptor
import org.jetbrains.kotlin.descriptors.PropertyAccessorDescriptor
import org.jetbrains.kotlin.descriptors.PropertyDescriptor
import org.jetbrains.kotlin.descriptors.VariableAccessorDescriptor
import org.jetbrains.kotlin.descriptors.VariableDescriptorWithAccessors
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtArrayAccessExpression
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtCallableReferenceExpression
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtClassOrObject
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
import org.jetbrains.kotlin.resolve.DescriptorUtils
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
internal fun KtElement.receiverCalls(bindingContext: BindingContext): Set<ResolvedCall<*>> {
    val uses = ReceiverValueUses(bindingContext)
    return (sequenceOf(this) + collectDescendantsOfType<KtElement>().asSequence())
        .flatMap { it.receiverCallsAt(bindingContext, uses) }
        .toSet()
}

private fun KtElement.receiverCallsAt(bindingContext: BindingContext, uses: ReceiverValueUses) = when (this) {
    is KtCallExpression -> {
        val call = getResolvedCall(bindingContext)
        listOfNotNull(call) + call.localConstruction(bindingContext, uses, this)
    }
    is KtObjectLiteralExpression -> {
        objectDeclaration.constructionCalls(bindingContext, uses, this)
    }
    is KtCallableReferenceExpression -> {
        callableReference.getResolvedCall(bindingContext).localConstruction(bindingContext, uses, this)
    }
    is KtOperationReferenceExpression -> {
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
        listOfNotNull(bindingContext[BindingContext.COMPONENT_RESOLVED_CALL, this])
    }
    is KtProperty -> {
        listOfNotNull(providedDelegate(bindingContext)).takeIf { isLocal }.orEmpty()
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

private fun KtProperty.delegateDescriptor(bindingContext: BindingContext): VariableDescriptorWithAccessors? =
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

// Object literals are constructed in place. A local class's supertype and member delegates run when it is constructed.
private fun KtClassOrObject.constructionCalls(
    context: BindingContext,
    uses: ReceiverValueUses,
    expression: KtExpression,
): List<ResolvedCall<*>> {
    val isEscaping = uses.terminals(expression).any { use ->
        use == null || !use.isMemberPropertyReceiver() && uses.use(use) != null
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
    // A read through a generic receiver, e.g. `Box<Int>().element`, resolves to a substituted copy. Delegate calls are
    // recorded on the declaration's own accessors.
    val descriptor = (variable as? PropertyDescriptor)?.let { DescriptorUtils.unwrapFakeOverride(it).original }
        ?: variable
    val source = descriptor?.let(DescriptorToSourceUtils::descriptorToDeclaration) as? KtProperty
    val isCallableReference = (parent as? KtCallableReferenceExpression)?.callableReference == this
    return if (descriptor == null || source?.hasDelegate() != true || isCallableReference) {
        emptyList()
    } else {
        usedAccessors(descriptor.getter, descriptor.setter, context).mapNotNull { it.delegateCall(context) }
    }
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
