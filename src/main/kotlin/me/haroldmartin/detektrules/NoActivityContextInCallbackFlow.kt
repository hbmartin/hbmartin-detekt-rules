package me.haroldmartin.detektrules

import com.intellij.psi.PsiElement
import dev.detekt.api.Config
import dev.detekt.api.Entity
import dev.detekt.api.Finding
import dev.detekt.api.RequiresAnalysisApi
import dev.detekt.api.Rule
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.resolution.symbol
import org.jetbrains.kotlin.analysis.api.symbols.KaFunctionSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaNamedFunctionSymbol
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtObjectDeclaration
import org.jetbrains.kotlin.psi.KtPropertyAccessor
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtThisExpression
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.psi.psiUtil.getQualifiedExpressionForSelector
import org.jetbrains.kotlin.psi.psiUtil.getQualifiedExpressionForSelectorOrThis
import org.jetbrains.kotlin.psi.psiUtil.isPrivate
import org.jetbrains.kotlin.psi.psiUtil.parents

/**
 * An Android receiver registered in a `callbackFlow` may outlive its activity. Reports an Activity
 * or Compose's `LocalContext.current` at a registration or a call to a private Context extension in
 * the same file. A registration is `Context.registerReceiver` or `ContextCompat.registerReceiver`,
 * directly in the flow or in code it runs, including object construction, scope functions such as
 * `run { }`, and callbacks of suspend functions, Flow operators and coroutine builders, such as
 * `collect { }` and `launch { }`. Explicit and implicit scope receivers are traced to their context.
 * Unknown contexts are left alone. Requires type resolution.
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
    // An import can give `ContextCompat.registerReceiver` another name.
    val aliases = file.importDirectives
        .filter { it.importedFqName?.run { shortName().asString() } == REGISTER_RECEIVER_NAME }
        .mapNotNull { it.aliasName?.let(KtPsiUtil::unquoteIdentifier) }
    val written = aliases.toSet() + REGISTER_RECEIVER_NAME
    val registrations = file.collectDescendantsOfType<KtCallExpression> {
        it.calleeName in written && isFlowRegistration(it)
    }
    val extensions = registrations.mapNotNull { contextExtension(it) }.toSet()
    val direct = registrations.filter { hasActivityContext(it) }
    if (extensions.isEmpty()) return direct
    val names = extensions.mapNotNull { it.name }.toSet()
    val callers = file.collectDescendantsOfType<KtCallExpression> {
        it.calleeName in names && resolvedFunction(it)?.psi in extensions && hasActivityContext(it)
    }
    return (direct + callers).distinct().sortedBy { it.textOffset }
}

private fun KaSession.isFlowRegistration(call: KtCallExpression): Boolean {
    val registration = resolvedFunctionCall(call)
    // Android's class files may not keep parameter names. The receiver follows the context.
    val position = if (isCompatRegistration(call)) 1 else 0
    val receiver = registration?.argumentFor("receiver")
        ?: call.valueArguments.getOrNull(position)?.getArgumentExpression()
    val isNull = receiver?.let { KtPsiUtil.isNullConstant(KtPsiUtil.safeDeparenthesize(it)) } == true
    return registration != null && !isNull &&
        matchesOrOverrides(registration.symbol, REGISTER_RECEIVER) &&
        isInCallbackFlow(call)
}

private val KtCallExpression.calleeName: String?
    get() = (calleeExpression as? KtNameReferenceExpression)?.getReferencedName()

private fun KaSession.isInCallbackFlow(call: KtCallExpression): Boolean {
    val functions = call.parents.takeWhile { !it.isDeferredDeclaration() }.mapNotNull { ancestor ->
        when (ancestor) {
            is KtLambdaExpression -> ancestor
            is KtNamedFunction -> ancestor
            else -> null
        }
    }
    for (function in functions) {
        val enclosingCall = function.argumentCall()?.run { resolvedFunction(first) }
        if (enclosingCall?.fqNameString == "kotlinx.coroutines.flow.callbackFlow") return true
        if (enclosingCall?.hasCallbacksInFlow != true && !isCalledInPlace(function)) break
    }
    return false
}

// A suspend function runs its callbacks before it returns, and a Flow operator when the flow is collected. A
// coroutine builder runs its block in the scope it is called on.
private val KaFunctionSymbol.hasCallbacksInFlow: Boolean
    get() = (this as? KaNamedFunctionSymbol)?.isSuspend == true ||
        isInPackage(FLOW_PACKAGES) ||
        fqNameString in COROUTINE_BUILDERS

// Object literals run their initializers when created. A named class, method or accessor is a separate body.
private fun PsiElement.isDeferredDeclaration(): Boolean = when (this) {
    is KtNamedFunction -> name != null
    is KtPropertyAccessor -> true
    is KtClassOrObject -> (this as? KtObjectDeclaration)?.isObjectLiteral() != true
    else -> false
}

private fun KaSession.isCompatRegistration(call: KtCallExpression): Boolean =
    resolvedFunction(call)?.fqNameString == COMPAT_REGISTER_RECEIVER

// The expression that supplies the context: the first argument of `ContextCompat.registerReceiver`, otherwise the
// receiver that is written out, or the value a scope function such as `with` makes the implicit receiver. Null for
// any other implicit receiver.
private fun KaSession.contextExpression(call: KtCallExpression): KtExpression? = if (isCompatRegistration(call)) {
    resolvedFunctionCall(call)?.argumentFor("context") ?: call.valueArguments.firstOrNull()?.getArgumentExpression()
} else {
    call.getQualifiedExpressionForSelector()?.receiverExpression
        ?: scopeSubject(implicitReceiverOf(call)?.psi)?.expression
}

private fun KaSession.contextExtension(call: KtCallExpression): KtNamedFunction? {
    val context = contextExpression(call)
    val owner = if (context == null) {
        val receiverOwner = implicitReceiverOf(call)?.psi
        scopeSubject(receiverOwner)?.implicitOwner ?: receiverOwner
    } else {
        contextSources(context).filterIsInstance<KtThisExpression>().firstOrNull()?.let { thisReceiverOwner(it)?.psi }
    }
    val function = owner as? KtNamedFunction
    return function?.takeIf {
        it.isPrivate() && it.receiverTypeReference?.run { type.fqNameString } == "android.content.Context"
    }
}

private fun KaSession.hasActivityContext(call: KtCallExpression): Boolean {
    val context = contextExpression(call)
    val resolved = resolvedFunctionCall(call)
    val type = (resolved?.extensionReceiver ?: resolved?.dispatchReceiver)?.type
    return type?.let { isOrExtendsAnyOf(it, ACTIVITIES) } == true ||
        context?.let { contextSources(it).any { source -> isActivitySource(source) } } == true
}

// Trace stable aliases and scope functions both at the caller and inside the extension. Stop at calls and custom
// getters.
private fun KaSession.contextSources(receiver: KtExpression): Sequence<KtExpression> =
    generateSequence(withoutNullChecks(receiver)) { current ->
        val next = scopeValue(current) ?: definitionOf(current)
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
private const val REGISTER_RECEIVER_NAME = "registerReceiver"
private const val COMPAT_REGISTER_RECEIVER = "androidx.core.content.ContextCompat.registerReceiver"
private val ACTIVITIES = setOf("android.app.Activity")
private val REGISTER_RECEIVER = setOf("android.content.Context.registerReceiver", COMPAT_REGISTER_RECEIVER)

private val FLOW_PACKAGES = setOf("kotlinx.coroutines.flow")
private val COROUTINE_BUILDERS = setOf("kotlinx.coroutines.async", "kotlinx.coroutines.launch")
