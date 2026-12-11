package me.haroldmartin.detektrules

import io.github.detekt.test.utils.compileContentForTest
import io.gitlab.arturbosch.detekt.api.Config
import io.gitlab.arturbosch.detekt.rules.KotlinCoreEnvironmentTest
import io.gitlab.arturbosch.detekt.test.TestConfig
import io.gitlab.arturbosch.detekt.test.compileAndLintWithContext
import io.gitlab.arturbosch.detekt.test.getContextForPaths
import io.kotest.matchers.shouldBe
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreEnvironment
import org.jetbrains.kotlin.psi.KtParameter
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Test
import java.time.Duration

@KotlinCoreEnvironmentTest
internal class CallbackFlowRegressionTest(private val env: KotlinCoreEnvironment) {
    private val config = TestConfig("allowPrivateAndLocal" to "true")

    @Test
    fun `tracks receiver and callback values at their reads`() {
        val code = """
        class Registry<T>(var handler: T? = null)
        class Holder {
            val registry = Registry<(MutableList<Int>) -> Unit>()
        }
        private val freshRegistry: Registry<(MutableList<Int>) -> Unit>
            get() = Registry()
        fun differentHolders(first: Holder, second: Holder) = first.registry.also {
            println(first.registry)
            second.registry.handler = { wrongInstance: MutableList<Int> -> wrongInstance.clear() }
        }
        fun sameHolder(holder: Holder) = holder.registry.also {
            holder.registry.handler = { sameInstance: MutableList<Int> -> sameInstance.clear() }
        }
        fun savedBeforeReplacement() = run {
            var r = Registry<(MutableList<Int>) -> Unit>()
            val saved = r
            r = Registry()
            saved.also { r.handler = { staleAlias: MutableList<Int> -> staleAlias.clear() } }
        }
        fun savedGetterValue() = run {
            val saved = freshRegistry
            saved.also { freshRegistry.handler = { freshValue: MutableList<Int> -> freshValue.clear() } }
        }
        fun unchangedBinding() = run {
            var r = Registry<(MutableList<Int>) -> Unit>()
            r.also { r.handler = { unchanged: MutableList<Int> -> unchanged.clear() } }
        }
        fun replacementAfterStore() = run {
            var r = Registry<(MutableList<Int>) -> Unit>()
            r.also {
                r.handler = { beforeReplacement: MutableList<Int> -> beforeReplacement.clear() }
                r = Registry()
            }
        }
        fun replacementBeforeStore() = run {
            var r = Registry<(MutableList<Int>) -> Unit>()
            r.also {
                r = Registry()
                r.handler = { afterReplacement: MutableList<Int> -> afterReplacement.clear() }
            }
        }
        fun replacedCallback() = run {
            var callback: (MutableList<Int>) -> Unit = { discarded: MutableList<Int> -> discarded.clear() }
            callback = { replacement: MutableList<Int> -> replacement.reverse() }
            Registry<(MutableList<Int>) -> Unit>().apply { handler = callback }
        }
        fun selectedReceiver(pickSecond: Boolean) = run {
            var r = Registry<(MutableList<Int>) -> Unit>()
            if (pickSecond) r = Registry()
            r.also { r.handler = { selected: MutableList<Int> -> selected.clear() } }
        }
        fun selectedOwnerAlias(pickSecond: Boolean) = run {
            var r = Registry<(MutableList<Int>) -> Unit>()
            if (pickSecond) r = Registry()
            val alias = r
            r.also { alias.handler = { selectedAlias: MutableList<Int> -> selectedAlias.clear() } }
        }
        """
        names(code) shouldBe listOf(
            "sameInstance", "unchanged", "beforeReplacement", "replacement", "selected", "selectedAlias",
        )
    }

    @Test
    fun `finds callback and result aliases through reachable nested stores`() {
        val code = """
        class Registry<T>(var handler: T? = null, var onReady: (() -> Unit)? = null) {
            fun register(value: T) { handler = value }
        }
        fun <T> Registry<T>.onFresh(block: Registry<T>.() -> Unit) = Registry<T>().block()
        fun dormant() = Registry<(MutableList<Int>) -> Unit>().apply {
            val local = { uncalledFunction: MutableList<Int> -> uncalledFunction.clear() }
            fun install() { handler = local }
            val unused = { handler = { uncalledLambda: MutableList<Int> -> uncalledLambda.clear() } }
            val unread = lazy { handler = { unreadLazy: MutableList<Int> -> unreadLazy.clear() } }
            repeat(0) { handler = { zeroRepeats: MutableList<Int> -> zeroRepeats.clear() } }
        }
        fun executingAlias() = Registry<(MutableList<Int>) -> Unit>().apply {
            val install = { handler = { invoked: MutableList<Int> -> invoked.clear() } }
            val alias = install
            alias()
        }
        fun distinctReceiver() = Registry<(MutableList<Int>) -> Unit>().apply {
            onFresh { handler = { differentReceiver: MutableList<Int> -> differentReceiver.clear() } }
        }
        fun knownReceiver() = Registry<(MutableList<Int>) -> Unit>().apply {
            val callback = { caught: MutableList<Int> -> caught.clear() }
            runCatching { register(callback) }
        }
        fun deferred() = Registry<(MutableList<Int>) -> Unit>().apply {
            val callback = { deferred: MutableList<Int> -> deferred.clear() }
            onReady = { handler = callback }
        }
        fun deferredReference() = Registry<(MutableList<Int>) -> Unit>().apply {
            val callback = { deferredByReference: MutableList<Int> -> deferredByReference.clear() }
            fun install() { handler = callback }
            onReady = ::install
        }
        fun combined() = run {
            val callback = { viaLocalFunction: MutableList<Int> -> viaLocalFunction.clear() }
            val alias = callback
            val configured = Registry<(MutableList<Int>) -> Unit>().apply {
                fun install() { handler = alias }
                install()
            }
            val saved = configured
            saved
        }
        fun reassignedBeforeNestedCall() = run {
            var callback: (MutableList<Int>) -> Unit = { original: MutableList<Int> -> original.clear() }
            callback = { invokedReplacement: MutableList<Int> -> invokedReplacement.reverse() }
            Registry<(MutableList<Int>) -> Unit>().apply {
                fun install() { handler = callback }
                install()
            }
        }
        fun discardedResult() = run {
            val callback = { discardedResult: MutableList<Int> -> discardedResult.clear() }
            val configured = Registry<(MutableList<Int>) -> Unit>().apply { handler = callback }
            println(configured)
            Registry<(MutableList<Int>) -> Unit>()
        }
        """
        names(code) shouldBe listOf(
            "invoked", "caught", "deferred", "deferredByReference", "viaLocalFunction", "invokedReplacement",
        )
    }

