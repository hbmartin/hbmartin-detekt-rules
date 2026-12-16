package me.haroldmartin.detektrules

import com.intellij.psi.PsiWhiteSpace
import dev.detekt.api.Config
import dev.detekt.api.Entity
import dev.detekt.api.Finding
import dev.detekt.api.Rule
import org.jetbrains.kotlin.psi.KtWhenEntry

/**
 * A stylistic rule requiring that a `when` branch body either starts on the same line as the arrow
 * with a single space after it, or uses braces.
 *
 * <noncompliant>
 * when (thing) {
 *     1 ->
 *         "one"
 *     else -> "other"
 * }
 * </noncompliant>
 *
 * <compliant>
 * when (thing) {
 *     1 -> "one"
 *     else -> {
 *         "other"
 *     }
 * }
 * </compliant>
 */
class WhenBranchSingleLineOrBraces(config: Config) :
    Rule(
        config,
        "When branches should either be on the same line or use braces.",
    ) {
    override fun visitWhenEntry(ktWhenEntry: KtWhenEntry) {
        super.visitWhenEntry(ktWhenEntry)
        (ktWhenEntry.arrow?.nextSibling as? PsiWhiteSpace)?.let { spacing ->
            when {
                spacing.text.contains("\n") -> report(
                    Finding(
                        entity = Entity.from(ktWhenEntry),
                        message = "When branch `${ktWhenEntry.text}` should either " +
                            "be on the same line or use braces.",
                    ),
                )

                spacing.text.length > 1 -> report(
                    Finding(
                        entity = Entity.from(ktWhenEntry),
                        message = "When branch `${ktWhenEntry.text}` should have a single space after " +
                            "arrow instead of ${spacing.text.length}.",
                    ),
                )
            }
        } ?: run {
            report(
                Finding(
                    entity = Entity.from(ktWhenEntry),
                    message = "When branch `${ktWhenEntry.text}` should have a single space after arrow.",
                ),
            )
        }
    }
}
