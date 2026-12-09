package me.haroldmartin.detektrules

import org.jetbrains.kotlin.descriptors.VariableDescriptorWithAccessors
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtArrayAccessExpression
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtDestructuringDeclarationEntry
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtForExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtOperationReferenceExpression
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.DescriptorToSourceUtils
import org.jetbrains.kotlin.resolve.calls.model.ResolvedCall
import org.jetbrains.kotlin.resolve.calls.util.getResolvedCall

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
internal fun KtElement.receiverCalls(bindingContext: BindingContext): Set<ResolvedCall<*>> =
    (sequenceOf(this) + collectDescendantsOfType<KtElement>().asSequence())
        .flatMap { it.receiverCallsAt(bindingContext) }
        .toSet()

private fun KtElement.receiverCallsAt(bindingContext: BindingContext): List<ResolvedCall<*>> = when (this) {
    is KtCallExpression, is KtOperationReferenceExpression -> {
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
        val variable = bindingContext[BindingContext.VARIABLE, this] as? VariableDescriptorWithAccessors
        val provide = variable?.takeIf { isLocal && hasDelegate() }?.let {
            bindingContext[BindingContext.PROVIDE_DELEGATE_RESOLVED_CALL, it]
        }
        listOfNotNull(provide)
    }
    is KtNameReferenceExpression -> {
        localDelegateCalls(bindingContext)
    }
    else -> {
        emptyList()
    }
}

private fun KtNameReferenceExpression.localDelegateCalls(bindingContext: BindingContext): List<ResolvedCall<*>> {
    val variable = referencedVariable(bindingContext) as? VariableDescriptorWithAccessors
    val local = variable?.let(DescriptorToSourceUtils::descriptorToDeclaration) as? KtProperty
    return if (variable == null || local?.isLocal != true || !local.hasDelegate()) {
        emptyList()
    } else {
        usedAccessors(variable.getter, variable.setter, bindingContext).mapNotNull { accessor ->
            bindingContext[BindingContext.DELEGATED_PROPERTY_RESOLVED_CALL, accessor]
        }
    }
}
