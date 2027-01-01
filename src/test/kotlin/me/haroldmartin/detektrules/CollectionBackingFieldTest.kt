package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.test.TestConfig
import dev.detekt.test.junit.KotlinCoreEnvironmentTest
import dev.detekt.test.lintWithContext
import dev.detekt.test.utils.KotlinAnalysisApiEngine
import dev.detekt.test.utils.KotlinEnvironmentContainer
import io.kotest.matchers.shouldBe
import org.jetbrains.kotlin.config.LanguageVersionSettingsImpl
import org.jetbrains.kotlin.psi.KtProperty
import org.junit.jupiter.api.Test

@KotlinCoreEnvironmentTest
internal class CollectionBackingFieldTest(private val env: KotlinEnvironmentContainer) {
    @Test
    fun `explicit field uses only its own type reference`() {
        val code = """
            val inferred: List<Int>
                field = mutableListOf(1)
            val typed: List<Int>
                field: MutableList<Int> = mutableListOf(2)
        """.trimIndent()
        KotlinAnalysisApiEngine().use { engine ->
            val file = engine.compile(
                code, emptyList(), env.javaSourceRoots, env.jvmClasspathRoots, false, LanguageVersionSettingsImpl.DEFAULT,
            )
            analyzeWithSession(file) {
                val flow = CollectionValueFlow(this)
                val properties = file.declarations.filterIsInstance<KtProperty>()
                properties.map { flow.backingFieldTypeReference(it)?.text } shouldBe listOf(null, "MutableList<Int>")
            }
        }
    }

    @Test
    fun `explicit field covers a use through its initializer or written type`() {
        val code = """
            class Holder {
                val inferred: List<Int>
                    field = mutableListOf(1)
                val typed: List<Int>
                    field: MutableList<Int> = @Suppress("AvoidMutableCollections") mutableListOf(2)
                val hidden: List<Int>
                    field = @Suppress("AvoidMutableCollections") mutableListOf(3)
                @Suppress("AvoidMutableCollections")
                val accepted: List<Int>
                    field = mutableListOf(4)
                val exposed: MutableList<Int> = mutableListOf(5)
                val first = inferred.also { it.add(1) }.size
                val second = typed.also { it.add(2) }.size
                val third = hidden.also { it.add(3) }.also { it.clear() }.size
                val annotated: List<Int>
                    field: @Suppress("AvoidMutableCollections") MutableList<Int> = mutableListOf(6)
                val fourth = annotated.also { it.add(6) }.size
                val fifth = accepted.also { it.add(4) }.size
                fun use() {
                    inferred.also { it.clear() }
                    typed.also { it.clear() }
                    accepted.also { it.clear() }
                }
            }
        """.trimIndent()
        sites(code) shouldBe listOf(
            3 to "mutableListOf(1)",
            5 to "MutableList<Int>",
            11 to "MutableList<Int>",
            14 to "also { it.add(3) }",
        )
        sites(code, TestConfig("allowPrivate" to true, "allowLocal" to true)) shouldBe listOf(
            11 to "MutableList<Int>",
            12 to "also { it.add(1) }",
            13 to "also { it.add(2) }",
            14 to "also { it.add(3) }",
        )
    }

    @Test
    fun `getter type covers aliases and forwarded views but each alias is still checked`() {
        val code = """
            private var flag = false
            private var items = mutableListOf(1)
                get(): MutableList<Int> {
                    val a = field
                    val b = if (flag) a else mutableListOf(2)
                    field.also { it.clear() }.size
                    return b
                }
            private var forwarded = mutableListOf(3)
                get(): MutableList<Int> = field.let { val x = it; x }
            private var view = mutableListOf(4)
                get(): MutableList<Int> = with(field) { val x = this; x.subList(0, 0) }
        """.trimIndent()
        sites(code) shouldBe listOf(
            3 to "MutableList<Int>",
            4 to "field",
            5 to "if (flag) a else mutableListOf(2)",
            10 to "MutableList<Int>",
            10 to "it",
            12 to "MutableList<Int>",
            12 to "this",
        )
    }

