package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.api.Entity
import dev.detekt.api.Finding
import dev.detekt.api.Rule
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtPostfixExpression

/**
 * Reports usage of the NPE inducing `!!` operator, prefer safe unwrapping with `?.`, `?:`, or
 * `requireNotNull`. To allow `!!` in some contexts, e.g. tests, use detekt's standard
 * `ignoreAnnotated` (e.g. `ignoreAnnotated: ['Test']`) or `excludes` (e.g. a glob matching your
 * test source sets) options on this rule.
 *
 * <noncompliant>
 * val thing: String = maybeThing!!
 * </noncompliant>
 *
 * <compliant>
 * val thing: String = maybeThing ?: "default"
 * </compliant>
 */
class NoNotNullOperator(config: Config) :
    Rule(
        config,
        "Detects usage of NPE inducing !! operator",
    ) {
    override fun visitPostfixExpression(expression: KtPostfixExpression) {
        super.visitPostfixExpression(expression)

        if (expression.operationToken == KtTokens.EXCLEXCL) {
            report(
                Finding(
                    entity = Entity.from(expression),
                    message = "Disallowed use of !! operator in expression ${expression.text}",
                ),
            )
        }
    }
}
