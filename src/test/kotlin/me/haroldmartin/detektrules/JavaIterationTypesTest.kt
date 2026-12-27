package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.api.Finding
import dev.detekt.api.Rule
import dev.detekt.test.junit.KotlinCoreEnvironmentTest
import dev.detekt.test.utils.KotlinAnalysisApiEngine
import dev.detekt.test.utils.KotlinEnvironmentContainer
import io.kotest.matchers.shouldBe
import org.jetbrains.kotlin.config.LanguageVersionSettingsImpl
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

// Kotlin reads Java's `Iterable` and `Iterator` as `MutableIterable` and `MutableIterator` supertypes. Compiled fixtures
// stand in for `java.nio.file.Path`, `java.util.ServiceLoader`, and `java.util.Scanner`, whose resolution depends on the
// JDK running the test.
@KotlinCoreEnvironmentTest
internal class JavaIterationTypesTest(private val env: KotlinEnvironmentContainer) {
    @TempDir
    private lateinit var directory: Path

    @Test
    fun `AvoidMutableCollections accepts Java classes that are only iterable`() {
        val code = """
            val segments = JavaIteration.Segments()
            val tokens = JavaIteration.Tokens()
            val list = listOf(JavaIteration.Segments())
            class Route : JavaIteration.Segments()
            fun route(value: Route): JavaIteration.Segments = value
            fun <T : JavaIteration.Segments> bounded(value: T): List<T> = listOf(value)
            fun nullable(value: JavaIteration.Segments?) = value?.also { it.hashCode() }

            val bag = JavaIteration.Bag()
            fun removable(value: Removable) = value.hashCode()
            fun inherited(value: JavaIteration.Bag?): List<JavaIteration.Bag> = listOfNotNull(value)
        """
        lint(AvoidMutableCollections(Config.empty), code).map { it.entity.ktElement.text } shouldBe listOf(
            "MutableIterable<Int>",
            "MutableIterator<Int>",
            "JavaIteration.Bag()",
            "Removable",
            "JavaIteration.Bag?",
            "JavaIteration.Bag",
        )
    }

    // Java's `Iterable.iterator()` resolves to a `MutableIterator`, which can only change what it iterates over.
    @Test
    fun `AvoidMutableCollections accepts iterators of types that are not mutable`() {
        val code = """
            val names = JavaIteration.Segments().iterator()
            val hash = JavaIteration.Segments().iterator().asSequence().count()
            val also = JavaIteration.Segments().iterator().also { it.hasNext() }.hasNext()
            val alias = names.also { it.hasNext() }.hasNext()
            fun safe(value: JavaIteration.Segments?) = value?.iterator()
            fun scoped(value: JavaIteration.Segments) = with(value) { iterator() }.hasNext()
            fun loop(value: JavaIteration.Segments) { for (segment in value) segment.hashCode() }
            class Route : JavaIteration.Segments()
            val inherited = Route().iterator()
            fun undeclared(value: JavaIteration.Undeclared) = value.iterator()

            fun bag(): JavaIteration.Bag = JavaIteration.Bag()
            val bagNames = bag().iterator()
            fun removableNames(value: Removable) = value.iterator()
            class Overriding : JavaIteration.Segments() {
                override fun iterator(): MutableIterator<JavaIteration.Segments> = error("unused")
            }
            val overridden = Overriding().iterator()
            val written: MutableIterator<JavaIteration.Segments> = JavaIteration.Segments().iterator()
        """
        lint(AvoidMutableCollections(Config.empty), code).map { it.entity.ktElement.text } shouldBe listOf(
            "MutableIterable<Int>",
            "MutableIterator<Int>",
            "JavaIteration.Bag",
            "bag().iterator()",
            "Removable",
            "value.iterator()",
            "MutableIterator<JavaIteration.Segments>",
            "Overriding().iterator()",
            "MutableIterator<JavaIteration.Segments>",
        )
    }

    @Test
    fun `MutableTypeShouldBePrivate accepts Java classes that are only iterable`() {
        val code = """
            val segments = JavaIteration.Segments()
            val tokens: JavaIteration.Tokens? = null
            class Route(val segments: JavaIteration.Segments) : JavaIteration.Segments()
            val route = Route(segments)

            val bag = JavaIteration.Bag()
            val removable: Removable = error("unused")
        """
        lint(MutableTypeShouldBePrivate(Config.empty), code).map { it.message } shouldBe listOf(
            "bag should be private since it is a mutable type.",
            "removable should be private since it is a mutable type.",
        )
    }

    private fun lint(rule: Rule, code: String): List<Finding> {
        val jar = compileJavaFixture(
            env = env,
            directory = directory,
            className = "JavaIteration",
            source = """
                package fixture;
                import java.util.AbstractList;
                import java.util.Iterator;
                public final class JavaIteration {
                    public static class Segments implements Iterable<Segments> {
                        public Iterator<Segments> iterator() { throw new UnsupportedOperationException(); }
                    }
                    public interface Undeclared extends Iterable<String> {}
                    public static final class Tokens implements Iterator<String> {
                        public boolean hasNext() { return false; }
                        public String next() { throw new UnsupportedOperationException(); }
                    }
                    public static final class Bag extends AbstractList<String> {
                        public String get(int index) { throw new UnsupportedOperationException(); }
                        public int size() { return 0; }
                    }
                }
            """.trimIndent(),
        )
        val source = """
            import fixture.JavaIteration
            class Removable : MutableIterable<Int> {
                override fun iterator(): MutableIterator<Int> = error("unused")
            }
        """.trimIndent() + "\n${code.trimIndent()}"
        val settings = LanguageVersionSettingsImpl.DEFAULT
        return KotlinAnalysisApiEngine().use { engine ->
            val classpath = env.jvmClasspathRoots + listOf(jar)
            rule.visitFile(
                engine.compile(source, emptyList(), env.javaSourceRoots, classpath, false, settings),
                settings,
            )
        }
    }
}
