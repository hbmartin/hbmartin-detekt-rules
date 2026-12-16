package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.api.Entity
import dev.detekt.api.Finding
import dev.detekt.api.Rule
import org.jetbrains.kotlin.psi.KtImportDirective
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtReferenceExpression
import org.jetbrains.kotlin.psi.psiUtil.getStrictParentOfType

/**
 * Reports usages of `GlobalScope`. Coroutines launched in `GlobalScope` are not bound to any
 * lifecycle, so they leak work, are not cancelled on failure, and swallow crashes. Prefer a
 * structured `CoroutineScope`, e.g. `viewModelScope` or `lifecycleScope` on Android.
 *
 * <noncompliant>
 * GlobalScope.launch { doWork() }
 * </noncompliant>
 *
 * <compliant>
 * scope.launch { doWork() }
 * </compliant>
 */
class AvoidGlobalScope(config: Config) :
    Rule(
        config,
        "GlobalScope coroutines are unstructured, prefer a lifecycle-aware CoroutineScope.",
    ) {
    override fun visitReferenceExpression(expression: KtReferenceExpression) {
        super.visitReferenceExpression(expression)
        if (
            (expression as? KtNameReferenceExpression)?.getReferencedName() == "GlobalScope" &&
            expression.getStrictParentOfType<KtImportDirective>() == null
        ) {
            report(
                Finding(
                    entity = Entity.from(expression),
                    message = "Avoid GlobalScope, prefer a lifecycle-aware CoroutineScope.",
                ),
            )
        }
    }
}
