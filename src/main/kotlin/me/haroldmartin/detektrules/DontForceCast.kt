package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.api.Entity
import dev.detekt.api.Finding
import dev.detekt.api.Rule
import org.jetbrains.kotlin.psi.KtReferenceExpression

/**
 * Reports unsafe casts with `as`, which throw `ClassCastException` when the value has an
 * unexpected type. Prefer safely casting with `as?` and handling the `null` case.
 *
 * <noncompliant>
 * val name = thing as String
 * </noncompliant>
 *
 * <compliant>
 * val name = thing as? String ?: "unknown"
 * </compliant>
 */
class DontForceCast(config: Config) :
    Rule(
        config,
        "Do not use unsafe casts, safely cast with as? instead.",
    ) {
    override fun visitReferenceExpression(expression: KtReferenceExpression) {
        super.visitReferenceExpression(expression)
        if (expression.text == "as") {
            report(
                Finding(
                    entity = Entity.from(expression),
                    message = "`${expression.parent.text}` uses an unsafe cast, safely cast with as? instead.",
                ),
            )
        }
    }
}
