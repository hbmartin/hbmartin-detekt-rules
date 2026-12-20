package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.test.TestConfig
import dev.detekt.test.junit.KotlinCoreEnvironmentTest
import dev.detekt.test.lintWithContext
import dev.detekt.test.utils.KotlinAnalysisApiEngine
import dev.detekt.test.utils.KotlinEnvironmentContainer
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import org.jetbrains.kotlin.config.LanguageVersionSettingsImpl
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertTimeoutPreemptively
import java.time.Duration

@KotlinCoreEnvironmentTest
internal class CollectionBudgetTest(private val env: KotlinEnvironmentContainer) {
    private val config = TestConfig("allowPrivateAndLocal" to true)

    private fun checkWork(code: String, seconds: Long, names: List<String>): MutableCollectionAnalysis.Work {
        val rule = AvoidMutableCollections(config)
        // lintWithContext also times compiler startup and diagnostics. Compile the full
        // input first, then apply the original file-visit limit to the rule itself.
        val findings = KotlinAnalysisApiEngine().use { engine ->
            val settings = LanguageVersionSettingsImpl.DEFAULT
            val file = engine.compile(
                code, emptyList(), env.javaSourceRoots, env.jvmClasspathRoots, false, settings,
            )
            assertTimeoutPreemptively(Duration.ofSeconds(seconds)) { rule.visitFile(file, settings) }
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
        val code = "fun f() { buildList<Int> { $body } }"
        rule.lintWithContext(env, code).size shouldBe 0
        checkNotNull(rule.lastWork).builderLookups shouldBe 1
        val custom = "fun <T> buildList(body: () -> Unit) = body()\n$code"
        rule.lintWithContext(env, custom).size shouldBe 50
        checkNotNull(rule.lastWork).builderLookups shouldBe 1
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

private const val WIDE_ALLOCATIONS = 400

private const val REFLECTIVE_CALL = "handle.isAccessible = true; handle.call(this@Registry.apply {})"
