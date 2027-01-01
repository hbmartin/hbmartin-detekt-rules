package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.test.TestConfig
import dev.detekt.test.junit.KotlinCoreEnvironmentTest
import dev.detekt.test.lintWithContext
import dev.detekt.test.utils.KotlinAnalysisApiEngine
import dev.detekt.test.utils.KotlinEnvironmentContainer
import io.kotest.assertions.withClue
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import org.jetbrains.kotlin.config.LanguageVersionSettingsImpl
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertTimeout
import org.junit.jupiter.api.assertTimeoutPreemptively
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration

@KotlinCoreEnvironmentTest
internal class CollectionBudgetTest(private val env: KotlinEnvironmentContainer) {
    private val config = TestConfig("allowPrivate" to true, "allowLocal" to true)

    private fun checkWork(code: String, seconds: Long, names: List<String>): MutableCollectionAnalysis.Work {
        val rule = AvoidMutableCollections(config)
        // lintWithContext also times compiler startup and diagnostics. Compile the full
        // input first, then apply the original file-visit limit to the rule itself.
        val findings = KotlinAnalysisApiEngine().use { engine ->
            val settings = LanguageVersionSettingsImpl.DEFAULT
            val file = engine.compile(
                code, emptyList(), env.javaSourceRoots, env.jvmClasspathRoots, false, settings,
            )
            assertTimeout(Duration.ofSeconds(seconds)) { rule.visitFile(file, settings) }
        }
        findings.map { (it.entity.ktElement as? KtNamedFunction)?.name } shouldBe names
        val work = checkNotNull(rule.lastWork)
        // The only reported sites in these workloads are exposed signatures. Local callbacks
        // and call sites must not enter the coverage graph or trigger repeated traversal.
        work.nodes shouldBe 0
        work.edges shouldBe 0
        work.classifications shouldBeLessThanOrEqual (code.lines().size * 5)
        work.relationships shouldBeLessThanOrEqual (code.lines().size * 4)
        return work
    }

    @Test
    fun `callback alias budget`() {
        val aliases = (1..4800).joinToString("\n") { level -> "val c$level = c${level - 1}" }
        val code = """
            fun callback() = ({ kept: MutableList<Int> -> kept.size } to 1).let { (callback, _) ->
                val c0 = callback
                $aliases
                c0
            }
            """.trimIndent()
        checkWork(code, 10, listOf("callback"))
    }

    @Test
    fun `callback declaration budget`() {
        val callbacks = (1..2_000).joinToString("\n") { "val cb$it = { callback$it: MutableList<Int> -> callback$it.clear() }" }
        val code = """
            class Registry<T>(var handler: T? = null)
            fun example() = run {
                $callbacks
                Registry<(MutableList<Int>) -> Unit>().apply { handler = cb1 }
            }
            """.trimIndent()
        checkWork(code, 10, listOf("example"))
    }

    @Test
    fun `shared helper budget`() {
        val helpers = (1..10).joinToString("\n") { "fun step$it() { step${it - 1}(); step${it - 1}() }" }
        val code = """
            class Registry<T>(var handler: T? = null, var onReady: (() -> Unit)? = null)
            fun example() = Registry<(MutableList<Int>) -> Unit>().apply {
                var cb: (MutableList<Int>) -> Unit = { before: MutableList<Int> -> before.clear() }
                cb = { atEscape: MutableList<Int> -> atEscape.clear() }
                fun step0() {}
                $helpers
                step10()
                onReady = { handler = cb }
                step10()
                cb = { later: MutableList<Int> -> later.clear() }
            }
            """.trimIndent()
        checkWork(code, 5, listOf("example"))
    }

    @Test
    fun `infix predicate budget`() {
        val declarations = (1..800).joinToString("\n") { index ->
            "infix fun Int.step$index(other: Int) = handle.parameters.isEmpty() && other == $index"
        }
        val code = constructionCode(
            """
                class Local { init { publish() } }
                Local::class.constructors.count { handle ->
                    $declarations
                    true
                }
            """.trimIndent(),
            members = "",
        )
        checkWork(code, 10, listOf("check"))
    }

    @Test
    fun `shared registry budget`() {
        val locals = (1..120).joinToString("\n") { index ->
            "class C$index { val p = { handle.parameters.isEmpty() } }\nC$index().p()"
        }
        val single = constructionCode(
            """
                class Local { init { publish() } }
                Local::class.constructors.count { handle ->
                    $locals
                    true
                }
            """.trimIndent(),
            members = "",
        )
        val check = single.substring(single.indexOf("fun check()"))
        val code = single + (2..40).joinToString("") { index -> "\n" + check.replace("fun check()", "fun check$index()") }
        checkWork(code, 10, listOf("check") + (2..40).map { "check$it" })
    }

    @Test
    fun `wide allocation budget`() {
        val boxes = List(WIDE_ALLOCATIONS) { "Box()" }.joinToString("\n")
        val branches = (1..WIDE_ALLOCATIONS).joinToString("\n") { index -> "$index -> Item()" }
        val code = constructionCode(
            """
                class Local { init { publish() } }
                Local::class.constructors.count { handle ->
                    class Item : Target { override fun go() { $REFLECTIVE_CALL } }
                    class Box {
                        fun make(n: Int): Target = when (n) {
                            $branches
                            else -> Item()
                        }
                    }
                    $boxes
                    Published.retained = Box()
                    true
                }
            """.trimIndent(),
            members = "",
            topLevel = "interface Target { fun go() }",
        )
        checkWork(code, 5, listOf("check"))
    }

    @Test
    fun `large reordered zip`() {
        val code = """
            class Registry<T>(var handler: T? = null, var writer: (() -> Unit)? = null, var reader: (() -> Unit)? = null)
            fun unknown(): Sequence<Int> = error("opaque")
            fun earlier() = Registry<(MutableList<Int>) -> Unit>().apply {
                var current: (MutableList<Int>) -> Unit = { _: List<Int> -> }
                unknown().take(Int.MAX_VALUE).zip(unknown()).shuffled().onEach {
                    writer = { current = { installed: MutableList<Int> -> installed.clear() } }
                }.filter { kotlin.random.Random.nextBoolean() }.take(2).toList()
                reader = { handler = current }
            }
            fun collection() = Registry<(MutableList<Int>) -> Unit>().apply {
                val callbacks = mutableListOf<(MutableList<Int>) -> Unit>()
                unknown().take(Int.MAX_VALUE).zip(unknown()).shuffled().onEach {
                    callbacks.add { collected: MutableList<Int> -> collected.clear() }
                }.filter { kotlin.random.Random.nextBoolean() }.take(2).toList()
                handler = callbacks.firstOrNull()
            }
        """.trimIndent()
        val names = listOf("earlier", "collection")
        val large = checkWork(code, 45, names)
        checkWork(code.replace("Int.MAX_VALUE", "3"), 45, names) shouldBe large
    }

    @Test
    fun `published callback zip`() {
        val cases = mapOf(
            "stationary" to "false",
            "mixed" to "kotlin.random.Random.nextBoolean()",
        )
        val code = cases.entries.joinToString(
            separator = "\n",
            prefix = "class Registry<T>(var handler: T? = null)\nfun unknown(): Sequence<Int> = error(\"opaque\")\n",
        ) { (name, predicate) ->
            """
            fun ${name}Case() = Registry<(MutableList<Int>) -> Unit>().apply {
                var current: (MutableList<Int>) -> Unit = { _: List<Int> -> }
                unknown().take(Int.MAX_VALUE).zip(unknown()).shuffled().onEach {
                    current = { $name: MutableList<Int> -> $name.clear() }
                }.filter { $predicate }.take(2).toList()
                handler = current
            }
            """.trimIndent()
        }
        val names = listOf("stationaryCase", "mixedCase")
        val large = checkWork(code, 45, names)
        checkWork(code.replace("Int.MAX_VALUE", "3"), 45, names) shouldBe large
    }

    @Test
    fun `non collection calls in nested lambdas do not trigger builder resolution`() {
        fun lookups(count: Int): Int {
            val code = """
                fun block(body: () -> Unit) = body()
                fun ping() = 0
                fun demo() {
                    block { block { block { block { block {
                        ${"ping()\n".repeat(count)}
                    } } } } }
                    mutableListOf(1)
                }
            """.trimIndent()
            val rule = AvoidMutableCollections(Config.empty)
            rule.lintWithContext(env, code).map { it.entity.ktElement.text } shouldBe listOf("mutableListOf(1)")
            return checkNotNull(rule.lastWork).builderLookups
        }

        for (size in listOf(0, 100, 200)) lookups(size) shouldBe 0
    }

