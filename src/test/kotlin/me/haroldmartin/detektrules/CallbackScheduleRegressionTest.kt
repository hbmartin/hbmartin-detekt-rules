package me.haroldmartin.detektrules

import io.gitlab.arturbosch.detekt.rules.KotlinCoreEnvironmentTest
import io.gitlab.arturbosch.detekt.test.TestConfig
import io.gitlab.arturbosch.detekt.test.compileAndLintWithContext
import io.kotest.matchers.shouldBe
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreEnvironment
import org.jetbrains.kotlin.psi.KtParameter
import org.junit.jupiter.api.Test

@KotlinCoreEnvironmentTest
internal class CallbackScheduleRegressionTest(private val env: KotlinCoreEnvironment) {
    private val config = TestConfig("allowPrivateAndLocal" to "true")

    @Test
    fun `follows sequence emissions and producer boundaries`() {
        val code = """
        class Registry<T>(var handler: T? = null)

        fun sortedBuffer() = Registry<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { sortFirst: MutableList<Int> -> sortFirst.clear() }
            val next = { sortSecond: MutableList<Int> -> sortSecond.clear() }
            val selector = { sortSelector: MutableList<Int> -> sortSelector.clear() }
            sequenceOf(2, 1).map { handler = cb; cb = next; it }
                .sortedBy { cb = selector; it }.toList()
        }
        fun throughMaterialization() = Registry<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { eagerFirst: MutableList<Int> -> eagerFirst.clear() }
            val next = { eagerSecond: MutableList<Int> -> eagerSecond.clear() }
            val later = { afterMaterializing: MutableList<Int> -> afterMaterializing.clear() }
            val materialized = sequenceOf(1, 2).map { handler = cb; it }.asIterable()
                .map { cb = next; it }
            materialized.forEach { cb = later }
        }
        fun foldInterleaves() = Registry<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { foldFirst: MutableList<Int> -> foldFirst.clear() }
            val next = { foldSecond: MutableList<Int> -> foldSecond.clear() }
            sequenceOf(1, 2).map { handler = cb; it }.fold(Unit) { _, _ -> cb = next }
        }
        fun mixedTerminal(flag: Boolean, unknown: (Int) -> Unit) = Registry<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { mixedFirst: MutableList<Int> -> mixedFirst.clear() }
            val stage = { mixedStage: MutableList<Int> -> mixedStage.clear() }
            val terminal = { mixedTerminal: MutableList<Int> -> mixedTerminal.clear() }
            val action: (Int) -> Unit = if (flag) ({ _ -> cb = terminal }) else unknown
            sequenceOf(1).map { cb = stage; it }.forEach(action)
            handler = cb
        }
        fun knownTerminal(flag: Boolean) = Registry<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { knownFirst: MutableList<Int> -> knownFirst.clear() }
            val stage = { knownStage: MutableList<Int> -> knownStage.clear() }
            val next = { knownTerminal: MutableList<Int> -> knownTerminal.clear() }
            val other = { knownOther: MutableList<Int> -> knownOther.clear() }
            val action: (Int) -> Unit = if (flag) ({ _ -> cb = next }) else ({ _ -> cb = other })
            sequenceOf(1).map { cb = stage; it }.forEach(action)
            handler = cb
        }
        fun nestedRepeat() = Registry<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { flatBefore: MutableList<Int> -> flatBefore.clear() }
            val reset = { flatInitial: MutableList<Int> -> flatInitial.clear() }
            val next = { flatSecond: MutableList<Int> -> flatSecond.clear() }
            sequenceOf(1).flatMap {
                cb = reset
                sequenceOf(1, 2).map { item -> handler = cb; cb = next; item }
            }.toList()
        }
        fun opaqueMap(replace: (Sequence<Int>) -> Sequence<Int>) = Registry<(MutableList<Int>) -> Unit>().apply {
            val inner = sequenceOf(1).map {
                handler = { opaqueNested: MutableList<Int> -> opaqueNested.clear() }
                it
            }
            sequenceOf(inner).map(replace).flatten().toList()
        }
        fun knownMap() = Registry<(MutableList<Int>) -> Unit>().apply {
            val inner = sequenceOf(1).map {
                handler = { replacedNested: MutableList<Int> -> replacedNested.clear() }
                it
            }
            sequenceOf(inner).map { emptySequence<Int>() }.flatten().toList()
        }
        fun ordinaryFlatten() = Registry<(MutableList<Int>) -> Unit>().apply {
            val inner = sequenceOf(1).map {
                handler = { flattenControl: MutableList<Int> -> flattenControl.clear() }
                it
            }
            sequenceOf(inner).filter { true }.flatten().toList()
        }
        fun eagerTake() = Registry<(MutableList<Int>) -> Unit>().apply {
            sequenceOf(1).map { handler = { eagerTake: MutableList<Int> -> eagerTake.clear() }; it }.asIterable().take(1)
        }
        fun lazyTake() = Registry<(MutableList<Int>) -> Unit>().apply {
            val unused = sequenceOf(1).map { handler = { lazyTake: MutableList<Int> -> lazyTake.clear() }; it }.take(1)
        }

        fun nestedRepeatThroughAdapter() = Registry<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { adaptedBefore: MutableList<Int> -> adaptedBefore.clear() }
            val reset = { adaptedInitial: MutableList<Int> -> adaptedInitial.clear() }
            val next = { adaptedSecond: MutableList<Int> -> adaptedSecond.clear() }
            sequenceOf(1).flatMap {
                cb = reset
                sequenceOf(1, 2).map { item -> handler = cb; cb = next; item }.asIterable().asSequence()
            }.toList()
            cb = { adaptedAfter: MutableList<Int> -> adaptedAfter.clear() }
        }
        fun nestedRepeatWithLaterWrite() = Registry<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { laterBefore: MutableList<Int> -> laterBefore.clear() }
            val reset = { laterInitial: MutableList<Int> -> laterInitial.clear() }
            val next = { laterSecond: MutableList<Int> -> laterSecond.clear() }
            sequenceOf(1).flatMap {
                cb = reset
                sequenceOf(1, 2).map { item -> handler = cb; cb = next; item }
            }.toList()
            cb = { afterConsumption: MutableList<Int> -> afterConsumption.clear() }
        }

        fun alwaysReplace(): (Sequence<Int>) -> Sequence<Int> = { emptySequence() }

        fun opaqueMapThatDiscards() = Registry<(MutableList<Int>) -> Unit>().apply {
            val inner = sequenceOf(1).map {
                handler = { opaqueDiscarded: MutableList<Int> -> opaqueDiscarded.clear() }
                it
            }
            sequenceOf(inner).map(alwaysReplace()).flatten().toList()
        }

        fun flattenBranchCorrelation(flag: Boolean) = Registry<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { branchBefore: MutableList<Int> -> branchBefore.clear() }
            val left = { branchLeft: MutableList<Int> -> branchLeft.clear() }
            val right = { branchRight: MutableList<Int> -> branchRight.clear() }
            val emitting = sequenceOf(1).map {
                cb = left
                sequenceOf(1).map { item -> handler = cb; item }.asIterable().asSequence()
            }
            val empty = sequenceOf(1).map { cb = right; emptySequence<Int>() }
            val choice = if (flag) emitting else empty
            choice.flatten().toList()
        }
        fun zeroTake() = Registry<(MutableList<Int>) -> Unit>().apply {
            sequenceOf(1).map { handler = { zeroTake: MutableList<Int> -> zeroTake.clear() }; it }.asIterable().take(0)
        }
        """
        names(code) shouldBe listOf(
            "sortFirst", "sortSecond", "eagerFirst", "eagerSecond", "foldFirst", "foldSecond", "mixedFirst", "mixedStage",
            "mixedTerminal", "knownFirst", "knownTerminal", "knownOther", "flatInitial", "flatSecond",
            "flattenControl", "eagerTake", "adaptedInitial", "adaptedSecond", "laterInitial",
            "laterSecond", "branchLeft",
        )
    }

