package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.test.junit.KotlinCoreEnvironmentTest
import dev.detekt.test.TestConfig
import dev.detekt.test.lintWithContext
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import dev.detekt.test.utils.KotlinEnvironmentContainer
import org.junit.jupiter.api.Test

@KotlinCoreEnvironmentTest
internal class MutableTypeShouldBePrivateTest(private val env: KotlinEnvironmentContainer) {
    @Test
    fun `reports exposed mutable type`() {
        val code = """
        import kotlinx.coroutines.flow.MutableStateFlow
        import kotlinx.coroutines.flow.asStateFlow

        class MyViewModel {
            val shouldError = MutableStateFlow(0)
            val shouldNotError = shouldError.asStateFlow()
            private val shouldNotError2 = MutableStateFlow(0)
        }
        """
        val findings = MutableTypeShouldBePrivate(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 1
        findings[0].message shouldBe "shouldError should be private since it is a mutable type."
    }

    @Test
    fun `does not report allowed types`() {
        val code = """
        import kotlinx.coroutines.flow.MutableSharedFlow
        import kotlinx.coroutines.flow.MutableStateFlow

        class MyViewModel {
            val shouldNotError = MutableStateFlow(0)
            val shouldNotErrorEither: MutableStateFlow<Int> = MutableStateFlow(0)
            val shouldError = MutableSharedFlow<Int>()
        }
        """
        val config = TestConfig("allowedTypes" to listOf("MutableStateFlow"))
        val findings = MutableTypeShouldBePrivate(config).lintWithContext(env, code)
        findings shouldHaveSize 1
        findings[0].message shouldBe "shouldError should be private since it is a mutable type."
    }

    @Test
    fun `matches nullable non-generic types against the allowlist`() {
        val code = """
        class MutableAllowed
        class MutableReported

        class Holder {
            val allowed: MutableAllowed? = null
            val reported: MutableReported? = null
        }
        """
        val config = TestConfig("allowedTypes" to listOf("MutableAllowed"))
        val findings = MutableTypeShouldBePrivate(config).lintWithContext(env, code)
        findings shouldHaveSize 1
        findings[0].message shouldBe "reported should be private since it is a mutable type."
    }

    @Test
    fun `does not report a non-mutable type inferred from a getter`() {
        val code = """
        val calculated
            get() = "value"
        val mutableCalculated
            get() = mutableListOf("value")
        """
        val findings = MutableTypeShouldBePrivate(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 1
        findings[0].message shouldBe "mutableCalculated should be private since it is a mutable type."
    }

    @Test
    fun `reports inferred types from factory functions`() {
        val code = """
        import kotlinx.coroutines.flow.MutableStateFlow

        private fun makeState() = MutableStateFlow(0)
        val items = mutableListOf(1)
        class ViewModel {
            val state = makeState()
        }
        """
        val findings = MutableTypeShouldBePrivate(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 2
    }

    @Test
    fun `reports exposed constructor properties`() {
        val code = """
        class Exposed(val items: MutableList<Int>)
        class Hidden(private val items: MutableList<Int>)
        class NotAProperty(items: MutableList<Int>) {
            val size = items.size
        }
        """
        val findings = MutableTypeShouldBePrivate(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 1
        findings[0].message shouldBe "items should be private since it is a mutable type."
    }

    @Test
    fun `reports internal and protected declarations`() {
        val code = """
        import kotlinx.coroutines.flow.MutableStateFlow

        internal val internalState = MutableStateFlow(0)
        open class Base {
            protected val protectedState = MutableStateFlow(0)
        }
        """
        val findings = MutableTypeShouldBePrivate(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 2
    }

    @Test
    fun `reports subtypes of mutable types`() {
        val code = """
        open class MutableBase
        class Derived : MutableBase()
        class Bag(private val inner: MutableList<Int>) : MutableList<Int> by inner
        val derived = Derived()
        val bag = Bag(mutableListOf())
        """
        val findings = MutableTypeShouldBePrivate(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 2
    }

    @Test
    fun `allows subtypes when their mutable supertype is allowed`() {
        val code = """
        open class MutableBase
        class Derived : MutableBase()
        class Bag(private val inner: MutableList<Int>) : MutableList<Int> by inner
        val derived = Derived()
        val bag = Bag(mutableListOf())
        """
        val config = TestConfig("allowedTypes" to listOf("MutableBase"))
        val findings = MutableTypeShouldBePrivate(config).lintWithContext(env, code)
        findings shouldHaveSize 1
        findings[0].message shouldBe "bag should be private since it is a mutable type."
    }

    @Test
    fun `allows fully qualified type names`() {
        val code = """
        import kotlinx.coroutines.flow.MutableSharedFlow
        import kotlinx.coroutines.flow.MutableStateFlow

        val allowed = MutableStateFlow(0)
        val reported = MutableSharedFlow<Int>()
        """
        val config = TestConfig("allowedTypes" to listOf("kotlinx\\.coroutines\\.flow\\.MutableStateFlow"))
        val findings = MutableTypeShouldBePrivate(config).lintWithContext(env, code)
        findings shouldHaveSize 1
        findings[0].message shouldBe "reported should be private since it is a mutable type."
    }

    @Test
    fun `resolves typealiases and allows them by alias name`() {
        val code = """
        import kotlinx.coroutines.flow.MutableStateFlow

        typealias Counter = MutableStateFlow<Int>
        val counter: Counter = MutableStateFlow(0)
        """
        MutableTypeShouldBePrivate(Config.empty).lintWithContext(env, code) shouldHaveSize 1
        val config = TestConfig("allowedTypes" to listOf("Counter"))
        MutableTypeShouldBePrivate(config).lintWithContext(env, code) shouldHaveSize 0
    }

    @Test
    fun `reports delegated properties by their resolved type`() {
        val code = """
        val mutableLazy by lazy { mutableListOf(1) }
        val readOnlyLazy by lazy { listOf(1) }
        """
        val findings = MutableTypeShouldBePrivate(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 1
        findings[0].message shouldBe "mutableLazy should be private since it is a mutable type."
    }

    @Test
    fun `does not report locals or members of private, local, or anonymous classes`() {
        val code = """
        import kotlinx.coroutines.flow.MutableStateFlow

        fun localScope() {
            val local = MutableStateFlow(0)
            class Local {
                val inLocalClass = mutableListOf(1)
            }
        }
        private class Hidden {
            val inPrivateClass = MutableStateFlow(0)
        }
        private val anonymous = object {
            val inAnonymousObject = mutableListOf(1)
        }
        val shouldError = MutableStateFlow(0)
        """
        val findings = MutableTypeShouldBePrivate(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 1
        findings[0].message shouldBe "shouldError should be private since it is a mutable type."
    }

    @Test
    fun `reports exposed functions that return a mutable type`() {
        val code = """
        import kotlinx.coroutines.flow.MutableStateFlow

        interface Source {
            fun items(): MutableList<Int>
            fun names(): List<String>
        }
        class Store : Source {
            private val queue = mutableListOf(1)
            override fun items(): MutableList<Int> = queue
            override fun names(): MutableList<String> = mutableListOf()
            fun inferred() = queue
            fun state(): MutableStateFlow<Int> = MutableStateFlow(0)
            fun readOnly(): List<Int> = queue
            private fun hidden() = queue
            internal fun shared(): MutableSet<Int> = mutableSetOf()
            fun local(): Int {
                fun nested() = queue
                return nested().size + hidden().size
            }
        }
        private class Hidden {
            fun items() = mutableListOf(1)
        }
        fun <T : MutableList<Int>> bounded(value: T): T = value
        fun MutableList<Int>.same(): MutableList<Int> = this
        fun size(items: MutableList<Int>): Int = items.size
        class Box<T : MutableList<Int>>(private val inner: T) {
            fun get(): T = inner
        }
        """
        val findings = MutableTypeShouldBePrivate(Config.empty).lintWithContext(env, code)
        findings.map { it.message } shouldBe listOf("items", "names", "inferred", "state", "shared", "same", "get")
            .map { "$it returns a mutable type. Return a read-only type or make it private." }
        findings.map { it.entity.location.source.line } shouldBe listOf(5, 11, 12, 13, 16, 26, 29)

        val config = TestConfig("allowedTypes" to listOf("MutableStateFlow", "MutableList"))
        MutableTypeShouldBePrivate(config).lintWithContext(env, code).map { it.message } shouldBe
            listOf("shared returns a mutable type. Return a read-only type or make it private.")
    }

    @Test
    fun `reports the overridden declaration rather than overrides`() {
        val code = """
        interface Repository {
            val items: MutableList<Int>
        }
        interface InMemoryContract : Repository
        class InMemoryRepository : InMemoryContract {
            override val items: MutableList<Int> = mutableListOf()
        }
        """
        val findings = MutableTypeShouldBePrivate(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 1
        findings.single().entity.ktElement.text shouldBe "val items: MutableList<Int>"
    }

    @Test
    fun `reports overrides that introduce mutable exposure`() {
        val code = """
        interface Repository {
            val items: List<Int>
        }
        class InMemoryRepository : Repository {
            override val items: MutableList<Int> = mutableListOf()
        }
        class ConstructorRepository(override val items: MutableList<Int>) : Repository
        """
        val findings = MutableTypeShouldBePrivate(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "override val items: MutableList<Int> = mutableListOf()",
            "override val items: MutableList<Int>",
        )
    }

    @Test
    fun `a substituted generic contract does not hide a mutable override`() {
        val code = """
        interface Repository<T> {
            val items: T
        }
        interface SpecializedRepository : Repository<MutableList<Int>>
        class InMemoryRepository(override val items: MutableList<Int>) : SpecializedRepository
        """
        val findings = MutableTypeShouldBePrivate(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 1
        findings.single().entity.ktElement.text shouldBe "override val items: MutableList<Int>"
    }

    @Test
    fun `checks the bounds of type parameters`() {
        val code = """
        class Box<MutableT>(value: MutableT) {
            val unrestricted = value
        }
        class BoundedBox<T : MutableList<Int>>(value: T) {
            val bounded = value
        }
        """
        val findings = MutableTypeShouldBePrivate(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 1
        findings.single().entity.ktElement.text shouldBe "val bounded = value"
    }

    @Test
    fun `matches source import aliases in the allowlist`() {
        val code = """
        import kotlinx.coroutines.flow.MutableStateFlow as MutableCounter
        interface Counter {
            val state: MutableCounter<Int>?
        }
        class Implementation(override val state: kotlinx.coroutines.flow.MutableStateFlow<Int>) : Counter
        open class Container(open val state: MutableCounter<Int>)
        class Derived(override val state: kotlinx.coroutines.flow.MutableStateFlow<Int>) : Container(state)
        val state: MutableCounter<Int>? = MutableCounter(0)
        """
        val config = TestConfig("allowedTypes" to listOf("MutableCounter"))
        val findings = MutableTypeShouldBePrivate(config).lintWithContext(env, code)
        findings shouldHaveSize 2
        findings.map { it.entity.ktElement.text }.distinct() shouldBe
            listOf("override val state: kotlinx.coroutines.flow.MutableStateFlow<Int>")
    }

    @Test
    fun `reports Java mutable collection types and respects allowlist and platform read-only types`() {
        // Java collections are the subject here (flexible K2 supertypes); CI checks this on Ubuntu and Windows.
        val code = """
        val arrayList = java.util.ArrayList<Int>()
        val helperList = arrayListOf(1)
        val hashMap = java.util.HashMap<String, Int>()
        val hashSet = java.util.HashSet<Int>()
        val linkedList = java.util.LinkedList<Int>()
        val platformReadOnly = java.util.Collections.singletonList(1)
        """
        val strict = MutableTypeShouldBePrivate(Config.empty).lintWithContext(env, code)
        strict.map { it.entity.ktElement.text } shouldBe listOf(
            "val arrayList = java.util.ArrayList<Int>()",
            "val helperList = arrayListOf(1)",
            "val hashMap = java.util.HashMap<String, Int>()",
            "val hashSet = java.util.HashSet<Int>()",
            "val linkedList = java.util.LinkedList<Int>()",
        )

        val allowList = TestConfig("allowedTypes" to listOf("MutableList"))
        val filtered = MutableTypeShouldBePrivate(allowList).lintWithContext(env, code)
        filtered.map { it.entity.ktElement.text } shouldBe listOf(
            "val hashMap = java.util.HashMap<String, Int>()",
            "val hashSet = java.util.HashSet<Int>()",
        )
    }

    @Test
    fun `reports explicit getter types and diamond intersection overrides`() {
        val code = """
        interface Left {
            val items: List<Int>
        }
        interface Right {
            val items: Collection<Int>
        }
        interface Combined : Left, Right
        class Diamond(override val items: MutableList<Int>) : Combined
        class WithGetter {
            val exposed
                get(): MutableList<Int> = mutableListOf(1)
        }
        """.trimIndent()
        val findings = MutableTypeShouldBePrivate(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "override val items: MutableList<Int>",
            "val exposed\n        get(): MutableList<Int> = mutableListOf(1)",
        )
    }

    @Test
    fun `does not report a function returning its own definitely-non-null mutable type parameter`() {
        val code = """
        fun <C : MutableList<Int>?> requireItems(items: C): C & Any = items ?: error("empty")
        fun <C : MutableList<Int>> makeList(): MutableList<Int> = mutableListOf()
        """.trimIndent()
        val findings = MutableTypeShouldBePrivate(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "fun <C : MutableList<Int>> makeList(): MutableList<Int> = mutableListOf()",
        )
    }

    @Test
    fun `allows bounded type parameters of an allowed class but not unlisted concrete subclasses or narrower Mutable bounds`() {
        val code = """
        open class Buffer : MutableList<Int> by mutableListOf()
        class SharedBuffer : Buffer()

        class Holder<T : Buffer, U : MutableList<Int>>(
            val allowedBound: T,
            val disallowedBound: U,
            val subclass: SharedBuffer,
        )
        """.trimIndent()
        val allowBuffer = TestConfig("allowedTypes" to listOf("Buffer"))
        MutableTypeShouldBePrivate(allowBuffer).lintWithContext(env, code)
            .map { it.entity.ktElement.text } shouldBe listOf(
            "val disallowedBound: U",
            "val subclass: SharedBuffer",
        )

        val allowMutableCollection = TestConfig("allowedTypes" to listOf("MutableCollection"))
        val boundedCode = """
        class ListHolder<U : MutableList<Int>>(
            val disallowedBound: U,
            val allowedCollection: MutableCollection<Int>,
        )
        """.trimIndent()
        MutableTypeShouldBePrivate(allowMutableCollection).lintWithContext(env, boundedCode)
            .map { it.entity.ktElement.text } shouldBe listOf("val disallowedBound: U")
    }

    @Test
    fun `reports an expect declaration and not the actual one that has to match it`() {
        val code = """
        expect fun identitySet(): MutableSet<Any>

        actual fun identitySet(): MutableSet<Any> = mutableSetOf()

        expect class Registry(names: MutableList<String>) {
            val names: MutableList<String>
        }

        actual class Registry actual constructor(actual val names: MutableList<String>) {
            actual val seen: MutableSet<String> = mutableSetOf()

            val own: MutableSet<String> = mutableSetOf()
        }

        class Backing : MutableList<Int> by mutableListOf()

        actual class Bag : MutableList<Int> by mutableListOf()

        actual open class OpenBag : MutableList<Int> by mutableListOf()

        class SubBag : OpenBag()

        actual typealias Sack = Backing

        typealias CommonSack = Sack

        actual class Shelf actual constructor(actual val sack: Sack)

        actual class BagBox<T : Bag> actual constructor(actual val item: T)

        actual fun bag(): Bag = Bag()

        actual fun sack(): Sack = Backing()

        actual fun commonSack(): CommonSack = Backing()

        actual fun subBag(): SubBag = SubBag()

        actual val spare: Bag = Bag()
        """.trimIndent()
        // An expect declaration and its actual one belong to different source sets, so one file with both does not
        // compile.
        val findings = MutableTypeShouldBePrivate(Config.empty)
            .lintWithContext(env, code, allowCompilationErrors = true)
        findings.map { it.entity.ktElement.text.substringBefore(" =") } shouldBe listOf(
            "expect fun identitySet(): MutableSet<Any>",
            "val names: MutableList<String>",
            "val own: MutableSet<String>",
            // What an actual class or typealias is on its platform does not show in the expect declaration.
            "actual val sack: Sack",
            "actual val item: T",
            "actual fun bag(): Bag",
            "actual fun sack(): Sack",
            "actual fun commonSack(): CommonSack",
            "actual fun subBag(): SubBag",
            "actual val spare: Bag",
        )
    }

    @Test
    fun `leaves an actual declaration to its expect one when the common code shows that the type is mutable`() {
        // The `expect` declarations come last, since a name stands for whichever of the two classes comes first.
        val code = """
        package shared

        class Backing : MutableList<Int> by mutableListOf()

        actual class Shown : MutableList<Int> by mutableListOf()

        actual typealias ShownAlias = Backing

        actual class Hidden : MutableList<Int> by mutableListOf()

        actual typealias HiddenAlias = Backing

        actual abstract class Base : AbstractMutableList<Int>()

        actual abstract class Derived : Base()

        actual fun shown(): Shown = TODO()

        actual fun shownAlias(): ShownAlias = TODO()

        actual fun hidden(): Hidden = TODO()

        actual fun hiddenAlias(): HiddenAlias = TODO()

        actual fun derived(): Derived = TODO()

        actual fun named(): MutableStore = TODO()

        actual fun listed(): ListStore = TODO()

        actual fun unnamed(): Store = TODO()

        actual class ShownBound<T> actual constructor(actual val shownItem: T) where T : MutableCollection<Int>, T : Hidden

        actual class HiddenBound<T : Hidden> actual constructor(actual val hiddenItem: T)

        abstract class MutableStore : Base()

        abstract class ListStore : Base(), MutableList<Int>

        abstract class Store : Base()

        expect class Shown : MutableList<Int>

        expect class ShownAlias : MutableList<Int>

        expect class Hidden

        expect class HiddenAlias

        expect abstract class Base()

        expect abstract class Derived() : Base

        expect fun shown(): Shown
        """.trimIndent()
        val findings = MutableTypeShouldBePrivate(Config.empty)
            .lintWithContext(env, code, allowCompilationErrors = true)
        findings.map { it.entity.ktElement.text.substringBefore(" =") } shouldBe listOf(
            "actual fun hidden(): Hidden",
            "actual fun hiddenAlias(): HiddenAlias",
            "actual fun derived(): Derived",
            "actual fun unnamed(): Store",
            "actual val hiddenItem: T",
            "expect fun shown(): Shown",
        )
    }

    @Test
    fun `matches allowedTypes against type-parameter bounds the same way as AvoidMutableCollections`() {
        val code = """
        abstract class Buffer : AbstractMutableList<Int>()
        abstract class SharedBuffer : Buffer()

        class BufferBox<T : Buffer>(val items: T)
        class SharedBox<T : SharedBuffer>(val items: T)
        class ListBox<T : MutableList<Int>>(val items: T)
        class MixedBox<T>(val items: T) where T : Buffer, T : MutableSet<Int>
        class ComparableBox<T>(val items: T) where T : Buffer, T : Comparable<Int>
        """.trimIndent()
        val allowBuffer = TestConfig("allowedTypes" to listOf("Buffer"))
        MutableTypeShouldBePrivate(allowBuffer).lintWithContext(env, code)
            .map { it.entity.location.source.line } shouldBe listOf(5, 6, 7)

        val allowCollection = TestConfig("allowedTypes" to listOf("MutableCollection"))
        MutableTypeShouldBePrivate(allowCollection).lintWithContext(env, code)
            .map { it.entity.location.source.line } shouldBe listOf(6, 7)

        val allowList = TestConfig("allowedTypes" to listOf("MutableList"))
        MutableTypeShouldBePrivate(allowList).lintWithContext(env, code)
            .map { it.entity.location.source.line } shouldBe listOf(7)
    }
}
