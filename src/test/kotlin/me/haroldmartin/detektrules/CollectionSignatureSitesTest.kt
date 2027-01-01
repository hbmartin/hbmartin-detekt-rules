package me.haroldmartin.detektrules

import dev.detekt.test.TestConfig
import dev.detekt.test.junit.KotlinCoreEnvironmentTest
import dev.detekt.test.lintWithContext
import dev.detekt.test.utils.KotlinAnalysisApiEngine
import dev.detekt.test.utils.KotlinEnvironmentContainer
import io.kotest.matchers.shouldBe
import org.jetbrains.kotlin.config.LanguageVersionSettingsImpl
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.psiUtil.getStrictParentOfType
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

@KotlinCoreEnvironmentTest
internal class CollectionSignatureSitesTest(private val env: KotlinEnvironmentContainer) {
    // Assert the token at the finding location. Entity.atName keeps the whole declaration as its PSI.
    private fun sites(source: String, allowLocal: Boolean, vararg other: String): List<String> {
        val code = source.trimIndent()
        val lines = code.lines()
        val rule = AvoidMutableCollections(TestConfig("allowPrivate" to allowLocal, "allowLocal" to allowLocal))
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
        val rule = AvoidMutableCollections(TestConfig("allowPrivate" to true, "allowLocal" to true))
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
        val findings = AvoidMutableCollections(TestConfig("allowPrivate" to true, "allowLocal" to true)).lintWithContext(env, code)
        findings.map { it.entity.location.source.line to it.message } shouldBe listOf(
            5 to "exposed exposes mutable collections at property type (MutableList<Int>)",
            12 to "Mutable collection type MutableList<Int> used in MutableList<Int>",
            12 to "Mutable collection type MutableSet<Long> used in MutableSet<Long>",
        )
    }

