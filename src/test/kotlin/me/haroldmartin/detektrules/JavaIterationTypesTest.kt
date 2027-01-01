package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.api.Finding
import dev.detekt.api.Rule
import dev.detekt.test.TestConfig
import dev.detekt.test.junit.KotlinCoreEnvironmentTest
import dev.detekt.test.utils.KotlinAnalysisApiEngine
import dev.detekt.test.utils.KotlinEnvironmentContainer
import io.kotest.matchers.shouldBe
import org.jetbrains.kotlin.config.LanguageVersionSettingsImpl
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

// Kotlin reads Java's `Iterable` and `Iterator` as `MutableIterable` and `MutableIterator` supertypes. Compiled fixtures
// stand in for `java.nio.file.Path`, `java.util.ServiceLoader`, and `java.util.Scanner`, whose resolution depends on the
// JDK running the test.
@KotlinCoreEnvironmentTest
internal class JavaIterationTypesTest(private val env: KotlinEnvironmentContainer) {
    private lateinit var fixtureJar: Path

    @BeforeAll
    fun compileFixtures(@TempDir directory: Path) {
        fixtureJar = compileJavaFixture(
            env = env,
            directory = directory,
            className = "JavaIteration",
            source = """
                package fixture;
                import java.util.AbstractList;
                import java.util.ArrayList;
                import java.util.Iterator;
                public final class JavaIteration {
                    public static class Segments implements Iterable<Segments> {
                        public Iterator<Segments> iterator() { throw new UnsupportedOperationException(); }
                    }
                    public interface Undeclared extends Iterable<String> {}
                    public static final class Tokens implements Iterator<String> {
                        public boolean hasNext() { return false; }
                        public String next() { throw new UnsupportedOperationException(); }
                    }
                    public static final class Bag extends AbstractList<String> {
                        public String get(int index) { throw new UnsupportedOperationException(); }
                        public int size() { return 0; }
                    }
                    public static final class BagHolder implements Iterable<ArrayList<String>> {
                        public Iterator<ArrayList<String>> iterator() { throw new UnsupportedOperationException(); }
                    }
                    public static final class IterBox<T extends Iterable<String>> {
                        public T value;
                    }
                }
            """.trimIndent(),
        )
    }

    @Test
    fun `AvoidMutableCollections accepts Java classes that are only iterable`() {
        val code = """
            val segments = JavaIteration.Segments()
            val tokens = JavaIteration.Tokens()
            val list = listOf(JavaIteration.Segments())
            class Route : JavaIteration.Segments()
            fun route(value: Route): JavaIteration.Segments = value
            fun <T : JavaIteration.Segments> bounded(value: T): List<T> = listOf(value)
            fun nullable(value: JavaIteration.Segments?) = value?.also { it.hashCode() }
            val iterBox: JavaIteration.IterBox<*>? = null

            val bag = JavaIteration.Bag()
            fun removable(value: Removable) = value.hashCode()
            class SubRemovable : Removable()
            fun subRemovable(value: SubRemovable) = value.hashCode()
            class MutableRoute : JavaIteration.Segments(), MutableIterable<JavaIteration.Segments>
            fun mutableRoute(value: MutableRoute) = value.hashCode()
            fun inherited(value: JavaIteration.Bag?): List<JavaIteration.Bag> = listOfNotNull(value)
        """
        lint(AvoidMutableCollections(Config.empty), code).map { it.entity.ktElement.text } shouldBe listOf(
            "MutableIterable<Int>",
            "MutableIterator<Int>",
            "JavaIteration.Bag()",
            "Removable",
            "Removable",
            "SubRemovable",
            "MutableIterable<JavaIteration.Segments>",
            "MutableRoute",
            "JavaIteration.Bag?",
            "JavaIteration.Bag",
        )
    }

