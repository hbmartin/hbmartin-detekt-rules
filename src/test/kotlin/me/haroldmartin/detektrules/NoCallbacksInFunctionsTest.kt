package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.test.TestConfig
import dev.detekt.test.lint
import io.kotest.matchers.collections.shouldHaveSize
import org.junit.jupiter.api.Test

internal class NoCallbacksInFunctionsTest {
    @Test
    fun `does not report functions with no callbacks`() {
        val code = """
        fun thisIsFine(s: String) {
            println(s)
        }
        fun thisIsAlsoFine() {
            println("o hai")
        }
        """
        val findings = NoCallbacksInFunctions(Config.empty).lint(code)
        findings shouldHaveSize 0
    }

    @Test
    fun `reports function with single callback`() {
        val code = """
        fun doSomething(callback1: (Float) -> Unit) {
            callback1(1f)
        }
        """
        val findings = NoCallbacksInFunctions(Config.empty).lint(code)
        findings shouldHaveSize 1
    }

    @Test
    fun `reports function with multiple callbacks`() {
        val code = """
        private fun doSomethingElse(
            parameter: List<Int>,
            callback4: (Boolean) -> Unit,
            anotherCallback5: (Any) -> Unit,
            anotherParameter: List<Int>,
        ) {
            callback4(true)
        }
        """
        val findings = NoCallbacksInFunctions(Config.empty).lint(code)
        findings shouldHaveSize 1
    }

    @Test
    fun `does not report extension function`() {
        val code = """
private fun <T> List<T>.visitEach(function: (T) -> Unit) {
    for (i in 0 until size) {
        function(get(i))
    }
}
        """
        val findings = NoCallbacksInFunctions(Config.empty).lint(code)
        findings shouldHaveSize 0
    }

    @Test
    fun `does not report receiver function`() {
        val code = """
fun mydsl(function: String.() -> Unit) {
}
        """
        val findings = NoCallbacksInFunctions(Config.empty).lint(code)
        findings shouldHaveSize 0
    }

    @Test
    fun `does report extension function if disallowed`() {
        val code = """
private fun <T> List<T>.visitEach(function: (T) -> Unit) {
    for (i in 0 until size) {
        function(get(i))
    }
}
        """
        val findings = NoCallbacksInFunctions(TestConfig("allowExtensions" to false)).lint(code)
        findings shouldHaveSize 1
    }

    @Test
    fun `does report receiver function if disallowed`() {
        val code = """
fun mydsl(function: String.() -> Unit) {
}
        """
        val findings = NoCallbacksInFunctions(TestConfig("allowReceivers" to false)).lint(code)
        findings shouldHaveSize 1
    }

    @Test
    fun `does report inline function if not allowed`() {
        val code = """
inline fun myinline(function: () -> Unit) {
}
        """
        val findings = NoCallbacksInFunctions(Config.empty).lint(code)
        findings shouldHaveSize 1
    }

    @Test
    fun `does not report inline function if allowed`() {
        val code = """
inline fun myinline(function: () -> Unit) {
}
        """
        val findings = NoCallbacksInFunctions(TestConfig("allowInline" to true)).lint(code)
        findings shouldHaveSize 0
    }

    @Test
    fun `reports non inline callback when only inline callbacks are allowed`() {
        val code = """
        fun notInline(function: () -> Unit) {
            function()
        }
        """
        val findings = NoCallbacksInFunctions(TestConfig("allowInline" to true)).lint(code)
        findings shouldHaveSize 1
    }
}
