package me.haroldmartin.detektrules

import io.gitlab.arturbosch.detekt.rules.KotlinCoreEnvironmentTest
import io.gitlab.arturbosch.detekt.test.TestConfig
import io.gitlab.arturbosch.detekt.test.compileAndLintWithContext
import io.kotest.matchers.shouldBe
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreEnvironment
import org.jetbrains.kotlin.psi.KtParameter
import org.junit.jupiter.api.Test

@KotlinCoreEnvironmentTest
internal class CallbackRetentionRegressionTest(private val env: KotlinCoreEnvironment) {
    @Test
    fun `consumes real sequence inputs and installs callbacks in iteration order`() {
        val code = """
        class Registry<T>(var handler: T? = null, var actions: List<() -> Unit> = emptyList())
        class Holder(val values: Sequence<Int>)
        fun ignore(values: Sequence<Int>) = Unit
        fun ignored() = Registry<(MutableList<Int>) -> Unit>().apply {
            ignore(sequenceOf(1).onEach { handler = { ignored: MutableList<Int> -> ignored.clear() } })
            val holder = Holder(sequenceOf(1).onEach { handler = { lazy: MutableList<Int> -> lazy.clear() } })
        }
        fun difference() = Registry<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { staleMinus: MutableList<Int> -> staleMinus.clear() }
            val left = sequenceOf(1).onEach { handler = cb }.asIterable()
            val right = sequenceOf(2).onEach { cb = { realMinus: MutableList<Int> -> realMinus.clear() } }
            val difference = left - right
        }
        fun mapped() = Registry<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { staleMap: MutableList<Int> -> staleMap.clear() }
            val next: (MutableList<Int>) -> Unit = { realMap: MutableList<Int> -> realMap.clear() }
            sequenceOf(1, 2).map {
                if (it == 2) handler = cb
                it
            }.mapTo(mutableListOf<Int>()) {
                if (it == 1) cb = next
                it
            }
        }
        fun materialized() = Registry<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { early: MutableList<Int> -> early.clear() }
            actions = listOf<() -> Unit>() + sequenceOf(1).map {
                handler = cb
                val noop: () -> Unit = {}
                noop
            }
            cb = { tooLate: MutableList<Int> -> tooLate.clear() }
        }
        fun element() = Registry<(MutableList<Int>) -> Unit>().apply {
            val discarded: () -> Unit = { handler = { discarded: MutableList<Int> -> discarded.clear() } }
            val direct: () -> Unit = { handler = { direct: MutableList<Int> -> direct.clear() } }
            sequenceOf(discarded).map { direct }.forEach { it() }
            val snapshot: () -> Unit = { handler = { snapshot: MutableList<Int> -> snapshot.clear() } }
            val materialized = sequenceOf(discarded).map { snapshot }.toList()
            materialized.forEach { it() }
            listOf<Any>(listOf(discarded), direct).forEach { (it as? Function0<*>)?.invoke() }
        }
        """
        names(code) shouldBe listOf("realMinus", "realMap", "early", "direct", "snapshot")
    }

    @Test
    fun `reads only collection elements that reach consumption`() {
        val code = """
        class Registry<T>(var handler: T? = null)
        fun reads() = Registry<(MutableList<Int>) -> Unit>().apply {
            val queue = mutableListOf<() -> Unit>()
            queue.forEach { it() }
            val alias = queue
            alias.add { handler = { live: MutableList<Int> -> live.clear() } }
            queue.forEach { it() }
            alias.clear()
            queue.forEach { it() }
            val pending = mutableListOf<() -> Unit>()
            fun dormant() { pending.add { handler = { dormant: MutableList<Int> -> dormant.clear() } } }
            pending.forEach { it() }
            pending.add { handler = { late: MutableList<Int> -> late.clear() } }
            var replaced = mutableListOf<() -> Unit>()
            replaced.add { handler = { oldInstance: MutableList<Int> -> oldInstance.clear() } }
            replaced = mutableListOf()
            replaced.forEach { it() }
            val batch = mutableListOf<() -> Unit>()
            batch.addAll(listOf({ handler = { bulk: MutableList<Int> -> bulk.clear() } }))
            batch.forEach { it() }
        }
        fun cardinality() = Registry<(MutableList<Int>) -> Unit>().apply {
            val source = mutableListOf<Int>()
            val view = source.asSequence()
            view.forEach { handler = { empty: MutableList<Int> -> empty.clear() } }
            source.add(1)
            view.forEach { handler = { populated: MutableList<Int> -> populated.clear() } }
        }
        """
        names(code) shouldBe listOf("live", "bulk", "populated")
    }