    @Test
    fun `keeps indirect writes specific to the invocation`() {
        val code = """
        class Registry<T>(var handler: T? = null)

        fun operatorCall() = Registry<(MutableList<Int>) -> Unit>().apply {
            class Installer {
                operator fun invoke() { handler = { callSugar: MutableList<Int> -> callSugar.clear() } }
            }
            val install = Installer()
            install()
        }
        fun explicitOperatorCall() = Registry<(MutableList<Int>) -> Unit>().apply {
            class Installer {
                operator fun invoke() { handler = { explicitCall: MutableList<Int> -> explicitCall.clear() } }
            }
            val install = Installer()
            install.invoke()
        }
        fun indirectCallSites() = Registry<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { indirectInitial: MutableList<Int> -> indirectInitial.clear() }
            val first = { indirectFirst: MutableList<Int> -> indirectFirst.clear() }
            val second = { indirectSecond: MutableList<Int> -> indirectSecond.clear() }
            var action: () -> Unit = { cb = first }
            fun dispatch() { action() }
            dispatch()
            action = { cb = second }
            dispatch()
            handler = cb
        }
        fun directCallSites() = Registry<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { directInitial: MutableList<Int> -> directInitial.clear() }
            val first = { directFirst: MutableList<Int> -> directFirst.clear() }
            val second = { directSecond: MutableList<Int> -> directSecond.clear() }
            var action: () -> Unit = { cb = first }
            action()
            action = { cb = second }
            action()
            handler = cb
        }
        """
        names(code) shouldBe listOf(
            "callSugar", "explicitCall", "indirectSecond", "directSecond",
        )
    }

