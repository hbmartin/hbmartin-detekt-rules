package me.haroldmartin.detektrules

import io.gitlab.arturbosch.detekt.api.Config
import io.gitlab.arturbosch.detekt.rules.KotlinCoreEnvironmentTest
import io.gitlab.arturbosch.detekt.test.compileAndLintWithContext
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreEnvironment
import org.junit.jupiter.api.Test

@KotlinCoreEnvironmentTest
internal class NoUncheckedIndexingTest(private val env: KotlinCoreEnvironment) {
    @Test
    fun `reports constant index on list and suggests firstOrNull for zero`() {
        val code = """
        fun head(xs: List<Int>) = xs[0]
        """
        val findings = NoUncheckedIndexing(Config.empty).compileAndLintWithContext(env, code)
        findings shouldHaveSize 1
        findings[0].message shouldBe "Use .firstOrNull() or .getOrNull(0) instead of [0] in `xs[0]`"
    }

    @Test
    fun `reports positive constant index and suggests getOrNull`() {
        val code = """
        fun third(xs: List<Int>) = xs[2]
        """
        val findings = NoUncheckedIndexing(Config.empty).compileAndLintWithContext(env, code)
        findings shouldHaveSize 1
        findings[0].message shouldBe "Use .getOrNull(2) instead of [2] in `xs[2]`"
    }

    @Test
    fun `reports negative constant index as always out of bounds`() {
        val code = """
        fun broken(xs: List<Int>) = xs[-1]
        """
        val findings = NoUncheckedIndexing(Config.empty).compileAndLintWithContext(env, code)
        findings shouldHaveSize 1
        findings[0].message shouldContain "always out of bounds"
    }

    @Test
    fun `reports constant index on arrays, primitive arrays, and varargs`() {
        val code = """
        val boxed = arrayOf(1)[0]
        val primitive = intArrayOf(1)[1]
        fun firstArgument(vararg values: Int) = values[0]
        """
        val findings = NoUncheckedIndexing(Config.empty).compileAndLintWithContext(env, code)
        findings shouldHaveSize 3
    }

    @Test
    fun `reports constant index on strings`() {
        val code = """
        fun initial(name: String) = name[0]
        """
        val findings = NoUncheckedIndexing(Config.empty).compileAndLintWithContext(env, code)
        findings shouldHaveSize 1
    }

    @Test
    fun `reports const val and folded arithmetic indices`() {
        val code = """
        object Indices {
            const val SECOND = 1
        }
        class Holder(private val xs: List<Int>) {
            fun second() = xs[Indices.SECOND]
            fun third() = xs[1 + 1]
            fun fourth() = xs[FOURTH]

            companion object {
                const val FOURTH = 3
            }
        }
        """
        val findings = NoUncheckedIndexing(Config.empty).compileAndLintWithContext(env, code)
        findings shouldHaveSize 3
        findings[0].message shouldBe "Use .getOrNull(Indices.SECOND) instead of [Indices.SECOND] in `xs[Indices.SECOND]`"
    }

    @Test
    fun `reports each access in nested indexing`() {
        val code = """
        fun corner(grid: List<List<Int>>) = grid[0][1]
        """
        val findings = NoUncheckedIndexing(Config.empty).compileAndLintWithContext(env, code)
        findings shouldHaveSize 2
    }

    @Test
    fun `reports subtypes of list and smart cast receivers`() {
        val code = """
        import kotlinx.collections.immutable.ImmutableList
        fun head(xs: ImmutableList<Int>) = xs[0]
        fun headOf(x: Any) = if (x is List<*>) x[0] else null
        """
        val findings = NoUncheckedIndexing(Config.empty).compileAndLintWithContext(env, code)
        findings shouldHaveSize 2
    }

    @Test
    fun `does not report runtime indices`() {
        val code = """
        fun at(xs: List<Int>, i: Int) = xs[i]
        fun local(xs: List<Int>): Int {
            val i = 0
            return xs[i]
        }
        fun shouldError(xs: List<Int>) = xs[0]
        """
        val findings = NoUncheckedIndexing(Config.empty).compileAndLintWithContext(env, code)
        findings shouldHaveSize 1
    }

    @Test
    fun `does not report maps or custom get operators`() {
        val code = """
        class Grid {
            operator fun get(i: Int) = i
            operator fun get(row: Int, column: Int) = row + column
        }
        val fromMap = mapOf(0 to "a")[0]
        val fromGrid = Grid()[0]
        val fromGridPair = Grid()[0, 1]
        val shouldError = listOf(1)[0]
        """
        val findings = NoUncheckedIndexing(Config.empty).compileAndLintWithContext(env, code)
        findings shouldHaveSize 1
    }

    @Test
    fun `does not report writes`() {
        val code = """
        fun update(xs: MutableList<Int>) {
            xs[0] = 1
            xs[0] += 1
            xs[0]++
            --xs[0]
            val shouldError = xs[0]
        }
        """
        val findings = NoUncheckedIndexing(Config.empty).compileAndLintWithContext(env, code)
        findings shouldHaveSize 1
    }

    @Test
    fun `does not report constant receivers or explicit calls`() {
        val code = """
        val fromLiteral = "abc"[0]
        val explicitGet = listOf(1).get(0)
        val safe = listOf(1).getOrNull(0)
        val shouldError = listOf(1)[0]
        """
        val findings = NoUncheckedIndexing(Config.empty).compileAndLintWithContext(env, code)
        findings shouldHaveSize 1
    }

    @Test
    fun `does not report index zero on split or lines results`() {
        val code = """
        fun key(entry: String) = entry.split("=")[0]
        fun firstLine(text: String) = text.lines()[0]
        fun byRegex(text: String) = Regex(",").split(text)[0]
        fun value(entry: String) = entry.split("=")[1]
        """
        val findings = NoUncheckedIndexing(Config.empty).compileAndLintWithContext(env, code)
        findings shouldHaveSize 1
        findings[0].message shouldContain "getOrNull(1)"
    }
}
