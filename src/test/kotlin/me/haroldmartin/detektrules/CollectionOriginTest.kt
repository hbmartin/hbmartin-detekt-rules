package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.test.junit.KotlinCoreEnvironmentTest
import dev.detekt.test.lintWithContext
import dev.detekt.test.utils.KotlinEnvironmentContainer
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertTimeoutPreemptively
import java.time.Duration

@KotlinCoreEnvironmentTest
internal class CollectionOriginTest(private val env: KotlinEnvironmentContainer) {
    @Test
    fun `intersections and subtypes qualify independently of smart cast origins`() {
        val code = """
        interface Marker
        fun size(value: Marker) = if (value is MutableList<*>) value.also { it.clear() }.size else 0

        class Bag(private val inner: MutableList<Int>) : MutableList<Int> by inner
        val values = listOf(1)
        val bagSize = if (values is Bag) values.also { it.clear() }.size else 0
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "MutableList<*>", "also { it.clear() }", "MutableList<Int>", "MutableList<Int>", "Bag", "also { it.clear() }",
        )
    }

    @Test
    fun `shared generic reads stay bounded and identity remains unknown`() {
        val depth = 40
        val levels = (1..depth).joinToString("\n") { level ->
            "val b$level = Box(run { if (flag) b${level - 1}.value else b${level - 1}.value })"
        }
        val rule = AvoidMutableCollections(Config.empty)
        val findings = assertTimeoutPreemptively(Duration.ofSeconds(10)) {
            rule.lintWithContext(env, """
            class Box<T>(val value: T)
            val b0 = buildList { add(Box(mutableListOf(1))); Unit }.single()
            fun chain(flag: Boolean) {
            $levels
            b$depth.value.also { it.clear() }
            }
            """.trimIndent(),)
        }
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "val b0 = buildList { add(Box(mutableListOf(1))); Unit }.single()",
        ) + (1..depth).map { level ->
            "run { if (flag) b${level - 1}.value else b${level - 1}.value }"
        } + "also { it.clear() }"
    }

    @Test
    fun `cyclic generic results agree in both declaration orders`() {
        val declarations = listOf(
            """object First {
                val one: Wrapped = Box(run { if (route == "second") two.value else source.value })
            }""",
            """object Second {
                val two: Wrapped = Box(run { if (route == "first") one.value else source.value })
            }""",
        )
        listOf(declarations, declarations.reversed()).forEach { ordered ->
            val code = """
            import First.one
            import Second.two

            class Box<T>(val value: T)
            typealias Wrapped = Box<MutableList<Int>>
            private val source = buildList { add(Box(mutableListOf(0))); Unit }.single()
            private val route = listOf("first").single()
            ${ordered.joinToString("\n")}

            fun inspectBoth() {
                one.value.also { first -> first.clear() }
                two.value.also { second -> second.clear() }
            }
            """
            val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
            val sites = findings.map { it.entity.ktElement.text }
            val runs = ordered.map { it.substringAfter("Box(").substringBeforeLast(")") }
            sites shouldBe listOf(
                "MutableList<Int>",
                "private val source = buildList { add(Box(mutableListOf(0))); Unit }.single()",
                "Wrapped", runs.first(), "Wrapped", runs.last(),
                "also { first -> first.clear() }", "also { second -> second.clear() }",
            )
        }
    }

    @Test
    fun `each recursive getter keeps its first visible call in either declaration order`() {
        val a = """
            val a: List<Int> get() =
                (@Suppress("AvoidMutableCollections") (b as MutableList<Int>)).also { it.size }.also {}
        """
        val b = """
            val b: List<Int> get() = if (next == null) mutableListOf(1)
                else (@Suppress("AvoidMutableCollections") (next.a as MutableList<Int>)).also { it.clear() }.also {}
        """
        for (members in listOf(a + b, b + a)) {
            val code = "class Node(private val next: Node?) { $members }"
            val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
            findings.map { it.entity.ktElement.text }.sorted() shouldBe
                listOf("also { it.clear() }", "also { it.size }", "mutableListOf(1)")
        }
    }
}
