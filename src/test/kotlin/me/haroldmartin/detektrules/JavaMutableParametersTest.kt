package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.api.Finding
import dev.detekt.api.Rule
import dev.detekt.test.junit.KotlinCoreEnvironmentTest
import dev.detekt.test.utils.KotlinAnalysisApiEngine
import dev.detekt.test.utils.KotlinEnvironmentContainer
import io.kotest.matchers.shouldBe
import org.jetbrains.kotlin.config.LanguageVersionSettingsImpl
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

// A Java signature can ask for a mutable collection, as Android's `Intent.putStringArrayListExtra` does. The compiled
// fixture stands in for such an API.
@KotlinCoreEnvironmentTest
internal class JavaMutableParametersTest(private val env: KotlinEnvironmentContainer) {
    private lateinit var fixtureJar: Path

    @BeforeAll
    fun compileFixtures(@TempDir directory: Path) {
        fixtureJar = compileJavaFixture(
            env = env,
            directory = directory,
            className = "JavaSink",
            source = """
                package fixture;
                import java.util.ArrayList;
                import java.util.List;
                public class JavaSink {
                    public JavaSink(ArrayList<String> names) {}
                    public static void putArrayList(String key, ArrayList<String> names) {}
                    public static void putList(String key, List<String> names) {}
                    public static <T> void putAny(T value) {}
                    public void keep(ArrayList<String> names) {}
                }
            """.trimIndent(),
        )
    }

    @Test
    fun `does not report a collection built as the argument that a Java parameter requires`() {
        val code = """
            import fixture.JavaSink
            import java.util.ArrayList

            class KotlinSink(names: ArrayList<String>) : JavaSink(names)

            fun takesMutable(names: MutableList<String>) = names.size

            fun send(names: List<String>, sink: KotlinSink) {
                JavaSink.putArrayList("direct", ArrayList(names))
                JavaSink.putArrayList("factory", arrayListOf("a"))
                JavaSink.putArrayList("built", ArrayList<String>().apply { addAll(names) })
                JavaSink.putArrayList("branch", if (names.isEmpty()) arrayListOf() else ArrayList(names))
                JavaSink.putArrayList("lambda", run { ArrayList(names) })
                JavaSink(arrayListOf("constructor"))
                sink.keep(arrayListOf("inherited"))

                JavaSink.putList("read-only", mutableListOf("b"))
                JavaSink.putAny(mutableListOf("c"))
                val held = arrayListOf("d")
                JavaSink.putArrayList("held", held)
                takesMutable(mutableListOf("e"))
                KotlinSink(arrayListOf("f"))
            }
        """
        lint(AvoidMutableCollections(Config.empty), code).map { it.entity.ktElement.text } shouldBe listOf(
            "ArrayList<String>",
            "MutableList<String>",
            "mutableListOf(\"b\")",
            "mutableListOf(\"c\")",
            "arrayListOf(\"d\")",
            "mutableListOf(\"e\")",
            "arrayListOf(\"f\")",
        )
    }

    private fun lint(rule: Rule, code: String): List<Finding> {
        val settings = LanguageVersionSettingsImpl.DEFAULT
        return KotlinAnalysisApiEngine().use { engine ->
            val classpath = env.jvmClasspathRoots + listOf(fixtureJar)
            rule.visitFile(
                engine.compile(code.trimIndent(), emptyList(), env.javaSourceRoots, classpath, false, settings),
                settings,
            )
        }
    }
}
