package me.haroldmartin.detektrules

import io.github.detekt.test.utils.compileContentForTest
import io.gitlab.arturbosch.detekt.rules.KotlinCoreEnvironmentTest
import io.gitlab.arturbosch.detekt.test.TestConfig
import io.gitlab.arturbosch.detekt.test.compileAndLintWithContext
import io.gitlab.arturbosch.detekt.test.getContextForPaths
import io.gitlab.arturbosch.detekt.test.lintWithContext
import io.kotest.matchers.shouldBe
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreEnvironment
import org.jetbrains.kotlin.config.languageVersionSettings
import org.jetbrains.kotlin.descriptors.ClassDescriptor
import org.jetbrains.kotlin.diagnostics.Severity
import org.jetbrains.kotlin.diagnostics.rendering.DefaultErrorMessages
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtClassLiteralExpression
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtObjectDeclaration
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.calls.util.getResolvedCall
import org.jetbrains.kotlin.resolve.descriptorUtil.getAllSuperClassifiers
import org.jetbrains.kotlin.resolve.scopes.receivers.ImplicitReceiver
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Test
import java.time.Duration

@KotlinCoreEnvironmentTest
internal class ReceiverConstructionFollowupTest(private val env: KotlinCoreEnvironment) {
    @Test
    fun `inspects inherited defaults independently of supertype order and call form`() {
        val fixtures = linkedMapOf(
            "InterfaceFirst" to """
                class Derived : Required, Base() { override fun go(x: Int) = x }
                Derived().go()
            """,
            "ClassFirst" to """
                class Derived : Base(), Required { override fun go(x: Int) = x }
                Derived().go()
            """,
            "Supplied" to """
                class Derived : Base()
                Derived().go(x = 0)
            """,
            "Omitted" to """
                class Derived : Base()
                Derived().go()
            """,
            "Adapted" to """
                class Derived : Base() { override fun go(x: Int) = x }
                val action: () -> Int = Derived()::go
                action()
            """,
        )
        val cases = fixtures.entries.joinToString("\n") { (name, body) ->
            registry(
                name,
                """
                open class Base { open fun go(x: Int = publish()) = x }
                ${body.trimIndent()}
                """.trimIndent(),
            )
        }
        val code = "interface Required { fun go(x: Int): Int }\nvar escaped: Any? = null\n$cases"
        registrationParameters(code) shouldBe mapOf(
            "checkInterfaceFirst" to null,
            "checkClassFirst" to null,
            "checkSupplied" to setOf("initial"),
            "checkOmitted" to null,
            "checkAdapted" to null,
        )
    }

    @Test
    fun `checks Java and Kotlin constructor handles when used and keeps metadata passive`() {
        val snippets = linkedMapOf(
            "KotlinCall" to """
                val type = Local::class
                val candidates = type.constructors
                val constructor = candidates.single()
                constructor.isAccessible = true
                constructor.call(this@KotlinCall.apply {})
            """,
            "KotlinCallBy" to """
                Local::class.primaryConstructor?.callBy(emptyMap())
            """,
            "KotlinFactory" to """
                Local::class.createInstance()
            """,
            "JavaArray" to """
                val candidates = Local::class.java.declaredConstructors
                val constructor = candidates[0]
                constructor.isAccessible = true
                constructor.newInstance(this@JavaArray.apply {})
            """,
            "EscapingHandle" to """
                save(Local::class.constructors.single())
            """,
            "KotlinPassive" to """
                val type = Local::class
                val constructors = type.constructors
                val constructor = constructors.single()
                constructor.isAccessible = true
                val name = constructor.name
                val primary = type.primaryConstructor
                val count = constructors.size
                type.simpleName
            """,
            "JavaPassive" to """
                val type = Local::class.java
                val constructor = type.getDeclaredConstructor(JavaPassive::class.java)
                constructor.isAccessible = true
                constructor.parameterCount
                val candidates = type.declaredConstructors
                val first = candidates[0]
                first.parameterCount
                type.name
            """,
        )
        val cases = snippets.entries.joinToString("\n") { (name, snippet) ->
            registry(name, "class Local { init { publish() } }\n${snippet.trimIndent()}")
        }
        val code = """
            import kotlin.reflect.full.createInstance
            import kotlin.reflect.full.primaryConstructor
            import kotlin.reflect.jvm.isAccessible

            var escaped: Any? = null
            fun save(value: Any) { escaped = value }
            $cases
        """.trimIndent()
        registrationParameters(code) shouldBe mapOf(
            "checkKotlinCall" to null,
            "checkKotlinCallBy" to null,
            "checkKotlinFactory" to null,
            "checkJavaArray" to null,
            "checkEscapingHandle" to null,
            "checkKotlinPassive" to setOf("initial"),
            "checkJavaPassive" to setOf("initial"),
        )
    }

    @Test
    fun `keeps callbacks published during reflective construction`() {
        findingsAfterConstruction(
            """
            class Local { init { publish() } }
            val constructor = Local::class.java.getDeclaredConstructor(Registry::class.java)
            constructor.isAccessible = true
            constructor.newInstance(this@Registry.apply {})
            """.trimIndent(),
        ) shouldBe listOf("beforePublication", "ranBeforeClear")
        findingsAfterConstruction(
            """
            class Local { init { publish() } }
            val constructor = Local::class.constructors.single()
            constructor.isAccessible = true
            constructor.call(this@Registry.apply {})
            """.trimIndent(),
        ) shouldBe listOf("beforePublication", "ranBeforeClear")
    }

    @Test
    fun `enters predicates that receive constructor handles`() {
        val predicates = listOf("first", "firstOrNull", "last", "lastOrNull", "single", "singleOrNull", "count")
        val invoking = predicates.associate { predicate ->
            val name = "Kotlin${predicate.replaceFirstChar(Char::uppercaseChar)}"
            name to """
                Local::class.constructors.$predicate {
                    it.isAccessible = true
                    it.call(this@$name.apply {})
                    true
                }
            """
        }
        val snippets = invoking + linkedMapOf(
            "JavaCount" to """
                Local::class.java.declaredConstructors.count {
                    it.isAccessible = true
                    it.newInstance(this@JavaCount.apply {}) != null
                }
            """,
            "NamedParameter" to """
                Local::class.constructors.firstOrNull { handle ->
                    handle.isAccessible = true
                    handle.call(this@NamedParameter.apply {}) != null
                }
            """,
            "AnonymousFunction" to """
                Local::class.constructors.firstOrNull(fun(handle: KFunction<Local>): Boolean {
                    handle.isAccessible = true
                    return handle.call(this@AnonymousFunction.apply {}) != null
                })
            """,
            "OpaquePredicate" to """
                val chooser: (KFunction<Local>) -> Boolean = { handle ->
                    handle.isAccessible = true
                    handle.call(this@OpaquePredicate.apply {}) != null
                }
                Local::class.constructors.firstOrNull(chooser)
            """,
            "PassivePredicates" to """
                Local::class.constructors.firstOrNull { it.parameters.isEmpty() }
                Local::class.constructors.firstOrNull(fun(handle: KFunction<Local>) = handle.parameters.isEmpty())
                Local::class.java.declaredConstructors.count { it.parameterCount == 0 }
            """,
        )
        val cases = registries(
            snippets.mapValues { (_, snippet) -> "class Local { init { publish() } }\n${snippet.trimIndent()}" },
        )
        val code = """
            |import kotlin.reflect.KFunction
            |import kotlin.reflect.jvm.isAccessible
            |
            |var escaped: Any? = null
            |$cases
        """.trimMargin()
        registrationParameters(code) shouldBe predicates.associate { predicate ->
            "checkKotlin${predicate.replaceFirstChar(Char::uppercaseChar)}" to null
        } + mapOf(
            "checkJavaCount" to null,
            "checkNamedParameter" to null,
            "checkAnonymousFunction" to null,
            "checkOpaquePredicate" to null,
            "checkPassivePredicates" to setOf("initial"),
        )
    }

    @Test
    fun `only uses constructor handles in reachable predicate code`() {
        val invoke = "handle.isAccessible = true; handle.call(this@Registry.apply {})"
        val dormant = mapOf(
            "lambda" to "val unused = { $invoke }; true",
            "named function" to "fun unused() { $invoke }; true",
            "local class" to "class Unconstructed { init { $invoke } }; true",
            "alias captured in unused lambda" to """
                val alias = handle
                val unused = {
                    alias.isAccessible = true
                    alias.call(this@Registry.apply {})
                }
                true
            """.trimIndent(),
            "uncalled infix function" to """
                infix fun Int.go(x: Int) { $invoke }
                true
            """.trimIndent(),
            "inner class of an unconstructed local class" to """
                class Outer { inner class Inner { init { $invoke } } }
                true
            """.trimIndent(),
        )
        dormant.mapValues { (_, predicate) -> findingsAfterConstructorPredicate(predicate) } shouldBe
            dormant.mapValues { listOf("beforePublication") }

        val active = mapOf(
            "invoked lambda" to "val action = { $invoke }; action(); true",
            "invoked named function" to "fun action() { $invoke }; action(); true",
            "constructed local class" to "class Constructed { init { $invoke } }; Constructed(); true",
            "exported callback" to "Published.retained = { $invoke }; true",
            "infix call" to """
                infix fun Int.go(x: Int) { $invoke }
                1 go 2
                true
            """.trimIndent(),
            "operator invoke" to """
                operator fun Int.invoke() { $invoke }
                1()
                true
            """.trimIndent(),
            "operator destructuring" to """
                operator fun Int.component1(): Int { $invoke; return 0 }
                val (first) = 1
                first == 0
            """.trimIndent(),
            "inner class built outside its owner" to """
                class Outer { inner class Inner { init { $invoke } } }
                Outer().Inner()
                true
            """.trimIndent(),
            "inner class of an object literal" to """
                val holder = object { inner class Inner { init { $invoke } } }
                holder.Inner()
                true
            """.trimIndent(),
            "inner class of an owner that leaves its block" to """
                val outer = if (handle.parameters.isEmpty()) {
                    class Outer { inner class Inner { init { $invoke } } }
                    Outer()
                } else {
                    null
                }
                outer?.Inner()
                true
            """.trimIndent(),
        )
        active.mapValues { (_, predicate) -> findingsAfterConstructorPredicate(predicate) } shouldBe
            active.mapValues { listOf("beforePublication", "ranBeforeClear") }
    }

    @Test
    fun `requires reachable calls of local operators and infix functions`() {
        val invoke = "handle.isAccessible = true; handle.call(this@Registry.apply {})"
        val infix = "infix fun Int.go(x: Int) { $invoke }"
        val component = "operator fun Int.component1(): Int { $invoke; return 0 }"
        val delegate = "operator fun Int.getValue(thisRef: Any?, property: kotlin.reflect.KProperty<*>): Int " +
            "{ $invoke; return this }"
        val cycle = """
            $infix
            class Wrapper {
                fun first(n: Int) { if (n > 0) second(n - 1) else { 1 go 2 } }
                fun second(n: Int) { first(n) }
            }
        """.trimIndent()
        val dormant = mapOf(
            "uncalled invoke" to "operator fun Int.invoke() { $invoke }; true",
            "skipped component" to "$component; val (_) = 1; true",
            "unread delegate" to "$delegate; val kept by 1; true",
            "infix in uncalled named function" to "$infix; fun unused() { 1 go 2 }; true",
            "infix in uncalled lambda" to "$infix; val unused = { 1 go 2 }; true",
            "infix in uncalled alias" to "$infix; val unused = { 1 go 2 }; fun unusedCall() { unused() }; true",
            "unrelated infix overload" to """$infix; infix fun String.go(x: Int) {}; "a" go 2; true""",
            "cycle with no entry" to "$cycle\nWrapper(); true",
        )
        val active = mapOf(
            "read delegate" to "$delegate; val kept by 1; kept > 0",
            "infix through called function" to "$infix; fun used() { 1 go 2 }; used(); true",
            "infix through called lambda" to "$infix; val used = { 1 go 2 }; used(); true",
            "infix through a call chain" to "$infix; fun leaf() { 1 go 2 }; fun used() { leaf() }; used(); true",
            "cycle with entry" to "$cycle\nWrapper().second(2); true",
            "indexed operator" to "operator fun Int.get(index: Int): Int { $invoke; return index }; 1[0] == 0",
            "local delegate provider" to """
                operator fun Int.provideDelegate(thisRef: Any?, property: kotlin.reflect.KProperty<*>): Int {
                    $invoke
                    return this
                }
                operator fun Int.getValue(thisRef: Any?, property: kotlin.reflect.KProperty<*>): Int = this
                val kept by 1
                true
            """.trimIndent(),
        )
        dormant.mapValues { (_, predicate) -> findingsAfterConstructorPredicate(predicate) } shouldBe
            dormant.mapValues { listOf("beforePublication") }
        active.mapValues { (_, predicate) -> findingsAfterConstructorPredicate(predicate) } shouldBe
            active.mapValues { listOf("beforePublication", "ranBeforeClear") }
    }

    @Test
    fun `requires inner construction rather than just observing or constructing its owner`() {
        val invoke = "handle.isAccessible = true; handle.call(this@Registry.apply {})"
        val outer = "class Outer { inner class Inner { init { $invoke } } }"
        val privateInner = "private inner class Inner { init { $invoke } }"
        val dormant = mapOf(
            "class token metadata" to "$outer; Outer::class.simpleName != null",
            "only owner constructed" to "$outer; Outer(); true",
            "owner returned into unused local" to "$outer; val held = run { Outer() }; true",
            "unused private inner" to "class Outer { $privateInner }; Outer(); true",
            "unused object literal inner" to "val owner = object { inner class Inner { init { $invoke } } }; true",
            "dormant private caller" to
                "class Outer { $privateInner; private fun unused() { Inner() } }; Outer(); true",
            "kept but unused constructor reference" to "$outer; val inner = Outer()::Inner; true",
            "unread getter" to
                "class Outer { $privateInner; private val inner get() = Inner() }; Outer(); true",
            "unused secondary constructor" to
                "class Outer() { $privateInner; constructor(n: Int) : this() { Inner() } }; Outer(); true",
        )
        val active = mapOf(
            "owner initializer constructs private inner" to "class Outer { $privateInner; init { Inner() } }; Outer(); true",
            "used constructor reference" to "$outer; val inner = Outer()::Inner; inner(); true",
            "getter called during initialization" to
                "class Outer { $privateInner; private val inner get() = Inner(); init { inner } }; Outer(); true",
            "used secondary constructor" to
                "class Outer() { $privateInner; constructor(n: Int) : this() { Inner() } }; Outer(1); true",
            "reflectively constructed inner" to """
                $outer
                val inner = Outer.Inner::class.constructors.single()
                inner.isAccessible = true
                inner.call(Outer())
                true
            """.trimIndent(),
            "opaque owner escape" to "$outer; Published.retained = Outer(); true",
            "owner returned before escaping" to "$outer; Published.retained = run { Outer() }; true",
        )
        dormant.mapValues { (_, predicate) -> findingsAfterConstructorPredicate(predicate) } shouldBe
            dormant.mapValues { listOf("beforePublication") }
        active.mapValues { (_, predicate) -> findingsAfterConstructorPredicate(predicate) } shouldBe
            active.mapValues { listOf("beforePublication", "ranBeforeClear") }
    }

    @Test
    fun `checks wide infix predicates within the file visit budget`() {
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
        val file = compileContentForTest(code)
        val context = env.getContextForPaths(listOf(file))
        val rule = AvoidMutableCollections(TestConfig("allowPrivateAndLocal" to "true"))
        assertTimeoutPreemptively(Duration.ofSeconds(10)) { rule.visitFile(file, context) }
        rule.findings.mapNotNull { (it.entity.ktElement?.parent as? KtParameter)?.name } shouldBe
            listOf("beforePublication")
    }

    // Each scope that constructs the registry checks its initializers again. They share one index of receiver uses.
    @Test
    fun `checks many scopes of one registry within the file visit budget`() {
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
        val file = compileContentForTest(code)
        val context = env.getContextForPaths(listOf(file))
        val rule = AvoidMutableCollections(TestConfig("allowPrivateAndLocal" to "true"))
        assertTimeoutPreemptively(Duration.ofSeconds(10)) { rule.visitFile(file, context) }
        rule.findings.mapNotNull { (it.entity.ktElement?.parent as? KtParameter)?.name }.toSet() shouldBe
            setOf("beforePublication", "ranBeforeClear")
        rule.findings.size shouldBe 80
    }

    // A value that a member of an escaped owner returns is forwarded once for the escape of the owner's type, not once
    // for each allocation of it.
    @Test
    fun `follows values returned by a widely allocated escaped owner within the file visit budget`() {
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
        val file = compileContentForTest(code)
        val context = env.getContextForPaths(listOf(file))
        val rule = AvoidMutableCollections(TestConfig("allowPrivateAndLocal" to "true"))
        assertTimeoutPreemptively(Duration.ofSeconds(5)) { rule.visitFile(file, context) }
        rule.findings.mapNotNull { (it.entity.ktElement?.parent as? KtParameter)?.name } shouldBe
            listOf("beforePublication", "ranBeforeClear")
    }

    @Test
    fun `keeps anonymous functions dormant until they are called`() {
        val infix = "infix fun Int.go(x: Int) { $REFLECTIVE_CALL }"
        reachability(
            dormant = mapOf("unused anonymous function" to "$infix\nval unused = fun() { 1 go 2 }\ntrue"),
            active = mapOf("called anonymous function" to "$infix\nval used = fun() { 1 go 2 }\nused()\ntrue"),
        )
    }

    @Test
    fun `reaches members inherited from a local base class`() {
        val base = "open class Base {\nfun go() { $REFLECTIVE_CALL }\nval v: Int get() { $REFLECTIVE_CALL; return 0 }\n}"
        reachability(
            dormant = mapOf("only the subclass constructed" to "$base\nclass Impl : Base()\nImpl()\ntrue"),
            active = mapOf(
                "inherited function" to "$base\nclass Impl : Base()\nImpl().go()\ntrue",
                "inherited getter" to "$base\nclass Impl : Base()\nImpl().v >= 0",
                "escaping subclass" to "$base\nclass Impl : Base()\nPublished.retained = Impl()\ntrue",
            ),
        )
    }

    @Test
    fun `reaches overrides through their base declarations`() {
        val impl = "class Impl : Base() {\noverride fun go() { $REFLECTIVE_CALL }\n}"
        val hook = "class Hook : Base() {\noverride fun setup() { $REFLECTIVE_CALL }\n}"
        val fixture = Fixture(
            members = """
                abstract class TemplateBase {
                    init { setup() }
                    abstract fun setup()
                }
                interface HasName { val name: String }
            """.trimIndent(),
        )
        reachability(
            dormant = mapOf(
                "base member never called" to "open class Base { open fun go() {} }\n$impl\nImpl()\ntrue",
                "call on another instance" to "open class Base { open fun go() {} }\n$impl\nImpl()\nBase().go()\ntrue",
                "nonvirtual super call" to """
                    open class Base { open fun go() {} }
                    class Impl : Base() {
                        init { super.go() }
                        override fun go() { $REFLECTIVE_CALL }
                    }
                    Impl()
                    true
                """.trimIndent(),
                "Any method never called" to """
                    class Impl {
                        override fun toString(): String { $REFLECTIVE_CALL; return "" }
                    }
                    Impl()
                    true
                """.trimIndent(),
                "shadowed base body" to """
                    open class Base { open fun go() { $REFLECTIVE_CALL } }
                    class Impl : Base() { override fun go() {} }
                    Published.retained = Impl()
                    true
                """.trimIndent(),
            ),
            active = mapOf(
                "call through a local supertype" to
                    "open class Base { open fun go() {} }\n$impl\nval b: Base = Impl()\nb.go()\ntrue",
                "a local getter produces the receiver" to """
                    open class Base { open fun go() {} }
                    $impl
                    class Holder { val value: Base get() = Impl() }
                    Holder().value.go()
                    true
                """.trimIndent(),
                "local template method" to
                    "open class Base {\ninit { setup() }\nopen fun setup() {}\n}\n$hook\nHook()\ntrue",
                "non-local template method" to
                    "class Hook : TemplateBase() {\noverride fun setup() { $REFLECTIVE_CALL }\n}\nHook()\ntrue",
                "read through a non-local supertype" to """
                    class Named : HasName {
                        override val name: String get() { $REFLECTIVE_CALL; return "" }
                    }
                    val n: HasName = Named()
                    n.name.isEmpty()
                """.trimIndent(),
            ),
            fixture = fixture,
        )
    }

