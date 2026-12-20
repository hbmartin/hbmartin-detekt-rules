package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.test.junit.KotlinCoreEnvironmentTest
import dev.detekt.test.TestConfig
import dev.detekt.test.lintWithContext
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import dev.detekt.test.utils.KotlinEnvironmentContainer
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.psiUtil.parents
import org.junit.jupiter.api.assertTimeout
import org.junit.jupiter.api.assertTimeoutPreemptively
import org.junit.jupiter.api.Disabled
import org.junit.jupiter.api.Test
import java.time.Duration

@KotlinCoreEnvironmentTest
internal class AvoidMutableCollectionsTest(private val env: KotlinEnvironmentContainer) {
    @Test
    fun `does not report on immutable declarations`() {
        val code = """
        val immutableSet = setOf<String>()
        val immutableList = listOf<String>()
        val immutableMap = mapOf<String, String>()
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 0
    }

    @Test
    fun `reports on mutable declarations`() {
        val code = """
        val mutableSet = mutableSetOf<String>()
        val mutableList = mutableListOf<String>()
        val mutableMap = mutableMapOf<String, String>()
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 3
        findings[0].message shouldBe
            "Mutable collection type MutableSet<String> used in mutableSetOf<String>()"
        findings[1].message shouldBe
            "Mutable collection type MutableList<String> used in mutableListOf<String>()"
        findings[2].message shouldBe "Mutable collection type MutableMap<String, String> used in " +
            "mutableMapOf<String, String>()"
    }

    @Test
    fun `reports the written mutable element type of a vararg`() {
        val code = """
        typealias MutableItems = MutableSet<Int>
        fun ordinary(values: MutableList<Int>) = values.size
        fun lists(vararg values: MutableList<String>) = values.size
        fun aliases(vararg values: MutableItems) = values.size
        class Constructor(vararg val values: MutableMap<Int, String>)
        fun nested(vararg values: List<MutableList<Long>>) = values.size
        fun array(values: Array<MutableList<Short>>) = values.size
        fun readOnly(vararg values: List<Int>) = values.size
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "MutableSet<Int>",
            "MutableList<Int>",
            "MutableList<String>",
            "MutableItems",
            "MutableMap<Int, String>",
            "MutableList<Long>",
            "MutableList<Short>",
        )
    }

    @Test
    fun `allows private and local varargs with mutable elements`() {
        val code = """
        private fun hidden(vararg values: MutableList<Int>) = values.size
        fun useLocal() {
            fun local(vararg values: MutableSet<Int>) = values.size
        }
        fun exposed(vararg values: MutableMap<Int, String>) = values.size
        """
        val config = TestConfig("allowPrivateAndLocal" to true)
        val findings = AvoidMutableCollections(config).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf("MutableMap<Int, String>")
    }

    @Test
    fun `does not report on immutable function return types`() {
        val code = """
        fun immutableSet(): Set<String> = setOf()
        fun immutableList(): List<String> = listOf()
        fun immutableMap(): Map<String, String> = mapOf()
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 0
    }

    @Test
    fun `reports once per mutable function return type`() {
        val code = """
        fun mutableSet(): MutableSet<String> = mutableSetOf()
        fun mutableList(): MutableList<String> = mutableListOf()
        fun mutableMap(): MutableMap<String, String> = mutableMapOf()
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 3
    }

    @Test
    fun `reports once per mutable property with explicit type`() {
        val code = """
        val mutableSet: MutableSet<String> = mutableSetOf()
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 1
    }

    @Test
    fun `reports once when initializer is a mutable subtype of the declared type`() {
        val code = """
        val values: MutableCollection<String> = mutableListOf()
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 1
    }

    @Test
    fun `reports on mutable collections within non mutable collections`() {
        val code = """
        val mutableSet = setOf(mutableSetOf<String>())
        val mutableList = listOf(mutableListOf<String>())
        val mutableMap = mapOf("test" to mutableMapOf<String, String>())
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 3
    }

    @Test
    fun `does not report on immutable class fields`() {
        val code = """
        data class BadBadNotGood(
            val immutableSet: Set<String>,
            val immutableList: List<String>,
            val immutableMap: Map<String, String>,
        )
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 0
    }

    @Test
    fun `reports on mutable class fields`() {
        val code = """
        data class BadBadNotGood(
            val mutableSet: MutableSet<String>,
            val mutableList: MutableList<String>,
            val mutableMap: MutableMap<String, String>,
        )
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 3
    }

    @Test
    fun `reports on mutable field with class`() {
        val code = """
        data class SomeStuff(val stuff: String)
        data class BadBadNotGood(
            val otherStuff: Int,
            val mutableList: MutableList<SomeStuff>,
            val otherOtherStuff: Boolean,
        )
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 1
    }

    @Test
    fun `reports on mutable return from extension function`() {
        val code = """
        private fun <T> MutableList<T>.toggle(element: T): MutableList<T> where T : Any {
            val index = indexOf(element)
            if (index != -1) {
                removeAt(index)
            } else {
                add(element)
            }
            return this
        }
        """
        // one report each for the receiver type and the return type, but not for `return this`
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 2
    }

    @Test
    fun `does not report flexible platform types from java interop`() {
        val code = """
        val env = System.getenv()
        val props = java.lang.Thread.getAllStackTraces()
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 0
    }

    @Test
    fun `does not report inside collection builders`() {
        val code = """
        val builtList: List<Int> = buildList {
            add(1)
            this.addAll(listOf(2, 3))
        }
        val builtSet: Set<Int> = buildSet { add(1) }
        val builtMap: Map<String, Int> = buildMap { put("hi", 1) }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 0
    }

    @Test
    fun `reports inside non-stdlib functions named like collection builders`() {
        val code = """
        fun buildList(block: () -> Unit) = block()

        val built = buildList {
            mutableListOf(1)
        }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 1
    }

    @Test
    fun `does not report private or local mutable collections when allowed`() {
        val code = """
        class Things {
            private val mutableSet: MutableSet<String> = mutableSetOf()
            fun localScope(): List<String> {
                val mutableList = mutableListOf("hi")
                mutableList.add("bye")
                return mutableList.toList()
            }
        }
        """
        val config = TestConfig("allowPrivateAndLocal" to true)
        val findings = AvoidMutableCollections(config).lintWithContext(env, code)
        findings shouldHaveSize 0
    }

    @Test
    fun `reports public mutable collections when private and local are allowed`() {
        val code = """
        class Things {
            val mutableSet: MutableSet<String> = mutableSetOf()
        }
        """
        val config = TestConfig("allowPrivateAndLocal" to true)
        val findings = AvoidMutableCollections(config).lintWithContext(env, code)
        findings shouldHaveSize 1
    }

    @Test
    fun `reports inferred public mutable collections when private and local are allowed`() {
        val code = """
        val mutableSet = mutableSetOf<String>()
        """
        val config = TestConfig("allowPrivateAndLocal" to true)
        val findings = AvoidMutableCollections(config).lintWithContext(env, code)
        findings shouldHaveSize 1
    }

    @Test
    fun `reports mutable initializer exposed as an immutable type`() {
        val code = """
        val values: Collection<Int> = mutableListOf()
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 1
    }

    @Test
    fun `reports mutable collection in a constructor argument`() {
        val code = """
        open class Base(val values: List<Int>)
        class Child : Base(mutableListOf())
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 1
    }

    @Test
    fun `reports mutable collection returned through an invoked lambda`() {
        val code = """
        val values = ({ mutableListOf(1) })()
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 2
    }

    @Test
    fun `reports a mutable parameter once regardless of later uses`() {
        val code = """
        fun fill(values: MutableList<Int>) {
            values.add(1)
            values.clear()
            println("${'$'}values")
        }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 1
    }

    @Test
    fun `reports an inferred mutable property once regardless of later uses`() {
        val code = """
        val items = mutableListOf<Int>()
            get() = field
        fun addItem() {
            items.add(1)
            items.remove(1)
        }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 1
    }

    @Test
    fun `reports a typed mutable property once regardless of later uses`() {
        val code = """
        val items: MutableList<Int> = mutableListOf()
        fun addItem() {
            items.add(1)
            items.remove(1)
        }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 1
    }

    @Test
    fun `does not report later uses of a suppressed declaration`() {
        val code = """
        @Suppress("AvoidMutableCollections")
        val cache = mutableListOf<Int>()
        val control = mutableListOf<Int>()
        val typed: @Suppress("AvoidMutableCollections") MutableList<Int> = mutableListOf()
        fun reset() {
            cache.apply { clear() }
            cache.also { it.clear() }
            println(cache.let { it }.size)
            println(cache.subList(0, 0).size)
            control.apply { clear() }
            control.also { it.clear() }
            println(control.let { it }.size)
            println(control.subList(0, 0).size)
            typed.apply { clear() }
        }
        fun bind(@Suppress("AvoidMutableCollections") items: MutableList<Int>, controlItems: MutableList<Int>) {
            items.also { it.clear() }
            controlItems.also { it.clear() }
        }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf("mutableListOf<Int>()", "MutableList<Int>")
    }

    @Test
    fun `reports a later use when only the cast target type is suppressed`() {
        val code = """
            fun examine(values: List<Int>, value: Any) {
                println((values as @Suppress("AvoidMutableCollections") MutableList<Int>).let { it }.size)
                println((value as? @Suppress("AvoidMutableCollections") MutableList<Int>)?.let { it }?.size)
                println((values as MutableList<Int>).let { it }.size)
            }
        """.trimIndent()

        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.location.source.line to it.entity.ktElement.text } shouldBe listOf(
            2 to "let { it }",
            3 to "let { it }",
            4 to "MutableList<Int>",
        )
    }

    @Test
    fun `reports later uses when only the inferred initializer or getter is suppressed`() {
        val code = """
            val initializerOnly = (@Suppress("AvoidMutableCollections") mutableListOf(1))
            val getterOnly get() = @Suppress("AvoidMutableCollections") mutableListOf(1)
            @Suppress("AvoidMutableCollections")
            val declaration = mutableListOf(1)
            val hiddenAlias = @Suppress("AvoidMutableCollections") initializerOnly
            val cache = mutableListOf(1)
            var reassignable = @Suppress("AvoidMutableCollections") cache
            fun examine() {
                println(initializerOnly.subList(0, 1).size)
                println(getterOnly.subList(0, 1).size)
                println(declaration.subList(0, 1).size)
                println(hiddenAlias.subList(0, 1).size)
                println(reassignable.subList(0, 1).size)
            }
        """.trimIndent()

        // An alias follows its source, which here is itself suppressed. A var's initializer isn't its only value.
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.location.source.line to it.entity.ktElement.text } shouldBe listOf(
            6 to "mutableListOf(1)",
            9 to "subList(0, 1)",
            10 to "subList(0, 1)",
            12 to "subList(0, 1)",
            13 to "subList(0, 1)",
        )
    }

    @Test
    fun `keeps a visible source through suppressed forwarding expressions and callbacks`() {
        val code = """
            val cache = mutableListOf(1)
            val alias = @Suppress("AvoidMutableCollections") cache
            val getterAlias get() = @Suppress("AvoidMutableCollections") cache
            fun examine() {
                println(alias.subList(0, 1).size)
                println(getterAlias.subList(0, 1).size)
                println(0.let(@Suppress("AvoidMutableCollections") {
                    val local = cache
                    local
                }).size)
                println((@Suppress("AvoidMutableCollections") cache).subList(0, 1).size)
                println((@Suppress("AvoidMutableCollections") cache.also { }).subList(0, 1).size)
                println(cache.let { @Suppress("AvoidMutableCollections") it }.size)
                println(cache.let(@Suppress("AvoidMutableCollections") { it }).size)
                println(cache.let(@Suppress("AvoidMutableCollections") { item: MutableList<Int> -> item }).size)
                println(0.let(@Suppress("AvoidMutableCollections") { cache }).size)
                println(cache.run(@Suppress("AvoidMutableCollections") fun MutableList<Int>.() = subList(0, 1)).size)
            }
        """.trimIndent()

        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.location.source.line to it.entity.ktElement.text } shouldBe
            listOf(1 to "mutableListOf(1)")
    }

    @Test
    fun `reports recursive getter sources regardless of declaration order`() {
        val node = """
            class Node(private val next: Node?) {
                val items: List<Int>
                    get() = if (next == null) mutableListOf(1)
                        else (@Suppress("AvoidMutableCollections") (next.items as MutableList<Int>)).subList(0, 1)
            }
        """.trimIndent()
        val use = """
            fun use(node: Node) =
                (@Suppress("AvoidMutableCollections") (node.items as MutableList<Int>)).subList(1, 1).size
        """.trimIndent()

        listOf("$node\n$use", "$use\n$node").forEach { code ->
            val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
            findings.map { it.entity.ktElement.text } shouldBe listOf("mutableListOf(1)", "subList(0, 1)")
        }
    }

    @Test
    fun `reuses shared conditional alias sources within the file visit budget`() {
        val depth = 28
        val aliases = (1..depth).joinToString("\n") { level ->
            val previous = "alias${level - 1}"
            """val alias$level = @Suppress("AvoidMutableCollections") if (flag) $previous else $previous"""
        }
        val code = """
            val alias0 = mutableListOf(1)
            fun inspect(flag: Boolean) {
                $aliases
                println(alias$depth.subList(0, 1).size)
            }
        """.trimIndent()

        val findings = assertTimeoutPreemptively(Duration.ofSeconds(30)) {
            AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        }
        findings.map { it.entity.ktElement.text } shouldBe listOf("mutableListOf(1)")
    }

    @Test
    fun `reuses receiver chain coverage above a cyclic getter within the file visit budget`() {
        val chain = ".also {}".repeat(28)
        val code = """
            val flag = true
            val items: List<Int> get() = if (flag) mutableListOf(1) else fallback
            val fallback: List<Int> get() = items
            fun inspect() {
                println((@Suppress("AvoidMutableCollections") (items as MutableList<Int>))$chain.size)
            }
        """.trimIndent()

        val findings = assertTimeoutPreemptively(Duration.ofSeconds(30)) {
            AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        }
        findings.map { it.entity.ktElement.text } shouldBe listOf("mutableListOf(1)", "also {}")
        val firstAlso = code.lineSequence().elementAt(4).indexOf("also {}") + 1
        val location = findings.last().entity.location.source
        (location.line to location.column) shouldBe (5 to firstAlso)
    }

    @Test
    fun `reuses shared sources across distinct getter cycles within the file visit budget`() {
        val depth = 28
        val useAndBaseGetter = """
            fun use(node: Node) =
                (@Suppress("AvoidMutableCollections") (node.items$depth as MutableList<Int>)).subList(1, 1).size

            class Node(private val next: Node?, private val flag: Boolean, private val other: Boolean) {
                val items0: List<Int>
                    get() = if (next == null) mutableListOf(0)
                        else (@Suppress("AvoidMutableCollections") (next.items0 as MutableList<Int>)).subList(0, 1)
        """.trimIndent()
        val getters = (1..depth).joinToString("\n\n") { level ->
            val previous = level - 1
            """
                val items$level: List<Int>
                    get() = when {
                        next == null -> mutableListOf($level)
                        flag -> next.items$previous
                        other -> next.items$previous
                        else -> (@Suppress("AvoidMutableCollections") (next.items$level as MutableList<Int>)).subList(0, 1)
                    }
            """.trimIndent().prependIndent("    ")
        }
        val code = "$useAndBaseGetter\n\n$getters\n}"
        val sourceCall = Regex("""mutableListOf\(\d+\)|subList\(0, 1\)""")
        val expected = code.lineSequence().mapIndexedNotNull { index, line ->
            sourceCall.find(line)?.let { Triple(index + 1, it.range.first + 1, it.value) }
        }.toList()
        expected shouldHaveSize (2 * (depth + 1))

        val findings = assertTimeoutPreemptively(Duration.ofSeconds(30)) {
            AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        }
        findings.map {
            val location = it.entity.location.source
            Triple(location.line, location.column, it.entity.ktElement.text)
        } shouldBe expected
    }

    @Test
    fun `reuses shared getter sources across a cyclic hub within the file visit budget`() {
        val depth = 20
        val hubBranches = (0 until depth).joinToString("\n") { level ->
            "                pick == $level -> next.items$level"
        }
        val header = """
            fun use(node: Node) =
                (@Suppress("AvoidMutableCollections") (node.items$depth as MutableList<Int>)).subList(1, 1).size

            class Node(private val next: Node?, private val pick: Int) {
                val hub: List<Int>
                    get() = when {
                        next == null -> mutableListOf(0)
            $hubBranches
                        else -> next.items$depth
                    }

                val items0: List<Int>
                    get() = if (next == null) mutableListOf(0)
                        else (@Suppress("AvoidMutableCollections") (next.hub as MutableList<Int>)).subList(0, 1)
        """.trimIndent()
        val getters = (1..depth).joinToString("\n\n") { level ->
            val previous = level - 1
            """
                val items$level: List<Int>
                    get() = when {
                        next == null -> mutableListOf($level)
                        pick == 0 -> next.items$previous
                        pick == 1 -> (@Suppress("AvoidMutableCollections") (next.hub as MutableList<Int>)).subList(0, 1)
                        else -> next.items$previous
                    }
            """.trimIndent().prependIndent("    ")
        }
        val code = "$header\n\n$getters\n}"
        val sourceCall = Regex("""mutableListOf\(\d+\)|subList\(0, 1\)""")
        val expected = code.lineSequence().mapIndexedNotNull { index, line ->
            sourceCall.find(line)?.let { Triple(index + 1, it.range.first + 1, it.value) }
        }.toList()
        expected shouldHaveSize (1 + 2 * (depth + 1))

        val findings = assertTimeoutPreemptively(Duration.ofSeconds(30)) {
            AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        }
        findings.map {
            val location = it.entity.location.source
            Triple(location.line, location.column, it.entity.ktElement.text)
        } shouldBe expected
    }

    @Test
    fun `reuses conditional alias sources above a recursive getter within the file visit budget`() {
        val depth = 28
        val aliases = (1..depth).joinToString("\n") { level ->
            val previous = "alias${level - 1}"
            """val alias$level = @Suppress("AvoidMutableCollections") if (flag) $previous else $previous"""
        }
        val code = """
            class Node(private val next: Node?) {
                val items: List<Int>
                    get() = if (next == null) mutableListOf(1)
                        else (@Suppress("AvoidMutableCollections") (next.items as MutableList<Int>)).subList(0, 1)
            }
            fun inspect(flag: Boolean, node: Node) {
                val alias0 = @Suppress("AvoidMutableCollections") (node.items as MutableList<Int>)
                $aliases
                println(alias$depth.subList(1, 1).size)
            }
        """.trimIndent()

        val findings = assertTimeoutPreemptively(Duration.ofSeconds(30)) {
            AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        }
        findings.map { it.entity.ktElement.text } shouldBe listOf("mutableListOf(1)", "subList(0, 1)")
    }

    @Test
    fun `recursive getter keeps the first visible receiver call at every depth and in either order`() {
        val rule = AvoidMutableCollections(Config.empty)
        val use = """
            fun use(node: Node) =
                (@Suppress("AvoidMutableCollections") (node.items as MutableList<Int>)).subList(1, 1).size
        """.trimIndent()
        for (depth in listOf(1, 2, 28)) {
            val chain = ".also {}".repeat(depth)
            val node = """
                class Node(private val next: Node?) {
                    val items: List<Int>
                        get() = if (next == null) mutableListOf(1)
                            else (@Suppress("AvoidMutableCollections") (next.items as MutableList<Int>))$chain
                }
            """.trimIndent()
            val acyclic = node.replace("next.items", "base").replace(
                "val items:", "val base: List<Int> = mutableListOf(1)\n    val items:",
            ).replace("if (next == null) mutableListOf(1)", "if (next == null) base")
            val recursive = "$node\n$use"
            for (code in listOf(recursive, "$use\n$node", "$acyclic\n$use", recursive)) {
                val findings = assertTimeoutPreemptively(Duration.ofSeconds(30)) { rule.lintWithContext(env, code) }
                val sites = findings.map { it.entity.ktElement.text }
                if (code.contains("val base:")) {
                    sites shouldBe listOf("mutableListOf(1)")
                } else {
                    sites shouldBe listOf("mutableListOf(1)", "also {}")
                    val first = code.lines().first { "also {}" in it }.indexOf("also {}") + 1
                    findings.last().entity.location.source.column shouldBe first
                }
            }
        }
    }

    @Test
    fun `reuses conditional alias sources inside a recursive getter within the file visit budget`() {
        val depth = 28
        val aliases = (1..depth).joinToString("\n") { level ->
            val previous = "alias${level - 1}"
            "val alias$level: List<Int> = if (flag) $previous else $previous"
        }
        val code = """
            class Node(private val next: Node?, private val flag: Boolean) {
                val items: List<Int>
                    get() {
                        val alias0: List<Int> = if (next == null) mutableListOf(1)
                            else (@Suppress("AvoidMutableCollections") (next.items as MutableList<Int>)).subList(0, 1)
                        $aliases
                        return alias$depth
                    }
            }
            fun use(node: Node) =
                (@Suppress("AvoidMutableCollections") (node.items as MutableList<Int>)).subList(1, 1).size
        """.trimIndent()

        val findings = assertTimeoutPreemptively(Duration.ofSeconds(30)) {
            AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        }
        findings.map { it.entity.ktElement.text } shouldBe listOf("mutableListOf(1)", "subList(0, 1)")
    }

    @Test
    fun `follows final property aliases while reporting later uses of overridable values`() {
        val code = """
            val cache = mutableListOf(1)
            open class Base {
                open val items = @Suppress("AvoidMutableCollections") cache
                val alias = @Suppress("AvoidMutableCollections") cache
                    @Deprecated("Use items when dispatch is required") get
            }
            class Derived : Base() {
                override val items = @Suppress("AvoidMutableCollections") mutableListOf(2)
            }
            fun inspect(receiver: Base) {
                println(receiver.items.subList(0, 1).size)
                println(receiver.alias.subList(1, 1).size)
            }
        """.trimIndent()

        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf("mutableListOf(1)", "subList(0, 1)")
    }

    @Test
    fun `requires a reportable backing source before deduplicating property reads`() {
        val code = """
            private val holder = @Suppress("AvoidMutableCollections") object {
                val custom: MutableList<Int> get() = field
                val default: MutableList<Int>

                init {
                    custom = mutableListOf(1)
                    default = mutableListOf(2)
                }
            }
            val inferred = mutableListOf(3)
                get() {
                    println(field.subList(0, 0).size)
                    return field
                }
            val typed: MutableList<Int> = mutableListOf(4)
                get() {
                    println(field.subList(0, 0).size)
                    return field
                }
            val suppressedInitializer = @Suppress("AvoidMutableCollections") mutableListOf(5, 6)
                get() = field
            fun inspect() {
                println(holder.custom.subList(0, 1).size)
                println(holder.default.subList(1, 1).size)
                println(suppressedInitializer.subList(0, 2).size)
            }
        """.trimIndent()

        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe
            listOf("mutableListOf(3)", "MutableList<Int>", "subList(0, 1)", "subList(1, 1)", "subList(0, 2)")
    }

    @Test
    fun `requires every actual block getter return to be covered`() {
        val code = """
            val cache = mutableListOf(1)
            private val covered: MutableList<Int>
                get() { return cache }
            private val mixed: MutableList<Int>
                get() {
                    if (cache.isEmpty()) return cache
                    return mutableListOf(2)
                }
            private val trailingExpression: MutableList<Int>
                get() {
                    return mutableListOf(3)
                    cache
                }
            val coveredSize = covered.subList(0, 0).size
            val mixedSize = mixed.subList(0, 1).size
            val trailingExpressionSize = trailingExpression.subList(1, 1).size
        """.trimIndent()

        val findings = AvoidMutableCollections(TestConfig("allowPrivateAndLocal" to true)).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf("mutableListOf(1)", "subList(0, 1)", "subList(1, 1)")
    }

    @Test
    fun `reports outer calls when their suppressed callbacks create the collection`() {
        val code = """
            fun examine() {
                println(run(@Suppress("AvoidMutableCollections") {
                    val local = mutableListOf(1)
                    local
                }).size)
                println(run(@Suppress("AvoidMutableCollections") { mutableListOf(1).also { } }).size)
            }
        """.trimIndent()

        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.location.source.line to it.entity.ktElement.text.substringBefore('\n') } shouldBe listOf(
            2 to "run(@Suppress(\"AvoidMutableCollections\") {",
            6 to "run(@Suppress(\"AvoidMutableCollections\") { mutableListOf(1).also { } })",
        )
    }

    // Kotlin can't parse an annotation on a lambda parameter, so the parameter-only case uses an anonymous function.
    @Test
    fun `reports a call returning from a suppressed callback but not from a suppressed parameter`() {
        val code = """
        class Box<T>(val value: T)
        fun use() {
            val boxes = buildList { add(Box(mutableListOf(2))) }
            println(boxes.single().value.let(fun(@Suppress("AvoidMutableCollections") item: MutableList<Int>) = item).size)
            println(boxes.single().value.let(@Suppress("AvoidMutableCollections") { whole: MutableList<Int> -> whole }).size)
            println(boxes.single().value.let { control: MutableList<Int> -> control }.size)
        }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "val boxes = buildList { add(Box(mutableListOf(2))) }",
            "let(@Suppress(\"AvoidMutableCollections\") { whole: MutableList<Int> -> whole })",
            "MutableList<Int>",
        )
    }

    @Test
    fun `does not report reading mutable elements of a declared collection`() {
        val code = """
        val lists: List<MutableList<Int>> = listOf()
        fun addToAll() = lists.forEach { it.add(1) }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 1
    }

    @Test
    fun `reports untyped local alias of a mutable value`() {
        val code = """
        fun fill(values: MutableList<Int>) {
            val alias = values
            alias.add(1)
        }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 2
        findings[1].message shouldBe "Mutable collection type MutableList<Int> used in values"
    }

    @Test
    fun `reports parenthesized alias of a mutable value`() {
        val code = """
        fun fill(values: MutableList<Int>) {
            val alias = (values)
        }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 2
    }

    @Test
    fun `reports untyped property aliasing a constructor parameter`() {
        val code = """
        class Holder(items: MutableList<Int>) {
            val copy = items
        }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 2
    }

    @Test
    fun `reports untyped function returning a mutable property at the qualified expression`() {
        val code = """
        class Holder {
            val inner: MutableList<Int> = mutableListOf()
        }
        fun exposeInner(holder: Holder) = holder.inner
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 2
        findings[1].message shouldBe "Mutable collection type MutableList<Int> used in holder.inner"
    }

    @Test
    fun `reports untyped alias of an indexed mutable element`() {
        val code = """
        fun headOf(lists: List<MutableList<Int>>) {
            val head = lists[0]
        }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 2
    }

    @Test
    fun `reports untyped getter aliasing a mutable value`() {
        val code = """
        val source: MutableList<Int> = mutableListOf()
        val calculated get() = source
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 2
    }

    @Test
    fun `reports inferred mutable aliases through control flow and destructuring`() {
        val code = """
        val source = mutableListOf(1)
        fun choose(flag: Boolean) = if (flag) source else source
        val selected get() = when (source.size) {
            0 -> source
            else -> source
        }
        val recovered = try {
            source
        } catch (exception: Throwable) {
            source
        }
        fun destructure() {
            val (alias, count) = Pair(source, 1)
            val (typedAlias: MutableList<Int>, typedCount) = Pair(source, 2)
            val (_, label) = Pair(source, "label")
        }
        fun readOnly(flag: Boolean) = if (flag) source else listOf(1)
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 6
        findings.map { it.entity.ktElement.text?.lineSequence()?.first() } shouldBe listOf(
            "mutableListOf(1)",
            "if (flag) source else source",
            "when (source.size) {",
            "try {",
            "alias",
            "MutableList<Int>",
        )
    }

    @Test
    fun `reports an inferred alias of the extension receiver`() {
        val code = """
        fun MutableList<Int>.alias() = this
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf("MutableList<Int>", "this")
    }

    @Test
    fun `deduplicates result factories and reports independent factories`() {
        val code = """
        val chain = mutableListOf(1).apply { addAll(mutableListOf(2)) }
        fun choose(flag: Boolean) = if (flag) {
            mutableListOf(3)
        } else {
            mutableListOf(4)
        }
        fun readOnly(flag: Boolean) = if (flag) mutableListOf(5) else listOf(5)
        val selected = when (chain.size) {
            0 -> mutableListOf(6)
            else -> mutableListOf(7)
        }
        val recovered = try {
            mutableListOf(8)
        } catch (exception: Throwable) {
            mutableListOf(9)
        }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text?.lineSequence()?.first() }.toSet() shouldBe setOf(
            "mutableListOf(2)",
            "mutableListOf(1).apply { addAll(mutableListOf(2)) }",
            "if (flag) {",
            "mutableListOf(5)",
            "when (chain.size) {",
            "try {",
        )
        findings shouldHaveSize 6
    }

