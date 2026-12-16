package me.haroldmartin.detektrules

import dev.detekt.test.TestConfig
import dev.detekt.test.junit.KotlinCoreEnvironmentTest
import dev.detekt.test.lintWithContext
import dev.detekt.test.utils.KotlinEnvironmentContainer
import io.kotest.matchers.shouldBe
import org.jetbrains.kotlin.psi.KtParameter
import org.junit.jupiter.api.Disabled
import org.junit.jupiter.api.Test

@Disabled(NEEDS_FLOW_ANALYSIS)
@KotlinCoreEnvironmentTest
internal class CallbackPublicationReviewTest(private val env: KotlinEnvironmentContainer) {
    @Test
    fun `tracks aliases prior writers transitive registrations and literal branches`() {
        val code = """
        class Registry<T>(var handler: T? = null, var reader: (() -> Unit)? = null,
            var writer: (() -> Unit)? = null, var backup: (() -> Unit)? = null,
            var outer: (() -> Unit)? = null, var inner: (() -> Unit)? = null)
        fun copied() = Registry<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { beforeCopy: MutableList<Int> -> beforeCopy.clear() }
            writer = { cb = { fromBackup: MutableList<Int> -> fromBackup.clear() } }
            backup = writer
            writer = null
            reader = { handler = cb }
        }
        fun earlierAtDetachedEntry() = Registry<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { beforeOuter: MutableList<Int> -> beforeOuter.clear() }
            writer = { cb = { fromWriter: MutableList<Int> -> fromWriter.clear() } }
            outer = {
                cb = { resetInOuter: MutableList<Int> -> resetInOuter.clear() }
                inner = { handler = cb }
            }
        }
        fun earlierInstaller() = Registry<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { beforeInstall: MutableList<Int> -> beforeInstall.clear() }
            outer = { writer = { cb = { fromInstalledWriter: MutableList<Int> -> fromInstalledWriter.clear() } } }
            reader = { handler = cb }
        }
        fun unreachableForLiteral() = Registry<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { beforeLiteral: MutableList<Int> -> beforeLiteral.clear() }
            sequenceOf(1).mapTo(mutableListOf<Int>()) {
                if (it == 2) writer = { cb = { impossibleWriter: MutableList<Int> -> impossibleWriter.clear() } }
                it
            }
            reader = { handler = cb }
        }

        fun allCopiesCleared() = Registry<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { kept: MutableList<Int> -> kept.clear() }
            writer = { cb = { noLongerRetained: MutableList<Int> -> noLongerRetained.clear() } }
            backup = writer
            writer = null
            backup = null
            reader = { handler = cb }
        }
        """
        names(code) shouldBe listOf(
            "beforeCopy",
            "fromBackup",
            "fromWriter",
            "resetInOuter",
            "beforeInstall",
            "fromInstalledWriter",
            "beforeLiteral",
            "kept",
        )
    }

