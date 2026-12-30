package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.test.junit.KotlinCoreEnvironmentTest
import dev.detekt.test.lintWithContext
import dev.detekt.test.utils.KotlinEnvironmentContainer
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

@KotlinCoreEnvironmentTest
internal class AvoidMapGetValueTest(private val env: KotlinEnvironmentContainer) {
    @Test
    fun `reports getValue calls and callable references`() {
        val code = """
        fun probe(ports: Map<String, Int>, maybe: Map<String, Int>?, names: List<String>) {
            println(ports.getValue("http"))
            println(maybe?.getValue("http"))
            println(with(ports) { getValue("http") })
            println(names.map(ports::getValue))
            println(ports["http"])
            println(ports.getOrElse("http") { 80 })
            println(names.mapNotNull(ports::get))
        }
        """
        val findings = AvoidMapGetValue(Config.empty).lintWithContext(env, code)
        findings.map { it.message } shouldBe listOf(
            "Use [key] or .getOrElse(key) { ... } instead of .getValue(key) in `ports.getValue(\"http\")`",
            "Use [key] or .getOrElse(key) { ... } instead of .getValue(key) in `maybe?.getValue(\"http\")`",
            "Use [key] or .getOrElse(key) { ... } instead of .getValue(key) in `getValue(\"http\")`",
            "Use ::get instead of ::getValue in `ports::getValue`",
        )
    }

    @Test
    fun `does not report properties delegated to a map or other functions named getValue`() {
        check(
            """
            class Settings(private val values: Map<String, Any?>) {
                val name: String by values
                val port: Int by values
                fun raw(): Any? = values.getValue("name") // reported
            }
            class Registry {
                fun getValue(key: String): Int = key.length
            }
            fun lookups(registry: Registry, lazily: Lazy<Int>) {
                println(registry.getValue("a"))
                println(lazily.value)
            }
            """,
        )
    }

    @Test
    fun `does not report maps built with withDefault`() {
        check(
            """
            class Counter(base: Map<String, Int>) {
                private val counts = base.withDefault { 0 }
                fun count(word: String, other: Map<String, Int>): Int {
                    val local = other.withDefault { 1 }
                    val direct = other.withDefault { 2 }.getValue(word)
                    val plain = other.getValue(word) // reported
                    return counts.getValue(word) + this.counts.getValue(word) + local.getValue(word) + direct + plain
                }
            }
            """,
        )
    }

    @Test
    fun `does not report callable references to maps built with withDefault`() {
        check(
            """
            class Tally(base: Map<String, Int>) {
                private val counts = base.withDefault { 0 }
                fun all(words: List<String>, other: Map<String, Int>): List<Int> {
                    val local = other.withDefault { 1 }
                    val plain = words.map(other::getValue) // reported
                    val unbound: (Map<String, Int>, String) -> Int = Map<String, Int>::getValue // reported
                    return words.map(counts::getValue) + words.map(this.counts::getValue) +
                        words.map(local::getValue) + words.map(other.withDefault { 2 }::getValue) +
                        plain + unbound(other, "a")
                }
            }
            """,
        )
    }

    @Test
    fun `does not report a key that a check shows to be present`() {
        check(
            """
            enum class Color { RED, GREEN }
            object Marker
            class Host { companion object }
            const val HTTP = "http"
            fun inBranch(table: Map<String, Int>, byColor: Map<Color, Int>, byAny: Map<Any, Int>, key: String) {
                if (key in table) println(table.getValue(key))
                if (key in table.keys) println(table.getValue(key))
                if (table.containsKey("a")) println(table.getValue("a"))
                if (table.keys.contains("a")) println(table.getValue("a"))
                if (HTTP in table) println(table.getValue("http"))
                println("b" in table && table.getValue("b") > 0)
                println("b" !in table || table.getValue("b") > 0)
                println("b" !in table.keys || table.getValue("b") > 0)
                if (Color.RED in byColor) println(byColor.getValue(Color.RED))
                if (Marker in byAny) println(byAny.getValue(Marker))
                if (Host in byAny) println(byAny.getValue(Host.Companion))
                when {
                    key !in table -> println("missing")
                    else -> println(table.getValue(key))
                }
                when (key) {
                    is String if key in table -> println(table.getValue(key))
                }
                println(table.getValue(key)) // reported
            }
            fun afterExit(table: Map<String, Int>, key: String, skip: Boolean): Int {
                if (skip) {
                    return 0
                } else if (key !in table) {
                    return 0
                }
                kotlin.require(table.containsKey("z"))
                require(lazyMessage = { "missing w" }, value = "w" in table)
                return table.getValue(key) + table.getValue("z") + table.getValue("w")
            }
            """,
        )
    }

