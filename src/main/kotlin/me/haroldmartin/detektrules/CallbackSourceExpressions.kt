package me.haroldmartin.detektrules

import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtBinaryExpressionWithTypeRHS
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtCallableReferenceExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtIfExpression
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtTryExpression
import org.jetbrains.kotlin.psi.KtWhenExpression
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.calls.model.ResolvedCall
import org.jetbrains.kotlin.resolve.calls.util.getResolvedCall
import org.jetbrains.kotlin.resolve.sam.SamConstructorDescriptor
import org.jetbrains.kotlin.resolve.scopes.receivers.ExpressionReceiver

internal fun KtExpression.callbackFunction(context: BindingContext): KtFunction? = when (this) {
    is KtLambdaExpression -> functionLiteral
    is KtNamedFunction -> this
    is KtCallableReferenceExpression -> callableReference.getResolvedCall(context)?.calledFunction()
    else -> null
}

internal fun KtExpression.callbackInputs(isContained: Boolean, context: BindingContext): List<KtExpression> =
    when (this) {
        is KtCallExpression -> {
            val call = getResolvedCall(context)
            call?.inputs(isContained, context).orEmpty() + valueArguments.filter { returnsResultOf(it, context) }
                .flatMap { it.lambdaLiteral()?.resultExpressions(context).orEmpty() }
        }
        is KtBinaryExpression -> {
            binaryInputs(isContained, context)
        }
        is KtQualifiedExpression -> {
            listOfNotNull(selectorExpression)
        }
        is KtBinaryExpressionWithTypeRHS -> {
            listOf(left)
        }
        is KtBlockExpression -> {
            listOfNotNull(statements.lastOrNull())
        }
        is KtIfExpression -> {
            listOfNotNull(then, `else`)
        }
        is KtWhenExpression -> {
            entries.mapNotNull { it.expression }
        }
        is KtTryExpression -> {
            listOf(tryBlock) + catchClauses.mapNotNull { it.catchBody }
        }
        else -> {
            emptyList()
        }
    }

private fun ResolvedCall<*>.inputs(isContained: Boolean, context: BindingContext): List<KtExpression> = when {
    isContained && callbackName in PACKAGING_CALLS -> {
        arguments() + listOfNotNull((extensionReceiver as? ExpressionReceiver)?.expression)
    }
    resultingDescriptor.original is SamConstructorDescriptor -> {
        arguments()
    }
    isContained && (isSequenceStage || callbackName in DEFERRED_CALLS) -> {
        sequenceInputs(context)
    }
    else -> {
        emptyList()
    }
}

private fun KtBinaryExpression.binaryInputs(isContained: Boolean, context: BindingContext): List<KtExpression> = when {
    operationToken == KtTokens.ELVIS -> {
        listOfNotNull(left, right)
    }
    isContained && operationToken in KtTokens.AUGMENTED_ASSIGNMENTS -> {
        listOfNotNull(left, right.takeIf { retainsCompoundOperand(context) })
    }
    isContained -> {
        pairOperands(context).orEmpty().filterNotNull()
    }
    else -> {
        emptyList()
    }
}

private fun ResolvedCall<*>.sequenceInputs(context: BindingContext): List<KtExpression> {
    val arguments = valueArguments.filterKeys { it.original.type.fqNameString == SEQUENCE }
    val upstream = arguments.values.flatMap { it.arguments }.mapNotNull { it.getArgumentExpression() }
    val receiver = expressionReceiver.takeIf { extensionReceiver?.run { type.fqNameString } == SEQUENCE }
    return listOfNotNull(receiver) + callbackArguments(context) + upstream
}
