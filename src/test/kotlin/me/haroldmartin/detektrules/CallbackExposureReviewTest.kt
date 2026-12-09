package me.haroldmartin.detektrules

import io.gitlab.arturbosch.detekt.rules.KotlinCoreEnvironmentTest
import io.gitlab.arturbosch.detekt.test.TestConfig
import io.gitlab.arturbosch.detekt.test.compileAndLintWithContext
import io.kotest.matchers.shouldBe
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreEnvironment
import org.jetbrains.kotlin.psi.KtParameter
import org.junit.jupiter.api.Test

@KotlinCoreEnvironmentTest
internal class CallbackExposureReviewTest(private val env: KotlinCoreEnvironment) {
    @Test
    fun `follows stored callable values and delegated state without relying on their wrappers`() {
        val code = """
        import kotlin.reflect.KProperty
        interface Action { fun run() }
        class Registry<T>(var handler: T? = null, var action: Action? = null,
            var actions: List<() -> Unit> = emptyList()) {
            val queues = mutableMapOf<String, String.() -> Unit>()
        }
        fun extensionResult() = Registry<(MutableList<Int>) -> Unit>().apply {
            val live: (MutableList<Int>) -> Unit = { retainedExtension: MutableList<Int> -> retainedExtension.clear() }
            queues.getOrPut("key") { return@getOrPut { handler = live } }
        }
        fun extensionResultDirect() = Registry<(MutableList<Int>) -> Unit>().apply {
            queues.getOrPut("key") { return@getOrPut { handler = { directExtension: MutableList<Int> -> directExtension.clear() } } }
        }
        fun referenceThroughObject() = Registry<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { methodBefore: MutableList<Int> -> methodBefore.clear() }
            action = object : Action {
                override fun run() { actions = listOf(this::install) }
                private fun install() { handler = cb }
            }
            cb = { methodAfter: MutableList<Int> -> methodAfter.clear() }
        }
        fun referenceThroughObjectDirect() = Registry<(MutableList<Int>) -> Unit>().apply {
            action = object : Action {
                override fun run() { actions = listOf(this::install) }
                private fun install() { handler = { directMethod: MutableList<Int> -> directMethod.clear() } }
            }
        }
        class Wrapper<T>(val registry: Registry<T>)
        class SharedDelegate<T>(private val shared: Registry<T>) {
            operator fun getValue(owner: Any?, property: KProperty<*>): Wrapper<T> = Wrapper(shared)
        }
        class Holder<T> {
            val backing = Registry<T>()
            val wrapper by SharedDelegate(backing)
        }
        fun wrappedSharedState() = Holder<(MutableList<Int>) -> Unit>().apply {
            wrapper.registry.handler = { viaWrapper: MutableList<Int> -> viaWrapper.clear() }
        }
        object Published {
            var runWriter: (() -> Unit)? = null
            fun read() { runWriter?.invoke() }
        }
        class Publisher(registry: Leaky<*>) {
            init { Published.runWriter = { registry.writer?.invoke() } }
            operator fun getValue(owner: Any?, property: KProperty<*>): Int = 0
        }
        class Leaky<T>(var handler: T? = null, var writer: (() -> Unit)? = null, var reader: (() -> Unit)? = null) {
            val leaks by Publisher(this)
        }
        fun delegatedPublication() = Leaky<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { beforePublication: MutableList<Int> -> beforePublication.clear() }
            writer = { cb = { ranBeforeClear: MutableList<Int> -> ranBeforeClear.clear() } }
            Published.read()
            writer = null
            reader = { handler = cb }
        }
        """
        names(code) shouldBe listOf(
            "retainedExtension",
            "directExtension",
            "methodBefore",
            "methodAfter",
            "viaWrapper",
            "beforePublication",
            "ranBeforeClear",
        )
    }

    @Test
    fun `follows a protected hook called by an inherited public method`() {
        val code = """
        abstract class Hook {
            fun run() { perform() }
            protected abstract fun perform()
            protected abstract fun unused()
        }
        class Registry<T>(var handler: T? = null, var hook: Hook? = null)
        fun example() = Registry<(MutableList<Int>) -> Unit>().apply {
            hook = object : Hook() {
                override fun perform() { handler = { reachable: MutableList<Int> -> reachable.clear() } }
                override fun unused() { handler = { unreachable: MutableList<Int> -> unreachable.clear() } }
            }
        }
        """
        names(code) shouldBe listOf("reachable")
    }

