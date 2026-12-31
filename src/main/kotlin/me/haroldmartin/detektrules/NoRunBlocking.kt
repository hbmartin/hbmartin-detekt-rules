package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.api.Entity
import dev.detekt.api.Finding
import dev.detekt.api.Rule
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtTreeVisitorVoid
import org.jetbrains.kotlin.psi.psiUtil.getQualifiedExpressionForSelector

/**
 * Reports calls to `runBlocking`, which blocks the current thread until its coroutine finishes and
 * can deadlock or freeze the UI when used on a main thread. Prefer exposing suspend functions and
 * launching coroutines from a structured `CoroutineScope`. This check matches by name and so also
 * flags `runBlocking` helpers from other packages, as well as unqualified calls through an import
 * alias of `kotlinx.coroutines.runBlocking`. To allow it in some contexts, e.g. tests, use detekt's
 * standard `ignoreAnnotated` or `excludes` options on this rule.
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
    override fun visit(root: KtFile) {
        val aliases = root.runBlockingAliases()
        root.accept(
            object : KtTreeVisitorVoid() {
                override fun visitCallExpression(expression: KtCallExpression) {
                    super.visitCallExpression(expression)
                    val callee = (expression.calleeExpression as? KtNameReferenceExpression)?.getReferencedName()
                        ?: return
                    val isAliasCall = callee in aliases && expression.getQualifiedExpressionForSelector() == null
                    if (callee == RUN_BLOCKING || isAliasCall) {
                        report(
                            Finding(
                                entity = Entity.from(expression),
                                message = "Avoid runBlocking, prefer suspend functions and structured concurrency.",
                            ),
                        )
                    }
                }
            },
        )
    }
}

// `import kotlinx.coroutines.runBlocking as block` gives the function another name in this file. That name stands for
// it only where it has no receiver: `worker.block()` calls a member of `worker`.
private fun KtFile.runBlockingAliases(): Set<String> = importDirectives
    .filter { it.importedFqName?.asString() == RUN_BLOCKING_FQ_NAME }
    .mapNotNull { it.aliasName }
    .toSet()

private const val RUN_BLOCKING = "runBlocking"

private const val RUN_BLOCKING_FQ_NAME = "kotlinx.coroutines.runBlocking"
