package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.test.junit.KotlinCoreEnvironmentTest
import dev.detekt.test.lintWithContext
import dev.detekt.test.utils.KotlinEnvironmentContainer
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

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
