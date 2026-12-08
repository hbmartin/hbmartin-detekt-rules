package me.haroldmartin.detektrules

import io.github.detekt.test.utils.compileContentForTest
import io.gitlab.arturbosch.detekt.rules.KotlinCoreEnvironmentTest
import io.gitlab.arturbosch.detekt.test.TestConfig
import io.gitlab.arturbosch.detekt.test.compileAndLintWithContext
import io.gitlab.arturbosch.detekt.test.getContextForPaths
import io.kotest.matchers.shouldBe
import org.jetbrains.kotlin.cfg.pseudocode.Pseudocode
import org.jetbrains.kotlin.cfg.pseudocode.PseudocodeUtil
import org.jetbrains.kotlin.cfg.pseudocode.instructions.KtElementInstruction
import org.jetbrains.kotlin.cfg.pseudocode.instructions.eval.WriteValueInstruction
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreEnvironment
import org.jetbrains.kotlin.config.languageVersionSettings
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtSafeQualifiedExpression
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.resolve.BindingContext
import org.junit.jupiter.api.Test

@KotlinCoreEnvironmentTest
internal class CallbackPublicationReviewTest(private val env: KotlinCoreEnvironment) {
    @Test
    fun `tracks aliases prior writers transitive registrations and literal branches`() {
        val code = """
        class Registry<T>(var handler: T? = null, var reader: (() -> Unit)? = null,
            var writer: (() -> Unit)? = null, var backup: (() -> Unit)? = null,
            var outer: (() -> Unit)? = null, var inner: (() -> Unit)? = null)
        fun copied() = Registry<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { beforeCopy: MutableList<Int> -> beforeCopy.clear() }
            writer = { cb = { fromBackup: MutableList<Int> -> fromBackup.clear() } }
            backup = writer
            writer = null
            reader = { handler = cb }
        }
        fun earlierAtDetachedEntry() = Registry<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { beforeOuter: MutableList<Int> -> beforeOuter.clear() }
            writer = { cb = { fromWriter: MutableList<Int> -> fromWriter.clear() } }
            outer = {
                cb = { resetInOuter: MutableList<Int> -> resetInOuter.clear() }
                inner = { handler = cb }
            }
        }
        fun earlierInstaller() = Registry<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { beforeInstall: MutableList<Int> -> beforeInstall.clear() }
            outer = { writer = { cb = { fromInstalledWriter: MutableList<Int> -> fromInstalledWriter.clear() } } }
            reader = { handler = cb }
        }
        fun unreachableForLiteral() = Registry<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { beforeLiteral: MutableList<Int> -> beforeLiteral.clear() }
            sequenceOf(1).mapTo(mutableListOf<Int>()) {
                if (it == 2) writer = { cb = { impossibleWriter: MutableList<Int> -> impossibleWriter.clear() } }
                it
            }
            reader = { handler = cb }
        }

        fun allCopiesCleared() = Registry<(MutableList<Int>) -> Unit>().apply {
            var cb: (MutableList<Int>) -> Unit = { kept: MutableList<Int> -> kept.clear() }
            writer = { cb = { noLongerRetained: MutableList<Int> -> noLongerRetained.clear() } }
            backup = writer
            writer = null
            backup = null
            reader = { handler = cb }
        }
        """
        names(code) shouldBe listOf(
            "beforeCopy",
            "fromBackup",
            "fromWriter",
            "resetInOuter",
            "beforeInstall",
            "fromInstalledWriter",
            "beforeLiteral",
            "kept",
        )
    }

