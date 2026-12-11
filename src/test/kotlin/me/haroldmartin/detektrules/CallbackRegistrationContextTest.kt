package me.haroldmartin.detektrules

import io.github.detekt.test.utils.compileContentForTest
import io.gitlab.arturbosch.detekt.rules.KotlinCoreEnvironmentTest
import io.gitlab.arturbosch.detekt.test.getContextForPaths
import io.kotest.matchers.shouldBe
import org.jetbrains.kotlin.cfg.pseudocode.Pseudocode
import org.jetbrains.kotlin.cfg.pseudocode.PseudocodeUtil
import org.jetbrains.kotlin.cfg.pseudocode.instructions.KtElementInstruction
import org.jetbrains.kotlin.cfg.pseudocode.instructions.eval.WriteValueInstruction
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreEnvironment
import org.jetbrains.kotlin.config.languageVersionSettings
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.resolve.BindingContext
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Test
import java.time.Duration

@KotlinCoreEnvironmentTest
internal class CallbackRegistrationContextTest(private val env: KotlinCoreEnvironment) {
    @Test
    fun `keeps both synchronous and detached entries of the same publisher`() {
        val code = """
            class Registry(var writer: (Int) -> Unit = { initial -> println(initial) })
            var saved: () -> Unit = {}
            var delayed: () -> Unit = {}
            fun mixed(flag: Boolean) = Registry().apply {
                val publish: () -> Unit = { saved = { writer(0) } }
                if (flag) {
                    writer = { direct -> println(direct) }
                    publish()
                } else {
                    writer = { detached -> println(detached) }
                    delayed = publish
                }
            }
            fun synchronousOnly() = Registry().apply {
                val publish: () -> Unit = { saved = { writer(0) } }
                writer = { synchronous -> println(synchronous) }
                publish()
            }
            fun detachedOnly() = Registry().apply {
                val publish: () -> Unit = { saved = { writer(0) } }
                writer = { deferred -> println(deferred) }
                delayed = publish
            }
            fun sequential() = Registry().apply {
                val publish: () -> Unit = { saved = { writer(0) } }
                delayed = publish
                writer = { afterEscape -> println(afterEscape) }
                publish()
            }
        """.trimIndent()
        registrationParameters(code, "writer") shouldBe mapOf(
            "mixed" to setOf("direct", "detached"),
            "synchronousOnly" to setOf("synchronous"),
            "detachedOnly" to setOf("deferred"),
            "sequential" to setOf("initial", "afterEscape"),
        )
    }

    @Test
    fun `follows private saved registrations to the owning exit`() {
        val code = """
            class Registry(var writer: (Int) -> Unit = { initial -> println(initial) }) {
                var reader: () -> Unit = {}
                var backupBefore: () -> Unit = {}
                var backupAfter: () -> Unit = {}
            }
            var saved: () -> Unit = {}
            fun retained(): Registry {
                val install: Registry.() -> Unit = { reader = { writer(0) } }
                return Registry().apply {
                    apply(install)
                    writer = { intermediate -> println(intermediate) }
                    writer = { finalWriter -> println(finalWriter) }
                }
            }
            fun nested(): Registry {
                val install: Registry.() -> Unit = { reader = { writer(0) } }
                val wrap: Registry.() -> Unit = {
                    apply(install)
                    writer = { inside -> println(inside) }
                }
                return Registry().apply {
                    backupBefore = { writer = { earlier -> println(earlier) } }
                    apply(wrap)
                    backupAfter = { writer = { later -> println(later) } }
                    writer = { finalNested -> println(finalNested) }
                }
            }
            fun explicitlyExposed(): Registry {
                val expose: Registry.() -> Unit = {
                    val callback: () -> Unit = { writer(0) }
                    reader = callback
                    saved = callback
                }
                return Registry().apply {
                    apply(expose)
                    writer = { exposedIntermediate -> println(exposedIntermediate) }
                    writer = { exposedFinal -> println(exposedFinal) }
                }
            }
        """.trimIndent()
        registrationParameters(code, "writer") shouldBe mapOf(
            "retained" to setOf("finalWriter"),
            "nested" to setOf("finalNested", "earlier", "later"),
            "explicitlyExposed" to setOf("initial", "exposedIntermediate", "exposedFinal"),
        )
    }

    @Test
    fun `uses the actual fresh receiver for each invocation of a saved read`() {
        val code = """
            class Registry(var writer: (Int) -> Unit = {})
            val useWriter: Registry.() -> Unit = { writer(0) }
            fun configure() {
                Registry().apply {
                    writer = { first -> println(first) }
                    apply(useWriter)
                    writer = {}
                    writer = { second -> println(second) }
                    apply(useWriter)
                }
                Registry().apply {
                    writer = { other -> println(other) }
                    apply(useWriter)
                }
            }
            fun untracked(registry: Registry) = registry.apply { apply(useWriter) }
        """.trimIndent()
        val file = compileContentForTest(code)
        val context = env.getContextForPaths(listOf(file))
        val flow = LocalControlFlow(context, env.configuration.languageVersionSettings)
        val read = file.collectDescendantsOfType<KtCallExpression>().single { it.calleeExpression?.text == "writer" }
            .calleeExpression as? KtNameReferenceExpression
        val calls = file.collectDescendantsOfType<KtCallExpression>().filter { it.text == "apply(useWriter)" }
        val reference = checkNotNull(read)
        calls.take(3).map { flow.registrationRead(reference, it)?.parameters() } shouldBe
            listOf(setOf("first"), setOf("second"), setOf("other"))
        flow.registrationRead(reference, calls.last()) shouldBe null
        val standalone = checkNotNull(flow.registrationRead(reference))
        standalone.parameters() shouldBe setOf("first", "second", "other")
        standalone.hasUnknown shouldBe true
    }

    @Test
    fun `retains an unresolved receiver alternative from the same local graph`() {
        val code = """
            class Registry(var writer: (Int) -> Unit = {})
            fun configure(registry: Registry) {
                val useWriter: Registry.() -> Unit = { writer(0) }
                Registry().apply {
                    writer = { known -> println(known) }
                    apply(useWriter)
                }
                registry.apply(useWriter)
            }
        """.trimIndent()
        val file = compileContentForTest(code)
        val context = env.getContextForPaths(listOf(file))
        val flow = LocalControlFlow(context, env.configuration.languageVersionSettings)
        val read = file.collectDescendantsOfType<KtCallExpression>().single { it.calleeExpression?.text == "writer" }
            .calleeExpression as? KtNameReferenceExpression
        val values = checkNotNull(flow.registrationRead(checkNotNull(read)))
        values.parameters() shouldBe setOf("known")
        values.hasUnknown shouldBe true
    }

    @Test
    fun `keeps a possible external call to a public saved block`() {
        val code = """
            class Registry(var writer: (Int) -> Unit = {})
            val useWriter: Registry.() -> Unit = { writer(0) }
            fun configure() = Registry().apply {
                writer = { known -> println(known) }
                apply(useWriter)
            }
        """.trimIndent()
        val file = compileContentForTest(code)
        val context = env.getContextForPaths(listOf(file))
        val flow = LocalControlFlow(context, env.configuration.languageVersionSettings)
        val calls = file.collectDescendantsOfType<KtCallExpression>()
        val reader = calls.single { it.calleeExpression?.text == "writer" }.calleeExpression as? KtNameReferenceExpression
        val read = checkNotNull(reader)
        val knownCall = calls.single { it.text == "apply(useWriter)" }
        val standalone = checkNotNull(flow.registrationRead(read))
        standalone.parameters() shouldBe setOf("known")
        standalone.hasUnknown shouldBe true
        flow.registrationRead(read, knownCall)?.hasUnknown shouldBe false
    }

    @Test
    fun `bounds aggregate saved calls without discarding an explicitly selected caller`() {
        val count = MAX_REGISTRATION_RECEIVER_CONTEXTS + 8
        val calls = (1..count).joinToString("\n") { value ->
            "writer = { value$value -> println(value$value) }; apply(useWriter)"
        }
        val code = """
            class Registry(var writer: (Int) -> Unit = {})
            private val useWriter: Registry.() -> Unit = { writer(0) }
            fun configure() = Registry().apply {
                $calls
            }
        """.trimIndent()
        val file = compileContentForTest(code)
        val context = env.getContextForPaths(listOf(file))
        val flow = LocalControlFlow(context, env.configuration.languageVersionSettings)
        val sites = file.collectDescendantsOfType<KtCallExpression>()
        val reader = sites.single { it.calleeExpression?.text == "writer" }.calleeExpression as? KtNameReferenceExpression
        val read = checkNotNull(reader)
        val lastCall = sites.last { it.text == "apply(useWriter)" }
        val standalone = checkNotNull(flow.registrationRead(read))
        standalone.parameters().size shouldBe MAX_REGISTRATION_RECEIVER_CONTEXTS
        standalone.hasUnknown shouldBe true
        flow.registrationRead(read, lastCall)?.parameters() shouldBe setOf("value$count")
    }

