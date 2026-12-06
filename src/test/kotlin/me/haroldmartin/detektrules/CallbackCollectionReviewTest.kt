package me.haroldmartin.detektrules

import io.gitlab.arturbosch.detekt.rules.KotlinCoreEnvironmentTest
import io.gitlab.arturbosch.detekt.test.TestConfig
import io.gitlab.arturbosch.detekt.test.compileAndLintWithContext
import io.kotest.matchers.shouldBe
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreEnvironment
import org.jetbrains.kotlin.psi.KtParameter
import org.junit.jupiter.api.Test

@KotlinCoreEnvironmentTest
internal class CallbackCollectionReviewTest(private val env: KotlinCoreEnvironment) {
    @Test
    fun `uses contents after helper calls indexed insertions and materialization`() {
        val code = """
        class Registry<T>(var handler: T? = null, var actions: List<() -> Unit> = emptyList())
        fun helperParameter() = Registry<(MutableList<Int>) -> Unit>().apply {
            fun fill(target: MutableList<Int>) { target.add(1) }
            val values = mutableListOf<Int>()
            fill(values)
            values.forEach { handler = { afterHelper: MutableList<Int> -> afterHelper.clear() } }
        }
        fun helperAlias() = Registry<(MutableList<Int>) -> Unit>().apply {
            fun fill(target: MutableList<Int>, count: Int) { target.add(count) }
            val pristine = mutableListOf<Int>()
            val filled = mutableListOf<Int>()
            val alias = filled
            fill(count = 1, target = alias)
            pristine.forEach { handler = { unrelated: MutableList<Int> -> unrelated.clear() } }
            filled.forEach { handler = { namedAlias: MutableList<Int> -> namedAlias.clear() } }
        }
        fun indexedInsert() = Registry<(MutableList<Int>) -> Unit>().apply {
            val queue = mutableListOf<() -> Unit>({})
            queue.add(0) { handler = { inserted: MutableList<Int> -> inserted.clear() } }
            queue.take(1).forEach { it() }
        }
        fun indexedBulkInsert() = Registry<(MutableList<Int>) -> Unit>().apply {
            val queue = mutableListOf<() -> Unit>({})
            queue.addAll(0, listOf({ handler = { insertedBulk: MutableList<Int> -> insertedBulk.clear() } }))
            queue.take(1).forEach { it() }
        }
        fun unknownIndex(index: Int) = Registry<(MutableList<Int>) -> Unit>().apply {
            val q = mutableListOf(1, 2)
            q.removeAt(index)
            q.asSequence().take(1).mapTo(mutableListOf<Int>()) {
                if (it == 2) handler = { survivesRemoval: MutableList<Int> -> survivesRemoval.clear() }
                it
            }
        }
        fun optionalBulk(flag: Boolean) = Registry<(MutableList<Int>) -> Unit>().apply {
            val q = mutableListOf(1)
            q.addAll(if (flag) listOf(2) else emptyList())
            var cb: (MutableList<Int>) -> Unit = {}
            q.asSequence().mapTo(mutableListOf<Int>()) {
                if (it == 1) cb = { firstBulk: MutableList<Int> -> firstBulk.clear() }
                else cb = { secondBulk: MutableList<Int> -> secondBulk.clear() }
                it
            }
            handler = cb
        }
        fun withSnapshot() = Registry<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { removedMaterialized: MutableList<Int> -> removedMaterialized.clear() }
            val old: () -> Unit = { handler = cb }
            val callbacks = sequenceOf(old).toMutableList()
            callbacks.clear()
            val added: (MutableList<Int>) -> Unit = { afterMaterialized: MutableList<Int> -> afterMaterialized.clear() }
            callbacks.add { handler = added }
            actions = callbacks
        }
        fun withSnapshotIteration() = Registry<(MutableList<Int>) -> Unit>().apply {
            val callbacks = sequenceOf<() -> Unit>({ handler = { removedByClear: MutableList<Int> -> removedByClear.clear() } })
                .toMutableList()
            callbacks.clear()
            callbacks.add { handler = { appendedToSnapshot: MutableList<Int> -> appendedToSnapshot.clear() } }
            callbacks.forEach { it() }
        }
        """
        names(code) shouldBe listOf(
            "afterHelper",
            "namedAlias",
            "inserted",
            "insertedBulk",
            "survivesRemoval",
            "firstBulk",
            "secondBulk",
            "afterMaterialized",
            "appendedToSnapshot",
        )
    }