    @Test
    fun `distinguishes stored values from lookups discarded results and erased slots`() {
        val code = """
        class Hub<T> {
            @Suppress("AvoidMutableCollections")
            val queue = ArrayDeque<T>()
            @Suppress("AvoidMutableCollections")
            val array = Array<Any?>(2) { null }
            @Suppress("AvoidMutableCollections")
            val handlers = mutableMapOf<String, T>()
        }
        class Two<A, B>(var one: A? = null, var two: B? = null)
        fun lookup() = Hub<(MutableList<Int>) -> Unit>().apply {
            val callback = { lookedUp: MutableList<Int> -> lookedUp.clear() }
            queue.contains(callback)
            queue.indexOf(callback)
            queue.remove(callback)
            queue.removeAll(listOf(callback))
            array.contains(callback)
        }
        fun retain() = Hub<(MutableList<Int>) -> Unit>().apply {
            queue.addLast { queued: MutableList<Int> -> queued.clear() }
            handlers.getOrPut("k") { { cached: MutableList<Int> -> cached.clear() } }
        }
        fun selectedIndex() = ({ notSelected: MutableList<Int> -> notSelected.size } to 1).let { (callback, _) ->
            arrayOf(callback, { selected: MutableList<Int> -> selected.size })[1]
        }
        fun missingIndex() = ({ outOfBounds: MutableList<Int> -> outOfBounds.size } to 1).let { (callback, _) ->
            arrayOf(callback)[1]
        }
        fun removedInput() = ({ removed: MutableList<Int> -> removed.size } to 1).let { (callback, _) ->
            callback.let(emptyList<(MutableList<Int>) -> Int>()::minus)
        }
        fun listFactory() = ({ listed: MutableList<Int> -> listed.size } to 1).let { (callback, _) ->
            callback.let(::listOf)
        }
        fun erased() = run {
            val callback = { erased: MutableList<Int> -> erased.clear() }
            Two<Any, (MutableList<Int>) -> Unit>().apply { one = callback }
        }
        fun erasedAfterTypedStore() = Two<Any, (MutableList<Int>) -> Unit>().apply {
            val nested = Two<(MutableList<Int>) -> Unit, Unit>().apply {
                one = { nestedErased: MutableList<Int> -> nestedErased.clear() }
            }
            one = nested
        }
        fun typed() = run {
            val callback = { typed: MutableList<Int> -> typed.clear() }
            Two<Any, (MutableList<Int>) -> Unit>().apply { two = callback }
        }
        """
        names(code) shouldBe listOf("queued", "cached", "selected", "listed", "typed")
    }

    @Test
    fun `checks for both direct and earlier jumps into a do while condition`() {
        val code = """
        import kotlin.contracts.ExperimentalContracts
        import kotlin.contracts.contract

        @OptIn(ExperimentalContracts::class)
        fun isMutable(items: List<Int>): Boolean {
            contract { returns(true) implies (items is MutableList<Int>) }
            return items is MutableList<Int>
        }
        fun nullPath(old: List<Int>, next: List<Int>, sink: ((Boolean) -> Unit)?) {
            var x = old
            x = next
            do {
                sink?.invoke(x is MutableList<Int>) ?: continue
            } while (isMutable(x) && x.also { nullPath -> nullPath.clear() }.isNotEmpty())
        }
        fun skipCheck(old: List<Int>, next: List<Int>, sink: ((Boolean) -> Unit)?, skip: Boolean) {
            var x = old
            x = next
            do {
                if (skip) continue
                sink?.invoke(x is MutableList<Int>) ?: return
            } while (isMutable(x) && x.also { skipCheck -> skipCheck.clear() }.isNotEmpty())
        }
        fun checked(old: List<Int>, next: List<Int>, sink: ((Boolean) -> Unit)?) {
            var x = old
            x = next
            do {
                sink?.invoke(x is MutableList<Int>) ?: return
            } while (isMutable(x) && x.also { checked -> checked.clear() }.isNotEmpty())
        }
        fun throwsOnNull(old: List<Int>, next: List<Int>, sink: ((Boolean) -> Unit)?) {
            var x = old
            x = next
            sink?.invoke(x is MutableList<Int>) ?: error("missing")
            if (isMutable(x)) x.also { throwsOnNull -> throwsOnNull.clear() }
        }
        """
        alsoUses(code) shouldBe listOf(
            "also { nullPath -> nullPath.clear() }",
            "also { skipCheck -> skipCheck.clear() }",
        )
    }

    @Test
    fun `checks run before uses in deferred lambdas getters and around local calls`() {
        val code = """
        import kotlin.contracts.ExperimentalContracts
        import kotlin.contracts.contract

        @OptIn(ExperimentalContracts::class)
        fun isMutable(items: List<Int>): Boolean {
            contract { returns(true) implies (items is MutableList<Int>) }
            return items is MutableList<Int>
        }
        fun unchecked(old: List<Int>, next: List<Int>) {
            var x = old
            x = next
            if (isMutable(x)) listOf(1).forEach { _ -> x.also { unchecked -> unchecked.clear() } }
        }
        fun inForEach(old: List<Int>, next: List<Int>, sink: ((Boolean) -> Unit)?) {
            var x = old
            x = next
            sink?.invoke(x is MutableList<Int>) ?: return
            if (isMutable(x)) listOf(1).forEach { _ -> x.also { inForEach -> inForEach.clear() } }
        }
        fun calledAround(old: List<Int>, next: List<Int>, sink: ((Boolean) -> Unit)?) {
            var x = old
            x = next
            fun log() = println()
            log()
            sink?.invoke(x is MutableList<Int>) ?: return
            log()
            if (isMutable(x)) x.also { calledAround -> calledAround.clear() }
        }
        class Holder(private val old: List<Int>, private val next: List<Int>, private val sink: ((Boolean) -> Unit)?) {
            val size: Int
                get() {
                    var x = old
                    x = next
                    sink?.invoke(x is MutableList<Int>) ?: return 0
                    if (isMutable(x)) x.also { inGetter -> inGetter.clear() }
                    return x.size
                }
        }
        """
        alsoUses(code) shouldBe listOf("also { unchecked -> unchecked.clear() }")
    }