    private fun exposures(code: String, allowLocal: Boolean): List<String> =
        AvoidMutableCollections(TestConfig("allowPrivate" to allowLocal, "allowLocal" to allowLocal))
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
            val whole = run($SUPPRESS fun(): MutableList<Int> = mutableListOf(3)).also { it.clear() }.size
            val widened: () -> Any = fun(): $SUPPRESS MutableList<Int> = mutableListOf(4)
            fun accepted(): $SUPPRESS MutableList<Int> = run { mutableListOf(5) }.also { it.subList(0, 1).clear() }
            val visible = run(fun(): MutableList<Int> = mutableListOf(6)).also { it.clear() }.size
        """
        sites(code, false) shouldBe listOf(
            "1:mutableListOf",
            "2:mutableListOf",
            "3:run",
            "4:mutableListOf",
            "6:MutableList",
        )
        sites(code, true) shouldBe listOf("1:run", "2:run", "3:run", "6:run")
    }

    @Test
    fun `hidden function value receivers, parameters, and local object supertypes cannot cover uses`() {
        val code = """
            val recv = ($SUPPRESS mutableListOf(1)).run(fun $SUPPRESS MutableList<Int>.() = this).also { it.clear() }.size
            val lambdaParam = ($SUPPRESS mutableListOf(2)).let { xs: $SUPPRESS MutableList<Int> -> xs }.also { it.clear() }.size
            val anonParam = ($SUPPRESS mutableListOf(3)).let(fun(xs: $SUPPRESS MutableList<Int>) = xs).also { it.clear() }.size
            val acceptedParam = ($SUPPRESS mutableListOf(4)).let(fun($SUPPRESS item: MutableList<Int>) = item).also { it.clear() }.size
            val obj: Any = object : $SUPPRESS MutableList<Int> by ($SUPPRESS mutableListOf(5)) {
                val n = also { it.clear() }.size
            }
        """
        sites(code, false) shouldBe listOf("1:run", "2:let", "3:let", "6:also")
        sites(code, true) shouldBe listOf("1:run", "2:let", "3:let", "4:let")
    }

    @Test
    fun `wrapped and qualified lazy delegates keep lambda results in value coordinates`() {
        val code = """
            val plain by lazy { listOf(mutableListOf(1)) }
            val parenthesized by (lazy { listOf(mutableListOf(2)) })
            val qualified by kotlin.lazy { listOf(mutableListOf(3)) }
            val hiddenParen by (lazy { listOf($SUPPRESS mutableListOf(4)) })
            val wrappedQualified by (kotlin.lazy { listOf(mutableListOf(5)) })
            val modeQualified by kotlin.lazy(LazyThreadSafetyMode.NONE) { listOf(mutableListOf(6)) }
        """
        sites(code, false) shouldBe listOf(
            "1:mutableListOf",
            "2:mutableListOf",
            "3:mutableListOf",
            "4:hiddenParen",
            "5:mutableListOf",
            "6:mutableListOf",
        )
        sites(code, true) shouldBe listOf(
            "1:plain",
            "2:parenthesized",
            "3:qualified",
            "4:hiddenParen",
            "5:wrappedQualified",
            "6:modeQualified",
        )
    }

    @Test
    fun `lazy delegates separate Lazy and value coordinates and align widened returns`() {
        val code = """
            interface Super<out T>
            class Sub<out A, out B>(val a: A, val b: B) : Super<B>
            class Box<T>(val value: T)
            private val box = Box(mutableListOf(0))
            fun <T> emptySuper(): Super<T> = error("unused")
            val nestedHidden by lazy { listOf(mutableListOf($SUPPRESS mutableListOf(1))) }
            val explicitArg by lazy<List<MutableList<Int>>> { emptyList() }
            val wrappedArg by (kotlin.lazy<List<MutableList<Int>>> { emptyList() })
            val leakReturn by lazy {
                if (true) return@lazy Sub(mutableListOf(2), box.value)
                emptySuper()
            }
            val coveredReturn by lazy {
                if (true) return@lazy Sub("ok", mutableListOf(3))
                emptySuper()
            }
        """
        sites(code, false) shouldBe listOf(
            "4:mutableListOf",
            "6:nestedHidden", "6:mutableListOf",
            "7:MutableList",
            "8:MutableList",
            "9:leakReturn", "10:mutableListOf",
            "14:mutableListOf",
        )
        sites(code, true) shouldBe listOf(
            "6:nestedHidden",
            "7:MutableList",
            "8:MutableList",
            "9:leakReturn",
            "13:coveredReturn",
        )
    }

    @Test
    fun `type checks and casts without type arguments infer them from the subject`() {
        val code = """
            val topItems: Collection<MutableList<Int>> = emptyList()
            val topCheck = if (topItems is List) topItems.size else 0
            fun isCheck(items: Collection<MutableList<Int>>) = if (items !is List) 0 else items.size
            fun asCast(items: Collection<MutableList<Int>>) = (items as? List?)?.size ?: 0
            fun whenIs(items: Collection<MutableList<Int>>) = when (items) {
                is Set -> 1
                !is List -> 2
                else -> 0
            }
            fun bareMutable(items: Collection<Int>) = if (items is MutableList) items.size else 0
            fun writtenCast(items: Collection<Any>) = (items as List<MutableList<Int>>).size
        """
        val parameters = listOf("1:MutableList", "3:MutableList", "4:MutableList", "5:MutableList")
        sites(code, false) shouldBe parameters + listOf("10:MutableList", "11:MutableList")
        sites(code, true) shouldBe parameters
    }

    @Test
    fun `bare inner class type checks infer from subject while signature inner types still report`() {
        val code = """
            open class Outer<A> {
                open inner class InnerBase
                inner class Inner : InnerBase()
                inner class InnerList : List<A> by emptyList()
            }
            class Sub : Outer<$SUPPRESS MutableList<Int>>() {
                fun create(): Inner = Inner()
                fun checkInnerBase(x: InnerBase) = if (x is Inner) 1 else 0
                fun checkInnerList(x: Collection<MutableList<Int>>) = if (x is InnerList) 1 else 0
            }
        """
        sites(code, false) shouldBe listOf("7:Inner", "8:InnerBase", "9:MutableList")
        sites(code, true) shouldBe listOf("7:Inner", "8:InnerBase", "9:MutableList")
    }

    @Test
    fun `callable references handle adaptation and varargs`() {
        val code = """
            class Two<A, B>(val first: A, val second: B) {
                fun f(x: B, vararg ys: Int) {}
            }
            class Holder<T>(val item: T) {
                fun get(flag: Boolean = true): T = item
                fun take(vararg xs: T) {}
            }
            fun <P1> keep3(f: (P1, Int, Int) -> Unit): List<(P1, Int, Int) -> Unit> = listOf(f)
            fun <T, R> keep1(f: (T) -> R): List<(T) -> R> = listOf(f)
            fun <R> keep0(f: () -> R): List<() -> R> = listOf(f)
            val varargAdaptLeak = keep3(Two<MutableList<Int>, List<$SUPPRESS MutableList<Int>>>(mutableListOf(1), listOf())::f)
            val defaultUnbound = keep1(Holder<MutableList<Int>>::get)
            val defaultBound = keep0(Holder<MutableList<Int>>(mutableListOf(2))::get)
            val varargBound = Holder<MutableList<Int>>(mutableListOf(3))::take
            val varargUnbound = Holder<MutableList<Int>>::take
        """
        val expected = listOf(
            "11:varargAdaptLeak", "11:MutableList", "11:mutableListOf",
            "12:MutableList",
            "13:MutableList", "13:mutableListOf",
            "14:MutableList", "14:mutableListOf",
            "15:MutableList",
        )
        sites(code, false) shouldBe expected
        sites(code, true) shouldBe expected
    }

    @Test
    fun `callable references align supertypes, inner classes, and outer qualifiers`() {
        val code = """
            open class Super<T>(val item: T) { fun get(): T = item }
            class Sub<A, B>(val a: A, b: B) : Super<B>(b)
            fun <T> Super<T>.pick(): T = item
            abstract class StringMap<V> : Map<String, V>
            class Outer<A>(val a: A) {
                inner class Inner<B>(val b: B) { val outerVal: A get() = a }
            }
            fun <T, R> keep1(f: (T) -> R): List<(T) -> R> = listOf(f)
            fun <T, R> ret(f: (T) -> R): () -> R = error("unused")
            fun <B, R> paramOnly(f: (B) -> R): (B) -> Unit = { f(it) }
            val subBoundLeak = Sub(mutableListOf(1), $SUPPRESS mutableListOf(2))::get
            val subExtLeak = Sub<List<MutableList<Int>>, List<$SUPPRESS MutableList<Int>>>(listOf(mutableListOf(3)), listOf())::pick
            val subUnboundLeak = ret(Sub<MutableList<Int>, $SUPPRESS MutableList<Int>>::get)
            val subBoundOk = Sub<String, MutableList<Int>>("ok", mutableListOf(4))::get
            val subUnboundOk = Sub<String, MutableList<Int>>::get
            val mapVals = StringMap<MutableList<Int>>::values
            val innerCtorLeak = paramOnly<$SUPPRESS MutableList<Int>, _>(Outer<MutableList<Int>>(mutableListOf(5))::Inner)
            val innerCtorOk = keep1<String, _>(Outer<MutableList<Int>>(mutableListOf(6))::Inner)
            val outerQual = Outer<MutableList<Int>>.Inner<String>::outerVal
        """
        val expected = listOf(
            "11:subBoundLeak", "11:mutableListOf",
            "12:subExtLeak", "12:MutableList", "12:mutableListOf",
            "13:subUnboundLeak", "13:MutableList",
            "14:MutableList", "14:mutableListOf",
            "15:MutableList",
            "16:MutableList",
            "17:innerCtorLeak", "17:MutableList", "17:mutableListOf",
            "18:MutableList", "18:mutableListOf",
            "19:MutableList",
        )
        sites(code, false) shouldBe expected
        sites(code, true) shouldBe expected
    }

    @Test
    fun `callable references expand aliases, sibling stars, and SAM conversions`() {
        val code = """
            class Two<A, B>(val first: A, val second: B)
            typealias Swap<X, Y> = Two<Y, X>
            typealias Same<T> = Two<T, T>
            class Holder<T>(val item: T) { fun get(): T = item }
            class VarianceBox<A, B : List<A>>(val b: B)
            fun interface Supplier<R> { fun get(): R }
            fun interface Mapper<T, R> { fun map(t: T): R }
            fun <T, R> ret(f: (T) -> R): () -> R = error("unused")
            fun <R> keepSupplier(s: Supplier<R>): List<Supplier<R>> = listOf(s)
            fun <T, R> keepMapper(m: Mapper<T, R>): List<Mapper<T, R>> = listOf(m)
            val swapLeak = ret(Swap<List<MutableList<Int>>, List<$SUPPRESS MutableList<Int>>>::first)
            val sameOk = Same<MutableList<Int>>::second
            val starOk = VarianceBox<MutableList<Int>, *>::b
            val samBound = keepSupplier(Holder<MutableList<Int>>(mutableListOf(1))::get)
            val samUnbound = keepMapper(Holder<MutableList<Int>>::get)
            val propList = listOf(Holder<MutableList<Int>>::item)
        """
        val expected = listOf(
            "11:swapLeak", "11:MutableList",
            "12:MutableList",
            "13:MutableList",
            "14:MutableList", "14:mutableListOf",
            "15:MutableList",
            "16:MutableList",
        )
        sites(code, false) shouldBe expected
        sites(code, true) shouldBe expected
    }

    @Test
    fun `positions beyond the message cap still decide whether a declaration is reported`() {
        val wide = (1..64).joinToString(", ") { "a$it: MutableList<Int>" }
        val visible = (1..70).joinToString(", ") { "v$it: MutableList<Int>" }
        val code = """
            val narrow = { b1: MutableList<Int>, b2: $SUPPRESS MutableList<Int> -> 0 }
            val wide = { $wide, a65: $SUPPRESS MutableList<Int>, a66: $SUPPRESS MutableList<Int> -> 0 }
            val allVisible = { $visible -> 0 }
            fun destructured() {
                val (fn, _) = Pair({ $wide, d65: $SUPPRESS MutableList<Int> -> 0 }, 1)
                fn.hashCode()
            }
        """
        val topExpected = listOf(
            "narrow exposes mutable collections at parameter 2",
            "wide exposes mutable collections at parameter 65, parameter 66",
        )
        val allFindings = { allowLocal: Boolean ->
            AvoidMutableCollections(TestConfig("allowPrivate" to allowLocal, "allowLocal" to allowLocal))
                .lintWithContext(env, code.trimIndent())
                .map { it.message.replace(Regex(" \\(.*?\\)(?=,|$)"), "") }
                .filter { " exposes " in it }
        }
        allFindings(false) shouldBe topExpected + "fn exposes mutable collections at parameter 65"
        allFindings(true) shouldBe topExpected
    }

    @Test
    fun `reported implicit types past 64 positions do not emit duplicate exposure findings`() {
        val code = """
            $SUPPRESS typealias D0 = MutableList<Int>
            typealias D1 = Pair<D0, D0>
            typealias D2 = Pair<D1, D1>
            typealias D3 = Pair<D2, D2>
            typealias D4 = Pair<D3, D3>
            typealias D5 = Pair<D4, D4>
            typealias D6 = Pair<D5, D5>
            typealias D65 = Pair<D6, D0>
            typealias WithArg<T> = Pair<T, D65>
            $SUPPRESS interface M0<X : MutableList<Int>, Y : MutableList<Int>>
            interface M1<X : M0<*, *>, Y : M0<*, *>>
            interface M2<X : M1<*, *>, Y : M1<*, *>>
            interface M3<X : M2<*, *>, Y : M2<*, *>>
            interface M4<X : M3<*, *>, Y : M3<*, *>>
            interface M5<X : M4<*, *>, Y : M4<*, *>>
            interface M6<X : M5<*, *>, Y : M5<*, *>>
            val listD65 = listOf<D65>()
            val fnD65 = { x: D65 -> x.hashCode() }
            val denseStar = listOf<M6<*, *>>()
            val withHidden = listOf<WithArg<$SUPPRESS MutableList<Int>>>()
            fun destructured() {
                val (a, _) = Pair<D65, Int>(error("unused"), 1)
                a.hashCode()
            }
        """
        exposures(code, false) shouldBe listOf("withHidden exposes mutable collections at argument 1 → argument 1")
        exposures(code, true) shouldBe listOf("withHidden exposes mutable collections at argument 1 → argument 1")
    }

    @Test
    fun `multi-bound star projections do not poison clean type caching across declarations`() {
        val body = """
            interface Wrapper<T>
            $SUPPRESS interface K<A, B> where B : Wrapper<K<String, *>>, B : MutableList<Int>
            $SUPPRESS typealias Hidden = List<Wrapper<K<String, *>>>
        """.trimIndent()
        val firstThenSecond = """
            $body
            val first: K<Int, *>? = null
            val second: Hidden? = null
        """.trimIndent()
        val secondThenFirst = """
            $body
            val second: Hidden? = null
            val first: K<Int, *>? = null
        """.trimIndent()
        fun reported(code: String, allowLocal: Boolean): List<String> =
            AvoidMutableCollections(TestConfig("allowPrivate" to allowLocal, "allowLocal" to allowLocal))
                .lintWithContext(env, code, allowCompilationErrors = true)
                .map { it.entity.ktElement.text }
        reported(firstThenSecond, false) shouldBe listOf("K<Int, *>?", "Hidden?")
        reported(secondThenFirst, false) shouldBe listOf("Hidden?", "K<Int, *>?")
        reported(firstThenSecond, true) shouldBe listOf("K<Int, *>?", "Hidden?")
        reported(secondThenFirst, true) shouldBe listOf("Hidden?", "K<Int, *>?")
    }

    // Exposure findings without their rendered types, which differ between a type below the cap and one past it,
    // and the properties whose function value reports its result as exposed.
    private fun exposedSummary(
        code: String,
        allowLocal: Boolean = false,
        allowCompilationErrors: Boolean = false,
    ): List<String> = AvoidMutableCollections(TestConfig("allowPrivate" to allowLocal, "allowLocal" to allowLocal))
        .lintWithContext(env, code.trimIndent(), allowCompilationErrors = allowCompilationErrors)
        .mapNotNull { finding ->
            val element = finding.entity.ktElement
            when {
                EXPOSES in finding.message -> finding.message.withoutRenderedTypes()
                element is KtLambdaExpression -> "${element.getStrictParentOfType<KtProperty>()?.name} returns mutable"
                else -> null
            }
        }

    private fun String.withoutRenderedTypes(): String {
        val rendered = Regex("""\s?\([^()]*\)""")
        return generateSequence(this) { text -> text.replace(rendered, "").takeIf { it != text } }.last()
    }

    @Test
    fun `capped implicit prefixes align across classes like enumerated paths`() {
        fun code(big: String) = """
            open class Super<out T>(val t: T)
            class Sub<out A, out B>(val a: A, b: B) : Super<B>(b)
            open class Wrap<A>(val inner: A) : Super<$SUPPRESS MutableList<A>>(error("unused"))
            open class IndexedSuper<out T>(val t: T)
            class IndexedWrap<A>(val inner: A) : IndexedSuper<$SUPPRESS MutableList<A>>(error("unused"))
            $SUPPRESS typealias Big = $big
            $SUPPRESS typealias BigSuper = Super<$big>
            $SUPPRESS typealias BigList = List<$big>
            $SUPPRESS typealias BigWrap = Wrap<$big>
            $SUPPRESS typealias BigIndexedWrap = IndexedWrap<$big>
            $SUPPRESS interface M0<X : MutableList<Int>, Y : MutableList<Int>>
            interface M1<X : M0<*, *>, Y : M0<*, *>>
            interface M2<X : M1<*, *>, Y : M1<*, *>>
            interface M3<X : M2<*, *>, Y : M2<*, *>>
            interface M4<X : M3<*, *>, Y : M3<*, *>>
            interface M5<X : M4<*, *>, Y : M4<*, *>>
            interface M6<X : M5<*, *>, Y : M5<*, *>>
            interface Narrow<X : M5<*, *>, Y : M5<*, *>> : M6<X, Y>
            fun <T> make(): T = error("unused")
            fun <T> id(x: T): T = x
            fun <T> Super<T>.get(): T = t
            fun <T> Super<T>.box(): List<T> = listOf(t)
            operator fun <T> Super<T>.plus(n: Int): T = t
            operator fun <T> IndexedSuper<T>.get(index: Int): T = t
            val <T> Super<T>.ext: T get() = t
            val leak = make<BigSuper>() as Sub<$SUPPRESS MutableList<Int>, $SUPPRESS Big>
            val castControl = make<BigSuper>() as Sub<List<Int>, $SUPPRESS Big>
            val returned = { make<BigList>() as $SUPPRESS MutableList<Big> }
            val widened = make<BigWrap>().get()
            val widenedBox = make<BigWrap>().box()
            val widenedOp = make<BigWrap>() + 1
            val widenedIdx = make<BigIndexedWrap>()[0]
            val widenedProp = make<BigWrap>().t
            val widenedExt = make<BigWrap>().ext
            val widenedRef = make<BigWrap>()::get
            val callback = id<(Sub<$SUPPRESS MutableList<Int>, $SUPPRESS Big>) -> Int> { x: BigSuper -> x.hashCode() }
            val narrowedStar = make<M6<*, *>>() as $SUPPRESS Narrow<*, *>
        """
        val expected = listOf(
            "leak exposes mutable collections at argument 1",
            "returned returns mutable",
            "widenedBox exposes mutable collections at argument 1",
            "widenedRef exposes mutable collections at return",
            "callback exposes mutable collections at parameter 1 → argument 1",
        )
        exposedSummary(code(BELOW_CAP)) shouldBe expected
        exposedSummary(code(PAST_CAP)) shouldBe expected
        val pastFindings = AvoidMutableCollections(TestConfig("allowPrivate" to false, "allowLocal" to false))
            .lintWithContext(env, code(PAST_CAP).trimIndent())
            .map { it.entity.ktElement.text }
        listOf(
            "make<BigWrap>().get()",
            "make<BigWrap>() + 1",
            "make<BigIndexedWrap>()[0]",
            "make<BigWrap>().t",
            "make<BigWrap>().ext",
        ).forEach { expectedInit ->
            pastFindings.count { it == expectedInit } shouldBe 1
        }
    }

    @Test
    fun `capped star exclusions keep the other bounds of that star covered`() {
        fun code(big: String) = """
            interface Box<T>
            interface Box2<T>
            $SUPPRESS typealias Big = $big
            $SUPPRESS interface K<A, B> where B : Box<A>, B : Box2<Big>
            val star = listOf<K<String, *>>()
            val explicit = listOf<K<$SUPPRESS MutableList<Int>, *>>()
        """
        val expected = listOf(
            "explicit exposes mutable collections at argument 1 → argument 1, argument 1 → argument 2 → argument 1",
        )
        exposedSummary(code(BELOW_CAP), allowLocal = false) shouldBe expected
        exposedSummary(code(PAST_CAP), allowLocal = false) shouldBe expected
        exposedSummary(code(BELOW_CAP), allowLocal = true) shouldBe expected
        exposedSummary(code(PAST_CAP), allowLocal = true) shouldBe expected
    }

    @Test
    fun `capped alignment handles multi-level narrowing, star-concrete views, root preservation, and intersections`() {
        fun code(big: String) = """
            open class Super<out T>
            class Nested<out T> : Super<Pair<T, Int>>()
            class NestedLeak<out A, out B> : Super<Pair<B, Int>>()
            interface Matrix<out T> : List<List<T>>
            class MyMutableList<T>(delegate: MutableList<T>) : MutableList<T> by delegate
            interface A<out T>
            interface B<out T>
            interface Box<out T>
            interface Box2<out T>
            $SUPPRESS typealias Big = $big
            $SUPPRESS typealias BigPairSuper = Super<Pair<$big, Int>>
            $SUPPRESS typealias BigMutPair = Pair<MutableList<$big>?, Int>
            $SUPPRESS typealias BigMutPairNN = Pair<MutableList<$big>, Int>
            $SUPPRESS interface BoxStar<out T : Big>
            interface SubStar<out T : Big> : BoxStar<T>
            $SUPPRESS class SubFixed<X : Big> : Super<Pair<X, $SUPPRESS MutableSet<Int>>>()
            $SUPPRESS interface M0<X : MutableList<Int>, Y : MutableList<Int>>
            interface M1<X : M0<*, *>, Y : M0<*, *>>
            interface M2<X : M1<*, *>, Y : M1<*, *>>
            interface M3<X : M2<*, *>, Y : M2<*, *>>
            interface M4<X : M3<*, *>, Y : M3<*, *>>
            interface M5<X : M4<*, *>, Y : M4<*, *>>
            interface M6<X : M5<*, *>, Y : M5<*, *>>
            interface Narrow<X : M5<*, *>, Y : M5<*, *>> : M6<X, Y>
            interface IX<out T> : A<T>, B<$SUPPRESS MutableList<String>>
            interface IY<out T> : A<T>, B<$SUPPRESS MutableList<String>>
            $SUPPRESS class KInter<out T, out U>(val b: U) where U : Box<T>, U : Box2<Big>
            interface SuperStar<out U : Box2<Big>>
            $SUPPRESS interface KSuper<out T, out U> : SuperStar<U> where U : Box<T>, U : Box2<Big>
            fun <T> make(): T = error("unused")
            fun <T> pack(x: Super<T>): List<T> = error("unused")
            fun <X : M5<*, *>, Y : M5<*, *>> M6<X, Y>.firstArg(): X = error("unused")
            val narrowedNested = make<BigPairSuper>() as $SUPPRESS Nested<Big>
            val narrowedMatrix = make<List<List<Big>>>() as $SUPPRESS Matrix<Big>
            val narrowedLeak = make<BigPairSuper>() as NestedLeak<$SUPPRESS MutableList<Int>, $SUPPRESS Big>
            val widenedStar = make<Narrow<*, *>>().firstArg()
            val widenedStarRef = make<Narrow<*, *>>()::firstArg
            fun subFixedLeak(value: Any) = pack(value as SubFixed<*>)
            val starToConcrete = make<BoxStar<*>>() as $SUPPRESS BoxStar<Big>
            val concreteToStar = if (true) make<SubStar<Big>>() else (error("unused") as $SUPPRESS BoxStar<*>)
            val nonNull = listOf(make<BigMutPair>().first ?: error("null"))
            val nonNullLambda = { make<BigMutPair>().first ?: error("null") }
            val mutCast = listOf(make<BigMutPairNN>().first as $SUPPRESS MyMutableList<Big>)
            fun interLeak(flag: Boolean) {
                val res = if (flag) make<IX<Big>>() else make<IY<Big>>()
                res.hashCode()
            }
            fun interClean(flag: Boolean) {
                val ok = if (flag) make<KInter<String, *>>().b else make<KInter<Int, *>>().b
                ok.hashCode()
            }
            val starWidened = if (true) make<KSuper<String, *>>() else make<KSuper<Int, *>>()
            val starAsSuper = make<KSuper<String, *>>() as $SUPPRESS SuperStar<*>
        """
        val expected = listOf(
            "narrowedLeak exposes mutable collections at argument 1",
            "subFixedLeak exposes mutable collections at argument 1 → argument 2",
            "res exposes mutable collections at argument 1",
        )
        exposedSummary(code(BELOW_CAP)) shouldBe expected
        exposedSummary(code(PAST_CAP)) shouldBe expected
    }

    @Test
    fun `capped star recovery stays sound for clean siblings, non-mutable roots, multi-bound stars, and aliases`() {
        fun code(big: String) = """
            interface Box<T>
            interface Box2<T>
            interface Box3<T>
            interface BoxStarIn<X, Y : Box<X>> { val y: Y }
            $SUPPRESS typealias Big = $big
            $SUPPRESS class KClean<A, B>(val b: B) where B : Box<A>, B : Box2<Pair<Big, Int>>
            $SUPPRESS class KFn<A, B>(val b: B) where B : Box<A>, B : Box2<(Big) -> Int>
            $SUPPRESS class KRoot<A, B>(val b: B) where B : Box<A>, B : Box2<Big>
            $SUPPRESS class K3<A1, A2, B>(val b: B) where
                B : Box<A1>,
                B : Box2<Big>,
                B : Box3<Pair<List<List<A2>>, Int>>
            $SUPPRESS interface BigBox<T : Big>
            $SUPPRESS interface KStarOther<A, B> where B : Box<A>, B : BigBox<*>
            $SUPPRESS class KNestedStar<A, B>(val b: B) where B : BoxStarIn<A, *>, B : Box<Big>
            $SUPPRESS interface Holder<A, C : Box<A>, D : Big>
            $SUPPRESS interface KHolder<A, B> where B : Box<A>, B : Box2<Holder<A, *, *>>
            typealias MyK<X> = KRoot<Pair<X, Int>, *>
            typealias WrapK<X> = Pair<KRoot<X, *>, Int>
            class PlainK<A, B : Box<A>>(val b: B)
            typealias PlainMyK<X> = PlainK<Pair<X, Int>, *>
            $SUPPRESS class KConstrained<A : MutableList<Int>, B>(val b: B) where B : Box<A>, B : Box2<Big>
            fun <T> make(): T = error("unused")
            fun <T> useBox(b: Box<T>): Box<T> = b
            fun <T> useBox3(b: Box3<T>): Box3<T> = b
            val leakClean = useBox(make<KClean<Pair<List<Int>, $SUPPRESS MutableList<Int>>, *>>().b)
            val leakFn = useBox(make<KFn<(List<Int>) -> $SUPPRESS MutableList<Int>, *>>().b)
            val leakRoot = useBox(make<KRoot<List<$SUPPRESS MutableList<Int>>, *>>().b)
            val leak3Bound = useBox3(make<K3<String, $SUPPRESS MutableList<Int>, *>>().b)
            val starOther = listOf<KStarOther<String, *>>()
            val leakNestedStar = make<KNestedStar<$SUPPRESS MutableList<Int>, *>>().b.y
            val explicitHolder = listOf<KHolder<$SUPPRESS MutableList<Int>, *>>()
            val leakAliasDeep = useBox(make<MyK<$SUPPRESS MutableList<Int>>>().b)
            val leakAliasWrap = useBox(make<WrapK<$SUPPRESS MutableList<Int>>>().first.b)
            val plainAliasClean = listOf<PlainMyK<MutableList<Int>>>()
            val constrainedLeak = useBox(make<KConstrained<$SUPPRESS MutableList<Int>, *>>().b)
        """
        val expected = listOf(
            "leakClean exposes mutable collections at argument 1 → argument 2",
            "leakFn exposes mutable collections at argument 1 → return",
            "leakRoot exposes mutable collections at argument 1 → argument 1",
            "leak3Bound exposes mutable collections at argument 1 → argument 1 → argument 1 → argument 1",
            "leakNestedStar exposes mutable collections at argument 1",
            "explicitHolder exposes mutable collections at argument 1 → argument 1, " +
                "argument 1 → argument 2 → argument 1, " +
                "argument 1 → argument 2 → argument 1 → argument 1, " +
                "argument 1 → argument 2 → argument 1 → argument 2 → argument 1",
            "leakAliasDeep exposes mutable collections at argument 1 → argument 1",
            "leakAliasWrap exposes mutable collections at argument 1",
            "constrainedLeak exposes mutable collections at argument 1",
        )
        exposedSummary(code(BELOW_CAP)) shouldBe expected
        exposedSummary(code(PAST_CAP)) shouldBe expected
    }

    @Test
    fun `aligns nested subtype receivers, SAM slots, selector views, star bounds, and type-parameter bounds`() {
        fun code(big: String) = """
            open class Super<out T>(val t: T)
            class Sub<out A, out B>(val a: A, b: B) : Super<B>(b)
            open class Wrap<A>(val inner: A) : Super<$SUPPRESS MutableList<A>>(error("unused"))
            open class Super2<out X, out Y>
            class Sub2<out A, out B> : Super2<A, B>()
            class Swap<out A, out B> : Super2<B, A>()
            interface Base<out A, out B>
            class Swapped<out X, out Y> : Base<Y, X>
            $SUPPRESS interface SuperBase<out T : Base<MutableList<Int>, List<Int>>>
            class Box<T>(val value: T)
            private val box = Box(mutableListOf(0))
            fun interface Supplier<out R> { fun get(): R }
            class Factory<A, B>(val a: A, val b: B) { fun make(): Sub<A, B> = Sub(a, b) }
            $SUPPRESS typealias Big = $big
            $SUPPRESS typealias BigWrap = Wrap<$big>
            fun <T> make(): T = error("unused")
            fun <T> List<Super<T>>.extract(): List<T> = map { it.t }
            val <T> List<Super<T>>.firstItem: List<T> get() = map { it.t }
            operator fun <T> List<Super<T>>.plus(i: Int): List<T> = map { it.t }
            operator fun <T> List<Super<T>>.get(k: String): List<T> = map { it.t }
            fun <R> keepSuper(s: Supplier<Super<R>>): List<R> = error("unused")
            fun <T> superFn(): () -> Super<T> = error("unused")
            fun <X, Y> super2Fn(): () -> Super2<X, Y> = error("unused")
            val nestedCallLeak = listOf(Sub(mutableListOf(1), box.value)).extract()
            val nestedPropLeak = listOf(Sub(mutableListOf(1), box.value)).firstItem
            val nestedOpLeak = listOf(Sub(mutableListOf(1), box.value)) + 0
            val nestedIdxLeak = listOf(Sub(mutableListOf(1), box.value))["k"]
            val nestedRefLeak = listOf(Sub(mutableListOf(1), box.value))::extract
            val nestedClean = listOf(Sub(1, mutableListOf(2))).extract()
            val nestedWrapLeak = listOf(make<BigWrap>()).extract()
            val nestedWrapRefLeak = listOf(make<BigWrap>())::extract
            val nestedWrapUnboundLeak = List<Wrap<Big>>::extract
            val samAnonLeak = keepSuper(
                fun(): Sub<MutableList<Int>, $SUPPRESS MutableList<Int>> = Sub(mutableListOf(1), box.value),
            )
            val samRefLeak = keepSuper(Factory(mutableListOf(1), box.value)::make)
            val samWrapLeak = keepSuper(fun(): BigWrap = make())
            val samClean = keepSuper(fun(): Sub<Int, MutableList<Int>> = Sub(1, mutableListOf(2)))
            fun <T : List<$SUPPRESS MutableList<Int>>> tpLeak() =
                make<Super2<List<MutableList<Int>>, Any>>() as Sub2<T, $SUPPRESS MutableList<Int>>
            val mapValuesLeak = mutableMapOf<MutableList<Int>, $SUPPRESS MutableList<Int>>().values
            fun wrappedBranchClean(flag: Boolean) =
                if (flag) superFn() else (fun(): Sub<String, MutableList<Int>> = error("unused")).also {}
            fun wrappedSwapLeak(flag: Boolean) =
                if (flag) super2Fn() else (fun(): Swap<$SUPPRESS MutableList<Int>, MutableList<Int>> = error("unused")).also {}
            val swappedStarLeak =
                make<SuperBase<*>>() as SuperBase<Swapped<$SUPPRESS MutableList<Int>, MutableList<Int>>>
        """
        val expected = listOf(
            "nestedCallLeak exposes mutable collections at argument 1",
            "nestedPropLeak exposes mutable collections at argument 1",
            "nestedOpLeak exposes mutable collections at argument 1",
            "nestedIdxLeak exposes mutable collections at argument 1",
            "nestedRefLeak exposes mutable collections at return → argument 1",
            "nestedWrapLeak exposes mutable collections at argument 1",
            "nestedWrapRefLeak exposes mutable collections at return → argument 1",
            "nestedWrapUnboundLeak exposes mutable collections at return → argument 1",
            "samAnonLeak exposes mutable collections at argument 1",
            "samRefLeak exposes mutable collections at argument 1",
            "samWrapLeak exposes mutable collections at argument 1",
            "tpLeak exposes mutable collections at argument 2",
            "mapValuesLeak exposes mutable collections at argument 1",
            "wrappedSwapLeak exposes mutable collections at return → argument 2",
            "swappedStarLeak exposes mutable collections at argument 1 → argument 1",
        )
        exposedSummary(code(BELOW_CAP)) shouldBe expected
        exposedSummary(code(PAST_CAP)) shouldBe expected
    }

    @Test
    fun `nested typealiases inside another alias expansion are reported`() {
        val code = """
            $SUPPRESS typealias Inner = Pair<MutableList<Int>, Int>
            $SUPPRESS typealias Outer = List<Inner>
            val outer: Outer? = null
            val direct: List<Inner>? = null
            val clean: List<Pair<List<Int>, Int>>? = null
        """.trimIndent()
        fun reported(allowLocal: Boolean): List<String> =
            AvoidMutableCollections(TestConfig("allowPrivate" to allowLocal, "allowLocal" to allowLocal))
                .lintWithContext(env, code)
                .map { it.entity.ktElement.text }
        reported(false) shouldBe listOf("Outer?", "Inner")
        reported(true) shouldBe listOf("Outer?", "Inner")
    }

    @Test
    fun `call inputs written through nested generic aliases cover the arguments they reach`() {
        val code = """
            typealias Inner<T> = Pair<Int, T>
            typealias Outer<T> = List<Inner<T>>
            typealias Swap<A, B> = Pair<B, A>
            typealias OuterSwap<A, B> = List<Swap<A, B>>
            $SUPPRESS typealias Big = $PAST_CAP
            $SUPPRESS typealias OuterBig = Outer<Big>
            class Holder<T>(x: Outer<T>)
            fun <T> make(): T = error("unused")
            fun <T> unwrap(x: Outer<T>): List<T> = error("unused")
            fun <T> Outer<T>.ext(): List<T> = error("unused")
            fun <A, B> unswap(x: OuterSwap<A, B>): Map<A, B> = error("unused")
            val argument = unwrap(make<Outer<MutableList<Int>>>())
            val receiver = make<Outer<MutableList<Int>>>().ext()
            val constructed = Holder(make<Outer<MutableList<Int>>>())
            val capped = unwrap(make<OuterBig>())
            val leak = unwrap(make<Outer<$SUPPRESS MutableList<Int>>>())
            val firstLeak = unswap(make<OuterSwap<$SUPPRESS MutableList<Int>, MutableSet<Int>>>())
            val secondLeak = unswap(make<OuterSwap<MutableList<Int>, $SUPPRESS MutableSet<Int>>>())
        """
        val expected = listOf(
            "leak exposes mutable collections at argument 1",
            "firstLeak exposes mutable collections at argument 1",
            "secondLeak exposes mutable collections at argument 2",
        )
        exposedSummary(code, allowLocal = false) shouldBe expected
        exposedSummary(code, allowLocal = true) shouldBe expected
    }

    @Test
    fun `a nested occurrence of a class keeps its own arguments apart from the written ones`() {
        val code = """
            interface Box<T>
            $SUPPRESS interface K<A, B : K<$SUPPRESS MutableSet<Int>, B, *>, C : Box<A>>
            interface KStar<A, B : KStar<*, B, *>, C : Box<A>>
            val nested = listOf<K<String, *, *>>()
            val nestedStar = listOf<KStar<MutableList<Int>, *, *>>()
            val nestedLeak = listOf<K<$SUPPRESS MutableList<Int>, *, *>>()
        """
        val expected = listOf(
            "nestedLeak exposes mutable collections at argument 1 → argument 1, " +
                "argument 1 → argument 3 → argument 1",
        )
        exposedSummary(code, allowLocal = false) shouldBe expected
        exposedSummary(code, allowLocal = true) shouldBe expected
    }

    @Test
    fun `large star-free arguments and nested star bounds do not change what a capped type covers`() {
        fun code(big: String) = """
            interface Box<T>
            interface Box2<T>
            $SUPPRESS typealias Big = $big
            $SUPPRESS class KRoot<A, B>(val b: B) where B : Box<A>, B : Box2<Big>
            typealias WrapRev<X> = Pair<Big, KRoot<X, *>>
            $SUPPRESS interface Holder<A, C> where C : Box<A>, C : Box2<Big>
            interface KHolder<A, B : Holder<A, *>>
            fun <T> make(): T = error("unused")
            fun <T> useBox(b: Box<T>): Box<T> = b
            val bigFirst = useBox(make<WrapRev<$SUPPRESS MutableList<Int>>>().second.b)
            val nestedStar = listOf<KHolder<String, *>>()
            val nestedStarLeak = listOf<KHolder<$SUPPRESS MutableList<Int>, *>>()
        """
        val expected = listOf(
            "bigFirst exposes mutable collections at argument 1",
            "nestedStarLeak exposes mutable collections at argument 1 → argument 1, " +
                "argument 1 → argument 2 → argument 1, " +
                "argument 1 → argument 2 → argument 2 → argument 1",
        )
        exposedSummary(code(BELOW_CAP)) shouldBe expected
        exposedSummary(code(PAST_CAP)) shouldBe expected
    }

    @Test
    fun `coverage of parameters and calls that repeat past 64 positions stays complete`() {
        val doubled = (2..7).joinToString("\n") { "typealias D$it<T> = Pair<D${it - 1}<T>, D${it - 1}<T>>" }
        val dup = "dup(".repeat(9) + "mutableListOf(1)" + ")".repeat(9)
        val code = """
            |$SUPPRESS typealias Big = $PAST_CAP
            |typealias D1<T> = Pair<T, T>
            |${doubled.replace("\n", "\n|")}
            |typealias WithStar<T, U> = Pair<D7<T>, List<U>>
            |typealias WithBig<T> = Pair<D7<T>, Big>
            |fun <T> dup(x: T): Pair<T, T> = x to x
            |val repeated = listOf<D7<MutableList<Int>>>()
            |val starred: WithStar<$SUPPRESS MutableList<Int>, *>? = null
            |val implicit = listOf<WithBig<String>>()
            |val duplicated = $dup
            |val leak = listOf<D7<$SUPPRESS MutableList<Int>>>()
        """.trimMargin()
        fun reported(allowLocal: Boolean): List<String> =
            AvoidMutableCollections(TestConfig("allowPrivate" to allowLocal, "allowLocal" to allowLocal))
                .lintWithContext(env, code)
                .map { if (EXPOSES in it.message) it.message.substringBefore(EXPOSES) else it.entity.ktElement.text }
        val expected = listOf("MutableList<Int>", "WithBig<String>", "mutableListOf(1)", "leak")
        reported(false) shouldBe expected
        reported(true) shouldBe expected
    }

    @Test
    fun `capped arguments align independently of each other and of other conjuncts`() {
        fun nested(name: String, type: String) = "$name<".repeat(10) + type + ">".repeat(10)
        fun code(big: String) = """
            open class Super<out T>
            class Sub<out T> : Super<T>()
            interface Wide<${(1..8).joinToString { "out T$it" }}>
            $SUPPRESS typealias Big = $big
            $SUPPRESS typealias Subs = Wide<${(1..8).joinToString { nested("Sub", "Pair<Big, Array<C$it>>") }}>
            ${(1..8).joinToString("; ") { "interface C$it" }}
            interface A<out T>
            interface B<out T>
            class X<out T, out U> : A<T>, B<U>
            class Y<out T, out U> : A<T>, B<U>
            fun <T> make(): T = error("unused")
            fun <T> first(x: A<T>): List<T> = error("unused")
            fun <T> second(x: B<T>): List<T> = error("unused")
            $SUPPRESS typealias XBig = X<Big, Set<MutableList<Int>>>
            $SUPPRESS typealias YBig = Y<Big, Set<MutableList<Int>>>
            val wide = make<Subs>() as Wide<${(1..8).joinToString { nested("Super", "Pair<$SUPPRESS Big, Array<C$it>>") }}>
            fun covered(flag: Boolean) = first(if (flag) make<XBig>() else make<YBig>())
            fun coveredSecond(flag: Boolean) = second(if (flag) make<XBig>() else make<YBig>())
            fun leak(flag: Boolean) = second(
                if (flag) make<X<Big, Set<$SUPPRESS MutableSet<Int>>>>() else make<Y<Big, Set<$SUPPRESS MutableSet<Int>>>>(),
            )
        """
        val expected = listOf("leak exposes mutable collections at argument 1 → argument 1")
        exposedSummary(code(BELOW_CAP)) shouldBe expected
        exposedSummary(code(PAST_CAP)) shouldBe expected
    }

    // Positions of different conjuncts share paths, so these need a prefix past the cap to tell them apart.
    @Test
    fun `a large argument of one conjunct does not hide a position it shares with another`() {
        val code = """
            interface A<out T>
            interface B<out T>
            class X<out T, out U> : A<T>, B<U>
            class Y<out T, out U> : A<T>, B<U>
            $SUPPRESS typealias Big = $PAST_CAP
            $SUPPRESS typealias Big2 = Pair<MutableSet<Int>, $PAST_CAP>
            fun <T> make(): T = error("unused")
            fun <T> first(x: A<T>): List<T> = error("unused")
            fun small(flag: Boolean) = first(
                if (flag) {
                    make<X<Pair<MutableList<Int>, $SUPPRESS MutableSet<Int>>, Big>>()
                } else {
                    make<Y<Pair<MutableList<Int>, $SUPPRESS MutableSet<Int>>, Big>>()
                },
            )
            fun large(flag: Boolean) = first(if (flag) make<X<$SUPPRESS Big, Big>>() else make<Y<$SUPPRESS Big, Big>>())
            fun visible(flag: Boolean) = first(if (flag) make<X<Big, Big2>>() else make<Y<Big, Big2>>())
        """
        val smallSummary = exposedSummary(code, allowLocal = false)
        smallSummary.firstOrNull() shouldBe "small exposes mutable collections at argument 1 → argument 2"
        smallSummary.map { it.substringBefore(EXPOSES) } shouldBe listOf("small", "large")
        // The type arguments are local uses here, so only the declarations report them.
        exposedSummary(code, allowLocal = true).map { it.substringBefore(EXPOSES) } shouldBe
            listOf("small", "large", "visible")
    }

    @Test
    fun `exact paths, mutable roots, and clean conjuncts do not hide uncovered intersection or multi-bound star positions`() {
        val code = """
            interface A<out T>
            interface B<out T>
            interface C<in T>
            interface I<out T>
            class X<out T, out U> : A<T>, B<U>
            class Y<out T, out U> : A<T>, B<U>
            class CX<in T, out U> : C<T>, B<U>
            class CY<in T, out U> : C<T>, B<U>
            interface StarBox<out T> where T : A<MutableList<Int>>, T : B<MutableSet<Int>>
            $SUPPRESS typealias Big = $PAST_CAP
            $SUPPRESS typealias IBig = I<$PAST_CAP>
            $SUPPRESS typealias WrapIBig = Pair<IBig, IBig>
            interface MutX : MutableList<Int>, IBig
            interface MutY : MutableList<Int>, IBig
            class Holder<T>(val value: T) { fun consume(x: T) {} }
            fun interface Consumer<in T> { fun accept(x: T) }
            fun <T> make(): T = error("unused")
            fun <T> first(x: A<T>): List<T> = error("unused")
            fun <T> firstList(xs: List<A<T>>): List<T> = error("unused")
            fun widenBox(b: StarBox<*>): StarBox<*> = b
            fun <T> takeBoth(witness: List<T>, consumer: C<T>): C<T> = consumer
            fun <T> acceptSam(witness: T, c: Consumer<T>): Consumer<T> = c
            fun asMutX(c: Consumer<MutX>): Consumer<MutX> = c
            fun exactIntersectionLeak(flag: Boolean) = first(
                if (flag) {
                    make<X<$SUPPRESS MutableList<Int>, MutableSet<Int>>>()
                } else {
                    make<Y<$SUPPRESS MutableList<Int>, MutableSet<Int>>>()
                },
            )
            fun exactIntersectionCovered(flag: Boolean) = first(
                if (flag) {
                    make<X<MutableList<Int>, MutableSet<Int>>>()
                } else {
                    make<Y<MutableList<Int>, MutableSet<Int>>>()
                },
            )
            fun nestedIntersectionLeak(flag: Boolean) = firstList(
                if (flag) {
                    make<List<X<$SUPPRESS MutableList<Int>, MutableSet<Int>>>>()
                } else {
                    make<List<Y<$SUPPRESS MutableList<Int>, MutableSet<Int>>>>()
                },
            )
            fun nestedIntersectionCovered(flag: Boolean) = firstList(
                if (flag) {
                    make<List<X<MutableList<Int>, MutableSet<Int>>>>()
                } else {
                    make<List<Y<MutableList<Int>, MutableSet<Int>>>>()
                },
            )
            fun starMultiBoundExactLeak() =
                make<StarBox<X<$SUPPRESS MutableList<Int>, MutableSet<Int>>>>() as $SUPPRESS StarBox<*>
            fun starMultiBoundExactCovered() =
                make<StarBox<X<MutableList<Int>, MutableSet<Int>>>>() as $SUPPRESS StarBox<*>
            fun contravariantExactLeak(flag: Boolean) = takeBoth(
                listOf<$SUPPRESS MutableList<Int>>(),
                if (flag) make<CX<Any, MutableSet<Int>>>() else make<CY<Any, MutableSet<Int>>>(),
            )
            fun rootIntersectionLeak(flag: Boolean) = asMutX(
                acceptSam(
                    $SUPPRESS (if (flag) make<MutX>() else make<MutY>()),
                    Holder(make<WrapIBig>().first)::consume,
                ),
            )
        """
        val expected = listOf(
            "exactIntersectionLeak exposes mutable collections at argument 1",
            "nestedIntersectionLeak exposes mutable collections at argument 1",
            "starMultiBoundExactLeak exposes mutable collections at argument 1 → argument 1, " +
                "argument 1 → argument 1",
            "contravariantExactLeak exposes mutable collections at argument 1",
            "rootIntersectionLeak exposes mutable collections at argument 1",
        )
        exposedSummary(code, allowLocal = false) shouldBe expected
    }

    @Test
    fun `intersection merge detects overflow before deduplicating duplicate star-bound indices`() {
        val dupLeaf = "interface DupLeaf<T> where T : Box1<MutableList<Int>>, T : Box2<MutableSet<Int>>"
        val doubled = (2..10).joinToString("\n") { "typealias D$it<T> = Pair<D${it - 1}<T>, D${it - 1}<T>>" }
        val code = """
            interface Box1<out T>
            interface Box2<out T>
            $dupLeaf
            typealias D1<T> = Pair<T, T>
            $doubled
            interface A<out T>
            interface B<out T>
            class X<out T, out U> : A<T>, B<U>
            class Y<out T, out U> : A<T>, B<U>
            $SUPPRESS typealias Huge = Pair<Pair<DupLeaf<*>, D10<MutableList<Int>>>, MutableSet<Int>>
            $SUPPRESS typealias Big = $PAST_CAP
            fun <T> make(): T = error("unused")
            fun <T> second(x: B<T>): List<T> = error("unused")
            // Huge has 1024+ duplicate-index TypePositions before its trailing MutableSet<Int> at [1];
            // A's capped prefix must be discarded on overflow rather than hiding B's [1].
            fun overflowDupIndices(flag: Boolean) = second(
                if (flag) make<X<Big, $SUPPRESS Huge>>() else make<Y<Big, $SUPPRESS Huge>>(),
            )
        """
        val summary = exposedSummary(code, allowLocal = false)
        summary.size shouldBe 1
        summary.firstOrNull().orEmpty().startsWith("overflowDupIndices exposes ") shouldBe true
    }

    @Test
    fun `widening prefixes and narrowing positions align through intermediate classifiers`() {
        fun code(big: String) = """
            interface Swap<out A, out B>
            interface Flip<out A, out B> : Swap<B, A>
            interface Super<out P>
            class SubWiden<out T, out U> : Super<Flip<T, U>>
            class OtherWiden<out A, out B> : Super<Swap<A, B>>
            interface Base<out T>
            interface Reorder<out T, out U> : Base<U>
            class SubNarrow<out T, out U> : Super<Reorder<T, U>>
            $SUPPRESS typealias Big = $big
            fun <T> make(): T = error("unused")
            fun <A, B> firstSwap(s: Super<Swap<A, B>>): List<A> = error("unused")
            fun <A, B> secondSwap(s: Super<Swap<A, B>>): List<B> = error("unused")
            fun widenLeak(flag: Boolean) = firstSwap(
                if (flag) {
                    make<SubWiden<Big, $SUPPRESS Big>>()
                } else {
                    make<OtherWiden<$SUPPRESS Big, $SUPPRESS Big>>()
                },
            )
            fun widenCovered(flag: Boolean) = secondSwap(
                if (flag) {
                    make<SubWiden<Big, $SUPPRESS Big>>()
                } else {
                    make<OtherWiden<$SUPPRESS Big, Big>>()
                },
            )
            fun narrowExactLeak(flag: Boolean) = if (flag) {
                { _: Super<Base<MutableSet<Int>>> -> }
            } else {
                { _: SubNarrow<$SUPPRESS MutableList<Int>, $SUPPRESS MutableSet<Int>> -> }
            }
            fun narrowPrefixLeak(flag: Boolean) = if (flag) {
                { _: Super<Base<Big>> -> }
            } else {
                { _: SubNarrow<$SUPPRESS Big, $SUPPRESS Big> -> }
            }
        """
        fun names(big: String): List<String> =
            exposedSummary(code(big), allowLocal = false).map { it.substringBefore(EXPOSES) }
        names(BELOW_CAP) shouldBe listOf("widenLeak", "narrowExactLeak", "narrowPrefixLeak")
        names(PAST_CAP) shouldBe listOf("widenLeak", "narrowExactLeak", "narrowPrefixLeak")
        exposedSummary(code(PAST_CAP), allowLocal = false)
            .firstOrNull { it.startsWith("narrowExactLeak ") } shouldBe
            "narrowExactLeak exposes mutable collections at parameter 1 → argument 1"
    }

    @Test
    fun `star recovery preserves cross-bound exclusions, recursive routes, cutoffs, and sibling star bounds`() {
        fun validCode(big: String) = """
            interface Box<T>
            interface Box2<T>
            interface Box3<T>
            $SUPPRESS typealias Big = $big
            $SUPPRESS class KDeep<A, B>(val b: B) where B : Box<A>, B : Box2<Big>
            $SUPPRESS class KRootMut<A, B>(val b: B) where B : Box<A>, B : Box2<MutableList<Big>>
            $SUPPRESS class K3Cap<A1, A2, B>(val b: B) where
                B : Box<A1>,
                B : Box2<Pair<Big, Int>>,
                B : Box3<Pair<A2, Int>>
            $SUPPRESS class K3Exact<A1, A2, B>(val b: B) where
                B : Box<A1>,
                B : Box2<Pair<List<MutableSet<Int>>, Big>>,
                B : Box3<Pair<List<A2>, Int>>
            $SUPPRESS class K3Ancestor<A1, A2, B>(val b: B) where
                B : Box<A1>,
                B : Box2<Pair<A2, Int>>,
                B : Box3<Pair<MutableList<Big>, Int>>
            $SUPPRESS typealias WrapMutList = Pair<MutableList<Big>, Int>
            fun <T> make(): T = error("unused")
            fun <T> useBox(b: Box<T>): Box<T> = b
            fun <T> useBox3(b: Box3<T>): Box3<T> = b
            val deepDescendantLeak = useBox(
                make<KDeep<List<List<List<$SUPPRESS MutableList<Int>>>>, *>>().b,
            )
            val rootCollisionLeak = useBox(make<KRootMut<$SUPPRESS MutableList<Int>, *>>().b)
            val k3CapLeak = useBox3(make<K3Cap<String, List<$SUPPRESS MutableList<Int>>, *>>().b)
            val k3ExactLeak = useBox3(make<K3Exact<String, $SUPPRESS MutableList<Int>, *>>().b)
            val k3AncestorLeak = useBox(
                make<K3Ancestor<Pair<$SUPPRESS MutableList<Int>, Int>, String, *>>().b,
            )
            val unrelatedCastRootLeak = listOf(make<WrapMutList>().first as $SUPPRESS MutableSet<Int>)
        """
        fun cyclicCode(big: String) = """
            interface Box<T>
            interface Box2<T>
            interface Pair2<out F, out S> { val first: F; val second: S }
            interface OtherPair<out F, out S>
            $SUPPRESS typealias Big = $big
            $SUPPRESS class KRec<A, B> where B : Pair2<String, Box<A>>, B : KRec<MutableSet<Int>, *>, B : Box2<Big>
            $SUPPRESS class KCut<A, B : Pair2<KCut<A, *, *>, Box<A>>, C : Big>(val b: B)
            $SUPPRESS class KCutOther<A, B>(val b: B) where
                B : Pair2<KCutOther<A, *>, Box<A>>,
                B : OtherPair<OtherPair<Int, Big>, Big>
            class LoopCycle<A, X : Pair2<LoopCycle<A, *>, Box<A>>>(val x: X)
            $SUPPRESS class OuterCycle<A, B : LoopCycle<A, *>, C : Big>(val b: B)
            interface KRef<A, B> where B : Pair2<String, Box<MutableSet<Int>>>, B : KRef<A, *> { val b: B }
            fun <T> make(): T = error("unused")
            fun <F, S> firstOf(p: Pair2<F, S>): F = p.first
            fun <F, S> secondOf(p: Pair2<F, S>): S = p.second
            val recursiveOtherBoundLeak = listOf<KRec<$SUPPRESS MutableList<Int>, *>>()
            val cutoffLeak = secondOf(firstOf(make<KCut<$SUPPRESS MutableList<Int>, *, *>>().b).b)
            val cutoffOtherBoundLeak = secondOf(firstOf(make<KCutOther<$SUPPRESS MutableList<Int>, *>>().b).b)
            val cycleInProgressLeak = secondOf(firstOf(make<OuterCycle<$SUPPRESS MutableList<Int>, *, *>>().b.x).x)
            val refLeak = KRef<MutableList<Int>, *>::b
        """
        exposedSummary(validCode(PAST_CAP), allowLocal = false) shouldBe listOf(
            "deepDescendantLeak exposes mutable collections at argument 1 → argument 1 → argument 1 → argument 1",
            "rootCollisionLeak exposes mutable collections at argument 1",
            "k3CapLeak exposes mutable collections at argument 1 → argument 1 → argument 1",
            "k3ExactLeak exposes mutable collections at argument 1 → argument 1 → argument 1",
            "k3AncestorLeak exposes mutable collections at argument 1 → argument 1",
            "unrelatedCastRootLeak exposes mutable collections at argument 1",
        )
        exposedSummary(validCode(BELOW_CAP), allowLocal = false)
            .map { it.substringBefore(EXPOSES) }
            .containsAll(listOf("deepDescendantLeak", "k3CapLeak", "unrelatedCastRootLeak")) shouldBe true
        exposedSummary(cyclicCode(PAST_CAP), allowLocal = false, allowCompilationErrors = true) shouldBe listOf(
            "recursiveOtherBoundLeak exposes mutable collections at argument 1 → argument 1, " +
                "argument 1 → argument 2 → argument 2 → argument 1",
            "cutoffLeak exposes mutable collections at argument 1",
            "cutoffOtherBoundLeak exposes mutable collections at argument 1",
            "cycleInProgressLeak exposes mutable collections at argument 1",
            "refLeak exposes mutable collections at argument 1 → argument 2 → argument 2 → argument 1",
        )
        exposedSummary(cyclicCode(BELOW_CAP), allowLocal = false, allowCompilationErrors = true)
            .map { it.substringBefore(EXPOSES) }
            .containsAll(listOf("cutoffLeak", "cutoffOtherBoundLeak", "cycleInProgressLeak", "refLeak")) shouldBe true
    }

    @Test
    fun `star-projected generic aliases past 1024 occurrences and with nested stars keep explicit exclusions sound`() {
        val doubled = (2..11).joinToString("\n") { "typealias D$it<T> = P<D${it - 1}<T>, D${it - 1}<T>>" }
        val code = """
            |interface P<out F, out S> { val first: F; val second: S }
            |$SUPPRESS class M(private val xs: MutableList<Int>) : MutableList<Int> by xs
            |$SUPPRESS typealias Big = $PAST_CAP
            |interface Box<T>
            |interface Box2<T>
            |$SUPPRESS class KRoot<A, B>(val b: B) where B : Box<A>, B : Box2<Big>
            |class KPlain<A, B : Box<A>>(val b: B)
            |typealias D1<T> = P<T, T>
            |${doubled.replace("\n", "\n|")}
            |typealias WithStar<T, U> = P<D11<T>, List<U>>
            |typealias WithStarAndBig<T, U> = P<P<D11<T>, Big>, List<U>>
            |$SUPPRESS typealias AliasNestedStar<T, U> = Pair<KRoot<T, *>, List<U>>
            |typealias WrapPlainStar<T, U> = Pair<KPlain<T, U>, Int>
            |fun <T> make(): T = error("unused")
            |fun <T> useBox(b: Box<T>): Box<T> = b
            |val starredClean: WithStar<$SUPPRESS M, *>? = null
            |val overflowLeak = make<WithStarAndBig<$SUPPRESS M, *>>().first.first.second
            |val nestedStarAliasLeak = useBox(make<AliasNestedStar<$SUPPRESS M, *>>().first.b)
            |val wrapPlainVisible = listOf<WrapPlainStar<M, *>>()
            |val wrapPlainLeak = listOf<WrapPlainStar<$SUPPRESS M, *>>()
        """.trimMargin()
        fun reported(allowLocal: Boolean): List<String> =
            AvoidMutableCollections(TestConfig("allowPrivate" to allowLocal, "allowLocal" to allowLocal))
                .lintWithContext(env, code)
                .map { if (EXPOSES in it.message) it.message.substringBefore(EXPOSES) else it.entity.ktElement.text }
        val expected = listOf(
            "overflowLeak",
            "WithStarAndBig<@Suppress(\"AvoidMutableCollections\") M, *>",
            "nestedStarAliasLeak",
            "AliasNestedStar<@Suppress(\"AvoidMutableCollections\") M, *>",
            "M",
            "wrapPlainLeak",
        )
        reported(false) shouldBe expected
        reported(true) shouldBe expected
    }

    @Test
    fun `star-free arguments past 1024 nodes, function-value references past 64, and delegated property cap stay consistent`() {
        val cleanDoubled = (2..10).joinToString("\n") { "typealias C$it = P<C${it - 1}, C${it - 1}>" }
        val code = """
            |interface P<out F, out S> { val first: F; val second: S }
            |interface Box<T>
            |interface Box2<T>
            |interface Super<out T>
            |class Sub<out A, out B> : Super<B>
            |typealias C1 = P<Int, Int>
            |${cleanDoubled.replace("\n", "\n|")}
            |$SUPPRESS typealias Big = $PAST_CAP
            |$SUPPRESS typealias BigSub = Sub<Big, MutableList<Int>>
            |$SUPPRESS class KRoot<A, B>(val b: B) where B : Box<A>, B : Box2<Big>
            |typealias HugeCleanFirst<X> = Pair<Pair<C10, Big>, KRoot<X, *>>
            |$SUPPRESS class MutBigDelegate {
            |    operator fun getValue(thisRef: Any?, prop: Any?): MutableList<Big> = error("unused")
            |}
            |fun <T> make(): T = error("unused")
            |fun <T> useBox(b: Box<T>): Box<T> = b
            |val hugeCleanStarFree = useBox(make<HugeCleanFirst<$SUPPRESS MutableList<Int>>>().second.b)
            |fun fnRefPastCap(flag: Boolean) = if (flag) {
            |    fun(): BigSub = error("unused")
            |} else {
            |    fun(): Super<MutableList<Int>> = error("unused")
            |}
            |val delegatedCap by MutBigDelegate()
        """.trimMargin()
        val localFindings = AvoidMutableCollections(TestConfig("allowPrivate" to true, "allowLocal" to true))
            .lintWithContext(env, code)
        localFindings.any {
            it.message.withoutRenderedTypes() == "hugeCleanStarFree exposes mutable collections at argument 1"
        } shouldBe true
        localFindings.any { it.entity.ktElement.text == "BigSub" } shouldBe true
        localFindings.none { it.message.startsWith("fnRefPastCap exposes ") } shouldBe true
        val delegatedMessage = localFindings.single { it.message.startsWith("delegatedCap exposes ") }.message
        delegatedMessage.withoutRenderedTypes().substringAfter(" at ").split(", ").size shouldBe 64
    }

    // The findings on types written inside a declaration, named after that declaration.
    private fun writtenFindings(code: String, allowLocal: Boolean): List<String> =
        AvoidMutableCollections(TestConfig("allowPrivate" to allowLocal, "allowLocal" to allowLocal))
            .lintWithContext(env, code.trimIndent())
            .filterNot { EXPOSES in it.message }
            .map { finding ->
                val element = finding.entity.ktElement
                val owner = generateSequence(element.parent) { it.parent }
                    .filterIsInstance<KtNamedDeclaration>()
                    .mapNotNull { it.name }
                    .lastOrNull()
                "$owner: ${element.text}"
            }

    // An alias past 1,024 paths is searched only in part, so an unseen path counts as exposed. `Deep` reaches the
    // result only through its last path, after all those that `Any` hides. A result with no mutable position exposes
    // nothing, however long the alias is. The short class name keeps the JVM signatures legal.
    @Test
    fun `types written through aliases past the path cap still report in function value headers`() {
        val doubled = (2..12).joinToString("; ") { "typealias D$it<T> = P<D${it - 1}<T>, D${it - 1}<T>>" }
        val fiveSlots = (1..5).joinToString { "out T$it" }
        fun branches(name: String, written: String, widened: String) =
            "fun $name(flag: Boolean) = if (flag) fun(): $written = error(\"\") else fun(): $widened = error(\"\")"
        val code = """
            interface P<out F, out S>
            $SUPPRESS class M(private val xs: MutableList<Int>) : MutableList<Int> by xs
            typealias D1<T> = P<T, T>
            $doubled
            interface Super<out T>
            class Sub<out A, out B> : Super<B>
            typealias Rep<T> = Sub<T, T>
            class Sub5<$fiveSlots> : Super<T5>
            typealias Rep5<T> = Sub5<T, T, T, T, T>
            class Deep<out T> : Super<P<D11<T>, T>>
            interface In<in T>
            interface NarrowIn<in T> : In<Super<P<Any, T>>>
            $SUPPRESS typealias Tiny = D1<M>
            $SUPPRESS typealias Huge = D10<M>
            fun ten() = fun(x: D10<M>) { println(x) }
            fun eleven() = fun(x: D11<M>) { println(x) }
            fun twelve() = fun(x: D12<M>) { println(x) }
            fun nested() = fun(x: P<Int, List<D12<M>>>) { println(x) }
            ${branches("below", "Rep<D9<M>>", "Super<D9<M>>")}
            ${branches("past", "Rep<D10<M>>", "Super<D10<M>>")}
            ${branches("fewProbes", "Rep5<Tiny>", "Super<Tiny>")}
            ${branches("manyProbes", "Rep5<Huge>", "Super<Huge>")}
            ${branches("deepSupertype", "Deep<M>", "Super<P<Any, M>>")}
            fun narrowed(flag: Boolean) =
                if (flag) fun(x: In<Deep<M>>) { println(x) } else fun(x: NarrowIn<M>) { println(x) }
            ${branches("widened", "Rep5<Huge>", "Super<Any>")}
            ${branches("widenedPast", "Rep<D11<M>>", "Any")}
        """
        writtenFindings(code, allowLocal = true) shouldBe listOf(
            "ten: M",
            "eleven: M",
            "twelve: M",
            "nested: M",
            "below: M",
            "below: M",
            "past: M",
            "past: M",
            "fewProbes: Tiny",
            "fewProbes: Tiny",
            "manyProbes: Huge",
            "manyProbes: Huge",
            "deepSupertype: M",
            "deepSupertype: M",
            "narrowed: M",
            "narrowed: M",
        )
    }

    @Test
    fun `coverage split between branches and conjuncts is combined before it is dropped`() {
        fun code(big: String) = """
            interface A<out T>
            interface B<out T>
            class X<out T, out U> : A<T>, B<U>
            class Y<out T, out U> : A<T>, B<U>
            interface StarBox<out T> where T : A<Pair<Int, MutableList<Int>>>, T : B<$big>
            $SUPPRESS typealias Big = $big
            fun <T> make(): T = error("unused")
            fun <T> first(x: A<T>): List<T> = error("unused")
            fun <T> firstList(xs: List<A<T>>): List<T> = error("unused")
            fun split(flag: Boolean) = first(
                if (flag) {
                    make<X<MutableList<Int>, $SUPPRESS MutableSet<Int>>>()
                } else {
                    make<Y<$SUPPRESS MutableList<Int>, MutableSet<Int>>>()
                },
            )
            fun nestedSplit(flag: Boolean) = firstList(
                if (flag) {
                    make<List<X<MutableList<Int>, $SUPPRESS MutableSet<Int>>>>()
                } else {
                    make<List<Y<$SUPPRESS MutableList<Int>, MutableSet<Int>>>>()
                },
            )
            fun oneSide(flag: Boolean) = first(
                if (flag) {
                    make<X<MutableList<Int>, $SUPPRESS MutableSet<Int>>>()
                } else {
                    make<Y<MutableList<Int>, $SUPPRESS MutableSet<Int>>>()
                },
            )
            fun nestedOneSide(flag: Boolean) = firstList(
                when {
                    flag -> (make<List<X<MutableList<Int>, $SUPPRESS MutableSet<Int>>>>())
                    else -> make<List<Y<MutableList<Int>, $SUPPRESS MutableSet<Int>>>>()
                },
            )
            fun exactAndCapped(flag: Boolean) = firstList(
                if (flag) {
                    make<List<X<Pair<Int, MutableList<Int>>, Big>>>()
                } else {
                    make<List<Y<Pair<Int, MutableList<Int>>, Big>>>()
                },
            )
            fun starExactAndCapped() =
                make<List<StarBox<X<Pair<Int, MutableList<Int>>, Big>>>>() as $SUPPRESS List<StarBox<*>>
            fun splitLeak(flag: Boolean) = first(
                if (flag) {
                    make<X<$SUPPRESS MutableList<Int>, MutableSet<Int>>>()
                } else {
                    make<Y<$SUPPRESS MutableList<Int>, MutableSet<Int>>>()
                },
            )
            fun cappedLeak(flag: Boolean) = firstList(
                if (flag) {
                    make<List<X<Pair<Int, $SUPPRESS MutableList<Int>>, Big>>>()
                } else {
                    make<List<Y<Pair<Int, $SUPPRESS MutableList<Int>>, Big>>>()
                },
            )
            fun starLeak() =
                make<List<StarBox<X<Pair<Int, $SUPPRESS MutableList<Int>>, Big>>>>() as $SUPPRESS List<StarBox<*>>
        """
        fun reported(big: String) = exposedSummary(code(big), allowLocal = false).map { it.substringBefore(EXPOSES) }
        val leaks = listOf("splitLeak", "cappedLeak", "starLeak")
        listOf(BELOW_CAP, PAST_CAP).map(::reported) shouldBe listOf(leaks, leaks)
    }

    @Test
    fun `a recursion cutoff of one star bound keeps the other bounds covered`() {
        fun code(big: String) = """
            interface Box<T>
            interface Pair2<out F, out S> { val first: F; val second: S }
            interface OtherPair<out F, out S>
            $SUPPRESS typealias Big = $big
            $SUPPRESS class KCutOther<A, B>(val b: B) where
                B : Pair2<KCutOther<A, *>, Box<A>>,
                B : OtherPair<OtherPair<Int, Big>, Big>
            $SUPPRESS class KCutShared<A, B>(val b: B) where
                B : Pair2<KCutShared<A, *>, Box<A>>,
                B : OtherPair<OtherPair<Int, OtherPair<Int, List<MutableSet<Int>>>>, Big>
            fun <T> make(): T = error("unused")
            fun <F, S> firstOf(p: Pair2<F, S>): F = p.first
            fun <F, S> secondOf(p: Pair2<F, S>): S = p.second
            val cutOther = listOf<KCutOther<MutableList<Int>, *>>()
            val cutShared = listOf<KCutShared<MutableList<Int>, *>>()
            val cutOtherLeak = secondOf(firstOf(make<KCutOther<$SUPPRESS MutableList<Int>, *>>().b).b)
            val cutSharedLeak = secondOf(firstOf(make<KCutShared<$SUPPRESS MutableList<Int>, *>>().b).b)
        """
        // In `cutShared`, the written argument and the other bound's set share one path below the cutoff. Past the cap
        // that path stays uncovered, so the visible use repeats rather than hiding the suppressed one.
        fun reported(big: String, allowLocal: Boolean) =
            exposedSummary(code(big), allowLocal = allowLocal, allowCompilationErrors = true)
                .map { it.substringBefore(EXPOSES) }
        listOf(true, false).forEach { allowLocal ->
            reported(BELOW_CAP, allowLocal).filter { it.startsWith("cutOther") } shouldBe listOf("cutOtherLeak")
            reported(PAST_CAP, allowLocal) shouldBe listOf("cutShared", "cutOtherLeak", "cutSharedLeak")
        }
    }

    @Test
    fun `capped function value exposure handles transitive bounds, independent caps, and never grants coverage`() {
        val doubled = (2..11).joinToString("; ") { "typealias D$it<T> = P<D${it - 1}<T>, D${it - 1}<T>>" }
        val nineSlots = (1..9).joinToString { "out T$it" }
        val nineArgs = List(9) { "T" }.joinToString()
        val code = """
            interface P<out F, out S>
            interface Tag
            interface Super<out T>
            interface InI<in T>
            class C1<in T> : InI<T>, Tag
            class Sub<out A, out B> : Super<B>
            typealias Rep<T> = Sub<T, T>
            class Sub9<$nineSlots> : Super<T9>
            typealias Rep9<T> = Sub9<$nineArgs>
            typealias Drop<T> = Int
            class Deep<out T> : Super<P<D11<T>, T>>
            class DeepClean<out T> : Super<P<D11<T>, Nothing>>
            interface In<in T>
            interface NarrowIn<in T> : In<Super<P<Any, T>>>
            $SUPPRESS class M(private val xs: MutableList<Int>) : MutableList<Int> by xs
            typealias D1<T> = P<T, T>
            $doubled
            $SUPPRESS typealias Half = D9<M>
            $SUPPRESS typealias Huge = D10<M>
            $SUPPRESS typealias SupD11 = D11<M>
            interface StarHolder<A : $SUPPRESS SupD11, out B> where B : InI<A>, B : Tag
            fun <A : $SUPPRESS SupD11, B : A> chainedBound(flag: Boolean) =
                if (flag) fun(x: D11<M>) { println(x) } else fun(x: B) { println(x) }
            fun <U : $SUPPRESS SupD11, T : List<U>> nestedBound(flag: Boolean) =
                if (flag) fun(x: List<D11<M>>) { println(x) } else fun(x: T) { println(x) }
            fun starArgBound(flag: Boolean) =
                if (flag) {
                    fun(): StarHolder<in Nothing, C1<D11<M>>> = error("")
                } else {
                    fun(): StarHolder<in Nothing, *> = error("")
                }
            fun implicitCutOnly(flag: Boolean) =
                if (flag) fun(): Rep<Huge> = error("") else fun(): Super<Huge> = error("")
            fun probesOnly(flag: Boolean) =
                if (flag) fun(): Rep9<Half> = error("") else fun(): Super<Half> = error("")
            fun droppedOuter(flag: Boolean) =
                if (flag) fun(): Drop<D11<M>> = error("") else fun(): Super<M> = error("")
            fun droppedInner(flag: Boolean) =
                if (flag) fun(): D11<Drop<M>> = error("") else fun(): Super<M> = error("")
            fun droppedImplicit(flag: Boolean) =
                if (flag) fun(): Drop<Huge> = error("") else fun(): Super<M> = error("")
            fun cleanWidened(flag: Boolean) =
                if (flag) fun(): Deep<M> = error("") else fun(): Super<P<Any, Int>> = error("")
            fun cleanNarrowed(flag: Boolean) =
                if (flag) fun(x: In<Deep<M>>) { println(x) } else fun(x: NarrowIn<Int>) { println(x) }
            fun directMutable(flag: Boolean) =
                if (flag) fun(): D11<M> = error("") else fun(): Any = error("")
            fun capDoesNotCover(flag: Boolean) =
                if (flag) fun(x: In<DeepClean<M>>) { println(x) } else fun(x: NarrowIn<$SUPPRESS M>) { println(x) }
        """
        writtenFindings(code, allowLocal = true) shouldBe listOf(
            "chainedBound: M",
            "nestedBound: M",
            "starArgBound: M",
            "implicitCutOnly: Huge",
            "implicitCutOnly: Huge",
            "probesOnly: Half",
            "probesOnly: Half",
            "capDoesNotCover: M",
        )
        exposedSummary(code, allowLocal = true).map { it.substringBefore(EXPOSES) } shouldBe listOf("capDoesNotCover")
    }

    @Test
    fun `conjunct alignment covers bound references, identity wrappers, multi-branch targets, and captured bounds`() {
        val code = """
            interface A<out T> { fun getA(): List<T> = error("unused") }
            interface B<out T>
            class X<out T, out U> : A<T>, B<U>
            class Y<out T, out U> : A<T>, B<U>
            interface InvB<T>
            class InvX<out T, U> : A<T>, InvB<U>
            class InvY<out T, U> : A<T>, InvB<U>
            interface Marker
            interface Base<out T>
            class P1<out T> : Base<T>, Marker
            class P2<out T> : Base<T>, Marker
            interface StarBox<out T> where T : A<MutableList<Int>>, T : B<MutableSet<Int>>
            interface StarOwner<T : List<MutableSet<Int>>> {
                fun <Z> makeX(z: Z): InvX<Z, T> = error("unused")
                fun <Z> makeY(z: Z): InvY<Z, T> = error("unused")
            }
            fun <T> make(): T = error("unused")
            fun <T> first(x: A<T>): List<T> = error("unused")
            fun <T> firstList(xs: List<A<T>>): List<T> = error("unused")
            fun <T> firstBase(b: Base<A<T>>): List<T> = error("unused")
            fun <T> firstVararg(vararg xs: A<T>): List<T> = error("unused")
            fun <T> extractInvB(b: InvB<out T>): List<T> = error("unused")
            fun <T> join(a: T, b: T): T = a
            fun <T> hold(fn: () -> A<T>): () -> List<T> = error("unused")
            fun <T> A<T>.firstExt(): List<T> = error("unused")
            fun boundRefOneSide(flag: Boolean) = (
                if (flag) {
                    make<X<MutableList<Int>, $SUPPRESS MutableSet<Int>>>()
                } else {
                    make<Y<MutableList<Int>, $SUPPRESS MutableSet<Int>>>()
                }
            )::getA
            fun boundExtRefOneSide(flag: Boolean) = (
                if (flag) {
                    make<X<MutableList<Int>, $SUPPRESS MutableSet<Int>>>()
                } else {
                    make<Y<MutableList<Int>, $SUPPRESS MutableSet<Int>>>()
                }
            )::firstExt
            fun boundRefLeak(flag: Boolean) = (
                if (flag) {
                    make<X<$SUPPRESS MutableList<Int>, MutableSet<Int>>>()
                } else {
                    make<Y<$SUPPRESS MutableList<Int>, MutableSet<Int>>>()
                }
            )::getA
            fun oneSideRun(flag: Boolean) = first(
                run {
                    if (flag) {
                        make<X<MutableList<Int>, $SUPPRESS MutableSet<Int>>>()
                    } else {
                        make<Y<MutableList<Int>, $SUPPRESS MutableSet<Int>>>()
                    }
                },
            )
            fun oneSideAlso(flag: Boolean) = first(
                (if (flag) {
                    make<X<MutableList<Int>, $SUPPRESS MutableSet<Int>>>()
                } else {
                    make<Y<MutableList<Int>, $SUPPRESS MutableSet<Int>>>()
                }).also {},
            )
            fun oneSideWith(flag: Boolean) = first(
                with(
                    if (flag) {
                        make<X<MutableList<Int>, $SUPPRESS MutableSet<Int>>>()
                    } else {
                        make<Y<MutableList<Int>, $SUPPRESS MutableSet<Int>>>()
                    },
                ) { this },
            )
            fun oneSideLet(flag: Boolean) = first(
                (if (flag) {
                    make<X<MutableList<Int>, $SUPPRESS MutableSet<Int>>>()
                } else {
                    make<Y<MutableList<Int>, $SUPPRESS MutableSet<Int>>>()
                }).let { it },
            )
            fun nestedOneSideRun(flag: Boolean) = firstList(
                run {
                    if (flag) {
                        make<List<X<MutableList<Int>, $SUPPRESS MutableSet<Int>>>>()
                    } else {
                        make<List<Y<MutableList<Int>, $SUPPRESS MutableSet<Int>>>>()
                    }
                },
            )
            fun intersectionBranch(flag: Boolean) = firstBase(
                if (flag) {
                    join(
                        make<P1<X<MutableList<Int>, $SUPPRESS MutableSet<Int>>>>(),
                        make<P2<X<MutableList<Int>, $SUPPRESS MutableSet<Int>>>>(),
                    )
                } else {
                    make<Base<Y<$SUPPRESS MutableList<Int>, MutableSet<Int>>>>()
                },
            )
            fun multiBranchConjunctTarget(flag: Boolean) = (
                if (flag) {
                    make<X<MutableList<Int>, $SUPPRESS MutableSet<Int>>>()
                } else {
                    make<Y<$SUPPRESS MutableList<Int>, MutableSet<Int>>>()
                }
            ).also {}
            fun multiBranchStarTarget(flag: Boolean) = (
                if (flag) {
                    make<List<StarBox<X<MutableList<Int>, $SUPPRESS MutableSet<Int>>>>>()
                } else {
                    make<List<StarBox<Y<$SUPPRESS MutableList<Int>, MutableSet<Int>>>>>()
                }
            ) as $SUPPRESS List<StarBox<*>>
            fun spreadBranches(flag: Boolean) = firstVararg(
                *(if (flag) {
                    make<Array<X<MutableList<Int>, $SUPPRESS MutableSet<Int>>>>()
                } else {
                    make<Array<Y<MutableList<Int>, $SUPPRESS MutableSet<Int>>>>()
                }),
            )
            fun elvisBranches(opt: X<MutableList<Int>, $SUPPRESS MutableSet<Int>>?) = first(
                opt ?: make<Y<MutableList<Int>, $SUPPRESS MutableSet<Int>>>(),
            )
            fun tryBranches() = first(
                try {
                    make<X<MutableList<Int>, $SUPPRESS MutableSet<Int>>>()
                } catch (_: RuntimeException) {
                    make<Y<MutableList<Int>, $SUPPRESS MutableSet<Int>>>()
                },
            )
            fun callbackBranches(flag: Boolean) = hold {
                if (flag) {
                    make<X<MutableList<Int>, $SUPPRESS MutableSet<Int>>>()
                } else {
                    make<Y<MutableList<Int>, $SUPPRESS MutableSet<Int>>>()
                }
            }
            fun oneSideRunLeak(flag: Boolean) = first(
                run {
                    if (flag) {
                        make<X<$SUPPRESS MutableList<Int>, MutableSet<Int>>>()
                    } else {
                        make<Y<$SUPPRESS MutableList<Int>, MutableSet<Int>>>()
                    }
                },
            )
            fun capturedBoundLeak(flag: Boolean, $SUPPRESS owner: StarOwner<*>) = extractInvB(
                run {
                    if (flag) {
                        owner.makeX(make<List<MutableList<Int>>>())
                    } else {
                        owner.makeY(make<List<MutableList<Int>>>())
                    }
                },
            )
        """
        exposedSummary(code, allowLocal = false).map { it.substringBefore(EXPOSES) } shouldBe listOf(
            "boundRefLeak",
            "oneSideRunLeak",
            "capturedBoundLeak",
        )
    }

    @Test
    fun `star cutoff recovery stays sound on recursive written args, F-bounded stars, and nested cutoff stars`() {
        val code = """
            interface Box<out T>
            interface Pair2<out F, out S> { val first: F; val second: S }
            interface Pair3<out F, out S> { val first3: F; val second3: S }
            interface OtherPair<out F, out S>
            $SUPPRESS typealias Big = $PAST_CAP
            $SUPPRESS class RecArg<R>(val r: R) where R : Pair2<RecArg<*>, MutableList<Int>>
            $SUPPRESS class KCutRecArg<A, B>(val b: B) where
                B : Pair2<KCutRecArg<A, *>, A>,
                B : OtherPair<
                    OtherPair<Int, OtherPair<Int, OtherPair<OtherPair<OtherPair<OtherPair<Int, MutableSet<Int>>, Int>, Int>, Int>>>,
                    Big,
                >
            $SUPPRESS class KBoth<A, B>(val b: B) where
                B : Pair2<KBoth<A, *>, Box<A>>,
                B : Pair3<B, Int>,
                B : OtherPair<OtherPair<Int, List<MutableSet<Int>>>, Big>
            $SUPPRESS class M2<D>(val d: D) where
                D : Pair2<M1<Int, *>, Int>,
                D : OtherPair<OtherPair<Int, MutableSet<Int>>, Big>
            $SUPPRESS class M1<A, B>(val b: B) where
                B : Pair2<M2<*>, Box<A>>,
                B : OtherPair<Int, Big>
            fun <T> make(): T = error("unused")
            fun <F, S> firstOf(p: Pair2<F, S>): F = p.first
            fun <F, S> secondOf(p: Pair2<F, S>): S = p.second
            fun <F, S> firstOf3(p: Pair3<F, S>): F = p.first3
            fun <F, S> secondBox(p: Pair2<F, S>): Box<S> = error("unused")
            val recArgLeak = secondBox(
                firstOf(
                    secondOf(
                        firstOf(make<KCutRecArg<$SUPPRESS RecArg<*>, *>>().b).b,
                    ).r,
                ).r,
            )
            val fBoundedLeak = secondOf(firstOf3(make<KBoth<$SUPPRESS MutableList<Int>, *>>().b))
            val nestedCutoff = listOf<M1<MutableList<Int>, *>>()
        """
        listOf(true, false).forEach { allowLocal ->
            exposedSummary(code, allowLocal = allowLocal, allowCompilationErrors = true)
                .map { it.substringBefore(EXPOSES) } shouldBe listOf("recArgLeak", "fBoundedLeak")
        }
    }

    // `mutableArguments` lists a type parameter with a mutable bound as a position of its own, so that bound alone
    // does not make the other conjuncts give up their coverage. Positions inside its bound still do, since they are
    // not listed and the argument of `firstOfList` reaches them.
    @Test
    fun `a type parameter with a mutable bound keeps the other conjuncts covered`() {
        val code = """
            interface A<out T>
            interface B2<out T, out U>
            interface X2<out T, out U> : A<T>, B2<Int, U>
            interface Y2<out T, out U> : A<T>, B2<Int, U>
            interface X<out T, out U> : A<T>, B2<U, Int>
            interface Y<out T, out U> : A<T>, B2<U, Int>
            fun <T> make(): T = error("unused")
            fun <E> firstOfList(x: A<List<E>>): List<E> = error("unused")
            fun <T : MutableList<Int>> direct(flag: Boolean) {
                val directBound = if (flag) make<X2<T, MutableSet<Int>>>() else make<Y2<T, MutableSet<Int>>>()
            }
            fun <U : MutableList<Int>, T : U> chained(flag: Boolean) {
                val chainedBound = if (flag) make<X2<T, MutableSet<Int>>>() else make<Y2<T, MutableSet<Int>>>()
            }
            fun <T : $SUPPRESS List<MutableSet<Int>>> nestedLeak(flag: Boolean) = firstOfList(
                if (flag) make<X<T, List<MutableSet<Int>>>>() else make<Y<T, List<MutableSet<Int>>>>(),
            )
            fun <T : $SUPPRESS MutableList<MutableSet<Int>>> mutableNestedLeak(flag: Boolean) = firstOfList(
                if (flag) make<X<$SUPPRESS T, List<MutableSet<Int>>>>() else make<Y<$SUPPRESS T, List<MutableSet<Int>>>>(),
            )
        """
        listOf(true, false).forEach { allowLocal ->
            exposedSummary(code, allowLocal = allowLocal).map { it.substringBefore(EXPOSES) } shouldBe
                listOf("nestedLeak", "mutableNestedLeak")
        }
    }

    // A narrowed input that reorders a type parameter with a mutable bound inside a contravariant parent. A written `T`
    // covers the result just as a written `MutableList<Long>` does, and a suppressed one leaves it reported.
    @Test
    fun `a narrowed input reordering a type parameter with a mutable bound covers only what is written`() {
        val code = """
            interface In<in T>
            open class Parent<A, B>
            class Reordered<A, B> : Parent<B, A>()
            class ReorderedChild<U> : In<Parent<Long, U>>
            class Holder<T : $SUPPRESS MutableList<Long>> {
                private val handler = { items: ReorderedChild<T> -> items.hashCode() }
                fun written(flag: Boolean) = if (flag) {
                    { items: In<Reordered<T, Long>> -> items.hashCode() }
                } else handler
                fun suppressedLeak(flag: Boolean) = if (flag) {
                    { items: In<Reordered<$SUPPRESS T, Long>> -> items.hashCode() }
                } else handler
            }
        """
        writtenFindings(code, allowLocal = true) shouldBe listOf("Holder: T")
        exposedSummary(code, allowLocal = true).map { it.substringBefore(EXPOSES) } shouldBe listOf("suppressedLeak")
    }

    // `Poly`'s star repeats on every path, but its bounds hold no mutable position, so cutting it hides nothing.
    // Whether an earlier declaration already showed `Poly<Box<String>, *>` is clean must not change the findings.
    @Test
    fun `a clean recursive star argument is covered whatever was checked before it`() {
        fun code(above: String, below: String) = """
            interface Box<out T>
            interface Pair2<out F, out S> { val first: F; val second: S }
            interface OtherPair<out F, out S>
            $SUPPRESS typealias Big = $PAST_CAP
            class Poly<A, N> where N : Pair2<Poly<Box<A>, *>, Int>
            $SUPPRESS class K3<A, B>(val b: B) where
                B : Pair2<K3<A, *>, Box<A>>,
                B : OtherPair<OtherPair<Int, Big>, Big>
            fun <T> make(): T = error("unused")
            fun <F, S> firstOf(p: Pair2<F, S>): F = p.first
            fun <F, S> secondOf(p: Pair2<F, S>): S = p.second
            $above
            val dup = listOf<K3<Poly<String, *>, *>>()
            val leak = secondOf(firstOf(make<K3<$SUPPRESS MutableList<Int>, *>>().b).b)
            val polyLeak = listOf<K3<Poly<$SUPPRESS MutableList<Int>, *>, *>>()
            $below
        """
        val warm = "val warm = listOf<Poly<Box<String>, *>>()"
        listOf(true, false).forEach { allowLocal ->
            listOf(code("", ""), code(warm, ""), code("", warm)).forEach { snippet ->
                exposedSummary(snippet, allowLocal = allowLocal, allowCompilationErrors = true)
                    .map { it.substringBefore(EXPOSES) } shouldBe listOf("leak", "polyLeak")
            }
        }
    }

    // Java permits expansive recursive star bounds without compilation errors; verify clean recursive Java stars stay
    // covered regardless of declaration order while mutable ones still report.
    @Test
    fun `a Java-declared recursive star argument is covered whatever was checked before it`(
        @TempDir tempDir: Path,
    ) {
        val jarPath = compileJavaFixture(
            env = env,
            directory = tempDir,
            className = "RecStarFixtures",
            source = """
                package fixture;
                public final class RecStarFixtures {
                    public interface Marker {}
                    public interface Box<T> {}
                    public interface Pair2<F, S> { F first(); S second(); }
                    public interface OtherPair<F, S> {}
                    public static final class Poly<A, N extends Pair2<Poly<Box<A>, ?>, Marker>> {}
                    public static final class K3<A, B extends Pair2<K3<A, ?, C>, Box<A>> & OtherPair<OtherPair<Marker, C>, C>, C> {
                        public B b;
                    }
                }
            """.trimIndent(),
        )
        fun code(above: String, below: String) = """
            import fixture.RecStarFixtures
            $SUPPRESS class MutList(private val d: MutableList<Int>) : MutableList<Int> by d
            $SUPPRESS typealias Big = $PAST_CAP
            $SUPPRESS typealias BigK3<A> = RecStarFixtures.K3<A, *, Big>
            fun <T> make(): T = error("unused")
            fun <F, S> firstOf(p: RecStarFixtures.Pair2<F, S>): F = p.first()
            fun <F, S> secondOf(p: RecStarFixtures.Pair2<F, S>): S = p.second()
            $above
            val dup = listOf<BigK3<RecStarFixtures.Poly<RecStarFixtures.Marker, *>>>()
            val leak = secondOf(
                firstOf(make<BigK3<$SUPPRESS MutList>>().b).b,
            )
            val explicitBigLeak = secondOf(
                firstOf(make<RecStarFixtures.K3<$SUPPRESS MutList, *, Big>>().b).b,
            )
            val polyLeak = listOf<BigK3<RecStarFixtures.Poly<$SUPPRESS MutList, *>>>()
            $below
        """.trimIndent()
        val warm = "val warm = listOf<RecStarFixtures.Poly<RecStarFixtures.Box<RecStarFixtures.Marker>, *>>()"
        val settings = LanguageVersionSettingsImpl.DEFAULT
        listOf(true, false).forEach { allowLocal ->
            listOf(code("", ""), code(warm, ""), code("", warm)).forEach { snippet ->
                val rule = AvoidMutableCollections(TestConfig("allowPrivate" to allowLocal, "allowLocal" to allowLocal))
                val findings = KotlinAnalysisApiEngine().use { engine ->
                    val file = engine.compile(
                        snippet,
                        emptyList(),
                        env.javaSourceRoots,
                        env.jvmClasspathRoots + listOf(jarPath),
                        false,
                        settings,
                    )
                    rule.visitFile(file, settings)
                }
                findings
                    .filter { EXPOSES in it.message }
                    .map { it.message.substringBefore(EXPOSES) } shouldBe listOf("leak", "explicitBigLeak", "polyLeak")
            }
        }
    }

    // Valid Kotlin F-bounded stars, non-recursive site-projected stars, and multi-bound star sibling propagation
    // must keep leaks reported while leaving clean arguments covered regardless of declaration order.
    @Test
    fun `valid F-bounded stars, site-projected stars, and multi-bound star siblings keep coverage sound`() {
        fun code(above: String, below: String) = """
            interface Box<out T>
            interface Pair2<out F, out S> { val first: F; val second: S }
            interface OtherPair<out F, out S>
            $SUPPRESS typealias Big = $PAST_CAP
            interface Self<A, S : Self<A, S>> { val a: A; val next: S }
            $SUPPRESS class KValid<A, B>(val b: B) where
                B : Pair2<A, Int>,
                B : OtherPair<OtherPair<Int, OtherPair<Int, OtherPair<MutableSet<Int>, Int>>>, Big>
            interface StarOwner<T : $SUPPRESS List<MutableSet<Int>>> {
                fun makeKNonRec(): KNonRec<NonRec<T, *>, *> = error("unused")
            }
            class NonRec<A, N>(val n: N) where N : Pair2<Box<A>, Int>
            $SUPPRESS class KNonRec<A, B>(val b: B) where
                B : Pair2<A, Int>,
                B : OtherPair<OtherPair<Int, OtherPair<Box<List<MutableSet<Int>>>, Int>>, Big>
            class Multi<A, B, C>(val b: B) where B : Pair2<Box<A>, Int>, B : OtherPair<C, Int>
            class CleanMulti<A, B, C>(val b: B) where B : Pair2<A, Int>, B : OtherPair<C, Int>
            fun <T> make(): T = error("unused")
            fun <X> pass(x: X): X = x
            fun <T> boxOf(x: T): Box<T> = error("unused")
            fun <F, S> firstOf(p: Pair2<F, S>): F = p.first
            fun <F, S> otherFirstOf(p: OtherPair<F, S>): F = error("unused")
            fun <E> idBoxList(xs: Box<List<E>>): Box<List<E>> = xs
            $SUPPRESS val owner: StarOwner<*> = error("unused")
            $above
            val validFBoundClean = listOf<KValid<Self<String, *>, *>>()
            val validFBoundLeak = boxOf(firstOf(make<KValid<Self<$SUPPRESS MutableList<Int>, *>, *>>().b).next.next.a)
            val nonRecClean = listOf<KNonRec<NonRec<String, *>, *>>()
            val nonRecProjectedLeak = idBoxList(firstOf(firstOf(pass<_>(owner.makeKNonRec()).b).n))
            val multiClean = boxOf(otherFirstOf(make<CleanMulti<String, *, MutableList<Int>>>().b))
            val multiLeak = firstOf(make<Multi<$SUPPRESS MutableSet<Int>, *, Big>>().b)
            $below
        """
        val warm = "val warm = listOf<Self<String, *>>()"
        listOf(true, false).forEach { allowLocal ->
            listOf(code("", ""), code(warm, ""), code("", warm)).forEach { snippet ->
                exposedSummary(snippet, allowLocal = allowLocal).map { it.substringBefore(EXPOSES) } shouldBe
                    listOf("validFBoundLeak", "nonRecProjectedLeak", "multiLeak")
            }
        }
    }

    // Recursive stars with site-projected arguments (`Poly<out ..., *>`), ancestor cycles (`Self2`, `RecArg`), and
    // variance-changing bounds (`Swap<in Nothing, *>`) must keep leaks reported and stay independent of cache order.
    @Test
    fun `recursive stars with site projections, ancestor cycles, and variance changes stay sound and order-independent`() {
        fun code(above: String, below: String) = """
            interface Box<out T>
            interface Pair2<out F, out S> { val first: F; val second: S }
            interface OtherPair<out F, out S>
            $SUPPRESS typealias Big = $PAST_CAP
            interface StarOwner<T : $SUPPRESS List<MutableSet<Int>>> {
                fun makeKPoly(): KPoly<Poly<T, *>, *> = error("unused")
            }
            class Poly<A, N>(val a: A, val n: N) where N : Pair2<Poly<Box<A>, *>, Int>
            $SUPPRESS class KPoly<A, B>(val b: B) where
                B : Pair2<A, Int>,
                B : OtherPair<OtherPair<Int, OtherPair<OtherPair<Box<List<MutableSet<Int>>>, Int>, Int>>, Big>
            class Self2<A, N>(val a: A, val n: N) where N : Pair2<Self2<A, *>, Int>
            $SUPPRESS class RecArg<R>(val r: R) where R : Pair2<RecArg<*>, MutableList<Int>>
            $SUPPRESS class KSelf<A, B>(val b: B) where
                B : Pair2<A, Int>,
                B : OtherPair<OtherPair<Int, OtherPair<OtherPair<MutableSet<Int>, Int>, Int>>, Big>
            $SUPPRESS class KNoCut<A, B>(val b: B) where B : Pair2<A, Int>, B : OtherPair<Big, Big>
            $SUPPRESS class Swap<A : MutableList<Int>, N>(val n: N) where N : Pair2<Swap<in Nothing, *>, A>
            class Holder<H : Swap<Nothing, *>>(val h: H)
            $SUPPRESS class K3Rev<B, A>(val b: B) where B : OtherPair<Big, Big>, B : Pair2<A, Int>
            fun <T> make(): T = error("unused")
            fun <X> pass(x: X): X = x
            fun <F, S> firstOf(p: Pair2<F, S>): F = p.first
            fun <T> boxOf(x: T): Box<T> = error("unused")
            fun <F, S> secondBox(p: Pair2<F, S>): Box<S> = error("unused")
            fun <E> idBoxList(xs: Box<List<E>>): Box<List<E>> = xs
            $SUPPRESS val owner: StarOwner<*> = error("unused")
            $above
            val polyClean = listOf<KPoly<Poly<String, *>, *>>()
            val polyCapturedLeak = idBoxList(firstOf(firstOf(pass<_>(owner.makeKPoly()).b).n).a)
            val cleanSelf = listOf<KSelf<Self2<String, *>, *>>()
            val selfCycleLeak = boxOf(firstOf(firstOf(make<KSelf<Self2<$SUPPRESS MutableList<Int>, *>, *>>().b).n).a)
            val recArgLeak = secondBox(firstOf(firstOf(make<KNoCut<$SUPPRESS RecArg<*>, *>>().b).r).r)
            val swapDup = listOf<K3Rev<*, Box<Swap<Nothing, *>>>>()
            val swapLeak = secondBox(firstOf(firstOf(make<KNoCut<Holder<*>, *>>().b).h.n).n)
            $below
        """
        val warm = "val warm = listOf<Swap<Nothing, *>>()"
        listOf(true, false).forEach { allowLocal ->
            listOf(code("", ""), code(warm, ""), code("", warm)).forEach { snippet ->
                exposedSummary(snippet, allowLocal = allowLocal, allowCompilationErrors = true)
                    .map { it.substringBefore(EXPOSES) } shouldBe
                    listOf("polyCapturedLeak", "selfCycleLeak", "recArgLeak", "swapDup", "swapLeak")
            }
        }
    }

    // Exercises `fallbackSingleMatch` and `UninspectedBoundFinder`'s nested-bound check: when `T` is a mutable
    // type parameter whose bound contains another mutable position (directly or through a chained parameter `U`),
    // `fallbackSingleMatch` must still reject crediting `T` from a contravariantly narrowed branch.
    @Test
    fun `nested mutable positions inside a mutable type-parameter bound still drop fallback coverage`() {
        val code = """
            interface In<in T>
            open class ParentIn<A, in B>
            class ReorderedIn<in A, B> : ParentIn<B, A>()
            class ReorderedChildIn<U> : In<ParentIn<Long, U>>
            class FallbackNestedHolder<T : $SUPPRESS MutableList<MutableSet<Int>>> {
                private val handler = { items: ReorderedChildIn<T> -> items.hashCode() }
                fun fallbackNestedLeak(flag: Boolean) = if (flag) {
                    { items: In<ReorderedIn<List<MutableSet<Int>>, Long>> -> items.hashCode() }
                } else handler
            }
            class FallbackNestedParamHolder<U : $SUPPRESS List<MutableSet<Int>>, T : $SUPPRESS MutableList<U>> {
                private val handler = { items: ReorderedChildIn<T> -> items.hashCode() }
                fun fallbackNestedParamLeak(flag: Boolean) = if (flag) {
                    { items: In<ReorderedIn<List<List<MutableSet<Int>>>, Long>> -> items.hashCode() }
                } else handler
            }
            class FallbackDirectHolder<T : $SUPPRESS MutableList<Int>> {
                private val handler = { items: ReorderedChildIn<T> -> items.hashCode() }
                fun fallbackDirectCovered(flag: Boolean) = if (flag) {
                    { items: In<ReorderedIn<T, Long>> -> items.hashCode() }
                } else handler
                fun fallbackDirectLeak(flag: Boolean) = if (flag) {
                    { items: In<ReorderedIn<List<Int>, Long>> -> items.hashCode() }
                } else handler
            }
        """
        listOf(true, false).forEach { allowLocal ->
            exposedSummary(code, allowLocal = allowLocal).map { it.substringBefore(EXPOSES) } shouldBe
                listOf("fallbackNestedLeak", "fallbackNestedParamLeak", "fallbackDirectLeak")
        }
    }

    // Covers suppressed type parameters, multi-bound type parameters, definitely non-null `T & Any`, and
    // qualified non-identity callbacks (`ifEmpty`) whose reported sites live only in their receiver.
    @Test
    fun `type-parameter bounds and receiver-only callbacks preserve shared conjunct coverage`() {
        val code = """
            interface A<out T> : Collection<Int>
            interface B2<out T, out U>
            interface X2<out T, out U> : A<T>, B2<Int, U>
            interface Y2<out T, out U> : A<T>, B2<Int, U>
            interface X<out T, out U> : A<T>, B2<U, Int>
            interface Y<out T, out U> : A<T>, B2<U, Int>
            fun <T> make(): T = error("unused")
            fun emptyX(): X<Nothing, Nothing> = error("unused")
            fun <T> first(x: A<T>): List<T> = error("unused")
            fun <T : $SUPPRESS MutableList<Int>> suppressedDirect(flag: Boolean) {
                val suppressed = if (flag) make<X2<$SUPPRESS T, MutableSet<Int>>>() else make<Y2<$SUPPRESS T, MutableSet<Int>>>()
                suppressed.hashCode()
            }
            fun <T : $SUPPRESS MutableList<Int>> collidingLeak(flag: Boolean) = first(
                if (flag) make<X<$SUPPRESS T, MutableSet<Int>>>() else make<Y<$SUPPRESS T, MutableSet<Int>>>(),
            )
            fun <T> multiBoundClean(flag: Boolean) where T : MutableList<Int>, T : CharSequence {
                val clean = if (flag) make<X2<T, MutableSet<Int>>>() else make<Y2<T, MutableSet<Int>>>()
                clean.hashCode()
            }
            fun <T : MutableList<Int>?> dnnClean(flag: Boolean) {
                val clean = if (flag) make<X2<T & Any, MutableSet<Int>>>() else make<Y2<T & Any, MutableSet<Int>>>()
                clean.hashCode()
            }
            fun withIfEmpty(flag: Boolean) = first(
                (if (flag) make<X<MutableList<Int>, $SUPPRESS MutableSet<Int>>>() else make<Y<MutableList<Int>, $SUPPRESS MutableSet<Int>>>())
                    .ifEmpty { emptyX() },
            )
            fun withIfEmptyLeak(flag: Boolean) = first(
                (if (flag) make<X<$SUPPRESS MutableList<Int>, $SUPPRESS MutableSet<Int>>>() else make<Y<$SUPPRESS MutableList<Int>, $SUPPRESS MutableSet<Int>>>())
                    .ifEmpty { emptyX() },
            )
        """
        exposedSummary(code, allowLocal = false) shouldBe listOf(
            "suppressed exposes mutable collections at argument 1",
            "collidingLeak exposes mutable collections at argument 1",
            "withIfEmptyLeak exposes mutable collections at argument 1",
        )
        exposedSummary(code, allowLocal = true) shouldBe listOf(
            "collidingLeak exposes mutable collections at argument 1",
            "withIfEmpty exposes mutable collections at argument 1",
            "withIfEmptyLeak exposes mutable collections at argument 1",
        )
    }

    // Two written arguments can reach the same position of a star through different bounds. They cover it together,
    // and a hidden one still leaves it reported.
    @Test
    fun `written arguments on different bounds of one star cover their shared position together`() {
        val code = """
            interface Pair2<out F, out S>
            interface OtherPair<out F, out S>
            class Multi<A, B, C> where B : Pair2<A, Int>, B : OtherPair<C, Int>
            fun <T> make(): T = error("unused")
            val covered = listOf(make<Multi<MutableList<Int>, *, MutableSet<Int>>>())
            val firstHidden = listOf(make<Multi<$SUPPRESS MutableList<Int>, *, MutableSet<Int>>>())
            val secondHidden = listOf(make<Multi<MutableList<Int>, *, $SUPPRESS MutableSet<Int>>>())
            val reference = Multi<MutableList<Int>, *, MutableSet<Int>>::hashCode
            val hiddenReference = Multi<MutableList<Int>, *, $SUPPRESS MutableSet<Int>>::hashCode
        """
        val star = "argument 1 → argument 2 → argument 1"
        val parameterStar = "parameter 1 → argument 2 → argument 1"
        listOf(true, false).forEach { allowLocal ->
            exposedSummary(code, allowLocal = allowLocal) shouldBe listOf(
                "firstHidden exposes mutable collections at argument 1 → argument 1, $star, $star",
                "secondHidden exposes mutable collections at $star, $star, argument 1 → argument 3",
                "hiddenReference exposes mutable collections at $parameterStar, $parameterStar, parameter 1 → argument 3",
            )
        }
    }

    // A projected argument stays a parameter in the star's bounds. It hides a position only when those bounds use the
    // parameter and the argument itself is not covered.
    @Test
    fun `a projected argument beside a star only blocks coverage it could hide`() {
        val code = """
            class Box<out T>(val value: T)
            interface Pair2<out F, out S> { val first: F; val second: S }
            interface OtherPair<out F, out S>
            interface A<out T>
            interface B2<out T, out U>
            interface X2<out T, out U> : A<T>, B2<Int, U>
            interface Y2<out T, out U> : A<T>, B2<Int, U>
            class Uses<A, N>(val n: N) where N : Pair2<A, Int>
            class UsesThrough<A, N, M>(val n: N) where N : Pair2<M, Int>, M : Pair2<A, Int>
            class Apart<P, C, B>(val b: B) where B : Pair2<P, Int>, B : OtherPair<Int, C>
            class Shared<P, C, B>(val b: B) where B : Pair2<P, Int>, B : OtherPair<C, Int>
            fun <T> make(): T = error("unused")
            fun <F, S> firstOf(p: Pair2<F, S>): F = p.first
            fun <F, S> firstBox(p: Pair2<F, S>): Box<F> = Box(p.first)
            val unusedParameter = listOf(make<Apart<MutableMap<out MutableList<Int>, *>, MutableSet<Int>, *>>())
            val visibleArgument = listOf(make<Apart<Uses<out MutableList<Int>, *>, MutableSet<Int>, *>>())
            val visibleSibling = listOf(make<Shared<out MutableList<Int>, MutableSet<Int>, *>>())
            fun conjuncts(flag: Boolean) {
                val local = if (flag) {
                    make<X2<MutableMap<out MutableList<Int>, *>, MutableSet<Int>>>()
                } else {
                    make<Y2<MutableMap<out MutableList<Int>, *>, MutableSet<Int>>>()
                }
                local.hashCode()
            }
            val hiddenLeak = firstBox(
                firstOf(
                    make<Shared<
                        Uses<out $SUPPRESS MutableList<Int>, *>,
                        Pair2<Int, Pair2<MutableSet<Int>, Int>>,
                        *,
                    >>().b,
                ).n,
            )
            val hiddenThroughLeak = firstBox(
                firstOf(
                    firstOf(
                        make<Shared<
                            UsesThrough<out $SUPPRESS MutableList<Int>, *, *>,
                            Pair2<Int, Pair2<Pair2<MutableSet<Int>, Int>, Int>>,
                            *,
                        >>().b,
                    ).n,
                ),
            )
            val hiddenSiblingLeak = firstBox(make<Shared<out $SUPPRESS MutableList<Int>, MutableSet<Int>, *>>().b)
        """
        listOf(true, false).forEach { allowLocal ->
            exposedSummary(code, allowLocal = allowLocal) shouldBe listOf(
                "hiddenLeak exposes mutable collections at argument 1",
                "hiddenThroughLeak exposes mutable collections at argument 1",
                "hiddenSiblingLeak exposes mutable collections at argument 1",
            )
        }
    }

    // The argument replaces its parameter, so only what is written there counts, not what the parameter's bound allows.
    @Test
    fun `a written argument covers a star whatever the declared bound of its parameter holds`() {
        val code = """
            interface Pair2<out F, out S>
            interface OtherPair<out F, out S>
            class Nested<A : List<MutableList<Int>>, B> where B : Pair2<A, Int>, B : OtherPair<A, Int>
            fun <T> make(): T = error("unused")
            val covered = listOf(make<Nested<List<MutableList<Int>>, *>>())
            val hidden = listOf(make<Nested<List<$SUPPRESS MutableList<Int>>, *>>())
        """
        val star = "argument 1 → argument 2 → argument 1 → argument 1"
        listOf(true, false).forEach { allowLocal ->
            exposedSummary(code, allowLocal = allowLocal) shouldBe listOf(
                "hidden exposes mutable collections at argument 1 → argument 1 → argument 1, $star, $star",
            )
        }
    }

    // `S` is itself mutable, so it is listed where the search stops. What lies below only blocks coverage from there on.
    @Test
    fun `a recursive star with a mutable self-bound lists its parameter and keeps unrelated coverage`() {
        val code = """
            class Box<out T>(val value: T)
            interface Pair2<out F, out S> { val first: F; val second: S }
            interface OtherPair<out F, out S>
            $SUPPRESS class Node<S : MutableList<S>>(val s: S)
            class Apart<P, C, B>(val b: B) where B : Pair2<P, Int>, B : OtherPair<Int, C>
            class Shared<P, C, B>(val b: B) where B : Pair2<P, Int>, B : OtherPair<C, Int>
            fun <T> make(): T = error("unused")
            fun <F, S> firstOf(p: Pair2<F, S>): F = p.first
            fun <E> elementBox(xs: List<E>): Box<E> = error("unused")
            val listed = listOf(make<$SUPPRESS Node<*>>())
            val unrelated = listOf(make<Apart<Node<*>, MutableSet<Int>, *>>())
            val belowCutoff = elementBox(
                firstOf(
                    make<Shared<
                        $SUPPRESS Node<*>,
                        Pair2<Pair2<Pair2<MutableSet<Int>, Int>, Int>, Int>,
                        *,
                    >>().b,
                ).s[0],
            )
        """
        listOf(true, false).forEach { allowLocal ->
            exposedSummary(code, allowLocal = allowLocal) shouldBe listOf(
                "listed exposes mutable collections at argument 1 → argument 1, argument 1 → argument 1 → argument 1",
                "belowCutoff exposes mutable collections at argument 1",
            )
        }
    }

    // `Swap<Nothing, *>` lists no mutable position but hides one below its repeated star, and `Nest`'s inner occurrence
    // has a projected argument of its own. Neither may be taken for clean on the strength of the first occurrence.
    @Test
    fun `every occurrence of a type that hides a mutable position blocks coverage below it`() {
        val code = """
            class Box<out T>(val value: T)
            interface Pair2<out F, out S> { val first: F; val second: S }
            interface OtherPair<out F, out S>
            $SUPPRESS class Swap<A : MutableList<Int>, N>(val n: N) where N : Pair2<Swap<in Nothing, *>, A>
            class Shared<P, C, B>(val b: B) where B : Pair2<P, Int>, B : OtherPair<C, Int>
            class Nest<A : $SUPPRESS MutableList<Int>, B, C>(val b: B) where
                B : Pair2<Nest<in Nothing, *, *>, A>,
                B : OtherPair<C, Int>
            fun <T> make(): T = error("unused")
            fun <F, S> firstOf(p: Pair2<F, S>): F = p.first
            fun <F, S> secondOf(p: Pair2<F, S>): S = p.second
            fun <F, S> secondBox(p: Pair2<F, S>): Box<S> = Box(p.second)
            val repeatedLeak = secondBox(
                firstOf(
                    secondOf(
                        firstOf(
                            make<Shared<
                                Pair2<Swap<Nothing, *>, Swap<Nothing, *>>,
                                Pair2<Int, Pair2<Int, Pair2<Pair2<Int, Pair2<Int, MutableSet<Int>>>, Int>>>,
                                *,
                            >>().b,
                        ),
                    ).n,
                ).n,
            )
            val nestedLeak = secondBox(
                firstOf(make<Nest<MutableList<Int>, *, Pair2<Int, Pair2<Int, MutableSet<Int>>>>>().b).b,
            )
        """
        listOf(true, false).forEach { allowLocal ->
            exposedSummary(code, allowLocal = allowLocal, allowCompilationErrors = true) shouldBe listOf(
                "repeatedLeak exposes mutable collections at argument 1",
                "nestedLeak exposes mutable collections at argument 1",
            )
        }
    }

    // Checking a hidden subtree walks it without tracking cutoffs. What that walk takes for clean can still hide a
    // mutable position, here below `Box<S>` and below the inner `Nest`. Clean counterparts keep their coverage.
    @Test
    fun `a type a plain walk takes for clean still blocks coverage where a tracking walk cuts it off`() {
        val code = """
            class Box<out T>(val value: T)
            interface Pair2<out F, out S> { val first: F; val second: S }
            interface OtherPair<out F, out S>
            class Shared<P, C, B>(val b: B) where B : Pair2<P, Int>, B : OtherPair<C, Int>
            class Node<S : Pair2<Box<S>, $SUPPRESS MutableList<Int>>>(val s: S)
            class CleanNode<S : Pair2<Box<S>, Int>>(val s: S)
            class Wrap<X, Y>(val x: X, val y: Y)
            class Nest<A : $SUPPRESS MutableList<Int>, B, C, E>(val b: B, val e: E) where
                B : Pair2<Wrap<out Box<Nest<in Nothing, Nothing, Nothing, *>>, *>, A>,
                B : OtherPair<C, Int>,
                E : Pair2<Int, A>
            class CleanNest<A, B, C, E>(val b: B, val e: E) where
                B : Pair2<Wrap<out Box<CleanNest<in Nothing, Nothing, Nothing, *>>, *>, A>,
                B : OtherPair<C, Int>,
                E : Pair2<Int, A>
            fun <T> make(): T = error("unused")
            fun <F, S> firstOf(p: Pair2<F, S>): F = p.first
            fun <F, S> secondBox(p: Pair2<F, S>): Box<S> = Box(p.second)
            val boundLeak = secondBox(
                firstOf(
                    firstOf(
                        make<Shared<
                            $SUPPRESS Node<*>,
                            Pair2<Pair2<Pair2<Pair2<Int, MutableSet<Int>>, Int>, Int>, Int>,
                            *,
                        >>().b,
                    ).s,
                ).value,
            )
            val skippedLeak = secondBox(
                firstOf(
                    make<$SUPPRESS Nest<
                        MutableList<Int>,
                        *,
                        Pair2<Pair2<Pair2<Int, Pair2<Int, MutableSet<Int>>>, Int>, Int>,
                        Nothing,
                    >>().b,
                ).x.value.e,
            )
            val cleanCovered = listOf(
                make<Shared<
                    CleanNode<*>,
                    Pair2<Pair2<Pair2<Pair2<Int, MutableSet<Int>>, Int>, Int>, Int>,
                    *,
                >>(),
                make<CleanNest<
                    MutableList<Int>,
                    *,
                    Pair2<Pair2<Pair2<Int, Pair2<Int, MutableSet<Int>>>, Int>, Int>,
                    Nothing,
                >>(),
            )
        """
        listOf(true, false).forEach { allowLocal ->
            exposedSummary(code, allowLocal = allowLocal) shouldBe listOf(
                "boundLeak exposes mutable collections at argument 1",
                "skippedLeak exposes mutable collections at argument 1",
            )
        }
    }

    // The inner `Nest` has a star of its own where the outer one has a covered argument, so its bound still counts.
    // `Plain` has nothing to hide there and keeps its coverage.
    @Test
    fun `a nested star in the place of a covered argument blocks coverage its bound could hide`() {
        val code = """
            class Box<out T>(val value: T)
            interface Pair2<out F, out S> { val first: F; val second: S }
            interface OtherPair<out F, out S>
            class Nest<A : $SUPPRESS MutableList<Int>, B, C, D, E>(val b: B, val e: E) where
                B : Pair2<Pair2<Nest<*, Nothing, Nothing, String, *>, D>, A>,
                B : OtherPair<C, Int>,
                E : Pair2<Int, A>
            class Plain<A, B, C, D, E>(val b: B, val e: E) where
                B : Pair2<Pair2<Plain<*, Nothing, Nothing, String, *>, D>, A>,
                B : OtherPair<C, Int>,
                E : Pair2<Int, A>
            fun <T> make(): T = error("unused")
            fun <F, S> firstOf(p: Pair2<F, S>): F = p.first
            fun <F, S> secondBox(p: Pair2<F, S>): Box<S> = Box(p.second)
            val nestedLeak = secondBox(
                firstOf(
                    firstOf(
                        make<$SUPPRESS Nest<
                            MutableList<Int>,
                            *,
                            Pair2<Pair2<Int, Pair2<Int, MutableSet<Int>>>, Int>,
                            Int,
                            Nothing,
                        >>().b,
                    ),
                ).e,
            )
            val covered = listOf(
                make<Plain<
                    MutableList<Int>,
                    *,
                    Pair2<Pair2<Int, Pair2<Int, MutableSet<Int>>>, Int>,
                    Int,
                    Nothing,
                >>(),
            )
        """
        listOf(true, false).forEach { allowLocal ->
            exposedSummary(code, allowLocal = allowLocal) shouldBe listOf(
                "nestedLeak exposes mutable collections at argument 1",
            )
        }
    }

    // `S` stands for one type wherever it recurs. The common type of two branches no longer shows the inner occurrence,
    // so the coverage of the star itself has to count for it, including past the position cap and with generic bounds.
    @Test
    fun `a recursive star's parameter is covered along with the star`() {
        val code = """
            interface Marker
            interface Pair2<out F, out S> { val first: F; val second: S }
            $SUPPRESS open class Tree<S>(val kids: S) where S : MutableList<S>, S : Marker
            $SUPPRESS class Leaf<S>(kids: S) : Tree<S>(kids) where S : MutableList<S>, S : Marker
            $SUPPRESS class Branch<S>(kids: S) : Tree<S>(kids) where S : MutableList<S>, S : Marker
            $SUPPRESS open class CmpTree<S>(val kids: S) where S : MutableList<S>, S : Comparable<S>
            $SUPPRESS class CmpLeaf<S>(kids: S) : CmpTree<S>(kids) where S : MutableList<S>, S : Comparable<S>
            $SUPPRESS class CmpBranch<S>(kids: S) : CmpTree<S>(kids) where S : MutableList<S>, S : Comparable<S>
            $SUPPRESS open class SibTree<S>(val kids: S) where
                S : MutableList<S>,
                S : Pair2<S, $SUPPRESS MutableSet<Int>>
            $SUPPRESS class SibLeaf<S>(kids: S) : SibTree<S>(kids) where
                S : MutableList<S>,
                S : Pair2<S, $SUPPRESS MutableSet<Int>>
            $SUPPRESS class SibBranch<S>(kids: S) : SibTree<S>(kids) where
                S : MutableList<S>,
                S : Pair2<S, $SUPPRESS MutableSet<Int>>
            $SUPPRESS typealias Big = $PAST_CAP
            fun <T> make(): T = error("unused")
            fun flag(): Boolean = error("unused")
            val visible = listOf(make<Leaf<*>>(), make<Branch<*>>())
            val visibleBranches = listOf(if (flag()) make<Leaf<*>>() else make<Branch<*>>())
            val visiblePastCap = Pair(make<Big>(), if (flag()) make<Leaf<*>>() else make<Branch<*>>())
            val visibleComparable = listOf(make<CmpLeaf<*>>(), make<CmpBranch<*>>())
            val visibleComparableBranches = listOf(if (flag()) make<CmpLeaf<*>>() else make<CmpBranch<*>>())
            val narrowedComparable = listOf(make<CmpTree<*>>() as $SUPPRESS CmpLeaf<*>)
            val hidden = listOf(make<$SUPPRESS Leaf<*>>(), make<$SUPPRESS Branch<*>>())
            val siblingUncovered = listOf(make<$SUPPRESS SibLeaf<*>>(), make<$SUPPRESS SibBranch<*>>())
        """
        val star = "argument 1 → argument 1"
        listOf(true, false).forEach { allowLocal ->
            exposedSummary(code, allowLocal = allowLocal) shouldBe listOf(
                "hidden exposes mutable collections at $star, $star → argument 1",
                "siblingUncovered exposes mutable collections at $star, $star → argument 1, " +
                    "$star → argument 1, $star → argument 2",
            )
        }
    }

    // A nested occurrence's unsubstituted parameter is distinct from an outer star of the same class, and a nested star
    // that is itself mutable must not lose coverage on clean positions inside its own bound.
    @Test
    fun `nested star shadowing and own-slot cutoffs preserve soundness and precision`() {
        val code = """
            interface Pair2<out F, out S> { val first: F; val second: S }
            interface OtherPair<out F, out S>
            class Tree<S, T, E>(val s: S, val t: T) where
                S : $SUPPRESS MutableList<E>,
                T : Pair2<S, Int>
            class Twin<A : Pair2<$SUPPRESS MutableList<Int>, Int>, B, C>(val b: B) where
                B : Pair2<Twin<*, Nothing, Int>, A>,
                B : OtherPair<C, Int>
            fun <T> make(): T = error("unused")
            fun <T> id(x: T): T = x
            val shadowedInner = listOf(
                id<$SUPPRESS Tree<*, Nothing, $SUPPRESS Tree<*, *, Int>>>(
                    make<Tree<MutableList<$SUPPRESS Tree<*, *, Int>>, Nothing, $SUPPRESS Tree<*, *, Int>>>(),
                ),
            )
            val ownSlotCovered = listOf(
                make<Twin<Pair2<MutableList<Int>, Int>, *, Pair2<Pair2<Int, MutableSet<Int>>, Int>>>(),
            )
        """
        val innerTFirst = "argument 1 → argument 1 → argument 1 → argument 2 → argument 1"
        listOf(true, false).forEach { allowLocal ->
            val summary = exposedSummary(code, allowLocal = allowLocal)
            summary.none { it.startsWith("ownSlotCovered exposes ") } shouldBe true
            summary.single { it.startsWith("shadowedInner exposes ") }.contains(innerTFirst) shouldBe true
        }
    }

    // Free type parameters, varying F-bound instantiations, and nested star origins must never poison clean caches or
    // drop cutoffs regardless of declaration or argument order.
    @Test
    fun `tracking clean caches and cutoff checks stay sound across free parameters and star origins`() {
        fun freeParamCode(nodeFirst: Boolean): String {
            val nodeDecl = """
                class Node<T, S : Pair2<Box<S>, T>>(val s: S) {
                    val warm = listOf(make<Shared<Pair2<Box<S>, Int>, Pair2<Int, MutableSet<Int>>, *>>())
                }
            """.trimIndent()
            val leakDecl = """
                val freeParamLeak = secondBox(
                    firstOf(
                        firstOf(
                            make<Shared<
                                $SUPPRESS Node<MutableList<Int>, *>,
                                Pair2<Int, Pair2<Pair2<Pair2<Int, MutableSet<Int>>, Int>, Int>>,
                                *,
                            >>().b,
                        ).s,
                    ).value,
                )
            """.trimIndent()
            val ordered = if (nodeFirst) "$nodeDecl\n$leakDecl" else "$leakDecl\n$nodeDecl"
            return """
                class Box<out T>(val value: T)
                interface Pair2<out F, out S> { val first: F; val second: S }
                interface OtherPair<out F, out S>
                class Shared<P, C, B>(val b: B) where B : Pair2<P, Int>, B : OtherPair<C, Int>
                fun <T> make(): T = error("unused")
                fun <F, S> firstOf(p: Pair2<F, S>): F = p.first
                fun <F, S> secondBox(p: Pair2<F, S>): Box<S> = Box(p.second)
                $ordered
            """
        }
        val localAndOriginCode = """
            class Box<out T>(val value: T)
            interface Pair2<out F, out S> { val first: F; val second: S }
            interface OtherPair<out F, out S>
            class Shared<P, C, B>(val b: B) where B : Pair2<P, Int>, B : OtherPair<C, Int>
            class Node<T, S : Pair2<Box<S>, T>>(val s: S)
            class Inner<out X, Q : Pair2<Box<Q>, X>>(val q: Q)
            class Outer<T, P : Pair2<Inner<P, *>, T>>(val p: P)
            fun <T> make(): T = error("unused")
            fun <F, S> firstOf(p: Pair2<F, S>): F = p.first
            fun <F, S> secondOf(p: Pair2<F, S>): S = p.second
            fun <F, S> secondBox(p: Pair2<F, S>): Box<S> = Box(p.second)
            val localCleanFirstClean = secondBox(
                firstOf(
                    secondOf(
                        firstOf(
                            make<Shared<
                                Pair2<Node<Int, *>, $SUPPRESS Node<MutableList<Int>, *>>,
                                Pair2<Int, Pair2<Int, Pair2<Pair2<Pair2<Int, MutableSet<Int>>, Int>, Int>>>,
                                *,
                            >>().b,
                        ),
                    ).s,
                ).value,
            )
            val localCleanFirstMut = secondBox(
                firstOf(
                    firstOf(
                        firstOf(
                            make<Shared<
                                Pair2<$SUPPRESS Node<MutableList<Int>, *>, Node<Int, *>>,
                                Pair2<Pair2<Int, Pair2<Pair2<Pair2<Int, MutableSet<Int>>, Int>, Int>>, Int>,
                                *,
                            >>().b,
                        ),
                    ).s,
                ).value,
            )
            val nestedOriginLeak = secondBox(
                firstOf(
                    make<Shared<
                        $SUPPRESS Outer<MutableList<Int>, *>,
                        Pair2<Int, Pair2<Pair2<Int, Pair2<Pair2<Pair2<Int, Pair2<Int, MutableSet<Int>>>, Int>, Int>>, Int>>,
                        *,
                    >>().b,
                ).p.first.q.first.value.second,
            )
            val cleanOrigin = listOf(
                make<Shared<
                    Outer<Int, *>,
                    Pair2<Int, Pair2<Pair2<Int, Pair2<Pair2<Pair2<Int, Pair2<Int, MutableSet<Int>>>, Int>, Int>>, Int>>,
                    *,
                >>(),
            )
        """
        listOf(true, false).forEach { allowLocal ->
            exposedSummary(freeParamCode(nodeFirst = true), allowLocal = allowLocal) shouldBe listOf(
                "freeParamLeak exposes mutable collections at argument 1",
            )
            exposedSummary(freeParamCode(nodeFirst = false), allowLocal = allowLocal) shouldBe listOf(
                "freeParamLeak exposes mutable collections at argument 1",
            )
            exposedSummary(localAndOriginCode, allowLocal = allowLocal) shouldBe listOf(
                "localCleanFirstClean exposes mutable collections at argument 1",
                "localCleanFirstMut exposes mutable collections at argument 1",
                "nestedOriginLeak exposes mutable collections at argument 1",
            )
        }
    }

    // Substituted bounds of projected/star siblings, occurrence-path coverage on projections, expanded-star precedence
    // over skipped parameters, and contravariant `in Nothing` on bounded parameters all block coverage cleanly.
    @Test
    fun `substituted sibling bounds, occurrence-path checks, and contravariant bounds block leaks`() {
        val code = """
            class Box<out T>(val value: T)
            interface Pair2<out F, out S> { val first: F; val second: S }
            interface OtherPair<out F, out S>
            interface Left<out T> { val left: T }
            interface SubLeft<out T> : Left<T>
            interface Right<out U>
            class Shared<P, C, B>(val b: B) where B : Pair2<P, Int>, B : OtherPair<C, Int>
            class Uses<A, N, D>(val n: N) where A : D, N : Pair2<A, Int>
            class Foo<D, A, B, C>(val b: B) where A : D, B : Pair2<A, Int>, B : OtherPair<C, Int>
            class Nest<A : Pair2<D, Int>, B, C, D, E>(val b: B, val e: E) where
                B : Pair2<Pair2<Nest<*, Nothing, Nothing, $SUPPRESS MutableList<Int>, *>, Int>, A>,
                B : OtherPair<C, Int>,
                E : Pair2<Int, A>
            class CleanNest<A : Pair2<D, Int>, B, C, D, E>(val b: B, val e: E) where
                B : Pair2<Pair2<CleanNest<*, Nothing, Nothing, Int, *>, Int>, A>,
                B : OtherPair<C, Int>,
                E : Pair2<Int, A>
            class Holder<T, S : Pair2<T, Int>>(val s: S)
            interface Sub1<T, out U> : SubLeft<Holder<out T, *>>, Right<U>
            interface Sub2<T, out U> : SubLeft<Holder<out T, *>>, Right<U>
            interface InSub1<T, out U> : SubLeft<Holder<out T, in Nothing>>, Right<U>
            interface InSub2<T, out U> : SubLeft<Holder<out T, in Nothing>>, Right<U>
            class Rec<S : Pair2<Box<S>, T>, T, B, C>(val s: S, val b: B) where
                B : Pair2<Rec<*, $SUPPRESS MutableList<Int>, Nothing, Int>, S>,
                B : OtherPair<C, Int>
            fun <T> make(): T = error("unused")
            fun <T> id(x: T): T = x
            fun flag(): Boolean = error("unused")
            fun <F, S> firstOf(p: Pair2<F, S>): F = p.first
            fun <F, S> secondOf(p: Pair2<F, S>): S = p.second
            fun <F, S> firstBox(p: Pair2<F, S>): Box<F> = Box(p.first)
            fun <F, S> secondBox(p: Pair2<F, S>): Box<S> = Box(p.second)
            val nestedSubstitutedLeak = firstBox(
                secondOf(
                    firstOf(
                        firstOf(
                            make<Nest<
                                Pair2<Int, Int>,
                                *,
                                Pair2<Pair2<Int, Pair2<Int, Pair2<MutableSet<Int>, Int>>>, Int>,
                                Int,
                                Nothing,
                            >>().b,
                        ),
                    ).e,
                ),
            )
            val cleanNestedSubstituted = listOf(
                make<CleanNest<
                    Pair2<Int, Int>,
                    *,
                    Pair2<Pair2<Int, Pair2<Int, Pair2<MutableSet<Int>, Int>>>, Int>,
                    Int,
                    Nothing,
                >>(),
            )
            val nonNestedStarLeak = firstBox(
                firstOf(
                    make<Shared<
                        $SUPPRESS Uses<*, *, $SUPPRESS MutableList<Int>>,
                        Pair2<Int, Pair2<MutableSet<Int>, Int>>,
                        *,
                    >>().b,
                ).n,
            )
            val nonNestedProjLeak = firstBox(
                firstOf(
                    make<Shared<
                        $SUPPRESS Uses<in Nothing, *, $SUPPRESS MutableList<Int>>,
                        Pair2<Int, Pair2<MutableSet<Int>, Int>>,
                        *,
                    >>().b,
                ).n,
            )
            val rootStarLeak = firstBox(
                make<$SUPPRESS Foo<$SUPPRESS MutableList<Int>, *, *, MutableSet<Int>>>().b,
            )
            val rootProjLeak = firstBox(
                make<$SUPPRESS Foo<$SUPPRESS MutableList<Int>, in Nothing, *, MutableSet<Int>>>().b,
            )
            val wrongCoordLeak = firstBox(
                id(
                    if (flag()) {
                        make<Sub1<MutableList<Int>, Pair2<Int, Pair2<MutableSet<Int>, Int>>>>()
                    } else {
                        make<Sub2<MutableList<Int>, Pair2<Int, Pair2<MutableSet<Int>, Int>>>>()
                    },
                ).left.s,
            )
            val inNothingBoundLeak = firstBox(
                id(
                    if (flag()) {
                        make<InSub1<MutableList<Int>, Pair2<Int, Pair2<MutableSet<Int>, Int>>>>()
                    } else {
                        make<InSub2<MutableList<Int>, Pair2<Int, Pair2<MutableSet<Int>, Int>>>>()
                    },
                ).left.s,
            )
            val fBoundSkipLeak = secondBox(
                firstOf(
                    firstOf(
                        make<Rec<
                            Nothing,
                            Int,
                            *,
                            Pair2<Pair2<Pair2<Pair2<Int, MutableSet<Int>>, Int>, Int>, Int>,
                        >>().b,
                    ).s,
                ).value,
            )
        """
        listOf(true, false).forEach { allowLocal ->
            exposedSummary(code, allowLocal = allowLocal) shouldBe listOf(
                "nestedSubstitutedLeak exposes mutable collections at argument 1",
                "nonNestedStarLeak exposes mutable collections at argument 1",
                "nonNestedProjLeak exposes mutable collections at argument 1",
                "rootStarLeak exposes mutable collections at argument 1",
                "rootProjLeak exposes mutable collections at argument 1",
                "wrongCoordLeak exposes mutable collections at argument 1",
                "inNothingBoundLeak exposes mutable collections at argument 1",
                "fBoundSkipLeak exposes mutable collections at argument 1",
            )
        }
    }

    // Coverage must not cross an uncovered nested multi-bound star or credit an outer parameter to a shadowed inner one.
    @Test
    fun `nested multi-bound stars and shadowed parameters do not grant false coverage`() {
        val code = """
            class Box<out T>(val value: T)
            interface Pair2<out F, out S> { val first: F; val second: S }
            interface OtherPair<out F, out S> { val otherFirst: F; val otherSecond: S }
            class Inner<X, Y, Z>(val y: Y) where Y : Pair2<X, Int>, Y : OtherPair<Z, Int>
            class Outer<A, Z, B : Box<Inner<A, *, Z>>>(val b: B)
            typealias AliasInner<X, Z> = Inner<X, *, Z>
            class Nest<A : $SUPPRESS MutableList<Int>, B, C, E>(val b: B, val e: E) where
                B : Pair2<Nest<in Nothing, Nothing, Int, *>, A>,
                B : OtherPair<C, Int>,
                E : Pair2<Int, A>
            fun <T> make(): T = error("unused")
            fun <F, S> firstOf(p: Pair2<F, S>): F = p.first
            fun <F, S> secondBox(p: Pair2<F, S>): Box<S> = Box(p.second)
            fun <F, S> otherFirstBox(p: OtherPair<F, S>): Box<F> = Box(p.otherFirst)
            val starNestedLeak = otherFirstBox(
                make<Outer<MutableSet<Int>, $SUPPRESS MutableList<Int>, *>>().b.value.y,
            )
            val aliasNestedLeak = otherFirstBox(
                make<AliasInner<MutableSet<Int>, $SUPPRESS MutableList<Int>>>().y,
            )
            val cleanNested = listOf(
                make<Outer<MutableSet<Int>, Int, *>>(),
                make<AliasInner<MutableSet<Int>, Int>>(),
            )
            val shadowedParamLeak = secondBox(
                firstOf(make<$SUPPRESS Nest<MutableList<Int>, *, Int, Nothing>>().b).e,
            )
        """
        listOf(true, false).forEach { allowLocal ->
            exposedSummary(code, allowLocal = allowLocal) shouldBe listOf(
                "starNestedLeak exposes mutable collections at argument 1",
                "aliasNestedLeak exposes mutable collections at argument 1",
                "shadowedParamLeak exposes mutable collections at argument 1",
            )
        }
    }

    // `implicitMutablePaths` must still find mutable bounds behind projections on non-mutable args without duplicating
    // findings when the written argument is already mutable.
    @Test
    fun `implicit mutable bounds behind contravariant projections are reported`() {
        val code = """
            interface Pair2<out F, out S> { val first: F; val second: S }
            $SUPPRESS class Nest<A : MutableList<Int>, B, E>(val b: B, val e: E) where
                B : Pair2<Nest<in Nothing, Nothing, *>, A>,
                E : Pair2<A, Int>
            class CleanNest<A, B, E>(val b: B, val e: E) where
                B : Pair2<CleanNest<in Nothing, Nothing, *>, A>,
                E : Pair2<A, Int>
            $SUPPRESS class Uses<A : MutableList<Int>, N>(val n: N) where N : Pair2<A, Int>
            class CleanUses<A, N>(val n: N) where N : Pair2<A, Int>
            typealias StarUses<T> = Uses<T, *>
            typealias CleanStarUses<T> = CleanUses<T, *>
            fun takeNest(x: Nest<Nothing, *, Nothing>) = x.hashCode()
            fun takeCleanNest(x: CleanNest<Nothing, *, Nothing>) = x.hashCode()
            fun takeClass(u: Uses<in Nothing, *>) = u.hashCode()
            fun takeOutNothing(u: Uses<out Nothing, *>) = u.hashCode()
            fun takeInMutable(u: Uses<in MutableList<Int>, *>) = u.hashCode()
            fun takeCleanClass(u: CleanUses<in Nothing, *>) = u.hashCode()
            fun takeAlias(u: StarUses<in Nothing>) = u.hashCode()
            fun takeAliasOutNothing(u: StarUses<out Nothing>) = u.hashCode()
            fun takeAliasInMutable(u: StarUses<in MutableList<Int>>) = u.hashCode()
            fun takeCleanAlias(u: CleanStarUses<in Nothing>) = u.hashCode()
            fun exposedNest(): () -> Nest<Nothing, *, Nothing> = error("unused")
        """
        listOf(true, false).forEach { allowLocal ->
            val findings = AvoidMutableCollections(TestConfig("allowPrivate" to allowLocal, "allowLocal" to allowLocal))
                .lintWithContext(env, code.trimIndent())
                .map { it.entity.ktElement.text }
            findings shouldBe listOf(
                "Nest<Nothing, *, Nothing>",
                "Uses<in Nothing, *>",
                "Uses<out Nothing, *>",
                "MutableList<Int>",
                "StarUses<in Nothing>",
                "StarUses<out Nothing>",
                "MutableList<Int>",
                "Nest<Nothing, *, Nothing>",
            )
        }
    }

    // Dirty nested multi-bound stars behind projected or shadowed siblings, nested projected stars, 2-hop chains,
    // recursive star cutoffs, and star-budget exhaustion on an unrelated sibling must never hide a leak.
    @Test
    fun `nested multi-bound projections, indirect star chains, and sibling exhaustion keep leaks visible`() {
        val code = """
            class Box<out T>(val value: T)
            class L<out T>
            class R<out T>
            interface Pair2<out F, out S> { val first: F; val second: S }
            interface OtherPair<out F, out S> { val otherFirst: F; val otherSecond: S }
            class Shared<P, C, B>(val b: B) where B : Pair2<P, Int>, B : OtherPair<C, Int>
            class Inner<X, Y, Z>(val y: Y) where Y : Pair2<X, Int>, Y : OtherPair<Z, Int>
            class OuterInnerProj<A, B : Box<Inner<A, *, out $SUPPRESS MutableList<Int>>>>(val b: B)
            class OuterSiblingProj<A, Z, B : Box<Inner<A, *, Z>>>(val b: B)
            class OuterRecShadow<A, Z : $SUPPRESS MutableList<Int>, B, C>(val b: B, val c: C) where
                B : Pair2<A, Int>,
                B : OtherPair<Z, Int>,
                C : Box<OuterRecShadow<A, *, *, Nothing>>
            class ProjChild<X, D>(val d: D) where D : Pair2<X, Int>
            class OuterProjChild<A, B, C>(val b: B) where
                B : Pair2<ProjChild<out A, *>, Int>,
                B : OtherPair<C, Int>
            class Chain<A, M, N>(val n: N) where M : Pair2<Int, A>, N : Pair2<A, M>
            class Hop<R : Pair2<Q, R>, Q : Pair2<P, Q>, P : Box<A>, A>(val r: R)
            class CovBox<A : $SUPPRESS MutableList<Int>>(val a: A)
            class S6<A, P6 : L<A>>
            class S5<A, P5 : Pair<S6<L<A>, *>, S6<R<A>, *>>>
            class S4<A, P4 : Pair<S5<L<A>, *>, S5<R<A>, *>>>
            class S3<A, P3 : Pair<S4<L<A>, *>, S4<R<A>, *>>>
            class S2<A, P2 : Pair<S3<L<A>, *>, S3<R<A>, *>>>
            class S1<A, P1 : Pair<S2<L<A>, *>, S2<R<A>, *>>>
            class S0<A, P0 : Pair<S1<L<A>, *>, S1<R<A>, *>>>
            fun <T> make(): T = error("unused")
            fun <F, S> firstOf(p: Pair2<F, S>): F = p.first
            fun <F, S> secondOf(p: Pair2<F, S>): S = p.second
            fun <F, S> firstBox(p: Pair2<F, S>): Box<F> = Box(p.first)
            fun <F, S> secondBox(p: Pair2<F, S>): Box<S> = Box(p.second)
            fun <F, S> otherFirstBox(p: OtherPair<F, S>): Box<F> = Box(p.otherFirst)
            val innerProjLeak = otherFirstBox(make<OuterInnerProj<MutableSet<Int>, *>>().b.value.y)
            val outerProjLeak = firstBox(
                make<OuterSiblingProj<out $SUPPRESS MutableList<Int>, MutableSet<Int>, *>>().b.value.y,
            )
            val recShadowLeak = otherFirstBox(
                make<$SUPPRESS OuterRecShadow<MutableSet<Int>, Nothing, Nothing, *>>().c.value.b,
            )
            val nestedProjChildLeak = firstBox(
                firstOf(
                    make<OuterProjChild<
                        out $SUPPRESS MutableList<Int>,
                        *,
                        Pair2<Int, Pair2<MutableSet<Int>, Int>>,
                    >>().b,
                ).d,
            )
            val twoHopChainLeak = secondBox(
                secondOf(
                    firstOf(
                        make<Shared<
                            Chain<out MutableList<Int>, *, *>,
                            Pair2<Int, Pair2<Int, Pair2<Int, Pair2<Int, MutableSet<Int>>>>>,
                            *,
                        >>().b,
                    ).n,
                ),
            )
            val hopOriginLeak = Box(
                firstOf(
                    firstOf(
                        secondOf(
                            secondOf(
                                firstOf(
                                    make<Shared<
                                        Pair2<Hop<*, *, *, String>, Hop<*, *, *, $SUPPRESS MutableList<Int>>>,
                                        Pair2<
                                            Int,
                                            Pair2<
                                                Pair2<Int, Pair2<Pair2<Box<MutableSet<Int>>, Int>, Int>>,
                                                Int,
                                            >,
                                        >,
                                        *,
                                    >>().b,
                                ),
                            ).r,
                        ),
                    ),
                ).value,
            )
            val coveredContravariant = listOf(
                make<Shared<CovBox<in MutableList<Int>>, Pair2<Pair2<MutableSet<Int>, Int>, Int>, *>>(),
            )
            val siblingAfterExhaustedStar = make<Pair<S0<Int, *>, $SUPPRESS MutableList<String>>>()
        """
        listOf(true, false).forEach { allowLocal ->
            exposedSummary(code, allowLocal = allowLocal) shouldBe listOf(
                "innerProjLeak exposes mutable collections at argument 1",
                "outerProjLeak exposes mutable collections at argument 1",
                "recShadowLeak exposes mutable collections at argument 1",
                "nestedProjChildLeak exposes mutable collections at argument 1",
                "twoHopChainLeak exposes mutable collections at argument 1",
                "hopOriginLeak exposes mutable collections at argument 1",
                "siblingAfterExhaustedStar exposes mutable collections at argument 2",
            )
        }
    }

    // Reading or widening a contravariant (`in X`) argument switches from `X`'s coordinates to the parameter's upper
    // bound, so nested coverage on `X` must not cover the bound, while root mutable coverage and strictly
    // contravariant templates (such as callback parameters) remain covered.
    @Test
    fun `contravariant reads and widenings drop nested argument coverage while preserving root and callback coverage`() {
        val code = """
            class Box<out T>(val value: T)
            interface Pair2<out F, out S> { val first: F; val second: S }
            interface SubSwapped<out X, out Y> : Pair2<Y, X>
            interface Left<out T> { val left: T }
            interface SubLeft<out T> : Left<T>
            interface Right<out U>
            class Holder<T, S : Pair2<T, Any?>>(val s: S)
            interface InPartialSub1<T, out U> : SubLeft<Holder<out T, in Pair2<Nothing, T>>>, Right<U>
            interface InPartialSub2<T, out U> : SubLeft<Holder<out T, in Pair2<Nothing, T>>>, Right<U>
            class Callback<S>(val fn: (S) -> Unit)
            class DoubleCallback<S : Pair2<T, Any?>, T>(val fn: ((S) -> Unit) -> Unit)
            class InRootBound<U, B : $SUPPRESS MutableCollection<Int>>(val b: B)
            class InRootNestedBound<U, B : $SUPPRESS MutableList<$SUPPRESS MutableSet<Int>>>(val b: B)
            fun <T> make(): T = error("unused")
            fun <T> id(x: T): T = x
            fun flag(): Boolean = error("unused")
            fun <F, S> firstBox(p: Pair2<F, S>): Box<F> = Box(p.first)
            fun <T> widenOut(h: Holder<out T, out Pair2<T, Any?>>): Holder<out T, out Pair2<T, Any?>> = h
            val inPartialCoveredBoundLeak = firstBox(
                id(
                    if (flag()) {
                        make<InPartialSub1<MutableList<Int>, Pair2<Int, Pair2<MutableSet<Int>, Int>>>>()
                    } else {
                        make<InPartialSub2<MutableList<Int>, Pair2<Int, Pair2<MutableSet<Int>, Int>>>>()
                    },
                ).left.s,
            )
            val directSwappedReadLeak = firstBox(
                make<Holder<out $SUPPRESS MutableList<Int>, in SubSwapped<MutableList<Int>, Nothing>>>().s,
            )
            val boundRefSwappedLeak =
                make<Holder<out $SUPPRESS MutableList<Int>, in SubSwapped<MutableList<Int>, Nothing>>>()::s
            val widenInToOutLeak = widenOut(
                make<Holder<out $SUPPRESS MutableList<Int>, in SubSwapped<MutableList<Int>, Nothing>>>(),
            )
            val widenInToStarLeak = if (flag()) {
                make<InRootNestedBound<Int, in MutableList<MutableSet<Int>>>>()
            } else {
                make<InRootNestedBound<Int, out $SUPPRESS MutableList<$SUPPRESS MutableSet<Int>>>>()
            }
            val inRootReadClean = make<InRootBound<Int, in MutableList<Int>>>().b
            val inRootNestedReadLeak = make<InRootNestedBound<Int, in MutableList<MutableSet<Int>>>>().b
            val contravariantCallbackClean = make<Callback<in Pair2<MutableList<Int>, Int>>>().fn
            val contravariantCallbackRefClean = make<Callback<in Pair2<MutableList<Int>, Int>>>()::fn
            val doubleContravariantLeak = make<
                DoubleCallback<in SubSwapped<MutableList<Int>, Nothing>, out $SUPPRESS MutableList<Int>>,
            >().fn
        """
        listOf(true, false).forEach { allowLocal ->
            exposedSummary(code, allowLocal = allowLocal) shouldBe listOf(
                "inPartialCoveredBoundLeak exposes mutable collections at argument 1",
                "directSwappedReadLeak exposes mutable collections at argument 1",
                "boundRefSwappedLeak exposes mutable collections at argument 1 → argument 1",
                "widenInToOutLeak exposes mutable collections at argument 1, argument 2 → argument 1",
                "widenInToStarLeak exposes mutable collections at argument 2 → argument 1",
                "inRootNestedReadLeak exposes mutable collections at argument 1",
                "doubleContravariantLeak exposes mutable collections at parameter 1 → parameter 1 → argument 1",
            )
        }
    }

    // Declared `in T` on a parameter binds `T` directly instead of capturing; callable reference parameter slots start
    // in contravariant polarity (so `fun accept(s: S)` keeps coverage while `fun accept(cb: (S) -> Unit)` drops nested
    // coverage on `in SubSwapped`); widening `in` through declaration-site `out` or a covariant wrapper drops nested
    // coverage while preserving root mutability and `in`-to-`in` callback alignment.
    @Test
    fun `declared contravariance, callable reference parameters, and covariant widenings keep exact coverage`() {
        val code = """
            class Cell<T>
            class Box<out T>(val value: T)
            interface Pair2<out F, out S> { val first: F; val second: S }
            interface SubSwapped<out X, out Y> : Pair2<Y, X>
            class CallbackHost<T, S : Pair2<T, Any?>> {
                fun accept(s: S) = Unit
                fun acceptCallback(cb: (S) -> Unit) = Unit
            }
            interface CovBase<T, out S : Pair2<T, Any?>>
            interface InToCovSub<T, S : Pair2<T, Any?>> : CovBase<T, S>
            interface BoxBase<T, S>
            interface InToBoxSub<T, S : Pair2<T, Any?>> : BoxBase<T, Box<S>>
            interface RootCovBase<out S : $SUPPRESS MutableList<$SUPPRESS MutableSet<Int>>>
            interface RootCovSub<S : $SUPPRESS MutableList<$SUPPRESS MutableSet<Int>>> : RootCovBase<S>
            $SUPPRESS typealias CappedTree = $PAST_CAP
            interface BigStar<S : CappedTree>
            fun <T> make(): T = error("unused")
            fun <T> wrapCell(cell: Cell<in T>): List<T> = emptyList()
            fun <T> widenCovBase(b: CovBase<out T, Pair2<T, Any?>>): CovBase<out T, Pair2<T, Any?>> = b
            fun <T> widenBoxBase(b: BoxBase<out T, out Box<Pair2<T, Any?>>>): BoxBase<out T, out Box<Pair2<T, Any?>>> = b
            fun <T : $SUPPRESS MutableList<$SUPPRESS MutableSet<Int>>> widenRootCov(
                b: RootCovBase<T>,
            ): RootCovBase<T> = b
            fun <T> narrowCellCallback(fn: (Cell<in T>) -> Unit): (Cell<in T>) -> Unit = fn
            val declaredInClean = wrapCell(make<Cell<in List<MutableList<Int>>>>())
            val declaredInInvariantClean = wrapCell(make<Cell<List<MutableList<Int>>>>())
            val declaredInCappedClean = wrapCell(make<Cell<in BigStar<*>>>())
            val boundParamClean =
                make<CallbackHost<out MutableList<Int>, in SubSwapped<MutableList<Int>, Nothing>>>()::accept
            val boundDoubleContraLeak =
                make<CallbackHost<out $SUPPRESS MutableList<Int>, in SubSwapped<MutableList<Int>, Nothing>>>()::acceptCallback
            val widenInToDeclOutLeak = widenCovBase(
                make<InToCovSub<out $SUPPRESS MutableList<Int>, in SubSwapped<MutableList<Int>, Nothing>>>(),
            )
            val widenInToBoxSubLeak = widenBoxBase(
                make<InToBoxSub<out $SUPPRESS MutableList<Int>, in SubSwapped<MutableList<Int>, Nothing>>>(),
            )
            val widenInToDeclOutRootNestedLeak = widenRootCov(
                make<RootCovSub<in MutableList<MutableSet<Int>>>>(),
            )
            val contraCellInToInClean = narrowCellCallback<Pair2<Nothing, MutableList<Int>>>(
                make<(Cell<in SubSwapped<MutableList<Int>, Nothing>>) -> Unit>(),
            )
        """
        listOf(true, false).forEach { allowLocal ->
            exposedSummary(code, allowLocal = allowLocal) shouldBe listOf(
                "boundDoubleContraLeak exposes mutable collections at parameter 1 → parameter 1 → argument 1",
                "widenInToDeclOutLeak exposes mutable collections at argument 1, argument 2 → argument 1",
                "widenInToBoxSubLeak exposes mutable collections at argument 1, argument 2 → argument 1 → argument 1",
                "widenInToDeclOutRootNestedLeak exposes mutable collections at argument 1 → argument 1",
            )
        }
    }

    // A captured `in X` has the positions of `X` on both sides of an alignment, so coverage never crosses between `X`
    // and the capture's upper bound: not behind a use-site `out`, not through a narrowed callback parameter whose
    // coverage is a capped prefix, and not in a callback that receives the captured argument itself.
    @Test
    fun `captured contravariant arguments align through their lower bound and never through their upper bound`() {
        val code = """
            class Cell<T>
            interface Pair2<out F, out S> { val first: F; val second: S }
            interface SubSwapped<out X, out Y> : Pair2<Y, X>
            interface Base<T> { val item: T }
            interface OutCellSub<S : Pair2<$SUPPRESS MutableList<Int>, Any?>> : Base<Cell<out S>>
            interface CellSub<S : Pair2<$SUPPRESS MutableList<Int>, Any?>> : Base<Cell<S>>
            $SUPPRESS typealias CappedTree = $PAST_CAP
            interface BigStar<S : CappedTree>
            interface CovBase<out T>
            interface CovSub<S : Pair2<$SUPPRESS BigStar<*>, Any?>> : CovBase<S>
            class Holder<S : Pair2<Any?, $SUPPRESS MutableCollection<Int>>>
            fun <T> make(): T = error("unused")
            fun <T> itemOf(b: Base<T>): T = b.item
            fun <T> pass(f: (T) -> Unit): (T) -> Unit = f
            fun <S : Pair2<Any?, $SUPPRESS MutableCollection<Int>>> handler(h: Holder<S>): (S) -> Unit =
                error("unused")
            val <T> Base<T>.ext: T get() = item
            val outCapturedReadLeak = make<OutCellSub<in SubSwapped<MutableList<Int>, Nothing>>>().item
            val outCapturedCallLeak = itemOf(make<OutCellSub<in SubSwapped<MutableList<Int>, Nothing>>>())
            val outCapturedRefLeak = make<OutCellSub<in SubSwapped<MutableList<Int>, Nothing>>>()::ext
            val keptCapturedCallClean = itemOf(make<CellSub<in SubSwapped<MutableList<Int>, Nothing>>>())
            val keptCapturedRefClean = make<CellSub<in SubSwapped<MutableList<Int>, Nothing>>>()::ext
            val keptCapturedCallLeak = itemOf(make<CellSub<in SubSwapped<$SUPPRESS MutableList<Int>, Nothing>>>())
            val narrowedCappedLeak = pass<CovSub<in SubSwapped<List<$SUPPRESS MutableList<Int>>, Nothing>>>(
                make<(CovBase<Pair2<BigStar<*>, Any?>>) -> Unit>(),
            )
            val capturedCallbackLeak = handler(
                make<Holder<in SubSwapped<MutableList<Int>, $SUPPRESS MutableSet<Int>>>>(),
            )
        """
        listOf(true, false).forEach { allowLocal ->
            exposedSummary(code, allowLocal = allowLocal) shouldBe listOf(
                "outCapturedReadLeak exposes mutable collections at argument 1 → argument 1",
                "outCapturedCallLeak exposes mutable collections at argument 1 → argument 1",
                "outCapturedRefLeak exposes mutable collections at argument 1 → argument 1 → argument 1",
                "keptCapturedCallLeak exposes mutable collections at argument 1 → argument 1",
                "narrowedCappedLeak exposes mutable collections at " +
                    "parameter 1 → argument 1 → argument 1 → argument 1",
                "capturedCallbackLeak exposes mutable collections at parameter 1 → argument 2",
            )
        }
    }

    // A use-site `in` on a parameter that is declared `in` captures nothing, so `Sink<in X>` shares the positions of
    // `Sink<X>`, also inside a callback parameter where the two contravariant steps would otherwise read as covariant.
    @Test
    fun `a redundant in projection on a declaration-site in parameter keeps its coverage`() {
        val code = """
            interface Pair2<out F, out S> { val first: F; val second: S }
            interface Sink<in T>
            interface SubSink<in S> : Sink<S>
            fun <T> make(): T = error("unused")
            fun <T> passSink(f: (Sink<T>) -> Unit): (Sink<T>) -> Unit = f
            fun <T> widenSink(s: Sink<T>): Sink<T> = s
            val redundantInClean = passSink(make<(Sink<in Pair2<MutableList<Int>, Int>>) -> Unit>())
            val redundantInLeak = passSink(make<(Sink<in Pair2<$SUPPRESS MutableList<Int>, Int>>) -> Unit>())
            val widenedRedundantInClean = widenSink(make<SubSink<in Pair2<MutableList<Int>, Int>>>())
            val widenedRedundantInLeak = widenSink(make<SubSink<in Pair2<$SUPPRESS MutableList<Int>, Int>>>())
        """
        listOf(true, false).forEach { allowLocal ->
            exposedSummary(code, allowLocal = allowLocal) shouldBe listOf(
                "redundantInLeak exposes mutable collections at parameter 1 → argument 1 → argument 1",
                "widenedRedundantInLeak exposes mutable collections at argument 1 → argument 1",
            )
        }
    }

    // A top-level `Captured(in X)` (such as a direct `v: S` argument, lambda return into `() -> S`, or SAM slot)
    // aligns in `X`'s coordinates rather than its upper bound's, while projecting into a covariant return still drops
    // nested coverage (keeping only mutable roots).
    @Test
    fun `top-level captured contravariant targets align through their lower bound and project by polarity`() {
        val code = """
            interface Pair2<out F, out S> { val first: F; val second: S }
            interface SubSwapped<out X, out Y> : Pair2<Y, X>
            class Holder<S : Pair2<Any?, $SUPPRESS MutableCollection<Int>>>
            class HolderList<S : Pair2<$SUPPRESS MutableList<Int>, Any?>>
            class RootHolder<S : $SUPPRESS MutableCollection<Int>>
            class RootNestedHolder<S : $SUPPRESS MutableList<$SUPPRESS MutableSet<Int>>>
            $SUPPRESS typealias CappedTree = $PAST_CAP
            interface BigStar<S : CappedTree>
            interface HolderBig<S : Pair2<Any?, $SUPPRESS BigStar<*>>>
            class Receiver<T> { fun consume(x: T) = Unit }
            fun interface Producer<T> { fun get(): T }
            fun interface Consumer<T> { fun accept(x: T) }
            fun <T> make(): T = error("unused")
            fun flag(): Boolean = error("unused")
            fun <S : Pair2<Any?, $SUPPRESS MutableCollection<Int>>> feed(h: Holder<S>, v: S): (S) -> Unit =
                error("unused")
            fun <S : Pair2<Any?, $SUPPRESS MutableCollection<Int>>> feedReturn(h: Holder<S>, v: S): S = v
            fun <S : $SUPPRESS MutableCollection<Int>> feedRootReturn(h: RootHolder<S>, v: S): S = v
            fun <S : $SUPPRESS MutableList<$SUPPRESS MutableSet<Int>>> feedRootNestedReturn(
                h: RootNestedHolder<S>,
                v: S,
            ): S = v
            fun <S : Pair2<Any?, $SUPPRESS BigStar<*>>> feedBig(h: HolderBig<S>, v: S): (S) -> Unit =
                error("unused")
            fun <S : Pair2<Any?, $SUPPRESS MutableCollection<Int>>> feedProducer(
                h: Holder<S>,
                p: () -> S,
            ): (S) -> Unit = error("unused")
            fun <S : Pair2<Any?, $SUPPRESS MutableCollection<Int>>> feedProducerReturn(
                h: Holder<S>,
                p: () -> S,
            ): S = p()
            fun <S : Pair2<$SUPPRESS MutableList<Int>, Any?>> feedProducerReturnList(
                h: HolderList<S>,
                p: () -> S,
            ): S = p()
            fun <S : Pair2<Any?, $SUPPRESS MutableCollection<Int>>> feedSam(
                h: Holder<S>,
                p: Producer<S>,
            ): (S) -> Unit = error("unused")
            fun <S : Pair2<Any?, $SUPPRESS MutableCollection<Int>>> feedSamReturn(
                h: Holder<S>,
                p: Producer<S>,
            ): S = p.get()
            fun <S : Pair2<$SUPPRESS MutableList<Int>, Any?>> withSamConsumer(
                h: HolderList<S>,
                c: Consumer<S>,
            ): (S) -> Unit = error("unused")
            fun <S : Pair2<Any?, $SUPPRESS MutableCollection<Int>>> withSamConsumerClean(
                h: Holder<S>,
                c: Consumer<S>,
            ): (S) -> Unit = error("unused")

