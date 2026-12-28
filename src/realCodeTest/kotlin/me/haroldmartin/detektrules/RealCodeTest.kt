package me.haroldmartin.detektrules

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import org.w3c.dom.Element
import org.w3c.dom.NodeList
import java.io.File
import java.util.Properties
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Lints pinned open-source libraries and apps with the built rules jar and the shipped config, and
 * compares the findings with the ones recorded in `src/realCodeTest/resources/findings`. Unit test
 * snippets show that a rule does what its author had in mind. This shows what a change does to code
 * nobody wrote for the test, so review a changed finding as a user would.
 *
 * A recorded finding isn't necessarily a good one. The files hold what the rules report today.
 */
internal class RealCodeTest {
    @Test
    fun `recorded findings files match the pinned libraries`() {
        if (property("realCode.update").toBoolean()) return
        val expected = libraries().map { "$it.txt" }.toSet()
        val actual = File(property("realCode.findings")).listFiles()
            ?.run { filter { it.isFile && it.extension == "txt" }.map { it.name }.toSet() }
            .orEmpty()
        assertEquals(expected, actual) {
            "Recorded findings files do not match libraries.properties"
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("libraries")
    fun `findings match the recorded ones`(library: String, @TempDir directory: File) {
        val sources = directory.resolve("sources")
        unzipKotlin(jar = File(property("realCode.sources.$library")), target = sources)
        val report = directory.resolve("report.xml")
        val classpath = property("realCode.classpath.$library").split(File.pathSeparator).map(::File)
            .mapIndexedNotNull { index, file ->
                if (file.extension == "aar") unzipClasses(file, directory.resolve("classes/$index.jar")) else file
            }
        runDetekt(sources, classpath.joinToString(File.pathSeparator), report)
        val actual = readFindings(report, sources)

        val recorded = File(property("realCode.findings"), "$library.txt")
        if (property("realCode.update").toBoolean()) {
            recorded.parentFile.mkdirs()
            recorded.writeText(if (actual.isEmpty()) "" else actual.joinToString("\n", postfix = "\n"))
            return
        }
        val expected = if (recorded.isFile) recorded.readLines() else emptyList()
        // Counted, since one position can hold several identical findings.
        val added = actual.minusEach(expected)
        val removed = expected.minusEach(actual)
        assertTrue(added.isEmpty() && removed.isEmpty()) {
            val diff = (added.map { "+ $it" } + removed.map { "- $it" }).joinToString("\n")
            """
                |$library: ${added.size} new and ${removed.size} missing findings.
                |$diff
                |If these changes are intended, run ./gradlew realCodeTest -Pupdate-real-code-findings and commit the result.
            """.trimMargin()
        }
    }

    private fun runDetekt(sources: File, classpath: String, report: File) {
        val javaHome = System.getProperty("java.home")
        val log = report.resolveSibling("detekt.log")
        val process = ProcessBuilder(
            "$javaHome/bin/java", "-Xmx2g", "-Xss2m",
            "-jar", property("realCode.detektCli"),
            "--input", sources.path,
            "--base-path", sources.path,
            "--analysis-mode", "full",
            "--classpath", classpath,
            "--jdk-home", javaHome,
            "--jvm-target", "17",
            "--disable-default-rulesets",
            "--plugins", property("realCode.pluginJar"),
            "--config", property("realCode.config"),
            "--fail-on-severity", "Never",
            "--report", "checkstyle:${report.path}",
        ).redirectErrorStream(true).redirectOutput(log).start()
        val isFinished = process.waitFor(TIMEOUT_MINUTES, TimeUnit.MINUTES)
        if (!isFinished) process.destroyForcibly().waitFor()
        assertTrue(isFinished) { "detekt ran for over $TIMEOUT_MINUTES minutes:\n${log.tail()}" }
        assertEquals(0, process.exitValue()) { "detekt failed:\n${log.tail()}" }
    }

    private companion object {
        const val TIMEOUT_MINUTES = 5L
        const val LOG_TAIL_LINES = 50

        @JvmStatic
        fun libraries(): List<String> = Properties()
            .apply { RealCodeTest::class.java.getResourceAsStream("/libraries.properties").use(::load) }
            .stringPropertyNames()
            .sorted()

        fun property(name: String): String = checkNotNull(System.getProperty(name)) { "$name is not set" }

        fun File.tail(): String = readLines().takeLast(LOG_TAIL_LINES).joinToString("\n")

        fun unzipKotlin(jar: File, target: File) = ZipFile(jar).use { zip ->
            val base = target.normalize()
            zip.entries().asSequence().filter { !it.isDirectory && it.name.endsWith(".kt") }.forEach { entry ->
                val file = base.resolve(entry.name).normalize()
                check(file.startsWith(base)) { "${entry.name} is outside of the archive" }
                file.parentFile.mkdirs()
                zip.getInputStream(entry).use { input -> file.outputStream().use(input::copyTo) }
            }
        }

        // An Android library packs its classes, if it has any, into an AAR, which detekt can't read.
        fun unzipClasses(aar: File, jar: File): File? = ZipFile(aar).use { zip ->
            zip.getEntry("classes.jar")?.let { classes ->
                jar.parentFile.mkdirs()
                zip.getInputStream(classes).use { input -> jar.outputStream().use(input::copyTo) }
                jar
            }
        }

        fun readFindings(report: File, sources: File): List<String> {
            val files = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(report)
                .getElementsByTagName("file")
            return files.elements().flatMap { file ->
                val path = sources.resolve(file.getAttribute("name")).relativeTo(sources).invariantSeparatorsPath
                file.getElementsByTagName("error").elements().map { path to it }
            }.sortedWith(
                compareBy(
                    { (path, _) -> path },
                    { (_, error) -> error.getAttribute("line").toIntOrNull() ?: 0 },
                    { (_, error) -> error.getAttribute("column").toIntOrNull() ?: 0 },
                    { (_, error) -> error.getAttribute("source") },
                    { (_, error) -> error.getAttribute("message") },
                ),
            ).map { (path, error) ->
                val position = "$path:${error.getAttribute("line")}:${error.getAttribute("column")}"
                val message = error.getAttribute("message").replace(Regex("\\s+"), " ").trim()
                "$position ${error.getAttribute("source").removePrefix("detekt.")}: $message"
            }.toList()
        }

        fun NodeList.elements(): Sequence<Element> =
            (0 until length).asSequence().map(::item).filterIsInstance<Element>()

        fun List<String>.minusEach(others: List<String>): List<String> {
            val counts = others.groupingBy { it }.eachCount()
            return groupBy { it }.flatMap { (line, same) -> same.drop(counts[line] ?: 0) }
        }
    }
}
