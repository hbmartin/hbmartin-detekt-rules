package me.haroldmartin.detektrules

import io.github.detekt.test.utils.compileContentForTest
import io.gitlab.arturbosch.detekt.rules.KotlinCoreEnvironmentTest
import io.gitlab.arturbosch.detekt.test.TestConfig
import io.gitlab.arturbosch.detekt.test.compileAndLintWithContext
import io.gitlab.arturbosch.detekt.test.getContextForPaths
import io.kotest.matchers.shouldBe
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreEnvironment
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.resolve.DescriptorToSourceUtils
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout

@KotlinCoreEnvironmentTest
internal class SequenceZipPhaseReviewTest(private val env: KotlinCoreEnvironment) {
    @Test
    fun `running reductions pull during the zip check and only once per pair`() {
        val left = "sequenceOf(1, 2).onEach(::upstream).runningReduce(::reduce)"
        val indexed = "sequenceOf(1, 2).onEach(::upstream).runningReduceIndexed(::reduceIndexed)"
        val cases = mapOf(
            "$left.zip(emptySequence<Int>())" to listOf("upstream"),
            "$left.zip(sequenceOf(0))" to listOf("upstream", "upstream", "reduce"),
            "$indexed.zip(sequenceOf(0))" to listOf("upstream", "upstream", "reduceIndexed"),
            "$left.zip(sequenceOf(0)).take(1)" to listOf("upstream"),
            "$left.zip(sequenceOf(0, 0)).take(2)" to listOf("upstream", "upstream", "reduce"),
            "emptySequence<Int>().zip($left)" to emptyList(),
        )
        cases.forEach { (expression, expected) ->
            compile(expression).schedule.traces() shouldBe setOf(expected)
        }
    }

    @Test
    fun `widened running reduction uses seed check once and operation on later checks`() {
        val file = compileContentForTest(
            """
            fun upstream(item: Int) = Unit
            fun reduce(acc: Int, item: Int) = acc + item
            val value = 1
            """,
        )
        val context = env.getContextForPaths(listOf(file))
        val functions = file.declarations.filterIsInstance<KtNamedFunction>().associateBy { it.name }
        val expression = checkNotNull(file.declarations.filterIsInstance<KtProperty>().single().initializer)
        val element = SequenceCallbacks.Element(expression, isSpread = false)
        val schedules = CallbackSchedules<KtFunction>()
        val iterator = SequenceZipIterator(
            context = context,
            schedules = schedules,
            bind = { schedule, _ -> schedule },
            summarize = { _, _, _ -> error("the source has a modeled cursor") },
            zipTransform = { _, _, _ -> error("the pair has no transform") },
        )
        val left = runningReduction(
            source = SequenceZipIterator.Cursor.Values(listOf(element, element)),
            upstream = schedules.invoke(functions.getValue("upstream")),
            operation = schedules.invoke(functions.getValue("reduce")),
        )
        val right = SequenceZipIterator.Cursor.Values(listOf(element))
        val first = iterator.summarizePair(left, right).single { it.ready != null }
        first.effects.traces() shouldBe setOf(listOf("upstream"))
        val seed = checkNotNull(first.ready)
        seed.effects shouldBe CallbackSchedule.Skip

        val after = checkNotNull(seed.after as? SequenceZipIterator.Cursor.Zip)
        val stopped = iterator.checkPair(after.left, after.right)
        stopped.all { it.ready == null } shouldBe true
        stopped.flatMap { it.effects.traces() }.toSet().contains(listOf("upstream", "reduce")) shouldBe true

        val noPair = iterator.summarizePair(left, SequenceZipIterator.Cursor.End)
        noPair.all { it.ready == null } shouldBe true
        noPair.flatMap { it.effects.invokedBodies() }.map { it.name }.toSet() shouldBe setOf("upstream")
    }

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
    fun `reordered zip replays at most its producer positions including duplicates and rejection`() {
        val cases = mapOf(
            "first.zip(second).shuffled().take(2).onEach(::observe)" to 1L,
            "(first + first).zip(second + second).shuffled().take(3).onEach(::observe)" to 2L,
            "first.zip(second).shuffled().onEach(::observe).filter { false }.take(2)" to 1L,
            "sequenceOf(${List(40) { 1 }.joinToString()}).zip(unknown()).shuffled().take(45).onEach(::observe)" to 40L,
        )
        cases.forEach { (expression, maximum) ->
            compile(expression).schedule.maximumObservations() shouldBe maximum
        }
    }

