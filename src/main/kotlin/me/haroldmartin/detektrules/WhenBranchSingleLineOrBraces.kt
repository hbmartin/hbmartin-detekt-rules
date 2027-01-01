package me.haroldmartin.detektrules

import com.intellij.psi.PsiWhiteSpace
import dev.detekt.api.AutoCorrectable
import dev.detekt.api.Config
import dev.detekt.api.Entity
import dev.detekt.api.Finding
import dev.detekt.api.Rule
import dev.detekt.api.modifiedText
import dev.detekt.api.valueOrDefault
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtPsiFactory
import org.jetbrains.kotlin.psi.KtWhenEntry
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.psi.psiUtil.parents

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
    private val ignoredAnnotations =
        AnnotationPatterns(config.valueOrDefault(Config.IGNORE_ANNOTATED_KEY, emptyList()))
    private val ignoredFunctions = config.valueOrDefault(IGNORE_FUNCTION_KEY, emptyList<String>())
        .map { it.substringBefore('(').substringAfterLast('.').trim() }
        .toSet()

    override fun visit(root: KtFile) {
        val source = root.text
        root.collectDescendantsOfType<KtWhenEntry>()
            .filter { it.corrections(source).isNotEmpty() && (!autoCorrect || mayBeExcluded(it)) }
            .forEach { report(Finding(Entity.from(it), it.problem())) }
        if (autoCorrect) correct(root)
    }

    // Another rule, or another instance of this one, may already have changed the file. Work on the text as it
    // stands now so that the corrections add up.
    private fun correct(root: KtFile) {
        val pending = root.modifiedText
        val current = if (pending == null || pending == root.text) {
            root
        } else {
            KtPsiFactory(root.project).createPhysicalFile(fileName = root.name, text = pending)
        }
        val source = current.text
        val edits = current.collectDescendantsOfType<KtWhenEntry>()
            .filterNot(::mayBeExcluded)
            .flatMap { it.corrections(source) }
        // Apply edits backwards so nested branches stay aligned.
        if (edits.isNotEmpty()) {
            root.modifiedText = StringBuilder(source).apply {
                edits.sortedByDescending { it.start }.forEach { replace(it.start, it.end, it.text) }
            }.toString()
        }
    }

    // Detekt filters findings after the rule has run, which is too late for an edit. Leave every branch alone that
    // a suppression of any instance of this rule, ignoreAnnotated or ignoreFunction might cover. It is reported
    // instead, and detekt then decides for the instance that is running.
    private fun mayBeExcluded(entry: KtWhenEntry): Boolean = suppressions.appliesTo(entry) ||
        ignoredAnnotations.mayCover(entry) ||
        entry.parents.filterIsInstance<KtNamedFunction>().any { it.name in ignoredFunctions }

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