    @Test
    fun `only reachable fold and reduce results can supply the backing field`() {
        val code = """
            private val other = mutableListOf(0)
            private var seed = mutableListOf(1)
                get(): MutableList<Int> = emptyList<Int>().fold(field) { _, _ -> other }
            private var skipped = mutableListOf(2)
                get(): MutableList<Int> = emptyList<Int>().fold(other) { _, _ -> field }
            private var replaced = mutableListOf(3)
                get(): MutableList<Int> = listOf(1).fold(field) { _, _ -> other }
            private var carried = mutableListOf(4)
                get(): MutableList<Int> = listOf(1).fold(field) { acc, _ -> val alias = acc; alias }
            private var sole = mutableListOf(5)
                get(): MutableList<Int> = listOf(field).reduce { _, _ -> other }
            private var unused = mutableListOf(6)
                get(): MutableList<Int> = listOf(other).reduce { _, _ -> field }
            private var empty = mutableListOf(7)
                get(): MutableList<Int> =
                    emptyList<MutableList<Int>>().reduceOrNull { _, _ -> field } ?: other
        """.trimIndent()
        sites(code) shouldBe listOf(
            1 to "mutableListOf(0)",
            3 to "MutableList<Int>",
            4 to "mutableListOf(2)",
            5 to "MutableList<Int>",
            6 to "mutableListOf(3)",
            7 to "MutableList<Int>",
            9 to "MutableList<Int>",
            9 to "acc",
            11 to "MutableList<Int>",
            12 to "mutableListOf(6)",
            13 to "MutableList<Int>",
            14 to "mutableListOf(7)",
            15 to "MutableList<Int>",
            16 to "MutableList<Int>",
        )
    }

    @Test
    fun `reductions distinguish the initial accumulator from elements in both directions`() {
        val code = """
            private var flag = false
            private val other = mutableListOf(0)
            private var left = mutableListOf(1)
                get(): MutableList<Int> = listOf(other, field).reduce { acc, _ -> acc }
            private var leftElement = mutableListOf(2)
                get(): MutableList<Int> = listOf(field, other).reduce { _, item -> item }
            private var right = mutableListOf(3)
                get(): MutableList<Int> = listOf(field, other).reduceRight { _, acc -> acc }
            private var rightElement = mutableListOf(4)
                get(): MutableList<Int> = listOf(other, field).reduceRight { item, _ -> item }
            private var initial = mutableListOf(5)
                get(): MutableList<Int> = listOf(other, field).reduceRightIndexed { _, _, acc -> acc }
            private var item = mutableListOf(6)
                get(): MutableList<Int> = listOf(other, field).reduceIndexed { _, _, value -> value }
            private var feedback = mutableListOf(7)
                get(): MutableList<Int> = listOf(other, field, other).reduce { acc, x -> if (flag) x else acc }
            private var middle = mutableListOf(8)
                get(): MutableList<Int> = listOf(other, field, other).reduce { _, x -> x }
            private var lastRight = mutableListOf(9)
                get(): MutableList<Int> = listOf(field, other, other).reduceRight { x, _ -> x }
            private var carriedRight = mutableListOf(10)
                get(): MutableList<Int> = listOf(other, field, other).reduceRight { x, acc ->
                    val alias = x
                    if (flag) acc else alias
                }
        """.trimIndent()
        sites(code) shouldBe listOf(
            2 to "mutableListOf(0)",
            3 to "mutableListOf(1)",
            4 to "MutableList<Int>",
            5 to "mutableListOf(2)",
            6 to "MutableList<Int>",
            7 to "mutableListOf(3)",
            8 to "MutableList<Int>",
            9 to "mutableListOf(4)",
            10 to "MutableList<Int>",
            12 to "MutableList<Int>",
            14 to "MutableList<Int>",
            16 to "MutableList<Int>",
            17 to "mutableListOf(8)",
            18 to "MutableList<Int>",
            20 to "MutableList<Int>",
            22 to "MutableList<Int>",
            23 to "x",
        )
    }