    @Test
    fun `follows only the effective hook calls of an exposed object`() {
        val code = """
            abstract class Hook {
                open fun runHook() { run { perform() } }
                protected abstract fun perform()
                fun forward(other: Hook) { other.run { perform() } }
                fun discarded() {
                    val unused = { perform() }
                }
            }
            class Registry<T>(var handler: T? = null, var hook: Hook? = null)
            fun inherited() = Registry<(MutableList<Int>) -> Unit>().apply {
                hook = object : Hook() {
                    override fun perform() { handler = { reached: MutableList<Int> -> reached.clear() } }
                }
            }
            fun hidden() = Registry<(MutableList<Int>) -> Unit>().apply {
                hook = object : Hook() {
                    override fun runHook() {}
                    override fun perform() { handler = { viaParameter: MutableList<Int> -> viaParameter.clear() } }
                }
            }
            fun explicitSuper() = Registry<(MutableList<Int>) -> Unit>().apply {
                hook = object : Hook() {
                    override fun runHook() { super.runHook() }
                    override fun perform() { handler = { throughSuper: MutableList<Int> -> throughSuper.clear() } }
                }
            }
        """
        names(code) shouldBe listOf("reached", "viaParameter", "throughSuper")
    }

    @Test
    fun `an empty override hides its inherited protected hook`() {
        val code = """
            abstract class Hook {
                open fun runHook() { perform() }
                protected abstract fun perform()
            }
            class Registry<T>(var handler: T? = null, var hook: Hook? = null)
            fun inherited() = Registry<(MutableList<Int>) -> Unit>().apply {
                hook = object : Hook() {
                    override fun perform() { handler = { reached: MutableList<Int> -> reached.clear() } }
                }
            }
            fun hidden() = Registry<(MutableList<Int>) -> Unit>().apply {
                hook = object : Hook() {
                    override fun runHook() {}
                    override fun perform() { handler = { hidden: MutableList<Int> -> hidden.clear() } }
                }
            }
        """
        names(code) shouldBe listOf("reached")
    }

    @Test
    fun `follows invoked hook helpers and skips empty traversals and distinct receivers`() {
        val code = """
            abstract class Hook {
                protected abstract fun perform()
            }
            abstract class Local : Hook() {
                fun runHook() {
                    fun dormant() { never() }
                    fun invokeHook() { perform() }
                    invokeHook()
                }
                protected abstract fun never()
            }
            abstract class Traversal : Hook() {
                fun runHook() {
                    emptyList<Unit>().forEach { never() }
                    listOf(Unit).forEach { perform() }
                }
                protected abstract fun never()
            }
            abstract class Separate : Hook() {
                fun runHook() {
                    val other: Separate = object : Separate() { override fun perform() {} }
                    other.run { perform() }
                }
            }
            class Registry<T, H>(var handler: T? = null, var hook: H? = null)
            fun local() = Registry<(MutableList<Int>) -> Unit, Local>().apply {
                hook = object : Local() {
                    override fun perform() { handler = { invoked: MutableList<Int> -> invoked.clear() } }
                    override fun never() { handler = { dormant: MutableList<Int> -> dormant.clear() } }
                }
            }
            fun traversal() = Registry<(MutableList<Int>) -> Unit, Traversal>().apply {
                hook = object : Traversal() {
                    override fun perform() { handler = { nonempty: MutableList<Int> -> nonempty.clear() } }
                    override fun never() { handler = { empty: MutableList<Int> -> empty.clear() } }
                }
            }
            fun distinct() = Registry<(MutableList<Int>) -> Unit, Separate>().apply {
                hook = object : Separate() {
                    override fun perform() { handler = { distinct: MutableList<Int> -> distinct.clear() } }
                }
            }
        """
        names(code) shouldBe listOf("invoked", "nonempty")
    }

    @Test
    fun `follows scheduled receivers and skips callbacks a known callee discards`() {
        val cases = linkedMapOf(
            "bound" to "listOf(Unit).forEach(this::forward)",
            "foreignReference" to "val other: CLASS = object : CLASS() { override fun perform() {} }; " +
                "listOf(Unit).forEach(other::forward)",
            "self" to "listOf(this).asSequence().forEachIndexed { _, item -> item.perform() }",
            "possiblySelf" to "input.forEach { it.perform() }",
            "foreignElement" to "val other: CLASS = object : CLASS() { override fun perform() {} }; " +
                "listOf(other).forEach { it.perform() }",
            "empty" to "emptyList<CLASS>().forEach { it.perform() }",
            "discarded" to "discard { perform() }",
            "executed" to "execute { perform() }",
            "forwarded" to "relay { perform() }",
            "opaqueCall" to "opaque.run { perform() }",
        )
        val setup = """
            abstract class Hook { protected abstract fun perform() }
            abstract class Opaque { abstract fun run(action: () -> Unit) }
            fun discard(action: () -> Unit) {}
            fun execute(action: () -> Unit) { action() }
            fun relay(action: () -> Unit) { execute(action) }
            class Registry<T, H>(var handler: T? = null, var hook: H? = null)
        """.trimIndent()
        val fixtures = cases.entries.joinToString("\n") { (callback, expression) ->
            val type = "Hook" + callback.replaceFirstChar { it.uppercase() }
            val body = expression.replace("CLASS", type)
            """
            abstract class $type : Hook() {
                fun enter(input: List<$type>, opaque: Opaque) { $body }
                private fun forward(item: Unit) { perform() }
            }
            fun example$callback() = Registry<(MutableList<Int>) -> Unit, $type>().apply {
                hook = object : $type() {
                    override fun perform() { handler = { $callback: MutableList<Int> -> $callback.clear() } }
                }
            }
            """.trimIndent()
        }
        names("$setup\n$fixtures") shouldBe listOf("bound", "self", "possiblySelf", "executed", "forwarded", "opaqueCall")
    }