    // Java's `Iterable.iterator()` resolves to a `MutableIterator`, which can only change what it iterates over.
    @Test
    fun `AvoidMutableCollections accepts iterators of types that are not mutable`() {
        val code = """
            val names = JavaIteration.Segments().iterator()
            val hash = JavaIteration.Segments().iterator().asSequence().count()
            val also = JavaIteration.Segments().iterator().also { it.hasNext() }.hasNext()
            val alias = names.also { it.hasNext() }.hasNext()
            fun safe(value: JavaIteration.Segments?) = value?.iterator()
            fun scoped(value: JavaIteration.Segments) = with(value) { iterator() }.hasNext()
            fun loop(value: JavaIteration.Segments) { for (segment in value) segment.hashCode() }
            class Route : JavaIteration.Segments()
            val inherited = Route().iterator()
            fun undeclared(value: JavaIteration.Undeclared) = value.iterator()

            fun bag(): JavaIteration.Bag = JavaIteration.Bag()
            val bagNames = bag().iterator()
            fun removableNames(value: Removable) = value.iterator()
            class Overriding : JavaIteration.Segments() {
                override fun iterator(): MutableIterator<JavaIteration.Segments> = error("unused")
            }
            val overridden = Overriding().iterator()
            val written: MutableIterator<JavaIteration.Segments> = JavaIteration.Segments().iterator()
        """
        lint(AvoidMutableCollections(Config.empty), code).map { it.entity.ktElement.text } shouldBe listOf(
            "MutableIterable<Int>",
            "MutableIterator<Int>",
            "JavaIteration.Bag",
            "bag().iterator()",
            "Removable",
            "value.iterator()",
            "MutableIterator<JavaIteration.Segments>",
            "Overriding().iterator()",
            "MutableIterator<JavaIteration.Segments>",
        )
    }

    @Test
    fun `AvoidMutableCollections follows forwarding, aliases, branches, lazy, and vars for read-only iterators`() {
        val code = """
            fun accepted(a: JavaIteration.Segments, b: JavaIteration.Segments, cond: Boolean) {
                val direct = a.iterator()
                val copy = direct
                val viaAlso = a.iterator().also { it.hasNext() }
                val viaRun = run { a.iterator() }
                val viaLet = a.iterator().let { it }
                val viaTakeIf = a.iterator().takeIf { it.hasNext() }
                val viaIf = if (cond) a.iterator() else b.iterator()
                val viaElvis = (if (cond) a else null)?.iterator() ?: b.iterator()
                val viaThrow = if (cond) a.iterator() else error("none")
                val viaWith = with(a) { iterator() }
                val viaLabel = label@ a.iterator()
                var mutableVar = a.iterator()
                mutableVar.also { it.hasNext() }.hasNext()
            }
            val lazyIter by lazy { JavaIteration.Segments().iterator() }
            fun exprAlso(a: JavaIteration.Segments) = a.iterator().also { it.hasNext() }
            val holderIter = JavaIteration.BagHolder().iterator()

            fun bag(): JavaIteration.Bag = JavaIteration.Bag()
            fun rejected(a: JavaIteration.Segments, cond: Boolean) {
                val mixed = if (cond) a.iterator() else bag().iterator()
                val explicit: MutableIterator<JavaIteration.Segments> = a.iterator()
                val aliasExplicit = explicit
                val typedLet = a.iterator().let { it: MutableIterator<JavaIteration.Segments> -> it }
            }
            class Overriding : JavaIteration.Segments() {
                override fun iterator(): MutableIterator<JavaIteration.Segments> = error("unused")
            }
            val overriddenAlso = Overriding().iterator().also { it.hasNext() }
        """
        val findings = lint(AvoidMutableCollections(Config.empty), code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "MutableIterable<Int>",
            "MutableIterator<Int>",
            "val holderIter = JavaIteration.BagHolder().iterator()",
            "JavaIteration.Bag",
            "if (cond) a.iterator() else bag().iterator()",
            "MutableIterator<JavaIteration.Segments>",
            "explicit",
            "a.iterator().let { it: MutableIterator<JavaIteration.Segments> -> it }",
            "MutableIterator<JavaIteration.Segments>",
            "MutableIterator<JavaIteration.Segments>",
            "Overriding().iterator().also { it.hasNext() }",
        )
        findings[2].message shouldBe "holderIter exposes mutable collections at argument 1 (ArrayList<String!>!)"
    }

