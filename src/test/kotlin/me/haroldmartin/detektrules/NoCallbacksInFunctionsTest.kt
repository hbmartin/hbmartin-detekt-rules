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
    fun `reports nullable callbacks`() {
        val code = """
        fun nullable(callback: ((Int) -> Unit)?) = callback?.invoke(1)
        fun withDefault(callback: (() -> Unit)? = null) = callback?.invoke()
        fun suspending(callback: (suspend () -> Unit)?) = callback
        fun notACallback(name: String?) = name
        """
        val findings = NoCallbacksInFunctions(Config.empty).lint(code)
        findings.map { it.message } shouldBe listOf(
            "nullable should not have callbacks: ((Int) -> Unit)?",
            "withDefault should not have callbacks: (() -> Unit)?",
            "suspending should not have callbacks: (suspend () -> Unit)?",
        )
    }

    @Test
    fun `reports callbacks that take a receiver lambda`() {
        val code = """
        fun nested(callback: (String.() -> Unit) -> Unit) = callback { }
        fun receiver(block: String.() -> Unit) = "".block()
        fun nullableReceiver(block: (String.() -> Unit)?) = block?.invoke("")
        """
        val findings = NoCallbacksInFunctions(Config.empty).lint(code)
        findings.map { it.message } shouldBe listOf("nested should not have callbacks: (String.() -> Unit) -> Unit")
    }

    @Test
    fun `reports callbacks behind a typealias in the same file`() {
        val code = """
        typealias Done = () -> Unit
        typealias MaybeDone = Done?
        typealias Handler<T> = (T) -> Unit
        typealias Block = String.() -> Unit
        typealias Name = String

        fun aliased(callback: Done) = callback()
        fun chained(callback: MaybeDone) = callback?.invoke()
        fun generic(callback: Handler<Int>) = callback(1)
        fun receiver(block: Block) = "".block()
        fun notACallback(name: Name) = name

        class Screen {
            typealias Tapped = () -> Unit
            fun nested(callback: Tapped) = callback()
        }
        """
        val findings = NoCallbacksInFunctions(Config.empty).lint(code)
        findings.map { it.message } shouldBe listOf(
            "aliased should not have callbacks: Done",
            "chained should not have callbacks: MaybeDone",
            "generic should not have callbacks: Handler<Int>",
            "nested should not have callbacks: Tapped",
        )
    }

    @Test
    fun `does not follow a typealias hidden by a type parameter or nested class`() {
        val code = """
        typealias Handler = () -> Unit

        fun aliased(handler: Handler) = handler()
        fun <Handler> typeParameter(handler: Handler) = handler

        class Generic<Handler> {
            fun classTypeParameter(handler: Handler) = handler
        }

        class Outer {
            class Handler
            fun nestedClass(handler: Handler) = handler
        }
        """
        val findings = NoCallbacksInFunctions(Config.empty).lint(code)
        findings.map { it.message } shouldBe listOf("aliased should not have callbacks: Handler")
    }
}
