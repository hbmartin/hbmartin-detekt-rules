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
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.resolve.calls.util.getResolvedCall
import org.junit.jupiter.api.Test

@KotlinCoreEnvironmentTest
internal class CallbackAnalysisBoundsTest(private val env: KotlinCoreEnvironment) {
    @Test
    fun `keeps known destinations and additions across a loop back edge`() {
        val functions = mapOf(
            "viaRepeat" to "repeat(2) { acc = source.filterTo(acc) { true } }",
            "viaFor" to "for (item in 1..2) { acc = source.filterTo(acc) { true } }",
        )
        val code = functions.entries.joinToString("\n") { (name, loop) ->
            """
            fun $name() : List<() -> Unit> {
                val initial: () -> Unit = {}
                val added: () -> Unit = {}
                val source = listOf(added)
                var acc = mutableListOf(initial)
                $loop
                return acc
            }
            """.trimIndent()
        }
        val file = compileContentForTest(code)
        val context = env.getContextForPaths(listOf(file))
        val flow = MutableValueFlow(context, env.configuration.languageVersionSettings, { null }, { false })
        val sources = flow.callbackSources()
        val calls = file.collectDescendantsOfType<KtCallExpression>().filter { it.calleeExpression?.text == "filterTo" }
        calls.size shouldBe 2
        calls.forEach { expression ->
            val call = checkNotNull(expression.getResolvedCall(context))
            val values = checkNotNull(sources.collectedValues(call))
            values.expressions.map { it.text }.toSet() shouldBe setOf("initial", "added")
            values.hasUnknownElements shouldBe true
        }
    }

    @Test
    fun `widens exponential property paths without losing a reachable hook`() {
        val code = buildString {
            appendLine("class Registry<T>(var handler: T? = null, var hook: Branch? = null)")
            appendLine("open class Branch(private val flag: Boolean, private val left: Branch?, private val right: Branch?) {")
            appendLine("    protected open fun perform() {}")
            appendLine("    private val callback0: () -> Unit = { perform() }")
            (1..20).forEach { level ->
                val previous = "callback" + (level - 1)
                appendLine("    private val callback$level: () -> Unit = " +
                    "if (flag) left?.$previous ?: $previous else right?.$previous ?: $previous")
            }
            appendLine("    private val root = callback20")
            appendLine("    fun enter() { root() }")
            appendLine("}")
            appendLine("fun exposed(flag: Boolean) = Registry<(MutableList<Int>) -> Unit>().apply {")
            appendLine("    hook = object : Branch(flag, null, null) {")
            appendLine("        override fun perform() { handler = { reached: MutableList<Int> -> reached.clear() } }")
            appendLine("    }")
            appendLine("}")
        }
        val file = compileContentForTest(code)
        val context = env.getContextForPaths(listOf(file))
        var definitions = 0
        val sources = CallbackSources(context, CallbackSchedules(), hasHookOrigins = true) { read ->
            definitions++
            read.stableInitializer(context)?.let(::listOf)
        }
        val root = file.collectDescendantsOfType<KtProperty>().single { it.name == "root" }
        val targets = sources.targets(checkNotNull(root.initializer))
        targets.targets.size shouldBe 1
        targets.targets.single().origin?.hasUnknownPropertyReceiver shouldBe true
        (definitions < 512) shouldBe true
        val findings = AvoidMutableCollections(TestConfig("allowPrivateAndLocal" to "true"))
            .compileAndLintWithContext(env, code)
        findings.mapNotNull { (it.entity.ktElement?.parent as? KtParameter)?.name } shouldBe listOf("reached")
    }
}