    @Test
    fun `builder decisions are shared within a visit and reset on the next file`() {
        val rule = AvoidMutableCollections(Config.empty)
        val body = "mutableListOf(1)\n".repeat(50)
        val code = "fun f() { buildList<Int> { $body }; mutableSetOf(2) }"
        rule.lintWithContext(env, code).map { it.entity.ktElement.text } shouldBe listOf("mutableSetOf(2)")
        checkNotNull(rule.lastWork).builderLookups shouldBe 1
        val custom = "fun <T> buildList(body: () -> Unit) = body()\n$code"
        rule.lintWithContext(env, custom).size shouldBe 51
        checkNotNull(rule.lastWork).builderLookups shouldBe 1
    }

    @Test
    fun `non collection destructuring and local types do not trigger builder resolution`() {
        val destructuring = """
            fun block(body: () -> Unit) = body()
            fun demo() {
                block { block { block { val (a, b) = 1 to 2; a + b } } }
                mutableListOf(1)
            }
        """.trimIndent()
        val defaultRule = AvoidMutableCollections(Config.empty)
        defaultRule.lintWithContext(env, destructuring).map { it.entity.ktElement.text } shouldBe
            listOf("mutableListOf(1)")
        checkNotNull(defaultRule.lastWork).builderLookups shouldBe 0

        val localType = """
            fun block(body: () -> Unit) = body()
            fun demo() {
                block { block { block { val xs: MutableList<Int> = mutableListOf(1); xs.size } } }
            }
            val exposed = mutableSetOf(2)
        """.trimIndent()
        val allowLocalRule = AvoidMutableCollections(config)
        allowLocalRule.lintWithContext(env, localType).map { it.entity.ktElement.text } shouldBe
            listOf("mutableSetOf(2)")
        checkNotNull(allowLocalRule.lastWork).builderLookups shouldBe 0
    }

    @Test
    fun `bounded star projection DAGs stay bounded on clean and mutable types`() {
        val cleanLevels = (1..24).joinToString("\n") { i ->
            "interface L$i<X : L${i - 1}<*, *>, Y : L${i - 1}<*, *>>"
        }
        val cleanCode = """
            interface L0<X : Int, Y : Int>
            $cleanLevels
            val clean: L24<*, *>? = null
            val positive = mutableListOf(1)
        """.trimIndent()
        val cleanRule = AvoidMutableCollections(Config.empty)
        val cleanFindings = KotlinAnalysisApiEngine().use { engine ->
            val settings = LanguageVersionSettingsImpl.DEFAULT
            val file = engine.compile(
                cleanCode, emptyList(), env.javaSourceRoots, env.jvmClasspathRoots, false, settings,
            )
            assertTimeout(Duration.ofSeconds(5)) { cleanRule.visitFile(file, settings) }
        }
        cleanFindings.map { it.entity.ktElement.text } shouldBe listOf("mutableListOf(1)")
        checkNotNull(cleanRule.lastWork).classifications shouldBeLessThanOrEqual 250

        val mutableLevels = (1..20).joinToString("\n") { i ->
            "interface M$i<X : M${i - 1}<*, *>, Y : M${i - 1}<*, *>>"
        }
        val mutableCode = """
            @Suppress("AvoidMutableCollections")
            interface M0<X : MutableList<Int>, Y : MutableList<Int>>
            $mutableLevels
            val dense: M20<*, *>? = null
        """.trimIndent()
        val mutableRule = AvoidMutableCollections(Config.empty)
        val mutableFindings = KotlinAnalysisApiEngine().use { engine ->
            val settings = LanguageVersionSettingsImpl.DEFAULT
            val file = engine.compile(
                mutableCode, emptyList(), env.javaSourceRoots, env.jvmClasspathRoots, false, settings,
            )
            assertTimeout(Duration.ofSeconds(5)) { mutableRule.visitFile(file, settings) }
        }
        mutableFindings.last().entity.ktElement.text shouldBe "M20<*, *>?"
        mutableFindings.size shouldBe 43
        checkNotNull(mutableRule.lastWork).classifications shouldBeLessThanOrEqual 500

        val inferredCode = """
            @Suppress("AvoidMutableCollections")
            interface M0<X : MutableList<Int>, Y : MutableList<Int>>
            $mutableLevels
            val inferredDense = listOf<M20<*, *>>()
        """.trimIndent()
        val inferredRule = AvoidMutableCollections(Config.empty)
        val inferredFindings = KotlinAnalysisApiEngine().use { engine ->
            val settings = LanguageVersionSettingsImpl.DEFAULT
            val file = engine.compile(
                inferredCode, emptyList(), env.javaSourceRoots, env.jvmClasspathRoots, false, settings,
            )
            assertTimeout(Duration.ofSeconds(5)) { inferredRule.visitFile(file, settings) }
        }
        inferredFindings.last().entity.ktElement.text shouldBe "M20<*, *>"
        inferredFindings.none { " exposes " in it.message } shouldBe true
        inferredFindings.size shouldBe 43
        checkNotNull(inferredRule.lastWork).classifications shouldBeLessThanOrEqual 800
    }

    @Test
    fun `capped prefixes align through a narrowing cast of a star projection DAG in bounded work`() {
        val levels = (1..20).joinToString("\n") { i ->
            "interface M$i<X : M${i - 1}<*, *>, Y : M${i - 1}<*, *>>"
        }
        val code = """
            @Suppress("AvoidMutableCollections")
            interface M0<X : MutableList<Int>, Y : MutableList<Int>>
            $levels
            interface Narrow<X : M19<*, *>, Y : M19<*, *>> : M20<X, Y>
            fun <T> make(): T = error("unused")
            val narrowed = make<M20<*, *>>() as @Suppress("AvoidMutableCollections") Narrow<*, *>
        """.trimIndent()
        val rule = AvoidMutableCollections(Config.empty)
        val findings = KotlinAnalysisApiEngine().use { engine ->
            val settings = LanguageVersionSettingsImpl.DEFAULT
            val file = engine.compile(code, emptyList(), env.javaSourceRoots, env.jvmClasspathRoots, false, settings)
            assertTimeout(Duration.ofSeconds(5)) { rule.visitFile(file, settings) }
        }
        findings.count { it.entity.ktElement.text == "M20<*, *>" } shouldBe 1
        findings.none { " exposes " in it.message } shouldBe true
        checkNotNull(rule.lastWork).classifications shouldBeLessThanOrEqual 1_000
    }

    @Test
    fun `concrete DAG alignment, duplicating alignPath, star-bound pathsTo, and projectPrefix stay bounded`() {
        val starLevels = (1..6).joinToString("\n") { i ->
            "interface M$i<X : M${i - 1}<*, *>, Y : M${i - 1}<*, *>>"
        }
        val concreteS = (1..14).joinToString("\n") { i -> "typealias S$i = InvBox2<S${i - 1}, S${i - 1}>" }
        val concreteT = (1..14).joinToString("\n") { i -> "typealias T$i = InvBox2<T${i - 1}, T${i - 1}>" }
        val dupTarget = (1..12).joinToString("\n") { i -> "typealias B$i = CoBox2<B${i - 1}, B${i - 1}>" }
        val dupSource = "Dup<".repeat(12) + "B0" + ">".repeat(12)
        val pathDag = (2..10).joinToString("\n") { i -> "typealias D$i<T> = Pair<D${i - 1}<T>, D${i - 1}<T>>" }
        val dupCalls = "dup(".repeat(10) + "make<M6<*, *>>()" + ")".repeat(10)
        val code = """
            open class Super<T>
            class Sub<T> : Super<T>()
            class InvBox2<A, B>
            open class CoBox2<out A, out B>
            class Dup<out T> : CoBox2<T, T>()
            interface Box<T>
            interface BoxB<T>
            @Suppress("AvoidMutableCollections") typealias M = MutableList<Int>
            @Suppress("AvoidMutableCollections") interface M0<X : MutableList<Int>, Y : MutableList<Int>>
            $starLevels
            typealias S0 = Super<M>
            $concreteS
            typealias T0 = Sub<M>
            $concreteT
            typealias B0 = M6<*, *>
            $dupTarget
            typealias D1<T> = Pair<T, T>
            $pathDag
            @Suppress("AvoidMutableCollections") interface K<A, B> where B : Box<D8<A>>, B : BoxB<D8<M6<*, *>>>
            interface Self<out T : Self<T, M>, out M>
            interface SubSelf<out T : SubSelf<T, M>, out M> : Self<T, M>
            fun <T> make(): T = error("unused")
            fun <T> dup(x: T): Pair<T, T> = x to x
            fun <T> mirror(x: D8<T>): D8<T> = x
            fun check() {
                val concreteDag = make<S14>() as @Suppress("AvoidMutableCollections") T14
                val dupAlignPath = make<$dupSource>() as @Suppress("AvoidMutableCollections") B12
                val starPathsDag = listOf<K<String, *>>()
                val mirroredDag = mirror(make<D8<M6<*, *>>>())
                val dupChain = $dupCalls
                val cyclicSelf = make<Self<*, M6<*, *>>>() as @Suppress("AvoidMutableCollections") SubSelf<*, M6<*, *>>
                listOf(concreteDag, dupAlignPath, starPathsDag, mirroredDag, dupChain, cyclicSelf).hashCode()
            }
        """.trimIndent()
        val rule = AvoidMutableCollections(Config.empty)
        val findings = KotlinAnalysisApiEngine().use { engine ->
            val settings = LanguageVersionSettingsImpl.DEFAULT
            val file = engine.compile(code, emptyList(), env.javaSourceRoots, env.jvmClasspathRoots, false, settings)
            assertTimeout(Duration.ofSeconds(5)) { rule.visitFile(file, settings) }
        }
        findings.count { it.entity.ktElement.text == "S14" } shouldBe 1
        findings.none { it.message.startsWith("cyclicSelf exposes ") } shouldBe true
        checkNotNull(rule.lastWork).classifications shouldBeLessThanOrEqual 10_000
    }

