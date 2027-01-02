package me.haroldmartin.detektrules

import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.resolution.KaExplicitReceiverValue
import org.jetbrains.kotlin.analysis.api.resolution.KaFunctionCall
import org.jetbrains.kotlin.analysis.api.resolution.symbol
import org.jetbrains.kotlin.analysis.api.symbols.KaFunctionSymbol
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtCatchClause
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFunctionLiteral
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtThisExpression
import org.jetbrains.kotlin.psi.KtTryExpression

private enum class FlowRole {
    SOURCE,
    ELEMENT,
}

// A dropped Flow does not run. Other uses might collect it. Keep separate visits for a Flow used as a source
// and the same Flow emitted as an element, so repeated aliases cannot multiply the paths.
internal fun KaSession.mayBeCollected(flow: KtExpression): Boolean {
    @Suppress("AvoidMutableCollections")
    val followed = mutableSetOf<Pair<KtProperty, FlowRole>>()

    fun isUsed(expression: KtExpression, role: FlowRole, steps: Int): Boolean {
        if (steps == 0) return true
        val value = expression.wholeResult
        val consumer = value.consumingCall()
        val variable = (value.parent as? KtProperty)?.takeIf { it.isLocal && !it.isVar && it.initializer == value }
        return when {
            consumer != null -> followsConsumer(consumer, role) { result, nextRole ->
                isUsed(result, nextRole, steps - 1)
            }

            variable != null -> followed.add(variable to role) && usesOf(variable).any { isUsed(it, role, steps - 1) }

            else -> value.isUsedAsExpression
        }
    }
    return isUsed(flow, FlowRole.SOURCE, MAX_FLOW_STEPS)
}

private fun KaSession.followsConsumer(
    site: KtCallExpression,
    role: FlowRole,
    follow: (KtExpression, FlowRole) -> Boolean,
): Boolean {
    val call = resolvedFunctionCall(site) ?: return true
    val callee = call.symbol
    val name = callee.fqNameString
    return when {
        role == FlowRole.ELEMENT -> followsEmittedFlow(site, call, follow)
        name == FLOW_OF -> follow(site, FlowRole.ELEMENT)
        matchesOrOverrides(callee, FLOW_EMIT) -> followsEmission(site, call, follow)
        wrapsFlow(call) -> follow(site, FlowRole.SOURCE)
        else -> true
    }
}

// Collecting the outer Flow can drop the element, return it intact, or collect it by flattening.
// Other operators may use the element when they run, so an unused cold result still matters.
private fun KaSession.followsEmittedFlow(
    site: KtCallExpression,
    call: KaFunctionCall<*>,
    follow: (KtExpression, FlowRole) -> Boolean,
): Boolean {
    val callee = call.symbol
    return when (callee.fqNameString) {
        "$FLOW_PACKAGE.collect" -> callee.valueParameters.isNotEmpty()
        "$FLOW_PACKAGE.first" -> callee.valueParameters.isNotEmpty() || follow(site, FlowRole.SOURCE)
        "$FLOW_PACKAGE.emitAll" -> followsEmission(site, call, follow)
        in ELEMENT_FORWARDERS, in SHARING_OPERATORS -> follow(site, FlowRole.ELEMENT)
        else -> !wrapsFlow(call) || follow(site, FlowRole.SOURCE)
    }
}

// A call on a different collector can do something else with the value. Follow only the receiver
// supplied to the block of the standard cold builder.
private fun KaSession.followsEmission(
    site: KtCallExpression,
    call: KaFunctionCall<*>,
    follow: (KtExpression, FlowRole) -> Boolean,
): Boolean {
    val written = ((call.extensionReceiver ?: call.dispatchReceiver) as? KaExplicitReceiverValue)?.expression
    val receiver = KtPsiUtil.deparenthesize(written) as? KtThisExpression
    val owner = if (receiver != null) thisReceiverOwner(receiver)?.psi else implicitReceiverOf(site)?.psi
    val block = when (owner) {
        is KtFunctionLiteral -> owner.parent as? KtLambdaExpression
        is KtNamedFunction -> owner.takeIf { it.name == null }
        else -> null
    }
    val builder = block?.run { outermostResult.argumentCall()?.first }
        ?.takeIf { resolvedFunction(it)?.fqNameString == COLD_FLOW_BUILDER }
    return builder == null || follow(builder, FlowRole.ELEMENT)
}

// A `try` has the result of its block or of a `catch`, but not that of its `finally`.
private val KtExpression.wholeResult: KtExpression
    get() = generateSequence(outermostResult) { it.enclosingTry()?.outermostResult }.lastOrNull() ?: this

private fun KtExpression.enclosingTry(): KtTryExpression? = when (val enclosing = parent) {
    is KtTryExpression -> enclosing.takeIf { it.tryBlock == this }
    is KtCatchClause -> (enclosing.parent as? KtTryExpression)?.takeIf { enclosing.catchBody == this }
    else -> null
}

private fun KtExpression.consumingCall(): KtCallExpression? {
    val qualified = (parent as? KtQualifiedExpression)?.takeIf { it.receiverExpression == this }
    return qualified?.selectorExpression as? KtCallExpression ?: argumentCall()?.first
}

// The suspend stateIn overload and eager or unknown sharing strategies can collect the source themselves.
private fun KaSession.wrapsFlow(call: KaFunctionCall<*>): Boolean {
    val callee = call.symbol
    return !callee.isSuspendFunction && returnsFlow(callee) &&
        (callee.fqNameString !in SHARING_OPERATORS || waitsForSubscriber(call))
}

private fun KaSession.waitsForSubscriber(call: KaFunctionCall<*>): Boolean {
    val started = KtPsiUtil.deparenthesize(call.argumentFor("started")) ?: return false
    return resolvedCallableOf(started)?.fqNameString in SUBSCRIBER_STRATEGIES
}

internal fun KaSession.returnsFlow(callee: KaFunctionSymbol): Boolean =
    callee.isInPackage(FLOW_PACKAGES) && isOrExtendsAnyOf(callee.returnType, FLOW)

internal const val FLOW_PACKAGE = "kotlinx.coroutines.flow"
internal const val COLD_FLOW_BUILDER = "$FLOW_PACKAGE.flow"
private const val MAX_FLOW_STEPS = 64
private const val FLOW_OF = "$FLOW_PACKAGE.flowOf"
private val FLOW_PACKAGES = setOf(FLOW_PACKAGE)
private val FLOW = setOf("$FLOW_PACKAGE.Flow")
private val FLOW_EMIT = setOf("$FLOW_PACKAGE.FlowCollector.emit")
private val SHARING_OPERATORS = setOf("$FLOW_PACKAGE.shareIn", "$FLOW_PACKAGE.stateIn")
private val SUBSCRIBER_STRATEGIES = setOf(
    "$FLOW_PACKAGE.SharingStarted.Companion.Lazily",
    "$FLOW_PACKAGE.SharingStarted.Companion.WhileSubscribed",
    "$FLOW_PACKAGE.WhileSubscribed",
)
private val ELEMENT_FORWARDERS = setOf(
    "buffer", "cancellable", "conflate", "drop", "filterIsInstance", "filterNotNull", "flowOn", "merge", "take",
).map { "$FLOW_PACKAGE.$it" }.toSet()
