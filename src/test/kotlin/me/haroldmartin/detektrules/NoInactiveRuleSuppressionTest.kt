package me.haroldmartin.detektrules

import dev.detekt.test.TestConfig
import dev.detekt.test.lint
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

internal class NoInactiveRuleSuppressionTest {
    @Test
    fun `only reports unambiguous disabled rule IDs including qualified IDs and instances`() {
        val root = TestConfig(
            "style" to mapOf(
                "active" to true,
                "excludes" to listOf("**/test/**"),
                "OneTopLevelClassOrObjectPerFile" to mapOf("active" to false),
                "Shared" to mapOf("active" to false),
                "ByAlias" to mapOf("active" to false),
                "Enabled" to mapOf("active" to true, "aliases" to listOf("ByAlias")),
                "Enabled/strict" to mapOf("active" to false),
                "Deprecation" to mapOf("active" to false, "aliases" to listOf("DEPRECATION")),
            ),
            "other" to mapOf("Shared" to mapOf("active" to true)),
            "disabled" to mapOf("active" to false, "OtherRule" to mapOf("active" to true)),
        )
        val rule = NoInactiveRuleSuppression(root.subConfig("HbmartinRuleSet").subConfig("NoInactiveRuleSuppression"))
        val code = """
            @file:Suppress("OneTopLevelClassOrObjectPerFile", "DEPRECATION")
            @Suppress("Shared", "detekt:style:Shared", "ByAlias", "Missing", "Enabled", "Enabled/strict")
            class Subject {
                @Suppress("OtherRule", "all", "detekt.Unknown")
                fun foo() = Unit
            }
        """
        rule.lint(code).map { it.entity.ktElement.text.trim('"') } shouldBe listOf(
            "OneTopLevelClassOrObjectPerFile", "detekt:style:Shared", "Enabled/strict", "OtherRule",
        )
    }

    @Test
    fun `an entry without an active key is disabled and names shared with other tools are left alone`() {
        fun reported(vararg options: Pair<String, Any>): List<String> {
            val root = TestConfig(
                "style" to mapOf(
                    "OptionsOnly" to mapOf("threshold" to 3),
                    "OptionsOnly/unused" to emptyMap<String, Any>(),
                    "UnusedImport" to mapOf("active" to false),
                    "MagicNumber" to mapOf("active" to false),
                    "Enabled" to mapOf("active" to true),
                ),
                HBMARTIN_RULE_SET_ID to mapOf("NoInactiveRuleSuppression" to mapOf("active" to true, *options)),
            )
            val rule = NoInactiveRuleSuppression(
                root.subConfig(HBMARTIN_RULE_SET_ID).subConfig("NoInactiveRuleSuppression"),
            )
            val code = """
                @Suppress("OptionsOnly", "OptionsOnly/unused", "UnusedImport", "detekt:UnusedImport")
                class Subject {
                    @Suppress("detekt.style.UnusedImport", "MagicNumber", "Enabled")
                    fun foo() = Unit
                }
            """
            return rule.lint(code).map { it.entity.ktElement.text.trim('"') }
        }
        val prefixed = listOf("detekt:UnusedImport", "detekt.style.UnusedImport")
        reported() shouldBe listOf("OptionsOnly", "OptionsOnly/unused") + prefixed + "MagicNumber"
        reported("ignoredNames" to listOf("Magic.*", "Options")) shouldBe
            listOf("OptionsOnly", "OptionsOnly/unused", "UnusedImport") + prefixed
        reported("ignoredNames" to emptyList<String>()) shouldBe
            listOf("OptionsOnly", "OptionsOnly/unused", "UnusedImport") + prefixed + "MagicNumber"
    }
}
