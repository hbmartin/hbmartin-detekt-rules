package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.test.TestConfig
import dev.detekt.test.junit.KotlinCoreEnvironmentTest
import dev.detekt.test.lintWithContext
import dev.detekt.test.utils.KotlinEnvironmentContainer
import io.kotest.matchers.shouldBe
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.psiUtil.parentsWithSelf
import org.junit.jupiter.api.Test

@KotlinCoreEnvironmentTest
internal class CollectionSignatureTest(private val env: KotlinEnvironmentContainer) {
    private val allowLocal = TestConfig("allowPrivate" to true, "allowLocal" to true)

    private fun owners(code: String, config: Config = allowLocal) =
        AvoidMutableCollections(config).lintWithContext(env, code).map { finding ->
            finding.entity.ktElement.parentsWithSelf.firstNotNullOfOrNull {
                (it as? KtNamedFunction)?.name ?: (it as? KtProperty)?.name
            }
        }

    @Test
    fun `retained and erased slots`() {
        val code = """
            fun conditional(ready: Boolean) = if (ready) {
                listOf({ discarded: MutableList<Int> -> discarded.size });
                { returned: MutableList<Int> -> returned.size }
            } else null
            fun widened(flag: Boolean) = if (flag) {
                { left: MutableList<Int> -> 1 }
            } else {
                { right: MutableList<Int> -> "x" }
            }
            fun pair() = Pair({ kept: MutableList<Int> -> kept.size }, { erased: MutableList<Int> -> erased.size } as Any)
            fun map() = mapOf("x" to { mapped: MutableList<Int> -> mapped.size })
            fun qualifiedPair() = 1.to { qualified: MutableSet<Int> -> qualified.size }
            fun receiverPair() = ({ receiver: MutableList<Int> -> receiver.size }).to(1)
            fun mutable() = mutableListOf({ element: MutableList<Int> -> element.size })
            class HandlerBox<T>(val handler: T)
            val boxed = HandlerBox({ contained: MutableSet<Int> -> contained.size })
            private val values = listOf(mutableListOf(1))
            val counted = values.map { discardedTop: MutableList<Int> -> discardedTop.size }
        """.trimIndent()
        val findings = AvoidMutableCollections(allowLocal).lintWithContext(env, code)
        findings.map {
            it.entity.location.source.line to ((it.entity.ktElement as? KtNamedFunction)?.name
                ?: (it.entity.ktElement as? KtProperty)?.name
                ?: it.entity.ktElement.text)
        } shouldBe listOf(
            3 to "MutableList<Int>",
            6 to "MutableList<Int>",
            8 to "MutableList<Int>",
            10 to "pair",
            11 to "map",
            12 to "qualifiedPair",
            13 to "receiverPair",
            14 to "mutable",
            14 to "mutableListOf({ element: MutableList<Int> -> element.size })",
            16 to "boxed",
        )
    }

    @Test
    fun `opaque calls and containers`() {
        val code = """
            fun <T, R> memoize(function: (T) -> R): (T) -> R = function
            fun mapped() = listOf(1).map { { mapped: MutableList<Int> -> mapped.size } }
            val memo = memoize { memoized: MutableList<Int> -> memoized.size }
            fun firstOf() = listOf({ first: MutableList<Int> -> first.size }).first()
            fun plus() = listOf({ left: MutableList<Int> -> 1 }) + listOf({ right: MutableList<Int> -> 2 })
            fun built() = buildList { add({ built: MutableSet<Int> -> built.size }) }
            fun discarded() = run {
                listOf({ dropped: MutableList<Int> -> dropped.size });
                { kept: MutableList<Int> -> kept.size }
            }
            fun counted() = listOf({ counted: MutableList<Int> -> counted.size }).map { 1 }
            private fun hidden() = listOf(1).map { { hidden: MutableList<Int> -> hidden.size } }
        """.trimIndent()
        owners(code) shouldBe listOf(
            "mapped", "memo", "firstOf", "plus", "built", "discarded",
        )
    }

    @Test
    fun `forwarding and widening`() {
        val code = """
            fun factory() = ({ ignored: MutableList<Int> -> ignored.size }).let {
                { exposed: MutableList<Int> -> exposed.size }
            }
            val retained = ({ kept: MutableList<Int> -> kept.size }).also {
                listOf({ ignoredAction: MutableList<Int> -> ignoredAction.size })
            }
            val pair = 1.to(run {
                listOf({ ignoredPair: MutableList<Int> -> ignoredPair.size });
                { keptPair: MutableList<Int> -> keptPair.size }
            })
            val aliased = ({ forwarded: MutableList<Int> -> forwarded.size }).let { val same = it; same }
            val receiver = ({ forwardedReceiver: MutableList<Int> -> forwardedReceiver.size }).run { val same = this; same }

            fun <T> widen(f: (T) -> String): (T) -> CharSequence = f
            fun <T> boxedWiden(f: (T) -> String): List<(T) -> CharSequence> = listOf(f)
            fun <T, R> eraseResult(f: (T) -> R): (T) -> Any? = f
            val widened = widen { widened: MutableList<Int> -> widened.toString() }
            val nested = boxedWiden { nested: MutableList<Int> -> nested.toString() }
            val erased = eraseResult(fun (value: Int): MutableList<Int> = mutableListOf(value))
        """.trimIndent()
        owners(code) shouldBe listOf(
            "factory", "retained", "pair", "aliased", "receiver", "widened", "nested",
        )
    }

