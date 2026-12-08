package me.haroldmartin.detektrules

import io.github.detekt.test.utils.compileContentForTest
import io.gitlab.arturbosch.detekt.rules.KotlinCoreEnvironmentTest
import io.gitlab.arturbosch.detekt.test.getContextForPaths
import io.kotest.matchers.shouldBe
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreEnvironment
import org.jetbrains.kotlin.config.languageVersionSettings
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.junit.jupiter.api.Test

@KotlinCoreEnvironmentTest
internal class SavedRegistrationScheduleTest(private val env: KotlinCoreEnvironment) {
    @Test
    fun `executes the saved reader with only its current registry writer`() {
        val code = """
            class Registry(var writer: (Int) -> Unit = {}) {
                var action: (Int) -> Unit = { defaultAction -> println(defaultAction) }
            }
            val useWriter: Registry.() -> Unit = { writer(0) }
            fun configure() {
                Registry().apply {
                    writer = { action = { first -> println(first) } }
                    apply(useWriter)
                    action(0)
                }
                Registry().apply {
                    writer = { action = { second -> println(second) } }
                    apply(useWriter)
                    action(0)
                }
            }
        """.trimIndent()
        val file = compileContentForTest(code)
        val context = env.getContextForPaths(listOf(file))
        val flow = LocalControlFlow(context, env.configuration.languageVersionSettings)
        val actions = file.collectDescendantsOfType<KtCallExpression>()
            .mapNotNull { it.calleeExpression as? KtNameReferenceExpression }
            .filter { it.text == "action" }
        val parameters = actions.map { action ->
            val values = checkNotNull(flow.registrationRead(action))
            values.hasUnknown shouldBe false
            values.values.flatMap { value ->
                value.collectDescendantsOfType<KtParameter>().mapNotNull { it.name }
            }.toSet()
        }
        parameters shouldBe listOf(setOf("first"), setOf("second"))
    }
}
