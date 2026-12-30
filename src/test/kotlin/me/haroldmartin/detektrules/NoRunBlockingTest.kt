package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.test.lint
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

internal class NoRunBlockingTest {
    @Test
    fun `reports runBlocking call`() {
        val code = """
        import kotlinx.coroutines.runBlocking

        fun blocking(): Int = runBlocking {
            41 + 1
        }
        """
        val findings = NoRunBlocking(Config.empty).lint(code)
        findings shouldHaveSize 1
    }

    @Test
    fun `reports runBlocking called through an import alias`() {
        val code = """
        import kotlinx.coroutines.runBlocking as block
        import kotlinx.coroutines.coroutineScope as scoped

        fun blocking(): Int = block { 41 + 1 }
        fun qualified(): Int = kotlinx.coroutines.runBlocking { 1 }
        suspend fun suspending(): Int = scoped { 2 }
        class Worker { fun block(): Int = 3 }
        fun member(worker: Worker): Int = worker.block()
        """
        val findings = NoRunBlocking(Config.empty).lint(code)
        findings.map { it.entity.location.source.line } shouldBe listOf(5, 6)
    }

    @Test
    fun `does not report other coroutine builders`() {
        val code = """
        import kotlinx.coroutines.CoroutineScope
        import kotlinx.coroutines.Dispatchers
        import kotlinx.coroutines.launch

        fun launching() {
            CoroutineScope(Dispatchers.Default).launch {
                println("hi")
            }
        }
        """
        val findings = NoRunBlocking(Config.empty).lint(code)
        findings shouldHaveSize 0
    }

    @Test
    fun `does not report invoking a lambda expression`() {
        val code = """
        val answer = ({ 42 })()
        """
        val findings = NoRunBlocking(Config.empty).lint(code)
        findings shouldHaveSize 0
    }
}