    @Test
    fun `very large buffered zip with no downstream progress stays compact`() {
        val count = Int.MAX_VALUE.toLong()
        val result = compile(
            "unknown().take($count).zip(unknown()).shuffled().onEach(::observe).filter { false }.take(2)",
        )
        result.schedule.maximumObservations() shouldBe count
        (result.requests < 10_000) shouldBe true
    }

    @Test
    @Timeout(45)
    fun `bounds work for advancing take counts on large reordered zips`() {
        listOf(4_096, Int.MAX_VALUE).forEach { count ->
            val result = compile(
                "unknown().take($count).zip(unknown()).shuffled().take($count).onEach(::observe)",
            )
            result.schedule.maximumObservations() shouldBe count.toLong()
            (result.requests < 10_000) shouldBe true
            (result.replayEmissions in 1..10_000) shouldBe true
        }
    }

    @Test
    @Timeout(45)
    fun `summarized replay honors a small take while retaining earlier pair effects`() {
        val count = Int.MAX_VALUE
        val result = compile(
            "unknown().take($count).zip(unknown()).shuffled().take($count).onEach(::before)" +
                ".filter { kotlin.random.Random.nextBoolean() }.take(2).onEach(::observe)",
        )
        result.schedule.maximumObservations("before") shouldBe count.toLong()
        result.schedule.maximumObservations() shouldBe 2L
        (result.replayEmissions in 1..10_000) shouldBe true
    }

    // Only a small take remains after the replay budget is spent, so nothing can be summarized. The exact replay
    // keeps its memo key and one shared frontier. This bounds the cost near the exact replay, not the budget.
    @Test
    @Timeout(45)
    fun `keeps exact replay shared when only a small take outlasts the budget`() {
        mapOf(1_000 to 50_000, Int.MAX_VALUE to 28_000).forEach { (count, bound) ->
            val result = compile(
                "unknown().take($count).zip(unknown()).shuffled()" +
                    ".filter { kotlin.random.Random.nextBoolean() }.take(30).onEach(::observe)",
            )
            result.schedule.maximumObservations() shouldBe 30L
            (result.replayEmissions in 1..bound) shouldBe true
        }
        val mixed = compile(
            "unknown().take(1000).zip(unknown()).shuffled().take(1000).onEach(::before)" +
                ".filter { kotlin.random.Random.nextBoolean() }.take(30).onEach(::observe)",
        )
        mixed.schedule.maximumObservations("before") shouldBe 1_000L
        mixed.schedule.maximumObservations() shouldBe 30L
        (mixed.replayEmissions in 1..64_000) shouldBe true
    }

    @Test
    fun `keeps finite replay effects separate from the invocation index`() {
        val schedules = CallbackSchedules<String>()
        val observe = schedules.invoke("observe")
        val finite = schedules.boundedRepeat(observe, 5)
        val indexed = schedules.choice(listOf(observe, schedules.invoke("indexOnly")))
        val replay = schedules.replay(schedules.chain(schedules.invoke("open"), finite), indexed, 5)
        val copied = schedules.map(replay) { schedules.invoke(it.body) }
        val traces = copied.fold(
            skip = setOf(emptyList()),
            pending = emptySet(),
            invoke = { setOf(listOf(it.body)) },
            choice = { it.flatten().toSet() },
            chain = { before, after -> before.flatMap { prefix -> after.map { prefix + it } }.toSet() },
            repeat = { error("finite replay must not use an unbounded repetition") },
        )
        traces shouldBe (0..5).map { listOf("open") + List(it) { "observe" } }.toSet()
        copied.invokedBodies() shouldBe setOf("open", "observe")
        schedules.boundedRepeat(observe, 0) shouldBe CallbackSchedule.Skip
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
        val findings = AvoidMutableCollections(TestConfig("allowPrivateAndLocal" to "true"))
            .compileAndLintWithContext(env, code)
            .mapNotNull { (it.entity.ktElement?.parent as? KtParameter)?.name }
        findings shouldBe listOf("installed", "collected")
    }