    @Test
    fun `destructured and empty registries`() {
        val code = """
            class Registry<T>(var handler: T? = null) {
                fun register(callback: T) { handler = callback }
            }
            fun destructured() = ({ picked: MutableList<Int> -> picked.size } to 1).let { (callback, _) -> callback }
            fun ignored() = ({ dropped: MutableList<Int> -> dropped.size } to 1).let { 2 }
            fun registered() = Registry<(MutableList<Int>) -> Unit>().apply {
                register { handled: MutableList<Int> -> handled.clear() }
            }
            fun stored() = Registry<(MutableList<Int>) -> Unit>().also { receiver ->
                val registry = receiver
                val callback = { stored: MutableList<Int> -> stored.clear() }
                registry.handler = callback
            }
            fun unrelatedAlso() = ({ kept: MutableList<Int> -> kept.size }).also {
                println(it)
                listOf({ dropped: MutableList<Int> -> dropped.size })
            }
            fun unrelatedApply() = Registry<(MutableList<Int>) -> Int>().apply {
                println(this)
                listOf({ dropped: MutableList<Int> -> dropped.size })
            }
            fun skipped() = ({ dropped: MutableList<Int> -> dropped.size } to 1).let { (_, number) ->
                { selected: MutableList<Int> -> selected.size + number }
            }
            fun inspected() = Pair({ dropped: MutableList<Int> -> dropped.size }, 1).let { (callback, _) ->
                println(callback);
                { selected: MutableList<Int> -> selected.size }
            }
        """.trimIndent()
        owners(code) shouldBe listOf(
            "destructured", "registered", "stored", "unrelatedAlso", "unrelatedApply", "skipped", "inspected",
        )
    }

    @Test
    fun `registries independent of writes`() {
        val code = """
            class Registry<T>(var handler: T? = null) {
                fun register(callback: T) { handler = callback }
            }
            class Holder<T>(val registry: Registry<T>)
            fun listed() = ({ listed: MutableList<Int> -> listed.size } to 1).let { (callback, _) -> listOf(callback).first() }
            fun paired() = ({ paired: MutableList<Int> -> paired.size } to 1).let { (callback, _) -> (callback to 1).first }
            fun received() = ({ received: MutableList<Int> -> received.size } to 1).let { (callback, _) ->
                with(callback) { this }
            }
            fun returned() = ({ returned: MutableList<Int> -> returned.size } to 1).let { (callback, _) ->
                val registry = Registry<(MutableList<Int>) -> Int>()
                registry.register(callback)
                registry
            }
            fun iterated() = Registry<(MutableList<Int>) -> Unit>().apply {
                listOf({ iterated: MutableList<Int> -> iterated.clear() }).forEach { register(it) }
            }
            fun referenced() = Registry<(MutableList<Int>) -> Unit>().apply {
                listOf({ referenced: MutableList<Int> -> referenced.clear() }).forEach(::register)
            }
            fun forwarded() = Registry<(MutableList<Int>) -> Unit>().apply {
                val callback = { forwarded: MutableList<Int> -> forwarded.clear() }
                callback.let { register(it) }
            }
            fun cast() = Registry<(MutableList<Int>) -> Unit>().apply {
                (this as Registry<(MutableList<Int>) -> Unit>).handler = { cast: MutableList<Int> -> cast.clear() }
            }
            fun aliased() = Registry<(MutableList<Int>) -> Unit>().apply {
                var target: Registry<(MutableList<Int>) -> Unit>? = null
                target = this
                target?.handler = { aliased: MutableList<Int> -> aliased.clear() }
            }
            fun held() = Registry<(MutableList<Int>) -> Unit>().apply {
                val holder = Holder(this)
                holder.registry.handler = { held: MutableList<Int> -> held.clear() }
            }
            fun chained() = Registry<(MutableList<Int>) -> Unit>().also { r0 ->
                val r1 = r0
                val r2 = r1
                val r3 = r2
                val r4 = r3
                val r5 = r4
                val r6 = r5
                val r7 = r6
                val r8 = r7
                val r9 = r8
                r9.handler = { chained: MutableList<Int> -> chained.clear() }
            }
            fun separate() = Registry<(MutableList<Int>) -> Int>().apply {
                val self = this
                println(self)
                val other = listOf({ dropped: MutableList<Int> -> dropped.size })
                println(other)
            }
            fun unused() = ({ dropped: MutableList<Int> -> dropped.size } to 1).let { (callback, _) ->
                val registry = Registry<(MutableList<Int>) -> Int>()
                println(callback)
                registry
            }
        """.trimIndent()
        owners(code) shouldBe listOf(
            "listed", "paired", "received", "returned", "iterated", "referenced", "forwarded", "cast",
            "aliased", "held", "chained", "separate", "unused",
        )
    }