    @Test
    fun `tracks callbacks added by compound assignment`() {
        val code = """
        class Registry<T> {
            var listeners: List<T> = emptyList()
        }
        fun member() = Registry<(MutableList<Int>) -> Unit>().apply {
            listeners += { added: MutableList<Int> -> added.clear() }
        }
        fun local() = run {
            var callbacks: List<(MutableList<Int>) -> Unit> = emptyList()
            callbacks += { localAdded: MutableList<Int> -> localAdded.clear() }
            callbacks += { addedLater: MutableList<Int> -> addedLater.clear() }
            Registry<(MutableList<Int>) -> Unit>().apply { listeners = callbacks }
        }
        fun discarded() = Registry<(MutableList<Int>) -> Unit>().apply {
            var others: List<(MutableList<Int>) -> Unit> = emptyList()
            others += { notAdded: MutableList<Int> -> notAdded.clear() }
        }
        fun removedFromProperty() = Registry<(MutableList<Int>) -> Unit>().apply {
            listeners -= { removedFromProperty: MutableList<Int> -> removedFromProperty.clear() }
        }
        fun removedFromLocal() = Registry<(MutableList<Int>) -> Unit>().apply {
            var callbacks = emptyList<(MutableList<Int>) -> Unit>()
            callbacks += { kept: MutableList<Int> -> kept.clear() }
            callbacks -= { removedFromLocal: MutableList<Int> -> removedFromLocal.clear() }
            listeners = callbacks
        }
        """
        names(code) shouldBe listOf("added", "localAdded", "addedLater", "kept")
    }

    @Test
    fun `follows stores inside lambdas that may run`() {
        val code = """
        class Registry<T>(var handler: T? = null, var deferred: List<() -> Unit> = emptyList())
        inline fun <R> locked(block: () -> R): R = block()
        fun indexed() = Registry<(MutableList<Int>) -> Unit>().apply {
            listOf(1).forEachIndexed { _, _ -> handler = { indexed: MutableList<Int> -> indexed.clear() } }
        }
        fun helper() = Registry<(MutableList<Int>) -> Unit>().apply {
            locked { handler = { inHelper: MutableList<Int> -> inHelper.clear() } }
        }
        fun explicitInvoke() = Registry<(MutableList<Int>) -> Unit>().apply {
            val install = { handler = { explicitInvoke: MutableList<Int> -> explicitInvoke.clear() } }
            install.invoke()
        }
        fun dormant() = Registry<(MutableList<Int>) -> Unit>().apply {
            val unread = lazy { handler = { unreadLazy: MutableList<Int> -> unreadLazy.clear() } }
            repeat((0)) { handler = { zeroRepeats: MutableList<Int> -> zeroRepeats.clear() } }
            repeat(action = { handler = { namedZero: MutableList<Int> -> namedZero.clear() } }, times = 0)
            listOf({ handler = { unusedList: MutableList<Int> -> unusedList.clear() } })
            Pair(1, { handler = { unusedPair: MutableList<Int> -> unusedPair.clear() } })
            sequence { handler = { unusedBuilder: MutableList<Int> -> unusedBuilder.clear() }; yield(1) }
            sequenceOf(1).map { item -> handler = { unusedStage: MutableList<Int> -> unusedStage.clear() }; item }
            sequenceOf({ handler = { element: MutableList<Int> -> element.clear() } }).toList()
            val inner = sequenceOf(1).map { item -> handler = { nestedStage: MutableList<Int> -> nestedStage.clear() }; item }
            sequenceOf(inner).toList()
        }
        fun consume() = Registry<(MutableList<Int>) -> Unit>().apply {
            val stages = sequenceOf(1).map { item -> handler = { consumed: MutableList<Int> -> consumed.clear() }; item }
            val alias = stages
            alias.filter { it > 0 }.toList()
        }
        fun keepForLater() = Registry<(MutableList<Int>) -> Unit>().apply {
            deferred = listOf({ handler = { keptForLater: MutableList<Int> -> keptForLater.clear() } })
        }
        """
        names(code) shouldBe listOf("indexed", "inHelper", "explicitInvoke", "consumed", "keptForLater")
    }

