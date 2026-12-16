package me.haroldmartin.detektrules

import dev.detekt.api.RuleSetId
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

internal class HbmartinRuleSetProviderTest {
    @Test
    fun `verify ruleset name and rule count`() {
        val ruleSet = HbmartinRuleSetProvider()
        ruleSet.ruleSetId shouldBe RuleSetId("HbmartinRuleSet")
        ruleSet.instance().rules.size shouldBe 15
    }
}