    @Test
    fun `honors only defaults used by a callback call`() {
        val cases = linkedMapOf(
            "inheritedDefault" to Pair("execute({ perform() })", true),
            "providedInherited" to Pair("execute({ perform() }, Unit)", true),
            "declaredDefault" to Pair("execute({ perform() })", false),
            "providedDeclared" to Pair("execute({ perform() }, Unit)", false),
            "unused" to Pair("discard { perform() }", false),
        )
        val declaration = """
            abstract class Hook {
                open fun execute(action: () -> Unit, done: Unit = action()) {}
                protected abstract fun perform()
            }
            fun discard(action: () -> Unit) {}
            class Registry<T, H>(var handler: T? = null, var hook: H? = null)
        """.trimIndent()
        val fixtures = cases.entries.joinToString("\n") { (callback, case) ->
            val (call, overrides) = case
            val type = "Hook" + callback.replaceFirstChar { it.uppercase() }
            val override = if (overrides) "final override fun execute(block: () -> Unit, result: Unit) {}" else ""
            """
            abstract class $type : Hook() {
                $override
                fun enter() { $call }
            }
            fun example$callback() = Registry<(MutableList<Int>) -> Unit, $type>().apply {
                hook = object : $type() {
                    override fun perform() { handler = { $callback: MutableList<Int> -> $callback.clear() } }
                }
            }
            """.trimIndent()
        }
        names("$declaration\n$fixtures") shouldBe listOf("inheritedDefault", "declaredDefault")
    }

    @Test
    fun `dispatches property callbacks on the instance that supplied the value`() {
        val cases = linkedMapOf(
            "implicitSelf" to "action(Unit)",
            "explicitSelf" to "this.action(Unit)",
            "aliasedSelf" to "val callback = this.forwarded; callback(Unit)",
            "explicitOther" to "val other = CLASS(); other.action(Unit)",
            "aliasedOther" to "val other = CLASS(); val callback = other.forwarded; callback(Unit)",
            "possibleOther" to "other.action(Unit)",
            "scheduledSelf" to "sequenceOf(Unit).onEach(this.action).toList()",
            "scheduledOther" to "val distinct = CLASS(); sequenceOf(Unit).onEach(distinct.action).toList()",
            "scopedSelf" to "with(this) { action(Unit) }",
            "scopedOther" to "with(CLASS()) { action(Unit) }",
        )
        val setup = "class Registry<T, H>(var handler: T? = null, var hook: H? = null)"
        val fixtures = cases.entries.joinToString("\n") { (callback, expression) ->
            val type = "Hook" + callback.replaceFirstChar { it.uppercase() }
            val body = expression.replace("CLASS", type)
            """
            open class $type {
                private val action: (Unit) -> Unit = { perform() }
                private val forwarded = action
                protected open fun perform() {}
                fun enter(other: $type) { $body }
            }
            fun example$callback() = Registry<(MutableList<Int>) -> Unit, $type>().apply {
                hook = object : $type() {
                    override fun perform() { handler = { $callback: MutableList<Int> -> $callback.clear() } }
                }
            }
            """.trimIndent()
        }
        names("$setup\n$fixtures") shouldBe listOf(
            "implicitSelf", "explicitSelf", "aliasedSelf", "possibleOther", "scheduledSelf", "scopedSelf",
        )
    }