    @Test
    fun `resolves reassigned locals read in deferred lambdas and getters`() {
        val code = """
        class Registry<T>(var handler: T? = null, var onReady: (() -> Unit)? = null)
        fun deferredRead() = Registry<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { first: MutableList<Int> -> first.clear() }
            cb = { second: MutableList<Int> -> second.clear() }
            onReady = { handler = cb }
        }
        fun dormantWrite() = Registry<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { initial: MutableList<Int> -> initial.clear() }
            val unused = { cb = { impossible: MutableList<Int> -> impossible.clear() } }
            onReady = { handler = cb }
        }
        fun synchronousRead() = Registry<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { beforeLoop: MutableList<Int> -> beforeLoop.clear() }
            listOf(1).forEach { _ -> handler = cb }
            cb = { afterLoop: MutableList<Int> -> afterLoop.clear() }
        }
        fun invokedAlias() = Registry<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { beforeAlias: MutableList<Int> -> beforeAlias.clear() }
            val install = { handler = cb }
            val alias = install
            cb = { duringAlias: MutableList<Int> -> duringAlias.clear() }
            alias.invoke()
            cb = { afterAlias: MutableList<Int> -> afterAlias.clear() }
        }
        fun repeatedRead() = Registry<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { firstIteration: MutableList<Int> -> firstIteration.clear() }
            listOf(1, 2).forEachIndexed { _, _ ->
                handler = cb
                cb = { nextIteration: MutableList<Int> -> nextIteration.clear() }
            }
        }
        fun directAndEscaped() = Registry<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { atCall: MutableList<Int> -> atCall.clear() }
            fun install() { handler = cb }
            install()
            cb = { atEscape: MutableList<Int> -> atEscape.clear() }
            onReady = ::install
            cb = { afterEscape: MutableList<Int> -> afterEscape.clear() }
        }
        fun escapeBetweenCalls() = Registry<(MutableList<Int>) -> Unit>().apply {
            fun observe() = println()
            observe()
            var cb: (MutableList<Int>) -> Unit = { overwrittenBetween: MutableList<Int> -> overwrittenBetween.clear() }
            cb = { afterOverwrite: MutableList<Int> -> afterOverwrite.clear() }
            onReady = { handler = cb }
            observe()
        }
        val fromGetter get() = Registry<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { overwritten: MutableList<Int> -> overwritten.clear() }
            cb = { inGetter: MutableList<Int> -> inGetter.clear() }
            handler = cb
        }
        """
        names(code) shouldBe listOf(
            "second", "initial", "beforeLoop", "duringAlias", "firstIteration", "nextIteration",
            "atCall", "atEscape", "afterEscape", "afterOverwrite", "inGetter",
        )
    }

    @Test
    fun `links writes through var fields and top level aliases`() {
        val code = """
        class Registry<T>(var handler: T? = null)
        class Holder<T> {
            var registry = Registry<T>()
            var backed = Registry<T>()
                get() = field
            val computed: Registry<T>
                get() = Registry()
            var looksBacked = Registry<T>()
                get() = Registry()
        }
        private val shared = Registry<(MutableList<Int>) -> Unit>()
        private val alias = shared
        private val other = Registry<(MutableList<Int>) -> Unit>()
        fun throughVarField() = Holder<(MutableList<Int>) -> Unit>().apply {
            registry.handler = { varField: MutableList<Int> -> varField.clear() }
        }
        fun throughBackingField() = Holder<(MutableList<Int>) -> Unit>().apply {
            backed.handler = { backingField: MutableList<Int> -> backingField.clear() }
        }
        fun temporaryGetterResults() = Holder<(MutableList<Int>) -> Unit>().apply {
            computed.handler = { computed: MutableList<Int> -> computed.clear() }
            looksBacked.handler = { ignoredField: MutableList<Int> -> ignoredField.clear() }
            val snapshot = computed
            snapshot.handler = { temporaryAlias: MutableList<Int> -> temporaryAlias.clear() }
        }
        fun throughAlias() = shared.also { alias.handler = { topLevelAlias: MutableList<Int> -> topLevelAlias.clear() } }
        fun throughOther() = shared.also { other.handler = { otherRegistry: MutableList<Int> -> otherRegistry.clear() } }
        """
        names(code) shouldBe listOf("varField", "backingField", "topLevelAlias")
    }

    @Test
    fun `forwards stdlib references and stores`() {
        val code = """
        class Hub<T> {
            @Suppress("AvoidMutableCollections")
            val handlers = mutableMapOf<String, T>()
        }
        fun lazyReference() = ({ lazyRef: MutableList<Int> -> lazyRef.size } to 1).let { (cb, _) -> cb.let(::lazyOf) }
        fun putAllPairs() = Hub<(MutableList<Int>) -> Unit>().apply {
            handlers.putAll(listOf("k" to { putAll: MutableList<Int> -> putAll.clear() }))
        }
        fun lookup() = Hub<(MutableList<Int>) -> Unit>().apply {
            val cb = { lookedUp: MutableList<Int> -> lookedUp.clear() }
            handlers.containsValue(cb)
        }
        fun lookupReference() = run {
            val map = emptyMap<(MutableList<Int>) -> Unit, (MutableList<Int>) -> Unit>()
            ({ keyOnly: MutableList<Int> -> keyOnly.clear() } to 1).let { (cb, _) -> cb.let(map::get) }
        }
        fun transformReference(source: List<MutableList<Int>>) =
            ({ transformOnly: MutableList<Int> -> transformOnly.size } to 1).let { (cb, _) ->
                cb.let(source::map) to { returned: MutableList<Int> -> returned.size }
            }
        """
        names(code) shouldBe listOf("lazyRef", "putAll", "returned")
    }

    @Test
    fun `tracks only values stored by JDK map mutations`() {
        val code = """
        class Hub<T> {
            @Suppress("AvoidMutableCollections")
            val handlers = mutableMapOf<String, T>()
        }
        fun putIfAbsent() = Hub<(MutableList<Int>) -> Unit>().apply {
            handlers.putIfAbsent("key") { inserted: MutableList<Int> -> inserted.clear() }
        }
        fun compute() = Hub<(MutableList<Int>) -> Unit>().apply {
            handlers.compute("key") { _, _ -> { computed: MutableList<Int> -> computed.clear() } }
        }
        fun computeIfAbsent() = Hub<(MutableList<Int>) -> Unit>().apply {
            fun make(key: String) = { created: MutableList<Int> -> if (key.isNotEmpty()) created.clear() }
            handlers.computeIfAbsent("key", ::make)
        }
        fun computeIfPresent() = Hub<(MutableList<Int>) -> Unit>().apply {
            handlers["key"] = { _ -> }
            handlers.computeIfPresent("key") { _, _ -> { updated: MutableList<Int> -> updated.clear() } }
        }
        fun merge() = Hub<(MutableList<Int>) -> Unit>().apply {
            handlers["existing"] = { _ -> }
            handlers.merge("existing", { _ -> }) { _, _ -> { merged: MutableList<Int> -> merged.clear() } }
            handlers.merge("missing", { supplied: MutableList<Int> -> supplied.clear() }) { _, current -> current }
        }
        fun replace() = Hub<(MutableList<Int>) -> Unit>().apply {
            handlers["key"] = { _ -> }
            handlers.replace("key") { replacement: MutableList<Int> -> replacement.clear() }
        }
        fun conditionalReplace(expected: (MutableList<Int>) -> Unit) = Hub<(MutableList<Int>) -> Unit>().apply {
            handlers["key"] = expected
            handlers.replace("key", expected, { newValue: MutableList<Int> -> newValue.clear() })
            handlers.replace("key", { comparisonOnly: MutableList<Int> -> comparisonOnly.clear() }, { _ -> })
        }
        """
        names(code) shouldBe listOf(
            "inserted", "computed", "created", "updated", "merged", "supplied", "replacement", "newValue",
        )
    }

