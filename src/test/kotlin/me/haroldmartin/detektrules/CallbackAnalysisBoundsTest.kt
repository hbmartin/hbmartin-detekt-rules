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
        val sources = flow.callbackSources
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
        targets.functions.size shouldBe 1
        targets.targets.any { it.origin?.unknownPropertyReceivers.orEmpty().isNotEmpty() } shouldBe true
        targets.targets.any { it.origin?.unknownPropertyReceivers.orEmpty().isEmpty() } shouldBe true
        (definitions < 512) shouldBe true
        val findings = AvoidMutableCollections(TestConfig("allowPrivateAndLocal" to "true"))
            .compileAndLintWithContext(env, code)
        findings.mapNotNull { (it.entity.ktElement?.parent as? KtParameter)?.name } shouldBe listOf("reached")
    }

    @Test
    fun `keeps each distinct lookup precise in a wide flat branch`() {
        val values = (1..300).joinToString("\n") { "$it -> ({})" }
        val code = """
            class Branch {
                private val cb: () -> Unit = { observe() }
                private fun observe() {}
                fun enter(flag: Int) {
                    val chosen: () -> Unit = when (flag) {
                        $values
                        else -> Branch().cb
                    }
                    chosen()
                }
            }
        """.trimIndent()
        val targets = targetsAt(code, "chosen")
        targets.functions.size shouldBe 301
        val observed = targets.targets.single { it.body.text == "{ observe() }" }
        observed.origin?.propertyReads.orEmpty().map { it.text } shouldBe listOf("cb")
        observed.origin?.unknownPropertyReceivers.orEmpty() shouldBe emptySet()
    }

    @Test
    fun `widens deep distinct captures while keeping callback targets`() {
        val code = buildString {
            appendLine("class CaptureChain {")
            appendLine("    private val next get() = this")
            appendLine("    private val callback0: () -> Unit = { observe() }")
            appendLine("    private fun observe() {}")
            (1..400).forEach { depth ->
                val previous = depth - 1
                appendLine("    private val callback$depth: () -> Unit = next.callback$previous")
            }
            appendLine("    private val shortRoot = next.callback64")
            appendLine("    private val longRoot = next.callback400")
            appendLine("}")
        }
        val file = compileContentForTest(code)
        val context = env.getContextForPaths(listOf(file))
        val sources = CallbackSources(context, CallbackSchedules(), hasHookOrigins = true) {
            it.stableInitializer(context)?.let(::listOf)
        }
        val roots = file.collectDescendantsOfType<KtProperty>()
            .filter { it.name in setOf("shortRoot", "longRoot") }
            .associate { it.name to checkNotNull(it.initializer) }
        val short = sources.targets(roots.getValue("shortRoot")).targets.single()
        short.body.text shouldBe "{ observe() }"
        short.origin?.propertyReads?.size shouldBe 65
        short.origin?.unknownPropertyReceivers.orEmpty() shouldBe emptySet()
        val long = sources.targets(roots.getValue("longRoot")).targets.single()
        long.body.text shouldBe "{ observe() }"
        (long.origin?.propertyReads.orEmpty().size <= 256) shouldBe true
        long.origin?.unknownPropertyReceivers.orEmpty().map { it.name.asString() } shouldBe listOf("CaptureChain")
    }

    @Test
    fun `leaves widened collection exits reachable in either traversal order`() {
        val alternatives = (1..270).joinToString(", ") { "{}" }
        listOf("element, member.value", "member.value, element").forEach { elements ->
            val code = """
                fun observe() {}
                fun enter(depth: Int) {
                    fun collect(remaining: Int): List<() -> Unit> {
                        if (remaining <= 0) return listOf({ observe() })
                        for (element in collect(remaining - 1)) {
                            val member = object { val value = element }
                            return listOf($elements, $alternatives)
                        }
                        return emptyList()
                    }
                    collect(depth).forEach { selected -> selected() }
                }
            """.trimIndent()
            val targets = targetsAt(code, "selected")
            targets.hasUnknown shouldBe true
            val reached = targets.targets.filter { it.body.text == "{ observe() }" }
            reached.any { it.origin == null } shouldBe true
            reached.any { target ->
                target.origin?.let { it.propertyReads.isNotEmpty() || it.unknownPropertyReceivers.isNotEmpty() } == true
            } shouldBe true
        }
    }

    private fun targetsAt(code: String, read: String): CallbackTargets {
        val file = compileContentForTest(code)
        val context = env.getContextForPaths(listOf(file))
        val source = CallbackSources(context, CallbackSchedules(), hasHookOrigins = true) {
            it.stableInitializer(context)?.let(::listOf)
        }
        val reference = file.collectDescendantsOfType<KtNameReferenceExpression>().single { it.text == read }
        return source.targets(reference)
    }
}