    @Test
    fun `does not treat a revisited exact alias as an unknown callback`() {
        val code = """
        class Registry<T>(var handler: T? = null)

        fun loopAlias(flag: Boolean) = Registry<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { loopStale: MutableList<Int> -> loopStale.clear() }
            val next = { loopNext: MutableList<Int> -> loopNext.clear() }
            var action: () -> Unit = { cb = next }
            for (i in 1..2) { action = if (flag) action else ({ cb = next }) }
            action()
            handler = cb
        }
        fun loopOpaque(flag: Boolean, unknown: () -> Unit) = Registry<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { opaqueStale: MutableList<Int> -> opaqueStale.clear() }
            val next = { opaqueNext: MutableList<Int> -> opaqueNext.clear() }
            var action: () -> Unit = { cb = next }
            for (i in 1..2) { action = if (flag) action else unknown }
            action()
            handler = cb
        }
        """
        names(code) shouldBe listOf("loopNext", "opaqueStale", "opaqueNext")
    }

    @Test
    fun `projects map values and resolves the effective enum entry getter`() {
        val code = """
        enum class Mode {
            FRESH {
                override val pending: MutableList<() -> Unit>
                    get() = mutableListOf()
            },
            BACKED;
            open val pending = mutableListOf<() -> Unit>()
        }
        class Registry<T>(var handler: T? = null, val mode: Mode)

        fun enumFresh() = Registry<(MutableList<Int>) -> Unit>(mode = Mode.FRESH).apply {
            mode.pending.add { handler = { enumFresh: MutableList<Int> -> enumFresh.clear() } }
        }
        fun enumBacked() = Registry<(MutableList<Int>) -> Unit>(mode = Mode.BACKED).apply {
            mode.pending.add { handler = { enumBacked: MutableList<Int> -> enumBacked.clear() } }
        }
        fun unknownEnum(mode: Mode) = Registry<(MutableList<Int>) -> Unit>(mode = mode).apply {
            this.mode.pending.add { handler = { unknownEnum: MutableList<Int> -> unknownEnum.clear() } }
        }
        fun boundMapKey() =
            ({ mapKey: MutableList<Int> -> mapKey.clear() } to 1).let { (cb, _) ->
                val harmless = { _: List<Int> -> }
                val map = mapOf(cb to harmless)
                cb.let(map::get)
            }
        fun boundMapValue() =
            ({ mapValue: MutableList<Int> -> mapValue.clear() } to 1).let { (cb, _) ->
                val map = mapOf("key" to cb)
                "key".let(map::get)
            }
        fun insertedMapValue() =
            ({ insertedValue: MutableList<Int> -> insertedValue.clear() } to 1).let { (cb, _) ->
                val map = mutableMapOf<String, (MutableList<Int>) -> Unit>()
                map["key"] = cb
                val alias = map
                "key".let(alias::get)
            }
        fun computedMapValue() =
            ({ computedValue: MutableList<Int> -> computedValue.clear() } to 1).let { (cb, _) ->
                val map = mutableMapOf<String, (MutableList<Int>) -> Unit>()
                map.getOrPut("key") { cb }
                "key".let(map::get)
            }
        fun boundListValue() =
            (listOf { listValue: MutableList<Int> -> listValue.clear() } to 1).let { (actions, _) -> 0.let(actions::get) }

        fun typedBoundMapKey() =
            ({ typedMapKey: MutableList<Int> -> typedMapKey.clear() } to 1).let { (cb, _) ->
                val harmless: (MutableList<Int>) -> Unit = { }
                val map = mapOf(cb to harmless)
                cb.let(map::get)
            }
        fun explicitMapSignature() =
            ({ explicitMapKey: MutableList<Int> -> explicitMapKey.clear() } to 1).let { (cb, _) ->
                val harmless = { _: List<Int> -> }
                val map: Map<(MutableList<Int>) -> Unit, (MutableList<Int>) -> Unit> = mapOf(cb to harmless)
                cb.let(map::get)
            }
        """
        names(code) shouldBe listOf(
            "enumBacked", "mapValue", "insertedValue", "computedValue", "listValue",
        )
    }

    @Test
    fun `visits each interned schedule node once per evaluation`() {
        val schedules = CallbackSchedules<Int>()
        val sizes = listOf(64, 128, 256)
        sizes.forEach { size ->
            val leaves = (1..size).map { schedules.invoke(it) }
            val pipeline = leaves.reduce(schedules::chain)
            val interned = leaves.reduce(schedules::chain)
            (pipeline === interned) shouldBe true

            val visited = mutableListOf<Int>()
            pipeline.fold(
                skip = 0,
                pending = 0,
                invoke = { visited.add(it.body); 1 },
                choice = { it.sum() },
                chain = Int::plus,
                repeat = { it },
            ) shouldBe size
            visited shouldBe (1..size).toList()

            visited.clear()
            schedules.chain(pipeline, pipeline).fold(
                skip = 0,
                pending = 0,
                invoke = { visited.add(it.body); 1 },
                choice = { it.sum() },
                chain = Int::plus,
                repeat = { it },
            ) shouldBe 2 * size
            visited shouldBe (1..size).toList()
        }
    }

    private fun names(code: String): List<String?> =
        AvoidMutableCollections(config).compileAndLintWithContext(env, code)
            .mapNotNull { (it.entity.ktElement?.parent as? KtParameter)?.name }
}