    @Test
    fun `star DAGs beside a written argument and repeated skipped parameters stay bounded`() {
        fun levels(name: String, params: String, args: String) = (2..24).joinToString("\n") { i ->
            "interface $name$i<${params}X : $name${i - 1}<$args*, *>, Y : $name${i - 1}<$args*, *>>"
        }
        val code = """
            interface M1<X, Y>
            ${levels("M", "", "")}
            interface N1<T, X, Y>
            ${levels("N", "T, ", "T, ")}
            interface WrittenSibling<A, B : M24<*, *>>
            interface SkippedParam<A, B : N24<A, *, *>>
            val written = listOf<WrittenSibling<MutableList<Int>, *>>()
            val skipped: SkippedParam<String, *>? = null
        """.trimIndent()
        // Every star reaches every other, so few routes agree on the stars they expanded. Only the budget ends the
        // search for A, and an incomplete search must not hide the suppressed argument.
        val stars = List(14) { "*" }.joinToString()
        val cyclic = (1..14).joinToString("\n") { i ->
            "interface R$i<L : MutableList<Int>, ${(1..14).joinToString { "T$it : R$it<*, $stars>" }}>"
        }
        val cyclicCode = """
            $cyclic
            interface Cyclic<A, B : R1<*, $stars>>
            val hidden = listOf<Cyclic<$SUPPRESS MutableList<Int>, *>>()
        """.trimIndent()
        fun messages(source: String, isAllowingErrors: Boolean): List<String> {
            val rule = AvoidMutableCollections(Config.empty)
            val found = KotlinAnalysisApiEngine().use { engine ->
                val settings = LanguageVersionSettingsImpl.DEFAULT
                val file = engine.compile(
                    source, emptyList(), env.javaSourceRoots, env.jvmClasspathRoots, isAllowingErrors, settings,
                )
                assertTimeoutPreemptively(Duration.ofSeconds(5)) { rule.visitFile(file, settings) }
            }
            checkNotNull(rule.lastWork).classifications shouldBeLessThanOrEqual 20_000
            return found.map { it.message }
        }
        messages(code, isAllowingErrors = false) shouldBe
            listOf("Mutable collection type MutableList<Int> used in MutableList<Int>")
        messages(cyclicCode, isAllowingErrors = true)
            .count { it.startsWith("hidden exposes mutable collections at argument 1 → argument 1 ") } shouldBe 1
    }

    @Test
    fun `cycle-cutoff DAGs, recursive exact alignment, duplicate star bounds, and deep path chains stay bounded`() {
        val loopDag = (2..24).joinToString("\n") { i ->
            "interface M$i<X : M${i - 1}<*, *>, Y : M${i - 1}<*, *>>"
        }
        val dupBounds = (2..11).joinToString("\n") { i ->
            "interface L$i<A, B> where B : Box1<L${i - 1}<A, *>>, B : Box2<L${i - 1}<A, *>>"
        }
        val doubled = (2..10).joinToString("\n") { "typealias D$it<T> = P<D${it - 1}<T>, D${it - 1}<T>>" }
        val deepStars = (2..120).joinToString("\n") { i -> "interface S$i<A, X : S${i - 1}<A, *>>" }
        val validCode = """
            interface P<out F, out S>
            interface Box1<T>
            interface Box2<T>
            $SUPPRESS class M(private val xs: MutableList<Int>) : MutableList<Int> by xs
            interface L1<A, B> where B : Box1<A>, B : Box2<A>
            $dupBounds
            typealias D1<T> = P<T, T>
            $doubled
            interface S1<A, X : D10<A>>
            $deepStars
            val multiBoundDiamond = listOf<L11<MutableList<Int>, *>>()
            val deepStarChain = listOf<S120<$SUPPRESS M, *>>()
        """.trimIndent()
        val cycleDagCode = """
            interface Loop<L : M24<*, *>>
            interface M1<X : Loop<*>, Y : Loop<*>>
            $loopDag
            interface LoopMut<L : M24<*, *>, Mut : MutableList<Int>>
            interface RecB<out T : RecB<*>>
            interface RecA<out T : RecB<*>> : RecB<RecA<T>>
            interface RecM<out X> : RecB<RecM<X>>
            fun <T> make(): T = error("unused")
            fun widenRec(x: RecB<*>): RecB<*> = x
            val cleanCycleDag: List<Loop<*>>? = null
            val mutableCycleDag: List<LoopMut<*, *>>? = null
            fun recursiveExactAlign() = widenRec(make<RecA<RecM<MutableList<Int>>>>())
        """.trimIndent()
        fun messages(source: String, isAllowingErrors: Boolean, maxClassifications: Int): List<String> {
            val rule = AvoidMutableCollections(Config.empty)
            val found = KotlinAnalysisApiEngine().use { engine ->
                val settings = LanguageVersionSettingsImpl.DEFAULT
                val file = engine.compile(
                    source, emptyList(), env.javaSourceRoots, env.jvmClasspathRoots, isAllowingErrors, settings,
                )
                assertTimeoutPreemptively(Duration.ofSeconds(10)) { rule.visitFile(file, settings) }
            }
            checkNotNull(rule.lastWork).classifications shouldBeLessThanOrEqual maxClassifications
            return found.map { it.message }
        }
        val validMessages = messages(validCode, isAllowingErrors = false, maxClassifications = 20_000)
        validMessages.none { it.startsWith("multiBoundDiamond exposes ") } shouldBe true
        validMessages.any { it.startsWith("deepStarChain exposes ") } shouldBe true
        val cycleMessages = messages(cycleDagCode, isAllowingErrors = true, maxClassifications = 2_000)
        cycleMessages.none { "cleanCycleDag" in it } shouldBe true
        cycleMessages.any { "LoopMut" in it } shouldBe true
    }

    @Test
    fun `wide aliases in function values and many branches over shared conjuncts stay bounded`() {
        val doubled = (2..11).joinToString("\n") { "typealias D$it<T> = P<D${it - 1}<T>, D${it - 1}<T>>" }
        val dupBounds = (2..11).joinToString("\n") { i ->
            "interface L$i<A, B> where B : Box1<L${i - 1}<A, *>>, B : Box2<L${i - 1}<A, *>>"
        }
        val wideFunctions = (1..10).joinToString("\n") { i ->
            "fun wide$i(flag: Boolean) = if (flag) fun(): Rep<D11<M>> = error(\"\") else fun(): Super<D11<M>> = error(\"\")"
        }
        val branches = (1..100).joinToString("\n") { i ->
            "$i -> make<List<${if (i % 2 == 0) "X" else "Y"}<Pair<Int, MutableList<Int>>, D7<MutableList<Int>>>>>()"
        }
        val code = """
            interface P<out F, out S>
            interface Box1<out T>
            interface Box2<out T>
            interface A<out T>
            interface B<out T>
            class X<out T, out U> : A<T>, B<U>
            class Y<out T, out U> : A<T>, B<U>
            interface Super<out T>
            class Sub<out A, out B> : Super<B>
            typealias Rep<T> = Sub<T, T>
            $SUPPRESS class M(private val xs: MutableList<Int>) : MutableList<Int> by xs
            interface L1<A, B> where B : Box1<A>, B : Box2<A>
            $dupBounds
            typealias D1<T> = P<T, T>
            $doubled
            fun <T> make(): T = error("unused")
            fun <T> firstList(xs: List<A<T>>): List<T> = error("unused")
            $wideFunctions
            fun branched(k: Int) = firstList(
                when (k) {
                    $branches
                    else -> error("unused")
                },
            )
            fun diamond() =
                make<List<L11<M, *>>>() as $SUPPRESS List<L11<MutableList<Int>, *>>
        """.trimIndent()
        listOf(true, false).forEach { allowLocal ->
            val rule = AvoidMutableCollections(TestConfig("allowPrivate" to allowLocal, "allowLocal" to allowLocal))
            val findings = KotlinAnalysisApiEngine().use { engine ->
                val settings = LanguageVersionSettingsImpl.DEFAULT
                val file = engine.compile(
                    code, emptyList(), env.javaSourceRoots, env.jvmClasspathRoots, false, settings,
                )
                assertTimeoutPreemptively(Duration.ofSeconds(10)) { rule.visitFile(file, settings) }
            }
            findings.count { it.entity.ktElement.text == "M" } shouldBe if (allowLocal) 20 else 21
            // The written types in the branches cover the result only when local uses are reported.
            findings.any { it.message.startsWith("branched exposes ") } shouldBe allowLocal
            findings.any { it.message.startsWith("diamond exposes ") } shouldBe allowLocal
            checkNotNull(rule.lastWork).classifications shouldBeLessThanOrEqual 150_000
        }
    }