    @Test
    fun `carries registrations through snapshots packaging and detached overwrites`() {
        val code = """
        class Registry<T>(var handler: T? = null, var writer: (() -> Unit)? = null, var backup: (() -> Unit)? = null,
            var reader: (() -> Unit)? = null, var outer: (() -> Unit)? = null, var actions: List<() -> Unit> = emptyList(),
            var pair: Pair<(() -> Unit)?, Int>? = null) {
            val benign by lazy { 0 }
        }
        fun packed() = Registry<(MutableList<Int>) -> Unit>().apply {
            var current: (MutableList<Int>) -> Unit = {}
            writer = { current = { inList: MutableList<Int> -> inList.clear() } }
            actions = listOfNotNull(writer)
            writer = null
            writer = { current = { inPair: MutableList<Int> -> inPair.clear() } }
            pair = writer to 1
            writer = null
            reader = { handler = current }
        }
        fun copied(flag: Boolean) = Registry<(MutableList<Int>) -> Unit>().apply {
            var current: (MutableList<Int>) -> Unit = {}
            writer = { current = { savedLocally: MutableList<Int> -> savedLocally.clear() } }
            val saved = writer
            writer = null
            backup = if (flag) saved ?: {} else null
            reader = { handler = current }
        }
        fun detached() = Registry<(MutableList<Int>) -> Unit>().apply {
            var current: (MutableList<Int>) -> Unit = {}
            outer = {
                writer = { current = { replaced: MutableList<Int> -> replaced.clear() } }
                writer = { current = { survived: MutableList<Int> -> survived.clear() } }
            }
            reader = { handler = current }
        }
        fun unused() = Registry<(MutableList<Int>) -> Unit>().apply {
            var current: (MutableList<Int>) -> Unit = {}
            writer = { current = { unusedCopy: MutableList<Int> -> unusedCopy.clear() } }
            val unused = writer
            writer = null
            reader = { handler = current }
        }
        fun invoked() = Registry<(MutableList<Int>) -> Unit>().apply {
            var current: (MutableList<Int>) -> Unit = {}
            writer = { current = { beforeClear: MutableList<Int> -> beforeClear.clear() } }
            writer?.invoke()
            writer = null
            reader = { handler = current }
        }
        fun invokesThenOverwritesLocal() = Registry<(MutableList<Int>) -> Unit>().apply {
            var current: (MutableList<Int>) -> Unit = {}
            writer = { current = { ranBeforeReset: MutableList<Int> -> ranBeforeReset.clear() } }
            writer?.invoke()
            writer = null
            current = { afterReset: MutableList<Int> -> afterReset.clear() }
            reader = { handler = current }
        }
        """
        names(code) shouldBe listOf("inList", "inPair", "savedLocally", "survived", "beforeClear", "afterReset")
    }

    @Test
    fun `specializes registration effects for each emitted element`() {
        listOf("onEach" to "", "map" to "it").forEach { (stage, result) ->
            val cases = mapOf(1 to "impossibleWriter", 2 to "possibleWriter")
            val functions = cases.entries.joinToString("\n") { (element, parameter) ->
                """
                fun example$element() = Registry<(MutableList<Int>) -> Unit>().apply {
                    var current: (MutableList<Int>) -> Unit = {}
                    writer = {}
                    sequenceOf($element).$stage {
                        if (it == 2) writer = { current = { $parameter: MutableList<Int> -> $parameter.clear() } }
                        $result
                    }.toList()
                    writer?.invoke()
                    writer = null
                    reader = { handler = current }
                }
                """.trimIndent()
            }
            val declaration = """
                class Registry<T>(var handler: T? = null, var writer: (() -> Unit)? = null,
                    var reader: (() -> Unit)? = null)
            """.trimIndent()
            names("$declaration\n$functions") shouldBe listOf("possibleWriter")
        }
    }

    @Test
    fun `reads slot effects from synchronous helpers`() {
        val code = """
            class Registry<T>(var handler: T? = null, var writer: (() -> Unit)? = null,
                var reader: (() -> Unit)? = null)
            fun install() = Registry<(MutableList<Int>) -> Unit>().apply {
                var current: (MutableList<Int>) -> Unit = {}
                fun register() { writer = { current = { installed: MutableList<Int> -> installed.clear() } } }
                register()
                writer?.invoke()
                writer = null
                reader = { handler = current }
            }
            fun clear(flag: Boolean) = Registry<(MutableList<Int>) -> Unit>().apply {
                var current: (MutableList<Int>) -> Unit = {}
                fun clearWriter() { writer = null }
                writer = { current = { cleared: MutableList<Int> -> cleared.clear() } }
                clearWriter()
                writer?.invoke()
                writer = { current = { maybeCleared: MutableList<Int> -> maybeCleared.clear() } }
                if (flag) clearWriter()
                writer?.invoke()
                writer = null
                reader = { handler = current }
            }
        """
        names(code) shouldBe listOf("installed", "maybeCleared")
    }

