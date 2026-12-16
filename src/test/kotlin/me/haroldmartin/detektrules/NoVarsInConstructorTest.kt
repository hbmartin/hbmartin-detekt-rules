package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.test.lint
import io.kotest.matchers.collections.shouldHaveSize
import org.junit.jupiter.api.Test

internal class NoVarsInConstructorTest {
    @Test
    fun `reports on vars in a class constructor`() {
        val code = """
        class BadBadNotGood(val x: String, var y: Int, var z: Int)
        """
        val findings = NoVarsInConstructor(Config.empty).lint(code)
        findings shouldHaveSize 2
    }
}

class BadBadNotGood(val x: String, var y: Int, var z: Int)