    @Test
    fun `capped exposure bounds, recursive star cutoffs, and deep widening stay bounded`() {
        val doubled15 = (2..15).joinToString("\n") { "typealias D$it<T> = P<D${it - 1}<T>, D${it - 1}<T>>" }
        val deep20 = (1..20).joinToString("\n") { "typealias C$it = OtherPair<OtherPair<Int, C${it - 1}>, Int>" }
        val deepSub = "Deep1<".repeat(16) + "M" + ">".repeat(16)
        val deepSup = "Super<P<".repeat(16) + "Any" + ", Any>>".repeat(16)
        val code = """
            interface P<out F, out S>
            interface Box1<out T>
            interface Box2<out T>
            interface PairA<out F, out S>
            interface PairB<out F, out S>
            interface OtherPair<out F, out S>
            interface Super<out T>
            class Deep<out T> : Super<P<D10<T>, T>>
            class Deep1<out T> : Super<P<T, T>>
            $SUPPRESS class M(private val xs: MutableList<Int>) : MutableList<Int> by xs
            typealias D1<T> = P<T, T>
            $doubled15
            typealias C0 = MutableSet<Int>
            $deep20
            $SUPPRESS typealias Big = D7<MutableList<Int>>
            $SUPPRESS class KExp<A, B> where
                B : PairA<KExp<Box1<A>, *>, Int>,
                B : PairB<KExp<Box2<A>, *>, Int>,
                B : OtherPair<OtherPair<Int, C20>, Big>
            $SUPPRESS class KCutoffBypass<A, B> where
                B : P<D9<KCutoffBypass<Int, *>>, Box1<A>>,
                B : P<D9<P<Int, D10<MutableList<Int>>>>, Int>
            fun hangCleanDag(flag: Boolean) =
                if (flag) fun(): D15<M> = error("") else fun(): D15<Any> = error("")
            fun nestedWidening(flag: Boolean) =
                if (flag) fun(): P<Deep<Deep<Deep<M>>>, M> = error("")
                else fun(): P<Super<P<Any, Super<P<Any, Super<P<Any, Any>>>>>>, M> = error("")
            fun deepChainWidening(flag: Boolean) =
                if (flag) fun(): P<$deepSub, M> = error("") else fun(): P<$deepSup, M> = error("")
            val polyRecCutoff = listOf<KExp<MutableList<Int>, *>>()
            val cutoffBypass = listOf<KCutoffBypass<MutableList<Int>, *>>()
        """.trimIndent()
        listOf(true, false).forEach { allowLocal ->
            val rule = AvoidMutableCollections(TestConfig("allowPrivate" to allowLocal, "allowLocal" to allowLocal))
            val findings = KotlinAnalysisApiEngine().use { engine ->
                val settings = LanguageVersionSettingsImpl.DEFAULT
                val file = engine.compile(
                    code, emptyList(), env.javaSourceRoots, env.jvmClasspathRoots, true, settings,
                )
                assertTimeoutPreemptively(Duration.ofSeconds(10)) { rule.visitFile(file, settings) }
            }
            if (allowLocal) {
                findings.count { it.entity.ktElement.text == "M" } shouldBe 4
            }
            checkNotNull(rule.lastWork).classifications shouldBeLessThanOrEqual 150_000
        }
    }

    @Test
    fun `folds and reductions over a long literal receiver stay linear`() {
        val elements = (1..LONG_RECEIVER_ELEMENTS).joinToString()
        // Each path inspects every receiver element: a fold when its accumulator is traced, a reduction for its
        // sources. Time them separately so that neither can hide behind the other.
        val expectedFindings = mapOf(
            "listOf($elements).fold(mutableListOf<Int>()) { acc, x -> acc.also { it.add(x) } }.size" to
                listOf("mutableListOf<Int>()"),
            "listOf($elements).reduce { acc, x -> acc + x }" to emptyList(),
        )
        expectedFindings.forEach { (expression, expected) ->
            val rule = AvoidMutableCollections(Config.empty)
            val findings = KotlinAnalysisApiEngine().use { engine ->
                val settings = LanguageVersionSettingsImpl.DEFAULT
                val file = engine.compile(
                    "fun total() = $expression", emptyList(), env.javaSourceRoots, env.jvmClasspathRoots, false, settings,
                )
                assertTimeoutPreemptively(Duration.ofSeconds(5)) { rule.visitFile(file, settings) }
            }
            findings.map { it.entity.ktElement.text } shouldBe expected
        }
    }

    @Test
    fun `default mode chains, wide branches, nested lets, and alias graphs stay bounded`() {
        val alsoChain = "val chained = mutableListOf(1)" + ".also {}".repeat(250)
        val whenBranches = (1..300).joinToString("\n") { "$it -> mutableListOf($it)" }
        val nestedLets = (1..120).joinToString("") { "x.let { " } + "mutableListOf(1)" + " }".repeat(120)
        val aliasChain = (1..200).joinToString("\n") { i -> "val c$i: List<Int> = c${i - 1}" }
        val code = """
            $alsoChain
            fun wide(k: Int): List<Int> = when (k) {
                $whenBranches
                else -> mutableListOf(0)
            }
            fun deepLet(x: Int) = $nestedLets
            fun graph() {
                val c0: List<Int> = @Suppress("AvoidMutableCollections") mutableListOf(1)
                $aliasChain
                (c200 as @Suppress("AvoidMutableCollections") MutableList<Int>).also { it.clear() }
            }
        """.trimIndent()
        val rule = AvoidMutableCollections(Config.empty)
        val findings = KotlinAnalysisApiEngine().use { engine ->
            val settings = LanguageVersionSettingsImpl.DEFAULT
            val file = engine.compile(
                code, emptyList(), env.javaSourceRoots, env.jvmClasspathRoots, false, settings,
            )
            assertTimeout(Duration.ofSeconds(10)) { rule.visitFile(file, settings) }
        }
        findings.count { it.entity.ktElement.text == "also { it.clear() }" } shouldBe 1
        findings.size shouldBe 306
        val work = checkNotNull(rule.lastWork)
        work.nodes shouldBeGreaterThan 150
        work.edges shouldBeGreaterThan 150
        work.nodes shouldBeLessThanOrEqual 1_500
        work.edges shouldBeLessThanOrEqual 3_000
    }