    @Test
    fun `carries registrations through snapshots packaging and detached overwrites`() {
        val code = """
        class Registry<T>(var handler: T? = null, var writer: (() -> Unit)? = null, var backup: (() -> Unit)? = null,
            var reader: (() -> Unit)? = null, var outer: (() -> Unit)? = null, var actions: List<() -> Unit> = emptyList(),
            var pair: Pair<(() -> Unit)?, Int>? = null) {
            val benign by lazy { 0 }
        }
        fun packed() = Registry<(MutableList<Int>) -> Unit>().apply {
            var current: (MutableList<Int>) -> Unit = {}
            writer = { current = { inList: MutableList<Int> -> inList.clear() } }
            actions = listOfNotNull(writer)
            writer = null
            writer = { current = { inPair: MutableList<Int> -> inPair.clear() } }
            pair = writer to 1
            writer = null
            reader = { handler = current }
        }
        fun copied(flag: Boolean) = Registry<(MutableList<Int>) -> Unit>().apply {
            var current: (MutableList<Int>) -> Unit = {}
            writer = { current = { savedLocally: MutableList<Int> -> savedLocally.clear() } }
            val saved = writer
            writer = null
            backup = if (flag) saved ?: {} else null
            reader = { handler = current }
        }
        fun detached() = Registry<(MutableList<Int>) -> Unit>().apply {
            var current: (MutableList<Int>) -> Unit = {}
            outer = {
                writer = { current = { replaced: MutableList<Int> -> replaced.clear() } }
                writer = { current = { survived: MutableList<Int> -> survived.clear() } }
            }
            reader = { handler = current }
        }
        fun unused() = Registry<(MutableList<Int>) -> Unit>().apply {
            var current: (MutableList<Int>) -> Unit = {}
            writer = { current = { unusedCopy: MutableList<Int> -> unusedCopy.clear() } }
            val unused = writer
            writer = null
            reader = { handler = current }
        }
        fun invoked() = Registry<(MutableList<Int>) -> Unit>().apply {
            var current: (MutableList<Int>) -> Unit = {}
            writer = { current = { beforeClear: MutableList<Int> -> beforeClear.clear() } }
            writer?.invoke()
            writer = null
            reader = { handler = current }
        }
        fun invokesThenOverwritesLocal() = Registry<(MutableList<Int>) -> Unit>().apply {
            var current: (MutableList<Int>) -> Unit = {}
            writer = { current = { ranBeforeReset: MutableList<Int> -> ranBeforeReset.clear() } }
            writer?.invoke()
            writer = null
            current = { afterReset: MutableList<Int> -> afterReset.clear() }
            reader = { handler = current }
        }
        """
        names(code) shouldBe listOf("inList", "inPair", "savedLocally", "survived", "beforeClear", "afterReset")
    }

    @Test
    fun `specializes registration effects for each emitted element`() {
        listOf("onEach" to "", "map" to "it").forEach { (stage, result) ->
            val cases = mapOf(1 to "impossibleWriter", 2 to "possibleWriter")
            val functions = cases.entries.joinToString("\n") { (element, parameter) ->
                """
                fun example$element() = Registry<(MutableList<Int>) -> Unit>().apply {
                    var current: (MutableList<Int>) -> Unit = {}
                    writer = {}
                    sequenceOf($element).$stage {
                        if (it == 2) writer = { current = { $parameter: MutableList<Int> -> $parameter.clear() } }
                        $result
                    }.toList()
                    writer?.invoke()
                    writer = null
                    reader = { handler = current }
                }
                """.trimIndent()
            }
            val declaration = """
                class Registry<T>(var handler: T? = null, var writer: (() -> Unit)? = null,
                    var reader: (() -> Unit)? = null)
            """.trimIndent()
            names("$declaration\n$functions") shouldBe listOf("possibleWriter")
        }
    }

    @Test
    fun `reads slot effects from synchronous helpers`() {
        val code = """
            class Registry<T>(var handler: T? = null, var writer: (() -> Unit)? = null,
                var reader: (() -> Unit)? = null)
            fun install() = Registry<(MutableList<Int>) -> Unit>().apply {
                var current: (MutableList<Int>) -> Unit = {}
                fun register() { writer = { current = { installed: MutableList<Int> -> installed.clear() } } }
                register()
                writer?.invoke()
                writer = null
                reader = { handler = current }
            }
            fun clear(flag: Boolean) = Registry<(MutableList<Int>) -> Unit>().apply {
                var current: (MutableList<Int>) -> Unit = {}
                fun clearWriter() { writer = null }
                writer = { current = { cleared: MutableList<Int> -> cleared.clear() } }
                clearWriter()
                writer?.invoke()
                writer = { current = { maybeCleared: MutableList<Int> -> maybeCleared.clear() } }
                if (flag) clearWriter()
                writer?.invoke()
                writer = null
                reader = { handler = current }
            }
        """
        names(code) shouldBe listOf("installed", "maybeCleared")
    }

