package me.haroldmartin.detektrules

import dev.detekt.test.utils.compileContentForTest
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtProperty
import org.junit.jupiter.api.Test
import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings
import java.io.File

private const val RULE_SET_ID = "HbmartinRuleSet"
private const val CONFIG_PATH = "src/main/resources/config/config.yml"
private const val SELF_LINT_CONFIG_PATH = "config/detekt/detekt.yml"
private const val SOURCE_DIR = "src/main/kotlin/me/haroldmartin/detektrules"

// Options every detekt rule understands, which don't need an @Configuration property.
private val STANDARD_RULE_KEYS = setOf("active", "ignoreAnnotated", "excludes", "includes", "aliases")
private val README_CONFIG_BLOCK = Regex("""```yaml\n($RULE_SET_ID:\n.*?)```""", RegexOption.DOT_MATCHES_ALL)

/**
 * Keeps the shipped default config, the rule sources, and the README in sync, since detekt only
 * runs third-party rules that the default config (or the user's config) activates.
 */
internal class ConfigDriftTest {
    private val configText = readNormalized(CONFIG_PATH)

    private val ruleConfigs = ruleConfigsIn(configText)

    private val ruleIds = HbmartinRuleSetProvider().instance().rules.keys.map { it.value }

    @Test
    fun `config has an active entry for exactly the provided rules`() {
        ruleConfigs.keys shouldBe ruleIds.toSet()
        ruleConfigs.forEach { (ruleId, options) ->
            withClue(ruleId) { options["active"] shouldBe true }
        }
    }

    // `detektMain` lints this repository with its own rules, and only with those that this file activates.
    @Test
    fun `the repository's own detekt config has an active entry for exactly the provided rules`() {
        val selfLintConfigs = ruleConfigsIn(readNormalized(SELF_LINT_CONFIG_PATH))
        selfLintConfigs.keys shouldBe ruleIds.toSet()
        selfLintConfigs.forEach { (ruleId, options) ->
            withClue(ruleId) {
                options["active"] shouldBe true
                (options - STANDARD_RULE_KEYS) shouldBe (ruleConfigs.getValue(ruleId) - STANDARD_RULE_KEYS)
            }
        }
    }

    @Test
    fun `config options match each rule's @Configuration properties`() {
        ruleIds.forEach { ruleId ->
            val source = readNormalized("$SOURCE_DIR/$ruleId.kt")
            val rule = compileContentForTest(source, "$ruleId.kt").declarations
                .filterIsInstance<KtClass>().single { it.name == ruleId }
            val properties = rule.declarations.filterIsInstance<KtProperty>()
            val delegates = properties.filter {
                (it.delegateExpression as? KtCallExpression)?.calleeExpression?.text == "config"
            }.mapNotNull { it.name }.toSet()
            val annotated = properties.filter { property ->
                property.annotationEntries.any { it.shortName?.asString() == "Configuration" }
            }.mapNotNull { it.name }.toSet()
            withClue("$ruleId: @Configuration must identify each config delegate") {
                annotated shouldBe delegates
            }
            withClue("$ruleId: options in $CONFIG_PATH") {
                ruleConfigs.getValue(ruleId).keys - STANDARD_RULE_KEYS shouldBe delegates
            }
        }
    }

    @Test
    fun `README configuration block matches the shipped config`() {
        val reference = readNormalized("README.md").substringAfter("### Full configuration reference", "")
            .substringBefore("\n## ")
        val readmeBlock = checkNotNull(README_CONFIG_BLOCK.find(reference)).groupValues[1]
        val withoutComments = readmeBlock.lines().filterNot { it.trimStart().startsWith("#") }.joinToString("\n")
        withoutComments.trimEnd() shouldBe configText.trimEnd()
    }
}

@Suppress("UNCHECKED_CAST")
private fun ruleConfigsIn(yaml: String): Map<String, Map<String, Any?>> =
    (Load(LoadSettings.builder().build()).loadFromString(yaml) as Map<String, Any?>)
        .getValue(RULE_SET_ID) as Map<String, Map<String, Any?>>

// Windows checkouts may use CRLF line endings.
private fun readNormalized(path: String): String = File(path).readText().replace("\r\n", "\n")
