package me.haroldmartin.detektrules

import dev.detekt.test.TestConfig
import dev.detekt.test.junit.KotlinCoreEnvironmentTest
import dev.detekt.test.lintWithContext
import dev.detekt.test.utils.KotlinEnvironmentContainer
import io.kotest.matchers.shouldBe
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtProperty
import org.junit.jupiter.api.Disabled
import org.junit.jupiter.api.Test

@Disabled(NEEDS_FLOW_ANALYSIS)
@KotlinCoreEnvironmentTest
internal class SequenceCallbackReviewTest(private val env: KotlinEnvironmentContainer) {
    @Test
    fun `copies only map values into bound lookups`() {
        names(
            """
            fun copiedValue() =
                ({ value: MutableList<Int> -> value.clear() } to 1).let { (cb, _) ->
                    val map = mapOf("key" to cb).toMutableMap()
                    "key".let(map::get)
                }
            fun copiedKey() =
                ({ key: MutableList<Int> -> key.clear() } to 1).let { (cb, _) ->
                    val harmless: (MutableList<Int>) -> Unit = { _: List<Int> -> }
                    val map = mapOf(cb to harmless).toMutableMap()
                    cb.let(map::get)
                }
            """,
        ) shouldBe listOf("value")
    }

    @Test
    fun `resolves a producer independently of earlier terminals`() {
        names(
            """
            fun forward(again: () -> Boolean) = Registry<(MutableList<Int>) -> Unit>().apply {
                var cb: (MutableList<Int>) -> Unit = { _: List<Int> -> }
                val next = { forward: MutableList<Int> -> forward.clear() }
                var a = emptySequence<Int>()
                var b = sequenceOf(1).onEach { cb = next }
                do {
                    val old = a
                    a = b
                    b = old
                } while (again())
                a.toList()
                cb = { _: List<Int> -> }
                b.toList()
                handler = cb
            }
            fun reverse(again: () -> Boolean) = Registry<(MutableList<Int>) -> Unit>().apply {
                var cb: (MutableList<Int>) -> Unit = { _: List<Int> -> }
                val next = { reverse: MutableList<Int> -> reverse.clear() }
                var a = emptySequence<Int>()
                var b = sequenceOf(1).onEach { cb = next }
                do {
                    val old = a
                    a = b
                    b = old
                } while (again())
                b.toList()
                cb = { _: List<Int> -> }
                a.toList()
                handler = cb
            }
            """,
        ) shouldBe listOf("forward", "reverse")
    }

    @Test
    fun `uses function bindings from sequence construction`() {
        names(
            """
            fun buildTwice() = Registry<(MutableList<Int>) -> Unit>().apply {
                var cb: (MutableList<Int>) -> Unit = { _: List<Int> -> }
                val first = { firstBuild: MutableList<Int> -> firstBuild.clear() }
                val later = { secondBuild: MutableList<Int> -> secondBuild.clear() }
                var action: (Int) -> Int = { cb = first; it }
                fun consume() { sequenceOf(1).map(action).toList() }
                consume()
                handler = cb
                action = { cb = later; it }
                consume()
            }
            fun buildBeforeAssignment() = Registry<(MutableList<Int>) -> Unit>().apply {
                var cb: (MutableList<Int>) -> Unit = { _: List<Int> -> }
                val first = { captured: MutableList<Int> -> captured.clear() }
                val later = { reassigned: MutableList<Int> -> reassigned.clear() }
                var action: (Int) -> Int = { cb = first; it }
                val sequence = sequenceOf(1).map(action)
                action = { cb = later; it }
                sequence.toList()
                handler = cb
            }
            fun mixedReads() = Registry<(MutableList<Int>) -> Unit>().apply {
                var cb: (MutableList<Int>) -> Unit = { _: List<Int> -> }
                val next = { upstream: MutableList<Int> -> upstream.clear() }
                var other: () -> Unit = {}
                var action: (Int) -> Int = { cb = next; it }
                fun consume() {
                    other()
                    sequenceOf(1).map(action).forEach { _ -> }
                }
                consume()
                handler = cb
            }
            """,
        ) shouldBe listOf("firstBuild", "captured", "upstream")
    }