    @Test
    fun `binds accumulator stages to the incoming element`() {
        val code = """
            class Registry<T>(var handler: T? = null, var writer: (() -> Unit)? = null,
                var reader: (() -> Unit)? = null)

            fun withReference() = Registry<(MutableList<Int>) -> Unit>().apply {
                var current: (MutableList<Int>) -> Unit = {}
                writer = {}
                fun step(acc: Int, item: Int): Int {
                    if (acc == 0) writer = { current = { fold: MutableList<Int> -> fold.clear() } }
                    if (item == 8) writer = { current = { deadFold: MutableList<Int> -> deadFold.clear() } }
                    return acc + item
                }
                sequenceOf(7).runningFold(0, ::step).toList()
                writer?.invoke()
                writer = null
                reader = { handler = current }
            }

            fun withLambda() = Registry<(MutableList<Int>) -> Unit>().apply {
                var current: (MutableList<Int>) -> Unit = {}
                writer = {}
                sequenceOf(1, 7).runningReduceIndexed { index, acc, item ->
                    if (index == 1) writer = { current = { reduce: MutableList<Int> -> reduce.clear() } }
                    if (item == 8) writer = { current = { deadReduce: MutableList<Int> -> deadReduce.clear() } }
                    acc + item
                }.toList()
                writer?.invoke()
                writer = null
                reader = { handler = current }
            }
        """.trimIndent()
        names(code) shouldBe listOf("fold", "reduce")
    }

    @Test
    fun `reports an empty widened append callback after zip installs its writer`() {
        val limits = mapOf("exhaustedTail" to "", "cappedTail" to ".take(1)")
        val declaration = """
            class Registry<T>(var handler: T? = null, var writer: (() -> Unit)? = null,
                var reader: (() -> Unit)? = null)
        """.trimIndent()
        val functions = limits.entries.joinToString("\n") { (callback, suffix) ->
            """
            fun example$callback(mode: Int) = Registry<(MutableList<Int>) -> Unit>().apply {
                var current: (MutableList<Int>) -> Unit = {}
                writer = {}
                val tail = emptySequence<Int>() - sequenceOf(9).onEach { writer?.invoke() }
                ${zipAppendOperands()}
                left.zip(right).zip(sequenceOf(100, 101)) { _, _ ->
                    writer = { current = { $callback: MutableList<Int> -> $callback.clear() } }
                }$suffix.toList()
                writer = null
                reader = { handler = current }
            }
            """.trimIndent()
        }
        names("$declaration\n$functions") shouldBe listOf("exhaustedTail")
    }

    @Test
    fun `stops after the first zip result only for predicate-free first terminals`() {
        val terminals = linkedMapOf(
            "first" to "first()",
            "firstOrNull" to "firstOrNull()",
            "explicitLimit" to "take(1).toList()",
            "exhaustive" to "toList()",
            "predicate" to "first { it.first == 4 }",
            "predicateOrNull" to "firstOrNull { it.first == 4 }",
        )
        val declaration = "class Registry<T>(var handler: T? = null)"
        val fixtures = terminals.entries.joinToString("\n") { (name, terminal) ->
            """
            fun ${name}Result() = Registry<(MutableList<Int>) -> Unit>().apply {
                var current: (MutableList<Int>) -> Unit = { _: List<Int> -> }
                val first = sequenceOf(1).onEach {
                    current = { ${name}Early: MutableList<Int> -> ${name}Early.clear() }
                }
                val last = sequenceOf(2).onEach {
                    current = { ${name}Late: MutableList<Int> -> ${name}Late.clear() }
                }
                sequenceOf(3, 4).zip(first + last).$terminal
                handler = current
            }
            """.trimIndent()
        }
        names("$declaration\n$fixtures") shouldBe listOf(
            "firstEarly",
            "firstOrNullEarly",
            "explicitLimitEarly",
            "exhaustiveLate",
            "predicateLate",
            "predicateOrNullLate",
        )
    }

    private fun names(code: String): List<String?> =
        AvoidMutableCollections(TestConfig("allowPrivateAndLocal" to true)).lintWithContext(env, code)
            .mapNotNull { (it.entity.ktElement.parent as? KtParameter)?.name }
}