    @Test
    fun `reads retained registrations after the owner finishes`() {
        val reads = registrationReads(
            """
            class Registry(var writer: (Int) -> Unit = { initial -> println(initial) }, var reader: () -> Unit = {})
            fun retained() = Registry().apply {
                writer = { replaced -> println(replaced) }
                reader = { writer(0) }
                writer = { retained -> println(retained) }
            }
            fun retainedOnOneBranch(flag: Boolean) = Registry().apply {
                if (flag) {
                    reader = { writer(0) }
                    writer = { matchingPath -> println(matchingPath) }
                } else {
                    writer = { otherPath -> println(otherPath) }
                }
            }
            fun called() = Registry().apply {
                writer = { called -> println(called) }
                writer(0)
                writer = { tooLate -> println(tooLate) }
            }
            """,
        )
        reads.getValue("retained")?.parameterNames() shouldBe listOf("retained")
        reads.getValue("retainedOnOneBranch")?.parameterNames() shouldBe listOf("matchingPath")
        reads.getValue("called")?.parameterNames() shouldBe listOf("called")
    }

    @Test
    fun `joins an activated writer without restoring overwritten synchronous values`() {
        val reads = registrationReads(
            """
            class Registry(var writer: (Int) -> Unit = { initial -> println(initial) })
            var saved: () -> Unit = {}
            fun retain(block: () -> Unit) { saved = block }
            fun trigger() { saved() }
            fun active() = Registry().apply {
                writer = { replaced -> println(replaced) }
                retain { writer = { detached -> println(detached) } }
                writer = { synchronous -> println(synchronous) }
                trigger()
                writer(0)
            }
            fun inactive() = Registry().apply {
                writer = { synchronous -> println(synchronous) }
                writer(0)
                retain { writer = { tooLate -> println(tooLate) } }
            }
            """,
        )
        reads.getValue("active")?.parameterNames()?.toSet() shouldBe setOf("synchronous", "detached")
        reads.getValue("inactive")?.parameterNames() shouldBe listOf("synchronous")
    }

    @Test
    fun `models writes by saved and inline standard scope callbacks`() {
        val reads = registrationReads(
            """
            class Registry(var writer: (Int) -> Unit = { initial -> println(initial) })
            val sharedConfigure: Registry.() -> Unit = { writer = { fromShared -> println(fromShared) } }
            fun externalApply() = Registry().apply {
                writer = { replaced -> println(replaced) }
                apply(sharedConfigure)
                writer(0)
            }
            fun savedRun() = Registry().apply {
                writer = { replaced -> println(replaced) }
                val configure = { writer = { fromRun -> println(fromRun) } }
                run(configure)
                writer(0)
            }
            fun savedApply() = Registry().apply {
                writer = { replaced -> println(replaced) }
                val configure: Registry.() -> Unit = { writer = { fromApply -> println(fromApply) } }
                apply(configure)
                writer(0)
            }
            fun savedCatch() = Registry().apply {
                writer = { replaced -> println(replaced) }
                val configure: Registry.() -> Unit = { writer = { fromSavedCatch -> println(fromSavedCatch) } }
                runCatching(configure)
                writer(0)
            }
            fun inlineCatch() = Registry().apply {
                writer = { replaced -> println(replaced) }
                runCatching { writer = { fromInlineCatch -> println(fromInlineCatch) } }
                writer(0)
            }
            """,
        )
        reads.getValue("externalApply")?.parameterNames() shouldBe listOf("fromShared")
        reads.getValue("savedRun")?.parameterNames() shouldBe listOf("fromRun")
        reads.getValue("savedApply")?.parameterNames() shouldBe listOf("fromApply")
        reads.getValue("savedCatch")?.parameterNames() shouldBe listOf("fromSavedCatch")
        reads.getValue("inlineCatch")?.parameterNames() shouldBe listOf("fromInlineCatch")
    }

