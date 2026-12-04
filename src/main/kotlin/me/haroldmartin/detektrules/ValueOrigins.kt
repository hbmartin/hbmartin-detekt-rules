package me.haroldmartin.detektrules

import org.jetbrains.kotlin.builtins.KotlinBuiltIns
import org.jetbrains.kotlin.psi.KtBinaryExpressionWithTypeRHS
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.calls.util.getType

// Each branch must supply a covered value. An unknown leaf or an alias cycle keeps the use-site finding. A cast or
// scope call that is itself covered covers its value, before looking through it to the value it passes along.
internal fun KtExpression.allValueOriginsCovered(
    flow: MutableValueFlow,
    aliases: Set<KtExpression> = emptySet(),
    isCovered: (KtExpression) -> Boolean,
): Boolean {
    val expression = KtPsiUtil.deparenthesize(this) ?: this
    val parts = expression.originAlternatives(flow).filter { it.canSupplyValue(flow.bindingContext) }
    val initializer = expression.stableInitializer(flow.bindingContext)
    val wrapper = expression as? KtBinaryExpressionWithTypeRHS ?: expression.valueCall()?.takeIf {
        it.returnsUnchangedReceiver(flow.bindingContext) || it.returnsOnlyLambdaResult(flow.bindingContext)
    }
    return when {
        wrapper != null && isCovered(wrapper) -> {
            true
        }
        parts.isNotEmpty() -> {
            parts.all { it.allValueOriginsCovered(flow, aliases, isCovered) }
        }
        isCovered(expression) -> {
            true
        }
        initializer != null && aliases.size < MAX_ALIAS_STEPS && expression !in aliases -> {
            initializer.allValueOriginsCovered(flow, aliases + expression, isCovered)
        }
        else -> {
            false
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