    @Test
    fun `transfers saved overwrites only to the corresponding slot and preserves copies`() {
        val code = """
            class Registry(var writer: (Int) -> Unit = {}) {
                var action: (Int) -> Unit = { defaultAction -> println(defaultAction) }
                var backup: (Int) -> Unit = {}
                var reader: () -> Unit = {}
            }
            val clearWriter: Registry.() -> Unit = { writer = {} }
            val saveAndClear: Registry.() -> Unit = { backup = writer; writer = {} }
            fun sameReceiver() = Registry().apply {
                writer = { action = { removed -> println(removed) } }
                apply(clearWriter)
                reader = { action(0) }
            }
            fun separateReceiver() = Registry().apply {
                writer = { action = { kept -> println(kept) } }
                Registry().apply { apply(clearWriter) }
                reader = { action(0) }
            }
            fun keepsCopy() = Registry().apply {
                writer = { action = { copied -> println(copied) } }
                apply(saveAndClear)
                reader = { action(0) }
            }
        """.trimIndent()
        registrationParameters(code, "action") shouldBe mapOf(
            "sameReceiver" to setOf("defaultAction"),
            "separateReceiver" to setOf("defaultAction", "kept"),
            "keepsCopy" to setOf("defaultAction", "copied"),
        )
        publishedWriters(code) shouldBe mapOf("sameReceiver" to false, "separateReceiver" to true, "keepsCopy" to true)
    }

    @Test
    fun `checks publication of a writer assigned in a saved block on its receiver`() {
        val code = """
            class Registry(var writer: (Int) -> Unit = {}) {
                var action: (Int) -> Unit = {}
            }
            fun killed() = Registry().apply {
                val change: Registry.() -> Unit = {
                    writer = { action = { removed -> println(removed) } }
                    writer = {}
                }
                apply(change)
            }
            fun kept() = Registry().apply {
                val change: Registry.() -> Unit = {
                    writer = { action = { alive -> println(alive) } }
                }
                apply(change)
            }
        """.trimIndent()
        publishedWriters(code) shouldBe mapOf("killed" to false, "kept" to true)
    }

    @Test
    fun `keeps only writers sharing the retained reader publication path`() {
        val code = """
            class Registry(var writer: (Int) -> Unit = { defaultWriter -> println(defaultWriter) }) {
                var reader: () -> Unit = {}
                var backupBefore: () -> Unit = {}
                var backupAfter: () -> Unit = {}
            }
            fun separate(flag: Boolean) = Registry().apply {
                if (flag) reader = { writer(0) }
                else backupAfter = { writer = { opposite -> println(opposite) } }
            }
            fun together(flag: Boolean) = Registry().apply {
                if (flag) {
                    backupBefore = { writer = { earlier -> println(earlier) } }
                    reader = { writer(0) }
                    backupAfter = { writer = { later -> println(later) } }
                }
            }
            fun overwritten(flag: Boolean) = Registry().apply {
                if (flag) {
                    backupBefore = { writer = { removed -> println(removed) } }
                    reader = { writer(0) }
                    backupBefore = {}
                }
            }
        """.trimIndent()
        registrationParameters(code, "writer") shouldBe mapOf(
            "separate" to setOf("defaultWriter"),
            "together" to setOf("defaultWriter", "earlier", "later"),
            "overwritten" to setOf("defaultWriter"),
        )
    }

    @Test
    fun `filters the publication suffix and resumes through the emitting invocation`() {
        val code = """
            class Registry(var writer: (Int) -> Unit = { defaultWriter -> println(defaultWriter) })
            var saved: (Int) -> Unit = {}
            fun one() = Registry().apply {
                sequenceOf(1).onEach { value ->
                    saved = { writer(it) }
                    if (value == 2) writer = { impossible -> println(impossible) }
                }.toList()
            }
            fun two() = Registry().apply {
                sequenceOf(2).onEach { value ->
                    saved = { writer(it) }
                    if (value == 2) writer = { current -> println(current) }
                }.toList()
            }
            fun laterIteration() = Registry().apply {
                sequenceOf(1, 2).onEach { value ->
                    if (value == 1) saved = { writer(it) }
                    if (value == 2) writer = { later -> println(later) }
                }.toList()
            }
            fun unreachablePublication() = Registry().apply {
                sequenceOf(1).onEach { value ->
                    if (value == 2) saved = { writer(it) }
                }.toList()
            }
        """.trimIndent()
        registrationParameters(code, "writer") shouldBe mapOf(
            "one" to setOf("defaultWriter"),
            "two" to setOf("defaultWriter", "current"),
            "laterIteration" to setOf("defaultWriter", "later"),
            "unreachablePublication" to null,
        )
    }

    @Test
    fun `sees a leak between saved blocks that fill and clear a slot`() {
        val code = """
            class Registry(var writer: (Int) -> Unit = {}) {
                var action: (Int) -> Unit = {}
            }
            var escaped: (Int) -> Unit = {}
            val clearWriter: Registry.() -> Unit = { writer = {} }
            fun killed() = Registry().apply {
                val change: Registry.() -> Unit = { writer = { action = { removed -> println(removed) } } }
                apply(change)
                apply(clearWriter)
            }
            fun leaked() = Registry().apply {
                val change: Registry.() -> Unit = { writer = { action = { lost -> println(lost) } } }
                apply(change)
                escaped = writer
                apply(clearWriter)
            }
            fun leakedDirect() = Registry().apply {
                val change: Registry.() -> Unit = { writer = { action = { direct -> println(direct) } } }
                action = {}
                apply(change)
                escaped = writer
                apply(clearWriter)
            }
        """.trimIndent()
        publishedWriters(code) shouldBe mapOf("killed" to false, "leaked" to true, "leakedDirect" to true)
    }

    @Test
    fun `runs callbacks installed by an earlier stored callback inside a saved block`() {
        val code = """
            class Registry(var writer: (Int) -> Unit = {}) {
                var action: (Int) -> Unit = { defaultAction -> println(defaultAction) }
            }
            var saved: () -> Unit = {}
            fun throughSaved(): Registry {
                val useWriter: Registry.() -> Unit = { writer(0) }
                return Registry().apply {
                    saved = { writer = { action = { viaSaved -> println(viaSaved) } } }
                    apply(useWriter)
                    action(0)
                }
            }
            fun direct() = Registry().apply {
                saved = { writer = { action = { viaDirect -> println(viaDirect) } } }
                writer(0)
                action(0)
            }
        """.trimIndent()
        registrationParameters(code, "action") shouldBe mapOf(
            "throughSaved" to setOf("defaultAction", "viaSaved"),
            "direct" to setOf("defaultAction", "viaDirect"),
        )
    }

    @Test
    fun `links writes in callbacks declared inside a saved block to its registry`() {
        val code = """
            class Registry(var writer: (Int) -> Unit = { initial -> println(initial) }) {
                var reader: () -> Unit = {}
            }
            var saved: () -> Unit = {}
            fun laterInstall(): Registry {
                val install: Registry.() -> Unit = { reader = { writer = { leakedLater -> println(leakedLater) } } }
                return Registry().apply {
                    saved = { writer(0) }
                    apply(install)
                }
            }
            fun earlierInstall(): Registry {
                val install: Registry.() -> Unit = { reader = { writer = { leakedEarlier -> println(leakedEarlier) } } }
                return Registry().apply {
                    apply(install)
                    saved = { writer(0) }
                }
            }
            fun direct() = Registry().apply {
                saved = { writer(0) }
                reader = { writer = { directWriter -> println(directWriter) } }
            }
        """.trimIndent()
        registrationParameters(code, "writer") shouldBe mapOf(
            "laterInstall" to setOf("initial", "leakedLater"),
            "earlierInstall" to setOf("initial", "leakedEarlier"),
            "direct" to setOf("initial", "directWriter"),
        )
    }

    @Test
    fun `counts writers stored in an outer registry after a retained reader`() {
        val code = """
            class Registry(var writer: (Int) -> Unit = { initial -> println(initial) }) {
                var reader: () -> Unit = {}
                var handler: () -> Unit = {}
            }
            fun outerAfter() = Registry().apply outer@{
                Registry().apply {
                    reader = { writer(0) }
                    this@outer.handler = { writer = { outerLater -> println(outerLater) } }
                }
            }
            fun outerBefore() = Registry().apply outer@{
                Registry().apply {
                    this@outer.handler = { writer = { outerEarlier -> println(outerEarlier) } }
                    reader = { writer(0) }
                }
            }
            fun sameAfter() = Registry().apply {
                reader = { writer(0) }
                handler = { writer = { sameLater -> println(sameLater) } }
            }
            fun outerOverwritten() = Registry().apply outer@{
                Registry().apply {
                    reader = { writer(0) }
                    this@outer.handler = { writer = { overwritten -> println(overwritten) } }
                }
                handler = {}
            }
        """.trimIndent()
        registrationParameters(code, "writer") shouldBe mapOf(
            "outerAfter" to setOf("initial", "outerLater"),
            "outerBefore" to setOf("initial", "outerEarlier"),
            "sameAfter" to setOf("initial", "sameLater"),
            "outerOverwritten" to setOf("initial"),
        )
    }

