package me.haroldmartin.detektrules

import io.github.detekt.test.utils.compileContentForTest
import io.gitlab.arturbosch.detekt.rules.KotlinCoreEnvironmentTest
import io.gitlab.arturbosch.detekt.test.getContextForPaths
import io.kotest.matchers.shouldBe
import org.jetbrains.kotlin.cfg.pseudocode.Pseudocode
import org.jetbrains.kotlin.cfg.pseudocode.PseudocodeUtil
import org.jetbrains.kotlin.cfg.pseudocode.instructions.KtElementInstruction
import org.jetbrains.kotlin.cfg.pseudocode.instructions.eval.WriteValueInstruction
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreEnvironment
import org.jetbrains.kotlin.config.languageVersionSettings
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.junit.jupiter.api.Test

@KotlinCoreEnvironmentTest
internal class CallbackRegistrationContextTest(private val env: KotlinCoreEnvironment) {
    @Test
    fun `uses the actual fresh receiver for each invocation of a saved read`() {
        val code = """
            class Registry(var writer: (Int) -> Unit = {})
            val useWriter: Registry.() -> Unit = { writer(0) }
            fun configure() {
                Registry().apply {
                    writer = { first -> println(first) }
                    apply(useWriter)
                    writer = {}
                    writer = { second -> println(second) }
                    apply(useWriter)
                }
                Registry().apply {
                    writer = { other -> println(other) }
                    apply(useWriter)
                }
            }
            fun untracked(registry: Registry) = registry.apply { apply(useWriter) }
        """.trimIndent()
        val file = compileContentForTest(code)
        val context = env.getContextForPaths(listOf(file))
        val flow = LocalControlFlow(context, env.configuration.languageVersionSettings)
        val read = file.collectDescendantsOfType<KtCallExpression>().single { it.calleeExpression?.text == "writer" }
            .calleeExpression as? KtNameReferenceExpression
        val calls = file.collectDescendantsOfType<KtCallExpression>().filter { it.text == "apply(useWriter)" }
        val reference = checkNotNull(read)
        calls.take(3).map { flow.registrationRead(reference, it)?.parameters() } shouldBe
            listOf(setOf("first"), setOf("second"), setOf("other"))
        flow.registrationRead(reference, calls.last()) shouldBe null
        val standalone = checkNotNull(flow.registrationRead(reference))
        standalone.parameters() shouldBe setOf("first", "second", "other")
        standalone.hasUnknown shouldBe true
    }

    @Test
    fun `retains an unresolved receiver alternative from the same local graph`() {
        val code = """
            class Registry(var writer: (Int) -> Unit = {})
            fun configure(registry: Registry) {
                val useWriter: Registry.() -> Unit = { writer(0) }
                Registry().apply {
                    writer = { known -> println(known) }
                    apply(useWriter)
                }
                registry.apply { apply(useWriter) }
            }
        """.trimIndent()
        val file = compileContentForTest(code)
        val context = env.getContextForPaths(listOf(file))
        val flow = LocalControlFlow(context, env.configuration.languageVersionSettings)
        val read = file.collectDescendantsOfType<KtCallExpression>().single { it.calleeExpression?.text == "writer" }
            .calleeExpression as? KtNameReferenceExpression
        val values = checkNotNull(flow.registrationRead(checkNotNull(read)))
        values.parameters() shouldBe setOf("known")
        values.hasUnknown shouldBe true
    }

    @Test
    fun `transfers saved overwrites only to the corresponding slot and preserves copies`() {
        val code = """
            class Registry(var writer: (Int) -> Unit = {}) {
                var action: (Int) -> Unit = { defaultAction -> println(defaultAction) }
                var backup: (Int) -> Unit = {}
                var reader: () -> Unit = {}
            }
            val clearWriter: Registry.() -> Unit = { writer = {} }
            val saveAndClear: Registry.() -> Unit = { backup = writer; writer = {} }
            fun sameReceiver() = Registry().apply {
                writer = { action = { removed -> println(removed) } }
                apply(clearWriter)
                reader = { action(0) }
            }
            fun separateReceiver() = Registry().apply {
                writer = { action = { kept -> println(kept) } }
                Registry().apply { apply(clearWriter) }
                reader = { action(0) }
            }
            fun keepsCopy() = Registry().apply {
                writer = { action = { copied -> println(copied) } }
                apply(saveAndClear)
                reader = { action(0) }
            }
        """.trimIndent()
        registrationParameters(code, "action") shouldBe mapOf(
            "sameReceiver" to setOf("defaultAction"),
            "separateReceiver" to setOf("defaultAction", "kept"),
            "keepsCopy" to setOf("defaultAction", "copied"),
        )
        publishedWriters(code) shouldBe mapOf("sameReceiver" to false, "separateReceiver" to true, "keepsCopy" to true)
    }

    private fun publishedWriters(code: String): Map<String, Boolean> {
        val file = compileContentForTest(code)
        val context = env.getContextForPaths(listOf(file))
        val settings = env.configuration.languageVersionSettings
        val saved = file.collectDescendantsOfType<KtLambdaExpression>().filter { lambda ->
            lambda.text in setOf("{ writer = {} }", "{ backup = writer; writer = {} }")
        }.map { PseudocodeUtil.generatePseudocode(it.functionLiteral, context, settings) }
        return file.declarations.filterIsInstance<KtNamedFunction>().associate { function ->
            val root = PseudocodeUtil.generatePseudocode(function, context, settings)
            val bodies = (root.localBodies() + saved.flatMap { it.localBodies() }).toSet()
            val instructions = bodies.flatMap { it.instructions }.filterIsInstance<KtElementInstruction>()
            val sites = LocalCallbackSites(
                root = root,
                bodies = bodies,
                instructions = instructions,
                context = context,
                sourceSchedules = CallbackSchedules(),
                schedules = CallbackSchedules(),
                definitions = { it.stableInitializer(context)?.let(::listOf) },
                collectionContents = { null },
            )
            val target = instructions.filterIsInstance<WriteValueInstruction>().single {
                it.element.text.startsWith("writer = { action =")
            }
            checkNotNull(function.name) to sites.registrations.canPublish(target)
        }
    }

    private fun Pseudocode.localBodies(): List<Pseudocode> =
        listOf(this) + localDeclarations.flatMap { it.body.localBodies() }

    private fun registrationParameters(code: String, callee: String): Map<String, Set<String>?> {
        val file = compileContentForTest(code)
        val context = env.getContextForPaths(listOf(file))
        val flow = LocalControlFlow(context, env.configuration.languageVersionSettings)
        return file.declarations.filterIsInstance<KtNamedFunction>().associate { function ->
            val read = function.collectDescendantsOfType<KtCallExpression>().single { it.calleeExpression?.text == callee }
                .calleeExpression as? KtNameReferenceExpression
            checkNotNull(function.name) to flow.registrationRead(checkNotNull(read))?.parameters()
        }
    }

    private fun RegistrationRead.parameters(): Set<String> = values.flatMap { expression ->
        expression.collectDescendantsOfType<KtParameter>().mapNotNull { it.name }
    }.toSet()
}