    @Test
    fun `escapes callbacks at the point where the collection is retained`() {
        names(
            """
            fun stored() = Registry<(MutableList<Int>) -> Unit>().apply {
                var cb: (MutableList<Int>) -> Unit = { _: List<Int> -> }
                val materialized = sequenceOf(1).map { { handler = cb } }.toList()
                val alias = materialized
                deferred = alias
                cb = { afterStorage: MutableList<Int> -> afterStorage.clear() }
            }
            fun returned() = Registry<(MutableList<Int>) -> Unit>().apply {
                var cb: (MutableList<Int>) -> Unit = { _: List<Int> -> }
                fun collect(): List<() -> Unit> {
                    val result = sequenceOf(1).map { { handler = cb } }.toList()
                    cb = { afterCollection: MutableList<Int> -> afterCollection.clear() }
                    return result
                }
                deferred = collect()
            }
            fun dropped() = Registry<(MutableList<Int>) -> Unit>().apply {
                var cb: (MutableList<Int>) -> Unit = { _: List<Int> -> }
                sequenceOf(1).map { { handler = cb } }.toList()
                cb = { discarded: MutableList<Int> -> discarded.clear() }
            }
            fun consumed() = Registry<(MutableList<Int>) -> Unit>().apply {
                var cb: (MutableList<Int>) -> Unit = { beforeConsumption: MutableList<Int> -> beforeConsumption.clear() }
                sequenceOf(1).flatMap { sequenceOf(1).onEach { handler = cb } }.toList()
                cb = { afterConsumption: MutableList<Int> -> afterConsumption.clear() }
            }
            """,
        ) shouldBe listOf("afterStorage", "afterCollection", "beforeConsumption")
    }

    @Test
    fun `preserves aliased inputs for materializing operations`() {
        names(
            """
            fun takeList() =
                (listOf { listAlias: MutableList<Int> -> listAlias.clear() } to 1).let { (actions, _) ->
                    actions.take(1)
                }
            fun collectSequence() =
                (sequenceOf({ sequenceAlias: MutableList<Int> -> sequenceAlias.clear() }) to 1).let { (actions, _) ->
                    actions.toList()
                }
            fun takeZero() =
                (listOf { zero: MutableList<Int> -> zero.clear() } to 1).let { (actions, _) ->
                    actions.take(0)
                }
            """,
        ) shouldBe listOf("listAlias", "sequenceAlias")
    }

    @Test
    fun `preserves mapper identity and drops known null results`() {
        names(
            """
            fun identity() = Registry<(MutableList<Int>) -> Unit>().apply {
                val inner = sequenceOf(1).onEach { handler = { identity: MutableList<Int> -> identity.clear() } }
                sequenceOf(inner).map { item -> item }.flatten().toList()
            }
            fun indexedIdentity() = Registry<(MutableList<Int>) -> Unit>().apply {
                val inner = sequenceOf(1).onEach { handler = { indexed: MutableList<Int> -> indexed.clear() } }
                sequenceOf(inner).mapIndexedNotNull { _, item -> item }.flatten().toList()
            }
            fun replacement() = Registry<(MutableList<Int>) -> Unit>().apply {
                val inner = sequenceOf(1).onEach { handler = { replaced: MutableList<Int> -> replaced.clear() } }
                sequenceOf(inner).map { emptySequence<Int>() }.flatten().toList()
            }
            fun dropped() = Registry<(MutableList<Int>) -> Unit>().apply {
                sequenceOf(1).mapNotNull {
                    handler = { mapper: MutableList<Int> -> mapper.clear() }
                    null as Int?
                }.forEach { handler = { downstream: MutableList<Int> -> downstream.clear() } }
            }
            fun forwardedNull() = Registry<(MutableList<Int>) -> Unit>().apply {
                sequenceOf(null as Int?).mapNotNull { it }
                    .forEach { handler = { forwardedNull: MutableList<Int> -> forwardedNull.clear() } }
            }
            fun indexedDrop() = Registry<(MutableList<Int>) -> Unit>().apply {
                sequenceOf(1).mapIndexedNotNull { _, _ ->
                    handler = { indexedMapper: MutableList<Int> -> indexedMapper.clear() }
                    null as Int?
                }.forEach { handler = { indexedDownstream: MutableList<Int> -> indexedDownstream.clear() } }
            }
            """,
        ) shouldBe listOf("identity", "indexed", "mapper", "indexedMapper")
    }

