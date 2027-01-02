package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.test.junit.KotlinCoreEnvironmentTest
import dev.detekt.test.lintWithContext
import dev.detekt.test.utils.KotlinAnalysisApiEngine
import dev.detekt.test.utils.KotlinEnvironmentContainer
import io.kotest.matchers.shouldBe
import org.jetbrains.kotlin.config.LanguageVersionSettingsImpl
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

@KotlinCoreEnvironmentTest
internal class NoMissingRememberKeysTest(private val env: KotlinEnvironmentContainer) {
    @Test
    fun `reports a calculation that reads a parameter or a delegated state which no key mentions`() {
        val code = """
            import androidx.compose.runtime.Composable
            import androidx.compose.runtime.getValue
            import androidx.compose.runtime.mutableStateOf
            import androidx.compose.runtime.remember
            import androidx.compose.runtime.rememberUpdatedState
            import androidx.compose.runtime.setValue

            class User(val id: Int, val name: String)

            @Composable
            fun Screen(user: User, items: List<String>, suffix: String, onPick: (String) -> Unit): Int {
                var query by remember { mutableStateOf("") }
                val current by rememberUpdatedState(suffix)
                val missingParameter = remember(items) { items.map { it + suffix } }
                val missingState = remember(items) { items.filter { it.contains(query) } }
                val missingBoth = remember(user.id) { user.name + suffix + query + suffix }
                val staleCallback = remember(items) { { onPick(items.joinToString()) } }
                val nested = items.map { item -> remember(user) { item.length } }
                val implicit = items.map { remember(user) { it.length } }
                val varargs = remember(items, user, user.id, user.name) { items.size + suffix.length }
                val named = remember(key1 = items, calculation = { suffix })
                val eagerUpdated = remember(items) { items.size + current.length }
                val sorted = remember(items) { items.sortedBy { it.length + query.length } }
                val scoped = remember(items) { items.let { all -> all.count { it == query } } }
                query = suffix
                staleCallback()
                return missingParameter.size + missingState.size + missingBoth.length + nested.size + implicit.size +
                    varargs + named.length + eagerUpdated + sorted.size + scoped
            }
        """.trimIndent()
        val findings = NoMissingRememberKeys(Config.empty).lintWithContext(env, code, COMPOSE_RUNTIME_STUBS)
        findings.map { it.entity.location.source.line to it.message.substringBefore(", which no key") } shouldBe listOf(
            14 to "The remember calculation reads `suffix`",
            15 to "The remember calculation reads `query`",
            16 to "The remember calculation reads `suffix`, `query`",
            17 to "The remember calculation reads `onPick`",
            18 to "The remember calculation reads `item`",
            19 to "The remember calculation reads `it`",
            20 to "The remember calculation reads `suffix`",
            21 to "The remember calculation reads `suffix`",
            22 to "The remember calculation reads `current`",
            23 to "The remember calculation reads `query`",
            24 to "The remember calculation reads `query`",
        )
    }

    @Test
    fun `does not report a calculation whose inputs are keys or are declared inside it`() {
        val code = """
            import androidx.compose.runtime.Composable
            import androidx.compose.runtime.getValue
            import androidx.compose.runtime.mutableStateOf
            import androidx.compose.runtime.remember
            import androidx.compose.runtime.setValue

            class User(val id: Int, val name: String)

            val shared = listOf("a")

            fun remember(key: String, block: () -> Int): Int = block() + key.length

            fun make(value: Int, label: String): String = label + value

            @Composable
            fun Screen(user: User, items: List<String>, suffix: String): Int {
                var query by remember { mutableStateOf("") }
                val prefix = suffix.trim()
                val unkeyed = remember { items.size + suffix.length + query.length }
                val keyed = remember(items, suffix, query) { items.map { it + suffix + query } }
                val byMember = remember(user.id) { user.name }
                val inner = remember(items) { items.map { item -> item.length } }
                val local = remember(items) {
                    val count = items.size
                    count * 2
                }
                val plain = remember(items) { items.size + prefix.length + shared.size }
                val other = remember(suffix) { shared.size }
                val made = remember(items) { make(value = items.size, label = "n") }
                val built = remember(items) { User(id = items.size, name = "n") }
                val shouldError = remember(items) { suffix }
                query = suffix
                return unkeyed + keyed.size + byMember.length + inner.size + local + plain + other + shouldError.length +
                    made.length + built.id
            }
        """.trimIndent()
        val findings = NoMissingRememberKeys(Config.empty).lintWithContext(env, code, COMPOSE_RUNTIME_STUBS)
        findings.map { it.entity.location.source.line } shouldBe listOf(31)
    }

    @Test
    fun `does not report delegated state that a remembered lambda reads or writes later`() {
        val code = """
            import androidx.compose.runtime.Composable
            import androidx.compose.runtime.derivedStateOf
            import androidx.compose.runtime.getValue
            import androidx.compose.runtime.mutableStateOf
            import androidx.compose.runtime.remember
            import androidx.compose.runtime.rememberUpdatedState
            import androidx.compose.runtime.setValue

            class Handler(val id: Int, val action: () -> Unit)

            fun later(action: () -> Unit): () -> Unit = action

            inline fun kept(noinline action: () -> Int): () -> Int = action

            @Composable
            fun Screen(id: Int, items: List<String>, onPick: (String) -> Unit): Int {
                var query by remember { mutableStateOf("") }
                val currentOnPick by rememberUpdatedState(onPick)
                val reader = remember(id) { { query } }
                val writer = remember(id) { { query = "" } }
                val updated = remember(items) { { currentOnPick(items.joinToString()) } }
                val handler = remember(id) { Handler(id) { currentOnPick(query) } }
                val passed = remember(id) { later { query = query.trim() } }
                val noinline = remember(id) { kept { query.length } }
                val function = remember(id) { fun(): Int = query.length }
                val derived = remember(id) { derivedStateOf { query.length > id } }
                val reset = remember(id) {
                    query = ""
                    id
                }
                val staleParameter = remember(id) { { onPick(query) } }
                val eager = remember(id) { query.length }
                val joined = remember(items) { items.joinToString { it + query } }
                val invoked = remember(id) { { query.length }() }
                val stored = remember(id) { Registry().keep { query.length } }
                val listened = remember(id) { Registry().listen { query.length } }
                reader()
                writer()
                updated()
                handler.action()
                passed()
                staleParameter()
                val late = noinline() + function() + derived.value.hashCode() + stored.length + listened.hashCode()
                return late + reset + eager + joined.length + invoked
            }

            class Registry(private val listeners: List<() -> Int> = emptyList()) {
                fun <T> keep(item: T): String = item.toString()

                fun listen(listener: () -> Int): Boolean = listener in listeners
            }
        """.trimIndent()
        val findings = NoMissingRememberKeys(Config.empty).lintWithContext(env, code, COMPOSE_RUNTIME_STUBS)
        findings.map { it.entity.location.source.line to it.message.substringBefore(", which no key") } shouldBe listOf(
            31 to "The remember calculation reads `onPick`",
            32 to "The remember calculation reads `query`",
            33 to "The remember calculation reads `query`",
            34 to "The remember calculation reads `query`",
        )
    }

