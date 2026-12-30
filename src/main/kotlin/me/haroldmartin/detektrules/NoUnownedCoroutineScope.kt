package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.api.Entity
import dev.detekt.api.Finding
import dev.detekt.api.RequiresAnalysisApi
import dev.detekt.api.Rule
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.resolution.KaFunctionCall
import org.jetbrains.kotlin.analysis.api.resolution.symbol
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression

/**
 * Reports a coroutine started in a `CoroutineScope(...)` or `MainScope()` that is created on the spot
 * and kept nowhere, as in `CoroutineScope(Dispatchers.IO).launch { ... }`. Nothing holds such a scope,
 * so nothing can cancel the coroutine: it outlives the screen, request, or object that started it,
 * just as one launched in `GlobalScope` does. Launch from a scope that has an owner, e.g.
 * `viewModelScope`, a scope passed to the constructor, or `coroutineScope { }` in a suspend function,
 * or keep the new scope in a property and cancel it when its owner goes away.
 *
 * The rule looks at a scope that is created as the receiver of `launch` or `async`, or as the scope
 * argument of `launchIn`, `stateIn`, or `shareIn`. A scope that is stored in a property or a variable,
 * passed to a constructor, or returned is not reported.
 *
 * A scope that takes its job from somewhere else has an owner and is not reported either: one made
 * from the `coroutineContext` of another scope, a `Continuation`, or the running coroutine, as in
 * `CoroutineScope(owner.coroutineContext + Dispatchers.IO)`, or from a `Job` that something holds,
 * including `Job(parent)` and `SupervisorJob(parent)`. Adding a new `Job()`, `SupervisorJob()`, or
 * `NonCancellable` after it, as in `CoroutineScope(owner.coroutineContext + SupervisorJob())`,
 * replaces that job, so the scope is on its own again and is reported.
 *
 * <noncompliant>
 * CoroutineScope(Dispatchers.IO).launch { sync() }
 * events.launchIn(MainScope())
 * </noncompliant>
 *
 * <compliant>
 * class Syncer(private val scope: CoroutineScope) {
 *     fun start() = scope.launch { sync() }
 * }
 * </compliant>
 */
class NoUnownedCoroutineScope(config: Config) :
    Rule(
        config,
        "A coroutine started in a scope that nothing keeps can never be cancelled. " +
            "Launch from a scope that has an owner.",
    ),
    RequiresAnalysisApi {
    override fun visitCallExpression(expression: KtCallExpression) {
        super.visitCallExpression(expression)
        val user = expression.directUser() ?: return
        val builder = analyzeWithSession(expression) { builderInNewScope(scope = expression, user = user) } ?: return
        val scope = expression.calleeExpression?.text.orEmpty() + expression.argumentsHint
        report(
            Finding(
                entity = Entity.from(expression),
                message = "Nothing keeps the scope from `$scope`, so the coroutine that `$builder` starts in it can " +
                    "never be cancelled. Launch from a scope that has an owner, or keep this one and cancel it",
            ),
        )
    }
}

// The call that takes this call's value as its receiver or as one of its arguments, with nothing in between.
private fun KtCallExpression.directUser(): KtCallExpression? {
    val value = generateSequence<KtExpression>(this) { it.outerValueWrapper() }.lastOrNull() ?: this
    val receiving = (value.parent as? KtQualifiedExpression)?.takeIf { it.receiverExpression == value }
    return receiving?.selectorExpression as? KtCallExpression ?: value.argumentCall()?.first
}

// The name of the coroutine builder, when `scope` makes a new scope that has no owner and `user` starts a coroutine
// in it.
private fun KaSession.builderInNewScope(scope: KtCallExpression, user: KtCallExpression): String? {
    val started = resolvedFunctionCall(user)
    val builder = started?.run { symbol.fqNameString }?.let(BUILDER_NAMES::get)
    val isNewScope = resolvedFunction(scope)?.fqNameString in SCOPE_FACTORY_FQ_NAMES
    val isUnowned = isNewScope && started != null && scope.isScopeOf(started) && !takesJobFromOwner(scope)
    return builder?.takeIf { isUnowned }
}