    @Test
    fun `indexes many callback declarations within the file visit budget`() {
        val callbacks = (1..2_000).joinToString("\n") { "val cb$it = { callback$it: MutableList<Int> -> callback$it.clear() }" }
        val file = compileContentForTest(
            """
            class Registry<T>(var handler: T? = null)
            fun example() = run {
                $callbacks
                Registry<(MutableList<Int>) -> Unit>().apply { handler = cb1 }
            }
            """.trimIndent(),
        )
        val context = env.getContextForPaths(listOf(file))
        val rule = AvoidMutableCollections(config)
        assertTimeoutPreemptively(Duration.ofSeconds(10)) { rule.visitFile(file, context) }
        rule.findings.mapNotNull { (it.entity.ktElement?.parent as? KtParameter)?.name } shouldBe listOf("callback1")
    }

    @Test
    fun `runs only consumed nested sequence stages in element order`() {
        val code = """
        class Registry<T>(var handler: T? = null)

        fun throughIterable() = Registry<(MutableList<Int>) -> Unit>().apply {
            sequenceOf(1).map {
                handler = { iterable: MutableList<Int> -> iterable.clear() }
                it
            }.asIterable().forEach { }
        }
        fun throughLoop() = Registry<(MutableList<Int>) -> Unit>().apply {
            val items = sequenceOf(1).map {
                handler = { loop: MutableList<Int> -> loop.clear() }
                it
            }
            for (item in items) { println(item) }
        }
        fun throughLoopWithCapturedRead() = Registry<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { beforeLoopSetup: MutableList<Int> -> beforeLoopSetup.clear() }
            val items = sequenceOf(1).map { handler = cb; it }.asIterable()
            cb = { atLoopConsumption: MutableList<Int> -> atLoopConsumption.clear() }
            for (item in items) println(item)
            cb = { afterLoopConsumption: MutableList<Int> -> afterLoopConsumption.clear() }
        }
        fun throughIterableWithStages() = Registry<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { beforeIterable: MutableList<Int> -> beforeIterable.clear() }
            val second: (MutableList<Int>) -> Unit = { fromIterableStage: MutableList<Int> -> fromIterableStage.clear() }
            sequenceOf(1).map { cb = second; it }.asIterable().forEach { handler = cb }
        }
        fun throughUnusedAdapter() = Registry<(MutableList<Int>) -> Unit>().apply {
            val unused = sequenceOf(1).map {
                handler = { unusedAdapter: MutableList<Int> -> unusedAdapter.clear() }
                it
            }.asIterable()
        }
        fun throughFlatten() = Registry<(MutableList<Int>) -> Unit>().apply {
            val inner = sequenceOf(1).map {
                handler = { flattened: MutableList<Int> -> flattened.clear() }
                it
            }
            sequenceOf(inner).flatten().toList()
        }
        fun throughFlatMap() = Registry<(MutableList<Int>) -> Unit>().apply {
            sequenceOf(1).flatMap {
                sequenceOf(it).map { n ->
                    handler = { mapped: MutableList<Int> -> mapped.clear() }
                    n
                }
            }.toList()
        }
        fun collectAsElements() = Registry<(MutableList<Int>) -> Unit>().apply {
            val inner = sequenceOf(1).map {
                handler = { unconsumed: MutableList<Int> -> unconsumed.clear() }
                it
            }
            sequenceOf(inner).toList()
        }
        fun successiveStages() = Registry<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { upstreamInitial: MutableList<Int> -> upstreamInitial.clear() }
            val second: (MutableList<Int>) -> Unit = { upstreamSecond: MutableList<Int> -> upstreamSecond.clear() }
            sequenceOf(1).map { cb = second; it }.map { handler = cb; it }.toList()
        }
        fun sequenceControl() = Registry<(MutableList<Int>) -> Unit>().apply {
            sequenceOf(1).map {
                handler = { directTerminal: MutableList<Int> -> directTerminal.clear() }
                it
            }.toList()
        }
        """
        names(code) shouldBe listOf(
            "iterable", "loop", "atLoopConsumption", "fromIterableStage", "flattened", "mapped",
            "upstreamSecond", "directTerminal",
        )
    }

    @Test
    fun `distinguishes reference results from inputs that are only consumed`() {
        val code = """
        fun plusResult() =
            ({ plusOperand: MutableList<Int> -> plusOperand.size } to 1).let { (cb, _) ->
                cb.let(emptyList<(MutableList<Int>) -> Int>()::plus)
            }
        fun identityResult() =
            ({ identity: MutableList<Int> -> identity.clear() } to 1).let { (cb, _) ->
                cb.let(::requireNotNull)
            }
        fun getterResult() =
            (listOf { boundGet: MutableList<Int> -> boundGet.clear() } to 1).let { (actions, _) ->
                0.let(actions::get)
            }
        fun subscriptControl() =
            (listOf { directGet: MutableList<Int> -> directGet.clear() } to 1).let { (actions, _) ->
                actions[0]
            }
        fun transformInput(source: List<MutableList<Int>>) =
            ({ transform: MutableList<Int> -> transform.size } to 1).let { (cb, _) ->
                cb.let(source::map) to { transformControl: MutableList<Int> -> transformControl.size }
            }
        fun lookupInput() = run {
            val map = emptyMap<(MutableList<Int>) -> Unit, (MutableList<Int>) -> Unit>()
            ({ keyOnly: MutableList<Int> -> keyOnly.clear() } to 1).let { (cb, _) -> cb.let(map::get) }
        }
        """
        names(code) shouldBe listOf(
            "plusOperand", "identity", "boundGet", "directGet", "transformControl",
        )
    }