    @Test
    fun `uses exposed object methods delegate values and supplier results`() {
        val code = """
        import kotlin.reflect.KProperty
        interface Ready { fun run() }
        class Registry<T>(var handler: T? = null, var ready: Ready? = null) {
            val queued = mutableMapOf<String, () -> Unit>()
        }
        class Fresh<T> {
            operator fun getValue(owner: Any?, property: KProperty<*>): Registry<T> = Registry()
        }
        class FreshHolder<T> { val registry by Fresh<T>() }
        class LazyHolder<T> { val registry by lazy { Registry<T>() } }
        fun stored() = LazyHolder<(MutableList<Int>) -> Unit>().apply {
            registry.handler = { backed: MutableList<Int> -> backed.clear() }
        }
        fun fresh() = FreshHolder<(MutableList<Int>) -> Unit>().apply {
            registry.handler = { throwaway: MutableList<Int> -> throwaway.clear() }
        }
        fun objectMethods() = Registry<(MutableList<Int>) -> Unit>().apply {
            val visible: (MutableList<Int>) -> Unit = { visible: MutableList<Int> -> visible.clear() }
            val hidden: (MutableList<Int>) -> Unit = { hidden: MutableList<Int> -> hidden.clear() }
            ready = object : Ready {
                override fun run() = helper()
                private fun helper() { handler = visible }
                private fun unused() { handler = hidden }
            }
        }
        fun supplier() = Registry<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { current: MutableList<Int> -> current.clear() }
            queued.getOrPut("key") {
                handler = cb
                val next: () -> Unit = { handler = { retained: MutableList<Int> -> retained.clear() } }
                next
            }
            cb = { future: MutableList<Int> -> future.clear() }
        }
        """
        names(code) shouldBe listOf("backed", "visible", "current", "retained")
    }

    @Test
    fun `joins earlier callback writes only when the registration can run`() {
        val code = """
        class Registry<T>(
            var handler: T? = null,
            var reader: (() -> Unit)? = null,
            var writer: (() -> Unit)? = null,
        )
        fun contextual(flag: Boolean) = Registry<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { first: MutableList<Int> -> first.clear() }
            var action: () -> Unit = {}
            fun dispatch() { action() }
            if (flag) {
                action = { writer = { cb = { exclusive: MutableList<Int> -> exclusive.clear() } } }
                dispatch()
            } else {
                action = {}
                dispatch()
                reader = { handler = cb }
            }
        }
        fun cleared() = Registry<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { atClear: MutableList<Int> -> atClear.clear() }
            writer = { cb = { cleared: MutableList<Int> -> cleared.clear() } }
            writer = null
            reader = { handler = cb }
        }
        fun clearedAfter() = Registry<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { atReader: MutableList<Int> -> atReader.clear() }
            writer = { cb = { beforePublication: MutableList<Int> -> beforePublication.clear() } }
            reader = { handler = cb }
            writer = null
        }
        fun overwritten() = Registry<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { atOverwrite: MutableList<Int> -> atOverwrite.clear() }
            writer = { cb = { overwritten: MutableList<Int> -> overwritten.clear() } }
            writer = { handler = cb }
        }
        fun survives() = Registry<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { initial: MutableList<Int> -> initial.clear() }
            writer = { cb = { escaped: MutableList<Int> -> escaped.clear() } }
            reader = { handler = cb }
        }
        """
        names(code) shouldBe listOf("first", "atClear", "atReader", "atOverwrite", "initial", "escaped")
    }