    @Test
    fun `reports a key that no check covers`() {
        check(
            """
            enum class Color { RED, GREEN }
            class StringTable : MutableMap<String, Int> by mutableMapOf()
            fun unguarded(
                table: Map<String, Int>,
                second: Map<String, Int>,
                byColor: Map<Color, Int>,
                mutable: MutableMap<String, Int>,
                maybeMutable: Any,
                key: String,
                other: String,
            ) {
                if (other in table) println(table.getValue(key)) // reported
                if (key in second) println(table.getValue(key)) // reported
                if (key in mutable) println(mutable.getValue(key)) // reported
                if (maybeMutable is StringTable && key in maybeMutable) println(maybeMutable.getValue(key)) // reported
                if (table is MutableMap<String, Int> && key in table) println(table.getValue(key)) // reported
                if (Color.RED in byColor) println(byColor.getValue(Color.GREEN)) // reported
                if (key !in table) println(table.getValue(key)) // reported
                if (key.trim() in table) println(table.getValue(key.trim())) // reported
                if (1 in mapOf(1 to 2)) println(mapOf(1 to 2).getValue(1)) // reported
                println(table.getValue(key)) // reported
                if (key in table) println("late")
            }
            class Handler {
                fun fail(): Nothing = throw IllegalStateException()
            }
            class MapA : MutableMap<String, Int> by mutableMapOf()
            class MapB : MutableMap<String, Int> by mutableMapOf()
            fun afterSafeCall(table: Map<String, Int>, skip: Boolean, handler: Handler?, sure: Handler) {
                if ("a" !in table) handler?.fail()
                println(table.getValue("a")) // reported
                if (skip) return else if ("b" !in table) handler?.fail()
                println(table.getValue("b")) // reported
                if (skip) return else if ("c" !in table) sure.fail()
                println(table.getValue("c"))
                if ("d" in table) println("ok") else handler?.fail()
                println(table.getValue("d")) // reported
            }
            fun matched(table: Map<String, Int>, maybe: Map<String, Int>?, key: String) {
                when (table) {
                    is MutableMap<*, *> if key in table -> println(table.getValue(key)) // reported
                    else -> if (key in table) println(table.getValue(key))
                }
                when (table) {
                    is MapA, is MapB -> if (key in table) println(table.getValue(key)) // reported
                    else -> Unit
                }
                when (val named = table) {
                    !is MutableMap<*, *> -> Unit
                    else -> if (key in named) println(named.getValue(key)) // reported
                }
                when (maybe ?: return) {
                    is MutableMap<*, *> if key in maybe -> println(maybe.getValue(key)) // reported
                    else -> if (key in maybe) println(maybe.getValue(key))
                }
                when (table) {
                    !is MutableMap<*, *> -> return
                    else -> Unit
                }
                if (key in table) println(table.getValue(key)) // reported
            }
            class Holder(var changing: Map<String, Int>) {
                fun read(key: String): Int = if (key in changing) changing.getValue(key) else 0 // reported
            }
            """,
        )
    }

    @Test
    fun `judges a map from Java by the read-only Map it can be used as`() {
        check(
            """
            fun probe() {
                val platform = java.util.Collections.singletonMap("a", 1)
                val hashMap = java.util.HashMap<String, Int>()
                if ("a" in platform) println(platform.getValue("a"))
                if ("a" in hashMap) println(hashMap.getValue("a")) // reported
                println(platform.getValue("a")) // reported
            }
            """,
        )
    }

    @Test
    fun `reports a map that a dominating cast shows to be mutable`() {
        check(
            """
            fun castToMutable(a: Map<String, Int>, b: Map<String, Int>, c: Map<String, Int>, d: Map<String, Int>) {
                (a as MutableMap<*, *>).clear()
                if ("k" in a) println(a.getValue("k")) // reported
                val mb = (b as? MutableMap<*, *>) ?: return
                mb.clear()
                if ("k" in b) println(b.getValue("k")) // reported
                (c as? MutableMap<*, *>)?.clear() ?: return
                if ("k" in c) println(c.getValue("k")) // reported
                val md = d as? MutableMap<*, *>
                if (md != null && "k" in d) println(d.getValue("k")) // reported
                if ("k" in d) println(d.getValue("k"))
            }
            fun castMayNotHaveSucceeded(map: Map<String, Int>, flag: Boolean) {
                (map as? MutableMap<*, *>)?.clear()
                if (flag) (map as MutableMap<*, *>).clear()
                if ("k" in map) println(map.getValue("k"))
                println(map.getValue("missing")) // reported
            }
            var MutableMap<*, *>.tag: Int
                get() = 0
                set(value) { println(value) }
            class Counter {
                var count: Int = 0
                fun select(ignored: Int): Counter? = this
            }
            fun safeAssignment(
                a: Map<String, Int>,
                b: Map<String, Int>,
                c: Map<String, Int>,
                maybe: Counter?,
                sure: Counter,
            ) {
                maybe?.count = (a as MutableMap<*, *>).size
                maybe?.count = (a as? MutableMap<*, *>)!!.size
                maybe?.count += (a as MutableMap<*, *>).size
                if ("k" in a) println(a.getValue("k"))
                sure.count = (a as MutableMap<*, *>).size
                if ("k" in a) println(a.getValue("k")) // reported
                val mb = b as? MutableMap<*, *>
                mb?.tag = if ("k" in b) b.getValue("k") else 0 // reported
                val mc = c as? MutableMap<*, *>
                maybe?.select(mc!!.size)?.count = if ("k" in c) c.getValue("k") else 0 // reported
            }
            """,
        )
    }

    private fun check(code: String) {
        AvoidMapGetValue(Config.empty).shouldReportMarkedLines(env, code)
    }
}
