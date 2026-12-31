package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.test.junit.KotlinCoreEnvironmentTest
import dev.detekt.test.TestConfig
import dev.detekt.test.lintWithContext
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import dev.detekt.test.utils.KotlinEnvironmentContainer
import org.junit.jupiter.api.Test

@KotlinCoreEnvironmentTest
internal class AvoidFirstOrLastOnListTest(private val env: KotlinEnvironmentContainer) {
    @Test
    fun `reports first() call on list`() {
        val code = """
        fun names(): List<String> = listOf("hi")
        val shouldError = names().first()
        val testTypeImplementingList = mutableListOf("hi")
        val shouldErrorAgain = testTypeImplementingList.first()
        val shouldNotError = testTypeImplementingList.firstOrNull()
        """
        val findings = AvoidFirstOrLastOnList(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 2
    }

    @Test
    fun `reports first() call on nullable list`() {
        val code = """
        fun hello(): Unit {
            var shouldError: List<String?>? = null
            shouldError = listOf("hi")
            val emitHere = shouldError.first()
        }
        """
        val findings = AvoidFirstOrLastOnList(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 1
    }

    @Test
    fun `reports last() call on list`() {
        val code = """
        fun names(): List<String> = listOf("hi")
        val shouldError = names().last()
        val testTypeImplementingList = mutableListOf("hi")
        val shouldErrorAgain = testTypeImplementingList.last()
        val shouldNotError = testTypeImplementingList.lastOrNull()
        """
        val findings = AvoidFirstOrLastOnList(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 2
    }

    @Test
    fun `reports first() call on kotlinx immutable list`() {
        val code = """
        import kotlinx.collections.immutable.ImmutableList
        fun testing(things: ImmutableList<String>?) {
            things?.let {
                val shouldError = things.first()
                val shouldNotError = things.firstOrNull()
            }
        }
        """
        val findings = AvoidFirstOrLastOnList(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 1
    }

    @Test
    fun `reports first() call on inner list`() {
        val code = """
        data class ContainsList(
            val myRange: List<Int>,
        )
        fun callee(s: String) {
            println(s)
        }
        fun doStuff() {
            val myList = ContainsList(listOf(1, 2, 3))
            callee(
                s = if (myList.myRange.first() < 1 || myList.myRange.last() > 10) {
                    "hi"
                } else {
                    "bye"
                }
            )
        }
        """
        val findings = AvoidFirstOrLastOnList(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 2
    }

    @Test
    fun `reports first() call on delegate arg`() {
        val code = """
        val lazyValue: String by lazy {
            var shouldError: List<String?>? = null
            shouldError = listOf("hi")
            shouldError.first()
        }
        """
        val findings = AvoidFirstOrLastOnList(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 1
    }

    @Test
    fun `reports safe call of first() on nullable list`() {
        val code = """
        fun testing(things: List<String>?): String? = things?.first()
        """
        val findings = AvoidFirstOrLastOnList(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 1
    }

    @Test
    fun `reports first() with predicate and suggests firstOrNull with predicate`() {
        val code = """
        val shouldError = listOf(1, 2, 3).first { it > 1 }
        """
        val findings = AvoidFirstOrLastOnList(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 1
        findings[0].message shouldContain "firstOrNull { ... }"
    }

    @Test
    fun `reports callable reference to first on list`() {
        val code = """
        val things = listOf("hi")
        val shouldError: () -> String = things::first
        """
        val findings = AvoidFirstOrLastOnList(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 1
    }

    @Test
    fun `reports single() and elementAt() calls on list`() {
        val code = """
        val shouldError = listOf("hi").single()
        val shouldErrorAgain = listOf("hi").elementAt(4)
        val shouldNotError = listOf("hi").singleOrNull()
        val shouldNotErrorAgain = listOf("hi").elementAtOrNull(4)
        """
        val findings = AvoidFirstOrLastOnList(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 2
    }

    @Test
    fun `reports reduce() call on list`() {
        val code = """
        fun numbers(): List<Int> = listOf(1, 2, 3)
        val shouldError = numbers().reduce { acc, i -> acc + i }
        val shouldNotError = numbers().reduceOrNull { acc, i -> acc + i }
        """
        val findings = AvoidFirstOrLastOnList(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 1
    }

    @Test
    fun `reports first() call on array and sequence`() {
        val code = """
        fun probe(array: Array<String>, sequence: Sequence<String>, ints: IntArray) {
            val shouldError = array.first()
            val shouldErrorAgain = sequence.first()
            val shouldErrorEvenMore = ints.first()
        }
        """
        val findings = AvoidFirstOrLastOnList(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 3
    }

    @Test
    fun `reports first() call on chained expression`() {
        val code = """
        fun makeList(): List<String> = listOf("hi")
        val shouldError = makeList().first()
        """
        val findings = AvoidFirstOrLastOnList(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 1
    }

    @Test
    fun `only reports configured methods`() {
        val code = """
        fun names(): List<String> = listOf("hi")
        val shouldError = names().last()
        val shouldNotError = names().first()
        """
        val config = TestConfig("methods" to listOf("last"))
        val findings = AvoidFirstOrLastOnList(config).lintWithContext(env, code)
        findings shouldHaveSize 1
        findings[0].message shouldContain "lastOrNull"
    }

    @Test
    fun `should not report first() call on non-list method`() {
        val code = """
        class HasFirstButNotList {
            fun first(): String {
                return "hi"
            }
        }
        val a = HasFirstButNotList().first()
        """
        val findings = AvoidFirstOrLastOnList(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 0
    }

    @Test
    fun `should not report first() call on declared method`() {
        val code = """
        fun first(): String {
            return "hi"
        }
        val a = first()
        """
        val findings = AvoidFirstOrLastOnList(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 0
    }

    @Test
    fun `should not report firstOrNull() or map access`() {
        val code = """
        val shouldNotError = listOf("hi").firstOrNull()
        val shouldNotErrorEither = mapOf("hi" to 1).values.firstOrNull()
        """
        val findings = AvoidFirstOrLastOnList(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 0
    }

    @Test
    fun `does not report qualified property access or receiverless callable reference`() {
        val code = """
        fun first(): String = "first"
        val shouldNotError = listOf("hi").size
        val shouldNotErrorEither = ::first
        """
        val findings = AvoidFirstOrLastOnList(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 0
    }

    @Test
    fun `reports accessors on sets and map views`() {
        val code = """
        fun numbers(): Set<Int> = setOf(1)
        val shouldError = numbers().first()
        val map = mapOf(1 to 2)
        val keys = map.keys.first()
        val values = map.values.last()
        val entries = map.entries.single()
        """
        val findings = AvoidFirstOrLastOnList(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 4
    }

    @Test
    fun `reports accessors on strings`() {
        val code = """
        fun text(): String = "hi"
        val shouldError = text().first()
        val shouldErrorAgain = text().max()
        val shouldNotError = text().firstOrNull()
        """
        val findings = AvoidFirstOrLastOnList(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 2
    }

    @Test
    fun `reports accessors on ranges`() {
        val code = """
        val shouldError = (1..10).first()
        val shouldNotError = (1..10).firstOrNull()
        """
        val findings = AvoidFirstOrLastOnList(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 1
    }

    @Test
    fun `reports accessors on implicit receivers`() {
        val code = """
        val shouldError = with(listOf(1)) { first() }
        val shouldErrorAgain = listOf(1).run { last() }
        val shouldNotError = with(listOf(1)) { firstOrNull() }
        """
        val findings = AvoidFirstOrLastOnList(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 2
        findings[0].message shouldContain "in `first()`"
    }

    @Test
    fun `reports accessors called inside an extension function`() {
        val code = """
        fun <T> List<T>.head(): T = first()
        """
        val findings = AvoidFirstOrLastOnList(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 1
    }

    @Test
    fun `reports predicate form on implicit receiver with predicate hint`() {
        val code = """
        val shouldError = with(listOf(1)) { first { it > 0 } }
        """
        val findings = AvoidFirstOrLastOnList(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 1
        findings[0].message shouldContain "firstOrNull { ... }"
    }

    @Test
    fun `reports unbound callable references`() {
        val code = """
        val firstOfList: (List<Int>) -> Int = List<Int>::first
        val lastOfArray: (Array<Int>) -> Int = Array<Int>::last
        val heads = listOf(listOf(1)).map(List<Int>::first)
        """
        val findings = AvoidFirstOrLastOnList(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 3
        findings[0].message shouldContain "::firstOrNull"
    }

    @Test
    fun `reports accessor on smart cast receiver`() {
        val code = """
        fun firstOf(x: Any) = if (x is List<*>) x.first() else null
        """
        val findings = AvoidFirstOrLastOnList(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 1
    }

    @Test
    fun `reports import aliases by their real name`() {
        val code = """
        import kotlin.collections.first as head
        fun numbers(): List<Int> = listOf(1)
        val shouldError = numbers().head()
        """
        val findings = AvoidFirstOrLastOnList(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 1
        findings[0].message shouldContain ".firstOrNull()"
    }

    @Test
    fun `reports each call in a chain once`() {
        val code = """
        fun nested(): List<List<Int>> = listOf(listOf(1))
        val shouldError = nested().first().first()
        """
        val findings = AvoidFirstOrLastOnList(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 2
    }

    @Test
    fun `only reports configured methods on implicit receivers`() {
        val code = """
        val shouldError = with(listOf(1)) { first() + last() }
        """
        val config = TestConfig("methods" to listOf("last"))
        val findings = AvoidFirstOrLastOnList(config).lintWithContext(env, code)
        findings shouldHaveSize 1
        findings[0].message shouldContain "lastOrNull"
    }

    @Test
    fun `does not report same-named functions outside the standard library`() {
        val code = """
        fun List<Int>.first(): Int = 0
        fun numbers(): List<Int> = listOf(1)
        val shouldNotError = numbers().first()
        val shouldNotErrorEither: (List<Int>) -> Int = List<Int>::first
        val shouldError = numbers().last()
        """
        val findings = AvoidFirstOrLastOnList(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 1
        findings[0].message shouldContain "lastOrNull"
    }

    @Test
    fun `does not report property reads or references named like accessors`() {
        val code = """
        val shouldNotError = Pair(1, 2).first
        val shouldNotErrorEither = (1..2).first
        val unboundProperty = IntRange::first
        val boundProperty = IntRange.EMPTY::last
        val shouldError = (1..2).first()
        """
        val findings = AvoidFirstOrLastOnList(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 1
    }

    @Test
    fun `does not report accessors on maps`() {
        val code = """
        val shouldNotError = mapOf(1 to 2).maxBy { it.value }
        val shouldError = mapOf(1 to 2).keys.max()
        """
        val findings = AvoidFirstOrLastOnList(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 1
    }

    @Test
    fun `reports member accessors on ArrayDeque`() {
        val code = """
        val deque = ArrayDeque(listOf(1, 2))
        val shouldError = deque.first()
        val shouldErrorLast = deque.last()
        val shouldNotError = deque.firstOrNull()
        """
        val findings = AvoidFirstOrLastOnList(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 2
    }

    @Test
    fun `reports selector, comparator, and indexed accessors that throw on an empty receiver`() {
        val code = """
        fun probe(xs: List<Int>, names: Sequence<String>) {
            println(xs.maxOf { it * 2 })
            println(xs.minOf { it * 2 })
            println(xs.maxOfWith(naturalOrder()) { it * 2 })
            println(xs.minOfWith(naturalOrder()) { it * 2 })
            println(xs.maxWith(naturalOrder()))
            println(xs.minWith(naturalOrder()))
            println(names.firstNotNullOf { it.toIntOrNull() })
            println(xs.reduceIndexed { index, acc, x -> acc + x + index })
            println(xs.reduceRightIndexed { index, x, acc -> acc + x + index })
            println(maxOf(1, 2))
            println(minOf(1, 2))
            println(xs.maxOfOrNull { it * 2 })
            println(names.firstNotNullOfOrNull { it.toIntOrNull() })
            println(mapOf(1 to 2).maxOf { it.value })
        }
        """
        val findings = AvoidFirstOrLastOnList(Config.empty).lintWithContext(env, code)
        findings.map { it.message.substringBefore(" instead") } shouldBe listOf(
            "Use .maxOfOrNull { ... }",
            "Use .minOfOrNull { ... }",
            "Use .maxOfWithOrNull { ... }",
            "Use .minOfWithOrNull { ... }",
            "Use .maxWithOrNull(...)",
            "Use .minWithOrNull(...)",
            "Use .firstNotNullOfOrNull { ... }",
            "Use .reduceIndexedOrNull { ... }",
            "Use .reduceRightIndexedOrNull { ... }",
        )
    }

    @Test
    fun `does not report an accessor that a size check shows an element for`() {
        val code = """
        fun checked(xs: List<Int>, text: String, set: Set<Int>) {
            if (xs.isNotEmpty()) println(xs.first())
            if (xs.size > 2) println(xs.last())
            if (text.isNotEmpty()) println(text.first())
            if (set.isNotEmpty()) println(set.max())
            if (xs.size > 2) println(xs.elementAt(2))
            require(xs.isNotEmpty())
            println(xs.maxOf { it * 2 })
            println(xs.reduce { a, b -> a + b })
        }
        fun unchecked(xs: List<Int>, ys: List<Int>, zs: MutableList<Int>) {
            if (ys.isNotEmpty()) println(xs.first())
            if (zs.isNotEmpty()) println(zs.last())
            if (xs.isNotEmpty()) println(xs.first { it > 1 })
            if (xs.isNotEmpty()) println(xs.single())
            if (xs.isEmpty()) println(xs.max())
            if (xs.size > 2) println(xs.elementAt(3))
            if (xs.isNotEmpty()) println(with(xs) { min() })
        }
        """
        val findings = AvoidFirstOrLastOnList(Config.empty).lintWithContext(env, code)
        findings.map { it.message.substringBefore(" instead") } shouldBe listOf(
            "Use .firstOrNull()",
            "Use .lastOrNull()",
            "Use .firstOrNull { ... }",
            "Use .singleOrNull()",
            "Use .maxOrNull()",
            "Use .elementAtOrNull(...)",
            "Use .minOrNull()",
        )
    }

    @Test
    fun `does not report an accessor on a receiver that cannot be empty`() {
        val code = """
        enum class Color { RED, GREEN }
        enum class Empty
        fun nonEmpty(text: String, xs: List<Int>) {
            println(listOf(1, 2).first())
            println(setOf(1).last())
            println(arrayOf("a").first())
            println(intArrayOf(1, 2).max())
            println(sequenceOf(1).first())
            println("name".first())
            println(text.split(",").first())
            println(text.lines().last())
            println(Color.entries.first())
            println(Color.values().first())
            println(enumValues<Color>().last())
            println(xs.ifEmpty { listOf(0) }.first())
            println(listOf(1).elementAt(0))
            val parts = text.split(",")
            println(parts.first())
            val copy = parts
            println(copy.last())
        }
        fun leaves(xs: List<Int>): Int {
            val some = xs.ifEmpty { return 0 }
            return some.first()
        }
        fun possiblyEmpty(text: String, xs: List<Int>, spread: Array<Int>) {
            println(listOf<Int>().first())
            println(listOf(*spread).last())
            println("".first())
            println(Empty.entries.first())
            println(xs.ifEmpty { emptyList() }.first())
            println(xs.ifEmpty { if (text.isEmpty()) return@ifEmpty emptyList(); listOf(1) }.last())
            val grown = mutableListOf(1)
            println(grown.first())
            println(listOf(1).elementAt(1))
            println(listOf(1, 2).single())
            println(listOf(1, 2).first { it > 5 })
            println(text.split(",").map { it.trim() }.last())
        }
        inline fun <reified T : Enum<T>> generic(): T = enumValues<T>().first()
        """
        val findings = AvoidFirstOrLastOnList(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "first()",
            "last()",
            "first()",
            "first()",
            "first()",
            "last()",
            "first()",
            "elementAt(1)",
            "single()",
            "first { it > 5 }",
            "last()",
            "first()",
        )
        findings.map { it.entity.location.source.line }.filter { it < 28 } shouldBe emptyList()
    }

    @Test
    fun `does not report random unless configured`() {
        val code = """
        fun numbers(): List<Int> = listOf(1)
        val roll = (1..6).random()
        val pick = numbers().random()
        val shouldError = numbers().first()
        """
        val defaults = AvoidFirstOrLastOnList(Config.empty).lintWithContext(env, code)
        defaults.map { it.message.substringBefore(" instead") } shouldBe listOf("Use .firstOrNull()")

        val configured = AvoidFirstOrLastOnList(TestConfig("methods" to listOf("random"))).lintWithContext(env, code)
        configured.map { it.message.substringBefore(" instead") } shouldBe
            listOf("Use .randomOrNull()", "Use .randomOrNull()")
    }

    @Test
    fun `reports an accessor on a stored result that can lose its elements`() {
        val code = """
        fun shared(buffer: MutableList<Int>, xs: List<Int>) {
            val items: List<Int> = buffer.ifEmpty { listOf(0) }
            buffer.clear()
            println(items.first())
            println(buffer.ifEmpty { listOf(0) }.first())
            val kept = xs.ifEmpty { listOf(0) }
            println(kept.first())
        }
        fun named(empty: Array<Int>) {
            println(listOf(elements = empty).first())
            println(listOf(element = 1).first())
        }
        fun checked(xs: List<Int>) {
            val ys = xs.ifEmpty { listOf(0) }
            if (ys is MutableCollection<*>) {
                ys.clear()
                println(ys.first())
            }
            println(ys.last())
        }
        """
        val findings = AvoidFirstOrLastOnList(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.location.source.line } shouldBe listOf(5, 11, 18)
    }

    @Test
    fun `reports an accessor on chained, aliased, or checked-mutable ifEmpty results`() {
        val code = """
        fun chained(buffer: MutableList<Int>, xs: List<Int>) {
            val first: List<Int> = buffer.ifEmpty { listOf(0) }
            val second: List<Int> = first.ifEmpty { listOf(1) }
            val direct: List<Int> = buffer.ifEmpty { listOf(0) }.ifEmpty { listOf(1) }
            val alias: List<Int> = buffer
            val aliased: List<Int> = alias.ifEmpty { listOf(0) }
            val safe: List<Int> = listOf(1)
            val kept: List<Int> = safe.ifEmpty { listOf(2) }
            buffer.clear()
            println(second.first() + direct.first() + aliased.first() + kept.first())
            if (xs is MutableCollection<*>) {
                val items: List<Int> = xs.ifEmpty { listOf(0) }
                xs.clear()
                println(items.first())
            }
        }
        """
        val findings = AvoidFirstOrLastOnList(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf("first()", "first()", "first()", "first()")
        findings.map { it.entity.location.source.line } shouldBe listOf(11, 11, 11, 15)
    }

    @Test
    fun `does not report an accessor on an ifEmpty result of a mutable collection that nothing else holds`() {
        val code = """
        var cache: List<Int> = emptyList()
        fun store(items: List<Int>) { cache = items }
        fun made(source: List<Int>, text: String) {
            val mapped: List<Int> = source.mapTo(mutableListOf()) { it + 1 }
            val filled: List<Int> = mutableListOf<Int>().apply { addAll(source) }
            val changed: List<Int> = source.toMutableList().also { it += 1; it[0] = 2; it.add(3) }
            val queue: List<Int> = ArrayDeque(source)
            val inPlace: List<Int> = source.toMutableList().ifEmpty { listOf(0) }
            val direct: List<Char> = text.toMutableList().ifEmpty { listOf('a') }
            println(mapped.ifEmpty { listOf(0) }.first())
            val a: List<Int> = mapped.ifEmpty { listOf(0) }
            val b: List<Int> = filled.ifEmpty { listOf(0) }
            val c: List<Int> = changed.ifEmpty { listOf(0) }
            val d: List<Int> = queue.ifEmpty { listOf(0) }
            println(a.first() + b.first() + c.first() + d.first() + inPlace.first())
            println(direct.first())
        }
        class Wrapper(private val inner: MutableList<Int>) : MutableList<Int> by inner
        fun shared(source: List<Int>, buffer: MutableList<Int>) {
            val stored: List<Int> = mutableListOf(1).also { cache = it }
            val passed: List<Int> = mutableListOf(1).apply { store(this) }
            val referenced: List<Int> = mutableListOf(1).also(::store)
            val filled: List<Int> = source.mapTo(buffer) { it + 1 }
            val same: List<Int> = buffer.apply { add(1) }
            val wrapped: List<Int> = Wrapper(buffer)
            val e: List<Int> = stored.ifEmpty { listOf(0) }
            val f: List<Int> = passed.ifEmpty { listOf(0) }
            val g: List<Int> = referenced.ifEmpty { listOf(0) }
            val h: List<Int> = filled.ifEmpty { listOf(0) }
            val i: List<Int> = same.ifEmpty { listOf(0) }
            val j: List<Int> = wrapped.ifEmpty { listOf(0) }
            println(e.first() + f.first() + g.first() + h.first() + i.first() + j.first())
        }
        """
        val findings = AvoidFirstOrLastOnList(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.parent.text } shouldBe listOf("e.first()", "f.first()", "g.first()", "h.first()", "i.first()", "j.first()")
    }

    @Test
    fun `reports first on an ifEmpty result of a new collection that its block or its default hands on`() {
        val code = """
        var changing: MutableList<Int> = mutableListOf()
        var changingRows: MutableList<MutableList<Int>> = mutableListOf()
        val resets = mutableListOf<() -> Unit>()
        fun MutableList<Int>.publish() { changing = this }
        class Item(val size: Int)
        fun kept(source: List<Int>) {
            val counted: List<Int> = source.toMutableList().also { println(it.size + it[0]) }
            val looped: List<Int> = mutableListOf<Int>().apply { source.forEach { add(it) } }
            val sorted: List<Int> = source.toMutableList().apply { if (size > 1) sort() }
            val logged: List<Int> = source.toMutableList().also { println(source.joinToString { x -> "${'$'}{it.size}" }) }
            val items: List<Item> = mutableListOf(Item(1)).also { println(it[0].size) }
            val rows: List<List<Int>> = mutableListOf(source).also { println(it[0]); it[0] = source; it.removeAt(0) }
            val rowsHere: List<List<Int>> = ArrayDeque(listOf(source)).apply { println(removeLast()) }
            val c: List<Int> = counted.ifEmpty { listOf(0) }
            val d: List<Int> = looped.ifEmpty { listOf(0) }
            val e: List<Int> = sorted.ifEmpty { listOf(0) }
            val f: List<Item> = items.ifEmpty { listOf(Item(0)) }
            val o: List<Int> = logged.ifEmpty { listOf(0) }
            val p: List<List<Int>> = rows.ifEmpty { listOf(source) }
            val q: List<List<Int>> = rowsHere.ifEmpty { listOf(source) }
            println(listOf<Any>(c.first(), d.first(), e.first(), f.first(), o.first(), p.first(), q.first()))
        }
        fun handedOn(backup: MutableList<Int>) {
            val sliced: List<Int> = mutableListOf(1).also { changing = it.subList(0, it.size) }
            val slicedHere: List<Int> = mutableListOf(1).apply { changing = subList(0, size) }
            val published: List<Int> = mutableListOf(1).apply { publish() }
            val publishedIt: List<Int> = mutableListOf(1).also { it.publish() }
            val captured: List<Int> = mutableListOf(1).also { list -> resets.add { list.clear() } }
            val capturedHere: List<Int> = mutableListOf(1).apply { resets.add { clear() } }
            val slicedRows: List<List<Int>> = mutableListOf(backup).also { changingRows = it.subList(0, it.size) }
            val returned: List<Int> = mutableListOf(1).also { changing = it.onEach { x -> println(x) } }
            val g: List<Int> = sliced.ifEmpty { listOf(0) }
            val h: List<Int> = slicedHere.ifEmpty { listOf(0) }
            val i: List<Int> = published.ifEmpty { listOf(0) }
            val j: List<Int> = publishedIt.ifEmpty { listOf(0) }
            val k: List<Int> = captured.ifEmpty { listOf(0) }
            val l: List<Int> = capturedHere.ifEmpty { listOf(0) }
            val m: List<Int> = mutableListOf<Int>().ifEmpty { backup.ifEmpty { listOf(0) } }
            val n: List<Int> = mutableListOf<Int>().ifEmpty { return@ifEmpty backup.ifEmpty { listOf(0) } }
            val r: List<List<Int>> = slicedRows.ifEmpty { listOf(backup) }
            val s: List<Int> = returned.ifEmpty { listOf(0) }
            println(listOf<Any>(g.first(), h.first(), i.first(), j.first(), k.first(), l.first(), m.first(), n.first(), r.first(), s.first()))
        }
        """
        val findings = AvoidFirstOrLastOnList(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.parent.text } shouldBe
            listOf("g.first()", "h.first()", "i.first()", "j.first()", "k.first()", "l.first()", "m.first()", "n.first()", "r.first()", "s.first()")
    }
}
