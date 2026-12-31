package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.api.Finding
import dev.detekt.api.Rule
import dev.detekt.test.TestConfig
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
                import java.util.HashMap;
                import java.util.List;
                public class JavaSink {
                    public JavaSink(ArrayList<String> names) {}
                    public static void putArrayList(String key, ArrayList<String> names) {}
                    public static void putHashMap(String key, HashMap<String, String> values) {}
                    public static void putList(String key, List<String> names) {}
                    public static <T> void putAny(T value) {}
                    public void keep(ArrayList<String> names) {}
                    public static class Box<T> {
                        public void put(T value) {}
                    }
                }
            """.trimIndent(),
        )
    }

    @Test
    fun `does not report a collection built as the argument that a Java parameter requires`() {
        val code = """
            import fixture.JavaSink
            import java.util.ArrayList
            import java.util.LinkedHashMap

            class InheritedSink(names: ArrayList<String>) : JavaSink(names)

            class OverridingSink(names: ArrayList<String>) : JavaSink(names) {
                override fun keep(names: ArrayList<String>) = super.keep(names)
            }

            class StringListBox : JavaSink.Box<ArrayList<String>>()

            fun takesMutable(names: MutableList<String>) = names.size

            fun send(names: List<String>, inherited: InheritedSink, overriding: OverridingSink, box: StringListBox) {
                JavaSink.putArrayList("direct", ArrayList(names))
                JavaSink.putArrayList("factory", arrayListOf("a"))
                JavaSink.putArrayList("built", ArrayList<String>().apply { addAll(names) })
                JavaSink.putArrayList("branch", if (names.isEmpty()) arrayListOf() else ArrayList(names))
                JavaSink.putArrayList("lambda", run { ArrayList(names) })
                JavaSink(arrayListOf("constructor"))
                inherited.keep(arrayListOf("inherited"))
                overriding.keep(arrayListOf("overridden"))

                JavaSink.putList("read-only", mutableListOf("b"))
                JavaSink.putAny(mutableListOf("c"))
                val held = arrayListOf("d")
                JavaSink.putArrayList("held", held)
                takesMutable(mutableListOf("e"))
                InheritedSink(arrayListOf("f"))
                box.put(arrayListOf("specialized"))
            }

            fun withAllowedHashMap() {
                JavaSink.putHashMap("linked", LinkedHashMap())
            }
        """
        lint(AvoidMutableCollections(Config.empty), code).map { it.entity.ktElement.text } shouldBe listOf(
            "ArrayList<String>",
            "ArrayList<String>",
            "ArrayList<String>",
            "ArrayList<String>",
            "MutableList<String>",
            "mutableListOf(\"b\")",
            "mutableListOf(\"c\")",
            "arrayListOf(\"d\")",
            "mutableListOf(\"e\")",
            "arrayListOf(\"f\")",
            "arrayListOf(\"specialized\")",
        )

        // Allowing `HashMap` allows neither the class that extends it nor a report on the argument that Java asks for.
        val allowHashMap = TestConfig("allowedTypes" to listOf("HashMap"))
        val allowed = """
            import fixture.JavaSink
            import java.util.HashMap
            import java.util.LinkedHashMap

            fun send() {
                JavaSink.putHashMap("k", LinkedHashMap())
                val plain = HashMap<String, String>()
                val linked = LinkedHashMap<String, String>()
            }
        """
        lint(AvoidMutableCollections(allowHashMap), allowed).map { it.entity.ktElement.text } shouldBe
            listOf("LinkedHashMap<String, String>()")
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