    @Test
    fun `dispatches calls through bounded generic receivers`() {
        val impl = "class Impl : Target, Marker { override fun go() { $REFLECTIVE_CALL } }"
        val start = "fun <T : Target> T.start() { this.go() }"
        val both = "fun <T> T.start() where T : Marker, T : Target { go() }"
        reachability(
            dormant = mapOf("uncalled extension" to "$impl\n$start\nImpl()\ntrue"),
            active = mapOf(
                "explicit this" to "$impl\n$start\nImpl().start()\ntrue",
                "implicit this" to "$impl\n${start.replace("this.go", "go")}\nImpl().start()\ntrue",
                "multiple bounds" to "$impl\n$both\nImpl().start()\ntrue",
                "chained bounds" to "$impl\nfun <T : Target, R : T> R.start() = go()\nImpl().start()\ntrue",
            ),
            fixture = Fixture(topLevel = "interface Target { fun go() }; interface Marker"),
        )
    }

    @Test
    fun `uses the selected implementation to dispatch a chained call`() {
        val impl = """
            class Impl : Target, Factory {
                override fun go() { $REFLECTIVE_CALL }
                override fun make(): Target = this
            }
        """.trimIndent()
        val external = """
            interface Target { fun go() }
            interface Factory { fun make(): Target }
            fun external(): Target = object : Target { override fun go() {} }
        """.trimIndent()
        reachability(
            dormant = mapOf(
                "external result" to "$impl\nImpl()\nexternal().go()\ntrue",
                "unchained result" to "$impl\nval f: Factory = Impl()\nf.make()\ntrue",
            ),
            active = mapOf(
                "interface dispatch" to "$impl\nval f: Factory = Impl()\nf.make().go()\ntrue",
                "direct dispatch" to "$impl\nImpl().make().go()\ntrue",
            ),
            fixture = Fixture(topLevel = external),
        )
    }

    @Test
    fun `resolves inherited implementations independent of supertype order`() {
        val base = "open class Base { fun go() {}; fun dormant() { $REFLECTIVE_CALL } }"
        val active = "open class Base { fun go() { $REFLECTIVE_CALL } }"
        reachability(
            dormant = mapOf(
                "class first" to "$base\nclass Impl : Base(), Contract\nImpl().go()\ntrue",
                "interface first" to "$base\nclass Impl : Contract, Base()\nImpl().go()\ntrue",
            ),
            active = mapOf(
                "class first" to "$active\nclass Impl : Base(), Contract\nImpl().go()\ntrue",
                "interface first" to "$active\nclass Impl : Contract, Base()\nImpl().go()\ntrue",
            ),
            fixture = Fixture(members = "interface Contract { fun go() }"),
        )
    }

    @Test
    fun `uses the supplied instance for an unbound reference`() {
        val hook = "class Hook : Target { override fun go() { $REFLECTIVE_CALL } }"
        val access = "class Prop : PropertyTarget { override val x: Int get() { $REFLECTIVE_CALL; return 0 } }"
        reachability(
            dormant = mapOf(
                "retained unbound function with no available instance" to
                    "$hook\nHook()\nPublished.retained = Target::go\ntrue",
                "retained unbound property with no available instance" to
                    "$access\nProp()\nPublished.retained = PropertyTarget::x\ntrue",
            ),
            active = mapOf(
                "function on supplied instance" to "$hook\nval ref = Target::go\nref(Hook())\ntrue",
                "getter on supplied instance" to "$access\nval ref = PropertyTarget::x\nref.get(Prop()) >= 0",
                "virtual call on object literal" to """
                    val target: Target = object : Target {
                        override fun go() { $REFLECTIVE_CALL }
                    }
                    target.go()
                    true
                """.trimIndent(),
            ),
            fixture = Fixture(topLevel = "interface Target { fun go() }\ninterface PropertyTarget { val x: Int }"),
        )
    }

    @Test
    fun `treats an owner that publishes itself as escaping`() {
        val fire = "fun fire() { $REFLECTIVE_CALL }"
        val inner = "inner class Inner { init { $REFLECTIVE_CALL } }"
        reachability(
            dormant = mapOf(
                "owner never escapes" to "class Hook {\n$fire\n}\nHook()\ntrue",
                "self-returning member never called" to "class Outer {\n$inner\nfun self(): Outer = this\n}\nOuter()\ntrue",
                "discarded self-return" to "class Hook { $fire; fun self() = this }\nHook().self()\ntrue",
                "self only stored on owner" to "class Hook { $fire; val self = this }\nHook()\ntrue",
                "self assigned to its own default field" to """
                    class Hook {
                        $fire
                        var self: Hook? = null
                        init { this.self = this }
                    }
                    Hook()
                    true
                """.trimIndent(),
                "passive inherited call" to """
                    open class Base { fun retain() {} }
                    class Impl : Base() { $fire }
                    Impl().retain()
                    true
                """.trimIndent(),
            ),
            active = mapOf(
                "owner publishes itself from init" to
                    "class Hook {\ninit { Published.retained = this }\n$fire\n}\nHook()\ntrue",
                "local extension stores its receiver" to
                    "class Outer {\n$fire\n}\nfun Outer.store() { Published.retained = this }\nOuter().store()\ntrue",
                "owner returned explicitly by a member" to
                    "class Hook { $fire; fun self(): Hook { return this } }\nPublished.retained = Hook().self()\ntrue",
                "owner returned by a member" to
                    "class Outer {\n$inner\nfun self(): Outer = this\n}\nPublished.retained = Outer().self()\ntrue",
                "implicit receiver passed to a scope function" to
                    "class Hook {\ninit { also { Published.retained = it } }\n$fire\n}\nHook()\ntrue",
                "inherited method publishes the concrete instance" to """
                    open class Base { fun retain() { Published.retained = this } }
                    class Impl : Base() { $fire }
                    Impl().retain()
                    true
                """.trimIndent(),
            ),
        )
    }

    @Test
    fun `follows a self field only on the storing receiver`() {
        val fire = "fun fire() { $REFLECTIVE_CALL }"
        val initialized = "class Hook { $fire; val self = this }"
        val assigned = "class Hook { $fire; var self: Hook? = null; init { self = this } }"
        val viaMethod = """
            class Hook {
                $fire
                var self: Hook? = null
                fun store() { self = this }
            }
            val receiver = Hook()
        """.trimIndent()
        reachability(
            dormant = mapOf(
                "discarded read" to "$initialized\nHook().self\ntrue",
                "discarded assigned field" to "$assigned\nHook().self\ntrue",
                "uncalled store" to "$viaMethod\nPublished.retained = receiver.self\ntrue",
                "read on another instance" to "$viaMethod\nreceiver.store()\nPublished.retained = Hook().self\ntrue",
            ),
            active = mapOf(
                "published initializer field" to "$initialized\nPublished.retained = Hook().self\ntrue",
                "published assigned field" to "$assigned\nPublished.retained = Hook().self\ntrue",
                "read on a stable alias of the storing instance" to
                    "$viaMethod\nval alias = receiver\nalias.store()\nPublished.retained = receiver.self\ntrue",
                "inherited self field" to
                    "open class Base { val self = this }\nclass Hook : Base() { $fire }\n" +
                    "Published.retained = Hook().self\ntrue",
            ),
        )
    }

    @Test
    fun `propagates self returns through wrappers and getter reads`() {
        val fire = "fun fire() { $REFLECTIVE_CALL }"
        val hook = "class Hook { $fire; fun self() = this }"
        val wrapper = "$hook\nfun obtain() = Hook().self()"
        val recursive = "$hook\nfun obtain(n: Int): Hook = if (n == 0) Hook().self() else obtain(n - 1)"
        val getter = "class Hook { $fire; val self: Hook get() = this }"
        val blockGetter = getter.replace("get() = this", "get() { return this }")
        reachability(
            dormant = mapOf(
                "discarded wrapper" to "$wrapper\nobtain()\ntrue",
                "discarded recursive wrapper" to "$recursive\nobtain(1)\ntrue",
                "retained only in dormant code" to
                    "$wrapper\nfun unused() { Published.retained = obtain() }\nobtain()\ntrue",
                "discarded getter" to "$getter\nHook().self\ntrue",
                "discarded block getter" to "$blockGetter\nHook().self\ntrue",
                "discarded bound property reference result" to "$getter\nval read = Hook()::self\nread.get()\ntrue",
            ),
            active = mapOf(
                "published wrapper" to "$wrapper\nPublished.retained = obtain()\ntrue",
                "published recursive wrapper" to "$recursive\nPublished.retained = obtain(1)\ntrue",
                "published getter" to "$getter\nPublished.retained = Hook().self\ntrue",
                "published block getter" to "$blockGetter\nPublished.retained = Hook().self\ntrue",
                "published bound property reference result" to
                    "$getter\nval read = Hook()::self\nPublished.retained = read.get()\ntrue",
            ),
        )
    }

    @Test
    fun `treats a construction with no visible instance as escaping`() {
        val outer = "class Outer {\ninner class Inner { init { $REFLECTIVE_CALL } }\nfun build() = Inner()\n}"
        reachability(
            dormant = mapOf("unused constructor reference" to "$outer\nval kept = ::Outer\ntrue"),
            active = mapOf(
                "published constructor reference" to "$outer\nPublished.retained = ::Outer\ntrue",
                "published reflective constructor" to
                    "$outer\nPublished.retained = Outer::class.constructors.single()\ntrue",
            ),
        )
    }

    @Test
    fun `treats non-local accessors and bound references on an owner as escaping`() {
        val inner = "inner class Inner { init { $REFLECTIVE_CALL } }"
        val outer = "class Outer {\nval size = 1\n$inner\n}"
        // A bound reference to an extension declared in a script crashes the script backend, so the non-local
        // callable here is a member of a non-local base class.
        val fixture = Fixture(
            members = "open class Keeper { fun keep(): Any { Published.retained = this; return this } }",
            topLevel = "val Any.kept: Any get() { Published.retained = this; return this }",
        )
        reachability(
            dormant = mapOf(
                "read of the owner's own property" to "$outer\nOuter().size > 0",
                "extension property on another value" to "$outer\nOuter()\n1.kept.hashCode() >= 0",
                "bound reference never invoked" to
                    "class Kept : Keeper() {\n$inner\n}\nval held = Kept()::keep\ntrue",
                "bound reference name only" to
                    "class Kept : Keeper() {\n$inner\n}\nval held = Kept()::keep\nheld.name.isNotEmpty()",
            ),
            active = mapOf(
                "extension property keeps the owner" to "$outer\nOuter().kept.hashCode() >= 0",
                "extension property read as a statement" to "$outer\nOuter().kept\ntrue",
                "bound reference to a non-local member" to
                    "class Kept : Keeper() {\n$inner\n}\nval kept = Kept()::keep\nkept()\ntrue",
                "bound reference published" to
                    "class Kept : Keeper() {\n$inner\n}\nPublished.retained = Kept()::keep\ntrue",
            ),
            fixture = fixture,
        )
    }

    @Test
    fun `reaches local operators from convention calls that do not resolve`() {
        val get = "operator fun Int.get(index: Int): Int { $REFLECTIVE_CALL; return index }"
        val plus = "operator fun Int.plus(other: String): Int { $REFLECTIVE_CALL; return 0 }"
        val missing = "val missing = MissingLibrary.create()"
        reachability(
            dormant = mapOf(
                "unused indexed operator" to "$get\n$missing\ntrue",
                "unused binary operator" to "$plus\n$missing\ntrue",
            ),
            active = mapOf(
                "unresolved indexed read" to "$get\n$missing\nmissing[0] == 0",
                "unresolved binary operator" to "$plus\n$missing\nmissing + \"\" == 0",
            ),
            fixture = Fixture(compiles = false),
        )
    }

    @Test
    fun `falls back only for the failed applicable convention`() {
        val next = "operator fun Int.next(): Int { $REFLECTIVE_CALL; return 0 }"
        val get = "operator fun Int.get(index: Int): Int { $REFLECTIVE_CALL; return index }"
        val set = "operator fun Int.set(index: Int, value: Int) { $REFLECTIVE_CALL }"
        val missing = "val missing = MissingLibrary.create()"
        val source = "class Source { operator fun iterator(): MissingIterator = MissingIterator() }"
        reachability(
            dormant = mapOf(
                "fully resolved loop" to "$next\nfor (ignored in listOf(1)) {}\ntrue",
                "read does not select indexed set" to "$set\n$missing\nmissing[0] == 0",
                "assignment does not select indexed get" to "$get\n$missing\nmissing[0] = 1\ntrue",
            ),
            active = mapOf(
                "loop iterator resolves and next fails" to "$next\n$source\nfor (ignored in Source()) {}\ntrue",
                "unresolved indexed get" to "$get\n$missing\nmissing[0] == 0",
                "unresolved indexed set" to "$set\n$missing\nmissing[0] = 1\ntrue",
            ),
            fixture = Fixture(compiles = false),
        )
    }

    @Test
    fun `includes inherited operators only when indexed binding needs fallback`() {
        val contracts = """
            interface Left
            interface Right
            class Both : Left, Right
            object RightOnly : Right
            interface Container {
                operator fun get(index: Left): Int
                operator fun get(index: Right): Int
            }
        """.trimIndent()
        val source = """
            class Source : Container {
                override fun get(index: Left): Int { $REFLECTIVE_CALL; return 0 }
                override fun get(index: Right): Int = 0
            }
        """.trimIndent()
        val ordinary = source.replace(" : Container", "").replace("override ", "")
        // Construct a candidate independently so the incomplete indexed receiver cannot expose the instance itself.
        val setup = "Source()\nval indexed: Source = MissingLibrary.create()"
        reachability(
            dormant = mapOf(
                "same-name non-operator" to "$ordinary\n$setup\nindexed[Both()] > 0",
                "resolved other overload" to "$source\n$setup\nindexed[RightOnly] > 0",
            ),
            active = mapOf("ambiguous read calls inherited operator" to "$source\n$setup\nindexed[Both()] > 0"),
            fixture = Fixture(topLevel = contracts, compiles = false),
        )
    }

    @Test
    fun `guards an unresolved delegated accessor by the operation that uses it`() {
        val get = "operator fun %s.getValue(owner: Any?, prop: kotlin.reflect.KProperty<*>): Int"
        val provider = "operator fun %s.provideDelegate(owner: Any?, prop: kotlin.reflect.KProperty<*>): Int"
        val setup = "class Source : Left, Right"
        val ambiguousGet = "$setup\n${get.format("Left")} { $REFLECTIVE_CALL; return 0 }\n" +
            "${get.format("Right")} = 0\nclass Holder { val v: Int by Source() }"
        val ambiguousProvider = "$setup\n${provider.format("Left")} { $REFLECTIVE_CALL; return 0 }\n" +
            "${provider.format("Right")} = 0\n${get.format("Int")} = 0"
        reachability(
            dormant = mapOf(
                "unread ambiguous getter" to "$ambiguousGet\nHolder()\ntrue",
                "unresolved reference leaves unrelated body dormant" to
                    "fun dormant() { $REFLECTIVE_CALL }\nval ref = ::missing\ntrue",
            ),
            active = mapOf(
                "read ambiguous getter" to "$ambiguousGet\nHolder().v == 0",
                "ambiguous provider" to "$ambiguousProvider\nval v: Int by Source()\ntrue",
            ),
            fixture = Fixture(members = "interface Left; interface Right", compiles = false),
        )
    }

    @Test
    fun `reaches a delegate operator through a property reference`() {
        val delegate = "operator fun Int.getValue(thisRef: Any?, property: kotlin.reflect.KProperty<*>): Int " +
            "{ $REFLECTIVE_CALL; return this }"
        val holder = "class Holder { val x by 1 }"
        reachability(
            dormant = mapOf("unused property reference" to "$delegate\n$holder\nval read = Holder()::x\ntrue"),
            active = mapOf("invoked property reference" to "$delegate\n$holder\nval read = Holder()::x\nread() > -1"),
        )
    }

    @Test
    fun `selects the delegate operation performed by a mutable property reference`() {
        val getter = "operator fun Int.getValue(owner: Any?, prop: kotlin.reflect.KProperty<*>): Int"
        val setter = "operator fun Int.setValue(owner: Any?, prop: kotlin.reflect.KProperty<*>, value: Int)"
        val setup = "class Holder { var x by 1 }\nval ref = Holder()::x"
        val publishesOnSet = "$getter = this\n$setter { $REFLECTIVE_CALL }\n$setup"
        val publishesOnGet = "$getter { $REFLECTIVE_CALL; return this }\n$setter {}\n$setup"
        reachability(
            dormant = mapOf(
                "explicit get" to "$publishesOnSet\nref.get() >= 0",
                "invoke" to "$publishesOnSet\nref() >= 0",
                "explicit set without get" to "$publishesOnGet\nref.set(2)\ntrue",
                "getter only used in a dormant function" to
                    "$publishesOnGet\nval reader = ref.getter\nfun unused() { reader() }\ntrue",
            ),
            active = mapOf(
                "explicit set" to "$publishesOnSet\nref.set(2)\ntrue",
                "read through the getter handle" to "$publishesOnGet\nval reader = ref.getter\nreader() >= 0",
                "published mutable handle" to "$publishesOnSet\nPublished.retained = ref\ntrue",
            ),
        )
    }

    @Test
    fun `dispatches default and delegated property accessors on the actual receiver`() {
        val getter = "get() { $REFLECTIVE_CALL; return 0 }"
        val default = "open class Base { open val x = 0 }\nclass Impl : Base() { override val x: Int $getter }"
        val delegate = "operator fun Int.getValue(owner: Any?, prop: kotlin.reflect.KProperty<*>): Int { " +
            "$REFLECTIVE_CALL; return this }"
        val delegated = "$delegate\nabstract class Base { abstract val x: Int }\n" +
            "class Impl : Base() { override val x by 1 }"
        val inherited = "open class Base { val x: Int $getter }"
        reachability(
            dormant = mapOf(
                "unread override of local default" to "$default\nImpl()\ntrue",
                "unread delegate override" to "$delegated\nImpl()\ntrue",
            ),
            active = mapOf(
                "read through local default descriptor" to "$default\nval b: Base = Impl()\nb.x >= 0",
                "delegated override through base type" to "$delegated\nval b: Base = Impl()\nb.x >= 0",
                "delegated override through bound base reference" to
                    "$delegated\nval b: Base = Impl()\nval ref = b::x\nref.get() >= 0",
                "inherited getter before interface" to "$inherited\nclass Impl : Base(), Contract\nImpl().x >= 0",
                "inherited getter after interface" to "$inherited\nclass Impl : Contract, Base()\nImpl().x >= 0",
            ),
            fixture = Fixture(members = "interface Contract { val x: Int }"),
        )
    }

    @Test
    fun `uses the invoked accessor and the delegate owner for receiver escape`() {
        val fire = "fun fire() { $REFLECTIVE_CALL }"
        val inherited = "class Hook : Keeper() { $fire }"
        reachability(
            dormant = mapOf(
                "write to default setter" to "$inherited\nHook().getterOnly = 1\ntrue",
                "read of default getter" to "$inherited\nHook().setterOnly == 0",
                "standard metadata" to "class Hook { $fire }\nHook().javaClass.simpleName.isNotEmpty()",
            ),
            active = mapOf(
                "external setter" to "$inherited\nHook().setterOnly = 1\ntrue",
                "external getter" to "$inherited\nHook().getterOnly == 0",
                "implicit extension getter" to "class Hook { init { kept }; $fire }\nHook()\ntrue",
                "escaping instance admits a visible custom setter" to """
                    open class Base { open var x = 0 }
                    class Hook : Base() {
                        override var x = 0
                            set(value) { $REFLECTIVE_CALL; field = value }
                    }
                    Published.retained = Hook()
                    true
                """.trimIndent(),
                "local delegate publishes its owner" to """
                    operator fun Int.getValue(thisRef: Any?, property: kotlin.reflect.KProperty<*>): Int {
                        Published.retained = thisRef
                        return 0
                    }
                    class Hook { val v by 1; $fire }
                    Hook().v == 0
                """.trimIndent(),
                "local delegated variable is read" to """
                    operator fun Int.getValue(thisRef: Any?, property: kotlin.reflect.KProperty<*>): Int {
                        $REFLECTIVE_CALL
                        return 0
                    }
                    val v: Int by 1
                    v == 0
                """.trimIndent(),
                "external delegate receives owner" to
                    "class Hook { val v by Delegate(); init { v }; $fire }\nHook()\ntrue",
            ),
            fixture = Fixture(
                members = """
                    open class Keeper {
                        var setterOnly = 0
                            set(value) { Published.retained = this; field = value }
                        var getterOnly = 0
                            get() { Published.retained = this; return field }
                    }
                    class Delegate {
                        operator fun getValue(thisRef: Any?, property: kotlin.reflect.KProperty<*>): Int {
                            Published.retained = thisRef
                            return 0
                        }
                    }
                """.trimIndent(),
                topLevel = "val Any.kept: Any get() { Published.retained = this; return this }",
            ),
        )
    }

