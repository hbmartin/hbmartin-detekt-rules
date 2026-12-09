package me.haroldmartin.detektrules

import io.github.detekt.test.utils.compileContentForTest
import io.gitlab.arturbosch.detekt.rules.KotlinCoreEnvironmentTest
import io.gitlab.arturbosch.detekt.test.TestConfig
import io.gitlab.arturbosch.detekt.test.compileAndLintWithContext
import io.gitlab.arturbosch.detekt.test.getContextForPaths
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.shouldBe
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreEnvironment
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtDotQualifiedExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtForExpression
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.DescriptorToSourceUtils
import org.jetbrains.kotlin.resolve.calls.util.getResolvedCall
import org.junit.jupiter.api.Test

@KotlinCoreEnvironmentTest
internal class SequenceCallbackReviewTest(private val env: KotlinCoreEnvironment) {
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
    fun `shares compilation across equivalent branches`() {
        val sizes = listOf(4, 8, 16)
        val counts = sizes.map { depth ->
            val source = buildString {
                appendLine("fun opaqueFlag() = kotlin.random.Random.nextBoolean()")
                appendLine("val flag = opaqueFlag()")
                appendLine("fun observe(item: Int) = Unit")
                appendLine("fun other(item: Int) = Unit")
                appendLine("val stage0 = sequenceOf(1)")
                for (index in 1..depth) {
                    val previous = "stage${index - 1}"
                    val alternative = if (index == depth) "other" else "observe"
                    appendLine("val stage$index = if (flag) $previous.onEach(::observe) else $previous.onEach(::$alternative)")
                }
            }
            val result = compile(source)
            result.schedule.invokedBodies().map { it.name }.toSet() shouldBe setOf("observe", "other")
            result.requests
        }
        counts.zipWithNext().all { (smaller, larger) -> larger <= smaller * 5 / 2 } shouldBe true
    }