// A flow operator starts its coroutine in the argument for `scope`. Any other argument is only a value, as the
// initial value of `stateIn` is. A scope that is no argument at all is the receiver of `launch` or `async`.
private fun KtCallExpression.isScopeOf(started: KaFunctionCall<*>): Boolean {
    val argument = argumentCall()?.run { second.getArgumentExpression() }
    val parameter = argument?.let { started.valueArgumentMapping[it] }
    return argument == null || parameter?.run { symbol.name.asString() } == SCOPE_PARAMETER
}

// `CoroutineScope(context)` keeps the job that the context has and makes one only when there is none. In `a + b` the
// job of `b` replaces the job of `a`, so the last part that has a job decides: the scope has an owner unless that
// part is a job that was just made without a parent or `NonCancellable`.
private fun KaSession.takesJobFromOwner(scope: KtCallExpression): Boolean {
    val context = scope.valueArguments.singleOrNull()?.getArgumentExpression()
    val deciding = context?.contextParts().orEmpty().lastOrNull { hasJob(it) }
    return deciding != null && !isUnownedJob(deciding)
}

// `a + b + c` in the order written.
private fun KtExpression.contextParts(): List<KtExpression> {
    val plain = KtPsiUtil.safeDeparenthesize(this)
    val sum = (plain as? KtBinaryExpression)?.takeIf { it.operationToken == KtTokens.PLUS }
    return sum?.run { listOfNotNull(left, right).flatMap { it.contextParts() } } ?: listOf(plain)
}

// A `Job`, or the context of a scope, continuation, or running coroutine, which carries its owner's job.
private fun KaSession.hasJob(part: KtExpression): Boolean {
    val selector = (part as? KtQualifiedExpression)?.selectorExpression ?: part
    val read = (selector as? KtCallExpression)?.let { resolvedFunction(it) } ?: resolvedVariable(selector)
    val isJob = part.expressionType?.let { isOrExtendsAnyOf(it, JOB_FQ_NAMES) } == true
    return isJob || read?.let { matchesOrOverrides(it, OWNER_CONTEXT_FQ_NAMES) } == true
}

// `NonCancellable`, or `Job()` / `SupervisorJob()` with no cancellable parent.
private fun KaSession.isUnownedJob(part: KtExpression): Boolean {
    if (part.expressionType?.fqNameString == NON_CANCELLABLE_FQ_NAME) return true
    val call = ((part as? KtQualifiedExpression)?.selectorExpression ?: part) as? KtCallExpression
    val hasParent = call?.valueArguments.orEmpty().any { argument ->
        val expression = argument.getArgumentExpression()
        val isNullOrNonCancellable = expression == null ||
            KtPsiUtil.isNullConstant(expression) ||
            expression.expressionType?.fqNameString == NON_CANCELLABLE_FQ_NAME
        !isNullOrNonCancellable
    }
    return call?.let { resolvedFunction(it) }?.fqNameString in JOB_FACTORY_FQ_NAMES && !hasParent
}

private const val SCOPE_PARAMETER = "scope"

private const val NON_CANCELLABLE_FQ_NAME = "kotlinx.coroutines.NonCancellable"

private val SCOPE_FACTORY_FQ_NAMES = setOf("kotlinx.coroutines.CoroutineScope", "kotlinx.coroutines.MainScope")

private val JOB_FQ_NAMES = setOf("kotlinx.coroutines.Job")

private val JOB_FACTORY_FQ_NAMES = setOf("kotlinx.coroutines.Job", "kotlinx.coroutines.SupervisorJob")

private val OWNER_CONTEXT_FQ_NAMES = setOf(
    "kotlinx.coroutines.CoroutineScope.coroutineContext",
    "kotlinx.coroutines.currentCoroutineContext",
    "kotlin.coroutines.coroutineContext",
    "kotlin.coroutines.Continuation.context",
)

// `launch` and `async` take the scope as their receiver. The flow operators take it as an argument.
private val BUILDER_NAMES = mapOf(
    "kotlinx.coroutines.launch" to "launch",
    "kotlinx.coroutines.async" to "async",
    "kotlinx.coroutines.flow.launchIn" to "launchIn",
    "kotlinx.coroutines.flow.stateIn" to "stateIn",
    "kotlinx.coroutines.flow.shareIn" to "shareIn",
)