    @Test
    fun `take limits accepted emissions through filters and nested producers`() {
        names(
            """
            fun eager() = Registry<(MutableList<Int>) -> Unit>().apply {
                var cb: (MutableList<Int>) -> Unit = { first: MutableList<Int> -> first.clear() }
                val next = { second: MutableList<Int> -> second.clear() }
                sequenceOf(1, 2).map { handler = cb; cb = next; it }.asIterable().take(1)
            }
            fun lazy() = Registry<(MutableList<Int>) -> Unit>().apply {
                var cb: (MutableList<Int>) -> Unit = { lazyFirst: MutableList<Int> -> lazyFirst.clear() }
                val next = { lazySecond: MutableList<Int> -> lazySecond.clear() }
                sequenceOf(1, 2).map { handler = cb; cb = next; it }.take(1).toList()
            }
            fun filterBeforeLimit() = Registry<(MutableList<Int>) -> Unit>().apply {
                var cb: (MutableList<Int>) -> Unit = { firstChecked: MutableList<Int> -> firstChecked.clear() }
                val next = { secondChecked: MutableList<Int> -> secondChecked.clear() }
                sequenceOf(1, 2).filter { handler = cb; cb = next; it == 2 }.asIterable().take(1)
            }
            fun nested() = Registry<(MutableList<Int>) -> Unit>().apply {
                var cb: (MutableList<Int>) -> Unit = { innerFirst: MutableList<Int> -> innerFirst.clear() }
                val next = { innerSecond: MutableList<Int> -> innerSecond.clear() }
                sequenceOf(1, 2).flatMap { sequenceOf(1, 2).onEach { handler = cb; cb = next } }.take(1).count()
            }
            fun takesTwo() = Registry<(MutableList<Int>) -> Unit>().apply {
                val first = sequenceOf(1).onEach { handler = { firstOfTwo: MutableList<Int> -> firstOfTwo.clear() } }
                val second = sequenceOf(2).onEach { handler = { secondOfTwo: MutableList<Int> -> secondOfTwo.clear() } }
                val third = sequenceOf(3).onEach { handler = { thirdOfTwo: MutableList<Int> -> thirdOfTwo.clear() } }
                sequenceOf(first, second, third).flatten().take(2).toList()
            }
            fun boundedUnknown(source: Sequence<Int>) = Registry<(MutableList<Int>) -> Unit>().apply {
                var cb: (MutableList<Int>) -> Unit = { unknownFirst: MutableList<Int> -> unknownFirst.clear() }
                val next = { unknownSecond: MutableList<Int> -> unknownSecond.clear() }
                source.take(2_000_000_000).onEach { handler = cb; cb = next }.take(1).count()
            }
            fun mutableSource() = Registry<(MutableList<Int>) -> Unit>().apply {
                val values = mutableListOf<Int>()
                values.add(1)
                values.asSequence().onEach {
                    handler = { added: MutableList<Int> -> added.clear() }
                }.take(1).toList()
            }
            fun limitedResult() = Registry<(MutableList<Int>) -> Unit>().apply {
                var cb: (MutableList<Int>) -> Unit = { _: List<Int> -> }
                val first: () -> Unit = { handler = cb }
                val second: () -> Unit = { handler = { notCollected: MutableList<Int> -> notCollected.clear() } }
                deferred = sequenceOf(first, second).take(1).toList()
                cb = { collected: MutableList<Int> -> collected.clear() }
            }
            """,
        ) shouldBe listOf(
            "first", "lazyFirst", "firstChecked", "secondChecked", "innerFirst", "firstOfTwo", "secondOfTwo",
            "unknownFirst", "added", "collected",
        )
    }

