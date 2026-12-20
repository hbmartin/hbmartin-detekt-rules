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
        return rule.lintWithContext(env, code, *other)
            .sortedWith(compareBy({ it.entity.location.source.line }, { it.entity.location.source.column }))
            .map { finding ->
                val location = finding.entity.location.source
                val token = lines[location.line - 1].drop(location.column - 1)
                    .takeWhile { it.isLetterOrDigit() || it == '_' }
                "${location.line}:${token.ifEmpty { "lambda" }}"
            }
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
        val inputs = listOf("7:accepted", "8:shared", "8:MutableList")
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
        sites(code, true) shouldBe common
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

    @Test
    fun `expression level type suppressions hide only that site in both modes`() {
        val code = """
            class Box<T>(val value: T)
            private val box = Box(mutableListOf(1))
            val callArg = listOf<@Suppress("AvoidMutableCollections") MutableList<Int>>()
            fun nestedParam() = listOf({ xs: @Suppress("AvoidMutableCollections") MutableList<Int> -> xs.size })
            fun nestedCast(x: Any) = x as List<@Suppress("AvoidMutableCollections") MutableList<Int>>
            fun suppressedCallback() = @Suppress("AvoidMutableCollections") { box.value }
            @Suppress("AvoidMutableCollections") class Bound<A, B : MutableSet<A>>
            typealias Opt<T> = Bound<Int, T>
            fun optCallback() = { x: Opt<*> -> x.hashCode() }
            fun suppressedStar() = { x: @Suppress("AvoidMutableCollections") Bound<Int, *> -> x.hashCode() }
        """
        val common = listOf(
            "3:callArg", "4:nestedParam", "5:nestedCast", "6:suppressedCallback", "9:Opt", "10:suppressedStar",
        )
        sites(code, false) shouldBe listOf("2:mutableListOf") + common
        sites(code, true) shouldBe common
    }

    @Test
    fun `aligns SAM lambdas, widened arguments, widened branches, and nested subtype projections`() {
        val code = """
            class Box<T>(val value: T)
            private val box = Box(mutableListOf(1))
            fun interface Handler<R, P> { fun handle(p: P): R }
            fun <R, P> wrap(h: Handler<R, P>): List<R> = error("unused")
            fun <R, P> keep(h: Handler<R, P>): Handler<R, P> = h
            fun samLeak() = wrap { xs: MutableList<Int> -> box.value }
            fun samKeep() = keep { xs: MutableList<Int> -> xs.size }

            interface Super<out T>
            class Sub<out A, out B>(val a: A, val b: B) : Super<B>
            fun <T> forward(s: Super<T>): List<T> = error("unused")
            fun subLeak() = forward(Sub(mutableListOf(2), box.value))
            fun subOk() = forward(Sub("ok", mutableListOf(3)))

            fun branchLeak(flag: Boolean) = if (flag) {
                { xs: MutableSet<Int> -> box.value }
            } else {
                { a: Int, b: Int -> box.value }
            }

            fun <T> baseList(): () -> List<Super<T>> = { emptyList() }
            fun nestedWiden(flag: Boolean) = if (flag) {
                baseList()
            } else {
                fun(): List<Sub<String, MutableList<Int>>> = emptyList()
            }
        """
        sites(code, false) shouldBe listOf(
            "2:mutableListOf",
            "6:samLeak", "6:MutableList",
            "7:MutableList",
            "12:subLeak", "12:mutableListOf",
            "13:mutableListOf",
            "15:branchLeak", "16:MutableSet",
            "25:MutableList",
        )
        sites(code, true) shouldBe listOf(
            "6:samLeak",
            "7:samKeep",
            "12:subLeak",
            "13:subOk",
            "15:branchLeak",
            "25:MutableList",
        )
    }

    @Test
    fun `credits dispatch receivers, spreads, operators, casts, properties, indexing, and tuples`() {
        val code = """
            class Box<T>(val value: T) { fun wrapped(): List<T> = listOf(value) }
            class Outer<A>(val a: A) { inner class Inner<B>(val b: B) }
            fun <T> requireBox(value: T & Any): List<T> = listOf(value)
            val sub = listOf(mutableListOf(1)).subList(0, 1)
            val iter = listOf(mutableListOf(2)).iterator()
            val member = Box(mutableListOf(3)).wrapped()
            val inner = Outer(mutableListOf(4)).Inner("x")
            val spread = listOf(*arrayOf(mutableListOf(5)))
            val plusOp = listOf(mutableListOf(6)) + listOf(mutableListOf(7))
            val zipOp = listOf(mutableListOf(8)) zip listOf(1)
            val vals = mapOf("k" to mutableListOf(9)).values
            val pairFirst = (listOf(mutableListOf(10)) to 1).first
            val indexed = listOf(listOf(mutableListOf(11)))[0]
            val dnn = requireBox(mutableListOf(12))
            val something: Any = emptyList<Any>()
            val castVal = something as List<MutableList<Int>>
            val refProp = List<MutableList<Int>>::size
            fun destructured() {
                val (xs, _) = listOf(mutableListOf(13)) to 2
                xs.size
            }
        """
        val topLevel = listOf(
            "4:mutableListOf", "5:mutableListOf", "6:mutableListOf", "7:mutableListOf",
            "8:mutableListOf", "9:mutableListOf", "9:mutableListOf", "10:mutableListOf",
            "11:mutableListOf", "12:mutableListOf", "13:mutableListOf", "14:mutableListOf",
            "16:MutableList", "17:MutableList",
        )
        sites(code, false) shouldBe topLevel + "19:mutableListOf"
        sites(code, true) shouldBe topLevel
    }

    @Test
    fun `aligns private callbacks, local anonymous objects, inner classes, variance, and non null bounds`() {
        val code = """
            class Box<T>(val value: T)
            private val box = Box(mutableListOf(1))
            private fun privCallback() = { box.value }
            interface Listener { fun on() }
            val listener = object : Listener {
                override fun on() {}
                val helper = mutableListOf(2)
                val typedHelper: MutableList<Int> = mutableListOf(3)
            }
            open class Outer<A> { inner class Inner<B> }
            class Sub : Outer<@Suppress("AvoidMutableCollections") MutableList<Int>>() {
                fun create(): Inner<String> = Inner()
            }
            class VarianceBox<A, B : List<A>>
            class Contra<A, B : (A) -> Unit>
            fun inProj(x: VarianceBox<in MutableList<Int>, *>) = x.hashCode()
            fun outProj(x: Contra<out MutableList<Int>, *>) = x.hashCode()
            fun invariantStar(x: VarianceBox<MutableList<Int>, *>) = x.hashCode()
            fun <T : MutableList<Int>?> nonNull(x: T & Any) = x.size
        """
        sites(code, false) shouldBe listOf(
            "2:mutableListOf",
            "3:lambda",
            "7:mutableListOf",
            "8:MutableList",
            "12:Inner",
            "16:MutableList",
            "17:MutableList",
            "18:MutableList",
            "19:MutableList", "19:T",
        )
        sites(code, true) shouldBe listOf(
            "12:Inner",
            "16:MutableList",
            "17:MutableList",
            "18:MutableList",
            "19:MutableList", "19:T",
        )
    }

    @Test
    fun `reports indirect delegate property type message and widened multi argument returns`() {
        val code = """
            class Source<T> {
                operator fun getValue(owner: Any?, p: kotlin.reflect.KProperty<*>): T = error("unused")
            }
            private val provider = Source<MutableList<Int>>()
            val exposed by provider
            interface Out<out T>
            class Two<out A, out B> : Out<Pair<A, B>>
            fun <T> outOf(): () -> Out<T> = error("unused")
            fun widenedTwo(flag: Boolean) = if (flag) {
                outOf()
            } else {
                fun(): Two<MutableList<Int>, MutableSet<Long>> = error("unused")
            }
        """.trimIndent()
        val findings = AvoidMutableCollections(TestConfig("allowPrivateAndLocal" to true)).lintWithContext(env, code)
        findings.map { it.entity.location.source.line to it.message } shouldBe listOf(
            5 to "exposed exposes mutable collections at property type (MutableList<Int>)",
            12 to "Mutable collection type MutableList<Int> used in MutableList<Int>",
            12 to "Mutable collection type MutableSet<Long> used in MutableSet<Long>",
        )
    }

    private fun exposures(code: String, allowLocal: Boolean): List<String> =
        AvoidMutableCollections(TestConfig("allowPrivateAndLocal" to allowLocal))
            .lintWithContext(env, code.trimIndent())
            .map { it.message.substringBefore(" (") }
            .filter { " exposes " in it }

    @Test
    fun `callable references credit receiver positions only in the slots they reach`() {
        val code = """
            class Two<A, B>(val first: A, val second: B)
            object Factory { fun <A, B> two(a: A, b: B) = Two(a, b) }
            class Holder<T>(val item: T) { fun get(): T = item; fun put(x: T): List<T> = listOf(x) }
            val boundRef = Two<MutableList<Int>, List<$SUPPRESS MutableList<Int>>>(mutableListOf(1), listOf())::second
            val factoryRef = Factory.two<MutableList<Int>, List<$SUPPRESS MutableList<Int>>>(mutableListOf(2), listOf())::second
            val boundControl = Two<List<Int>, List<$SUPPRESS MutableList<Int>>>(listOf(), listOf())::second
            val boundCovered = Two<List<Int>, MutableList<Int>>(listOf(), mutableListOf(3))::second
            val boundPut = Holder<MutableList<Int>>(mutableListOf(4))::put
            val unboundGet = Holder<MutableList<Int>>::get
            val unbound = List<MutableList<Int>>::size
        """
        // The receiver's visible MutableList is argument A, which `second` does not reach. Covered slots need no name.
        val expected = listOf(
            "4:boundRef", "4:MutableList", "4:mutableListOf",
            "5:factoryRef", "5:MutableList", "5:mutableListOf",
            "6:boundControl",
            "7:MutableList", "7:mutableListOf",
            "8:MutableList", "8:mutableListOf",
            "9:MutableList",
            "10:MutableList",
        )
        sites(code, false) shouldBe expected
        sites(code, true) shouldBe expected
    }

    @Test
    fun `a hidden anonymous function return type cannot cover later uses`() {
        val code = """
            val expr = run(fun(): $SUPPRESS MutableList<Int> = mutableListOf(1)).also { it.clear() }.size
            val block = run(fun(): $SUPPRESS MutableList<Int> { return mutableListOf(2) }).also { it.clear() }.size
            fun accepted(): $SUPPRESS MutableList<Int> = run { mutableListOf(3) }.also { it.clear() }
        """
        sites(code, false) shouldBe listOf("1:run", "2:run")
        sites(code, true) shouldBe listOf("1:run", "2:run")
    }

    @Test
    fun `wrapped and qualified lazy delegates keep lambda results in value coordinates`() {
        val code = """
            val plain by lazy { listOf(mutableListOf(1)) }
            val parenthesized by (lazy { listOf(mutableListOf(2)) })
            val qualified by kotlin.lazy { listOf(mutableListOf(3)) }
            val hiddenParen by (lazy { listOf($SUPPRESS mutableListOf(4)) })
        """
        sites(code, false) shouldBe listOf("1:mutableListOf", "2:mutableListOf", "3:mutableListOf", "4:hiddenParen")
        sites(code, true) shouldBe listOf("1:plain", "2:parenthesized", "3:qualified", "4:hiddenParen")
    }

    @Test
    fun `type checks and casts without type arguments infer them from the subject`() {
        val code = """
            fun isCheck(items: Collection<MutableList<Int>>) = if (items is List) items.size else 0
            fun asCast(items: Collection<MutableList<Int>>) = (items as List).size
            fun whenIs(items: Collection<MutableList<Int>>) = when (items) {
                is Set -> 1
                else -> 0
            }
            fun writtenCast(items: Collection<Any>) = (items as List<MutableList<Int>>).size
        """
        val parameters = listOf("1:MutableList", "2:MutableList", "3:MutableList")
        sites(code, false) shouldBe parameters + "7:MutableList"
        sites(code, true) shouldBe parameters
    }

    @Test
    fun `positions beyond the message cap still decide whether a declaration is reported`() {
        val wide = (1..64).joinToString(", ") { "a$it: MutableList<Int>" }
        val visible = (1..70).joinToString(", ") { "v$it: MutableList<Int>" }
        val code = """
            val narrow = { b1: MutableList<Int>, b2: $SUPPRESS MutableList<Int> -> 0 }
            val wide = { $wide, a65: $SUPPRESS MutableList<Int> -> 0 }
            val allVisible = { $visible -> 0 }
        """
        val expected = listOf(
            "narrow exposes mutable collections at parameter 2",
            "wide exposes mutable collections at parameter 65",
        )
        exposures(code, false) shouldBe expected
        exposures(code, true) shouldBe expected
    }

    private companion object {
        const val SUPPRESS = "@Suppress(\"AvoidMutableCollections\")"
    }
}