    @Test
    fun `invalidates private registration tracking when a captured initializer executes`() {
        val reads = registrationReads(
            """
            class Registry(var writer: (Int) -> Unit = { initial -> println(initial) }) {
                val resetter = { reset() }
                val benign = { Unit }
                private fun reset() { writer = { reset -> println(reset) } }
            }
            fun invokesCapture() = Registry().apply {
                writer = { old -> println(old) }
                resetter()
                writer(0)
            }
            fun invokesSavedCapture() = Registry().apply {
                writer = { old -> println(old) }
                val callback = resetter
                runCatching(callback)
                writer(0)
            }
            fun preservesPrivate() = Registry().apply {
                writer = { current -> println(current) }
                val unused = resetter
                benign()
                writer(0)
            }
            """,
        )
        reads.getValue("invokesCapture") shouldBe null
        reads.getValue("invokesSavedCapture") shouldBe null
        reads.getValue("preservesPrivate")?.parameterNames() shouldBe listOf("current")
    }

    @Test
    fun `records the writer slot as the source of braced and unbraced copies`() {
        val file = compileContentForTest(
            """
            class Registry(var writer: (() -> Unit)? = null, var backup: (() -> Unit)? = null)
            fun example(flag: Boolean) = Registry().apply {
                writer = {}
                backup = if (flag) { writer } else null
                backup = when (flag) { true -> { writer }; false -> null }
                backup = if (flag) writer else null
            }
            """,
        )
        val owner = file.declarations.filterIsInstance<KtNamedFunction>().single()
        val context = env.getContextForPaths(listOf(file))
        val root = PseudocodeUtil.generatePseudocode(owner, context, env.configuration.languageVersionSettings)
        val instructions = root.allBodies().flatMap { it.instructions }
        val registration = CallbackRegistrations(
            instructions = instructions,
            bindingContext = context,
            entries = emptyMap(),
            escapes = emptyMap(),
            calls = emptyMap(),
        )
        val copies = instructions.filterIsInstance<WriteValueInstruction>().filter {
            (it.element as? KtBinaryExpression)?.left?.text == "backup"
        }.map { write ->
            registration.copyAt(write)?.sources?.filterIsInstance<CallbackSlot>()?.map { it.property.name.asString() }
        }
        copies shouldBe List(3) { listOf("writer") }
    }

    @Test
    fun `uses callable adaptation and indexed element slots for reaching registrations`() {
        val reference = "sequenceOf(1).onEach(::register)"
        val cases = listOf(
            Triple("flag == 2", reference, "defaultFlag"),
            Triple("value == 2", reference, "unreachableValue"),
            Triple("value == 1", reference, "emittedValue"),
            Triple("value == 2", "sequenceOf(1).mapIndexed(::register)", "wrongIndexedValue"),
            Triple("value == 1", "sequenceOf(1).mapIndexed(::register)", "viaIndexed"),
        )
        val declaration = """
            class Registry<T>(var handler: T? = null, var writer: (() -> Unit)? = null,
                var reader: (() -> Unit)? = null)
        """.trimIndent()
        val functions = cases.joinToString("\n") { (condition, pipeline, callback) ->
            val index = if ("mapIndexed" in pipeline) "index: Int, " else ""
            """
            fun example$callback() = Registry<(MutableList<Int>) -> Unit>().apply {
                var current: (MutableList<Int>) -> Unit = {}
                writer = {}
                fun register(${index}value: Int, flag: Int = 2) {
                    if ($condition) writer = { current = { $callback: MutableList<Int> -> $callback.clear() } }
                }
                $pipeline.toList()
                writer?.invoke()
                writer = null
                reader = { handler = current }
            }
            """.trimIndent()
        }
        val code = "$declaration\n$functions"
        val expected = listOf("defaultFlag", "emittedValue", "viaIndexed")
        names(code) shouldBe expected
        val file = compileContentForTest(code)
        val context = env.getContextForPaths(listOf(file))
        file.declarations.filterIsInstance<KtNamedFunction>().flatMap { writerParameters(it, context) } shouldBe expected
    }