            val feedLeak = feed(
                make<Holder<in SubSwapped<$SUPPRESS MutableList<Int>, $SUPPRESS MutableSet<Int>>>>(),
                make<SubSwapped<MutableList<Int>, $SUPPRESS MutableSet<Int>>>(),
            )
            val feedClean = feed(
                make<Holder<in SubSwapped<$SUPPRESS MutableList<Int>, $SUPPRESS MutableSet<Int>>>>(),
                make<SubSwapped<MutableList<Int>, MutableSet<Int>>>(),
            )
            val feedReturnLeak = feedReturn(
                make<Holder<in SubSwapped<$SUPPRESS MutableList<Int>, Nothing>>>(),
                make<SubSwapped<MutableList<Int>, Nothing>>(),
            )
            val feedReturnRootClean = feedRootReturn(
                make<RootHolder<in $SUPPRESS MutableList<Int>>>(),
                make<MutableList<Int>>(),
            )
            val feedReturnRootNestedLeak = feedRootNestedReturn(
                make<RootNestedHolder<in $SUPPRESS MutableList<$SUPPRESS MutableSet<Int>>>>(),
                make<MutableList<MutableSet<Int>>>(),
            )
            val feedCappedLeak = feedBig(
                make<HolderBig<in SubSwapped<$SUPPRESS BigStar<*>, List<$SUPPRESS MutableSet<Int>>>>>(),
                make<SubSwapped<BigStar<*>, List<$SUPPRESS MutableSet<Int>>>>(),
            )
            val feedCappedClean = feedBig(
                make<HolderBig<in SubSwapped<$SUPPRESS BigStar<*>, List<$SUPPRESS MutableSet<Int>>>>>(),
                make<SubSwapped<BigStar<*>, List<MutableSet<Int>>>>(),
            )
            val feedBranchLeak = feed(
                make<Holder<in SubSwapped<$SUPPRESS MutableList<Int>, $SUPPRESS MutableSet<Int>>>>(),
                if (flag()) {
                    make<SubSwapped<MutableList<Int>, $SUPPRESS MutableSet<Int>>>()
                } else {
                    make<SubSwapped<$SUPPRESS MutableList<Int>, $SUPPRESS MutableSet<Int>>>()
                },
            )
            val feedProducerLeak = feedProducer(
                make<Holder<in SubSwapped<$SUPPRESS MutableList<Int>, $SUPPRESS MutableSet<Int>>>>(),
                { make<SubSwapped<MutableList<Int>, $SUPPRESS MutableSet<Int>>>() },
            )
            val feedProducerReturnClean = feedProducerReturn(
                make<Holder<in SubSwapped<$SUPPRESS MutableList<Int>, Nothing>>>(),
                { make<SubSwapped<MutableList<Int>, Nothing>>() },
            )
            val feedProducerReturnLeak = feedProducerReturn(
                make<Holder<in SubSwapped<$SUPPRESS MutableList<Int>, Nothing>>>(),
                { make<SubSwapped<$SUPPRESS MutableList<Int>, Nothing>>() },
            )
            val feedProducerReturnListLeak = feedProducerReturnList(
                make<HolderList<in SubSwapped<$SUPPRESS MutableList<Int>, Nothing>>>(),
                { make<SubSwapped<MutableList<Int>, Nothing>>() },
            )
            val samProducerLeak = feedSam(
                make<Holder<in SubSwapped<$SUPPRESS MutableList<Int>, $SUPPRESS MutableSet<Int>>>>(),
                { make<SubSwapped<MutableList<Int>, $SUPPRESS MutableSet<Int>>>() },
            )
            val samProducerReturnLeak = feedSamReturn(
                make<Holder<in SubSwapped<$SUPPRESS MutableList<Int>, Nothing>>>(),
                { make<SubSwapped<MutableList<Int>, Nothing>>() },
            )
            val samConsumerRefLeak = withSamConsumer(
                make<HolderList<in SubSwapped<$SUPPRESS MutableSet<Int>, Nothing>>>(),
                make<Receiver<Pair2<MutableList<Int>, Any?>>>()::consume,
            )
            val samConsumerRefClean = withSamConsumerClean(
                make<Holder<in SubSwapped<$SUPPRESS MutableSet<Int>, Nothing>>>(),
                make<Receiver<Pair2<Any?, MutableCollection<Int>>>>()::consume,
            )
            val samConsumerLambdaLeak = withSamConsumer(
                make<HolderList<in SubSwapped<$SUPPRESS MutableSet<Int>, Nothing>>>(),
                { _: Pair2<MutableList<Int>, Any?> -> Unit },
            )
        """
        exposedSummary(code, allowLocal = false) shouldBe listOf(
            "feedLeak exposes mutable collections at parameter 1 → argument 2",
            "feedReturnLeak exposes mutable collections at argument 2",
            "feedReturnRootNestedLeak exposes mutable collections at argument 1",
            "feedCappedLeak exposes mutable collections at parameter 1 → argument 2 → argument 1",
            "feedBranchLeak exposes mutable collections at parameter 1 → argument 2",
            "feedProducerLeak exposes mutable collections at parameter 1 → argument 1, parameter 1 → argument 2",
            "feedProducerReturnLeak exposes mutable collections at argument 2",
            "feedProducerReturnListLeak exposes mutable collections at argument 1",
            "samProducerLeak exposes mutable collections at parameter 1 → argument 2",
            "samProducerReturnLeak exposes mutable collections at argument 2",
            "samConsumerRefLeak exposes mutable collections at parameter 1 → argument 1",
            "samConsumerLambdaLeak exposes mutable collections at parameter 1 → argument 1",
        )
        exposedSummary(code, allowLocal = true) shouldBe listOf(
            "feedLeak exposes mutable collections at parameter 1 → argument 2",
            "feedReturnLeak exposes mutable collections at argument 2",
            "feedReturnRootNestedLeak exposes mutable collections at argument 1",
            "feedCappedLeak exposes mutable collections at parameter 1 → argument 2 → argument 1",
            "feedBranchLeak exposes mutable collections at parameter 1 → argument 2",
            "feedProducerLeak exposes mutable collections at parameter 1 → argument 1, parameter 1 → argument 2",
            "feedProducerReturnClean exposes mutable collections at argument 2",
            "feedProducerReturnLeak exposes mutable collections at argument 2",
            "feedProducerReturnListLeak exposes mutable collections at argument 1",
            "samProducerLeak exposes mutable collections at parameter 1 → argument 1, parameter 1 → argument 2",
            "samProducerReturnLeak exposes mutable collections at argument 2",
            "samConsumerRefLeak exposes mutable collections at parameter 1 → argument 1",
            "samConsumerLambdaLeak exposes mutable collections at parameter 1 → argument 1",
        )
    }

    // An elvis or a scope function around a call typed as a top-level `Captured(in X)` aligns its branches to that
    // captured type. A declaration reads it through its upper bound, so the branches keep upper-bound coordinates.
    @Test
    fun `branches of a top-level captured contravariant result keep upper-bound coordinates`() {
        val code = """
            interface Pair2<out F, out S> { val first: F; val second: S }
            interface SubSwapped<out X, out Y> : Pair2<Y, X>
            class Box<out T>
            class Holder<S : Pair2<$SUPPRESS MutableList<Int>, $SUPPRESS MutableCollection<Int>>>
            fun <T> make(): T = error("unused")
            fun <S : Pair2<$SUPPRESS MutableList<Int>, $SUPPRESS MutableCollection<Int>>> unbox(
                h: Holder<S>,
                b: Box<S>,
            ): S? = error("unused")