    @Test
    fun `non-local getter returns can read earlier callback inputs`() {
        val code = """
            private val other = mutableListOf(0)
            private var folded = mutableListOf(1)
                get(): MutableList<Int> {
                    listOf(1, 2).fold(other) { acc, i ->
                        if (i == 2) return acc
                        field
                    }
                    return other
                }
            private var reduced = mutableListOf(2)
                get(): MutableList<Int> {
                    listOf(other, field, other).reduceIndexed { i, _, item ->
                        if (i == 1) return item
                        other
                    }
                    return other
                }
            private var ignored = mutableListOf(3)
                get(): MutableList<Int> {
                    return listOf(other, field, other).reduceIndexed { i, _, item ->
                        if (i == 1) return other
                        item
                    }
                }
        """.trimIndent()
        sites(code) shouldBe listOf(
            1 to "mutableListOf(0)",
            3 to "MutableList<Int>",
            11 to "MutableList<Int>",
            18 to "mutableListOf(3)",
            19 to "MutableList<Int>",
        )
    }

    @Test
    fun `a callback that is not a lambda hides only its own result`() {
        val code = """
            private fun <T> fallback(): T = TODO()
            private fun <T> recover(error: Throwable): T = TODO()
            private fun <T> step(acc: T, item: Int): T = acc
            private fun <T> pick(acc: T, item: T): T = acc
            private fun <T> same(value: T): T = value
            private var shared = mutableListOf(1)
                get(): MutableList<Int> = field.ifEmpty(::fallback)
            private var sibling = mutableListOf(2)
                get(): MutableList<Int> = runCatching { 1 }.fold({ field }, ::recover)
            private var seeded = mutableListOf(3)
                get(): MutableList<Int> = emptyList<Int>().fold(field, ::step)
            private var sole = mutableListOf(4)
                get(): MutableList<Int> = listOf(field).reduce(::pick)
            private var stepped = mutableListOf(5)
                get(): MutableList<Int> = listOf(1).fold(field, ::step)
            private var passed = mutableListOf(6)
                get(): MutableList<Int> = field.let(::same)
        """.trimIndent()
        sites(code) shouldBe listOf(
            7 to "MutableList<Int>",
            9 to "MutableList<Int>",
            11 to "MutableList<Int>",
            13 to "MutableList<Int>",
            14 to "mutableListOf(5)",
            15 to "MutableList<Int>",
            16 to "mutableListOf(6)",
            17 to "MutableList<Int>",
        )
    }