    @Test
    fun `terminates when a mapper is reassigned from its own materialized output`() {
        names(
            """
            fun interface Mapper : (Int) -> Mapper {
                override fun invoke(value: Int): Mapper
            }
            fun example(flag: Boolean, initial: Mapper) = Registry<(MutableList<Int>) -> Unit>().apply {
                var step = initial
                while (flag) {
                    val values = sequenceOf(1).map(step).toList()
                    for (value in values) step = value
                    sequenceOf(1).map(step).toList()
                }
                handler = { positive: MutableList<Int> -> positive.clear() }
            }
            """,
        ) shouldBe listOf("positive")
    }

    @Test
    fun `only pulls one output before a loop breaks`() {
        names(
            """
            fun example() = Registry<(MutableList<Int>) -> Unit>().apply {
                var current: (MutableList<Int>) -> Unit = { firstVisit: MutableList<Int> -> firstVisit.clear() }
                val later = { secondVisit: MutableList<Int> -> secondVisit.clear() }
                for (i in sequenceOf(1, 2).onEach { handler = current; current = later }.take(2)) break
            }
            """,
        ) shouldBe listOf("firstVisit")
    }

    @Test
    fun `finds effects from later outputs when a loop can continue`() {
        names(
            """
            fun example() = Registry<(MutableList<Int>) -> Unit>().apply {
                val first = sequenceOf(1).onEach { }
                val second = sequenceOf(2).onEach {
                    handler = { secondOutput: MutableList<Int> -> secondOutput.clear() }
                }
                for (i in sequenceOf(first, second).flatten().take(2)) Unit
            }
            """,
        ) shouldBe listOf("secondOutput")
    }

    @Test
    fun `uses runtime classifiers for type filtering`() {
        val fixture = """
            class Box<T>(val value: T)
            class TypeRegistry<T>(var handler: T? = null)
            inline fun <reified T> reified() = TypeRegistry<(MutableList<Int>) -> Unit>().apply {
                sequenceOf(1).filterIsInstance<T>().onEach {
                    handler = { reifiedType: MutableList<Int> -> reifiedType.clear() }
                }.toList()
            }
            fun erased() = TypeRegistry<(MutableList<Int>) -> Unit>().apply {
                sequenceOf(Box(1)).filterIsInstance<Box<String>>().onEach {
                    handler = { erasedType: MutableList<Int> -> erasedType.clear() }
                }.toList()
                sequenceOf(1).filterIsInstance<String>().onEach {
                    handler = { disjoint: MutableList<Int> -> disjoint.clear() }
                }.toList()
                sequenceOf(arrayOf(1)).filterIsInstance<Array<String>>().onEach {
                    handler = { wrongArray: MutableList<Int> -> wrongArray.clear() }
                }.toList()
                sequenceOf(arrayOf(1)).filterIsInstance<Array<Number>>().onEach {
                    handler = { arrayType: MutableList<Int> -> arrayType.clear() }
                }.toList()
            }
        """
        names(fixture) shouldBe listOf("reifiedType", "erasedType", "arrayType")
    }