    @Test
    fun `follows the receiver of property callbacks in other receiver scopes`() {
        val cases = linkedMapOf(
            "extensionScope" to "within { action(Unit) }",
            "directExtensionScope" to "within { perform() }",
            "caughtSelf" to "this.runCatching { action(Unit) }",
            "caughtOther" to "CLASS().runCatching { action(Unit) }",
            "nestedOther" to "CLASS().apply { run { action(Unit) } }",
            "explicitUnknown" to "within { listOf(this).forEach { it.perform() } }",
            "foreignDirectScope" to "CLASS().within { perform() }",
            "foreignPropertyScope" to "CLASS().within { action(Unit) }",
            "selfDirectScope" to "this.within { perform() }",
            "redirected" to "CLASS().within(this) { perform() }",
            "redirectedForeign" to "this.within(CLASS()) { perform() }",
            "eitherReceiver" to "CLASS().either(this) { perform() }",
            "directInvoke" to "CLASS().explicit(this) { perform() }",
            "nestedSelf" to "this.swap(CLASS()) { perform() }",
        )
        val setup = """
            fun <T> T.within(block: T.() -> Unit) { block() }
            fun <T> T.within(other: T, block: T.() -> Unit) { other.block() }
            fun <T> T.either(other: T, block: T.() -> Unit) {
                if (kotlin.random.Random.nextBoolean()) block() else other.block()
            }
            fun <T> T.explicit(other: T, block: T.() -> Unit) { block(other) }
            fun <T> T.swap(other: T, block: T.(T) -> Unit) { with(this) { block(other) } }
            class Registry<T, H>(var handler: T? = null, var hook: H? = null)
        """.trimIndent()
        val fixtures = cases.entries.joinToString("\n") { (callback, expression) ->
            val type = "Hook" + callback.replaceFirstChar { it.uppercase() }
            val body = expression.replace("CLASS", type)
            """
            open class $type {
                private val action: (Unit) -> Unit = { perform() }
                protected open fun perform() {}
                fun enter() { $body }
            }
            fun example$callback() = Registry<(MutableList<Int>) -> Unit, $type>().apply {
                hook = object : $type() {
                    override fun perform() { handler = { $callback: MutableList<Int> -> $callback.clear() } }
                }
            }
            """.trimIndent()
        }
        names("$setup\n$fixtures") shouldBe listOf(
            "extensionScope", "directExtensionScope", "caughtSelf", "explicitUnknown", "selfDirectScope",
            "redirected", "eitherReceiver", "directInvoke", "nestedSelf",
        )
    }

    @Test
    fun `runs a member scope helper's block on the helper's own receiver`() {
        val cases = linkedMapOf(
            "memberSelf" to "this.visit(CLASS()) { perform() }",
            "memberForeign" to "CLASS().visit(this) { perform() }",
            "nestedSelf" to "this.visitSelf(CLASS()) { perform() }",
            "nestedParameter" to "CLASS().visitOther(this, CLASS()) { perform() }",
            "nestedFresh" to "this.visitFresh(CLASS()) { perform() }",
        )
        val setup = "class Registry<T, H>(var handler: T? = null, var hook: H? = null)"
        val fixtures = cases.entries.joinToString("\n") { (callback, expression) ->
            val type = "Hook" + callback.replaceFirstChar { it.uppercase() }
            val body = expression.replace("CLASS", type)
            """
            open class $type {
                protected open fun perform() {}
                fun visit(other: $type, block: $type.($type) -> Unit) { block(other) }
                fun visitSelf(other: $type, block: $type.($type) -> Unit) {
                    with(this) { run { block(other) } }
                }
                fun visitOther(other: $type, value: $type, block: $type.($type) -> Unit) {
                    with(other) { block(value) }
                }
                fun visitFresh(other: $type, block: $type.($type) -> Unit) {
                    with($type()) { block(other) }
                }
                fun enter() { $body }
            }
            fun example$callback() = Registry<(MutableList<Int>) -> Unit, $type>().apply {
                hook = object : $type() {
                    override fun perform() { handler = { $callback: MutableList<Int> -> $callback.clear() } }
                }
            }
            """.trimIndent()
        }
        names("$setup\n$fixtures") shouldBe listOf("memberSelf", "nestedSelf", "nestedParameter")
    }

    @Test
    fun `compares inherited parameter aliases with substituted types`() {
        val code = """
            abstract class Match<T> {
                fun enter(other: Match<T>) { other.run { perform() } }
                protected abstract fun perform()
            }
            abstract class Mismatch<T> {
                fun enter(other: Mismatch<String>) { other.run { perform() } }
                protected abstract fun perform()
            }
            class Registry<T, H>(var handler: T? = null, var hook: H? = null)
            fun matching() = Registry<(MutableList<Int>) -> Unit, Match<Int>>().apply {
                hook = object : Match<Int>() {
                    override fun perform() { handler = { matching: MutableList<Int> -> matching.clear() } }
                }
            }
            fun mismatching() = Registry<(MutableList<Int>) -> Unit, Mismatch<Int>>().apply {
                hook = object : Mismatch<Int>() {
                    override fun perform() { handler = { mismatching: MutableList<Int> -> mismatching.clear() } }
                }
            }
        """
        names(code) shouldBe listOf("matching")
    }