    @Test
    fun `AvoidMutableCollections respects read-only iterators with both allowances`() {
        val code = """
            private val privateSegmentsIter = JavaIteration.Segments().iterator()
            val publicFromPrivateSegments = privateSegmentsIter.also { it.hasNext() }.hasNext()

            private val privateBagIter = JavaIteration.Bag().iterator()
            val publicFromPrivateBag = privateBagIter.also { it.hasNext() }.hasNext()

            fun exposedSegments() = JavaIteration.Segments()
            fun exposedBag() = JavaIteration.Bag()
        """
        val config = TestConfig("allowPrivate" to true, "allowLocal" to true)
        lint(AvoidMutableCollections(config), code).map { it.entity.ktElement.text } shouldBe listOf(
            "MutableIterable<Int>",
            "MutableIterator<Int>",
            "also { it.hasNext() }",
            "JavaIteration.Bag()",
        )
    }

    // With local use allowed, the first visible use is the only place left to report what a private `var` holds.
    @Test
    fun `AvoidMutableCollections reports a var that a mutable iterator can replace`() {
        val code = """
            private fun mutable() = mutableListOf(JavaIteration.Segments()).iterator()

            private var steady = JavaIteration.Segments().iterator()
            private fun restart() { steady = JavaIteration.Segments().iterator() }
            val steadyCheck = steady.also { println("steady") }.hasNext()

            private var swapped = JavaIteration.Segments().iterator()
            private fun swap() { swapped = mutable() }
            val swappedCheck = swapped.also { println("swapped") }.hasNext()

            private var forwarded = JavaIteration.Segments().iterator()
                get() = field
            private fun rewind() { forwarded = JavaIteration.Segments().iterator() }
            val forwardedCheck = forwarded.also { println("forwarded") }.hasNext()

            private var replaced = JavaIteration.Segments().iterator()
                get() = field
            private fun replace() { replaced = mutable() }
            val replacedCheck = replaced.also { println("replaced") }.hasNext()

            private var unread = JavaIteration.Segments().iterator()
                get() = if (field.hasNext()) JavaIteration.Segments().iterator() else error("none")
            private fun store() { unread = mutable() }
            val unreadCheck = unread.also { println("unread") }.hasNext()

            private var looped = JavaIteration.Segments().iterator()
                get() {
                    field = field.also { println("again") }
                    return field
                }
            val loopedCheck = looped.also { println("looped") }.hasNext()

            private operator fun <T> T.inc() = this
            private operator fun <T> T.plus(count: Int) = this
            private var stepped = JavaIteration.Segments().iterator()
            private fun step() { stepped++ }
            val steppedCheck = stepped.also { println("stepped") }.hasNext()
            private var added = JavaIteration.Segments().iterator()
            private fun add() { added += 1 }
            val addedCheck = added.also { println("added") }.hasNext()

            class Holder {
                private var member = JavaIteration.Segments().iterator()
                fun reset(other: Holder) { other.member = mutable() }
                val memberCheck = member.also { println("member") }.hasNext()

                var guarded = JavaIteration.Segments().iterator()
                    private set
                val guardedCheck = guarded.also { println("guarded") }.hasNext()

                var visible = JavaIteration.Segments().iterator()
                val visibleCheck = visible.also { println("visible") }.hasNext()

                private var referenced = JavaIteration.Segments().iterator()
                private fun expose() = ::referenced
                val referencedCheck = referenced.also { println("referenced") }.hasNext()

                private var stored = JavaIteration.Segments().iterator()
                    set(value) { field = if (value.hasNext()) value else mutable() }
                val storedCheck = stored.also { println("stored") }.hasNext()
            }
        """
        val config = TestConfig("allowPrivate" to true, "allowLocal" to true)
        lint(AvoidMutableCollections(config), code).map { it.entity.ktElement.text } shouldBe listOf(
            "MutableIterable<Int>",
            "MutableIterator<Int>",
            "also { println(\"swapped\") }",
            "also { println(\"replaced\") }",
            "also { println(\"stepped\") }",
            "also { println(\"added\") }",
            "also { println(\"member\") }",
            "also { println(\"visible\") }",
            "also { println(\"referenced\") }",
            "also { println(\"stored\") }",
        )
    }

