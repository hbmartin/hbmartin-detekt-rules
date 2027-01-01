package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.test.TestConfig
import dev.detekt.test.junit.KotlinCoreEnvironmentTest
import dev.detekt.test.lintWithContext
import dev.detekt.test.utils.KotlinEnvironmentContainer
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

@KotlinCoreEnvironmentTest
internal class AvoidMutableCollectionsContractTest(private val env: KotlinEnvironmentContainer) {
    private val allowLocal = TestConfig("allowPrivate" to true, "allowLocal" to true)

    @Test
    fun `reports the list and pair that expose callback inputs on the function names`() {
        val code = """
            fun handlers() = listOf({ items: MutableList<Int> -> items.size })
            fun pair() = 1 to { items: MutableList<Int> -> items.size }
            private fun hidden() = listOf({ items: MutableList<Int> -> items.size })
            fun counted() = listOf({ items: MutableList<Int> -> items.size }).size
            fun erased() = listOf<Any>({ items: MutableList<Int> -> items.size })
            fun local() {
                fun hiddenHere() = listOf({ items: MutableList<Int> -> items.size })
            }
        """.trimIndent()

        val findings = AvoidMutableCollections(allowLocal).lintWithContext(env, code)
        findings.map { it.entity.location.source.run { line to column } } shouldBe listOf(1 to 5, 2 to 5)
        findings.map { it.message } shouldBe listOf(
            "handlers exposes mutable collections at argument 1 → parameter 1 (MutableList<Int>)",
            "pair exposes mutable collections at argument 2 → parameter 1 (MutableList<Int>)",
        )
        sites(code) shouldBe List(6) { "MutableList<Int>" }
    }

    @Test
    fun `combines distinct mutable positions in an inferred result without following the factory`() {
        val code = """
            class Box<T>(val contents: T)
            fun <T> wrap(value: T) = Box(value)
            fun routes() = wrap({ xs: MutableSet<Int> -> xs } to listOf(mutableListOf(1)))
            fun explicit(): List<MutableSet<Int>> = listOf(mutableSetOf())
            fun direct() = mutableListOf(2)
            @Suppress("AvoidMutableCollections")
            fun suppressed() = listOf(mutableListOf(3))
        """.trimIndent()

        val findings = AvoidMutableCollections(allowLocal).lintWithContext(env, code)
        findings.map { it.entity.location.source.line } shouldBe listOf(3, 4, 5)
        findings.first().message shouldBe
            "routes exposes mutable collections at argument 1 → argument 1 → parameter 1 (MutableSet<Int>), " +
            "argument 1 → argument 1 → return (MutableSet<Int>), argument 1 → argument 2 → argument 1 (MutableList<Int>)"
        findings.drop(1).map { it.entity.ktElement.text } shouldBe listOf("MutableSet<Int>", "mutableListOf(2)")
    }

    @Test
    fun `keeps receiver and context positions but stops at an unbounded star`() {
        val code = """
            fun receivers() = listOf(fun MutableList<Long>.(): Int = size)
            fun contexts() = listOf(context(items: MutableSet<Int>) fun() { items.clear() })
            fun unknown() = receivers() as List<*>
        """.trimIndent()

        val findings = AvoidMutableCollections(allowLocal).lintWithContext(env, code)
        findings.map { it.message } shouldBe listOf(
            "receivers exposes mutable collections at argument 1 → receiver (MutableList<Long>)",
            "contexts exposes mutable collections at argument 1 → context 1 (MutableSet<Int>)",
        )
    }

    @Test
    fun `retains only the exposed callback input when local use is allowed`() {
        val code = """
            fun handler() = { items: MutableList<Int> -> items.size }
            fun erased(): Any = { items: MutableSet<Int> -> items.size }
            private fun hidden() = { items: MutableMap<Int, Int> -> items.size }
        """.trimIndent()

        sites(code) shouldBe listOf("MutableList<Int>", "MutableSet<Int>", "MutableMap<Int, Int>")
        sites(code, allowLocal) shouldBe listOf("MutableList<Int>")
    }