    @Test
    fun `nonempty set, primitive array, spread, and text folds cannot skip their callback`() {
        val code = """
            private val other = mutableListOf(0)
            private val extra = arrayOf(1)
            private val dynamicText = ""
            private fun <T> replace(acc: T, item: T): T = item
            private fun <T> step(acc: T, item: Int): T = acc
            private fun <T> stepChar(acc: T, item: Char): T = acc
            private fun <T> pick(acc: T, item: T): T = acc
            private var setSingle = mutableListOf(1)
                get(): MutableList<Int> = setOf(other).fold(field, ::replace)
            private var setDup = mutableListOf(2)
                get(): MutableList<Int> = setOf(other, other).fold(field, ::replace)
            private var mutableSet = mutableListOf(3)
                get(): MutableList<Int> = mutableSetOf(1).fold(field, ::step)
            private var intArray = mutableListOf(4)
                get(): MutableList<Int> = intArrayOf(1).fold(field, ::step)
            private var arrayList = mutableListOf(5)
                get(): MutableList<Int> = arrayListOf(1).fold(field, ::step)
            private var textLiteral = mutableListOf(6)
                get(): MutableList<Int> = "x".fold(field, ::stepChar)
            private var textInterpolated = mutableListOf(7)
                get(): MutableList<Int> = "a${'$'}dynamicText".fold(field, ::stepChar)
            private var mixedSpread = mutableListOf(8)
                get(): MutableList<Int> = listOf(1, *extra).fold(field, ::step)
            private var setReduceSingle = mutableListOf(9)
                get(): MutableList<Int> = setOf(field).reduce(::pick)
            private var setReduceMulti = mutableListOf(10)
                get(): MutableList<Int> = setOf(field, other).reduce(::pick)
            private var emptySetLambda = mutableListOf(11)
                get(): MutableList<Int> = emptySet<Int>().fold(other) { _, _ -> field }
            private var emptyTextLambda = mutableListOf(12)
                get(): MutableList<Int> = "".fold(other) { _, _ -> field }
            private var emptyTextOpaque = mutableListOf(13)
                get(): MutableList<Int> = "".fold(field, ::stepChar)
            private var dynamicTextOpaque = mutableListOf(14)
                get(): MutableList<Int> = "${'$'}dynamicText".fold(field, ::stepChar)
            private var spreadOnly = mutableListOf(15)
                get(): MutableList<Int> = listOf(*extra).fold(field, ::step)
            private var namedVararg = mutableListOf(16)
                get(): MutableList<Int> = listOf(elements = emptyArray<Int>()).fold(field, ::step)
            private var namedSingle = mutableListOf(17)
                get(): MutableList<Int> = listOf(element = 1).fold(field, ::step)
            private var sortedComparator = mutableListOf(18)
                get(): MutableList<Int> = sortedSetOf(compareBy<Int> { it }).fold(field, ::step)
        """.trimIndent()
        sites(code) shouldBe listOf(
            1 to "mutableListOf(0)",
            8 to "mutableListOf(1)",
            9 to "MutableList<Int>",
            10 to "mutableListOf(2)",
            11 to "MutableList<Int>",
            12 to "mutableListOf(3)",
            13 to "MutableList<Int>",
            13 to "mutableSetOf(1)",
            14 to "mutableListOf(4)",
            15 to "MutableList<Int>",
            16 to "mutableListOf(5)",
            17 to "MutableList<Int>",
            17 to "arrayListOf(1)",
            18 to "mutableListOf(6)",
            19 to "MutableList<Int>",
            20 to "mutableListOf(7)",
            21 to "MutableList<Int>",
            22 to "mutableListOf(8)",
            23 to "MutableList<Int>",
            25 to "MutableList<Int>",
            26 to "mutableListOf(10)",
            27 to "MutableList<Int>",
            28 to "mutableListOf(11)",
            29 to "MutableList<Int>",
            30 to "mutableListOf(12)",
            31 to "MutableList<Int>",
            33 to "MutableList<Int>",
            35 to "MutableList<Int>",
            37 to "MutableList<Int>",
            39 to "MutableList<Int>",
            40 to "mutableListOf(17)",
            41 to "MutableList<Int>",
            43 to "MutableList<Int>",
            43 to "sortedSetOf(compareBy<Int> { it })",
        )
    }