    @Test
    fun `reports delegated state read by a callback that has run by the time its function returns`() {
        val code = """
            import androidx.compose.runtime.Composable
            import androidx.compose.runtime.getValue
            import androidx.compose.runtime.mutableStateOf
            import androidx.compose.runtime.remember
            import androidx.compose.runtime.setValue
            import kotlin.contracts.ExperimentalContracts
            import kotlin.contracts.InvocationKind
            import kotlin.contracts.contract

            @OptIn(ExperimentalContracts::class)
            fun <T> measured(block: () -> T): T {
                contract { callsInPlace(block, InvocationKind.EXACTLY_ONCE) }
                return block()
            }

            @OptIn(ExperimentalContracts::class)
            fun <T> guarded(fallback: () -> T, block: () -> T): () -> T {
                contract { callsInPlace(block, InvocationKind.AT_MOST_ONCE) }
                val value = block()
                return if (value == null) fallback else { { value } }
            }

            class Box(val size: Int, val fill: (Int) -> String)

            @Composable
            fun Screen(id: Int, items: List<String>): Int {
                var query by remember { mutableStateOf("") }
                val sorted = remember(items) { items.sortedWith { a, b -> a.indexOf(query) - b.indexOf(query) } }
                val longest = remember(items) { items.maxWithOrNull { a, b -> a.indexOf(query) - b.indexOf(query) } }
                val pruned = remember(items) { items.toMutableList().apply { removeAll { it.contains(query) } } }
                val filled = remember(id) { Array(id) { query } }
                val counted = remember(id) { IntArray(id) { query.length } }
                val timed = remember(id) { measured { query.length } }
                val checked = remember(id) { guarded(fallback = { id }, block = { query.length }) }
                val comparator = remember(id) { Comparator<String> { a, b -> a.indexOf(query) - b.indexOf(query) } }
                val boxed = remember(id) { Box(id) { query } }
                val fallen = remember(id) { guarded(fallback = { query.length }, block = { id }) }
                val late = comparator.compare("a", "b") + boxed.fill(id).length + fallen() + checked()
                return late + sorted.size + longest.orEmpty().length + pruned.size + filled.size + counted.size + timed
            }
        """.trimIndent()
        val findings = NoMissingRememberKeys(Config.empty).lintWithContext(env, code, COMPOSE_RUNTIME_STUBS)
        findings.map { it.entity.location.source.line } shouldBe listOf(28, 29, 30, 31, 32, 33, 34)
        findings.map { it.message.substringBefore(", which no key") }.distinct() shouldBe
            listOf("The remember calculation reads `query`")
    }

    @Test
    fun `leaves kept lambdas lazy sequences and comparator selectors alone`() {
        val code = """
            import androidx.compose.runtime.Composable
            import androidx.compose.runtime.getValue
            import androidx.compose.runtime.mutableStateOf
            import androidx.compose.runtime.remember
            import androidx.compose.runtime.setValue

            fun register(listener: () -> Int): Int = listener.hashCode()

            @Composable
            fun Screen(id: Int, items: List<String>): Int {
                var query by remember { mutableStateOf("") }
                val held = remember(id) {
                    val read = { query.length }
                    read()
                }
                val lazy = remember(items) { items.asSequence().filter { it.contains(query) }.toList() }
                val ordering = remember(id) { compareBy<String> { it.indexOf(query) } }
                val token = remember(id) { register { query.length } }
                val eager = remember(items) { items.sortedBy { it.indexOf(query) } } // reported
                return held + lazy.size + ordering.compare("a", "b") + token + eager.size
            }
        """.trimIndent()
        val findings = NoMissingRememberKeys(Config.empty).lintWithContext(env, code, COMPOSE_RUNTIME_STUBS)
        findings.map { it.entity.location.source.line } shouldBe expectedReportedLines(code)
    }

    @Test
    fun `handles property accessors and destructured lambda parameters`() {
        val code = """
            import androidx.compose.runtime.Composable
            import androidx.compose.runtime.getValue
            import androidx.compose.runtime.mutableStateOf
            import androidx.compose.runtime.remember
            import androidx.compose.runtime.setValue

            interface Label {
                val text: String
            }

            @Composable
            fun Screen(id: Int, pairs: List<Pair<Int, String>>): Int {
                var query by remember { mutableStateOf("") }
                val label = remember(id) {
                    object : Label {
                        override val text: String get() = query
                    }
                }
                val stale = pairs.map { (key, value) -> remember(key) { value.length } }
                val keyed = pairs.map { (key, value) -> remember(key, value) { value.length } }
                val length = remember(id) {
                    object {
                        val text: String get() = query
                    }.text.length
                }
                val held = remember(id) {
                    val shown = object {
                        val text: String get() = query
                        val size: Int get() = text.length
                    }
                    listOf(1).sumOf { shown.text.length }
                }
                val later = remember(id) {
                    val shown = object {
                        val text: String get() = query
                    }
                    val read = { shown.text.length }
                    read
                }
                val written = remember(id) {
                    val holder = object {
                        var text: String
                            get() = query
                            set(value) = println(value)
                    }
                    holder.text = "new"
                    with(holder) { text = "again" }
                    holder
                }
                val compound = remember(id) {
                    val shown = object {
                        var text: String
                            get() = query
                            set(value) = println(value)
                    }
                    shown.text += "!"
                    shown
                }
                query = "next"
                return label.text.length + stale.size + keyed.size + length + held + later() + written.text.length +
                    compound.text.length
            }
        """.trimIndent()
        val findings = NoMissingRememberKeys(Config.empty).lintWithContext(env, code, COMPOSE_RUNTIME_STUBS)
        // A getter runs when its property is read: with the calculation in `length`, `held`, and `compound` (`+=`
        // reads before writing), after it in `label` and `later`. Writing the property, as in `written`, runs no
        // getter.
        findings.map { it.entity.location.source.line to it.message.substringBefore(", which no key") } shouldBe listOf(
            19 to "The remember calculation reads `value`",
            21 to "The remember calculation reads `query`",
            26 to "The remember calculation reads `query`",
            50 to "The remember calculation reads `query`",
        )
    }