    @Test
    fun `substitutes the exposed generic type for unknown callback elements`() {
        val code = """
            abstract class Matching<T> {
                fun enter(others: List<Matching<T>>) { others.forEach { it.perform() } }
                protected abstract fun perform()
            }
            abstract class Mismatching<T> {
                fun enter(others: List<Mismatching<String>>) { others.forEach { it.perform() } }
                protected abstract fun perform()
            }
            class Registry<T, H>(var handler: T? = null, var hook: H? = null)
            fun matching() = Registry<(MutableList<Int>) -> Unit, Matching<Int>>().apply {
                hook = object : Matching<Int>() {
                    override fun perform() { handler = { matching: MutableList<Int> -> matching.clear() } }
                }
            }
            fun mismatching() = Registry<(MutableList<Int>) -> Unit, Mismatching<Int>>().apply {
                hook = object : Mismatching<Int>() {
                    override fun perform() { handler = { mismatching: MutableList<Int> -> mismatching.clear() } }
                }
            }
        """
        names(code) shouldBe listOf("matching")
    }

    @Test
    fun `follows eager and invoked default values while skipping unused defaults`() {
        val cases = linkedMapOf(
            "entryDefault" to Pair("Unit", "fun execute(block: () -> Unit = { perform() }) { block() }"),
            "directDefault" to Pair("execute({})", "private fun execute(action: () -> Unit, done: Unit = perform()) {}"),
            "providedValue" to Pair("execute({}, Unit)", "private fun execute(action: () -> Unit, done: Unit = perform()) {}"),
            "invokedDefault" to Pair("execute()", "private fun execute(block: () -> Unit = { perform() }) { block() }"),
            "providedCallback" to Pair("execute {}", "private fun execute(block: () -> Unit = { perform() }) { block() }"),
            "discardedDefault" to Pair("execute()", "private fun execute(block: () -> Unit = { perform() }) {}"),
            "inheritedDefault" to Pair("execute()", "override fun execute(block: () -> Unit) { block() }"),
            "otherDefault" to Pair("val other = object : CASE() {}; other.execute()", ""),
        )
        val setup = """
            open class Other {
                protected open fun execute(block: () -> Unit = { perform() }) { block() }
                protected open fun perform() {}
            }
            class Registry<T, H>(var handler: T? = null, var hook: H? = null)
        """.trimIndent()
        val fixtures = cases.entries.joinToString("\n") { (callback, pair) ->
            val (call, method) = pair
            val name = "Hook" + callback.replaceFirstChar { it.uppercase() }
            val inherits = callback == "inheritedDefault" || callback == "otherDefault"
            val parent = if (inherits) " : Other()" else ""
            val declaration = if (inherits) "" else "protected abstract fun perform()"
            """
            abstract class $name$parent {
                $declaration
                $method
                fun enter() { ${call.replace("CASE", name)} }
            }
            fun example$callback() = Registry<(MutableList<Int>) -> Unit, $name>().apply {
                hook = object : $name() {
                    override fun perform() { handler = { $callback: MutableList<Int> -> $callback.clear() } }
                }
            }
            """.trimIndent()
        }
        names("$setup\n$fixtures") shouldBe listOf("entryDefault", "directDefault", "invokedDefault", "inheritedDefault")
    }

    @Test
    fun `resolves an unbound hook reference from its supplied receiver`() {
        val cases = linkedMapOf(
            "emittedSelf" to "listOf(this).forEach(CLASS::perform)",
            "storedSelf" to "val ref = CLASS::perform; listOf(this).forEach(ref)",
            "transformedSelf" to "sequenceOf(this).map(CLASS::perform).toList()",
            "directSelf" to "val ref = CLASS::perform; ref(this)",
            "explicitInvoke" to "val ref = CLASS::perform; ref.invoke(this)",
            "extensionInvoke" to "val ref: CLASS.() -> Unit = CLASS::perform; this.ref()",
            "implicitExtensionInvoke" to "val ref: CLASS.() -> Unit = CLASS::perform; ref()",
            "letSelf" to "this.let(CLASS::perform)",
            "withSelf" to "with(this, CLASS::perform)",
            "runSelf" to "this.run(CLASS::perform)",
            "alsoSelf" to "this.also(CLASS::perform)",
            "applySelf" to "this.apply(CLASS::perform)",
            "caughtSelf" to "this.runCatching(CLASS::perform)",
            "unknownInput" to "input.forEach(CLASS::perform)",
            "differentReceiver" to "listOf(CLASS()).forEach(CLASS::perform)",
            "differentLet" to "CLASS().let(CLASS::perform)",
            "differentWith" to "with(CLASS(), CLASS::perform)",
            "differentRun" to "CLASS().run(CLASS::perform)",
            "differentAlso" to "CLASS().also(CLASS::perform)",
            "differentApply" to "CLASS().apply(CLASS::perform)",
            "differentCaught" to "CLASS().runCatching(CLASS::perform)",
            "differentExtensionInvoke" to "val ref: CLASS.() -> Unit = CLASS::perform; CLASS().ref()",
            "emptyInput" to "emptyList<CLASS>().forEach(CLASS::perform)",
        )
        val setup = "class Registry<T, H>(var handler: T? = null, var hook: H? = null)"
        val fixtures = cases.entries.joinToString("\n") { (callback, expression) ->
            val type = "Hook" + callback.replaceFirstChar { it.uppercase() }
            val body = expression.replace("CLASS", type)
            """
            open class $type {
                protected open fun perform() {}
                fun enter(input: List<$type>) { $body }
            }
            fun example$callback() = Registry<(MutableList<Int>) -> Unit, $type>().apply {
                hook = object : $type() {
                    override fun perform() { handler = { $callback: MutableList<Int> -> $callback.clear() } }
                }
            }
            """.trimIndent()
        }
        names("$setup\n$fixtures") shouldBe listOf(
            "emittedSelf", "storedSelf", "transformedSelf", "directSelf", "explicitInvoke", "extensionInvoke",
            "implicitExtensionInvoke", "letSelf", "withSelf", "runSelf", "alsoSelf", "applySelf", "caughtSelf",
            "unknownInput",
        )
    }