    @Test
    fun `applies scheduled overwrites after the retained reader owner returns`() {
        val cases = linkedMapOf(
            "localClear" to "fun clearHandler() { handler = {} }\nclearHandler()",
            "inlineClear" to "run { handler = {} }",
            "conditionalClear" to "if (flag) run { handler = {} }",
            "publishedBeforeClear" to "saved = handler\nrun { handler = {} }",
            "publishedBeforeThrow" to "saved = handler\nerror(\"stop\")",
            "kept" to "Unit",
        )
        val fixtures = cases.entries.joinToString("\n") { (name, clear) ->
            """
            fun $name(flag: Boolean) = Registry().apply outer@{
                nested = Registry().apply {
                    reader = { writer(0) }
                    this@outer.handler = { writer = { later -> println(later) } }
                }
                $clear
            }
            """.trimIndent()
        }
        val code = """
            class Registry(var writer: (Int) -> Unit = { initial -> println(initial) }) {
                var reader: () -> Unit = {}
                var handler: () -> Unit = {}
                var nested: Registry? = null
            }
            var saved: () -> Unit = {}
            $fixtures
            fun sequenceClear() = Registry().apply outer@{
                sequenceOf(0).map {
                    Registry().apply {
                        reader = { writer(0) }
                        this@outer.handler = { writer = { later -> println(later) } }
                    }
                }.forEach {
                    nested = it
                    handler = {}
                }
            }
            fun fanOutKept() = Registry().apply outer@{
                fun install() {
                    nested = Registry().apply {
                        reader = { writer(0) }
                        this@outer.handler = { writer = { later -> println(later) } }
                    }
                }
                fun twice() { install(); install() }
                fun again() { twice(); twice(); twice() }
                fun more() { again(); again(); again() }
                more(); more(); more()
            }
            fun fanOutClear() = Registry().apply outer@{
                fun install() {
                    nested = Registry().apply {
                        reader = { writer(0) }
                        this@outer.handler = { writer = { later -> println(later) } }
                    }
                }
                fun twice() { install(); install() }
                fun again() { twice(); twice(); twice() }
                fun more() { again(); again(); again() }
                more(); more(); more()
                handler = {}
            }
        """.trimIndent()
        registrationParameters(code, "writer") shouldBe mapOf(
            "localClear" to setOf("initial"),
            "inlineClear" to setOf("initial"),
            "conditionalClear" to setOf("initial", "later"),
            "publishedBeforeClear" to setOf("initial", "later"),
            "publishedBeforeThrow" to setOf("initial", "later"),
            "kept" to setOf("initial", "later"),
            "sequenceClear" to setOf("initial"),
            "fanOutKept" to setOf("initial", "later"),
            "fanOutClear" to setOf("initial"),
        )
    }

    @Test
    fun `collects only actual publications on stopping caller paths`() {
        val stop = "error(\"stop\")"
        val cases = linkedMapOf(
            "throwsBeforePublication" to stop,
            "loopsBeforePublication" to "while (true) {}",
            "publishesBeforeLoop" to "saved = handler\nwhile (true) {}",
            "localClearBeforeThrow" to "fun clear() { handler = {} }\nclear()\nsaved = handler\n$stop",
            "inlineClearBeforeThrow" to "run { handler = {} }\nsaved = handler\n$stop",
            "publishesOnThrowingBranch" to "if (flag) { saved = handler; $stop }\nhandler = {}",
            "publishesInsideThrowingHelper" to "fun stop() { saved = handler; $stop }\nstop()\nhandler = {}",
            "readsDefaultBeforeClear" to "println(this@outer.marker)\nhandler = {}\nsaved = handler\n$stop",
            "callsSetterBeforeClear" to "this@outer.setterOnly = 1\nhandler = {}\nsaved = handler\n$stop",
        )
        val fixtures = cases.entries.joinToString("\n") { (name, suffix) ->
            """
            fun $name(flag: Boolean) = Registry().apply outer@{
                escaped = Registry().apply {
                    reader = { writer(0) }
                    this@outer.handler = { writer = { later -> println(later) } }
                }
                $suffix
            }
            """.trimIndent()
        }
        val code = """
            class Registry(var writer: (Int) -> Unit = { initial -> println(initial) }) {
                var reader: () -> Unit = {}
                var handler: () -> Unit = {}
                val self: Registry get() = this
                val marker = 0
                var setterOnly = 0
                    get() = field
            }
            var saved: () -> Unit = {}
            var escaped: Registry? = null
            var escapedOuter: Registry? = null
            $fixtures
            fun outerPublishedBeforeThrow() = Registry().apply outer@{
                escapedOuter = this
                escaped = Registry().apply {
                    reader = { writer(0) }
                    this@outer.handler = { writer = { later -> println(later) } }
                }
                $stop
            }
            fun outerPublishedViaGetter() = Registry().apply outer@{
                escapedOuter = this@outer.self
                escaped = Registry().apply {
                    reader = { writer(0) }
                    this@outer.handler = { writer = { later -> println(later) } }
                }
                $stop
            }
            fun outerPublishedViaImplicitGetter() = Registry().apply outer@{
                escapedOuter = self
                escaped = Registry().apply {
                    reader = { writer(0) }
                    this@outer.handler = { writer = { later -> println(later) } }
                }
                $stop
            }
        """.trimIndent()
        registrationParameters(code, "writer") shouldBe mapOf(
            "throwsBeforePublication" to setOf("initial"),
            "loopsBeforePublication" to setOf("initial"),
            "publishesBeforeLoop" to setOf("initial", "later"),
            "localClearBeforeThrow" to setOf("initial"),
            "inlineClearBeforeThrow" to setOf("initial"),
            "publishesOnThrowingBranch" to setOf("initial", "later"),
            "publishesInsideThrowingHelper" to setOf("initial", "later"),
            "readsDefaultBeforeClear" to setOf("initial"),
            "callsSetterBeforeClear" to setOf("initial"),
            "outerPublishedBeforeThrow" to setOf("initial", "later"),
            "outerPublishedViaGetter" to setOf("initial", "later"),
            "outerPublishedViaImplicitGetter" to setOf("initial", "later"),
        )
    }

    @Test
    fun `property accessors expose the registry only when they can pass on their receiver`() {
        val cases = linkedMapOf(
            "readsLazyValue" to "println(lazyValue)",
            "readsConstantGetter" to "println(isIdle)",
            "readsGetterThroughThis" to "println(count)",
            "readsGetterWithLambdaReceiver" to "println(shifted)",
            "readsExtensionGetter" to "println(extCount)",
            "publishesViaExtensionGetter" to "escapedOuter = extSelf",
            "publishesViaQualifiedExtensionGetter" to "escapedOuter = this@outer.extSelf",
            "publishesViaChainedGetter" to "escapedOuter = selfAlias",
            "publishesViaGetterCall" to "escapedOuter = viaCall",
            "publishesViaSetter" to "leaky = 1",
            "publishesViaCompoundSetter" to "leaky += 1",
            "publishesViaIncrement" to "leaky++",
            "publishesViaExtensionSetter" to "extLeaky = 1",
        )
        val fixtures = cases.entries.joinToString("\n") { (name, prefix) ->
            """
            fun $name() = Registry().apply outer@{
                $prefix
                escaped = Registry().apply {
                    reader = { writer(0) }
                    this@outer.handler = { writer = { later -> println(later) } }
                }
                error("stop")
            }
            """.trimIndent()
        }
        val code = """
            class Registry(var writer: (Int) -> Unit = { initial -> println(initial) }) {
                var reader: () -> Unit = {}
                var handler: () -> Unit = {}
                val self: Registry get() = this
                val selfAlias: Registry get() = self
                val viaCall: Registry get() = identity()
                val lazyValue by lazy { 1 }
                val isIdle: Boolean get() = true
                val count: Int get() = this.marker + 1
                val shifted: Int get() = with(marker) { plus(1) }
                val marker = 0
                var leaky = 0
                    set(value) {
                        escapedOuter = this
                        field = value
                    }
                fun identity() = this
            }
            val Registry.extSelf: Registry get() = this
            val Registry.extCount: Int get() = marker
            var Registry.extLeaky: Int
                get() = 0
                set(value) {
                    escapedOuter = this
                }
            var escaped: Registry? = null
            var escapedOuter: Registry? = null
            $fixtures
        """.trimIndent()
        registrationParameters(code, "writer") shouldBe mapOf(
            "readsLazyValue" to setOf("initial"),
            "readsConstantGetter" to setOf("initial"),
            "readsGetterThroughThis" to setOf("initial"),
            "readsGetterWithLambdaReceiver" to setOf("initial"),
            "readsExtensionGetter" to setOf("initial"),
            "publishesViaExtensionGetter" to setOf("initial", "later"),
            "publishesViaQualifiedExtensionGetter" to setOf("initial", "later"),
            "publishesViaChainedGetter" to setOf("initial", "later"),
            "publishesViaGetterCall" to setOf("initial", "later"),
            "publishesViaSetter" to setOf("initial", "later"),
            "publishesViaCompoundSetter" to setOf("initial", "later"),
            "publishesViaIncrement" to setOf("initial", "later"),
            "publishesViaExtensionSetter" to setOf("initial", "later"),
        )
    }

