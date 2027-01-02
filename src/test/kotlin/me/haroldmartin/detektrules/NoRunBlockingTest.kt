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
    fun `uses the declared package to distinguish nested paths and checks ambiguous paths`(@TempDir directory: Path) {
        fun findings(path: String, packageName: String? = null) = directory.resolve(path).let { file ->
            Files.createDirectories(file.parent)
            val header = packageName?.let { "package $it\n" }.orEmpty()
            Files.writeString(file, header + "import kotlinx.coroutines.runBlocking\nfun waitForResult() = runBlocking {}")
            NoRunBlocking(Config.empty).lint(compileForTest(file))
        }

        findings("app/src/test/kotlin/example/src/main/kotlin/ClockTest.kt", "example.src.main.kotlin") shouldHaveSize 0
        findings("app/src/main/kotlin/example/src/test/kotlin/Clock.kt", "example.src.test.kotlin") shouldHaveSize 1
        findings("ci/src/main/kotlin/checkout/tools/src/test/custom/demo/Helper.kt", "demo") shouldHaveSize 0
        findings("ci/src/test/kotlin/checkout/tools/src/main/custom/demo/Worker.kt", "demo") shouldHaveSize 1
        findings("app/src/test/kotlin/example/src/main/kotlin/AmbiguousTest.kt") shouldHaveSize 1
        findings("app/src/main/kotlin/example/src/test/kotlin/Ambiguous.kt", "unrelated") shouldHaveSize 1
    }

    @Test
    fun `the source set nearest the file decides when the package is not mirrored`(@TempDir directory: Path) {
        fun findings(path: String, packageName: String) = directory.resolve(path).let { file ->
            Files.createDirectories(file.parent)
            Files.writeString(file, "package $packageName\nimport kotlinx.coroutines.runBlocking\nfun waitForResult() = runBlocking {}")
            NoRunBlocking(Config.empty).lint(compileForTest(file))
        }

        val nestedModule = directory.resolve("home/u/src/work/kotlin/app")
        Files.createDirectories(nestedModule)
        Files.createFile(nestedModule.resolve("build.gradle.kts"))
        listOf("ci/src/main/checkout/app", "home/u/src/work/kotlin/app").forEach { checkout ->
            findings("$checkout/src/test/kotlin/FooTest.kt", "com.example") shouldHaveSize 0
            findings("$checkout/src/main/kotlin/Foo.kt", "com.example") shouldHaveSize 1
        }
        // A package named after its source set is not a directory below the source root.
        findings("tools/src/test/Helper.kt", "test") shouldHaveSize 0
        findings("lib/src/test/kotlin/FooTest.kt", "test.kotlin") shouldHaveSize 0
        findings("lib/src/test/kotlin/foo/ClockTest.kt", "test.kotlin.foo") shouldHaveSize 0
        findings("tools/src/main/Helper.kt", "main") shouldHaveSize 1
        findings("lib/src/main/kotlin/Foo.kt", "main.kotlin") shouldHaveSize 1
    }

    @Test
    fun `a project file in or below a directory shaped like a source root shows a checkout`(@TempDir directory: Path) {
        fun findings(path: String) = directory.resolve(path).let { file ->
            Files.createDirectories(file.parent)
            Files.writeString(file, "package com.example\nimport kotlinx.coroutines.runBlocking\nfun work() = runBlocking {}")
            NoRunBlocking(Config.empty).lint(compileForTest(file))
        }
        fun mark(path: String) = directory.resolve(path).let { marker ->
            Files.createDirectories(marker.parent)
            Files.createFile(marker)
        }

        // The checkout is itself the directory that looks like a language directory.
        mark("home/u/src/work/kotlin/settings.gradle.kts")
        findings("home/u/src/work/kotlin/src/test/kotlin/FooTest.kt") shouldHaveSize 0
        findings("home/u/src/work/kotlin/lib/src/test/kotlin/FooTest.kt") shouldHaveSize 0
        findings("home/u/src/work/kotlin/src/main/kotlin/Foo.kt") shouldHaveSize 1
        // Other build systems mark a project as well.
        listOf("MODULE.bazel", "REPO.bazel", "WORKSPACE", "WORKSPACE.bazel", "module.yaml").forEach { marker ->
            val project = "ws/${marker.lowercase()}-project/src/tools/java/proj"
            mark("$project/$marker")
            findings("$project/src/test/kotlin/ZapTest.kt") shouldHaveSize 0
            findings("$project/src/main/kotlin/Zap.kt") shouldHaveSize 1
        }
        // A directory named like a repository marker is not evidence of a nested checkout.
        Files.createDirectories(directory.resolve("ws/none/src/tools/java/proj/WORKSPACE"))
        findings("ws/none/src/tools/java/proj/src/test/kotlin/ZapTest.kt") shouldHaveSize 1
    }

    @Test
    fun `Bazel package files do not turn production packages into test sources`(@TempDir directory: Path) {
        listOf("BUILD", "BUILD.bazel").forEach { marker ->
            val pkg = directory.resolve("$marker-project/src/main/kotlin/com/example")
            val source = pkg.resolve("src/test/kotlin/Worker.kt")
            Files.createDirectories(source.parent)
            Files.createFile(pkg.resolve(marker))
            Files.writeString(source, "package migrated\nimport kotlinx.coroutines.runBlocking\nfun work() = runBlocking {}")
            NoRunBlocking(Config.empty).lint(compileForTest(source)) shouldHaveSize 1
        }
    }

    @Test
    fun `test shaped packages do not exempt calls in custom production roots`(@TempDir directory: Path) {
        fun findings(path: String, packageName: String) = directory.resolve(path).let { file ->
            Files.createDirectories(file.parent)
            Files.writeString(file, "package $packageName\nimport kotlinx.coroutines.runBlocking\nfun work() = runBlocking {}")
            NoRunBlocking(Config.empty).lint(compileForTest(file))
        }

        findings("app/sources/com/example/src/test/Worker.kt", "com.example.src.test") shouldHaveSize 1
        findings("app/sources/com/example/src/test/kotlin/Worker.kt", "com.example.src.test.kotlin") shouldHaveSize 1
        findings("app/src/staging/kotlin/com/example/src/test/kotlin/Worker.kt", "migrated") shouldHaveSize 1
        findings("app/src/main/kotlin/com/example/src/test/kotlin/Worker.kt", "test.kotlin") shouldHaveSize 1
        findings("app/src/test/kotlin/com/example/src/test/WorkerTest.kt", "com.example.src.test") shouldHaveSize 0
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