    @Test
    fun `limits combined demand paths without widening the producer bound`() {
        val result = compile(
            "unknown().take(130).zip(unknown()).shuffled().onEach(::observe)" +
                ".filter { kotlin.random.Random.nextBoolean() }.take(70)" +
                ".filter { kotlin.random.Random.nextBoolean() }.take(66)",
        )
        result.schedule.maximumObservations() shouldBe 130L
        (result.requests < 50_000) shouldBe true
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
        AvoidMutableCollections(TestConfig("allowPrivateAndLocal" to "true"))
            .compileAndLintWithContext(env, code)
            .mapNotNull { (it.entity.ktElement?.parent as? KtParameter)?.name }

    private fun runningReduction(
        source: SequenceZipIterator.Cursor,
        upstream: SequenceSchedule,
        operation: SequenceSchedule,
    ): SequenceZipIterator.Cursor.Staged {
        val sourceWithEffect = SequenceZipIterator.Cursor.Staged(
            source = source,
            step = SequenceCallbacks.Step.Preserve(upstream, isFilter = false),
            hasEffects = true,
        )
        val transform = SequenceCallbacks.Step.Transform(
            alternatives = setOf(SequenceCallbacks.Transformation(operation, setOf(SequenceCallbacks.Output.Input))),
            isFlattening = false,
            isNullDropping = false,
        )
        return SequenceZipIterator.Cursor.Staged(
            source = sourceWithEffect,
            step = SequenceCallbacks.Step.RunningReduce(transform),
            hasEffects = true,
        )
    }

    private fun compile(expression: String): SequenceCallbacks.Compilation {
        val file = compileContentForTest(
            """
            fun upstream(item: Int) = Unit
            fun reduce(acc: Int, item: Int) = acc + item
            fun reduceIndexed(index: Int, acc: Int, item: Int) = index + acc + item
            fun before(item: Any) = Unit
            fun observe(item: Any) = Unit
            fun unknown(): Sequence<Int> = error("opaque")
            val first = sequenceOf(1)
            val second = sequenceOf(7)
            val stage = $expression
            """,
        )
        val context = env.getContextForPaths(listOf(file))
        val sequences = SequenceCallbacks(
            context = context,
            schedules = CallbackSchedules(),
            functions = { callback ->
                val function = callback.callbackFunction(context)
                function?.let { CallbackTargets(setOf(CallbackTarget(it)), false) } ?: UNKNOWN_TARGET
            },
            inputs = { value ->
                if (value is KtNameReferenceExpression) {
                    val descriptor = value.referencedVariable(context)
                    val source = descriptor?.let(DescriptorToSourceUtils::descriptorToDeclaration) as? KtProperty
                    listOfNotNull(source?.initializer)
                } else {
                    value.callbackInputs(isContained = false, context)
                }
            },
        )
        val stage = file.declarations.filterIsInstance<KtProperty>().single { it.name == "stage" }
        return sequences.analyzeCollection(checkNotNull(stage.initializer), take = null)
    }

    private fun SequenceSchedule.traces(): Set<List<String?>> = fold(
        skip = setOf(emptyList()),
        pending = emptySet(),
        invoke = { setOf(listOf(it.body.name)) },
        choice = { it.flatten().toSet() },
        chain = { before, after -> before.flatMap { prefix -> after.map { prefix + it } }.toSet() },
        repeat = { error("a finite reduction test cannot repeat a schedule") },
    )

    private fun SequenceSchedule.maximumObservations(name: String = "observe"): Long = fold(
        skip = 0L,
        pending = 0L,
        invoke = { if (it.body.name == name) 1L else 0L },
        choice = { it.maxOrNull() ?: 0L },
        chain = { before, after ->
            if (before == Long.MAX_VALUE || after == Long.MAX_VALUE) Long.MAX_VALUE else before + after
        },
        repeat = { if (it == 0L) 0L else Long.MAX_VALUE },
    )
}