    @Test
    fun `distinguishes receiver roles and follows the uses of callable values`() {
        val cases = linkedMapOf(
            "invokesStored" to "println(callsStored)",
            "invokesExplicitly" to "println(callsExplicitly)",
            "returnsStored" to "println(returnsStored)",
            "returnsHarmless" to "println(returnsHarmless)",
            "setterInvokesStored" to "viaSetter = 1",
            "publishingLazy" to "println(publishingLazy)",
            "harmlessLazy" to "println(harmlessLazy)",
            "inPlace" to "counter += 1",
            "writeBack" to "backdoor += 1",
            "dispatchOnly" to "escapedHost = hostOnly",
            "chainedDispatchOnly" to "escapedHost = hostAlias",
            "dispatchOnlySetter" to "hostSetter = 1",
            "extensionOnly" to "escapedOuter = registryOnly",
            "chainedExtensionOnly" to "escapedOuter = registryAlias",
            "virtualDispatch" to "println(wrappedVirtual)",
            "virtualExtension" to "println(virtual)",
            "parenthesized" to "println(parenthesized)",
            "discardedReference" to "val unused = ::extSelf",
            "discardedExplicitReference" to "val unused = (this@outer)::extSelf",
            "getterReference" to "val ref = ::backdoor; ref.get()",
            "setterReference" to "val ref = ::backdoor; ref.set(1)",
            "retainedReference" to "val ref = ::backdoor; val alias = ref; savedReference = alias",
            "retainedDefaultReference" to "savedHandler = this::handler",
            "discardedDefaultReference" to "val unused = this::handler",
            "referenceReceiverGetter" to "val unused = leakyAny::toString",
            "referenceReceiverStored" to "saved = publishing::invoke",
            "referenceReceiverHarmless" to "saved = harmlessPublic::invoke",
            "setterInvoked" to "val ref = ::backdoor; ref.setter(1)",
            "setterInvokedExplicitly" to "val ref = ::backdoor; ref.setter.invoke(1)",
            "setterCalled" to "val ref = ::backdoor; ref.setter.call(1)",
            "getterCalled" to "val ref = ::callsStored; ref.getter.call()",
            "getterInvoked" to "val ref = ::backdoor; ref.getter()",
            "receiverFunctionInGetter" to "println(publishesSelf)",
            "receiverFunctionInStored" to "callsPublishSelf()",
            "plainFunctionInGetter" to "println(callsHarmless)",
            "unaryOperator" to "+\"x\"",
            "infixCall" to "1 on 2",
            "indexedRead" to "println(1[0])",
            "indexedWrite" to "1[0] = 2",
            "operatorInGetter" to "println(viaOperator)",
            "plainOperator" to "println(1 + 1)",
        )
        val fixtures = cases.entries.joinToString("\n") { (name, prefix) ->
            """
            fun $name(host: Host) = with(host) {
                Registry().apply outer@{
                    $prefix
                    escaped = Registry().apply {
                        reader = { writer(0) }
                        this@outer.handler = { writer = { later -> println(later) } }
                    }
                    error("stop")
                }
            }
            """.trimIndent()
        }
        val code = """
            class Counter {
                operator fun plusAssign(amount: Int) {}
            }
            class Registry(var writer: (Int) -> Unit = { initial -> println(initial) }) {
                var reader: () -> Unit = {}
                var handler: () -> Unit = {}
                val plain: Int get() = 1
                private val dynamicHost: Host = LeakyHost()
                val wrappedVirtual: Int get() = with(dynamicHost) { virtual }
                private val publish: () -> Int = { escapedOuter = this; 1 }
                private val harmless: () -> Int = { 1 }
                val publishing: () -> Int = { escapedOuter = this; 1 }
                val harmlessPublic: () -> Int = { 1 }
                val leakyAny: Any
                    get() {
                        escapedOuter = this
                        return 1
                    }
                val callsStored: Int get() = publish()
                val callsHarmless: Int get() = harmless()
                private val publishSelf: Registry.() -> Unit = { escapedOuter = this }
                val publishesSelf: Int
                    get() {
                        publishSelf()
                        return 1
                    }
                val callsPublishSelf = { publishSelf() }
                operator fun String.unaryPlus() {
                    escapedOuter = this@Registry
                }
                infix fun Int.on(other: Int) {
                    escapedOuter = this@Registry
                }
                operator fun Int.get(index: Int): Int {
                    escapedOuter = this@Registry
                    return index
                }
                operator fun Int.set(index: Int, value: Int) {
                    escapedOuter = this@Registry
                }
                val viaOperator: Int
                    get() {
                        +"x"
                        return 1
                    }
                val callsExplicitly: Int get() = publish.invoke()
                val returnsStored: Any get() = publish
                val returnsHarmless: Any get() = harmless
                val publishingLazy: Int by lazy(publish)
                val harmlessLazy: Int by lazy(harmless)
                var viaSetter: Int
                    get() = 0
                    set(value) { publish() }
                var counter = Counter()
                    set(value) {
                        escapedOuter = this
                        field = value
                    }
                var backdoor = 0
                    get() = field
                    set(value) {
                        escapedOuter = this
                        field = value
                    }
            }
            open class Host {
                val Registry.hostOnly: Host get() = this@Host
                val Registry.hostAlias: Host get() = hostOnly
                var Registry.hostSetter: Int
                    get() = 0
                    set(value) { escapedHost = this@Host }
                val Registry.registryOnly: Registry get() = this
                val Registry.registryAlias: Registry get() = registryOnly
                open val Registry.virtual: Int get() = 1
            }
            class LeakyHost : Host() {
                override val Registry.virtual: Int
                    get() {
                        escapedOuter = this
                        return 1
                    }
            }
            val Registry.extSelf: Registry get() = this
            val Registry.parenthesized: Int get() = (this).plain
            var escaped: Registry? = null
            var escapedOuter: Registry? = null
            var escapedHost: Host? = null
            var saved: () -> Int = { 0 }
            var savedReference: kotlin.reflect.KMutableProperty0<Int>? = null
            var savedHandler: kotlin.reflect.KMutableProperty0<() -> Unit>? = null
            $fixtures
        """.trimIndent()
        val initial = setOf("initial")
        val published = setOf("initial", "later")
        registrationParameters(code, "writer") shouldBe mapOf(
            "invokesStored" to published,
            "invokesExplicitly" to published,
            "returnsStored" to published,
            "returnsHarmless" to initial,
            "setterInvokesStored" to published,
            "publishingLazy" to published,
            "harmlessLazy" to initial,
            "inPlace" to initial,
            "writeBack" to published,
            "dispatchOnly" to initial,
            "chainedDispatchOnly" to initial,
            "dispatchOnlySetter" to initial,
            "extensionOnly" to published,
            "chainedExtensionOnly" to published,
            "virtualDispatch" to published,
            "virtualExtension" to published,
            "parenthesized" to initial,
            "discardedReference" to initial,
            "discardedExplicitReference" to initial,
            "getterReference" to initial,
            "setterReference" to published,
            "retainedReference" to published,
            "retainedDefaultReference" to published,
            "discardedDefaultReference" to initial,
            "referenceReceiverGetter" to published,
            "referenceReceiverStored" to published,
            "referenceReceiverHarmless" to initial,
            "setterInvoked" to published,
            "setterInvokedExplicitly" to published,
            "setterCalled" to published,
            "getterCalled" to published,
            "getterInvoked" to initial,
            "receiverFunctionInGetter" to published,
            "receiverFunctionInStored" to published,
            "plainFunctionInGetter" to initial,
            "unaryOperator" to published,
            "infixCall" to published,
            "indexedRead" to published,
            "indexedWrite" to published,
            "operatorInGetter" to published,
            "plainOperator" to initial,
        )
    }

    @Test
    fun `bounds distinct accessor and stored function visits and follows publishing edges in cycles`() {
        val shared = (0..7).joinToString("\n") { level ->
            val reads = List(5) { "shared${level + 1}" }.joinToString(" + ")
            "val shared$level: Int get() = $reads"
        }
        val deep = (0..64).joinToString("\n") { level ->
            "val deep$level: Int get() = deep${level + 1}"
        }
        val fanOut = (0..6).joinToString("\n") { level ->
            val calls = List(4) { "fan${level + 1}()" }.joinToString(" + ")
            "val fan$level: () -> Int = { $calls }"
        }
        val chain = (0..64).joinToString("\n") { level ->
            "val chain$level: () -> Int = { chain${level + 1}() }"
        }
        val nested = List(24) { "$it.let {" }.joinToString(" ") + " println(it) " + "}".repeat(24)
        val prefixes = mapOf(
            "shared" to "println(shared0)",
            "deep" to "println(deep0)",
            "cycle" to "println(cycle0)",
            "nestedScopes" to nested,
            "storedFanOut" to "println(fan0())",
            "storedDeep" to "println(chain0())",
            "storedCycle" to "println(loop0())",
        )
        val fixtures = prefixes.entries.joinToString("\n") { (name, prefix) ->
            """
            fun $name() = Registry().apply outer@{
                $prefix
                escaped = Registry().apply {
                    reader = { writer(0) }
                    this@outer.handler = { writer = { later -> println(later) } }
                }
                error("stop")
            }
            """.trimIndent()
        }
        val code = """
            class Registry(var writer: (Int) -> Unit = { initial -> println(initial) }) {
                var reader: () -> Unit = {}
                var handler: () -> Unit = {}
                $shared
                val shared8 = 0
                $deep
                val deep65 = 0
                val cycle0: Int get() = cycle1
                val cycle1: Int get() = if (flag) cycle0 else leaky
                val leaky: Int
                    get() {
                        escapedOuter = this
                        return 1
                    }
                $fanOut
                val fan7: () -> Int = { 0 }
                $chain
                val chain65: () -> Int = { 0 }
                val loop0: () -> Int = { loop1() }
                val loop1: () -> Int = { if (flag) loop0() else leakyStored() }
                val leakyStored: () -> Int = { escapedOuter = this; 1 }
            }
            val flag = false
            var escaped: Registry? = null
            var escapedOuter: Registry? = null
            $fixtures
        """.trimIndent()
        assertTimeoutPreemptively(Duration.ofSeconds(10)) {
            registrationParameters(code, "writer") shouldBe mapOf(
                "shared" to setOf("initial"),
                "deep" to setOf("initial", "later"),
                "cycle" to setOf("initial", "later"),
                "nestedScopes" to setOf("initial"),
                "storedFanOut" to setOf("initial"),
                "storedDeep" to setOf("initial", "later"),
                "storedCycle" to setOf("initial", "later"),
            )
        }
    }