    @Test
    fun `retains a live writer across many reader registrations`() {
        val code = buildString {
            appendLine("class Registry<T>(var handler: T? = null, var writer: (() -> Unit)? = null) {")
            appendLine("    val readers = arrayOfNulls<() -> Unit>(128)")
            appendLine("}")
            appendLine("fun many() = Registry<(MutableList<Int>) -> Unit>().apply {")
            appendLine("    var cb: (MutableList<Int>) -> Unit = { initial: MutableList<Int> -> initial.clear() }")
            appendLine("    writer = { cb = { later: MutableList<Int> -> later.clear() } }")
            repeat(128) { index -> appendLine("    readers[$index] = { handler = cb }") }
            appendLine("}")
        }
        names(code) shouldBe listOf("initial", "later")
    }

    @Test
    fun `accounts for a getter that invokes a stored function to clear a callback`() {
        val code = """
            class Registry<T>(var handler: T? = null, var writer: (() -> Unit)? = null) {
                val resetter = { writer = null; escaped = this }
                val published: Unit get() = resetter()
            }
            var escaped: Registry<*>? = null
            fun cleared() = Registry<(MutableList<Int>) -> Unit>().apply {
                var current: (MutableList<Int>) -> Unit = {}
                writer = { current = { cleared: MutableList<Int> -> cleared.clear() } }
                published
                writer?.invoke()
                handler = current
            }
            fun retained() = Registry<(MutableList<Int>) -> Unit>().apply {
                var current: (MutableList<Int>) -> Unit = {}
                writer = { current = { retained: MutableList<Int> -> retained.clear() } }
                writer?.invoke()
                handler = current
            }
        """.trimIndent()
        names(code) shouldBe listOf("retained")
    }

    @Test
    fun `accounts for a stored function that clears a callback without publishing its receiver`() {
        val code = """
            class Registry<T>(var handler: T? = null, var writer: (() -> Unit)? = null) {
                val resetter = { writer = null }
                val published: Unit get() = resetter()
            }
            fun viaGetter() = Registry<(MutableList<Int>) -> Unit>().apply {
                var current: (MutableList<Int>) -> Unit = {}
                writer = { current = { viaGetter: MutableList<Int> -> viaGetter.clear() } }
                published
                writer?.invoke()
                handler = current
            }
            fun direct() = Registry<(MutableList<Int>) -> Unit>().apply {
                var current: (MutableList<Int>) -> Unit = {}
                writer = { current = { direct: MutableList<Int> -> direct.clear() } }
                resetter()
                writer?.invoke()
                handler = current
            }
            fun retained() = Registry<(MutableList<Int>) -> Unit>().apply {
                var current: (MutableList<Int>) -> Unit = {}
                writer = { current = { retained: MutableList<Int> -> retained.clear() } }
                writer?.invoke()
                handler = current
            }
        """.trimIndent()
        names(code) shouldBe listOf("retained")
    }

    @Test
    fun `preserves live callbacks through reflection metadata and dormant closures`() {
        val cases = linkedMapOf(
            "propertyName" to "println((::writer).name)",
            "setterName" to "val ref = ::writer; val setter = ref.setter; println(setter.name)",
            "unusedGetter" to "val ref = ::leaky; val unused = ref.getter",
            "unusedSetter" to "val ref = ::writer; val unused = ref.setter",
            "dormant" to "noop()",
            "dormantInConditional" to "noopConditional()",
            "dormantInFactory" to "noopFromFactory()",
            "aliasedDormant" to "noopWithAlias()",
            "invokedNested" to "runResetter()",
            "retained" to "Unit",
        )
        names(writerCases(cases)) shouldBe listOf(
            "propertyName", "setterName", "unusedGetter", "unusedSetter", "dormant", "dormantInConditional",
            "dormantInFactory", "aliasedDormant", "retained",
        )
    }

    @Test
    fun `accounts for invoking a callback returned by a reflective read`() {
        val cases = linkedMapOf(
            "directGet" to "val ref = ::reset; ref.get()()",
            "boundInvoke" to "(::reset)()()",
            "handleCall" to "val ref = ::reset; val get = ref.getter; get.call()()",
            "directCall" to "val ref = ::mutableReset; ref.call()()",
            "directCallBy" to "val ref = ::mutableReset; ref.callBy(emptyMap())()",
            "getterReturn" to "val callback = (::resetFromGetter).get(); callback()",
            "unusedResult" to "val callback = (::reset).get()",
            "harmlessResult" to "val callback = (::harmless).get(); callback()",
            "retained" to "Unit",
        )
        names(writerCases(cases)) shouldBe listOf("unusedResult", "harmlessResult", "retained")
    }

