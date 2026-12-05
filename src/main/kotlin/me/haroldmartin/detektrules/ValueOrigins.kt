package me.haroldmartin.detektrules

import org.jetbrains.kotlin.builtins.KotlinBuiltIns
import org.jetbrains.kotlin.psi.KtBinaryExpressionWithTypeRHS
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFunctionLiteral
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtThisExpression
import org.jetbrains.kotlin.psi.psiUtil.getQualifiedExpressionForSelector
import org.jetbrains.kotlin.psi.psiUtil.parents
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.calls.util.getResolvedCall
import org.jetbrains.kotlin.resolve.calls.util.getType
import org.jetbrains.kotlin.resolve.descriptorUtil.fqNameSafe

// Each branch must supply a covered value. An unknown leaf or an alias cycle keeps the use-site finding. A cast or
// scope call that is itself covered covers its value, before looking through it to the value it passes along. The
// it/this a forwarding scope call returns is covered on its own only by `isCoveredInput`, or else through its input.
internal fun KtExpression.allValueOriginsCovered(
    flow: MutableValueFlow,
    aliases: Set<KtExpression> = emptySet(),
    isCoveredInput: (KtExpression) -> Boolean = { false },
    isCovered: (KtExpression) -> Boolean,
): Boolean {
    val expression = KtPsiUtil.deparenthesize(this) ?: this
    val parts = expression.originAlternatives(flow).filter { it.canSupplyValue(flow.bindingContext) }
    val scopeInput = expression.forwardedScopeInput(flow.bindingContext)
    val initializer = scopeInput ?: expression.stableInitializer(flow.bindingContext)
    val wrapper = expression as? KtBinaryExpressionWithTypeRHS ?: expression.valueCall()?.takeIf {
        it.returnsUnchangedReceiver(flow.bindingContext) || it.returnsOnlyLambdaResult(flow.bindingContext)
    }
    return when {
        wrapper != null && isCovered(wrapper) -> {
            true
        }
        parts.isNotEmpty() -> {
            parts.all { part ->
                part.allValueOriginsCovered(
                    flow = flow,
                    aliases = aliases,
                    isCoveredInput = isCoveredInput,
                    isCovered = isCovered,
                )
            }
        }
        if (scopeInput == null) isCovered(expression) else isCoveredInput(expression) -> {
            true
        }
        initializer != null && aliases.size < MAX_ALIAS_STEPS && expression !in aliases -> {
            initializer.allValueOriginsCovered(
                flow = flow,
                aliases = aliases + expression,
                isCoveredInput = isCoveredInput,
                isCovered = isCovered,
            )
        }
        else -> {
            false
        }
    }
}

// The it/this returned by a forwarding scope call stands for the input, which may have no finding of its own.
private fun KtExpression.forwardedScopeInput(bindingContext: BindingContext): KtExpression? {
    if (this !is KtNameReferenceExpression && this !is KtThisExpression) return null

    val function = parents.filterIsInstance<KtFunctionLiteral>().firstOrNull { literal ->
        bindingContext[BindingContext.FUNCTION, literal]?.let { directlyRefersToReceiverOf(it, bindingContext) } == true
    }
    val call = (function?.parent as? KtLambdaExpression)?.argumentCall()?.first
    val resolved = call?.getResolvedCall(bindingContext)
    return when (resolved?.run { resultingDescriptor.original.fqNameSafe.asString() }) {
        "kotlin.let", "kotlin.run" -> {
            call.getQualifiedExpressionForSelector()?.receiverExpression
        }
        "kotlin.with" -> {
            resolved.valueArgumentsByIndex?.firstOrNull()?.run { arguments.singleOrNull()?.getArgumentExpression() }
        }
        else -> {
            null
        }
    }
}

private fun KtExpression.originAlternatives(flow: MutableValueFlow): List<KtExpression> = when (this) {
    is KtQualifiedExpression -> {
        val selector = selectorExpression as? KtCallExpression
        val isReceiverReturned = selector?.returnsUnchangedReceiver(flow.bindingContext)
        listOfNotNull(if (isReceiverReturned == true) receiverExpression else selectorExpression)
    }
    is KtCallExpression -> {
        if (returnsOnlyLambdaResult(flow.bindingContext)) valueParts(flow) else emptyList()
    }
    else -> {
        valueParts(flow)
    }
}

internal fun KtExpression.canSupplyValue(bindingContext: BindingContext): Boolean =
    getType(bindingContext)?.let(KotlinBuiltIns::isNothingOrNullableNothing) != true