    @Test
    fun `opaque callbacks and throwing anonymous functions trace only reachable paths`() {
        val code = """
            private val other = mutableListOf(0)
            private val dynamicList: List<Int> = emptyList()
            private fun <T> fallback(): T = TODO()
            private fun <T> onSuccess(value: Int): T = TODO()
            private fun <T> step(acc: T, item: Int): T = acc
            private fun <T> pick(acc: T, item: T): T = acc
            private val fallbackVal: () -> MutableList<Int> = ::fallback
            private var dynamicFold = mutableListOf(1)
                get(): MutableList<Int> = dynamicList.fold(field, ::step)
            private var multiReduce = mutableListOf(2)
                get(): MutableList<Int> = listOf(field, other).reduce(::pick)
            private var functionVar = mutableListOf(3)
                get(): MutableList<Int> = field.ifEmpty(fallbackVal)
            private var secondSibling = mutableListOf(4)
                get(): MutableList<Int> = runCatching { 1 }.fold(::onSuccess, { field })
            private var implicitIfEmpty = mutableListOf(5)
                get(): MutableList<Int> = with(field) { ifEmpty(::fallback) }
            private var throwingEmptyFold = mutableListOf(6)
                get(): MutableList<Int> =
                    emptyList<Int>().fold(field, fun(_: MutableList<Int>, _: Int): MutableList<Int> { error("unused") })
            private var throwingSoleReduce = mutableListOf(7)
                get(): MutableList<Int> =
                    listOf(field).reduce(fun(_: MutableList<Int>, _: MutableList<Int>): MutableList<Int> { error("unused") })
            private var throwingNonEmptyFold = mutableListOf(8)
                get(): MutableList<Int> =
                    listOf(1).fold(field, fun(_: MutableList<Int>, _: Int): MutableList<Int> { error("unused") })
        """.trimIndent()
        sites(code) shouldBe listOf(
            1 to "mutableListOf(0)",
            7 to "MutableList<Int>",
            9 to "MutableList<Int>",
            10 to "mutableListOf(2)",
            11 to "MutableList<Int>",
            13 to "MutableList<Int>",
            15 to "MutableList<Int>",
            17 to "MutableList<Int>",
            19 to "MutableList<Int>",
            20 to "MutableList<Int>",
            20 to "MutableList<Int>",
            22 to "MutableList<Int>",
            23 to "MutableList<Int>",
            23 to "MutableList<Int>",
            23 to "MutableList<Int>",
            24 to "mutableListOf(8)",
            25 to "MutableList<Int>",
            26 to "MutableList<Int>",
            26 to "MutableList<Int>",
        )
    }

    @Test
    fun `copies, opaque helpers and mutable aliases do not cover the backing field`() {
        val code = """
            private fun <T> opaque(x: T): T = x
            private var copied = mutableListOf(1)
                get(): MutableList<Int> = field.let { it.toMutableList() }
            private var unknown = mutableListOf(2)
                get(): MutableList<Int> = opaque(field)
            private var reassigned = mutableListOf(3)
                get(): MutableList<Int> {
                    var x = field
                    x = mutableListOf(4)
                    return x
                }
        """.trimIndent()
        sites(code) shouldBe listOf(
            2 to "mutableListOf(1)",
            3 to "MutableList<Int>",
            4 to "mutableListOf(2)",
            5 to "MutableList<Int>",
            6 to "mutableListOf(3)",
            7 to "MutableList<Int>",
            8 to "field",
            9 to "mutableListOf(4)",
        )
    }

    @Test
    fun `shared local aliases terminate and a recursive getter cannot cover itself`() {
        val aliases = (1..40).joinToString("\n") { i ->
            "val a$i = if (flag) a${i - 1} else a${i - 1}"
        }
        val code = """
            private var flag = false
            private var chain = mutableListOf(1)
                get(): MutableList<Int> {
                    val a0 = field
                    $aliases
                    return a40
                }
            private var recursive = mutableListOf(2)
                get(): MutableList<Int> {
                    field.also { it.clear() }.size
                    val alias = recursive
                    return alias
                }
        """.trimIndent()
        val findings = sites(code).map { it.second }
        findings shouldBe listOf("MutableList<Int>", "field") +
            (0 until 40).map { "if (flag) a$it else a$it" } +
            listOf("mutableListOf(2)", "MutableList<Int>", "also { it.clear() }", "recursive")
    }

    private fun sites(code: String, config: Config = Config.empty) =
        AvoidMutableCollections(config).lintWithContext(env, code)
            .map { it.entity.location.source.line to it.entity.ktElement.text }
}