    @Test
    fun `tracks concrete backed open properties and returned values from Java SAM remappers`() {
        val code = """
        open class Holder<T> {
            @Suppress("AvoidMutableCollections")
            open val callbacks = mutableListOf<T>()
        }
        class FreshHolder<T> : Holder<T>() {
            @Suppress("AvoidMutableCollections")
            override val callbacks: MutableList<T> get() = mutableListOf()
        }
        class Hub<T> {
            @Suppress("AvoidMutableCollections")
            val handlers = mutableMapOf<String, T>()
        }
        fun openBacked() = Holder<(MutableList<Int>) -> Unit>().apply {
            callbacks.add { openBacked: MutableList<Int> -> openBacked.clear() }
        }
        fun openAliased() = run {
            val original = Holder<(MutableList<Int>) -> Unit>()
            val alias = original
            alias.also { alias.callbacks.add { aliased: MutableList<Int> -> aliased.clear() } }
        }
        fun openTyped(holder: Holder<(MutableList<Int>) -> Unit>) = holder.also {
            holder.callbacks.add { openTyped: MutableList<Int> -> openTyped.clear() }
        }
        fun overrideGetter() = FreshHolder<(MutableList<Int>) -> Unit>().apply {
            callbacks.add { computedOverride: MutableList<Int> -> computedOverride.clear() }
        }
        fun baseTypedOverride() = run {
            val holder: Holder<(MutableList<Int>) -> Unit> = FreshHolder()
            holder.apply { callbacks.add { baseTypedOverride: MutableList<Int> -> baseTypedOverride.clear() } }
        }
        fun unusedSam() = Holder<(MutableList<Int>) -> Unit>().apply {
            val unused = java.util.function.Function<String, Unit> {
                callbacks.add { unusedSam: MutableList<Int> -> unusedSam.clear() }
            }
        }
        fun samRemapper() = Hub<(MutableList<Int>) -> Unit>().apply {
            val cb = { sam: MutableList<Int> -> sam.clear() }
            handlers.computeIfAbsent("key", java.util.function.Function { cb })
        }
        fun samDiscards() = Hub<(MutableList<Int>) -> Unit>().apply {
            val cb = { samDiscarded: MutableList<Int> -> samDiscarded.clear() }
            val harmless = { _: List<Int> -> }
            handlers.computeIfAbsent("key", java.util.function.Function { println(cb); harmless })
        }
        fun directRemapper() = Hub<(MutableList<Int>) -> Unit>().apply {
            val cb = { directRemapper: MutableList<Int> -> directRemapper.clear() }
            handlers.computeIfAbsent("key") { cb }
        }
        """
        names(code) shouldBe listOf(
            "openBacked", "aliased", "openTyped", "sam", "directRemapper",
        )
    }

    @Test
    fun `tracks rewritten and incomplete call targets and compound escapes`() {
        val code = """
        class Registry<T>(
            var handler: T? = null,
            var deferred: List<() -> Unit> = emptyList(),
            var onReady: (() -> Unit)? = null,
        ) {
            val mutableDeferred = mutableListOf<() -> Unit>()
        }
        fun compoundEscape() = Registry<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { plusOriginal: MutableList<Int> -> plusOriginal.clear() }
            deferred += { handler = cb }
            cb = { plusLater: MutableList<Int> -> plusLater.clear() }
        }
        fun mutatingCompoundEscape() = Registry<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { mutatingPlusOriginal: MutableList<Int> -> mutatingPlusOriginal.clear() }
            mutableDeferred += { handler = cb }
            cb = { mutatingPlusLater: MutableList<Int> -> mutatingPlusLater.clear() }
        }
        fun compoundRemove() = Registry<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { minusOriginal: MutableList<Int> -> minusOriginal.clear() }
            deferred -= { handler = cb }
            cb = { minusLater: MutableList<Int> -> minusLater.clear() }
        }
        fun simpleEscapeControl() = Registry<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { eqOriginal: MutableList<Int> -> eqOriginal.clear() }
            onReady = { handler = cb }
            cb = { eqLater: MutableList<Int> -> eqLater.clear() }
        }
        fun rewriteTarget() = Registry<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { rewriteBefore: MutableList<Int> -> rewriteBefore.clear() }
            var install: () -> Unit = { }
            val rewrite: () -> Unit = { install = { handler = cb } }
            cb = { rewritten: MutableList<Int> -> rewritten.clear() }
            rewrite.invoke()
            install.invoke()
        }
        fun mixedTarget(flag: Boolean, unknown: () -> Unit) = Registry<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { mixedOriginal: MutableList<Int> -> mixedOriginal.clear() }
            val second: (MutableList<Int>) -> Unit = { mixedSecond: MutableList<Int> -> mixedSecond.clear() }
            val action: () -> Unit = if (flag) ({ cb = second }) else unknown
            action.invoke()
            handler = cb
        }
        fun knownTarget(flag: Boolean) = Registry<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { knownOriginal: MutableList<Int> -> knownOriginal.clear() }
            val first: (MutableList<Int>) -> Unit = { knownFirst: MutableList<Int> -> knownFirst.clear() }
            val second: (MutableList<Int>) -> Unit = { knownSecond: MutableList<Int> -> knownSecond.clear() }
            val action: () -> Unit = if (flag) ({ cb = first }) else ({ cb = second })
            action.invoke()
            handler = cb
        }
        fun rewriteWithLiteral() = Registry<(MutableList<Int>) -> Unit>().apply {
            var install: () -> Unit = { }
            val rewrite: () -> Unit = {
                install = { handler = { rewrittenLiteral: MutableList<Int> -> rewrittenLiteral.clear() } }
            }
            rewrite.invoke()
            install.invoke()
        }
        fun rewriteUsingNamedFunction() = Registry<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { namedBefore: MutableList<Int> -> namedBefore.clear() }
            var install: () -> Unit = { }
            fun rewrite() { install = { handler = cb } }
            cb = { namedRewritten: MutableList<Int> -> namedRewritten.clear() }
            rewrite()
            install.invoke()
        }
        """
        names(code) shouldBe listOf(
            "plusOriginal", "plusLater", "mutatingPlusOriginal", "mutatingPlusLater", "eqOriginal",
            "eqLater", "rewritten", "mixedOriginal", "mixedSecond", "knownFirst", "knownSecond",
            "rewrittenLiteral", "namedRewritten",
        )
    }

