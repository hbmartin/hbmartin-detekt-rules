package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.test.TestConfig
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
            val code = """
                class Node(private val next: Node?) { $members }
                fun use(node: Node) = (@Suppress("AvoidMutableCollections") (node.a as MutableList<Int>)).subList(0, 1).size
            """.trimIndent()
            val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
            findings.map { it.entity.ktElement.text }.sorted() shouldBe
                listOf("also { it.clear() }", "also { it.size }", "mutableListOf(1)")
        }
    }

    @Test
    fun `declaration covered factories stay covered inside scope lambdas`() {
        val code = """
            val a: MutableList<Int> = mutableListOf(1, 2).apply { subList(0, 1).clear() }
            val b = mutableListOf(1, 2).also { it.also { it.clear() } }
            fun make(): MutableList<Int> = mutableListOf(1, 2).let { it.subList(0, 1).clear(); it }
            val c = with(mutableListOf(1, 2)) { subList(0, 1).clear(); this }
            @Suppress("AvoidMutableCollections")
            val accepted = mutableListOf(1, 2).apply { subList(0, 1).clear() }
            val hidden = @Suppress("AvoidMutableCollections") mutableListOf(1, 2).apply { add(3) }
            val hiddenUse = hidden.also { it.clear() }.size
        """.trimIndent()
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.location.source.line to it.entity.ktElement.text } shouldBe listOf(
            1 to "MutableList<Int>",
            2 to "mutableListOf(1, 2).also { it.also { it.clear() } }",
            3 to "MutableList<Int>",
            4 to "with(mutableListOf(1, 2)) { subList(0, 1).clear(); this }",
            8 to "also { it.clear() }",
        )
    }

    @Test
    fun `non mutable lambda receivers do not cover smart casts or suppressed casts`() {
        val code = """
            fun demo() {
                val fromAny: Any.() -> Unit = {
                    (this as @Suppress("AvoidMutableCollections") MutableList<Int>).also { it.clear() }
                }
                val fromList: List<Int>.() -> Unit = {
                    if (this is MutableList<Int>) {
                        subList(0, 1).also { it.clear() }
                    }
                }
                val fromMutable: MutableList<Int>.() -> Unit = {
                    subList(0, 1).also { it.clear() }
                }
            }
        """.trimIndent()
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.location.source.line to it.entity.ktElement.text } shouldBe listOf(
            3 to "also { it.clear() }",
            6 to "MutableList<Int>",
            7 to "subList(0, 1)",
            10 to "MutableList<Int>",
        )
    }

    @Test
    fun `fold accumulator tracks lambda feedback and reduce forwards fixed size elements`() {
        val code = """
            fun testFold(visible: MutableList<Int>) {
                val hidden: List<Int> = @Suppress("AvoidMutableCollections") mutableListOf(1)
                val hiddenMut = @Suppress("AvoidMutableCollections") mutableListOf(1)
                listOf(1, 2).fold<Int, List<Int>>(visible) { acc, i ->
                    if (i == 1) hidden
                    else (acc as @Suppress("AvoidMutableCollections") MutableList<Int>).also { it.clear() }
                }
                val result: MutableList<Int> = listOf(1, 2).fold(visible) { acc, i ->
                    if (i == 1) hiddenMut else { acc.also { it.clear() }; visible }
                }
                result.size
                listOf(1, 2).fold(visible) { acc, _ -> acc.apply { add(1) } }
            }
            val hiddenA = @Suppress("AvoidMutableCollections") mutableListOf(1)
            val hiddenB = @Suppress("AvoidMutableCollections") mutableListOf(2)
            val reduced = listOf(hiddenA, hiddenB).reduce { acc, _ -> acc }.size
        """.trimIndent()
        val defaultFindings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        defaultFindings.map { it.entity.location.source.line to it.entity.ktElement.text } shouldBe listOf(
            1 to "MutableList<Int>",
            6 to "also { it.clear() }",
            8 to "MutableList<Int>",
            9 to "also { it.clear() }",
            16 to "reduce { acc, _ -> acc }",
        )
        val allowLocal = AvoidMutableCollections(TestConfig("allowPrivate" to true, "allowLocal" to true)).lintWithContext(env, code)
        allowLocal.map { it.entity.location.source.line to it.entity.ktElement.text } shouldBe listOf(
            1 to "MutableList<Int>",
            16 to "reduce { acc, _ -> acc }",
        )
    }

    @Test
    fun `tracks unqualified map views, backing field getters, and null only paths`() {
        val code = """
            fun MutableMap<String, Int>.views() {
                keys.also { it.clear() }
                values.also { it.clear() }
            }
            fun useMap(map: MutableMap<String, Int>) {
                map.run { keys }.also { it.clear() }
                with(map) { entries.also { it.clear() } }
            }
            class Holder {
                val items: List<Int> = mutableListOf(1)
                    get() = field
            }
            fun readField(h: Holder) {
                (h.items as @Suppress("AvoidMutableCollections") MutableList<Int>).also { it.clear() }
            }
            fun deadBindings(known: MutableList<Int>, flag: Boolean) {
                val dead: List<Int>? = null
                val never: List<Int>? = if (flag) null else error("x")
                val hidden = @Suppress("AvoidMutableCollections") mutableListOf(2)
                ((dead as? @Suppress("AvoidMutableCollections") MutableList<Int>) ?: known).also { it.clear() }
                ((never as? @Suppress("AvoidMutableCollections") MutableList<Int>) ?: known).also { it.clear() }
                ((dead as? @Suppress("AvoidMutableCollections") MutableList<Int>) ?: hidden).also { it.clear() }
            }
        """.trimIndent()
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.location.source.line to it.entity.ktElement.text } shouldBe listOf(
            1 to "MutableMap<String, Int>",
            5 to "MutableMap<String, Int>",
            10 to "mutableListOf(1)",
            16 to "MutableList<Int>",
            22 to "also { it.clear() }",
        )
    }
}