    @Test
    fun `widens uncertain positions but preserves exact order`() {
        val code = """
        class Registry<T>(var handler: T? = null)
        fun unknownRemoval(index: Int) = Registry<(MutableList<Int>) -> Unit>().apply {
            val q = mutableListOf(1, 2)
            q.removeAt(index)
            var cb: (MutableList<Int>) -> Unit = {}
            q.asSequence().take(1).mapTo(mutableListOf<Int>()) {
                if (it == 2) cb = { visibleTwo: MutableList<Int> -> visibleTwo.clear() }
                else cb = { visibleOne: MutableList<Int> -> visibleOne.clear() }
                it
            }
            handler = cb
        }
        fun knownRemoval() = Registry<(MutableList<Int>) -> Unit>().apply {
            val q = mutableListOf(1, 2)
            q.removeAt(0)
            var cb: (MutableList<Int>) -> Unit = {}
            q.asSequence().take(1).mapTo(mutableListOf<Int>()) {
                if (it == 2) cb = { knownTwo: MutableList<Int> -> knownTwo.clear() }
                else cb = { knownOne: MutableList<Int> -> knownOne.clear() }
                it
            }
            handler = cb
        }
        fun possibleBulk(flag: Boolean) = Registry<(MutableList<Int>) -> Unit>().apply {
            val q = mutableListOf(1)
            q.addAll(if (flag) listOf(2) else listOf<Int>())
            var cb: (MutableList<Int>) -> Unit = {}
            q.asSequence().mapTo(mutableListOf<Int>()) {
                if (it == 1) cb = { possibleFirst: MutableList<Int> -> possibleFirst.clear() }
                else cb = { possibleSecond: MutableList<Int> -> possibleSecond.clear() }
                it
            }
            handler = cb
        }
        fun exactIndexed() = Registry<(MutableList<Int>) -> Unit>().apply {
            val q = mutableListOf(1)
            q.add(0, 2)
            var cb: (MutableList<Int>) -> Unit = {}
            q.asSequence().mapTo(mutableListOf<Int>()) {
                if (it == 1) cb = { actualFinal: MutableList<Int> -> actualFinal.clear() }
                else cb = { actualFirst: MutableList<Int> -> actualFirst.clear() }
                it
            }
            handler = cb
        }
        """
        names(code) shouldBe listOf(
            "visibleTwo",
            "visibleOne",
            "knownTwo",
            "possibleFirst",
            "possibleSecond",
            "actualFinal",
        )
    }

    @Test
    fun `consumes sequence plusAssign and allows hash set iteration orders`() {
        val code = """
        class Registry<T>(var handler: T? = null)
        fun plusAssignSequence() = Registry<(MutableList<Int>) -> Unit>().apply {
            val out = mutableListOf<Int>()
            val retained: (MutableList<Int>) -> Unit = { installedViaPlus: MutableList<Int> -> installedViaPlus.clear() }
            out += sequenceOf(1).onEach { handler = retained }
        }
        fun unordered() = Registry<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { hashInitial: MutableList<Int> -> hashInitial.clear() }
            val next: (MutableList<Int>) -> Unit = { hashNext: MutableList<Int> -> hashNext.clear() }
            hashSetOf(2, 1).asSequence()
                .map { if (it == 2) cb = next; it }
                .mapTo(mutableListOf<Int>()) { if (it == 1) handler = cb; it }
        }
        """
        names(code) shouldBe listOf("installedViaPlus", "hashInitial", "hashNext")
    }

    @Test
    fun `keeps a materialized copy independent and sees later additions to the stored copy`() {
        val code = """
        class Registry<T>(var handler: T? = null, var actions: List<() -> Unit> = emptyList())
        fun example() = Registry<(MutableList<Int>) -> Unit>().apply {
            val before: (MutableList<Int>) -> Unit = { copied: MutableList<Int> -> copied.clear() }
            val upstream = mutableListOf<() -> Unit>({ handler = before })
            val copy = upstream.toMutableList()
            upstream.add { handler = { sourceOnly: MutableList<Int> -> sourceOnly.clear() } }
            actions = copy
            copy.add { handler = { afterPublication: MutableList<Int> -> afterPublication.clear() } }
        }
        """
        names(code) shouldBe listOf("copied", "afterPublication")
    }

    private fun names(code: String): List<String?> =
        AvoidMutableCollections(TestConfig("allowPrivateAndLocal" to "true")).compileAndLintWithContext(env, code)
            .mapNotNull { (it.entity.ktElement?.parent as? KtParameter)?.name }
}