    // Each link of these chains has a lambda with reported sites and a result whose type has two conjuncts, so the
    // coverage of every link is split again into its parts. Both repeated-type and distinct-type links stay linear.
    @Test
    fun `callback chains over shared conjuncts stay linear`() {
        val x = "make<X<MutableList<Int>, MutableSet<Int>>>()"
        val y = "make<Y<MutableList<Int>, MutableSet<Int>>>()"
        fun runChain(
            seed: String,
            count: Int,
            extraDecls: String = "",
            expectedFindings: Int,
            step: (String, Int) -> String,
        ): Int {
            val chain = (2..(count + 1)).fold(seed) { inner, i -> step(inner, i) }
            val code = """
                interface A<out T> : Collection<Int>
                interface B<out T>
                interface X<out T, out U> : A<T>, B<U>
                interface Y<out T, out U> : A<T>, B<U>
                $extraDecls
                fun <T> make(): T = error("unused")
                fun <T> first(x: A<T>): List<T> = error("unused")
                fun chain(flag: Boolean) = first($chain)
            """.trimIndent()
            val rule = AvoidMutableCollections(Config.empty)
            val findings = KotlinAnalysisApiEngine().use { engine ->
                val settings = LanguageVersionSettingsImpl.DEFAULT
                val file = engine.compile(
                    code, emptyList(), env.javaSourceRoots, env.jvmClasspathRoots, false, settings,
                )
                assertTimeoutPreemptively(Duration.ofSeconds(10)) { rule.visitFile(file, settings) }
            }
            // Every written mutable argument is reported, and they cover the result of `chain`.
            findings.size shouldBe expectedFindings
            return checkNotNull(rule.lastWork).classifications
        }
        val repeatedLinks = mapOf<String, (String, Int) -> String>(
            "let" to { inner, _ -> "$inner.let { if (flag) it else $x }" },
            "ifEmpty" to { inner, _ -> "$inner.ifEmpty { $x }" },
            "with" to { inner, _ -> "with($inner) { if (flag) this else $x }" },
        )
        repeatedLinks.forEach { (name, link) ->
            val short = runChain("(if (flag) $x else $y)", CHAIN_LINKS, expectedFindings = (CHAIN_LINKS + 2) * 2, step = link)
            val long = runChain("(if (flag) $x else $y)", CHAIN_LINKS * 2, expectedFindings = (CHAIN_LINKS * 2 + 2) * 2, step = link)
            withClue("$name: $short classifications for $CHAIN_LINKS links, $long for ${CHAIN_LINKS * 2}") {
                long shouldBeLessThanOrEqual short * 3
            }
        }
        runChain(
            "(if (flag) $x else $y)",
            DEEP_CHAIN_LINKS,
            expectedFindings = (DEEP_CHAIN_LINKS + 2) * 2,
            step = repeatedLinks.getValue("let"),
        ) shouldBeLessThanOrEqual DEEP_CHAIN_LINKS * 50

        val distinctLinks = mapOf<String, (String, Int) -> String>(
            "distinct-let" to { inner, i -> "$inner.let { if (flag) it else make<X<MutableList<Int>, U$i>>() }" },
            "distinct-ifEmpty" to { inner, i -> "$inner.ifEmpty { make<X<MutableList<Int>, U$i>>() }" },
            "distinct-with" to { inner, i -> "with($inner) { if (flag) this else make<X<MutableList<Int>, U$i>>() }" },
            "distinct-also" to { inner, i -> "(if (flag) $inner else make<X<MutableList<Int>, U$i>>()).also {}" },
            "distinct-fold" to { inner, i ->
                "emptyList<Int>().fold($inner) { acc, _ -> if (flag) acc else make<X<MutableList<Int>, U$i>>() }"
            },
        )
        fun runDistinct(link: (String, Int) -> String, count: Int): Int = runChain(
            seed = "(if (flag) make<X<MutableList<Int>, U0>>() else make<Y<MutableList<Int>, U1>>())",
            count = count,
            extraDecls = (0..(count + 1)).joinToString("\n") { "class U$it" },
            expectedFindings = count + 2,
            step = link,
        )
        distinctLinks.forEach { (name, link) ->
            val short = runDistinct(link, CHAIN_LINKS)
            val long = runDistinct(link, CHAIN_LINKS * 2)
            withClue("$name: $short classifications for $CHAIN_LINKS links, $long for ${CHAIN_LINKS * 2}") {
                (long * 2) shouldBeLessThanOrEqual (short * 5)
            }
        }
        runDistinct(distinctLinks.getValue("distinct-let"), DEEP_CHAIN_LINKS) shouldBeLessThanOrEqual
            DEEP_CHAIN_LINKS * 50
    }

    // Branching clean polymorphic star cycles and non-projectable alias DAG parameters must stay bounded.
    @Test
    fun `branching clean polymorphic star cutoffs and non-projectable DAG parameters stay bounded`() {
        val dagAliases = (1..24).joinToString("\n") { "typealias D$it = Pair<D${it - 1}, D${it - 1}>" }
        val dagDecls = """
            typealias D0 = String
            $dagAliases
            fun <T> make(): T = error("unused")
            fun <T> keepSecond(unused: D24, value: T): List<T> = listOf(value)
            val dagUnused = keepSecond(make<D24>(), mutableListOf(1))
            val dagWithSite = keepSecond(run { mutableListOf(1).size; make<D24>() }, mutableListOf(1))
        """
        branchingStarClassifications(argument = "String", extraDecls = dagDecls) shouldBeLessThanOrEqual 25_000
    }

    // Every leaf of the same cycle now hides a mutable position, and each one is cut off on its own path.
    @Test
    fun `branching mutable polymorphic star cutoffs stay bounded`() {
        branchingStarClassifications("$SUPPRESS MutableList<Int>") shouldBeLessThanOrEqual 25_000
    }

    // Both bounds of each star lead to one path, so the number of routes to the leaf doubles with every class while the
    // number of paths stays the same. Cover hiding cutoffs, prefix-covered, exact-aligned, holed-prefix, exact-covered,
    // and skipped-recovery chains.
    @Test
    fun `chains of stars with two bounds on one path stay bounded`() {
        val depth = 24
        fun chain(name: String, leaf: String): String = (1..depth).joinToString("\n") { i ->
            val next = if (i < depth) "$name${i + 1}<*>" else leaf
            "class $name$i<N>(val n: N) where N : Pair2<$next, Int>, N : OtherPair<$next, Int>"
        }
        fun paramChain(name: String): String = (1..depth).joinToString("\n") { i ->
            val next = if (i < depth) "$name${i + 1}<A, *>" else "A"
            "class $name$i<A, N>(val n: N) where N : Pair2<$next, Int>, N : OtherPair<$next, Int>"
        }
        fun linearAliases(leaf: String): String = (depth downTo 1).joinToString("\n") { i ->
            val inner = if (i == depth) leaf else "L${i + 1}"
            "typealias L$i = E$i<Both<$inner, Int>>"
        }
        fun nested(levels: Int, leaf: String = "MutableSet<Int>"): String =
            if (levels == 0) leaf else "Pair2<${nested(levels - 1, leaf)}, Int>"
        fun pairChain(levels: Int): String = (1..levels).joinToString("\n") { i ->
            val inner = if (i == 1) "T" else "N${i - 1}<T>"
            "typealias N$i<T> = Pair2<$inner, Int>"
        }
        val declarations = """
            interface Pair2<out F, out S> { val first: F; val second: S }
            interface OtherPair<out F, out S>
            interface ThirdPair<out F, out S>
            interface Both<out F, out S> : Pair2<F, S>, OtherPair<F, S>
            fun <T> make(): T = error("unused")
        """.trimIndent()
        val hiding = """
            $declarations
            ${chain("D", "Nest<in Nothing, Nothing, Nothing, Nothing, *>")}
            class Nest<A : $SUPPRESS MutableList<Int>, B, C, D, E>(val b: B, val e: E) where
                B : Pair2<D1<*>, D>, B : OtherPair<C, Int>, E : Pair2<A, Int>
            val hiding = listOf(make<Nest<Nothing, *, $SUPPRESS MutableSet<Int>, MutableSet<Int>, Nothing>>())
        """.trimIndent()
        val covered = """
            $declarations
            ${chain("E", "MutableSet<Int>")}
            class Shared<P, C, B>(val b: B) where B : Pair2<P, Int>, B : OtherPair<C, Int>
            val covered = listOf(make<Shared<E1<*>, ${nested(depth * 2)}, *>>())
        """.trimIndent()
        val exactAligned = """
            $declarations
            ${chain("E", "MutableSet<Int>")}
            ${linearAliases("MutableSet<Int>")}
            val exactAligned = listOf(make<L1>(), make<$SUPPRESS E1<*>>())
        """.trimIndent()
        val holedLeaf = "Pair2<MutableSet<Int>, $SUPPRESS MutableList<Int>>"
        val holedPrefix = """
            $declarations
            ${chain("E", "MutableSet<Int>")}
            class Shared<P, C, B>(val b: B) where B : Pair2<P, Int>, B : OtherPair<C, Int>
            val holedPrefix = listOf(make<Shared<E1<*>, ${nested(depth * 2 - 1, holedLeaf)}, *>>())
        """.trimIndent()
        val exactCovered = """
            $declarations
            ${paramChain("P")}
            val exactCovered = listOf(make<P1<MutableSet<Int>, *>>())
        """.trimIndent()
        val doubled = (2..6).joinToString("\n") { "typealias B$it<T> = Pair<B${it - 1}<T>, B${it - 1}<T>>" }
        val recoverySkip = """
            $declarations
            typealias B1<T> = Pair<T, T>
            $doubled
            $SUPPRESS typealias Big = B6<MutableList<Int>>
            ${chain("E", "MutableSet<Int>")}
            ${pairChain(depth * 2)}
            class Outer<A, B> where
                B : OtherPair<Big, A>,
                B : Pair2<Int, E1<*>>,
                B : ThirdPair<Int, N${depth * 2}<A>>
            val recoverySkip = listOf<Outer<String, *>>()
        """.trimIndent()
        val cases = listOf(
            Triple("hiding", hiding, true),
            Triple("covered", covered, false),
            Triple("exactAligned", exactAligned, false),
            Triple("holedPrefix", holedPrefix, true),
            Triple("exactCovered", exactCovered, false),
            Triple("recoverySkip", recoverySkip, false),
        )
        cases.forEach { (name, code, expectsExposure) ->
            val rule = AvoidMutableCollections(config)
            val findings = KotlinAnalysisApiEngine().use { engine ->
                val settings = LanguageVersionSettingsImpl.DEFAULT
                val file = engine.compile(
                    code, emptyList(), env.javaSourceRoots, env.jvmClasspathRoots, false, settings,
                )
                withClue(name) {
                    assertTimeoutPreemptively(Duration.ofSeconds(10)) { rule.visitFile(file, settings) }
                }
            }
            withClue(name) { checkNotNull(rule.lastWork).classifications shouldBeLessThanOrEqual 25_000 }
            withClue(name) { findings.any { it.message.startsWith("$name exposes ") } shouldBe expectsExposure }
        }
    }