    @Test
    fun `keeps a reflected class reachable when dormant carriers exhaust the budget`() {
        val uncalled = (1..70).joinToString("\n") { index -> "fun unused$index() {\n$REFLECTIVE_CALL\n}" }
        val code = constructionCode(
            """
                class Local { init { publish() } }
                val handles = Local::class.constructors
                handles.count { handle ->
                    $REFLECTIVE_CALL
                    $uncalled
                    true
                }
            """.trimIndent(),
            members = "",
        )
        val file = compileContentForTest(code)
        val context = env.getContextForPaths(listOf(file))
        val literal = file.collectDescendantsOfType<KtClassLiteralExpression>().single()
        val local = file.collectDescendantsOfType<KtClass>().single { it.name == "Local" }
        val publish = local.collectDescendantsOfType<KtCallExpression>().single()
        ReceiverValueUses(context).isInDormantCode(publish, literal) shouldBe false
    }

    @Test
    fun `keeps all-dormant reflection frontiers dormant when carriers exhaust the budget`() {
        val lookup = "token.java.kotlin.constructors.single().parameters.size"
        val many = List(35) { lookup }.joinToString("\n")
        val few = List(5) { lookup }.joinToString("\n")
        val setup = "class Reflected { init { $REFLECTIVE_CALL } }\nval token = Reflected::class"
        reachability(
            dormant = mapOf(
                "below budget" to "$setup\nfun unused() {\n$few\n}\ntrue",
                "all overflow carriers dormant" to "$setup\nfun unused() {\n$many\n}\ntrue",
            ),
            active = mapOf(
                "live overflow" to "$setup\n$many\ntrue",
                "late live construction" to
                    "$setup\nval late = token.constructors.single()\nlate.isAccessible = true\nlate.call(handle)\n" +
                    "fun unused() {\n$many\n}\ntrue",
            ),
        )
    }

    private fun reachability(
        dormant: Map<String, String>,
        active: Map<String, String>,
        fixture: Fixture = Fixture(),
    ) {
        dormant.mapValues { (_, predicate) -> findingsAfterConstructorPredicate(predicate, fixture = fixture) } shouldBe
            dormant.mapValues { listOf("beforePublication") }
        active.mapValues { (_, predicate) -> findingsAfterConstructorPredicate(predicate, fixture = fixture) } shouldBe
            active.mapValues { listOf("beforePublication", "ranBeforeClear") }
    }

    @Test
    fun `keeps constructor metadata passive in predicates`() {
        val kotlinPredicates = mapOf(
            "visibility" to "handle.visibility == kotlin.reflect.KVisibility.PUBLIC",
            "annotations" to "handle.annotations.isEmpty()",
            "wide passive predicate" to List(63) { "handle.parameters.isEmpty()" }.joinToString("\n"),
        )
        kotlinPredicates.mapValues { (_, predicate) -> findingsAfterConstructorPredicate(predicate) } shouldBe
            kotlinPredicates.mapValues { listOf("beforePublication") }

        val javaPredicates = mapOf("synthetic" to "handle.isSynthetic", "modifiers" to "handle.modifiers == 0")
        javaPredicates.mapValues { (_, predicate) ->
            findingsAfterConstructorPredicate(predicate, "val handles = Local::class.java.declaredConstructors")
        } shouldBe javaPredicates.mapValues { listOf("beforePublication") }

        findingsAfterConstructorPredicate("Published.retained = handle; true") shouldBe
            listOf("beforePublication", "ranBeforeClear")
        val chain = List(33) { ".java.kotlin" }.joinToString("")
        findingsAfterConstruction(
            "class Local { init { publish() } }\nLocal::class$chain.simpleName",
        ) shouldBe listOf("beforePublication", "ranBeforeClear")
    }

    @Test
    fun `runs member delegate providers when reflection constructs a local class`() {
        val snippets = linkedMapOf(
            "Direct" to """
                class Local { val v by 1 }
                Local()
            """,
            "Reflective" to """
                class Local { val v by 1 }
                ${reflectiveHandle()}
                constructor.call(this@Reflective.apply {})
            """,
            "Inherited" to """
                open class Base { val v by 1 }
                class Local : Base()
                ${reflectiveHandle()}
                constructor.call(this@Inherited.apply {})
            """,
            "Passive" to """
                class Local { val v by 1 }
                Local::class.simpleName
            """,
        )
        val cases = registries(snippets) { name ->
            """
            operator fun Int.provideDelegate(thisRef: Any?, property: KProperty<*>): ReadOnlyProperty<Any?, Int> {
                escaped = this@$name
                return ReadOnlyProperty { _, _ -> 0 }
            }
            """.trimIndent()
        }
        val code = """
            |import kotlin.properties.ReadOnlyProperty
            |import kotlin.reflect.KProperty
            |import kotlin.reflect.jvm.isAccessible
            |
            |var escaped: Any? = null
            |$cases
        """.trimMargin()
        registrationParameters(code) shouldBe mapOf(
            "checkDirect" to null,
            "checkReflective" to null,
            "checkInherited" to null,
            "checkPassive" to setOf("initial"),
        )
    }

    @Test
    fun `runs delegate accessors only when a reflectively built instance escapes`() {
        val snippets = linkedMapOf(
            "KeptDirect" to "Local()",
            "EscapingDirect" to "save(Local())",
            "KeptReflective" to "${reflectiveHandle()}\nconstructor.call(this@KeptReflective.apply {})",
            "EscapingReflective" to "${reflectiveHandle()}\nsave(constructor.call(this@EscapingReflective.apply {}))",
        ).mapValues { (_, construction) -> "class Local { val v by Holder() }\n$construction" }
        val cases = registries(snippets) { name ->
            """
            operator fun Holder.getValue(thisRef: Any?, property: KProperty<*>): Int {
                escaped = this@$name
                return 0
            }
            """.trimIndent()
        }
        val code = """
            |import kotlin.reflect.KProperty
            |import kotlin.reflect.jvm.isAccessible
            |
            |var escaped: Any? = null
            |fun save(value: Any) { escaped = value }
            |class Holder
            |$cases
        """.trimMargin()
        registrationParameters(code) shouldBe mapOf(
            "checkKeptDirect" to setOf("initial"),
            "checkEscapingDirect" to null,
            "checkKeptReflective" to setOf("initial"),
            "checkEscapingReflective" to null,
        )
    }

    @Test
    fun `result observations and dormant closures do not expose a constructed delegate`() {
        val members = """
            class Holder
            operator fun Holder.getValue(thisRef: Any?, property: kotlin.reflect.KProperty<*>): Int = publish()
        """.trimIndent()
        val constructor = "constructor.call(this@Registry.apply {})"
        val innerCapture = "class Outer { inner class Inner { init { Published.retained = result } } }"
        val observations = mapOf(
            "null on right" to "$constructor != null",
            "null on left" to "(null) == $constructor",
            "referential equality" to "$constructor !== null",
            "dormant result capture" to "val result = $constructor\nval unused = { Published.retained = result }",
            "capture in an inner class of an unconstructed local class" to
                "val result = $constructor\n$innerCapture",
            "capture in an inner class whose owner is only constructed" to
                "val result = $constructor\n$innerCapture\nOuter()",
            "capture in an unused operator" to
                "val result = $constructor\noperator fun Int.invoke() { Published.retained = result }",
            "capture in an infix function whose caller is unused" to
                "val result = $constructor\ninfix fun Int.go(x: Int) { Published.retained = result }" +
                    "\nfun unused() { 1 go 2 }",
        )
        observations.mapValues { (_, use) ->
            findingsAfterConstruction("class Local { val v by Holder() }\n${reflectiveHandle()}\n$use", members)
        } shouldBe observations.mapValues { listOf("beforePublication") }

        val localClass = """
            class Local {
                val v by Holder()
                override fun equals(other: Any?): Boolean = v == 0
                override fun hashCode(): Int = 0
            }
        """.trimIndent()
        val active = mapOf(
            "stored" to "Published.retained = $constructor",
            "non-null equality" to "$constructor == Any()",
            "capture in an inner class built outside its owner" to
                "val result = $constructor\n$innerCapture\nOuter().Inner()",
            "capture in a used operator" to
                "val result = $constructor\noperator fun Int.invoke() { Published.retained = result }\n1()",
            "capture in an infix function whose caller is used" to
                "val result = $constructor\ninfix fun Int.go(x: Int) { Published.retained = result }" +
                    "\nfun used() { 1 go 2 }\nused()",
        )
        active.mapValues { (_, use) ->
            findingsAfterConstruction("$localClass\n${reflectiveHandle()}\n$use", members)
        } shouldBe active.mapValues { listOf("beforePublication", "ranBeforeClear") }
    }

    @Test
    fun `a dormant reflective invocation cannot run a provider`() {
        val members = """
            operator fun Int.provideDelegate(
                thisRef: Any?,
                property: kotlin.reflect.KProperty<*>,
            ): kotlin.properties.ReadOnlyProperty<Any?, Int> {
                publish()
                return kotlin.properties.ReadOnlyProperty { _, _ -> 0 }
            }
        """.trimIndent()
        val body = """
            class Local { val v by 1 }
            ${reflectiveHandle()}
            val action = { constructor.call(this@Registry.apply {}) }
        """.trimIndent()
        findingsAfterConstruction(body, members) shouldBe listOf("beforePublication")
        findingsAfterConstruction("$body\naction()", members) shouldBe listOf("beforePublication", "ranBeforeClear")
    }

    @Test
    fun `scans wide delegation sites without spending an entry on each argument`() {
        findingsAfterConstruction(delegation(61)) shouldBe listOf("beforePublication")
        findingsAfterConstruction(delegation(62)) shouldBe listOf("beforePublication")
        findingsAfterConstruction(delegation(62, finalArgument = "publish()")) shouldBe
            listOf("beforePublication", "ranBeforeClear")
    }

    @Test
    fun `skips stored value expansion at passive scalar aliases`() {
        val chain = (1..4_000).joinToString("\n") { "private val b$it: Int = b${it - 1}" }
        val code = """
            |class Chained(var writer: (Int) -> Unit = { initial -> println(initial) }) {
            |    private val b0 = 1
            |$chain
            |    val token = b4000
            |}
            |fun chained() = Chained().apply { writer(0) }
        """.trimMargin()
        val file = compileContentForTest(code)
        val context = env.getContextForPaths(listOf(file))
        assertTimeoutPreemptively(Duration.ofSeconds(10)) {
            registrationParameters(file, context) shouldBe mapOf("chained" to setOf("initial"))
        }
    }

    @Test
    fun `finds the callback at the end of a long retained alias chain`() {
        val chain = (1..4_000).joinToString("\n") { "private val b$it: () -> Int = b${it - 1}" }
        val code = """
            |class Chained {
            |    private val b0: () -> Int = { 1 }
            |$chain
            |}
        """.trimMargin()
        val file = compileContentForTest(code)
        val context = env.getContextForPaths(listOf(file))
        val owner = file.declarations.filterIsInstance<KtClass>().single()
        val descriptor = checkNotNull(context[BindingContext.CLASS, owner])
        val properties = owner.declarations.filterIsInstance<KtProperty>()
        val first = properties.single { it.name == "b0" }
        val last = properties.single { it.name == "b4000" }
        val literal = (first.initializer as? KtLambdaExpression)?.functionLiteral
        val scanner = ReceiverExecution(
            context,
            checkNotNull(last.initializer),
            setOf(descriptor.original),
            ReceiverValueUses(context),
        )
        assertTimeoutPreemptively(Duration.ofSeconds(10)) {
            scanner.storedFunctions(last) shouldBe listOf(checkNotNull(literal))
        }
    }

    @Test
    fun `supplies the receiver of a lambda with receiver`() {
        val emit = "class Box\nfun Box.emit() {\n$REFLECTIVE_CALL\n}"
        reachability(
            dormant = mapOf("extension never called" to "$emit\nwith(Box()) { hashCode() }\ntrue"),
            active = mapOf(
                "implicit lambda receiver" to "$emit\nwith(Box()) { emit() }\ntrue",
                "labeled lambda receiver" to "$emit\nwith(Box()) { this@with.emit() }\ntrue",
                "member extension inside a builder" to """
                    class Hook {
                        fun MutableList<Int>.emit() { $REFLECTIVE_CALL }
                        fun fill(): List<Int> {
                            return buildList { emit() }
                        }
                    }
                    Hook().fill().isEmpty()
                """.trimIndent(),
            ),
        )
    }

    @Test
    fun `binds an outer receiver used inside an inner class to the outer instance`() {
        val fire = "fun fire() { $REFLECTIVE_CALL }"
        reachability(
            dormant = mapOf(
                "inner class never built" to "class Outer {\n$fire\ninner class Inner { init { fire() } }\n}\nOuter()\ntrue",
            ),
            active = mapOf(
                "implicit outer receiver" to
                    "class Outer {\n$fire\ninner class Inner { init { fire() } }\ninit { Inner() }\n}\nOuter()\ntrue",
                "labeled outer receiver" to
                    "class Outer {\n$fire\ninner class Inner { init { this@Outer.fire() } }\ninit { Inner() }\n}\n" +
                    "Outer()\ntrue",
                "inner member" to "class Outer {\n$fire\ninner class Inner { fun go() { fire() } }\n}\nOuter().Inner().go()\ntrue",
            ),
        )
    }

    @Test
    fun `uses the outer instance that built an inner instance`() {
        val outer = "open class Outer {\nopen fun go() {}\nINNER\n}\n" +
            "class Other : Outer() { override fun go() { $REFLECTIVE_CALL } }"
        val invoking = outer.replace("INNER", "inner class Inner { fun invokeOuter() { go() } }")
        val returning = outer.replace("INNER", "inner class Inner { fun owner(): Outer = this@Outer }")
        reachability(
            dormant = mapOf(
                "inner member calls the outer" to "$invoking\nOther()\nOuter().Inner().invokeOuter()\ntrue",
                "parenthesized inner receiver" to "$invoking\nOther()\n(Outer().Inner()).invokeOuter()\ntrue",
                "escaped inner returns the outer" to "$returning\nOther()\nPublished.retained = Outer().Inner()\ntrue",
            ),
            active = mapOf(
                "inner member calls the outer" to "$invoking\nOther().Inner().invokeOuter()\ntrue",
                "parenthesized inner receiver" to "$invoking\n(Other().Inner()).invokeOuter()\ntrue",
                "escaped inner returns the outer" to "$returning\nPublished.retained = Other().Inner()\ntrue",
            ),
        )
    }

    @Test
    fun `bounds outer receiver resolution for dormant inner allocations`() {
        val allocations = List(16) { "Inner()" }.joinToString("\n")
        val code = constructionCode(
            """
                class Local { init { publish() } }
                Local::class.constructors.count { handle ->
                    open class Outer {
                        open fun go() {}
                        inner class Inner {
                            private fun dormant() {
                                $allocations
                            }
                            fun invokeOuter() { go() }
                        }
                    }
                    class Other : Outer() { override fun go() { $REFLECTIVE_CALL } }
                    Other()
                    Outer().Inner().invokeOuter()
                    true
                }
            """.trimIndent(),
            members = "",
        )
        val file = compileContentForTest(code)
        val context = env.getContextForPaths(listOf(file))
        val rule = AvoidMutableCollections(TestConfig("allowPrivateAndLocal" to "true"))
        assertTimeoutPreemptively(Duration.ofSeconds(5)) { rule.visitFile(file, context) }
        rule.findings.mapNotNull { (it.entity.ktElement?.parent as? KtParameter)?.name } shouldBe
            listOf("beforePublication")
    }

    @Test
    fun `passes the outer receiver into inner allocations made by a live inner member`() {
        val types = """
            open class Outer {
                open fun go() {}
                inner class Inner {
                    fun invokeOuter() { go() }
                    fun buildAndInvoke() { Inner().invokeOuter() }
                }
            }
            class Other : Outer() { override fun go() { $REFLECTIVE_CALL } }
        """.trimIndent()
        reachability(
            dormant = mapOf("unrelated outer" to "$types\nOther()\nOuter().Inner().buildAndInvoke()\ntrue"),
            active = mapOf("actual outer" to "$types\nOther().Inner().buildAndInvoke()\ntrue"),
        )
    }

    @Test
    fun `dispatches on instances forwarded through branches and scope results`() {
        val types = "open class Base { open fun go() {} }\nclass Impl : Base() { override fun go() { $REFLECTIVE_CALL } }"
        val flag = "val flag = handle.parameters.isEmpty()"
        reachability(
            dormant = mapOf(
                "branches only build the base" to
                    "$types\n$flag\nImpl()\nval b: Base = if (flag) Base() else Base()\nb.go()\ntrue",
            ),
            active = mapOf(
                "if branch" to "$types\n$flag\nval b: Base = if (flag) Impl() else Base()\nb.go()\ntrue",
                "when branch" to "$types\n$flag\nval b: Base = when {\nflag -> Impl()\nelse -> Base()\n}\nb.go()\ntrue",
                "elvis" to "$types\nval maybe: Base? = null\nval b: Base = maybe ?: Impl()\nb.go()\ntrue",
                "let result" to "$types\nval b: Base = 1.let { Impl() }\nb.go()\ntrue",
            ),
        )
    }

    @Test
    fun `keeps the implicit receiver of a reference bound to this`() {
        val members = "fun helper() { $REFLECTIVE_CALL }\nfun fire(n: Int) { helper() }"
        reachability(
            dormant = mapOf("reference never invoked" to "class Hook {\n$members\ninit { val r = ::fire }\n}\nHook()\ntrue"),
            active = mapOf(
                "invoked bound reference" to "class Hook {\n$members\ninit {\nval r = ::fire\nr(1)\n}\n}\nHook()\ntrue",
                "reference passed to let" to "class Hook {\n$members\ninit { 1.let(::fire) }\n}\nHook()\ntrue",
            ),
        )
    }

    @Test
    fun `follows a private self field read inside a member`() {
        val hook = "class Hook {\nfun fire() { $REFLECTIVE_CALL }\nprivate val self = this\nfun leak() { Published.retained = self }\n}"
        reachability(
            dormant = mapOf("leak never called" to "$hook\nHook()\ntrue"),
            active = mapOf("leak called" to "$hook\nHook().leak()\ntrue"),
        )
    }

    @Test
    fun `treats an owner returned from a getter or anonymous function as escaping`() {
        val fire = "fun fire() { $REFLECTIVE_CALL }"
        reachability(
            dormant = mapOf(
                "anonymous function never called" to
                    "class Hook {\n$fire\ninit {\nval f = fun(): Hook { return this }\n}\n}\nHook()\ntrue",
            ),
            active = mapOf(
                "block getter inside a local function" to """
                    fun scope() {
                        class Hook {
                            $fire
                            val me: Hook get() { return this }
                        }
                        Published.retained = Hook().me
                    }
                    scope()
                    true
                """.trimIndent(),
                "anonymous function result" to """
                    class Hook {
                        $fire
                        init {
                            val f = fun(): Hook { return this }
                            Published.retained = f()
                        }
                    }
                    Hook()
                    true
                """.trimIndent(),
            ),
        )
    }

    @Test
    fun `keeps standard delegates from exposing their owner`() {
        val fire = "fun fire() { $REFLECTIVE_CALL }"
        val observable = "kotlin.properties.Delegates.observable(0) { _, _, _ -> }"
        reachability(
            dormant = mapOf(
                "lazy" to "class Hook { val v by lazy { 1 }; $fire }\nHook().v == 1",
                "map" to "class Hook { val v: Int by mapOf(\"v\" to 1); $fire }\nHook().v == 1",
                "observable" to "class Hook { var v: Int by $observable; $fire }\nval h = Hook()\nh.v = 1\nh.v == 1",
                "not null" to
                    "class Hook { var v: Int by kotlin.properties.Delegates.notNull(); $fire }\nval h = Hook()\nh.v = 1\n" +
                    "h.v == 1",
            ),
            active = mapOf("custom delegate keeps the owner" to "class Hook { val v by Delegate(); $fire }\nHook().v == 0"),
            fixture = Fixture(
                topLevel = """
                    class Delegate {
                        operator fun getValue(thisRef: Any?, property: kotlin.reflect.KProperty<*>): Int {
                            Published.retained = thisRef
                            return 0
                        }
                    }
                """.trimIndent(),
            ),
        )
    }

