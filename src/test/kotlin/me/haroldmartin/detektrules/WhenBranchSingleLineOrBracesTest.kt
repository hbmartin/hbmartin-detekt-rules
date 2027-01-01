package me.haroldmartin.detektrules

import dev.detekt.api.modifiedText
import dev.detekt.test.TestConfig
import dev.detekt.test.lint
import dev.detekt.test.utils.compileContentForTest
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

internal class WhenBranchSingleLineOrBracesTest {
    @Test
    fun `autocorrect preserves comments and nesting and is idempotent`() {
        val before = """
            fun choose(x: Int) = when (x) {
                1 ->"one"
                2 ->    "two"
                3 ->
                    when (x) {
                        1 ->
                            "inner"
                        else -> "ok"
                    }
                4 -> // why
                    "four"
                else ->
                {
                    "other"
                }
            }
        """.trimIndent()
        val after = """
            fun choose(x: Int) = when (x) {
                1 -> "one"
                2 -> "two"
                3 -> {
                    when (x) {
                        1 -> {
                            "inner"
                        }
                        else -> "ok"
                    }
                }
                4 -> { // why
                    "four"
                }
                else -> {
                    "other"
                }
            }
        """.trimIndent()
        val rule = WhenBranchSingleLineOrBraces(TestConfig("autoCorrect" to true))
        val file = compileContentForTest(before.replace("3 ->\n", "3 ->   \n"))
        rule.lint(file) shouldHaveSize 0
        file.modifiedText shouldBe after
        val fixed = compileContentForTest(after)
        rule.lint(fixed) shouldHaveSize 0
        fixed.modifiedText shouldBe null
        WhenBranchSingleLineOrBraces(TestConfig("autoCorrect" to false)).lint(after) shouldHaveSize 0
    }

    @Test
    fun `does not edit suppressed branches or files in reporting mode`() {
        val source = "fun f(x: Int) = when (x) { else ->1 }"
        val file = compileContentForTest(source)
        WhenBranchSingleLineOrBraces(TestConfig("autoCorrect" to false)).lint(file) shouldHaveSize 1
        file.modifiedText shouldBe null
        val suppressed = compileContentForTest("""@Suppress("WhenBranchSingleLineOrBraces") $source""")
        WhenBranchSingleLineOrBraces(TestConfig("autoCorrect" to true)).lint(suppressed)
        suppressed.modifiedText shouldBe null
    }

    @Test
    fun `reports on branches with newline and no brace`() {
        val code = """
        val a = 1
        val b = when (a) {
            1 -> 
                "yes"
            else ->
                "no"
        }
        """
        val findings = WhenBranchSingleLineOrBraces(TestConfig("autoCorrect" to false)).lint(code)
        findings shouldHaveSize 2
    }

    @Test
    fun `does not report on branches with braces`() {
        val code = """
        val a = 1
        val b = when (a) {
            1 -> {
                "yes"
            }
            else -> {
                "no"
            }
        }
        """
        val findings = WhenBranchSingleLineOrBraces(TestConfig("autoCorrect" to false)).lint(code)
        findings shouldHaveSize 0
    }

    @Test
    fun `does not report on branches on the same line`() {
        val code = """
        val a = 1
        val b = when (a) {
            1 -> "yes"
            else -> "no"
        }
        """
        val findings = WhenBranchSingleLineOrBraces(TestConfig("autoCorrect" to false)).lint(code)
        findings shouldHaveSize 0
    }

    @Test
    fun `does not report a nested when that starts on the line of the arrow`() {
        val code = """
        val a = 1
        val b = 1
        val c = when (a) {
            1 -> "yes"
            else -> when (b) {
                1 -> "yes"
                else -> "no"
            }
        }
        """
        val findings = WhenBranchSingleLineOrBraces(TestConfig("autoCorrect" to false)).lint(code)
        findings shouldHaveSize 0
    }

    @Test
    fun `report on branches on the same line with excess spacing`() {
        val code = """
        val a = 1
        val b = when (a) {
            1 ->              "yes"
            else ->           "no"
        }
        """
        val findings = WhenBranchSingleLineOrBraces(TestConfig("autoCorrect" to false)).lint(code)
        findings shouldHaveSize 2
    }

    @Test
    fun `report on branches on the same line with no spacing`() {
        val code = """
        val a = 1
        val b = when (a) {
            1 ->"yes"
            else ->"no"
        }
        """
        val findings = WhenBranchSingleLineOrBraces(TestConfig("autoCorrect" to false)).lint(code)
        findings shouldHaveSize 2
    }
}
