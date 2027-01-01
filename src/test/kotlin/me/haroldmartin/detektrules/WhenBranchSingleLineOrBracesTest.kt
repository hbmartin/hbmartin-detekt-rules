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
    fun `autocorrect leaves branches alone that ignoreAnnotated or ignoreFunction may cover`() {
        val code = """
            package com.example

            annotation class UiPreview
            @UiPreview fun preview(x: Int) = when (x) { else ->1 }
            fun skipped(x: Int) = when (x) { else ->2 }
            fun fixed(x: Int) = when (x) { else ->3 }
            class Screen {
                annotation class Skip
                @Skip fun nested(x: Int) = when (x) { else ->4 }
            }
        """.trimIndent()
        val rule = WhenBranchSingleLineOrBraces(
            TestConfig(
                "autoCorrect" to true,
                "ignoreAnnotated" to listOf("*Preview", "Screen.Skip"),
                "ignoreFunction" to listOf("com.example.skipped(kotlin.Int)"),
            ),
        )
        val file = compileContentForTest(code)
        // The unit harness keeps findings that the real Detekt invocation can filter.
        rule.lint(file).map { it.entity.ktElement.text } shouldBe listOf("else ->1", "else ->2", "else ->4")
        file.modifiedText shouldBe code.replace("else ->3", "else -> 3")
    }

    @Test
    fun `an uncertain file annotation protects branches throughout the file`() {
        val file = compileContentForTest(
            """
            @file:Ui
            fun top(x: Int) = when (x) { else ->1 }
            class Box { fun member(x: Int) = when (x) { else ->2 } }
            """.trimIndent(),
        )
        val config = TestConfig("autoCorrect" to true, "ignoreAnnotated" to listOf("demo.Marker"))
        WhenBranchSingleLineOrBraces(config).lint(file).map { it.entity.ktElement.text } shouldBe
            listOf("else ->1", "else ->2")
        file.modifiedText shouldBe null
    }

    @Test
    fun `a suppression of one instance neither hides nor corrects the branch for another`() {
        val code = """@Suppress("WhenBranchSingleLineOrBraces/strict") fun f(x: Int) = when (x) { else ->1 }"""
        fun instance(id: String, autoCorrect: Boolean) = WhenBranchSingleLineOrBraces(
            TestConfig(
                HBMARTIN_RULE_SET_ID to mapOf(
                    "WhenBranchSingleLineOrBraces" to mapOf("active" to true, "autoCorrect" to autoCorrect),
                    "WhenBranchSingleLineOrBraces/strict" to mapOf("active" to true, "autoCorrect" to autoCorrect),
                ),
            ).subConfig(HBMARTIN_RULE_SET_ID).subConfig(id),
        )
        listOf(false, true).forEach { autoCorrect ->
            val file = compileContentForTest(code)
            // Detekt filters the finding of the instance that the annotation names.
            instance("WhenBranchSingleLineOrBraces", autoCorrect).lint(file) shouldHaveSize 1
            instance("WhenBranchSingleLineOrBraces/strict", autoCorrect).lint(file) shouldHaveSize 1
            file.modifiedText shouldBe null
        }
    }

    @Test
    fun `autocorrect builds on text that another rule has already changed`() {
        val code = """
            fun f(x: Int) = when (x) {
                1 ->
                    "one"
                else ->"other"
            }
        """.trimIndent()
        val fixed = """
            fun renamed(x: Int) = when (x) {
                1 -> {
                    "one"
                }
                else -> "other"
            }
        """.trimIndent()
        val file = compileContentForTest(code)
        file.modifiedText = code.replace("fun f", "fun renamed")
        WhenBranchSingleLineOrBraces(TestConfig("autoCorrect" to true)).lint(file) shouldHaveSize 0
        file.modifiedText shouldBe fixed
        // A second instance finds nothing left to correct or to report.
        WhenBranchSingleLineOrBraces(TestConfig("autoCorrect" to true)).lint(file) shouldHaveSize 0
        file.modifiedText shouldBe fixed
    }

    @Test
    fun `pending edits preserve protected branches or fall back to reporting when they cannot be matched`() {
        val code = """
            @Suppress("WhenBranchSingleLineOrBraces")
            fun protected(x: Int) = when (x) { else ->1 }
            fun fixed(x: Int) = when (x) { else ->2 }
        """.trimIndent()
        val rule = WhenBranchSingleLineOrBraces(TestConfig("autoCorrect" to true))
        val formatted = compileContentForTest(code)
        val pending = code.replace("x: Int", "x : Int")
        formatted.modifiedText = pending
        rule.lint(formatted) shouldHaveSize 0
        formatted.modifiedText shouldBe pending.replace("else ->2", "else -> 2")

        val renamed = compileContentForTest(code)
        val renamedPending = code.replace("fun fixed(", "fun renamed(")
        renamed.modifiedText = renamedPending
        rule.lint(renamed) shouldHaveSize 0
        renamed.modifiedText shouldBe renamedPending.replace("else ->2", "else -> 2")

        val changed = compileContentForTest(code)
        val changedPending = code.substringAfter('\n')
        changed.modifiedText = changedPending
        rule.lint(changed).map { it.entity.ktElement.text } shouldBe listOf("else ->2")
        changed.modifiedText shouldBe changedPending
    }

    @Test
    fun `a second pass leaves alone what the first corrected on both sides of a protected branch`() {
        val code = """
            fun a(x: Int) = when (x) {
                1 ->
                    "one"
                else -> "other"
            }
            @Suppress("WhenBranchSingleLineOrBraces")
            fun p(x: Int) = when (x) { else ->1 }
            fun b(x: Int) = when (x) {
                1 ->
                    "one"
                else -> "other"
            }
        """.trimIndent()
        val rule = WhenBranchSingleLineOrBraces(TestConfig("autoCorrect" to true))
        val file = compileContentForTest(code)
        rule.lint(file) shouldHaveSize 0
        val fixed = code.replace("1 ->\n        \"one\"", "1 -> {\n        \"one\"\n    }")
        file.modifiedText shouldBe fixed
        rule.lint(file) shouldHaveSize 0
        file.modifiedText shouldBe fixed
    }

    @Test
    fun `KDoc edits around and inside a protected branch do not stop the correction`() {
        val code = """
            /** First  doc. */
            fun a(x: Int) = when (x) { else ->0 }
            @Suppress("WhenBranchSingleLineOrBraces")
            fun p(x: Int) = when (x) {
                else ->{
                    /** Local  doc. */
                    fun local() = 1
                    local()
                }
            }
            /** Second  doc. */
            fun b(x: Int) = when (x) { else ->2 }
        """.trimIndent()
        val file = compileContentForTest(code)
        val pending = code.replace("  doc", " doc")
        file.modifiedText = pending
        WhenBranchSingleLineOrBraces(TestConfig("autoCorrect" to true)).lint(file) shouldHaveSize 0
        file.modifiedText shouldBe pending.replace("else ->0", "else -> 0").replace("else ->2", "else -> 2")
    }

    @Test
    fun `a body that starts on the arrow's line gets the spacing message even when it spans lines`() {
        val code = """
            fun f(x: Int) = when (x) {
                1 ->  listOf(
                    x,
                )
                else ->
                    listOf(x)
            }
        """.trimIndent()
        WhenBranchSingleLineOrBraces(TestConfig("autoCorrect" to false)).lint(code).map {
            it.message.substringAfterLast("should ")
        } shouldBe listOf(
            "have a single space after arrow instead of 2.",
            "either be on the same line or use braces.",
        )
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