    @Test
    fun `AvoidMutableCollections reports a getter or override that can supply a mutable iterator`() {
        val code = """
            private fun mutable() = mutableListOf(JavaIteration.Segments()).iterator()

            open class Holder {
                val steady = JavaIteration.Segments().iterator()
                    get() = field.also { it.hasNext() }
                val steadyCheck = steady.also { println("steady") }.hasNext()

                val swapped = JavaIteration.Segments().iterator()
                    get() = if (field.hasNext()) field else mutable()
                val swappedCheck = swapped.also { println("swapped") }.hasNext()

                open val overridable = JavaIteration.Segments().iterator()
                val overridableCheck = overridable.also { println("overridable") }.hasNext()
            }
        """
        val config = TestConfig("allowPrivate" to true, "allowLocal" to true)
        lint(AvoidMutableCollections(config), code).map { it.entity.ktElement.text } shouldBe listOf(
            "MutableIterable<Int>",
            "MutableIterator<Int>",
            "also { println(\"swapped\") }",
            "also { println(\"overridable\") }",
        )
    }

    @Test
    fun `AvoidMutableCollections checks what is assigned to local vars and backing fields`() {
        val code = """
            fun local(a: JavaIteration.Segments) {
                var steady = a.iterator()
                steady = a.iterator()
                steady.also { println("steady") }.hasNext()
                var swapped = a.iterator()
                (swapped) = mutableListOf(a).iterator()
                swapped.also { println("swapped") }.hasNext()
            }
            class Fields(a: JavaIteration.Segments) {
                private var steady = JavaIteration.Segments().iterator()
                    get() = field.also { println("steady field") }
                private var swapped = JavaIteration.Segments().iterator()
                    get() = field.also { println("swapped field") }
                init { this.swapped = setOf(a).toMutableSet().iterator() }
            }
        """
        lint(AvoidMutableCollections(Config.empty), code).map { it.entity.ktElement.text } shouldBe listOf(
            "MutableIterable<Int>",
            "MutableIterator<Int>",
            "mutableListOf(a)",
            "also { println(\"swapped\") }",
            "also { println(\"swapped field\") }",
            "toMutableSet()",
        )
    }

