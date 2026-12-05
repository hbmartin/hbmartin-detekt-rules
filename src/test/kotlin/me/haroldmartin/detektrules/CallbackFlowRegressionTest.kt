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
            sink?.invoke(x is MutableList<Int>) ?: throw IllegalStateException()
            if (isMutable(x)) x.also { throwsOnNull -> throwsOnNull.clear() }
        }
        """
        val findings = AvoidMutableCollections(Config.empty).compileAndLintWithContext(env, code)
        findings.map { it.entity.ktElement?.text }.filter { it?.startsWith("also") == true } shouldBe listOf(
            "also { nullPath -> nullPath.clear() }",
            "also { skipCheck -> skipCheck.clear() }",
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
}