    @Test
    fun `takes what a class reads when it is made as run where the calculation makes one`() {
        val code = """
            import androidx.compose.runtime.Composable
            import androidx.compose.runtime.getValue
            import androidx.compose.runtime.mutableStateOf
            import androidx.compose.runtime.remember
            import androidx.compose.runtime.setValue

            @Composable
            fun Screen(id: Int): Int {
                var query by remember { mutableStateOf("") }
                val built = remember(id) {
                    class Shown {
                        val text: String get() = query
                        val length = text.length
                    }
                    Shown().length
                }
                val made = remember(id) {
                    class Shown {
                        val text: String get() = query
                        val length = text.length
                    }
                    val make = { Shown().length }
                    make
                }
                val plain = remember(id) {
                    class Shown {
                        val length = query.length
                    }
                    listOf(1).sumOf { Shown().length }
                }
                val kept = remember(id) {
                    class Shown {
                        val length = query.length
                    }
                    val make = { Shown().length }
                    make
                }
                val wide = remember(id) {
                    open class Shown {
                        val length = query.length
                    }
                    object : Shown() {}.length
                }
                val named = remember(id) {
                    open class Shown<T> {
                        val length = query.length
                    }
                    class Wide : Shown<Int>()
                    Wide().length
                }
                val second = remember(id) {
                    open class Shown {
                        val length = query.length
                    }
                    class Wide : Shown {
                        constructor() : super()
                    }
                    Wide().length
                }
                val silent = remember(id) {
                    open class Shown {
                        val length = query.length
                    }
                    class Wide : Shown {
                        constructor(extra: Int) {
                            println(extra)
                        }
                    }
                    Wide(1).length
                }
                val referred = remember(id) {
                    class Shown(seed: Int) {
                        val length = query.length + seed
                    }
                    listOf(1).map(::Shown).size
                }
                val waiting = remember(id) {
                    open class Shown {
                        val length = query.length
                    }
                    class Wide : Shown {
                        constructor() : super()
                    }
                    val make = { Wide().length }
                    make
                }
                val chained = remember(id) {
                    class Shown(depth: Int) {
                        val next: Shown? = if (depth > 0) Shown(depth - 1) else null
                        val length = query.length
                    }
                    val make = { Shown(1).length }
                    make
                }
                query = "next"
                return built + made() + plain + kept() + wide + named + second + silent + referred + waiting() +
                    chained()
            }
        """.trimIndent()
        val findings = NoMissingRememberKeys(Config.empty).lintWithContext(env, code, COMPOSE_RUNTIME_STUBS)
        // Declaring a class runs nothing. Its initializers run where one is made: by the calculation in `built` and
        // `plain`, through an object or a class that extends it in `wide`, `named`, `second` and `silent`, whichever
        // constructor that one calls, and through a reference to the constructor in `referred`. A lambda that the
        // calculation hands on makes one later, as in `made`, `kept` and `waiting`, and so it is for a class that
        // makes more of itself, as in `chained`.
        findings.map { it.entity.location.source.line } shouldBe listOf(10, 25, 38, 44, 51, 60, 71)
    }

    @Test
    fun `follows a getter through other getters, a reference and the type that it is read through`() {
        val code = """
            import androidx.compose.runtime.Composable
            import androidx.compose.runtime.getValue
            import androidx.compose.runtime.mutableStateOf
            import androidx.compose.runtime.remember
            import androidx.compose.runtime.setValue

            interface Label {
                val text: String
            }

            @Composable
            fun Screen(id: Int): Int {
                var query by remember { mutableStateOf("") }
                val chain = remember(id) {
                    object {
                        val text: String get() = query
                        val size: Int get() = text.length
                    }.size
                }
                val unread = remember(id) {
                    object {
                        val text: String get() = query
                        val size: Int get() = text.length
                    }
                }
                val circle = remember(id) {
                    object {
                        val first: String get() = if (id > 0) query else second
                        val second: String get() = first
                    }
                }
                val named = remember(id) {
                    val shown = object {
                        val text: String get() = query
                    }
                    shown::text
                }
                val bound = remember(id) {
                    val shown = object {
                        val text: String get() = query
                    }
                    shown.text::length
                }
                val typed = remember(id) {
                    val shown: Label = object : Label {
                        override val text: String get() = query
                    }
                    shown.text.length
                }
                val other = remember(id) {
                    val shown: Label = object : Label {
                        override val text: String get() = query
                    }
                    val fixed: Label = object : Label {
                        override val text: String get() = "fixed"
                    }
                    fixed.text.length + shown.hashCode()
                }
                val got = remember(id) {
                    val shown = object {
                        val text: String get() = query
                    }
                    (shown::text).get().length
                }
                val invoked = remember(id) {
                    val shown = object {
                        val text: String get() = query
                    }
                    shown::text.invoke().length
                }
                val called = remember(id) {
                    val shown = object {
                        val text: String get() = query
                    }
                    (shown::text)().length
                }
                val held = remember(id) {
                    val shown = object {
                        val text: String get() = query
                    }
                    listOf(shown::text)
                }
                val typedGot = remember(id) {
                    val shown: Label = object : Label {
                        override val text: String get() = query
                    }
                    (shown::text).get().length
                }
                val unbound = remember(id) {
                    val shown: Label = object : Label {
                        override val text: String get() = query
                    }
                    (Label::text).get(shown).length
                }
                val unboundCalled = remember(id) {
                    val shown: Label = object : Label {
                        override val text: String get() = query
                    }
                    (Label::text)(shown).length
                }
                val unboundOther = remember(id) {
                    val shown: Label = object : Label {
                        override val text: String get() = query
                    }
                    val fixed: Label = object : Label {
                        override val text: String get() = "fixed"
                    }
                    (Label::text).get(fixed).length + shown.hashCode()
                }
                val overload = remember(id) {
                    val shown: Label = object : Label {
                        override val text: String get() = query
                    }
                    val fixed: Label = object : Label {
                        override val text: String get() = "fixed"
                    }
                    (Label::text).get(fallback = shown, actual = fixed).length
                }
                query = "next"
                return chain + unread.hashCode() + circle.hashCode() + named().length + bound() + typed + other + got +
                    invoked + called + held.size + typedGot + unbound + unboundCalled + unboundOther + overload
            }

            fun kotlin.reflect.KProperty1<Label, String>.get(fallback: Label, actual: Label): String =
                get(actual).ifEmpty { fallback.toString() }
        """.trimIndent()
        val findings = NoMissingRememberKeys(Config.empty).lintWithContext(env, code, COMPOSE_RUNTIME_STUBS)
        // The calculation reads `query` through a getter that another getter reads in `chain`, through the receiver of
        // a reference in `bound`, and through the interface that the object is held as in `typed`. It reads nothing
        // where no getter is read, as in `unread` and `circle`, where the property is only named, as in `named`, and
        // where the property of another object is read, as in `other`. A reference that is called where it stands
        // reads the property, as in `got`, `invoked`, `called` and `typedGot`, and one that is handed on does not, as
        // in `held`. A reference that names only the type reads the property of the object that it is called with,
        // as in `unbound` and `unboundCalled`, and not that of another object, as in `unboundOther`. An extension that
        // is named like the reference's own `get` is free to call the reference or not, as in `overload`.
        findings.map { it.entity.location.source.line } shouldBe
            listOf(14, 38, 44, 59, 65, 71, 83, 89, 95)
    }