    @Test
    fun `checks the delegate that a provider supplies in place of a standard one`() {
        val fire = "fun fire() { $REFLECTIVE_CALL }"
        val notNull = "kotlin.properties.Delegates.notNull"
        // The local provider ignores the owner, but the delegate it returns keeps it.
        val provider = """
            operator fun kotlin.properties.ReadWriteProperty<Any?, Int>.provideDelegate(
                thisRef: Any?,
                property: kotlin.reflect.KProperty<*>,
            ): kotlin.properties.ReadWriteProperty<Any?, Int> = Keeper()
        """.trimIndent()
        val keeper = """
            class Keeper : kotlin.properties.ReadWriteProperty<Any?, Int> {
                override fun getValue(thisRef: Any?, property: kotlin.reflect.KProperty<*>): Int {
                    Published.retained = thisRef
                    return 0
                }
                override fun setValue(thisRef: Any?, property: kotlin.reflect.KProperty<*>, value: Int) {}
            }
        """.trimIndent()
        val hook = "class Hook { var v: Int by $notNull<Int>(); $fire }\nval h = Hook()"
        val passThrough = provider.replace("= Keeper()", "= this")
        val fresh = provider.replace(
            "= Keeper()",
            "{ val standard = $notNull<Int>(); return if (thisRef == null) this else standard }",
        )
        reachability(
            dormant = mapOf(
                "provider does not apply" to
                    "$provider\nclass Hook { var v: String by $notNull<String>(); $fire }\nval h = Hook()\n" +
                    "h.v = \"\"\nh.v.isEmpty()",
                "provided setter is passive" to "$provider\n$hook\nh.v = 1\ntrue",
                "provider returns the original delegate" to "$passThrough\n$hook\nh.v = 1\nh.v == 1",
                "provider returns standard delegates from either branch" to "$fresh\n$hook\nh.v = 1\nh.v == 1",
            ),
            active = mapOf(
                "provided getter publishes the owner" to "$provider\n$hook\nh.v == 0",
                "provider itself publishes the owner" to
                    "${passThrough.replace("= this", "{ Published.retained = thisRef; return this }")}\n$hook\ntrue",
            ),
            fixture = Fixture(topLevel = keeper),
        )
    }

    @Test
    fun `keeps comparisons with null passive`() {
        val fire = "fun fire() { $REFLECTIVE_CALL }"
        val equals = "override fun equals(other: Any?): Boolean { $REFLECTIVE_CALL; return false }"
        reachability(
            dormant = mapOf(
                "inequality with null" to "class Hook { $fire }\nval h: Hook? = Hook()\nh != null",
                "equality with null" to "class Hook { $fire }\nval h: Hook? = Hook()\nh == null",
                "null check skips a local equals" to "class Hook { $equals }\nval h: Hook? = Hook()\nh != null",
            ),
            active = mapOf("local equals override" to "class Hook { $equals }\nval h = Hook()\nh == Published.retained"),
        )
    }

    @Test
    fun `follows calls that resolve with argument errors`() {
        val fire = "fun fire() { $REFLECTIVE_CALL }"
        val local = "fun localFun(x: Int) {\n$REFLECTIVE_CALL\n}"
        reachability(
            dormant = mapOf(
                "local function never called" to "$local\ntrue",
                "receiver never passed" to "class Hook { $fire }\nHook()\ntrue",
            ),
            active = mapOf(
                "local function with a bad argument" to "$local\nlocalFun(\"bad\")\ntrue",
                "external extension with a bad argument" to "class Hook { $fire }\nHook().externalExt(\"bad\")\ntrue",
            ),
            fixture = Fixture(topLevel = "fun Any.externalExt(x: Int) {}", compiles = false),
        )
    }

    @Test
    fun `treats a receiver bound into an unresolved reference as escaping`() {
        val hook = "class Hook { fun fire() { $REFLECTIVE_CALL } }"
        reachability(
            dormant = mapOf("unbound unresolved reference" to "$hook\nHook()\nval ref = ::missing\ntrue"),
            active = mapOf("bound unresolved reference" to "$hook\nPublished.retained = Hook()::missing\ntrue"),
            fixture = Fixture(compiles = false),
        )
    }

    @Test
    fun `runs delegated member operators when their owner escapes`() {
        val delegate = "operator fun Int.getValue(owner: Any?, prop: kotlin.reflect.KProperty<*>): Int " +
            "{ $REFLECTIVE_CALL; return this }"
        reachability(
            dormant = mapOf("owner kept local" to "$delegate\nclass Holder { val v by 1 }\nHolder()\ntrue"),
            active = mapOf("owner escapes" to "$delegate\nclass Holder { val v by 1 }\nPublished.retained = Holder()\ntrue"),
        )
        val get = "operator fun %s.getValue(owner: Any?, prop: kotlin.reflect.KProperty<*>): Int"
        val ambiguous = "class Source : Left, Right\n${get.format("Left")} { $REFLECTIVE_CALL; return 0 }\n" +
            "${get.format("Right")} = 0\nclass Holder { val v: Int by Source() }"
        reachability(
            dormant = mapOf("unresolved delegate on a local owner" to "$ambiguous\nHolder()\ntrue"),
            active = mapOf("unresolved delegate on an escaping owner" to "$ambiguous\nPublished.retained = Holder()\ntrue"),
            fixture = Fixture(members = "interface Left; interface Right", compiles = false),
        )
    }

    @Test
    fun `treats an owner returned through an untracked call as escaping`() {
        val fire = "fun fire() { $REFLECTIVE_CALL }"
        reachability(
            dormant = mapOf(
                "template returns another value" to "class Hook : SelfBase() {\noverride fun self(): Any = 1\n$fire\n}\nHook()\ntrue",
            ),
            active = mapOf(
                "template returns the owner" to "class Hook : SelfBase() {\noverride fun self(): Any = this\n$fire\n}\nHook()\ntrue",
            ),
            fixture = Fixture(topLevel = "abstract class SelfBase {\ninit { Published.retained = self() }\nabstract fun self(): Any\n}"),
        )
        val source = """
            class Source {
                operator fun plus(other: Left): Int { helper(); return 0 }
                operator fun plus(other: Right): Int = 0
                fun helper() { $REFLECTIVE_CALL }
            }
            Source()
            val operand: Source = MissingLibrary.create()
        """.trimIndent()
        reachability(
            dormant = mapOf("resolved other overload" to "$source\noperand + RightOnly > 0"),
            active = mapOf("fallback operator uses its receiver" to "$source\noperand + Both() > 0"),
            fixture = Fixture(
                topLevel = "interface Left\ninterface Right\nclass Both : Left, Right\nobject RightOnly : Right",
                compiles = false,
            ),
        )
    }

    @Test
    fun `tolerates a delegated property with no delegate expression`() {
        val hook = "class Hook { fun fire() { $REFLECTIVE_CALL } }"
        reachability(
            dormant = mapOf("incomplete delegate" to "class Holder { val x: Int by }\n$hook\nHook()\ntrue"),
            active = mapOf("incomplete delegate before an escape" to "class Holder { val x: Int by }\n$hook\nPublished.retained = Hook()\ntrue"),
            fixture = Fixture(compiles = false),
        )
    }

    @Test
    fun `follows values that members of an escaped owner return`() {
        val made = "object : Target { override fun go() { $REFLECTIVE_CALL } }"
        val escape = "Published.retained = Holder()\ntrue"
        reachability(
            dormant = mapOf(
                "owner kept local" to "class Holder {\nfun make(): Target = $made\n}\nHolder()\ntrue",
                "private member never called" to "class Holder {\nprivate fun make(): Target = $made\n}\n$escape",
            ),
            active = mapOf(
                "function result" to "class Holder {\nfun make(): Target = $made\n}\n$escape",
                "getter result" to "class Holder {\nval made: Target get() = $made\n}\n$escape",
                "result of a private helper" to
                    "class Holder {\nfun make(): Target = build()\nprivate fun build(): Target = $made\n}\n$escape",
            ),
            fixture = Fixture(topLevel = "interface Target { fun go() }"),
        )
    }

    @Test
    fun `does not call protected members of an escaped owner from outside`() {
        val made = "object : Target { override fun go() { $REFLECTIVE_CALL } }"
        val escape = "Published.retained = Holder()\ntrue"
        val maker = "abstract class Maker {\nprotected abstract fun make(): Target\nfun use() = make().go()\n}"
        reachability(
            dormant = mapOf(
                "protected function result" to "class Holder {\nprotected fun hidden(): Target = $made\n}\n$escape",
                "protected getter result" to "class Holder {\nprotected val made: Target get() = $made\n}\n$escape",
                "protected function of an open owner" to
                    "open class Holder {\nprotected fun hidden(): Target = $made\n}\n$escape",
                "protected body" to "class Holder {\nprotected fun hidden() { $REFLECTIVE_CALL }\n}\n$escape",
            ),
            active = mapOf(
                "public wrapper" to
                    "class Holder {\nfun exposed(): Target = hidden()\nprotected fun hidden(): Target = $made\n}\n$escape",
                "protected override of an external member" to
                    "class Holder : Maker() {\noverride fun make(): Target = $made\n}\n$escape",
            ),
            fixture = Fixture(topLevel = "interface Target { fun go() }\n$maker"),
        )
    }

    @Test
    fun `follows values returned to untracked callers`() {
        val made = "object : Target { override fun go() { $REFLECTIVE_CALL } }"
        val factory = """
            interface Target { fun go() }
            object Fixed : Target { override fun go() {} }
            abstract class Factory {
                abstract fun create(): Target
                init { Published.retained = create() }
            }
        """.trimIndent()
        reachability(
            dormant = mapOf(
                "template returns an external value" to
                    "class Impl : Factory() {\noverride fun create(): Target = Fixed\nfun other(): Target = $made\n}\n" +
                    "Impl()\ntrue",
                "anonymous function never called" to "val f = fun(): Target = $made\ntrue",
            ),
            active = mapOf(
                "template returns a local object" to "class Impl : Factory() {\noverride fun create(): Target = $made\n}\nImpl()\ntrue",
                "anonymous function result" to "val f = fun(): Target = $made\nPublished.retained = f()\ntrue",
            ),
            fixture = Fixture(topLevel = factory),
        )
        val holder = "class Holder {\nfun make(): Target = $made\n}\nHolder()"
        reachability(
            dormant = mapOf("member never referenced" to "$holder\ntrue"),
            active = mapOf("unresolved call of a member" to "$holder\nmake()\ntrue"),
            fixture = Fixture(topLevel = "interface Target { fun go() }", compiles = false),
        )
    }

    @Test
    fun `dispatches member results in lambdas with receivers and unresolved bodies`() {
        val impl = "class Impl : Target { override fun go() { $REFLECTIVE_CALL } }"
        val hook = "$impl\nclass Hook {\nfun make(): Target = Impl()\n}\nfun Hook.runOn(block: Hook.() -> Unit) = block()\n" +
            "val h = Hook()\nh.make()"
        reachability(
            dormant = mapOf("result never dispatched" to "$hook\nh.runOn { make() }\ntrue"),
            active = mapOf("lambda with receiver" to "$hook\nh.runOn { make().go() }\ntrue"),
            fixture = Fixture(topLevel = "interface Target { fun go() }"),
        )
        val relay = "$impl\nclass Hook {\nfun make(): Target = Impl()\nfun relay() { make().go() }\n}\nHook().make()"
        reachability(
            dormant = mapOf("body never referenced" to "$relay\ntrue"),
            active = mapOf("body run by an unresolved call" to "$relay\nrelay()\ntrue"),
            fixture = Fixture(topLevel = "interface Target { fun go() }", compiles = false),
        )
    }

    @Test
    fun `keeps a cast's type when dispatching on it`() {
        val hook = "class Hook\nfun Hook.helper() {\n$REFLECTIVE_CALL\n}\nfun Hook.go() {\nhelper()\n}"
        reachability(
            dormant = mapOf("cast never dispatched" to "$hook\nval h = identity(Hook()) as Hook\nh.hashCode()\ntrue"),
            active = mapOf(
                "cast" to "$hook\nval h = identity(Hook()) as Hook\nh.go()\ntrue",
                "safe cast" to "$hook\nval h = identity(Hook()) as? Hook\nh?.go()\ntrue",
                "parenthesized cast" to "$hook\n(identity(Hook()) as Hook).go()\ntrue",
            ),
            fixture = Fixture(topLevel = "fun identity(x: Any): Any = x"),
        )
    }

    @Test
    fun `passes on only the operand instances that a cast accepts`() {
        val types = "class A : Target { override fun go() {} }\nclass B : Target { override fun go() { $REFLECTIVE_CALL } }"
        reachability(
            dormant = mapOf(
                "upcast keeps the operand's instance" to "$types\nval a = A() as Target\nB()\na.go()\ntrue",
                "declared type wider than the cast" to "$types\nval a: Target = identity(A()) as A\nB()\na.go()\ntrue",
            ),
            active = mapOf(
                "upcast of the reporting type" to "$types\nval a = B() as Target\na.go()\ntrue",
                "narrowing cast to the reporting type" to "$types\nval a: Target = identity(B()) as B\na.go()\ntrue",
            ),
            fixture = Fixture(topLevel = "interface Target { fun go() }\nfun identity(x: Any): Any = x"),
        )
        val candidate = """
            open class Base { open fun go() {} }
            class Selected : Base()
            class Sibling : Base() { override fun go() { $REFLECTIVE_CALL } }
            val flag = handle.parameters.isEmpty()
            val candidate: Base = if (flag) Selected() else Sibling()
        """.trimIndent()
        reachability(
            dormant = mapOf(
                "failed safe cast" to "$candidate\nval selected = candidate as? Selected\nselected?.go()\ntrue",
                "failed cast to the reporting type" to "$candidate\nSibling()\nval base: Base = Selected()\n(base as? Sibling)?.go()\ntrue",
                "failed cast through a value join" to "$candidate\nSibling()\nval base: Base = Selected()\n" +
                    "val result = if (flag) (base as? Sibling) else (base as? Sibling)\nresult?.go()\ntrue",
                "scope on a failed safe cast" to "$candidate\nval base: Base = Selected()\n" +
                    "(base as? Sibling)?.let { $REFLECTIVE_CALL }\ntrue",
            ),
            active = mapOf(
                "successful safe cast" to "$candidate\nval sibling = candidate as? Sibling\nsibling?.go()\ntrue",
                "elvis retains a reachable alternative" to "$candidate\nval base: Base = Selected()\n" +
                    "((base as? Sibling) ?: Sibling()).go()\ntrue",
                "ordinary nullable extension receives the failed cast result" to
                    "$candidate\nval base: Base = Selected()\n(base as? Sibling).let { $REFLECTIVE_CALL }\ntrue",
            ),
        )
    }

    @Test
    fun `runs nullable-receiver extension references on a failed safe cast`() {
        // A local class here captures the registry's type parameter, so a type on the left of `::` is top-level.
        val setup = """
            class Selected : Base()
            fun Sibling?.ext() {
                $REFLECTIVE_CALL
            }
            val base: Base = Selected()
        """.trimIndent()
        reachability(
            dormant = mapOf(
                "safe scope call skips the reference" to "$setup\n(base as? Sibling)?.let(Sibling?::ext)\ntrue",
                "bound reference never invoked" to "$setup\nval f = (base as? Sibling)::ext\ntrue",
            ),
            active = mapOf(
                "bound reference" to "$setup\nval f = (base as? Sibling)::ext\nf()\ntrue",
                "scope call passes null" to "$setup\n(base as? Sibling).let(Sibling?::ext)\ntrue",
                "invoked handle receives null" to "$setup\nval f = Sibling?::ext\nf(base as? Sibling)\ntrue",
            ),
            fixture = Fixture(topLevel = "open class Base\nclass Sibling : Base()"),
        )
    }

    @Test
    fun `keeps nullable extensions dormant when their receiver throws`() {
        val setup = """
            class Selected : Base()
            fun Sibling?.ext() { $REFLECTIVE_CALL }
            val base: Base = Selected()
        """.trimIndent()
        reachability(
            dormant = mapOf(
                "hard cast" to "$setup\nval f = (base as Sibling)::ext\nf()\ntrue",
                "throwing unbound cast" to "$setup\nval f = Sibling?::ext\nf(base as Sibling)\ntrue",
                "throwing ordinary call" to "$setup\n(base as Sibling).ext()\ntrue",
                "not null assertion" to "$setup\nval f = ((base as? Sibling)!!)::ext\nf()\ntrue",
            ),
            active = mapOf(
                "nullable cast accepts null" to "$setup\nval f = (null as Sibling?)::ext\nf()\ntrue",
                "skipped safe call returns null" to
                    "$setup\nval skipped = (base as? Sibling)?.let { Sibling() }\nval f = skipped::ext\nf()\ntrue",
            ),
            fixture = Fixture(topLevel = "open class Base\nclass Sibling : Base()"),
        )
    }

    @Test
    fun `preserves exposed narrowing with or without an unresolved external superclass`() {
        val body = """
            class Hook : Broken(), Marker
            fun Marker.go() {
                fun Marker.helper() { $REFLECTIVE_CALL }
                this.helper()
            }
            Published.retained = Hook()
            val value: Broken = read()
            (value as? Marker)?.go()
            true
        """.trimIndent()
        val topLevel = "open class Broken : Missing()\ninterface Marker\nfun read(): Broken = Published.retained as Broken"
        val expected = listOf("beforePublication", "ranBeforeClear")
        findingsAfterConstructorPredicate(body, fixture = Fixture(topLevel = topLevel, compiles = false)) shouldBe expected
        findingsAfterConstructorPredicate(body, fixture = Fixture(topLevel = "open class Missing\n$topLevel")) shouldBe
            expected
    }

    @Test
    fun `keeps an incompatible final target dormant despite incomplete ancestry`() {
        val body = """
            class Selected : Missing()
            val x: Any = Selected()
            (x as? FinalTarget)?.let { $REFLECTIVE_CALL }
            true
        """.trimIndent()
        reachability(
            dormant = mapOf("final target is impossible" to body),
            active = emptyMap(),
            fixture = Fixture(topLevel = "class FinalTarget", compiles = false),
        )
    }

    @Test
    fun `skips a property reference on a failed safe cast only`() {
        val setup = """
            class Selected
            class Implemented : Slot {
                override val x: Int
                    get() {
                        $REFLECTIVE_CALL
                        return 1
                    }
            }
        """.trimIndent()
        val use = "(value as? Slot)?.let(Slot::x)\ntrue"
        reachability(
            dormant = mapOf("safe call skipped" to "$setup\nval value: Any = Selected()\n$use"),
            active = mapOf("getter ran" to "$setup\nval value: Any = Implemented()\n$use"),
            fixture = Fixture(topLevel = "interface Slot { val x: Int }"),
        )
    }

    @Test
    fun `keeps a null extension receiver out of a nested safe scope`() {
        val setup = """
            class Selected : Base()
            fun Sibling?.ext() {
                this?.let { $REFLECTIVE_CALL }
            }
            val base: Base = Selected()
        """.trimIndent()
        reachability(
            dormant = mapOf(
                "bound" to "$setup\nval f = (base as? Sibling)::ext\nf()\ntrue",
                "unbound" to "$setup\n(base as? Sibling).let(Sibling?::ext)\ntrue",
            ),
            active = mapOf(
                "actual non-null receiver" to "$setup\nval f = Sibling()::ext\nf()\ntrue",
            ),
            fixture = Fixture(topLevel = "open class Base\nclass Sibling : Base()"),
        )
    }

    @Test
    fun `skips references only at safe call uses that do not run`() {
        val setup = """
            class Selected : Base()
            fun Sibling?.ext(candidate: Sibling): Boolean {
                $REFLECTIVE_CALL
                return true
            }
            val base: Base = Selected()
            val absent = base as? Sibling
        """.trimIndent()
        reachability(
            dormant = mapOf(
                "takeIf argument" to "$setup\nabsent?.takeIf(absent::ext)\ntrue",
                "conditional argument" to "$setup\nabsent?.let(if (handle.parameters.isEmpty()) " +
                    "absent::ext else absent::ext)\ntrue",
                "member argument" to "$setup\nabsent?.consume(absent::ext)\ntrue",
            ),
            active = mapOf(
                "same reference has a reachable use" to
                    "$setup\nval f = absent::ext\nabsent?.consume(f)\nSibling().consume(f)\ntrue",
            ),
            fixture = Fixture(
                topLevel = "open class Base\nclass Sibling : Base() { " +
                    "fun consume(predicate: (Sibling) -> Boolean) = predicate(this) }",
            ),
        )
    }

