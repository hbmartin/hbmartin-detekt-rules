package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.api.Rule
import dev.detekt.test.TestConfig
import dev.detekt.test.lint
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
        findings[0].message shouldBe "Property shouldError is a `var`iable, please make it a val."
        findings[1].message shouldBe "Property delegatedUnknown is a delegated `var`iable but the " +
            "delegate is not allowed. Change to val or configure allowed delegates regex list"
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
        findings[0].message shouldBe "Property delegated is a delegated `var`iable but the delegate is " +
            "not allowed. Change to val or configure allowed delegates regex list"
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
    fun `reports private and local vars by default`() {
        val rule = AvoidVarsExceptWithDelegate(Config.empty)
        rule.reportedNames(PRIVATE_AND_LOCAL_VARS) shouldBe EXPOSED_NAMES + ALLOWED_NAMES
    }

    @Test
    fun `does not report private and local vars if allowed`() {
        val rule = AvoidVarsExceptWithDelegate(TestConfig("allowPrivateAndLocal" to true))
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
        val rule = AvoidVarsExceptWithDelegate(TestConfig("allowPrivateAndLocal" to true))
        rule.reportedNames(code) shouldBe listOf("exposedDelegated")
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
    "count",
)
private val ALLOWED_NAMES = listOf(
    "inExposedObject",
    "count",
    "privateTopLevel",
    "privateMember",
    "inInit",
    "inFunction",
    "inLambda",
    "inLocalClass",
    "count",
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