            val plainFirstLeak = unbox(
                make<Holder<in SubSwapped<$SUPPRESS MutableList<Int>, $SUPPRESS MutableList<Int>>>>(),
                make<Box<SubSwapped<MutableList<Int>, $SUPPRESS MutableList<Int>>>>(),
            )
            val elvisFirstLeak = unbox(
                make<Holder<in SubSwapped<$SUPPRESS MutableList<Int>, $SUPPRESS MutableList<Int>>>>(),
                make<Box<SubSwapped<MutableList<Int>, $SUPPRESS MutableList<Int>>>>(),
            ) ?: error("unused")
            val elvisSecondLeak = unbox(
                make<Holder<in SubSwapped<$SUPPRESS MutableList<Int>, $SUPPRESS MutableList<Int>>>>(),
                make<Box<SubSwapped<$SUPPRESS MutableList<Int>, MutableList<Int>>>>(),
            ) ?: error("unused")
            val elvisBothLeak = unbox(
                make<Holder<in SubSwapped<$SUPPRESS MutableList<Int>, $SUPPRESS MutableList<Int>>>>(),
                make<Box<SubSwapped<$SUPPRESS MutableList<Int>, $SUPPRESS MutableList<Int>>>>(),
            ) ?: error("unused")
            val elvisClean = unbox(
                make<Holder<in SubSwapped<$SUPPRESS MutableList<Int>, $SUPPRESS MutableList<Int>>>>(),
                make<Box<SubSwapped<MutableList<Int>, MutableList<Int>>>>(),
            ) ?: error("unused")
            val runElvisFirstLeak = run {
                unbox(
                    make<Holder<in SubSwapped<$SUPPRESS MutableList<Int>, $SUPPRESS MutableList<Int>>>>(),
                    make<Box<SubSwapped<MutableList<Int>, $SUPPRESS MutableList<Int>>>>(),
                ) ?: error("unused")
            }
        """
        exposedSummary(code, allowLocal = false) shouldBe listOf(
            "plainFirstLeak exposes mutable collections at argument 1",
            "elvisFirstLeak exposes mutable collections at argument 1",
            "elvisSecondLeak exposes mutable collections at argument 2",
            "elvisBothLeak exposes mutable collections at argument 1, argument 2",
            "runElvisFirstLeak exposes mutable collections at argument 1",
        )
        // With local declarations allowed, the types written inside the lambda are not reported there.
        exposedSummary(code, allowLocal = true) shouldBe listOf(
            "plainFirstLeak exposes mutable collections at argument 1",
            "elvisFirstLeak exposes mutable collections at argument 1",
            "elvisSecondLeak exposes mutable collections at argument 2",
            "elvisBothLeak exposes mutable collections at argument 1, argument 2",
            "runElvisFirstLeak exposes mutable collections at argument 1, argument 2",
        )
    }

    // A redundant use-site `in` on a declaration-site `in` parameter still drops nested coverage when its argument is
    // a captured `in X`; declaration-site `out`, `IN * IN = OUT`, and star-bound captures read the upper bound, while
    // invariant and contravariant slots keep the lower bound.
    @Test
    fun `redundant in on captured arguments and variance-aware lower-bound slots keep exact coverage`() {
        val code = """
            class Cell<T>
            class Box<out T>
            interface Sink<in T>
            interface Pair2<out F, out S> { val first: F; val second: S }
            interface SubSwapped<out X, out Y> : Pair2<Y, X>
            interface Base<T> { val item: T }
            interface OutCellSub<S : Pair2<$SUPPRESS MutableSet<Int>, Any?>> : Base<Cell<out S>>
            interface BoxSub<S : Pair2<$SUPPRESS MutableSet<Int>, Any?>> : Base<Box<S>>
            interface FunSub<S : Pair2<$SUPPRESS MutableSet<Int>, Any?>> : Base<() -> S>
            interface ListSub<S : Pair2<$SUPPRESS MutableSet<Int>, Any?>> : Base<List<S>>
            interface DoubleCbSub<S : Pair2<$SUPPRESS MutableSet<Int>, Any?>> : Base<((S) -> Unit) -> Unit>
            interface CellDoubleCbSub<S : Pair2<$SUPPRESS MutableSet<Int>, Any?>> : Base<Cell<((S) -> Unit) -> Unit>>
            interface SinkCbSub<S : Pair2<$SUPPRESS MutableSet<Int>, Any?>> : Base<(Sink<S>) -> Unit>
            interface CellInCbSub<S : Pair2<$SUPPRESS MutableSet<Int>, Any?>> : Base<(Cell<in S>) -> Unit>
            interface SinkOfCbSub<S : Pair2<$SUPPRESS MutableSet<Int>, Any?>> : Base<Sink<(S) -> Unit>>
            interface SinkSub<S : Pair2<Any?, $SUPPRESS MutableCollection<Int>>> : Base<Sink<S>>
            interface SinkFirstSub<S : Pair2<$SUPPRESS MutableCollection<Int>, Any?>> : Base<Sink<S>>
            interface RedundantSinkSub<S : Pair2<Any?, $SUPPRESS MutableCollection<Int>>> : Base<Sink<in S>>
            $SUPPRESS typealias CappedTree = $PAST_CAP
            interface BigStar<S : CappedTree>
            interface OutCellBigSub<S : Pair2<List<$SUPPRESS MutableSet<Int>>, Any?>> : Base<Cell<out S>>
            interface SinkFirstBigSub<S : Pair2<List<$SUPPRESS MutableSet<Int>>, Any?>> : Base<Sink<S>>
            interface CovDep<out A : Pair2<$SUPPRESS MutableSet<Int>, Any?>, out B : A>
            interface DepSub<S : Pair2<$SUPPRESS MutableSet<Int>, Any?>> : Base<CovDep<S, *>>
            interface CovBase<out T>
            interface CovSub<S : Pair2<Any?, $SUPPRESS BigStar<*>>> : CovBase<S>
            class Holder<S : Pair2<$SUPPRESS MutableSet<Int>, Any?>>
            fun <T> make(): T = error("unused")
            fun <T> itemOf(b: Base<T>): T = b.item
            fun <T> makeCb(b: Base<T>): (T) -> Unit = error("unused")
            fun <T> choose(a: Base<T>, b: T): T = b
            fun <T> pass(f: (T) -> Unit): (T) -> Unit = f
            fun <T> passCellCb(f: (Cell<T>) -> Unit): (Cell<T>) -> Unit = f
            fun <T> takeSinkCbToList(f: (Sink<T>) -> Unit): List<T> = emptyList()
            fun <S : Pair2<$SUPPRESS MutableSet<Int>, Any?>> toCell(h: Holder<S>): Cell<S> = error("unused")
            fun <S : Pair2<$SUPPRESS MutableSet<Int>, Any?>> toCellBox(h: Holder<S>): Cell<Box<S>> = error("unused")
            fun <S : Pair2<$SUPPRESS MutableSet<Int>, Any?>> toCellFn(h: Holder<S>): Cell<(S) -> Unit> =
                error("unused")
            fun <S : Pair2<$SUPPRESS MutableSet<Int>, Any?>> toCellDoubleCb(
                h: Holder<S>,
            ): Cell<((S) -> Unit) -> Unit> = error("unused")
            fun <S : Pair2<$SUPPRESS MutableSet<Int>, Any?>> wrapToCb(h: Holder<S>, b: Box<S>): (S) -> Unit =
                error("unused")
            fun <S : Pair2<$SUPPRESS MutableSet<Int>, Any?>> wrapToBox(h: Holder<S>, b: Box<S>): Box<S> = b

