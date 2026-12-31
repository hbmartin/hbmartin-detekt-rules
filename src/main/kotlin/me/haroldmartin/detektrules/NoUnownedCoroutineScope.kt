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
 * from the `coroutineContext` of another scope or of the running coroutine, or from the `context` of
 * a `Continuation`, as in `CoroutineScope(owner.coroutineContext + Dispatchers.IO)`, or from a `Job`
 * that something holds,
 * including `Job(parent)` and `SupervisorJob(parent)` with a parent that cannot be null and has an
 * owner itself. Adding a new `Job()` or `SupervisorJob()`, or `NonCancellable`, after it replaces
 * that job, so the coroutine is on its own again and is reported:
 * `CoroutineScope(owner.coroutineContext + SupervisorJob())` is, and so is
 * `CoroutineScope(owner.coroutineContext).launch(SupervisorJob()) { }`, since `launch` and `async`
 * add their `context` argument last. `CompletableDeferred()` makes a new job as `Job()` does, and
 * `GlobalScope.coroutineContext` is empty, so neither gives an owner. A job that any other call
 * returns counts as one that something holds: the rule does not look into that call.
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
        val (builder, cause) = analyzeWithSession(expression) { builderInNewScope(scope = expression, user = user) }
            ?: return
        val scope = expression.calleeExpression?.text.orEmpty() + expression.argumentsHint
        report(
            Finding(
                entity = Entity.from(expression),
                message = "Nothing keeps the scope from `$scope`, so the coroutine that `$builder` starts in it can " +
                    "never be cancelled. ${cause.advice(builder)}",
            ),
        )
    }
}

// What leaves the coroutine with nothing that can cancel it. Keeping the scope and cancelling it helps only when the
// job is the scope's own.
private enum class Unowned {
    SCOPE,
    JOB_OF_BUILDER,
    NON_CANCELLABLE,
    ;

    fun advice(builder: String): String = when (this) {
        SCOPE -> "Launch from a scope that has an owner, or keep this one and cancel it"

        JOB_OF_BUILDER -> {
            "The job passed to `$builder` replaces the scope's own, so keeping the scope would not help. " +
                "Launch from a scope that has an owner and leave the job out"
        }

        NON_CANCELLABLE -> {
            "`NonCancellable` takes no cancellation, so keeping the scope would not help. Launch from a scope that " +
                "has an owner, and keep `NonCancellable` to `withContext(NonCancellable) { }` around the part that " +
                "has to finish"
        }
    }
}

// The call that takes this call's value as its receiver or as one of its arguments, with nothing in between.
private fun KtCallExpression.directUser(): KtCallExpression? {
    val value = generateSequence<KtExpression>(this) { it.outerValueWrapper() }.lastOrNull() ?: this
    val receiving = (value.parent as? KtQualifiedExpression)?.takeIf { it.receiverExpression == value }
    return receiving?.selectorExpression as? KtCallExpression ?: value.argumentCall()?.first
}

// The name of the coroutine builder and what leaves its coroutine without an owner, when `scope` makes a new scope
// that has none and `user` starts a coroutine in it.
private fun KaSession.builderInNewScope(scope: KtCallExpression, user: KtCallExpression): Pair<String, Unowned>? {
    val started = resolvedFunctionCall(user)
    val builder = started?.run { symbol.fqNameString }?.let(BUILDER_NAMES::get)
    val isNewScope = resolvedFunction(scope)?.fqNameString in SCOPE_FACTORY_FQ_NAMES
    val cause = started?.takeIf { isNewScope && scope.isScopeOf(it) }?.let { unownedCause(scope, it) }
    return cause?.let { found -> builder?.let { it to found } }
}

// A flow operator starts its coroutine in the argument for `scope`. Any other argument is only a value, as the
// initial value of `stateIn` is. A scope that is no argument at all is the receiver of `launch` or `async`.
private fun KtCallExpression.isScopeOf(started: KaFunctionCall<*>): Boolean {
    val argument = argumentCall()?.run { second.getArgumentExpression() }
    val parameter = argument?.let { started.valueArgumentMapping[it] }
    return argument == null || parameter?.run { symbol.name.asString() } == SCOPE_PARAMETER
}

// `CoroutineScope(context)` keeps the job that the context has and makes one only when there is none, and `launch`
// and `async` add their own `context` argument after it. In `a + b` the job of `b` replaces the job of `a`, so the
// last part that has a job decides: the coroutine has an owner, and there is nothing to report, unless nothing can
// cancel that job.
private fun KaSession.unownedCause(scope: KtCallExpression, started: KaFunctionCall<*>): Unowned? {
    val ofScope = scope.valueArguments.singleOrNull()?.getArgumentExpression()
    val inBuilder = started.argumentFor(CONTEXT_PARAMETER)?.contextParts()?.lastOrNull { hasJob(it) }
    val deciding = inBuilder ?: ofScope?.contextParts()?.lastOrNull { hasJob(it) }
    return when {
        deciding == null -> Unowned.SCOPE
        isNonCancellable(deciding) -> Unowned.NON_CANCELLABLE
        !isOwnerless(deciding) -> null
        inBuilder != null -> Unowned.JOB_OF_BUILDER
        else -> Unowned.SCOPE
    }
}

