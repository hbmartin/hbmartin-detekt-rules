package me.haroldmartin.detektrules

import com.intellij.psi.PsiElement
import dev.detekt.api.Config
import dev.detekt.api.valueOrDefault
import org.jetbrains.kotlin.psi.KtAnnotated
import org.jetbrains.kotlin.psi.KtAnnotatedExpression
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.psiUtil.parentsWithSelf

internal class RuleSuppressions(config: Config, ruleName: String) {
    // Detekt keeps the current instance's ID internally. When several instances are active, their configured
    // IDs can prevent a suppressed source from covering an outer expression.
    // Config.empty is its own parent when the rule runs standalone.
    private val ruleSetConfig = config.parent?.takeUnless { it === Config.empty }
    private val instanceIds = ruleSetConfig?.let { rules ->
        rules.subConfigKeys()
            .filter { it == ruleName || it.startsWith("$ruleName/") }
            .filter { rules.subConfig(it).valueOrDefault(Config.ACTIVE_KEY, false) }
    }.orEmpty().ifEmpty { listOf(ruleName) }

    private val suppressionNames = instanceIds.flatMap { id ->
        listOf(id, "$HBMARTIN_RULE_SET_ID.$id", "$HBMARTIN_RULE_SET_ID:$id")
    }.toSet() + setOf(HBMARTIN_RULE_SET_ID, "ALL", "all", "All") +
        config.valueOrDefault(Config.ALIASES_KEY, emptyList<String>())

    private val autocorrectSuppressionNames by lazy {
        suppressionNames + instanceIds.flatMap { id ->
            ruleSetConfig?.run { subConfig(id).valueOrDefault(Config.ALIASES_KEY, emptyList<String>()) }.orEmpty()
        }
    }

    // Detekt skips a file only for the suppressed instance. Any active instance's suppression protects the source.
    fun protectsFromAutocorrect(element: KtElement): Boolean = element.parentsWithSelf
        .filterIsInstance<KtAnnotated>()
        .any { matches(it, autocorrectSuppressionNames) }

    // Detekt skips a file before visiting it when that file suppresses this instance.
    fun appliesTo(element: KtElement, stopBefore: KtElement? = null): Boolean = element.parentsWithSelf
        .takeWhile { it != stopBefore && it !is KtFile }
        .filterIsInstance<KtAnnotated>()
        .any { matches(it, suppressionNames) }

    // A binding inside a suppressed expression can still refer to a value covered outside it.
    fun enclosesBinding(element: PsiElement): Boolean = element.parentsWithSelf
        .filterIsInstance<KtAnnotated>()
        .filter { it is KtAnnotatedExpression || (it as? KtFunction)?.isFunctionValue == true }
        .any { matches(it, suppressionNames) }

    // A property's own suppression also accepts later uses of the binding.
    fun suppressesPropertyValue(value: KtExpression, property: KtProperty): Boolean =
        appliesTo(KtPsiUtil.safeDeparenthesize(value), stopBefore = property) && !appliesTo(property)

    // Matches detekt's own suppression annotation syntax so hidden-source tracking stays in sync with detekt.
    private fun matches(element: KtAnnotated, names: Set<String>): Boolean = element.annotationEntries.asSequence()
        .filter { it.typeReference?.text in SUPPRESSION_ANNOTATIONS }
        .flatMap { it.valueArguments.asSequence() }
        .mapNotNull { it.getArgumentExpression()?.text }
        .any { argument ->
            val withoutPrefix = SUPPRESSION_PREFIX.replace(input = argument, replacement = "")
            withoutPrefix.replace(oldValue = "\"", newValue = "") in names
        }

    private companion object {
        val SUPPRESSION_ANNOTATIONS = setOf("Suppress", "SuppressWarnings")
        val SUPPRESSION_PREFIX = Regex("detekt[.:]", RegexOption.IGNORE_CASE)
    }
}