    @Test
    fun `accounts for implicit operators and local callback factories that clear the writer`() {
        val cases = linkedMapOf(
            "loop" to "for (item in LoopBox()) println(item)",
            "component" to "val (item) = ComponentBox(); println(item)",
            "delegate" to "val item by DelegateBox(); println(item)",
            "identityFactory" to "val callback = identity { writer = null }; callback()",
            "supplierFactory" to "val callback = make { { writer = null } }; callback()",
            "harmlessFactory" to "val callback = make { { println(1) } }; callback()",
            "retained" to "Unit",
        )
        names(writerCases(cases)) shouldBe listOf("harmlessFactory", "retained")
    }

    @Test
    fun `models a local callback's writes only where the flow schedules it`() {
        val local = "val actions = listOf({ writer = null }); val callback ="
        val map = "val map = mutableMapOf<Int, () -> Unit>(); val callback = map.getOrPut(1)"
        val cases = linkedMapOf(
            "clearingFirst" to "$local actions.first(); callback()",
            "clearingFirstMatching" to "$local actions.first { true }; callback()",
            "clearingElement" to "$local actions[0]; callback()",
            "clearingFound" to "$local actions.find { true }!!; callback()",
            "harmlessFirstMatching" to "val callback = listOf({ println(1) }).first { true }; callback()",
            "clearingRun" to "val callback = run { { writer = null } }; callback()",
            "clearingPick" to "val callback = pick { { writer = null } }; callback()",
            "clearingGetOrPut" to "$map { { writer = null } }; callback()",
            "otherSlotGetOrPut" to "$map { { handler = null } }; callback()",
            "otherSlotLocal" to "val callback = { handler = null }; callback()",
            "otherSlotInvoke" to "val callback = { handler = null }; callback.invoke()",
            "otherSlotSafeInvoke" to "val callback: (() -> Unit)? = { handler = null }; callback?.invoke()",
            "clearingLocal" to "val callback = { writer = null }; callback()",
            "retained" to "Unit",
        )
        names(writerCases(cases)) shouldBe listOf(
            "harmlessFirstMatching", "otherSlotGetOrPut", "otherSlotLocal", "otherSlotInvoke", "otherSlotSafeInvoke",
            "retained",
        )
    }

    @Test
    fun `accounts for factory results behind conditionals, casts, and non-function types`() {
        val cases = linkedMapOf(
            "wrappedFactory" to "val callback = if (flag) identity { writer = null } else identity { writer = null }; callback()",
            "harmlessWrapped" to "val callback = if (flag) identity { println(1) } else identity { println(2) }; callback()",
            "notNullFactory" to "val callback = identity<(() -> Unit)?> { writer = null }!!; callback()",
            "anyFactory" to "val callback = identity<Any>({ writer = null }); (callback as () -> Unit)()",
            "funInterfaceFactory" to "val action = identity(Action { writer = null }); action.perform()",
            "harmlessFunInterface" to "val action = identity(Action { println(1) }); action.perform()",
            "retained" to "Unit",
        )
        names(writerCases(cases)) shouldBe listOf("harmlessWrapped", "harmlessFunInterface", "retained")
    }

    @Test
    fun `follows reflective collection reads, extension getters, and getters with a failing branch`() {
        val cases = linkedMapOf(
            "reflectedList" to "(::clearingList).get().forEach { it() }",
            "selectorClear" to "println(reset.fire)",
            "selectorHarmless" to "println(harmless.fire)",
            "nothingBranch" to "(::harmlessOrFail).get()()",
            "clearingNothingBranch" to "(::clearingOrFail).get()()",
            "retained" to "Unit",
        )
        names(writerCases(cases)) shouldBe listOf("selectorHarmless", "nothingBranch", "retained")
    }

