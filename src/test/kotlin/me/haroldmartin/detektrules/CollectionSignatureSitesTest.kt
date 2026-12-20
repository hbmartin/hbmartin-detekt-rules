package me.haroldmartin.detektrules

import dev.detekt.test.TestConfig
import dev.detekt.test.junit.KotlinCoreEnvironmentTest
import dev.detekt.test.lintWithContext
import dev.detekt.test.utils.KotlinEnvironmentContainer
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

@KotlinCoreEnvironmentTest
internal class CollectionSignatureSitesTest(private val env: KotlinEnvironmentContainer) {
    // Assert the token at the finding location. Entity.atName keeps the whole declaration as its PSI.
    private fun sites(source: String, allowLocal: Boolean, vararg other: String): List<String> {
        val code = source.trimIndent()
        val lines = code.lines()
        val rule = AvoidMutableCollections(TestConfig("allowPrivateAndLocal" to allowLocal))
        return rule.lintWithContext(env, code, *other).map { finding ->
            val location = finding.entity.location.source
            val token = lines[location.line - 1].drop(location.column - 1).takeWhile { it.isLetterOrDigit() || it == '_' }
            "${location.line}:${token.ifEmpty { "lambda" }}"
        }.sorted()
    }

    @Test
    fun `only reported property sites displace the inferred name`() {
        val code = """
            val groups = listOf(mutableListOf(1))
            val explicit = listOf<MutableList<Int>>()
            val handler = run<(MutableList<Int>) -> Unit> { { it.clear() } }
            val boxes = listOf(@Suppress("AvoidMutableCollections") mutableListOf(1))
            @Suppress("AvoidMutableCollections") val accepted = listOf(mutableListOf(1))
            fun f() = listOf(mutableListOf(2))
            fun nested() = listOf(@Suppress("AvoidMutableCollections") { xs: MutableList<Int> -> xs.size })
        """
        val common = listOf("1:mutableListOf", "2:MutableList", "3:MutableList", "4:boxes")
        sites(code, false) shouldBe common + listOf("6:mutableListOf", "7:nested")
        sites(code, true) shouldBe common + listOf("6:f", "7:nested")
    }

    @Test
    fun `preserves nested suffixes and maps both receiver and value arguments`() {
        val code = """
            fun <T> T.pack(): List<T> = listOf(this)
            val mapped = mapOf("k" to listOf(mutableListOf(1)))
            val transformed = listOf(1).map { it to mutableListOf(it) }
            val packed = mutableListOf(2).pack()
            val infix = mutableListOf(3) to 1
            val dotted = mutableListOf(4).to(1)
            val composed = Pair(mutableListOf(5), 1)
            val forwarded = with(listOf(mutableListOf(6))) { this }
            fun callback() = with({ xs: MutableList<Int> -> xs.size }) { this }
        """
        val expected = (2..8).map { "$it:mutableListOf" } + "9:MutableList"
        sites(code, false) shouldBe expected
        sites(code, true) shouldBe expected.map { if (it.startsWith("3:")) "3:transformed" else it }
    }

    @Test
    fun `credits a seed or singleton when the callback can be skipped`() {
        val code = """
            val folded = emptyList<Int>().fold(listOf(mutableListOf(2))) { acc, _ -> acc }
            val reduced = listOf(listOf(mutableListOf(3))).reduce { acc, _ -> acc }
            val foldedHidden = emptyList<Int>().fold(listOf(@Suppress("AvoidMutableCollections") mutableListOf(2))) { a, _ -> a }
        """
        for (local in listOf(true, false)) {
            sites(code, local) shouldBe listOf("1:mutableListOf", "2:mutableListOf", "3:foldedHidden")
        }
    }

    @Test
    fun `callback outputs need a visible result site independently of their inputs`() {
        val code = """
            class Box<T>(val value: T)
            private val box = Box(mutableListOf(1))
            fun byRef() = { box.value }
            fun nested() = listOf({ box.value })
            fun mapped() = listOf(box).map { it.value }
            fun nestedFactory() = { listOf(mutableListOf(2)) }
            fun accepted(@Suppress("AvoidMutableCollections") xs: MutableList<Int>) = listOf(xs)
            fun shared(xs: MutableList<Int>) = listOf(xs)
        """
        val common = listOf("3:lambda", "4:nested", "5:mapped")
        val inputs = listOf("7:accepted", "8:MutableList", "8:shared")
        sites(code, false) shouldBe listOf("2:mutableListOf") + common + "6:mutableListOf" + inputs
        sites(code, true) shouldBe common + "6:nestedFactory" + inputs
    }

    @Test
    fun `implicit alias and star positions survive direct callback slots`() {
        val code = """
            @Suppress("AvoidMutableCollections") class Bound<A, B : MutableSet<A>>
            typealias Opt<T> = Bound<Int, T>
            @Suppress("AvoidMutableCollections") typealias Handler = (MutableList<Int>) -> Unit
            fun aliased(x: Opt<*>) = x.hashCode()
            fun plain(x: Bound<Int, *>) = x.hashCode()
            fun make() = { h: Handler -> h.hashCode() }
            fun bounded() = { x: Bound<Int, *> -> x.hashCode() }
            fun erased(): Any = { h: Handler -> h.hashCode() }
        """
        val common = listOf("4:Opt", "5:Bound", "6:Handler", "7:Bound")
        sites(code, true) shouldBe common.dropLast(1) + "7:bounded"
        sites(code, false) shouldBe common + "8:Handler"
    }

    @Test
    fun `a private delegate cannot cover a public initializer when local work is allowed`() {
        val code = """
            class Source<T> {
                operator fun getValue(owner: Any?, p: kotlin.reflect.KProperty<*>): T = error("unused")
            }
            private val provider = Source<MutableList<Int>>()
            private val items by provider
            val size = items.also { it.clear() }.size
            val exposed by provider
            val other = exposed.also { it.clear() }.size
        """
        sites(code, true) shouldBe listOf("6:also", "7:exposed")
        sites(code, false) shouldBe listOf("4:MutableList", "5:items", "7:exposed")
    }

    @Test
    fun `spread placeholder and destructuring cannot consume unwritten positions`() {
        val other = """
            fun arrays(): Array<MutableList<Int>> = error("unused")
            fun duo(): Pair<List<MutableList<Int>>, Int> = error("unused")
            class Provider<T>(val value: T)
            fun lib(): Provider<MutableList<Int>> = error("unused")
        """.trimIndent()
        val code = """
            val x = listOf(*arrays())
            fun f() { val first = duo().first }
            fun g() { val (first, _) = duo() }
            fun <T, R> wrap(value: T, other: R): Pair<T, R> = value to other
            val nested = wrap<_, Int>(duo().first, 1)
            val implicit = wrap(duo().first, 1)
            val direct = wrap<_, Int>(lib().value, 1)
        """
        val common = listOf("5:nested", "6:implicit", "7:_")
        sites(code, false, other) shouldBe listOf("1:x", "2:first", "3:first") + common
        sites(code, true, other) shouldBe listOf("1:x") + common
    }

    @Test
    fun `a growing star on incomplete code terminates without hiding later declarations`() {
        val code = """
            class K<A, B : K<List<A>, *>>
            fun use(k: K<Int, *>) = k
            fun positive(items: MutableSet<Int>) = items.size
        """.trimIndent()
        val rule = AvoidMutableCollections(TestConfig("allowPrivateAndLocal" to true))
        rule.lintWithContext(env, code, allowCompilationErrors = true)
            .map { it.entity.ktElement.text } shouldBe listOf("MutableSet<Int>")
    }
}
