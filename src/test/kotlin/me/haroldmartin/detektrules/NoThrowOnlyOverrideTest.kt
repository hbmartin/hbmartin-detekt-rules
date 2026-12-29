package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.test.junit.KotlinCoreEnvironmentTest
import dev.detekt.test.lintWithContext
import dev.detekt.test.utils.KotlinEnvironmentContainer
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

@KotlinCoreEnvironmentTest
internal class NoThrowOnlyOverrideTest(private val env: KotlinEnvironmentContainer) {
    @Test
    fun `reports overriding functions and accessors that only throw`() {
        val code = """
        interface Store {
            fun save(text: String)
            val size: Int
            var label: String
        }
        class ReadOnlyStore : Store {
            override fun save(text: String) = throw UnsupportedOperationException(text)
            override val size: Int
                get() = error("no size")
            override var label: String
                get() = "fixed"
                set(value) {
                    throw UnsupportedOperationException(value)
                }
        }
        """
        val findings = NoThrowOnlyOverride(Config.empty).lintWithContext(env, code)
        findings.map { it.message } shouldBe listOf(
            "Override `save` only throws",
            "The getter of override `size` only throws",
            "The setter of override `label` only throws",
        )
    }

    @Test
    fun `reports a block body whose only statement throws`() {
        NoThrowOnlyOverride(Config.empty).shouldReportMarkedLines(
            env,
            """
            fun fail(reason: String): Nothing = throw IllegalStateException(reason)
            abstract class Shape {
                abstract fun area(): Double
                abstract fun scale(factor: Double): Shape
                open fun name(): String = "shape"
                open fun sides(): Int = throw IllegalStateException("unknown")
            }
            class Point : Shape() {
                override fun area(): Double { // reported
                    throw UnsupportedOperationException("a point has no area")
                }
                override fun scale(factor: Double): Shape { // reported
                    error("cannot scale ${'$'}factor")
                }
                override fun name(): String = fail("no name") // reported
                override fun sides(): Int = (throw IllegalStateException("none")) // reported
            }
            class Line : Shape() {
                override fun area(): Double { // reported
                    return throw UnsupportedOperationException("a line has no area")
                }
                override fun scale(factor: Double): Shape { // reported
                    return fail("cannot scale ${'$'}factor")
                }
            }
            """,
        )
    }

    @Test
    fun `does not report a body that returns, whatever the type of its one statement`() {
        NoThrowOnlyOverride(Config.empty).shouldReportMarkedLines(
            env,
            """
            inline fun forever(step: () -> Unit): Nothing {
                while (true) step()
            }
            interface Scale {
                fun grade(score: Int): String
                fun compare(left: Int, right: Int): Int
                fun label(score: Int): String
                fun reset()
                fun refuse(): String
                fun settle(start: Int): Int
                fun spin(): Int
            }
            class Letters : Scale {
                override fun settle(start: Int): Int {
                    forever {
                        if (start > 0) return start
                    }
                }
                override fun spin(): Int { // reported
                    forever { println("spinning") }
                }
                override fun grade(score: Int): String {
                    return "A"
                }
                override fun compare(left: Int, right: Int): Int {
                    when {
                        left < right -> return -1
                        left > right -> return 1
                        else -> return 0
                    }
                }
                override fun label(score: Int): String {
                    if (score > 50) return "pass" else return "fail"
                }
                override fun reset() {
                    return
                }
                override fun refuse(): String { // reported
                    throw UnsupportedOperationException()
                }
            }
            """,
        )
    }

    @Test
    fun `does not report a safe call, which is skipped for a null receiver`() {
        NoThrowOnlyOverride(Config.empty).shouldReportMarkedLines(
            env,
            """
            class Handler(val child: Handler? = null) {
                fun fail(): Nothing = error("failed")
            }
            fun Handler?.alwaysFail(): Nothing = error("always")
            interface Service {
                fun stop()
                fun expr(): Any?
                fun deep()
                val value: Any?
                fun halt()
                fun quit()
                fun ext()
                fun chainedExt()
            }
            class Relay(private val maybe: Handler?, private val handler: Handler) : Service {
                override fun stop() {
                    maybe?.fail()
                }
                override fun expr(): Any? = maybe?.fail()
                override fun deep() {
                    maybe?.child?.fail()
                }
                override val value: Any?
                    get() = maybe?.fail()
                override fun halt() { // reported
                    handler.fail()
                }
                override fun quit() = handler.fail() // reported
                override fun ext() { // reported
                    maybe.alwaysFail()
                }
                override fun chainedExt() { // reported
                    maybe?.child.alwaysFail()
                }
            }
            """,
        )
    }