    @Test
    fun `uses the element parameter of indexed sequence stages for reaching registrations`() {
        val stages = mapOf("filterIndexed" to "true", "onEachIndexed" to "Unit")
        val declaration = """
            class Registry<T>(var handler: T? = null, var writer: (() -> Unit)? = null,
                var reader: (() -> Unit)? = null)
        """.trimIndent()
        val cases = stages.entries.joinToString("\n") { (stage, result) ->
            """
            fun example$stage() = Registry<(MutableList<Int>) -> Unit>().apply {
                var current: (MutableList<Int>) -> Unit = {}
                writer = {}
                sequenceOf(7).$stage { index, value ->
                    if (index == 0) writer = { current = { $stage: MutableList<Int> -> $stage.clear() } }
                    if (value == 9) writer = { current = { dead: MutableList<Int> -> dead.clear() } }
                    $result
                }.toList()
                writer?.invoke()
                writer = null
                reader = { handler = current }
            }
            """.trimIndent()
        }
        val code = "$declaration\n$cases"
        val expected = stages.keys.toList()
        names(code) shouldBe expected
        val file = compileContentForTest(code)
        val context = env.getContextForPaths(listOf(file))
        file.declarations.filterIsInstance<KtNamedFunction>().flatMap { writerParameters(it, context) } shouldBe expected
    }

    @Test
    fun `binds accumulator stages to the incoming element`() {
        val code = """
            class Registry<T>(var handler: T? = null, var writer: (() -> Unit)? = null,
                var reader: (() -> Unit)? = null)

            fun withReference() = Registry<(MutableList<Int>) -> Unit>().apply {
                var current: (MutableList<Int>) -> Unit = {}
                writer = {}
                fun step(acc: Int, item: Int): Int {
                    if (acc == 0) writer = { current = { fold: MutableList<Int> -> fold.clear() } }
                    if (item == 8) writer = { current = { deadFold: MutableList<Int> -> deadFold.clear() } }
                    return acc + item
                }
                sequenceOf(7).runningFold(0, ::step).toList()
                writer?.invoke()
                writer = null
                reader = { handler = current }
            }

            fun withLambda() = Registry<(MutableList<Int>) -> Unit>().apply {
                var current: (MutableList<Int>) -> Unit = {}
                writer = {}
                sequenceOf(1, 7).runningReduceIndexed { index, acc, item ->
                    if (index == 1) writer = { current = { reduce: MutableList<Int> -> reduce.clear() } }
                    if (item == 8) writer = { current = { deadReduce: MutableList<Int> -> deadReduce.clear() } }
                    acc + item
                }.toList()
                writer?.invoke()
                writer = null
                reader = { handler = current }
            }
        """.trimIndent()
        names(code) shouldBe listOf("fold", "reduce")
    }

    @Test
    fun `uses known zip operands when pruning registration branches`() {
        val cases = listOf(
            Triple("1", "left == right", "equal"),
            Triple("2", "right == left", "deadUnequal"),
            Triple("2", "right != left", "unequal"),
            Triple("1", "left != right", "deadEqual"),
            Triple("unknown", "left == right", "unknownEqual"),
            Triple("unknown", "left != right", "unknownUnequal"),
            Triple("2", "right == 2", "literalRight"),
            Triple("2", "2 == left", "deadLiteralLeft"),
        )
        val declaration = """
            class Registry<T>(var handler: T? = null, var writer: (() -> Unit)? = null,
                var reader: (() -> Unit)? = null)
        """.trimIndent()
        val functions = cases.joinToString("\n") { (other, condition, callback) ->
            """
            fun example$callback(unknown: Int) = Registry<(MutableList<Int>) -> Unit>().apply {
                var current: (MutableList<Int>) -> Unit = {}
                writer = {}
                sequenceOf(1).zip(sequenceOf($other)) { left, right ->
                    if ($condition) writer = { current = { $callback: MutableList<Int> -> $callback.clear() } }
                }.toList()
                writer?.invoke()
                writer = null
                reader = { handler = current }
            }
            """.trimIndent()
        }
        val code = "$declaration\n$functions"
        val expected = listOf("equal", "unequal", "unknownEqual", "unknownUnequal", "literalRight")
        names(code) shouldBe expected
        val file = compileContentForTest(code)
        val context = env.getContextForPaths(listOf(file))
        file.declarations.filterIsInstance<KtNamedFunction>().flatMap { writerParameters(it, context) } shouldBe expected
    }

