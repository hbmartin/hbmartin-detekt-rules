package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.test.junit.KotlinCoreEnvironmentTest
import dev.detekt.test.lintWithContext
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import dev.detekt.test.utils.KotlinEnvironmentContainer
import org.junit.jupiter.api.Test

@KotlinCoreEnvironmentTest
internal class NoUncheckedIndexingTest(private val env: KotlinEnvironmentContainer) {
    @Test
    fun `reports constant index on list and suggests firstOrNull for zero`() {
        val code = """
        fun head(xs: List<Int>) = xs[0]
        """
        val findings = NoUncheckedIndexing(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 1
        findings[0].message shouldBe "Use .firstOrNull() or .getOrNull(0) instead of [0] in `xs[0]`"
    }

    @Test
    fun `reports positive constant index and suggests getOrNull`() {
        val code = """
        fun third(xs: List<Int>) = xs[2]
        """
        val findings = NoUncheckedIndexing(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 1
        findings[0].message shouldBe "Use .getOrNull(2) instead of [2] in `xs[2]`"
    }

    @Test
    fun `reports negative constant index as always out of bounds`() {
        val code = """
        fun broken(xs: List<Int>) = xs[-1]
        """
        val findings = NoUncheckedIndexing(Config.empty).lintWithContext(env, code)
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
        val findings = NoUncheckedIndexing(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 3
    }

    @Test
    fun `reports constant index on strings`() {
        val code = """
        fun initial(name: String) = name[0]
        """
        val findings = NoUncheckedIndexing(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 1
    }

    @Test
    fun `reports constant indices on unsigned arrays`() {
        val code = """
        @OptIn(ExperimentalUnsignedTypes::class)
        fun read(bytes: UByteArray, shorts: UShortArray, ints: UIntArray, longs: ULongArray) {
            bytes[0]
            shorts[0]
            ints[0]
            longs[0]
        }
        """
        val findings = NoUncheckedIndexing(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf("bytes[0]", "shorts[0]", "ints[0]", "longs[0]")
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
        val findings = NoUncheckedIndexing(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 3
        findings[0].message shouldBe "Use .getOrNull(Indices.SECOND) instead of [Indices.SECOND] in `xs[Indices.SECOND]`"
    }

    @Test
    fun `reports each access in nested indexing`() {
        val code = """
        fun corner(grid: List<List<Int>>) = grid[0][1]
        """
        val findings = NoUncheckedIndexing(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 2
    }

    @Test
    fun `reports subtypes of list and smart cast receivers`() {
        val code = """
        import kotlinx.collections.immutable.ImmutableList
        fun head(xs: ImmutableList<Int>) = xs[0]
        fun headOf(x: Any) = if (x is List<*>) x[0] else null
        """
        val findings = NoUncheckedIndexing(Config.empty).lintWithContext(env, code)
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
        val findings = NoUncheckedIndexing(Config.empty).lintWithContext(env, code)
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
        val findings = NoUncheckedIndexing(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 1
    }

    @Test
    fun `does not report direct or wrapped writes`() {
        val code = """
        @Target(AnnotationTarget.EXPRESSION)
        @Retention(AnnotationRetention.SOURCE)
        annotation class Mark

        fun update(xs: MutableList<Int>) {
            xs[0] = 1
            xs[0] += 1
            xs[0]++
            --xs[0]
            (xs[0]) = 1
            (xs[0]) += 1
            (xs[0])++
            --(xs[0])
            (tag@ xs[0]) = 1
            (tag@ xs[0]) += 1
            (tag@ xs[0])++
            (@Mark xs[0]) += 1
            (@Mark xs[0])++
            --(@Mark xs[0])
            val shouldError = (tag@ xs[2])
        }
        """
        val findings = NoUncheckedIndexing(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf("xs[2]")
    }

    @Test
    fun `reports indexed reads used to mutate an element`() {
        val code = """
        fun update(lists: List<MutableList<Int>>, grid: List<MutableList<Int>>) {
            lists[0] += 1
            (tag@ lists[1]) += 1
            grid[0][1] = 2
        }
        """
        val findings = NoUncheckedIndexing(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf("lists[0]", "lists[1]", "grid[0]")
    }

    @Test
    fun `does not report constant receivers or explicit calls`() {
        val code = """
        val fromLiteral = "abc"[0]
        val explicitGet = listOf(1).get(0)
        val safe = listOf(1).getOrNull(0)
        val shouldError = listOf(1)[0]
        """
        val findings = NoUncheckedIndexing(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 1
    }

    @Test
    fun `checks bounds on constant string receivers`() {
        val code = """
        object Values {
            const val TEXT = "abc"
        }
        val safe = ("abc")[2]
        val safeConstant = Values.TEXT[0]
        val empty = ""[0]
        val pastEnd = "abc"[3]
        val negative = "abc"[-1]
        val pastConstantEnd = Values.TEXT[3]
        """
        val findings = NoUncheckedIndexing(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf("\"\"[0]", "\"abc\"[3]", "\"abc\"[-1]", "Values.TEXT[3]")
    }

    @Test
    fun `treats only stable vals as constant string receivers`() {
        val code = """
        object Values {
            val withGetter = "abc"
                get() = field.drop(3)
            val copied = withGetter
            const val TEXT = "abc"
        }
        val plain = "abc"
        val alias = plain
        val fromGetter = Values.withGetter[0]
        val fromCopy = Values.copied[0]
        val fromAlias = alias[1]
        val fromPlain = plain[0]
        val fromConstant = Values.TEXT[0]
        fun local(): Char {
            val text = "abc"
            return text[1]
        }
        open class Labels {
            open val overridable = "abc"
            val stable = "abc"
        }
        fun stableLabel(labels: Labels) = labels.stable[2]
        fun overridableLabel(labels: Labels) = labels.overridable[2]
        """
        // `copied` holds "" through `withGetter`'s getter. `alias` does hold "abc", but a val copied from another
        // plain val is still reported, since that val could have a custom getter too.
        val findings = NoUncheckedIndexing(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "Values.withGetter[0]",
            "Values.copied[0]",
            "alias[1]",
            "labels.overridable[2]",
        )
    }

    @Test
    fun `does not report index zero on split or lines results`() {
        val code = """
        fun key(entry: String) = entry.split("=")[0]
        fun firstLine(text: String) = text.lines()[0]
        fun byRegex(text: String) = Regex(",").split(text)[0]
        fun value(entry: String) = entry.split("=")[1]
        """
        val findings = NoUncheckedIndexing(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 1
        findings[0].message shouldContain "getOrNull(1)"
    }

    @Test
    fun `handles parenthesized constant val strings, mutable vars, rhs reads, and augmented assignments`() {
        val code = """
        @Target(AnnotationTarget.EXPRESSION)
        @Retention(AnnotationRetention.SOURCE)
        annotation class Mark

        val wrapped = ("abc")
        val annotated = @Mark "abc"
        val inBoundsWrapped = wrapped[0]
        val inBoundsAnnotated = annotated[1]

        fun varsReadsAndAssignments(xs: MutableList<Int>, lists: List<MutableList<Int>>): Int {
            var mutableText = "abc"
            val ch = mutableText[0]
            var result = 0
            result = xs[0]
            xs[0] += 1
            lists[0] += 1
            return ch.code + result
        }
        """
        val findings = NoUncheckedIndexing(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf("mutableText[0]", "xs[0]", "lists[0]")
    }
}