    @Test
    fun `takes more standard functions and a contract of an inherited member as run at once`() {
        val code = """
            import androidx.compose.runtime.Composable
            import androidx.compose.runtime.getValue
            import androidx.compose.runtime.mutableStateOf
            import androidx.compose.runtime.remember
            import androidx.compose.runtime.setValue
            import kotlin.contracts.ExperimentalContracts
            import kotlin.contracts.InvocationKind
            import kotlin.contracts.contract

            open class Timer<T>(val unit: T) {
                @OptIn(ExperimentalContracts::class)
                fun <R> measured(block: () -> R): R {
                    contract { callsInPlace(block, InvocationKind.EXACTLY_ONCE) }
                    return block()
                }

                @OptIn(ExperimentalContracts::class)
                fun <R> applied(block: (T) -> R): R {
                    contract { callsInPlace(block, InvocationKind.EXACTLY_ONCE) }
                    return block(unit)
                }

                fun <R> kept(block: () -> R): () -> R = block

                fun <R> held(block: (T) -> R): (T) -> R = block
            }

            class Stopwatch : Timer<String>("ms")

            @Composable
            fun Screen(items: List<String>, name: String, watch: Stopwatch): Int {
                var query by remember { mutableStateOf("") }
                val first = remember(items) { items.asSequence().minWithOrNull { a, b -> a.indexOf(query) - b.indexOf(query) } }
                val last = remember(items) { items.asSequence().maxWith { a, b -> a.indexOf(query) - b.indexOf(query) } }
                val letter = remember(name) { name.maxWithOrNull { a, b -> query.indexOf(a) - query.indexOf(b) } }
                val timed = remember(watch) { watch.measured { query.length } }
                val shown = remember(watch) { watch.applied { it + query } }
                val pruned = remember(items) { items.toMutableList().apply { removeIf { it.contains(query) } } }
                val lazy = remember(items) { items.asSequence().sortedWith { a, b -> a.indexOf(query) - b.indexOf(query) } }
                val later = remember(watch) { watch.kept { query.length } }
                val held = remember(watch) { watch.held { it + query } }
                return first.orEmpty().length + last.length + (letter?.code ?: 0) + timed + shown.length + pruned.size +
                    lazy.count() + later() + held("s").length
            }
        """.trimIndent()
        val findings = NoMissingRememberKeys(Config.empty).lintWithContext(env, code, COMPOSE_RUNTIME_STUBS)
        findings.map { it.entity.location.source.line } shouldBe listOf(33, 34, 35, 36, 37, 38)
        findings.map { it.message.substringBefore(", which no key") }.distinct() shouldBe
            listOf("The remember calculation reads `query`")
    }

    @Test
    fun `handles superclass construction, getters, nesting, and backticks in local classes`() {
        val code = """
            import androidx.compose.runtime.Composable
            import androidx.compose.runtime.getValue
            import androidx.compose.runtime.mutableStateOf
            import androidx.compose.runtime.remember
            import androidx.compose.runtime.setValue

            @Composable
            fun Screen(id: Int): Int {
                var query by remember { mutableStateOf("") }
                val anonSub = remember(id) {
                    open class Shown {
                        val length = query.length
                    }
                    object : Shown() {}.length
                }
                val anonSubGetter = remember(id) {
                    open class Shown {
                        val text: String get() = query
                        val length = text.length
                    }
                    object : Shown() {}.length
                }
                val anonSubDeferred = remember(id) {
                    open class Shown {
                        val length = query.length
                    }
                    val make = { object : Shown() {}.length }
                    make
                }
                val genericSub = remember(id) {
                    open class Shown<T> {
                        val length = query.length
                    }
                    object : Shown<String>() {}.length
                }
                val namedSub = remember(id) {
                    open class Shown {
                        val length = query.length
                    }
                    class Sub : Shown()
                    Sub().length
                }
                val namedSubDeferred = remember(id) {
                    open class Shown {
                        val length = query.length
                    }
                    class Sub : Shown()
                    val make = { Sub().length }
                    make
                }
                val superCtor = remember(id) {
                    open class Shown {
                        val length = query.length
                    }
                    class Sub : Shown {
                        constructor() : super()
                    }
                    Sub().length
                }
                val implicitSuper = remember(id) {
                    open class Shown {
                        val length = query.length
                    }
                    class Sub : Shown {
                        constructor()
                    }
                    Sub().length
                }
                val classInGetter = remember(id) {
                    val shown = object {
                        val text: String
                            get() {
                                class Formatter {
                                    val value = query
                                }
                                return Formatter().value
                            }
                    }
                    shown.text.length
                }
                val madeInGetter = remember(id) {
                    class Shown {
                        val length = query.length
                    }
                    val holder = object {
                        val shown: Shown get() = Shown()
                    }
                    holder.shown.length
                }
                val chainedGetter = remember(id) {
                    val shown = object {
                        val text: String get() = query
                        val size: Int get() = text.length
                    }
                    shown.size
                }
                val madeWithDeferredGetter = remember(id) {
                    class Shown {
                        val text: String get() = query
                    }
                    val shown = Shown()
                    val read = { shown.text.length }
                    read
                }
                val deepChain = remember(id) {
                    class Leaf {
                        val length = query.length
                    }
                    class Mid {
                        val leaf = Leaf()
                    }
                    class Outer {
                        val mid = Mid()
                    }
                    Outer().mid.leaf.length
                }
                val selfRecursiveDeferred = remember(id) {
                    class Node(depth: Int) {
                        val length = query.length
                        val next: Node? = if (depth > 0) Node(depth - 1) else null
                    }
                    val make = { Node(1).length }
                    make
                }
                val initBlock = remember(id) {
                    class Shown {
                        val length: Int
                        init {
                            length = query.length
                        }
                    }
                    Shown().length
                }
                val initBlockDeferred = remember(id) {
                    class Shown {
                        val length: Int
                        init {
                            length = query.length
                        }
                    }
                    val make = { Shown().length }
                    make
                }
                val backticked = remember(id) {
                    class Shown {
                        val length = query.length
                    }
                    `Shown`().length
                }
                val innerClass = remember(id) {
                    open class Outer {
                        inner class Inner {
                            val length = query.length
                        }
                    }
                    fun makeOuter() = Outer()
                    makeOuter().Inner().length
                }
                val innerClassDeferred = remember(id) {
                    class Outer {
                        inner class Inner {
                            val length = query.length
                        }
                    }
                    val outer = Outer()
                    val make = { outer.Inner().length }
                    make
                }
                val shadowed = remember(id) {
                    val deferred = run {
                        class Shown {
                            val length = query.length
                        }
                        val make = { Shown().length }
                        make
                    }
                    val eager = run {
                        class Shown {
                            val length = 1
                        }
                        Shown().length
                    }
                    val result = { deferred() + eager }
                    result
                }
                query = "next"
                return anonSub + anonSubGetter + anonSubDeferred() + genericSub + namedSub + namedSubDeferred() +
                    superCtor + implicitSuper + classInGetter + madeInGetter + chainedGetter +
                    madeWithDeferredGetter() + deepChain + selfRecursiveDeferred() + initBlock + initBlockDeferred() +
                    backticked + innerClass + innerClassDeferred() + shadowed()
            }
        """.trimIndent()
        val findings = NoMissingRememberKeys(Config.empty).lintWithContext(env, code, COMPOSE_RUNTIME_STUBS)
        val reported = findings.map { finding ->
            val line = code.lines()[finding.entity.location.source.line - 1]
            line.trim().substringAfter("val ").substringBefore(" =")
        }
        reported shouldBe listOf(
            "anonSub",
            "anonSubGetter",
            "genericSub",
            "namedSub",
            "superCtor",
            "implicitSuper",
            "classInGetter",
            "madeInGetter",
            "chainedGetter",
            "deepChain",
            "initBlock",
            "backticked",
            "innerClass",
        )
        findings.map { it.message.substringBefore(", which no key") }.distinct() shouldBe
            listOf("The remember calculation reads `query`")
    }

