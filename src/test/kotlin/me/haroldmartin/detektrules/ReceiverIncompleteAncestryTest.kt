package me.haroldmartin.detektrules

import io.github.detekt.test.utils.compileContentForTest
import io.gitlab.arturbosch.detekt.rules.KotlinCoreEnvironmentTest
import io.gitlab.arturbosch.detekt.test.getContextForPaths
import io.kotest.matchers.shouldBe
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreEnvironment
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.junit.jupiter.api.Test

// The Java sources in `incomplete-ancestry` are never compiled. `LibWidget` extends a class missing from the classpath.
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

    @Test
    fun `keeps direct and reified casts to an expect alias reachable`() {
        val declarations = """
            expect class Platform()
            class Leaf
            class Unrelated
            fun source(): Any = Leaf()
        """.trimIndent()
        val expectedDormant = mapOf("Platform" to false, "Unrelated" to true)
        val reified = expectedDormant.mapValues { (target, _) ->
            isReportDormant(
                """
                $declarations
                fun origin() {}
                fun report() {}
                inline fun <reified T : Leaf> probe() {
                    origin()
                    val narrowed = source() as? T ?: return
                    (narrowed as? $target)?.let { report() }
                }
                fun host() = probe<Leaf>()
                """.trimIndent(),
            )
        }
        val direct = expectedDormant.mapValues { (target, _) -> isCastDormant("Leaf()", declarations, target) }
        mapOf("direct" to direct, "reified" to reified) shouldBe mapOf(
            "direct" to expectedDormant,
            "reified" to expectedDormant,
        )
    }

    @Test
    fun `uses known subclass and superclass relationships for incomplete classes`() {
        isCastDormant("LibWidget()", "open class Child : LibWidget()", "Child") shouldBe true
        val declarations = """
            open class Base
            class Unrelated
            expect open class Platform() : Base
            open class Child : Platform()
        """.trimIndent()
        val expectedDormant = mapOf("Child" to true, "Unrelated" to true, "Base" to false)
        expectedDormant.mapValues { (target, _) -> isCastDormant("Platform()", declarations, target) } shouldBe
            expectedDormant
    }

    @Test
    fun `uses incomplete ancestry for array component casts`() {
        val declarations = """
            interface Target
            class Child : LibWidget()
            class Plain
        """.trimIndent()
        val expectedDormant = mapOf(
            ("arrayOf(Child())" to "Array<Target>") to false,
            ("arrayOf(arrayOf(Child()))" to "Array<Array<Target>>") to false,
            ("arrayOf(Plain())" to "Array<Target>") to true,
            ("arrayOf(arrayOf(Plain()))" to "Array<Array<Target>>") to true,
        )
        expectedDormant.mapValues { (cast, _) ->
            val (source, target) = cast
            isCastDormant(source, declarations, target)
        } shouldBe expectedDormant
    }

    @Test
    fun `keeps reified success bounds even if the receiver is unknown`() {
        val fallback = "object { override fun toString(): String { report(); return \"\" } }"
        val bodies = mapOf(
            "cast to unrelated type" to """
                val narrowed = missingValue() as? T ?: return
                (narrowed as? Other)?.let { report() }
            """.trimIndent(),
            "cast back to the bound" to """
                val narrowed = missingValue() as? T ?: return
                (narrowed as? Leaf)?.let { report() }
            """.trimIndent(),
            "failure of the reified cast" to """
                val shown: Any = (missingValue() as? T) ?: $fallback
                shown.toString()
            """.trimIndent(),
        )
        bodies.mapValues { (_, body) ->
            isReportDormant(
                """
                class Leaf
                interface Other
                fun origin() {}
                fun report() {}
                inline fun <reified T : Leaf> probe() {
                    origin()
                    $body
                }
                fun host() = probe<Leaf>()
                """.trimIndent(),
            )
        } shouldBe mapOf(
            "cast to unrelated type" to true,
            "cast back to the bound" to false,
            "failure of the reified cast" to false,
        )
    }

    @Test
    fun `keeps the failure path for casts of expect sealed classes`() {
        val expectedDormant = mapOf("expect sealed class Platform()" to false, "sealed class Platform()" to true)
        expectedDormant.mapValues { (declaration, _) ->
            isReportDormant(
                """
                $declaration
                interface Target
                class Good : Platform(), Target
                fun origin() {}
                fun report() {}
                fun probe(value: Platform) {
                    origin()
                    val shown: Any = (value as? Target) ?: object {
                        override fun toString(): String { report(); return "" }
                    }
                    shown.toString()
                }
                """.trimIndent(),
            )
        } shouldBe expectedDormant
    }

    private fun isCastDormant(source: String, declarations: String, target: String = "Target"): Boolean =
        isReportDormant(
            """
            $declarations
            fun origin() {}
            fun report() {}
            fun probe() {
                origin()
                val value = $source
                (value as? $target)?.let { report() }
            }
            """.trimIndent(),
        )

    private fun isReportDormant(code: String): Boolean {
        val file = compileContentForTest(code)
        val context = env.getContextForPaths(listOf(file))
        val calls = file.collectDescendantsOfType<KtCallExpression>()
        val origin = calls.single { it.calleeExpression?.text == "origin" }
        val report = calls.single { it.calleeExpression?.text == "report" }
        return ReceiverValueUses(context).isInDormantCode(report, origin)
    }
}