    @Test
    fun `distinguishes result expressions from earlier values and conditions`() {
        val code = """
        interface Reader {
            fun read(): List<Int>
        }
        fun choose(source: MutableList<Int>?) = source ?: (mutableListOf(1))
        fun size() = mutableListOf(2).size
        fun chooseIf() = if (mutableListOf(3).isEmpty()) {
            mutableListOf(4)
            mutableListOf(5)
        } else {
            mutableListOf(6)
        }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text?.lineSequence()?.first() }.toSet() shouldBe setOf(
            "MutableList<Int>?",
            "source ?: (mutableListOf(1))",
            "mutableListOf(2)",
            "mutableListOf(3)",
            "mutableListOf(4)",
            "if (mutableListOf(3).isEmpty()) {",
        )
        findings shouldHaveSize 6
    }

    @Test
    fun `does not report mutable values assigned to read-only types`() {
        val code = """
        fun fill(values: MutableList<Int>) {
            val readOnly: List<Int> = values
            val size = values.size
            val copy = values.toList()
        }
        fun readOnlyView(values: MutableList<Int>): List<Int> = values
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 2
    }

    @Test
    fun `does not report local aliases when private and local are allowed`() {
        val code = """
        fun fill(values: MutableList<Int>) {
            val alias = values
            alias.add(1)
        }
        """
        val config = TestConfig("allowPrivateAndLocal" to true)
        val findings = AvoidMutableCollections(config).lintWithContext(env, code)
        findings shouldHaveSize 1
    }

    @Test
    fun `does not report inside kotlinx immutable mutate`() {
        val code = """
        import kotlinx.collections.immutable.mutate
        import kotlinx.collections.immutable.persistentListOf
        val shouldNotError = persistentListOf(1).mutate { it.addAll(mutableListOf(2)) }
        val shouldNotErrorEither = persistentListOf(1).mutate { list -> list.add(2) }
        val shouldError = mutableListOf(3)
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 1
    }

    @Test
    fun `reports inside non-kotlinx functions named mutate`() {
        val code = """
        fun <T> List<T>.mutate(block: (MutableList<T>) -> Unit) = Unit
        val shouldError = listOf(1).mutate { mutableListOf(1) }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 2
    }