    @Test
    fun `handles constructor references, secondary constructors, and constructor defaults`() {
        val code = """
            import androidx.compose.runtime.Composable
            import androidx.compose.runtime.getValue
            import androidx.compose.runtime.mutableStateOf
            import androidx.compose.runtime.remember
            import androidx.compose.runtime.setValue

            @Composable
            fun Screen(id: Int): Int {
                var query by remember { mutableStateOf("") }
                val refInMap = remember(id) {
                    class Shown(val n: Int) {
                        val length = query.length + n
                    }
                    listOf(1).map(::Shown).first().length
                }
                val refInRun = remember(id) {
                    class Shown {
                        val length = query.length
                    }
                    run(::Shown).length
                }
                val refCalledInPlace = remember(id) {
                    class Shown {
                        val length = query.length
                    }
                    (::Shown)().length
                }
                val refDeferred = remember(id) {
                    class Shown {
                        val length = query.length
                    }
                    val make = ::Shown
                    make
                }
                val refLazySeq = remember(id) {
                    class Shown(val n: Int) {
                        val length = query.length + n
                    }
                    listOf(1).asSequence().map(::Shown).toList().size
                }
                val defaultUsed = remember(id) {
                    class Shown(val length: Int = query.length)
                    Shown().length
                }
                val defaultSkipped = remember(id) {
                    class Shown(val length: Int = query.length)
                    Shown(1).length
                }
                val defaultViaSuper = remember(id) {
                    open class Shown(val length: Int = query.length)
                    object : Shown() {}.length
                }
                val defaultSkippedViaSuper = remember(id) {
                    open class Shown(val length: Int = query.length)
                    object : Shown(1) {}.length
                }
                val defaultViaImplicitSuper = remember(id) {
                    open class Shown(val length: Int = query.length)
                    class Sub : Shown {
                        constructor()
                    }
                    Sub().length
                }
                val defaultViaRefUsed = remember(id) {
                    class Shown(val length: Int = query.length)
                    run(::Shown).length
                }
                val defaultViaRefSkipped = remember(id) {
                    class Shown(val length: Int = query.length)
                    listOf(1).map(::Shown).first().length
                }
                val defaultGenericUsed = remember(id) {
                    class Shown<T>(val length: Int = query.length)
                    Shown<String>().length
                }
                val secondaryBody = remember(id) {
                    class Shown {
                        val length: Int
                        constructor() {
                            length = query.length
                        }
                    }
                    Shown().length
                }
                val secondaryBodyDeferred = remember(id) {
                    class Shown {
                        val length: Int
                        constructor() {
                            length = query.length
                        }
                    }
                    val make = { Shown().length }
                    make
                }
                val secondaryThisArg = remember(id) {
                    class Shown(val length: Int) {
                        constructor() : this(query.length)
                    }
                    Shown().length
                }
                val secondaryUnused = remember(id) {
                    class Shown(val length: Int) {
                        constructor() : this(query.length)
                    }
                    Shown(1).length
                }
                val secondaryChained = remember(id) {
                    open class Shown {
                        val length: Int
                        constructor() {
                            length = query.length
                        }
                        constructor(n: Int) {
                            length = n
                        }
                    }
                    class Sub : Shown {
                        constructor() : super()
                    }
                    Sub().length
                }
                val secondaryOtherSuper = remember(id) {
                    open class Shown {
                        val length: Int
                        constructor() {
                            length = query.length
                        }
                        constructor(n: Int) {
                            length = n
                        }
                    }
                    class Sub : Shown {
                        constructor() : super(1)
                    }
                    Sub().length
                }
                val unboundInnerRef = remember(id) {
                    class Outer {
                        inner class Inner(val length: Int = query.length)
                    }
                    listOf(Outer()).map(Outer::Inner).first().length
                }
                val boundInnerRef = remember(id) {
                    class Outer {
                        inner class Inner(val length: Int = query.length)
                    }
                    val outer = Outer()
                    run(outer::Inner).length
                }
                val implicitInnerRef = remember(id) {
                    class Outer {
                        inner class Inner(val length: Int = query.length)
                        val length = run(::Inner).length
                    }
                    Outer().length
                }
                query = "next"
                return refInMap + refInRun + refCalledInPlace + refDeferred().length + refLazySeq + defaultUsed +
                    defaultSkipped + defaultViaSuper + defaultSkippedViaSuper + defaultViaImplicitSuper +
                    defaultViaRefUsed + defaultViaRefSkipped + defaultGenericUsed + secondaryBody +
                    secondaryBodyDeferred() + secondaryThisArg + secondaryUnused + secondaryChained +
                    secondaryOtherSuper + unboundInnerRef + boundInnerRef + implicitInnerRef
            }
        """.trimIndent()
        val findings = NoMissingRememberKeys(Config.empty).lintWithContext(env, code, COMPOSE_RUNTIME_STUBS)
        val reported = findings.map { finding ->
            val line = code.lines()[finding.entity.location.source.line - 1]
            line.trim().substringAfter("val ").substringBefore(" =")
        }
        reported shouldBe listOf(
            "refInMap",
            "refInRun",
            "refCalledInPlace",
            "defaultUsed",
            "defaultViaSuper",
            "defaultViaImplicitSuper",
            "defaultViaRefUsed",
            "defaultGenericUsed",
            "secondaryBody",
            "secondaryThisArg",
            "secondaryChained",
            "unboundInnerRef",
            "boundInnerRef",
            "implicitInnerRef",
        )
        findings.map { it.message.substringBefore(", which no key") }.distinct() shouldBe
            listOf("The remember calculation reads `query`")
    }

