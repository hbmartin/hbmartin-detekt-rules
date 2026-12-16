package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.test.TestConfig
import dev.detekt.test.lint
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

internal class NoLateinitVarTest {
    @Test
    fun `reports lateinit var`() {
        val code = """
        class Screen {
            lateinit var title: String
            var subtitle: String? = null
        }
        """
        val findings = NoLateinitVar(Config.empty).lint(code)
        findings shouldHaveSize 1
        findings[0].message shouldBe "Property title is a lateinit var, prefer a constructor " +
            "parameter, a nullable val, or lazy initialization."
    }

    @Test
    fun `does not report lateinit var with allowed annotation`() {
        val code = """
        annotation class Inject

        class Screen {
            @Inject lateinit var allowed: String
            lateinit var stillReported: String
        }
        """
        val config = TestConfig("allowedAnnotations" to listOf("Inject"))
        val findings = NoLateinitVar(config).lint(code)
        findings shouldHaveSize 1
    }

    @Test
    fun `accepts fully qualified allowed annotation names`() {
        val code = """
        annotation class Inject

        class Screen {
            @Inject lateinit var allowed: String
            lateinit var stillReported: String
        }
        """
        val config = TestConfig("allowedAnnotations" to listOf("javax.inject.Inject"))
        val findings = NoLateinitVar(config).lint(code)
        findings shouldHaveSize 1
    }
}