    @Test
    fun `reads writes between each zip operand pull and transform`() {
        names(
            """
            fun readsLeft() = Registry<(MutableList<Int>) -> Unit>().apply {
                var current: (MutableList<Int>) -> Unit = { _: List<Int> -> }
                val first = { leftBeforeTransform: MutableList<Int> -> leftBeforeTransform.clear() }
                val second = { laterLeft: MutableList<Int> -> laterLeft.clear() }
                val left = sequenceOf(1, 2).onEach { if (it == 1) current = first else current = second }
                left.zip(sequenceOf(3, 4)) { item, _ ->
                    if (item == 1) handler = current
                }.toList()
            }
            fun readsTransform() = Registry<(MutableList<Int>) -> Unit>().apply {
                var current: (MutableList<Int>) -> Unit = { _: List<Int> -> }
                val update = { transformBeforeSecondLeft: MutableList<Int> -> transformBeforeSecondLeft.clear() }
                val left = sequenceOf(1, 2).onEach { if (it == 2) handler = current }
                left.zip(sequenceOf(3, 4)) { item, _ ->
                    if (item == 1) current = update
                }.toList()
            }
            """,
        ) shouldBe listOf("leftBeforeTransform", "transformBeforeSecondLeft")
    }

    @Test
    fun `zip terminals stop at the matching pair and availability does not project a pair`() {
        val terminals = mapOf(
            "predicateFirst" to "first { it == 7 }",
            "predicateLast" to "firstOrNull { it == 8 }",
            "predicateAny" to "any { true }",
            "iterableFirst" to "asIterable().first()",
            "availability" to "any()",
            "exhaustive" to "forEach { }",
        )
        val fixtures = terminals.entries.joinToString("\n") { (name, terminal) ->
            """
            fun ${name}Test() = Registry<(MutableList<Int>) -> Unit>().apply {
                var current: (MutableList<Int>) -> Unit = { _: List<Int> -> }
                val first = sequenceOf(1).onEach {
                    current = { ${name}Early: MutableList<Int> -> ${name}Early.clear() }
                }
                val last = sequenceOf(2).onEach {
                    current = { ${name}Late: MutableList<Int> -> ${name}Late.clear() }
                }
                (first + last).zip(sequenceOf(7, 8)) { _, right -> right }.$terminal
                handler = current
            }
            """.trimIndent()
        }
        names(fixtures) shouldBe listOf("predicateFirstEarly", "predicateLastLate", "predicateAnyEarly",
            "iterableFirstEarly", "exhaustiveLate")
    }

    @Test
    fun `preserves receiver facts through sequence transforms and widened zip operands`() {
        val inputs = (1..40).joinToString()
        val fixture = """
            class HookOwner<T, H>(var handler: T? = null, var exposed: H? = null)
            open class Hook {
                val handlers: Sequence<(Unit) -> Unit> = sequenceOf({ perform() })
                protected open fun perform() {}
            }
            open class Self : Hook() {
                fun enter() { this.handlers.filter { true }.map { it }.toList().forEach { it(Unit) } }
            }
            open class Foreign : Hook() {
                fun enter() { Foreign().handlers.filter { true }.map { it }.toList().forEach { it(Unit) } }
            }
            open class Wide : Hook() {
                fun enter(flag: () -> Boolean) {
                    val me = sequenceOf(Wide(), this).filter { flag() }
                    val numbers = sequenceOf($inputs).filter { flag() }
                    numbers.zip(me) { _, right -> right.performHere() }.take(1).toList()
                    me.zip(numbers) { left, _ -> left.perform() }.take(1).toList()
                }
                protected open fun performHere() {}
            }
            fun self() = HookOwner<(MutableList<Int>) -> Unit, Self>().apply {
                exposed = object : Self() {
                    override fun perform() { handler = { myHandler: MutableList<Int> -> myHandler.clear() } }
                }
            }
            fun foreign() = HookOwner<(MutableList<Int>) -> Unit, Foreign>().apply {
                exposed = object : Foreign() {
                    override fun perform() { handler = { foreignHandler: MutableList<Int> -> foreignHandler.clear() } }
                }
            }
            fun widened() = HookOwner<(MutableList<Int>) -> Unit, Wide>().apply {
                exposed = object : Wide() {
                    override fun perform() { handler = { fromLeft: MutableList<Int> -> fromLeft.clear() } }
                    override fun performHere() { handler = { fromRight: MutableList<Int> -> fromRight.clear() } }
                }
            }
        """
        names(fixture) shouldBe listOf("myHandler", "fromLeft", "fromRight")
    }