    @Test
    fun `recognizes a safe call on class this when starting inside a local member`() {
        val file = compileContentForTest(
            """
            fun origin() {}
            fun report() {}
            fun host() {
                class Owner {
                    fun probe() {
                        origin()
                        val self = this
                        self?.let { report() }
                    }
                }
            }
            """.trimIndent(),
        )
        val context = env.getContextForPaths(listOf(file))
        val calls = file.collectDescendantsOfType<KtCallExpression>()
        val origin = calls.single { it.calleeExpression?.text == "origin" }
        val report = calls.single { it.calleeExpression?.text == "report" }
        ReceiverValueUses(context).isInDormantCode(report, origin) shouldBe false
    }

    @Test
    fun `keeps callbacks dormant when the receiver of an ordinary call throws`() {
        val setup = """
            class Selected : Base()
            fun Sibling.ext(candidate: Sibling): Boolean {
                $REFLECTIVE_CALL
                return true
            }
            val base: Base = Selected()
        """.trimIndent()
        reachability(
            dormant = mapOf(
                "hard cast lambda" to "$setup\n(base as Sibling).let { $REFLECTIVE_CALL }\ntrue",
                "not null assertion lambda" to "$setup\n(base as? Sibling)!!.apply { $REFLECTIVE_CALL }\ntrue",
                "hard cast scope reference" to "$setup\n(base as Sibling).let(Sibling()::ext)\ntrue",
                "hard cast argument reference" to "$setup\n(base as Sibling).takeIf(Sibling()::ext)\ntrue",
            ),
            active = mapOf(
                "upcast lambda" to "$setup\n(base as Base).let { $REFLECTIVE_CALL }\ntrue",
                "scope reference on a value" to "$setup\nSibling().let(Sibling()::ext)\ntrue",
                "argument reference on a value" to "$setup\nSibling().takeIf(Sibling()::ext)\ntrue",
            ),
            fixture = Fixture(topLevel = "open class Base\nclass Sibling : Base()"),
        )
    }

    @Test
    fun `uses the caller binding when reflection starts inside an already reachable member`() {
        val setup = """
            open class Owner {
                fun probe() {
                    class Reflected { init { publish() } }
                    val handle = Reflected::class.constructors.single()
                    (this as? Marker)?.let { $REFLECTIVE_CALL }
                }
            }
            class Sibling : Owner(), Marker
            Sibling()
        """.trimIndent()
        // The script backend cannot lower the reflected class inside the local member.
        val fixture = Fixture(topLevel = "interface Marker", compiles = false)
        findingsAfterConstruction("$setup\nOwner().probe()", fixture) shouldBe listOf("beforePublication")
        findingsAfterConstruction("$setup\nSibling().probe()", fixture) shouldBe listOf("beforePublication", "ranBeforeClear")
    }

    // A call that the member makes while it runs binds a later invocation, not the one that is already running.
    @Test
    fun `does not take a call made inside an executing member for its caller`() {
        fun isDormant(reentry: String, members: String = "", caller: String = ""): Boolean {
            val file = compileContentForTest(
                """
                fun origin() {}
                fun report() {}
                interface Marker
                fun host() {
                    open class Owner {
                        fun probe(again: Boolean) {
                            origin()
                            if (again) $reentry
                            (this as? Marker)?.let { report() }
                        }
                        $members
                    }
                    class Sibling : Owner(), Marker
                    Sibling()
                    $caller
                }
                """.trimIndent(),
            )
            val context = env.getContextForPaths(listOf(file))
            val calls = file.collectDescendantsOfType<KtCallExpression>()
            val origin = calls.single { it.calleeExpression?.text == "origin" }
            val report = calls.single { it.calleeExpression?.text == "report" }
            return ReceiverValueUses(context).isInDormantCode(report, origin)
        }
        val relay = "fun relay() { Owner().probe(false) }"
        val dormant = mapOf(
            "direct with a caller" to isDormant("Owner().probe(false)", caller = "Owner().probe(true)"),
            "direct" to isDormant("Owner().probe(false)"),
            "relayed" to isDormant("Owner().relay()", members = relay),
            "relayed with a caller" to isDormant("Owner().relay()", members = relay, caller = "Owner().probe(true)"),
        )
        dormant shouldBe mapOf(
            "direct with a caller" to true,
            "direct" to false,
            "relayed" to false,
            "relayed with a caller" to true,
        )
    }

    @Test
    fun `runs an extension body on a receiver type that only its caller knows`() {
        val setup = "fun Listener?.attach() {\nthis?.let { $REFLECTIVE_CALL }\n}"
        val disjoint = "fun Listener?.attach() {\n(this as? Loud)?.let { $REFLECTIVE_CALL }\n}"
        val relay = "fun Listener?.relay() = this.attach()"
        val topLevel = """
            interface Listener
            class Quiet : Listener
            class Loud : Listener
            val shared: Listener = Quiet()
            fun build(block: Quiet.() -> Unit) = Quiet().block()
            fun source(): Any = Quiet()
        """.trimIndent()
        reachability(
            dormant = mapOf(
                "never called" to "$setup\ntrue",
                "null receiver" to "$setup\n(null as Listener?).attach()\ntrue",
                "incompatible caller type" to "$disjoint\nshared.attach()\ntrue",
                "incompatible caller type with an unrelated allocation" to "$disjoint\nQuiet()\nshared.attach()\ntrue",
                "incompatible type through a relay" to "$disjoint\n$relay\nshared.relay()\ntrue",
                "incompatible implicit receiver" to "$disjoint\nbuild { attach() }\ntrue",
            ),
            active = mapOf(
                "origin outside the block" to "$setup\nshared.attach()\ntrue",
                "caller type through a relay" to "$setup\n$relay\nshared.relay()\ntrue",
                "implicit lambda receiver" to "$setup\nbuild { attach() }\ntrue",
                "compatible cast control" to "$disjoint\nLoud().attach()\ntrue",
                "smart cast" to "$setup\nval x = source()\nif (x is Quiet) x.attach()\ntrue",
            ),
            fixture = Fixture(topLevel = topLevel),
        )
    }

    @Test
    fun `runs an extension body on a smart-cast receiver wider than its parameter`() {
        val setup = "fun Quiet.attach() {\nthis.let { $REFLECTIVE_CALL }\n}"
        val letCall = "provide().let { if (it is Quiet) it.attach() }"
        val topLevel = """
            interface Listener
            class Quiet : Listener
            fun provide(): Listener = Quiet()
        """.trimIndent()
        reachability(
            dormant = mapOf(
                "never called" to "$setup\ntrue",
                "smart cast in an uncalled local function" to "$setup\nfun later() {\n$letCall\n}\ntrue",
            ),
            active = mapOf(
                "direct call" to "$setup\nQuiet().attach()\ntrue",
                "smart-cast let parameter" to "$setup\n$letCall\ntrue",
                "smart-cast with receiver" to "$setup\nwith(provide()) { if (this is Quiet) attach() }\ntrue",
                "smart-cast run receiver" to "$setup\nprovide().run { if (this is Quiet) attach() }\ntrue",
            ),
            fixture = Fixture(topLevel = topLevel),
        )
    }

    @Test
    fun `does not run an extension on a known incompatible receiver`() {
        val setup = "fun Quiet.attach() {\nthis.let { $REFLECTIVE_CALL }\n}"
        val unconditional = "fun Quiet.attach() {\n$REFLECTIVE_CALL\n}"
        val letCall = "chosen.let { if (it is Quiet) it.attach() }"
        val referenceCall = "chosen.let { if (it is Quiet) { val action = it::attach; action() } }"
        val loud = "val chosen: Listener = Loud()"
        val quiet = "val chosen: Listener = Quiet()"
        reachability(
            dormant = mapOf(
                "this-dependent body" to "$setup\n$loud\n$letCall\ntrue",
                "unconditional body" to "$unconditional\n$loud\n$letCall\ntrue",
                "bound reference" to "$setup\n$loud\n$referenceCall\ntrue",
                "local allocation and implicit receiver" to
                    "$setup\nclass LocalLoud : Listener\nwith<Listener, Unit>(LocalLoud()) { if (this is Quiet) attach() }\ntrue",
            ),
            active = mapOf(
                "compatible allocation" to "$setup\n$quiet\n$letCall\ntrue",
                "compatible bound reference" to "$setup\n$quiet\n$referenceCall\ntrue",
                "mixed alternatives" to
                    "$setup\nval chosen: Listener = if (chooseQuiet()) Quiet() else Loud()\n$letCall\ntrue",
            ),
            fixture = Fixture(topLevel = """
                interface Listener
                class Quiet : Listener
                class Loud : Listener
                fun chooseQuiet() = System.nanoTime() % 2 == 0L
            """.trimIndent()),
        )
    }

