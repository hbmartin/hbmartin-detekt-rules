package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.api.Rule
import dev.detekt.test.TestConfig
import dev.detekt.test.lint
import dev.detekt.test.utils.compileContentForTest
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.junit.jupiter.api.Test

internal class AvoidVarsExceptWithDelegateTest {
    @Test
    fun `reports on vars with unknown delegates`() {
        val code = """
        $DELEGATE_HELPERS
        val shouldNotError = "hi"
        var shouldError = "hi"
        var delegated by remember { mutableStateOf(default) }
        var delegatedUnknown by notInDefaultDelegate { mutableStateOf(default) }
        """
        val findings = AvoidVarsExceptWithDelegate(Config.empty).lint(code)
        findings shouldHaveSize 2
        findings[0].message shouldBe "Property shouldError can change unexpectedly. Prefer val or an approved delegate. Use reactive state only when changes are observed."
        findings[1].message shouldBe "Property delegatedUnknown uses an unapproved mutable delegate. " +
            "Use val or choose a delegate listed in allowedDelegates."
    }

    @Test
    fun `does not report on vars with configured delegates`() {
        val code = """
        $DELEGATE_HELPERS
        var delegatedUnknown by notInDefaultDelegate { mutableStateOf(default) }
        """
        val findings = AvoidVarsExceptWithDelegate(
            config = TestConfig("allowedDelegates" to listOf("notInDefaultDelegate")),
        ).lint(code)
        findings shouldHaveSize 0
    }

    @Test
    fun `reports delegated var when delegate expression has no name`() {
        val code = """
        import kotlin.reflect.KProperty

        operator fun Int.getValue(thisRef: Any?, property: KProperty<*>): Int = this
        operator fun Int.setValue(thisRef: Any?, property: KProperty<*>, value: Int) = Unit

        var delegated by 1
        """
        val findings = AvoidVarsExceptWithDelegate(Config.empty).lint(code)
        findings shouldHaveSize 1
        findings[0].message shouldBe "Property delegated uses an unapproved mutable delegate. " +
            "Use val or choose a delegate listed in allowedDelegates."
    }

    @Test
    fun `leaves lateinit vars to NoLateinitVar`() {
        val code = """
        class Screen {
            lateinit var title: String
            var subtitle: String? = null
        }
        """
        AvoidVarsExceptWithDelegate(Config.empty).reportedNames(code) shouldBe listOf("subtitle")
        NoLateinitVar(Config.empty).reportedNames(code) shouldBe listOf("title")
    }

    @Test
    fun `private members and local temporaries have independent switches`() {
        val code = """
            private class Cache {
                var hits = 0
                private fun refresh() { var count = 0 }
            }
            class Visible { var readOnlyOutside = 1
                private set
            }
        """
        AvoidVarsExceptWithDelegate(TestConfig("allowPrivate" to true)).reportedNames(code) shouldBe
            listOf("count", "readOnlyOutside")
        AvoidVarsExceptWithDelegate(TestConfig("allowLocal" to true)).reportedNames(code) shouldBe
            listOf("hits", "readOnlyOutside")
    }

    @Test
    fun `members of unnameable classes are private and bindings in a private initializer are local`() {
        val code = """
            interface Listener { fun on() }
            fun subscribe(): Listener {
                class Counter { var total = 0 }
                return object : Listener {
                    var calls = 0
                    override fun on() { var step = 1 }
                }
            }
            private val cached by lazy {
                var attempts = 0
                attempts
            }
            private fun next() = run {
                var index = 0
                index
            }
        """
        AvoidVarsExceptWithDelegate(TestConfig("allowPrivate" to true)).reportedNames(code) shouldBe
            listOf("step", "attempts", "index")
        AvoidVarsExceptWithDelegate(TestConfig("allowLocal" to true)).reportedNames(code) shouldBe
            listOf("total", "calls")
        AvoidVarsExceptWithDelegate(TestConfig("allowPrivate" to true, "allowLocal" to true))
            .reportedNames(code) shouldBe emptyList()
    }

    @Test
    fun `reports private and local vars by default`() {
        val rule = AvoidVarsExceptWithDelegate(Config.empty)
        rule.reportedNames(PRIVATE_AND_LOCAL_VARS) shouldBe EXPOSED_NAMES + ALLOWED_NAMES
    }

    @Test
    fun `does not report private and local vars if allowed`() {
        val rule = AvoidVarsExceptWithDelegate(TestConfig("allowPrivate" to true, "allowLocal" to true))
        rule.reportedNames(PRIVATE_AND_LOCAL_VARS) shouldBe EXPOSED_NAMES
    }

    @Test
    fun `does not report private and local delegated vars if allowed`() {
        val code = """
        $DELEGATE_HELPERS
        var exposedDelegated by notInDefaultDelegate { mutableStateOf(default) }
        private var privateDelegated by notInDefaultDelegate { mutableStateOf(default) }

        fun work() {
            var localDelegated by notInDefaultDelegate { mutableStateOf(default) }
            localDelegated = "updated"
        }
        """
        val rule = AvoidVarsExceptWithDelegate(TestConfig("allowPrivate" to true, "allowLocal" to true))
        rule.reportedNames(code) shouldBe listOf("exposedDelegated")
    }

