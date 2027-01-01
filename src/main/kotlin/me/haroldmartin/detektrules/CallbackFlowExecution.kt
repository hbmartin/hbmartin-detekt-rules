package me.haroldmartin.detektrules

import com.intellij.psi.PsiElement
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.resolution.KaFunctionCall
import org.jetbrains.kotlin.analysis.api.resolution.symbol
import org.jetbrains.kotlin.analysis.api.symbols.KaFunctionSymbol
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtObjectDeclaration
import org.jetbrains.kotlin.psi.KtPropertyAccessor
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtValueArgument
import org.jetbrains.kotlin.psi.psiUtil.parents

// A named class, method or accessor is a separate body. Object literals run their initializers when created.
internal fun KaSession.isInCallbackFlow(call: KtCallExpression): Boolean {
    val callbacks = call.parents.takeWhile { !it.isDeferredDeclaration() }.filter {
        it is KtLambdaExpression || it is KtNamedFunction
    }.filterIsInstance<KtExpression>()
    for (callback in callbacks) {
        val association = callback.argumentCall()
        val site = association?.first
        val resolved = site?.let { resolvedFunctionCall(it) }
        val parameter = resolved?.parameterNameFor(association.second)
        val symbol = resolved?.symbol
        if (symbol?.flowOperatorName == "callbackFlow" && parameter == BLOCK) return true
        val isKnown = site != null && symbol != null && parameter != null && runsKnownCallback(site, symbol, parameter)
        if (!isKnown && !isCalledInPlace(callback)) break
    }
    return false
}

private fun KaFunctionCall<*>.parameterNameFor(argument: KtValueArgument): String? =
    valueArgumentMapping[argument.getArgumentExpression()]?.run { symbol.name.asString() }

private fun PsiElement.isDeferredDeclaration(): Boolean = when (this) {
    is KtNamedFunction -> name != null
    is KtPropertyAccessor -> true
    is KtClassOrObject -> (this as? KtObjectDeclaration)?.isObjectLiteral() != true
    else -> false
}

// The callback must be bound to an executing parameter. A suspend call like `send` can take a lambda as data.
private fun KaSession.runsKnownCallback(site: KtCallExpression, symbol: KaFunctionSymbol, parameter: String): Boolean {
    val operator = symbol.flowOperatorName
    val isEagerCoroutine = parameter == BLOCK && symbol.fqNameString in EAGER_COROUTINE_CALLBACKS
    val isFlowCollector = parameter == "collector" && matchesOrOverrides(symbol, FLOW_COLLECT)
    val isTerminal = TERMINAL_PARAMETERS[operator] == parameter || isFlowCollector
    val isCollectedOperator = INTERMEDIATE_PARAMETERS[operator] == parameter && isCollected(site)
    return isEagerCoroutine || isTerminal || isCollectedOperator
}

// Follow the returned Flow as the receiver of known operators until this same expression starts collection.
private fun KaSession.isCollected(site: KtCallExpression): Boolean {
    for (next in generateSequence(site.nextReceiverCall(), KtCallExpression::nextReceiverCall)) {
        val symbol = resolvedFunction(next)
        val name = symbol?.flowOperatorName
        if (name in FLOW_TERMINALS || symbol?.let { matchesOrOverrides(it, FLOW_COLLECT) } == true) return true
        if (name !in FLOW_CHAIN_OPERATORS) break
    }
    return false
}

private fun KtCallExpression.nextReceiverCall(): KtCallExpression? {
    val value = generateSequence<KtExpression>(this) { it.outerValueWrapper() }.lastOrNull() ?: return null
    return (value.parent as? KtQualifiedExpression)?.takeIf { it.receiverExpression == value }
        ?.selectorExpression as? KtCallExpression
}

private val KaFunctionSymbol.flowOperatorName: String?
    get() = fqNameString?.takeIf { it.startsWith(FLOW_PREFIX) }?.removePrefix(FLOW_PREFIX)

private const val FLOW_PREFIX = "kotlinx.coroutines.flow."
private val FLOW_COLLECT = setOf("${FLOW_PREFIX}Flow.collect")

private const val ACTION = "action"
private const val BLOCK = "block"
private const val OPERATION = "operation"
private const val PREDICATE = "predicate"
private const val TRANSFORM = "transform"

private val EAGER_COROUTINE_CALLBACKS = setOf(
    "kotlinx.coroutines.async",
    "kotlinx.coroutines.channels.awaitClose",
    "kotlinx.coroutines.coroutineScope",
    "kotlinx.coroutines.launch",
    "kotlinx.coroutines.supervisorScope",
    "kotlinx.coroutines.withContext",
)

private val TERMINAL_PARAMETERS = mapOf(
    "collect" to ACTION,
    "collectIndexed" to ACTION,
    "collectLatest" to ACTION,
    "count" to PREDICATE,
    "first" to PREDICATE,
    "firstOrNull" to PREDICATE,
    "fold" to OPERATION,
    "reduce" to OPERATION,
)

private val FLOW_TERMINALS = TERMINAL_PARAMETERS.keys + setOf(
    "last",
    "lastOrNull",
    "launchIn",
    "single",
    "singleOrNull",
    "toCollection",
    "toList",
    "toSet",
)

private val INTERMEDIATE_PARAMETERS = mapOf(
    "catch" to ACTION,
    "channelFlow" to BLOCK,
    "dropWhile" to PREDICATE,
    "filter" to PREDICATE,
    "filterNot" to PREDICATE,
    "flow" to BLOCK,
    "map" to TRANSFORM,
    "mapLatest" to TRANSFORM,
    "mapNotNull" to TRANSFORM,
    "onCompletion" to ACTION,
    "onEach" to ACTION,
    "onEmpty" to ACTION,
    "onStart" to ACTION,
    "retry" to PREDICATE,
    "retryWhen" to PREDICATE,
    "takeWhile" to PREDICATE,
    TRANSFORM to TRANSFORM,
    "transformLatest" to TRANSFORM,
    "transformWhile" to TRANSFORM,
)

private val FLOW_CHAIN_OPERATORS = INTERMEDIATE_PARAMETERS.keys + setOf(
    "buffer", "cancellable", "conflate", "distinctUntilChanged", "drop", "filterIsInstance", "filterNotNull",
    "flowOn", "take", "withIndex",
)
