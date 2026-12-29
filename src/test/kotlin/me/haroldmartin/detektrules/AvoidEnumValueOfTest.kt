package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.test.junit.KotlinCoreEnvironmentTest
import dev.detekt.test.lintWithContext
import dev.detekt.test.utils.KotlinAnalysisApiEngine
import dev.detekt.test.utils.KotlinEnvironmentContainer
import io.kotest.matchers.shouldBe
import org.jetbrains.kotlin.config.LanguageVersionSettingsImpl
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

@KotlinCoreEnvironmentTest
internal class AvoidEnumValueOfTest(private val env: KotlinEnvironmentContainer) {
    @Test
    fun `reports valueOf on an enum class as a call and as a callable reference`() {
        val code = """
        enum class Color { RED, GREEN }
        fun probe(name: String, names: List<String>) {
            println(Color.valueOf(name))
            println(names.map(Color::valueOf))
            println(enumValueOf<Color>(name))
        }
        """
        val findings = AvoidEnumValueOf(Config.empty).lintWithContext(env, code)
        findings.map { it.message } shouldBe listOf(
            "Use entries.firstOrNull { it.name == name } instead of `Color.valueOf(name)`, " +
                "which throws when no entry has that name",
            "Use entries.firstOrNull { it.name == name } instead of `Color::valueOf`, " +
                "which throws when no entry has that name",
            "Use entries.firstOrNull { it.name == name } instead of `enumValueOf<Color>(name)`, " +
                "which throws when no entry has that name",
        )
    }

    @Test
    fun `reports Java enums and the lookups that take the enum class`() {
        AvoidEnumValueOf(Config.empty).shouldReportMarkedLines(
            env,
            """
            enum class Color { RED, GREEN }
            inline fun <reified T : Enum<T>> parse(name: String): T = enumValueOf<T>(name) // reported
            fun probe(name: String) {
                println(java.util.concurrent.TimeUnit.valueOf(name)) // reported
                println(java.lang.Enum.valueOf(Color::class.java, name)) // reported
                println(parse<Color>(name))
            }
            """,
        )
    }

    // A generated protobuf enum has such an overload: it looks an entry up by number and returns null for no match.
    // A Java enum can also declare a vararg `valueOf(String...)`, whose parameter element type is `String`.
    @Test
    fun `reports only the lookup by name on a Java enum that declares another valueOf`(@TempDir directory: Path) {
        val jar = compileJavaFixture(
            env = env,
            directory = directory,
            className = "Level",
            source = """
                package fixture;
                public enum Level {
                    LOW, HIGH;
                    public static Level valueOf(int number) { return number == 0 ? LOW : null; }
                    public static Level valueOf(String... parts) { return parts.length == 0 ? null : LOW; }
                }
            """.trimIndent(),
        )
        val code = """
            import fixture.Level
            fun probe(name: String, names: List<String>, numbers: List<Int>, batches: List<Array<String>>) {
                println(Level.valueOf(name)) // reported
                println(Level.valueOf(1))
                println(Level.valueOf("a", "b"))
                println(Level.valueOf())
                println(names.map(Level::valueOf)) // reported
                println(numbers.map(Level::valueOf))
                println(batches.map(Level::valueOf))
            }
        """.trimIndent()
        val settings = LanguageVersionSettingsImpl.DEFAULT
        val findings = KotlinAnalysisApiEngine().use { engine ->
            val classpath = env.jvmClasspathRoots + listOf(jar)
            val file = engine.compile(code, emptyList(), env.javaSourceRoots, classpath, false, settings)
            AvoidEnumValueOf(Config.empty).visitFile(file, settings)
        }
        findings.map { it.entity.location.source.line } shouldBe expectedReportedLines(code)
    }

    @Test
    fun `does not report other ways to find an entry or other functions named valueOf`() {
        AvoidEnumValueOf(Config.empty).shouldReportMarkedLines(
            env,
            """
            enum class Color {
                RED, GREEN;
                companion object {
                    fun valueOf(code: Int): Color? = entries.getOrNull(code)
                    fun find(name: String): Color? = entries.firstOrNull { it.name == name }
                }
            }
            class Parser {
                companion object {
                    fun valueOf(text: String): Parser = Parser()
                }
            }
            fun probe(name: String) {
                println(Color.valueOf(name)) // reported
                println(Color.valueOf(1))
                println(Color.find(name))
                println(Color.entries.firstOrNull { it.name == name })
                println(Color.RED.name)
                println(Parser.valueOf(name))
                println(java.math.BigInteger.valueOf(1L))
            }
            """,
        )
    }
}
