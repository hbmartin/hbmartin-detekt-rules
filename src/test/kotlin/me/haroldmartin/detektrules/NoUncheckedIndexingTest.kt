package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.test.junit.KotlinCoreEnvironmentTest
import dev.detekt.test.lintWithContext
import dev.detekt.test.utils.KotlinEnvironmentContainer
import dev.detekt.test.utils.compileContentForTest
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.jetbrains.kotlin.psi.KtArrayAccessExpression
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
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
        fun boxed(values: Array<Int>) = values[0]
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
        fun shouldError(xs: List<Int>) = xs[0]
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
        fun shouldError(xs: List<Int>) = xs[0]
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

    @Test
    fun `does not report reads behind a size check in an earlier operand`() {
        val code = """
        fun operands(
            okPair: List<Int>,
            okText: String,
            okArgs: Array<String>,
            badShort: List<Int>,
            badOther: List<Int>,
            badOr: List<Int>,
            badLate: List<Int>,
        ) {
            println(okPair.size == 2 && okPair[0] == okPair[1])
            println(okText.length >= 2 && okText[1] == 'x')
            println(2 <= okArgs.size && okArgs[1] == "x")
            println(okPair.isEmpty() || okPair[0] > 1)
            println(!(okArgs.size < 3) && okArgs[2] == "x")
            println(okPair.size > 1 && (okText.isNotEmpty() && okPair[1] > okText[0].code))
            println(okArgs.size != 0 && okArgs[0] == "x")
            println(badShort.size >= 2 && badShort[2] > 0)
            println(okPair.size == 2 && badOther[1] > 0)
            println(badOr.size == 2 || badOr[1] > 0)
            println(badLate[1] > 0 && badLate.size == 2)
        }
        """
        reported(code) shouldBe listOf("badShort[2]", "badOther[1]", "badOr[1]", "badLate[1]")
    }

    @Test
    fun `does not report reads in a branch that a size check selects`() {
        val code = """
        fun branches(okList: List<Int>, okName: String, badElse: List<Int>, badThen: List<Int>) {
            if (okList.size > 1) println(okList[1])
            if (okName.isEmpty()) println("none") else println(okName[0])
            if (badElse.size > 1) println("many") else println(badElse[0])
            if (badThen.isEmpty()) println(badThen[0])
            val label = if (okList.size == 3) okList[2] else 0
            println(label)
        }
        fun whens(okArgs: Array<String>, okList: List<Int>, badArgs: Array<String>, badList: List<Int>) {
            when (okArgs.size) {
                2 -> println(okArgs[1])
                3, 4 -> println(okArgs[2])
                else -> println("usage")
            }
            when (badArgs.size) {
                1, 3 -> println(badArgs[2])
                else -> println(badArgs[0])
            }
            when {
                okList.isEmpty() -> println("none")
                okList.size == 1 -> println(okList[0])
                else -> println(okList[0])
            }
            when {
                badList.size > 2 -> println(badList[3])
                else -> println(badList[1])
            }
        }
        """
        reported(code) shouldBe
            listOf("badElse[0]", "badThen[0]", "badArgs[2]", "badArgs[0]", "badList[3]", "badList[1]")
    }

    @Test
    fun `does not report reads after a statement that leaves the block unless the size fits`() {
        val code = """
        fun exits(okArgs: Array<String>, okLine: String, badArgs: Array<String>, lines: List<String>) {
            if (okArgs.size != 2) return
            println(okArgs[0] + okArgs[1])
            if (okLine.isBlank()) error("blank")
            println(okLine[0])
            if (badArgs.size < 2) println("short")
            println(badArgs[1])
            for (line in lines) {
                val parts = line.split(",")
                if (parts.size < 3) continue
                println(parts[2])
            }
            lines.forEach { text ->
                val fields = text.split(":")
                if (fields.size < 2) return@forEach
                println(fields[1])
            }
        }
        fun more(
            okA: List<Int>,
            okB: List<Int>,
            okC: List<Int>,
            okD: IntArray,
            okE: List<Int>?,
            badNested: List<Int>,
            badAfter: List<Int>,
            flag: Boolean,
        ) {
            if (okA.size < 2) {
                println("short")
                throw IllegalArgumentException("short")
            }
            println(okA[1])
            if (okB.size >= 2) println("fine") else return
            println(okB[1])
            require(okC.size == 3) { "three" }
            println(okC[2])
            check(okD.isNotEmpty())
            println(okD[0])
            if (okE.isNullOrEmpty()) return
            println(okE[0])
            if (flag) {
                if (badNested.size < 2) return
            }
            println(badNested[1])
            println(badAfter[1])
            if (badAfter.size < 2) return
            val later = { okA[0] + okC[1] }
            println(later())
        }
        """
        reported(code) shouldBe listOf("badArgs[1]", "badNested[1]", "badAfter[1]")
    }

    @Test
    fun `still reports checked reads from receivers that can change after the check`() {
        val code = """
        open class Base {
            open val overridable: List<Int> = listOf(1)
        }
        class Holder(val stable: List<Int>, var changing: List<Int>) : Base() {
            val computed: List<Int> get() = listOf(1)
            fun read(other: Holder, mutable: MutableList<Int>, builder: StringBuilder, text: String) {
                var local = stable
                if (stable.size > 1) println(stable[1])
                if (text.length > 1) println(text[1])
                if (changing.size > 1) println(changing[1])
                if (computed.size > 1) println(computed[1])
                if (overridable.size > 1) println(overridable[1])
                if (local.size > 1) println(local[1])
                if (mutable.size > 1) println(mutable[1])
                if (builder.length > 1) println(builder[1])
                if (other.stable.size > 1) println(other.stable[1])
                local = changing
            }
        }
        """
        reported(code) shouldBe listOf(
            "changing[1]",
            "computed[1]",
            "overridable[1]",
            "local[1]",
            "mutable[1]",
            "builder[1]",
            "other.stable[1]",
        )
    }

    @Test
    fun `judges a list from Java by the read-only List it can be used as`() {
        NoUncheckedIndexing(Config.empty).shouldReportMarkedLines(
            env,
            """
            fun probe() {
                val platform = java.util.Arrays.asList("a", "b")
                val declared: MutableList<String> = java.util.Arrays.asList("a", "b")
                val arrayList = java.util.ArrayList<String>()
                if (platform.size >= 2) println(platform[1])
                if (platform is RandomAccess && platform.size >= 2) println(platform[1])
                if (platform is MutableCollection<*> && platform.size >= 2) println(platform[1]) // reported
                if (declared.size >= 2) println(declared[1]) // reported
                if (arrayList.size >= 2) println(arrayList[1]) // reported
                println(platform[1]) // reported
            }
            """,
        )
    }

    @Test
    fun `does not take a check on one object's property for a check on another's`() {
        val code = """
        class Row(val cells: List<String>) {
            fun own(): String = if (cells.isNotEmpty()) cells[0] else ""
            fun firstOf(other: Row): String = if (cells.isNotEmpty()) with(other) { cells[0] } else ""
        }
        """
        val findings = NoUncheckedIndexing(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.location.source.line } shouldBe listOf(4)
    }

    @Test
    fun `does not report reads from unsigned arrays behind a size check`() {
        val code = """
        @OptIn(ExperimentalUnsignedTypes::class)
        fun unsigned(bytes: UByteArray, ints: UIntArray) {
            if (bytes.size > 1) println(bytes[1])
            if (ints.isNotEmpty()) println(ints[0])
            println(bytes[2])
            println(ints[1])
        }
        """
        reported(code) shouldBe listOf("bytes[2]", "ints[1]")
    }

    @Test
    fun `reads the pattern and the options of a regular expression from named arguments`() {
        val code = """
        fun parse(input: String): String? {
            val okNamed = Regex(pattern = "(a)").find(input) ?: return null
            val okQualified = kotlin.text.Regex(pattern = "(a)").find(input) ?: return null
            val okReordered = Regex(option = RegexOption.IGNORE_CASE, pattern = "(a)(b)").find(input) ?: return null
            val okNamedOptions = Regex(options = setOf(RegexOption.IGNORE_CASE), pattern = "(a)").find(input) ?: return null
            val okExtension = "(a)".toRegex(option = RegexOption.MULTILINE).find(input) ?: return null
            val badLiteral = Regex(option = RegexOption.LITERAL, pattern = "(a)").find(input) ?: return null
            val badNamedOptions = Regex(options = setOf(RegexOption.COMMENTS), pattern = "(a)").find(input) ?: return null
            val badComments = "(a)".toRegex(options = setOf(RegexOption.COMMENTS)).find(input) ?: return null
            println(
                okNamed.groupValues[1] + okQualified.groupValues[1] + okReordered.groupValues[2] +
                    okNamedOptions.groupValues[1] + okExtension.groupValues[1],
            )
            println(okNamed.groupValues[2])
            println(badLiteral.groupValues[1])
            println(badNamedOptions.groupValues[1])
            return badComments.groupValues[1]
        }
        """
        reported(code) shouldBe listOf(
            "okNamed.groupValues[2]",
            "badLiteral.groupValues[1]",
            "badNamedOptions.groupValues[1]",
            "badComments.groupValues[1]",
        )
    }

    @Test
    fun `does not report regular expression groups that the constant pattern has`() {
        val code = """
        private val SIZE = Regex("(\\d+)([kKmM])?")
        class Parser {
            private val pair = "(\\w+)=(\\w+)".toRegex()
            fun parse(input: String, dynamic: Regex, pattern: String): String? {
                val ok = SIZE.matchEntire(input) ?: return null
                val okPair = pair.find(input) ?: error("no match")
                val okInline = Regex("(a)(b)(c)").matchAt(input, 0)!!
                val okNullable = SIZE.find(input)
                val badDynamic = dynamic.find(input) ?: return null
                val badBuilt = Regex(pattern).find(input) ?: return null
                val okOption = Regex("(a)", RegexOption.IGNORE_CASE).find(input) ?: return null
                val options = setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE)
                val okOptions = "(a)(b)".toRegex(setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE)).find(input)!!
                val badLiteral = Regex("(a)", RegexOption.LITERAL).find(input) ?: return null
                val badComments = "(a)".toRegex(setOf(RegexOption.IGNORE_CASE, RegexOption.COMMENTS)).find(input)!!
                val badOptions = Regex("(a)", options).find(input) ?: return null
                val badFallback = SIZE.find(input) ?: pair.find(input) ?: return null
                println(ok.groupValues[0] + ok.groupValues[1] + ok.groupValues[2])
                println(okPair.groupValues[2] + okInline.groupValues[3])
                if (okNullable != null) println(okNullable.groupValues[1])
                println(ok.groupValues[3])
                println(ok.groupValues[-1])
                println(badDynamic.groupValues[1] + badDynamic.groupValues[0])
                println(badBuilt.groupValues[1])
                println(okOption.groupValues[1] + okOptions.groupValues[2])
                println(badLiteral.groupValues[1])
                println(badComments.groupValues[1])
                println(badOptions.groupValues[1])
                println(badFallback.groupValues[1])
                return SIZE.findAll(input).map { it.groupValues[1] }.joinToString()
            }
        }
        """
        reported(code) shouldBe listOf(
            "ok.groupValues[3]",
            "ok.groupValues[-1]",
            "badDynamic.groupValues[1]",
            "badBuilt.groupValues[1]",
            "badLiteral.groupValues[1]",
            "badComments.groupValues[1]",
            "badOptions.groupValues[1]",
            "badFallback.groupValues[1]",
            "it.groupValues[1]",
        )
    }

    @Test
    fun `judges smart-cast receivers by their effective type`() {
        NoUncheckedIndexing(Config.empty).shouldReportMarkedLines(
            env,
            """
            fun smartCasts(any: Any, list: List<Int>, text: CharSequence) {
                if (any is MutableList<*> && any.size > 1) println(any[1]) // reported
                if (any is StringBuilder && any.length > 1) println(any[1]) // reported
                if (list is MutableList<Int> && list.size > 1) println(list[1]) // reported
                if (list is MutableCollection<*> && list.size > 1) println(list[1]) // reported
                if (text is String && text.length > 1) println(text[1])
                if (any is String && any.length > 1) println(any[1])
                if (any is List<*> && any.size > 1) println(any[1])
            }
            """,
        )
    }

    @Test
    fun `trusts a type parameter smart-cast to String but not to a mutable type`() {
        NoUncheckedIndexing(Config.empty).shouldReportMarkedLines(
            env,
            """
            class Holder<T>(private val value: T) {
                fun initial() = if (value is String && value.isNotEmpty()) value[0] else null
            }
            fun <T, S : CharSequence> generic(items: List<T>, item: T, text: S) {
                for (x in items) if (x is String && x.isNotEmpty()) println(x[0])
                if (item is String && item.length > 1) println(item[1])
                if (item is String && item.length > 1) println(item[2]) // reported
                if (item is CharSequence && item.length > 1) println(item[1]) // reported
                if (item is MutableList<*> && item.size > 1) println(item[1]) // reported
                if (text is String && text.length > 1) println(text[1])
                if (text.length > 1) println(text[1]) // reported
            }
            """,
        )
    }

    @Test
    fun `reports a receiver that an enclosing when shows to be mutable`() {
        NoUncheckedIndexing(Config.empty).shouldReportMarkedLines(
            env,
            """
            class BagA : MutableList<Int> by mutableListOf()
            class BagB : MutableList<Int> by mutableListOf()
            class Box(private val list: List<Int>) {
                fun checkThis(other: Box) {
                    when (this.list) {
                        is MutableCollection<*> if list.size > 1 -> println(list[1]) // reported
                        else -> Unit
                    }
                    when (other.list) {
                        is MutableCollection<*> if list.size > 1 -> println(list[1])
                        else -> Unit
                    }
                }
            }
            fun matched(list: List<Int>, other: List<Int>) {
                when (list) {
                    is MutableCollection<*> if list.size > 1 -> println(list[1]) // reported
                    else -> Unit
                }
                when (list) {
                    is MutableCollection<*> if list.size > 1 && list[1] > 0 -> Unit // reported
                    else -> Unit
                }
                when (list) {
                    is MutableCollection<*> -> if (list.size > 1) println(list[1]) // reported
                    else -> if (list.size > 1) println(list[1])
                }
                when (list) {
                    !is MutableCollection<*> -> if (list.size > 1) println(list[1])
                    else -> if (list.size > 1) println(list[1]) // reported
                }
                when (val named = list) {
                    is MutableCollection<*> if named.size > 1 -> println(named[1]) // reported
                    else -> Unit
                }
                when (val named = list) {
                    is MutableCollection<*> if list.size > 1 -> println(list[1]) // reported
                    is RandomAccess if named.size > 1 -> println(named[1])
                    else -> Unit
                }
                when (val named = list) {
                    !is MutableCollection<*> -> Unit
                    else -> if (named.size > 1) println(named[1]) // reported
                }
                when (other) {
                    is MutableCollection<*> if list.size > 1 -> println(list[1])
                    else -> Unit
                }
                when (list) {
                    is MutableList<*>, is MutableCollection<*> -> if (list.size > 1) println(list[1]) // reported
                    else -> Unit
                }
                when (list) {
                    is BagA, is BagB -> if (list.size > 1) println(list[1]) // reported
                    else -> Unit
                }
            }
            fun nullUnwrapped(list: List<Int>?, second: List<Int>?, third: List<Int>?, fourth: List<Int>?) {
                when (list ?: return) {
                    is MutableCollection<*> if list.size > 1 -> println(list[1]) // reported
                    is RandomAccess if list.size > 1 -> println(list[1])
                    else -> Unit
                }
                when (val named = second ?: return) {
                    is MutableCollection<*> if second.size > 1 -> println(second[1]) // reported
                    else -> if (named.size > 1) println(named[1])
                }
                if ((third ?: return) is MutableCollection<*> && third.size > 1) println(third[1]) // reported
                when (fourth!!) {
                    is MutableCollection<*> if fourth.size > 1 -> println(fourth[1]) // reported
                    else -> Unit
                }
            }
            fun earlyExitWhen(list: List<Int>, safe: List<Int>, guarded: List<Int>, branched: List<Int>, flag: Boolean) {
                when (list) {
                    !is MutableCollection<*> -> return
                    else -> Unit
                }
                if (list.size > 1) println(list[1]) // reported
                when (safe) {
                    is MutableCollection<*> -> return
                    else -> Unit
                }
                if (safe.size > 1) println(safe[1])
                when (guarded) {
                    !is MutableCollection<*> if flag -> return
                    else -> Unit
                }
                if (guarded.size > 1) println(guarded[1])
                when (branched) {
                    is RandomAccess -> Unit
                    !is MutableCollection<*> -> return
                    else -> Unit
                }
                if (branched.size > 1) println(branched[1])
            }
            fun notKnown(list: List<Int>, flag: Boolean) {
                when (list) {
                    !is MutableCollection<*> if flag -> Unit
                    else -> if (list.size > 1) println(list[1])
                }
                when (list) {
                    is RandomAccess, is MutableCollection<*> -> if (list.size > 1) println(list[1])
                    else -> println(list[1]) // reported
                }
                when (list) {
                    is MutableCollection<*>, emptyList<Int>() -> if (list.size > 1) println(list[1])
                    else -> Unit
                }
            }
            """,
        )
    }

    @Test
    fun `reports a receiver that an earlier cast shows to be mutable`() {
        NoUncheckedIndexing(Config.empty).shouldReportMarkedLines(
            env,
            """
            typealias MutableInts = MutableCollection<Int>
            fun statement(list: List<Int>, other: List<Int>) {
                list as MutableCollection<*>
                if (list.size > 1) println(list[1]) // reported
                if (other.size > 1) println(other[1])
            }
            fun afterTheCheck(list: List<Int>) {
                if (list.size > 1) {
                    println(list[1])
                    (list as MutableCollection<*>).clear()
                    println(list[1]) // reported
                }
            }
            fun alias(list: List<Int>) {
                val mutable = list as MutableCollection<*>
                println(mutable.size)
                if (list.size > 1) println(list[1]) // reported
            }
            fun argument(list: List<Int>) {
                println("size: " + (list as MutableCollection<*>).size)
                if (list.size > 1) println(list[1]) // reported
            }
            fun condition(list: List<Int>) {
                if ((list as MutableCollection<*>).remove(1) && list.size > 1) println(list[1]) // reported
            }
            fun afterIf(list: List<Int>) {
                if ((list as MutableCollection<*>).isEmpty()) println("empty")
                if (list.size > 1) println(list[1]) // reported
            }
            fun negatedOrExit(list: List<Int>, flag: Boolean) {
                if (flag || (list as MutableCollection<*>).isEmpty()) return
                if (list.size > 1) println(list[1]) // reported
            }
            fun leavingSafeCast(list: List<Int>) {
                val mutable = (list as? MutableCollection<*>) ?: return
                mutable.clear()
                if (list.size > 1) println(list[1]) // reported
            }
            fun unparenthesizedAndThrowingSafeCast(list: List<Int>, other: List<Int>) {
                @Suppress("UNCHECKED_CAST")
                val a = list as? MutableInts ?: throw IllegalStateException()
                val b = other as? MutableCollection<*> ?: error("not mutable")
                println(a.size + b.size)
                if (list.size > 1) println(list[1]) // reported
                if (other.size > 1) println(other[1]) // reported
            }
            fun nullableAndChainedCasts(list: List<Int>, maybe: List<Int>?, asserted: List<Int>?) {
                val chained = (list as Collection<Int>) as MutableCollection<*>
                println(chained.size)
                if (list.size > 1) println(list[1]) // reported
                maybe as MutableCollection<*>?
                if (maybe != null && maybe.size > 1) println(maybe[1]) // reported
                (asserted!! as MutableCollection<*>).clear()
                if (asserted.size > 1) println(asserted[1]) // reported
            }
            """,
        )
    }

    @Test
    fun `reports a receiver proven mutable by enclosing constructs and safe-cast idioms`() {
        NoUncheckedIndexing(Config.empty).shouldReportMarkedLines(
            env,
            """
            fun whenAndLoops(a: List<Int>, b: List<Int>, c: List<Int>) {
                when (val m = a as MutableCollection<*>) {
                    else -> {
                        m.clear()
                        if (a.size > 1) println(a[1]) // reported
                    }
                }
                if (a.size > 1) println(a[1]) // reported
                for (x in b as MutableCollection<*>) {
                    if (b.size > 1) println(b[1]) // reported
                }
                if (b.size > 1) println(b[1]) // reported
                while ((c as MutableCollection<*>).remove(0)) {
                    if (c.size > 1) println(c[1]) // reported
                }
                if (c.size > 1) println(c[1]) // reported
            }
            fun sameStatement(list: List<Int>) {
                if (list.size > 1) {
                    (list as MutableCollection<*>).also {
                        it.clear()
                        println(list[1]) // reported
                    }
                }
            }
            fun expressionBody(list: List<Int>): Int =
                if (list.size > 1) (list as MutableCollection<*>).remove(0).let { list[1] } else 0 // reported
            fun earlierArgAndTemplate(a: List<Int>, b: List<Int>) {
                if (a.size > 1) println(Pair((a as MutableCollection<*>).clear(), a[1])) // reported
                if (b.size > 1) println("${'$'}{(b as MutableCollection<*>).clear()}${'$'}{b[1]}") // reported
            }
            fun safeCastIdioms(a: List<Int>, b: List<Int>, c: List<Int>, d: List<Int>) {
                (a as? MutableCollection<*>)?.clear() ?: return
                if (a.size > 1) println(a[1]) // reported
                (b as? MutableCollection<*>)!!.clear()
                if (b.size > 1) println(b[1]) // reported
                requireNotNull(c as? MutableCollection<*>).clear()
                if (c.size > 1) println(c[1]) // reported
                checkNotNull(lazyMessage = { "not mutable" }, value = (d as? MutableCollection<*>)?.clear())
                if (d.size > 1) println(d[1]) // reported
            }
            fun safeCastScopeAndNullChecks(a: List<Int>, b: List<Int>, c: List<Int>) {
                (a as? MutableCollection<*>)?.let {
                    it.clear()
                    if (a.size > 1) println(a[1]) // reported
                }
                if ((b as? MutableCollection<*>) != null && b.size > 1) println(b[1]) // reported
                val m = c as? MutableCollection<*>
                if (m != null) {
                    m.clear()
                    if (c.size > 1) println(c[1]) // reported
                }
                if (c.size > 1) println(c[1])
            }
            fun localAliasGuards(a: List<Int>, b: List<Int>, c: List<Int>) {
                val ma = a as? MutableCollection<*>
                if (ma == null) return
                if (a.size > 1) println(a[1]) // reported
                val mb = b as? MutableCollection<*>
                mb?.let {
                    it.clear()
                    if (b.size > 1) println(b[1]) // reported
                }
                val mc = c as? MutableCollection<*>
                requireNotNull(mc)
                if (c.size > 1) println(c[1]) // reported
            }
            var MutableCollection<*>.tag: Int
                get() = 0
                set(value) { println(value) }
            class SafeHolder {
                var count: Int = 0
                fun select(ignored: Int): SafeHolder? = this
                fun sureSelect(ignored: Int): SafeHolder = this
                fun use(ignored: Int) = Unit
            }
            operator fun SafeHolder.plusAssign(value: Int) = println(value)
            fun safeAssignmentRhsAndChains(
                a: List<Int>,
                b: List<Int>,
                c: List<Int>,
                d: List<Int>,
                e: List<Int>,
                f: List<Int>,
                g: List<Int>,
                holder: SafeHolder?,
            ) {
                (a as? MutableCollection<*>)?.tag = if (a.size > 1) a[1] else 0 // reported
                (b as? MutableCollection<*>)?.tag += if (b.size > 1) b[1] else 0 // reported
                val mc = c as? MutableCollection<*>
                mc?.tag = if (c.size > 1) c[1] else 0 // reported
                holder?.select((d as MutableCollection<*>).size)?.count = if (d.size > 1) d[1] else 0 // reported
                holder?.sureSelect((e as MutableCollection<*>).size) += if (e.size > 1) e[1] else 0 // reported
                holder?.select((f as MutableCollection<*>).size)?.use(if (f.size > 1) f[1] else 0) // reported
                (g as? MutableCollection<*>)?.also { println(it) }?.tag = if (g.size > 1) g[1] else 0 // reported
            }
            """,
        )
    }

    @Test
    fun `trusts a size check when an earlier cast may not have succeeded or shows nothing mutable`() {
        NoUncheckedIndexing(Config.empty).shouldReportMarkedLines(
            env,
            """
            class Handler {
                fun fail(): Nothing = throw IllegalStateException()
            }
            fun Any?.orMarker(): Any? = this ?: "fallback"
            fun requireNotNull(ignored: Any?) = Unit
            class Box(val list: List<Int>) {
                val m = list as? MutableCollection<*>
                fun readOther(other: Box) {
                    if (other.m != null && list.size > 1) println(list[1])
                    println(list[2]) // reported
                }
            }
            fun safeCast(list: List<Int>, handler: Handler?, maybe: Int?) {
                (list as? MutableCollection<*>)?.clear()
                val size = (list as? MutableCollection<*> ?: emptyList<Int>()).size
                val kept = (list as? MutableCollection<*>) ?: handler?.fail()
                val dotPreserved = ((list as? MutableCollection<*>)?.size).orMarker() ?: return
                val nullableChained = (list as? String) as MutableCollection<*>?
                val fallback = (list as? MutableCollection<*>) ?: run {
                    if (list.size > 1) println(list[1])
                    emptyList<Int>()
                }
                requireNotNull(list as? MutableCollection<*>)
                println(kept.hashCode() + dotPreserved.hashCode() + nullableChained.hashCode() + fallback.size)
                val shortCircuitElvis = maybe ?: (list as MutableCollection<*>).size
                if (list.size > size + shortCircuitElvis) println(list[1]) // reported
                if (list.size > 1) println(list[1])
            }
            fun branches(list: List<Int>, flag: Boolean, other: MutableList<Int>?) {
                if (flag) (list as MutableCollection<*>).clear()
                when { flag -> (list as MutableCollection<*>).clear() }
                while (list.isEmpty()) (list as MutableCollection<*>).clear()
                do {
                    if (flag) break
                    (list as MutableCollection<*>).clear()
                } while (false)
                println(flag && (list as MutableCollection<*>).isEmpty())
                println(flag || (list as MutableCollection<*>).isEmpty())
                if (flag || (list as MutableCollection<*>).isEmpty()) {
                    if (list.size > 1) println(list[1])
                }
                other?.addAll(list as MutableCollection<Int>)
                if (list.size > 1) println(list[1])
                println(list[2]) // reported
            }
            class Counter {
                var count: Int = 0
                fun select(ignored: Int): Counter? = this
            }
            fun safeAssignment(list: List<Int>, maybe: Counter?, sure: Counter) {
                val m = list as? MutableCollection<*>
                maybe?.count = (list as MutableCollection<*>).size
                maybe?.count = (list as? MutableCollection<*>)!!.size
                maybe?.count = m!!.size
                maybe?.count = checkNotNull(list as? MutableCollection<*>).size
                maybe?.count += (list as MutableCollection<*>).size
                maybe?.select((list as MutableCollection<*>).size)?.count = (list as MutableCollection<*>).size
                if (list.size > 1) println(list[1])
                sure.count = (list as MutableCollection<*>).size
                if (list.size > 1) println(list[1]) // reported
            }
            operator fun Counter?.plusAssign(value: Int) = println(value)
            class Owner(val counter: Counter) {
                fun select(ignored: Int): Counter? = counter
            }
            fun parenthesizedSafeCall(list: List<Int>, owner: Owner?) {
                owner?.counter += (list as MutableCollection<*>).size
                (owner?.select((list as MutableCollection<*>).size)) += if (list.size > 1) list[1] else 0
                (owner?.select((list as MutableCollection<*>).size)).orMarker().let {
                    if (list.size > 1) println(list[1])
                }
                (owner?.select((list as MutableCollection<*>).size)).orMarker()?.let {
                    if (list.size > 1) println(list[1])
                }
                if (list.size > 1) println(list[1])
                (owner?.counter) += (list as MutableCollection<*>).size
                if (list.size > 1) println(list[1]) // reported
            }
            fun safeAssignmentReceiver(list: List<Int>, counters: Map<Int, Counter>) {
                counters[(list as MutableCollection<*>).size]?.count = 1
                if (list.size > 1) println(list[1]) // reported
            }
            fun shadowedAndMutableAlias(list: List<Int>) {
                val m = list as? MutableCollection<*>
                run {
                    val m: Any? = "shadow"
                    if (m != null && list.size > 1) println(list[1])
                }
                var reassigned = list as? MutableCollection<*>
                reassigned = mutableListOf(1)
                if (reassigned != null && list.size > 1) println(list[1])
                println(m.hashCode())
                println(list[2]) // reported
            }
            fun notRun(list: List<Int>) {
                val later = { (list as MutableCollection<*>).clear() }
                fun local() = (list as MutableCollection<*>).clear()
                val made = object { fun clear() = (list as MutableCollection<*>).clear() }
                if (list.size > 1) println(list[1])
                println(listOf(later, ::local, made::clear)[2])
            }
            fun caught(list: List<Int>) {
                try { (list as MutableCollection<*>).clear() } catch (e: ClassCastException) { println(e) }
                if (list.size > 1) println(list[1])
                println(list[2]) // reported
            }
            fun readOnly(list: List<Int>) {
                list as RandomAccess
                if (list.size > 1) println(list[1])
                println(list[2]) // reported
            }
            fun tooLate(list: List<Int>) {
                if (list.size > 1) println(list[1])
                (list as MutableCollection<*>).clear()
                if (list.size > 1) println(list[1]) // reported
            }
            """,
        )
    }

    @Test
    fun `handles deeply nested earlier expressions without overflowing the stack`() {
        val deepSum = List(400) { "1" }.joinToString(" + ")
        val code = """
        fun deep(list: List<Int>) {
            val total = $deepSum
            if (list.size > 1) println(list[1] + total)
            println(list[2]) // reported
        }
        """
        NoUncheckedIndexing(Config.empty).shouldReportMarkedLines(env, code)
    }

    @Test
    fun `does not treat earlier script statements as dominating hoisted script declarations`() {
        val scriptCode = """
        val list: List<Int> = listOf(1, 2)
        read()
        (list as MutableCollection<*>).clear()
        val topRead = if (list.size > 1) list[1] else 0
        val getterRead: Int
            get() = if (list.size > 1) list[1] else 0
        fun read() {
            if (list.size > 1) println(list[1])
        }
        class Reader {
            fun read() {
                if (list.size > 1) println(list[1])
            }
        }
        """.trimIndent()
        val script = compileContentForTest(scriptCode, "dummy.kts")
        val block = requireNotNull(script.script).blockExpression
        val accesses = script.collectDescendantsOfType<KtArrayAccessExpression>()
        accesses.map { access ->
            earlierStatementsIn(block, access).any { "MutableCollection" in it.text }
        } shouldBe listOf(true, false, false, false)
    }

    @Test
    fun `does not take a safe call or a null for leaving the block`() {
        NoUncheckedIndexing(Config.empty).shouldReportMarkedLines(
            env,
            """
            class Handler {
                fun fail(): Nothing = throw IllegalStateException()
            }
            fun plain(xs: List<Int>, ys: List<Int>, zs: List<Int>, ws: List<Int>, handler: Handler?, sure: Handler) {
                if (xs.size < 2) handler?.fail()
                println(xs[1]) // reported
                if (ys.size < 2) sure.fail()
                println(ys[1])
                if (zs.size >= 2) println("ok") else handler?.fail()
                println(zs[1]) // reported
                if (ws.size < 2) handler?.let { return }
                println(ws[1]) // reported
            }
            fun chain(xs: List<Int>, ys: List<Int>, skip: Boolean, handler: Handler?, sure: Handler) {
                if (skip) return else if (xs.size < 2) handler?.fail()
                println(xs[1]) // reported
                if (skip) return else if (ys.size < 2) sure.fail()
                println(ys[1])
            }
            fun nullBranch(xs: List<Int>) {
                if (xs.size < 2) {
                    null
                }
                println(xs[1]) // reported
            }
            """,
        )
    }

    @Test
    fun `handles else-if exit chains, qualified and named require, and when guard conditions`() {
        NoUncheckedIndexing(Config.empty).shouldReportMarkedLines(
            env,
            """
            fun elseIfChain(args: List<String>, other: List<String>, flag: Boolean) {
                if (args.isEmpty()) {
                    return
                } else if (args.size < 2) {
                    return
                }
                println(args[1])
                if (flag) {
                    println("skip")
                } else if (other.size < 2) {
                    return
                }
                println(other[1]) // reported
            }
            fun qualifiedAndNamedRequire(a: List<Int>, b: List<Int>) {
                kotlin.require(a.size >= 2)
                require(lazyMessage = { "short" }, value = b.size >= 2)
                println(a[1] + b[1])
                println(a[2]) // reported
            }
            fun whenGuards(xs: List<Int>, tag: Any) {
                when (xs.size) {
                    2 if xs[1] > 0 -> println(xs[0])
                    else -> println(xs[0]) // reported
                }
                when (tag) {
                    is String if xs.size >= 2 -> println(xs[1])
                    else -> println(xs[1]) // reported
                }
            }
            """,
        )
    }

    @Test
    fun `follows a match through an elvis fallback that can only be null`() {
        NoUncheckedIndexing(Config.empty).shouldReportMarkedLines(
            env,
            """
            class Handler {
                fun fail(): Nothing = throw IllegalStateException()
            }
            fun parse(input: String, handler: Handler?, other: MatchResult?) {
                val safeCall = Regex("(a)").find(input) ?: handler?.fail()
                if (safeCall != null) {
                    println(safeCall.groupValues[1])
                    println(safeCall.groupValues[2]) // reported
                }
                val literalNull = Regex("(a)").find(input) ?: null
                if (literalNull != null) {
                    println(literalNull.groupValues[1])
                    println(literalNull.groupValues[2]) // reported
                }
                val runNull = Regex("(a)").find(input) ?: run<Nothing?> { println("miss"); null }
                if (runNull != null) {
                    println(runNull.groupValues[1])
                    println(runNull.groupValues[2]) // reported
                }
                val replaced = Regex("(a)").find(input) ?: other
                if (replaced != null) println(replaced.groupValues[1]) // reported
                val chainedOther = Regex("(a)").find(input) ?: handler?.fail() ?: other
                if (chainedOther != null) println(chainedOther.groupValues[1]) // reported
            }
            """,
        )
    }

    @Test
    fun `reads regex groups with qualified setOf, emptySet, stable val patterns, and implicit groupValues`() {
        val code = """
        fun parse(input: String): String? {
            val pattern = "(a)(b)"
            val okQualifiedSet = "(a)".toRegex(kotlin.collections.setOf(RegexOption.IGNORE_CASE)).find(input) ?: return null
            val okEmptySet = Regex("(a)", emptySet()).find(input) ?: return null
            val okValPattern = Regex(pattern).find(input) ?: return null
            println(okQualifiedSet.groupValues[1] + okEmptySet.groupValues[1] + okValPattern.groupValues[2])
            with(okQualifiedSet) {
                println(groupValues[0])
                println(groupValues[1])
            }
            return okValPattern.groupValues[3]
        }
        """
        reported(code) shouldBe listOf("groupValues[1]", "okValPattern.groupValues[3]")
    }

    private fun reported(code: String): List<String> =
        NoUncheckedIndexing(Config.empty).lintWithContext(env, code).map { it.entity.ktElement.text }

    @Test
    fun `reports destructuring a list or an array at the highest unchecked index`() {
        val code = """
        data class Point(val x: Int, val y: Int)
        fun unchecked(xs: List<Int>, array: IntArray, line: String, rows: List<List<Int>>) {
            val (a, b) = xs
            val (_, _, c) = array
            val (key, value) = line.split("=")
            rows.forEach { (first, second) -> println(first + second) }
            for ((first, _) in rows) println(first)
            println(xs.component2())
            println(a + b + c + key.length + value.length)
        }
        fun checked(xs: List<Int>, line: String, point: Point, pair: Pair<Int, Int>, map: Map<Int, Int>) {
            val (x, y) = point
            val (left, right) = pair
            for ((key, value) in map) println(key + value)
            val (head) = line.split("=")
            val (only) = listOf(1, 2)
            if (xs.size < 2) return
            val (a, b) = xs
            val (_, second) = xs
            println(xs.component2())
            println(x + y + left + right + head.length + only + a + b + second)
        }
        """
        val findings = NoUncheckedIndexing(Config.empty).lintWithContext(env, code)
        findings.map { it.message } shouldBe listOf(
            "Destructuring `(a, b)` reads index 1, which throws when there are fewer elements. " +
                "Check the size first or use .getOrNull(1)",
            "Destructuring `(_, _, c)` reads index 2, which throws when there are fewer elements. " +
                "Check the size first or use .getOrNull(2)",
            "Destructuring `(key, value)` reads index 1, which throws when there are fewer elements. " +
                "Check the size first or use .getOrNull(1)",
            "Destructuring `(first, second)` reads index 1, which throws when there are fewer elements. " +
                "Check the size first or use .getOrNull(1)",
            "Destructuring `(first, _)` reads index 0, which throws when there are fewer elements. " +
                "Check the size first or use .getOrNull(0)",
            "Use .getOrNull(1) instead of .component2() in `xs.component2()`",
        )
    }

    @Test
    fun `does not report index zero on a receiver that cannot be empty`() {
        val code = """
        enum class Color { RED, GREEN }
        fun probe(text: String, xs: List<Int>) {
            println(listOf(1, 2)[0])
            println(Color.entries[0])
            println(xs.ifEmpty { listOf(0) }[0])
            val parts = text.split(",")
            println(parts[0])
            println(listOf(1, 2)[1])
            println(parts[1])
            println(xs.ifEmpty { emptyList() }[0])
        }
        """
        val findings = NoUncheckedIndexing(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe
            listOf("parts[1]", "xs.ifEmpty { emptyList() }[0]")
    }

    @Test
    fun `counts guaranteed list elements through standard size preserving operations`() {
        val code = """
            fun probe(xs: Array<Int>, keep: (Int) -> Boolean) {
                val numbers = listOf(1, *xs, 2)
                val (a, b) = numbers.sorted()
                println(numbers.sortedBy { -it }.reversed().map { it.toString() }[1])
                println(numbers.component2())
                println(numbers.component3())
                println(numbers[2])
                println(numbers[-1])
                println(listOf(elements = xs)[0])
                val (head, next) = numbers.filter(keep)
                println(listOf(1, 2).mapNotNull { it.takeIf(keep) }[1])
                println(listOf(1, 2).reversed()[0])
            }
        """
        NoUncheckedIndexing(Config.empty).lintWithContext(env, code).map { it.entity.ktElement.text } shouldBe listOf(
            "component3()", "numbers[2]", "numbers[-1]", "listOf(elements = xs)[0]",
            "val (head, next) = numbers.filter(keep)", "listOf(1, 2).mapNotNull { it.takeIf(keep) }[1]",
        )
    }

    @Test
    fun `reports index zero on a stored result that can lose its elements`() {
        val code = """
        fun shared(buffer: MutableList<Int>, xs: List<Int>) {
            val items: List<Int> = buffer.ifEmpty { listOf(0) }
            buffer.clear()
            println(items[0])
            println(buffer.ifEmpty { listOf(0) }[0])
            val kept = xs.ifEmpty { listOf(0) }
            println(kept[0])
        }
        fun named(empty: Array<Int>) {
            println(listOf(elements = empty)[0])
            println(listOf(element = 1)[0])
        }
        fun checked(xs: List<Int>) {
            val ys = xs.ifEmpty { listOf(0) }
            if (ys is MutableCollection<*>) {
                ys.clear()
                println(ys[0])
            }
            println(ys[0])
        }
        """
        val findings = NoUncheckedIndexing(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe
            listOf("items[0]", "listOf(elements = empty)[0]", "ys[0]")
    }

    @Test
    fun `reports index zero on chained, aliased, or checked-mutable ifEmpty results`() {
        val code = """
        fun chained(buffer: MutableList<Int>, xs: List<Int>) {
            val first: List<Int> = buffer.ifEmpty { listOf(0) }
            val second: List<Int> = first.ifEmpty { listOf(1) }
            val direct: List<Int> = buffer.ifEmpty { listOf(0) }.ifEmpty { listOf(1) }
            val alias: List<Int> = buffer
            val aliased: List<Int> = alias.ifEmpty { listOf(0) }
            val safe: List<Int> = listOf(1)
            val kept: List<Int> = safe.ifEmpty { listOf(2) }
            buffer.clear()
            println(second[0] + direct[0] + aliased[0] + kept[0])
            if (xs is MutableCollection<*>) {
                val items: List<Int> = xs.ifEmpty { listOf(0) }
                xs.clear()
                println(items[0])
            }
        }
        """
        val findings = NoUncheckedIndexing(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf("second[0]", "direct[0]", "aliased[0]", "items[0]")
    }

    @Test
    fun `does not report index zero on an ifEmpty result of a mutable collection that nothing else holds`() {
        val code = """
        var cache: List<Int> = emptyList()
        fun store(items: List<Int>) { cache = items }
        fun made(source: List<Int>, text: String) {
            val mapped: List<Int> = source.mapTo(mutableListOf()) { it + 1 }
            val filled: List<Int> = mutableListOf<Int>().apply { addAll(source) }
            val changed: List<Int> = source.toMutableList().also { it += 1; it[0] = 2; it.add(3) }
            val queue: List<Int> = ArrayDeque(source)
            val inPlace: List<Int> = source.toMutableList().ifEmpty { listOf(0) }
            val direct: List<Char> = text.toMutableList().ifEmpty { listOf('a') }
            println(mapped.ifEmpty { listOf(0) }[0])
            val a: List<Int> = mapped.ifEmpty { listOf(0) }
            val b: List<Int> = filled.ifEmpty { listOf(0) }
            val c: List<Int> = changed.ifEmpty { listOf(0) }
            val d: List<Int> = queue.ifEmpty { listOf(0) }
            println(a[0] + b[0] + c[0] + d[0] + inPlace[0])
            println(direct[0])
        }
        class Wrapper(private val inner: MutableList<Int>) : MutableList<Int> by inner
        fun shared(source: List<Int>, buffer: MutableList<Int>) {
            val stored: List<Int> = mutableListOf(1).also { cache = it }
            val passed: List<Int> = mutableListOf(1).apply { store(this) }
            val referenced: List<Int> = mutableListOf(1).also(::store)
            val filled: List<Int> = source.mapTo(buffer) { it + 1 }
            val same: List<Int> = buffer.apply { add(1) }
            val wrapped: List<Int> = Wrapper(buffer)
            val e: List<Int> = stored.ifEmpty { listOf(0) }
            val f: List<Int> = passed.ifEmpty { listOf(0) }
            val g: List<Int> = referenced.ifEmpty { listOf(0) }
            val h: List<Int> = filled.ifEmpty { listOf(0) }
            val i: List<Int> = same.ifEmpty { listOf(0) }
            val j: List<Int> = wrapped.ifEmpty { listOf(0) }
            println(e[0] + f[0] + g[0] + h[0] + i[0] + j[0])
        }
        """
        val findings = NoUncheckedIndexing(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf("e[0]", "f[0]", "g[0]", "h[0]", "i[0]", "j[0]")
    }

    @Test
    fun `reports index zero on an ifEmpty result of a new collection that its block or its default hands on`() {
        val code = """
        var changing: MutableList<Int> = mutableListOf()
        var changingRows: MutableList<MutableList<Int>> = mutableListOf()
        val resets = mutableListOf<() -> Unit>()
        fun MutableList<Int>.publish() { changing = this }
        class Item(val size: Int)
        fun kept(source: List<Int>) {
            val counted: List<Int> = source.toMutableList().also { println(it.size + it.first()) }
            val looped: List<Int> = mutableListOf<Int>().apply { source.forEach { add(it) } }
            val sorted: List<Int> = source.toMutableList().apply { if (size > 1) sort() }
            val logged: List<Int> = source.toMutableList().also { println(source.joinToString { x -> "${'$'}{it.size}" }) }
            val items: List<Item> = mutableListOf(Item(1)).also { println(it.first().size) }
            val rows: List<List<Int>> = mutableListOf(source).also { println(it.first()); it[0] = source; it.removeAt(0) }
            val rowsHere: List<List<Int>> = ArrayDeque(listOf(source)).apply { println(removeLast()) }
            val c: List<Int> = counted.ifEmpty { listOf(0) }
            val d: List<Int> = looped.ifEmpty { listOf(0) }
            val e: List<Int> = sorted.ifEmpty { listOf(0) }
            val f: List<Item> = items.ifEmpty { listOf(Item(0)) }
            val o: List<Int> = logged.ifEmpty { listOf(0) }
            val p: List<List<Int>> = rows.ifEmpty { listOf(source) }
            val q: List<List<Int>> = rowsHere.ifEmpty { listOf(source) }
            println(listOf<Any>(c[0], d[0], e[0], f[0], o[0], p[0], q[0]))
        }
        fun handedOn(backup: MutableList<Int>) {
            val sliced: List<Int> = mutableListOf(1).also { changing = it.subList(0, it.size) }
            val slicedHere: List<Int> = mutableListOf(1).apply { changing = subList(0, size) }
            val published: List<Int> = mutableListOf(1).apply { publish() }
            val publishedIt: List<Int> = mutableListOf(1).also { it.publish() }
            val captured: List<Int> = mutableListOf(1).also { list -> resets.add { list.clear() } }
            val capturedHere: List<Int> = mutableListOf(1).apply { resets.add { clear() } }
            val slicedRows: List<List<Int>> = mutableListOf(backup).also { changingRows = it.subList(0, it.size) }
            val returned: List<Int> = mutableListOf(1).also { changing = it.onEach { x -> println(x) } }
            val g: List<Int> = sliced.ifEmpty { listOf(0) }
            val h: List<Int> = slicedHere.ifEmpty { listOf(0) }
            val i: List<Int> = published.ifEmpty { listOf(0) }
            val j: List<Int> = publishedIt.ifEmpty { listOf(0) }
            val k: List<Int> = captured.ifEmpty { listOf(0) }
            val l: List<Int> = capturedHere.ifEmpty { listOf(0) }
            val m: List<Int> = mutableListOf<Int>().ifEmpty { backup.ifEmpty { listOf(0) } }
            val n: List<Int> = mutableListOf<Int>().ifEmpty { return@ifEmpty backup.ifEmpty { listOf(0) } }
            val r: List<List<Int>> = slicedRows.ifEmpty { listOf(backup) }
            val s: List<Int> = returned.ifEmpty { listOf(0) }
            println(listOf<Any>(g[0], h[0], i[0], j[0], k[0], l[0], m[0], n[0], r[0], s[0]))
        }
        """
        val findings = NoUncheckedIndexing(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe
            listOf("g[0]", "h[0]", "i[0]", "j[0]", "k[0]", "l[0]", "m[0]", "n[0]", "r[0]", "s[0]")
    }

    @Test
    fun `reports both kinds of unsafe access after a deferred callback empties a new list`() {
        val code = """
            var reset: () -> Unit = {}
            inline fun defer(crossinline block: () -> Unit): () -> Unit = { block() }
            fun <F : () -> Unit> eager(block: F): Unit = block()

            fun read(flag: Boolean) {
                val rows: List<Int> = mutableListOf(1).apply {
                    reset = defer(if (flag) { { clear() } } else { { clear() } })
                }
                val stable: List<Int> = mutableListOf(1).apply { eager { clear() } }
                val checked = rows.ifEmpty { listOf(0) }
                val safe = stable.ifEmpty { listOf(0) }
                reset()
                println(checked[0] + safe[0])
                println(checked.first() + safe.first())
            }
        """.trimIndent()
        val indexing = NoUncheckedIndexing(Config.empty).lintWithContext(env, code)
        indexing.map { it.entity.ktElement.text } shouldBe listOf("checked[0]")
        val first = AvoidFirstOrLastOnList(Config.empty).lintWithContext(env, code)
        first.map { it.entity.ktElement.parent.text } shouldBe listOf("checked.first()")
    }

    @Test
    fun `keeps collection warnings for deferred SAM operations and virtual overrides`() {
        val code = """
            var reset: () -> Unit = {}
            fun interface Job {
                fun run()
                operator fun invoke() { reset = { run() } }
            }
            fun schedule(job: Job) = job.invoke()
            fun runNow(job: Job) = job.run()
            open class Runner {
                open fun process(callback: () -> Unit) = callback()
            }
            class DeferredRunner : Runner() {
                override fun process(callback: () -> Unit) { reset = callback }
            }

            fun fromSam() {
                val rows: List<Int> = mutableListOf(1).apply { schedule { clear() } }
                val stable: List<Int> = mutableListOf(1).apply { runNow { clear() } }
                val checked = rows.ifEmpty { listOf(0) }
                val safe = stable.ifEmpty { listOf(0) }
                reset()
                println(checked[0] + safe[0])
                println(checked.first() + safe.first())
            }

            fun fromVirtual(runner: Runner) {
                val rows: List<Int> = mutableListOf(1).apply { runner.process { clear() } }
                val stable: List<Int> = mutableListOf(1).apply { Runner().process { clear() } }
                val checked = rows.ifEmpty { listOf(0) }
                val safe = stable.ifEmpty { listOf(0) }
                reset()
                println(checked[0] + safe[0])
                println(checked.first() + safe.first())
            }
        """.trimIndent()
        val indexing = NoUncheckedIndexing(Config.empty).lintWithContext(env, code)
        indexing.map { it.entity.ktElement.text } shouldBe listOf("checked[0]", "checked[0]")
        val first = AvoidFirstOrLastOnList(Config.empty).lintWithContext(env, code)
        first.map { it.entity.ktElement.parent.text } shouldBe listOf("checked.first()", "checked.first()")
    }

    @Test
    fun `reports unsafe reads when an inherited SAM default can retain its receiver`() {
        val code = """
            var reset: () -> Unit = {}

            interface Operation {
                fun run(value: Unit = retain(this))
            }

            fun retain(operation: Operation) { reset = { operation.run(Unit) } }

            fun interface Action : Operation {
                override fun run(value: Unit)
            }

            fun callsInDefault(action: Action, before: Unit = action.run()) = action.run(Unit)
            fun callsInBody(action: Action) = action.run()
            fun suppliesBoth(action: Action, before: Unit = action.run(value = Unit)) = action.run(Unit)

            interface Counted {
                fun run(value: Int = 0)
            }

            fun interface Counter : Counted {
                override fun run(value: Int)
            }

            interface Recounted : Counted {
                override fun run(count: Int)
            }

            fun interface Recounter : Recounted

            fun countsInDefault(counter: Counter, before: Unit = counter.run()) = counter.run(1)
            fun countsInBody(counter: Counter) = counter.run()
            fun recounts(counter: Recounter) = counter.run()

            fun fromDefault() {
                val omitted: List<Int> = mutableListOf(1, 2, 3).apply {
                    callsInDefault(action = { removeAt(0) })
                }.ifEmpty { listOf(0) }
                reset()
                println(omitted[0])
                println(omitted.first())
            }

            fun fromBody() {
                val inBody: List<Int> = mutableListOf(1, 2).apply {
                    callsInBody { removeAt(0) }
                }.ifEmpty { listOf(0) }
                reset()
                println(inBody[0])
                println(inBody.first())
            }

            fun withSuppliedArguments() {
                val supplied: List<Int> = mutableListOf(1, 2, 3).apply {
                    suppliesBoth(action = { removeAt(0) })
                }.ifEmpty { listOf(0) }
                println(supplied[0])
                println(supplied.first())
            }

            fun withConstantDefault() {
                val constantInDefault: List<Int> = mutableListOf(1, 2, 3).apply {
                    countsInDefault(counter = { removeAt(0) })
                }.ifEmpty { listOf(0) }
                val constantInBody: List<Int> = mutableListOf(1, 2).apply {
                    countsInBody { removeAt(0) }
                }.ifEmpty { listOf(0) }
                val constantInBase: List<Int> = mutableListOf(1, 2).apply {
                    recounts { removeAt(0) }
                }.ifEmpty { listOf(0) }
                println(constantInDefault[0] + constantInBody[0] + constantInBase[0])
                println(constantInDefault.first() + constantInBody.first() + constantInBase.first())
            }
        """.trimIndent()
        val first = AvoidFirstOrLastOnList(Config.empty).lintWithContext(env, code)
        (reported(code) to first.map { it.entity.ktElement.parent.text }) shouldBe
            (listOf("omitted[0]", "inBody[0]") to listOf("omitted.first()", "inBody.first()"))
    }

    @Test
    fun `reports unsafe reads only when an omitted SAM default can read its receiver`() {
        val unread = mapOf(
            "unit" to "Unit",
            "topLevel" to "emptyList<Int>()",
            "singleton" to "Defaults.limit",
            "companion" to "LIMIT",
            "ownReceiver" to "buildList { add(size) }",
            "ownThis" to "buildList { this.add(1) }",
            "anonymous" to "object { fun describe() = toString() }",
            "ownSuper" to "object : Described() { override fun describe() = super.describe() }",
        )
        val read = mapOf(
            "labelled" to "retain(this@LabelledOperation)",
            "member" to "save()",
            "property" to "saved",
            "reference" to "::save",
            "extension" to "saveLater()",
            "memberExtension" to "1.saveWith()",
            "operator" to "!1",
            "receiverFunction" to "handOn()",
            "contextArgument" to "saveInContext()",
            "lambda" to "{ save() }",
            "nested" to "buildList { add(save()) }",
            "template" to "\"\$this\"",
            "superCall" to "super.save()",
            "outerSuper" to "object { val outer = super@OuterSuperOperation.save() }",
        )
        val shared = """
            var kept: Any? = null
            fun retain(value: Any?) { kept = value }
            object Defaults { val limit = listOf(1) }
            open class Described { open fun describe() = "described" }

            context(saving: Saving)
            fun saveInContext() = retain(saving)
            fun Saving.saveLater() = retain(this)
            val handOn: Saving.() -> Unit = { retain(this) }

            interface Saving {
                val saved: Unit get() = retain(this)
                fun save() = retain(this)
                fun Int.saveWith() = retain(this@Saving)
                operator fun Int.not() = retain(this@Saving)
            }
        """.trimIndent()
        val code = (listOf(shared) + (unread + read).map { (name, default) -> samWithDefault(name, default) })
            .joinToString(separator = "\n\n")
        val first = AvoidFirstOrLastOnList(Config.empty).lintWithContext(env, code)
        (reported(code) to first.map { it.entity.ktElement.parent.text }) shouldBe
            (read.keys.map { "$it[0]" } to read.keys.map { "$it.first()" })
    }

    // A SAM interface that inherits the default, a helper that leaves the argument out, and reads of a new list that
    // the helper's callback changes.
    private fun samWithDefault(name: String, default: String): String {
        val type = name.replaceFirstChar(Char::uppercaseChar)
        return """
            interface ${type}Operation : Saving {
                fun run(value: Any? = $default)
                companion object { val LIMIT = listOf(1) }
            }

            fun interface ${type}Action : ${type}Operation {
                override fun run(value: Any?)
            }

            fun run$type(action: ${type}Action) = action.run()

            fun ${name}Reads() {
                val $name: List<Int> = mutableListOf(1).apply { run$type { clear() } }.ifEmpty { listOf(0) }
                println($name[0])
                println($name.first())
            }
        """.trimIndent()
    }

    @Test
    fun `keeps collection warnings when a delegate or an enum entry can defer the operation`() {
        val code = """
            var reset: () -> Unit = {}
            interface Runner {
                fun process(callback: () -> Unit) = callback()
            }
            class DirectRunner : Runner
            class DeferredRunner : Runner {
                override fun process(callback: () -> Unit) { reset = callback }
            }
            class Delegating(runner: Runner) : Runner by runner
            enum class Mode {
                DIRECT,
                DEFERRED {
                    override fun process(callback: () -> Unit) { reset = callback }
                };

                open fun process(callback: () -> Unit) = callback()
                fun always(callback: () -> Unit) = callback()
            }

            fun fromDelegate() {
                val rows: List<Int> = mutableListOf(1).apply { Delegating(DeferredRunner()).process { clear() } }
                val stable: List<Int> = mutableListOf(1).apply { DirectRunner().process { clear() } }
                val checked = rows.ifEmpty { listOf(0) }
                val safe = stable.ifEmpty { listOf(0) }
                reset()
                println(checked[0] + safe[0])
                println(checked.first() + safe.first())
            }

            fun fromEnum(mode: Mode) {
                val rows: List<Int> = mutableListOf(1).apply { mode.process { clear() } }
                val stable: List<Int> = mutableListOf(1).apply { mode.always { clear() } }
                val checked = rows.ifEmpty { listOf(0) }
                val safe = stable.ifEmpty { listOf(0) }
                reset()
                println(checked[0] + safe[0])
                println(checked.first() + safe.first())
            }
        """.trimIndent()
        reported(code) shouldBe listOf("checked[0]", "checked[0]")
        val first = AvoidFirstOrLastOnList(Config.empty).lintWithContext(env, code)
        first.map { it.entity.ktElement.parent.text } shouldBe listOf("checked.first()", "checked.first()")
    }

    @Test
    fun `trusts a synchronous callback on a known enum entry for collection access`() {
        val code = """
            var reset: () -> Unit = {}
            enum class Mode {
                DIRECT,
                DEFERRED {
                    override fun process(callback: () -> Unit) { reset = callback }
                };

                open fun process(callback: () -> Unit) = callback()
            }

            fun fromKnownEntry() {
                val stable: List<Int> = mutableListOf(1).apply { Mode.DIRECT.process { clear() } }
                val safe = stable.ifEmpty { listOf(0) }
                reset()
                println(safe[0])
                println(safe.first())
            }
        """.trimIndent()
        val first = AvoidFirstOrLastOnList(Config.empty).lintWithContext(env, code)
        (reported(code) to first.map { it.entity.ktElement.parent.text }) shouldBe
            (emptyList<String>() to emptyList<String>())
    }

    @Test
    fun `reports both kinds of unsafe access when omitted defaults can save a callback`() {
        val code = """
            var reset: () -> Unit = {}
            fun save(action: () -> Unit) { reset = action }

            enum class Mode {
                DIRECT,
                DEFERRED {
                    override fun process(callback: () -> Unit, before: Unit) = save(callback)
                };

                open fun process(callback: () -> Unit, before: Unit = save(callback)) = callback()
                fun benign(callback: () -> Unit, before: Unit = Unit) = callback()
                fun withFlags(callback: () -> Unit, vararg flags: Int = run {
                    save(callback)
                    intArrayOf()
                }) = callback()
            }

            interface Runner {
                fun process(original: () -> Unit, retained: () -> Unit = original)
                fun benign(original: () -> Unit, before: Unit = Unit, vararg flags: Int)
            }

            @Suppress("PARAMETER_NAME_CHANGED_ON_OVERRIDE")
            class DirectRunner : Runner {
                override fun process(action: () -> Unit, retained: () -> Unit) {
                    save(retained)
                    action()
                }
                override fun benign(action: () -> Unit, before: Unit, vararg flags: Int) = action()
            }

            fun fromEnum() {
                val checked: List<Int> = mutableListOf(1, 2).apply {
                    Mode.DIRECT.process(callback = { removeAt(0) })
                }.ifEmpty { listOf(0) }
                val explicit: List<Int> = mutableListOf(1).apply {
                    Mode.DIRECT.process(before = Unit, callback = { clear() })
                }.ifEmpty { listOf(0) }
                val benign: List<Int> = mutableListOf(1).apply {
                    Mode.DIRECT.benign(callback = { clear() })
                }.ifEmpty { listOf(0) }
                reset()
                println(checked[0] + explicit[0] + benign[0])
                println(checked.first() + explicit.first() + benign.first())
            }

            fun fromInheritedDefault(runner: DirectRunner) {
                val inherited: List<Int> = mutableListOf(1, 2).apply {
                    runner.process(action = { removeAt(0) })
                }.ifEmpty { listOf(0) }
                val benign: List<Int> = mutableListOf(1).apply {
                    runner.benign(action = { clear() })
                }.ifEmpty { listOf(0) }
                reset()
                println(inherited[0] + benign[0])
                println(inherited.first() + benign.first())
            }

            fun fromVarargDefault() {
                val flagged: List<Int> = mutableListOf(1, 2).apply {
                    Mode.DIRECT.withFlags(callback = { removeAt(0) })
                }.ifEmpty { listOf(0) }
                reset()
                println(flagged[0] + flagged.first())
            }
        """.trimIndent()
        reported(code) shouldBe listOf("checked[0]", "inherited[0]", "flagged[0]")
        val first = AvoidFirstOrLastOnList(Config.empty).lintWithContext(env, code)
        first.map { it.entity.ktElement.parent.text } shouldBe
            listOf("checked.first()", "inherited.first()", "flagged.first()")
    }

    @Test
    fun `trusts a new list when an omitted default only calls the callback`() {
        val code = """
            var reset: () -> Unit = {}
            fun save(action: () -> Unit) { reset = action }

            fun twice(callback: () -> Unit, before: Unit = callback()) = callback()
            fun viaInvoke(callback: () -> Unit, before: Unit = (callback).invoke()) = callback()
            fun described(callback: () -> Unit, label: String = callback().toString()) = callback()

            fun use() {
                val called: List<Int> = mutableListOf(1).apply {
                    twice(callback = { add(2) })
                }.ifEmpty { listOf(0) }
                val invoked: List<Int> = mutableListOf(1).apply {
                    viaInvoke(callback = { add(2) })
                }.ifEmpty { listOf(0) }
                val labelled: List<Int> = mutableListOf(1).apply {
                    described(callback = { add(2) })
                }.ifEmpty { listOf(0) }
                val saved: List<Int> = mutableListOf(1, 2).apply {
                    save { removeAt(0) }
                }.ifEmpty { listOf(0) }
                reset()
                println(called[0] + invoked[0] + labelled[0] + saved[0])
                println(called.first() + invoked.first() + labelled.first() + saved.first())
            }
        """.trimIndent()
        reported(code) shouldBe listOf("saved[0]")
        val first = AvoidFirstOrLastOnList(Config.empty).lintWithContext(env, code)
        first.map { it.entity.ktElement.parent.text } shouldBe listOf("saved.first()")
    }

    @Test
    fun `distinguishes eager local initializers from deferred calls in an omitted default`() {
        val code = """
            var reset: () -> Unit = {}
            fun save(action: () -> Unit) { reset = action }

            fun inWhen(callback: () -> Int, count: Int = when (val result = callback()) {
                0 -> 1
                else -> result
            }) = callback()

            fun inTry(callback: () -> Int, count: Int = try {
                val result = callback()
                result
            } catch (_: IllegalStateException) {
                0
            }) = callback()

            fun viaLambda(callback: () -> Unit, deferred: () -> Unit = {
                val result = callback()
                result
            }) {
                save(deferred)
                callback()
            }

            fun interface Reset { fun run() }
            fun viaObject(callback: () -> Unit, deferred: Reset = object : Reset {
                override fun run() {
                    val result = callback()
                    return result
                }
            }) {
                save(deferred::run)
                callback()
            }

            fun eager() {
                val subject: List<Int> = mutableListOf(1).apply {
                    inWhen(callback = {
                        add(2)
                        size
                    })
                }.ifEmpty { listOf(0) }
                val initialized: List<Int> = mutableListOf(1).apply {
                    inTry(callback = {
                        add(2)
                        size
                    })
                }.ifEmpty { listOf(0) }
                println(subject[0] + initialized[0])
                println(subject.first() + initialized.first())
            }

            fun deferred() {
                val lambda: List<Int> = mutableListOf(1, 2).apply {
                    viaLambda(callback = { removeAt(0) })
                }.ifEmpty { listOf(0) }
                reset()
                println(lambda[0])
                println(lambda.first())

                val member: List<Int> = mutableListOf(1, 2).apply {
                    viaObject(callback = { removeAt(0) })
                }.ifEmpty { listOf(0) }
                reset()
                println(member[0])
                println(member.first())
            }
        """.trimIndent()
        val first = AvoidFirstOrLastOnList(Config.empty).lintWithContext(env, code)
        (reported(code) to first.map { it.entity.ktElement.parent.text }) shouldBe
            (listOf("lambda[0]", "member[0]") to listOf("lambda.first()", "member.first()"))
    }

    @Test
    fun `reports both kinds of unsafe access when an omitted default can run the callback later`() {
        val code = """
            var reset: () -> Unit = {}
            fun save(action: () -> Unit) { reset = action }

            fun twice(callback: () -> Unit, before: Unit = callback()) = callback()
            fun later(callback: () -> Unit, wrapped: () -> Unit = { callback() }) {
                save(wrapped)
                callback()
            }
            fun anonymous(callback: () -> Unit, wrapped: () -> Unit = fun() { callback() }) {
                save(wrapped)
                callback()
            }
            fun aliased(callback: () -> Unit, same: () -> Unit = callback) {
                save(same)
                callback()
            }
            fun forwarded(callback: () -> Unit, kept: Unit = callback.let(::save)) = callback()
            fun both(callback: () -> Unit, kept: Unit = save(callback), before: Unit = callback()) = callback()

            fun use() {
                val called: List<Int> = mutableListOf(1).apply {
                    twice(callback = { add(2) })
                }.ifEmpty { listOf(0) }
                val wrapped: List<Int> = mutableListOf(1, 2).apply {
                    later(callback = { removeAt(0) })
                }.ifEmpty { listOf(0) }
                val unnamed: List<Int> = mutableListOf(1, 2).apply {
                    anonymous(callback = { removeAt(0) })
                }.ifEmpty { listOf(0) }
                val same: List<Int> = mutableListOf(1, 2).apply {
                    aliased(callback = { removeAt(0) })
                }.ifEmpty { listOf(0) }
                val passed: List<Int> = mutableListOf(1, 2).apply {
                    forwarded(callback = { removeAt(0) })
                }.ifEmpty { listOf(0) }
                val mixed: List<Int> = mutableListOf(1, 2, 3).apply {
                    both(callback = { removeAt(0) })
                }.ifEmpty { listOf(0) }
                reset()
                println(called[0] + wrapped[0] + unnamed[0] + same[0] + passed[0] + mixed[0])
                println(called.first() + wrapped.first() + unnamed.first())
                println(same.first() + passed.first() + mixed.first())
            }
        """.trimIndent()
        reported(code) shouldBe listOf("wrapped[0]", "unnamed[0]", "same[0]", "passed[0]", "mixed[0]")
        val first = AvoidFirstOrLastOnList(Config.empty).lintWithContext(env, code)
        first.map { it.entity.ktElement.parent.text } shouldBe
            listOf("wrapped.first()", "unnamed.first()", "same.first()", "passed.first()", "mixed.first()")
    }

    @Test
    fun `trusts a new list when a compiled default comes before the callback`() {
        val code = """
            import kotlinx.coroutines.DisposableHandle
            import kotlinx.coroutines.InternalCoroutinesApi
            import kotlinx.coroutines.Job

            var reset: () -> Unit = {}
            fun save(action: () -> Unit) { reset = action }
            fun saving(callback: () -> Unit, before: Unit = save(callback)) = callback()

            @OptIn(InternalCoroutinesApi::class)
            abstract class DirectJob : Job {
                final override fun invokeOnCompletion(
                    onCancelling: Boolean,
                    invokeImmediately: Boolean,
                    handler: (Throwable?) -> Unit,
                ): DisposableHandle {
                    handler(null)
                    return DisposableHandle { }
                }
            }

            @OptIn(InternalCoroutinesApi::class)
            fun use(job: DirectJob) {
                val earlier: List<Int> = mutableListOf(1).apply {
                    job.invokeOnCompletion(onCancelling = true) { add(2) }
                }.ifEmpty { listOf(0) }
                val saved: List<Int> = mutableListOf(1, 2).apply {
                    saving(callback = { removeAt(0) })
                }.ifEmpty { listOf(0) }
                reset()
                println(earlier[0] + saved[0])
                println(earlier.first() + saved.first())
            }
        """.trimIndent()
        reported(code) shouldBe listOf("saved[0]")
        val first = AvoidFirstOrLastOnList(Config.empty).lintWithContext(env, code)
        first.map { it.entity.ktElement.parent.text } shouldBe listOf("saved.first()")
    }

    @Test
    fun `reads a default that a sibling supertype declares`() {
        val code = """
            var reset: () -> Unit = {}
            fun save(action: () -> Unit) { reset = action }

            interface Labelled {
                fun process(callback: () -> Unit, label: String = "none")
                fun saving(callback: () -> Unit, before: Unit = save(callback))
                fun flagged(callback: () -> Unit, vararg flags: Int = run {
                    save(callback)
                    intArrayOf()
                })
            }

            open class Direct {
                fun process(callback: () -> Unit, label: String) = callback()
                fun saving(callback: () -> Unit, before: Unit) = callback()
                fun flagged(callback: () -> Unit, vararg flags: Int) = callback()
            }

            class Both : Direct(), Labelled

            fun use(both: Both) {
                val labelled: List<Int> = mutableListOf(1).apply {
                    both.process(callback = { add(2) })
                }.ifEmpty { listOf(0) }
                val saved: List<Int> = mutableListOf(1, 2).apply {
                    both.saving(callback = { removeAt(0) })
                }.ifEmpty { listOf(0) }
                val flagged: List<Int> = mutableListOf(1, 2).apply {
                    both.flagged(callback = { removeAt(0) })
                }.ifEmpty { listOf(0) }
                reset()
                println(labelled[0] + saved[0] + flagged[0])
                println(labelled.first() + saved.first() + flagged.first())
            }
        """.trimIndent()
        reported(code) shouldBe listOf("saved[0]", "flagged[0]")
        val first = AvoidFirstOrLastOnList(Config.empty).lintWithContext(env, code)
        first.map { it.entity.ktElement.parent.text } shouldBe listOf("saved.first()", "flagged.first()")
    }

    @Test
    fun `exempts regex groupValues destructuring and componentN when the constant pattern has that group`() {
        val code = """
        private val PAIR = Regex("(\\d+)-(\\d+)")
        fun parse(text: String, dynamic: Regex) {
            val match = PAIR.find(text) ?: return
            val (full, first, second) = match.groupValues
            val (_, a, b, missing) = match.groupValues
            println(match.groupValues.component1() + match.groupValues.component3() + match.groupValues.component4())
            val dyn = dynamic.find(text) ?: return
            val (dynFull) = dyn.groupValues
            val (_, dynFirst) = dyn.groupValues
            println(full + first + second + a + b + missing + dynFull + dynFirst)
        }
        """
        val findings = NoUncheckedIndexing(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "val (_, a, b, missing) = match.groupValues",
            "component4()",
            "val (_, dynFirst) = dyn.groupValues",
        )
    }
}