    @Test
    fun `resolves an unbound predicate reference from its supplied receiver`() {
        val cases = linkedMapOf(
            "takeSelf" to "this.takeIf(CLASS::accepts)",
            "dropSelf" to "this.takeUnless(CLASS::accepts)",
            "takeOther" to "CLASS().takeIf(CLASS::accepts)",
            "dropOther" to "CLASS().takeUnless(CLASS::accepts)",
        )
        val setup = "class Registry<T, H>(var handler: T? = null, var hook: H? = null)"
        val fixtures = cases.entries.joinToString("\n") { (callback, expression) ->
            val type = "Hook" + callback.replaceFirstChar { it.uppercase() }
            val body = expression.replace("CLASS", type)
            """
            open class $type {
                protected open fun accepts(): Boolean = true
                fun enter() { $body }
            }
            fun example$callback() = Registry<(MutableList<Int>) -> Unit, $type>().apply {
                hook = object : $type() {
                    override fun accepts(): Boolean {
                        handler = { $callback: MutableList<Int> -> $callback.clear() }
                        return true
                    }
                }
            }
            """.trimIndent()
        }
        names("$setup\n$fixtures") shouldBe listOf("takeSelf", "dropSelf")
    }

    @Test
    fun `keeps an unbound zip receiver distinct from its value arguments`() {
        val foreign = List(70) { "CLASS()" }.joinToString()
        val numbers = List(71) { "1" }.joinToString()
        val aliases = List(70) { "this" }.joinToString()
        val cases = linkedMapOf(
            "zipSelf" to ("Int" to "sequenceOf(this).zip(sequenceOf(1), CLASS::step)"),
            "zipForeign" to ("Int" to "sequenceOf(CLASS()).zip(sequenceOf(1), CLASS::step)"),
            "zipWrongReceiver" to ("CLASS" to "sequenceOf(CLASS()).zip(sequenceOf(this), CLASS::step)"),
            "zipWidenedSelf" to ("Int" to "sequenceOf($foreign, this).zip(sequenceOf($numbers), CLASS::step)"),
            "zipWidenedForeign" to ("CLASS" to "sequenceOf($foreign).zip(sequenceOf($aliases), CLASS::step)"),
            "zipUnknown" to ("Int" to "(sequenceOf(CLASS()) + input).zip(sequenceOf(1, 2), CLASS::step)"),
            "zipLambda" to ("Int" to "sequenceOf(this).zip(sequenceOf(1)) { self, item -> self.step(item) }"),
        )
        val setup = "class Registry<T, H>(var handler: T? = null, var hook: H? = null)"
        val fixtures = cases.entries.joinToString("\n") { (callback, case) ->
            val type = "Hook" + callback.replaceFirstChar { it.uppercase() }
            val (parameter, expression) = case
            val itemType = parameter.replace("CLASS", type)
            val body = expression.replace("CLASS", type)
            """
            open class $type {
                protected open fun step(item: $itemType): Int = 0
                fun enter(input: Sequence<$type>) { $body.toList() }
            }
            fun example$callback() = Registry<(MutableList<Int>) -> Unit, $type>().apply {
                hook = object : $type() {
                    override fun step(item: $itemType): Int {
                        handler = { $callback: MutableList<Int> -> $callback.clear() }
                        return 0
                    }
                }
            }
            """.trimIndent()
        }
        val forwarded = """
            open class ZipForwarder {
                protected open fun perform() {}
                private fun forward(item: ZipForwarder) { item.perform() }
                fun enter() { sequenceOf(this).zip(sequenceOf(this), ZipForwarder::forward).toList() }
            }
            fun exampleForwarded() = Registry<(MutableList<Int>) -> Unit, ZipForwarder>().apply {
                hook = object : ZipForwarder() {
                    override fun perform() { handler = { zipForwarded: MutableList<Int> -> zipForwarded.clear() } }
                }
            }
        """.trimIndent()
        names("$setup\n$fixtures\n$forwarded") shouldBe listOf(
            "zipSelf", "zipWidenedSelf", "zipUnknown", "zipLambda", "zipForwarded",
        )
    }