    @Test
    fun `follows selected callbacks through direct and wrapped invocation`() {
        val clearing = "val actions = listOf({ writer = null })"
        val two = "val actions = listOf({ println(1) }, { writer = null })"
        val cases = linkedMapOf(
            "directFirst" to "$clearing; actions.first()()",
            "directIndex" to "$clearing; actions[0]()",
            "asserted" to "$clearing; val callback: (() -> Unit)? = actions.first(); callback!!()",
            "cast" to "$clearing; val callback: Any = actions.first(); (callback as () -> Unit)()",
            "mixedPaths" to "$clearing; val callback = if (flag) actions.first() else ({ writer = null }); callback()",
            "onlyFirst" to "$two; val callback = actions.first(); callback()",
            "onlyIndex" to "$two; val callback = actions[0]; callback()",
            "onlyMatchingFirst" to "$two; val callback = actions.find { true }!!; callback()",
            "lastClears" to "$two; actions.last()()",
            "emptySafeCall" to "emptyList<() -> Unit>().firstOrNull()?.invoke()",
            "maybeNullSafeCall" to "val actions = if (flag) listOf({ writer = null }) else emptyList(); actions.firstOrNull()?.invoke()",
        )
        names(writerCases(cases)) shouldBe listOf(
            "onlyFirst", "onlyIndex", "onlyMatchingFirst", "emptySafeCall", "maybeNullSafeCall",
        )
    }

    @Test
    fun `scans selected callbacks the flow cannot resolve as unmodeled`() {
        val clearing = "val actions = listOf({ writer = null })"
        val two = "val actions = listOf({ println(1) }, { writer = null })"
        val cases = linkedMapOf(
            "single" to "$clearing; val callback = actions.single(); callback()",
            "random" to "$clearing; val callback = actions.random(); callback()",
            "mapAsserted" to "val map = mapOf(1 to { writer = null }); val callback = map[1]!!; callback()",
            "sequenceFirst" to "$clearing; val callback = actions.asSequence().first(); callback()",
            "harmlessSingle" to "val actions = listOf({ println(1) }); val callback = actions.single(); callback()",
            "onlyFirst" to "$two; val callback = actions.first(); callback()",
            "restored" to """
                val restore = writer
                val callback = run { writer = null; listOf({ println(1) }).single() }
                writer = restore
                callback()
            """.trimIndent(),
            "onlyKey" to """
                val actions = mapOf(1 to { println(1) }, 2 to { writer = null })
                val alias = actions
                val callback = alias[1]!!
                callback()
            """.trimIndent(),
            "lastKeyWins" to "val callback = mapOf(1 to { writer = null }, 1 to { println(1) })[1]!!; callback()",
        )
        names(writerCases(cases)) shouldBe listOf("harmlessSingle", "onlyFirst", "restored", "onlyKey", "lastKeyWins")
    }

    @Test
    fun `keeps modeled writes precise when a callback target is unknown`() {
        val code = """
            class Registry<T>(var handler: T? = null, var writer: (() -> Unit)? = null)
            val flag = false
            fun mixed(opaque: () -> Unit) = Registry<(MutableList<Int>) -> Unit>().apply {
                var current: (MutableList<Int>) -> Unit = {}
                writer = { current = { mixed: MutableList<Int> -> mixed.clear() } }
                val callback: () -> Unit = if (flag) {
                    { if (false) writer = null }
                } else opaque
                callback()
                writer?.invoke()
                handler = current
            }
        """.trimIndent()
        names(code) shouldBe listOf("mixed")
    }

