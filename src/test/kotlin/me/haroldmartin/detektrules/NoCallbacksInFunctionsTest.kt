package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.test.TestConfig
import dev.detekt.test.lint
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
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

    @Test
    fun `reports nullable callbacks with and without a default`() {
        val code = """
        fun withDefault(onDone: ((String) -> Unit)? = null) {
            onDone?.invoke("done")
        }
        fun withoutDefault(onDone: (() -> Unit)?) {
            onDone?.invoke()
        }
        fun suspending(onDone: (suspend (Int) -> Unit)?) {
            println(onDone)
        }
        fun parenthesized(onDone: ((Int) -> Unit)) {
            onDone(1)
        }
        fun notACallback(name: String?, names: List<(Int) -> Unit>?) {
            println(name)
            println(names)
        }
        """
        val findings = NoCallbacksInFunctions(Config.empty).lint(code)
        findings.map { it.message } shouldBe listOf(
            "withDefault should not have callbacks: ((String) -> Unit)?",
            "withoutDefault should not have callbacks: (() -> Unit)?",
            "suspending should not have callbacks: (suspend (Int) -> Unit)?",
            "parenthesized should not have callbacks: ((Int) -> Unit)",
        )
    }

    @Test
    fun `applies allowReceivers to nullable receiver callbacks`() {
        val code = """
        fun configure(block: (StringBuilder.() -> Unit)? = null, onDone: (() -> Unit)? = null) {
            println(block)
            onDone?.invoke()
        }
        fun build(block: (StringBuilder.() -> Unit)?) {
            println(block)
        }
        """
        val allowed = NoCallbacksInFunctions(Config.empty).lint(code)
        allowed.map { it.message } shouldBe listOf("configure should not have callbacks: (() -> Unit)?")

        val disallowed = NoCallbacksInFunctions(TestConfig("allowReceivers" to false)).lint(code)
        disallowed.map { it.message } shouldBe listOf(
            "configure should not have callbacks: (StringBuilder.() -> Unit)?, (() -> Unit)?",
            "build should not have callbacks: (StringBuilder.() -> Unit)?",
        )
    }

    @Test
    fun `does not treat a function type that takes a receiver lambda as a receiver callback`() {
        val code = """
        fun register(handler: (String.() -> Unit) -> Unit) {
            handler { println(this) }
        }
        """
        val findings = NoCallbacksInFunctions(Config.empty).lint(code)
        findings shouldHaveSize 1
    }
}