            val controlSinkCbLeak = makeCb(make<SinkSub<in SubSwapped<MutableList<Int>, Nothing>>>())
            val sinkFirstCbLeak = makeCb(make<SinkFirstSub<in SubSwapped<MutableList<Int>, Nothing>>>())
            val sinkFirstCappedCbLeak = makeCb(make<SinkFirstBigSub<in SubSwapped<BigStar<*>, Nothing>>>())
            val redundantInCapturedCbLeak = makeCb(make<RedundantSinkSub<in SubSwapped<MutableList<Int>, Nothing>>>())
            val sinkCbToListClean = takeSinkCbToList(make<(Sink<in Pair2<MutableList<Int>, Int>>) -> Unit>())
            val sinkCbToListLeak = takeSinkCbToList(make<(Sink<in Pair2<$SUPPRESS MutableList<Int>, Int>>) -> Unit>())
            val cellInCbNarrowClean = passCellCb(make<(Cell<in Pair2<MutableList<Int>, Int>>) -> Unit>())
            val boxCapturedReadLeak = make<BoxSub<in SubSwapped<MutableList<Int>, Nothing>>>().item
            val boxCapturedCallLeak = itemOf(make<BoxSub<in SubSwapped<MutableList<Int>, Nothing>>>())
            val funCapturedCallLeak = itemOf(make<FunSub<in SubSwapped<MutableList<Int>, Nothing>>>())
            val listCapturedCallLeak = itemOf(make<ListSub<in SubSwapped<MutableList<Int>, Nothing>>>())
            val doubleCbCallLeak = itemOf(make<DoubleCbSub<in SubSwapped<MutableList<Int>, Nothing>>>())
            val cellDoubleCbCallLeak = itemOf(make<CellDoubleCbSub<in SubSwapped<MutableList<Int>, Nothing>>>())
            val sinkCbCallLeak = itemOf(make<SinkCbSub<in SubSwapped<MutableList<Int>, Nothing>>>())
            val cellInCbCallLeak = itemOf(make<CellInCbSub<in SubSwapped<MutableList<Int>, Nothing>>>())
            val sinkOfCbCallLeak = itemOf(make<SinkOfCbSub<in SubSwapped<MutableList<Int>, Nothing>>>())
            val toCellClean = toCell(make<Holder<in SubSwapped<MutableList<Int>, Nothing>>>())
            val toCellLeak = toCell(make<Holder<in SubSwapped<$SUPPRESS MutableList<Int>, Nothing>>>())
            val toCellBoxLeak = toCellBox(make<Holder<in SubSwapped<MutableList<Int>, Nothing>>>())
            val toCellFnClean = toCellFn(make<Holder<in SubSwapped<MutableList<Int>, Nothing>>>())
            val toCellFnLeak = toCellFn(make<Holder<in SubSwapped<$SUPPRESS MutableList<Int>, Nothing>>>())
            val toCellDoubleCbLeak = toCellDoubleCb(make<Holder<in SubSwapped<MutableList<Int>, Nothing>>>())
            val wrapToCbLeak = wrapToCb(
                make<Holder<in SubSwapped<$SUPPRESS MutableList<Int>, $SUPPRESS MutableSet<Int>>>>(),
                make<Box<SubSwapped<$SUPPRESS MutableList<Int>, MutableSet<Int>>>>(),
            )
            val wrapToBoxClean = wrapToBox(
                make<Holder<in SubSwapped<$SUPPRESS MutableList<Int>, $SUPPRESS MutableSet<Int>>>>(),
                make<Box<SubSwapped<$SUPPRESS MutableList<Int>, MutableSet<Int>>>>(),
            )
            val wrapToBoxLeak = wrapToBox(
                make<Holder<in SubSwapped<$SUPPRESS MutableList<Int>, Nothing>>>(),
                make<Box<SubSwapped<MutableList<Int>, Nothing>>>(),
            )
            val chooseOutCellLeak = choose(
                make<OutCellSub<in SubSwapped<$SUPPRESS MutableList<Int>, Nothing>>>(),
                make<Cell<out SubSwapped<MutableList<Int>, Nothing>>>(),
            )
            val chooseBoxLeak = choose(
                make<BoxSub<in SubSwapped<$SUPPRESS MutableList<Int>, Nothing>>>(),
                make<Box<SubSwapped<MutableList<Int>, Nothing>>>(),
            )
            val chooseDoubleCbLeak = choose(
                make<DoubleCbSub<in SubSwapped<$SUPPRESS MutableList<Int>, Nothing>>>(),
                make<((SubSwapped<MutableList<Int>, Nothing>) -> Unit) -> Unit>(),
            )
            val chooseCappedOutCellLeak = choose(
                make<OutCellBigSub<in SubSwapped<$SUPPRESS BigStar<*>, Nothing>>>(),
                make<Cell<out SubSwapped<BigStar<*>, Nothing>>>(),
            )
            val chooseStarCapturedLeak = choose(
                make<DepSub<in SubSwapped<$SUPPRESS MutableList<Int>, Nothing>>>(),
                make<CovDep<SubSwapped<$SUPPRESS MutableList<Int>, Nothing>, SubSwapped<MutableList<Int>, Nothing>>>(),
            )
            val narrowedCappedClean = pass<CovSub<in SubSwapped<$SUPPRESS BigStar<*>, Nothing>>>(
                make<(CovBase<Pair2<Any?, BigStar<*>>>) -> Unit>(),
            )
        """
        listOf(true, false).forEach { allowLocal ->
            exposedSummary(code, allowLocal = allowLocal) shouldBe listOf(
                "controlSinkCbLeak exposes mutable collections at parameter 1 → argument 1 → argument 2",
                "sinkFirstCbLeak exposes mutable collections at parameter 1 → argument 1 → argument 1",
                "sinkFirstCappedCbLeak exposes mutable collections at " +
                    "parameter 1 → argument 1 → argument 1 → argument 1",
                "redundantInCapturedCbLeak exposes mutable collections at parameter 1 → argument 1 → argument 2",
                "sinkCbToListLeak exposes mutable collections at argument 1 → argument 1",
                "boxCapturedReadLeak exposes mutable collections at argument 1 → argument 1",
                "boxCapturedCallLeak exposes mutable collections at argument 1 → argument 1",
                "funCapturedCallLeak exposes mutable collections at return → argument 1",
                "listCapturedCallLeak exposes mutable collections at argument 1 → argument 1",
                "doubleCbCallLeak exposes mutable collections at parameter 1 → parameter 1 → argument 1",
                "cellDoubleCbCallLeak exposes mutable collections at " +
                    "argument 1 → parameter 1 → parameter 1 → argument 1",
                "sinkCbCallLeak exposes mutable collections at parameter 1 → argument 1 → argument 1",
                "cellInCbCallLeak exposes mutable collections at parameter 1 → argument 1 → argument 1",
                "sinkOfCbCallLeak exposes mutable collections at argument 1 → parameter 1 → argument 1",
                "toCellLeak exposes mutable collections at argument 1 → argument 1",
                "toCellBoxLeak exposes mutable collections at argument 1 → argument 1 → argument 1",
                "toCellFnLeak exposes mutable collections at argument 1 → parameter 1 → argument 1",
                "toCellDoubleCbLeak exposes mutable collections at " +
                    "argument 1 → parameter 1 → parameter 1 → argument 1",
                "wrapToCbLeak exposes mutable collections at parameter 1 → argument 1, parameter 1 → argument 2",
                "wrapToBoxLeak exposes mutable collections at argument 1 → argument 1",
                "chooseOutCellLeak exposes mutable collections at argument 1 → argument 1",
                "chooseBoxLeak exposes mutable collections at argument 1 → argument 1",
                "chooseDoubleCbLeak exposes mutable collections at parameter 1 → parameter 1 → argument 1",
                "chooseCappedOutCellLeak exposes mutable collections at argument 1 → argument 1 → argument 1",
                "chooseStarCapturedLeak exposes mutable collections at " +
                    "argument 1 → argument 1, argument 2 → argument 1",
            )
        }
    }

    // Chained contravariant captures (such as `<A : Pair2<...>, B : A>`) expand recursively through every
    // intermediate capture and flatten intersection upper bounds without falling back to an inner lower bound.
    @Test
    fun `chained contravariant captured upper bounds expand recursively`() {
        val code = """
            interface Pair2<out F, out S> { val first: F; val second: S }
            interface SubSwapped<out X, out Y> : Pair2<Y, X>
            interface SubChild<out P, out Q> : SubSwapped<P, Q>
            interface SubChildSwapped<out P, out Q> : SubSwapped<Q, P>
            interface Left<out L> { val left: Box<L> }
            interface Right<out D, out R> { val right: Box<R> }
            interface Both<out X, out Y> : Left<Y>, Right<Int, X>
            class Box<out T>
            class ChainHolder<A : Pair2<$SUPPRESS MutableList<Int>, $SUPPRESS MutableCollection<Int>>, B : A>
            class Chain3Holder<
                A : Pair2<$SUPPRESS MutableList<Int>, $SUPPRESS MutableCollection<Int>>,
                B : A,
                C : B,
            >
            class InterChainHolder<A, B : A> where
                A : Left<$SUPPRESS MutableList<Int>>,
                A : Right<Int, $SUPPRESS MutableCollection<Int>>
            $SUPPRESS typealias CappedTree = $PAST_CAP
            interface BigStar<S : CappedTree>
            class ChainBigHolder<A : Pair2<$SUPPRESS MutableSet<Int>, $SUPPRESS BigStar<*>>, B : A>
            fun <T> make(): T = error("unused")
            fun <A : Pair2<$SUPPRESS MutableList<Int>, $SUPPRESS MutableCollection<Int>>, B : A> unboxChain(
                h: ChainHolder<A, B>,
                b: Box<B>,
            ): B? = error("unused")
            fun <A : Pair2<$SUPPRESS MutableList<Int>, $SUPPRESS MutableCollection<Int>>, B : A, C : B> unboxChain3(
                h: Chain3Holder<A, B, C>,
                b: Box<C>,
            ): C? = error("unused")
            fun <A, B : A> unboxInterChain(
                h: InterChainHolder<A, B>,
                b: Box<B>,
            ): B? where
                A : Left<$SUPPRESS MutableList<Int>>,
                A : Right<Int, $SUPPRESS MutableCollection<Int>> = error("unused")
            fun <A : Pair2<$SUPPRESS MutableSet<Int>, $SUPPRESS BigStar<*>>, B : A> unboxChainBig(
                h: ChainBigHolder<A, B>,
                b: Box<B>,
            ): B? = error("unused")