    @Test
    fun `reports an empty widened append callback after zip installs its writer`() {
        val limits = mapOf("exhaustedTail" to "", "cappedTail" to ".take(1)")
        val declaration = """
            class Registry<T>(var handler: T? = null, var writer: (() -> Unit)? = null,
                var reader: (() -> Unit)? = null)
        """.trimIndent()
        val functions = limits.entries.joinToString("\n") { (callback, suffix) ->
            """
            fun example$callback(mode: Int) = Registry<(MutableList<Int>) -> Unit>().apply {
                var current: (MutableList<Int>) -> Unit = {}
                writer = {}
                val tail = emptySequence<Int>() - sequenceOf(9).onEach { writer?.invoke() }
                ${zipAppendOperands()}
                left.zip(right).zip(sequenceOf(100, 101)) { _, _ ->
                    writer = { current = { $callback: MutableList<Int> -> $callback.clear() } }
                }$suffix.toList()
                writer = null
                reader = { handler = current }
            }
            """.trimIndent()
        }
        names("$declaration\n$functions") shouldBe listOf("exhaustedTail")
    }

    @Test
    fun `stops after the first zip result only for predicate-free first terminals`() {
        val terminals = linkedMapOf(
            "first" to "first()",
            "firstOrNull" to "firstOrNull()",
            "explicitLimit" to "take(1).toList()",
            "exhaustive" to "toList()",
            "predicate" to "first { it.first == 4 }",
            "predicateOrNull" to "firstOrNull { it.first == 4 }",
        )
        val declaration = "class Registry<T>(var handler: T? = null)"
        val fixtures = terminals.entries.joinToString("\n") { (name, terminal) ->
            """
            fun ${name}Result() = Registry<(MutableList<Int>) -> Unit>().apply {
                var current: (MutableList<Int>) -> Unit = { _: List<Int> -> }
                val first = sequenceOf(1).onEach {
                    current = { ${name}Early: MutableList<Int> -> ${name}Early.clear() }
                }
                val last = sequenceOf(2).onEach {
                    current = { ${name}Late: MutableList<Int> -> ${name}Late.clear() }
                }
                sequenceOf(3, 4).zip(first + last).$terminal
                handler = current
            }
            """.trimIndent()
        }
        names("$declaration\n$fixtures") shouldBe listOf(
            "firstEarly",
            "firstOrNullEarly",
            "explicitLimitEarly",
            "exhaustiveLate",
            "predicateLate",
            "predicateOrNullLate",
        )
    }

