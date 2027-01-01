package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.api.Entity
import dev.detekt.api.Finding
import dev.detekt.api.RequiresAnalysisApi
import dev.detekt.api.Rule
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.resolution.symbol
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtThisExpression
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.psi.psiUtil.getQualifiedExpressionForSelector
import org.jetbrains.kotlin.psi.psiUtil.getQualifiedExpressionForSelectorOrThis
import org.jetbrains.kotlin.psi.psiUtil.getStrictParentOfType
import org.jetbrains.kotlin.psi.psiUtil.isPrivate

/**
 * An Android receiver registered in a `callbackFlow` may outlive its activity. Reports an Activity
 * or Compose's `LocalContext.current` at a registration or a call to a private Context extension in
 * the same file. Unknown contexts are left alone. Requires type resolution.
 *
 * <noncompliant>
 * val context = LocalContext.current
 * callbackFlow<Unit> {
 *     context.registerReceiver(receiver, filter)
 *     awaitClose { context.unregisterReceiver(receiver) }
 * }
 * </noncompliant>
 *
 * <compliant>
 * val context = LocalContext.current.applicationContext
 * callbackFlow<Unit> {
 *     context.registerReceiver(receiver, filter)
 *     awaitClose { context.unregisterReceiver(receiver) }
 * }
 * </compliant>
 */
class NoActivityContextInCallbackFlow(config: Config) :
    Rule(config, "A receiver registered in callbackFlow can outlive its activity."),
    RequiresAnalysisApi {
    override fun visit(root: KtFile) {
        analyzeWithSession(root) { riskyRegistrations(root) }.forEach { call ->
            report(
                Finding(
                    entity = Entity.from(call.getQualifiedExpressionForSelectorOrThis()),
                    message = "This callbackFlow may outlive the activity. Register and unregister the receiver " +
                        "using the same applicationContext.",
                ),
            )
        }
    }
}

// Check a helper's receiver at each caller. The same extension can serve both an activity and an application.
private fun KaSession.riskyRegistrations(file: KtFile): List<KtCallExpression> {
    val registrations = file.collectDescendantsOfType<KtCallExpression> {
        it.calleeExpression?.text == "registerReceiver" && isFlowRegistration(it)
    }
    val extensions = registrations.mapNotNull { contextExtension(it) }.toSet()
    val direct = registrations.filter { hasActivityReceiver(it) }
    if (extensions.isEmpty()) return direct
    val names = extensions.mapNotNull { it.name }.toSet()
    val callers = file.collectDescendantsOfType<KtCallExpression> {
        it.calleeExpression?.text in names && resolvedFunction(it)?.psi in extensions && hasActivityReceiver(it)
    }
    return (direct + callers).distinct().sortedBy { it.textOffset }
}

private fun KaSession.isFlowRegistration(call: KtCallExpression): Boolean {
    val function = call.getStrictParentOfType<KtFunction>()
    val lambda = function?.parent as? KtLambdaExpression
    val builder = lambda?.argumentCall()?.first ?: return false
    val registration = resolvedFunctionCall(call)
    val receiver = registration?.argumentFor("receiver") ?: call.valueArguments.firstOrNull()?.getArgumentExpression()
    return registration != null && receiver?.text != "null" &&
        matchesOrOverrides(registration.symbol, REGISTER_RECEIVER) &&
        resolvedFunction(builder)?.fqNameString == "kotlinx.coroutines.flow.callbackFlow"
}

private fun KaSession.contextExtension(call: KtCallExpression): KtNamedFunction? {
    val receiver = call.getQualifiedExpressionForSelector()?.receiverExpression
    val owner = if (receiver == null) {
        implicitReceiverOf(call)
    } else {
        contextSources(receiver).filterIsInstance<KtThisExpression>().firstOrNull()?.let { thisReceiverOwner(it) }
    }
    val function = owner?.psi as? KtNamedFunction
    return function?.takeIf {
        it.isPrivate() && it.receiverTypeReference?.run { type.fqNameString } == "android.content.Context"
    }
}

private fun KaSession.hasActivityReceiver(call: KtCallExpression): Boolean {
    val receiver = call.getQualifiedExpressionForSelector()?.receiverExpression
    val resolved = resolvedFunctionCall(call)
    val type = (resolved?.extensionReceiver ?: resolved?.dispatchReceiver)?.type
    return type?.let { isOrExtendsAnyOf(it, ACTIVITIES) } == true ||
        receiver?.let { contextSources(it).any { source -> isActivitySource(source) } } == true
}

// Trace stable aliases both at the caller and inside the extension. Stop at calls and custom getters.
private fun KaSession.contextSources(receiver: KtExpression): Sequence<KtExpression> =
    generateSequence(withoutNullChecks(receiver)) { current ->
        val next = definitionOf(current)
        if (next == current) null else withoutNullChecks(next)
    }.take(MAX_CONTEXT_DEPTH)

private fun KaSession.isActivitySource(source: KtExpression): Boolean {
    if (source.expressionType?.let { isOrExtendsAnyOf(it, ACTIVITIES) } == true) return true
    val qualified = source as? KtQualifiedExpression
    return qualified?.selectorExpression?.text == "current" && isLocalContext(qualified.receiverExpression)
}

private fun KaSession.isLocalContext(expression: KtExpression): Boolean {
    val name = (expression as? KtQualifiedExpression)?.selectorExpression ?: expression
    return resolvedVariable(name)?.fqNameString == "androidx.compose.ui.platform.LocalContext"
}

private const val MAX_CONTEXT_DEPTH = 8
private val ACTIVITIES = setOf("android.app.Activity")
private val REGISTER_RECEIVER = setOf("android.content.Context.registerReceiver")