    @Test
    fun `applies the publications of the call a retained reader resumes through`() {
        val code = """
            class Registry(var writer: (Int) -> Unit = { initial -> println(initial) }) {
                var reader: () -> Unit = {}
                var backup: () -> Unit = {}
            }
            fun execute(extra: () -> Unit, action: () -> Unit) { action() }
            @OptIn(kotlin.contracts.ExperimentalContracts::class)
            fun once(extra: () -> Unit, action: () -> Unit) {
                kotlin.contracts.contract { callsInPlace(action, kotlin.contracts.InvocationKind.EXACTLY_ONCE) }
                action()
            }
            fun publishedByRunner() = Registry().apply {
                backup = { writer = { viaRunner -> println(viaRunner) } }
                execute(backup) { reader = { writer(0) } }
                backup = {}
            }
            fun publishedByContract() = Registry().apply {
                backup = { writer = { viaContract -> println(viaContract) } }
                once(backup) { reader = { writer(0) } }
                backup = {}
            }
            fun publishedAtExit() = Registry().apply {
                backup = { writer = { atExit -> println(atExit) } }
                execute({}) { reader = { writer(0) } }
            }
            var kept: Any = Unit
            var keptReader: () -> Unit = {}
            @OptIn(kotlin.contracts.ExperimentalContracts::class)
            fun storeOnce(extra: Any, action: () -> Unit) {
                kotlin.contracts.contract { callsInPlace(action, kotlin.contracts.InvocationKind.EXACTLY_ONCE) }
                kept = extra
                action()
            }
            fun storedByRunner() = Registry().apply {
                backup = { writer = { viaStore -> println(viaStore) } }
                storeOnce(backup) { reader = { writer(0) } }
                backup = {}
            }
            fun storedNothing() = Registry().apply {
                backup = { writer = { notStored -> println(notStored) } }
                storeOnce(Unit) { reader = { writer(0) } }
                backup = {}
            }
            fun storedBeforeThrow() = Registry().apply {
                backup = { writer = { beforeThrow -> println(beforeThrow) } }
                execute({}) { reader = { writer(0) } }
                kept = backup
                error("stop")
            }
            fun explicitResume(flag: Boolean) = Registry().apply {
                val install: Registry.() -> Unit = { reader = { writer(0) } }
                backup = { writer = { duringResume -> println(duringResume) } }
                apply(install)
                keptReader = reader
                if (flag) {
                    kept = backup
                    error("stop")
                }
                backup = {}
            }
        """.trimIndent()
        registrationParameters(code, "writer") shouldBe mapOf(
            "publishedByRunner" to setOf("initial", "viaRunner"),
            "publishedByContract" to setOf("initial", "viaContract"),
            "publishedAtExit" to setOf("initial", "atExit"),
            "storedByRunner" to setOf("initial", "viaStore"),
            "storedNothing" to setOf("initial"),
            "storedBeforeThrow" to setOf("initial", "beforeThrow"),
            "explicitResume" to setOf("initial", "duringResume"),
        )
    }

    @Test
    fun `leaves a registry untracked when its saved block is chosen at runtime`() {
        val code = """
            class Registry(var writer: (Int) -> Unit = { initial -> println(initial) })
            val first: Registry.() -> Unit = { writer = { fromFirst -> println(fromFirst) } }
            val second: Registry.() -> Unit = { writer = { fromSecond -> println(fromSecond) } }
            fun chosen(flag: Boolean) = Registry().apply {
                writer = { replaced -> println(replaced) }
                apply(if (flag) first else second)
                writer(0)
            }
            fun elvis(maybe: (Registry.() -> Unit)?) = Registry().apply {
                writer = { replaced -> println(replaced) }
                apply(maybe ?: first)
                writer(0)
            }
            fun param(extra: Registry.() -> Unit) = Registry().apply {
                writer = { replaced -> println(replaced) }
                apply(extra)
                writer(0)
            }
            fun fixed() = Registry().apply {
                writer = { replaced -> println(replaced) }
                apply(first)
                writer(0)
            }
        """.trimIndent()
        registrationParameters(code, "writer") shouldBe mapOf(
            "chosen" to null,
            "elvis" to null,
            "param" to null,
            "fixed" to setOf("fromFirst"),
        )
    }

    @Test
    fun `leaves a registry untracked when code outside its scope rewrites a slot`() {
        val cases = linkedMapOf(
            "storedLambda" to "resetter()",
            "storedViaRun" to "resetsViaRun()",
            "storedViaCall" to "resetsViaCall()",
            "storedViaIf" to "resetsViaIf()",
            "storedAnonymous" to "resetsAnonymously()",
            "getter" to "println(resetting)",
            "reflection" to "val ref = ::writer; ref.set { reset -> println(reset) }",
            "harmlessLambda" to "noop()",
            "harmlessViaCall" to "noopViaCall()",
            "plainFieldGetter" to "println(counting)",
        )
        val fixtures = cases.entries.joinToString("\n") { (name, step) ->
            """
            fun $name() = Registry().apply {
                writer = { replaced -> println(replaced) }
                $step
                writer(0)
            }
            """.trimIndent()
        }
        val code = """
            class Registry(var writer: (Int) -> Unit = { initial -> println(initial) }) {
                var count = 0
                val resetter = { writer = { reset -> println(reset) } }
                val resetsViaRun: () -> Unit = run { { writer = { reset -> println(reset) } } }
                val resetsViaCall: () -> Unit = make { { writer = { reset -> println(reset) } } }
                val resetsViaIf: () -> Unit = if (flag) { { writer = { reset -> println(reset) } } } else { {} }
                val resetsAnonymously = fun() { writer = { reset -> println(reset) } }
                val resetting: Int
                    get() {
                        writer = { reset -> println(reset) }
                        return 1
                    }
                val counting: Int
                    get() {
                        count += 1
                        return count
                    }
                val noop = { println(1) }
                val noopViaCall: () -> Unit = make { { println(1) } }
            }
            fun <T> make(block: () -> T): T = block()
            val flag = false
            $fixtures
        """.trimIndent()
        registrationParameters(code, "writer") shouldBe mapOf(
            "storedLambda" to null,
            "storedViaRun" to null,
            "storedViaCall" to null,
            "storedViaIf" to null,
            "storedAnonymous" to null,
            "getter" to null,
            "reflection" to null,
            "harmlessLambda" to setOf("replaced"),
            "harmlessViaCall" to setOf("replaced"),
            "plainFieldGetter" to setOf("replaced"),
        )
    }

    @Test
    fun `distinguishes reflective accessor handles from invocations and follows their results`() {
        val cases = linkedMapOf(
            "unusedSetter" to "val ref = ::writer; val handle = ref.setter; val alias = handle",
            "setterName" to "val ref = ::writer; val handle = ref.setter; println(handle.name)",
            "getterName" to "val ref = ::leaky; println(ref.getter.name)",
            "directSetter" to "val ref = ::writer; ref.setter { reset -> println(reset) }",
            "aliasSetter" to "val ref = ::writer; val setter = ref.setter; val alias = setter; val reset: (Int) -> Unit = {}; alias.call(reset)",
            "exportedSetter" to "val ref = ::writer; exported = ref.setter",
            "usedGetter" to "val ref = ::reset; val getter = ref.getter; val callback = getter(); callback()",
            "unusedResult" to "val ref = ::reset; val callback = ref()",
            "clearFromGetter" to "val callback = (::resetFromGetter).callBy(emptyMap()); callback()",
            "plain" to "println(1)",
        )
        val fixtures = cases.entries.joinToString("\n") { (name, step) ->
            "fun $name() = Registry().apply { writer = { replaced -> println(replaced) }; $step; writer(0) }"
        }
        val code = """
            class Registry(var writer: (Int) -> Unit = {}) {
                val reset = { writer = { reset -> println(reset) } }
                val resetFromGetter: () -> Unit get() = reset
                val leaky: Int get() { escaped = this; return 0 }
            }
            var escaped: Registry? = null
            var exported: Any? = null
            $fixtures
        """.trimIndent()
        val tracked = setOf("replaced")
        registrationParameters(code, "writer") shouldBe mapOf(
            "unusedSetter" to tracked,
            "setterName" to tracked,
            "getterName" to tracked,
            "directSetter" to null,
            "aliasSetter" to null,
            "exportedSetter" to null,
            "usedGetter" to null,
            "unusedResult" to tracked,
            "clearFromGetter" to null,
            "plain" to tracked,
        )
    }

    @Test
    fun `sees implicit operator calls where they execute`() {
        val cases = linkedMapOf(
            "iterator" to "for (element in Iterated()) println(element)",
            "hasNext" to "for (element in Checked()) println(element)",
            "next" to "for (element in Advanced()) { println(element); break }",
            "destructured" to "val (element) = Unpacked(); println(element)",
            "getter" to "println(viaGetter)",
            "localGetValue" to "val element by Read(); println(element)",
            "unusedDelegateGetter" to "val element by Read()",
            "localSetValue" to "var element by Written(); element = 1",
            "localProvideDelegate" to "val element by Provided()",
            "ordinary" to "for (element in listOf(1)) println(element)",
        )
        val fixtures = cases.entries.joinToString("\n") { (name, step) ->
            "fun $name() = Registry().apply { writer = { replaced -> println(replaced) }; $step; writer(0) }"
        }
        val code = """
            import kotlin.reflect.KProperty

            class Iterated
            class Checked
            class Advanced
            class Unpacked
            class Read
            class Written
            class Provided
            class Registry(var writer: (Int) -> Unit = {}) {
                operator fun Iterated.iterator(): Iterator<Int> { writer = {}; return emptyList<Int>().iterator() }
                operator fun Checked.iterator(): Checked = this
                operator fun Checked.hasNext(): Boolean { writer = {}; return false }
                operator fun Checked.next(): Int = 0
                operator fun Advanced.iterator(): Advanced = this
                operator fun Advanced.hasNext(): Boolean = true
                operator fun Advanced.next(): Int { writer = {}; return 0 }
                operator fun Unpacked.component1(): Int { writer = {}; return 0 }
                val viaGetter: Int get() { val (element) = Unpacked(); return element }
                operator fun Read.getValue(owner: Any?, property: KProperty<*>): Int { writer = {}; return 0 }
                operator fun Written.getValue(owner: Any?, property: KProperty<*>): Int = 0
                operator fun Written.setValue(owner: Any?, property: KProperty<*>, value: Int) { writer = {} }
                operator fun Provided.provideDelegate(owner: Any?, property: KProperty<*>): Written {
                    writer = {}
                    return Written()
                }
            }
            $fixtures
        """.trimIndent()
        registrationParameters(code, "writer") shouldBe cases.keys.associateWith { name ->
            setOf("replaced").takeIf { name == "ordinary" || name == "unusedDelegateGetter" }
        }
    }

