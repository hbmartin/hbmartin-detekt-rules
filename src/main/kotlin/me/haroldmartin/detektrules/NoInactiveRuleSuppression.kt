package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.api.Entity
import dev.detekt.api.Finding
import dev.detekt.api.Rule
import dev.detekt.api.valueOrNull
import org.jetbrains.kotlin.psi.KtAnnotationEntry
import org.jetbrains.kotlin.psi.KtLiteralStringTemplateEntry
import org.jetbrains.kotlin.psi.KtStringTemplateExpression

/**
 * Reports literal suppressions of rules disabled in the effective configuration. An active rule
 * may have no findings in this file and still need its suppression. Unknown names and bare aliases
 * such as `DEPRECATION` can belong to another tool.
 *
 * <noncompliant>
 * // When style.OneTopLevelClassOrObjectPerFile is disabled
 * @Suppress("OneTopLevelClassOrObjectPerFile")
 * class Clock
 * </noncompliant>
 *
 * <compliant>
 * class Clock
 * </compliant>
 */
class NoInactiveRuleSuppression(config: Config) : Rule(config, "Remove suppressions for disabled Detekt rules.") {
    private val inactive by lazy { config.parent?.parent?.disabledNames().orEmpty() }

    override fun visitAnnotationEntry(annotationEntry: KtAnnotationEntry) {
        super.visitAnnotationEntry(annotationEntry)
        if (annotationEntry.typeReference?.text !in SUPPRESSIONS) return
        annotationEntry.valueArguments.forEach { argument ->
            val literal = argument.getArgumentExpression() as? KtStringTemplateExpression
            val id = (literal?.run { entries.singleOrNull() } as? KtLiteralStringTemplateEntry)?.text
            if (id != null && id.replaceFirst(DETEKT_PREFIX, "") in inactive) {
                report(
                    Finding(
                        entity = Entity.from(literal),
                        message = "The rule `$id` is disabled in this configuration. Remove this suppression.",
                    ),
                )
            }
        }
    }
}

private val SUPPRESSIONS = setOf("Suppress", "kotlin.Suppress", "SuppressWarnings", "java.lang.SuppressWarnings")
private val DETEKT_PREFIX = Regex("^detekt[.:]", RegexOption.IGNORE_CASE)

// Work from the merged config rather than the plugin's registry, which only knows its own rules.
// Include active names in the count so an ambiguous short name is never treated as disabled.
private fun Config.disabledNames(): Set<String> {
    val names = buildList {
        sections().filterKeys { it !in NON_RULE_SECTIONS }.forEach { (setName, ruleset) ->
            val isDisabled = ruleset.valueOrNull<Boolean>(Config.ACTIVE_KEY) == false
            ruleset.sections().forEach { (id, rule) ->
                val isInactive = isDisabled || rule.valueOrNull<Boolean>(Config.ACTIVE_KEY) == false
                add(id to isInactive)
                add("$setName.$id" to isInactive)
                add("$setName:$id" to isInactive)
                // An alias can make another rule's short name ambiguous. Never report an alias itself.
                rule.valueOrNull<List<String>>(Config.ALIASES_KEY).orEmpty().forEach { add(it to false) }
            }
        }
    }
    val counts = names.groupingBy { it.first }.eachCount()
    return names.mapNotNull { (name, isInactive) ->
        name.takeIf { isInactive && counts[it] == 1 }
    }.toSet()
}

// YAML also has scalar and list keys such as active and excludes. Only maps are sub-configurations.
private fun Config.sections(): Map<String, Config> = subConfigKeys()
    .filter { valueOrNull<Any>(it) is Map<*, *> }
    .associateWith(::subConfig)

private val NON_RULE_SECTIONS = setOf("config", "build", "processors", "console-reports", "output-reports")
