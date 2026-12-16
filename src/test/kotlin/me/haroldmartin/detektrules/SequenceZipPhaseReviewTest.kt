package me.haroldmartin.detektrules

import dev.detekt.test.TestConfig
import dev.detekt.test.junit.KotlinCoreEnvironmentTest
import dev.detekt.test.lintWithContext
import dev.detekt.test.utils.KotlinEnvironmentContainer
import io.kotest.matchers.shouldBe
import org.jetbrains.kotlin.psi.KtParameter
import org.junit.jupiter.api.Disabled
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout

@Disabled(NEEDS_FLOW_ANALYSIS)
@KotlinCoreEnvironmentTest
internal class SequenceZipPhaseReviewTest(private val env: KotlinEnvironmentContainer) {
    @Test
    fun `reports callbacks published by a running reduction on a failed zip check`() {
        val cases = mapOf(
            "seed" to "sequenceOf(1).onEach { write() }.runningReduce(Int::plus).zip(emptySequence<Int>())",
            "reduction" to "sequenceOf(1, 2).runningReduce { acc, item -> write(); acc + item }.zip(sequenceOf(0))",
            "indexed" to "sequenceOf(1, 2).runningReduceIndexed { _, acc, item -> write(); acc + item }.zip(sequenceOf(0))",
            "limited" to "sequenceOf(1, 2).runningReduce { acc, item -> write(); acc + item }.zip(sequenceOf(0)).take(1)",
        )
        val code = cases.entries.joinToString(
            separator = "\n",
            prefix = "class Registry<T>(var handler: T? = null)\n",
        ) { (name, expression) ->
            """
            fun ${name}Case() = Registry<(MutableList<Int>) -> Unit>().apply {
                var current: (MutableList<Int>) -> Unit = { _: List<Int> -> }
                fun write() { current = { $name: MutableList<Int> -> $name.clear() } }
                $expression.toList()
                handler = current
            }
            """.trimIndent()
        }
        reportedParameters(code) shouldBe listOf("seed", "reduction", "indexed")
    }

    @Test
    @Timeout(45)
    fun `transfers writes and collection changes through large reordered zip replays`() {
        val code = """
            class Registry<T>(var handler: T? = null, var writer: (() -> Unit)? = null, var reader: (() -> Unit)? = null)
            fun unknown(): Sequence<Int> = error("opaque")
            fun earlier() = Registry<(MutableList<Int>) -> Unit>().apply {
                var current: (MutableList<Int>) -> Unit = { _: List<Int> -> }
                unknown().take(Int.MAX_VALUE).zip(unknown()).shuffled().onEach {
                    writer = { current = { installed: MutableList<Int> -> installed.clear() } }
                }.filter { kotlin.random.Random.nextBoolean() }.take(2).toList()
                reader = { handler = current }
            }
            fun collection() = Registry<(MutableList<Int>) -> Unit>().apply {
                val callbacks = mutableListOf<(MutableList<Int>) -> Unit>()
                unknown().take(Int.MAX_VALUE).zip(unknown()).shuffled().onEach {
                    callbacks.add { collected: MutableList<Int> -> collected.clear() }
                }.filter { kotlin.random.Random.nextBoolean() }.take(2).toList()
                handler = callbacks.firstOrNull()
            }
        """.trimIndent()
        val findings = AvoidMutableCollections(TestConfig("allowPrivateAndLocal" to true))
            .lintWithContext(env, code)
            .mapNotNull { (it.entity.ktElement.parent as? KtParameter)?.name }
        findings shouldBe listOf("installed", "collected")
    }

    @Test
    @Timeout(45)
    fun `indexes a very large reordered zip with a published callback`() {
        val cases = mapOf(
            "stationary" to "false",
            "mixed" to "kotlin.random.Random.nextBoolean()",
        )
        val code = cases.entries.joinToString(
            separator = "\n",
            prefix = "class Registry<T>(var handler: T? = null)\nfun unknown(): Sequence<Int> = error(\"opaque\")\n",
        ) { (name, predicate) ->
            """
            fun ${name}Case() = Registry<(MutableList<Int>) -> Unit>().apply {
                var current: (MutableList<Int>) -> Unit = { _: List<Int> -> }
                unknown().take(Int.MAX_VALUE).zip(unknown()).shuffled().onEach {
                    current = { $name: MutableList<Int> -> $name.clear() }
                }.filter { $predicate }.take(2).toList()
                handler = current
            }
            """.trimIndent()
        }
        reportedParameters(code) shouldBe listOf("stationary", "mixed")
    }

    private fun reportedParameters(code: String): List<String> =
        AvoidMutableCollections(TestConfig("allowPrivateAndLocal" to true))
            .lintWithContext(env, code)
            .mapNotNull { (it.entity.ktElement.parent as? KtParameter)?.name }
}