    @Test
    fun `pairs local call continuations and handles recursive functions`() {
        val code = """
        class Registry<T>(var handler: T? = null, var onReady: (() -> Unit)? = null)
        fun separateContinuations(flag: Boolean) = Registry<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { overwritten: MutableList<Int> -> overwritten.clear() }
            fun observe() = println()
            if (flag) {
                cb = { reachableEscape: MutableList<Int> -> reachableEscape.clear() }
                onReady = { handler = cb }
                observe()
            } else {
                observe()
                cb = { otherContinuation: MutableList<Int> -> otherContinuation.clear() }
            }
        }
        fun ignoreDormantCaller() = Registry<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { beforeRegister: MutableList<Int> -> beforeRegister.clear() }
            fun register() { onReady = { handler = cb } }
            val unused = {
                register()
                cb = { fromUncalledCaller: MutableList<Int> -> fromUncalledCaller.clear() }
            }
            register()
            cb = { afterRegister: MutableList<Int> -> afterRegister.clear() }
        }
        fun recursive(flag: Boolean) = Registry<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { beforeRecursion: MutableList<Int> -> beforeRecursion.clear() }
            fun update(again: Boolean) {
                if (again) update(false) else cb = { afterRecursion: MutableList<Int> -> afterRecursion.clear() }
            }
            update(flag)
            handler = cb
        }
        """
        names(code) shouldBe listOf("reachableEscape", "beforeRegister", "afterRegister", "afterRecursion")
    }

    @Test
    fun `summarizes shared local callees within the file visit budget`() {
        val helpers = (1..10).joinToString("\n") { "fun step$it() { step${it - 1}(); step${it - 1}() }" }
        val file = compileContentForTest(
            """
            class Registry<T>(var handler: T? = null, var onReady: (() -> Unit)? = null)
            fun example() = Registry<(MutableList<Int>) -> Unit>().apply {
                var cb: (MutableList<Int>) -> Unit = { before: MutableList<Int> -> before.clear() }
                cb = { atEscape: MutableList<Int> -> atEscape.clear() }
                fun step0() {}
                $helpers
                step10()
                onReady = { handler = cb }
                step10()
                cb = { later: MutableList<Int> -> later.clear() }
            }
            """.trimIndent(),
        )
        val context = env.getContextForPaths(listOf(file))
        val rule = AvoidMutableCollections(config)
        assertTimeoutPreemptively(Duration.ofSeconds(5)) { rule.visitFile(file, context) }
        rule.findings.mapNotNull { (it.entity.ktElement?.parent as? KtParameter)?.name } shouldBe
            listOf("atEscape", "later")
    }

    @Test
    fun `treats receiver properties with unknown getters as stored`() {
        val code = """
        class Registry<T>(var handler: T? = null)
        interface HasRegistry<T> { val registry: Registry<T> }
        interface FreshRegistry<T> { val registry: Registry<T> get() = Registry() }
        class LazyHolder<T> { val registry by lazy { Registry<T>() } }
        class PlainHolder<T> { val registry = Registry<T>() }
        fun throughLazy() = LazyHolder<(MutableList<Int>) -> Unit>().apply {
            registry.handler = { lazyField: MutableList<Int> -> lazyField.clear() }
        }
        fun throughInterface(holder: HasRegistry<(MutableList<Int>) -> Unit>) = holder.apply {
            registry.handler = { interfaceField: MutableList<Int> -> interfaceField.clear() }
        }
        fun throughComputedDefault(holder: FreshRegistry<(MutableList<Int>) -> Unit>) = holder.apply {
            registry.handler = { computedDefault: MutableList<Int> -> computedDefault.clear() }
        }
        fun throughPlain() = PlainHolder<(MutableList<Int>) -> Unit>().apply {
            registry.handler = { plainField: MutableList<Int> -> plainField.clear() }
        }
        """
        names(code) shouldBe listOf("lazyField", "interfaceField", "plainField")
    }

    @Test
    fun `escapes lambdas stored by collection calls and concatenation`() {
        val code = """
        class Registry<T>(var handler: T? = null, var actions: List<() -> Unit> = emptyList()) {
            @Suppress("AvoidMutableCollections")
            val queued = mutableListOf<() -> Unit>()
        }
        fun added() = Registry<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { initialAdd: MutableList<Int> -> initialAdd.clear() }
            queued.add { handler = cb }
            cb = { laterAdd: MutableList<Int> -> laterAdd.clear() }
        }
        fun concatenated() = Registry<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { initialPlusEq: MutableList<Int> -> initialPlusEq.clear() }
            actions = actions + { handler = cb }
            cb = { laterPlusEq: MutableList<Int> -> laterPlusEq.clear() }
        }
        fun removed() = Registry<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { initialRemove: MutableList<Int> -> initialRemove.clear() }
            queued.remove { handler = cb }
            actions = actions - { handler = cb }
            cb = { laterRemove: MutableList<Int> -> laterRemove.clear() }
        }
        """
        names(code) shouldBe listOf("initialAdd", "laterAdd", "initialPlusEq", "laterPlusEq")
    }

    @Test
    fun `escapes lambdas unwrapped from a result`() {
        val code = """
        class Registry<T>(var handler: T? = null)
        fun keep(action: () -> Unit) = action
        fun unwrapped() = Registry<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { initialResult: MutableList<Int> -> initialResult.clear() }
            keep(Result.success({ handler = cb }).getOrThrow())
            cb = { laterResult: MutableList<Int> -> laterResult.clear() }
        }
        """
        names(code) shouldBe listOf("initialResult", "laterResult")
    }