    // Polymorphic star trees that synthesize a new type at every branch and cyclic clean DAGs with more than 16 active
    // cutoff contexts both stay within budget and emit zero findings.
    @Test
    fun `clean polymorphic star trees and many-context cyclic clean DAGs stay bounded`() {
        val depth = 24
        val polyClasses = (1 until depth).joinToString("\n") { i ->
            "class P$i<A, N : Pair2<P${i + 1}<Box<A>, *>, P${i + 1}<Wrap<A>, *>>>"
        }
        val polyTree = """
            interface Box<out T>
            interface Wrap<out T>
            interface Pair2<out F, out S>
            $polyClasses
            class P$depth<A, N : Pair2<Box<A>, Wrap<A>>>
            val polyTree: P1<String, *>? = null
            val positive = mutableListOf(1)
        """.trimIndent()
        val contexts = 17
        val cDecls = (1..contexts).joinToString("\n") { i -> "class C$i<X : D1<*, *>>" }
        val hubParams = (1..contexts).joinToString(", ") { i -> "B$i : C$i<*>" }
        val rootParams = (1..contexts).joinToString(", ") { i -> "A$i : C$i<*>" }
        val stars = (1..contexts).joinToString(", ") { "*" }
        val dDecls = (depth - 1 downTo 1).joinToString("\n") { i ->
            "interface D$i<X : D${i + 1}<*, *>, Y : D${i + 1}<*, *>>"
        }
        val manyContextDag = """
            val manyContextDag: Root<$stars>? = null
            val positive = mutableListOf(1)
            $cDecls
            interface Hub<$hubParams>
            interface Root<$rootParams>
            interface D$depth<X : Hub<$stars>, Y : Hub<$stars>>
            $dDecls
        """.trimIndent()
        listOf(
            Triple("polyTree", polyTree, false),
            Triple("manyContextDag", manyContextDag, true),
        ).forEach { (name, code, allowErrors) ->
            val rule = AvoidMutableCollections(config)
            val findings = KotlinAnalysisApiEngine().use { engine ->
                val settings = LanguageVersionSettingsImpl.DEFAULT
                val file = engine.compile(
                    code, emptyList(), env.javaSourceRoots, env.jvmClasspathRoots, allowErrors, settings,
                )
                withClue(name) {
                    assertTimeoutPreemptively(Duration.ofSeconds(10)) { rule.visitFile(file, settings) }
                }
            }
            withClue(name) { findings.map { it.entity.ktElement.text } shouldBe listOf("mutableListOf(1)") }
            withClue(name) { checkNotNull(rule.lastWork).classifications shouldBeLessThanOrEqual 25_000 }
        }
    }

    // A clean star tree or alias tree that spells out a new type at every branch can use up the budget of a walk before
    // it gets to a mutable position. The result must not depend on that, or on what earlier walks found out.
    @Test
    fun `walks that run out of budget still report what they did not reach`() {
        val declarations = """
            interface Box<out T>
            interface L<out T>
            interface R<out T>
            fun <T> make(): T = error("unused")
        """.trimIndent()
        fun starTree(leaf: String): String = (0..5).joinToString("\n") { i ->
            "class S$i<A, B : Pair<S${i + 1}<L<A>, *>, S${i + 1}<R<A>, *>>>"
        } + "\nclass S6<A, B : $leaf>"
        fun aliasTree(levels: Int): String = "typealias T0<A> = Box<A>\n" + (1..levels).joinToString("\n") { i ->
            "typealias T$i<A> = Pair<T${i - 1}<L<A>>, T${i - 1}<R<A>>>"
        }
        fun pairs(depth: Int): String =
            if (depth == 0) "MutableSet<Int>" else "Pair<${pairs(depth - 1)}, ${pairs(depth - 1)}>"
        val starsFirst = """
            $declarations
            ${starTree("L<A>")}
            class M<X : $SUPPRESS MutableList<Int>>
            class Root<A, B : Pair<S0<A, *>, M<*>>>
            ${(1..6).joinToString("\n") { "fun late$it(x: Root<Int, *>) = x.hashCode()" }}
            fun clean(x: S0<Int, *>) = x.hashCode()
        """.trimIndent()
        val aliasesFirst = """
            $declarations
            ${aliasTree(12)}
            fun late() = make<Pair<T12<Int>, $SUPPRESS MutableList<Int>>>()
            fun early() = make<Pair<$SUPPRESS MutableList<Int>, T12<Int>>>()
            fun clean() = make<T12<Int>>()
        """.trimIndent()
        val recollected = """
            $declarations
            ${aliasTree(11)}
            val leak = make<Pair<${pairs(6)}, Pair<T11<Int>, $SUPPRESS MutableList<Int>>>>()
            val covered = make<Pair<${pairs(6)}, T11<Int>>>()
        """.trimIndent()
        val coveredStars = """
            $declarations
            ${starTree("Pair<L<A>, $SUPPRESS MutableList<Int>>")}
            val covered = make<S0<Int, *>>()
            val leak = make<Pair<S0<Int, *>, $SUPPRESS MutableList<Int>>>()
        """.trimIndent()
        val cases = listOf(
            Triple("starsFirst", starsFirst, (1..6).map { "Root<Int, *>" }),
            Triple("aliasesFirst", aliasesFirst, listOf("late at argument 2", "early at argument 1")),
            Triple("recollected", recollected, listOf("leak at argument 2 → argument 2")),
            Triple("coveredStars", coveredStars, listOf("S0<Int, *>", "leak at argument 2", "S0<Int, *>")),
        )
        cases.forEach { (name, code, expected) ->
            val rule = AvoidMutableCollections(config)
            // Allowing errors skips the bytecode, where a type this large does not fit into a signature.
            val findings = KotlinAnalysisApiEngine().use { engine ->
                val settings = LanguageVersionSettingsImpl.DEFAULT
                val file = engine.compile(
                    code, emptyList(), env.javaSourceRoots, env.jvmClasspathRoots, true, settings,
                )
                withClue(name) {
                    assertTimeoutPreemptively(Duration.ofSeconds(10)) { rule.visitFile(file, settings) }
                }
            }
            val rendered = Regex("""\s?\([^()]*\)""")
            val reported = findings.mapNotNull { finding ->
                val text = finding.entity.ktElement.text
                val message = generateSequence(finding.message) { message ->
                    message.replace(rendered, "").takeIf { it != message }
                }.last()
                when {
                    " exposes " in message -> message.replace("exposes mutable collections at", "at")
                    text.startsWith("Root<") || text.startsWith("S0<") -> text
                    else -> null
                }
            }
            withClue(name) { reported shouldBe expected }
            withClue(name) { checkNotNull(rule.lastWork).classifications shouldBeLessThanOrEqual 60_000 }
        }
    }

    // `C`'s bound is clean where the written `A` is skipped, but not in the nested occurrence, where `A` stands for its
    // own mutable bound. Only a large walk looks ahead, so the size of the clean type in between must not matter.
    @Test
    fun `a large walk still finds the position of a parameter that a nested occurrence leaves open`() {
        listOf(1, 40).forEach { depth ->
            val clean = "Box<".repeat(depth) + "Int" + ">".repeat(depth)
            val code = """
                interface Box<out T>
                interface Pair2<out F, out S>
                class Root<A : $SUPPRESS MutableList<Int>, C : Box<A>, P : Pair2<$clean, Root<out Nothing, *, Nothing>>>
                class Clean<A : $SUPPRESS MutableList<Int>, C : Box<A>, P : Pair2<$clean, Box<Box<Int>>>>
                fun leak(x: Root<$SUPPRESS MutableList<Int>, *, *>) = x.hashCode()
                fun clean(x: Clean<$SUPPRESS MutableList<Int>, *, *>) = x.hashCode()
            """.trimIndent()
            val reported = AvoidMutableCollections(config).lintWithContext(env, code)
                .map { it.entity.ktElement.text }
                .filter { "$SUPPRESS MutableList<Int>, *, *" in it }
            withClue("depth=$depth") { reported shouldBe listOf("Root<$SUPPRESS MutableList<Int>, *, *>") }
        }
    }

