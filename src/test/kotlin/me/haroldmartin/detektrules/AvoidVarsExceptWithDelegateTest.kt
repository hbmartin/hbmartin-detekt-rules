package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.api.Rule
import dev.detekt.test.TestConfig
import dev.detekt.test.lint
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.jetbrains.kotlin.psi.KtProperty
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

    @Test
    fun `reports overrides in object literals that a declaration exposes`() {
        val code = """
        $LABEL_HELPERS
        val direct: Label = object : Label { override var text: String = "direct" }
        val cast = (object : Label { override var text: String = "cast" }) as Label
        val safeCast: Label = (object : Label { override var text: String = "safe cast" } as? Label)!!
        val elvis: Label = maybeLabel() ?: object : Label { override var text: String = "elvis" }
        val annotated: Label = @Suppress("USELESS_CAST") (object : Label { override var text: String = "annotated" })
        val labeled: Label = lbl@ object : Label { override var text: String = "labeled" }
        val fromIf: Label = if (flag) {
            println("then")
            object : Label { override var text: String = "then" }
        } else object : Label { override var text: String = "else" }
        val fromWhen: Label = when {
            flag -> object : Label { override var text: String = "when" }
            else -> { object : Label { override var text: String = "when block" } }
        }
        val fromTry: Label = try {
            object : Label { override var text: String = "try" }
        } catch (_: IllegalStateException) {
            object : Label { override var text: String = "catch" }
        }
        val configured: Label = object : Label { override var text: String = "configured" }.apply { text += "!" }
        val escaped: Label = object : Label { override var text: String = "escaped" }.`also` { println(it.text) }
        val filtered: Label? = object : Label { override var text: String = "takeIf" }.takeIf { flag }
        val forced: Label = object : Label { override var text: String = "forced" }.takeIf { flag }!!
        val safeQualified: Label? =
            object : Label { override var text: String = "safe qualified" }.takeIf { flag }?.apply { text += "!" }
        val fallback: Label =
            object : Label { override var text: String = "takeUnless" }.takeUnless { flag } ?: configured
        val stored: Label
            field = object : Label { override var text: String = "backing field" }

        class Holder(val label: Label = object : Label { override var text: String = "property parameter" })
        class MutableHolder(var label: Label = object : Label { override var text: String = "var parameter" })
        class Delegating : Label by object : Label { override var text: String = "delegation" }
        """
        val rule = AvoidVarsExceptWithDelegate(TestConfig("allowPrivateAndLocal" to true))
        rule.reportedLabels(code) shouldBe listOf(
            "direct",
            "cast",
            "safe cast",
            "elvis",
            "annotated",
            "labeled",
            "then",
            "else",
            "when",
            "when block",
            "try",
            "catch",
            "configured",
            "escaped",
            "takeIf",
            "forced",
            "safe qualified",
            "takeUnless",
            "backing field",
            "property parameter",
            "var parameter",
            "delegation",
        )
    }

    @Test
    fun `does not report overrides in object literals that stay local if allowed`() {
        val code = """
        $LABEL_HELPERS
        interface CustomApply : Label {
            fun apply(): Int
            fun also(first: Int, second: Int): String
        }

        val exposed: Label = object : Label { override var text: String = "exposed" }

        fun render(label: Label = object : Label { override var text: String = "function default" }) = println(label.text)

        open class Widget(label: Label = object : Label { override var text: String = "constructor default" }) {
            val initial = label.text

            constructor(start: Int) : this(object : Label { override var text: String = "this call" })
        }
        class Derived : Widget(object : Label { override var text: String = "superclass argument" })
        class Hiding(private val label: Label = object : Label { override var text: String = "private parameter" }) {
            fun read() = label.text
        }
        private class Hidden : Label by object : Label { override var text: String = "private delegation" }

        val size = listOf(object : Label { override var text: String = "call argument" }).size
        val length = object : Label { override var text: String = "receiver" }.text.length
        val customZeroArg = object : CustomApply {
            override var text: String = "zero-arg apply"
            override fun apply(): Int = text.length
            override fun also(first: Int, second: Int): String = text
        }.apply()
        val customTwoArg = object : CustomApply {
            override var text: String = "two-arg also"
            override fun apply(): Int = text.length
            override fun also(first: Int, second: Int): String = text
        }.also(1, 2)
        val isEmpty = if (object : Label { override var text: String = "condition" }.text.isEmpty()) "empty" else "full"
        val discarded: Label = if (flag) {
            object : Label { override var text: String = "discarded in if" }
            exposed
        } else exposed
        val whenCondition: Int = when (exposed) {
            object : Label { override var text: String = "when condition" } -> 1
            else -> 0
        }
        val fromIf: Int = if (flag) {
            val label = object : Label { override var text: String = "local in if" }
            label.text.length
        } else 0
        val fromWhen: Int = when {
            flag -> {
                val label = object : Label { override var text: String = "local in when" }
                label.text.length
            }
            else -> 0
        }
        val fromTry: Int = try {
            val label = object : Label { override var text: String = "local in try" }
            label.text.length
        } finally {
            render(object : Label { override var text: String = "argument in finally" })
        }
        """
        AvoidVarsExceptWithDelegate(TestConfig("allowPrivateAndLocal" to true)).reportedLabels(code) shouldBe
            listOf("exposed")
        AvoidVarsExceptWithDelegate(Config.empty).reportedLabels(code) shouldHaveSize 18
    }
}

private fun Rule.reportedNames(code: String): List<String?> =
    lint(code).map { (it.entity.ktElement as? KtNamedDeclaration)?.name }

// The label that each reported `text` property starts with. The abstract one in the interface has none.
private fun Rule.reportedLabels(code: String): List<String> =
    lint(code).mapNotNull { (it.entity.ktElement as? KtProperty)?.initializer?.text?.trim('"') }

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

private const val LABEL_HELPERS = """
        interface Label {
            var text: String
        }
        val flag = "".isEmpty()
        fun maybeLabel(): Label? = null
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
