package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.test.lint
import io.kotest.matchers.collections.shouldHaveSize
import org.junit.jupiter.api.Test

internal class WhenBranchSingleLineOrBracesTest {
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
        val findings = WhenBranchSingleLineOrBraces(Config.empty).lint(code)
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
        val findings = WhenBranchSingleLineOrBraces(Config.empty).lint(code)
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
        val findings = WhenBranchSingleLineOrBraces(Config.empty).lint(code)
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
        val findings = WhenBranchSingleLineOrBraces(Config.empty).lint(code)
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
        val findings = WhenBranchSingleLineOrBraces(Config.empty).lint(code)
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
        val findings = WhenBranchSingleLineOrBraces(Config.empty).lint(code)
        findings shouldHaveSize 2
    }
}