    @Test
    fun `matches inline suppliers aliases and captured callbacks to their uses`() {
        val map = "val map = mutableMapOf<Int, () -> Unit>()"
        val cases = linkedMapOf(
            "inlineSupplier" to "val callback = kotlin.run<() -> Unit> { { handler = null } } as () -> Unit; callback()",
            "aliasedSupplier" to "val clear = { handler = null }; val callback = if (flag) run { clear } else run { clear }; callback()",
            "conditionalSupplier" to "$map; val callback = map.getOrPut(1) { if (flag) ({ handler = null }) else ({ handler = null }) }; callback()",
            "aliasedResult" to "$map; val first = map.getOrPut(1) { { handler = null } }; val callback = first; callback()",
            "scopeArgument" to "$map; val callback = map.getOrPut(1) { { handler = null } }; run(callback)",
            "anyMap" to "val map = mutableMapOf<Int, Any>(); val callback = map.getOrPut(1) { { handler = null } } as () -> Unit; callback()",
            "castCaller" to "val callback = run<Any> { { handler = null } }; (callback as () -> Unit)()",
            "adapterClears" to "val action = adapt { writer = null }; action.let { it(1) }",
            "harmlessAdapter" to "val action = adapt { println(1) }; action.let { it(1) }",
            "aliasAdapter" to "val action = adaptAlias { writer = null }; action(1)",
            "localFunctionAdapter" to "val action = adaptLocal { writer = null }; action(1)",
            "harmlessAliasAdapter" to "val action = adaptAlias { println(1) }; action(1)",
            "unusedFactoryArgument" to "val action = ignoreCallback { writer = null }; action(1)",
            "observedFactoryArgument" to "val action = observeCallback { writer = null }; action(1)",
            "inlineCopies" to """
                try {
                    if (flag) return@apply
                } finally {
                    val callback = kotlin.run<() -> Unit> { { handler = null } } as () -> Unit
                    callback()
                }
            """.trimIndent(),
        )
        names(writerCases(cases)) shouldBe listOf(
            "inlineSupplier", "aliasedSupplier", "conditionalSupplier", "aliasedResult", "scopeArgument",
            "anyMap", "castCaller", "harmlessAdapter", "harmlessAliasAdapter", "unusedFactoryArgument",
            "observedFactoryArgument", "inlineCopies",
        )
    }

    @Test
    fun `distinguishes passive reads from accessor execution`() {
        val cases = linkedMapOf(
            "size" to "println((::clearingList).get().size)",
            "isEmpty" to "println((::clearingList).get().isEmpty())",
            "strings" to "println((::labels).get())",
            "readCallbacks" to "(::clearingList).get().forEach { it() }",
            "identity" to "val packed = identity<Any>({ writer = null }); println(packed === marker)",
            "typeTest" to "val packed = identity<Any>({ writer = null }); println(packed is Function0<*>)",
            "getter" to "println(reset.writeOnly)",
            "setter" to "reset.writeOnly = Unit",
            "effectfulSetter" to "reset.callsOnWrite = Unit",
            "delegateGetter" to "println(reset.delegatedFire)",
            "nothingProperty" to "(::harmlessOrStop).get()()",
            "escapingStop" to "(::harmlessOrEscape).get()()",
            "implicitPropertySetter" to "reset.fireOnWrite = Unit",
            "memberSetter" to "val holder = Holder { writer = null }; holder.trigger = Unit",
            "passiveMemberSetter" to "val holder = PassiveHolder { writer = null }; holder.trigger = Unit",
            "scalarSetter" to "val holder = ScalarHolder { writer = null }; holder.trigger = Unit",
            "dispatchOnlySetter" to "SetterScope().apply { reset.trigger = Unit }",
            "aliasSetter" to "reset.aliasOnWrite = Unit",
            "castSetter" to "reset.castOnWrite = Unit",
            "observedAliasSetter" to "reset.observedOnWrite = Unit",
            "dormantAliasSetter" to "reset.dormantOnWrite = Unit",
            "aliasScopeSetter" to "reset.aliasScopeOnWrite = Unit",
            "activeAliasScopeSetter" to "reset.activeAliasScopeOnWrite = Unit",
        )
        names(writerCases(cases)) shouldBe listOf(
            "size", "isEmpty", "strings", "identity", "typeTest", "setter", "nothingProperty", "passiveMemberSetter",
            "scalarSetter", "dispatchOnlySetter", "observedAliasSetter", "dormantAliasSetter", "aliasScopeSetter",
        )
    }