    @Test
    fun `AvoidMutableCollections accepts uses of read-only iterators declared in another file`() {
        val declarations = """
            package declarations
            import fixture.JavaIteration

            private fun mutable() = mutableListOf(JavaIteration.Segments()).iterator()

            val steady = JavaIteration.Segments().iterator()
            val lazyIter by lazy { JavaIteration.Segments().iterator() }
            private val chainedBase = JavaIteration.Segments().iterator()
            val chained = chainedBase
            var restarted = JavaIteration.Segments().iterator()
                private set
            var forwarded = JavaIteration.Segments().iterator()
                get() = field
                private set
            var blockGetter = JavaIteration.Segments().iterator()
                get() { return field }
                private set
            var unread = JavaIteration.Segments().iterator()
                get() = if (field.hasNext()) JavaIteration.Segments().iterator() else error("none")
            var unreadCustomSetter = JavaIteration.Segments().iterator()
                get() = if (field.hasNext()) JavaIteration.Segments().iterator() else error("none")
                private set(value) { field = mutable() }
            fun restart() {
                restarted = JavaIteration.Segments().iterator()
                forwarded = JavaIteration.Segments().iterator()
                blockGetter = JavaIteration.Segments().iterator()
            }

            var assignable = JavaIteration.Segments().iterator()
            var swapped = JavaIteration.Segments().iterator()
                private set
            var replaced = JavaIteration.Segments().iterator()
                get() = field
                private set
            fun replace() {
                swapped = mutable()
                replaced = mutable()
                unread = mutable()
            }

            open class Base {
                open val overridable = JavaIteration.Segments().iterator()
            }

            class Holder {
                var iter = JavaIteration.Segments().iterator()
                    get() = field
                    private set
                var customSetter = JavaIteration.Segments().iterator()
                    get() = field
                    private set(value) { field = value }
                var referenced = JavaIteration.Segments().iterator()
                    get() = field
                    private set
                fun expose() = Holder::referenced
            }
        """
        val code = """
            val steadyCheck = declarations.steady.also { println("steady") }.hasNext()
            val lazyCheck = declarations.lazyIter.also { println("lazy") }.hasNext()
            val chainedCheck = declarations.chained.also { println("chained") }.hasNext()
            val restartedCheck = declarations.restarted.also { println("restarted") }.hasNext()
            val forwardedCheck = declarations.forwarded.also { println("forwarded") }.hasNext()
            val blockCheck = declarations.blockGetter.also { println("block") }.hasNext()
            val unreadCheck = declarations.unread.also { println("unread") }.hasNext()
            val unreadSetterCheck = declarations.unreadCustomSetter.also { println("unreadSetter") }.hasNext()
            val assignableCheck = declarations.assignable.also { println("assignable") }.hasNext()
            val swappedCheck = declarations.swapped.also { println("swapped") }.hasNext()
            val replacedCheck = declarations.replaced.also { println("replaced") }.hasNext()
            val base = declarations.Base()
            val overridableCheck = base.overridable.also { println("overridable") }.hasNext()
            val holder = declarations.Holder()
            val memberCheck = holder.iter.also { println("member") }.hasNext()
            val customSetterCheck = holder.customSetter.also { println("customSetter") }.hasNext()
            val referencedCheck = holder.referenced.also { println("referenced") }.hasNext()
            private val alias = declarations.steady
            val aliasCheck = alias.also { println("alias") }.hasNext()
            private var aliasVar = declarations.steady
            val aliasVarCheck = aliasVar.also { println("aliasVar") }.hasNext()
            val exposed = declarations.steady
            fun exposedFun() = declarations.steady
        """
        // The helper prepends a 4-line header (`import` + `open class Removable`).
        val headerLines = 4
        val replaceable = listOf(
            2 to "MutableIterable<Int>",
            3 to "MutableIterator<Int>",
            (headerLines + 9) to "also { println(\"assignable\") }",
            (headerLines + 10) to "also { println(\"swapped\") }",
            (headerLines + 11) to "also { println(\"replaced\") }",
            (headerLines + 13) to "also { println(\"overridable\") }",
            (headerLines + 16) to "also { println(\"customSetter\") }",
            (headerLines + 17) to "also { println(\"referenced\") }",
        )
        // Checked declarations inferred from another file report at their own initializer/body.
        lint(AvoidMutableCollections(Config.empty), code, declarations)
            .map { it.entity.location.source.line to it.entity.ktElement.text } shouldBe replaceable + listOf(
            (headerLines + 18) to "declarations.steady",
            (headerLines + 20) to "declarations.steady",
            (headerLines + 22) to "declarations.steady",
            (headerLines + 23) to "declarations.steady",
        )
        val allowPrivate = TestConfig("allowPrivate" to true, "allowLocal" to true)
        lint(AvoidMutableCollections(allowPrivate), code, declarations)
            .map { it.entity.location.source.line to it.entity.ktElement.text } shouldBe replaceable + listOf(
            (headerLines + 21) to "also { println(\"aliasVar\") }",
            (headerLines + 22) to "declarations.steady",
            (headerLines + 23) to "declarations.steady",
        )
    }