    @Test
    fun `does not report an override var but reports the var that it overrides`() {
        val code = """
        interface Label {
            var text: String
        }
        abstract class Base {
            abstract var size: Int
            open var title: String = "base"
        }
        class Impl : Base(), Label {
            override var text: String = "impl"
            override var size: Int = 1
            override var title: String = "impl"
            var own: Int = 0
        }
        val exposed: Label = object : Label {
            override var text: String = "exposed"
        }
        """
        AvoidVarsExceptWithDelegate(Config.empty).reportedNames(code) shouldBe listOf("text", "size", "title", "own")
        AvoidVarsExceptWithDelegate(Config.empty).lint(code).map { it.entity.location.source.line } shouldBe
            listOf(3, 6, 7, 13)
    }

    @Test
    fun `does not report an actual var but reports the expect var that it has to match`() {
        val code = """
        expect var retries: Int

        actual var retries: Int = 3

        expect class Settings {
            var name: String
        }

        actual class Settings {
            actual var name: String = "default"

            var own: Int = 0
        }
        """
        // Not compiled, since an expect declaration and its actual one belong to different source sets.
        val findings = AvoidVarsExceptWithDelegate(Config.empty).lint(compileContentForTest(code))
        findings.map { (it.entity.ktElement as? KtNamedDeclaration)?.name } shouldBe listOf("retries", "name", "own")
        findings.map { it.entity.location.source.line } shouldBe listOf(2, 7, 13)
    }

    @Test
    fun `allows Compose's primitive state holders by default`() {
        val code = """
        $DELEGATE_HELPERS
        fun mutableIntStateOf(value: Int): Holder<Int> = Holder(value)
        fun mutableFloatStateOf(value: Float): Holder<Float> = Holder(value)
        fun mutableSetOfState(value: Int): Holder<Int> = Holder(value)
        var count by mutableIntStateOf(0)
        var ratio by mutableFloatStateOf(0f)
        var plain by mutableStateOf(default)
        var other by mutableSetOfState(0)
        """
        AvoidVarsExceptWithDelegate(Config.empty).reportedNames(code) shouldBe listOf("other")
    }

    @Test
    fun `calls a local var a variable and a member var a property`() {
        val code = """
        var topLevel = 1
        fun work(): Int {
            var local = 1
            local++
            return local
        }
        """
        AvoidVarsExceptWithDelegate(Config.empty).lint(code).map { it.message } shouldBe listOf(
            "Property topLevel can change unexpectedly. Prefer val or an approved delegate. Use reactive state only when changes are observed.",
            "Variable local can change unexpectedly. Prefer val or an approved delegate. Use reactive state only when changes are observed.",
        )
    }
}

private fun Rule.reportedNames(code: String): List<String?> =
    lint(code).map { (it.entity.ktElement as? KtNamedDeclaration)?.name }

private val EXPOSED_NAMES = listOf(
    "topLevel",
    "internalTopLevel",
    "member",
    "protectedMember",
    "privateSetter",
    "count",
)
private val ALLOWED_NAMES = listOf(
    "inExposedObject",
    "privateTopLevel",
    "privateMember",
    "inInit",
    "inFunction",
    "inLambda",
    "inLocalClass",
    "inAccessor",
    "inLocalObject",
    "inPrivateClass",
    "inNestedPrivate",
    "inPrivateCompanion",
)

private val PRIVATE_AND_LOCAL_VARS = """
        var topLevel = 1
        internal var internalTopLevel = 1

        open class Exposed {
            var member = 1
            protected var protectedMember = 1
            var privateSetter = 1
                private set
        }

        interface Counter {
            var count: Int
        }

        val exposedObject: Counter = object : Counter {
            override var count: Int = 0
            var inExposedObject = 1
        }

        private val privateObject: Counter = object : Counter {
            override var count: Int = 0
        }

        private var privateTopLevel = 1

        class Hiding {
            private var privateMember = 1

            init {
                var inInit = 1
                inInit++
            }

            fun work() {
                var inFunction = 1
                inFunction++
                run {
                    var inLambda = 1
                    inLambda++
                }
                class Local {
                    var inLocalClass = 1
                }
                val localObject: Counter = object : Counter {
                    override var count: Int = 0
                }
                Local().inLocalClass++
                localObject.count++
            }

            val computed: Int
                get() {
                    var inAccessor = 1
                    return inAccessor++
                }

            fun counter(): Any = object {
                var inLocalObject = 1
            }
        }

        private class Hidden {
            var inPrivateClass = 1

            class Nested {
                var inNestedPrivate = 1
            }
        }

        class WithCompanion {
            private companion object {
                var inPrivateCompanion = 1
            }
        }
"""

// Compilable stand-ins for Compose-style delegate providers used in the snippets above.
private val DELEGATE_HELPERS = """
        import kotlin.properties.ReadWriteProperty
        import kotlin.reflect.KProperty

        class Holder<T>(private var held: T) : ReadWriteProperty<Any?, T> {
            override fun getValue(thisRef: Any?, property: KProperty<*>): T = held
            override fun setValue(thisRef: Any?, property: KProperty<*>, value: T) {
                held = value
            }
        }
        fun <T> remember(block: () -> Holder<T>): Holder<T> = block()
        fun <T> notInDefaultDelegate(block: () -> Holder<T>): Holder<T> = block()
        fun <T> mutableStateOf(value: T): Holder<T> = Holder(value)
        val default = "hi"
"""