    @Test
    fun `checks an unbound fold receiver as its accumulator, not its element`() {
        val cases = linkedMapOf(
            "foldSelf" to "sequenceOf(1).fold(this, CLASS::step)",
            "foldEmpty" to "emptySequence<Int>().fold(this, CLASS::step)",
            "runningSelf" to "sequenceOf(1).runningFold(this, CLASS::step).toList()",
            "foldListSelf" to "listOf(1).fold(this, CLASS::step)",
            "foldForeign" to "sequenceOf(1).fold(CLASS(), CLASS::step)",
            "foldListForeign" to "listOf(1).fold(CLASS(), CLASS::step)",
            "runningForeign" to "sequenceOf(1).runningFold(CLASS(), CLASS::step).toList()",
            "scanForeign" to "sequenceOf(1).scan(CLASS(), CLASS::step).toList()",
            "runningSeedOnly" to "sequenceOf(1).runningFold(this, CLASS::step).take(1).toList()",
            "runningZipSeedOnly" to "sequenceOf(1).zip(sequenceOf(1).runningFold(this, CLASS::step)).toList()",
            "runningZipSelf" to "sequenceOf(1).runningFold(this, CLASS::step).zip(sequenceOf(1, 2)).toList()",
            "foldLater" to "sequenceOf(1, 2).fold(CLASS(this), CLASS::step)",
            "lambdaSelf" to "sequenceOf(1).fold(this) { acc, item -> acc.step(item) }",
            "lambdaForeign" to "sequenceOf(1).fold(CLASS()) { acc, item -> acc.step(item) }",
            "lambdaLater" to "sequenceOf(1, 2).fold(CLASS(this)) { acc, item -> acc.step(item) }",
            "lambdaListLater" to "listOf(1, 2).fold(CLASS(this)) { acc, item -> acc.step(item) }",
            "lambdaRunningLater" to
                "sequenceOf(1, 2).runningFold(CLASS(this)) { acc, item -> acc.step(item) }.toList()",
            "identityForeign" to "sequenceOf(1, 2).fold(CLASS()) { acc, item -> acc.step(item); acc }",
            "freshForeign" to "listOf(1, 2).fold(CLASS()) { acc, item -> acc.step(item); CLASS() }",
            "freshIndexed" to "sequenceOf(1, 2).foldIndexed(CLASS()) { _, acc, item -> acc.step(item); CLASS() }",
            "identityRunningZip" to "sequenceOf(1, 2).runningFold(CLASS()) { acc, item -> acc.step(item); acc }" +
                ".zip(sequenceOf(1, 2, 3)).toList()",
            "firstOnly" to "sequenceOf(1).fold(CLASS()) { acc, item -> acc.step(item); this }",
            "returnsSelf" to "sequenceOf(1, 2).fold(CLASS()) { acc, item -> acc.step(item); this }",
        )
        val setup = "class Registry<T, H>(var handler: T? = null, var hook: H? = null)"
        val fixtures = cases.entries.joinToString("\n") { (callback, expression) ->
            val type = "Hook" + callback.replaceFirstChar { it.uppercase() }
            val body = expression.replace("CLASS", type)
            """
            open class $type(private val next: $type? = null) {
                protected open fun step(item: Int): $type = next ?: this
                fun enter() { $body }
            }
            fun example$callback() = Registry<(MutableList<Int>) -> Unit, $type>().apply {
                hook = object : $type() {
                    override fun step(item: Int): $type {
                        handler = { $callback: MutableList<Int> -> $callback.clear() }
                        return this
                    }
                }
            }
            """.trimIndent()
        }
        names("$setup\n$fixtures") shouldBe listOf(
            "foldSelf", "runningSelf", "foldListSelf", "runningZipSelf", "foldLater",
            "lambdaSelf", "lambdaLater", "lambdaListLater", "lambdaRunningLater", "returnsSelf",
        )
    }