// `a + b + c` in the order written.
private fun KtExpression.contextParts(): List<KtExpression> {
    val plain = KtPsiUtil.safeDeparenthesize(this)
    val sum = (plain as? KtBinaryExpression)?.takeIf { it.operationToken == KtTokens.PLUS }
    return sum?.run { listOfNotNull(left, right).flatMap { it.contextParts() } } ?: listOf(plain)
}

// A `Job`, or the context of a scope, of a continuation, or of the running coroutine, which has the job of that
// scope or coroutine.
// `GlobalScope` has an empty context, so reading it brings no job.
private fun KaSession.hasJob(part: KtExpression): Boolean {
    val selector = (part as? KtQualifiedExpression)?.selectorExpression ?: part
    val read = (selector as? KtCallExpression)?.let { resolvedFunction(it) } ?: resolvedVariable(selector)
    val isJob = part.expressionType?.let { isOrExtendsAnyOf(it, JOB_FQ_NAMES) } == true
    val isOwnerContext = read != null && read.fqNameString !in EMPTY_CONTEXT_FQ_NAMES &&
        matchesOrOverrides(read, OWNER_CONTEXT_FQ_NAMES)
    return isJob || isOwnerContext
}

// `Job()`, `SupervisorJob()` and `CompletableDeferred()`, and the same with a parent that gives no owner: one that
// can be null, since such a job has no parent whenever it is, or one that has no owner itself, as in
// `SupervisorJob(NonCancellable)` and `Job(Job())`. `NonCancellable` is a job that takes no cancellation at all.
private fun KaSession.isOwnerless(part: KtExpression): Boolean {
    val plain = KtPsiUtil.safeDeparenthesize(part)
    val call = ((plain as? KtQualifiedExpression)?.selectorExpression ?: plain) as? KtCallExpression
    val factory = call?.let { resolvedFunctionCall(it) }?.takeIf { it.symbol.fqNameString in JOB_FACTORY_FQ_NAMES }
    val parent = factory?.argumentFor(PARENT_PARAMETER)
    val hasOwner = parent != null && isNeverNull(parent) && !isOwnerless(parent)
    val isNewJob = factory != null && !hasOwner
    return isNewJob || isNonCancellable(plain)
}

private fun KaSession.isNonCancellable(part: KtExpression): Boolean =
    KtPsiUtil.safeDeparenthesize(part).expressionType?.let { isOrExtendsAnyOf(it, NON_CANCELLABLE_FQ_NAMES) } == true

private const val SCOPE_PARAMETER = "scope"

private const val CONTEXT_PARAMETER = "context"

private const val PARENT_PARAMETER = "parent"

private val SCOPE_FACTORY_FQ_NAMES = setOf("kotlinx.coroutines.CoroutineScope", "kotlinx.coroutines.MainScope")

private val JOB_FQ_NAMES = setOf("kotlinx.coroutines.Job")

// Each makes a job on the spot and takes the job's parent, if any, as `parent`. `CompletableDeferred(value)` has none.
private val JOB_FACTORY_FQ_NAMES = setOf(
    "kotlinx.coroutines.Job",
    "kotlinx.coroutines.SupervisorJob",
    "kotlinx.coroutines.CompletableDeferred",
)

private val NON_CANCELLABLE_FQ_NAMES = setOf("kotlinx.coroutines.NonCancellable")

private val OWNER_CONTEXT_FQ_NAMES = setOf(
    "kotlinx.coroutines.CoroutineScope.coroutineContext",
    "kotlinx.coroutines.currentCoroutineContext",
    "kotlin.coroutines.coroutineContext",
    "kotlin.coroutines.Continuation.context",
)

private val EMPTY_CONTEXT_FQ_NAMES = setOf("kotlinx.coroutines.GlobalScope.coroutineContext")

// `launch` and `async` take the scope as their receiver. The flow operators take it as an argument.
private val BUILDER_NAMES = mapOf(
    "kotlinx.coroutines.launch" to "launch",
    "kotlinx.coroutines.async" to "async",
    "kotlinx.coroutines.flow.launchIn" to "launchIn",
    "kotlinx.coroutines.flow.stateIn" to "stateIn",
    "kotlinx.coroutines.flow.shareIn" to "shareIn",
)