    @Test
    fun `AvoidMutableCollections keeps read-only iterator coverage independent of unrelated suppressions`() {
        val declarations = """
            package declarations
            import fixture.JavaIteration

            val unreadVal = @Suppress("AvoidMutableCollections") mutableListOf(JavaIteration.Segments()).iterator()
                get() = JavaIteration.Segments().iterator()
            var unreadVar = @Suppress("AvoidMutableCollections") mutableListOf(JavaIteration.Segments()).iterator()
                get() = JavaIteration.Segments().iterator()
                private set
        """
        val code = """
            private var unreadVar = @Suppress("AvoidMutableCollections") mutableListOf(JavaIteration.Segments()).iterator()
                get() = if (field.also { println("unread field") }.hasNext()) JavaIteration.Segments().iterator() else error("none")
            val unreadVarCheck = unreadVar.also { println("unreadVar") }.hasNext()

            private var redundant = @Suppress("AvoidMutableCollections") JavaIteration.Segments().iterator()
                get() = field
            val redundantCheck = redundant.also { println("redundant") }.hasNext()

            private val holder = @Suppress("AvoidMutableCollections") object {
                var iter = JavaIteration.Segments().iterator()
                    get() = field.also { println("holder field") }
                    private set
                var typed: MutableIterator<JavaIteration.Segments> = JavaIteration.Segments().iterator()
                    get() = field.also { println("typed field") }
                    private set
            }
            val holderCheck = holder.iter.also { println("holder") }.hasNext()
            val typedCheck = holder.typed.also { println("typed") }.hasNext()

            val crossUnreadValCheck = declarations.unreadVal.also { println("crossUnreadVal") }.hasNext()
            val crossUnreadVarCheck = declarations.unreadVar.also { println("crossUnreadVar") }.hasNext()
        """
        val shared = listOf(
            "MutableIterable<Int>",
            "MutableIterator<Int>",
        )
        // `visitFile` returns findings before detekt's `@Suppress` filter, so the suppressed initializer and type appear
        // in default mode while the unsuppressed `also` sites show which bindings are covered.
        lint(AvoidMutableCollections(Config.empty), code, declarations).map { it.entity.ktElement.text } shouldBe shared + listOf(
            "mutableListOf(JavaIteration.Segments()).iterator()",
            "also { println(\"unread field\") }",
            "MutableIterator<JavaIteration.Segments>",
            "also { println(\"typed field\") }",
            "also { println(\"typed\") }",
        )
        val allowPrivate = TestConfig("allowPrivate" to true, "allowLocal" to true)
        lint(AvoidMutableCollections(allowPrivate), code, declarations).map { it.entity.ktElement.text } shouldBe shared + listOf(
            "also { println(\"typed\") }",
        )
    }

    @Test
    fun `AvoidMutableCollections checks custom-getter vars in default mode and handles repeated field writes`() {
        val updates = (1..50).joinToString("\n") { index ->
            "private fun step$index() { many = many.also { println($index) } }"
        }
        val fieldLoops = (1..50).joinToString("\n") { index ->
            "if (flag == $index) field = field.also { println($index) }"
        }
        val reads = (1..20).joinToString("\n") { index ->
            "val read$index = loopedMany.also { println($index) }.hasNext()"
        }
        val code = """
            private fun mutable() = mutableListOf(JavaIteration.Segments()).iterator()

            private var forwarded = JavaIteration.Segments().iterator()
                get() = field
            private fun rewind() { forwarded = JavaIteration.Segments().iterator() }
            val forwardedCheck = forwarded.also { println("forwarded") }.hasNext()

            private var blockForwarded = JavaIteration.Segments().iterator()
                get() { return field }
            private fun rewindBlock() { blockForwarded = JavaIteration.Segments().iterator() }
            val blockCheck = blockForwarded.also { println("block") }.hasNext()

            private var replaced = JavaIteration.Segments().iterator()
                get() = field
            private fun replace() { replaced = mutable() }
            val replacedCheck = replaced.also { println("replaced") }.hasNext()

            private var mutatedInGetter = JavaIteration.Segments().iterator()
                get() {
                    field = mutable()
                    return field
                }
            val mutatedInGetterCheck = mutatedInGetter.also { println("mutatedInGetter") }.hasNext()

            private var unread = JavaIteration.Segments().iterator()
                get() = if (field.also { println("unread field") }.hasNext()) JavaIteration.Segments().iterator() else error("none")
                set(value) { field = mutable() }
            val unreadCheck = unread.also { println("unread") }.hasNext()

            private var looped = JavaIteration.Segments().iterator()
                get() {
                    field = field.also { println("again") }
                    return field
                }
            val loopedCheck = looped.also { println("looped") }.hasNext()

            private var flag = 0
            private var loopedMany = JavaIteration.Segments().iterator()
                get() {
                    $fieldLoops
                    return field
                }
            $reads

            private var many = JavaIteration.Segments().iterator()
            $updates
            val manyCheck = many.also { println("many") }.hasNext()
        """
        lint(AvoidMutableCollections(Config.empty), code).map { it.entity.ktElement.text } shouldBe listOf(
            "MutableIterable<Int>",
            "MutableIterator<Int>",
            "mutableListOf(JavaIteration.Segments()).iterator()",
            "mutable()",
            "also { println(\"replaced\") }",
            "mutable()",
            "also { println(\"mutatedInGetter\") }",
            "also { println(\"unread field\") }",
            "mutable()",
        ) + (1..50).map { "also { println($it) }" } + listOf("also { println(\"many\") }")
    }