    @Test
    fun `analyzes a setter that assigns itself through a local map`() {
        val lookup = "val callback = local[1]!!; callback()"
        val cases = linkedMapOf(
            "usedHook" to "val local = mapOf(1 to { println(1) }); local.hook = Unit; $lookup",
            "quietHook" to "val local = mapOf(1 to { println(1) }); local.quietHook = Unit; $lookup",
            "clearingQuietHook" to "val local = mapOf(1 to { writer = null }); local.quietHook = Unit; $lookup",
        )
        val setters = """
            var Map<Int, () -> Unit>.hook: Unit
                get() = Unit
                set(value) {
                    val local = mapOf(1 to { println(1) })
                    if (isEmpty()) local.hook = Unit
                    local[1]?.invoke()
                }
            var Map<Int, () -> Unit>.quietHook: Unit
                get() = Unit
                set(value) {
                    val local = mapOf(1 to { println(1) })
                    local.quietHook = Unit
                    local[1]?.invoke()
                }
        """.trimIndent()
        names(writerCases(cases) + "\n" + setters) shouldBe listOf("usedHook", "quietHook")
    }

    @Test
    fun `keeps diagnostics after passive constructor initialization`() {
        val cases = linkedMapOf(
            "DormantWrite" to "val token = repeat(0) { this.writer = null }",
            "ScalarWrite" to "var ids = listOf(1); val token = 1.also { this.ids = listOf(2) }",
            "BoundRead" to "val label = 1; val token = ::label.get()",
            "AliasedScope" to "val label = 1; val token = run { val self = this@AliasedScope; self.run { label } }",
            "ResultWrapper" to "val token = Result.success({ writer = null })",
            "EffectfulReference" to "val label by lazy { escaped = this; 1 }; val token = ::label.get()",
        )
        val fixtures = cases.entries.joinToString("\n") { (name, initializer) ->
            val callback = name.replaceFirstChar(Char::lowercase)
            """
            class $name<T>(var writer: (() -> Unit)? = null, var handler: T? = null) {
                $initializer
            }
            fun probe$name() = $name<(MutableList<Int>) -> Unit>().apply {
                var current: (MutableList<Int>) -> Unit = {}
                writer = { current = { $callback: MutableList<Int> -> $callback.clear() } }
                writer?.invoke()
                handler = current
            }
            """.trimIndent()
        }
        names("var escaped: Any? = null\n$fixtures") shouldBe
            listOf("dormantWrite", "scalarWrite", "boundRead", "aliasedScope", "resultWrapper")
    }

    @Test
    fun `keeps a live writer with many dormant aliases and observes an invoked alias`() {
        val dormant = (0 until 32).joinToString("\n") { "val action$it = { writer = null }; val alias$it = action$it" }
        val members = """
            val dormantAliases = { $dormant; println(1) }
            val usedAlias = { $dormant; alias31() }
        """.trimIndent()
        names(writerCases(mapOf("live" to "dormantAliases()", "cleared" to "usedAlias()"), members)) shouldBe listOf("live")
    }

