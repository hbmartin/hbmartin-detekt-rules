package me.haroldmartin.detektrules

import io.github.detekt.test.utils.compileContentForTest
import io.github.detekt.test.utils.createEnvironment
import io.gitlab.arturbosch.detekt.rules.KotlinCoreEnvironmentTest
import io.gitlab.arturbosch.detekt.test.getContextForPaths
import io.kotest.matchers.shouldBe
import java.nio.file.Path
import kotlin.io.path.deleteExisting
import kotlin.io.path.writeText
import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.common.arguments.K2JVMCompilerArguments
import org.jetbrains.kotlin.cli.common.messages.MessageCollector
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreEnvironment
import org.jetbrains.kotlin.config.Services
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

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
            open class Base
            expect class Platform()
            expect class BoundPlatform() : Base
            class Leaf
            class Unrelated
            fun source(): Any = Leaf()
        """.trimIndent()
        val expectedDormant = mapOf("Platform" to false, "BoundPlatform" to true, "Unrelated" to true)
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
        val widgetDeclarations = """
            open class Child : LibWidget()
            fun source(): LibWidget = Child()
        """.trimIndent()
        mapOf("direct" to "LibWidget()", "non-direct" to "source()")
            .mapValues { (_, source) -> isCastDormant(source, widgetDeclarations, "Child") } shouldBe mapOf(
            "direct" to true,
            "non-direct" to false,
        )
        val declarations = """
            interface Target
            open class Base
            class Sibling : Base()
            class Unrelated
            expect open class Platform() : Base
            open class Child : Platform()
        """.trimIndent()
        val expectedDormant = mapOf(
            "Child" to true,
            "Unrelated" to true,
            "Base" to false,
            "Target" to false,
            "Sibling" to false,
        )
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
                val shown: Any = (missingValue()!! as? T) ?: $fallback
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

    @Test
    fun `treats reified collection targets as JVM checks on unknown receivers`() {
        val fallback = "object { override fun toString(): String { report(); return \"\" } }"
        val cases = mapOf(
            "reified mutable collection from read-only bound" to """
                class ReadOnlyList : List<Int> by emptyList()
                fun origin() {}
                fun report() {}
                inline fun <reified T1 : ReadOnlyList, reified T2 : MutableCollection<*>> probe() {
                    origin()
                    val narrowed = missingValue() as? T1 ?: return
                    (narrowed as? T2)?.let { report() }
                }
                fun host() = probe<ReadOnlyList, java.util.List<*>>()
            """.trimIndent(),
            "concrete mutable collection from read-only bound" to """
                class ReadOnlyList : List<Int> by emptyList()
                fun origin() {}
                fun report() {}
                inline fun <reified T1 : ReadOnlyList> probe() {
                    origin()
                    val narrowed = missingValue() as? T1 ?: return
                    (narrowed as? MutableCollection<*>)?.let { report() }
                }
                fun host() = probe<ReadOnlyList>()
            """.trimIndent(),
            "mutable marker not proven by reified bound" to """
                fun origin() {}
                fun report() {}
                inline fun <reified T : MutableCollection<*>> probe() {
                    origin()
                    val narrowed = missingValue()!! as? T ?: return
                    val shown: Any = (narrowed as? MutableCollection<*>) ?: $fallback
                    shown.toString()
                }
                fun host() = probe<java.util.List<*>>()
            """.trimIndent(),
            "unrelated final class ruled out by reified collection bound" to """
                class Other
                fun origin() {}
                fun report() {}
                inline fun <reified T : MutableCollection<*>> probe() {
                    origin()
                    val narrowed = missingValue()!! as? T ?: return
                    (narrowed as? Other)?.let { report() }
                }
                fun host() = probe<java.util.List<*>>()
            """.trimIndent(),
        )
        cases.mapValues { (_, code) -> isReportDormant(code) } shouldBe mapOf(
            "reified mutable collection from read-only bound" to false,
            "concrete mutable collection from read-only bound" to true,
            "mutable marker not proven by reified bound" to false,
            "unrelated final class ruled out by reified collection bound" to true,
        )
    }

    @Test
    fun `keeps escaped local candidates across expect and incomplete cast bounds`() {
        val cases = mapOf(
            "expect operand narrowed to target" to """
                expect interface ExpectTarget
                interface Target { fun fire() }
                fun escape(x: Target) {}
                fun origin() {}
                fun report() {}
                fun probe(value: ExpectTarget) {
                    class LocalImpl : Target
                    escape(LocalImpl())
                    origin()
                    val narrowed = value as? Target ?: return
                    (narrowed as? LocalImpl)?.let { report() }
                }
            """.trimIndent(),
            "unrelated complete operand narrowed to target" to """
                open class OpenBase
                interface Target
                fun escape(x: Target) {}
                fun origin() {}
                fun report() {}
                fun probe(value: OpenBase) {
                    class LocalImpl : Target
                    escape(LocalImpl())
                    origin()
                    val narrowed = value as? Target ?: return
                    (narrowed as? LocalImpl)?.let { report() }
                }
            """.trimIndent(),
            "incomplete local candidate narrowed from marker" to """
                interface Marker
                interface Target
                fun escape(x: Any) {}
                fun origin() {}
                fun report() {}
                fun probe(value: Marker) {
                    class LocalWidget : LibWidget(), Target
                    escape(LocalWidget())
                    origin()
                    val narrowed = value as? Target ?: return
                    (narrowed as? LocalWidget)?.let { report() }
                }
            """.trimIndent(),
            "complete local candidate narrowed from marker" to """
                interface Marker
                interface Target
                fun escape(x: Any) {}
                fun origin() {}
                fun report() {}
                fun probe(value: Marker) {
                    class LocalComplete : CompleteWidget(), Target
                    escape(LocalComplete())
                    origin()
                    val narrowed = value as? Target ?: return
                    (narrowed as? LocalComplete)?.let { report() }
                }
            """.trimIndent(),
            "incomplete local candidate cast to possible interface" to """
                interface Target
                fun escape(x: Any) {}
                fun origin() {}
                fun report() {}
                fun probe(value: Any) {
                    class LocalWidget : LibWidget()
                    escape(LocalWidget())
                    origin()
                    val narrowed = value as? Target ?: return
                    (narrowed as? LocalWidget)?.let { report() }
                }
            """.trimIndent(),
            "incomplete local candidate cast to final unrelated class" to """
                class FinalUnrelated
                fun escape(x: Any) {}
                fun origin() {}
                fun report() {}
                fun probe(value: Any) {
                    class LocalWidget : LibWidget()
                    escape(LocalWidget())
                    origin()
                    val narrowed = value as? FinalUnrelated ?: return
                    (narrowed as? LocalWidget)?.let { report() }
                }
            """.trimIndent(),
        )
        cases.mapValues { (_, code) -> isReportDormant(code) } shouldBe mapOf(
            "expect operand narrowed to target" to false,
            "unrelated complete operand narrowed to target" to true,
            "incomplete local candidate narrowed from marker" to false,
            "complete local candidate narrowed from marker" to true,
            "incomplete local candidate cast to possible interface" to false,
            "incomplete local candidate cast to final unrelated class" to true,
        )
    }

    @Test
    fun `preserves direct allocation and accumulated bounds through intermediate casts`() {
        val cases = mapOf(
            "expect allocation chained cast to known subclass" to """
                expect open class Platform()
                open class Child : Platform()
                interface Target
                fun origin() {}
                fun report() {}
                fun probe() {
                    origin()
                    val narrowed = Platform() as? Target ?: return
                    (narrowed as? Child)?.let { report() }
                }
            """.trimIndent(),
            "expect allocation chained cast to another interface" to """
                expect open class Platform()
                interface Target
                interface Other
                fun origin() {}
                fun report() {}
                fun probe() {
                    origin()
                    val narrowed = Platform() as? Target ?: return
                    (narrowed as? Other)?.let { report() }
                }
            """.trimIndent(),
            "expect allocation does not dispatch to escaped local subclass" to """
                expect open class Platform()
                interface Target
                fun escape(x: Any) {}
                fun origin() {}
                fun report() {}
                fun probe() {
                    class LocalSub : Platform(), Target
                    escape(LocalSub())
                    origin()
                    val narrowed = Platform() as? Target ?: return
                    (narrowed as? LocalSub)?.let { report() }
                }
            """.trimIndent(),
            "non-direct expect value can dispatch to escaped local subclass" to """
                expect open class Platform()
                interface Target
                fun escape(x: Any) {}
                fun source(): Platform = Platform()
                fun origin() {}
                fun report() {}
                fun probe() {
                    class LocalSub : Platform(), Target
                    escape(LocalSub())
                    origin()
                    val narrowed = source() as? Target ?: return
                    (narrowed as? LocalSub)?.let { report() }
                }
            """.trimIndent(),
            "incomplete allocation checks accumulated disjoint class bounds" to """
                open class OpenA
                open class OpenB
                fun origin() {}
                fun report() {}
                fun probe() {
                    origin()
                    val narrowed = LibWidget() as? OpenA ?: return
                    (narrowed as? OpenB)?.let { report() }
                }
            """.trimIndent(),
            "incomplete allocation keeps compatible interface after class bound" to """
                open class OpenA
                interface Target
                fun origin() {}
                fun report() {}
                fun probe() {
                    origin()
                    val narrowed = LibWidget() as? OpenA ?: return
                    (narrowed as? Target)?.let { report() }
                }
            """.trimIndent(),
            "exact leaf cast to partially unresolved disjoint bound" to """
                open class OpenB
                class Leaf
                fun origin() {}
                fun report() {}
                inline fun <reified T> probe() where T : OpenB, T : Missing {
                    origin()
                    (Leaf() as? T)?.let { report() }
                }
            """.trimIndent(),
            "exact compatible subclass cast to partially unresolved bound" to """
                open class OpenB
                class Sub : OpenB()
                fun origin() {}
                fun report() {}
                inline fun <reified T> probe() where T : OpenB, T : Missing {
                    origin()
                    (Sub() as? T)?.let { report() }
                }
            """.trimIndent(),
        )
        cases.mapValues { (_, code) -> isReportDormant(code) } shouldBe mapOf(
            "expect allocation chained cast to known subclass" to true,
            "expect allocation chained cast to another interface" to false,
            "expect allocation does not dispatch to escaped local subclass" to true,
            "non-direct expect value can dispatch to escaped local subclass" to false,
            "incomplete allocation checks accumulated disjoint class bounds" to true,
            "incomplete allocation keeps compatible interface after class bound" to false,
            "exact leaf cast to partially unresolved disjoint bound" to true,
            "exact compatible subclass cast to partially unresolved bound" to false,
        )
    }

    @Test
    fun `applies array component disjointness on unknown receiver paths`() {
        val cases = mapOf(
            "extension receiver with disjoint plain component" to """
                class Plain
                interface Target
                fun origin() {}
                fun report() {}
                fun Array<Plain>.probe() {
                    origin()
                    (this as? Array<Target>)?.let { report() }
                }
            """.trimIndent(),
            "extension receiver with incomplete component" to """
                class Child : LibWidget()
                interface Target
                fun origin() {}
                fun report() {}
                fun Array<Child>.probe() {
                    origin()
                    (this as? Array<Target>)?.let { report() }
                }
            """.trimIndent(),
            "unknown value narrowed to disjoint array" to """
                class Plain
                interface Target
                fun origin() {}
                fun report() {}
                fun probe() {
                    origin()
                    val narrowed = missingArray() as? Array<Plain> ?: return
                    (narrowed as? Array<Target>)?.let { report() }
                }
            """.trimIndent(),
            "unknown value narrowed to incomplete array" to """
                class Child : LibWidget()
                interface Target
                fun origin() {}
                fun report() {}
                fun probe() {
                    origin()
                    val narrowed = missingArray() as? Array<Child> ?: return
                    (narrowed as? Array<Target>)?.let { report() }
                }
            """.trimIndent(),
        )
        cases.mapValues { (_, code) -> isReportDormant(code) } shouldBe mapOf(
            "extension receiver with disjoint plain component" to true,
            "extension receiver with incomplete component" to false,
            "unknown value narrowed to disjoint array" to true,
            "unknown value narrowed to incomplete array" to false,
        )
    }

    @Test
    fun `keeps the failure path when a binary sealed class is missing a subclass`(@TempDir tempDir: Path) {
        val source = tempDir.resolve("SealedApi.kt")
        val classes = tempDir.resolve("classes")
        source.writeText(
            """
            package sealedbin
            interface Target
            sealed class CompleteApi
            class CompleteGood : CompleteApi(), Target
            sealed class PartialApi
            class PartialGood : PartialApi(), Target
            class PartialBad : PartialApi()
            """.trimIndent(),
        )
        val args = K2JVMCompilerArguments().apply {
            freeArgs = listOf(source.toString())
            destination = classes.toString()
            noStdlib = true
            classpath = System.getProperty("java.class.path")
        }
        K2JVMCompiler().exec(MessageCollector.NONE, Services.EMPTY, args) shouldBe ExitCode.OK
        classes.resolve("sealedbin/PartialBad.class").deleteExisting()

        val binaryEnv = createEnvironment(additionalRootPaths = listOf(classes.toFile()))
        try {
            val expectedDormant = mapOf("PartialApi" to false, "CompleteApi" to true)
            expectedDormant.mapValues { (apiType, _) ->
                isReportDormant(
                    """
                    import sealedbin.$apiType
                    import sealedbin.Target
                    fun origin() {}
                    fun report() {}
                    fun probe(value: $apiType) {
                        origin()
                        val shown: Any = (value as? Target) ?: object {
                            override fun toString(): String { report(); return "" }
                        }
                        shown.toString()
                    }
                    """.trimIndent(),
                    environment = binaryEnv.env,
                )
            } shouldBe expectedDormant
        } finally {
            binaryEnv.dispose()
        }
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

    private fun isReportDormant(code: String, environment: KotlinCoreEnvironment = env): Boolean {
        val file = compileContentForTest(code)
        val context = environment.getContextForPaths(listOf(file))
        val calls = file.collectDescendantsOfType<KtCallExpression>()
        val origin = calls.single { it.calleeExpression?.text == "origin" }
        val report = calls.single { it.calleeExpression?.text == "report" }
        return ReceiverValueUses(context).isInDormantCode(report, origin)
    }
}