    @Test
    fun `tracks adapted reference defaults and replaces recursive default aliases`() {
        val cases = linkedMapOf(
            "eager" to "run(this::eager)",
            "unboundEager" to "this.run(CLASS::eager)",
            "invoked" to "run(this::invoked)",
            "ignored" to "run(this::ignored)",
            "supplied" to "val ref = this::eager; ref(Unit)",
            "defaultAlias" to "this.let(this::through)",
            "distinctDefault" to "CLASS().let(this::through)",
            "foreignBoundDefault" to "this.let(CLASS()::through)",
            "distinctUnbound" to "CLASS().run(CLASS::eager)",
            "localDefault" to "fun local(done: Unit = perform()) {}; run(::local)",
            "recursiveAlias" to "recurse(this, Unit, first = true)",
            "recursiveDistinct" to "recurse(this, Unit, first = true)",
        )
        val setup = "class Registry<T, H>(var handler: T? = null, var hook: H? = null)"
        val fixtures = cases.entries.joinToString("\n") { (callback, expression) ->
            val type = "Hook" + callback.replaceFirstChar { it.uppercase() }
            val retained = if (callback == "recursiveAlias") "this" else "$type()"
            """
            open class $type {
                protected open fun perform() {}
                private fun eager(before: Unit = perform()) {}
                private fun invoked(block: () -> Unit = { perform() }) { block() }
                private fun ignored(block: () -> Unit = { perform() }) {}
                private fun through(other: $type, before: Unit = other.perform()) {}
                private fun recurse(other: $type, before: Unit = other.perform(), first: Boolean) {
                    if (first) recurse($retained, first = false)
                }
                fun enter() { ${expression.replace("CLASS", type)} }
            }
            fun example$callback() = Registry<(MutableList<Int>) -> Unit, $type>().apply {
                hook = object : $type() {
                    override fun perform() { handler = { $callback: MutableList<Int> -> $callback.clear() } }
                }
            }
            """.trimIndent()
        }
        names("$setup\n$fixtures") shouldBe listOf(
            "eager", "unboundEager", "invoked", "defaultAlias", "foreignBoundDefault", "localDefault", "recursiveAlias",
        )
    }

    @Test
    fun `widens inner class receivers without replacing the enclosing capture`() {
        val cases = listOf("local" to "this", "foreign" to "Hookforeign()")
        val setup = "class Registry<T, H>(var handler: T? = null, var hook: H? = null)"
        val fixtures = cases.joinToString("\n") { (callback, receiver) ->
            val type = "Hook$callback"
            val branches = (1..20).joinToString("\n") { level ->
                val previous = "callback" + (level - 1)
                "private val callback$level: () -> Unit = " +
                    "if (flag) left?.$previous ?: $previous else right?.$previous ?: $previous"
            }
            """
                open class $type {
                    protected open fun perform() {}
                    inner class Branch {
                        private val flag = kotlin.random.Random.nextBoolean()
                        private val left: Branch? = null
                        private val right: Branch? = null
                        private val callback0: () -> Unit = { this@$type.perform() }
                        $branches
                        val top = callback20
                    }
                    private val action: () -> Unit = { Branch().top() }
                    fun enter() { $receiver.action() }
                }
                fun example$callback() = Registry<(MutableList<Int>) -> Unit, $type>().apply {
                    hook = object : $type() {
                        override fun perform() { handler = { $callback: MutableList<Int> -> $callback.clear() } }
                    }
                }
            """.trimIndent()
        }
        names("$setup\n$fixtures") shouldBe listOf("local")
    }

    @Test
    fun `retains the collection property receiver across element and alias lookups`() {
        val code = """
            open class Foreign {
                private val handlers = listOf<(Unit) -> Unit>({ perform() })
                protected open fun perform() {}
                fun enter() { Foreign().handlers.forEach { it(Unit) } }
            }
            open class LocalAliasForeign {
                private val handlers = listOf<(Unit) -> Unit>({ perform() })
                protected open fun perform() {}
                fun enter() { val cbs = LocalAliasForeign().handlers; cbs.forEach { it(Unit) } }
            }
            abstract class Base {
                protected val handlers = listOf<(Unit) -> Unit>({ perform() })
                protected abstract fun perform()
            }
            abstract class Derived : Base() {
                fun enter() { handlers.forEach { it(Unit) } }
            }
            class Registry<T, H>(var handler: T? = null, var hook: H? = null)
            fun foreign() = Registry<(MutableList<Int>) -> Unit, Foreign>().apply {
                hook = object : Foreign() {
                    override fun perform() { handler = { foreign: MutableList<Int> -> foreign.clear() } }
                }
            }
            fun aliasForeign() = Registry<(MutableList<Int>) -> Unit, LocalAliasForeign>().apply {
                hook = object : LocalAliasForeign() {
                    override fun perform() { handler = { aliasForeign: MutableList<Int> -> aliasForeign.clear() } }
                }
            }
            fun inherited() = Registry<(MutableList<Int>) -> Unit, Derived>().apply {
                hook = object : Derived() {
                    override fun perform() { handler = { inherited: MutableList<Int> -> inherited.clear() } }
                }
            }
        """.trimIndent()
        names(code) shouldBe listOf("inherited")
    }

    private fun names(code: String): List<String?> =
        AvoidMutableCollections(TestConfig("allowPrivateAndLocal" to "true")).compileAndLintWithContext(env, code)
            .mapNotNull { (it.entity.ktElement?.parent as? KtParameter)?.name }
}