    @Test
    fun `escapes object literal methods`() {
        val code = """
        interface Action { fun perform() }
        class Registry<T>(var handler: T? = null, var onRun: Action? = null)
        fun stored() = Registry<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { beforeObject: MutableList<Int> -> beforeObject.clear() }
            onRun = object : Action { override fun perform() { handler = cb } }
            cb = { afterObject: MutableList<Int> -> afterObject.clear() }
        }
        fun unused() = Registry<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { unusedObject: MutableList<Int> -> unusedObject.clear() }
            val unused = object : Action { override fun perform() { handler = cb } }
        }
        """
        names(code) shouldBe listOf("beforeObject", "afterObject")
    }

    @Test
    fun `runs lambdas queued in local collections when their elements are invoked`() {
        val code = """
        class Registry<T>(var handler: T? = null)
        fun queued() = Registry<(MutableList<Int>) -> Unit>().apply {
            @Suppress("AvoidMutableCollections")
            val queue = mutableListOf<() -> Unit>()
            queue.add { handler = { queuedRun: MutableList<Int> -> queuedRun.clear() } }
            queue.forEach { it() }
        }
        fun looped() = Registry<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { beforeQueue: MutableList<Int> -> beforeQueue.clear() }
            @Suppress("AvoidMutableCollections")
            val queue = mutableListOf<() -> Unit>()
            queue += { handler = cb }
            cb = { atLoop: MutableList<Int> -> atLoop.clear() }
            for (action in queue) action()
        }
        fun neverRun() = Registry<(MutableList<Int>) -> Unit>().apply {
            @Suppress("AvoidMutableCollections")
            val queue = mutableListOf<() -> Unit>()
            queue.add { handler = { neverRun: MutableList<Int> -> neverRun.clear() } }
        }
        """
        names(code) shouldBe listOf("queuedRun", "atLoop")
    }

    @Test
    fun `consumes sequences in any eager call`() {
        val code = """
        class Registry<T>(var handler: T? = null)
        fun maxOfTerminal() = Registry<(MutableList<Int>) -> Unit>().apply {
            sequenceOf(1).map { handler = { maxOfStage: MutableList<Int> -> maxOfStage.clear() }; it }.maxOf { it }
        }
        fun mapToTerminal() = Registry<(MutableList<Int>) -> Unit>().apply {
            @Suppress("AvoidMutableCollections")
            val out = mutableListOf<Int>()
            sequenceOf(1).map { handler = { mapToStage: MutableList<Int> -> mapToStage.clear() }; it }.mapTo(out) { it }
        }
        fun addAllArgument() = Registry<(MutableList<Int>) -> Unit>().apply {
            @Suppress("AvoidMutableCollections")
            val out = mutableListOf<Int>()
            out.addAll(sequenceOf(1).map { handler = { addAllStage: MutableList<Int> -> addAllStage.clear() }; it })
        }
        fun plusArgument() = Registry<(MutableList<Int>) -> Unit>().apply {
            val combined = listOf(0) + sequenceOf(1).map { handler = { plusStage: MutableList<Int> -> plusStage.clear() }; it }
        }
        fun unconsumed() = Registry<(MutableList<Int>) -> Unit>().apply {
            val staged = sequenceOf(1).map { handler = { unconsumedStage: MutableList<Int> -> unconsumedStage.clear() }; it }
            val adapted = sequenceOf(1).map { handler = { adaptedStage: MutableList<Int> -> adaptedStage.clear() }; it }
                .asIterable()
        }
        """
        names(code) shouldBe listOf("maxOfStage", "mapToStage", "addAllStage", "plusStage")
    }

    @Test
    fun `sees writes from lambdas that escaped before the reader`() {
        val code = """
        class Registry<T>(
            var handler: T? = null,
            var onReady: (() -> Unit)? = null,
            var onOther: (() -> Unit)? = null,
        )
        fun writerFirst() = Registry<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { initialWriter: MutableList<Int> -> initialWriter.clear() }
            onOther = { cb = { fromOther: MutableList<Int> -> fromOther.clear() } }
            onReady = { handler = cb }
        }
        fun exclusive(flag: Boolean) = Registry<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { initialExclusive: MutableList<Int> -> initialExclusive.clear() }
            if (flag) {
                onOther = { cb = { exclusiveWriter: MutableList<Int> -> exclusiveWriter.clear() } }
            } else {
                onReady = { handler = cb }
            }
        }
        """
        names(code) shouldBe listOf("initialWriter", "fromOther", "initialExclusive")
    }

    @Test
    fun `keeps possible external call targets and later function values`() {
        val code = """
        class Registry<T>(var handler: T? = null, var onReady: (() -> Unit)? = null)
        fun maybeExternal(external: () -> Unit, flag: Boolean) = Registry<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { beforeMaybe: MutableList<Int> -> beforeMaybe.clear() }
            var action: () -> Unit = external
            if (flag) action = { cb = { insideMaybe: MutableList<Int> -> insideMaybe.clear() } }
            action()
            handler = cb
        }
        fun laterFunctionValue() = Registry<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { beforeRaw: MutableList<Int> -> beforeRaw.clear() }
            var action: () -> Unit = {}
            val runner = { action() }
            action = { handler = cb }
            cb = { afterRaw: MutableList<Int> -> afterRaw.clear() }
            onReady = runner
        }
        """
        names(code) shouldBe listOf("beforeMaybe", "insideMaybe", "afterRaw")
    }

    private fun names(code: String): List<String?> =
        AvoidMutableCollections(config).compileAndLintWithContext(env, code)
            .mapNotNull { (it.entity.ktElement?.parent as? KtParameter)?.name }

    private fun alsoUses(code: String): List<String?> =
        AvoidMutableCollections(Config.empty).compileAndLintWithContext(env, code)
            .map { it.entity.ktElement?.text }
            .filter { it?.startsWith("also") == true }
}