    @Test
    fun `follows a constructor reference to where a local val, a branch, or invoke calls it`() {
        val code = """
            import androidx.compose.runtime.Composable
            import androidx.compose.runtime.getValue
            import androidx.compose.runtime.mutableStateOf
            import androidx.compose.runtime.remember
            import androidx.compose.runtime.setValue

            operator fun <T> (() -> T).invoke(times: Int): Int = times

            @Composable
            fun Screen(id: Int): Int {
                var query by remember { mutableStateOf("") }
                val heldCalled = remember(id) {
                    class Shown {
                        val length = query.length
                    }
                    val make = ::Shown
                    make().length
                }
                val heldInvoked = remember(id) {
                    class Shown {
                        val length = query.length
                    }
                    val make = (::Shown)
                    make.invoke().length
                }
                val heldPassed = remember(id) {
                    class Shown(val n: Int) {
                        val length = query.length + n
                    }
                    val make: (Int) -> Shown = ::Shown
                    val again = make
                    listOf(1).map(again).size
                }
                val heldDefault = remember(id) {
                    class Shown(val length: Int = query.length)
                    val make: () -> Shown = ::Shown
                    make().length
                }
                val heldDefaultPassed = remember(id) {
                    class Shown(val length: Int = query.length)
                    val make = ::Shown
                    make(1).length
                }
                val heldSecondary = remember(id) {
                    class Shown {
                        val length: Int
                        constructor() {
                            length = query.length
                        }
                    }
                    val make = ::Shown
                    make().length
                }
                val heldDeferred = remember(id) {
                    class Shown {
                        val length = query.length
                    }
                    val make = ::Shown
                    val later = { make().length }
                    later
                }
                val heldUnused = remember(id) {
                    class Shown {
                        val length = query.length
                    }
                    val make = ::Shown
                    make to id
                }
                val heldShadowed = remember(id) {
                    class Shown {
                        val length = query.length
                    }
                    val make = ::Shown
                    val size = run {
                        val make = { 1 }
                        make()
                    }
                    make to size
                }
                val ifBranch = remember(id) {
                    class Shown(val n: Int) {
                        val length = query.length + n
                    }
                    class Other(val n: Int)
                    listOf(1).map(if (id > 0) ::Other else ::Shown).size
                }
                val whenBranch = remember(id) {
                    class Shown(val n: Int) {
                        val length = query.length + n
                    }
                    val given: ((Int) -> Shown)? = null
                    listOf(1).map(
                        when {
                            id > 0 -> given ?: ::Shown
                            else -> { n -> error(n) }
                        },
                    ).size
                }
                val blockBranch = remember(id) {
                    class Shown(val length: Int = query.length)
                    val make: () -> Shown = if (id > 0) {
                        println(id)
                        ::Shown
                    } else {
                        { Shown(1) }
                    }
                    make().length
                }
                val lambdaBranch = remember(id) { listOf("a").filter(if (id > 0) { { it == query } } else { { true } }).size }
                val branchDeferred = remember(id) {
                    class Shown {
                        val length = query.length
                    }
                    val make = if (id > 0) ::Shown else null
                    make
                }
                val invoked = remember(id) {
                    class Shown {
                        val length = query.length
                    }
                    (::Shown).invoke().length
                }
                val lambdaInvoked = remember(id) { { query.length }.invoke() }
                val extensionInvoked = remember(id) {
                    class Shown {
                        val length = query.length
                    }
                    (::Shown).invoke(2)
                }
                val extensionCalled = remember(id) {
                    class Shown {
                        val length = query.length
                    }
                    (::Shown)(2)
                }
                val extensionHeld = remember(id) {
                    class Shown {
                        val length = query.length
                    }
                    val make = ::Shown
                    make(2)
                }
                val extensionLambda = remember(id) { { query.length }(2) }
                val extensionBranch = remember(id) { (if (id > 0) { { query.length } } else { { 0 } })(2) }
                val checked = remember(id) {
                    class Shown {
                        val length = query.length
                    }
                    val make = ::Shown
                    checkNotNull(make)
                }
                val checkedCalled = remember(id) {
                    class Shown {
                        val length = query.length
                    }
                    val make = ::Shown
                    with(make) { this().length }
                    checkNotNull(make)
                    make().length
                }
                val checkedLambda = remember(id) { requireNotNull({ query.length }) }
                val compared = remember(id) {
                    listOf("a").maxOfWith({ a, b -> a.indexOf(query) - b.indexOf(query) }, { it }).length
                }
                query = "next"
                return heldCalled + heldInvoked + heldPassed + heldDefault + heldDefaultPassed + heldSecondary +
                    heldDeferred() + heldUnused.second + heldShadowed.second + ifBranch + whenBranch + blockBranch +
                    lambdaBranch + (if (branchDeferred == null) 0 else 1) + invoked + lambdaInvoked + extensionInvoked +
                    extensionCalled + extensionHeld + extensionLambda + extensionBranch + checked.hashCode() +
                    checkedCalled + checkedLambda() + compared
            }
        """.trimIndent()
        val findings = NoMissingRememberKeys(Config.empty).lintWithContext(env, code, COMPOSE_RUNTIME_STUBS)
        // Holding a reference makes nothing. The class is made where the `val` that holds it is called or passed on,
        // so not in `heldUnused` or `branchDeferred`, only later in `heldDeferred`, and through another `val` of the
        // same name in `heldShadowed`. `heldDefaultPassed` passes the argument that the default stands in for, and the
        // extension that `extensionInvoked` and the four after it call never calls its receiver. An inline function
        // that takes a function as any value, as in `checked` and `checkedLambda`, hands it on, while one that takes
        // a comparator calls it, as in `compared`.
        findings.map { finding ->
            val line = code.lines()[finding.entity.location.source.line - 1]
            line.trim().substringAfter("val ").substringBefore(" =")
        } shouldBe listOf(
            "heldCalled",
            "heldInvoked",
            "heldPassed",
            "heldDefault",
            "heldSecondary",
            "ifBranch",
            "whenBranch",
            "blockBranch",
            "lambdaBranch",
            "invoked",
            "lambdaInvoked",
            "checkedCalled",
            "compared",
        )
        findings.map { it.message.substringBefore(", which no key") }.distinct() shouldBe
            listOf("The remember calculation reads `query`")
    }