    @Test
    fun `publishes a cleared copy with opaque zip and window results`() {
        val variants = mapOf(
            "direct" to "sequenceOf(1).map(mapper)",
            "zip" to "sequenceOf(sequenceOf(1).map(mapper)).flatten().zip(sequenceOf(2)) { left, _ -> left }",
            "window" to "sequenceOf(1).map(mapper).windowed(2, partialWindows = true)",
            "flattenedWindow" to "sequenceOf(1).map(mapper).windowed(2, partialWindows = true).flatten()",
        )
        val fixture = variants.entries.joinToString("\n") { (name, values) ->
            """
            fun ${name}(mapper: (Int) -> Int) = Registry<(MutableList<Int>) -> Unit>().apply {
                val removed = { handler = { ${name}Removed: MutableList<Int> -> ${name}Removed.clear() } }
                val kept = { handler = { ${name}Kept: MutableList<Int> -> ${name}Kept.clear() } }
                val callbacks = sequenceOf<Any>(removed).toMutableList()
                callbacks.clear()
                callbacks.addAll(sequenceOf<Any>(kept) + $values)
                actions = callbacks
            }
            """.trimIndent()
        }
        val code = """
            class Registry<T>(var handler: T? = null, var actions: List<Any> = emptyList())
            $fixture
        """.trimIndent()
        AvoidMutableCollections(TestConfig("allowPrivateAndLocal" to true)).lintWithContext(env, code)
            .mapNotNull { (it.entity.ktElement.parent as? KtParameter)?.name } shouldBe
            variants.keys.map { "${it}Kept" }
    }

    @Test
    fun `publishing a materialized sequence retains emitted callbacks and leaves observers consumed`() {
        val fixture = """
            fun generate(): (() -> Unit)? = if (kotlin.random.Random.nextBoolean()) ({}) else null
            fun create(extra: Sequence<() -> Unit>) = Registry<(MutableList<Int>) -> Unit>().apply {
                var current: (MutableList<Int>) -> Unit = { _: List<Int> -> }
                val result = generateSequence(::generate).onEach { handler = current }.plus(extra).toList()
                deferred = result
                current = { late: MutableList<Int> -> late.clear() }
            }
            fun emitted() = Registry<(MutableList<Int>) -> Unit>().apply {
                fun generate(): (() -> Unit)? = { handler = { retained: MutableList<Int> -> retained.clear() } }
                deferred = generateSequence(::generate).take(1).toList()
            }
        """.trimIndent()
        names(fixture) shouldBe listOf("retained")
    }

    private fun stage(file: KtFile): KtProperty = file.declarations.last() as KtProperty

    private fun names(code: String): List<String?> =
        AvoidMutableCollections(TestConfig("allowPrivateAndLocal" to true))
            .lintWithContext(env, REGISTRY + code.trimIndent())
            .mapNotNull { (it.entity.ktElement.parent as? KtParameter)?.name }
}

private const val REGISTRY = """
    class Registry<T>(var handler: T? = null, var deferred: List<() -> Unit> = emptyList())
"""

// Nine alternatives on each side exceed the exact nested opening product limit.
internal fun zipAppendOperands(): String {
    val left = (1..8).joinToString("\n") { "$it -> sequenceOf($it) + tail" }
    val right = (1..8).joinToString("\n") { "$it -> sequenceOf($it, ${it + 20})" }
    return """
        val left = when (mode) {
            $left
            else -> sequenceOf(9) + tail
        }
        val right = when (mode) {
            $right
            else -> sequenceOf(9, 29)
        }
    """.trimIndent()
}
