package me.haroldmartin.detektrules

import com.intellij.psi.PsiWhiteSpace
import dev.detekt.api.AutoCorrectable
import dev.detekt.api.Config
import dev.detekt.api.Entity
import dev.detekt.api.Finding
import dev.detekt.api.Rule
import dev.detekt.api.modifiedText
import dev.detekt.api.valueOrDefault
import org.jetbrains.kotlin.psi.KtAnnotated
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtWhenEntry
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.psi.psiUtil.parentsWithSelf

/**
 * Requires a `when` branch body to start on the arrow's line after a single space or use braces.
 * With autocorrect enabled, keep the existing line break and put braces around the body.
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
 *     1 -> {
 *         "one"
 *     }
 *     else -> "other"
 * }
 * </compliant>
 */
class WhenBranchSingleLineOrBraces(config: Config) :
    Rule(config, "When branches should either be on the same line or use braces."),
    AutoCorrectable {
    private val suppressions = RuleSuppressions(config, ruleName.value)
    private val ignored = config.valueOrDefault(Config.IGNORE_ANNOTATED_KEY, emptyList<String>())

    override fun visit(root: KtFile) {
        val source = root.text
        val changes = root.collectDescendantsOfType<KtWhenEntry>().sortedBy { it.textOffset }.flatMap { entry ->
            val edits = entry.corrections(source)
            if (edits.isEmpty() || isSuppressed(entry)) {
                emptyList()
            } else if (autoCorrect && (root.modifiedText == null || root.modifiedText == source)) {
                edits
            } else {
                report(Finding(Entity.from(entry), entry.problem()))
                emptyList()
            }
        }
        // Offsets refer to the original file. Apply edits backwards so nested branches stay aligned.
        if (changes.isNotEmpty()) {
            root.modifiedText = StringBuilder(source).apply {
                changes.sortedByDescending { it.start }.forEach { replace(it.start, it.end, it.text) }
            }.toString()
        }
    }

    // Detekt normally filters suppressed findings after the rule runs. Never edit those branches.
    private fun isSuppressed(entry: KtWhenEntry): Boolean = suppressions.appliesTo(entry) ||
        entry.parentsWithSelf.filterIsInstance<KtAnnotated>().any { owner ->
            owner.annotationEntries.any { annotation ->
                ignored.any { it.substringAfterLast('.') == annotation.shortName?.asString() }
            }
        }

    private data class BranchEdit(val start: Int, val end: Int, val text: String)

    private fun KtWhenEntry.corrections(source: String): List<BranchEdit> {
        val arrow = arrow
        val body = expression
        if (arrow == null || body == null) return emptyList()
        val after = arrow.textRange.endOffset
        val space = arrow.nextSibling as? PsiWhiteSpace
        val spaceEnd = space?.textRange?.endOffset ?: after
        val gap = source.substring(startIndex = after, endIndex = body.textRange.startOffset)
        return when {
            body !is KtBlockExpression && '\n' in gap -> {
                val lineStart = source.lastIndexOf('\n', textOffset - 1) + 1
                val indent = source.substring(startIndex = lineStart, endIndex = textOffset)
                    .takeWhile { it == ' ' || it == '\t' }
                val end = body.textRange.endOffset
                val newline = space?.text?.indexOf('\n') ?: -1
                val opening = if (newline >= 0) " {" else " { "
                val replaceTo = if (newline >= 0) after + newline else spaceEnd
                listOf(
                    BranchEdit(start = after, end = replaceTo, text = opening),
                    BranchEdit(start = end, end = end, text = "\n$indent}"),
                )
            }

            space?.text != " " -> {
                listOf(BranchEdit(start = after, end = spaceEnd, text = " "))
            }

            else -> {
                emptyList()
            }
        }
    }
}

private fun KtWhenEntry.problem(): String {
    val space = arrow?.nextSibling as? PsiWhiteSpace
    return when {
        expression !is KtBlockExpression && '\n' in text -> {
            "When branch `$text` should either be on the same line or use braces."
        }

        space != null && space.textLength > 1 -> {
            "When branch `$text` should have a single space after arrow instead of ${space.textLength}."
        }

        else -> {
            "When branch `$text` should have a single space after arrow."
        }
    }
}