    @Test
    fun `preserves unresolved and opaque output together in widened zip projections`() {
        val positions = (1..40).joinToString()
        val fixture = """
            fun first() = Unit
            fun opaque() = kotlin.random.Random.nextBoolean()

            fun project(flag: Boolean, other: Sequence<IndexedValue<() -> Unit>>) {
                val source = if (flag) sequenceOf(::first).withIndex() else other
                val copy = source.toMutableList()
                val right = sequenceOf($positions).filter { opaque() }
                val original = copy
                val wide = copy.asSequence().zip(right) { left, _ -> left }.toList()
                val narrow = copy.asSequence().zip(sequenceOf(1)) { left, _ -> left }.toList()
                val unresolved = other.zip(right) { left, _ -> left }.toList()
                val opaqueOnly = sequenceOf(::first).withIndex().zip(right) { left, _ -> left }.toList()
                val literal = copy.asSequence().zip(right) { _, _ -> 7 }.toList()
            }
        """.trimIndent()
        val file = compileContentForTest(fixture)
        val context = env.getContextForPaths(listOf(file))
        // The copy is never mutated. Its seed isolates materialization from local callback path indexing.
        val sources = CallbackSources(context, CallbackSchedules(), collectionContents = { it.seed }) { read ->
            read.stableInitializer(context)?.let(::listOf)
        }
        val flags = mapOf(
            "original" to (true to true),
            "wide" to (true to true),
            "narrow" to (true to true),
            "unresolved" to (true to false),
            "opaqueOnly" to (false to true),
            "literal" to (false to false),
        )
        val projections = file.collectDescendantsOfType<KtProperty>()
            .filter { it.name in flags }
            .associate { declaration ->
                declaration.name to sources.collectionValues(checkNotNull(declaration.initializer))
            }
        projections.mapValues { (_, values) -> values.hasUnresolvedInput to values.hasUnknownOutput } shouldBe flags
        projections.filterKeys { it != "literal" }.values.flatMap { it.expressions } shouldBe emptyList()
        projections["literal"]?.expressions?.map { it.text } shouldBe listOf("7")
        projections.filterValues { it.nestedExpressions.isNotEmpty() }
            .mapValues { (_, values) -> values.nestedExpressions.map { it.text }.toSet() } shouldBe
            listOf("original", "wide", "narrow", "opaqueOnly").associateWith { setOf("::first") }
    }

    @Test
    fun `a widened zip operand stops checking at its own take limit`() {
        val code = """
            fun leftProbe() = Unit
            fun rightProbe() = Unit
            val element = 1
        """.trimIndent()
        val file = compileContentForTest(code)
        val context = env.getContextForPaths(listOf(file))
        val marker = file.declarations.filterIsInstance<KtNamedFunction>().associateBy { it.name }
        val expression = checkNotNull(file.declarations.filterIsInstance<KtProperty>().single().initializer)
        val schedules = CallbackSchedules<KtFunction>()
        fun operand(name: String) = SequenceZipIterator.Cursor.Candidates(
            values = listOf(ZipValue(expression)),
            check = schedules.invoke(marker.getValue(name)),
        )
        val iterator = SequenceZipIterator(
            context = context,
            schedules = schedules,
            bind = { schedule, _ -> schedule },
            summarize = { _, _, _ -> error("the operands have modeled cursors") },
            zipTransform = { _, _, _ -> error("there is no transform") },
        )
        val left = SequenceZipIterator.Cursor.Staged(
            source = operand("leftProbe"),
            step = SequenceCallbacks.Step.Take(1),
            hasEffects = true,
        )
        val probe = iterator.summarizePair(left, operand("rightProbe")).single { it.ready != null }
        probe.effects.invocations().mapNotNull { it.body.name }.toSet() shouldBe setOf("leftProbe", "rightProbe")
        val after = checkNotNull(probe.ready).after as SequenceZipIterator.Cursor.Zip
        val final = iterator.checkPair(after.left, after.right)
        final.map { it.ready } shouldBe listOf(null)
        final.flatMap { it.effects.invocations() } shouldBe emptyList()
    }

