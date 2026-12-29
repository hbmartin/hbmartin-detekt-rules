package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.api.Rule
import dev.detekt.test.junit.KotlinCoreEnvironmentTest
import dev.detekt.test.utils.KotlinAnalysisApiEngine
import dev.detekt.test.utils.KotlinEnvironmentContainer
import io.kotest.matchers.shouldBe
import org.jetbrains.kotlin.config.LanguageVersionSettingsImpl
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

// Kotlin maps `java.lang.Iterable` and `java.util.Iterator` to `MutableIterable` and `MutableIterator`, so a Java
// class that can only be iterated has a `Mutable*` supertype. Neither mutability rule treats that as mutable, while
// Java collections and Kotlin declarations that name those interfaces still are.
@KotlinCoreEnvironmentTest
internal class JavaIterableTypesTest(private val env: KotlinEnvironmentContainer) {
    // The JDK types are the subject here, so they are written fully qualified. The compiled fixture covers the same
    // cases without depending on the JDK.
    private val code = """
        import fixture.JavaIterables

        class KotlinRows : JavaIterables.Rows()
        interface Steps : MutableIterator<Int>
        interface Bag : MutableIterable<Int>

        val path: java.nio.file.Path = java.nio.file.Paths.get("a")
        val scanner = java.util.Scanner("a")
        val rows = JavaIterables.Rows()
        val cursor = JavaIterables.Cursor()
        val kotlinRows = KotlinRows()
        val nullableRows: JavaIterables.Rows? = null
        val paths: List<java.nio.file.Path> = listOf(path)
        fun resolve(base: java.nio.file.Path): java.nio.file.Path = base

        val arrayList = java.util.ArrayList<Int>()
        val stack = JavaIterables.Stack()
        val written: MutableIterable<Int> = arrayList
        val steps: Steps? = null
        val bag: Bag? = null
    """.trimIndent()

    @Test
    fun `MutableTypeShouldBePrivate ignores Java classes that are only iterable`(@TempDir tempDir: Path) {
        reportedLines(MutableTypeShouldBePrivate(Config.empty), tempDir) shouldBe listOf(
            "val arrayList = java.util.ArrayList<Int>()",
            "val stack = JavaIterables.Stack()",
            "val written: MutableIterable<Int> = arrayList",
            "val steps: Steps? = null",
            "val bag: Bag? = null",
        )
    }

    @Test
    fun `AvoidMutableCollections ignores Java classes that are only iterable`(@TempDir tempDir: Path) {
        reportedLines(AvoidMutableCollections(Config.empty), tempDir) shouldBe listOf(
            "interface Steps : MutableIterator<Int>",
            "interface Bag : MutableIterable<Int>",
            "val arrayList = java.util.ArrayList<Int>()",
            "val stack = JavaIterables.Stack()",
            "val written: MutableIterable<Int> = arrayList",
            "val steps: Steps? = null",
            "val bag: Bag? = null",
        )
    }

    private fun reportedLines(rule: Rule, directory: Path): List<String> {
        val settings = LanguageVersionSettingsImpl.DEFAULT
        val lines = code.lines()
        return KotlinAnalysisApiEngine().use { engine ->
            val classpath = env.jvmClasspathRoots + listOf(compileJavaIterables(directory))
            val file = engine.compile(code, emptyList(), env.javaSourceRoots, classpath, false, settings)
            rule.visitFile(file, settings).map { lines[it.entity.location.source.line - 1].trim() }.distinct()
        }
    }

    private fun compileJavaIterables(directory: Path): Path = compileJavaFixture(
        env = env,
        directory = directory,
        className = "JavaIterables",
        source = """
            package fixture;
            import java.util.ArrayList;
            import java.util.Collections;
            import java.util.Iterator;
            public class JavaIterables {
                public static class Rows implements Iterable<String> {
                    @Override public Iterator<String> iterator() { return Collections.emptyIterator(); }
                }
                public static class Cursor implements Iterator<String> {
                    @Override public boolean hasNext() { return false; }
                    @Override public String next() { return ""; }
                }
                public static class Stack extends ArrayList<String> {}
            }
        """.trimIndent(),
    )
}
