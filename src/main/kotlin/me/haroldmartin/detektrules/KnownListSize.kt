package me.haroldmartin.detektrules

import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.resolution.successfulFunctionCallOrNull
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression

// Track a lower bound, not the number of arguments: a spread may supply zero elements.
// Only follow resolved Kotlin operations that return one element per input element.
internal fun KaSession.hasKnownIndex(source: KtExpression?, index: Int): Boolean = when {
    index < 0 -> false
    index == 0 && isKnownNonEmpty(source) -> true
    else -> index < minimumListSize(source, 0)
}

private fun KaSession.minimumListSize(source: KtExpression?, depth: Int): Int {
    val value = source?.takeIf { depth < MAX_DEFINITION_DEPTH }?.let(KtPsiUtil::safeDeparenthesize) ?: return 0
    val qualified = value as? KtQualifiedExpression
    val call = (qualified?.selectorExpression ?: value) as? KtCallExpression
    val definition = if (call == null) definitionOf(value) else value
    val name = call?.let { resolvedFunction(it)?.fqNameString }
    return when {
        call != null && name == "kotlin.collections.listOf" -> guaranteedElements(call)
        name in SIZE_PRESERVING -> minimumListSize(qualified?.receiverExpression, depth + 1)
        definition != value && keepsSize(value) -> minimumListSize(definition, depth + 1)
        else -> 0
    }
}

internal fun KaSession.keepsSize(value: KtExpression): Boolean =
    value.expressionType?.let { hasFixedSize(effectiveTypeOf(value, it)) } == true &&
        !isCheckedAsMutable(access = value, receiver = value)

private val SIZE_PRESERVING = setOf(
    "kotlin.collections.sorted",
    "kotlin.collections.sortedBy",
    "kotlin.collections.reversed",
    "kotlin.collections.map",
)

// A spread argument can be empty, and so can an array that is passed whole to the vararg parameter by its name, as in
// `listOf(elements = emptyArray())`.
internal fun KaSession.guaranteedElements(call: KtCallExpression): Int {
    val mapping = call.resolveToCall()?.successfulFunctionCallOrNull()?.valueArgumentMapping.orEmpty()
    return call.valueArguments.count { argument ->
        val parameter = argument.getArgumentExpression()?.let { mapping[it] }
        val isWholeArray = argument.isNamed() && parameter?.run { symbol.isVararg } == true
        !argument.isSpread && !isWholeArray
    }
}