    // A type written on the getter is the backing field's only where the getter returns `field`.
    @Test
    fun `AvoidMutableCollections ignores a getter type that does not cover the backing field`() {
        val code = """
            private fun mutable() = mutableListOf(JavaIteration.Segments()).iterator()
            private var flag = false
            private val reported: MutableIterator<JavaIteration.Segments> = mutable()

            private var steady = run<MutableIterator<JavaIteration.Segments>> { JavaIteration.Segments().iterator() }
                get(): MutableIterator<JavaIteration.Segments> {
                    val steadyAlias = field
                    steadyAlias.hasNext()
                    field.also { println("steady field") }.hasNext()
                    return JavaIteration.Segments().iterator()
                }

            private var looped = run<MutableIterator<JavaIteration.Segments>> { JavaIteration.Segments().iterator() }
                get(): MutableIterator<JavaIteration.Segments> {
                    field = field.also { println("looped field") }
                    return JavaIteration.Segments().iterator()
                }

            private var mixed = run<MutableIterator<JavaIteration.Segments>> { JavaIteration.Segments().iterator() }
                get(): MutableIterator<JavaIteration.Segments> {
                    (if (flag) field else reported).also { println("mixed field") }.hasNext()
                    return JavaIteration.Segments().iterator()
                }

            private var swapped = run<MutableIterator<JavaIteration.Segments>> { JavaIteration.Segments().iterator() }
                get(): MutableIterator<JavaIteration.Segments> {
                    field.also { println("swapped field") }.hasNext()
                    return JavaIteration.Segments().iterator()
                }
            private fun swap() { swapped = mutable() }

            private var returned = run<MutableIterator<JavaIteration.Segments>> { JavaIteration.Segments().iterator() }
                get(): MutableIterator<JavaIteration.Segments> {
                    field.also { println("returned field") }.hasNext()
                    return field
                }
            private fun mutateReturned() { returned = mutable() }

            private var returnedReadOnly = run<MutableIterator<JavaIteration.Segments>> { JavaIteration.Segments().iterator() }
                get(): MutableIterator<JavaIteration.Segments> {
                    val returnedAlias = field
                    returnedAlias.hasNext()
                    return field
                }

            private fun <T> replace(acc: T, item: T): T = item
            private var foldedReadOnly = run<MutableIterator<JavaIteration.Segments>> { JavaIteration.Segments().iterator() }
                get(): MutableIterator<JavaIteration.Segments> {
                    val foldedAlias = field
                    foldedAlias.hasNext()
                    return setOf(JavaIteration.Segments().iterator()).fold(field, ::replace)
                }
        """
        val iterType = "MutableIterator<JavaIteration.Segments>"
        // Include the four header lines added by lint.
        lint(AvoidMutableCollections(Config.empty), code)
            .map { it.entity.location.source.line to it.entity.ktElement.text } shouldBe listOf(
            2 to "MutableIterable<Int>",
            3 to "MutableIterator<Int>",
            5 to "mutableListOf(JavaIteration.Segments()).iterator()",
            7 to iterType,
            9 to iterType,
            10 to iterType,
            17 to iterType,
            18 to iterType,
            23 to iterType,
            24 to iterType,
            29 to iterType,
            30 to iterType,
            31 to "also { println(\"swapped field\") }",
            34 to "mutable()",
            36 to iterType,
            37 to iterType,
            41 to "mutable()",
            43 to iterType,
            44 to iterType,
            45 to "field",
            51 to iterType,
            52 to iterType,
        )
    }