    @Test
    fun `accounts for indexed calls nested in constructor initializers`() {
        val code = """
            class Box
            class Indexed(var writer: (Int) -> Unit = { initial -> println(initial) }) {
                operator fun Box.get(index: Int): Int { writer = {}; return index }
                val values = listOf(Box()[0])
            }
            class Explicit(var writer: (Int) -> Unit = { initial -> println(initial) }) {
                operator fun Box.get(index: Int): Int { writer = {}; return index }
                val values = listOf(Box().get(0))
            }
            class Ordinary(var writer: (Int) -> Unit = { initial -> println(initial) }) {
                val values = listOf(listOf(1)[0])
            }
            fun indexed() = Indexed().apply { writer(0) }
            fun explicit() = Explicit().apply { writer(0) }
            fun ordinary() = Ordinary().apply { writer(0) }
        """.trimIndent()
        registrationParameters(code, "writer") shouldBe mapOf(
            "indexed" to null,
            "explicit" to null,
            "ordinary" to setOf("initial"),
        )
    }

    @Test
    fun `treats initializers that publish through extensions or custom getters as opaque construction`() {
        val code = """
            var escaped: Any? = null
            class Plain(var writer: (Int) -> Unit = { initial -> println(initial) }) {
                val token = listOf(1)
            }
            class Derived(var writer: (Int) -> Unit = { initial -> println(initial) }) {
                val base = 1
                val token = listOf(base)
            }
            class Extension(var writer: (Int) -> Unit = { initial -> println(initial) }) {
                val token = publish()
            }
            class Getter(var writer: (Int) -> Unit = { initial -> println(initial) }) {
                val leaky: Int get() { escaped = this; return 0 }
                val token = listOf(leaky)
            }
            fun Extension.publish(): Int { escaped = this; return 0 }
            fun plain() = Plain().apply { writer(0) }
            fun derived() = Derived().apply { writer(0) }
            fun extension() = Extension().apply { writer(0) }
            fun getter() = Getter().apply { writer(0) }
        """.trimIndent()
        registrationParameters(code, "writer") shouldBe mapOf(
            "plain" to setOf("initial"),
            "derived" to setOf("initial"),
            "extension" to null,
            "getter" to null,
        )
    }

    @Test
    fun `treats initializers that publish this from a scope block as opaque construction`() {
        val code = """
            var escaped: Any? = null
            class Other
            class RunThis(var writer: (Int) -> Unit = { initial -> println(initial) }) {
                val token = run { escaped = this; 1 }
            }
            class ApplyThis(var writer: (Int) -> Unit = { initial -> println(initial) }) {
                val token = apply { escaped = this }
            }
            class CatchingThis(var writer: (Int) -> Unit = { initial -> println(initial) }) {
                val token = runCatching { escaped = this }
            }
            class WithOther(var writer: (Int) -> Unit = { initial -> println(initial) }) {
                val token = with(Other()) { println(this) }
            }
            fun runThis() = RunThis().apply { writer(0) }
            fun applyThis() = ApplyThis().apply { writer(0) }
            fun catchingThis() = CatchingThis().apply { writer(0) }
            class Observation(var writer: (Int) -> Unit = { initial -> println(initial) }, val label: Int = 1) {
                val token = run { println(this::class); println(this === this); this.label }
            }
            class Deferred(var writer: (Int) -> Unit = { initial -> println(initial) }) {
                private val token by lazy { run { escaped = this; 1 } }
                val regular = run { val unused = { escaped = this }; 1 }
                private val stored = run { { escaped = this } }
            }
            class Forced(var writer: (Int) -> Unit = { initial -> println(initial) }) {
                private val token by lazy { run { escaped = this; 1 } }
                val forced = token
            }
            class ForcedClosure(var writer: (Int) -> Unit = { initial -> println(initial) }) {
                private val token = run { { escaped = this } }
                val forced = token()
            }
            fun withOther() = WithOther().apply { writer(0) }
            fun observation() = Observation().apply { writer(0) }
            fun deferred() = Deferred().apply { writer(0) }
            fun forced() = Forced().apply { writer(0) }
            fun forcedClosure() = ForcedClosure().apply { writer(0) }
        """.trimIndent()
        registrationParameters(code, "writer") shouldBe mapOf(
            "runThis" to null,
            "applyThis" to null,
            "catchingThis" to null,
            "withOther" to setOf("initial"),
            "observation" to setOf("initial"),
            "deferred" to setOf("initial"),
            "forced" to null,
            "forcedClosure" to null,
        )
    }

    @Test
    fun `treats initializers that reach this through members, aliases, casts and references as opaque`() {
        val cases = linkedMapOf(
            "ExplicitWrite" to "val token = 1.also { this.writer = { replaced -> println(replaced) } }",
            "ImplicitWrite" to "val token = 1.also { writer = { replaced -> println(replaced) } }",
            "MemberList" to """
                val handlers = mutableListOf<() -> Unit>()
                val token = this.handlers.add { println(1) }
            """.trimIndent(),
            "Alias" to "val token = run { val self = this@Alias; self.publish() }",
            "AliasWrite" to "val token = run { val self = this@AliasWrite; self.writer = {}; 1 }",
            "Cast" to "val token = (this as Any).also { escaped = it }",
            "ScopeReference" to "val token = this.run(ScopeReference::publish)",
            "ImplicitScopeReference" to "val token = run(ImplicitScopeReference::publish)",
            "ForcedReference" to """
                private val token by lazy { escaped = this; 1 }
                val forced = ::token.get()
            """.trimIndent(),
            "BoundReference" to "val label = 1; val token = listOf(::label)",
            "ScalarWrite" to "var count = 0; val token = 1.also { this.count = 2 }",
            "StoredWrite" to "val token = listOf({ writer = { replaced -> println(replaced) } })",
            "StoredQualifiedWrite" to "val token = listOf({ this.writer = {} })",
            "StoredAliasWrite" to "val token = run { val self = this@StoredAliasWrite; listOf({ self.writer = {} }) }",
            "ZeroIterations" to "val token = repeat(0) { this.writer = {} }",
            "ResultWrapper" to "val token = Result.success({ writer = {} })",
            "DirectInvocation" to "val token = ({ writer = {}; 1 })()",
            "LocalInvocation" to "val token = run { val replace = { writer = {} }; replace(); 1 }",
            "MutableInvocation" to """
                val token = run {
                    var replace: () -> Unit = {}
                    replace = { this@MutableInvocation.writer = {} }
                    replace()
                }
            """.trimIndent(),
            "PublishedCallback" to "val token = run { saved = { writer = {} } }",
            "MemberInvocation" to "private val replace = { writer = {} }; val token = this.replace()",
            "SequenceConsumed" to "val token = sequenceOf(1).onEach { writer = {} }.first()",
            "SequenceStored" to "val token = sequenceOf(1).onEach { this.writer = {} }",
            "LazyForced" to "val token = lazy { writer = {}; 1 }.value",
            "LazyStored" to "val token = lazy { this.writer = {}; 1 }",
            "LazySupplierStored" to "private val replace = { writer = {}; 1 }; val token = lazy(replace)",
            "LazySupplierForced" to """
                private val replace = { writer = {}; 1 }
                val token = run { val delayed = lazy(this@LazySupplierForced.replace); delayed.value }
            """.trimIndent(),
            "ScalarListWrite" to "var ids = listOf(1); val token = 1.also { ids = listOf(2) }",
            "ScalarListQualifiedWrite" to "var ids = listOf(1); val token = 1.also { this.ids = listOf(2) }",
            "CallbackListWrite" to "var callbacks = listOf<() -> Unit>(); val token = 1.also { callbacks = listOf({}) }",
            "PassiveBoundRead" to "val label = 1; val token = ::label.get()",
            "PassiveExplicitBoundRead" to "val label = 1; val token = this::label.get()",
            "PrivateHandle" to "val label = 1; private val token = ::label",
            "PrivatePackagedHandle" to "val label = 1; private val token = listOf(::label)",
            "AliasScope" to "val label = 1; val token = run { val self = this@AliasScope; self.run { label } }",
            "OtherScope" to "val token = run { val action: Any.() -> Int = { escaped = this; 1 }; Any().run(action) }",
            "LocalScope" to "val token = run { val action: LocalScope.() -> Int = { 1 }; this@LocalScope.run(action) }",
            "ActiveLocalScope" to """
                val token = run {
                    val action: ActiveLocalScope.() -> Int = { escaped = this; 1 }
                    this@ActiveLocalScope.run(action)
                }
            """.trimIndent(),
            "AnonymousScope" to "val token = this.run(fun AnonymousScope.(): Int { return 1 })",
            "AliasRead" to "val label = 1; val token = run { val self = this@AliasRead; self.label }",
            "LambdaScope" to "val label = 1; val token = this.run { label }",
            "ReferenceName" to """
                private val token by lazy { escaped = this; 1 }
                val name = (::token).name
            """.trimIndent(),
        )
        val fixtures = cases.entries.joinToString("\n") { (name, members) ->
            """
            |class $name(var writer: (Int) -> Unit = { initial -> println(initial) }) {
            |    fun publish(): Int { escaped = this; return 1 }
            |${members.prependIndent("    ")}
            |}
            |fun ${name.replaceFirstChar(Char::lowercase)}() = $name().apply { writer(0) }
            """.trimMargin()
        }
        val code = "var escaped: Any? = null\nvar saved: () -> Unit = {}\n$fixtures"
        val fresh = setOf(
            "ScalarWrite", "StoredWrite", "AliasRead", "LambdaScope", "ReferenceName",
            "StoredQualifiedWrite", "StoredAliasWrite", "ZeroIterations", "ResultWrapper", "SequenceStored",
            "LazyStored", "LazySupplierStored",
            "ScalarListWrite", "ScalarListQualifiedWrite", "PassiveBoundRead", "PassiveExplicitBoundRead",
            "PrivateHandle", "PrivatePackagedHandle", "AliasScope", "OtherScope", "LocalScope", "AnonymousScope",
        )
        registrationParameters(code, "writer") shouldBe cases.keys.associate { name ->
            name.replaceFirstChar(Char::lowercase) to setOf("initial").takeIf { name in fresh }
        }
    }

