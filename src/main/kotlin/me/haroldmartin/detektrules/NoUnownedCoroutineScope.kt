package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.api.Entity
import dev.detekt.api.Finding
import dev.detekt.api.RequiresAnalysisApi
import dev.detekt.api.Rule
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtExpression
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

// The name of the coroutine builder, when `scope` makes a new scope and `user` starts a coroutine in it.
private fun KaSession.builderInNewScope(scope: KtCallExpression, user: KtCallExpression): String? {
    val builder = resolvedFunction(user)?.fqNameString?.let(BUILDER_NAMES::get)
    return builder?.takeIf { resolvedFunction(scope)?.fqNameString in SCOPE_FACTORY_FQ_NAMES }
}

private val SCOPE_FACTORY_FQ_NAMES = setOf("kotlinx.coroutines.CoroutineScope", "kotlinx.coroutines.MainScope")

// `launch` and `async` take the scope as their receiver. The flow operators take it as an argument, and it is the
// only scope that they take.
private val BUILDER_NAMES = mapOf(
    "kotlinx.coroutines.launch" to "launch",
    "kotlinx.coroutines.async" to "async",
    "kotlinx.coroutines.flow.launchIn" to "launchIn",
    "kotlinx.coroutines.flow.stateIn" to "stateIn",
    "kotlinx.coroutines.flow.shareIn" to "shareIn",
)