    @Test
    fun `AvoidMutableCollections traces read-only Java iterators through explicit fields`() {
        val code = """
            class Holder {
                val steady: Iterator<JavaIteration.Segments>
                    field = run<MutableIterator<JavaIteration.Segments>> { JavaIteration.Segments().iterator() }
                val mutable: Iterator<JavaIteration.Segments>
                    field = mutableListOf(JavaIteration.Segments()).iterator()
                val first = steady.also { println("steady") }.hasNext()
                val second = mutable.also { println("mutable") }.hasNext()
            }
        """
        val header = listOf("MutableIterable<Int>", "MutableIterator<Int>")
        lint(AvoidMutableCollections(Config.empty), code).map { it.entity.ktElement.text } shouldBe header + listOf(
            "MutableIterator<JavaIteration.Segments>",
            "mutableListOf(JavaIteration.Segments())",
        )
        val allowPrivate = TestConfig("allowPrivate" to true, "allowLocal" to true)
        lint(AvoidMutableCollections(allowPrivate), code).map { it.entity.ktElement.text } shouldBe
            header + "also { println(\"mutable\") }"
    }

    @Test
    fun `MutableTypeShouldBePrivate accepts Java classes that are only iterable`() {
        val code = """
            val segments = JavaIteration.Segments()
            val tokens: JavaIteration.Tokens? = null
            class Route(val segments: JavaIteration.Segments) : JavaIteration.Segments()
            val route = Route(segments)
            val iterBox: JavaIteration.IterBox<*>? = null
            val iterBoxValue = iterBox?.value
            val readOnlyIter: Iterator<JavaIteration.Segments> = JavaIteration.Segments().iterator()

            val inferredMutableIter = JavaIteration.Segments().iterator()
            val bag = JavaIteration.Bag()
            val removable: Removable = error("unused")
            class SubRemovable : Removable()
            val subRemovable: SubRemovable = error("unused")
        """
        lint(MutableTypeShouldBePrivate(Config.empty), code).map { it.message } shouldBe listOf(
            "inferredMutableIter should be private since it is a mutable type.",
            "bag should be private since it is a mutable type.",
            "removable should be private since it is a mutable type.",
            "subRemovable should be private since it is a mutable type.",
        )

        val allowList = TestConfig("allowedTypes" to listOf("MutableList"))
        lint(MutableTypeShouldBePrivate(allowList), code).map { it.message } shouldBe listOf(
            "inferredMutableIter should be private since it is a mutable type.",
            "removable should be private since it is a mutable type.",
            "subRemovable should be private since it is a mutable type.",
        )
    }

    private fun lint(rule: Rule, code: String, vararg otherFiles: String): List<Finding> {
        val source = """
            import fixture.JavaIteration
            open class Removable : MutableIterable<Int> {
                override fun iterator(): MutableIterator<Int> = error("unused")
            }
        """.trimIndent() + "\n${code.trimIndent()}"
        val settings = LanguageVersionSettingsImpl.DEFAULT
        return KotlinAnalysisApiEngine().use { engine ->
            val classpath = env.jvmClasspathRoots + listOf(fixtureJar)
            rule.visitFile(
                engine.compile(source, otherFiles.map(String::trimIndent), env.javaSourceRoots, classpath, false, settings),
                settings,
            )
        }
    }
}
