package me.haroldmartin.detektrules

import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtArrayAccessExpression
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtOperationReferenceExpression
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.resolve.BindingContext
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

// The calls an element makes: ordinary calls, and the operator, infix, and indexing calls that conventions run,
// any of which can be a member extension called on an implicit receiver.
internal fun KtElement.receiverCalls(bindingContext: BindingContext): List<ResolvedCall<*>> {
    val calls = collectDescendantsOfType<KtCallExpression>() +
        collectDescendantsOfType<KtOperationReferenceExpression>()
    val indexed = collectDescendantsOfType<KtArrayAccessExpression>().flatMap { access ->
        listOfNotNull(
            bindingContext[BindingContext.INDEXED_LVALUE_GET, access],
            bindingContext[BindingContext.INDEXED_LVALUE_SET, access],
        )
    }
    return calls.mapNotNull { it.getResolvedCall(bindingContext) } + indexed
}
