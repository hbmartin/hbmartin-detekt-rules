package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.api.Entity
import dev.detekt.api.Finding
import dev.detekt.api.Rule
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression

/**
 * Reports calls to `runBlocking`, which blocks the current thread until its coroutine finishes and
 * can deadlock or freeze the UI when used on a main thread. Prefer exposing suspend functions and
 * launching coroutines from a structured `CoroutineScope`. This check matches by name and so also
 * flags `runBlocking` helpers from other packages. To allow it in some contexts, e.g. tests, use
 * detekt's standard `ignoreAnnotated` or `excludes` options on this rule.
 *
 * <noncompliant>
 * fun fetchThing(): Thing = runBlocking { api.getThing() }
 * </noncompliant>
 *
 * <compliant>
 * suspend fun fetchThing(): Thing = api.getThing()
 * </compliant>
 */
class NoRunBlocking(config: Config) :
    Rule(
        config,
        "runBlocking blocks the current thread and can deadlock or freeze the UI. " +
            "Prefer suspend functions and structured concurrency.",
    ) {
    override fun visitCallExpression(expression: KtCallExpression) {
        super.visitCallExpression(expression)
        val callee = expression.calleeExpression as? KtNameReferenceExpression ?: return
        if (callee.getReferencedName() == "runBlocking") {
            report(
                Finding(
                    entity = Entity.from(expression),
                    message = "Avoid runBlocking, prefer suspend functions and structured concurrency.",
                ),
            )
        }
    }
}