            val plainChainFirstLeak = unboxChain(
                make<ChainHolder<
                    in SubSwapped<$SUPPRESS MutableList<Int>, $SUPPRESS MutableList<Int>>,
                    in SubChild<$SUPPRESS MutableList<Int>, $SUPPRESS MutableList<Int>>,
                >>(),
                make<Box<SubChild<MutableList<Int>, $SUPPRESS MutableList<Int>>>>(),
            )
            val elvisChainFirstLeak = unboxChain(
                make<ChainHolder<
                    in SubSwapped<$SUPPRESS MutableList<Int>, $SUPPRESS MutableList<Int>>,
                    in SubChild<$SUPPRESS MutableList<Int>, $SUPPRESS MutableList<Int>>,
                >>(),
                make<Box<SubChild<MutableList<Int>, $SUPPRESS MutableList<Int>>>>(),
            ) ?: error("unused")
            val runChainFirstLeak = run {
                unboxChain(
                    make<ChainHolder<
                        in SubSwapped<$SUPPRESS MutableList<Int>, $SUPPRESS MutableList<Int>>,
                        in SubChild<$SUPPRESS MutableList<Int>, $SUPPRESS MutableList<Int>>,
                    >>(),
                    make<Box<SubChild<MutableList<Int>, $SUPPRESS MutableList<Int>>>>(),
                )
            }
            val plainChainSwappedSecondLeak = unboxChain(
                make<ChainHolder<
                    in SubSwapped<$SUPPRESS MutableList<Int>, $SUPPRESS MutableList<Int>>,
                    in SubChildSwapped<$SUPPRESS MutableList<Int>, $SUPPRESS MutableList<Int>>,
                >>(),
                make<Box<SubChildSwapped<MutableList<Int>, $SUPPRESS MutableList<Int>>>>(),
            )
            val elvisChainSwappedSecondLeak = unboxChain(
                make<ChainHolder<
                    in SubSwapped<$SUPPRESS MutableList<Int>, $SUPPRESS MutableList<Int>>,
                    in SubChildSwapped<$SUPPRESS MutableList<Int>, $SUPPRESS MutableList<Int>>,
                >>(),
                make<Box<SubChildSwapped<MutableList<Int>, $SUPPRESS MutableList<Int>>>>(),
            ) ?: error("unused")
            val elvisChainClean = unboxChain(
                make<ChainHolder<
                    in SubSwapped<$SUPPRESS MutableList<Int>, $SUPPRESS MutableList<Int>>,
                    in SubChild<$SUPPRESS MutableList<Int>, $SUPPRESS MutableList<Int>>,
                >>(),
                make<Box<SubChild<MutableList<Int>, MutableList<Int>>>>(),
            ) ?: error("unused")
            val elvisChain3FirstLeak = unboxChain3(
                make<Chain3Holder<
                    in SubSwapped<$SUPPRESS MutableList<Int>, $SUPPRESS MutableList<Int>>,
                    in SubChild<$SUPPRESS MutableList<Int>, $SUPPRESS MutableList<Int>>,
                    in SubChild<$SUPPRESS MutableList<Int>, $SUPPRESS MutableList<Int>>,
                >>(),
                make<Box<SubChild<MutableList<Int>, $SUPPRESS MutableList<Int>>>>(),
            ) ?: error("unused")
            val elvisInterChainLeftLeak = (
                unboxInterChain(
                    make<InterChainHolder<
                        in Both<$SUPPRESS MutableList<Int>, $SUPPRESS MutableList<Int>>,
                        in Both<$SUPPRESS MutableList<Int>, $SUPPRESS MutableList<Int>>,
                    >>(),
                    make<Box<Both<MutableList<Int>, $SUPPRESS MutableList<Int>>>>(),
                ) ?: error("unused")
            ).left
            val elvisInterChainRightClean = (
                unboxInterChain(
                    make<InterChainHolder<
                        in Both<$SUPPRESS MutableList<Int>, $SUPPRESS MutableList<Int>>,
                        in Both<$SUPPRESS MutableList<Int>, $SUPPRESS MutableList<Int>>,
                    >>(),
                    make<Box<Both<MutableList<Int>, $SUPPRESS MutableList<Int>>>>(),
                ) ?: error("unused")
            ).right
            val elvisInterChainLeftClean = (
                unboxInterChain(
                    make<InterChainHolder<
                        in Both<$SUPPRESS MutableList<Int>, $SUPPRESS MutableList<Int>>,
                        in Both<$SUPPRESS MutableList<Int>, $SUPPRESS MutableList<Int>>,
                    >>(),
                    make<Box<Both<$SUPPRESS MutableList<Int>, MutableList<Int>>>>(),
                ) ?: error("unused")
            ).left
            val elvisInterChainRightLeak = (
                unboxInterChain(
                    make<InterChainHolder<
                        in Both<$SUPPRESS MutableList<Int>, $SUPPRESS MutableList<Int>>,
                        in Both<$SUPPRESS MutableList<Int>, $SUPPRESS MutableList<Int>>,
                    >>(),
                    make<Box<Both<$SUPPRESS MutableList<Int>, MutableList<Int>>>>(),
                ) ?: error("unused")
            ).right
            val elvisChainBigLeak = unboxChainBig(
                make<ChainBigHolder<
                    in SubSwapped<$SUPPRESS BigStar<*>, $SUPPRESS MutableSet<Int>>,
                    in SubChild<$SUPPRESS BigStar<*>, $SUPPRESS MutableSet<Int>>,
                >>(),
                make<Box<SubChild<BigStar<*>, $SUPPRESS MutableSet<Int>>>>(),
            ) ?: error("unused")
            val elvisChainBigClean = unboxChainBig(
                make<ChainBigHolder<
                    in SubSwapped<$SUPPRESS BigStar<*>, $SUPPRESS MutableSet<Int>>,
                    in SubChild<$SUPPRESS BigStar<*>, $SUPPRESS MutableSet<Int>>,
                >>(),
                make<Box<SubChild<BigStar<*>, MutableSet<Int>>>>(),
            ) ?: error("unused")
        """
        exposedSummary(code, allowLocal = false) shouldBe listOf(
            "plainChainFirstLeak exposes mutable collections at argument 1",
            "elvisChainFirstLeak exposes mutable collections at argument 1",
            "runChainFirstLeak exposes mutable collections at argument 1",
            "plainChainSwappedSecondLeak exposes mutable collections at argument 2",
            "elvisChainSwappedSecondLeak exposes mutable collections at argument 2",
            "elvisChain3FirstLeak exposes mutable collections at argument 1",
            "elvisInterChainLeftLeak exposes mutable collections at argument 1",
            "elvisInterChainRightLeak exposes mutable collections at argument 1",
            "elvisChainBigLeak exposes mutable collections at argument 1",
        )
        exposedSummary(code, allowLocal = true) shouldBe listOf(
            "plainChainFirstLeak exposes mutable collections at argument 1",
            "elvisChainFirstLeak exposes mutable collections at argument 1",
            "runChainFirstLeak exposes mutable collections at argument 1, argument 2",
            "plainChainSwappedSecondLeak exposes mutable collections at argument 2",
            "elvisChainSwappedSecondLeak exposes mutable collections at argument 2",
            "elvisChain3FirstLeak exposes mutable collections at argument 1",
            "elvisInterChainLeftLeak exposes mutable collections at argument 1",
            "elvisInterChainRightLeak exposes mutable collections at argument 1",
            "elvisChainBigLeak exposes mutable collections at argument 1",
        )
    }

    // Expressions typed as a top-level `Captured(in X)` split into their branches for `branchParts` so lower-bound
    // consumers (`v: S` -> `(S) -> Unit`) align the branches directly to `X` instead of losing coverage through an
    // upper bound such as `Any?` or a partial supertype.
    @Test
    fun `top-level captured branches split for lower-bound consumers`() {
        val code = """
            interface Pair2<out F, out S> { val first: F; val second: S }
            interface SubSwapped<out X, out Y> : Pair2<Y, X>
            class FullHolder<S : Pair2<$SUPPRESS MutableList<Int>, $SUPPRESS MutableCollection<Int>>>
            class PartialHolder<S : Pair2<Any?, $SUPPRESS MutableCollection<Int>>>
            class AnyHolder<S>
            fun <T> make(): T = error("unused")
            fun flag(): Boolean = error("unused")
            fun <S : Pair2<$SUPPRESS MutableList<Int>, $SUPPRESS MutableCollection<Int>>> feedFull(
                h: FullHolder<S>,
                v: S,
            ): (S) -> Unit = error("unused")
            fun <S : Pair2<Any?, $SUPPRESS MutableCollection<Int>>> feedPartial(
                h: PartialHolder<S>,
                v: S,
            ): (S) -> Unit = error("unused")
            fun <S> feedAny(h: AnyHolder<S>, v: S): (S) -> Unit = error("unused")