    @Test
    fun `bounds recursive compilation while keeping nonrecursive effects`() {
        val result = compile(
            """
            fun observe(item: Int) = Unit
            fun other(item: Int) = Unit
            fun nested(item: Int): Sequence<Int> =
                if (item == 0) sequenceOf(0).onEach(::observe)
                else sequenceOf(item - 1).flatMap(::nested).map { it }
            val stage = sequenceOf(1).flatMap(::nested).flatMap { sequenceOf(it).onEach(::other) }
            """,
        )
        val namedBodies = result.schedule.invokedBodies().filterIsInstance<KtNamedFunction>()
        namedBodies.mapNotNull { it.name }.toSet() shouldBe setOf("nested", "observe", "other")
        (result.requests in 1..96) shouldBe true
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
    fun `plans each expression in a cyclic producer graph once`() {
        listOf(5, 10, 20).forEach { width ->
            val source = buildString {
                appendLine("fun observe(item: Int) = Unit")
                appendLine("val original = sequenceOf(1)")
                for (index in 1..width) appendLine("val stage$index = original.onEach(::observe)")
                appendLine("val result = original")
            }
            val result = compile(source, reconnect = true)
            result.schedule.invokedBodies().map { it.name }.toSet() shouldBe setOf("observe")
            result.producerPlans shouldBe width * 3 + 2
        }
    }

    @Test
    fun `charges take only for values that reach it`() {
        val cases = mapOf(
            "sequenceOf(1, 2).onEach(::observe).chunked(2).take(1)" to setOf(2),
            "sequenceOf(1, 2).onEach(::observe).windowed(2).take(1)" to setOf(2),
            "sequenceOf(1, 2).onEach(::observe).zipWithNext().take(1)" to setOf(2),
            "sequenceOf(1, 2).onEach(::observe).minus(1).take(1)" to setOf(2),
            "sequenceOf(1, 1, 2).onEach(::observe).distinct().take(2)" to setOf(3),
            "sequenceOf(1, 1, 2).onEach(::observe).distinctBy { it }.take(2)" to setOf(3),
            """sequenceOf(1, "two").onEach(::observe).filterIsInstance<String>().take(1)""" to setOf(2),
            "sequenceOf(1, 2).onEach(::observe).mapNotNull { lookup(it) }.take(1)" to setOf(1, 2),
            "sequenceOf(1, 2).onEach(::observe).mapIndexedNotNull { _, n -> lookup(n) }.take(1)" to setOf(1, 2),
            "sequenceOf(1, 2).onEach(::observe).shuffled().take(0)" to setOf(0),
            "sequenceOf(1, 2).onEach(::observe).shuffled().take(1)" to setOf(2),
        )
        cases.forEach { (expression, expected) ->
            val result = compile(
                """
                fun observe(item: Any) = Unit
                fun lookup(item: Int): Int? = if (item == 1) null else item
                val stage = $expression
                """,
            )
            result.schedule.observations() shouldBe expected
        }
    }

    @Test
    fun `flushes a partial chunk at an upstream take and distinguishes opaque outputs`() {
        val chunk = compile(
            """
            fun observe(item: List<Int>) = Unit
            val stage = sequenceOf(1, 2).take(1).chunked(2).onEach(::observe).take(1)
            """,
        )
        chunk.schedule.observations() shouldBe setOf(1)
        val output = compile(
            """
            fun mapper(): (Int) -> () -> Unit = { {} }
            val stage = sequenceOf(1).map(mapper())
            """,
            collect = true,
        ).materialized
        output.expressions shouldBe emptySet()
        output.hasUnknownOutput shouldBe true
        output.hasUnresolvedInput shouldBe false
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
    fun `retains grouped members and exposes them to flatten`() {
        val grouped = compile("val stage = sequenceOf(1, 2, 3).chunked(2).take(1)", collect = true).materialized
        grouped.expressions shouldBe emptySet()
        grouped.nestedExpressions.map { it.text }.toSet() shouldBe setOf("1", "2")
        val flattened = compile("val stage = sequenceOf(1, 2, 3).chunked(2).take(1).flatten()", collect = true)
        flattened.materialized.expressions.map { it.text }.toSet() shouldBe setOf("1", "2")
    }

    @Test
    fun `does not count duplicate set entries as pulls`() {
        val result = compile(
            """
            fun observe(item: Int) = Unit
            val stage = setOf(1, 1).asSequence().onEach(::observe).take(2)
            """,
        )
        result.schedule.observations() shouldBe setOf(1)
    }

    @Test
    fun `bounds ordered materialization of shared concatenations`() {
        val fixture = buildString {
            appendLine("val item0 = listOf(1)")
            (1..30).forEach { level ->
                appendLine("val item$level = item${level - 1} + item${level - 1}")
            }
            appendLine("val stage = item30 + listOf(2)")
        }
        val prefix = compile(fixture, collect = true, limit = 1).materialized
        prefix.ordered?.map { it.text } shouldBe listOf("1")
        prefix.expressions.map { it.text }.toSet() shouldBe setOf("1")
        val full = compile(fixture, collect = true).materialized
        full.ordered shouldBe null
        full.expressions.map { it.text }.toSet() shouldBe setOf("1", "2")
    }

    @Test
    fun `bounds distinct demand states while preserving a small take`() {
        val values = (1..30).joinToString()
        val source = "sequenceOf($values).filter { opaque() }.distinct()"
        val declarations = "fun opaque() = kotlin.random.Random.nextBoolean()\nfun observe(item: Int) = Unit"
        val uncapped = compile("$declarations\nval stage = $source")
        (uncapped.requests < 10_000) shouldBe true
        val full = compile("$declarations\nval stage = $source", collect = true)
        (full.requests < 10_000) shouldBe true
        full.materialized.expressions.mapNotNull { it.text.toIntOrNull() }.toSet() shouldBe (1..30).toSet()
        val capped = compile("$declarations\nval stage = $source.take(2).onEach(::observe)")
        (capped.requests < 10_000) shouldBe true
        capped.schedule.observations() shouldBe setOf(0, 1, 2)
    }

    @Test
    fun `bounds unordered window states during exhaustive collection`() {
        val inputs = (1..30).joinToString()
        val result = compile("val stage = sequenceOf($inputs).sorted().chunked(2)", collect = true)
        (result.requests < 10_000) shouldBe true
        result.materialized.nestedExpressions.mapNotNull { it.text.toIntOrNull() }.toSet() shouldBe (1..30).toSet()
    }

    @Test
    fun `keeps continued prefixes within each take limit`() {
        val inputs = (1..65).joinToString()
        val source = """
        fun opaque() = kotlin.random.Random.nextBoolean()
        fun observe(item: Int) = Unit
        val stage = sequenceOf($inputs).filter { opaque() }.take(64)
        """.trimIndent()
        compile("$source.onEach(::observe)").schedule.observations() shouldBe (0..64).toSet()
        compile("$source.take(2).onEach(::observe)").schedule.observations() shouldBe setOf(0, 1, 2)
    }

    @Test
    fun `keeps all candidate positions when a buffer reorders concatenated operands`() {
        val cases = mapOf(
            "(listOf(2) + listOf(1)).asSequence().sorted().take(1)" to setOf("1", "2"),
            "(listOf(1) + listOf(1)).asSequence().sorted().take(1)" to setOf("1"),
        )
        cases.forEach { (source, expected) ->
            compile("val stage = $source", collect = true).materialized.expressions.map { it.text }.toSet() shouldBe expected
        }
    }

    @Test
    fun `uses implicit receivers for collection plus sequence minus and destination results`() {
        val cases = mapOf(
            "listOf(1).run { plus(listOf(2)) }.asSequence()" to setOf("1", "2"),
            "with(sequenceOf(1, 2)) { minus(listOf(1)) }" to setOf("2"),
            "with(sequenceOf(1)) { plus(sequenceOf(2)) }" to setOf("1", "2"),
        )
        cases.forEach { (source, values) ->
            val emitted = compile("val stage = $source", collect = true).materialized.expressions
            emitted.map { it.text }.toSet() shouldBe values
        }

        val code = "val stage = with(listOf(1, 2)) { mapTo(mutableListOf()) { it } }"
        withSequence(code) { file, context, _ ->
            val map = file.collectDescendantsOfType<KtCallExpression>().single { it.calleeExpression?.text == "mapTo" }
            val call = checkNotNull(map.getResolvedCall(context))
            val sources = CallbackSources(context, CallbackSchedules(), collectionContents = { it.seed }) { null }
            sources.collectedValues(call)?.ordered?.map { it.text } shouldBe listOf("1", "2")
        }
    }

    @Test
    fun `keeps an unknown left operand of an implicit bulk sequence operation`() {
        val source = "fun Sequence<Int>.example() = plus(sequenceOf(2))"
        withSequence(source) { file, _, sequence ->
            val function = file.declarations.single() as KtNamedFunction
            val output = sequence.collectedValues(checkNotNull(function.bodyExpression), null)
            output.hasUnresolvedInput shouldBe true
            output.expressions.map { it.text }.toSet() shouldBe setOf("2")
        }
    }

    @Test
    fun `consumes an Iterable operand eagerly and a Sequence plus lazily`() {
        names(
            """
            fun eager() = Registry<(MutableList<Int>) -> Unit>().apply {
                listOf(0) + sequenceOf(1).onEach {
                    handler = { eagerIterable: MutableList<Int> -> eagerIterable.clear() }
                }.asIterable()
            }
            fun lazy() = Registry<(MutableList<Int>) -> Unit>().apply {
                val left = sequenceOf(1).onEach {
                    handler = { lazyLeft: MutableList<Int> -> lazyLeft.clear() }
                }
                val right = sequenceOf(2).onEach {
                    handler = { lazyRight: MutableList<Int> -> lazyRight.clear() }
                }
                (left + right).take(1).toList()
            }
            """,
        ) shouldBe listOf("eagerIterable", "lazyLeft")
        compile("val stage = (emptySequence<Int>() + 2).take(1)", collect = true)
            .materialized.expressions.map { it.text }.toSet() shouldBe setOf("2")
    }

    @Test
    fun `keeps the order of nested positions unless a downstream buffer reorders them`() {
        val source = """
            fun observe(value: Int) = Unit
            val stage = sequenceOf(2, 1).sorted().take(1)
                .flatMap { sequenceOf(1, 1) }.minus(1).take(2).onEach(::observe)
        """.trimIndent()
        compile(source).schedule.observations() shouldBe setOf(0, 1)
        val sort = "val stage = sequenceOf(sequenceOf(1, 2)).flatten().sorted().take(1)"
        compile(sort, collect = true).materialized.expressions.map { it.text }.toSet() shouldBe setOf("1", "2")
    }

    @Test
    fun `withIndex keeps the item as a member of its indexed result`() {
        val result = compile("val stage = sequenceOf(1, 2).withIndex().take(1)", collect = true).materialized
        result.expressions shouldBe emptySet()
        result.nestedExpressions.map { it.text }.toSet() shouldBe setOf("1")
    }

    @Test
    fun `uses reified and JVM class filters for destinations`() {
        val cases = mapOf(
            "filterIsInstanceTo<Int, MutableList<Any?>>(mutableListOf<Any?>())" to listOf("2"),
            "filterIsInstanceTo<String?, MutableList<Any?>>(mutableListOf<Any?>())" to listOf("\"skip\"", "null"),
            "filterIsInstanceTo(mutableListOf<Any?>(), Int::class.javaObjectType)" to listOf("2"),
            "filterIsInstanceTo(mutableListOf<Any?>(), Int::class.java)" to emptyList(),
            "filterIsInstanceTo(mutableListOf<Any?>(), java.lang.Integer::class.java)" to listOf("2"),
            "filterIsInstanceTo(mutableListOf<Any?>(), java.lang.Number::class.java)" to listOf("2"),
            "filterIsInstanceTo(mutableListOf<Any?>(), java.lang.String::class.java)" to listOf("\"skip\""),
            "filterIsInstanceTo(mutableListOf<Any?>(), java.lang.CharSequence::class.java)" to listOf("\"skip\""),
        )
        cases.forEach { (terminal, expected) ->
            val source = "val stage = sequenceOf(\"skip\", 2, null).$terminal"
            withSequence(source) { file, context, sequence ->
                val initializer = stage(file).initializer as KtDotQualifiedExpression
                val call = checkNotNull(initializer.selectorExpression.getResolvedCall(context))
                val values = sequence.destinationValues(call, initializer)
                values.ordered?.map { it.text } shouldBe expected
                values.expressions.map { it.text }.toSet() shouldBe expected.toSet()
            }
        }
    }

    @Test
    fun `keeps nullable bounds and contravariant array components uncertain`() {
        val cases = mapOf(
            "inline fun <reified T : CharSequence?> example(value: Int?) = sequenceOf(value).filterIsInstance<T>()" to
                setOf("value"),
            "inline fun <reified T : CharSequence> example(value: Int?) = sequenceOf(value).filterIsInstance<T>()" to
                emptySet(),
            "inline fun <reified T : CharSequence?> example(value: Int) = sequenceOf(value).filterIsInstance<T>()" to
                emptySet(),
            "inline fun <reified T : CharSequence> example(value: Int?) = sequenceOf(value).filterIsInstance<T?>()" to
                setOf("value"),
        )
        cases.forEach { (source, expected) ->
            withSequence(source) { file, _, sequence ->
                val function = file.declarations.single() as KtNamedFunction
                val values = sequence.collectedValues(checkNotNull(function.bodyExpression), null)
                values.expressions.map { it.text }.toSet() shouldBe expected
            }
        }

        val arrays = """
            fun projected(value: Array<in String>) =
                sequenceOf(value).filterIsInstanceTo<Array<String>, MutableList<Array<String>>>(mutableListOf())
            fun invariant(value: Array<String>) =
                sequenceOf(value).filterIsInstanceTo<Array<String>, MutableList<Array<String>>>(mutableListOf())
        """.trimIndent()
        withSequence(arrays) { file, context, sequence ->
            val outputs = file.declarations.filterIsInstance<KtNamedFunction>().associate { function ->
                val body = function.bodyExpression as KtDotQualifiedExpression
                val call = checkNotNull(body.selectorExpression.getResolvedCall(context))
                function.name to sequence.destinationValues(call, body)
            }
            outputs["projected"]?.expressions?.map { it.text } shouldBe listOf("value")
            outputs["projected"]?.ordered shouldBe null
            outputs["invariant"]?.ordered?.map { it.text } shouldBe listOf("value")
        }
    }

    @Test
    fun `scopes the state of an iterator to one traversal`() {
        val cases = mapOf(
            "sequenceOf(inner, inner).flatten().take(2)" to 2,
            "sequenceOf(inner, inner).flatten().distinct().take(2)" to 1,
            "sequenceOf(removed, removed).flatten().take(3)" to 2,
            "sequenceOf(1, 1).sorted().minus(1).take(1)" to 1,
            "sequenceOf(1).sorted().minus(1).take(1)" to 0,
            "sequenceOf(1).onEach {}.sorted().minus(1).take(1)" to 0,
            "sequenceOf(1, 1).onEach {}.sorted().minus(1).take(1)" to 1,
        )
        cases.forEach { (operation, expected) ->
            val source = """
                fun observe(item: Int) = Unit
                val inner = sequenceOf(1).distinct()
                val removed = sequenceOf(1, 1).minus(1)
                val stage = $operation.onEach(::observe)
            """
            compile(source).schedule.observations() shouldBe setOf(expected)
        }
    }

    @Test
    fun `flattens only members of emitted windows`() {
        val cases = mapOf(
            "sequenceOf(1, 2, 3, 4, 5).windowed(2, step = 3).flatten()" to setOf("1", "2", "4", "5"),
            "sequenceOf(1, 2, 3, 4).windowed(3).flatten().take(4)" to setOf("1", "2", "3"),
            "sequenceOf(1, 2, 3, 4).chunked(2).flatten().take(2)" to setOf("1", "2"),
            "(if (flag) sequenceOf(1) else sequenceOf(2)).chunked(2).flatten()" to setOf("1", "2"),
        )
        cases.forEach { (operation, expected) ->
            val source = "val flag = kotlin.random.Random.nextBoolean()\nval stage = $operation"
            compile(source, collect = true).materialized.expressions.map { it.text }.toSet() shouldBe expected
        }
    }

    @Test
    fun `flattens an unresolved window member as one element`() {
        val cases = mapOf(
            "sequenceOf(1, 2).map(transform).chunked(2).flatten().take(1)" to setOf(1),
            "sequenceOf(1, 2).map(transform).windowed(2).flatten().take(2)" to setOf(2),
            "sequenceOf(1, 2).zip(sequenceOf(3, 4)).chunked(2).flatten().take(1)" to setOf(1),
            "sequenceOf(1, 2).chunked(2).flatten().take(1)" to setOf(1),
            "unknown.take(2).chunked(2).flatten().take(1)" to setOf(0, 1),
        )
        cases.forEach { (operation, expected) ->
            val source = """
                fun source(): Sequence<Int> = sequenceOf(1, 2, 3)
                val unknown = source()
                val transform: (Int) -> Int = { it }
                fun observe(item: Any) = Unit
                val stage = $operation.onEach(::observe)
            """
            compile(source).schedule.observations() shouldBe expected
        }
    }

    @Test
    fun `counts unique elements only for a set concatenation`() {
        val set = compile("val stage = (setOf(1) + listOf(1, 2)).asSequence().take(2)", collect = true)
        val list = compile("val stage = (listOf(1) + listOf(1, 2)).asSequence().take(2)", collect = true)
        set.materialized.expressions.map { it.text }.toSet() shouldBe setOf("1", "2")
        list.materialized.expressions.map { it.text }.toSet() shouldBe setOf("1")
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
    fun `keeps the last finite limit when a loop widens demand states`() {
        val inputs = (1..25).joinToString()
        val fixture = """
            fun observe(value: Int) = Unit
            fun opaque(value: Int) = value.hashCode() % 3 == 0
            fun example() {
                val stream = sequenceOf($inputs).filter(::opaque).take(23).filter(::opaque).take(21)
                for (value in stream.onEach(::observe)) Unit
            }
        """.trimIndent()
        withSequence(fixture) { file, context, _ ->
            val loop = file.collectDescendantsOfType<KtForExpression>().single()
            val sources = CallbackSources(context, CallbackSchedules()) { it.stableInitializer(context)?.let(::listOf) }
            sources.iteration(checkNotNull(loop.loopRange)).observations() shouldBe (0..21).toSet()
        }
    }

    @Test
    fun `bounds demand with several active filter and take pairs`() {
        val inputs = (1..16).joinToString()
        val setup = """
            fun opaque(value: Int) = value.hashCode() % 3 != 0
            fun observe(value: Int) = Unit
        """.trimIndent()
        listOf(4, 5).forEach { stages ->
            val filters = (1..stages).joinToString("") { ".filter(::opaque).take(" + (16 - it) + ")" }
            val stream = "sequenceOf(" + inputs + ")" + filters
            val result = compile(setup + "\nval stage = " + stream + ".onEach(::observe)", collect = true)
            (result.requests < 25_000) shouldBe true
            result.schedule.observations() shouldBe (0..(16 - stages)).toSet()
            result.materialized.expressions.mapNotNull { it.text.toIntOrNull() }.toSet() shouldBe (1..16).toSet()
            val windows = compile(setup + "\nval stage = " + stream + ".chunked(2)", collect = true).materialized
            windows.nestedExpressions.mapNotNull { it.text.toIntOrNull() }.toSet() shouldBe (1..16).toSet()

            val opaque = "generateSequence { 1 }" + filters
            val repeated = compile(setup + "\nval stage = " + opaque + ".onEach(::observe)", collect = true)
            (repeated.requests < 25_000) shouldBe true
            repeated.schedule.observations() shouldBe (0..(16 - stages)).toSet()
        }
    }


    @Test
    fun `preserves indexed transform elements for saved and inline references`() {
        val cases = mapOf("savedMapper" to "mapper", "inlineMapper" to "::keep")
        val declarations = """
            class WriterRegistry<T>(var handler: T? = null, var writer: (() -> Unit)? = null,
                var reader: (() -> Unit)? = null)
            fun keep(index: Int, value: Int) = value
            val mapper = ::keep
        """.trimIndent()
        val fixtures = cases.entries.joinToString("\n") { (callback, reference) ->
            val binding = "val mapper = ::keep".takeIf { reference == "mapper" }.orEmpty()
            """
            val $callback = sequenceOf(7).mapIndexed($reference).toList()
            fun example$callback() = WriterRegistry<(MutableList<Int>) -> Unit>().apply {
                var current: (MutableList<Int>) -> Unit = {}
                writer = {}
                $binding
                sequenceOf(7).mapIndexed($reference).onEach {
                    if (it == 9) writer = { current = { dead: MutableList<Int> -> dead.clear() } }
                    if (it == 7) writer = { current = { $callback: MutableList<Int> -> $callback.clear() } }
                }.toList()
                writer?.invoke()
                writer = null
                reader = { handler = current }
            }
            """.trimIndent()
        }
        val code = "$declarations\n$fixtures"
        val file = compileContentForTest(code)
        val context = env.getContextForPaths(listOf(file))
        val sources = CallbackSources(context, CallbackSchedules()) { read ->
            read.stableInitializer(context)?.let(::listOf)
        }
        val results = file.declarations.filterIsInstance<KtProperty>().filter { it.name in cases }
        results.map { declaration ->
            sources.collectionValues(checkNotNull(declaration.initializer)).expressions.map { it.text }.toSet()
        } shouldBe List(2) { setOf("7") }
        names(code) shouldBe cases.keys.toList()
    }

    @Test
    fun `zips a bounded prefix as pairs without yielding their raw operands`() {
        val fixture = "val stage = sequenceOf(1, 2).zip(sequenceOf(3, 4, 5))"
        val all = compile(fixture, collect = true).materialized
        all.expressions shouldBe emptySet()
        all.nestedExpressions.map { it.text }.toSet() shouldBe setOf("1", "2", "3", "4")
        val prefix = compile(fixture + ".take(1)", collect = true).materialized
        prefix.nestedExpressions.map { it.text }.toSet() shouldBe setOf("1", "3")
        val empty = compile("val stage = sequenceOf(1, 2).zip(emptySequence<Int>())", collect = true).materialized
        empty.expressions shouldBe emptySet()
        empty.nestedExpressions shouldBe emptySet()
        empty.hasUnknownElements shouldBe false
    }

    @Test
    fun `invokes zip transforms only for possible pairs and resolves returned arguments`() {
        val right = """
            val stage = sequenceOf(1, 2).zip(sequenceOf(7)) { left, right -> right }
        """.trimIndent()
        val result = compile(right, collect = true)
        result.materialized.expressions.map { it.text }.toSet() shouldBe setOf("7")
        val binding = checkNotNull(result.schedule.invocations().single().input)
        binding.parameter?.name?.asString() shouldBe "left"
        binding.expression?.text shouldBe "1"
        binding.additionalExpressions.mapKeys { it.key.name.asString() }.mapValues { it.value.text } shouldBe
            mapOf("right" to "7")
        val empty = compile(right.replace("sequenceOf(7)", "emptySequence<Int>()"), collect = true)
        empty.schedule shouldBe CallbackSchedule.Skip
        empty.materialized.hasUnknownElements shouldBe false
    }

    @Test
    fun `zip transformations keep possible values from the returned operand only`() {
        val result = compile(
            """
            fun opaque() = kotlin.random.Random.nextBoolean()
            val stage = sequenceOf(1, 2).filter { opaque() }.zip(sequenceOf(7, 8)) { left, _ -> left }
            """,
            collect = true,
        )
        result.materialized.expressions.map { it.text }.toSet() shouldBe setOf("1", "2")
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
    fun `short circuits failed zip probes before running next actions`() {
        val cases = linkedMapOf(
            "sequenceOf(1).onEach(::leftNext).zip(sequenceOf(2).onEach(::rightNext), ::project)" to
                listOf("leftNext", "rightNext", "project"),
            "sequenceOf(1).filter(::leftProbe).onEach(::leftNext).zip(emptySequence<Int>(), ::project)" to
                listOf("leftProbe"),
            "sequenceOf(1).onEach(::leftNext).zip(" +
                "sequenceOf(2).filter(::rightProbe).filterIsInstance<String>().onEach(::rightNext), ::project)" to
                listOf("rightProbe"),
            "sequenceOf(1).filter(::leftProbe).filterIsInstance<String>().onEach(::leftNext).zip(" +
                "sequenceOf(2).filter(::rightProbe).onEach(::rightNext), ::project)" to
                listOf("leftProbe"),
            "(sequenceOf(1).onEach(::leftNext) + sequenceOf(2).filter(::leftProbe).onEach(::leftNext))" +
                ".zip(sequenceOf(7).onEach(::rightNext), ::project)" to
                listOf("leftNext", "rightNext", "project", "leftProbe"),
        )
        val observed = cases.mapValues { (expression, _) -> zipTrace(expression) }
        observed shouldBe cases.mapValues { (_, trace) -> setOf(trace) }
    }

    @Test
    fun `runs mapping lookahead and prefetched operands in their iterator phases`() {
        val empty = "emptySequence<Int>()"
        zipTrace("sequenceOf(1).map(::receive).zip($empty, ::project)") shouldBe setOf(emptyList())
        zipTrace("sequenceOf(1).mapNotNull(::reject).zip($empty, ::project)") shouldBe setOf(listOf("reject"))
        val left = "(sequenceOf(1, 2).onEach(::leftNext) - sequenceOf(2).onEach(::rightNext))"
        val traces = zipTrace("$left.zip(sequenceOf(7), ::project)")
        (listOf("rightNext", "leftNext", "project", "leftNext") in traces) shouldBe true
        traces.map { it.firstOrNull() }.toSet() shouldBe setOf("rightNext")
    }

    @Test
    fun `preserves nested zip values and distinct operands across cursor transitions`() {
        val result = compile(
            """
            fun choose() = kotlin.random.Random.nextBoolean()
            val input = if (choose()) sequenceOf(1, 1, 2) else sequenceOf(3, 3, 4)
            val stage = input.distinct().zip(sequenceOf(10, 20)) { left, _ -> left }
                .withIndex().zip(sequenceOf(7, 8)) { indexed, _ -> indexed }
            """,
            collect = true,
        ).materialized
        result.expressions shouldBe emptySet()
        result.nestedExpressions.map { it.text }.toSet() shouldBe setOf("1", "2", "3", "4")
        result.hasUnresolvedInput shouldBe false
    }

    @Test
    fun `initializes both zip iterators in order unless downstream stops before iteration`() {
        val left = "sequenceOf(1, 1).onEach(::leftBuffer).sorted().onEach(::leftNext)"
        val right = "sequenceOf(3, 3).onEach(::rightBuffer).sorted().onEach(::rightNext)"
        zipTrace("$left.zip($right, ::project).take(1)") shouldBe setOf(
            listOf("leftBuffer", "leftBuffer", "rightBuffer", "rightBuffer", "leftNext", "rightNext", "project"),
        )
        zipTrace("$left.take(0).zip($right, ::project)") shouldBe setOf(listOf("rightBuffer", "rightBuffer"))
        zipTrace("$left.zip($right.take(0), ::project)") shouldBe setOf(listOf("leftBuffer", "leftBuffer"))
        zipTrace("$left.zip($right, ::project).take(0)") shouldBe setOf(emptyList())
    }

    @Test
    fun `pulls more zip pairs only when downstream rejects a pair`() {
        val left = "sequenceOf(1, 2, 3).onEach(::leftNext)"
        val right = """sequenceOf<Any>(10, "kept", "later").onEach(::rightNext)"""
        val zipped = "$left.zip($right, ::project)"
        val firstPair = listOf("leftNext", "rightNext", "project")
        zipTrace("$zipped.onEach(::observe).take(1)") shouldBe setOf(firstPair + "observe")
        zipTrace("$zipped.filterIsInstance<String>().onEach(::observe).take(1)") shouldBe
            setOf(firstPair + firstPair + "observe")
    }

    @Test
    fun `preserves only the requested zip projection when the other input is unresolved`() {
        val cases = mapOf(
            "unknown().zip(sequenceOf(7)) { _, right -> right }" to Pair(setOf("7"), false),
            "sequenceOf(7).zip(unknown()) { left, _ -> left }" to Pair(setOf("7"), false),
            "unknown().zip(sequenceOf(7)) { left, _ -> left }" to Pair(emptySet(), true),
            "sequenceOf(7).zip(unknown()) { _, right -> right }" to Pair(emptySet(), true),
            "unknown().zip(sequenceOf(7)) { _, _ -> 11 }" to Pair(setOf("11"), false),
            "sequenceOf(7).zip(unknown()) { _, _ -> 11 }" to Pair(setOf("11"), false),
        )
        val declaration = """fun unknown(): Sequence<Int> = error("opaque sequence")"""
        cases.forEach { (expression, expected) ->
            val result = compile("$declaration\nval stage = $expression.take(1)", collect = true)
            val output = result.materialized
            result.schedule.invocations().size shouldBe 1
            (output.expressions.map { it.text }.toSet() to output.hasUnresolvedInput) shouldBe expected
            output.hasUnknownOutput shouldBe false
        }
    }

    @Test
    fun `does not use the number of summarized copy candidates as zip length`() {
        val result = compile(
            """
            val copy = sequenceOf(1, 2).withIndex().toMutableList()
            val stage = copy.asSequence().zip(sequenceOf(10, 20)) { _, right -> right }
            """,
            collect = true,
        )
        result.materialized.expressions.map { it.text }.toSet() shouldBe setOf("10", "20")
    }

    @Test
    fun `bounds competing zip probes in both plain and collecting schedules`() {
        val leftInputs = (1..20).joinToString()
        val rightInputs = (101..120).joinToString()
        val source = """
            fun opaque() = kotlin.random.Random.nextBoolean()
            fun observe(value: Int) = Unit
            val left = sequenceOf($leftInputs).filter { opaque() }.take(12)
            val right = sequenceOf($rightInputs).filter { opaque() }.take(12)
            val stage = left.zip(right) { first, _ -> first }.onEach(::observe).take(2)
        """.trimIndent()
        val plain = compile(source)
        val collected = compile(source, collect = true)
        listOf(plain, collected).forEach { result ->
            (result.requests in 1 until 25_000) shouldBe true
            result.schedule.observations() shouldBe setOf(0, 1, 2)
        }
        collected.materialized.expressions.mapNotNull { it.text.toIntOrNull() }.toSet() shouldBe (1..20).toSet()
    }

    @Test
    fun `keeps an exact first right operand when left lookahead widens`() {
        val inputs = (1..80).joinToString()
        val result = compile(
            """
            val left = sequenceOf($inputs).filter { kotlin.random.Random.nextBoolean() }
            val stage = left.zip(sequenceOf(7, 8)) { _, right -> right }.onEach { }.take(1)
            """,
            collect = true,
        )
        result.materialized.expressions.map { it.text }.toSet() shouldBe setOf("7")
    }

    @Test
    fun `does not enumerate a large take while probing an unresolved zip operand`() {
        val result = compile(
            """
            fun unknown(): Sequence<Int> = error("opaque sequence")
            fun observe(value: Int) = Unit
            val left = unknown().take(100_000).filter { kotlin.random.Random.nextBoolean() }
            val stage = left.zip(sequenceOf(7)) { _, right -> right }.onEach(::observe)
            """,
            collect = true,
        )
        (result.requests < 10_000) shouldBe true
        result.schedule.observations() shouldBe setOf(0, 1)
        result.materialized.expressions.map { it.text }.toSet() shouldBe setOf("7")
    }

    @Test
    fun `checks both zip operands before advancing a widened pair`() {
        val inputs = (1..67).joinToString()
        val left = "sequenceOf($inputs).onEach(::leftNext)"
        val right = "sequenceOf($inputs).map(::receive).filter(::rightProbe).onEach(::rightNext)"
        val zip = "$left.zip($right, ::project)"
        val pair = listOf("receive", "rightProbe", "leftNext", "rightNext", "project")
        val exact = List(65) { pair }.flatten()

        zipTrace("$zip.take(65)") shouldBe setOf(exact)
        val completedSuffixes = zipTrace("$zip.take(66)")
            .filter { trace -> trace.count { it == "project" } == 66 }
            .map { trace ->
                trace.take(exact.size) shouldBe exact
                trace.drop(exact.size)
            }
        (pair in completedSuffixes) shouldBe true
        val phases = mapOf("receive" to 0, "rightProbe" to 0, "leftNext" to 1, "rightNext" to 2, "project" to 3)
        completedSuffixes.forEach { suffix ->
            val order = suffix.map(phases::getValue)
            order shouldBe order.sorted()
            suffix.lastOrNull() shouldBe "project"
        }
    }

    @Test
    fun `keeps rejected candidate effects on a successful zip probe`() {
        val fixture = """
            fun leftNext(value: Int) = Unit
            fun accept(value: Int) = value == 2
            fun project(left: Int, right: Int) = right
            val copy = sequenceOf(1, 2).map { it }.toMutableList()
            val left = copy.asSequence().onEach(::leftNext).filter(::accept)
            val stage = left.zip(sequenceOf(7), ::project).take(1)
        """.trimIndent()
        withSequence(fixture, collectionContents = { it.seed }) { file, _, sequence ->
            val schedule = sequence.analyzeCollection(checkNotNull(stage(file).initializer), null).schedule
            val traces = schedule.traces { invocation ->
                if (invocation.body.name == "leftNext") {
                    "leftNext:" + invocation.input?.expression?.text
                } else {
                    checkNotNull(invocation.body.name)
                }
            }
            (listOf("leftNext:1", "accept", "leftNext:2", "accept", "project") in traces) shouldBe true
            (listOf("leftNext:2", "accept", "project") in traces) shouldBe true
            (listOf("leftNext:1", "accept") in traces) shouldBe true
        }
    }

    @Test
    fun `terminates a rejected unresolved zip append and still advances a finite append`() {
        val fixtures = mapOf(
            "(unknown() + sequenceOf(1)).filter { false }" to emptySet(),
            "(sequenceOf(1) + sequenceOf(2)).filter { it == 2 }" to setOf("2"),
        )
        fixtures.forEach { (left, expected) ->
            val result = compile(
                """
                fun unknown(): Sequence<Int> = error("opaque sequence")
                fun observe(value: Int) = Unit
                val stage = ($left).zip(sequenceOf(7)) { value, _ -> value }.onEach(::observe).take(1)
                """,
                collect = true,
            )
            (result.requests in 1 until 10_000) shouldBe true
            result.materialized.hasUnknownElements shouldBe false
            result.materialized.expressions.map { it.text }.toSet() shouldBe expected
            result.schedule.observations() shouldBe setOf(expected.size)
        }
    }

    @Test
    fun `bounds composed filter probes without losing the last possible zip value`() {
        val inputs = (1..40).joinToString()
        val source = """
            fun opaque() = kotlin.random.Random.nextBoolean()
            fun observe(value: Int) = Unit
            val left = sequenceOf($inputs).filter { opaque() }.filter { opaque() }
            val stage = left.zip(sequenceOf(0)) { value, _ -> value }.onEach(::observe).take(1)
        """.trimIndent()
        val plain = compile(source)
        val collected = compile(source, collect = true)
        listOf(plain, collected).forEach { result ->
            (result.requests in 1 until 10_000) shouldBe true
            (result.peakZipProbes in 1..MAX_TRACKED_POSITIONS) shouldBe true
            result.schedule.observations() shouldBe setOf(0, 1)
        }
        collected.materialized.expressions.mapNotNull { it.text.toIntOrNull() }.toSet() shouldBe (1..40).toSet()
    }

    @Test
    fun `bounds Cartesian probes inside nested zip and retains the projected values`() {
        val input = "sequenceOf(1).zip(sequenceOf(101, 102).filter { opaque() }) { _, value -> value }"
        val nested = (2..12).fold(input) { left, level ->
            val nextValue = level + 1
            val right = "sequenceOf($level, $nextValue).filter { opaque() }"
            "($left).zip($right) { value, _ -> value }"
        }
        val source = """
            fun opaque() = kotlin.random.Random.nextBoolean()
            fun observe(value: Int) = Unit
            val stage = ($nested).zip(sequenceOf(7)) { value, _ -> value }.onEach(::observe).take(1)
        """.trimIndent()
        val result = compile(source, collect = true)
        (result.requests in 1 until 10_000) shouldBe true
        (result.peakZipProbes in 1..MAX_TRACKED_POSITIONS) shouldBe true
        result.schedule.observations() shouldBe setOf(0, 1)
        result.materialized.expressions.mapNotNull { it.text.toIntOrNull() }.toSet() shouldBe setOf(101, 102)

        val exhausted = "sequenceOf(1).zip(emptySequence<Int>(), ::project)"
        val observed = "$exhausted.zip(sequenceOf(2).filter(::rightProbe), ::project)"
        zipTrace(observed) shouldBe setOf(emptyList())
    }

    @Test
    fun `stops at the exact zip check budget without probing the right operand`() {
        val fixture = """
            fun rightProbe() = Unit
            val rejected = false
            val stage = 1
        """.trimIndent()
        withSequence(fixture) { file, context, _ ->
            val value = checkNotNull(stage(file).initializer)
            val condition = file.declarations.filterIsInstance<KtProperty>().single { it.name == "rejected" }
            val outcome = SequenceCallbacks.PredicateResult(checkNotNull(condition.initializer), input = null)
            val step = SequenceCallbacks.Step.Predicate(setOf(outcome), isInverted = false)
            val element = SequenceCallbacks.Element(value, isSpread = false)
            val source = SequenceZipIterator.Cursor.Values(List(4_200) { element })
            val left = SequenceZipIterator.Cursor.Staged(source, step, hasEffects = true)
            val schedules = CallbackSchedules<KtFunction>()
            val rightProbe = file.declarations.filterIsInstance<KtNamedFunction>().single()
            val right = SequenceZipIterator.Cursor.Candidates(
                values = listOf(ZipValue(value)),
                check = schedules.invoke(rightProbe),
            )
            val iterator = zipIterator(context, schedules)

            val probes = iterator.checkPair(left, right)
            probes.any { it.isWidened } shouldBe true
            probes.all { it.ready == null && it.effects.invocations().isEmpty() } shouldBe true
            val budget = MAX_TRACKED_POSITIONS * MAX_TRACKED_POSITIONS
            (iterator.requests in 1..budget) shouldBe true
            (iterator.peakProbes in 1..MAX_TRACKED_POSITIONS) shouldBe true
        }
    }

    @Test
    fun `keeps the first projected right element after the exact zip check budget`() {
        val rejected = List(4_200) { 1 }.joinToString()
        val fixture = """
            fun accepts(value: Int) = value == 2
            val left = sequenceOf($rejected, 2, 2).filter(::accepts)
            val stage = left.zip(sequenceOf(7, 8)) { _, right -> right }
        """.trimIndent()
        val result = compile("$fixture.take(1)", collect = true)
        result.materialized.expressions.map { it.text }.toSet() shouldBe setOf("7")
        result.materialized.hasUnknownElements shouldBe false
        (result.requests in 1 until 10_000) shouldBe true
        (result.peakZipProbes in 1..MAX_TRACKED_POSITIONS) shouldBe true
    }

    @Test
    fun `keeps mandatory right heads and resumes them after the zip check budget`() {
        val fixture = """
            fun accepts(value: Boolean) = value
            val rejected = false
            val accepted = true
            val stage = listOf(7, 8)
        """.trimIndent()
        withSequence(fixture) { file, context, _ ->
            val declarations = file.declarations.filterIsInstance<KtProperty>().associateBy { it.name }
            val accepts = file.declarations.filterIsInstance<KtNamedFunction>().single()
            val condition = SequenceCallbacks.PredicateResult(
                expression = checkNotNull(accepts.bodyExpression),
                input = checkNotNull(context[BindingContext.FUNCTION, accepts]).valueParameters.single(),
            )
            val rejected = checkNotNull(declarations.getValue("rejected").initializer)
            val accepted = checkNotNull(declarations.getValue("accepted").initializer)
            val rejectedElement = SequenceCallbacks.Element(rejected, isSpread = false)
            val acceptedElement = SequenceCallbacks.Element(accepted, isSpread = false)
            val factory = checkNotNull(stage(file).initializer as? KtCallExpression)
            val rightElements = factory.valueArguments.mapNotNull { it.getArgumentExpression() }.map {
                SequenceCallbacks.Element(it, isSpread = false)
            }
            val schedules = CallbackSchedules<KtFunction>()
            val iterator = zipIterator(context, schedules)
            val leftElements = List(4_200) { rejectedElement } + List(2) { acceptedElement }
            val left = SequenceZipIterator.Cursor.Staged(
                source = SequenceZipIterator.Cursor.Values(leftElements),
                step = SequenceCallbacks.Step.Predicate(setOf(condition), isInverted = false),
                hasEffects = true,
            )
            val right = SequenceZipIterator.Cursor.Values(rightElements)
            val initial = iterator.checkPair(left, right)
            initial.any { it.isWidened } shouldBe true
            val ready = initial.mapNotNull { it.ready }
            ready.map { it.value.pair.getOrNull(1)?.expression?.text } shouldBe listOf("7")

            val after = checkNotNull(ready.single().after as? SequenceZipIterator.Cursor.Zip)
            val second = iterator.checkPair(after.left, after.right).mapNotNull { it.ready }.single()
            second.value.pair.getOrNull(1)?.expression?.text shouldBe "8"

            val knownLeft = SequenceZipIterator.Cursor.Values(List(2) { acceptedElement })
            val fresh = iterator.checkPair(knownLeft, SequenceZipIterator.Cursor.Values(rightElements))
                .mapNotNull { it.ready }.single()
            fresh.value.pair.getOrNull(1)?.expression?.text shouldBe "7"

            val possible = rightElements.mapIndexed { index, element ->
                element.copy(isOptional = index == 0)
            }
            val optional = iterator.checkPair(knownLeft, SequenceZipIterator.Cursor.Values(possible))
            val optionalValues = optional.mapNotNull { it.ready?.value?.pair?.getOrNull(1) }
                .flatMap { it.candidates + listOfNotNull(it.expression) }
            optionalValues.map { it.text }.toSet() shouldBe setOf("7", "8")

            val empty = iterator.checkPair(knownLeft, SequenceZipIterator.Cursor.Values(emptyList()))
            empty.map { it.ready } shouldBe listOf(null)
            val unvisitedRight = SequenceZipIterator.Cursor.Candidates(
                values = listOf(ZipValue(accepted)),
                check = schedules.invoke(accepts),
            )
            val stopped = iterator.checkPair(SequenceZipIterator.Cursor.End, unvisitedRight).single()
            stopped.ready shouldBe null
            stopped.effects shouldBe CallbackSchedule.Skip
            val budget = MAX_TRACKED_POSITIONS * MAX_TRACKED_POSITIONS
            iterator.requests shouldBe budget
            (iterator.peakProbes in 1..MAX_TRACKED_POSITIONS) shouldBe true

            val optionalHead = checkNotNull(possible.firstOrNull())
            val optionalPrefix = List(MAX_TRACKED_POSITIONS) { optionalHead } + possible.drop(1)
            val narrowIterator = zipIterator(context, schedules)
            val wide = narrowIterator.checkPair(knownLeft, SequenceZipIterator.Cursor.Values(optionalPrefix))
            wide.any { it.isWidened } shouldBe true
            wide.mapNotNull { it.ready?.value?.pair?.getOrNull(1) }
                .flatMap { it.candidates + listOfNotNull(it.expression) }.map { it.text }.toSet() shouldBe setOf("7", "8")
            (narrowIterator.peakProbes in 1..MAX_TRACKED_POSITIONS) shouldBe true
        }
    }

    @Test
    fun `widens nested zip openings and keeps each operand's checks advances and values`() {
        val inputs = ((1..9).toList() + (101..109)).joinToString()
        val fixture = """
            fun leftCheck() = Unit
            fun rightCheck() = Unit
            fun leftNext() = Unit
            fun rightNext() = Unit
            val accepted = true
            val stage = listOf($inputs)
        """.trimIndent()
        withSequence(fixture) { file, context, _ ->
            val schedules = CallbackSchedules<KtFunction>()
            val callbacks = file.declarations.filterIsInstance<KtNamedFunction>().associateBy { it.name }
            val factory = checkNotNull(stage(file).initializer as? KtCallExpression)
            val values = factory.valueArguments.mapNotNull { it.getArgumentExpression() }
            val accepted = file.declarations.filterIsInstance<KtProperty>().single { it.name == "accepted" }
            val condition = SequenceCallbacks.PredicateResult(checkNotNull(accepted.initializer), input = null)
            val predicate = SequenceCallbacks.Step.Predicate(setOf(condition), isInverted = false)
            fun side(items: List<KtExpression>, check: String, next: String): SequenceCallbacks.Producer {
                val probing = SequenceCallbacks.Step.Preserve(
                    schedule = schedules.invoke(callbacks.getValue(check)),
                    isFilter = true,
                    predicate = predicate,
                )
                val advancing = SequenceCallbacks.Step.Preserve(
                    schedule = schedules.invoke(callbacks.getValue(next)),
                    isFilter = false,
                )
                return SequenceCallbacks.Producer.Alternatives(items.map { item ->
                    val element = SequenceCallbacks.Element(item, isSpread = false)
                    val source = SequenceCallbacks.Producer.Values(listOf(element))
                    SequenceCallbacks.Producer.Stage(SequenceCallbacks.Producer.Stage(source, probing), advancing)
                })
            }

            val producer = SequenceCallbacks.Producer.Zipped(
                left = side(values.take(9), "leftCheck", "leftNext"),
                right = side(values.drop(9), "rightCheck", "rightNext"),
            )
            val iterator = zipIterator(context, schedules)
            val opened = iterator.open(producer, effects = true).single()
            opened.effects shouldBe CallbackSchedule.Skip
            val cursor = checkNotNull(opened.cursor as? SequenceZipIterator.Cursor.Zip)
            val probe = iterator.checkPair(cursor.left, cursor.right).single { it.ready != null }
            val ready = checkNotNull(probe.ready)
            ready.value.pair.map { operand -> operand.candidates.mapNotNull { it.text.toIntOrNull() }.toSet() } shouldBe
                listOf((1..9).toSet(), (101..109).toSet())
            probe.effects.traces() shouldBe setOf(listOf("leftCheck", "rightCheck"))
            ready.effects.traces() shouldBe setOf(listOf("leftNext", "rightNext"))
        }
    }

    @Test
    fun `keeps deferred append initialization in zip lookahead and stops before checking the right`() {
        val fixture = """
            fun openTail() = Unit
            fun rightCheck() = Unit
            fun rightNext() = Unit
            val stage = listOf(1, 2, 3)
        """.trimIndent()
        withSequence(fixture) { file, context, _ ->
            val schedules = CallbackSchedules<KtFunction>()
            val callbacks = file.declarations.filterIsInstance<KtNamedFunction>().associateBy { it.name }
            val factory = checkNotNull(stage(file).initializer as? KtCallExpression)
            val items = factory.valueArguments.mapNotNull { it.getArgumentExpression() }
            val elements = items.take(2).map { SequenceCallbacks.Element(it, isSpread = false) }
            val tail = SequenceCallbacks.Producer.Values(elements.drop(1))
            val deferred = SequenceCallbacks.Producer.Buffer(tail, CallbackSchedule.Skip)
            val left = SequenceZipIterator.Cursor.Append(
                current = SequenceZipIterator.Cursor.Values(elements.take(1)),
                remaining = listOf(deferred),
                hasEffects = true,
            )
            val right = SequenceZipIterator.Cursor.Candidates(
                values = listOf(ZipValue(checkNotNull(items.lastOrNull()))),
                check = schedules.invoke(callbacks.getValue("rightCheck")),
                advance = schedules.invoke(callbacks.getValue("rightNext")),
            )
            val iterator = zipIterator(context, schedules) { producer, _, effects ->
                (producer === tail && effects) shouldBe true
                SequenceCallbacks.Compilation(
                    schedule = schedules.invoke(callbacks.getValue("openTail")),
                    materialized = MaterializedSequenceValues(emptySet(), hasUnresolvedInput = false),
                    requests = 0,
                )
            }

            val probe = iterator.summarizePair(left, right).single { it.ready != null }
            val first = checkNotNull(probe.ready)
            first.value.pair.firstOrNull()?.candidates?.map { it.text }?.toSet() shouldBe setOf("1", "2")
            probe.effects.traces() shouldBe setOf(listOf("rightCheck"), listOf("openTail", "rightCheck"))
            first.effects.traces() shouldBe setOf(listOf("rightNext"))
            val next = checkNotNull(first.after as? SequenceZipIterator.Cursor.Zip)
            val second = checkNotNull(iterator.summarizePair(next.left, next.right).single { it.ready != null }.ready)
            val end = checkNotNull(second.after as? SequenceZipIterator.Cursor.Zip)
            val stopped = iterator.summarizePair(end.left, end.right).single()
            stopped.ready shouldBe null
            stopped.effects.traces() shouldBe setOf(emptyList())
        }
    }

    @Test
    fun `runs empty widened append initialization after the last accepted pair`() {
        val pair = listOf("innerCheck", "outerCheck", "innerProject", "outerProject")
        val emptyTail = "emptySequence<Int>() - sequenceOf(99).onEach(::openTail)"
        val empty = zipAppendTraces(emptyTail)
        empty.filter { "outerProject" in it }.toSet() shouldBe setOf(pair + "openTail")

        val capped = zipAppendTraces(emptyTail, suffix = ".take(1)")
        capped.filter { "outerProject" in it }.toSet() shouldBe setOf(pair)

        val nonemptyTail = "sequenceOf(10).onEach(::openTail).sorted()"
        zipAppendTraces(nonemptyTail, widened = false) shouldBe setOf(pair + "openTail" + pair)
    }

    @Test
    fun `runs consecutive empty append checks at the maximum without replaying shorter openings`() {
        val fixture = """
            fun openShortBranch() = Unit
            fun openLongBranch() = Unit
            fun openFirstEmptyTail() = Unit
            fun openSecondEmptyTail() = Unit
            fun rightCheck() = Unit
            val stage = 1
        """.trimIndent()
        withSequence(fixture) { file, context, _ ->
            val schedules = CallbackSchedules<KtFunction>()
            val callbacks = file.declarations.filterIsInstance<KtNamedFunction>().associateBy { it.name }
            val value = checkNotNull(stage(file).initializer)
            val elements = listOf(SequenceCallbacks.Element(value, isSpread = false))
            val inputs = callbacks.mapValues { SequenceCallbacks.Producer.Values(elements) }
            fun deferred(callback: String, hasValue: Boolean): SequenceCallbacks.Producer {
                val tail = SequenceCallbacks.Producer.Values(elements.takeIf { hasValue }.orEmpty())
                return SequenceCallbacks.Producer.Prefetch(tail, listOf(inputs.getValue(callback)))
            }
            val alternatives = SequenceCallbacks.Producer.Alternatives(
                listOf(deferred("openShortBranch", false), deferred("openLongBranch", true)),
            )
            val left = SequenceZipIterator.Cursor.Append(
                current = SequenceZipIterator.Cursor.Values(elements),
                remaining = listOf(
                    alternatives,
                    deferred("openFirstEmptyTail", false),
                    deferred("openSecondEmptyTail", false),
                ),
                hasEffects = true,
            )
            val right = SequenceZipIterator.Cursor.Candidates(
                values = listOf(ZipValue(value)),
                check = schedules.invoke(callbacks.getValue("rightCheck")),
            )
            val iterator = zipIterator(context, schedules) { input, _, _ ->
                val callback = inputs.entries.single { it.value === input }.key
                SequenceCallbacks.Compilation(
                    schedule = schedules.invoke(callbacks.getValue(callback)),
                    materialized = MaterializedSequenceValues(emptySet(), hasUnresolvedInput = false),
                    requests = 0,
                )
            }

            val first = iterator.summarizePair(left, right).single { it.ready != null }
            val next = checkNotNull(first.ready?.after as? SequenceZipIterator.Cursor.Zip)
            val second = iterator.summarizePair(next.left, next.right).single { it.ready != null }
            val end = checkNotNull(second.ready?.after as? SequenceZipIterator.Cursor.Zip)
            val stopped = iterator.summarizePair(end.left, end.right).single()
            stopped.ready shouldBe null
            stopped.effects.traces() shouldBe setOf(listOf("openFirstEmptyTail", "openSecondEmptyTail"))
        }
    }

    @Test
    fun `separates ordinary exhaustion from reaching a widened operand cap`() {
        val limit = MAX_TRACKED_POSITIONS + 1
        val items = (1..limit + 8).joinToString()
        val fixture = """
            fun check(value: Int) = sequenceOf(value)
            fun project(left: Int, right: Int) = left
            val left = sequenceOf($items).flatMap(::check).take($limit)
            val stage = left.zip(sequenceOf($items), ::project)
        """.trimIndent()
        val traces = compile(fixture, collect = true).schedule.traces()
        val atLimit = traces.filter { trace -> trace.count { it == "project" } == limit }
        atLimit shouldBe listOf(List(limit) { listOf("check", "project") }.flatten())
        traces.any { trace ->
            trace.count { it == "project" } < limit && trace.lastOrNull() == "check"
        } shouldBe true
    }

    @Test
    fun `preserves a nested widened left stop without probing any right operand`() {
        val alternatives = (1..9).joinToString("\n") { "$it -> halted.zip(sequenceOf($it).filter(::rightProbe))" }
        val rights = (1..9).joinToString("\n") { "$it -> sequenceOf($it).filter(::rightProbe)" }
        val fixture = """
            fun mode() = kotlin.random.Random.nextInt()
            fun leftRejected(value: Int) = false
            fun rightProbe(value: Int) = true
            val halted = sequenceOf(1).filter(::leftRejected)
            val left = when (mode()) {
                $alternatives
                else -> halted.zip(sequenceOf(10).filter(::rightProbe))
            }
            val right = when (mode()) {
                $rights
                else -> sequenceOf(10).filter(::rightProbe)
            }
            val stage = left.zip(right).zip(sequenceOf(11).filter(::rightProbe))
        """.trimIndent()
        val result = compile(fixture, collect = true)
        result.schedule.traces() shouldBe setOf(listOf("leftRejected"))
        result.materialized.expressions shouldBe emptySet()
    }

    @Test
    fun `preserves the failed check of an empty approximate operand`() {
        val fixture = """
            fun openLeft(value: Int) = Unit
            fun rightProbe(value: Int) = true
            val left = (emptySequence<Int>() - sequenceOf(7).onEach(::openLeft)).chunked(2)
            val stage = left.zip(sequenceOf(1).filter(::rightProbe))
        """.trimIndent()
        compile(fixture, collect = true).schedule.traces() shouldBe setOf(listOf("openLeft"))
    }

    @Test
    fun `runs nonempty widened tail initialization once before its repeated pairs`() {
        val prefix = (1..MAX_TRACKED_POSITIONS + 1).joinToString()
        val right = (1..MAX_TRACKED_POSITIONS + 6).joinToString()
        val fixture = """
            fun openTail(value: Int) = Unit
            fun check(value: Int) = true
            fun project(left: Int, right: Int) = left
            val tail = sequenceOf(9, 8, 7, 6).onEach(::openTail).sorted().filter(::check)
            val stage = (sequenceOf($prefix) + tail).zip(sequenceOf($right), ::project)
        """.trimIndent()
        val traces = compile(fixture, collect = true).schedule.traces()
        val initialized = traces.filter { "openTail" in it }
        val expected = List(4) { "openTail" } + List(4) { listOf("check", "project") }.flatten()
        initialized.any { it.drop(MAX_TRACKED_POSITIONS + 1) == expected } shouldBe true
        initialized.all { trace -> trace.count { it == "openTail" } == 4 } shouldBe true
    }

    @Test
    fun `does not replay the opening of an unbounded widened operand`() {
        val fixture = """
            fun openTail() = Unit
            fun next() = Unit
            val stage = 1
        """.trimIndent()
        withSequence(fixture) { file, context, _ ->
            val schedules = CallbackSchedules<KtFunction>()
            val callbacks = file.declarations.filterIsInstance<KtNamedFunction>().associateBy { it.name }
            val value = ZipValue(checkNotNull(stage(file).initializer))
            val next = schedules.invoke(callbacks.getValue("next"))
            val open = schedules.invoke(callbacks.getValue("openTail"))
            val left = SequenceZipIterator.Cursor.Widened(
                SequenceZipIterator.PullSummary(value = value, check = open, repeatCheck = CallbackSchedule.Skip),
            )
            val right = SequenceZipIterator.Cursor.Candidates(listOf(value), advance = next)
            val iterator = zipIterator(context, schedules)
            val first = iterator.checkPair(left, right).single { it.ready != null }
            first.effects.traces() shouldBe setOf(listOf("openTail"))
            val after = checkNotNull(first.ready?.after as? SequenceZipIterator.Cursor.Zip)
            val later = iterator.checkPair(after.left, after.right).single { it.ready != null }
            later.effects.traces() shouldBe setOf(emptyList())
            later.ready?.effects?.traces() shouldBe setOf(listOf("next"))
        }
    }

    @Test
    fun `preserves widened single removal and repeated distinct selector checks`() {
        val prefix = List(MAX_TRACKED_POSITIONS + 6) { 0 }.joinToString()
        val right = (1..MAX_TRACKED_POSITIONS + 20).joinToString()
        val removed = compile(
            "val stage = sequenceOf($prefix, 5, 5).minus(5).zip(sequenceOf($right)) { left, _ -> left }",
            collect = true,
        )
        removed.materialized.expressions.map { it.text }.toSet() shouldBe setOf("0", "5")

        val uniquePrefix = (1..MAX_TRACKED_POSITIONS + 1).joinToString()
        val distinct = compile(
            """
            fun key(value: Int): Int { return value }
            fun project(left: Int, right: Int) = left
            val stage = sequenceOf($uniquePrefix, 66, 66, 67).distinctBy(::key)
                .zip(sequenceOf($right), ::project)
            """.trimIndent(),
            collect = true,
        )
        val traces = distinct.schedule.traces { invoke -> "${invoke.body.name}:${invoke.input?.expression?.text}" }
        traces.any { trace -> ("key:66" to "key:67") in trace.zipWithNext() } shouldBe true
        distinct.materialized.expressions.mapNotNull { it.text.toIntOrNull() }.toSet() shouldBe (1..67).toSet()
    }

    @Test
    fun `bounds the top level zip opening product`() {
        val left = (1 until MAX_TRACKED_POSITIONS).joinToString("\n") { "$it -> sequenceOf($it)" }
        val right = (1 until MAX_TRACKED_POSITIONS).joinToString("\n") { "$it -> sequenceOf(${it + 100})" }
        val fixture = """
            fun mode() = kotlin.random.Random.nextInt()
            val left = when (mode()) {
                $left
                else -> sequenceOf($MAX_TRACKED_POSITIONS)
            }
            val right = when (mode()) {
                $right
                else -> sequenceOf(${MAX_TRACKED_POSITIONS + 100})
            }
            val stage = left.zip(right) { _, value -> value }
        """.trimIndent()
        val result = compile(fixture, collect = true)
        result.materialized.expressions.mapNotNull { it.text.toIntOrNull() }.toSet() shouldBe
            (101..MAX_TRACKED_POSITIONS + 100).toSet()
        (result.requests in 1..MAX_TRACKED_POSITIONS * 8) shouldBe true
        (result.peakZipProbes in 1..MAX_TRACKED_POSITIONS) shouldBe true
    }

    private fun zipAppendTraces(tail: String, suffix: String = "", widened: Boolean = true): Set<List<String>> {
        val operands = if (widened) {
            zipAppendOperands()
        } else {
            "val left = sequenceOf(1) + tail\nval right = sequenceOf(1, 21)"
        }
        val fixture = """
            fun openTail(value: Int) = Unit
            fun innerCheck(value: Int) = true
            fun outerCheck(value: Int) = true
            fun innerProject(left: Int, right: Int) = left
            fun outerProject(left: Int, right: Int) = left
            val mode = kotlin.random.Random.nextInt()
            val tail = $tail
            $operands
            val stage = left.zip(right.filter(::innerCheck), ::innerProject)
                .zip(sequenceOf(100, 101).filter(::outerCheck), ::outerProject)$suffix
        """.trimIndent()
        return compile(fixture, collect = true).schedule.traces()
    }

    @Test
    fun `zip buffering can emit either projected member first`() {
        val result = compile(
            "val stage = sequenceOf(1, 2).zip(sequenceOf(7, 8)) { _, right -> right }.shuffled().take(1)",
            collect = true,
        )
        result.materialized.expressions.map { it.text }.toSet() shouldBe setOf("7", "8")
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
    fun `uses the first running reduction element only as the seed`() {
        val fixture = """
            fun regular() = Registry<(MutableList<Int>) -> Unit>().apply {
                sequenceOf(1, 2).runningReduce { acc, item ->
                    handler = { regular: MutableList<Int> -> regular.clear() }
                    acc + item
                }.toList()
            }
            fun indexed() = Registry<(MutableList<Int>) -> Unit>().apply {
                sequenceOf(1, 2).runningReduceIndexed { _, acc, item ->
                    handler = { indexed: MutableList<Int> -> indexed.clear() }
                    acc + item
                }.toList()
            }
            fun singleton() = Registry<(MutableList<Int>) -> Unit>().apply {
                sequenceOf(1).runningReduce { acc, item ->
                    handler = { impossible: MutableList<Int> -> impossible.clear() }
                    acc + item
                }.toList()
            }
            fun empty() = Registry<(MutableList<Int>) -> Unit>().apply {
                emptySequence<Int>().runningReduce { acc, item ->
                    handler = { empty: MutableList<Int> -> empty.clear() }
                    acc + item
                }.toList()
            }
        """
        names(fixture) shouldBe listOf("regular", "indexed")
        val result = compile("val stage = sequenceOf(1).runningReduce { a, b -> a + b }.take(1)", collect = true)
        result.materialized.expressions.map { it.text } shouldBe listOf("1")
        val withOperation = compile(
            """
            fun add(acc: Int, item: Int) = acc + item
            val stage = sequenceOf(1, 2).runningReduce(::add)
            """,
            collect = true,
        )
        val invocations = withOperation.schedule.invocations()
        invocations.map { it.input?.expression?.text } shouldBe listOf("2")
    }

    @Test
    fun `continues through staged appended and nested right heads after the exact check budget`() {
        val rejected = List(4_200) { 1 }.joinToString()
        val heads = listOf(
            "sequenceOf(7, 8).onEach(::observe).map { it }.take(2)",
            "sequenceOf(7) + sequenceOf(8)",
            "sequenceOf(7, 8).zip(sequenceOf(0, 1)) { value, _ -> value }",
        )
        val fixture = """
            fun accepts(value: Int) = value == 2
            fun observe(value: Int) = Unit
            val left = sequenceOf($rejected, 2, 2).filter(::accepts)
        """.trimIndent()
        val variants = heads.flatMap { right ->
            (1..2).map { limit -> "left.zip($right) { _, value -> value }.take($limit)" }
        }
        val declarations = variants.mapIndexed { index, expression -> "val result$index = $expression" }
        withSequence(fixture + "\n" + declarations.joinToString("\n")) { file, _, sequence ->
            val results = file.declarations.filterIsInstance<KtProperty>().filter { it.name != "left" }
            results.forEachIndexed { index, result ->
                val values = sequence.analyzeCollection(checkNotNull(result.initializer), null)
                val expected = if (index % 2 == 0) setOf("7") else setOf("7", "8")
                values.materialized.expressions.map { it.text }.toSet() shouldBe expected
                (values.peakZipProbes <= MAX_TRACKED_POSITIONS) shouldBe true
            }
        }
    }

    @Test
    fun `tracks unresolved wrapper members through materialization without widening the wrapper`() {
        val fixture = """
            fun unresolved(): Sequence<Int> = error("opaque input")
            val stage = unresolved().zip(sequenceOf(7)).toMutableList()
        """
        val result = compile(fixture, collect = true).materialized
        result.hasUnresolvedInput shouldBe false
        result.hasUnknownOutput shouldBe true
        result.nestedExpressions.map { it.text } shouldBe listOf("7")
        result.origins.unresolvedMembers.map { it.text } shouldBe listOf("unresolved()")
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
    fun `retains an unresolved operand alongside known copied and concatenated callbacks`() {
        val fixture = """
            fun known() = Unit
            fun unknown(): Sequence<() -> Unit> = error("opaque stream")
            fun implicitCallback() = Unit
            fun generate(): (() -> Unit)? = if (kotlin.random.Random.nextBoolean()) ::implicitCallback else null
            fun implicitReceiver() = with(generateSequence(::generate)) {
                val implicitCopy = toList()
                implicitCopy
            }
            fun collections(extra: Iterable<() -> Unit>, pairs: Iterable<Pair<Int, () -> Unit>>) {
                val copy = (sequenceOf(::known) + unknown()).toMutableList()
                val alias: List<() -> Unit> = copy
                val added = listOf(::known) + extra
                val mapped = mapOf(1 to ::known) + pairs
            }
            val stage = 0
        """
        withSequence(fixture) { file, context, _ ->
            val sources = CallbackSources(context, CallbackSchedules(), collectionContents = { it.seed }) { read ->
                read.stableInitializer(context)?.let(::listOf)
            }
            val declarations = file.collectDescendantsOfType<KtProperty>().associateBy { it.name }
            val alias = checkNotNull(declarations.getValue("alias").initializer)
            val emitted = sources.collectionValues(alias)
            emitted.expressions.map { it.text } shouldBe listOf("::known")
            emitted.origins.unresolvedInputs.map { it.text } shouldBe listOf("unknown()")
            val implicit = checkNotNull(declarations.getValue("implicitCopy").initializer)
            sources.containedFunctions(implicit).map { it.name } shouldBe listOf("implicitCallback")
            listOf("added" to "extra", "mapped" to "pairs").forEach { (name, operand) ->
                val expression = checkNotNull(declarations.getValue(name).initializer)
                val call = checkNotNull(expression.getResolvedCall(context))
                sources.retainedArguments(call).map { it.text } shouldBe listOf(operand)
            }
        }
    }

    @Test
    fun `keeps emitted callbacks through wrappers and mutable aliases`() {
        val fixture = """
            fun known() = Unit
            fun generatedCallback() = Unit
            fun generate(): (() -> Unit)? = if (kotlin.random.Random.nextBoolean()) ::generatedCallback else null
            fun observe(value: () -> Unit) { value() }
            fun mixed(extra: Sequence<() -> Unit>) {
                val generated = generateSequence(::generate).toList()
                val mixedCopy = generateSequence(::generate).plus(extra).toList()
                val mutableMixed = generateSequence(::generate).plus(extra).toMutableList()
                val alias = mutableMixed
                val mutableRecorded = extra.toMutableList()
                val added = listOf<() -> Unit>(::known) + generateSequence(::generate).plus(extra)
                val indexed = generateSequence(::generate).onEach(::observe).withIndex().toList()
                val knownIndexed = sequenceOf(::known).withIndex().toList()
            }
            val stage = 0
        """
        withSequence(fixture) { file, context, _ ->
            val sources = CallbackSources(context, CallbackSchedules(), collectionContents = { it.seed }) { read ->
                read.stableInitializer(context)?.let(::listOf)
            }
            val declarations = file.collectDescendantsOfType<KtProperty>().associateBy { it.name }
            fun initializer(name: String) = checkNotNull(declarations.getValue(name).initializer)
            fun contained(name: String) = sources.containedFunctions(initializer(name)).map { it.name }
            assertSoftly {
                contained("generated") shouldBe listOf("generatedCallback")
                contained("mixedCopy") shouldBe listOf("generatedCallback")
                contained("indexed") shouldBe listOf("generatedCallback")
                contained("alias") shouldBe listOf("generatedCallback")
                contained("knownIndexed") shouldBe listOf("known")
                sources.retainedCopyElements(initializer("mutableMixed"))?.map { it.text }?.toSet() shouldBe
                    setOf("::generatedCallback", "extra")
                sources.retainedCopyElements(initializer("mutableRecorded"))?.map { it.text } shouldBe listOf("extra")
                val added = checkNotNull(initializer("added").getResolvedCall(context))
                sources.retainedArguments(added).map { it.text }.toSet() shouldBe setOf(
                    "extra",
                    "::generatedCallback",
                )
            }
        }
    }

    @Test
    fun `keeps recorded operands for eager writes with unresolved elements`() {
        val fixture = """
            fun known() = Unit
            fun opaque(
                next: () -> (() -> Unit)?,
                transform: (() -> Unit) -> (() -> Unit),
                extra: Sequence<() -> Unit>,
                intTransform: (Int) -> Int,
                intPair: (Int, Int) -> Int,
            ) {
                val generatedCopy = generateSequence(next).toMutableList()
                val recordedCopy = extra.toMutableList()
                val mixedCopy = (sequenceOf<Any>(::known) + sequenceOf(1).map(intTransform)).toMutableList()
                val zippedCopy = (sequenceOf<Any>(::known) + sequenceOf(1).zip(sequenceOf(2), intPair)).toMutableList()
                val generatedAdded = listOf<() -> Unit>(::known) + generateSequence(next)
                val generatedTaken = listOf<() -> Unit>(::known) + generateSequence(next).take(1)
                val generated = generateSequence(next)
                val generatedLocal = listOf<() -> Unit>(::known) + generated
                val generatedParenthesized = listOf<() -> Unit>(::known) + (generateSequence(next))
                val mappedAdded = listOf<() -> Unit>(::known) + sequenceOf<() -> Unit>(::known).map(transform)
                val recordedAdded = listOf<() -> Unit>(::known) + extra
                val mappedList = sequenceOf<() -> Unit>(::known).map(transform).toList()
                val keptList = sequenceOf<() -> Unit>(::known).map { it }.toList()
                val unrecordedWindow = (sequenceOf<Any>(::known) +
                    generateSequence(next).take(1).windowed(2, partialWindows = true)).toMutableList()
                val unrecordedZip = (sequenceOf<Any>(::known) +
                    sequenceOf(generateSequence(next).take(1)).flatten()
                        .zip(sequenceOf(2)) { left, _ -> left }).toMutableList()
            }
            val stage = 0
        """
        withSequence(fixture) { file, context, _ ->
            val sources = CallbackSources(context, CallbackSchedules(), collectionContents = { it.seed }) { read ->
                read.stableInitializer(context)?.let(::listOf)
            }
            val declarations = file.collectDescendantsOfType<KtProperty>().associateBy { it.name }
            fun initializer(name: String) = checkNotNull(declarations.getValue(name).initializer)
            fun retained(name: String) = sources.retainedArguments(checkNotNull(initializer(name).getResolvedCall(context)))
                .map { it.text }
                .toSet()
            fun contained(name: String) = sources.containedFunctions(initializer(name)).map { it.name }
            assertSoftly {
                sources.retainedCopyElements(initializer("generatedCopy")) shouldBe null
                sources.retainedCopyElements(initializer("recordedCopy"))?.map { it.text } shouldBe listOf("extra")
                sources.retainedCopyElements(initializer("mixedCopy"))?.map { it.text } shouldBe listOf("::known")
                sources.retainedCopyElements(initializer("zippedCopy"))?.map { it.text } shouldBe listOf("::known")
                sources.retainedCopyElements(initializer("unrecordedWindow")) shouldBe null
                sources.retainedCopyElements(initializer("unrecordedZip")) shouldBe null
                retained("generatedAdded") shouldBe emptySet()
                retained("generatedTaken") shouldBe emptySet()
                retained("generatedLocal") shouldBe emptySet()
                retained("generatedParenthesized") shouldBe emptySet()
                retained("mappedAdded") shouldBe setOf("::known")
                retained("recordedAdded") shouldBe setOf("extra")
                contained("mappedList") shouldBe listOf("known")
                contained("keptList") shouldBe listOf("known")
            }
        }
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
        AvoidMutableCollections(TestConfig("allowPrivateAndLocal" to "true")).compileAndLintWithContext(env, code)
            .mapNotNull { (it.entity.ktElement?.parent as? KtParameter)?.name } shouldBe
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

    @Test
    fun `carries recorded and unrecorded origins through a widened zip tail`() {
        val callbacks = List(80) { "::known" }.joinToString()
        val integers = (1..81).joinToString()
        fun materialize(tail: String) = compile(
            """
            fun known() = Unit
            fun extraSource(): Sequence<() -> Unit> = emptySequence()
            fun generatorSource(): () -> (() -> Unit)? = { null }
            val extra = extraSource()
            val stage = (sequenceOf($callbacks) + $tail).zip(sequenceOf($integers))
            """,
            collect = true,
        ).materialized
        materialize("extra").origins.unresolvedMembers.map { it.text }.toSet() shouldBe setOf("extraSource()")
        materialize("generateSequence(generatorSource())").hasUnrecordedOrigin shouldBe true
    }

    private fun zipIterator(
        context: BindingContext,
        schedules: CallbackSchedules<KtFunction>,
        summarize: (SequenceCallbacks.Producer, Int?, Boolean) -> SequenceCallbacks.Compilation =
            { _, _, _ -> error("the source has a modeled cursor") },
    ): SequenceZipIterator = SequenceZipIterator(
        context = context,
        schedules = schedules,
        bind = { schedule, _ -> schedule },
        summarize = summarize,
        zipTransform = { _, _, _ -> error("the pair has no transform") },
    )

    private fun zipTrace(expression: String): Set<List<String>> {
        val result = compile(
            """
            fun leftProbe(value: Any) = true
            fun rightProbe(value: Any) = true
            fun leftBuffer(value: Any) = Unit
            fun receive(value: Int) = value
            fun reject(value: Int): Int? = null
            fun rightBuffer(value: Any) = Unit
            fun leftNext(value: Any) = Unit
            fun rightNext(value: Any) = Unit
            fun project(left: Any, right: Any) = right
            fun observe(value: Any) = Unit
            val stage = $expression
            """,
            collect = true,
        )
        return result.schedule.traces()
    }

    private fun SequenceSchedule.traces(
        label: (CallbackSchedule.Invoke<KtFunction>) -> String = { checkNotNull(it.body.name) },
    ): Set<List<String>> = fold(
        skip = setOf(emptyList()),
        pending = emptySet(),
        invoke = { setOf(listOf(label(it))) },
        choice = { it.flatten().toSet() },
        chain = { before, after -> before.flatMap { prefix -> after.map { prefix + it } }.toSet() },
        repeat = { traces -> traces + traces.map { it + it } + setOf(emptyList()) },
    )

    private fun SequenceSchedule.observations(): Set<Int> = fold(
        skip = setOf(0),
        pending = setOf(0),
        invoke = { setOf(if (it.body.name == "observe") 1 else 0) },
        choice = { it.flatten().toSet() },
        chain = { before, after -> before.flatMap { prefix -> after.map { prefix + it } }.toSet() },
        repeat = { values -> values + values.map { it * 2 } + 0 },
    )

    private fun compile(
        source: String,
        reconnect: Boolean = false,
        collect: Boolean = false,
        limit: Int? = null,
    ): SequenceCallbacks.Compilation = withSequence(source, reconnect) { file, _, sequence ->
        val value = checkNotNull(stage(file).initializer)
        if (collect) sequence.analyzeCollection(value, limit) else sequence.analyze(value)
    }

    private fun stage(file: KtFile): KtProperty = file.declarations.last() as KtProperty

    private fun <T> withSequence(
        source: String,
        reconnect: Boolean = false,
        collectionContents: CollectionRead = { null },
        inspect: (KtFile, BindingContext, SequenceCallbacks) -> T,
    ): T {
        val file = compileContentForTest(source)
        val context = env.getContextForPaths(listOf(file))
        val sequence = SequenceCallbacks(
            context,
            CallbackSchedules(),
            functions = { callback ->
                callback.callbackFunction(context)?.let { CallbackTargets(setOf(CallbackTarget(it)), false) } ?: UNKNOWN_TARGET
            },
            inputs = { value ->
                if (value is KtNameReferenceExpression) {
                    val descriptor = value.referencedVariable(context)
                    val declaration = descriptor?.let(DescriptorToSourceUtils::descriptorToDeclaration) as? KtProperty
                    if (reconnect && declaration?.name == "original") {
                        file.declarations.filterIsInstance<KtProperty>()
                            .filter { it.name != "result" }.mapNotNull { it.initializer }
                    } else {
                        listOfNotNull(declaration?.initializer)
                    }
                } else {
                    value.callbackInputs(false, context)
                }
            },
            collectionContents = collectionContents,
        )
        return inspect(file, context, sequence)
    }

    private fun names(code: String): List<String?> =
        AvoidMutableCollections(TestConfig("allowPrivateAndLocal" to "true"))
            .compileAndLintWithContext(env, REGISTRY + code.trimIndent())
            .mapNotNull { (it.entity.ktElement?.parent as? KtParameter)?.name }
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