    @Test
    fun `only a hidden initializer moves the finding to the first visible use in either order`() {
        val declarations = """
            private val visible = mutableListOf(1)
            @Suppress("AvoidMutableCollections")
            private val accepted = mutableListOf(2)
            private val hidden = @Suppress("AvoidMutableCollections") mutableListOf(3)
        """.trimIndent()
        val uses = """
            fun checkSizes() {
                visible.also { it.size }
                accepted.also { it.size }
                hidden.also { it.isEmpty() }.also {}
            }
        """.trimIndent()
        val firstUse = "also { it.isEmpty() }"
        val factory = "mutableListOf(1)"

        sites("$declarations\n$uses") shouldBe listOf(factory, firstUse)
        sites("$uses\n$declarations") shouldBe listOf(firstUse, factory)
        sites("$declarations\n$uses", allowLocal) shouldBe emptyList<String>()
    }

    @Test
    fun `a missing delegate expression does not hide a later mutable type`() {
        val code = """
            class Holder { val unfinished: Int by }
            fun count(items: MutableSet<Int>) = items.size
        """.trimIndent()

        val findings = AvoidMutableCollections(allowLocal).lintWithContext(env, code, allowCompilationErrors = true)
        findings.map { it.entity.location.source.line to it.entity.ktElement.text } shouldBe
            listOf(2 to "MutableSet<Int>")
    }

    @Test
    fun `a new file visit starts with no findings or accepted bindings`() {
        val rule = AvoidMutableCollections(Config.empty)
        val first = """
            @Suppress("AvoidMutableCollections") val items = mutableListOf(1)
            val size = items.also { it.clear() }.size
            val other = mutableSetOf(2)
        """.trimIndent()
        rule.lintWithContext(env, first).map { it.entity.ktElement.text } shouldBe listOf("mutableSetOf(2)")
        val second = """
            val items = @Suppress("AvoidMutableCollections") mutableListOf(1)
            val size = items.also { it.clear() }.size
        """.trimIndent()
        rule.lintWithContext(env, second).map {
            it.entity.location.source.run { Triple(line, column, it.message) }
        } shouldBe listOf(Triple(2, 18, "Mutable collection type MutableList<Int> used in also { it.clear() }"))
    }

    @Test
    fun `all returning branches must be covered for run let and with`() {
        val code = """
            fun use(flag: Boolean, known: MutableList<Int>) {
                val missing = @Suppress("AvoidMutableCollections") mutableListOf(1)
                run { if (flag) known else missing }.also {}
                missing.let { if (flag) known else it }.also {}
                with(missing) { if (flag) known else this }.also {}
                run { if (flag) known else error("exit") }.also {}
                known.let { if (flag) known else it }.also {}
                with(known) { if (flag) known else this }.also {}
            }
        """.trimIndent()
        sites(code) shouldBe listOf(
            "MutableList<Int>",
            "run { if (flag) known else missing }",
            "let { if (flag) known else it }",
            "with(missing) { if (flag) known else this }",
        )
        sites(code, allowLocal) shouldBe listOf("MutableList<Int>")
    }

    @Test
    fun `only resolved builders exempt their bodies and only views share the input`() {
        val code = """
            fun <T> buildList(block: () -> T): T = block()
            fun use(input: MutableList<Int>) {
                input.subList(0, 1).also {}
                input.toMutableList().also {}
                buildList { mutableSetOf(2) }.also {}
                kotlin.collections.buildList { add(mutableSetOf(3)) }
                val hidden = @Suppress("AvoidMutableCollections") mutableListOf(4)
                emptyList<Int>().fold(hidden) { _, _ -> input }.also {}
            }
        """.trimIndent()
        sites(code) shouldBe listOf(
            "MutableList<Int>",
            "toMutableList()",
            "buildList { mutableSetOf(2) }",
            "mutableSetOf(2)",
            "fold(hidden) { _, _ -> input }",
        )
    }

    @Test
    fun `only declarations can establish coverage across files`() {
        val declarations = """
            val shared: List<Int> = mutableListOf(1)
            val explicit: MutableList<Int> = mutableListOf(2)
            val inferred = mutableListOf(3)
        """.trimIndent()
        val uses = """
            val here: List<Int> = mutableListOf(4)
            fun use() {
                (shared as @Suppress("AvoidMutableCollections") MutableList<Int>).also { it.clear() }
                (here as @Suppress("AvoidMutableCollections") MutableList<Int>).also { it.clear() }
                explicit.also { it.clear() }
                inferred.also { it.clear() }
            }
        """.trimIndent()
        val rule = AvoidMutableCollections(Config.empty)
        rule.lintWithContext(env, uses, declarations).map {
            it.entity.location.source.line to it.entity.ktElement.text
        } shouldBe listOf(1 to "mutableListOf(4)", 3 to "also { it.clear() }")
        sites("$declarations\n$uses") shouldBe listOf(
            "mutableListOf(1)", "MutableList<Int>", "mutableListOf(3)", "mutableListOf(4)",
        )
    }