            val feedFullElvisSecondLeak = feedFull(
                make<FullHolder<in SubSwapped<$SUPPRESS MutableList<Int>, $SUPPRESS MutableList<Int>>>>(),
                make<SubSwapped<MutableList<Int>, $SUPPRESS MutableList<Int>>?>() ?: make(),
            )
            val feedPartialElvisFirstLeak = feedPartial(
                make<PartialHolder<in SubSwapped<$SUPPRESS MutableList<Int>, $SUPPRESS MutableSet<Int>>>>(),
                make<SubSwapped<$SUPPRESS MutableList<Int>, MutableSet<Int>>?>() ?: make(),
            )
            val feedAnyElvisClean = feedAny(
                make<AnyHolder<in SubSwapped<$SUPPRESS MutableList<Int>, $SUPPRESS MutableSet<Int>>>>(),
                make<SubSwapped<MutableList<Int>, MutableSet<Int>>?>() ?: make(),
            )
            val feedAnyElvisSecondLeak = feedAny(
                make<AnyHolder<in SubSwapped<$SUPPRESS MutableList<Int>, $SUPPRESS MutableSet<Int>>>>(),
                make<SubSwapped<MutableList<Int>, $SUPPRESS MutableSet<Int>>?>() ?: make(),
            )
            val feedAnyIfSecondLeak = feedAny(
                make<AnyHolder<in SubSwapped<$SUPPRESS MutableList<Int>, $SUPPRESS MutableSet<Int>>>>(),
                if (flag()) make<SubSwapped<MutableList<Int>, $SUPPRESS MutableSet<Int>>>() else make(),
            )
            val feedAnyRunSecondLeak = feedAny(
                make<AnyHolder<in SubSwapped<$SUPPRESS MutableList<Int>, $SUPPRESS MutableSet<Int>>>>(),
                run { make<SubSwapped<MutableList<Int>, $SUPPRESS MutableSet<Int>>>() },
            )
        """
        exposedSummary(code, allowLocal = false) shouldBe listOf(
            "feedFullElvisSecondLeak exposes mutable collections at parameter 1 → argument 2",
            "feedPartialElvisFirstLeak exposes mutable collections at parameter 1 → argument 1",
            "feedAnyElvisSecondLeak exposes mutable collections at parameter 1 → argument 2",
            "feedAnyIfSecondLeak exposes mutable collections at parameter 1 → argument 2",
            "feedAnyRunSecondLeak exposes mutable collections at parameter 1 → argument 2",
        )
        exposedSummary(code, allowLocal = true) shouldBe listOf(
            "feedFullElvisSecondLeak exposes mutable collections at parameter 1 → argument 2",
            "feedPartialElvisFirstLeak exposes mutable collections at parameter 1 → argument 1",
            "feedAnyElvisSecondLeak exposes mutable collections at parameter 1 → argument 2",
            "feedAnyIfSecondLeak exposes mutable collections at parameter 1 → argument 2",
            "feedAnyRunSecondLeak exposes mutable collections at parameter 1 → argument 1, parameter 1 → argument 2",
        )
    }

    // Forwarding a value already typed as `Captured(in X)` through a bare type-parameter slot (`v: S`) or bound
    // callable receiver preserves its upper-bound coverage into covariant positions while keeping lower-bound
    // positions exact and not letting concrete non-captured values bypass lower-bound projection.
    @Test
    fun `captured contravariant values forwarded through bare type parameters preserve upper-bound coverage`() {
        val code = """
            interface Pair2<out F, out S> { val first: F; val second: S }
            interface SubSwapped<out X, out Y> : Pair2<Y, X>
            class Box<out T>
            class Cell<T>
            class UnboxHolder<S : Pair2<$SUPPRESS MutableList<Int>, $SUPPRESS MutableCollection<Int>>> {
                fun unbox(b: Box<S>): S? = error("unused")
                fun echo(v: S): S = v
                fun toList(v: S): List<S> = listOf(v)
                fun toCell(v: S): Cell<S> = error("unused")
                fun toCb(v: S): (S) -> Unit = error("unused")
            }
            fun <T> T.self(): T = this
            fun <T> make(): T = error("unused")

