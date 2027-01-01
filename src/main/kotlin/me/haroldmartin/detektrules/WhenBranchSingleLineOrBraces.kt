package me.haroldmartin.detektrules

import com.intellij.psi.PsiComment
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiWhiteSpace
import com.intellij.psi.util.PsiTreeUtil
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
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtPsiFactory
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
    private val hasAnnotationExclusions = config.valueOrDefault(Config.IGNORE_ANNOTATED_KEY, emptyList<String>())
        .isNotEmpty()
    private val ignoredFunctions = config.valueOrDefault(IGNORE_FUNCTION_KEY, emptyList<String>())
        .mapNotNull { signature ->
            FUNCTION_NAME.find(signature)?.run {
                value.trim().substringAfterLast('.').replace(oldValue = "`", newValue = "")
            }
        }
        .toSet()

    override fun visit(root: KtFile) {
        if (!autoCorrect) {
            reportViolations(root.collectDescendantsOfType<KtWhenEntry>(), root.text)
            return
        }

        val original = Branches(root)
        val pending = root.modifiedText
        val current = if (pending == null || pending == root.text) {
            original
        } else {
            Branches(KtPsiFactory(root.project).createPhysicalFile(fileName = root.name, text = pending))
        }
        val hasUnmatchedExclusions = if (current === original) {
            false
        } else {
            !original.canMatchProtectedBranches(current) || !current.canMatchProtectedBranches(original)
        }
        if (hasUnmatchedExclusions) {
            reportViolations(original.entries, root.text)
            return
        }

        reportViolations(original.protectedEntries, root.text)
        val source = current.file.text
        val edits = current.entries.filterIndexed { index, _ -> index !in current.protectedIndices }
            .flatMap { it.corrections(source) }
        if (edits.isNotEmpty()) {
            root.modifiedText = StringBuilder(source).apply {
                edits.sortedByDescending { it.start }.forEach { replace(it.start, it.end, it.text) }
            }.toString()
        }
    }

    private inner class Branches(val file: KtFile) {
        val entries = file.collectDescendantsOfType<KtWhenEntry>()
        val protectedIndices = entries.indices.filter { mayBeExcluded(entries[it]) }.toSet()
        val protectedEntries = protectedIndices.map(entries::get)

        fun canMatchProtectedBranches(current: Branches): Boolean {
            if (protectedIndices.isEmpty()) return true
            val before = file.text
            val after = current.file.text
            val prefix = before.commonPrefixWith(after).length
            val remaining = before.length.coerceAtMost(after.length) - prefix
            val suffix = before.commonSuffixWith(after).length.coerceAtMost(remaining)
            val currentRanges = current.protectedEntries.map { it.textRange }.toSet()
            val areOutsideEdits = protectedEntries.all { entry ->
                val range = entry.textRange
                val shift = after.length - before.length
                when {
                    range.endOffset <= prefix -> range in currentRanges
                    range.startOffset >= before.length - suffix -> range.shiftRight(shift) in currentRanges
                    else -> false
                }
            }
            // Other edits can land on both sides of a protected branch, as this rule's own braces do when a second
            // instance runs. Match by order when the protection boundaries are the same in both snapshots and the
            // protected branches have kept their non-trivia tokens.
            val hasSamePositions = entries.size == current.entries.size && protectedIndices == current.protectedIndices
            return when {
                areOutsideEdits -> true
                hasSamePositions -> keepsProtectedTokens(current)
                else -> false
            }
        }

        private fun keepsProtectedTokens(current: Branches): Boolean =
            protectedEntries.zip(current.protectedEntries).all { (before, after) -> before.tokens() == after.tokens() }
    }

    private fun reportViolations(entries: List<KtWhenEntry>, source: String) {
        entries.filter { it.corrections(source).isNotEmpty() }
            .forEach { report(Finding(Entity.from(it), it.problem())) }
    }

    // Detekt filters findings after the rule runs. A written annotation can resolve differently in full analysis,
    // so keep annotated branches when ignoreAnnotated is configured and let Detekt decide what to report.
    private fun mayBeExcluded(entry: KtWhenEntry): Boolean {
        val hasPossibleAnnotationMatch = hasAnnotationExclusions && entry.parentsWithSelf
            .filterIsInstance<KtAnnotated>()
            .any { it.annotationEntries.isNotEmpty() }
        return hasPossibleAnnotationMatch || suppressions.protectsFromAutocorrect(entry) ||
            entry.parentsWithSelf.filterIsInstance<KtNamedFunction>().any { it.name in ignoredFunctions }
    }

    private data class BranchEdit(val start: Int, val end: Int, val text: String)

    private fun KtWhenEntry.corrections(source: String): List<BranchEdit> {
        val arrow = arrow
        val body = expression
        if (arrow == null || body == null) return emptyList()
        val after = arrow.textRange.endOffset
        val space = arrow.nextSibling as? PsiWhiteSpace
        val spaceEnd = space?.textRange?.endOffset ?: after
        return when {
            startsBodyOnNextLine() -> {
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

private const val IGNORE_FUNCTION_KEY = "ignoreFunction"

// Parentheses are allowed in a quoted function name. Only the unquoted delimiter starts the parameter list.
private val FUNCTION_NAME = Regex("""^(?:`[^`]+`|[^`(])+""")

// KDoc is a comment element with leaves of its own.
private fun KtWhenEntry.tokens(): List<String> = collectDescendantsOfType<PsiElement> { it.firstChild == null }
    .filterNot { it is PsiWhiteSpace || PsiTreeUtil.getParentOfType(it, PsiComment::class.java, false) != null }
    .map { it.text }

// A line break between the arrow and a body without braces. A body that starts on the arrow's line can span
// several lines.
private fun KtWhenEntry.startsBodyOnNextLine(): Boolean {
    val body = expression
    return body != null && body !is KtBlockExpression &&
        generateSequence(arrow?.nextSibling) { it.nextSibling }.takeWhile { it != body }.any { '\n' in it.text }
}

private fun KtWhenEntry.problem(): String {
    val space = arrow?.nextSibling as? PsiWhiteSpace
    return when {
        startsBodyOnNextLine() -> {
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
