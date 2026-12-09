package me.haroldmartin.detektrules

import io.github.detekt.test.utils.compileContentForTest
import io.gitlab.arturbosch.detekt.rules.KotlinCoreEnvironmentTest
import io.gitlab.arturbosch.detekt.test.TestConfig
import io.gitlab.arturbosch.detekt.test.compileAndLintWithContext
import io.gitlab.arturbosch.detekt.test.getContextForPaths
import io.kotest.matchers.shouldBe
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreEnvironment
import org.jetbrains.kotlin.config.languageVersionSettings
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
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
    fun `consumes sequence plusAssign and allows both orders from an opaque sort`() {
        val code = """
        class Registry<T>(var handler: T? = null)
        fun plusAssignSequence() = Registry<(MutableList<Int>) -> Unit>().apply {
            val out = mutableListOf<Int>()
            val retained: (MutableList<Int>) -> Unit = { installedViaPlus: MutableList<Int> -> installedViaPlus.clear() }
            out += sequenceOf(1).onEach { handler = retained }
        }
        fun unordered(descending: Boolean) = Registry<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { unorderedInitial: MutableList<Int> -> unorderedInitial.clear() }
            val next: (MutableList<Int>) -> Unit = { unorderedNext: MutableList<Int> -> unorderedNext.clear() }
            sequenceOf(2, 1)
                .sortedBy { if (descending) -it else it }
                .map { if (it == 2) cb = next; it }
                .mapTo(mutableListOf<Int>()) { if (it == 1) handler = cb; it }
        }
        """
        names(code) shouldBe listOf("installedViaPlus", "unorderedInitial", "unorderedNext")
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

    @Test
    fun `follows collection results aliases views and destination arguments`() {
        val code = """
        class Registry<T>(var handler: T? = null, var actions: List<() -> Unit> = emptyList())
        fun combined() = Registry<(MutableList<Int>) -> Unit>().apply {
            val a = { handler = { combinedA: MutableList<Int> -> combinedA.clear() } }
            val b = { handler = { combinedB: MutableList<Int> -> combinedB.clear() } }
            val c = { handler = { combinedC: MutableList<Int> -> combinedC.clear() } }
            fun make() = (listOf(a) + listOf(b)).plus(listOf(c))
            make().forEach { it() }
        }
        fun mutateThroughViews() = Registry<(MutableList<Int>) -> Unit>().apply {
            val ids = mutableListOf<Int>()
            ids.apply { add(1) }
            ids.forEach { handler = { throughApply: MutableList<Int> -> throughApply.clear() } }
            ids.clear()
            ids.also { it.add(1) }
            ids.forEach { handler = { throughAlso: MutableList<Int> -> throughAlso.clear() } }
            ids.clear()
            with(ids) { add(1) }
            ids.forEach { handler = { throughWith: MutableList<Int> -> throughWith.clear() } }
            ids.clear()
            ids.listIterator().add(1)
            ids.forEach { handler = { throughIterator: MutableList<Int> -> throughIterator.clear() } }
            ids.clear()
            ids.subList(0, 0).add(1)
            ids.forEach { handler = { throughSubList: MutableList<Int> -> throughSubList.clear() } }
            ids.clear()
            sequenceOf(1).toCollection(ids)
            ids.forEach { handler = { throughToCollection: MutableList<Int> -> throughToCollection.clear() } }
            ids.clear()
            listOf(1).mapTo(ids) { it }
            ids.forEach { handler = { throughMapTo: MutableList<Int> -> throughMapTo.clear() } }
        }
        fun insertThroughSubList() = Registry<(MutableList<Int>) -> Unit>().apply {
            val items = mutableListOf<() -> Unit>({})
            val view = items.subList(0, 0)
            view.add { handler = { insertedThroughView: MutableList<Int> -> insertedThroughView.clear() } }
            for (action in items.take(1)) action()
        }
        fun materializeIntoDestination() = Registry<(MutableList<Int>) -> Unit>().apply {
            val previous = { handler = { destinationInitial: MutableList<Int> -> destinationInitial.clear() } }
            val added = { handler = { destinationNew: MutableList<Int> -> destinationNew.clear() } }
            actions = sequenceOf(added).toCollection(mutableListOf(previous))
        }
        fun builder(unknown: () -> Unit) = Registry<(MutableList<Int>) -> Unit>().apply {
            actions = buildList {
                add { handler = { built: MutableList<Int> -> built.clear() } }
                add(unknown)
            }
        }
        """
        names(code) shouldBe listOf(
            "combinedA", "combinedB", "combinedC", "throughApply", "throughAlso", "throughWith", "throughIterator",
            "throughSubList", "throughToCollection", "throughMapTo", "insertedThroughView", "destinationInitial",
            "destinationNew", "built",
        )
    }

    @Test
    fun `preserves independent copy mutations and follows the caller after publication`() {
        val code = """
        class Registry<T>(var handler: T? = null, var actions: List<() -> Unit> = emptyList())
        fun example() = Registry<(MutableList<Int>) -> Unit>().apply {
            val before = { handler = { copiedSeed: MutableList<Int> -> copiedSeed.clear() } }
            val original = mutableListOf(before)
            val copy = original.toMutableList()
            original.add { handler = { sourceOnly: MutableList<Int> -> sourceOnly.clear() } }
            copy.apply { add { handler = { afterApply: MutableList<Int> -> afterApply.clear() } } }
            copy.also { it.add { handler = { afterAlso: MutableList<Int> -> afterAlso.clear() } } }
            with(copy) { add { handler = { afterWith: MutableList<Int> -> afterWith.clear() } } }
            run { actions = copy }
            copy.add { handler = { afterRun: MutableList<Int> -> afterRun.clear() } }
        }
        fun helper() = Registry<(MutableList<Int>) -> Unit>().apply {
            val source = listOf<() -> Unit>({ handler = { cleared: MutableList<Int> -> cleared.clear() } })
            val copy = source.toMutableList()
            copy.clear()
            fun publish() { actions = copy }
            publish()
            copy.add { handler = { afterPublish: MutableList<Int> -> afterPublish.clear() } }
        }
        """
        names(code) shouldBe listOf("copiedSeed", "afterApply", "afterAlso", "afterWith", "afterRun", "afterPublish")
    }

    @Test
    fun `uses array writes reversals and set uniqueness before take`() {
        val code = """
        class Registry<T>(var handler: T? = null)
        fun arrays() = Registry<(MutableList<Int>) -> Unit>().apply {
            val q = arrayOf<() -> Unit>({})
            q[0] = { handler = { arrayWrite: MutableList<Int> -> arrayWrite.clear() } }
            for (action in q.take(1)) action()
        }
        fun reversed() = Registry<(MutableList<Int>) -> Unit>().apply {
            val q = mutableListOf<() -> Unit>(
                { handler = { oldFirst: MutableList<Int> -> oldFirst.clear() } },
                { handler = { newFirst: MutableList<Int> -> newFirst.clear() } },
            )
            q.reverse()
            for (action in q.take(1)) action()
        }
        fun unique() = Registry<(MutableList<Int>) -> Unit>().apply {
            mutableSetOf(1, 1, 2).asSequence().take(2).mapTo(mutableListOf<Int>()) {
                if (it == 2) handler = { uniqueSecond: MutableList<Int> -> uniqueSecond.clear() }
                it
            }
        }
        """
        names(code) shouldBe listOf("arrayWrite", "newFirst", "uniqueSecond")
    }

    @Test
    fun `runs eager sequence removals retention and map insertion`() {
        val code = """
        class Registry<T>(var handler: T? = null)
        fun example() = Registry<(MutableList<Int>) -> Unit>().apply {
            val list = mutableListOf(1)
            list -= sequenceOf(1).onEach { handler = { minusAssign: MutableList<Int> -> minusAssign.clear() } }
            list.removeAll(sequenceOf(1).onEach { handler = { removeAll: MutableList<Int> -> removeAll.clear() } })
            list.retainAll(sequenceOf(1).onEach { handler = { retainAll: MutableList<Int> -> retainAll.clear() } })
            val map = mutableMapOf<Int, Int>()
            map.putAll(sequenceOf(1 to 2).onEach { handler = { putAll: MutableList<Int> -> putAll.clear() } })
        }
        """
        names(code) shouldBe listOf("minusAssign", "removeAll", "retainAll", "putAll")
    }

    @Test
    fun `does not replay an eager sequence concatenation when reading its result`() {
        val code = """
        class Registry<T>(var handler: T? = null)
        fun example() = Registry<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { original: MutableList<Int> -> original.clear() }
            val later: (MutableList<Int>) -> Unit = { replayed: MutableList<Int> -> replayed.clear() }
            val out = emptyList<Int>() + sequenceOf(1).onEach { handler = cb; cb = later }
            out.forEach { _ -> }
        }
        """
        names(code) shouldBe listOf("original")
    }

    @Test
    fun `reads both eager concatenation operands at the copy site`() {
        val code = """
            class Registry<T>(var handlers: List<T> = emptyList())
            fun example() = Registry<(MutableList<Int>) -> Unit>().apply {
                val left = mutableListOf(1)
                val right = mutableListOf(2)
                val out = left + right.asSequence()
                left.clear()
                right.clear()
                right.add(3)
                var first: ((MutableList<Int>) -> Unit)? = null
                var second: ((MutableList<Int>) -> Unit)? = null
                var late: ((MutableList<Int>) -> Unit)? = null
                out.asSequence().take(2).onEach {
                    if (it == 1) first = { keptLeft: MutableList<Int> -> keptLeft.clear() }
                    if (it == 2) second = { keptRight: MutableList<Int> -> keptRight.clear() }
                    if (it == 3) late = { lateWrite: MutableList<Int> -> lateWrite.clear() }
                }.toList()
                handlers = listOfNotNull(first, second, late)
            }
        """
        names(code) shouldBe listOf("keptLeft", "keptRight")
    }

    @Test
    fun `carries view identity through scope receivers and destination calls`() {
        val code = """
            class Registry<T>(var handler: T? = null)
            fun withView() = Registry<(MutableList<Int>) -> Unit>().apply {
                val q = mutableListOf<() -> Unit>({}, { handler = { viaWith: MutableList<Int> -> viaWith.clear() } })
                with(q.subList(0, 1)) { clear() }
                q.forEach { it() }
            }
            fun alsoView() = Registry<(MutableList<Int>) -> Unit>().apply {
                val q = mutableListOf<() -> Unit>({}, { handler = { viaAlso: MutableList<Int> -> viaAlso.clear() } })
                q.subList(0, 1).also { it.clear() }
                q.forEach { it() }
            }
            fun directClear() = Registry<(MutableList<Int>) -> Unit>().apply {
                val q = mutableListOf<() -> Unit>({ handler = { cleared: MutableList<Int> -> cleared.clear() } })
                q.also { it.clear() }
                q.forEach { it() }
            }
            fun destinationView() = Registry<(MutableList<Int>) -> Unit>().apply {
                val q = mutableListOf<() -> Unit>({})
                val add = { handler = { insertedView: MutableList<Int> -> insertedView.clear() } }
                listOf(add).toCollection(q.subList(0, 0))
                for (action in q.take(1)) action()
            }
            fun directAppend() = Registry<(MutableList<Int>) -> Unit>().apply {
                val q = mutableListOf<() -> Unit>({ handler = { first: MutableList<Int> -> first.clear() } })
                val add = { handler = { appended: MutableList<Int> -> appended.clear() } }
                listOf(add).toCollection(q)
                for (action in q.take(1)) action()
            }
        """
        names(code) shouldBe listOf("viaWith", "viaAlso", "insertedView", "first")
    }

    @Test
    fun `shares filtered mapped and returned destination values`() {
        val code = """
            class Registry<T>(var handler: T? = null)
            fun example() = Registry<(MutableList<Int>) -> Unit>().apply {
                val q = mutableListOf<() -> Unit>()
                emptySequence<Int>().mapTo(q) {
                    { handler = { emptyMap: MutableList<Int> -> emptyMap.clear() } }
                }
                val rejected = { handler = { rejectedFilter: MutableList<Int> -> rejectedFilter.clear() } }
                sequenceOf(rejected).filterTo(q) { false }
                listOf(rejected).filterNotTo(q) { true }
                q.forEach { it() }
                val accepted = { handler = { acceptedFilter: MutableList<Int> -> acceptedFilter.clear() } }
                listOf(accepted).filterNotTo(q) { false }
                q.forEach { it() }
                listOf(1).mapTo(transform = {
                    { handler = { namedMap: MutableList<Int> -> namedMap.clear() } }
                }, destination = q).forEach { it() }
            }
            fun emptyResult() =
                emptySequence<Int>().mapTo(mutableListOf()) { { neverReturned: MutableList<Int> -> neverReturned.clear() } }
            fun forwarded() =
                ({ identity: MutableList<Int> -> identity.clear() } to 1).let { (callback, _) ->
                    listOf(callback).mapTo(mutableListOf()) { it }
                }
            fun replaced() =
                ({ discarded: MutableList<Int> -> discarded.clear() } to 1).let { (callback, _) ->
                    listOf(callback).mapTo(mutableListOf()) { { replacement: MutableList<Int> -> replacement.clear() } }
                }
        """
        names(code) shouldBe listOf("acceptedFilter", "namedMap", "identity", "replacement")
    }

    @Test
    fun `keeps a destination's source callbacks through an unknown mapper`() {
        val code = """
            class Registry<T>(var handler: T? = null, var deferred: List<() -> Unit> = emptyList())
            fun published(transform: (() -> Unit) -> (() -> Unit)) = Registry<(MutableList<Int>) -> Unit>().apply {
                val q = mutableListOf<() -> Unit>()
                val add = { handler = { publishedList: MutableList<Int> -> publishedList.clear() } }
                listOf(add).mapTo(q, transform)
                deferred = q
            }
            fun kept(transform: (() -> Unit) -> (() -> Unit)) = Registry<(MutableList<Int>) -> Unit>().apply {
                val q = mutableListOf<() -> Unit>()
                val add = { handler = { keptLocal: MutableList<Int> -> keptLocal.clear() } }
                listOf(add).mapTo(q, transform)
            }
            fun sequence(transform: (() -> Unit) -> (() -> Unit)) = Registry<(MutableList<Int>) -> Unit>().apply {
                val q = mutableListOf<() -> Unit>()
                val add = { handler = { publishedSequence: MutableList<Int> -> publishedSequence.clear() } }
                sequenceOf(add).mapTo(q, transform)
                deferred = q
            }
        """
        names(code) shouldBe listOf("publishedList", "publishedSequence")
    }

    @Test
    fun `retains only the opaque mapper's reachable inputs`() {
        val code = """
            class Registry<T>(
                var handler: T? = null,
                var actions: List<() -> Unit> = emptyList(),
                var numbers: List<Int> = emptyList(),
            )
            fun incompatible(transform: (() -> Unit) -> Int) = Registry<(MutableList<Int>) -> Unit>().apply {
                val add = { handler = { scalar: MutableList<Int> -> scalar.clear() } }
                numbers = sequenceOf(add).mapTo(mutableListOf(), transform)
            }
            fun droppedDestination(transform: (Int) -> (() -> Unit)) = Registry<(MutableList<Int>) -> Unit>().apply {
                val q = mutableListOf<() -> Unit>()
                val add = { handler = { discardedDestination: MutableList<Int> -> discardedDestination.clear() } }
                sequenceOf(add).map { 0 }.mapTo(q, transform)
                actions = q
            }
            fun droppedArgument(transform: (Int) -> (() -> Unit)) = Registry<(MutableList<Int>) -> Unit>().apply {
                val q = mutableListOf<() -> Unit>()
                val add = { handler = { discardedArgument: MutableList<Int> -> discardedArgument.clear() } }
                q.addAll(sequenceOf(add).map { 0 }.map(transform))
                actions = q
            }
            fun filtered(transform: (Int) -> (() -> Unit)) = Registry<(MutableList<Int>) -> Unit>().apply {
                val add = { handler = { discardedResult: MutableList<Int> -> discardedResult.clear() } }
                actions = sequenceOf<Any>(add, 1).filterIsInstance<Int>().map(transform).toList()
            }
            fun zipped(transform: (() -> Unit) -> (() -> Unit)) = Registry<(MutableList<Int>) -> Unit>().apply {
                val add = { handler = { retainedZip: MutableList<Int> -> retainedZip.clear() } }
                actions = sequenceOf(add).map(transform).zip(sequenceOf(1)) { callback, _ -> callback }.toList()
            }
            fun mixed(flag: Boolean, transform: (() -> Unit) -> (() -> Unit)) =
                Registry<(MutableList<Int>) -> Unit>().apply {
                    val add = { handler = { mixedResult: MutableList<Int> -> mixedResult.clear() } }
                    val replacement: (() -> Unit) -> (() -> Unit) = { _ -> {} }
                    val mapper = if (flag) transform else replacement
                    actions = sequenceOf(add).map(mapper).toList()
                }
            fun nonEmptyDestination(transform: (() -> Unit) -> (() -> Unit)) =
                Registry<(MutableList<Int>) -> Unit>().apply {
                    val q = mutableListOf<() -> Unit>({})
                    val add = { handler = { retainedDestination: MutableList<Int> -> retainedDestination.clear() } }
                    actions = sequenceOf(add).mapTo(q, transform)
                }
            fun plus(transform: (() -> Unit) -> (() -> Unit)) = Registry<(MutableList<Int>) -> Unit>().apply {
                val add = { handler = { retainedRight: MutableList<Int> -> retainedRight.clear() } }
                actions = listOf<() -> Unit>({}) + sequenceOf(add).map(transform)
            }
        """.trimIndent()
        names(code) shouldBe listOf("retainedZip", "mixedResult", "retainedDestination", "retainedRight")
    }

    @Test
    fun `eager writes retain emitted callbacks and consume observers synchronously`() {
        val code = """
            class Registry<T>(var handler: T? = null) {
                val callbacks = mutableListOf<() -> Unit>()
                val entries = mutableMapOf<Int, T>()
                var reader: (() -> Unit)? = null
            }
            val outsideCallbacks = mutableListOf<() -> Unit>()
            val numbers = mutableListOf<Int>()
            val pairs = mutableMapOf<Int, () -> Unit>()

            fun addAllNumber(next: () -> Int?) = Registry<(MutableList<Int>) -> Unit>().apply {
                var cb: (MutableList<Int>) -> Unit = { synchronous: MutableList<Int> -> synchronous.clear() }
                numbers.addAll(generateSequence(next).take(1).onEach { handler = cb })
                cb = { lateNumber: MutableList<Int> -> lateNumber.clear() }
            }
            fun addAllAlias(next: () -> (() -> Unit)?) = Registry<(MutableList<Int>) -> Unit>().apply {
                var cb: (MutableList<Int>) -> Unit = {}
                val pending = generateSequence(next).take(1).onEach { handler = cb }
                outsideCallbacks.addAll(pending)
                cb = { lateAlias: MutableList<Int> -> lateAlias.clear() }
            }
            fun plusAssign(next: () -> (() -> Unit)?) = Registry<(MutableList<Int>) -> Unit>().apply {
                var cb: (MutableList<Int>) -> Unit = {}
                outsideCallbacks += generateSequence(next).take(1).onEach { handler = cb }
                cb = { lateAssignment: MutableList<Int> -> lateAssignment.clear() }
            }
            fun putAll(next: () -> Pair<Int, () -> Unit>?) = Registry<(MutableList<Int>) -> Unit>().apply {
                var cb: (MutableList<Int>) -> Unit = {}
                pairs.putAll(generateSequence(next).take(1).onEach { handler = cb })
                cb = { lateMap: MutableList<Int> -> lateMap.clear() }
            }
            fun putAllValues(next: () -> Pair<Int, (MutableList<Int>) -> Unit>?) =
                Registry<(MutableList<Int>) -> Unit>().apply {
                    val write = { mapValue: MutableList<Int> -> mapValue.clear() }
                    entries.putAll(sequenceOf(0 to write) + generateSequence(next).take(1))
                }
            fun mixed(next: () -> (() -> Unit)?) = Registry<(MutableList<Int>) -> Unit>().apply {
                var cb: (MutableList<Int>) -> Unit = {}
                val discarded = { cb = { excluded: MutableList<Int> -> excluded.clear() } }
                val write = { cb = { emitted: MutableList<Int> -> emitted.clear() } }
                callbacks.addAll(sequenceOf(discarded).take(0) + generateSequence(next).take(1) +
                    generateSequence { write }.take(1))
                reader = { handler = cb }
            }
        """.trimIndent()
        names(code) shouldBe listOf("synchronous", "mapValue", "emitted")
    }

    @Test
    fun `does not restore a cleared writer when an unknown element is added`() {
        val code = """
            class Registry<T>(
                var handler: T? = null,
                var actions: List<() -> Unit> = emptyList(),
                var reader: (() -> Unit)? = null,
            )
            fun cleared(next: () -> (() -> Unit)?) = Registry<(MutableList<Int>) -> Unit>().apply {
                var cb: (MutableList<Int>) -> Unit = {}
                val write = { cb = { clearedWriter: MutableList<Int> -> clearedWriter.clear() } }
                val q = mutableListOf<() -> Unit>(write)
                q.clear()
                q.addAll(generateSequence(next).take(1))
                actions = q
                reader = { handler = cb }
            }
            fun clearedBare(next: () -> (() -> Unit)?) = Registry<(MutableList<Int>) -> Unit>().apply {
                var cb: (MutableList<Int>) -> Unit = {}
                val write = { cb = { clearedBareWriter: MutableList<Int> -> clearedBareWriter.clear() } }
                val q = mutableListOf<() -> Unit>(write)
                q.clear()
                q.addAll(generateSequence(next))
                actions = q
                reader = { handler = cb }
            }
            fun clearedLocal(next: () -> (() -> Unit)?) = Registry<(MutableList<Int>) -> Unit>().apply {
                var cb: (MutableList<Int>) -> Unit = {}
                val write = { cb = { clearedLocalWriter: MutableList<Int> -> clearedLocalWriter.clear() } }
                val q = mutableListOf<() -> Unit>(write)
                q.clear()
                val generated = generateSequence(next).take(1)
                q.addAll(generated)
                actions = q
                reader = { handler = cb }
            }
            fun retained(next: () -> (() -> Unit)?) = Registry<(MutableList<Int>) -> Unit>().apply {
                var cb: (MutableList<Int>) -> Unit = {}
                val write = { cb = { knownWriter: MutableList<Int> -> knownWriter.clear() } }
                val q = mutableListOf<() -> Unit>(write)
                q.addAll(generateSequence(next).take(1))
                actions = q
                reader = { handler = cb }
            }
        """.trimIndent()
        names(code) shouldBe listOf("knownWriter")
    }

    @Test
    fun `keeps callbacks with no recorded origin in call results and destinations`() {
        val code = """
            class Registry<T>(var handler: T? = null, var actions: List<() -> Unit> = emptyList())
            fun destination() = Registry<(MutableList<Int>) -> Unit>().apply {
                val add = { handler = { copiedInto: MutableList<Int> -> copiedInto.clear() } }
                fun List<() -> Unit>.copyInto(d: MutableList<() -> Unit>) { mapTo(d) { it } }
                val q = mutableListOf<() -> Unit>()
                listOf(add).copyInto(q)
                actions = q
            }
            fun unpublishedDestination() = Registry<(MutableList<Int>) -> Unit>().apply {
                val add = { handler = { keptLocal: MutableList<Int> -> keptLocal.clear() } }
                fun List<() -> Unit>.copyInto(d: MutableList<() -> Unit>) { mapTo(d) { it } }
                val q = mutableListOf<() -> Unit>()
                listOf(add).copyInto(q)
            }
            fun result() = Registry<(MutableList<Int>) -> Unit>().apply {
                val add = { handler = { returnedResult: MutableList<Int> -> returnedResult.clear() } }
                fun List<() -> Unit>.firstTwo() = asSequence().take(2).toList()
                actions = listOf(add).firstTwo()
            }
            fun discardedResult() = Registry<(MutableList<Int>) -> Unit>().apply {
                val add = { handler = { discarded: MutableList<Int> -> discarded.clear() } }
                fun List<() -> Unit>.firstTwo() = asSequence().take(2).toList()
                listOf(add).firstTwo()
            }
        """.trimIndent()
        names(code) shouldBe listOf("copiedInto", "returnedResult")
    }

    @Test
    fun `keeps unique set positions through destination writes and removal`() {
        val code = """
            class Registry<T>(var handler: T? = null)
            fun example() = Registry<(MutableList<Int>) -> Unit>().apply {
                val q = mutableSetOf(1)
                listOf(1).mapTo(q) { it }
                q.add(1)
                q.remove(1)
                listOf(2).mapTo(q) { it }
                q.asSequence().take(1).minus(1).forEach {
                    handler = { survivor: MutableList<Int> -> survivor.clear() }
                }
            }
        """
        names(code) shouldBe listOf("survivor")
    }

    @Test
    fun `binds mapper inputs from explicit and implicit destination receivers`() {
        val code = """
            class Registry<T>(var handler: T? = null)
            fun implicit() = Registry<(MutableList<Int>) -> Unit>().apply {
                val cb = { implicitInput: MutableList<Int> -> implicitInput.clear() }
                with(listOf(cb)) { mapTo(mutableListOf()) { handler = it } }
            }
            fun explicit() = Registry<(MutableList<Int>) -> Unit>().apply {
                val cb = { explicitInput: MutableList<Int> -> explicitInput.clear() }
                listOf(cb).mapTo(mutableListOf()) { handler = it }
            }
            fun empty() = Registry<(MutableList<Int>) -> Unit>().apply {
                val cb = { emptyInput: MutableList<Int> -> emptyInput.clear() }
                with(emptyList<(MutableList<Int>) -> Unit>()) {
                    run { mapTo(mutableListOf()) { handler = cb } }
                }
            }
        """
        names(code) shouldBe listOf("implicitInput", "explicitInput")
    }

    @Test
    fun `deduplicates destination constants with runtime equality`() {
        val code = listOf(
            Triple("1", "1u", "unsignedSurvivor"),
            Triple("1u", "1", "signedSurvivor"),
            Triple("1", "1", "signedDuplicate"),
            Triple("1u", "1u", "unsignedDuplicate"),
        ).joinToString("\n", prefix = "class Registry<T>(var handler: T? = null)\n") { (seed, added, callback) ->
            """
            fun example$callback() = Registry<(MutableList<Int>) -> Unit>().apply {
                val target = mutableSetOf<Any>($seed)
                listOf($added).toCollection(target)
                target.remove($seed)
                target.asSequence().take(1).forEach {
                    handler = { $callback: MutableList<Int> -> $callback.clear() }
                }
            }
            """.trimIndent()
        }
        names(code) shouldBe listOf("unsignedSurvivor", "signedSurvivor")
    }

    @Test
    fun `includes later writes only when a collection read can run after them`() {
        val code = """
            class Registry(var reader: () -> Unit = {})
            fun detached() = Registry().apply {
                val before: () -> Unit = {}
                val after: () -> Unit = {}
                val items = mutableListOf(before)
                val alias = items
                reader = { alias.forEach { it() } }
                run { items.add(after) }
            }
            fun synchronous() {
                val before: () -> Unit = {}
                val after: () -> Unit = {}
                val items = mutableListOf(before)
                val read = { items.forEach { it() } }
                read()
                items.add(after)
            }
        """.trimIndent()
        val file = compileContentForTest(code)
        val context = env.getContextForPaths(listOf(file))
        val flow = LocalControlFlow(context, env.configuration.languageVersionSettings)
        file.declarations.filterIsInstance<KtNamedFunction>().associate { function ->
            val calls = function.collectDescendantsOfType<KtCallExpression>()
            val factory = calls.single { it.calleeExpression?.text == "mutableListOf" }
            val read = calls.single { it.calleeExpression?.text == "forEach" }
            val seed = CollectionContents.ordered(factory.valueArguments.mapNotNull { it.getArgumentExpression() })
            val contents = checkNotNull(flow.collectionContents(CollectionQuery(factory, read, seed, false)))
            function.name to contents.elements.map { it.text }.toSet()
        } shouldBe mapOf("detached" to setOf("before", "after"), "synchronous" to setOf("before"))
    }

    @Test
    fun `preserves opaque members in mutable copies without yielding them as elements`() {
        val code = """
            fun first() = Unit
            fun second() = Unit

            fun indexed() {
                val copy = sequenceOf(::first).withIndex().toMutableList()
                val alias: List<IndexedValue<() -> Unit>> = copy
                alias.forEach { it }
                val observed = alias
            }

            fun zipped() {
                val copy = sequenceOf(::first).zip(sequenceOf(::second)).toMutableList()
                val observed = copy.toMutableList()
            }

            fun cleared() {
                val copy = sequenceOf(::first).withIndex().toMutableList()
                val alias: List<IndexedValue<() -> Unit>> = copy
                copy.clear()
                val observed = alias
            }

            fun bulk() {
                val copy = sequenceOf(::first).withIndex().toMutableList()
                val target = mutableListOf<IndexedValue<() -> Unit>>()
                target.addAll(copy)
                copy.clear()
                val observed = target
            }

            fun mixed(flag: Boolean, other: Sequence<IndexedValue<() -> Unit>>) {
                val source = if (flag) sequenceOf(::first).withIndex() else other
                val copy = source.toMutableList()
                val observed = copy
            }
        """.trimIndent()
        val file = compileContentForTest(code)
        val context = env.getContextForPaths(listOf(file))
        val flow = MutableValueFlow(context, env.configuration.languageVersionSettings, { null }, { false })
        val sources = flow.callbackSources
        val fixtures = file.declarations.filterIsInstance<KtNamedFunction>()
            .filter { it.name !in setOf("first", "second") }
            .associateBy { it.name }

        val expected = mapOf(
            "indexed" to setOf("::first"),
            "zipped" to setOf("::first", "::second"),
            "cleared" to emptySet(),
            "bulk" to setOf("::first"),
            "mixed" to setOf("::first"),
        )
        fixtures.mapValues { (fixture, function) ->
            val observed = function.collectDescendantsOfType<KtProperty>().single { it.name == "observed" }
            val expression = checkNotNull(observed.initializer)
            val values = sources.collectionValues(expression)
            values.expressions shouldBe emptySet()
            values.hasUnknownOutput shouldBe (fixture != "cleared")
            values.hasUnresolvedInput shouldBe (fixture == "mixed")
            if (fixture in setOf("indexed", "cleared")) {
                sources.retainedCopyElements(expression)?.map { it.text }?.toSet() shouldBe expected[fixture]
                sources.containedFunctions(expression).mapNotNull { it.name }.toSet() shouldBe
                    expected[fixture].orEmpty().map { it.removePrefix("::") }.toSet()
            }
            values.nestedExpressions.map { it.text }.toSet()
        } shouldBe expected

        val indexed = checkNotNull(fixtures["indexed"])
        val element = indexed.collectDescendantsOfType<KtNameReferenceExpression>().single { it.text == "it" }
        sources.functions(element) shouldBe emptySet()
        sources.containedFunctions(element).mapNotNull { it.name }.toSet() shouldBe setOf("first")
    }

    private fun names(code: String): List<String?> =
        AvoidMutableCollections(TestConfig("allowPrivateAndLocal" to "true")).compileAndLintWithContext(env, code)
            .mapNotNull { (it.entity.ktElement?.parent as? KtParameter)?.name }
}
