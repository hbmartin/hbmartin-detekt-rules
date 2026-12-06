package me.haroldmartin.detektrules

import io.github.detekt.test.utils.compileContentForTest
import io.gitlab.arturbosch.detekt.rules.KotlinCoreEnvironmentTest
import io.gitlab.arturbosch.detekt.test.TestConfig
import io.gitlab.arturbosch.detekt.test.compileAndLintWithContext
import io.gitlab.arturbosch.detekt.test.getContextForPaths
import io.kotest.matchers.shouldBe
import org.jetbrains.kotlin.cfg.pseudocode.Pseudocode
import org.jetbrains.kotlin.cfg.pseudocode.PseudocodeUtil
import org.jetbrains.kotlin.cfg.pseudocode.instructions.eval.WriteValueInstruction
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreEnvironment
import org.jetbrains.kotlin.config.languageVersionSettings
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtParameter
import org.junit.jupiter.api.Test

@KotlinCoreEnvironmentTest
internal class CallbackPublicationReviewTest(private val env: KotlinCoreEnvironment) {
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
    fun `records the writer slot as the source of braced and unbraced copies`() {
        val file = compileContentForTest(
            """
            class Registry(var writer: (() -> Unit)? = null, var backup: (() -> Unit)? = null)
            fun example(flag: Boolean) = Registry().apply {
                writer = {}
                backup = if (flag) { writer } else null
                backup = when (flag) { true -> { writer }; false -> null }
                backup = if (flag) writer else null
            }
            """,
        )
        val owner = file.declarations.filterIsInstance<KtNamedFunction>().single()
        val context = env.getContextForPaths(listOf(file))
        val root = PseudocodeUtil.generatePseudocode(owner, context, env.configuration.languageVersionSettings)
        val bodies = buildSet {
            val walk = DeepRecursiveFunction<Pseudocode, Unit> { body ->
                if (add(body)) body.localDeclarations.forEach { callRecursive(it.body) }
            }
            walk(root)
        }
        val instructions = bodies.flatMap { it.instructions }
        val registration = CallbackRegistrations(
            instructions = instructions,
            bindingContext = context,
            entries = emptyMap(),
            escapes = emptyMap(),
            calls = emptyMap(),
        )
        val copies = instructions.filterIsInstance<WriteValueInstruction>().filter {
            (it.element as? KtBinaryExpression)?.left?.text == "backup"
        }.map { write ->
            registration.copyAt(write)?.sources?.filterIsInstance<CallbackSlot>()?.map { it.property.name.asString() }
        }
        copies shouldBe List(3) { listOf("writer") }
    }

    private fun names(code: String): List<String?> =
        AvoidMutableCollections(TestConfig("allowPrivateAndLocal" to "true")).compileAndLintWithContext(env, code)
            .mapNotNull { (it.entity.ktElement?.parent as? KtParameter)?.name }
}