    // Every bound repeats the class once for each parameter that it leaves open there, so the ways to combine them
    // double with each parameter. The look-ahead must not try them all, or start over for every type of the walk.
    @Test
    fun `nested occurrences that leave different parameters open are searched in bounded work`() {
        val count = 9
        val params = (1..count).map { "A$it" }
        fun tree(types: List<String>): String = types.singleOrNull() ?: types.chunked((types.size + 1) / 2)
            .joinToString(prefix = "Pair2<", postfix = ">", transform = ::tree)
        listOf("out Any", "*").forEach { open ->
            val stars = (1..count).map { level ->
                val nested = params.map { left ->
                    val written = params.map { if (it == left) open else it }
                    val next = (1..count).map { if (it == level + 1) "*" else "Nothing" }
                    "Many<${(written + next).joinToString()}>"
                }
                "S$level : ${if (level == count) "Box<A1>" else tree(nested)}"
            }
            fun many(first: String): String =
                "Many<${(listOf(first) + List(count - 1) { "Int" } + List(count) { "*" }).joinToString()}>"
            val code = """
                interface Box<out T>
                interface Pair2<out F, out S>
                fun <T> make(): T = error("unused")
                class Many<${(params + stars).joinToString()}>
                fun clean(x: ${many("Int")}) = x.hashCode()
                val cleanValue = make<${many("Int")}>()
                fun leak(x: Box<${many("MutableList<Int>")}>) = x.hashCode()
            """.trimIndent()
            val rule = AvoidMutableCollections(config)
            val findings = assertTimeoutPreemptively(Duration.ofSeconds(60)) { rule.lintWithContext(env, code) }
            withClue(open) {
                findings.map { it.entity.ktElement.text } shouldBe listOf("MutableList<Int>")
                checkNotNull(rule.lastWork).classifications shouldBeLessThanOrEqual 60_000
            }
        }
    }

