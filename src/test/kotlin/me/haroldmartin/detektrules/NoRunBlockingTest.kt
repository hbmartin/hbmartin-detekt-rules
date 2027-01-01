package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.test.lint
import dev.detekt.test.utils.compileForTest
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

internal class NoRunBlockingTest {
    @Test
    fun `test policy follows source paths and runner aliases`(@TempDir directory: Path) {
        val source = """
            import org.junit.runner.RunWith as Runner
            import org.robolectric.RobolectricTestRunner as Robo
            import kotlinx.coroutines.runBlocking as block

            fun plain() = block { 1 }
            @Runner(Robo::class)
            class Clock { fun setup() = block { 2 } }
            @Runner(Other::class)
            class Other { fun setup() = block { 3 } }
        """.trimIndent()
        fun checkSource(folder: String) = directory.resolve("src/$folder/kotlin/test/ClockTest.kt").let { path ->
            Files.createDirectories(path.parent)
            Files.writeString(path, source)
            NoRunBlocking(Config.empty).lint(compileForTest(path))
        }
        listOf("test", "androidTest", "testDebug", "commonTest", "androidUnitTest").forEach { folder ->
            val finding = checkSource(folder).single()
            finding.entity.ktElement.text shouldBe "block { 2 }"
            finding.message.contains("runTest") shouldBe true
        }
        val production = checkSource("main")
        production shouldHaveSize 3
        production.first().message.contains("structured concurrency") shouldBe true
    }

    @Test
    fun `a checkout below a test directory does not turn production code into tests`(@TempDir directory: Path) {
        val source = """
            import kotlinx.coroutines.runBlocking

            fun plain() = runBlocking { 1 }
        """.trimIndent()
        fun findings(path: String) = directory.resolve(path).let { file ->
            Files.createDirectories(file.parent)
            Files.writeString(file, source)
            NoRunBlocking(Config.empty).lint(compileForTest(file))
        }
        listOf("src/test/checkout/app", "src/LoadTest/app", "src/androidTestDebug/src").forEach { checkout ->
            findings("$checkout/src/main/kotlin/Clock.kt") shouldHaveSize 1
            findings("$checkout/src/test/kotlin/ClockTest.kt") shouldHaveSize 0
        }
    }

    @Test
    fun `a package named src does not replace the source set`(@TempDir directory: Path) {
        val source = """
            import kotlinx.coroutines.runBlocking

            fun plain() = runBlocking { 1 }
        """.trimIndent()
        fun findings(path: String) = directory.resolve(path).let { file ->
            Files.createDirectories(file.parent)
            Files.writeString(file, source)
            NoRunBlocking(Config.empty).lint(compileForTest(file))
        }
        findings("app/src/test/kotlin/example/src/helpers/ClockTest.kt") shouldHaveSize 0
        findings("app/src/androidTest/java/example/src/test/ClockTest.kt") shouldHaveSize 0
        findings("app/src/main/kotlin/example/src/test/Clock.kt") shouldHaveSize 1
        // Without a language directory the last `src` still decides.
        findings("tools/src/test/Helper.kt") shouldHaveSize 0
        findings("tools/src/main/Helper.kt") shouldHaveSize 1
    }

    @Test
    fun `the file's package tells package directories from a source root`(@TempDir directory: Path) {
        fun findings(path: String, packageName: String) = directory.resolve(path).let { file ->
            Files.createDirectories(file.parent)
            Files.writeString(
                file,
                "package $packageName\n\nimport kotlinx.coroutines.runBlocking\n\nfun plain() = runBlocking { 1 }\n",
            )
            NoRunBlocking(Config.empty).lint(compileForTest(file))
        }
        // The directories below the first root spell the package, so they are not a second root.
        findings("app/src/test/kotlin/example/src/tools/java/ClockTest.kt", "example.src.tools.java") shouldHaveSize 0
        findings("app/src/main/kotlin/example/src/test/kotlin/Clock.kt", "example.src.test.kotlin") shouldHaveSize 1
        // Below a checkout the package starts at the last root, also where it leaves out its common prefix.
        findings("ci/src/test/kotlin/checkout/app/src/main/kotlin/example/Clock.kt", "example") shouldHaveSize 1
        findings("ci/src/test/kotlin/checkout/app/src/main/kotlin/Clock.kt", "com.example") shouldHaveSize 1
        findings("ci/src/main/kotlin/checkout/app/src/test/kotlin/example/ClockTest.kt", "example") shouldHaveSize 0
    }

    @Test
    fun `reports runBlocking call`() {
        val code = """
        import kotlinx.coroutines.runBlocking

        fun blocking(): Int = runBlocking {
            41 + 1
        }
        """
        val findings = NoRunBlocking(Config.empty).lint(code)
        findings shouldHaveSize 1
    }

    @Test
    fun `reports runBlocking called through an import alias`() {
        val code = """
        import kotlinx.coroutines.runBlocking as block
        import kotlinx.coroutines.coroutineScope as scoped

        fun blocking(): Int = block { 41 + 1 }
        fun qualified(): Int = kotlinx.coroutines.runBlocking { 1 }
        suspend fun suspending(): Int = scoped { 2 }
        class Worker { fun block(): Int = 3 }
        fun member(worker: Worker): Int = worker.block()
        """
        val findings = NoRunBlocking(Config.empty).lint(code)
        findings.map { it.entity.location.source.line } shouldBe listOf(5, 6)
    }

    @Test
    fun `does not report other coroutine builders`() {
        val code = """
        import kotlinx.coroutines.CoroutineScope
        import kotlinx.coroutines.Dispatchers
        import kotlinx.coroutines.launch

        fun launching() {
            CoroutineScope(Dispatchers.Default).launch {
                println("hi")
            }
        }
        """
        val findings = NoRunBlocking(Config.empty).lint(code)
        findings shouldHaveSize 0
    }

    @Test
    fun `does not report invoking a lambda expression`() {
        val code = """
        val answer = ({ 42 })()
        """
        val findings = NoRunBlocking(Config.empty).lint(code)
        findings shouldHaveSize 0
    }
}