    @Test
    fun `does not report destructured lambda or loop parameters`() {
        val code = """
        val groups: Map<String, MutableList<Int>> = mapOf()
        val sizes = groups.map { (key, values) -> values.size }
        fun loop() {
            for ((key, values) in groups) values.size
            val (key, alias) = groups.entries.first()
        }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text }.toSet() shouldBe setOf("MutableList<Int>", "alias")
        findings shouldHaveSize 2

        val allowLocal = TestConfig("allowPrivateAndLocal" to true)
        val allowedFindings = AvoidMutableCollections(allowLocal).lintWithContext(env, code)
        allowedFindings.map { it.entity.ktElement.text } shouldBe listOf("MutableList<Int>")
    }

    @Test
    fun `reports results passed through wrappers once`() {
        val code = """
        fun make(): MutableList<Int>? = null
        val forced = make()!!
        val cast = mutableListOf(1) as MutableList<Int>
        fun annotated() = @Suppress("UNUSED") mutableListOf(2)
        fun labeled() = label@ mutableListOf(3)
        val readOnlyCast = mutableListOf(4) as List<Int>
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text }.toSet() shouldBe setOf(
            "MutableList<Int>?",
            "make()!!",
            "MutableList<Int>",
            "mutableListOf(1) as MutableList<Int>",
            "mutableListOf(2)",
            "mutableListOf(3)",
            "mutableListOf(4)",
        )
        findings shouldHaveSize 7
    }

    @Test
    fun `reports receivers unless the call returns its receiver`() {
        val code = """
        val scoped = mutableListOf(1).also { it.add(2) }
        val maybe = mutableListOf(3).takeIf { it.isNotEmpty() }
        val replaced = mutableListOf(4).let { mutableListOf(5) }
        val nested = mutableListOf(mutableListOf(6)).first()
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        // `mutableListOf(5)` is the value of `replaced`, so it is reported once there.
        findings.map { it.entity.ktElement.text }.toSet() shouldBe setOf(
            "mutableListOf(1).also { it.add(2) }",
            "mutableListOf(3).takeIf { it.isNotEmpty() }",
            "mutableListOf(4)",
            "mutableListOf(4).let { mutableListOf(5) }",
            "mutableListOf(mutableListOf(6))",
            "mutableListOf(6)",
            "mutableListOf(mutableListOf(6)).first()",
        )
        findings shouldHaveSize 7
    }

    @Test
    fun `counts a receiver chain and its copy separately`() {
        val code = """
        val copy = mutableListOf(1).also { it.clear() }.onEach { println(it) }.toMutableList()
        val size = (mutableListOf(2).takeUnless { it.isEmpty() })!!.also { it.clear() }.size
        val cast = (mutableListOf(3) as MutableCollection<Int>).also { it.clear() }.size
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "mutableListOf(1)",
            "mutableListOf(1).also { it.clear() }.onEach { println(it) }.toMutableList()",
            "mutableListOf(2)",
            "mutableListOf(3)",
            "MutableCollection<Int>",
        )
    }

    @Test
    fun `deduplicates scope calls that directly return their receiver`() {
        val code = """
        val implicit = mutableListOf(1).let { it }
        val named = mutableListOf(2).let { items -> (items) }
        val scoped = mutableListOf(3).run { clear(); this }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "mutableListOf(1).let { it }",
            "mutableListOf(2).let { items -> (items) }",
            "mutableListOf(3).run { clear(); this }",
        )
    }

    @Test
    fun `reports once when let may return its receiver or a different list`() {
        val code = """
        val replace = false
        val maybeCopy = mutableListOf(1).let {
            if (replace) return@let mutableListOf(2)
            it
        }
        """
        // Either list can become `maybeCopy`, as with `if (replace) mutableListOf(2) else list`.
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text?.lineSequence()?.first() } shouldBe listOf(
            "mutableListOf(1).let {",
        )
    }

    @Test
    fun `reports public expression bodies when private and local are allowed`() {
        val code = """
        fun exposed() = mutableListOf(1)
        val exposedProperty = mutableListOf(2)
        fun total() = mutableListOf(3).sum()
        private fun hidden() = mutableListOf(4)
        fun outer() {
            fun inner() = mutableListOf(5)
        }
        """
        val config = TestConfig("allowPrivateAndLocal" to true)
        val findings = AvoidMutableCollections(config).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text }.toSet() shouldBe setOf("mutableListOf(1)", "mutableListOf(2)")
        findings shouldHaveSize 2
    }

    @Test
    fun `allows read only function results and local functions in initializers and getters`() {
        val code = """
        fun readOnly(): List<Int> = mutableListOf(1)
        fun parenthesized(): List<Int> = (mutableListOf(2))
        fun block(): List<Int> { return mutableListOf(3) }
        fun exposed() = mutableListOf(4)
        class Container {
            init {
                fun hidden() = mutableListOf(5)
                class Local {
                    fun hiddenMember() = mutableListOf(6)
                }
            }
            val size get(): Int {
                fun hidden() = mutableListOf(7)
                return 0
            }
        }
        """
        val config = TestConfig("allowPrivateAndLocal" to true)
        val findings = AvoidMutableCollections(config).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf("mutableListOf(4)")
    }

    @Test
    fun `reports a getter return type once`() {
        val code = """
        val typed get(): MutableList<Int> = mutableListOf(1)
        val inferred get() = mutableListOf(2)
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf("MutableList<Int>", "mutableListOf(2)")
    }

    @Test
    fun `uses a getter type for result calls and keeps independent factories`() {
        val code = """
        val expression get(): MutableList<Int> = mutableListOf(mutableListOf(1).size)
        val block get(): MutableList<Int> {
            val size = mutableListOf(2).size
            return if (size > 0) mutableListOf(3) else mutableListOf(4)
        }
        val labeledReturn get(): MutableList<Int> {
            val size = run { return@run mutableListOf(5) }.size
            run { if (size > 0) return mutableListOf(6) }
            return mutableListOf(7)
        }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "MutableList<Int>",
            "mutableListOf(1)",
            "MutableList<Int>",
            "mutableListOf(2)",
            "MutableList<Int>",
            "mutableListOf(5)",
        )
    }

    @Test
    fun `reports a collection once through ifEmpty and let returning its receiver`() {
        val code = """
        val fallback = mutableListOf(1).ifEmpty { mutableListOf(2) }
        val returned = mutableListOf(3).let { return@let it }
        val chained = mutableListOf(4).let { it.also { it.add(5) } }
        val replaced = mutableListOf(6).let { mutableListOf(7) }.size
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "mutableListOf(1).ifEmpty { mutableListOf(2) }",
            "mutableListOf(3).let { return@let it }",
            "mutableListOf(4).let { it.also { it.add(5) } }",
            "mutableListOf(6)",
            "mutableListOf(7)",
        )
    }

    @Test
    fun `reports a view of a new collection once`() {
        val code = """
        val keys = mutableMapOf(1 to 2).keys
        val iterator = mutableListOf(1).iterator()
        val view = mutableListOf(1, 2).subList(0, 1)
        val reversed = mutableListOf(1, 2).asReversed()
        val implicit = mutableListOf(3).run { subList(0, 1) }.size
        val copy = mutableListOf(4).toMutableList()
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "mutableMapOf(1 to 2).keys",
            "mutableListOf(1).iterator()",
            "mutableListOf(1, 2).subList(0, 1)",
            "mutableListOf(1, 2).asReversed()",
            "mutableListOf(3)",
            "mutableListOf(4)",
            "mutableListOf(4).toMutableList()",
        )
    }

    @Test
    fun `follows branch, elvis, and cast receivers to the collections they return`() {
        val code = """
        fun make(): List<Int>? = null
        fun sizes(flag: Boolean): Int {
            val chosen = (if (flag) mutableListOf(1) else mutableListOf(2)).also { it.clear() }.size
            val matched = (
                when (flag) {
                    true -> mutableListOf(3)
                    else -> mutableListOf(4)
                }
            ).also { it.clear() }.size
            val recovered = (
                try {
                    mutableListOf(5)
                } catch (exception: Throwable) {
                    mutableListOf(6)
                }
            ).also { it.clear() }.size
            val fallback = (make() as? MutableList<Int> ?: mutableListOf(7)).also { it.clear() }.size
            val cast = (listOf(8) as MutableList<Int>).also { it.clear() }.size
            return chosen + matched + recovered + fallback + cast
        }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "mutableListOf(1)",
            "mutableListOf(2)",
            "mutableListOf(3)",
            "mutableListOf(4)",
            "mutableListOf(5)",
            "mutableListOf(6)",
            "MutableList<Int>",
            "mutableListOf(7)",
            "MutableList<Int>",
        )
    }

    @Test
    fun `does not report receiver returning calls on declared collections again`() {
        val code = """
        val source = mutableListOf(1)
        fun fill(list: MutableList<Int>) {
            list.apply { add(1) }
            source.also { it.clear() }.size
        }
        fun MutableList<Int>.trim() {
            subList(0, 1).clear()
            this.subList(0, 1).clear()
        }
        fun copy(list: List<Int>) = list.toMutableList().also { it.clear() }.size
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "mutableListOf(1)",
            "MutableList<Int>",
            "MutableList<Int>",
            "toMutableList()",
        )
    }

    @Test
    fun `reports a collection returned from a scope function lambda once`() {
        val code = """
        val made = run { mutableListOf(1) }
        fun typed(): MutableList<Int> = run { mutableListOf(2) }
        val size = run { mutableListOf(3) }.size
        val labeled = run { return@run mutableListOf(4) }
        val lazyList by lazy { mutableListOf(5) }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "run { mutableListOf(1) }",
            "MutableList<Int>",
            "mutableListOf(3)",
            "run { return@run mutableListOf(4) }",
            "lazy { mutableListOf(5) }",
        )
    }

    @Test
    fun `only deduplicates results of known forwarding callbacks`() {
        val code = """
        fun <T> keep(value: T, observe: () -> T): T {
            println(observe())
            return value
        }
        val existing = mutableListOf(1)
        val retained = keep(existing) { mutableListOf(2) }
        val made = with(Unit) { mutableListOf(3) }
        val fromFallback = listOf<MutableList<Int>>().getOrElse(0) { mutableListOf(4) }
        val folded = Result.success(1).fold({ mutableListOf(it) }, { mutableListOf(0) })
        inline fun <T> measured(block: () -> T): T = block()
        val timed = measured { mutableListOf(6) }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "mutableListOf(1)",
            "keep(existing) { mutableListOf(2) }",
            "mutableListOf(2)",
            "with(Unit) { mutableListOf(3) }",
            "listOf<MutableList<Int>>().getOrElse(0) { mutableListOf(4) }",
            "MutableList<Int>",
            "Result.success(1).fold({ mutableListOf(it) }, { mutableListOf(0) })",
            "measured { mutableListOf(6) }",
            "mutableListOf(6)",
        )
    }

    @Test
    fun `deduplicates use, which returns its lambda result`() {
        // `AutoCloseable` is a Java type on the JVM. It resolves on Ubuntu and Windows but not macOS (see CLAUDE.md).
        val code = """
        class Resource : AutoCloseable {
            override fun close() = Unit
        }
        val closed = Resource().use { mutableListOf(1) }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf("Resource().use { mutableListOf(1) }")
    }

    @Test
    fun `deduplicates standard library calls that return their lambda result`() {
        val code = """
        fun accumulate() {
            println(listOf(1).fold(mutableListOf<Int>()) { acc, x -> acc.apply { add(x) } })
            println(listOf(mutableListOf(2)).reduce { a, b -> a.apply { addAll(b) } })
            println(sequenceOf(3).fold(mutableSetOf<Int>()) { acc, x -> acc.apply { add(x) } })
        }
        val fallback = listOf<MutableList<Int>>().elementAtOrElse(0) { mutableListOf(4) }
        val letters = "x".fold(mutableListOf<Char>()) { _, c -> mutableListOf(c) }
        val indices = "x".foldIndexed(mutableListOf<Int>()) { i, _, _ -> mutableListOf(i) }
        val reversed = "x".foldRight(mutableListOf<Char>()) { c, _ -> mutableListOf(c) }
        val reversedIndices = "x".foldRightIndexed(mutableListOf<Int>()) { i, _, _ -> mutableListOf(i) }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "mutableListOf<Int>()",
            "mutableListOf(2)",
            "mutableSetOf<Int>()",
            "listOf<MutableList<Int>>().elementAtOrElse(0) { mutableListOf(4) }",
            "MutableList<Int>",
            "\"x\".fold(mutableListOf<Char>()) { _, c -> mutableListOf(c) }",
            "mutableListOf<Char>()",
            "\"x\".foldIndexed(mutableListOf<Int>()) { i, _, _ -> mutableListOf(i) }",
            "mutableListOf<Int>()",
            "\"x\".foldRight(mutableListOf<Char>()) { c, _ -> mutableListOf(c) }",
            "mutableListOf<Char>()",
            "\"x\".foldRightIndexed(mutableListOf<Int>()) { i, _, _ -> mutableListOf(i) }",
            "mutableListOf<Int>()",
        )
    }

    @Test
    fun `deduplicates coroutine builders that return their lambda result`() {
        val code = """
        import kotlinx.coroutines.Dispatchers
        import kotlinx.coroutines.coroutineScope
        import kotlinx.coroutines.runBlocking
        import kotlinx.coroutines.withContext

        suspend fun make(): MutableList<Int> = withContext(Dispatchers.Default) { mutableListOf(1) }
        suspend fun scoped() = coroutineScope { mutableListOf(2) }
        val blocked = runBlocking { mutableListOf(3) }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "MutableList<Int>",
            "coroutineScope { mutableListOf(2) }",
            "runBlocking { mutableListOf(3) }",
        )
    }

    @Test
    fun `reports a lazy delegate like an initializer and not its later uses`() {
        val code = """
        val lazyItems by lazy { mutableListOf(1) }
        fun useLazy() {
            lazyItems.also { it.clear() }
        }
        val typedLazy: MutableList<Int> by lazy { mutableListOf(2) }
        val readOnlyLazy: List<Int> by lazy { mutableListOf(3) }
        fun localLazy() {
            val items by lazy { mutableListOf(4) }
            items.takeIf { it.isNotEmpty() }
        }
        private val hiddenLazy by lazy { mutableListOf(5) }
        val hiddenSize = hiddenLazy.also { it.clear() }.size
        """
        val strict = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        strict.map { it.entity.ktElement.text } shouldBe listOf(
            "lazy { mutableListOf(1) }",
            "MutableList<Int>",
            "mutableListOf(3)",
            "lazy { mutableListOf(4) }",
            "lazy { mutableListOf(5) }",
        )

        val config = TestConfig("allowPrivateAndLocal" to true)
        val permissive = AvoidMutableCollections(config).lintWithContext(env, code)
        permissive.map { it.entity.ktElement.text } shouldBe listOf(
            "lazy { mutableListOf(1) }",
            "MutableList<Int>",
            "also { it.clear() }",
        )
    }

    @Test
    fun `uses the same reporting policy for qualified and wrapped lazy delegates`() {
        val code = """
        val qualified by kotlin.lazy { mutableListOf(1) }
        val size = qualified.also { it.clear() }.size
        val wrapped by (lazy { mutableListOf(2) })
        val wrappedSize = wrapped.also { it.clear() }.size
        val typed: MutableList<Int> by (kotlin.lazy { mutableListOf(3) })
        val readOnly: List<Int> by kotlin.lazy { mutableListOf(4) }
        """
        val strict = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        val expected = listOf("kotlin.lazy { mutableListOf(1) }", "lazy { mutableListOf(2) }", "MutableList<Int>")
        strict.map { it.entity.ktElement.text } shouldBe expected + "mutableListOf(4)"

        val config = TestConfig("allowPrivateAndLocal" to true)
        val permissive = AvoidMutableCollections(config).lintWithContext(env, code)
        permissive.map { it.entity.ktElement.text } shouldBe expected
    }

    @Test
    fun `reports a lazy initializer separately when getValue transforms it`() {
        val code = """
        import kotlin.reflect.KProperty

        operator fun <T> Lazy<List<T>>.getValue(self: Any?, property: KProperty<*>) = value.toMutableSet()
        val output by lazy { mutableListOf(1) }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "value.toMutableSet()",
            "val output by lazy { mutableListOf(1) }",
            "mutableListOf(1)",
        )
    }

    @Test
    fun `reports a lazy initializer separately when provideDelegate transforms it`() {
        val code = """
        import kotlin.reflect.KProperty

        operator fun <T> Lazy<List<T>>.provideDelegate(self: Any?, property: KProperty<*>) = lazy { value.toMutableSet() }
        val output by lazy { mutableListOf(1) }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "toMutableSet()",
            "val output by lazy { mutableListOf(1) }",
            "mutableListOf(1)",
        )
    }

    @Test
    @Disabled(NEEDS_FLOW_ANALYSIS)
    fun `later uses of an indirect delegate require a reportable source`() {
        val code = """
        private val backing = lazy { mutableListOf(1) }
        val items by backing
        val size = items.also { it.clear() }.size

        private class Delegate {
            operator fun getValue(ref: Any?, property: kotlin.reflect.KProperty<*>) = mutableListOf(2)
        }
        val custom by Delegate()
        val otherSize = custom.also { it.clear() }.size
        """
        val strict = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        strict.map { it.entity.ktElement.text } shouldBe listOf(
            "mutableListOf(1)",
            "mutableListOf(2)",
            "also { it.clear() }",
        )

        val config = TestConfig("allowPrivateAndLocal" to true)
        val permissive = AvoidMutableCollections(config).lintWithContext(env, code)
        permissive.map { it.entity.ktElement.text } shouldBe List(2) { "also { it.clear() }" }
    }

    @Test
    @Disabled(NEEDS_FLOW_ANALYSIS)
    fun `does not report later uses of a delegate built from a reported value or type`() {
        val code = """
        import kotlin.properties.Delegates
        import kotlin.reflect.KProperty

        val chained by lazy { mutableListOf(1) }.also { }
        val chainedSize = chained.also { it.clear() }.size
        val eager by lazyOf(mutableListOf(2))
        val eagerSize = eager.also { it.clear() }.size
        var observed by Delegates.observable(mutableListOf(3)) { _, _, _ -> }
        val observedSize = observed.also { it.clear() }.size
        var assigned by Delegates.notNull<MutableList<Int>>()
        val assignedSize = assigned.also { it.clear() }.size

        class Copy(private val seed: MutableSet<Int>) {
            operator fun getValue(ref: Any?, property: KProperty<*>) = seed.toMutableList()
        }
        val copied by Copy(mutableSetOf(4))
        val copiedSize = copied.also { it.clear() }.size
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "mutableListOf(1)",
            "mutableListOf(2)",
            "mutableListOf(3)",
            "MutableList<Int>",
            "MutableSet<Int>",
            "seed.toMutableList()",
            "mutableSetOf(4)",
            "also { it.clear() }",
        )
    }

    @Test
    @Disabled(NEEDS_FLOW_ANALYSIS)
    fun `reports delegate uses with unrelated arguments or uncovered branches`() {
        val code = """
        import kotlin.reflect.KProperty

        class Supplier<T>(ignored: Any?, private val produce: () -> T) {
            operator fun getValue(ref: Any?, property: KProperty<*>): T = produce()
        }
        class Box<T>(val value: T)
        val supplied by Supplier(mutableListOf(1)) { mutableListOf(2) }
        val suppliedSize = supplied.also { unrelated -> unrelated.clear() }.size

        val choice = (0..1).random() == 0
        val alternate = buildList { add(lazyOf(mutableListOf(3))) }.single()
        val partial by if (choice) lazyOf(mutableListOf(4)) else alternate
        val partialSize = partial.also { partial -> partial.clear() }.size
        val backing = if (choice) lazyOf(mutableListOf(5)) else lazyOf(mutableListOf(6))
        val covered by backing.also { }
        val coveredSize = covered.also { covered -> covered.clear() }.size

        val partlyInitialized by lazy {
            if (choice) return@lazy mutableListOf(7)
            buildList { add(Box(mutableListOf(8))) }.single().value
        }.also { }
        val partlyInitializedSize = partlyInitialized.also { result -> result.clear() }.size
        """
        val strict = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        strict.map { it.entity.ktElement.text } shouldBe listOf(
            "mutableListOf(1)",
            "mutableListOf(2)",
            "also { unrelated -> unrelated.clear() }",
            "mutableListOf(4)",
            "also { partial -> partial.clear() }",
            "mutableListOf(5)",
            "mutableListOf(6)",
            "mutableListOf(7)",
            "also { result -> result.clear() }",
        )

        val config = TestConfig("allowPrivateAndLocal" to true)
        val permissive = AvoidMutableCollections(config).lintWithContext(env, code)
        permissive.map { it.entity.ktElement.text }.filter { it?.contains("unrelated") == true } shouldBe
            listOf("also { unrelated -> unrelated.clear() }")
    }

    @Test
    @Disabled(NEEDS_FLOW_ANALYSIS)
    fun `does not report smart-cast or type argument values again`() {
        val code = """
        fun cast(x: List<Int>) {
            if (x is MutableList<Int>) x.also { it.clear() }
        }
        fun castAs(x: List<Int>) {
            x as MutableList<Int>
            x.also { it.clear() }
        }
        fun copied(x: List<Int>) {
            if (x is MutableList<Int>) x.toMutableList().also { it.clear() }
        }
        class Holder(val items: List<Int>)
        fun qualified(holder: Holder) {
            if (holder.items is MutableList<Int>) holder.items.also { it.clear() }
        }
        fun subject(x: List<Int>) = when (x) {
            is MutableList<Int> -> x.also { it.clear() }.size
            else -> 0
        }
        class Box<T>(val value: T)
        fun boxed() {
            Box(mutableListOf(1)).value.also { it.clear() }
            Pair(mutableListOf(2), 0).first.also { it.clear() }
        }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "MutableList<Int>",
            "MutableList<Int>",
            "MutableList<Int>",
            "toMutableList()",
            "MutableList<Int>",
            "MutableList<Int>",
            "mutableListOf(1)",
            "mutableListOf(2)",
        )
    }

    @Test
    @Disabled(NEEDS_FLOW_ANALYSIS)
    fun `reports a smart-cast use when its only type reference is in a private contract`() {
        val code = """
        import kotlin.contracts.ExperimentalContracts
        import kotlin.contracts.contract

        @OptIn(ExperimentalContracts::class)
        private fun isMutable(items: List<Int>): Boolean {
            contract { returns(true) implies (items is MutableList<Int>) }
            return items is MutableList<Int>
        }
        val values = listOf(1)
        val fromContract = if (isMutable(values)) values.also { it.clear() }.size else 0
        val fromCheck = if (values is MutableList<Int>) values.also { it.clear() }.size else 0
        """
        val config = TestConfig("allowPrivateAndLocal" to true)
        val findings = AvoidMutableCollections(config).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf("also { it.clear() }", "MutableList<Int>")
    }

    @Test
    @Disabled(NEEDS_FLOW_ANALYSIS)
    fun `does not report a use smart-cast by any reportable check in its declaration`() {
        val code = """
        import kotlin.contracts.ExperimentalContracts
        import kotlin.contracts.contract

        fun negated(x: List<Int>): Int {
            if (x !is MutableList<Int>) return 0
            return x.also { it.clear() }.size
        }
        fun conjunction(x: List<Int>, ok: Boolean) {
            if (x is MutableList<Int> && ok) x.also { it.clear() }
        }
        fun subjectless(x: List<Int>) = when {
            x is MutableList<Int> -> x.also { it.clear() }.size
            else -> 0
        }
        fun bound(x: List<Int>) = when (val y = x) {
            is MutableList<Int> -> y.also { it.clear() }.size
            else -> 0
        }
        fun local() {
            var x: List<Int> = listOf(1)
            if (x is MutableList<Int>) x.also { it.clear() }
        }
        fun argument(x: List<Int>) {
            println(x as MutableList<Int>)
            x.also { it.clear() }
        }
        fun required(x: List<Int>) {
            require(x is MutableList<Int>)
            x.also { it.clear() }
        }
        fun nested(x: List<Int>) {
            if (x is MutableList<Int>) run { x.also { it.clear() } }
        }
        class Holder(val items: List<Int>) {
            fun qualified() {
                if (this.items is MutableList<Int>) items.also { it.clear() }
            }
        }
        @OptIn(ExperimentalContracts::class)
        fun isMutable(items: List<Int>): Boolean {
            contract { returns(true) implies (items is MutableList<Int>) }
            return items is MutableList<Int>
        }
        fun viaContract(x: List<Int>) = if (isMutable(x)) x.also { it.clear() }.size else 0
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe List(11) { "MutableList<Int>" } + "also { it.clear() }"
    }

    @Test
    @Disabled(NEEDS_FLOW_ANALYSIS)
    fun `reports smart casts when earlier checks cover a previous value`() {
        val code = """
        import kotlin.contracts.ExperimentalContracts
        import kotlin.contracts.contract

        @OptIn(ExperimentalContracts::class)
        fun isMutable(items: List<Int>): Boolean {
            contract { returns(true) implies (items is MutableList<Int>) }
            return items is MutableList<Int>
        }
        fun replaced(old: List<Int>, next: List<Int>, inspect: Boolean) {
            var x = old
            if (inspect) println(x is MutableList<Int>)
            x = next
            if (isMutable(x)) x.also { replaced -> replaced.clear() }
            if (x is MutableList<Int>) x.also { checked -> checked.clear() }
        }
        fun loop(old: List<Int>, next: List<Int>, repeat: Boolean) {
            var x = old
            println(x is MutableList<Int>)
            do {
                if (isMutable(x)) x.also { current -> current.clear() }
                x = next
                if (x is MutableList<Int>) x.also { checked -> checked.clear() }
            } while (repeat)
        }
        fun branch(old: List<Int>, next: List<Int>, replace: Boolean) {
            var x = old
            if (replace) x = next else println(x is MutableList<Int>)
            if (isMutable(x)) x.also { selected -> selected.clear() }
        }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe List(3) { "MutableList<Int>" } +
            "also { replaced -> replaced.clear() }" + List(2) { "MutableList<Int>" } +
            "also { current -> current.clear() }" + List(2) { "MutableList<Int>" } +
            "also { selected -> selected.clear() }"
    }

    @Test
    @Disabled(NEEDS_FLOW_ANALYSIS)
    fun `does not report smart casts that a condition guards after reassignment`() {
        val code = """
        import kotlin.contracts.ExperimentalContracts
        import kotlin.contracts.contract

        @OptIn(ExperimentalContracts::class)
        fun isMutable(items: List<Int>): Boolean {
            contract { returns(true) implies (items is MutableList<Int>) }
            return items is MutableList<Int>
        }
        fun conjunction(old: List<Int>, next: List<Int>, flag: Boolean) {
            var x = old
            x = next
            if (flag && x is MutableList<Int>) x.also { it.clear() }
        }
        fun guarded(old: List<Int>, next: List<Int>, flag: Boolean) {
            var x = old
            x = next
            if (flag || x !is MutableList<Int>) return
            x.also { it.clear() }
        }
        fun entry(old: List<Int>, next: List<Int>, flag: Boolean) {
            var x = old
            x = next
            when {
                flag && x is MutableList<Int> -> x.also { it.clear() }
            }
        }
        fun laterEntry(old: List<Int>, next: List<Int>) {
            var x = old
            x = next
            when {
                x !is MutableList<Int> -> return
                else -> x.also { it.clear() }
            }
        }
        fun looped(old: List<Int>, next: List<Int>, flag: Boolean) {
            var x = old
            x = next
            while (flag && x is MutableList<Int>) {
                x.also { it.clear() }
                x = next
            }
        }
        fun either(old: List<Int>, next: List<Int>, flag: Boolean) {
            var x = old
            x = next
            if (flag || x is MutableList<Int>) {
                if (isMutable(x)) x.also { either -> either.clear() }
            }
        }
        fun unguarded(old: List<Int>, next: List<Int>, flag: Boolean) {
            var x = old
            x = next
            println(flag && x is MutableList<Int>)
            if (isMutable(x)) x.also { unguarded -> unguarded.clear() }
        }
        fun sameCondition(old: List<Int>, next: List<Int>, flag: Boolean) {
            var x = old
            x = next
            if (flag && (x is MutableList<Int> && x.also { it.clear() }.isNotEmpty())) println(x)
        }
        fun skippedCondition(old: List<Int>, next: List<Int>, flag: Boolean) {
            var x = old
            x = next
            if ((flag || x is MutableList<Int>) && isMutable(x) && x.also { skipped -> skipped.clear() }.isNotEmpty()) {
                println(x)
            }
        }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe List(8) { "MutableList<Int>" } +
            "also { either -> either.clear() }" + "MutableList<Int>" + "also { unguarded -> unguarded.clear() }" +
            List(2) { "MutableList<Int>" } + "also { skipped -> skipped.clear() }"
    }

    @Test
    @Disabled(NEEDS_FLOW_ANALYSIS)
    fun `reports mutable uses when control flow can bypass a short-circuit guard`() {
        val code = """
        import kotlin.contracts.ExperimentalContracts
        import kotlin.contracts.contract

        @OptIn(ExperimentalContracts::class)
        fun isMutable(items: List<Int>): Boolean {
            contract { returns(true) implies (items is MutableList<Int>) }
            return items is MutableList<Int>
        }
        fun caught(old: List<Int>, next: List<Int>, flag: () -> Boolean) {
            var x = old
            x = next
            try {
                if (flag() || x !is MutableList<Int>) return
                x.also { it.clear() }
            } catch (_: Throwable) {
            }
            if (isMutable(x)) x.also { caught -> caught.clear() }
        }
        fun cleanedUp(old: List<Int>, next: List<Int>, flag: Boolean) {
            var x = old
            x = next
            try {
                if (flag || x !is MutableList<Int>) return
            } finally {
                if (isMutable(x)) x.also { cleanup -> cleanup.clear() }
            }
        }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe List(3) { "MutableList<Int>" } +
            "also { caught -> caught.clear() }" + "MutableList<Int>" + "also { cleanup -> cleanup.clear() }"
    }

    @Test
    @Disabled(NEEDS_FLOW_ANALYSIS)
    fun `does not report uses after a try that always ran the check`() {
        val code = """
        import kotlin.contracts.ExperimentalContracts
        import kotlin.contracts.contract

        @OptIn(ExperimentalContracts::class)
        fun isMutable(items: List<Int>): Boolean {
            contract { returns(true) implies (items is MutableList<Int>) }
            return items is MutableList<Int>
        }
        fun work() = Unit
        fun finallyChecked(old: List<Int>, next: List<Int>) {
            var x = old
            x = next
            try {
                work()
            } finally {
                if (x !is MutableList<Int>) error("immutable")
            }
            x.also { it.clear() }
        }
        fun catchesJump(old: List<Int>, next: List<Int>, flag: Boolean) {
            var x = old
            x = next
            try {
                if (flag || x !is MutableList<Int>) return
            } catch (_: Throwable) {
                return
            }
            x.also { it.clear() }
        }
        fun catchCompletes(old: List<Int>, next: List<Int>, flag: Boolean) {
            var x = old
            x = next
            try {
                if (flag || x !is MutableList<Int>) return
            } catch (_: Throwable) {
                println(flag)
            }
            if (isMutable(x)) x.also { recovered -> recovered.clear() }
        }
        fun finallyCanSkipCheck(old: List<Int>, next: List<Int>, sink: ((Boolean) -> Unit)?) {
            var x = old
            x = next
            try {
                work()
            } finally {
                sink?.invoke(x is MutableList<Int>)
            }
            if (isMutable(x)) x.also { skippedFinally -> skippedFinally.clear() }
        }
        fun tryCanSkipCheck(old: List<Int>, next: List<Int>, sink: ((Boolean) -> Unit)?) {
            var x = old
            x = next
            try {
                sink?.invoke(x is MutableList<Int>)
            } catch (_: Throwable) {
                return
            }
            if (isMutable(x)) x.also { skippedTry -> skippedTry.clear() }
        }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe List(5) { "MutableList<Int>" } +
            listOf(
                "also { recovered -> recovered.clear() }",
                "MutableList<Int>",
                "also { skippedFinally -> skippedFinally.clear() }",
                "MutableList<Int>",
                "also { skippedTry -> skippedTry.clear() }",
            )
    }

    @Test
    @Disabled(NEEDS_FLOW_ANALYSIS)
    fun `does not report uses after a safe call whose null result jumps away`() {
        val code = """
        import kotlin.contracts.ExperimentalContracts
        import kotlin.contracts.contract

        @OptIn(ExperimentalContracts::class)
        fun isMutable(items: List<Int>): Boolean {
            contract { returns(true) implies (items is MutableList<Int>) }
            return items is MutableList<Int>
        }
        fun elvisJumps(old: List<Int>, next: List<Int>, sink: ((Boolean) -> Unit)?) {
            var x = old
            x = next
            sink?.invoke(x is MutableList<Int>) ?: return
            if (isMutable(x)) x.also { elvisJumps -> elvisJumps.clear() }
        }
        fun chainedJumps(old: List<Int>, next: List<Int>, sink: ((Boolean) -> Unit)?) {
            var x = old
            x = next
            (sink?.invoke(x is MutableList<Int>))?.let { it } ?: return
            if (isMutable(x)) x.also { chainedJumps -> chainedJumps.clear() }
        }
        fun elvisCompletes(old: List<Int>, next: List<Int>, sink: ((Boolean) -> Unit)?) {
            var x = old
            x = next
            sink?.invoke(x is MutableList<Int>) ?: println(next)
            if (isMutable(x)) x.also { elvisCompletes -> elvisCompletes.clear() }
        }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe List(5) { "MutableList<Int>" } +
            "also { elvisCompletes -> elvisCompletes.clear() }"
    }

    @Test
    @Disabled(NEEDS_FLOW_ANALYSIS)
    fun `does not report smart casts in lambdas unless a write can come between the check and the use`() {
        val code = """
        import kotlin.contracts.ExperimentalContracts
        import kotlin.contracts.contract

        @OptIn(ExperimentalContracts::class)
        fun isMutable(items: List<Int>): Boolean {
            contract { returns(true) implies (items is MutableList<Int>) }
            return items is MutableList<Int>
        }
        fun inside(old: List<Int>, next: List<Int>) {
            var x = old
            x = next
            run { if (x is MutableList<Int>) x.also { it.clear() } }
        }
        fun into(old: List<Int>, next: List<Int>) {
            var x = old
            x = next
            if (x is MutableList<Int>) run { x.also { it.clear() } }
        }
        fun rewritten(old: List<Int>, next: List<Int>) {
            var x = old
            if (x is MutableList<Int>) println(x.size)
            x = next
            run { if (isMutable(x)) x.also { stale -> stale.clear() } }
        }
        fun escaped(old: List<Int>, next: List<Int>) {
            var x = old
            x = next
            run { println(x is MutableList<Int>) }
            if (isMutable(x)) x.also { outside -> outside.clear() }
        }
        fun captured(old: List<Int>, next: List<Int>) {
            var x = old
            if (x is MutableList<Int>) x.also { it.clear() }
            run { x = next }
            println(x)
        }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe List(5) { "MutableList<Int>" } +
            "also { stale -> stale.clear() }" + "MutableList<Int>" + "also { outside -> outside.clear() }" +
            "MutableList<Int>"
    }

    @Test
    @Disabled(NEEDS_FLOW_ANALYSIS)
    fun `does not report smart casts after reassigning a reported value`() {
        val code = """
        import kotlin.contracts.ExperimentalContracts
        import kotlin.contracts.contract

        @OptIn(ExperimentalContracts::class)
        fun isMutable(items: List<Int>): Boolean {
            contract { returns(true) implies (items is MutableList<Int>) }
            return items is MutableList<Int>
        }
        fun cast(source: List<Int>) {
            var items: List<Int> = source
            items = items as MutableList<Int>
            items.also { it.add(1) }
        }
        fun copied(source: List<Int>) {
            var buffer = source
            if (buffer !is MutableList<Int>) buffer = buffer.toMutableList()
            buffer.also { it.add(1) }
        }
        fun replaced(source: List<Int>, other: List<Int>) {
            var items = source
            println(items is MutableList<Int>)
            items = other
            if (isMutable(items)) items.also { stale -> stale.add(1) }
        }
        fun conditional(source: List<Int>, flag: Boolean) {
            var items = source
            if (flag) {
                items = items as MutableList<Int>
                items.also { it.clear() }
            } else if (isMutable(items)) {
                items.also { unchecked -> unchecked.clear() }
            }
        }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe List(4) { "MutableList<Int>" } +
            "toMutableList()" + "MutableList<Int>" + "also { stale -> stale.add(1) }" +
            "MutableList<Int>" + "also { unchecked -> unchecked.clear() }"
    }

    @Test
    @Disabled(NEEDS_FLOW_ANALYSIS)
    fun `reports generic collection uses unless the matching constructor argument reports`() {
        val code = """
        class Box<T>(val marker: Int, val value: T)
        private val hiddenBox = Box(value = mutableListOf(1), marker = 0)
        val concealed = hiddenBox.value.also { it.clear() }.size
        private val hiddenPair = Pair(0, mutableListOf(2))
        val pairSize = hiddenPair.second.also { it.clear() }.size
        val visible = Box(value = mutableListOf(3), marker = 0)
        val visibleSize = visible.value.also { it.clear() }.size
        """
        val strict = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        strict.map { it.entity.ktElement.text } shouldBe listOf("mutableListOf(1)", "mutableListOf(2)", "mutableListOf(3)")

        val config = TestConfig("allowPrivateAndLocal" to true)
        val permissive = AvoidMutableCollections(config).lintWithContext(env, code)
        permissive.map { it.entity.ktElement.text } shouldBe listOf(
            "also { it.clear() }",
            "also { it.clear() }",
            "mutableListOf(3)",
        )
    }

    @Test
    @Disabled(NEEDS_FLOW_ANALYSIS)
    fun `does not report generic reads whose source or type argument reports`() {
        val code = """
        class Box<T>(val value: T)
        fun param(box: Box<MutableList<Int>>) = box.value.also { it.clear() }.size
        fun nullable(box: Box<MutableSet<Int>>?) = box?.value?.also { it.clear() }?.size
        fun entry(entry: Map.Entry<String, MutableList<Int>>) = entry.value.also { it.clear() }.size
        val paired = (mutableListOf(1) to 0).first.also { it.clear() }.size
        val tripled = Triple(0, mutableListOf(2), 0).second.also { it.clear() }.size
        val boxed = Box(mutableListOf(3))
        val alias = boxed
        val aliasSize = alias.value.also { it.clear() }.size
        fun each() = listOf(Box(mutableListOf(4))).forEach { it.value.also { list -> list.clear() } }
        fun make() = Box(mutableListOf(5))
        val made = make().value.also { it.clear() }.size
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "MutableList<Int>",
            "MutableSet<Int>",
            "MutableList<Int>",
            "mutableListOf(1)",
            "mutableListOf(2)",
            "mutableListOf(3)",
            "mutableListOf(4)",
            "mutableListOf(5)",
            "also { it.clear() }",
        )
    }

    @Test
    @Disabled(NEEDS_FLOW_ANALYSIS)
    fun `requires a matching reported source for generic iteration and pair reads`() {
        val code = """
        class Box<T>(val value: T)
        val unknown = buildList { add(Box(mutableListOf(1))) }
        val inferred = unknown.map { it.value.also { inferred -> inferred.clear() }.size }
        val named = unknown.map { box -> box.value.also { named -> named.clear() }.size }
        val mixed = listOf(Box(mutableListOf(2)), unknown.single())
        val some = mixed.map { it.value.also { some -> some.clear() }.size }
        val known = listOf(Box(mutableListOf(3)))
        val alias = known
        val all = alias.map { it.value.also { covered -> covered.clear() }.size }
        fun loop() {
            for (box in unknown) box.value.also { unproven -> unproven.clear() }
            for (box in alias) box.value.also { covered -> covered.clear() }
        }

        data class Host<T>(val picked: T) {
            val <R> Pair<R, List<R>>.picked: R get() = second.single()
            fun usePair() = (mutableListOf(4) to buildList { add(mutableListOf(5)) })
                .picked.also { extension -> extension.clear() }.size
        }
        val pair = (0 to mutableListOf(6)).second.also { covered -> covered.clear() }.size
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "also { inferred -> inferred.clear() }",
            "also { named -> named.clear() }",
            "mutableListOf(2)",
            "also { some -> some.clear() }",
            "mutableListOf(3)",
            "also { unproven -> unproven.clear() }",
            "mutableListOf(4)",
            "also { extension -> extension.clear() }",
            "mutableListOf(6)",
        )
    }

    @Test
    @Disabled(NEEDS_FLOW_ANALYSIS)
    fun `does not report generic reads of elements from a typed iterated collection`() {
        val code = """
        class Box<T>(val value: T)
        fun grouped(groups: Map<String, MutableList<Int>>) = groups.forEach { it.value.apply { clear() } }
        fun looped(boxes: List<Box<MutableList<Int>>>) {
            for (box in boxes) box.value.also { looped -> looped.clear() }
        }
        fun mapped(boxes: Sequence<Box<MutableSet<Int>>>) = boxes.map { it.value.also { set -> set.clear() }.size }
        val unknown = buildList { add(Box(mutableListOf(1))) }
        val inferred = unknown.map { it.value.also { inferred -> inferred.clear() }.size }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "MutableList<Int>",
            "MutableList<Int>",
            "MutableSet<Int>",
            "also { inferred -> inferred.clear() }",
        )
    }

    @Test
    @Disabled(NEEDS_FLOW_ANALYSIS)
    fun `uses written map entry types only for standard iteration`() {
        val code = """
        fun entries(values: List<Map.Entry<String, MutableList<Int>>>) {
            values.forEach { it.value.also { it.clear() } }
        }
        fun looped(groups: Map<String, MutableList<Int>>) {
            for (entry in groups) entry.value.also { it.clear() }
        }
        fun loopedMutable(groups: MutableMap<String, MutableList<Int>>) {
            for (entry in groups) entry.value.also { it.clear() }
        }
        class Custom {
            operator fun Map<String, MutableList<Int>>.iterator() = entries.iterator()
            fun looped(groups: Map<String, MutableList<Int>>) {
                for (entry in groups) entry.value.also { custom -> custom.clear() }
            }
        }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        val reported = findings.map { it.entity.ktElement.text }
        val mutableMap = "MutableMap<String, MutableList<Int>>"
        reported.count { it == mutableMap } shouldBe 1
        reported.filterNot { it == mutableMap } shouldBe List(5) { "MutableList<Int>" } + "also { custom -> custom.clear() }"
    }

    @Test
    @Disabled(NEEDS_FLOW_ANALYSIS)
    fun `does not report generic reads whose argument a reported scope call supplied`() {
        val code = """
        class Box<T>(val value: T)
        val unknown = buildList { add(Box(mutableListOf(1))) }.single()
        val rewrapped = Box(unknown.value.also { inner -> inner.size })
        val rewrappedSize = rewrapped.value.also { outer -> outer.clear() }.size
        val ran = Box(run { unknown.value })
        val ranSize = ran.value.also { result -> result.clear() }.size
        val plain = Box(unknown.value)
        val plainSize = plain.value.also { unproven -> unproven.clear() }.size
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "also { inner -> inner.size }",
            "run { unknown.value }",
            "also { unproven -> unproven.clear() }",
        )
    }

    @Test
    @Disabled(NEEDS_FLOW_ANALYSIS)
    fun `reports uses whose scope call can return an unreported collection`() {
        val code = """
        class Box<T>(val value: T)
        val unknown = buildList { add(Box(mutableListOf(1))) }.single()
        fun boxed(flag: Boolean) {
            val box = Box(run { if (flag) mutableListOf(2) else unknown.value })
            box.value.also { unreported -> unreported.clear() }
        }
        fun assigned(flag: Boolean, old: List<Int>) {
            var items = old
            println(items is MutableList<Int>)
            items = run { if (flag) mutableListOf(3) else unknown.value }
            items.also { replaced -> replaced.clear() }
        }
        fun covered(flag: Boolean, old: List<Int>) {
            var items = old
            println(items is MutableList<Int>)
            items = run { if (flag) mutableListOf(4) else old.toMutableList() }
            items.also { it.clear() }
        }
        fun forwarded(flag: Boolean) {
            val box = Box(unknown.value.let { if (flag) mutableListOf(5) else it })
            box.value.also { input -> input.clear() }
        }
        fun forwardedWith(flag: Boolean) {
            val box = Box(with(unknown.value) { if (flag) mutableListOf(6) else this })
            box.value.also { input -> input.clear() }
        }
        fun reportedInput(flag: Boolean) {
            val box = Box(mutableListOf(7).let { if (flag) mutableListOf(8) else it })
            box.value.also { it.clear() }
        }
        fun narrowed(old: List<Int>) {
            val box = Box(old.let { if (it !is MutableList<Int>) return; it })
            box.value.also { it.clear() }
        }
        fun narrowedReceiver(old: List<Int>) {
            val box = Box(old.run input@ { if (this@input !is MutableList<Int>) return; this@input })
            box.value.also { it.clear() }
        }
        fun narrowedWith(old: List<Int>) {
            val box = Box(with(old) { if (this !is MutableList<Int>) return; this })
            box.value.also { it.clear() }
        }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "mutableListOf(2)",
            "also { unreported -> unreported.clear() }",
            "MutableList<Int>",
            "mutableListOf(3)",
            "also { replaced -> replaced.clear() }",
            "MutableList<Int>",
            "mutableListOf(4)",
            "toMutableList()",
            "mutableListOf(5)",
            "also { input -> input.clear() }",
            "mutableListOf(6)",
            "also { input -> input.clear() }",
            "mutableListOf(7)",
            "mutableListOf(8)",
            "MutableList<Int>",
            "MutableList<Int>",
            "MutableList<Int>",
        )
    }

    @Test
    @Disabled(NEEDS_FLOW_ANALYSIS)
    fun `classifies mutable smart-cast intersections with anonymous classifiers`() {
        val code = """
        interface Marker
        fun size(value: Marker) = if (value is MutableList<*>) value.also { it.clear() }.size else 0

        class Bag(private val inner: MutableList<Int>) : MutableList<Int> by inner
        val values = listOf(1)
        val bagSize = if (values is Bag) values.also { it.clear() }.size else 0
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "MutableList<*>",
            "MutableList<Int>",
            "MutableList<Int>",
            "Bag",
        )
    }

    @Test
    fun `checks nested identity calls within the file visit budget`() {
        val depth = 20
        val chain = (1..depth).reversed().fold("x$depth") { result, level ->
            "x${level - 1}.let<MutableList<Int>, MutableList<Int>> { x$level: MutableList<Int> -> $result }"
        }
        val rule = AvoidMutableCollections(Config.empty)
        val findings = assertTimeout(Duration.ofSeconds(10)) {
            rule.lintWithContext(env, "fun process(x0: MutableList<Int>) { println($chain) }")
        }
        // The function parameter and each nested call's two type arguments and lambda parameter are explicit.
        findings.map { it.entity.ktElement.text } shouldBe List(1 + depth * 3) { "MutableList<Int>" }
    }

    @Test
    @Disabled(NEEDS_FLOW_ANALYSIS)
    fun `checks chained generic reads within the file visit budget`() {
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
        // A run is covered by the reported run one level down, which the origin walk follows only once, so every
        // other level is reported, and the last read is not covered.
        findings.map { it.entity.ktElement.text } shouldBe (1..depth step 2).map { level ->
            "run { if (flag) b${level - 1}.value else b${level - 1}.value }"
        } + "also { it.clear() }"
    }

    @Test
    @Disabled(NEEDS_FLOW_ANALYSIS)
    fun `reports the same uses in either order of cyclic generic reads`() {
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
            findings.map { it.entity.ktElement.text } shouldBe listOf(
                "MutableList<Int>",
                "also { first -> first.clear() }",
                "also { second -> second.clear() }",
            )
        }
    }

    @Test
    fun `reports a value escaping an allowed local scope`() {
        val code = """
        val escaped = listOf(1).let { val local = mutableListOf(2); local }.size
        val castEscaped = listOf(3).let { it as MutableList<Int> }.size
        """
        val config = TestConfig("allowPrivateAndLocal" to true)
        val findings = AvoidMutableCollections(config).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "let { val local = mutableListOf(2); local }",
            "let { it as MutableList<Int> }",
        )
    }

    @Test
    fun `only deduplicates receivers whose source declaration can report`() {
        val code = """
        private val hidden = mutableListOf(1)
        val hiddenSize = hidden.also { it.clear() }.size
        val visible = mutableListOf(2)
        val visibleSize = visible.also { it.clear() }.size
        """
        val strict = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        strict.map { it.entity.ktElement.text } shouldBe listOf("mutableListOf(1)", "mutableListOf(2)")

        val config = TestConfig("allowPrivateAndLocal" to true)
        val permissive = AvoidMutableCollections(config).lintWithContext(env, code)
        permissive.map { it.entity.ktElement.text } shouldBe listOf("also { it.clear() }", "mutableListOf(2)")
    }

    @Test
    fun `reports definitely mutable views of platform values`() {
        // A platform type is the subject here, so this snippet needs a Java type. CI checks it on Ubuntu and Windows.
        val code = """
        fun use() {
            val javaList = java.util.Collections.singletonList(1)
            javaList.asReversed().clear()
        }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf("asReversed()")
    }

    @Test
    fun `uses a declared result type only for the value it declares`() {
        val code = """
        val copied = mutableListOf(1)
            get(): MutableList<Int> = field.toMutableList()
        fun nested(): MutableList<Int> = mutableListOf(mutableListOf(2).size)
        fun copy(): MutableList<Int> = mutableListOf(3).toMutableList()
        fun block(flag: Boolean): MutableList<Int> {
            if (flag) return mutableListOf(4)
            return mutableListOf(5)
        }
        fun defaulted(items: MutableList<Int> = mutableListOf(6)) = items.size
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "mutableListOf(1)",
            "MutableList<Int>",
            "MutableList<Int>",
            "mutableListOf(2)",
            "MutableList<Int>",
            "mutableListOf(3)",
            "MutableList<Int>",
            "MutableList<Int>",
        )
    }

    @Test
    fun `reports lambda signatures an exposed expression body can return`() {
        val code = """
        interface Listener {
            fun on(items: MutableList<Int>)
        }
        fun exposed() = { list: MutableList<Int> -> list.size }
        fun exposedAnonymous() = fun(list: MutableList<Int>): Int = list.size
        fun count(values: List<Int>) = values.toMutableList().let { list: MutableList<Int> -> list.size }
        fun listener() = object : Listener {
            override fun on(items: MutableList<Int>) = Unit
        }
        fun local() {
            val sizeOf = { list: MutableList<Int> -> list.size }
        }
        fun outer() {
            fun inner() = { list: MutableList<Int> -> list.size }
        }
        """
        val config = TestConfig("allowPrivateAndLocal" to true)
        val findings = AvoidMutableCollections(config).lintWithContext(env, code)
        val enclosingFunctions = findings.map { finding ->
            finding.entity.ktElement.parents.filterIsInstance<KtNamedFunction>().firstNotNullOfOrNull { it.name }
        }
        enclosingFunctions shouldBe listOf("on", "exposed", "exposedAnonymous")
    }

    @Test
    fun `allows a lambda in an inferred Any result and reports nullable function signatures`() {
        val code = """
        fun widened(flag: Boolean) = if (flag) { { items: MutableList<Int> -> items.size } } else 1
        fun exposed(flag: Boolean) = if (flag) { { items: MutableSet<Int> -> items.size } } else null
        class Callbacks(val flag: Boolean) {
            val widened get() = if (flag) { { items: MutableList<Int> -> items.size } } else 1
            val exposed get() = if (flag) { { items: MutableMap<Int, Int> -> items.size } } else null
        }
        """
        val config = TestConfig("allowPrivateAndLocal" to true)
        val findings = AvoidMutableCollections(config).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf("MutableSet<Int>", "MutableMap<Int, Int>")
    }

    @Test
    fun `reports only the mutable slots exposed by a returned function`() {
        val code = """
        fun widened(flag: Boolean) = if (flag) {
            fun(items: MutableSet<Int>): MutableList<Int> = mutableListOf()
        } else {
            fun(items: MutableSet<Int>): List<Int> = emptyList()
        }
        fun cast() = (fun(): MutableList<Int> = mutableListOf()) as (() -> List<Int>)
        fun keepsReturn() = fun(): MutableMap<Int, Int> = mutableMapOf()
        fun keepsTypeArgument() = { items: List<MutableSet<Long>> -> items.size }
        fun keepsReceiver() = fun MutableList<Long>.(): Int = size
        """
        val config = TestConfig("allowPrivateAndLocal" to true)
        val findings = AvoidMutableCollections(config).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "MutableSet<Int>",
            "MutableSet<Int>",
            "MutableMap<Int, Int>",
            "MutableSet<Long>",
            "MutableList<Long>",
        )
    }

    @Test
    fun `reports mutable signatures in directly returned nested functions`() {
        val code = """
        fun nested() = { { items: MutableSet<Int> -> items.size } }
        fun anonymous() = fun() = { items: MutableList<Long> -> items.size }
        fun forwarded() = run { { { items: MutableMap<Int, Int> -> items.size } } }
        fun labeled() = outer@ { return@outer { items: MutableList<Short> -> items.size } }
        fun widened() = { ({ items: MutableList<Int> -> items.size }) as Any }
        fun discarded() = { { items: MutableList<Int> -> items.size }; 0 }
        private fun hidden() = { { items: MutableSet<Int> -> items.size } }
        fun local() { val hidden = { { items: MutableSet<Int> -> items.size } }; hidden() }
        """
        val config = TestConfig("allowPrivateAndLocal" to true)
        val findings = AvoidMutableCollections(config).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "MutableSet<Int>",
            "MutableList<Long>",
            "MutableMap<Int, Int>",
            "MutableList<Short>",
        )
    }

    @Test
    fun `reports mutable slots that a returned function widens`() {
        val code = """
        fun returns(flag: Boolean) = if (flag) {
            fun(): MutableList<Int> = mutableListOf()
        } else {
            fun(): MutableSet<Int> = mutableSetOf()
        }
        fun nested(flag: Boolean) = if (flag) {
            fun(): List<MutableList<Long>> = emptyList()
        } else {
            fun(): Set<MutableSet<Long>> = emptySet()
        }
        fun parameters(flag: Boolean) = if (flag) {
            { items: MutableList<Byte> -> items.size }
        } else {
            { items: MutableSet<Byte> -> items.size }
        }
        fun readOnly(flag: Boolean) = if (flag) {
            fun(): MutableList<Short> = mutableListOf()
        } else {
            fun(): List<Short> = emptyList()
        }
        fun destructured() = { (first: MutableCollection<Char>, _): Pair<MutableList<Char>, Int> -> first.size }
        """
        val config = TestConfig("allowPrivateAndLocal" to true)
        val findings = AvoidMutableCollections(config).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "MutableList<Int>",
            "MutableSet<Int>",
            "MutableList<Long>",
            "MutableSet<Long>",
            "MutableList<Char>",
        )
    }

    @Test
    fun `does not crash on a vararg in a function type`() {
        val code = """
        fun typed(callback: (vararg items: MutableList<Int>) -> Unit) {}
        fun untyped(callback: (vararg MutableSet<Int>) -> Unit) {}
        fun ordinary(vararg values: MutableList<Long>) = values.size
        """
        val findings = AvoidMutableCollections(Config.empty)
            .lintWithContext(env, code, allowCompilationErrors = true)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "MutableList<Int>",
            "MutableSet<Int>",
            "MutableList<Long>",
        )
    }

    @Test
    fun `reports mutable context parameters of anonymous functions`() {
        val code = """
        fun handler() = context(items: MutableList<Int>) fun() { items.clear() }
        fun mixed() = context(first: MutableSet<Int>) fun(second: List<Int>): MutableMap<Int, Int> =
            mutableMapOf(second.size to first.size)
        fun nested() = context(groups: Map<Int, MutableList<Long>>) fun(): Int = groups.size
        fun callback() = context(callback: (MutableSet<Short>) -> Unit) fun() {}
        fun readOnly() = context(items: List<Long>) fun(): Int = items.size
        private fun hidden() = context(items: MutableSet<Long>) fun() { items.clear() }
        """
        val exposed = listOf(
            "MutableList<Int>",
            "MutableSet<Int>",
            "MutableMap<Int, Int>",
            "MutableList<Long>",
            "MutableSet<Short>",
        )
        val config = TestConfig("allowPrivateAndLocal" to true)
        AvoidMutableCollections(config).lintWithContext(env, code).map { it.entity.ktElement.text } shouldBe exposed
        AvoidMutableCollections(Config.empty).lintWithContext(env, code).map { it.entity.ktElement.text } shouldBe
            exposed + "MutableSet<Long>"
    }

    @Test
    fun `resolves written alias arguments inside an anonymous context parameter`() {
        val code = """
        typealias Flipped<A, B> = Pair<B, A>
        typealias Wrapped<T> = List<List<T>>
        typealias Deep<A, B> = Wrapped<Flipped<A, B>>
        typealias Unused<T> = String
        fun flipped() = context(value: Flipped<MutableList<Int>, String>) fun() {}
        fun wrapped() = context(value: Wrapped<MutableSet<Long>>) fun() {}
        fun deep() = context(value: Deep<Nothing, Wrapped<MutableMap<Int, Int>>>) fun() {}
        fun unused() = context(value: Unused<MutableList<Byte>>) fun() {}
        """.trimIndent()
        val exposed = listOf(
            5 to "MutableList<Int>",
            6 to "MutableSet<Long>",
            7 to "MutableMap<Int, Int>",
        )
        val config = TestConfig("allowPrivateAndLocal" to true)
        AvoidMutableCollections(config).lintWithContext(env, code).map {
            it.entity.location.source.line to it.entity.ktElement.text
        } shouldBe exposed
        AvoidMutableCollections(Config.empty).lintWithContext(env, code).map {
            it.entity.location.source.line to it.entity.ktElement.text
        } shouldBe exposed + (8 to "MutableList<Byte>")
    }

    @Test
    fun `resolves generic type annotations in anonymous context parameters`() {
        val code = """
        import kotlin.collections.MutableList as Items
        @Target(AnnotationTarget.TYPE) annotation class Mark<T>()
        fun <T> annotated() = context(value: @Mark<Items<T>> String) fun() {}
        fun nested() = context(value: List<@Mark<MutableSet<Long>> String>) fun() {}
        fun readOnly() = context(value: @Mark<List<Int>> MutableSet<Int>) fun() {}
        """.trimIndent()
        AvoidMutableCollections(Config.empty).lintWithContext(env, code).map {
            it.entity.location.source.line to it.entity.ktElement.text
        } shouldBe listOf(3 to "Items<T>", 4 to "MutableSet<Long>", 5 to "@Mark<List<Int>> MutableSet<Int>")
        val config = TestConfig("allowPrivateAndLocal" to true)
        AvoidMutableCollections(config).lintWithContext(env, code).map { it.entity.ktElement.text } shouldBe
            listOf("@Mark<List<Int>> MutableSet<Int>")
    }

    @Test
    fun `aligns mixed callback inputs without shifting implicit slots`() {
        val code = """
        fun mixedContext(flag: Boolean) = if (flag) {
            context(first: MutableList<*>) fun(other: MutableList<String>): Int = first.size + other.size
        } else {
            fun(items: MutableSet<*>, other: MutableList<String>): Int = items.size + other.size
        }
        fun mixedReceiver(flag: Boolean) = if (flag) {
            fun MutableList<Int>.(other: MutableList<Char>): Int = size + other.size
        } else {
            fun(items: MutableSet<Int>, other: MutableList<Char>): Int = items.size + other.size
        }
        fun adapted() = run<(MutableList<Long>, Int) -> Int> {
            context(items: MutableList<Long>) fun(n: Int) = items.size + n
        }
        fun expectedReceiver() = run<MutableList<Int>.(MutableMap<Char, Char>) -> Int> {
            { map: MutableMap<Char, Char> -> size + map.size }
        }
        """.trimIndent()
        val config = TestConfig("allowPrivateAndLocal" to true)
        val findings = AvoidMutableCollections(config).lintWithContext(env, code)
        findings.map {
            it.entity.location.source.line to ((it.entity.ktElement as? KtNamedFunction)?.name ?: it.entity.ktElement.text)
        } shouldBe listOf(
            2 to "MutableList<String>",
            4 to "MutableList<String>",
            7 to "MutableList<Char>",
            9 to "MutableList<Char>",
            12 to "MutableList<Long>",
            14 to "expectedReceiver",
            15 to "MutableMap<Char, Char>",
        )
        findings.single { it.entity.location.source.line == 14 }.message shouldBe
            "expectedReceiver exposes mutable collections at receiver (MutableList<Int>)"
    }

    @Test
    fun `preserves nested mutable input arguments when a callback narrows`() {
        val code = """
        fun handlers(flag: Boolean) = if (flag) {
            { items: Collection<MutableList<Int>> -> items.size }
        } else {
            { items: List<MutableList<Int>> -> items.size }
        }
        fun nested(flag: Boolean) = if (flag) {
            fun(): (Collection<MutableSet<Long>>) -> Unit = TODO()
        } else {
            fun(): (List<MutableSet<Long>>) -> Unit = TODO()
        }
        """.trimIndent()
        val config = TestConfig("allowPrivateAndLocal" to true)
        AvoidMutableCollections(config).lintWithContext(env, code).map {
            it.entity.location.source.line to it.entity.ktElement.text
        } shouldBe listOf(
            2 to "MutableList<Int>",
            4 to "MutableList<Int>",
            7 to "MutableSet<Long>",
            9 to "MutableSet<Long>",
        )
    }

    @Test
    fun `only reports written arguments carried through a generic supertype`() {
        // Java generic supertype mapping is the subject of `javaSupertype`; CI checks it on Ubuntu and Windows.
        val code = """
        interface Out<out T>
        class Left<Unused> : Out<MutableList<Int>>
        class Right : Out<MutableSet<Int>>
        class Forward<T> : Out<List<T>>
        fun erased(flag: Boolean) = if (flag) {
            fun(): Left<MutableList<Int>> = TODO()
        } else {
            fun(): Right = TODO()
        }
        fun retained(flag: Boolean) = if (flag) {
            fun(): Forward<MutableList<Long>> = TODO()
        } else {
            fun(): Out<Set<MutableSet<Long>>> = TODO()
        }
        fun javaSupertype(flag: Boolean) = if (flag) {
            fun(): java.util.ArrayList<MutableSet<Short>> = TODO()
        } else {
            fun(): List<MutableList<Short>> = TODO()
        }
        """.trimIndent()
        val config = TestConfig("allowPrivateAndLocal" to true)
        AvoidMutableCollections(config).lintWithContext(env, code).map {
            val site = if (it.entity.ktElement is KtNamedFunction) it.message else it.entity.ktElement.text
            it.entity.location.source.line to site
        } shouldBe listOf(
            2 to "MutableList<Int>",
            3 to "MutableSet<Int>",
            // Left's unused argument disappears. The common Out result independently exposes a mutable type.
            5 to "erased exposes mutable collections at return → argument 1 (MutableCollection<Int>)",
            11 to "MutableList<Long>",
            13 to "MutableSet<Long>",
            16 to "MutableSet<Short>",
            18 to "MutableList<Short>",
        )
    }

    @Test
    fun `only reports narrowed inputs carried through the exposed class's own parameters`() {
        val code = """
        interface Out<out T>
        class Left<U> : Out<MutableList<Int>>
        class Right<U> : Out<U>
        class Nested<U> : Out<List<U>>
        class SetBox : Out<MutableSet<Int>>
        fun fixedArgument(flag: Boolean) = if (flag) {
            { items: Out<MutableList<Int>> -> items.hashCode() }
        } else {
            { items: Left<String> -> items.hashCode() }
        }
        fun fixedSubtype(flag: Boolean) = if (flag) {
            { items: Out<MutableCollection<Int>> -> items.hashCode() }
        } else {
            { items: SetBox -> items.hashCode() }
        }
        fun fixedCast() = (fun(): Out<MutableList<Int>> = TODO()) as (() -> Left<String>)
        fun forwarded(flag: Boolean) = if (flag) {
            { items: Out<MutableList<Long>> -> items.hashCode() }
        } else {
            { items: Right<MutableList<Long>> -> items.hashCode() }
        }
        fun nested(flag: Boolean) = if (flag) {
            { items: Out<Collection<MutableSet<Long>>> -> items.hashCode() }
        } else {
            { items: Nested<MutableSet<Long>> -> items.hashCode() }
        }
        """.trimIndent()
        val config = TestConfig("allowPrivateAndLocal" to true)
        AvoidMutableCollections(config).lintWithContext(env, code).map {
            it.entity.location.source.line to it.entity.ktElement.text
        } shouldBe listOf(
            2 to "MutableList<Int>",
            5 to "MutableSet<Int>",
            18 to "MutableList<Long>",
            20 to "MutableList<Long>",
            23 to "MutableSet<Long>",
            25 to "MutableSet<Long>",
        )
    }

    @Test
    fun `reports narrowed inputs when nested contravariance widens the written argument`() {
        val code = """
        interface In<in T>
        class Child<U> : In<Collection<U>>
        open class Parent<A, B>
        class Reordered<A, B> : Parent<B, A>()
        class ReorderedChild<U> : In<Parent<Long, U>>
        private val narrowed = { items: Child<MutableSet<Int>> -> items.hashCode() }
        private val reorderedHandler = { items: ReorderedChild<MutableList<Long>> -> items.hashCode() }
        fun nested(flag: Boolean) = if (flag) {
            { items: In<List<MutableSet<Int>>> -> items.hashCode() }
        } else narrowed
        fun reordered(flag: Boolean) = if (flag) {
            { items: In<Reordered<MutableList<Long>, Long>> -> items.hashCode() }
        } else reorderedHandler
        """.trimIndent()
        val config = TestConfig("allowPrivateAndLocal" to true)
        AvoidMutableCollections(config).lintWithContext(env, code).map {
            it.entity.location.source.line to it.entity.ktElement.text
        } shouldBe listOf(9 to "MutableSet<Int>", 12 to "MutableList<Long>")
    }

    @Test
    fun `reports narrowed inputs forwarded through enclosing class parameters`() {
        val code = """
        interface Out<out T> { fun value(): T }
        class Outer<T> { abstract inner class Inner<U> : Out<Pair<T, U>> }
        fun nested(flag: Boolean) = if (flag) {
            { items: Out<Pair<MutableSet<Int>, MutableList<Long>>> -> items.value().second.size }
        } else {
            { items: Outer<MutableSet<Int>>.Inner<MutableList<Long>> -> items.value().second.size }
        }
        """.trimIndent()
        val config = TestConfig("allowPrivateAndLocal" to true)
        AvoidMutableCollections(config).lintWithContext(env, code).map {
            it.entity.location.source.line to it.entity.ktElement.text
        } shouldBe listOf(
            4 to "MutableSet<Int>",
            4 to "MutableList<Long>",
            6 to "MutableSet<Int>",
            6 to "MutableList<Long>",
        )
    }

    @Test
    fun `reports mutable bounds of forwarded star projections in narrowed inputs`() {
        val code = """
        interface Out<out T> { fun value(): T }
        @Suppress("AvoidMutableCollections")
        abstract class Bounded<U : MutableList<Int>> : Out<U>
        abstract class Unbounded<U> : Out<U>
        @Suppress("AvoidMutableCollections")
        abstract class Deep<U : List<MutableSet<Int>>> : Out<U>
        abstract class Substituted<A, U : List<A>> : Out<U>
        fun bounded(flag: Boolean) = if (flag) {
            { items: Out<MutableList<Int>> -> items.value().clear() }
        } else {
            { items: Bounded<*> -> items.value().clear() }
        }
        fun unbounded() = (fun(): Out<MutableList<Int>> = TODO()) as (() -> Unbounded<*>)
        fun deep(flag: Boolean) = if (flag) {
            { items: Out<List<MutableSet<Int>>> -> items.value().size }
        } else {
            { items: Deep<*> -> items.value().size }
        }
        fun substituted(flag: Boolean) = if (flag) {
            { items: Out<List<MutableSet<Int>>> -> items.value().size }
        } else {
            { items: Substituted<MutableSet<Int>, *> -> items.value().size }
        }
        """.trimIndent()
        val config = TestConfig("allowPrivateAndLocal" to true)
        AvoidMutableCollections(config).lintWithContext(env, code).map {
            it.entity.location.source.line to it.entity.ktElement.text
        } shouldBe listOf(
            9 to "MutableList<Int>",
            11 to "Bounded<*>",
            15 to "MutableSet<Int>",
            17 to "Deep<*>",
            20 to "MutableSet<Int>",
            22 to "MutableSet<Int>",
        )
    }

    @Test
    fun `reports the specific exposed occurrence of a repeated written type`() {
        val code = """
        fun repeated(flag: Boolean) = if (flag) {
            fun(): Pair<MutableList<Int>, MutableList<Int>> = TODO()
        } else {
            fun(): Pair<List<Int>, MutableList<Int>> = TODO()
        }
        fun varargs() = fun(vararg items: MutableSet<Long>): Int = items.size
        """.trimIndent()
        val config = TestConfig("allowPrivateAndLocal" to true)
        val findings = AvoidMutableCollections(config).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe
            listOf("MutableList<Int>", "MutableList<Int>", "MutableSet<Long>")
        findings.map { it.entity.location.source.line } shouldBe listOf(2, 4, 6)
        findings.first().entity.location.source.column shouldBe
            code.lineSequence().elementAt(1).lastIndexOf("MutableList<Int>") + 1
    }

    @Test
    fun `handles projections and missing arguments when a callback type changes shape`() {
        val code = """
        fun star() = (fun(): List<MutableList<Int>> = TODO()) as (() -> List<*>)
        fun unrelated() = (fun(): Pair<MutableSet<Int>, Int> = TODO()) as (() -> Triple<MutableSet<Int>, Int, Int>)
        fun arity() = (fun(items: MutableList<Long>): MutableList<Short> = TODO()) as (() -> MutableList<Short>)
        fun contextLambda() = run<context(MutableList<Int>) (MutableSet<Byte>) -> Int> {
            { items: MutableSet<Byte> -> items.size }
        }
        fun partialLambda() = run<(String, MutableList<Char>) -> Int> {
            { name, items: MutableList<Char> -> name.length + items.size }
        }
        """.trimIndent()
        val config = TestConfig("allowPrivateAndLocal" to true)
        val findings = AvoidMutableCollections(config).lintWithContext(env, code)
        findings.map {
            it.entity.location.source.line to ((it.entity.ktElement as? KtNamedFunction)?.name ?: it.entity.ktElement.text)
        } shouldBe listOf(
            // No input position maps from Pair to Triple. The inferred Triple result still exposes MutableSet.
            2 to "unrelated",
            3 to "MutableList<Short>",
            4 to "contextLambda",
            5 to "MutableSet<Byte>",
            8 to "MutableList<Char>",
        )
        findings.single { it.entity.location.source.line == 2 }.message shouldBe
            "unrelated exposes mutable collections at return → argument 1 (MutableSet<Int>)"
        findings.single { it.entity.location.source.line == 4 }.message shouldBe
            "contextLambda exposes mutable collections at context 1 (MutableList<Int>)"
    }

    @Test
    fun `resolves context type annotation arguments under nullable aliases and projections`() {
        val code = """
        @Target(AnnotationTarget.TYPE) annotation class Mark<T>()
        @Target(AnnotationTarget.TYPE) annotation class Plain
        typealias Strings<T> = Pair<String, T & Any>
        interface Source<out T>
        class Stars<T> : Source<Pair<*, T>>
        class Outer<T> { inner class Inner<U> }
        fun qualified() = context(value: Outer<MutableList<Byte>>.Inner<MutableList<Int>>) fun() {}
        fun annotated() = context(value: @Plain @Mark<Strings<MutableSet<Int>?>> String) fun() {}
        fun nonNull() = context(value: Strings<MutableSet<Short>?>) fun() {}
        fun metadata() = fun(value: @Mark<MutableSet<Char>> String) = value.length
        fun projected(flag: Boolean) = if (flag) {
            fun(): Stars<MutableSet<Long>> = TODO()
        } else {
            fun(): Source<Pair<*, MutableList<Long>>> = TODO()
        }
        """.trimIndent()
        val exposed = listOf(
            "MutableList<Byte>",
            "MutableList<Int>",
            "MutableSet<Short>?",
            "MutableSet<Long>",
            "MutableList<Long>",
        )
        AvoidMutableCollections(Config.empty).lintWithContext(env, code).map { it.entity.ktElement.text } shouldBe listOf(
            "MutableList<Byte>",
            "MutableList<Int>",
            "MutableSet<Int>?",
            "MutableSet<Short>?",
            "MutableSet<Char>",
            "MutableSet<Long>",
            "MutableList<Long>",
        )
        val config = TestConfig("allowPrivateAndLocal" to true)
        AvoidMutableCollections(config).lintWithContext(env, code).map { it.entity.ktElement.text } shouldBe exposed
    }

    @Test
    fun `keeps analyzing when a written callback type has the wrong arity`() {
        val code = """
        typealias Items<T> = List<T>
        fun broken() = fun(): Items<MutableList<Int>, MutableSet<Int>> = TODO()
        fun valid() = fun(): Items<MutableList<Long>> = TODO()
        """.trimIndent()
        val config = TestConfig("allowPrivateAndLocal" to true)
        AvoidMutableCollections(config).lintWithContext(env, code, allowCompilationErrors = true).map {
            it.entity.location.source.line to it.entity.ktElement.text
        } shouldBe listOf(3 to "MutableList<Long>")
    }

    @Test
    fun `reports lambda signatures exposed through synchronized and lazy delegates`() {
        val code = """
        val lock = Any()
        fun handler() = synchronized(lock) { { items: MutableList<Int> -> items.size } }
        val lazyHandler by lazy { { items: MutableList<Int> -> items.size } }
        private val privateLazy by lazy { { items: MutableList<Int> -> items.size } }
        """
        val config = TestConfig("allowPrivateAndLocal" to true)
        val findings = AvoidMutableCollections(config).lintWithContext(env, code)
        val owners = findings.map { finding ->
            finding.entity.ktElement.parents.firstNotNullOfOrNull { parent ->
                (parent as? KtNamedFunction)?.name ?: (parent as? KtProperty)?.name
            }
        }
        owners shouldBe listOf("handler", "lazyHandler")
    }

    @Test
    @Disabled(NEEDS_FLOW_ANALYSIS)
    fun `reports lambda signatures exposed through calls and containers`() {
        val code = """
        fun handlers() = listOf({ items: MutableList<Int> -> items.size })
        fun pair() = 1 to { items: MutableList<Int> -> items.size }
        private fun hidden() = listOf({ items: MutableList<Int> -> items.size })
        fun counted() = listOf({ items: MutableList<Int> -> items.size }).size
        """
        val config = TestConfig("allowPrivateAndLocal" to true)
        val findings = AvoidMutableCollections(config).lintWithContext(env, code)
        val owners = findings.map { finding ->
            finding.entity.ktElement.parents.firstNotNullOfOrNull { parent ->
                (parent as? KtNamedFunction)?.name ?: (parent as? KtProperty)?.name
            }
        }
        owners shouldBe listOf("handlers", "pair")
    }

    @Test
    @Disabled(NEEDS_FLOW_ANALYSIS)
    fun `reports only mutable parameter slots that actually reach the public result`() {
        val code = """
        fun conditional(ready: Boolean) = if (ready) {
            listOf({ discarded: MutableList<Int> -> discarded.size });
            { returned: MutableList<Int> -> returned.size }
        } else null
        fun widened(flag: Boolean) = if (flag) {
            { left: MutableList<Int> -> 1 }
        } else {
            { right: MutableList<Int> -> "x" }
        }
        fun pair() = Pair({ kept: MutableList<Int> -> kept.size }, { erased: MutableList<Int> -> erased.size } as Any)
        fun map() = mapOf("x" to { mapped: MutableList<Int> -> mapped.size })
        fun qualifiedPair() = 1.to { qualified: MutableSet<Int> -> qualified.size }
        fun receiverPair() = ({ receiver: MutableList<Int> -> receiver.size }).to(1)
        fun mutable() = mutableListOf({ element: MutableList<Int> -> element.size })
        class HandlerBox<T>(val handler: T)
        val boxed = HandlerBox({ contained: MutableSet<Int> -> contained.size })
        private val values = listOf(mutableListOf(1))
        val counted = values.map { discardedTop: MutableList<Int> -> discardedTop.size }
        """
        val config = TestConfig("allowPrivateAndLocal" to true)
        val findings = AvoidMutableCollections(config).lintWithContext(env, code)
        val reported = findings.map { finding ->
            val element = finding.entity.ktElement
            (element.parent as? KtParameter)?.name ?: element.text
        }
        reported shouldBe listOf(
            "returned", "left", "right", "kept", "mapped", "qualified", "receiver", "element",
            "mutableListOf({ element: MutableList<Int> -> element.size })",
            "contained",
        )
    }

    @Test
    @Disabled(NEEDS_FLOW_ANALYSIS)
    fun `reports callbacks a public result exposes through calls the walk cannot follow`() {
        val code = """
        fun <T, R> memoize(function: (T) -> R): (T) -> R = function
        fun mapped() = listOf(1).map { { mapped: MutableList<Int> -> mapped.size } }
        val memo = memoize { memoized: MutableList<Int> -> memoized.size }
        fun firstOf() = listOf({ first: MutableList<Int> -> first.size }).first()
        fun plus() = listOf({ left: MutableList<Int> -> 1 }) + listOf({ right: MutableList<Int> -> 2 })
        fun built() = buildList { add({ built: MutableSet<Int> -> built.size }) }
        fun discarded() = run {
            listOf({ dropped: MutableList<Int> -> dropped.size });
            { kept: MutableList<Int> -> kept.size }
        }
        fun counted() = listOf({ counted: MutableList<Int> -> counted.size }).map { 1 }
        private fun hidden() = listOf(1).map { { hidden: MutableList<Int> -> hidden.size } }
        """
        val config = TestConfig("allowPrivateAndLocal" to true)
        val findings = AvoidMutableCollections(config).lintWithContext(env, code)
        findings.map { (it.entity.ktElement.parent as? KtParameter)?.name } shouldBe listOf(
            "mapped", "memoized", "first", "left", "right", "built", "kept",
        )
    }

    @Test
    @Disabled(NEEDS_FLOW_ANALYSIS)
    fun `reports exposed callback slots after forwarding and widening`() {
        val code = """
        fun factory() = ({ ignored: MutableList<Int> -> ignored.size }).let {
            { exposed: MutableList<Int> -> exposed.size }
        }
        val retained = ({ kept: MutableList<Int> -> kept.size }).also {
            listOf({ ignoredAction: MutableList<Int> -> ignoredAction.size })
        }
        val pair = 1.to(run {
            listOf({ ignoredPair: MutableList<Int> -> ignoredPair.size });
            { keptPair: MutableList<Int> -> keptPair.size }
        })
        val aliased = ({ forwarded: MutableList<Int> -> forwarded.size }).let { val same = it; same }
        val receiver = ({ forwardedReceiver: MutableList<Int> -> forwardedReceiver.size }).run { val same = this; same }

        fun <T> widen(f: (T) -> String): (T) -> CharSequence = f
        fun <T> boxedWiden(f: (T) -> String): List<(T) -> CharSequence> = listOf(f)
        fun <T, R> eraseResult(f: (T) -> R): (T) -> Any? = f
        val widened = widen { widened: MutableList<Int> -> widened.toString() }
        val nested = boxedWiden { nested: MutableList<Int> -> nested.toString() }
        val erased = eraseResult(fun (value: Int): MutableList<Int> = mutableListOf(value))
        """
        val config = TestConfig("allowPrivateAndLocal" to true)
        val findings = AvoidMutableCollections(config).lintWithContext(env, code)
        findings.map { (it.entity.ktElement.parent as? KtParameter)?.name } shouldBe
            listOf("exposed", "kept", "keptPair", "forwarded", "forwardedReceiver", "widened", "nested")
    }

    @Test
    @Disabled(NEEDS_FLOW_ANALYSIS)
    fun `reports callbacks a destructured let returns or an apply lambda stores on its receiver`() {
        val code = """
        class Registry<T>(var handler: T? = null) {
            fun register(callback: T) { handler = callback }
        }
        fun destructured() = ({ picked: MutableList<Int> -> picked.size } to 1).let { (callback, _) -> callback }
        fun ignored() = ({ dropped: MutableList<Int> -> dropped.size } to 1).let { 2 }
        fun registered() = Registry<(MutableList<Int>) -> Unit>().apply {
            register { handled: MutableList<Int> -> handled.clear() }
        }
        fun stored() = Registry<(MutableList<Int>) -> Unit>().also { receiver ->
            val registry = receiver
            val callback = { stored: MutableList<Int> -> stored.clear() }
            registry.handler = callback
        }
        fun unrelatedAlso() = ({ kept: MutableList<Int> -> kept.size }).also {
            println(it)
            listOf({ dropped: MutableList<Int> -> dropped.size })
        }
        fun unrelatedApply() = Registry<(MutableList<Int>) -> Int>().apply {
            println(this)
            listOf({ dropped: MutableList<Int> -> dropped.size })
        }
        fun skipped() = ({ dropped: MutableList<Int> -> dropped.size } to 1).let { (_, number) ->
            { selected: MutableList<Int> -> selected.size + number }
        }
        fun inspected() = Pair({ dropped: MutableList<Int> -> dropped.size }, 1).let { (callback, _) ->
            println(callback);
            { selected: MutableList<Int> -> selected.size }
        }
        """
        val config = TestConfig("allowPrivateAndLocal" to true)
        val findings = AvoidMutableCollections(config).lintWithContext(env, code)
        findings.map { (it.entity.ktElement.parent as? KtParameter)?.name } shouldBe
            listOf("picked", "handled", "stored", "kept", "selected", "selected")
    }

    @Test
    @Disabled(NEEDS_FLOW_ANALYSIS)
    fun `reports callbacks a scope block passes on through calls, aliases, and casts`() {
        val code = """
        class Registry<T>(var handler: T? = null) {
            fun register(callback: T) { handler = callback }
        }
        class Holder<T>(val registry: Registry<T>)
        fun listed() = ({ listed: MutableList<Int> -> listed.size } to 1).let { (callback, _) -> listOf(callback).first() }
        fun paired() = ({ paired: MutableList<Int> -> paired.size } to 1).let { (callback, _) -> (callback to 1).first }
        fun received() = ({ received: MutableList<Int> -> received.size } to 1).let { (callback, _) ->
            with(callback) { this }
        }
        fun returned() = ({ returned: MutableList<Int> -> returned.size } to 1).let { (callback, _) ->
            val registry = Registry<(MutableList<Int>) -> Int>()
            registry.register(callback)
            registry
        }
        fun iterated() = Registry<(MutableList<Int>) -> Unit>().apply {
            listOf({ iterated: MutableList<Int> -> iterated.clear() }).forEach { register(it) }
        }
        fun referenced() = Registry<(MutableList<Int>) -> Unit>().apply {
            listOf({ referenced: MutableList<Int> -> referenced.clear() }).forEach(::register)
        }
        fun forwarded() = Registry<(MutableList<Int>) -> Unit>().apply {
            val callback = { forwarded: MutableList<Int> -> forwarded.clear() }
            callback.let { register(it) }
        }
        fun cast() = Registry<(MutableList<Int>) -> Unit>().apply {
            (this as Registry<(MutableList<Int>) -> Unit>).handler = { cast: MutableList<Int> -> cast.clear() }
        }
        fun aliased() = Registry<(MutableList<Int>) -> Unit>().apply {
            var target: Registry<(MutableList<Int>) -> Unit>? = null
            target = this
            target?.handler = { aliased: MutableList<Int> -> aliased.clear() }
        }
        fun held() = Registry<(MutableList<Int>) -> Unit>().apply {
            val holder = Holder(this)
            holder.registry.handler = { held: MutableList<Int> -> held.clear() }
        }
        fun chained() = Registry<(MutableList<Int>) -> Unit>().also { r0 ->
            val r1 = r0
            val r2 = r1
            val r3 = r2
            val r4 = r3
            val r5 = r4
            val r6 = r5
            val r7 = r6
            val r8 = r7
            val r9 = r8
            r9.handler = { chained: MutableList<Int> -> chained.clear() }
        }
        fun separate() = Registry<(MutableList<Int>) -> Int>().apply {
            val self = this
            println(self)
            val other = listOf({ dropped: MutableList<Int> -> dropped.size })
            println(other)
        }
        fun unused() = ({ dropped: MutableList<Int> -> dropped.size } to 1).let { (callback, _) ->
            val registry = Registry<(MutableList<Int>) -> Int>()
            println(callback)
            registry
        }
        """
        val config = TestConfig("allowPrivateAndLocal" to true)
        val findings = AvoidMutableCollections(config).lintWithContext(env, code)
        findings.map { (it.entity.ktElement.parent as? KtParameter)?.name } shouldBe listOf(
            "listed", "paired", "received", "returned", "iterated", "referenced", "forwarded", "cast", "aliased",
            "held", "chained",
        )
    }

    @Test
    @Disabled(NEEDS_FLOW_ANALYSIS)
    fun `reports stores on the exposed receiver without confusing reads or other instances with stores`() {
        val code = """
        class Registry<T>(var handler: T? = null) {
            infix fun register(callback: T) { handler = callback }
        }
        class Holder<T>(val registry: Registry<T>)
        private val holder = Holder(Registry<(MutableList<Int>) -> Int>())
        private val freshRegistry: Registry<(MutableList<Int>) -> Int> get() = Registry()
        fun qualified() = holder.registry.also {
            holder.registry.handler = { qualified: MutableList<Int> -> qualified.size }
        }
        fun customGetter() = freshRegistry.also {
            freshRegistry.handler = { discarded: MutableList<Int> -> discarded.size }
        }
        fun infixStore() = Registry<(MutableList<Int>) -> Int>().also {
            it register { infixStore: MutableList<Int> -> infixStore.size }
        }
        fun <T> T.installInto(registry: Registry<T>) {
            registry.handler = this
        }
        fun extensionStore() = Registry<(MutableList<Int>) -> Int>().apply {
            ({ extensionStore: MutableList<Int> -> extensionStore.size }).installInto(this)
        }
        fun runAlias() = Registry<(MutableList<Int>) -> Int>().apply {
            val target = run { this }
            target.handler = { runAlias: MutableList<Int> -> runAlias.size }
        }
        fun letAlias() = Registry<(MutableList<Int>) -> Int>().also { receiver ->
            val target = receiver.let { it }
            target.handler = { letAlias: MutableList<Int> -> letAlias.size }
        }
        fun nested() = Registry<(MutableList<Int>) -> Int>().apply outer@ {
            val scratch = Registry<(MutableList<Int>) -> Int>().apply {
                val callback = { outerStore: MutableList<Int> -> outerStore.size }
                println(this to callback)
                this@outer.handler = callback
            }
            println(scratch)
        }
        fun storedOnBoth() = Registry<(MutableList<Int>) -> Int>().apply outer@ {
            val scratch = Registry<(MutableList<Int>) -> Int>().apply {
                var callback = { bothStores: MutableList<Int> -> bothStores.size }
                handler = callback
                this@outer.handler = callback
            }
            println(scratch)
        }
        fun logged() = Registry<(MutableList<Int>) -> Int>().apply {
            println(this to { discarded: MutableList<Int> -> discarded.size })
        }
        fun distinctReceiver() = Registry<(MutableList<Int>) -> Int>().apply {
            val local = Registry<(MutableList<Int>) -> Int>()
            local.handler = { discarded: MutableList<Int> -> discarded.size }
            println(handler)
        }
        fun sharedRead(id: Int) = Registry<(MutableList<Int>) -> Int>().apply {
            println(id to { discarded: MutableList<Int> -> discarded.size })
            println(this to id)
        }
        """
        val config = TestConfig("allowPrivateAndLocal" to true)
        val findings = AvoidMutableCollections(config).lintWithContext(env, code)
        findings.map { (it.entity.ktElement.parent as? KtParameter)?.name } shouldBe
            listOf("qualified", "infixStore", "extensionStore", "runAlias", "letAlias", "outerStore", "bothStores")
    }

    @Test
    @Disabled(NEEDS_FLOW_ANALYSIS)
    fun `tracks results and stores in destructured let independently of reads`() {
        val code = """
        class Registry<T>(var handler: T? = null)
        fun onlyCondition() = ({ discarded: MutableList<Int> -> discarded.size } to 1).let { (callback, _) ->
            if (callback.toString().isEmpty()) {
                { left: MutableList<Int> -> left.size }
            } else {
                { right: MutableList<Int> -> right.size }
            }
        }
        fun onlyFinally() = ({ discarded: MutableList<Int> -> discarded.size } to 1).let { (callback, _) ->
            try {
                { kept: MutableList<Int> -> kept.size }
            } finally {
                println(callback)
            }
        }
        fun sharedRead() = ({ discarded: MutableList<Int> -> discarded.size } to 1).let { (callback, id) ->
            println(callback to id)
            return@let { keptId: MutableList<Int> -> keptId.size + id }
        }
        fun storeInFinally() = ({ stored: MutableList<Int> -> stored.size } to 1).let { (callback, _) ->
            val registry = Registry<(MutableList<Int>) -> Int>()
            try {
                return@let registry
            } finally {
                registry.handler = callback
            }
        }
        fun <T> T.forward(): T = this
        fun forward() = ({ forwarded: MutableList<Int> -> forwarded.size } to 1).let { (callback, _) ->
            callback.forward()
        }
        """
        val config = TestConfig("allowPrivateAndLocal" to true)
        val findings = AvoidMutableCollections(config).lintWithContext(env, code)
        findings.map { (it.entity.ktElement.parent as? KtParameter)?.name } shouldBe
            listOf("left", "right", "kept", "keptId", "stored", "forwarded")
    }

    @Test
    @Disabled(NEEDS_FLOW_ANALYSIS)
    fun `checks scope blocks that invoke function values`() {
        val code = """
        class Registry<T>(var handler: T? = null)
        class Widget(val onClick: (Int) -> Unit)
        fun invokedApply(w: Widget) = Registry<(MutableList<Int>) -> Unit>().apply {
            val log = { n: Int -> println(n) }
            log(1)
            w.onClick(2)
            handler = { invokedApply: MutableList<Int> -> invokedApply.clear() }
        }
        fun invokedAlso(w: Widget) = Registry<(MutableList<Int>) -> Unit>().also {
            it.handler = { invokedAlso: MutableList<Int> -> invokedAlso.clear() }
            w.onClick(1)
        }
        fun invokedLet(w: Widget) = ({ invokedLet: MutableList<Int> -> invokedLet.size } to 1).let { (callback, _) ->
            w.onClick(1)
            callback
        }
        fun invokedDiscarded(w: Widget) = ({ dropped: MutableList<Int> -> dropped.size } to 1).let { (callback, n) ->
            val log = { number: Int -> println(number) }
            log(n)
            w.onClick(n)
            println(callback)
            Registry<(MutableList<Int>) -> Int>()
        }
        """
        val config = TestConfig("allowPrivateAndLocal" to true)
        val findings = AvoidMutableCollections(config).lintWithContext(env, code)
        findings.map { (it.entity.ktElement.parent as? KtParameter)?.name } shouldBe
            listOf("invokedApply", "invokedAlso", "invokedLet")
    }

    @Test
    @Disabled(NEEDS_FLOW_ANALYSIS)
    fun `reports callbacks a scope block stores from nested code, references, indexes, and objects`() {
        val code = """
        class Registry<T>(var handler: T? = null) {
            fun register(callback: T) { handler = callback }
        }
        fun repeated() = Registry<(MutableList<Int>) -> Unit>().apply {
            repeat(1) { handler = { repeated: MutableList<Int> -> repeated.clear() } }
        }
        fun caught() = Registry<(MutableList<Int>) -> Unit>().apply {
            val callback = { caught: MutableList<Int> -> caught.clear() }
            runCatching { register(callback) }
        }
        fun installed() = Registry<(MutableList<Int>) -> Unit>().apply {
            val callback = { installed: MutableList<Int> -> installed.clear() }
            fun install() { handler = callback }
            install()
        }
        fun referenced() = Registry<(MutableList<Int>) -> Unit>().apply {
            val callback = { referenced: MutableList<Int> -> referenced.clear() }
            handler = callback::invoke
        }
        fun indexed() = ({ indexed: MutableList<Int> -> indexed.size } to 1).let { (callback, _) ->
            arrayOf(callback)[0]
        }
        fun captured() = Registry<(MutableList<Int>) -> Unit>().apply {
            val callback = { captured: MutableList<Int> -> captured.clear() }
            handler = object : (MutableList<Int>) -> Unit {
                override fun invoke(items: MutableList<Int>) = callback(items)
            }
        }
        fun letReference() = Registry<(MutableList<Int>) -> Unit>().apply {
            val callback = { letReference: MutableList<Int> -> letReference.clear() }
            callback.let(::register)
        }
        fun alsoReference() = Registry<(MutableList<Int>) -> Unit>().apply {
            val callback = { alsoReference: MutableList<Int> -> alsoReference.clear() }
            callback.also(::register)
        }
        fun elsewhere() = Registry<(MutableList<Int>) -> Unit>().apply {
            val callback = { dropped: MutableList<Int> -> dropped.clear() }
            val local = Registry<(MutableList<Int>) -> Unit>()
            local.handler = callback::invoke
            println(arrayOf(callback)[0])
            repeat(1) { local.register(callback) }
            callback.let(local::register)
        }
        """
        val config = TestConfig("allowPrivateAndLocal" to true)
        val findings = AvoidMutableCollections(config).lintWithContext(env, code)
        findings.map { (it.entity.ktElement.parent as? KtParameter)?.name } shouldBe listOf(
            "repeated", "caught", "installed", "referenced", "indexed", "captured", "letReference", "alsoReference",
        )
    }

    @Test
    @Disabled(NEEDS_FLOW_ANALYSIS)
    fun `reports callbacks stored through outer aliases, object qualifiers, and container mutators`() {
        val code = """
        class Registry<T>(var handler: T? = null)
        class Hub<T> {
            @Suppress("AvoidMutableCollections")
            val handlers = mutableMapOf<String, T>()

            @Suppress("AvoidMutableCollections")
            val queue = ArrayDeque<T>()
        }
        object Store {
            @Suppress("AvoidMutableCollections")
            val registry = Registry<(MutableList<Int>) -> Unit>()
        }
        fun aliased() = run {
            val r = Registry<(MutableList<Int>) -> Unit>()
            val alias = r
            r.also { alias.handler = { aliased: MutableList<Int> -> aliased.clear() } }
        }
        fun reversed() = run {
            val r = Registry<(MutableList<Int>) -> Unit>()
            val alias = r
            alias.also { r.handler = { reversed: MutableList<Int> -> reversed.clear() } }
        }
        fun objectQualified() = Store.registry.also {
            Store.registry.handler = { objectQualified: MutableList<Int> -> objectQualified.clear() }
        }
        fun gotOrPut() = Hub<(MutableList<Int>) -> Unit>().apply {
            val callback = { gotOrPut: MutableList<Int> -> gotOrPut.clear() }
            handlers.getOrPut("k") { callback }
        }
        fun plusAssigned() = Hub<(MutableList<Int>) -> Unit>().apply {
            handlers.plusAssign("k" to { plusAssigned: MutableList<Int> -> plusAssigned.clear() })
        }
        fun queued() = Hub<(MutableList<Int>) -> Unit>().apply {
            queue.addLast { queued: MutableList<Int> -> queued.clear() }
        }
        fun addedAll() = Hub<(MutableList<Int>) -> Unit>().apply {
            queue.addAll(arrayOf({ addedAll: MutableList<Int> -> addedAll.clear() }))
        }
        fun elsewhere() = Hub<(MutableList<Int>) -> Unit>().apply {
            val callback = { dropped: MutableList<Int> -> dropped.clear() }
            Hub<(MutableList<Int>) -> Unit>().handlers.getOrPut("k") { callback }
            Registry<(MutableList<Int>) -> Unit>().handler = callback
        }
        """
        val config = TestConfig("allowPrivateAndLocal" to true)
        val findings = AvoidMutableCollections(config).lintWithContext(env, code)
        findings.map { (it.entity.ktElement.parent as? KtParameter)?.name } shouldBe listOf(
            "aliased", "reversed", "objectQualified", "gotOrPut", "plusAssigned", "queued", "addedAll",
        )
    }

    @Test
    @Disabled(NEEDS_FLOW_ANALYSIS)
    fun `reports a callback local that a later scope block stores on the result`() {
        val code = """
        class Registry<T>(var handler: T? = null)
        fun outsideInferred() = run {
            val callback = { outsideInferred: MutableList<Int> -> outsideInferred.clear() }
            Registry<(MutableList<Int>) -> Unit>().apply { handler = callback }
        }
        val outsideProperty = run {
            val callback = { outsideProperty: MutableList<Int> -> outsideProperty.clear() }
            Registry<(MutableList<Int>) -> Unit>().also { it.handler = callback }
        }
        fun outsideDiscarded() = run {
            val callback = { dropped: MutableList<Int> -> dropped.clear() }
            Registry<(MutableList<Int>) -> Unit>().apply { println(callback) }
        }
        """
        val config = TestConfig("allowPrivateAndLocal" to true)
        val findings = AvoidMutableCollections(config).lintWithContext(env, code)
        findings.map { (it.entity.ktElement.parent as? KtParameter)?.name } shouldBe
            listOf("outsideInferred", "outsideProperty")
    }

    @Test
    @Disabled(NEEDS_FLOW_ANALYSIS)
    fun `does not treat an elvis fallback or a store on a reassigned receiver as a store on the result`() {
        val code = """
        class Registry<T>(var handler: T? = null)
        fun fallback() = Registry<(MutableList<Int>) -> Unit>().apply {
            val callback = { fallback: MutableList<Int> -> fallback.clear() }
            val chosen = handler ?: callback
            println(chosen)
        }
        fun fallbackStored() = Registry<(MutableList<Int>) -> Unit>().apply {
            val callback = { fallbackStored: MutableList<Int> -> fallbackStored.clear() }
            handler = handler ?: callback
        }
        fun reassigned() = run {
            var r = Registry<(MutableList<Int>) -> Unit>()
            r.also {
                r = Registry()
                r.handler = { reassigned: MutableList<Int> -> reassigned.clear() }
            }
        }
        fun kept() = run {
            var r = Registry<(MutableList<Int>) -> Unit>()
            r.also { it.handler = { kept: MutableList<Int> -> kept.clear() } }
        }
        """
        val config = TestConfig("allowPrivateAndLocal" to true)
        val findings = AvoidMutableCollections(config).lintWithContext(env, code)
        findings.map { (it.entity.ktElement.parent as? KtParameter)?.name } shouldBe
            listOf("fallbackStored", "kept")
    }

    @Test
    @Disabled(NEEDS_FLOW_ANALYSIS)
    fun `checks callback alias chains within the file visit budget`() {
        val aliases = (1..4800).joinToString("\n") { level -> "val c$level = c${level - 1}" }
        val rule = AvoidMutableCollections(TestConfig("allowPrivateAndLocal" to true))
        val findings = assertTimeoutPreemptively(Duration.ofSeconds(10)) {
            rule.lintWithContext(env, """
            fun callback() = ({ kept: MutableList<Int> -> kept.size } to 1).let { (callback, _) ->
                val c0 = callback
                $aliases
                c0
            }
            """.trimIndent(),)
        }
        findings.map { (it.entity.ktElement.parent as? KtParameter)?.name } shouldBe listOf("kept")
    }

    @Test
    fun `allows locals in init blocks and accessor bodies but reports exposed getters`() {
        val code = """
        class Container {
            init {
                val temporary = mutableListOf(1)
                class Local {
                    val items = mutableListOf(2)
                    fun member() = mutableListOf(3)
                }
            }
            val size: Int
                get() {
                    val temporary = mutableListOf(4)
                    return temporary.size
                }
            val exposed get() = mutableListOf(5)
            val counted get() = mutableListOf(6).size
        }
        """
        val config = TestConfig("allowPrivateAndLocal" to true)
        val findings = AvoidMutableCollections(config).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf("mutableListOf(5)")
    }

    @Test
    fun `uses the getter type to cover a backing initializer`() {
        val code = """
        val values = mutableListOf(mutableListOf(1).size)
            get(): MutableList<Int> = field
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf("mutableListOf(1)", "MutableList<Int>")
    }

    @Test
    fun `reports uses that only flow analysis could cover again`() {
        // 2.0 has no flow analysis: a smart cast or a generic read reaching a reported collection is reported again,
        // while a sharing call on a variable whose declared type was reported is not.
        val code = """
        class Box<T>(val value: T)
        fun shared(items: MutableList<Int>) {
            items.also { it.clear() }
        }
        fun smartCast(items: List<Int>) {
            if (items is MutableList<Int>) items.also { it.clear() }
        }
        fun genericRead() {
            val box = Box(mutableListOf(1))
            box.value.also { it.clear() }
        }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "MutableList<Int>",
            "MutableList<Int>",
            "also { it.clear() }",
            "mutableListOf(1)",
            "also { it.clear() }",
        )
    }

    @Test
    fun `terminates on F-bounded recursive callback types without overflowing the stack`() {
        val code = """
        interface B<out T>
        interface A<out T> : B<B<A<T>>>
        abstract class Loop<U : Loop<U>> : B<B<U>>

        @Suppress("UNCHECKED_CAST")
        fun bounded() = ({ x: B<B<B<A<MutableList<Int>>>>> -> x.hashCode() }) as ((Loop<*>) -> Int)
        fun exposed() = { items: MutableSet<Int> -> items.size }
        """
        val config = TestConfig("allowPrivateAndLocal" to true)
        val findings = AvoidMutableCollections(config).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf("MutableSet<Int>")
    }

    @Test
    fun `resolves function-type context parameters without shifting indices`() {
        val code = """
        fun contextFirst() = context(cb: context(MutableList<Int>) (String) -> Unit) fun() {}
        fun contextSecond() = context(cb: context(String) (MutableList<Long>) -> Unit) fun() {}
        fun exposedFn() = { cb: context(String) (MutableSet<Short>) -> Unit -> cb.hashCode() }
        """
        val strict = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        strict.map { it.entity.ktElement.text } shouldBe listOf(
            "MutableList<Int>",
            "MutableList<Long>",
            "MutableSet<Short>",
        )
        val permissive = AvoidMutableCollections(TestConfig("allowPrivateAndLocal" to true))
            .lintWithContext(env, code)
        permissive.map { it.entity.ktElement.text } shouldBe listOf(
            "MutableList<Int>",
            "MutableList<Long>",
            "MutableSet<Short>",
        )
    }

    @Test
    fun `does not mutually suppress unreported receivers or scope-forwarded values`() {
        // Java singletonList is used to exercise platform-type receivers; CI checks this on Ubuntu and Windows.
        val code = """
        class Box<T>(val value: T)
        fun platformViews() {
            val javaList = java.util.Collections.singletonList(1)
            javaList.run { asReversed() }.clear()
            with(javaList) { asReversed() }.clear()
            with(javaList) { this.asReversed().clear() }
        }
        fun genericAndSmartCast(items: List<Int>) {
            val box = buildList { add(Box(mutableListOf(1))) }.single()
            box.value.run { subList(0, 1) }.size
            box.value.run { this }.size
            box.value.let { it }.size
            with(box.value) { this }.size
            listOf(1).fold(box.value) { acc, _ -> acc }.size
            if (items is MutableList<Int>) {
                items.let { it.clear(); it }.size
                items.run { clear(); this }.size
            }
        }
        fun List<Int>.smartCastExtension() {
            if (this is MutableList<Int>) subList(0, 1).clear()
        }
        fun MutableList<Int>?.smartCastNullableReceiver() {
            if (this != null) subList(0, 1).clear()
        }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "asReversed()",
            "asReversed()",
            "asReversed()",
            "val box = buildList { add(Box(mutableListOf(1))) }.single()",
            "subList(0, 1)",
            "run { this }",
            "let { it }",
            "with(box.value) { this }",
            "fold(box.value) { acc, _ -> acc }",
            "MutableList<Int>",
            "let { it.clear(); it }",
            "run { clear(); this }",
            "MutableList<Int>",
            "subList(0, 1)",
            "MutableList<Int>?",
        )
    }

    @Test
    fun `requires every non-Nothing branch to be covered before suppressing a call`() {
        val code = """
        private val hidden = mutableListOf(1)
        val visible = mutableListOf(2)
        val leakedIf = run { if (true) visible else hidden }.size
        val leakedLet = visible.let { if (true) it else mutableListOf(3) }.size
        val leakedIfEmpty = visible.ifEmpty { mutableListOf(4) }.size
        val throwingBranch = (if (true) visible else error("boom")).also { it.clear() }.size
        """
        val config = TestConfig("allowPrivateAndLocal" to true)
        val findings = AvoidMutableCollections(config).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "mutableListOf(2)",
            "run { if (true) visible else hidden }",
            "let { if (true) it else mutableListOf(3) }",
            "ifEmpty { mutableListOf(4) }",
        )
    }

    @Test
    fun `follows scope-forwarded values to where they are written in allowPrivateAndLocal mode`() {
        // The lambda bodies are local scopes, so coverage must come from the receiver outside them.
        val code = """
        private val hidden = mutableListOf(1)
        val visible = mutableListOf(2)
        val viaLet = visible.let { it }.size
        val viaRun = visible.run { this }.size
        val viaWith = with(visible) { this }.size
        val viaFold = listOf(1).fold(visible) { acc, _ -> acc }.size
        val hiddenLet = hidden.let { it }.size
        val hiddenRun = hidden.run { this }.size
        val hiddenWith = with(hidden) { this }.size
        val hiddenFold = listOf(1).fold(hidden) { acc, _ -> acc }.size
        """.trimIndent()
        val config = TestConfig("allowPrivateAndLocal" to true)
        val findings = AvoidMutableCollections(config).lintWithContext(env, code)
        findings.map { it.entity.location.source.line to it.entity.ktElement.text } shouldBe listOf(
            2 to "mutableListOf(2)",
            7 to "let { it }",
            8 to "run { this }",
            9 to "with(hidden) { this }",
            10 to "fold(hidden) { acc, _ -> acc }",
        )
    }

    @Test
    fun `uses the reported declaration through nested and adapted scope callbacks`() {
        val code = """
        private val hidden = mutableListOf(1)
        val visible = mutableListOf(2)
        val typed: MutableList<Int> = mutableListOf(3)
        val viaNested = run { visible.let { it } }.size
        val viaTyped = run { typed.let { it } }.size
        val viaLet = visible.let(fun MutableList<Int>.() = this).size
        val viaRun = visible.run(fun(items: MutableList<Int>) = items).size
        val viaWith = with(visible, fun(items: MutableList<Int>) = items).size
        val hiddenNested = run { hidden.let { it } }.size
        val hiddenLet = hidden.let(fun MutableList<Int>.() = this).size
        val hiddenRun = hidden.run(fun(items: MutableList<Int>) = items).size
        val hiddenWith = with(hidden, fun(items: MutableList<Int>) = items).size
        """.trimIndent()
        val config = TestConfig("allowPrivateAndLocal" to true)
        val findings = AvoidMutableCollections(config).lintWithContext(env, code)
        findings.map { it.entity.location.source.line to it.entity.ktElement.text } shouldBe listOf(
            2 to "mutableListOf(2)",
            3 to "MutableList<Int>",
            9 to "run { hidden.let { it } }",
            10 to "let(fun MutableList<Int>.() = this)",
            11 to "run(fun(items: MutableList<Int>) = items)",
            12 to "with(hidden, fun(items: MutableList<Int>) = items)",
        )
    }

    @Test
    fun `requires a reportable class supertype to cover its receiver`() {
        val code = """
        open class Source {
            val viaLet = let { if (it is MutableList<*>) it else null }?.size
            val viaRun = run { this as? MutableList<*> }?.size
            val viaWith = with(this) { this as? MutableList<*> }?.size
        }
        class Bag : MutableList<Int> by mutableListOf(1) {
            val viaLet = let { it }.size
            val viaRun = run { subList(0, 1) }.size
        }
        """.trimIndent()
        val config = TestConfig("allowPrivateAndLocal" to true)
        val findings = AvoidMutableCollections(config).lintWithContext(env, code)
        findings.map { it.entity.location.source.line to it.entity.ktElement.text } shouldBe listOf(
            2 to "let { if (it is MutableList<*>) it else null }",
            3 to "run { this as? MutableList<*> }",
            4 to "with(this) { this as? MutableList<*> }",
            6 to "MutableList<Int>",
        )
    }

    @Test
    fun `requires coverage for results returned without invoking the callback`() {
        val code = """
        private val hidden = mutableListOf(1)
        val visible = mutableListOf(2)
        val viaFold = visible.let { covered -> emptyList<Int>().fold(initial = hidden) { _, _ -> covered } }.size
        val viaRight = visible.let { covered -> emptyList<Int>().foldRight(hidden) { _, _ -> covered } }.size
        val viaLookup = visible.let { covered -> mapOf(1 to hidden).getOrElse(1) { covered } }.size
        val viaReduce = visible.let { covered -> listOf(hidden).reduce { _, _ -> covered } }.size
        val coveredFold = visible.let { covered -> emptyList<Int>().fold(visible) { _, _ -> covered } }.size
        val nonEmptyFold = visible.let { covered -> listOf(1).fold(hidden) { _, _ -> covered } }.size
        val coveredReduce = visible.let { covered -> listOf(visible).reduce { _, _ -> covered } }.size
        """.trimIndent()
        val config = TestConfig("allowPrivateAndLocal" to true)
        val findings = AvoidMutableCollections(config).lintWithContext(env, code)
        findings.map { it.entity.location.source.line to it.entity.ktElement.text } shouldBe listOf(
            2 to "mutableListOf(2)",
            3 to "let { covered -> emptyList<Int>().fold(initial = hidden) { _, _ -> covered } }",
            4 to "let { covered -> emptyList<Int>().foldRight(hidden) { _, _ -> covered } }",
            5 to "let { covered -> mapOf(1 to hidden).getOrElse(1) { covered } }",
            6 to "let { covered -> listOf(hidden).reduce { _, _ -> covered } }",
        )
    }

    @Test
    fun `counts an explicitly typed scope parameter as reported even when its origin is not`() {
        val code = """
        fun typed(items: List<Int>, init: List<Int>) {
            if (items is MutableList<Int>) {
                items.let { y: MutableList<Int> -> y }.size
                items.let { y: MutableList<Int> -> y.subList(0, 1) }.size
                items.let(fun(y: MutableList<Int>) = y).size
                items.run(fun MutableList<Int>.() = this).size
                items.run(fun MutableList<Int>.() = subList(0, 1)).size
                items.let { y -> y }.size
                items.let { it }.size
            }
            if (init is MutableList<Int>) {
                listOf(1).fold(init) { acc: MutableList<Int>, _ -> acc }.size
                listOf(1).fold(init) { acc, _ -> acc }.size
            }
        }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "MutableList<Int>",
            "MutableList<Int>",
            "MutableList<Int>",
            "MutableList<Int>",
            "MutableList<Int>",
            "MutableList<Int>",
            "let { y -> y }",
            "let { it }",
            "MutableList<Int>",
            "MutableList<Int>",
            "fold(init) { acc, _ -> acc }",
        )
    }

    @Test
    fun `follows same-classifier stars, nested stars, bounded type parameters, and preserves platform bounds`() {
        // Platform flexibility in narrowed callbacks is the subject of `platformBound`; CI checks Ubuntu and Windows.
        val code = """
        interface Out<out T> { fun value(): T }
        @Suppress("AvoidMutableCollections")
        class Bounded<T : MutableList<Int>>(val items: T)
        @Suppress("AvoidMutableCollections")
        abstract class NestedStar<A : List<MutableSet<Int>>, U : List<A>> : Out<U>
        fun <T : List<MutableSet<Long>>> boundedParam(flag: Boolean) = if (flag) {
            { items: List<MutableSet<Long>> -> items.size }
        } else {
            { items: T -> items.size }
        }
        class Right<U>(val v: U) : Out<U> {
            override fun value(): U = v
        }
        fun makePlatform() = Right(java.util.Collections.singletonList(1))
        fun <T> consumer(v: T): (T) -> Int = { it.hashCode() }

        fun starSameClass(flag: Boolean) = if (flag) {
            fun(): Bounded<MutableList<Int>> = TODO()
        } else {
            fun(): Bounded<*> = TODO()
        }
        fun nestedStar(flag: Boolean) = if (flag) {
            { items: Out<List<List<MutableSet<Int>>>> -> items.value().size }
        } else {
            { items: NestedStar<*, *> -> items.value().size }
        }
        fun platformBound(flag: Boolean) = if (flag) {
            { items: Out<MutableList<Short>> -> items.hashCode() }
        } else {
            consumer(makePlatform())
        }
        """.trimIndent()
        val config = TestConfig("allowPrivateAndLocal" to true)
        val findings = AvoidMutableCollections(config).lintWithContext(env, code)
        findings.map { it.entity.location.source.line to it.entity.ktElement.text } shouldBe listOf(
            6 to "MutableSet<Long>",
            7 to "MutableSet<Long>",
            18 to "MutableList<Int>",
            20 to "Bounded<*>",
            23 to "MutableSet<Int>",
            25 to "NestedStar<*, *>",
        )
    }

    @Test
    fun `reports definitely mutable arguments inside flexible Java container returns without flagging platform lists`() {
        val code = """
        fun flexMutable() = java.util.Collections.singletonList(mutableListOf(1))
        fun flexNested() = listOf(java.util.Optional.of(mutableListOf(2)))
        fun flexOptional() = java.util.Optional.of(mutableListOf(3))
        fun flexReadOnly() = java.util.Collections.singletonList(1)
        fun flexNestedReadOnly() = java.util.Collections.singletonList(java.util.Collections.singletonList(1))
        """.trimIndent()
        val allowLocal = AvoidMutableCollections(TestConfig("allowPrivateAndLocal" to true)).lintWithContext(env, code)
        allowLocal.map {
            it.entity.location.source.line to ((it.entity.ktElement as? KtNamedFunction)?.name ?: it.entity.ktElement.text)
        } shouldBe listOf(
            1 to "flexMutable",
            2 to "flexNested",
            3 to "flexOptional",
        )
        val defaultMode = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        defaultMode.map { it.entity.location.source.line to it.entity.ktElement.text } shouldBe listOf(
            1 to "mutableListOf(1)",
            2 to "mutableListOf(2)",
            3 to "mutableListOf(3)",
        )
    }

    @Test
    fun `reports public properties in private constructors and exposed untyped function returns`() {
        val code = """
        class PublicPropInPrivateCtor private constructor(
            val exposed: MutableList<Int>,
            private val hidden: MutableSet<Int>,
            ignoredParam: MutableMap<Int, Int>,
        )
        private val secret = mutableListOf(1)
        val lambdaProp = { mutableListOf(2) }
        fun lambdaFun() = { secret }
        fun anonFun() = fun() = mutableListOf(3)
        fun widenedLambda(flag: Boolean) = if (flag) { { mutableListOf(4) } } else { { listOf(4) } }
        private val hiddenLambda = { mutableListOf(5) }
        """
        val config = TestConfig("allowPrivateAndLocal" to true)
        val findings = AvoidMutableCollections(config).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "MutableList<Int>",
            "{ mutableListOf(2) }",
            "{ secret }",
            "fun() = mutableListOf(3)",
        )
    }

    @Test
    fun `reports builder non-lambda args, definitely-mutable Java returns, and deduplicates with, anon fns, and delegation`() {
        // Java platform return types are the subject of `definitelyMutableJava`; CI checks Ubuntu and Windows.
        val code = """
        val built = buildList(capacity = mutableListOf(1).size) { add(1) }
        fun definitelyMutableJava(e: java.util.Enumeration<String>) {
            val copied = java.util.Collections.list(e)
            val keys = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
            val readOnly = java.util.Collections.singletonList(1)
        }
        val withReceiver = with(mutableListOf(2)) { add(3); this }
        val anonRun = run(fun() = mutableListOf(4))
        class Delegated : MutableList<Int> by mutableListOf(5)
        abstract class SubList : java.util.ArrayList<Int>() {
            fun slice() = super.subList(0, 1).size
        }
        fun <T> intersection(value: T) where T : CharSequence, T : MutableList<Int> {
            value.also { it.clear() }
        }
        """
        val strict = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        strict.map { it.entity.ktElement.text } shouldBe listOf(
            "mutableListOf(1)",
            "java.util.Collections.list(e)",
            "java.util.concurrent.ConcurrentHashMap.newKeySet<String>()",
            "with(mutableListOf(2)) { add(3); this }",
            "run(fun() = mutableListOf(4))",
            "MutableList<Int>",
            "java.util.ArrayList<Int>",
            "T",
            "MutableList<Int>",
        )

        val anonExposed = """
        val exposedAnon = run(fun() = { items: MutableList<Int> -> items.size })
        """
        val permissive = AvoidMutableCollections(TestConfig("allowPrivateAndLocal" to true))
            .lintWithContext(env, anonExposed)
        permissive.map { it.entity.ktElement.text } shouldBe listOf("MutableList<Int>")
    }
}