    @Test
    fun `distinguishes direct and contracted calls from callbacks saved for later`() {
        val code = """
            import androidx.compose.runtime.getValue
            import androidx.compose.runtime.mutableStateOf
            import androidx.compose.runtime.remember
            import kotlin.contracts.ExperimentalContracts
            import kotlin.contracts.InvocationKind
            import kotlin.contracts.contract

            inline fun <T, F : () -> T> eager(block: F): T = block()
            inline fun <T, F : () -> T> forwards(block: F): T = eager(block)
            fun <F : (Int) -> String> withValue(block: F): String = block(1)
            inline fun <T> later(crossinline block: () -> T): () -> T = { block() }

            var queued: () -> Int = { 0 }
            fun save(block: () -> Int) { queued = block }
            fun eagerAndSaved(block: () -> Int, before: Unit = save(block)): Int = block()

            inline fun queue(crossinline block: () -> Int): Int {
                queued = { block() }
                return 0
            }

            @OptIn(ExperimentalContracts::class)
            inline fun <T, F : () -> T> contracted(block: F): T {
                contract { callsInPlace(block, InvocationKind.EXACTLY_ONCE) }
                return block()
            }

            fun screen(id: Int) {
                val query by remember { mutableStateOf("") }
                remember(id) { eager { query.length } } // reported
                remember(id) { withValue { query.repeat(it) } } // reported
                remember(id) { contracted { query.length } } // reported
                remember(id) { eagerAndSaved(block = { query.length }) } // reported
                remember(id) { forwards { query.length } }
                remember(id) { queue { query.length } }
                remember(id) { checkNotNull { query.length } }
                remember(id) { // reported
                    class Shown { val length = query.length }
                    eager(::Shown)
                }
                remember(id) {
                    class Shown { val length = query.length }
                    val make = ::Shown
                    later(make)
                }
            }
        """.trimIndent()
        val findings = NoMissingRememberKeys(Config.empty).lintWithContext(env, code, COMPOSE_RUNTIME_STUBS)
        findings.map { it.entity.location.source.line } shouldBe expectedReportedLines(code)
    }

    @Test
    fun `follows eager comparator consumers and standard search and replacement callbacks`() {
        val code = """
            import androidx.compose.runtime.getValue
            import androidx.compose.runtime.mutableStateOf
            import androidx.compose.runtime.remember

            fun screen(items: List<String>) {
                val query by remember { mutableStateOf("") }
                remember(items) { items.sortedWith(compareBy { it.indexOf(query) }) } // reported
                remember(items) { items.minWith(compareByDescending { it.indexOf(query) }) } // reported
                remember(items) { items.sortedWith(compareBy<String> { it.length }.thenBy { it.indexOf(query) }) } // reported
                remember(items) { items.sortedWith(compareBy<String> { it.indexOf(query) }.reversed()) } // reported
                remember(items) { items.sortedWith(compareBy<String>({ it.length }, { it.indexOf(query) })) } // reported
                remember(items) { items.toTypedArray().sortedArrayWith(compareBy { it.indexOf(query) }) } // reported
                remember(items) { items.asSequence().isSortedWith(compareBy { it.indexOf(query) }) } // reported
                remember(items) { compareBy<String> { it.indexOf(query) } }
                remember(items) { items.asSequence().sortedWith(compareBy { it.indexOf(query) }) }
                remember(items) { Regex("x").replace(items.joinToString()) { query } } // reported
                remember(items) { items.joinToString().replace(Regex("x")) { query } } // reported
                remember(items) { items.binarySearch { it.indexOf(query) } } // reported
                remember(items) { items.binarySearchBy(0) { it.indexOf(query) } } // reported
                remember(items) { items.toMutableList().removeIf { it.contains(query) } } // reported
            }
        """.trimIndent()
        val findings = NoMissingRememberKeys(Config.empty).lintWithContext(env, code, COMPOSE_RUNTIME_STUBS)
        findings.map { it.entity.location.source.line } shouldBe expectedReportedLines(code)
    }

    @Test
    fun `recognizes removeIf on compiled Java overrides without parameter metadata`(@TempDir dir: Path) {
        val jar = compileJavaFixture(
            env,
            dir,
            "RemoveList",
            """
            package fixture;
            public class RemoveList extends java.util.ArrayList<String> {
                @Override
                public boolean removeIf(java.util.function.Predicate<? super String> predicate) {
                    return super.removeIf(predicate);
                }
            }
            """.trimIndent(),
        )
        val code = """
            import androidx.compose.runtime.getValue
            import androidx.compose.runtime.mutableStateOf
            import androidx.compose.runtime.remember
            import fixture.RemoveList

            fun screen(items: RemoveList) {
                val query by remember { mutableStateOf("") }
                remember(items) { items.removeIf { it.contains(query) } } // reported
            }
        """.trimIndent()
        val settings = LanguageVersionSettingsImpl.DEFAULT
        val findings = KotlinAnalysisApiEngine().use { engine ->
            val file = engine.compile(
                code, listOf(COMPOSE_RUNTIME_STUBS.trimIndent()), env.javaSourceRoots,
                env.jvmClasspathRoots + listOf(jar), false, settings,
            )
            NoMissingRememberKeys(Config.empty).visitFile(file, settings)
        }
        findings.map { it.entity.location.source.line } shouldBe expectedReportedLines(code)
    }

