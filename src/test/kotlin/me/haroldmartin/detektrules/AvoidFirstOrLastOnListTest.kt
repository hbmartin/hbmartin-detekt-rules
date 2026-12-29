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
        val shouldError = listOf("hi").first()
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
        val shouldError = listOf("hi").last()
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
        val shouldError = listOf(1, 2, 3).reduce { acc, i -> acc + i }
        val shouldNotError = listOf(1, 2, 3).reduceOrNull { acc, i -> acc + i }
        """
        val findings = AvoidFirstOrLastOnList(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 1
    }

    @Test
    fun `reports first() call on array and sequence`() {
        val code = """
        val shouldError = arrayOf("hi").first()
        val shouldErrorAgain = sequenceOf("hi").first()
        val shouldErrorEvenMore = intArrayOf(1, 2).first()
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
        val shouldError = listOf("hi").last()
        val shouldNotError = listOf("hi").first()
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
        val shouldError = setOf(1).first()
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
        val shouldError = "hi".first()
        val shouldErrorAgain = "hi".max()
        val shouldNotError = "hi".firstOrNull()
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
        val shouldError = listOf(1).head()
        """
        val findings = AvoidFirstOrLastOnList(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 1
        findings[0].message shouldContain ".firstOrNull()"
    }

    @Test
    fun `reports each call in a chain once`() {
        val code = """
        val shouldError = listOf(listOf(1)).first().first()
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
        val shouldNotError = listOf(1).first()
        val shouldNotErrorEither: (List<Int>) -> Int = List<Int>::first
        val shouldError = listOf(1).last()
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
    fun `does not report random unless configured`() {
        val code = """
        val roll = (1..6).random()
        val pick = listOf(1).random()
        val shouldError = listOf(1).first()
        """
        val defaults = AvoidFirstOrLastOnList(Config.empty).lintWithContext(env, code)
        defaults.map { it.message.substringBefore(" instead") } shouldBe listOf("Use .firstOrNull()")

        val configured = AvoidFirstOrLastOnList(TestConfig("methods" to listOf("random"))).lintWithContext(env, code)
        configured.map { it.message.substringBefore(" instead") } shouldBe
            listOf("Use .randomOrNull()", "Use .randomOrNull()")
    }
}
