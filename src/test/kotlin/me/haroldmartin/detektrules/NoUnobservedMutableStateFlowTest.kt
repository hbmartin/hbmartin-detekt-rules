package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.test.junit.KotlinCoreEnvironmentTest
import dev.detekt.test.lintWithContext
import dev.detekt.test.utils.KotlinEnvironmentContainer
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

@KotlinCoreEnvironmentTest
internal class NoUnobservedMutableStateFlowTest(private val env: KotlinEnvironmentContainer) {
    @Test
    fun `requires a private flow and at least one use with no escape or atomic update`() {
        val code = """
            import kotlinx.coroutines.flow.*
            import kotlinx.coroutines.flow.MutableStateFlow as State

            private val saved = State(1)
            val exposed = State(0)
            private val unused = State(false)
            private val observed = State(0)
            private val counter = State(0)
            private val atomic = State(0)
            private val collected = State(0)
            private val escaped = State(0)
            private val emitted = State(0)
            val output = observed.asStateFlow()
            fun pass() = escaped
            suspend fun watch() { collected.collect { println(it) } }
            fun use() {
                saved.value = 1
                exposed.value = 1
                observed.value = 2
                counter.value = 3
                counter.update { it + 1 }
                atomic.compareAndSet(atomic.value, 4)
                println(collected.value)
                escaped.value = 4
                emitted.value = 5
                emitted.tryEmit(6)
            }
            class Box {
                private val saved = State(0)
                fun get() = this.saved.value
                fun shadow() { val saved = State(4); saved.asStateFlow() }
            }
        """
        NoUnobservedMutableStateFlow(Config.empty).lintWithContext(env, code)
            .map { it.entity.ktElement.text } shouldBe listOf("private val saved = State(1)", "private val saved = State(0)")
    }
}
