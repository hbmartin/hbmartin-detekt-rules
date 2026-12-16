package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.test.lint
import io.kotest.matchers.collections.shouldHaveSize
import org.junit.jupiter.api.Test

internal class NoNotNullOperatorTest {
    @Test
    fun `reports on usage of !!`() {
        val code = """
        var stuff: String? = "hi"
        val shouldError = stuff!!
        val otherStuff = requireNotNull(stuff) { "error" }
        """
        val findings = NoNotNullOperator(Config.empty).lint(code)
        findings shouldHaveSize 1
    }

    @Test
    fun `should not report on usage of optional unwrapping`() {
        val code = """
        var stuff: String? = "hi"
        val shouldNotError = stuff ?: "default"
        """
        val findings = NoNotNullOperator(Config.empty).lint(code)
        findings shouldHaveSize 0
    }

    @Test
    fun `does not report other postfix operators`() {
        val code = """
        fun increment(): Int {
            var count = 0
            count++
            return count
        }
        """
        val findings = NoNotNullOperator(Config.empty).lint(code)
        findings shouldHaveSize 0
    }
}
