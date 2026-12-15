package me.haroldmartin.detektrules

import io.github.detekt.test.utils.compileContentForTest
import io.gitlab.arturbosch.detekt.rules.KotlinCoreEnvironmentTest
import io.gitlab.arturbosch.detekt.test.getContextForPaths
import io.kotest.matchers.shouldBe
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreEnvironment
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.junit.jupiter.api.Test

// An exact instance rules out a cast only when its whole ancestry is known. The Java sources in `incomplete-ancestry`
// are never compiled: `LibWidget` extends a class missing from the classpath.
@KotlinCoreEnvironmentTest(additionalJavaSourcePaths = ["incomplete-ancestry"])
internal class ReceiverIncompleteAncestryTest(private val env: KotlinCoreEnvironment) {
    @Test
    fun `keeps casts of classes with a missing supertype reachable`() {
        val expectedDormant = mapOf(
            "missing supertype" to false,
            "local subclass of a missing supertype" to false,
            "complete Java class" to true,
        )
        mapOf(
            "missing supertype" to "LibWidget()",
            "local subclass of a missing supertype" to "object : LibWidget() {}",
            "complete Java class" to "CompleteWidget()",
        ).mapValues { (_, source) -> isCastDormant(source, "interface Target") } shouldBe expectedDormant
    }

    @Test
    fun `keeps casts of expect classes reachable`() {
        val declarations = """
            interface Target
            expect open class Platform()
            open class Plain
        """.trimIndent()
        val expectedDormant = mapOf(
            "expect class" to false,
            "local subclass of an expect class" to false,
            "plain class" to true,
        )
        mapOf(
            "expect class" to "Platform()",
            "local subclass of an expect class" to "object : Platform() {}",
            "plain class" to "Plain()",
        ).mapValues { (_, source) -> isCastDormant(source, declarations) } shouldBe expectedDormant
    }

    private fun isCastDormant(source: String, declarations: String): Boolean {
        val file = compileContentForTest(
            """
            $declarations
            fun origin() {}
            fun report() {}
            fun probe() {
                origin()
                val value = $source
                (value as? Target)?.let { report() }
            }
            """.trimIndent(),
        )
        val context = env.getContextForPaths(listOf(file))
        val calls = file.collectDescendantsOfType<KtCallExpression>()
        val origin = calls.single { it.calleeExpression?.text == "origin" }
        val report = calls.single { it.calleeExpression?.text == "report" }
        return ReceiverValueUses(context).isInDormantCode(report, origin)
    }
}