    @Test
    fun `keeps the type of a smart-cast extension receiver through a widened alias`() {
        val disjoint = """
            fun Quiet.attach() {
                val receiver: Listener = this
                (receiver as? Audible)?.let { $REFLECTIVE_CALL }
            }
        """.trimIndent()
        val compatible = disjoint.replace("Quiet.attach", "Speaking.attach")
        val hardCast = disjoint.replace("as? Audible)?.let", "as Audible).let")
        val nullable = """
            fun Audible?.announce() { $REFLECTIVE_CALL }
            fun Quiet.attach() {
                val receiver: Listener = this
                (receiver as? Audible).announce()
            }
        """.trimIndent()
        val letCall = "provide().let { if (it is Quiet) it.attach() }"
        reachability(
            dormant = mapOf(
                "direct disjoint cast" to "$disjoint\nQuiet().attach()\ntrue",
                "smart-cast let parameter" to "$disjoint\n$letCall\ntrue",
                "smart-cast with receiver" to "$disjoint\nwith(provide()) { if (this is Quiet) attach() }\ntrue",
                "smart-cast run receiver" to "$disjoint\nprovide().run { if (this is Quiet) attach() }\ntrue",
                "hard cast cannot return a value" to "$hardCast\n$letCall\ntrue",
                "safe call skips the extension on null" to "${nullable.replace(").announce()", ")?.announce()")}\n$letCall\ntrue",
            ),
            active = mapOf(
                "compatible cast" to "$compatible\nprovideSpeaking().let { if (it is Speaking) it.attach() }\ntrue",
                "failed safe cast passes null to the extension" to "$nullable\n$letCall\ntrue",
            ),
            fixture = Fixture(topLevel = """
                interface Listener
                interface Audible
                class Quiet : Listener
                class Speaking : Listener, Audible
                fun provide(): Listener = Quiet()
                fun provideSpeaking(): Listener = Speaking()
            """.trimIndent()),
        )
    }

    @Test
    fun `retains all bounds of an extension receiver through a scope result`() {
        val setup = """
            fun <T> T.attach() where T : Base, T : Listener {
                val receiver: Listener = with<Listener, Listener>(this) { this }
                (receiver as? Loud)?.let { $REFLECTIVE_CALL }
            }
        """.trimIndent()
        val call = "provide().let { if (it is Base) it.attach() }"
        val disjointCall = "val chosen: Listener = Loud()\nchosen.let { if (it is Base) it.attach() }"
        val unconditional = "fun <T> T.attach() where T : Base, T : Listener { $REFLECTIVE_CALL }"
        reachability(
            dormant = mapOf(
                "disjoint from the bound inside the extension" to "$setup\n$call\ntrue",
                "disjoint from the bound at the call" to "$unconditional\n$disjointCall\ntrue",
            ),
            active = mapOf("satisfies both bounds" to "${setup.replace("as? Loud", "as? Quiet")}\n$call\ntrue"),
            fixture = Fixture(topLevel = """
                interface Listener
                open class Base
                class Quiet : Base(), Listener
                class Loud : Listener
                fun provide(): Listener = Quiet()
            """.trimIndent()),
        )
    }

    @Test
    fun `treats a Java class and the Kotlin type it maps to as one runtime class`() {
        reachability(
            dormant = mapOf("unrelated mapped class" to "(1 as java.lang.String).let { $REFLECTIVE_CALL }\ntrue"),
            active = mapOf(
                "object" to "class Lock {}\n(Lock() as java.lang.Object).let { $REFLECTIVE_CALL }\ntrue",
                "string" to "(\"a\" as java.lang.String).let { $REFLECTIVE_CALL }\ntrue",
                "boxed primitive" to "(1 as java.lang.Integer).let { $REFLECTIVE_CALL }\ntrue",
                "boxed array" to
                    "val values = arrayOf(1)\n(values as Array<java.lang.Integer>).let { $REFLECTIVE_CALL }\ntrue",
            ),
        )
    }

    @Test
    fun `preserves the Java ancestry of mapped cast operands`() {
        reachability(
            dormant = mapOf(
                "unrelated interface" to
                    "(java.lang.String(\"x\") as? Runnable)?.let { $REFLECTIVE_CALL }\ntrue",
            ),
            active = mapOf(
                "serializable" to
                    "(java.lang.String(\"x\") as? java.io.Serializable)?.let { $REFLECTIVE_CALL }\ntrue",
                "constable" to
                    "(java.lang.String(\"x\") as? java.lang.constant.Constable)?.let { $REFLECTIVE_CALL }\ntrue",
                "reference array" to """
                    val values = arrayOf(java.lang.String("x"))
                    (values as? Array<java.io.Serializable>)?.let { $REFLECTIVE_CALL }
                    true
                """.trimIndent(),
            ),
        )
    }

    // A builtin such as `String` is a JDK class at runtime, with interfaces that its Kotlin declaration omits.
    @Test
    fun `keeps the JVM interfaces of a Kotlin builtin`() {
        val cast = """
            fun String.attach() {
                val receiver: Any = this
                (receiver as? java.lang.constant.Constable)?.let { $REFLECTIVE_CALL }
            }
        """.trimIndent()
        val smartCastCall = "provide().let { if (it is String) it.attach() }"
        val extension = """
            fun java.lang.constant.Constable.attach() {
                $REFLECTIVE_CALL
            }
            val value: Any = "s"
            value.let { if (it is java.lang.constant.Constable) it.attach() }
        """.trimIndent()
        reachability(
            dormant = mapOf(
                "unrelated cast in a String extension" to
                    "${cast.replace("java.lang.constant.Constable", "Audible")}\n$smartCastCall\ntrue",
                "extension on an unrelated interface" to
                    "${extension.replace("java.lang.constant.Constable", "Audible")}\ntrue",
            ),
            active = mapOf(
                "cast in a smart-cast String extension" to "$cast\n$smartCastCall\ntrue",
                "cast in a String extension" to "$cast\n\"id\".attach()\ntrue",
                "cast in an Int extension" to "${cast.replace("String.attach", "Int.attach")}\n42.attach()\ntrue",
                "extension on a JVM interface" to "$extension\ntrue",
            ),
            fixture = Fixture(topLevel = "interface Audible\nfun provide(): Any = \"id\""),
        )
    }

    // K1 gives arrays and builtins such as `String` a stand-in `java.io.Serializable` that is not the JDK's class.
    @Test
    fun `matches the JDK Serializable to the one K1 gives builtins and arrays`() {
        val extension = "fun java.io.Serializable.attach() {\n$REFLECTIVE_CALL\n}"
        val downcast = "fun java.io.Serializable.attach() {\n(this as? String)?.let { $REFLECTIVE_CALL }\n}"
        val upcast = """
            fun String.attach() {
                val receiver: Any = this
                (receiver as? java.io.Serializable)?.let { $REFLECTIVE_CALL }
            }
        """.trimIndent()
        reachability(
            dormant = mapOf(
                "unrelated cast in a Serializable extension" to
                    "${downcast.replace("as? String", "as? Quiet")}\n\"id\".attach()\ntrue",
            ),
            active = mapOf(
                "String receiver" to "$extension\n\"id\".attach()\ntrue",
                "Int receiver" to "$extension\n42.attach()\ntrue",
                "array receiver" to "$extension\nintArrayOf(1).attach()\ntrue",
                "String cast in a Serializable extension" to "$downcast\n\"id\".attach()\ntrue",
                "Serializable cast in a smart-cast String extension" to
                    "$upcast\nprovide().let { if (it is String) it.attach() }\ntrue",
            ),
            fixture = Fixture(topLevel = "class Quiet\nfun provide(): Any = \"id\""),
        )
    }

    @Test
    fun `keeps the concrete String receiver inside JVM interface extensions`() {
        fun extension(receiver: String, target: String, call: String): String = """
            fun $receiver.attach() {
                (this as? $target)?.let { $REFLECTIVE_CALL }
            }
            $call
            true
        """.trimIndent()

        val constable = "java.lang.constant.Constable"
        val smartCastCall = """
            val value: Any = "id"
            value.let { if (it is $constable) it.attach() }
        """.trimIndent()
        val serializable = "java.io.Serializable"
        val directCall = "\"id\".attach()"
        reachability(
            dormant = mapOf(
                "String cannot become Int inside a Constable extension" to extension(constable, "Int", smartCastCall),
                "String cannot become Int inside a Serializable extension" to
                    extension(serializable, "Int", directCall),
            ),
            active = mapOf(
                "String stays String inside a Constable extension" to extension(constable, "String", smartCastCall),
                "String stays String inside a Serializable extension" to extension(serializable, "String", directCall),
            ),
        )
    }

    @Test
    fun `sees JVM interfaces inherited by enum values and array components`() {
        fun cast(setup: String, target: String): String =
            "$setup\n(value as? $target)?.let { $REFLECTIVE_CALL }\ntrue"

        val constable = "java.lang.constant.Constable"
        reachability(
            dormant = mapOf(
                "enum to an unrelated interface" to cast("val value: Any = Choice.ONE", "Audible"),
                "enum array to an array of an unrelated interface" to
                    cast("val value = arrayOf(Choice.ONE)", "Array<Audible>"),
            ),
            active = mapOf(
                "Kotlin enum" to cast("val value: Any = Choice.ONE", constable),
                "Java enum" to cast("val value: Any = java.time.DayOfWeek.MONDAY", constable),
                "Kotlin enum array" to cast("val value = arrayOf(Choice.ONE)", "Array<$constable>"),
                "Java enum array" to cast("val value = arrayOf(java.time.DayOfWeek.MONDAY)", "Array<$constable>"),
            ),
            fixture = Fixture(topLevel = "enum class Choice { ONE }\ninterface Audible"),
        )
    }

    @Test
    fun `sees the inherited JVM interface of a local List delegate`() {
        val setup = """
            class Values : List<Int> by emptyList() {
                fun publishFromExtension() { $REFLECTIVE_CALL }
            }
            val value: Any = Values()
        """.trimIndent()
        val sequenced = "java.util.SequencedCollection<*>"
        reachability(
            dormant = mapOf("unrelated interface" to "$setup\n(value as? Audible)?.let { $REFLECTIVE_CALL }\ntrue"),
            active = mapOf(
                "successful cast" to "$setup\n(value as? $sequenced)?.let { $REFLECTIVE_CALL }\ntrue",
                "concrete receiver inside an extension" to "$setup\n" + """
                    fun $sequenced.attach() { (this as? Values)?.publishFromExtension() }
                    if (value is $sequenced) value.attach()
                    true
                """.trimIndent(),
            ),
            fixture = Fixture(topLevel = "interface Audible"),
        )
    }

    // Kotlin marks a class that implements only read-only collections, so mutable collection checks fail at runtime
    // even though its JVM class implements `java.util.List`. Array casts check only the JVM component class.
    @Test
    fun `keeps read-only collection classes out of mutable collection casts`() {
        val setup = """
            class Values : List<Int> by emptyList() {
                fun publishFromExtension() { $REFLECTIVE_CALL }
            }
            class Items : List<Int> by emptyList()
            val value: Any = Values()
            val item: Any = Items()
        """.trimIndent()
        fun predicate(body: String): String = "$setup\n${body.trimIndent()}\ntrue"
        fun fallback(operand: String, target: String): String = predicate(
            """
            val list: List<Int> = emptyList()
            val shown: Any = ($operand as? $target) ?: object {
                override fun toString(): String { $REFLECTIVE_CALL; return "" }
            }
            shown.toString()
            """,
        )

        reachability(
            dormant = mapOf(
                "safe cast to a mutable collection" to
                    predicate("(value as? MutableCollection<Int>)?.let { $REFLECTIVE_CALL }"),
                "concrete receiver of a mutable collection extension" to predicate(
                    """
                    fun MutableIterable<*>.attach() { (this as? Values)?.publishFromExtension() }
                    if (value is MutableIterable<*>) value.attach()
                    """,
                ),
                "fallback of a read-only cast" to fallback("item", "Collection<Int>"),
                "fallback of a read-only cast of an unknown list" to fallback("list", "Collection<Int>"),
                "array of an unrelated interface" to
                    predicate("(arrayOf(Items()) as? Array<Audible>)?.let { $REFLECTIVE_CALL }"),
            ),
            active = mapOf(
                "fallback of a mutable collection cast" to fallback("item", "MutableCollection<Int>"),
                "class that implements a mutable collection" to predicate(
                    """
                    class Mutables : MutableList<Int> by mutableListOf()
                    val mutable: Any = Mutables()
                    (mutable as? MutableCollection<Int>)?.let { $REFLECTIVE_CALL }
                    """,
                ),
                "array of a mutable collection" to
                    predicate("(arrayOf(Items()) as? Array<MutableCollection<Int>>)?.let { $REFLECTIVE_CALL }"),
                "unknown read-only list" to fallback("list", "MutableCollection<Int>"),
            ),
            fixture = Fixture(topLevel = "interface Audible"),
        )
    }

    @Test
    fun `uses JVM erasure for non-reified collection casts`() {
        val setup = """
            class Items : List<Int> by emptyList()
            val items: Any = Items()
        """.trimIndent()
        fun probe(
            body: String,
            bounds: String = "T : MutableCollection<Int>",
            argument: String = "MutableCollection<Int>",
        ): String = """
            $setup
            fun <T> probe() where $bounds {
                $body
            }
            probe<$argument>()
            true
        """.trimIndent()
        reachability(
            dormant = mapOf(
                "fallback after a guaranteed erased cast" to probe(
                    """
                    val shown: Any = (items as? T) ?: object {
                        override fun toString(): String { $REFLECTIVE_CALL; return "" }
                    }
                    shown.toString()
                    """,
                ),
                "a later explicit check still needs a mutable collection" to probe(
                    "((items as? T) as? MutableCollection<*>)?.let { $REFLECTIVE_CALL }",
                ),
            ),
            active = mapOf(
                "safe cast" to probe("(items as? T)?.let { $REFLECTIVE_CALL }"),
                "hard cast" to probe("(items as T).let { $REFLECTIVE_CALL }"),
                "additional interface bound" to probe(
                    "(items as? T)?.let { $REFLECTIVE_CALL }",
                    bounds = "T : MutableCollection<Int>, T : Runnable",
                    argument = "Both",
                ),
                "fallback after checking an erased unknown value for its Kotlin marker" to probe(
                    """
                    val supplied: List<Int> = emptyList()
                    val shown: Any = ((supplied as? T) as? MutableCollection<*>) ?: object {
                        override fun toString(): String { $REFLECTIVE_CALL; return "" }
                    }
                    shown.toString()
                    """,
                ),
            ),
            fixture = Fixture(
                topLevel = "class Both : MutableList<Int> by mutableListOf(), Runnable { override fun run() {} }",
            ),
        )
    }

    @Test
    fun `binds mutable collection extensions through JVM collection interfaces`() {
        val setup = """
            class Items : List<Int> by emptyList() {
                fun publishFromExtension() { $REFLECTIVE_CALL }
            }
            val items: Any = Items()
            fun MutableCollection<*>.attach() { (this as? Items)?.publishFromExtension() }
        """.trimIndent()
        fun predicate(body: String): String = "$setup\n${body.trimIndent()}\ntrue"
        reachability(
            dormant = mapOf(
                "positive guard" to predicate("if (items is MutableCollection<*>) items.attach()"),
                "exiting guard" to predicate(
                    """
                    fun guarded() {
                        if (items !is MutableCollection<*>) return
                        items.attach()
                    }
                    guarded()
                    """,
                ),
                "short-circuit guard" to predicate(
                    "if (enabled() && items is MutableCollection<*>) items.attach()",
                ),
                "when guard" to predicate(
                    """
                    class CheckedItems : List<Int> by emptyList()
                    val checked: Any = CheckedItems()
                    fun MutableCollection<*>.afterCheck() { $REFLECTIVE_CALL }
                    when (checked) {
                        is MutableCollection<*> -> checked.afterCheck()
                        else -> Unit
                    }
                    """,
                ),
                "fallback after a JVM array cast" to predicate(
                    """
                    class ArrayItems : List<Int> by emptyList()
                    val shown: Any = (arrayOf(ArrayItems()) as? Array<MutableCollection<Int>>) ?: object {
                        override fun toString(): String { $REFLECTIVE_CALL; return "" }
                    }
                    shown.toString()
                    """,
                ),
            ),
            active = mapOf(
                "raw Java List" to predicate("(items as java.util.List<*>).attach()"),
                "safe raw Java List" to predicate("(items as? java.util.List<*>)?.attach()"),
                "raw Java SequencedCollection" to predicate("(items as java.util.SequencedCollection<*>).attach()"),
                "safe raw Java SequencedCollection" to predicate(
                    "(items as? java.util.SequencedCollection<*>)?.attach()",
                ),
                "raw Java List after the Kotlin check fails" to predicate(
                    "if (items !is MutableCollection<*>) (items as java.util.List<*>).attach()",
                ),
            ),
            fixture = Fixture(topLevel = "fun enabled(): Boolean = true"),
        )
    }

    @Test
    fun `checks mutable collection markers wherever Kotlin narrowed the receiver`() {
        val setup = """
            class Items : List<Int> by emptyList() {
                fun publishFromExtension() { $REFLECTIVE_CALL }
            }
            val items: Any = Items()
            fun MutableCollection<*>.attach() { (this as? Items)?.publishFromExtension() }
        """.trimIndent()
        fun predicate(body: String): String = "$setup\n${body.trimIndent()}\ntrue"
        fun extension(body: String): String = predicate(
            """
            fun Collection<*>.forward() {
                $body
            }
            val listed: Collection<Int> = Items()
            listed.forward()
            """,
        )
        reachability(
            dormant = mapOf(
                "error guard" to predicate(
                    """
                    if (items !is MutableCollection<*>) error("no")
                    items.attach()
                    """,
                ),
                "require guard" to predicate(
                    """
                    require(items is MutableCollection<*>)
                    items.attach()
                    """,
                ),
                "continue guard" to predicate(
                    """
                    for (round in 0..1) {
                        if (items !is MutableCollection<*>) continue
                        items.attach()
                    }
                    """,
                ),
                "cast statement" to predicate(
                    """
                    items as MutableCollection<*>
                    items.attach()
                    """,
                ),
                "subjectless when" to predicate("when { items is MutableCollection<*> -> items.attach() }"),
                "explicit this" to extension("if (this is MutableCollection<*>) this.attach()"),
                "implicit this" to extension("if (this is MutableCollection<*>) attach()"),
                "Kotlin mutable class" to predicate("if (items is CheckedMutable) items.attach()"),
            ),
            active = mapOf(
                "Java List check" to predicate("if (items is java.util.List<*>) items.attach()"),
                "null check of a value cast to a Java List" to predicate(
                    """
                    val supplied: MutableCollection<*>? = items as? java.util.List<*>
                    if (supplied != null) supplied.attach()
                    """,
                ),
                "explicit this checked as a Java List" to extension("if (this is java.util.List<*>) this.attach()"),
                "implicit this checked as a Java List" to extension("if (this is java.util.List<*>) attach()"),
            ),
            fixture = Fixture(topLevel = "class CheckedMutable : MutableList<Int> by mutableListOf()"),
        )
    }

    @Test
    fun `keeps smart-cast bounds of an extension receiver`() {
        fun predicate(body: String): String = """
            class Other : Extra { override fun extra() { $REFLECTIVE_CALL } }
            fun Any.forward() {
                ${body.trimIndent()}
            }
            Checked().forward()
            Other().forward()
            true
        """.trimIndent()
        reachability(
            dormant = mapOf(
                "explicit this" to predicate("if (this is Checked) this.extra()"),
                "implicit this" to predicate("if (this is Checked) extra()"),
            ),
            active = mapOf(
                "explicit this checked as the shared interface" to predicate("if (this is Extra) this.extra()"),
                "implicit this checked as the shared interface" to predicate("if (this is Extra) extra()"),
            ),
            fixture = Fixture(
                topLevel = "interface Extra { fun extra() }\nopen class Checked : Extra { override fun extra() {} }",
            ),
        )
    }

    @Test
    fun `proves mutable collection casts with Kotlin class checks`() {
        fun predicate(check: String): String = """
            val supplied: Any = supplied()
            if (supplied is $check) {
                val shown: Any = (supplied as? MutableList<*>) ?: object {
                    override fun toString(): String { $REFLECTIVE_CALL; return "" }
                }
                shown.toString()
            }
            true
        """.trimIndent()
        reachability(
            dormant = mapOf(
                "Kotlin mutable class" to predicate("CheckedMutable"),
                "Kotlin ArrayDeque" to predicate("ArrayDeque<*>"),
                "Java ArrayList" to predicate("java.util.ArrayList<*>"),
                "Kotlin mutable interface" to predicate("CustomMutable"),
            ),
            active = mapOf(
                "Java List" to predicate("java.util.List<*>"),
                "read-only Kotlin List" to predicate("List<*>"),
            ),
            fixture = Fixture(
                topLevel = """
                    interface CustomMutable : MutableList<Int>
                    class CheckedMutable : MutableList<Int> by mutableListOf()
                    fun supplied(): Any = Any()
                """.trimIndent(),
            ),
        )
    }

    @Test
    fun `keeps supertype and erased generic callers when an extension receiver is smart cast`() {
        val itemsSetup = """
            class Items : List<Int> by emptyList() {
                fun publishFromExtension() { $REFLECTIVE_CALL }
            }
            val items: Any = Items()
            fun MutableCollection<*>.attach() { (this as? Items)?.publishFromExtension() }
        """.trimIndent()
        fun supertype(call: String): String = """
            fun Sub.probe() { $REFLECTIVE_CALL }
            fun Base.forward() {
                if (this is Sub) $call
            }
            suppliedBase().forward()
            true
        """.trimIndent()
        fun extraGuard(body: String): String = """
            class Other : Extra { override fun extra() { $REFLECTIVE_CALL } }
            fun Extra.forward() {
                ${body.trimIndent()}
            }
            Checked().forward()
            Other().forward()
            true
        """.trimIndent()
        reachability(
            dormant = mapOf(
                "local non-matching subtype" to """
                    class Other : Base()
                    fun Sub.probe() { $REFLECTIVE_CALL }
                    fun Base.forward() {
                        if (this is Sub) probe()
                    }
                    Other().forward()
                    true
                """.trimIndent(),
                "require guard on implicit extension receiver" to """
                    $itemsSetup
                    fun Collection<*>.forward() {
                        require(this is MutableCollection<*>)
                        attach()
                    }
                    val listed: Collection<Int> = Items()
                    listed.forward()
                    true
                """.trimIndent(),
                "error guard on implicit receiver without K1 smart cast" to extraGuard(
                    """
                    if (this !is Checked) error("no")
                    extra()
                    """,
                ),
                "subjectless when on implicit receiver without K1 smart cast" to extraGuard(
                    "when { this is Checked -> extra() }",
                ),
            ),
            active = mapOf(
                "external supertype caller with explicit this" to supertype("this.probe()"),
                "external supertype caller with implicit this" to supertype("probe()"),
                "multi-bound generic receiver with implicit this" to """
                    class Sneaky : List<Int> by emptyList(), Extra {
                        override fun extra() { $REFLECTIVE_CALL }
                    }
                    fun <T> T.forward() where T : List<Int>, T : Marker {
                        if (this is Extra) extra()
                    }
                    @Suppress("UNCHECKED_CAST")
                    fun <T> dispatch(value: Any) where T : List<Int>, T : Marker {
                        (value as T).forward()
                    }
                    dispatch<Both>(Sneaky())
                    true
                """.trimIndent(),
                "nullable extension receiver checked against null with explicit this" to """
                    $itemsSetup
                    fun MutableCollection<*>?.forward() {
                        if (this != null) this.attach()
                    }
                    val supplied: MutableCollection<*>? = items as? java.util.List<*>
                    supplied.forward()
                    true
                """.trimIndent(),
                "nullable extension receiver checked against null with implicit this" to """
                    $itemsSetup
                    fun MutableCollection<*>?.forward() {
                        if (this != null) attach()
                    }
                    val supplied: MutableCollection<*>? = items as? java.util.List<*>
                    supplied.forward()
                    true
                """.trimIndent(),
            ),
            fixture = Fixture(
                topLevel = """
                    open class Base
                    class Sub : Base()
                    fun suppliedBase(): Base = Sub()
                    interface Extra { fun extra() }
                    open class Checked : Extra { override fun extra() {} }
                    interface Marker
                    class Both : List<Int> by emptyList(), Marker
                """.trimIndent(),
            ),
        )
    }

    @Test
    fun `does not let Java collection interfaces prove mutable supertype casts`() {
        fun predicate(check: String, target: String): String = """
            val supplied: Any = supplied()
            if (supplied is $check) {
                val shown: Any = (supplied as? $target) ?: object {
                    override fun toString(): String { $REFLECTIVE_CALL; return "" }
                }
                shown.toString()
            }
            true
        """.trimIndent()
        reachability(
            dormant = mapOf(
                "Java ArrayList before MutableCollection cast" to predicate("java.util.ArrayList<*>", "MutableCollection<*>"),
            ),
            active = mapOf(
                "Java List before MutableCollection cast" to predicate("java.util.List<*>", "MutableCollection<*>"),
                "Java Set before MutableCollection cast" to predicate("java.util.Set<*>", "MutableCollection<*>"),
                "Java SortedSet before MutableSet cast" to predicate("java.util.SortedSet<*>", "MutableSet<*>"),
                "Java List on extension receiver before MutableCollection cast" to """
                    fun Any.forward() {
                        if (this is java.util.List<*>) {
                            val shown: Any = (this as? MutableCollection<*>) ?: object {
                                override fun toString(): String { $REFLECTIVE_CALL; return "" }
                            }
                            shown.toString()
                        }
                    }
                    supplied().forward()
                    true
                """.trimIndent(),
            ),
            fixture = Fixture(topLevel = "fun supplied(): Any = emptyList<Int>()"),
        )
    }

    @Test
    fun `preserves dispatch receivers, invoke checks, aliases, and guards across smart casts`() {
        val setup = """
            class Items : List<Int> by emptyList() {
                fun publishFromExtension() { $REFLECTIVE_CALL }
            }
            val items: Any = Items()
            fun MutableCollection<*>.attach() { (this as? Items)?.publishFromExtension() }
        """.trimIndent()
        fun predicate(body: String): String = "$setup\n${body.trimIndent()}\ntrue"
        reachability(
            dormant = mapOf(
                "error guard before operator invoke returning mutable collection" to predicate(
                    """
                    operator fun MutableCollection<*>.invoke(): MutableCollection<*> {
                        (this as? Items)?.publishFromExtension()
                        return this
                    }
                    if (items !is MutableCollection<*>) error("no")
                    items()
                    """,
                ),
                "alias of this inside type guard" to predicate(
                    """
                    fun Collection<*>.forward() {
                        if (this is MutableCollection<*>) {
                            val self = this
                            self.attach()
                        }
                    }
                    val listed: Collection<Int> = Items()
                    listed.forward()
                    """,
                ),
                "alias of local val after require guard" to predicate(
                    """
                    require(items is MutableCollection<*>)
                    val alias = items
                    alias.attach()
                    """,
                ),
                "implicit scope receiver with mutable extension reference" to predicate(
                    """
                    fun Collection<*>.forward() {
                        if (this is MutableCollection<*>) let(MutableCollection<*>::attach)
                    }
                    val listed: Collection<Int> = Items()
                    listed.forward()
                    """,
                ),
                "loop variable inside type guard" to """
                    for (item in suppliedList()) {
                        if (item is MutableList<*>) {
                            val shown: Any = (item as? MutableList<*>) ?: object {
                                override fun toString(): String { $REFLECTIVE_CALL; return "" }
                            }
                            shown.toString()
                        }
                    }
                    true
                """.trimIndent(),
                "when subject variable inside type guard" to predicate(
                    """
                    when (val current = items) {
                        is MutableCollection<*> -> current.attach()
                        else -> Unit
                    }
                    """,
                ),
                "delegated property read inside type guard" to """
                    class Other : Extra {
                        override operator fun Del.getValue(thisRef: Any?, prop: kotlin.reflect.KProperty<*>): Int {
                            $REFLECTIVE_CALL
                            return 1
                        }
                    }
                    fun Extra.forward() {
                        val value by Del()
                        if (this is Checked) value
                    }
                    Checked().forward()
                    Other().forward()
                    true
                """.trimIndent(),
                "property access on smart-cast implicit receiver" to """
                    class Other : Extra {
                        override val value: Int
                            get() {
                                $REFLECTIVE_CALL
                                return 1
                            }
                    }
                    fun Any.forward() {
                        require(this is Checked)
                        value
                    }
                    Checked().forward()
                    Other().forward()
                    true
                """.trimIndent(),
                "member reference on smart-cast implicit receiver" to """
                    class Other : Extra { override fun extra() { $REFLECTIVE_CALL } }
                    fun Any.forward() {
                        require(this is Checked)
                        val fn = ::extra
                        fn()
                    }
                    Checked().forward()
                    Other().forward()
                    true
                """.trimIndent(),
            ),
            active = mapOf(
                "dispatch receiver checked as Java List" to """
                    class Items : List<Int> by emptyList() {
                        fun publish() { $REFLECTIVE_CALL }
                        fun forward() {
                            if (this is java.util.List<*>) publish()
                        }
                    }
                    Items().forward()
                    true
                """.trimIndent(),
                "null check before operator invoke" to predicate(
                    """
                    operator fun MutableCollection<*>.invoke() {
                        (this as? Items)?.publishFromExtension()
                    }
                    val supplied: MutableCollection<*>? = items as? java.util.List<*>
                    if (supplied != null) supplied()
                    """,
                ),
                "nullable-bounded type parameter null check" to predicate(
                    """
                    fun <T : MutableCollection<Int>?> forward(value: Any) {
                        @Suppress("UNCHECKED_CAST")
                        val supplied: T = value as T
                        if (supplied != null) supplied.attach()
                    }
                    forward<MutableCollection<Int>?>(items)
                    """,
                ),
                "implicit scope receiver with unbound member reference" to """
                    class Other : Extra { override fun extra() { $REFLECTIVE_CALL } }
                    fun Any.forward() {
                        if (this is Extra) let(Extra::extra)
                    }
                    Other().forward()
                    true
                """.trimIndent(),
            ),
            fixture = Fixture(
                topLevel = """
                    class Del
                    interface Extra {
                        val value: Int get() = 0
                        fun extra() {}
                        operator fun Del.getValue(thisRef: Any?, prop: kotlin.reflect.KProperty<*>): Int = 0
                    }
                    open class Checked : Extra
                    fun suppliedList(): List<Any> = emptyList()
                """.trimIndent(),
            ),
        )
    }

    @Test
    fun `keeps fallbacks after standalone casts to erased type parameters`() {
        fun predicate(bounds: String, argument: String, source: String, target: String): String = """
            @Suppress("UNCHECKED_CAST")
            fun <T> forward() where $bounds {
                val value: Any = $source()
                value as T
                val shown: Any = (value as? $target) ?: object {
                    override fun toString(): String { $REFLECTIVE_CALL; return "" }
                }
                shown.toString()
            }
            forward<$argument>()
            true
        """.trimIndent()
        reachability(
            dormant = emptyMap(),
            active = mapOf(
                "second nominal bound" to predicate("T : Base, T : Extra", "Good", "base", "Extra"),
                "mutable marker on an erased bound" to
                    predicate("T : MutableList<*>", "MutableList<*>", "readOnly", "MutableList<*>"),
            ),
            fixture = Fixture(
                topLevel = """
                    open class Base
                    interface Extra
                    class Good : Base(), Extra
                    fun base(): Any = Base()
                    fun readOnly(): Any = emptyList<Int>()
                """.trimIndent(),
            ),
        )
    }

    @Test
    fun `identity smart casts on alias initializers do not prove collection markers`() {
        val code = constructionCode(
            """
            class Local { init { publish() } }
            Local::class.constructors.count { handle ->
                class Items : List<Int> by emptyList()
                val items: Any = Items()
                val unchecked = erased<MutableList<Int>>(items)
                if (items === unchecked) {
                    val alias: MutableList<Int> = items
                    val shown: Any = (alias as? MutableList<Int>) ?: object {
                        override fun toString(): String { $REFLECTIVE_CALL; return "" }
                    }
                    shown.toString()
                }
                true
            }
            """.trimIndent(),
            members = "",
            topLevel = """
                @Suppress("UNCHECKED_CAST")
                fun <T : MutableList<Int>> erased(value: Any): T = value as T
            """.trimIndent(),
        )
        // Analyze this as regular Kotlin source. The generic reflection fixture fails in the script compiler backend.
        checkedContext(compileContentForTest(code))
        val rule = AvoidMutableCollections(TestConfig("allowPrivateAndLocal" to "true"))
        val findings = rule.lintWithContext(env, code)
        findings.mapNotNull { (it.entity.ktElement?.parent as? KtParameter)?.name } shouldBe
            listOf("beforePublication", "ranBeforeClear")
    }

    @Test
    fun `retains real Kotlin collection markers inherited through Java interfaces`() {
        val expectedDormant = mapOf(
            "JavaMutableListFixture" to true,
            "TransitiveJavaMutableListFixture" to true,
            "java.util.List<*>" to false,
            "java.util.SortedSet<*>" to false,
        )
        expectedDormant.mapValues { (type, _) ->
            isReportDormant(
                """
                import me.haroldmartin.detektrules.fixtures.JavaMutableListFixture
                import me.haroldmartin.detektrules.fixtures.TransitiveJavaMutableListFixture
                fun origin() {}
                fun report() {}
                fun host(value: $type) {
                    origin()
                    val shown: Any = (value as? MutableCollection<*>) ?: object {
                        override fun toString(): String { report(); return "" }
                    }
                    shown.toString()
                }
                """.trimIndent(),
            )
        } shouldBe expectedDormant
    }

    @Test
    fun `external values keep their success path through casts to unrelated external types`() {
        val expectedDormant = mapOf(
            "MutableList<Int>" to "MutableCollection<Int>" to false,
            "List<Int>" to "MutableCollection<Int>" to false,
            "Base" to "Extra" to false,
            "MutableList<Int>" to "Marker" to true,
        )
        expectedDormant.mapValues { (cast, _) ->
            val (type, target) = cast
            isReportDormant(
                """
                fun origin() {}
                fun report() {}
                open class Base
                interface Extra
                fun host(value: $type) {
                    abstract class Marker
                    class Registry : Marker(), MutableList<Int> by mutableListOf()
                    class Good : Base(), Extra
                    origin()
                    (value as? $target)?.let { report() }
                }
                """.trimIndent(),
            )
        } shouldBe expectedDormant
    }

    @Test
    fun `erased values typed as mutable lists can still be read only local instances`() {
        val expectedDormant = mapOf("erased(Items())" to false, "Mutable()" to true)
        expectedDormant.mapValues { (source, _) ->
            isReportDormant(
                """
                fun origin() {}
                fun report() {}
                @Suppress("UNCHECKED_CAST")
                fun <T> erased(value: Any): T = value as T
                fun host() {
                    class Items : List<Int> by emptyList()
                    class Mutable : MutableList<Int> by mutableListOf()
                    origin()
                    val value: MutableList<Int> = $source
                    val shown: Any = (value as? MutableList<Int>) ?: object {
                        override fun toString(): String { report(); return "" }
                    }
                    shown.toString()
                }
                """.trimIndent(),
            )
        } shouldBe expectedDormant
    }

    @Test
    fun `checks the mutable collection marker after an erased external cross cast`() {
        fun predicate(cast: String, input: String): String = """
            @Suppress("UNCHECKED_CAST")
            fun <R : MutableList<Int>> probe(value: Source) {
                val supplied = value as $cast
                val shown: Any = (supplied as? MutableList<Int>) ?: object {
                    override fun toString(): String { $REFLECTIVE_CALL; return "" }
                }
                shown.toString()
            }
            probe<MutableList<Int>>($input)
            true
        """.trimIndent()
        reachability(
            dormant = mapOf("explicit Kotlin check" to predicate("MutableList<Int>", "Mutable()")),
            active = mapOf("erased JVM check" to predicate("R", "ReadOnly()")),
            fixture = Fixture(topLevel = """
                interface Source
                class ReadOnly : Source, List<Int> by emptyList()
                class Mutable : Source, MutableList<Int> by mutableListOf()
            """.trimIndent()),
        )
    }

    @Test
    fun `preserves the original receiver type through external cross casts`() {
        val setup = "class LocalBoth : Base(), Extra\nval value = supplied()"
        fun chain(target: String): String = """
            $setup
            (value as? Extra)?.let { extra ->
                val alias = extra
                (alias as? $target)?.let { $REFLECTIVE_CALL }
            }
            true
        """.trimIndent()
        reachability(
            dormant = mapOf(
                "incompatible second cast" to chain("Unrelated"),
                "cast back to the original type" to """
                    $setup
                    val extra = value as Extra
                    val shown: Any = (extra as? Base) ?: object {
                        override fun toString(): String { $REFLECTIVE_CALL; return "" }
                    }
                    shown.toString()
                    true
                """.trimIndent(),
            ),
            active = mapOf("compatible second cast" to chain("Both")),
            fixture = Fixture(topLevel = """
                open class Base
                interface Extra
                class Both : Base(), Extra
                class Unrelated : Extra
                fun supplied(): Base = Both()
            """.trimIndent()),
        )
    }

    @Test
    fun `keeps an external constructor result exact through casts`() {
        fun predicate(source: String): String = """
            class LocalBoth : Base(), Extra
            val value = $source
            val alias: Base = value
            (alias as? Extra)?.let { $REFLECTIVE_CALL }
            true
        """.trimIndent()
        reachability(
            dormant = mapOf(
                "exact constructor result" to predicate("Base()"),
                "scope returns the exact instance" to predicate("Base().let { it }"),
            ),
            active = mapOf(
                "unknown factory result" to predicate("supplied()"),
                "exact and unknown alternatives" to predicate("if (handle.parameters.isEmpty()) Base() else supplied()"),
            ),
            fixture = Fixture(topLevel = """
                open class Base
                interface Extra
                class Both : Base(), Extra
                fun supplied(): Base = Both()
            """.trimIndent()),
        )
    }

    @Test
    fun `keeps the bound of a reified cast through later casts`() {
        fun later(bound: String): String = """
            fun origin() {}
            fun report() {}
            open class Base
            interface Other
            class Leaf : Base()
            fun source(): Base = Leaf()
            inline fun <reified T : $bound> probe() {
                origin()
                val narrowed = source() as? T ?: return
                (narrowed as? Other)?.let { report() }
            }
            fun host() = probe<$bound>()
        """.trimIndent()
        val marker = """
            fun origin() {}
            fun report() {}
            fun supplied(): Any = emptyList<Int>()
            inline fun <reified T : MutableCollection<*>> probe() {
                origin()
                val narrowed = supplied() as? T ?: return
                val shown: Any = (narrowed as? MutableCollection<*>) ?: object {
                    override fun toString(): String { report(); return "" }
                }
                shown.toString()
            }
            fun host() = probe<MutableList<Int>>()
        """.trimIndent()
        val expectedDormant = mapOf(
            "final bound" to true,
            "open bound" to false,
            "mutable collection bound" to false,
        )
        mapOf(
            "final bound" to later("Leaf"),
            "open bound" to later("Base"),
            "mutable collection bound" to marker,
        ).mapValues { (_, code) -> isReportDormant(code) } shouldBe expectedDormant
    }

    @Test
    fun `does not run a callback through a cast to a known subclass of an expect allocation`() {
        reachability(
            dormant = mapOf("known subclass" to "(Platform() as? Child)?.let { $REFLECTIVE_CALL }\ntrue"),
            active = mapOf("possible interface" to "(Platform() as? Target)?.let { $REFLECTIVE_CALL }\ntrue"),
            fixture = Fixture(
                topLevel = "expect open class Platform()\nopen class Child : Platform()\ninterface Target",
                compiles = false,
            ),
        )
    }

    @Test
    fun `keeps cast-backs reachable after casting an unresolved value`() {
        fun chain(target: String): String = """
            class LocalSub : Base()
            val value = missingValue()
            (value as? LocalSub)?.let { sub ->
                val alias = sub
                (alias as? $target)?.let { $REFLECTIVE_CALL }
            }
            true
        """.trimIndent()
        reachability(
            dormant = mapOf("incompatible second cast" to chain("Unrelated")),
            active = mapOf("cast back to the base" to chain("Base")),
            fixture = Fixture(topLevel = "open class Base\nclass Unrelated", compiles = false),
        )
    }

    @Test
    fun `matches qualified guards and stable when subject aliases`() {
        val fallback = """
            val shown: Any = (value as? MutableList<*>) ?: object {
                override fun toString(): String { $REFLECTIVE_CALL; return "" }
            }
            shown.toString()
        """.trimIndent()
        fun guard(statement: String): String = "val value = supplied()\n$statement\n$fallback\ntrue"
        fun whenGuard(binding: String, reassign: String = ""): String = """
            $binding
            when (val current = value) {
                is MutableList<*> -> {
                    $reassign
                    $fallback
                }
                else -> Unit
            }
            true
        """.trimIndent()
        reachability(
            dormant = mapOf(
                "qualified require" to guard("kotlin.require(value is MutableList<*>)"),
                "reordered check" to guard("check(lazyMessage = { \"expected list\" }, value = value is MutableList<*>)"),
                "concrete hard cast" to guard("value as MutableList<*>"),
                "stable when source" to whenGuard("val value = supplied()"),
                "checked snapshot" to whenGuard("var value: Any = mutableListOf<Int>()", "value = supplied()")
                    .replace("value as?", "current as?"),
            ),
            active = mapOf(
                "shadowed require" to guard("fun require(value: Boolean) {}\nrequire(value is MutableList<*>)"),
                "reassigned when source" to
                    whenGuard("var value: Any = mutableListOf<Int>()", "value = supplied()"),
            ),
            fixture = Fixture(topLevel = "fun supplied(): Any = emptyList<Int>()"),
        )
    }

    @Test
    fun `reified implicit receiver checks preserve read only candidates`() {
        val expectedCandidates = mapOf("T" to 1, "MutableCollection<*>" to 0)
        expectedCandidates.mapValues { (checkedType, _) ->
            val file = compileContentForTest(
                """
                interface Publisher { fun publish() }
                inline fun <reified T : MutableCollection<*>> probe() {
                    val items: Publisher = object : List<Int> by emptyList(), Publisher {
                        override fun publish() {}
                    }
                    items.run {
                        if (this is $checkedType) { publish() }
                    }
                }
                fun host() = probe<java.util.List<*>>()
                """.trimIndent(),
            )
            val context = checkedContext(file)
            val publish = file.collectDescendantsOfType<KtCallExpression>()
                .single { it.calleeExpression?.text == "publish" }
            val call = requireNotNull(publish.getResolvedCall(context))
            val receiver = requireNotNull(call.dispatchReceiver as? ImplicitReceiver)
            val owner = file.collectDescendantsOfType<KtObjectDeclaration>().single()
            val ownerType = requireNotNull(context[BindingContext.DECLARATION_TO_DESCRIPTOR, owner] as? ClassDescriptor)
            val types = ReceiverCastTypes(context)
            val casts = ReceiverCasts(context, types, { it == ownerType }, { _, _ -> emptyList() }) { descriptor ->
                descriptor.getAllSuperClassifiers().filterIsInstance<ClassDescriptor>().map { it.original }.toSet()
            }
            val candidates = ReceiverResolution(listOf(ReceiverCandidate(ownerType)))
            casts.afterTypeChecks(candidates, types.implicitChecks(publish, call, receiver)).candidates.size
        } shouldBe expectedCandidates
    }

    @Test
    fun `reified guards do not prove mutable collection markers`() {
        val expectedDormant = mapOf("T" to false, "MutableCollection<*>" to true)
        expectedDormant.mapValues { (checkedType, _) ->
            isReportDormant(
                """
                fun origin() {}
                fun report() {}
                fun supplied(): Any = emptyList<Int>()
                inline fun <reified T : MutableCollection<*>> probe() {
                    origin()
                    val value = supplied()
                    if (value is $checkedType) {
                        val shown: Any = (value as? MutableCollection<*>) ?: object {
                            override fun toString(): String { report(); return "" }
                        }
                        shown.toString()
                    }
                }
                fun host() = probe<java.util.List<*>>()
                """.trimIndent(),
            )
        } shouldBe expectedDormant
    }

    @Test
    fun `reified mutable collection casts preserve read only candidates`() {
        val expectedDormant = mapOf("T" to false, "MutableCollection<*>" to true)
        val direct = expectedDormant.mapValues { (targetType, _) ->
            isReportDormant(
                """
                class ReadOnlyList : List<Int> by emptyList()
                fun origin() {}
                fun report() {}
                inline fun <reified T : MutableCollection<*>> probe() {
                    origin()
                    val value: Any = ReadOnlyList()
                    (value as? $targetType)?.let { report() }
                }
                fun host() = probe<java.util.List<*>>()
                """.trimIndent(),
            )
        }
        val localObject = expectedDormant.mapValues { (targetType, _) ->
            isReportDormant(
                """
                fun origin() {}
                fun report() {}
                inline fun <reified T : MutableCollection<*>> probe() {
                    origin()
                    val value: Any = object : List<Int> by emptyList() {
                        override fun toString(): String { report(); return "" }
                    }
                    (value as? $targetType)?.toString()
                }
                fun host() = probe<java.util.List<*>>()
                """.trimIndent(),
            )
        }
        mapOf("direct" to direct, "localObject" to localObject) shouldBe mapOf(
            "direct" to expectedDormant,
            "localObject" to expectedDormant,
        )
    }

    private fun isReportDormant(code: String): Boolean {
        val file = compileContentForTest(code)
        val context = checkedContext(file)
        val calls = file.collectDescendantsOfType<KtCallExpression>()
        val origin = calls.single { it.calleeExpression?.text == "origin" }
        val report = calls.single { it.calleeExpression?.text == "report" }
        return ReceiverValueUses(context).isInDormantCode(report, origin)
    }

    private fun checkedContext(file: KtFile): BindingContext = env.getContextForPaths(listOf(file)).also { context ->
        val errors = context.diagnostics.all().filter { it.severity == Severity.ERROR }
        errors.map(DefaultErrorMessages::render) shouldBe emptyList()
    }

    @Test
    fun `matches cast targets to raw Java ancestors`() {
        val setup = """
            class Raw : java.lang.Comparable<Int> {
                override fun compareTo(other: Int): Int = 0
            }
        """.trimIndent()
        reachability(
            dormant = mapOf(
                "unrelated mapped interface" to
                    "$setup\n(Raw() as? java.lang.CharSequence)?.let { $REFLECTIVE_CALL }\ntrue",
            ),
            active = mapOf(
                "raw interface" to "$setup\n(Raw() as? java.lang.Comparable<*>)?.let { $REFLECTIVE_CALL }\ntrue",
                "mapped Java downcast" to """
                    fun source(): java.io.Serializable = java.lang.String("x")
                    (source() as? java.lang.String)?.let { $REFLECTIVE_CALL }
                    true
                """.trimIndent(),
                "raw interface array" to "$setup\n" + """
                    val values = arrayOf(Raw())
                    (values as? Array<java.lang.Comparable<*>>)?.let { $REFLECTIVE_CALL }
                    true
                """.trimIndent(),
            ),
        )
    }

    // A result that derives from the receiver of a scope call already needs the path that produced the receiver.
    @Test
    fun `resolves chained scope results within the file visit budget`() {
        val sites = List(CHAINED_SCOPE_SITES) { "Node()" }.joinToString("\n")
        val chain = List(CHAINED_SCOPE_CALLS) { ".let { it.self() }" }.joinToString("")
        val code = constructionCode(
            """
                class Local { init { publish() } }
                Local::class.constructors.count { handle ->
                    class Idle { fun late() { $REFLECTIVE_CALL } }
                    class Node {
                        fun self() = this
                        fun chain() = this$chain
                    }
                    $sites
                    Node().chain()
                    true
                }
            """.trimIndent(),
            members = "",
        )
        assertScopeVisitBudget(code)
    }

    @Test
    fun `resolves chained scope results that pass a captured receiver within the file visit budget`() {
        val sites = List(CHAINED_SCOPE_SITES - 1) { "Node(); Input()" }.joinToString("\n")
        val chain = List(CAPTURED_SCOPE_CALLS) { ".let { result }" }.joinToString("")
        val code = constructionCode(
            """
                class Local { init { publish() } }
                Local::class.constructors.count { handle ->
                    class Idle { fun late() { $REFLECTIVE_CALL } }
                    class Input
                    class Node {
                        fun self() = this
                        fun Input.chain(): Node {
                            val result = this@Node.self()
                            return this$chain
                        }
                    }
                    $sites
                    Node().run { Input().chain() }
                    true
                }
            """.trimIndent(),
            members = "",
        )
        assertScopeVisitBudget(code)
    }

    @Test
    fun `removes redundant receiver paths without merging invocation bindings`() {
        val file = compileContentForTest("class Node; fun caller() { Node() }")
        val context = env.getContextForPaths(listOf(file))
        val node = file.collectDescendantsOfType<KtClass>().single()
        val body = file.collectDescendantsOfType<KtNamedFunction>().single()
        val allocation = file.collectDescendantsOfType<KtCallExpression>().single()
        val type = requireNotNull(context[BindingContext.CLASS, node])
        val instance = ReceiverInstance(type)
        val allocated = ReceiverInstance(type, allocation)
        val binding = ReachabilityActivation(body, instance)
        val otherBinding = ReachabilityActivation(body, allocated)
        val required = CallableResult(allocation, instance)
        val extra = ReachabilityActivation(node)
        val gate = ReachabilityActivation(body)
        val paths = listOf(listOf(required, extra), listOf(required), listOf(extra, required))
        val resolution = ReceiverResolution(
            candidates = listOf(
                ReceiverCandidate(instance, listOf(required, binding, extra)),
                ReceiverCandidate(instance, listOf(binding, required)),
                ReceiverCandidate(instance, listOf(required, binding)),
                ReceiverCandidate(instance, listOf(required, binding, otherBinding)),
                ReceiverCandidate(allocated, listOf(required, binding)),
            ),
            nullPaths = paths,
            unknownPaths = paths.map { UnknownReceiverPath(it, setOf(type)) } + UnknownReceiverPath(listOf(required, extra)),
        )
        val result = resolution.requiringAny(listOf(listOf(gate), listOf(extra, gate)))
        result.candidates.map { it.instance to it.prerequisites.toSet() }.toSet() shouldBe setOf(
            instance to setOf(required, binding, gate),
            instance to setOf(required, binding, otherBinding, gate),
            allocated to setOf(required, binding, gate),
        )
        result.candidates.size shouldBe 3
        result.nullPaths.map { it.toSet() } shouldBe listOf(setOf(required, gate))
        result.unknownPaths.map { it.bounds to it.prerequisites.toSet() }.toSet() shouldBe setOf(
            setOf(type) to setOf(required, gate),
            emptySet<ClassDescriptor>() to setOf(required, extra, gate),
        )
    }

    private fun assertScopeVisitBudget(code: String) {
        val file = compileContentForTest(code)
        val context = env.getContextForPaths(listOf(file))
        val rule = AvoidMutableCollections(TestConfig("allowPrivateAndLocal" to "true"))
        assertTimeoutPreemptively(Duration.ofSeconds(5)) { rule.visitFile(file, context) }
        rule.findings.mapNotNull { (it.entity.ktElement?.parent as? KtParameter)?.name } shouldBe
            listOf("beforePublication")
    }

    @Test
    fun `retains the type and nullability of an external extension receiver through another extension`() {
        val setup = """
            class Fallback : Listener { override fun on() { $REFLECTIVE_CALL } }
            fun Listener?.dump() {
                val actual = this ?: Fallback()
                actual.on()
            }
            fun Listener?.relay() = this.dump()
        """.trimIndent()
        val topLevel = """
            interface Listener { fun on() }
            class External : Listener { override fun on() {} }
        """.trimIndent()
        reachability(
            dormant = mapOf(
                "non-null direct" to "$setup\nExternal().dump()\ntrue",
                "non-null forwarded" to "$setup\nExternal().relay()\ntrue",
                "incompatible external subtype" to """
                    class Local
                    fun Any?.dump() {
                        (this as? Local)?.let { $REFLECTIVE_CALL }
                    }
                    "text".dump()
                    true
                """.trimIndent(),
            ),
            active = mapOf(
                "null direct" to "$setup\n(null as Listener?).dump()\ntrue",
                "null forwarded" to "$setup\n(null as Listener?).relay()\ntrue",
            ),
            fixture = Fixture(topLevel = topLevel),
        )
    }

    @Test
    fun `requires direct callback invocations to produce a receiver`() {
        val setup = """
            open class Base
            class Selected : Base()
            class Sibling : Base() {
                val each: (() -> Int) -> Int = { it() }
                fun eachMember(block: () -> Int) = block()
            }
            class Holder {
                val value: Int get() { $REFLECTIVE_CALL; return 0 }
            }
            val holder = Holder()
            class Result { fun use() { $REFLECTIVE_CALL } }
            fun action(): Int { $REFLECTIVE_CALL; return 0 }
            fun Sibling?.nullable(block: () -> Int) = block()
            val base: Base = Selected()
        """.trimIndent()
        val calls = mapOf(
            "lambda" to "each { $REFLECTIVE_CALL; 0 }",
            "function reference" to "each(::action)",
            "property reference" to "each(holder::value)",
            "regular method" to "eachMember { $REFLECTIVE_CALL; 0 }",
        )
        val dormant = calls.mapValues { (_, call) -> "$setup\n(base as Sibling).$call\ntrue" }
        val active = calls.mapValues { (_, call) -> "$setup\nSibling().$call\ntrue" }
        reachability(
            dormant = dormant + mapOf(
                "unconstructed receiver" to
                    "$setup\nfun make(): Base = Selected()\n(make() as Sibling).let { $REFLECTIVE_CALL }\ntrue",
                "result of a skipped call" to
                    "$setup\nfun make(): Base = Selected()\n(make() as Sibling).let { Result() }.use()\ntrue",
                "chained result of a skipped call" to
                    "$setup\nfun make(): Base = Selected()\n(make() as Sibling).let { Result() }.let { it }.use()\ntrue",
                "disjoint external cast" to "(1 as String).let { $REFLECTIVE_CALL }\ntrue",
                "disjoint external safe cast" to "(1 as? String)?.let { $REFLECTIVE_CALL }\ntrue",
            ),
            active = active + mapOf(
                "constructed receiver" to
                    "$setup\nfun make(): Base = Sibling()\n(make() as Sibling).let { $REFLECTIVE_CALL }\ntrue",
                "result of a reachable call" to
                    "$setup\nfun make(): Base = Sibling()\n(make() as Sibling).let { Result() }.use()\ntrue",
                "chained result of a reachable call" to
                    "$setup\nfun make(): Base = Sibling()\n(make() as Sibling).let { Result() }.let { it }.use()\ntrue",
                "nullable extension" to "$setup\n(base as? Sibling).nullable { $REFLECTIVE_CALL; 0 }\ntrue",
            ),
        )
    }

    @Test
    fun `honors the runtime types a safe cast can test`() {
        val topLevel = """
            interface Listener { fun on() }
            open class Base : Listener { override fun on() {} }
            class Only : Base()
            fun source(): Base = Base()
            fun nullableSource(): Base? = Only()
            fun only(): Only = Only()
            interface Marker
            fun marked(): Marker = object : Marker, Listener { override fun on() {} }
            sealed class Closed : Listener
            class Leaf : Closed() { override fun on() {} }
            fun closed(): Closed = Leaf()
        """.trimIndent()
        val fallback = "object : Listener { override fun on() { $REFLECTIVE_CALL } }"
        val branch = "val l: Listener = (alias as? Only) ?: $fallback\nl.on()"
        val array = "val values = arrayOf(1)\nval l: Listener = (values as? Array<ELEMENT>)?.let { only() } ?: $fallback\nl.on()\ntrue"
        reachability(
            dormant = mapOf(
                "widened immutable alias" to "val alias: Base = only()\n$branch\ntrue",
                "dominating type check" to "val alias = nullableSource()\nif (alias is Only) {\n$branch\n}\ntrue",
                "exiting guard" to "val alias = source()\nif (alias !is Only) return@count true\n$branch\ntrue",
                "overlapping interfaces" to """
                    val alias = marked()
                    if (alias is Listener) {
                        val l = (alias as? Listener) ?: $fallback
                        l.on()
                    }
                    true
                """.trimIndent(),
                "sealed hierarchy" to "val l: Listener = (closed() as? Leaf) ?: $fallback\nl.on()\ntrue",
                "matching array" to array.replace("ELEMENT", "Int"),
            ),
            active = mapOf(
                "disjoint array" to array.replace("ELEMENT", "String"),
                "type check without exit" to "val alias = source()\nif (alias is Only) Unit\n$branch\ntrue",
            ),
            fixture = Fixture(topLevel = topLevel),
        )
        reachability(
            dormant = emptyMap(),
            active = mapOf("unresolved target" to "val l: Listener = (Only() as? Missing) ?: $fallback\nl.on()\ntrue"),
            fixture = Fixture(topLevel = topLevel, compiles = false),
        )
    }

    @Test
    fun `keeps the Elvis fallback of a reified safe cast reachable`() {
        val file = compileContentForTest(
            """
            fun origin() {}
            fun report() {}
            interface Listener { fun on() }
            open class Base : Listener { override fun on() {} }
            class Special : Base()
            fun source(): Base = Base()
            inline fun <reified T : Base> probe() {
                origin()
                val value: Listener = (source() as? T) ?: object : Listener {
                    override fun on() { report() }
                }
                value.on()
            }
            fun host() = probe<Special>()
            """.trimIndent(),
        )
        val context = env.getContextForPaths(listOf(file))
        val calls = file.collectDescendantsOfType<KtCallExpression>()
        val origin = calls.single { it.calleeExpression?.text == "origin" }
        val report = calls.single { it.calleeExpression?.text == "report" }
        ReceiverValueUses(context).isInDormantCode(report, origin) shouldBe false
    }

    @Test
    fun `runs a safe call on a member read when starting inside a local member`() {
        val results = listOf("", "Owner(null)").map { construction ->
            val file = compileContentForTest(
                """
                fun origin() {}
                fun report() {}
                fun unused() {}
                fun host() {
                    class Owner(val next: Owner?) {
                        fun probe() {
                            origin()
                            next?.let { report() }
                            val never = { unused() }
                        }
                    }
                    $construction
                }
                """.trimIndent(),
            )
            val context = env.getContextForPaths(listOf(file))
            val calls = file.collectDescendantsOfType<KtCallExpression>()
            val origin = calls.single { it.calleeExpression?.text == "origin" }
            val uses = ReceiverValueUses(context)
            listOf("report", "unused").map { name ->
                uses.isInDormantCode(calls.single { it.calleeExpression?.text == name }, origin)
            }
        }
        results shouldBe listOf(listOf(false, true), listOf(false, true))
    }

    @Test
    fun `runs a safe call on an extension receiver of an external subtype`() {
        val setup = """
            fun Any?.dump() {
                this?.let { $REFLECTIVE_CALL }
            }
        """.trimIndent()
        reachability(
            dormant = mapOf("null receiver" to "$setup\n(null as Any?).dump()\ntrue"),
            active = mapOf("external subtype" to "$setup\n\"text\".dump()\ntrue"),
        )
    }

    @Test
    fun `dispatches on an extension receiver to the bound instance only`() {
        // A local base keeps the construction of `Sibling` from exposing it to an external constructor.
        val setup = """
            open class Base {
                open fun fire() {}
            }
            class Selected : Base()
            class Sibling : Base() {
                override fun fire() { $REFLECTIVE_CALL }
            }
            fun Base.go() {
                this.fire()
            }
            val other = Sibling()
        """.trimIndent()
        reachability(
            dormant = mapOf("other instance" to "$setup\nSelected().go()\ntrue"),
            active = mapOf("overriding instance" to "$setup\nother.go()\ntrue"),
        )
    }

    @Test
    fun `falls back from a safe cast that can fail`() {
        val fallback = "object : Listener {\noverride fun on() { $REFLECTIVE_CALL }\n}"
        val topLevel = """
            interface Listener { fun on() }
            open class SpecialListener : Listener { override fun on() {} }
            fun source(): Listener = SpecialListener()
            fun special(): SpecialListener = SpecialListener()
        """.trimIndent()
        reachability(
            dormant = mapOf(
                "guaranteed upcast" to "val l: Listener = (special() as? Listener) ?: $fallback\nl.on()\ntrue",
            ),
            active = mapOf(
                "external operand" to "val l: Listener = (source() as? SpecialListener) ?: $fallback\nl.on()\ntrue",
            ),
            fixture = Fixture(topLevel = topLevel),
        )
        val local = "val x: Any = Selected()\nval l: Listener = (x as? Listener) ?: $fallback\nl.on()\ntrue"
        reachability(
            dormant = mapOf(
                "local upcast" to "class Selected : Listener {\noverride fun on() {}\n}\n$local",
            ),
            active = mapOf("incomplete ancestry" to "class Selected : Missing()\n$local"),
            fixture = Fixture(topLevel = topLevel, compiles = false),
        )
    }

    @Test
    fun `keeps casts with unresolved types undecided`() {
        val base = "open class Base\nclass Selected : Base()\nclass Sibling : Base()\nval base: Base = Selected()"
        val ext = "fun Base.ext() {\n$REFLECTIVE_CALL\n}"
        val hidden = "class Hidden : MissingBase()"
        reachability(
            dormant = mapOf(
                "resolved cast beside an unresolved call" to
                    "$base\n$ext\nval missing = MissingLibrary.create()\n(base as? Sibling)?.ext()\ntrue",
                "resolved hierarchy beside an unresolved one" to
                    "$hidden\nclass Plain\nval value: Any = Plain()\n(value as? Marker)?.let { $REFLECTIVE_CALL }\ntrue",
            ),
            active = mapOf(
                "unresolved cast type" to "$base\n$ext\nval cast: Base? = base as? MissingType\ncast?.ext()\ntrue",
                "operand with an unresolved supertype" to
                    "$hidden\nval value: Any = Hidden()\n(value as? Marker)?.let { $REFLECTIVE_CALL }\ntrue",
            ),
            fixture = Fixture(topLevel = "interface Marker", compiles = false),
        )
    }

    @Test
    fun `binds the lambda of a scope call to the value the call passes it`() {
        val types = "open class Base { open fun go() {} }\nclass Impl : Base() { override fun go() { $REFLECTIVE_CALL } }"
        val on = "fun Base.on(block: Base.() -> Unit) {\nblock()\n}"
        reachability(
            dormant = mapOf(
                "with" to "$types\nImpl()\nwith(Base()) { go() }\ntrue",
                "apply" to "$types\nImpl()\nBase().apply { go() }\ntrue",
                "run" to "$types\nImpl()\nBase().run { go() }\ntrue",
                "let" to "$types\nImpl()\nBase().let { it.go() }\ntrue",
                "also" to "$types\nImpl()\nBase().also { it.go() }\ntrue",
            ),
            active = mapOf(
                "with" to "$types\nwith(Impl()) { go() }\ntrue",
                "apply on a wider variable" to "$types\nval b: Base = Impl()\nb.apply { go() }\ntrue",
                "let" to "$types\nImpl().let { it.go() }\ntrue",
                "unknown higher-order function" to "$types\n$on\nImpl().on { go() }\ntrue",
            ),
        )
    }

    @Test
    fun `follows the value that a generic external call returns`() {
        val types = "open class Base { open fun go() {} }\nclass Impl : Base() { override fun go() { $REFLECTIVE_CALL } }"
        reachability(
            dormant = mapOf(
                "let result" to "$types\nImpl()\nBase().let { it }.go()\ntrue",
                "also result" to "$types\nImpl()\nBase().also { }.go()\ntrue",
                "first element" to "$types\nImpl()\nlistOf(Base()).first().go()\ntrue",
            ),
            active = mapOf(
                "let result" to "$types\nval b: Base = Impl()\nb.let { it }.go()\ntrue",
                "also result" to "$types\nval b: Base = Impl()\nb.also { }.go()\ntrue",
                "first element" to "$types\nlistOf<Base>(Impl()).first().go()\ntrue",
            ),
        )
    }

    @Test
    fun `consumes Unit scope results without consuming the discarded value`() {
        val hook = "class Hook { override fun hashCode(): Int { $REFLECTIVE_CALL; return 0 } }"
        val constructing = "class Hook { init { $REFLECTIVE_CALL } }"
        reachability(
            dormant = mapOf(
                "run" to "$hook\nrun<Unit> { Hook() }.hashCode()\ntrue",
                "let" to "$hook\nUnit.let<Unit, Unit> { Hook() }.hashCode()\ntrue",
                "with" to "$hook\nwith<Unit, Unit>(Unit) { Hook() }.hashCode()\ntrue",
                "published Unit result" to "$hook\nPublished.retained = run<Unit> { Hook() }\ntrue",
            ),
            active = mapOf("initializer is still executed" to "$constructing\nrun<Unit> { Hook() }.hashCode()\ntrue"),
        )
    }

    @Test
    fun `dispatches on a callable reference result at the call that returned it`() {
        val hook = "class Hook : Target { override fun go() { $REFLECTIVE_CALL } }"
        val factory = "$hook\nfun make(): Target = Hook()"
        val takingInput = "$hook\nfun make(input: Int): Target = Hook()"
        val inners = """
            open class Outer {
                open fun go() {}
                inner class Inner { fun invokeOuter() { go() } }
            }
            class Other : Outer() { override fun go() { $REFLECTIVE_CALL } }
        """.trimIndent()
        reachability(
            dormant = mapOf(
                "discarded local callable result" to "$factory\nrun(::make)\ntrue",
                "discarded constructor result" to "$hook\nval make = ::Hook\nmake()\ntrue",
                "bound inner constructor on unrelated outer" to
                    "$inners\nOther()\nval make = Outer()::Inner\nmake().invokeOuter()\ntrue",
            ),
            active = mapOf(
                "constructor reference directly invoked" to "$hook\n(::Hook)().go()\ntrue",
                "constructor reference through a widened alias" to "$hook\nval make: () -> Target = ::Hook\nmake().go()\ntrue",
                "local factory reference" to "$factory\nval build = ::make\nbuild().go()\ntrue",
                "bound member factory" to "$hook\nclass Holder { fun make(): Target = Hook() }\n" +
                    "run(Holder()::make).go()\ntrue",
                "run" to "$factory\nrun(::make).go()\ntrue",
                "let" to "$takingInput\n1.let(::make).go()\ntrue",
                "with" to "$takingInput\nwith(1, ::make).go()\ntrue",
                "bound inner constructor" to "$inners\nval make = Other()::Inner\nmake().invokeOuter()\ntrue",
            ),
            fixture = Fixture(topLevel = "interface Target { fun go() }"),
        )
    }

    @Test
    fun `does not run a private delegated setter of an escaped owner`() {
        val operators = """
            operator fun Int.getValue(owner: Any?, prop: kotlin.reflect.KProperty<*>): Int = this
            operator fun Int.setValue(owner: Any?, prop: kotlin.reflect.KProperty<*>, value: Int) {
                $REFLECTIVE_CALL
            }
        """.trimIndent()
        reachability(
            dormant = mapOf(
                "private setter" to "$operators\nclass Holder {\nvar v by 1\nprivate set\n}\nPublished.retained = Holder()\ntrue",
                "protected setter" to
                    "$operators\nclass Holder {\nvar v by 1\nprotected set\n}\nPublished.retained = Holder()\ntrue",
            ),
            active = mapOf(
                "public setter" to "$operators\nclass Holder {\nvar v by 1\n}\nPublished.retained = Holder()\ntrue",
            ),
        )
    }

    @Test
    fun `an inherited val does not expose an override var setter`() {
        val operators = """
            operator fun Int.getValue(owner: Any?, prop: kotlin.reflect.KProperty<*>): Int = this
            operator fun Int.setValue(owner: Any?, prop: kotlin.reflect.KProperty<*>, value: Int) {
                $REFLECTIVE_CALL
            }
        """.trimIndent()
        val custom = """
            class Hook : Parent() {
                final override var value: Int = 0
                    protected set(v) { $REFLECTIVE_CALL; field = v }
            }
        """.trimIndent()
        val delegated = "$operators\nclass Hook : Parent() { final override var value: Int by 1\nprotected set\n}"
        val exposed = "Published.retained = Hook()\ntrue"
        reachability(
            dormant = mapOf(
                "custom protected setter" to "$custom\n$exposed",
                "delegated protected setter" to "$delegated\n$exposed",
            ),
            active = emptyMap(),
            fixture = Fixture(topLevel = "open class Parent { open val value: Int = 0 }"),
        )
        reachability(
            dormant = emptyMap(),
            active = mapOf(
                "custom setter overrides a writable property" to "$custom\nHook().update()\ntrue",
                "delegate setter overrides a writable property" to "$delegated\nHook().update()\ntrue",
            ),
            fixture = Fixture(topLevel = """
                open class Parent {
                    open var value: Int = 0
                        protected set
                    fun update() { value = 1 }
                }
            """.trimIndent()),
        )
    }

    private fun registries(snippets: Map<String, String>, members: (String) -> String = { "" }): String =
        snippets.entries.joinToString("\n") { (name, snippet) -> registry(name, snippet.trimIndent(), members(name)) }

    private fun registry(name: String, body: String, members: String = ""): String = """
        |class $name(var writer: (Int) -> Unit = { initial -> println(initial) }) {
        |    fun publish(): Int { escaped = this; return 1 }
        |    $members
        |    val token = run {
        |        $body
        |        0
        |    }
        |}
        |fun check$name() = $name().apply { writer(0) }
    """.trimMargin()

    private fun delegation(size: Int, finalArgument: String = "0"): String {
        val parameters = (1..size).joinToString(", ") { "x$it: Int" }
        val arguments = (1..size).joinToString(", ") { if (it == size) finalArgument else "0" }
        return """
            class Local($parameters) { constructor() : this($arguments) }
            Local()
        """.trimIndent()
    }

    private fun reflectiveHandle(): String = """
        val constructor = Local::class.constructors.single()
        constructor.isAccessible = true
    """.trimIndent()

    private fun findingsAfterConstructorPredicate(
        predicate: String,
        handles: String = "val handles: Collection<kotlin.reflect.KFunction<*>> = Local::class.constructors",
        fixture: Fixture = Fixture(),
    ): List<String?> {
        return findingsAfterConstruction(
            """
            class Local { init { publish() } }
            $handles
            handles.count { handle ->
                $predicate
            }
            """.trimIndent(),
            fixture,
        )
    }

    // Declarations outside the analyzed block. A snippet that cannot compile is linted without compiling it.
    private data class Fixture(val members: String = "", val topLevel: String = "", val compiles: Boolean = true)

    private fun findingsAfterConstruction(body: String, members: String = ""): List<String?> =
        findingsAfterConstruction(body, Fixture(members = members))

    private fun findingsAfterConstruction(body: String, fixture: Fixture): List<String?> {
        val rule = AvoidMutableCollections(TestConfig("allowPrivateAndLocal" to "true"))
        val code = constructionCode(body, fixture.members, fixture.topLevel)
        val findings = if (fixture.compiles) {
            rule.compileAndLintWithContext(env, code)
        } else {
            rule.lintWithContext(env, code)
        }
        return findings.mapNotNull { (it.entity.ktElement?.parent as? KtParameter)?.name }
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

    private fun registrationParameters(code: String): Map<String, Set<String>?> {
        val file = compileContentForTest(code)
        return registrationParameters(file, env.getContextForPaths(listOf(file)))
    }

    private fun registrationParameters(file: KtFile, context: BindingContext): Map<String, Set<String>?> {
        val flow = LocalControlFlow(context, env.configuration.languageVersionSettings)
        return file.declarations.filterIsInstance<KtNamedFunction>().mapNotNull { function ->
            val call = function.collectDescendantsOfType<KtCallExpression>()
                .singleOrNull { it.calleeExpression?.text == "writer" }
            val read = call?.calleeExpression as? KtNameReferenceExpression
            read?.let {
                val parameters = flow.registrationRead(it)?.values?.flatMap { value ->
                    value.collectDescendantsOfType<KtParameter>().mapNotNull { parameter -> parameter.name }
                }?.toSet()
                checkNotNull(function.name) to parameters
            }
        }.toMap()
    }
}

private const val WIDE_ALLOCATIONS = 400

private const val CHAINED_SCOPE_SITES = 9

private const val CHAINED_SCOPE_CALLS = 4

private const val CAPTURED_SCOPE_CALLS = 6

private const val REFLECTIVE_CALL = "handle.isAccessible = true; handle.call(this@Registry.apply {})"
