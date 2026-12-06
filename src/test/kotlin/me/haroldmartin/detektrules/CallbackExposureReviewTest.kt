package me.haroldmartin.detektrules

import io.gitlab.arturbosch.detekt.rules.KotlinCoreEnvironmentTest
import io.gitlab.arturbosch.detekt.test.TestConfig
import io.gitlab.arturbosch.detekt.test.compileAndLintWithContext
import io.kotest.matchers.shouldBe
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreEnvironment
import org.jetbrains.kotlin.psi.KtParameter
import org.junit.jupiter.api.Test

@KotlinCoreEnvironmentTest
internal class CallbackExposureReviewTest(private val env: KotlinCoreEnvironment) {
    @Test
    fun `follows stored callable values and delegated state without relying on their wrappers`() {
        val code = """
        import kotlin.reflect.KProperty
        interface Action { fun run() }
        class Registry<T>(var handler: T? = null, var action: Action? = null,
            var actions: List<() -> Unit> = emptyList()) {
            val queues = mutableMapOf<String, String.() -> Unit>()
        }
        fun extensionResult() = Registry<(MutableList<Int>) -> Unit>().apply {
            val live: (MutableList<Int>) -> Unit = { retainedExtension: MutableList<Int> -> retainedExtension.clear() }
            queues.getOrPut("key") { return@getOrPut { handler = live } }
        }
        fun extensionResultDirect() = Registry<(MutableList<Int>) -> Unit>().apply {
            queues.getOrPut("key") { return@getOrPut { handler = { directExtension: MutableList<Int> -> directExtension.clear() } } }
        }
        fun referenceThroughObject() = Registry<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { methodBefore: MutableList<Int> -> methodBefore.clear() }
            action = object : Action {
                override fun run() { actions = listOf(this::install) }
                private fun install() { handler = cb }
            }
            cb = { methodAfter: MutableList<Int> -> methodAfter.clear() }
        }
        fun referenceThroughObjectDirect() = Registry<(MutableList<Int>) -> Unit>().apply {
            action = object : Action {
                override fun run() { actions = listOf(this::install) }
                private fun install() { handler = { directMethod: MutableList<Int> -> directMethod.clear() } }
            }
        }
        class Wrapper<T>(val registry: Registry<T>)
        class SharedDelegate<T>(private val shared: Registry<T>) {
            operator fun getValue(owner: Any?, property: KProperty<*>): Wrapper<T> = Wrapper(shared)
        }
        class Holder<T> {
            val backing = Registry<T>()
            val wrapper by SharedDelegate(backing)
        }
        fun wrappedSharedState() = Holder<(MutableList<Int>) -> Unit>().apply {
            wrapper.registry.handler = { viaWrapper: MutableList<Int> -> viaWrapper.clear() }
        }
        object Published {
            var runWriter: (() -> Unit)? = null
            fun read() { runWriter?.invoke() }
        }
        class Publisher(registry: Leaky<*>) {
            init { Published.runWriter = { registry.writer?.invoke() } }
            operator fun getValue(owner: Any?, property: KProperty<*>): Int = 0
        }
        class Leaky<T>(var handler: T? = null, var writer: (() -> Unit)? = null, var reader: (() -> Unit)? = null) {
            val leaks by Publisher(this)
        }
        fun delegatedPublication() = Leaky<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { beforePublication: MutableList<Int> -> beforePublication.clear() }
            writer = { cb = { ranBeforeClear: MutableList<Int> -> ranBeforeClear.clear() } }
            Published.read()
            writer = null
            reader = { handler = cb }
        }
        """
        names(code) shouldBe listOf(
            "retainedExtension",
            "directExtension",
            "methodBefore",
            "methodAfter",
            "viaWrapper",
            "beforePublication",
            "ranBeforeClear",
        )
    }

    @Test
    fun `follows a protected hook called by an inherited public method`() {
        val code = """
        abstract class Hook {
            fun run() { perform() }
            protected abstract fun perform()
            protected abstract fun unused()
        }
        class Registry<T>(var handler: T? = null, var hook: Hook? = null)
        fun example() = Registry<(MutableList<Int>) -> Unit>().apply {
            hook = object : Hook() {
                override fun perform() { handler = { reachable: MutableList<Int> -> reachable.clear() } }
                override fun unused() { handler = { unreachable: MutableList<Int> -> unreachable.clear() } }
            }
        }
        """
        names(code) shouldBe listOf("reachable")
    }

    @Test
    fun `follows only the effective hook calls of an exposed object`() {
        val code = """
            abstract class Hook {
                open fun runHook() { run { perform() } }
                protected abstract fun perform()
                fun forward(other: Hook) { other.run { perform() } }
                fun discarded() {
                    val unused = { perform() }
                }
            }
            class Registry<T>(var handler: T? = null, var hook: Hook? = null)
            fun inherited() = Registry<(MutableList<Int>) -> Unit>().apply {
                hook = object : Hook() {
                    override fun perform() { handler = { reached: MutableList<Int> -> reached.clear() } }
                }
            }
            fun hidden() = Registry<(MutableList<Int>) -> Unit>().apply {
                hook = object : Hook() {
                    override fun runHook() {}
                    override fun perform() { handler = { unreachable: MutableList<Int> -> unreachable.clear() } }
                }
            }
            fun explicitSuper() = Registry<(MutableList<Int>) -> Unit>().apply {
                hook = object : Hook() {
                    override fun runHook() { super.runHook() }
                    override fun perform() { handler = { throughSuper: MutableList<Int> -> throughSuper.clear() } }
                }
            }
        """
        names(code) shouldBe listOf("reached", "throughSuper")
    }

    private fun names(code: String): List<String?> =
        AvoidMutableCollections(TestConfig("allowPrivateAndLocal" to "true")).compileAndLintWithContext(env, code)
            .mapNotNull { (it.entity.ktElement?.parent as? KtParameter)?.name }
}
