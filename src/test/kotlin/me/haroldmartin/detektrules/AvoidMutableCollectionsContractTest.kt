package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.test.TestConfig
import dev.detekt.test.junit.KotlinCoreEnvironmentTest
import dev.detekt.test.lintWithContext
import dev.detekt.test.utils.KotlinEnvironmentContainer
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

@KotlinCoreEnvironmentTest
internal class AvoidMutableCollectionsContractTest(private val env: KotlinEnvironmentContainer) {
    private val allowLocal = TestConfig("allowPrivateAndLocal" to true)

    @Test
    fun `retains only the exposed callback input when local use is allowed`() {
        val code = """
            fun handler() = { items: MutableList<Int> -> items.size }
            fun erased(): Any = { items: MutableSet<Int> -> items.size }
            private fun hidden() = { items: MutableMap<Int, Int> -> items.size }
        """.trimIndent()

        sites(code) shouldBe listOf("MutableList<Int>", "MutableSet<Int>", "MutableMap<Int, Int>")
        sites(code, allowLocal) shouldBe listOf("MutableList<Int>")
    }

    @Test
    fun `only a hidden initializer moves the finding to the first visible use in either order`() {
        val declarations = """
            private val visible = mutableListOf(1)
            @Suppress("AvoidMutableCollections")
            private val accepted = mutableListOf(2)
            private val hidden = @Suppress("AvoidMutableCollections") mutableListOf(3)
        """.trimIndent()
        val uses = """
            fun checkSizes() {
                visible.also { it.size }
                accepted.also { it.size }
                hidden.also { it.isEmpty() }.also {}
            }
        """.trimIndent()
        val firstUse = "also { it.isEmpty() }"
        val factory = "mutableListOf(1)"

        sites("$declarations\n$uses") shouldBe listOf(factory, firstUse)
        sites("$uses\n$declarations") shouldBe listOf(firstUse, factory)
        sites("$declarations\n$uses", allowLocal) shouldBe emptyList<String>()
    }

    @Test
    fun `a missing delegate expression does not hide a later mutable type`() {
        val code = """
            class Holder { val unfinished: Int by }
            fun count(items: MutableSet<Int>) = items.size
        """.trimIndent()

        val findings = AvoidMutableCollections(allowLocal).lintWithContext(env, code, allowCompilationErrors = true)
        findings.map { it.entity.location.source.line to it.entity.ktElement.text } shouldBe
            listOf(2 to "MutableSet<Int>")
    }

    private fun sites(code: String, config: Config = Config.empty): List<String> =
        AvoidMutableCollections(config).lintWithContext(env, code).map { it.entity.ktElement.text }
}
