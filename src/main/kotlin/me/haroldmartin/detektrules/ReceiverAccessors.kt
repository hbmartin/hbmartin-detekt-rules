package me.haroldmartin.detektrules

import org.jetbrains.kotlin.descriptors.PropertyAccessorDescriptor
import org.jetbrains.kotlin.descriptors.PropertyDescriptor
import org.jetbrains.kotlin.descriptors.PropertyGetterDescriptor
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtCallableReferenceExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFunctionLiteral
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtThisExpression
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.DescriptorToSourceUtils
import org.jetbrains.kotlin.resolve.scopes.receivers.ExpressionReceiver
import org.jetbrains.kotlin.resolve.scopes.receivers.ImplicitReceiver
import org.jetbrains.kotlin.resolve.scopes.receivers.ReceiverValue

// The accessors a reference to this property runs: `=` runs only the setter, while `+=`, `++`, and `--` run both.
internal fun KtNameReferenceExpression.usedAccessors(property: PropertyDescriptor): List<PropertyAccessorDescriptor> {
    val reference = generateSequence<KtExpression>(this, KtExpression::outerValueWrapper).lastOrNull()
    val operation = reference?.parent as? KtExpression
    val isWritten = reference != null && operation?.writtenTarget() == reference
    val isAssigned = isWritten && (operation as? KtBinaryExpression)?.operationToken == KtTokens.EQ
    return listOfNotNull(property.getter.takeUnless { isAssigned }, property.setter.takeIf { isWritten })
}

// An accessor can pass on its receiver only through its body, or through a delegate other than a standard `lazy`
// whose initializer leaves the receiver alone. An accessor without source could do anything.
internal fun PropertyAccessorDescriptor.mayExposeReceiver(
    bindingContext: BindingContext,
    visited: Set<PropertyAccessorDescriptor> = emptySet(),
): Boolean {
    val property = DescriptorToSourceUtils.descriptorToDeclaration(correspondingProperty.original) as? KtProperty
    val accessor = if (this is PropertyGetterDescriptor) property?.getter else property?.setter
    val seen = visited + original
    return when {
        isDefault || original in visited -> {
            false
        }
        property == null || visited.size >= MAX_ALIAS_STEPS -> {
            true
        }
        property.hasDelegate() -> {
            property.standardLazyDelegate(bindingContext)?.passesReceiver(bindingContext, seen) != false
        }
        else -> {
            accessor?.bodyExpression?.passesReceiver(bindingContext, seen) == true
        }
    }
}

// A bare `this`, a call on the accessor's receiver, or a property of it whose own accessors pass the receiver on.
private fun KtExpression.passesReceiver(
    bindingContext: BindingContext,
    visited: Set<PropertyAccessorDescriptor>,
): Boolean {
    val hasBareThis = collectDescendantsOfType<KtThisExpression>().any { value ->
        val target = bindingContext[BindingContext.THIS_REFERENCE_TARGET, value.instanceReference]
        val owner = target?.run { DescriptorToSourceUtils.descriptorToDeclaration(containingDeclaration) }
        owner !is KtFunctionLiteral && !value.isQualifiedReceiver()
    }
    return hasBareThis || collectDescendantsOfType<KtNameReferenceExpression>().any { reference ->
        reference.passesReceiver(bindingContext, visited)
    }
}

private fun KtNameReferenceExpression.passesReceiver(
    bindingContext: BindingContext,
    visited: Set<PropertyAccessorDescriptor>,
): Boolean {
    val call = propertyAccess(bindingContext)
    val receivers = listOfNotNull(call?.dispatchReceiver, call?.extensionReceiver)
    val property = call?.resultingDescriptor as? PropertyDescriptor
    // Functions and callable references can keep the receiver, so only a property's accessors are followed.
    val accessors = property?.takeUnless { parent is KtCallableReferenceExpression }?.let { usedAccessors(it) }
    return receivers.any { it.isAccessorReceiver(bindingContext) } &&
        (accessors == null || accessors.any { it.mayExposeReceiver(bindingContext, visited) })
}

// The accessor's own receiver, implicit or `this`, rather than the receiver of a lambda inside the accessor.
private fun ReceiverValue.isAccessorReceiver(bindingContext: BindingContext): Boolean {
    val isThis = this is ImplicitReceiver || (this as? ExpressionReceiver)?.expression is KtThisExpression
    return isThis && scopeLiteral(bindingContext) == null
}

internal fun KtExpression.isQualifiedReceiver(): Boolean =
    (parent as? KtQualifiedExpression)?.receiverExpression == this