    @Test
    fun `recognizes direct calls in more helper forms and only runs an abstract SAM operation`() {
        val code = """
            import androidx.compose.runtime.getValue
            import androidx.compose.runtime.mutableStateOf
            import androidx.compose.runtime.remember

            fun runBlock(block: () -> Unit) { block() }
            fun String.runExtension(block: String.() -> Int): Int = this.block()
            fun runStored(block: () -> Int): Int {
                val result = block()
                return result
            }
            open class Runner {
                open fun runOpen(block: () -> Int): Int = block()
            }
            fun interface Reader {
                fun read(): Int
                operator fun invoke(): () -> Int = { read() }
            }
            fun readNow(block: Reader): Int = block.read()
            fun readLater(block: Reader): () -> Int = block()
            fun interface Invoker { operator fun invoke(): Int }
            fun invokeNow(block: Invoker): Int = block()

            fun screen(id: Int, runner: Runner) {
                val query by remember { mutableStateOf("") }
                remember(id) { runBlock { println(query) } } // reported
                remember(id) { "x".runExtension { indexOf(query) } } // reported
                remember(id) { runStored { query.length } } // reported
                remember(id to runner) { runner.runOpen { query.length } } // reported
                remember(id) { readNow { query.length } } // reported
                remember(id) { readLater { query.length } }
                remember(id) { invokeNow { query.length } } // reported
            }
        """.trimIndent()
        val findings = NoMissingRememberKeys(Config.empty).lintWithContext(env, code, COMPOSE_RUNTIME_STUBS)
        findings.map { it.entity.location.source.line } shouldBe expectedReportedLines(code)
    }

    @Test
    fun `takes a constructor default after a vararg as omitted unless a reference passes the vararg as an array`() {
        val code = """
            import androidx.compose.runtime.Composable
            import androidx.compose.runtime.getValue
            import androidx.compose.runtime.mutableStateOf
            import androidx.compose.runtime.remember
            import androidx.compose.runtime.setValue

            @Composable
            fun Screen(id: Int): Int {
                var query by remember { mutableStateOf("") }
                val spread = remember(id) {
                    class Shown(vararg val xs: Int, val length: Int = query.length)
                    listOf(1).mapIndexed(::Shown).size
                }
                val none = remember(id) {
                    class Shown(vararg val xs: Int, val length: Int = query.length)
                    run(::Shown).length
                }
                val array = remember(id) {
                    class Shown(vararg val xs: Int, val length: Int = query.length)
                    listOf(intArrayOf(1)).map(::Shown).size
                }
                val arrayAndLength = remember(id) {
                    class Shown(vararg val xs: Int, val length: Int = query.length)
                    val make: (IntArray, Int) -> Shown = ::Shown
                    make(intArrayOf(1), 2).length
                }
                val unadapted = remember(id) {
                    class Shown(vararg val names: String, val length: Int = query.length)
                    val make = ::Shown
                    make(arrayOf("a"), 2).length
                }
                val unsigned = remember(id) {
                    @OptIn(ExperimentalUnsignedTypes::class)
                    class Shown(vararg val sizes: UInt, val length: Int = query.length)
                    val make = ::Shown
                    make(uintArrayOf(1u), 2).length
                }
                val otherType = remember(id) {
                    class Shown(vararg val names: String, val length: Int = query.length)
                    val make: (String, Int) -> Shown = ::Shown
                    make("a", 2).length
                }
                val narrowed = remember(id) {
                    class Shown(vararg val names: CharSequence, val tail: CharSequence = query)
                    val make: (String, StringBuilder) -> Shown = ::Shown
                    make("a", StringBuilder("b")).tail.length
                }
                val narrowedDirect = remember(id) {
                    class Shown(vararg val names: CharSequence, val tail: CharSequence = query)
                    listOf("a").zip(listOf(StringBuilder("b")), ::Shown).single().tail.length
                }
                val passedToInner = remember(id) {
                    class Outer { inner class Inner(val length: Int = query.length) }
                    val positional: (Outer, Int) -> Outer.Inner = Outer::Inner
                    val extension: Outer.(Int) -> Outer.Inner = Outer::Inner
                    val owner = Outer()
                    positional(owner, 1).length + extension(owner, 2).length
                }
                val skipped = remember(id) {
                    class Shown(vararg val xs: Int, val length: Int = query.length, val name: String = "")
                    val make: (Int, Int, String) -> Shown = ::Shown
                    make(1, 2, "a").length
                }
                val named = remember(id) {
                    class Shown(vararg val xs: Int, val length: Int = 0, val name: String = query)
                    val make: (Int, Int, String) -> Shown = ::Shown
                    make(1, 2, "a").length
                }
                val arrays = remember(id) {
                    class Shown(vararg val names: String, val more: Array<out String> = arrayOf(query))
                    val make = ::Shown
                    make(arrayOf("a"), arrayOf("b")).more.size
                }
                val before = remember(id) {
                    class Shown(val length: Int = query.length, vararg val xs: Int)
                    listOf(1).mapIndexed(::Shown).size
                }
                query = "next"
                return spread + none + array + arrayAndLength + unadapted + unsigned + otherType + skipped +
                    named + arrays + before + narrowed + narrowedDirect + passedToInner
            }
        """.trimIndent()
        val findings = NoMissingRememberKeys(Config.empty).lintWithContext(env, code, COMPOSE_RUNTIME_STUBS)
        // Both arguments in `spread` go to the `vararg`, and the one in `array` is the `vararg`. In `arrayAndLength`,
        // `unadapted`, `unsigned`, `otherType` and `arrays` the second argument has a type of its own or follows an
        // array, so it is not one for the `vararg`. In `skipped` the second one is, and only the name follows, which
        // is the default that reads `query` in `named`. In `before` the length comes first.
        findings.map { finding ->
            val line = code.lines()[finding.entity.location.source.line - 1]
            line.trim().substringAfter("val ").substringBefore(" =")
        } shouldBe listOf("spread", "none", "array", "skipped")
        findings.map { it.message.substringBefore(", which no key") }.distinct() shouldBe
            listOf("The remember calculation reads `query`")
    }

    @Test
    fun `follows a branching chain of constructor aliases once per holder`() {
        val aliases = (1..20).joinToString("\n") { index ->
            val previous = "factory${index - 1}"
            "    val factory$index = if (flag) $previous else $previous"
        }
        val code = """
            import androidx.compose.runtime.getValue
            import androidx.compose.runtime.mutableStateOf
            import androidx.compose.runtime.remember

            fun screen(flag: Boolean) {
                val query by remember { mutableStateOf("") }
                remember(flag) {
                    class Shown { val length = query.length }
                    val factory0 = ::Shown
            $aliases
                    factory20
                }
                remember(flag) { // reported
                    class Shown { val length = query.length }
                    val factory0 = ::Shown
            $aliases
                    factory20()
                }
            }
        """.trimIndent()
        val findings = NoMissingRememberKeys(Config.empty).lintWithContext(env, code, COMPOSE_RUNTIME_STUBS)
        findings.map { it.entity.location.source.line } shouldBe expectedReportedLines(code)
    }
}