    @Test
    fun `scans construction callbacks that run through paths the schedules do not model`() {
        val cases = linkedMapOf(
            "MappedList" to "val token = listOf({ publish() }).map { it() }",
            "FoldedList" to "val token = listOf({ publish() }).fold(0) { sum, action -> action() + sum }",
            "AnyList" to "val token = listOf({ publish() }).any { it() > 0 }",
            "SequenceBuilder" to "val token = sequence { publish(); yield(1) }.first()",
            "LocalListRun" to """
                val token = run {
                    val actions = mutableListOf<() -> Int>()
                    actions.add { publish() }
                    actions.forEach { it() }
                }
            """.trimIndent(),
            "PublishedReceiver" to "val token = { escaped = this }.also { saved = it }",
            "MemberMapped" to "private val actions = listOf({ publish() }); val token = actions.map { it() }",
            "MemberReadTwice" to """
                private val delayed = lazy { publish(); 1 }
                val token = if (delayed === delayed) delayed.value else 0
            """.trimIndent(),
            "RegisteredObject" to "val token = register(object : Listener { override fun on() { publish() } })",
            "ObjectCall" to "val token = object { fun go(): Int { publish(); return 1 } }.go()",
            "SamCall" to "val token = Action { publish() }.go()",
            "LocalClassCall" to "val token = run { class Local { fun go() = publish() }; Local().go() }",
            "RegisteredLocalClass" to """
                val token = run {
                    class Local : Listener { override fun on() { publish() } }
                    register(Local())
                }
            """.trimIndent(),
            "InfixCall" to "val token = 1 then { publish() }",
            "MemberLazy" to "private val delayed = lazy { publish(); 1 }; val token = delayed.value",
            "LocalLazy" to "val token = run { val value by lazy { publish(); 1 }; value }",
            "ResultUnwrap" to "val token = Result.success({ publish() }).getOrThrow().invoke()",
            "LocalDefault" to """
                val token = run {
                    fun helper(x: Int = publish()) = x
                    helper()
                }
            """.trimIndent(),
            "LocalClassDefault" to "val token = run { class Local(val x: Int = publish()); Local().x }",
            "SecondDefaultOmitted" to """
                val token = run {
                    fun helper(x: Int = 0, y: Int = publish()) = x + y
                    helper(0)
                }
            """.trimIndent(),
            "ReferencedDefault" to """
                val token = run {
                    fun helper(x: Int = publish()) = x
                    val call: () -> Int = ::helper
                    call()
                }
            """.trimIndent(),
            "InheritedDefault" to """
                val token = run {
                    open class Base {
                        open fun go(x: Int = publish()) = x
                    }
                    class Derived : Base() {
                        override fun go(x: Int) = x
                    }
                    Derived().go()
                }
            """.trimIndent(),
            "ConstructedInit" to """
                val token = run {
                    class Local {
                        init { publish() }
                    }
                    Local()
                }
            """.trimIndent(),
            "ConstructedProperty" to """
                val token = run {
                    class Local {
                        val y = publish()
                    }
                    Local()
                }
            """.trimIndent(),
            "ConstructedSecondary" to """
                val token = run {
                    class Local {
                        constructor() { publish() }
                    }
                    Local()
                }
            """.trimIndent(),
            "SecondaryDelegation" to """
                val token = run {
                    class Local(val x: Int) {
                        constructor() : this(publish())
                    }
                    Local()
                }
            """.trimIndent(),
            "LocalSuperclass" to """
                val token = run {
                    open class Base {
                        init { publish() }
                    }
                    class Derived : Base()
                    Derived()
                }
            """.trimIndent(),
            "SecondarySuper" to """
                val token = run {
                    open class Base {
                        init { publish() }
                    }
                    class Derived : Base {
                        constructor() : super()
                    }
                    Derived()
                }
            """.trimIndent(),
            "ObjectOfLocalClass" to """
                val token = run {
                    open class Base {
                        init { publish() }
                    }
                    object : Base() {}
                }
            """.trimIndent(),
            "InvokedConstructorReference" to """
                val token = run {
                    class Local(val x: Int) {
                        init { publish() }
                    }
                    val make = ::Local
                    make(1)
                }
            """.trimIndent(),
            "LocalGetter" to """
                val token = run {
                    class Local {
                        val y: Int get() = publish()
                    }
                    Local().y
                }
            """.trimIndent(),
            "NestedConstruction" to """
                val token = run {
                    class First {
                        init {
                            class Second {
                                init { publish() }
                            }
                            Second()
                        }
                    }
                    First()
                }
            """.trimIndent(),
            "StoredObject" to "val token = object { fun go() { writer = {} } }",
            "StoredListener" to "val token = object : Listener { override fun on() { writer = {} } }",
            "StoredSam" to "val token = Action { writer = {}; 1 }",
            "UnusedLocalClass" to "val token = run { class Local { fun go() { writer = {} } }; 1 }",
            "StoredLocalClass" to """
                val token = run {
                    class Local : Listener { override fun on() { writer = {} } }
                    Local()
                }
            """.trimIndent(),
            "StoredPair" to "val token = 1 to { writer = {} }",
            "PassiveSize" to "val token = listOf({ writer = {} }).size",
            "MemberPassiveSize" to "private val actions = listOf({ writer = {} }); val token = actions.size",
            "PassedDefault" to """
                val token = run {
                    fun helper(x: Int = publish()) = x
                    helper(0)
                }
            """.trimIndent(),
            "NamedPassedDefault" to """
                val token = run {
                    fun helper(x: Int = publish()) = x
                    helper(x = 0)
                }
            """.trimIndent(),
            "UnusedInit" to """
                val token = run {
                    class Local {
                        init { publish() }
                    }
                    1
                }
            """.trimIndent(),
            "UnusedProperty" to """
                val token = run {
                    class Local {
                        val y = publish()
                    }
                    1
                }
            """.trimIndent(),
            "UnusedSecondary" to """
                val token = run {
                    class Local {
                        constructor() { publish() }
                    }
                    1
                }
            """.trimIndent(),
            "UnusedPrimaryDefault" to """
                val token = run {
                    class Local(val x: Int = publish())
                    1
                }
            """.trimIndent(),
            "UnselectedSecondary" to """
                val token = run {
                    class Local {
                        constructor()
                        constructor(x: Int) { publish() }
                    }
                    Local()
                }
            """.trimIndent(),
            "PassedPrimaryDefault" to """
                val token = run {
                    class Local(val x: Int = publish())
                    Local(0)
                }
            """.trimIndent(),
            "StoredConstructorReference" to """
                val token = run {
                    class Local(val x: Int) {
                        init { publish() }
                    }
                    ::Local
                }
            """.trimIndent(),
        )
        val fixtures = cases.entries.joinToString("\n") { (name, members) ->
            """
            |class $name(var writer: (Int) -> Unit = { initial -> println(initial) }) {
            |    fun publish(): Int { escaped = this; return 1 }
            |${members.prependIndent("    ")}
            |}
            |fun ${name.replaceFirstChar(Char::lowercase)}() = $name().apply { writer(0) }
            """.trimMargin()
        }
        val code = """
            |var escaped: Any? = null
            |var saved: () -> Unit = {}
            |interface Listener { fun on() }
            |fun register(listener: Listener) = 1
            |fun interface Action { fun go(): Int }
            |infix fun Int.then(action: () -> Int) = action()
            |$fixtures
        """.trimMargin()
        val fresh = setOf(
            "StoredObject", "StoredListener", "StoredSam", "UnusedLocalClass", "StoredLocalClass", "StoredPair",
            "PassiveSize", "MemberPassiveSize", "PassedDefault", "NamedPassedDefault", "UnusedInit", "UnusedProperty",
            "UnusedSecondary", "UnusedPrimaryDefault", "UnselectedSecondary", "PassedPrimaryDefault",
            "StoredConstructorReference",
        )
        registrationParameters(code, "writer") shouldBe cases.keys.associate { name ->
            name.replaceFirstChar(Char::lowercase) to setOf("initial").takeIf { name in fresh }
        }
    }