    @Test
    fun `returned branches and labeled results`() {
        val code = """
            class Registry<T>(var handler: T? = null)
            fun onlyCondition() = ({ discarded: MutableList<Int> -> discarded.size } to 1).let { (callback, _) ->
                if (callback.toString().isEmpty()) {
                    { left: MutableList<Int> -> left.size }
                } else {
                    { right: MutableList<Int> -> right.size }
                }
            }
            fun onlyFinally() = ({ discarded: MutableList<Int> -> discarded.size } to 1).let { (callback, _) ->
                try {
                    { kept: MutableList<Int> -> kept.size }
                } finally {
                    println(callback)
                }
            }
            fun sharedRead() = ({ discarded: MutableList<Int> -> discarded.size } to 1).let { (callback, id) ->
                println(callback to id)
                return@let { keptId: MutableList<Int> -> keptId.size + id }
            }
            fun storeInFinally() = ({ stored: MutableList<Int> -> stored.size } to 1).let { (callback, _) ->
                val registry = Registry<(MutableList<Int>) -> Int>()
                try {
                    return@let registry
                } finally {
                    registry.handler = callback
                }
            }
            fun <T> T.forward(): T = this
            fun forward() = ({ forwarded: MutableList<Int> -> forwarded.size } to 1).let { (callback, _) ->
                callback.forward()
            }
        """.trimIndent()
        val findings = AvoidMutableCollections(allowLocal).lintWithContext(env, code)
        findings.map {
            it.entity.location.source.line to ((it.entity.ktElement as? KtNamedFunction)?.name
                ?: it.entity.ktElement.text)
        } shouldBe listOf(
            4 to "MutableList<Int>",
            6 to "MutableList<Int>",
            11 to "MutableList<Int>",
            18 to "MutableList<Int>",
            20 to "storeInFinally",
            29 to "forward",
        )
    }

    @Test
    fun `bound references and consumed inputs`() {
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
        """.trimIndent()
        owners(code) shouldBe listOf(
            "plusResult", "identityResult", "getterResult", "subscriptControl", "transformInput",
            "transformInput", "lookupInput",
        )
    }

    @Test
    fun `nullable map lookups`() {
        val code = """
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
        """.trimIndent()
        owners(code) shouldBe listOf(
            "copiedValue", "copiedKey",
        )
    }

    @Test
    fun `cyclic mapper termination`() {
        val code = """
            class Registry<T>(var handler: T? = null)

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
            fun control() = mutableSetOf(1)
        """.trimIndent()
        owners(code) shouldBe listOf(
            "example", "control",
        )
    }

    @Test
    fun `reports the resolved delegate type once without tracing the provider`() {
        val code = """
            class Source<T> {
                operator fun getValue(owner: Any?, p: kotlin.reflect.KProperty<*>): T = error("unused")
            }
            private val provider = Source<MutableList<Int>>()
            val items by provider
            val size = items.also { it.clear() }.size
            val explicit: MutableList<Int> by provider
            val standard by lazy { mutableSetOf(1) }
        """.trimIndent()
        val localFindings = AvoidMutableCollections(allowLocal).lintWithContext(env, code)
        localFindings.map {
            it.entity.location.source.line to ((it.entity.ktElement as? KtProperty)?.name ?: it.entity.ktElement.text)
        } shouldBe listOf(
            5 to "items",
            7 to "MutableList<Int>",
            8 to "lazy { mutableSetOf(1) }",
        )
        val defaultFindings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        defaultFindings.map {
            it.entity.location.source.line to ((it.entity.ktElement as? KtProperty)?.name ?: it.entity.ktElement.text)
        } shouldBe listOf(
            4 to "MutableList<Int>",
            5 to "items",
            7 to "MutableList<Int>",
            8 to "lazy { mutableSetOf(1) }",
        )
    }

    @Test
    fun `finds unwritten positions on aliases and substituted star bounds`() {
        val code = """
            @Suppress("AvoidMutableCollections")
            typealias Handler = (MutableList<Int>) -> Unit
            @Suppress("AvoidMutableCollections")
            class Bound<A, B : MutableSet<A>>
            class Api private constructor(val exposed: Handler, private val hidden: Handler)
            context(handler: Handler)
            fun Handler.accept(items: Bound<Int, *>): Handler = handler
            fun erased(items: List<*>) = items.size
        """.trimIndent()
        val findings = AvoidMutableCollections(allowLocal).lintWithContext(env, code)
        findings.map { it.entity.location.source.line to it.entity.ktElement.text } shouldBe listOf(
            5 to "Handler",
            6 to "Handler",
            7 to "Handler",
            7 to "Bound<Int, *>",
            7 to "Handler",
        )
    }
}