    @Test
    fun `reports throw-only overrides whose arguments contain local returns, while exempting returns from the override`() {
        NoThrowOnlyOverride(Config.empty).shouldReportMarkedLines(
            env,
            """
            inline fun forever(step: () -> Unit): Nothing {
                while (true) step()
            }
            interface Store {
                fun save(text: String)
                fun delete(id: String)
                fun compute(): Int
                val size: Int
            }
            class RejectingStore(private val ready: Boolean) : Store {
                override fun save(text: String) { // reported
                    error(
                        buildString {
                            if (text.isEmpty()) return@buildString
                            append(text)
                        },
                    )
                }
                override fun delete(id: String) { // reported
                    throw UnsupportedOperationException(
                        run {
                            if (id.isEmpty()) return@run "empty"
                            id
                        },
                    )
                }
                override fun compute(): Int { // reported
                    error(fun(): String { return "nope" }())
                }
                override val size: Int
                    get() {
                        forever {
                            if (ready) return 1
                        }
                    }
            }
            """,
        )
    }

    @Test
    fun `does not report non-throwing Nothing calls or generic Nothing overrides`() {
        NoThrowOnlyOverride(Config.empty).shouldReportMarkedLines(
            env,
            """
            import kotlinx.coroutines.awaitCancellation
            import kotlinx.coroutines.flow.Flow
            import kotlinx.coroutines.flow.FlowCollector
            import kotlinx.coroutines.flow.SharedFlow
            import kotlin.system.exitProcess

            interface Box<T> {
                fun get(): T
            }
            interface SubBox<U> : Box<U>
            interface Runner {
                suspend fun run()
                fun terminate()
            }
            class CustomFlow(private val backing: SharedFlow<Int>) : Flow<Int> {
                override suspend fun collect(collector: FlowCollector<Int>) {
                    backing.collect(collector)
                }
            }
            class IdleRunner : Runner {
                override suspend fun run() = awaitCancellation()
                override fun terminate() = exitProcess(0)
            }
            class EmptyBox : Box<Nothing> {
                override fun get() = throw NoSuchElementException()
            }
            class NestedEmptyBox : SubBox<Nothing> {
                override fun get() = throw NoSuchElementException()
            }
            class BrokenBox : Box<Int> {
                override fun get() = throw NoSuchElementException() // reported
            }
            class NullableNothingBox : Box<Nothing?> {
                override fun get() = throw NoSuchElementException() // reported
            }
            """,
        )
    }

    @Test
    fun `does not report unfinished code, members that never return, or bodies that do more`() {
        NoThrowOnlyOverride(Config.empty).shouldReportMarkedLines(
            env,
            """
            interface Job {
                fun run(): Int
                fun abort(): Nothing
                fun stop(): Nothing
                fun describe(): String
                fun retry(times: Int): Int
                val id: Int
            }
            class Draft : Job {
                override fun run(): Int = TODO()
                override fun abort(): Nothing = throw IllegalStateException("aborted")
                override fun stop() = throw IllegalStateException("stopped")
                override fun describe(): String {
                    throw NotImplementedError()
                }
                override fun retry(times: Int): Int {
                    println(times)
                    throw IllegalStateException("gave up")
                }
                override val id: Int
                    get() = TODO("later")
            }
            class Refusing : Job {
                override fun run(): Int = if (id > 0) 1 else throw IllegalStateException("no id")
                override fun abort(): Nothing = throw IllegalStateException("aborted")
                override fun stop(): Nothing = throw IllegalStateException("stopped")
                override fun describe(): String = throw UnsupportedOperationException() // reported
                override fun retry(times: Int): Int = times
                override val id: Int = 1
            }
            open class Plain {
                open fun go(): Int = throw IllegalStateException("not an override")
                fun stay(): Int = throw IllegalStateException("not an override")
            }
            """,
        )
    }
}
