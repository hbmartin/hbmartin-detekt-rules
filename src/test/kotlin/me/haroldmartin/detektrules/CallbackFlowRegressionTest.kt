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

    private fun names(code: String): List<String?> =
        AvoidMutableCollections(config).compileAndLintWithContext(env, code)
            .mapNotNull { (it.entity.ktElement?.parent as? KtParameter)?.name }

    private fun alsoUses(code: String): List<String?> =
        AvoidMutableCollections(Config.empty).compileAndLintWithContext(env, code)
            .map { it.entity.ktElement?.text }
            .filter { it?.startsWith("also") == true }
}