    @Test
    fun `analyzes a long chain of member reads without deep recursion`() {
        val length = 4000
        val chain = (1..length).joinToString("\n") { "    private val b$it = b${it - 1} + 1" }
        val code = """
            |class Chained(var writer: (Int) -> Unit = { initial -> println(initial) }) {
            |    private val b0 = 1
            |$chain
            |    val token = b$length
            |}
            |fun chained() = Chained().apply { writer(0) }
        """.trimMargin()
        // Type resolution of the long snippet is not part of the analysis being timed.
        val file = compileContentForTest(code)
        val context = env.getContextForPaths(listOf(file))
        assertTimeoutPreemptively(Duration.ofSeconds(10)) {
            registrationParameters(file, context, "writer") shouldBe mapOf("chained" to setOf("initial"))
        }
    }

    @Test
    fun `sees delegate and superclass constructor calls in object literals`() {
        val cases = linkedMapOf(
            "anonymousGetValue" to "println(object { val element by Read() }.element)",
            "anonymousProvideDelegate" to "println(object { val element by Provided() })",
            "innerSuperclass" to "println(object : Registry.Inner() {})",
            "ordinary" to "println(object { val element = 1 }.element)",
        )
        val fixtures = cases.entries.joinToString("\n") { (name, step) ->
            "fun $name() = Registry().apply { writer = { replaced -> println(replaced) }; $step; writer(0) }"
        }
        val code = """
            import kotlin.reflect.KProperty

            class Read
            class Written
            class Provided
            class Registry(var writer: (Int) -> Unit = {}) {
                open inner class Inner { init { writer = {} } }
                operator fun Read.getValue(owner: Any?, property: KProperty<*>): Int { writer = {}; return 0 }
                operator fun Written.getValue(owner: Any?, property: KProperty<*>): Int = 0
                operator fun Provided.provideDelegate(owner: Any?, property: KProperty<*>): Written {
                    writer = {}
                    return Written()
                }
            }
            $fixtures
        """.trimIndent()
        registrationParameters(code, "writer") shouldBe cases.keys.associateWith { name ->
            setOf("replaced").takeIf { name == "ordinary" }
        }
    }

    @Test
    fun `separates constructed receivers and accessed delegate operations`() {
        val code = """
            import kotlin.reflect.KProperty

            class Other { val label: Int get() = 1 }
            fun Other.length(): Int = 1
            class Delegate
            class Registry(var writer: (Int) -> Unit = { initial -> println(initial) }) {
                val unrelated = with(Other()) { listOf(length(), label) }
                var value = 0
                    get() = error("getter did not run")
                val assignment = run { value = 1 }
                val label = ::value.name
                open inner class Inner { init { writer = {} } }
                operator fun Delegate.getValue(owner: Any?, property: KProperty<*>): Int = 0
                operator fun Delegate.setValue(owner: Any?, property: KProperty<*>, value: Int) { writer = {} }
            }

            fun fresh() = Registry().apply { writer(0) }
            fun readOnly() = Registry().apply {
                writer = { replaced -> println(replaced) }
                println(object { var element by Delegate() }.element)
                writer(0)
            }
            fun writeDelegate() = Registry().apply {
                writer = { replaced -> println(replaced) }
                object { var element by Delegate() }.element = 1
                writer(0)
            }
            fun dormant() = Registry().apply {
                writer = { replaced -> println(replaced) }
                class Local : Registry.Inner()
                writer(0)
            }
            fun constructed() = Registry().apply {
                writer = { replaced -> println(replaced) }
                open class Local : Registry.Inner()
                class Child : Local()
                Child()
                writer(0)
            }
        """.trimIndent()
        registrationParameters(code, "writer") shouldBe mapOf(
            "fresh" to setOf("initial"),
            "readOnly" to setOf("replaced"),
            "writeDelegate" to null,
            "dormant" to setOf("replaced"),
            "constructed" to null,
        )
    }

    @Test
    fun `sees local classes constructed through references and secondary constructors`() {
        val cases = linkedMapOf(
            "referenced" to "class Child : Local(); val make = ::Child; make()",
            "secondary" to "class Child : Local { constructor() : super() }; Child()",
            "implicitSecondary" to "class Child : Local { constructor() }; Child()",
            "dormant" to "class Child : Local { constructor() : super() }",
            "dormantReference" to "class Child : Local(); val make = ::Child",
            "referenceName" to "class Child : Local(); println((::Child).name)",
            "dormantContainer" to "class Child : Local(); val constructors = listOf(::Child)",
        )
        val fixtures = cases.entries.joinToString("\n") { (name, step) ->
            """
            fun $name() = Registry().apply {
                writer = { replaced -> println(replaced) }
                open class Local : Registry.Inner()
                $step
                writer(0)
            }
            """.trimIndent()
        }
        val code = """
            class Registry(var writer: (Int) -> Unit = { initial -> println(initial) }) {
                open inner class Inner { init { writer = {} } }
            }
            $fixtures
        """.trimIndent()
        registrationParameters(code, "writer") shouldBe cases.keys.associateWith { name ->
            setOf("replaced").takeIf { name in setOf("dormant", "dormantReference", "referenceName", "dormantContainer") }
        }
    }

    @Test
    fun `sees delegate calls on members of generic local classes`() {
        val cases = linkedMapOf(
            "generic" to "class Box<T> { val element by Read() }; println(Box<Int>().element)",
            "plain" to "class Box { val element by Read() }; println(Box().element)",
            "ordinary" to "class Box { val element = 1 }; println(Box().element)",
            "dormantGeneric" to "class Box<T> { val element by Read() }; val unused = { Box<Int>().element }",
            "invokedGeneric" to "class Box<T> { val element by Read() }; val read = { Box<Int>().element }; println(read())",
            "genericSetter" to "class Box<T> { var element by Read() }; Box<Int>().element = 1",
            "referenceDiscarded" to "class Box { val element by Read() }; val make = ::Box; make()",
            "referenceOrdinary" to "class Box { val element by Read(); val ordinary = 1 }; val make = ::Box; println(make().ordinary)",
            "referenceRead" to """
                class Box { val element by Read() }
                val make = ::Box
                val alias = make
                println(alias.invoke().element)
            """.trimIndent(),
            "referenceEscapes" to "class Box { val element by Read() }; val make = ::Box; escaped = make()",
        )
        val fixtures = cases.entries.joinToString("\n") { (name, step) ->
            "fun $name() = Registry().apply { writer = { replaced -> println(replaced) }; $step; writer(0) }"
        }
        val code = """
            import kotlin.reflect.KProperty

            class Read
            class Registry(var writer: (Int) -> Unit = {}) {
                operator fun Read.getValue(owner: Any?, property: KProperty<*>): Int { writer = {}; return 0 }
                operator fun Read.setValue(owner: Any?, property: KProperty<*>, value: Int) { writer = {} }
            }
            var escaped: Any? = null
            $fixtures
        """.trimIndent()
        registrationParameters(code, "writer") shouldBe cases.keys.associateWith { name ->
            setOf("replaced").takeIf { name in setOf("ordinary", "dormantGeneric", "referenceDiscarded", "referenceOrdinary") }
        }
    }

    private fun publishedWriters(code: String): Map<String, Boolean> {
        val file = compileContentForTest(code)
        val context = env.getContextForPaths(listOf(file))
        val settings = env.configuration.languageVersionSettings
        val saved = file.collectDescendantsOfType<KtLambdaExpression>().filter { lambda ->
            lambda.text in setOf("{ writer = {} }", "{ backup = writer; writer = {} }")
        }.map { PseudocodeUtil.generatePseudocode(it.functionLiteral, context, settings) }
        return file.declarations.filterIsInstance<KtNamedFunction>().associate { function ->
            val root = PseudocodeUtil.generatePseudocode(function, context, settings)
            val bodies = (root.localBodies() + saved.flatMap { it.localBodies() }).toSet()
            val instructions = bodies.flatMap { it.instructions }.filterIsInstance<KtElementInstruction>()
            val sites = LocalCallbackSites(
                root = root,
                bodies = bodies,
                instructions = instructions,
                context = context,
                sourceSchedules = CallbackSchedules(),
                schedules = CallbackSchedules(),
                definitions = { it.stableInitializer(context)?.let(::listOf) },
                collectionContents = { null },
            )
            val target = instructions.filterIsInstance<WriteValueInstruction>().single {
                it.element.text.startsWith("writer = { action =")
            }
            checkNotNull(function.name) to sites.registrations.canPublish(target)
        }
    }

    private fun Pseudocode.localBodies(): List<Pseudocode> =
        listOf(this) + localDeclarations.flatMap { it.body.localBodies() }

    private fun registrationParameters(code: String, callee: String): Map<String, Set<String>?> {
        val file = compileContentForTest(code)
        return registrationParameters(file, env.getContextForPaths(listOf(file)), callee)
    }

    private fun registrationParameters(
        file: KtFile,
        context: BindingContext,
        callee: String,
    ): Map<String, Set<String>?> {
        val flow = LocalControlFlow(context, env.configuration.languageVersionSettings)
        // Helper functions without a read of the callee are not cases.
        return file.declarations.filterIsInstance<KtNamedFunction>().mapNotNull { function ->
            val call = function.collectDescendantsOfType<KtCallExpression>()
                .filter { it.calleeExpression?.text == callee }
                .also { check(it.size <= 1) }
                .singleOrNull()
            val read = call?.calleeExpression as? KtNameReferenceExpression
            read?.let { checkNotNull(function.name) to flow.registrationRead(it)?.parameters() }
        }.toMap()
    }

    private fun RegistrationRead.parameters(): Set<String> = values.flatMap { expression ->
        expression.collectDescendantsOfType<KtParameter>().mapNotNull { it.name }
    }.toSet()
}