    private fun writerCases(cases: Map<String, String>, extraMembers: String = ""): String {
        val functions = cases.entries.joinToString("\n") { (name, step) ->
            """
            fun $name() = Registry<(MutableList<Int>) -> Unit>().apply {
                var current: (MutableList<Int>) -> Unit = {}
                writer = { current = { $name: MutableList<Int> -> $name.clear() } }
                $step
                writer?.invoke()
                handler = current
            }
            """.trimIndent()
        }
        return """
            import kotlin.reflect.KProperty

            class LoopBox
            class ComponentBox
            class DelegateBox
            class Registry<T>(var handler: T? = null, var writer: (() -> Unit)? = null) {
                val leaky: Int get() { escaped = this; return 0 }
                val reset = { writer = null }
                val harmless = { println(1) }
                val resetFromGetter: () -> Unit get() { val alias = reset; return alias }
                var mutableReset: () -> Unit = { writer = null }
                    set(value) { escaped = this; writer = null; field = value }
                val noop = { val unused = { writer = null }; println(1) }
                val noopConditional: () -> Unit = if (flag) {
                    val unused = { writer = null }
                    { println(1) }
                } else {
                    { println(2) }
                }
                val noopFromFactory: () -> Unit = make {
                    val unused = { writer = null }
                    { println(1) }
                }
                val noopWithAlias = { val unused = { writer = null }; val alias = unused; println(1) }
                val runResetter = { val clear = { writer = null }; val alias = clear; alias() }
                val clearingList = listOf({ writer = null })
                val labels: List<String> get() = listOf("label")
                val harmlessOrStop: () -> Unit get() = harmlessOrNull ?: stop
                val harmlessOrEscape: () -> Unit get() = harmlessOrNull ?: escapeAndStop
                private val escapeAndStop: Nothing get() { escaped = this; error("stop") }
                $extraMembers
                val harmlessOrNull: (() -> Unit)? = { println(1) }
                val clearingOrNull: (() -> Unit)? = { writer = null }
                val harmlessOrFail: () -> Unit get() = harmlessOrNull ?: error("missing")
                val clearingOrFail: () -> Unit get() = clearingOrNull ?: error("missing")
                operator fun LoopBox.iterator(): Iterator<Int> { writer = null; return emptyList<Int>().iterator() }
                operator fun ComponentBox.component1(): Int { writer = null; return 0 }
                operator fun DelegateBox.getValue(owner: Any?, property: KProperty<*>): Int {
                    writer = null
                    return 0
                }
            }
            var escaped: Registry<*>? = null
            val flag = false
            fun <T> identity(value: T): T = value
            fun <T> make(block: () -> T): T = block()
            fun <T> pick(block: () -> T): T {
                val value = block()
                return value
            }
            fun interface Action { fun perform() }
            val (() -> Unit).fire: Unit get() = this()
            var (() -> Unit).writeOnly: Unit
                get() = this()
                set(value) {}
            var (() -> Unit).callsOnWrite: Unit
                get() = Unit
                set(value) { this() }
            var (() -> Unit).aliasOnWrite: Unit
                get() = Unit
                set(value) { val self = this; self.invoke() }
            var (() -> Unit).castOnWrite: Unit
                get() = Unit
                set(value) { (this as Function0<Unit>).invoke() }
            var (() -> Unit).observedOnWrite: Unit
                get() = Unit
                set(value) { val self = this; println(self === marker) }
            var (() -> Unit).dormantOnWrite: Unit
                get() = Unit
                set(value) { val self = this; val unused = { self.invoke() }; println(1) }
            var (() -> Unit).aliasScopeOnWrite: Unit
                get() = Unit
                set(value) { val self = this; self.run { println(1) } }
            var (() -> Unit).activeAliasScopeOnWrite: Unit
                get() = Unit
                set(value) { val self = this; self.run { this.invoke() } }
            val (() -> Unit).delegatedFire: Unit by object {
                operator fun getValue(receiver: () -> Unit, property: KProperty<*>) = receiver()
            }
            val marker = Any()
            val stop: Nothing get() = error("stop")
            fun adapt(callback: () -> Unit): (Int) -> Unit = { callback() }
            fun adaptAlias(callback: () -> Unit): (Int) -> Unit {
                val alias = callback
                return { alias() }
            }
            fun adaptLocal(callback: () -> Unit): (Int) -> Unit {
                fun invokeCallback() = callback()
                return { invokeCallback() }
            }
            fun ignoreCallback(callback: () -> Unit): (Int) -> Unit {
                val unused = callback
                return { println(it) }
            }
            fun observeCallback(callback: () -> Unit): (Int) -> Unit {
                val same = callback === marker
                return { println(same) }
            }
            var (() -> Unit).fireOnWrite: Unit
                get() = Unit
                set(value) { println(fire) }
            class Holder(val callback: () -> Unit) {
                var trigger: Unit
                    get() = Unit
                    set(value) { callback() }
            }
            class ScalarHolder(val callback: () -> Unit) {
                private val label = 1
                private var written = false
                var trigger: Unit
                    get() = Unit
                    set(value) { println(label); written = true; println((::callback).name) }
            }
            class SetterScope {
                private val label = 1
                var (() -> Unit).trigger: Unit
                    get() = Unit
                    set(value) { println(label) }
            }
            class PassiveHolder(val callback: () -> Unit) {
                var trigger: Unit
                    get() = Unit
                    set(value) {}
            }
            $functions
        """.trimIndent()
    }

    private fun names(code: String): List<String?> =
        AvoidMutableCollections(TestConfig("allowPrivateAndLocal" to "true")).compileAndLintWithContext(env, code)
            .mapNotNull { (it.entity.ktElement?.parent as? KtParameter)?.name }
}