    @Test
    fun `a discarded forwarding call cannot displace an inferred result`() {
        val code = """
            val shared = mutableListOf(1)
            fun forwarded() = listOf(shared.also {})
            fun fresh() = listOf(mutableListOf(2).also {})
        """.trimIndent()
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.location.source.line to it.entity.location.source.column } shouldBe
            listOf(1 to 14, 2 to 5, 3 to 22)
    }

    @Test
    fun `returns that leave a function or getter cover only the calls on their own value`() {
        val code = """
            fun guarded(isDone: Boolean) {
                if (isDone) return
                run { mutableListOf(1) }.also { println(it.size) }
            }
            fun named(): List<Int> {
                return mutableListOf(2).also { println(it.size) }
            }
            val fromGetter: List<Int>
                get() {
                    return mutableListOf(3).also { println(it.size) }
                }
            val labeled = run {
                return@run mutableListOf(4)
            }.also { println(it.size) }.size
        """.trimIndent()

        sites(code) shouldBe List(4) { "mutableListOf(${it + 1})" }
    }

    @Test
    fun `a delegated property lists only the mutable positions inside its read-only type`() {
        val code = """
            class Source<T> {
                operator fun getValue(owner: Any?, p: kotlin.reflect.KProperty<*>): T = error("unused")
            }
            private val nestedSource = Source<List<MutableSet<Int>>>()
            private val readOnlySource = Source<List<Set<Int>>>()
            val nested by nestedSource
            val readOnly by readOnlySource
        """.trimIndent()

        AvoidMutableCollections(allowLocal).lintWithContext(env, code).map { it.message } shouldBe listOf(
            "nested exposes mutable collections at argument 1 (MutableSet<Int>)",
        )
    }

    @Test
    fun `a library property cannot cover a later use`() {
        val code = """
            fun first(entry: Map.Entry<MutableList<Int>, Int>) = with(entry) { key.also { println(it.size) }.size }
        """.trimIndent()

        sites(code) shouldBe listOf("MutableList<Int>", "also { println(it.size) }")
    }

    @Test
    fun `a private constructor hides the default value of a public property but not its type`() {
        val code = """
            class Typed private constructor(val items: MutableList<Int> = mutableListOf(1))
            class Erased private constructor(val items: Any = mutableSetOf(2))
            class Open(val items: Any = mutableMapOf(3 to 4))
        """.trimIndent()

        sites(code, allowLocal) shouldBe listOf("MutableList<Int>", "mutableMapOf(3 to 4)")
    }

    @Test
    fun `allowed types are not reported but their arguments and their written supertypes are`() {
        val code = """
            import androidx.compose.runtime.mutableStateListOf
            import androidx.compose.runtime.mutableStateMapOf
            import androidx.compose.runtime.mutableStateSetOf
            import androidx.compose.runtime.remember
            import androidx.compose.runtime.snapshots.SnapshotStateList
            import androidx.compose.runtime.snapshots.SnapshotStateSet

            typealias Selection = SnapshotStateList<String>

            class Screen {
                val selected = mutableStateListOf<String>()
                val byId = mutableStateMapOf<Int, String>()
                val seen = mutableStateSetOf<String>()
                val typed: SnapshotStateList<String> = mutableStateListOf()
                val typedSet: SnapshotStateSet<String> = mutableStateSetOf()
                val aliased: Selection = mutableStateListOf()
                fun <T : SnapshotStateList<String>> bounded(items: T): T = items
                fun remembered() = remember { mutableStateListOf<String>() }
                val widened: MutableList<String> = mutableStateListOf()
                val nested = mutableStateListOf<MutableList<Int>>()
                val plain = mutableListOf("a")
            }
        """.trimIndent()
        val reported = listOf("MutableList<String>", "MutableList<Int>", "mutableListOf(\"a\")")
        composeSites(code, Config.empty) shouldBe reported

        val none = TestConfig("allowedTypes" to emptyList<String>())
        composeSites(code, none) shouldBe listOf(
            "SnapshotStateList<String>",
            "mutableStateListOf<String>()",
            "mutableStateMapOf<Int, String>()",
            "mutableStateSetOf<String>()",
            "SnapshotStateList<String>",
            "SnapshotStateSet<String>",
            "Selection",
            "SnapshotStateList<String>",
            "T",
            "T",
            "remember { mutableStateListOf<String>() }",
            "mutableStateListOf<String>()",
            "MutableList<String>",
            "mutableStateListOf<MutableList<Int>>()",
            "MutableList<Int>",
            "mutableListOf(\"a\")",
        )
    }

    @Test
    fun `an allowed mutable interface covers the classes that implement it but not the interfaces that extend it`() {
        val code = """
            class Tags(private val names: List<String>) : AbstractMutableSet<String>() {
                override val size: Int get() = names.size
                override fun add(element: String): Boolean = false
                override fun iterator(): MutableIterator<String> = error("unused")
            }
            typealias Bag = MutableCollection<Int>

            val tags = Tags(listOf("a"))
            val numbers = mutableSetOf(1)
            val bag: Bag = mutableSetOf(2)
            val list = mutableListOf(3)
        """.trimIndent()
        val bySupertype = TestConfig("allowedTypes" to listOf("kotlin\\.collections\\.MutableSet"))
        sites(code, bySupertype) shouldBe
            listOf("MutableIterator<String>", "MutableCollection<Int>", "Bag", "mutableListOf(3)")

        val byAlias = TestConfig("allowedTypes" to listOf("Bag", "MutableCollection"))
        sites(code, byAlias) shouldBe
            listOf("MutableIterator<String>", "mutableSetOf(1)", "mutableSetOf(2)", "mutableListOf(3)")
    }

    @Test
    fun `an allowed class covers a type parameter that it bounds but not a class that extends it`() {
        val code = """
            abstract class Buffer : AbstractMutableList<Int>()
            abstract class SharedBuffer : Buffer()
            abstract class MutableBuffer : AbstractMutableList<Int>()
            abstract class SharedMutable : MutableBuffer()

            fun buffer(items: Buffer): Buffer = items
            fun shared(items: SharedBuffer): SharedBuffer = items
            fun mutableBuffer(items: MutableBuffer): MutableBuffer = items
            fun sharedMutable(items: SharedMutable): SharedMutable = items
            fun <T : Buffer> bounded(items: T): T = items
            fun <T : SharedBuffer> narrower(items: T): T = items
            fun <A : B, B : C, C : D, D : E, E : Buffer> chained(items: A): E = items
            fun <T> comparable(items: T): T where T : Buffer, T : Comparable<Int> = items
            fun <T> mixed(items: T): T where T : Buffer, T : MutableSet<Int> = items
            fun <T : MutableList<Int>> listBounded(items: T): T = items
        """.trimIndent()
        val allowBuffer = TestConfig("allowedTypes" to listOf("Buffer"))
        val written = "AbstractMutableList<Int>"
        sites(code, allowBuffer) shouldBe listOf(
            written,
            written,
            "MutableBuffer",
            "SharedBuffer",
            "SharedBuffer",
            "MutableBuffer",
            "MutableBuffer",
            "SharedMutable",
            "SharedMutable",
            "SharedBuffer",
            "T",
            "T",
            "T",
            "T",
            "MutableSet<Int>",
            "MutableList<Int>",
            "T",
            "T",
        )

        // Allowing a `Mutable*` class still does not allow subclasses that extend it.
        val allowMutableBuffer = TestConfig("allowedTypes" to listOf("MutableBuffer"))
        sites(code, allowMutableBuffer).filter { it == "MutableBuffer" || it == "SharedMutable" } shouldBe
            listOf("SharedMutable", "SharedMutable")

        // Allowing `MutableCollection` does not allow `<T : MutableList<Int>>`, while allowing `MutableList` does.
        val allowCollection = TestConfig("allowedTypes" to listOf("MutableCollection"))
        sites(code, allowCollection).takeLast(3) shouldBe listOf("MutableList<Int>", "T", "T")

        val allowClasses = TestConfig(
            "allowedTypes" to listOf("Buffer", "SharedBuffer", "MutableBuffer", "SharedMutable"),
        )
        sites(code, allowClasses) shouldBe listOf(
            written,
            written,
            "T",
            "T",
            "MutableSet<Int>",
            "MutableList<Int>",
            "T",
            "T",
        )

        val allowAll = TestConfig(
            "allowedTypes" to listOf("Buffer", "SharedBuffer", "MutableBuffer", "SharedMutable", "MutableSet", "MutableList"),
        )
        sites(code, allowAll) shouldBe emptyList()

        val boundedCode = """
            fun <T : MutableList<Int>> acceptMutableList(items: T): T = items
            fun acceptCollection(items: MutableCollection<Int>): MutableCollection<Int> = items
        """.trimIndent()
        sites(boundedCode, allowCollection) shouldBe listOf("MutableList<Int>", "T", "T")

        val multiBoundCode = """
            abstract class AllowedList : AbstractMutableList<Int>()
            fun <T> acceptBoth(items: T): T where T : AllowedList, T : MutableSet<Int> = items
            fun <T : AllowedList> acceptOnlyAllowed(items: T): T = items
        """.trimIndent()
        val allowList = TestConfig("allowedTypes" to listOf("AllowedList"))
        sites(multiBoundCode, allowList) shouldBe listOf(written, "T", "T", "MutableSet<Int>")
    }

    @Test
    fun `an allowed type covers a value read from a projection of a generic class`() {
        val code = """
            abstract class Tags : AbstractMutableSet<String>()
            class Holder<T>(private val item: T) { fun get(): T = item }
            class Bounded<T : Tags>(private val item: T) { fun get(): T = item }
            class Chained<A : Tags, B : A>(private val item: B) { fun get(): B = item }
            class Both<T>(private val item: T) where T : Tags, T : MutableIterator<String> { fun get(): T = item }

            fun invariant(holder: Holder<Tags>): Int = holder.get().size
            fun projected(holder: Holder<out Tags>): Int = holder.get().size
            fun star(holder: Bounded<*>): Int = holder.get().size
            fun chained(holder: Chained<*, *>): Int = holder.get().size
            fun both(holder: Both<*>): Int = holder.get().size
            fun list(holder: Holder<out MutableList<Int>>): Int = holder.get().size
        """.trimIndent()
        val read = "get()"
        val allowInterface = TestConfig("allowedTypes" to listOf("MutableSet"))
        sites(code, allowInterface) shouldBe
            listOf("T", "MutableIterator<String>", "T", "Both<*>", read, "MutableList<Int>", read)

        val allowClass = TestConfig("allowedTypes" to listOf("Tags"))
        sites(code, allowClass) shouldBe listOf(
            "AbstractMutableSet<String>",
            "T",
            "MutableIterator<String>",
            "T",
            "Both<*>",
            read,
            "MutableList<Int>",
            read,
        )

        // The projected type is a `MutableList`, which allowing `MutableCollection` does not cover.
        val allowCollection = TestConfig("allowedTypes" to listOf("MutableCollection"))
        sites(code, allowCollection).takeLast(2) shouldBe listOf("MutableList<Int>", read)
    }

    private fun composeSites(code: String, config: Config): List<String> = AvoidMutableCollections(config)
        .lintWithContext(env, code, COMPOSE_STATE_STUBS, COMPOSE_SNAPSHOT_STUBS)
        .map { it.entity.ktElement.text }

    private fun sites(code: String, config: Config = Config.empty): List<String> =
        AvoidMutableCollections(config).lintWithContext(env, code).map { it.entity.ktElement.text }
}

// Stand-ins for Compose's snapshot collections, declared in the packages that Compose declares them in.
private const val COMPOSE_SNAPSHOT_STUBS = """
    package androidx.compose.runtime.snapshots

    class SnapshotStateList<T>(private val items: MutableList<T>) : MutableList<T> by items

    class SnapshotStateMap<K, V>(private val items: MutableMap<K, V>) : MutableMap<K, V> by items

    class SnapshotStateSet<T>(private val items: MutableSet<T>) : MutableSet<T> by items
"""

private const val COMPOSE_STATE_STUBS = """
    package androidx.compose.runtime

    import androidx.compose.runtime.snapshots.SnapshotStateList
    import androidx.compose.runtime.snapshots.SnapshotStateMap
    import androidx.compose.runtime.snapshots.SnapshotStateSet

    fun <T> mutableStateListOf(): SnapshotStateList<T> = SnapshotStateList(mutableListOf())

    fun <K, V> mutableStateMapOf(): SnapshotStateMap<K, V> = SnapshotStateMap(mutableMapOf())

    fun <T> mutableStateSetOf(): SnapshotStateSet<T> = SnapshotStateSet(mutableSetOf())

    fun <T> remember(calculation: () -> T): T = calculation()
"""