    // A >64-level star chain in a function value header exhausts the root-star cap. When the enclosing signature
    // exposes it, the fail-closed check still reports the dirty chain while leaving clean or local chains unreported.
    @Test
    fun `deep star chains in function value headers fail closed only when exposed`() {
        val depth = 66
        val dirtyChain = (0 until depth).joinToString("\n") { i ->
            "$SUPPRESS interface D$i<T : D${i + 1}<*>>"
        } + "\n$SUPPRESS interface D$depth<T : MutableList<Int>>"
        val cleanChain = (0 until depth).joinToString("\n") { i ->
            "interface C$i<T : C${i + 1}<*>>"
        } + "\ninterface C$depth<T : String>"
        val code = """
            $dirtyChain
            $cleanChain
            fun exposedDirty() = fun(x: D0<*>) { x.hashCode() }
            fun exposedClean() = fun(x: C0<*>) { x.hashCode() }
            fun widenedClean(): Any = fun(x: D0<*>) { x.hashCode() }
            fun localDirty() {
                val f = fun(x: D0<*>) { x.hashCode() }
                f.hashCode()
            }
        """.trimIndent()
        val findings = AvoidMutableCollections(config).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "fun exposedDirty() = fun(x: D0<*>) { x.hashCode() }",
            "D0<*>",
        )
    }

    // Projected siblings in a star's bound share budgets and abort state with the enclosing path search, so an
    // aborting projected search overflows cleanly instead of multiplying budgets across sibling parameters.
    @Test
    fun `projected sibling path searches share budgets and abort state`() {
        val depth = 13
        val polyClasses = (1 until depth).joinToString("\n") { i ->
            "interface S$i<A, N : Pair2<S${i + 1}<Box<A>, *>, S${i + 1}<Wrap<A>, *>>>"
        }
        fun pairs(d: Int): String = if (d == 0) "MutableList<Int>" else "Pair<${pairs(d - 1)}, ${pairs(d - 1)}>"
        val inners = (1..6).joinToString("\n") { i -> "interface Inner$i<X$i, Y$i : S1<X$i, *>>" }
        val siblings = (1..6).joinToString(", ") { i -> "Inner$i<out A, *>" }
        val code = """
            interface Box<out T>
            interface Wrap<out T>
            interface Pair2<out F, out S>
            interface OtherPair<out F, out S>
            interface Tuple6<out T1, out T2, out T3, out T4, out T5, out T6>
            fun <T> make(): T = error("unused")
            $SUPPRESS typealias Big = ${pairs(6)}
            $polyClasses
            interface S$depth<A, N : Box<A>>
            $inners
            interface Outer<A, B> where
                B : Pair2<Tuple6<$siblings>, Big>,
                B : OtherPair<Int, A>
            val leak = make<Outer<Pair2<MutableSet<Int>, $SUPPRESS MutableList<Int>>, *>>()
        """.trimIndent()
        val rule = AvoidMutableCollections(config)
        val findings = KotlinAnalysisApiEngine().use { engine ->
            val settings = LanguageVersionSettingsImpl.DEFAULT
            val file = engine.compile(
                code, emptyList(), env.javaSourceRoots, env.jvmClasspathRoots, true, settings,
            )
            assertTimeoutPreemptively(Duration.ofSeconds(10)) { rule.visitFile(file, settings) }
        }
        findings.any { it.message.startsWith("leak exposes ") } shouldBe true
        checkNotNull(rule.lastWork).classifications shouldBeLessThanOrEqual 60_000
    }

    // A class with many symmetric stars that each repeat `ProjectedMany<? extends A1, ...>` must bound how often it
    // recurs instead of enumerating all star permutations, keeping `plain` covered and `leak` reported cleanly. More
    // projected arguments don't change how often it recurs.
    @Test
    fun `multi-star symmetric projected recursion stays bounded and covered`(@TempDir tempDir: Path) {
        (1..4).forEach { argumentCount ->
            withClue("projected arguments = $argumentCount") {
                checkProjectedMany(directory = tempDir, argumentCount = argumentCount, starCount = 8)
            }
        }
    }

    // Repeated parameter-naming checks across distinct containers sharing a large alias DAG stay bounded through
    // negative-subtree memoization, and a naming search over more distinct types than `MAX_PATH_VISITS` stops at the
    // budget and fails closed so a hidden parameter is never missed.
    @Test
    fun `parameter naming checks stay bounded across wide alias trees and fail closed`() {
        val wrappers = (1..24).joinToString("\n") { i -> "interface W$i<out T>" }
        val aliasDag = (1..8).joinToString("\n") { i ->
            val prev = if (i == 1) "T" else "A${i - 1}<T>"
            "typealias A$i<T> = Pair2<$prev, $prev>"
        }
        val distinctTree = (1..7).joinToString("\n") { i ->
            if (i == 1) {
                "typealias D1<T> = Pair2<L<T>, R<T>>"
            } else {
                "typealias D$i<T> = Pair2<D${i - 1}<L<T>>, D${i - 1}<R<T>>>"
            }
        }
        val exhaustChain = (1..12).joinToString("\n") { i ->
            if (i < 12) {
                "interface C$i<X, S : Pair2<D7<X>, C${i + 1}<X, *>>>"
            } else {
                "interface C12<X, S : D7<X>>"
            }
        }
        val cleanSiblings = (1..24).joinToString(", ") { i -> "SelfHost<W$i<Dag<B, *>>, *>" }
        val tupleParams = (1..24).joinToString(", ") { i -> "out T$i" }
        val code = """
            interface Box<out T>
            interface L<out T>
            interface R<out T>
            interface Pair2<out F, out S>
            interface OtherPair<out F, out S>
            interface Tri<out X, out Y, out Z>
            interface Tuple24<$tupleParams>
            $wrappers
            $aliasDag
            $distinctTree
            interface Dag<X, S : A8<X>>
            $exhaustChain
            interface SelfHost<X, S : Pair2<Box<S>, X>>
            interface WideCycle<A, B, C : Pair2<A, SelfHost<Tuple24<$cleanSiblings>, *>>>
            interface ExhaustCycle<A, B, C : Pair2<B, SelfHost<SelfHost<Pair2<C1<B, *>, A>, *>, *>>>
            interface OuterDirect<T, Y, S> where
                S : Pair2<T, Int>,
                S : OtherPair<Tri<Int, Int, Pair2<Y, Int>>, Int>
            interface OuterExhaust<T, Y, S> where
                S : Pair2<T, Int>,
                S : OtherPair<Tri<Int, Int, Pair2<Int, Pair2<Int, Pair2<Int, Pair2<Int, Y>>>>>, Int>
            fun <T> make(): T = error("unused")
            val covered = make<OuterDirect<WideCycle<out MutableList<Int>, Int, *>, MutableSet<Int>, *>>()
            val leak = make<OuterDirect<WideCycle<out $SUPPRESS MutableList<Int>, Int, *>, MutableSet<Int>, *>>()
            val exhaustLeak = make<
                OuterExhaust<ExhaustCycle<out $SUPPRESS MutableList<Int>, Int, *>, MutableSet<Int>, *>,
            >()
        """.trimIndent()
        val rule = AvoidMutableCollections(config)
        val findings = KotlinAnalysisApiEngine().use { engine ->
            val settings = LanguageVersionSettingsImpl.DEFAULT
            val file = engine.compile(code, emptyList(), env.javaSourceRoots, env.jvmClasspathRoots, false, settings)
            assertTimeoutPreemptively(Duration.ofSeconds(10)) { rule.visitFile(file, settings) }
        }
        findings.any { it.message.startsWith("covered exposes ") } shouldBe false
        findings.any { it.message.startsWith("leak exposes ") } shouldBe true
        findings.any {
            it.message.startsWith("exhaustLeak exposes ") &&
                "argument 3 → argument 1 → argument 3 → argument 2 → argument 2 → argument 2 → argument 2" in it.message
        } shouldBe true
        checkNotNull(rule.lastWork).classifications shouldBeLessThanOrEqual 20_000
    }

    private fun checkProjectedMany(directory: Path, argumentCount: Int, starCount: Int) {
        val fixture = "ProjectedManyFixture$argumentCount"
        val params = (1..argumentCount).joinToString(", ") { "A$it extends Muts" }
        val repeated = (1..argumentCount).joinToString(", ") { "? extends A$it" }
        val wildcards = List(starCount) { "?" }.joinToString(", ")
        val stars = List(starCount) { "*" }.joinToString(", ")
        val starParams = (1..starCount).joinToString(",\n                ") { i ->
            "S$i extends Box<ProjectedMany<$repeated, $wildcards>>"
        }
        val jar = compileJavaFixture(
            env = env,
            directory = directory,
            className = fixture,
            source = """
                package fixture;
                public final class $fixture {
                    public interface Box<T> {}
                    public static abstract class Muts extends kotlin.collections.AbstractMutableList<Integer> {}
                    public interface ProjectedMany<
                        $params,
                        $starParams
                    > {}
                }
            """.trimIndent(),
        )
        val others = ", $fixture.Muts".repeat(argumentCount - 1)
        val code = """
            import fixture.$fixture
            fun <T> make(): T = error("unused")
            val plain = make<$fixture.ProjectedMany<$fixture.Muts$others, $stars>>()
            val leak = make<$fixture.ProjectedMany<$SUPPRESS $fixture.Muts$others, $stars>>()
        """.trimIndent()
        val rule = AvoidMutableCollections(config)
        val findings = KotlinAnalysisApiEngine().use { engine ->
            val settings = LanguageVersionSettingsImpl.DEFAULT
            val file = engine.compile(
                code, emptyList(), env.javaSourceRoots, env.jvmClasspathRoots + listOf(jar), false, settings,
            )
            assertTimeoutPreemptively(Duration.ofSeconds(10)) { rule.visitFile(file, settings) }
        }
        findings.any { it.message.startsWith("plain exposes ") } shouldBe false
        findings.any { it.message.startsWith("leak exposes ") } shouldBe true
        checkNotNull(rule.lastWork).classifications shouldBeLessThanOrEqual 10_000
    }

    // Capped prefix projection through a branching generic alias tree (`D_n<T> = Tri<D_{n-1}<A<T>>, D_{n-1}<B<T>>, D_{n-1}<C<T>>>`)
    // has exponentially many distinct input subtrees, so PrefixProjector must stop once the output cap or visit budget
    // is reached rather than eagerly traversing every branch.
    @Test
    fun `branching generic alias tree prefix projection stays bounded`() {
        val depth = 6
        val distinctTree = (1..depth).joinToString("\n") { i ->
            if (i == 1) {
                "typealias D1<T> = T3<A<T>, B<T>, C<T>>"
            } else {
                "typealias D$i<T> = T3<D${i - 1}<A<T>>, D${i - 1}<B<T>>, D${i - 1}<C<T>>>"
            }
        }
        fun pairs(d: Int): String = if (d == 0) "MutableList<Int>" else "Pair<${pairs(d - 1)}, ${pairs(d - 1)}>"
        val pastCap = "Pair<${pairs(6)}, MutableList<Int>>"
        val code = """
            interface Box<out T>
            interface A<out T>
            interface B<out T>
            interface C<out T>
            interface T3<out X, out Y, out Z>
            $SUPPRESS typealias CappedTree = $pastCap
            interface BigStar<S : CappedTree>
            $distinctTree
            fun <T> make(): T = error("unused")
            fun <T> mirror(x: D$depth<T>): D$depth<T> = x
            fun <T> collapse(x: D$depth<T>): Box<T> = error("unused")
            val mirrored = mirror(make<D$depth<BigStar<*>>>())
            val collapsed = collapse(make<D$depth<BigStar<*>>>())
        """.trimIndent()
        val rule = AvoidMutableCollections(config)
        val findings = KotlinAnalysisApiEngine().use { engine ->
            val settings = LanguageVersionSettingsImpl.DEFAULT
            val file = engine.compile(code, emptyList(), env.javaSourceRoots, env.jvmClasspathRoots, false, settings)
            assertTimeoutPreemptively(Duration.ofSeconds(10)) { rule.visitFile(file, settings) }
        }
        findings.any { it.message.startsWith("collapsed exposes ") } shouldBe false
        checkNotNull(rule.lastWork).classifications shouldBeLessThanOrEqual 20_000
    }

    private fun branchingStarClassifications(argument: String, extraDecls: String = ""): Int {
        val depth = 8
        val classes = (1..depth).joinToString("\n") { i ->
            val next = if (i < depth) i + 1 else 1
            "class P$i<A, N> where N : Pair2<P$next<Box<A>, *>, P$next<Wrap<A>, *>>"
        }
        fun pairs(d: Int): String = if (d == 0) "MutableList<Int>" else "Pair<${pairs(d - 1)}, ${pairs(d - 1)}>"
        val pastCap = "Pair<${pairs(6)}, MutableList<Int>>"
        val code = """
            interface Box<out T>
            interface Wrap<out T>
            interface Pair2<out F, out S> { val first: F; val second: S }
            interface OtherPair<out F, out S>
            $SUPPRESS typealias Big = $pastCap
            $classes
            $SUPPRESS class K3<A, B>(val b: B) where
                B : Pair2<K3<A, *>, Box<A>>,
                B : OtherPair<OtherPair<Int, Big>, Big>
            val dup = listOf<K3<P1<$argument, *>, *>>()
            $extraDecls
        """.trimIndent()
        val rule = AvoidMutableCollections(Config.empty)
        KotlinAnalysisApiEngine().use { engine ->
            val settings = LanguageVersionSettingsImpl.DEFAULT
            val file = engine.compile(
                code, emptyList(), env.javaSourceRoots, env.jvmClasspathRoots, true, settings,
            )
            assertTimeoutPreemptively(Duration.ofSeconds(10)) { rule.visitFile(file, settings) }
        }
        return checkNotNull(rule.lastWork).classifications
    }

    private fun constructionCode(body: String, members: String, topLevel: String = ""): String = """
            |import kotlin.reflect.jvm.isAccessible
            |
            |object Published {
            |    var runWriter: (() -> Unit)? = null
            |    var retained: Any? = null
            |    fun read() { runWriter?.invoke() }
            |}
            |$topLevel
            |class Registry<T>(var handler: T? = null, var writer: (() -> Unit)? = null, var reader: (() -> Unit)? = null) {
            |    fun publish(): Int { Published.runWriter = { writer?.invoke() }; return 1 }
            |    $members
            |    val token = run {
            |        $body
            |        0
            |    }
            |}
            |fun check() = Registry<(MutableList<Int>) -> Unit>().apply {
            |    var cb: (MutableList<Int>) -> Unit = { beforePublication: MutableList<Int> -> beforePublication.clear() }
            |    writer = { cb = { ranBeforeClear: MutableList<Int> -> ranBeforeClear.clear() } }
            |    Published.read()
            |    writer = null
            |    reader = { handler = cb }
            |}
        """.trimMargin()
}

private const val SUPPRESS = "@Suppress(\"AvoidMutableCollections\")"

private const val WIDE_ALLOCATIONS = 400

private const val LONG_RECEIVER_ELEMENTS = 8_000

private const val CHAIN_LINKS = 16

private const val DEEP_CHAIN_LINKS = 200

private const val REFLECTIVE_CALL = "handle.isAccessible = true; handle.call(this@Registry.apply {})"