    @Test
    fun `keeps initial writers on paths that do not replace them`() {
        val code = """
            fun sink(callback: (MutableList<Int>) -> Unit) {}
            class Parameter(
                var writer: () -> Unit = { sink { fromDefault: MutableList<Int> -> fromDefault.clear() } },
            )
            class Initializer {
                var writer: () -> Unit = { sink { fromInitializer: MutableList<Int> -> fromInitializer.clear() } }
            }
            class Forwarded(initial: () -> Unit) { var writer: () -> Unit = initial }
            class Uninitialized { lateinit var writer: () -> Unit }

            fun explicit(flag: Boolean) = Parameter(
                writer = { sink { fromArgument: MutableList<Int> -> fromArgument.clear() } },
            ).apply {
                if (flag) writer = { sink { explicitBranch: MutableList<Int> -> explicitBranch.clear() } }
                writer()
            }
            fun default(flag: Boolean) = Parameter().apply {
                if (flag) writer = { sink { defaultBranch: MutableList<Int> -> defaultBranch.clear() } }
                writer()
            }
            fun initializer(flag: Boolean) = Initializer().apply {
                if (flag) writer = { sink { initializerBranch: MutableList<Int> -> initializerBranch.clear() } }
                writer()
            }
            fun forwarded() = Forwarded({ sink { fromParameter: MutableList<Int> -> fromParameter.clear() } }).apply {
                writer()
            }
            fun inline() = Parameter().apply {
                run { writer = { sink { fromInline: MutableList<Int> -> fromInline.clear() } } }
                writer()
            }
            fun unknown(flag: Boolean) = Uninitialized().apply {
                if (flag) writer = { sink { unknownBranch: MutableList<Int> -> unknownBranch.clear() } }
                writer()
            }
        """.trimIndent()
        val file = compileContentForTest(code)
        val context = env.getContextForPaths(listOf(file))
        file.declarations.filterIsInstance<KtNamedFunction>().filter { it.name != "sink" }.associate { owner ->
            val target = checkNotNull(writerRead(owner, context))
            owner.name to (target.parameterNames().toSet() to target.hasUnknown)
        } shouldBe mapOf(
            "explicit" to (setOf("fromArgument", "explicitBranch") to false),
            "default" to (setOf("fromDefault", "defaultBranch") to false),
            "initializer" to (setOf("fromInitializer", "initializerBranch") to false),
            "forwarded" to (setOf("fromParameter") to false),
            "inline" to (setOf("fromInline") to false),
            "unknown" to (setOf("unknownBranch") to true),
        )
    }

    private fun registrationReads(code: String): Map<String, RegistrationRead?> {
        val file = compileContentForTest(code)
        val context = env.getContextForPaths(listOf(file))
        val flow = LocalControlFlow(context, env.configuration.languageVersionSettings)
        return file.declarations.filterIsInstance<KtNamedFunction>().mapNotNull { owner ->
            val callee = owner.collectDescendantsOfType<KtCallExpression>().singleOrNull {
                it.calleeExpression?.text == "writer"
            }?.calleeExpression as? KtNameReferenceExpression
            callee?.let { checkNotNull(owner.name) to flow.registrationRead(it) }
        }.toMap()
    }

    private fun RegistrationRead.parameterNames(): List<String> = values.flatMap { expression ->
        expression.collectDescendantsOfType<KtParameter>().mapNotNull { it.name }
    }

    private fun writerParameters(owner: KtNamedFunction, context: BindingContext): List<String> =
        writerRead(owner, context)?.parameterNames().orEmpty()

    private fun writerRead(owner: KtNamedFunction, context: BindingContext): RegistrationRead? {
        val root = PseudocodeUtil.generatePseudocode(owner, context, env.configuration.languageVersionSettings)
        val bodies = root.allBodies()
        val sites = LocalCallbackSites(
            root = root,
            bodies = bodies,
            instructions = bodies.flatMap { it.instructions }.filterIsInstance<KtElementInstruction>(),
            context = context,
            sourceSchedules = CallbackSchedules(),
            schedules = CallbackSchedules(),
            definitions = { null },
            collectionContents = { null },
        )
        val receiver = owner.collectDescendantsOfType<KtSafeQualifiedExpression>().singleOrNull()?.receiverExpression
        val direct = owner.collectDescendantsOfType<KtCallExpression>().singleOrNull {
            it.calleeExpression?.text == "writer"
        }?.calleeExpression
        val read = checkNotNull((receiver ?: direct) as? KtNameReferenceExpression)
        return sites.registrations.targetReadAt(read)
    }

    private fun Pseudocode.allBodies(): Set<Pseudocode> = buildSet {
        val visit = DeepRecursiveFunction<Pseudocode, Unit> { body ->
            if (add(body)) body.localDeclarations.forEach { callRecursive(it.body) }
        }
        visit(this@allBodies)
    }

    private fun names(code: String): List<String?> =
        AvoidMutableCollections(TestConfig("allowPrivateAndLocal" to "true")).compileAndLintWithContext(env, code)
            .mapNotNull { (it.entity.ktElement?.parent as? KtParameter)?.name }
}