            val echoFirstLeak = make<UnboxHolder<
                in SubSwapped<$SUPPRESS MutableList<Int>, $SUPPRESS MutableList<Int>>,
            >>().run {
                echo(unbox(make<Box<SubSwapped<MutableList<Int>, $SUPPRESS MutableList<Int>>>>()) ?: error("unused"))
            }
            val echoClean = make<UnboxHolder<
                in SubSwapped<$SUPPRESS MutableList<Int>, $SUPPRESS MutableList<Int>>,
            >>().run {
                echo(unbox(make<Box<SubSwapped<MutableList<Int>, MutableList<Int>>>>()) ?: error("unused"))
            }
            val echoConcreteLeak = make<UnboxHolder<
                in SubSwapped<$SUPPRESS MutableList<Int>, $SUPPRESS MutableList<Int>>,
            >>().run {
                echo(make<SubSwapped<MutableList<Int>, MutableList<Int>>>())
            }
            val toListFirstLeak = make<UnboxHolder<
                in SubSwapped<$SUPPRESS MutableList<Int>, $SUPPRESS MutableList<Int>>,
            >>().run {
                toList(unbox(make<Box<SubSwapped<MutableList<Int>, $SUPPRESS MutableList<Int>>>>()) ?: error("unused"))
            }
            val toCellSecondLeak = make<UnboxHolder<
                in SubSwapped<$SUPPRESS MutableList<Int>, $SUPPRESS MutableList<Int>>,
            >>().run {
                toCell(unbox(make<Box<SubSwapped<MutableList<Int>, $SUPPRESS MutableList<Int>>>>()) ?: error("unused"))
            }
            val toCbSecondLeak = make<UnboxHolder<
                in SubSwapped<$SUPPRESS MutableList<Int>, $SUPPRESS MutableList<Int>>,
            >>().run {
                toCb(unbox(make<Box<SubSwapped<MutableList<Int>, $SUPPRESS MutableList<Int>>>>()) ?: error("unused"))
            }
            val boundRefFirstLeak = make<UnboxHolder<
                in SubSwapped<$SUPPRESS MutableList<Int>, $SUPPRESS MutableList<Int>>,
            >>().run {
                (unbox(make<Box<SubSwapped<MutableList<Int>, $SUPPRESS MutableList<Int>>>>()) ?: error("unused"))::self
            }
            val boundRefClean = make<UnboxHolder<
                in SubSwapped<$SUPPRESS MutableList<Int>, $SUPPRESS MutableList<Int>>,
            >>().run {
                (unbox(make<Box<SubSwapped<MutableList<Int>, MutableList<Int>>>>()) ?: error("unused"))::self
            }
        """
        exposedSummary(code, allowLocal = false) shouldBe listOf(
            "echoFirstLeak exposes mutable collections at argument 1",
            "echoConcreteLeak exposes mutable collections at argument 1, argument 2",
            "toListFirstLeak exposes mutable collections at argument 1 → argument 1",
            "toCellSecondLeak exposes mutable collections at argument 1 → argument 2",
            "toCbSecondLeak exposes mutable collections at parameter 1 → argument 2",
            "boundRefFirstLeak exposes mutable collections at return → argument 1",
        )
        exposedSummary(code, allowLocal = true) shouldBe listOf(
            "echoFirstLeak exposes mutable collections at argument 1, argument 2",
            "echoClean exposes mutable collections at argument 1, argument 2",
            "echoConcreteLeak exposes mutable collections at argument 1, argument 2",
            "toListFirstLeak exposes mutable collections at argument 1 → argument 1, argument 1 → argument 2",
            "toCellSecondLeak exposes mutable collections at argument 1 → argument 1, argument 1 → argument 2",
            "toCbSecondLeak exposes mutable collections at parameter 1 → argument 1, parameter 1 → argument 2",
            "boundRefFirstLeak exposes mutable collections at return → argument 1, return → argument 2",
            "boundRefClean exposes mutable collections at return → argument 1, return → argument 2",
        )
    }

    // Covariant SAM return slots align through the upper bound without leaking into lower-bound consumers, and SAM
    // parameter slots align and project nested captures under `IN_VARIANCE` polarity.
    @Test
    fun `covariant SAM return slots and SAM parameter polarity preserve exact captured coverage`() {
        val code = """
            interface Pair2<out F, out S> { val first: F; val second: S }
            interface SubSwapped<out X, out Y> : Pair2<Y, X>
            class Box<out T>
            interface Sink<in T>
            class Holder<S : Pair2<Any?, $SUPPRESS MutableCollection<Int>>>
            class FullHolder<S : Pair2<$SUPPRESS MutableList<Int>, $SUPPRESS MutableCollection<Int>>>
            class HolderList<S : Pair2<$SUPPRESS MutableList<Int>, Any?>>
            $SUPPRESS typealias CappedTree = $PAST_CAP
            interface BigStar<S : CappedTree>
            class HolderBig<S : Pair2<$SUPPRESS MutableSet<Int>, $SUPPRESS BigStar<*>>>
            fun interface CovProducer<out T> { fun get(): T }
            fun interface BoxConsumer<in T> { fun accept(b: Box<T>) }
            fun interface SinkConsumer<out T> { fun accept(s: Sink<T>) }
            fun interface CovHandler<out T> { fun handle(f: (T) -> Unit) }
            fun <T> make(): T = error("unused")
            fun <S : Pair2<Any?, $SUPPRESS MutableCollection<Int>>> feedCovSamReturn(
                h: Holder<S>,
                p: CovProducer<S>,
            ): S = p.get()
            fun <S : Pair2<$SUPPRESS MutableList<Int>, $SUPPRESS MutableCollection<Int>>> feedCovSamFull(
                h: FullHolder<S>,
                p: CovProducer<S>,
            ): S = p.get()
            fun <S : Pair2<$SUPPRESS MutableList<Int>, Any?>> feedCovSamReturnList(
                h: HolderList<S>,
                p: CovProducer<S>,
            ): S = p.get()
            fun <S : Pair2<Any?, $SUPPRESS MutableCollection<Int>>> feedCovSamCb(
                h: Holder<S>,
                p: CovProducer<S>,
            ): (S) -> Unit = error("unused")
            fun <S : Pair2<$SUPPRESS MutableSet<Int>, $SUPPRESS BigStar<*>>> feedCovSamBig(
                h: HolderBig<S>,
                p: CovProducer<S>,
            ): S = p.get()
            fun <S : Pair2<Any?, $SUPPRESS MutableCollection<Int>>> withBoxConsumer(
                h: Holder<S>,
                c: BoxConsumer<S>,
            ): (S) -> Unit = error("unused")
            fun <S : Pair2<Any?, $SUPPRESS MutableCollection<Int>>> withSinkConsumerReturn(
                h: Holder<S>,
                c: SinkConsumer<S>,
            ): S = error("unused")
            fun <S : Pair2<Any?, $SUPPRESS MutableCollection<Int>>> withSinkConsumerCb(
                h: Holder<S>,
                c: SinkConsumer<S>,
            ): (S) -> Unit = error("unused")
            fun <S : Pair2<Any?, $SUPPRESS MutableCollection<Int>>> withCovHandlerReturn(
                h: Holder<S>,
                c: CovHandler<S>,
            ): S = error("unused")
            fun <S : Pair2<Any?, $SUPPRESS MutableCollection<Int>>> withCovHandlerCb(
                h: Holder<S>,
                c: CovHandler<S>,
            ): (S) -> Unit = error("unused")

            val covSamReturnClean = feedCovSamReturn(
                make<Holder<in SubSwapped<$SUPPRESS MutableList<Int>, Nothing>>>(),
                { make<SubSwapped<MutableList<Int>, Nothing>>() },
            )
            val covSamReturnLeak = feedCovSamReturn(
                make<Holder<in SubSwapped<$SUPPRESS MutableList<Int>, Nothing>>>(),
                { make<SubSwapped<$SUPPRESS MutableList<Int>, Nothing>>() },
            )
            val covSamFullFirstLeak = feedCovSamFull(
                make<FullHolder<in SubSwapped<$SUPPRESS MutableList<Int>, $SUPPRESS MutableList<Int>>>>(),
                { make<SubSwapped<MutableList<Int>, $SUPPRESS MutableList<Int>>>() },
            )
            val covSamReturnListLeak = feedCovSamReturnList(
                make<HolderList<in SubSwapped<$SUPPRESS MutableList<Int>, Nothing>>>(),
                { make<SubSwapped<MutableList<Int>, Nothing>>() },
            )
            val covSamCbLeak = feedCovSamCb(
                make<Holder<in SubSwapped<$SUPPRESS MutableList<Int>, $SUPPRESS MutableSet<Int>>>>(),
                { make<SubSwapped<MutableList<Int>, $SUPPRESS MutableSet<Int>>>() },
            )
            val covSamBigClean = feedCovSamBig(
                make<HolderBig<in SubSwapped<$SUPPRESS BigStar<*>, $SUPPRESS MutableSet<Int>>>>(),
                { make<SubSwapped<BigStar<*>, MutableSet<Int>>>() },
            )
            val covSamBigLeak = feedCovSamBig(
                make<HolderBig<in SubSwapped<$SUPPRESS BigStar<*>, $SUPPRESS MutableSet<Int>>>>(),
                { make<SubSwapped<BigStar<*>, $SUPPRESS MutableSet<Int>>>() },
            )
            val boxSamConsumerSecondLeak = withBoxConsumer(
                make<Holder<in SubSwapped<$SUPPRESS MutableList<Int>, $SUPPRESS MutableSet<Int>>>>(),
                { _: Box<Pair2<Any?, MutableCollection<Int>>> -> Unit },
            )
            val sinkSamConsumerReturnClean = withSinkConsumerReturn(
                make<Holder<in SubSwapped<$SUPPRESS MutableList<Int>, $SUPPRESS MutableSet<Int>>>>(),
                { _: Sink<SubSwapped<MutableList<Int>, $SUPPRESS MutableSet<Int>>> -> Unit },
            )
            val sinkSamConsumerCbLeak = withSinkConsumerCb(
                make<Holder<in SubSwapped<$SUPPRESS MutableList<Int>, $SUPPRESS MutableSet<Int>>>>(),
                { _: Sink<SubSwapped<MutableList<Int>, $SUPPRESS MutableSet<Int>>> -> Unit },
            )
            val covHandlerReturnClean = withCovHandlerReturn(
                make<Holder<in SubSwapped<$SUPPRESS MutableList<Int>, $SUPPRESS MutableSet<Int>>>>(),
                { _: (SubSwapped<MutableList<Int>, $SUPPRESS MutableSet<Int>>) -> Unit -> Unit },
            )
            val covHandlerCbLeak = withCovHandlerCb(
                make<Holder<in SubSwapped<$SUPPRESS MutableList<Int>, $SUPPRESS MutableSet<Int>>>>(),
                { _: (SubSwapped<MutableList<Int>, $SUPPRESS MutableSet<Int>>) -> Unit -> Unit },
            )
        """
        exposedSummary(code, allowLocal = false) shouldBe listOf(
            "covSamReturnLeak exposes mutable collections at argument 2",
            "covSamFullFirstLeak exposes mutable collections at argument 1",
            "covSamReturnListLeak exposes mutable collections at argument 1",
            "covSamCbLeak exposes mutable collections at parameter 1 → argument 1, parameter 1 → argument 2",
            "covSamBigLeak exposes mutable collections at argument 1",
            "boxSamConsumerSecondLeak exposes mutable collections at parameter 1 → argument 2",
            "sinkSamConsumerCbLeak exposes mutable collections at parameter 1 → argument 1, parameter 1 → argument 2",
            "covHandlerCbLeak exposes mutable collections at parameter 1 → argument 1, parameter 1 → argument 2",
        )
        exposedSummary(code, allowLocal = true).map { message ->
            if (message.startsWith("covSamBig")) message.substringBefore(EXPOSES) else message
        } shouldBe listOf(
            "covSamReturnClean exposes mutable collections at argument 2",
            "covSamReturnLeak exposes mutable collections at argument 2",
            "covSamFullFirstLeak exposes mutable collections at argument 1, argument 2",
            "covSamReturnListLeak exposes mutable collections at argument 1",
            "covSamCbLeak exposes mutable collections at parameter 1 → argument 1, parameter 1 → argument 2",
            "covSamBigClean",
            "covSamBigLeak",
            "boxSamConsumerSecondLeak exposes mutable collections at parameter 1 → argument 1, parameter 1 → argument 2",
            "sinkSamConsumerReturnClean exposes mutable collections at argument 2",
            "sinkSamConsumerCbLeak exposes mutable collections at parameter 1 → argument 1, parameter 1 → argument 2",
            "covHandlerReturnClean exposes mutable collections at argument 2",
            "covHandlerCbLeak exposes mutable collections at parameter 1 → argument 1, parameter 1 → argument 2",
        )
    }

    // An invariant SAM parameter keeps the lower bound of its captured argument (`InvHandler<in X>`), even where a
    // parameter slot reads that argument's upper bound (`(T) -> Unit`) or collapses it (`Cell<T>`).
    @Test
    fun `invariant SAM type parameters keep lower-bound coverage from parameter slots`() {
        val code = """
            interface Pair2<out F, out S> { val first: F; val second: S }
            interface SubSwapped<out X, out Y> : Pair2<Y, X>
            class Box<out T>
            class Cell<T>
            class Holder<S : Pair2<Any?, $SUPPRESS MutableCollection<Int>>>
            fun interface InvHandler<T> { fun handle(f: (T) -> Unit) }
            fun interface InvCellConsumer<T> { fun accept(c: Cell<T>) }
            fun interface InvInCellConsumer<T> { fun accept(c: Cell<in T>) }
            fun interface InvBoxConsumer<T> { fun accept(b: Box<T>) }
            fun interface MixedHandler<out A, B> { fun handle(a: (A) -> Unit, b: (B) -> Unit) }
            fun <T> make(): T = error("unused")
            fun <S : Pair2<Any?, $SUPPRESS MutableCollection<Int>>> withHandler(
                h: Holder<S>,
                c: InvHandler<S>,
            ): (S) -> Unit = error("unused")
            fun <S : Pair2<Any?, $SUPPRESS MutableCollection<Int>>> withCell(
                h: Holder<S>,
                c: InvCellConsumer<S>,
            ): (S) -> Unit = error("unused")
            fun <S : Pair2<Any?, $SUPPRESS MutableCollection<Int>>> withInCell(
                h: Holder<S>,
                c: InvInCellConsumer<S>,
            ): (S) -> Unit = error("unused")
            fun <S : Pair2<Any?, $SUPPRESS MutableCollection<Int>>> withBox(
                h: Holder<S>,
                c: InvBoxConsumer<S>,
            ): (S) -> Unit = error("unused")
            fun <S : Pair2<Any?, $SUPPRESS MutableCollection<Int>>> withMixed(
                h: Holder<S>,
                c: MixedHandler<S, S>,
            ): (S) -> Unit = error("unused")

            val handlerClean = withHandler(
                make<Holder<in SubSwapped<$SUPPRESS MutableList<Int>, $SUPPRESS MutableSet<Int>>>>(),
                { _: (SubSwapped<MutableList<Int>, MutableSet<Int>>) -> Unit -> Unit },
            )
            val handlerSecondLeak = withHandler(
                make<Holder<in SubSwapped<$SUPPRESS MutableList<Int>, $SUPPRESS MutableSet<Int>>>>(),
                { _: (SubSwapped<MutableList<Int>, $SUPPRESS MutableSet<Int>>) -> Unit -> Unit },
            )
            val cellClean = withCell(
                make<Holder<in SubSwapped<$SUPPRESS MutableList<Int>, $SUPPRESS MutableSet<Int>>>>(),
                { _: Cell<in SubSwapped<MutableList<Int>, MutableSet<Int>>> -> Unit },
            )
            val cellFirstLeak = withCell(
                make<Holder<in SubSwapped<$SUPPRESS MutableList<Int>, $SUPPRESS MutableSet<Int>>>>(),
                { _: Cell<in SubSwapped<$SUPPRESS MutableList<Int>, MutableSet<Int>>> -> Unit },
            )
            val inCellClean = withInCell(
                make<Holder<in SubSwapped<$SUPPRESS MutableList<Int>, $SUPPRESS MutableSet<Int>>>>(),
                { _: Cell<in SubSwapped<MutableList<Int>, MutableSet<Int>>> -> Unit },
            )
            val inCellFirstLeak = withInCell(
                make<Holder<in SubSwapped<$SUPPRESS MutableList<Int>, $SUPPRESS MutableSet<Int>>>>(),
                { _: Cell<in SubSwapped<$SUPPRESS MutableList<Int>, MutableSet<Int>>> -> Unit },
            )
            val boxSecondLeak = withBox(
                make<Holder<in SubSwapped<$SUPPRESS MutableList<Int>, $SUPPRESS MutableSet<Int>>>>(),
                { _: Box<Pair2<Any?, MutableCollection<Int>>> -> Unit },
            )
            val mixedClean = withMixed(
                make<Holder<in SubSwapped<$SUPPRESS MutableList<Int>, $SUPPRESS MutableSet<Int>>>>(),
                {
                        _: (SubSwapped<$SUPPRESS MutableList<Int>, $SUPPRESS MutableSet<Int>>) -> Unit,
                        _: (SubSwapped<MutableList<Int>, MutableSet<Int>>) -> Unit,
                    ->
                },
            )
            val mixedCovariantLeak = withMixed(
                make<Holder<in SubSwapped<$SUPPRESS MutableList<Int>, $SUPPRESS MutableSet<Int>>>>(),
                {
                        _: (SubSwapped<MutableList<Int>, MutableSet<Int>>) -> Unit,
                        _: (SubSwapped<$SUPPRESS MutableList<Int>, $SUPPRESS MutableSet<Int>>) -> Unit,
                    ->
                },
            )
        """
        exposedSummary(code, allowLocal = false) shouldBe listOf(
            "handlerSecondLeak exposes mutable collections at parameter 1 → argument 2",
            "cellFirstLeak exposes mutable collections at parameter 1 → argument 1",
            "inCellFirstLeak exposes mutable collections at parameter 1 → argument 1",
            "boxSecondLeak exposes mutable collections at parameter 1 → argument 2",
            "mixedCovariantLeak exposes mutable collections at parameter 1 → argument 1, parameter 1 → argument 2",
        )
    }

    // The lower-bound reading above applies only below captured arguments. With a concrete argument, a written `in X`
    // must not cover the `out Y` it converts to, since the declaration exposes `Y`.
    @Test
    fun `invariant SAM type parameters keep concrete projections of parameter slots apart`() {
        val code = """
            class Duo<out X>
            class Cell<T : Duo<$SUPPRESS MutableCollection<Int>>>
            fun interface InvHandler<A : Duo<$SUPPRESS MutableCollection<Int>>> { fun handle(f: (Cell<out A>) -> Unit) }
            fun interface MixedHandler<out A : Duo<$SUPPRESS MutableCollection<Int>>, B> {
                fun handle(f: (Cell<out A>) -> Unit, unused: B)
            }
            fun <T> make(): T = error("unused")
            fun <A : Duo<$SUPPRESS MutableCollection<Int>>> withHandler(a: Cell<A>, h: InvHandler<A>): A =
                error("unused")
            fun <A : Duo<$SUPPRESS MutableCollection<Int>>> withMixed(a: Cell<A>, h: MixedHandler<A, Unit>): A =
                error("unused")

            val handlerLeak = withHandler(
                make<Cell<Duo<$SUPPRESS MutableCollection<Int>>>>(),
                { _: (Cell<in Duo<MutableList<Int>>>) -> Unit -> },
            )
            val handlerClean = withHandler(
                make<Cell<Duo<$SUPPRESS MutableCollection<Int>>>>(),
                { _: (Cell<out Duo<MutableCollection<Int>>>) -> Unit -> },
            )
            val mixedLeak = withMixed(
                make<Cell<Duo<$SUPPRESS MutableCollection<Int>>>>(),
                { _: (Cell<in Duo<MutableList<Int>>>) -> Unit, _: Unit -> },
            )
            val mixedClean = withMixed(
                make<Cell<Duo<$SUPPRESS MutableCollection<Int>>>>(),
                { _: (Cell<out Duo<MutableCollection<Int>>>) -> Unit, _: Unit -> },
            )
        """
        exposedSummary(code, allowLocal = false) shouldBe listOf(
            "handlerLeak exposes mutable collections at argument 1",
            "mixedLeak exposes mutable collections at argument 1",
        )
    }

    // Outer-receiver scope functions, `by lazy` delegates, capped `BigStar<*>` elvis expressions, and property /
    // callable-reference accesses on a top-level `Captured(in X)` all preserve exact upper-bound coverage.
    @Test
    fun `captured contravariant results across scope functions delegates properties and capped stars`() {
        val code = """
            interface Pair2<out F, out S> {
                val first: F
                val second: S
                val firstBox: Box<F>
                val secondBox: Box<S>
            }
            interface SubSwapped<out X, out Y> : Pair2<Y, X>
            class Box<out T>
            class Holder<S : Pair2<$SUPPRESS MutableList<Int>, $SUPPRESS MutableCollection<Int>>>
            $SUPPRESS typealias CappedTree = $PAST_CAP
            interface BigStar<S : CappedTree>
            class HolderBig<S : Pair2<$SUPPRESS MutableSet<Int>, $SUPPRESS BigStar<*>>>
            fun <T> make(): T = error("unused")
            fun <S : Pair2<$SUPPRESS MutableList<Int>, $SUPPRESS MutableCollection<Int>>> unbox(
                h: Holder<S>,
                b: Box<S>,
            ): S? = error("unused")
            fun <S : Pair2<$SUPPRESS MutableSet<Int>, $SUPPRESS BigStar<*>>> unboxBig(
                h: HolderBig<S>,
                b: Box<S>,
            ): S? = error("unused")

            val alsoFirstLeak = (
                unbox(
                    make<Holder<in SubSwapped<$SUPPRESS MutableList<Int>, $SUPPRESS MutableList<Int>>>>(),
                    make<Box<SubSwapped<MutableList<Int>, $SUPPRESS MutableList<Int>>>>(),
                ) ?: error("unused")
            ).also { }
            val withFirstLeak = with(
                unbox(
                    make<Holder<in SubSwapped<$SUPPRESS MutableList<Int>, $SUPPRESS MutableList<Int>>>>(),
                    make<Box<SubSwapped<MutableList<Int>, $SUPPRESS MutableList<Int>>>>(),
                ) ?: error("unused"),
            ) { this }
            val safeLetFirstLeak = unbox(
                make<Holder<in SubSwapped<$SUPPRESS MutableList<Int>, $SUPPRESS MutableList<Int>>>>(),
                make<Box<SubSwapped<MutableList<Int>, $SUPPRESS MutableList<Int>>>>(),
            )?.let { it }
            val lazyFirstLeak by lazy {
                unbox(
                    make<Holder<in SubSwapped<$SUPPRESS MutableList<Int>, $SUPPRESS MutableList<Int>>>>(),
                    make<Box<SubSwapped<MutableList<Int>, $SUPPRESS MutableList<Int>>>>(),
                ) ?: error("unused")
            }
            val elvisBigLeak = unboxBig(
                make<HolderBig<in SubSwapped<$SUPPRESS BigStar<*>, $SUPPRESS MutableSet<Int>>>>(),
                make<Box<SubSwapped<BigStar<*>, $SUPPRESS MutableSet<Int>>>>(),
            ) ?: error("unused")
            val elvisBigClean = unboxBig(
                make<HolderBig<in SubSwapped<$SUPPRESS BigStar<*>, $SUPPRESS MutableSet<Int>>>>(),
                make<Box<SubSwapped<BigStar<*>, MutableSet<Int>>>>(),
            ) ?: error("unused")
            val propFirstLeak = (
                unbox(
                    make<Holder<in SubSwapped<$SUPPRESS MutableList<Int>, $SUPPRESS MutableList<Int>>>>(),
                    make<Box<SubSwapped<MutableList<Int>, $SUPPRESS MutableList<Int>>>>(),
                ) ?: error("unused")
            ).firstBox
            val propSecondClean = (
                unbox(
                    make<Holder<in SubSwapped<$SUPPRESS MutableList<Int>, $SUPPRESS MutableList<Int>>>>(),
                    make<Box<SubSwapped<MutableList<Int>, $SUPPRESS MutableList<Int>>>>(),
                ) ?: error("unused")
            ).secondBox
            val propRefFirstLeak = (
                unbox(
                    make<Holder<in SubSwapped<$SUPPRESS MutableList<Int>, $SUPPRESS MutableList<Int>>>>(),
                    make<Box<SubSwapped<MutableList<Int>, $SUPPRESS MutableList<Int>>>>(),
                ) ?: error("unused")
            )::first
            val propRefSecondClean = (
                unbox(
                    make<Holder<in SubSwapped<$SUPPRESS MutableList<Int>, $SUPPRESS MutableList<Int>>>>(),
                    make<Box<SubSwapped<MutableList<Int>, $SUPPRESS MutableList<Int>>>>(),
                ) ?: error("unused")
            )::second
        """
        exposedSummary(code, allowLocal = false) shouldBe listOf(
            "alsoFirstLeak exposes mutable collections at argument 1",
            "withFirstLeak exposes mutable collections at argument 1",
            "safeLetFirstLeak exposes mutable collections at argument 1",
            "lazyFirstLeak exposes mutable collections at argument 1",
            "elvisBigLeak exposes mutable collections at argument 1",
            "propFirstLeak exposes mutable collections at argument 1",
            "propRefFirstLeak exposes mutable collections at argument 1",
        )
        exposedSummary(code, allowLocal = true) shouldBe listOf(
            "alsoFirstLeak exposes mutable collections at argument 1",
            "withFirstLeak exposes mutable collections at argument 1",
            "safeLetFirstLeak exposes mutable collections at argument 1",
            "lazyFirstLeak exposes mutable collections at argument 1, argument 2",
            "elvisBigLeak exposes mutable collections at argument 1",
            "propFirstLeak exposes mutable collections at argument 1",
            "propRefFirstLeak exposes mutable collections at argument 1",
        )
    }

    private companion object {
        const val SUPPRESS = "@Suppress(\"AvoidMutableCollections\")"
        const val EXPOSES = " exposes "

        fun pairs(depth: Int): String =
            if (depth == 0) "MutableList<Int>" else "Pair<${pairs(depth - 1)}, ${pairs(depth - 1)}>"

        // 3 and 65 mutable positions, below and past MAX_MUTABLE_POSITIONS.
        val BELOW_CAP = "Pair<${pairs(1)}, MutableList<Int>>"
        val PAST_CAP = "Pair<${pairs(6)}, MutableList<Int>>"
    }
}
