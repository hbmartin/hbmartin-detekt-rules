package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.test.junit.KotlinCoreEnvironmentTest
import dev.detekt.test.lintWithContext
import dev.detekt.test.utils.KotlinEnvironmentContainer
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout

@KotlinCoreEnvironmentTest
internal class NoActivityContextInCallbackFlowTest(private val env: KotlinEnvironmentContainer) {
    @Test
    fun `checks a private extension at its risky callers and leaves application and unknown contexts alone`() {
        val code = """
            import android.content.Context
            import android.app.Activity
            import androidx.compose.ui.platform.LocalContext
            import kotlinx.coroutines.flow.callbackFlow
            import kotlinx.coroutines.channels.awaitClose

            private fun Context.changes() = callbackFlow<Unit> {
                registerReceiver(1, 2)
                awaitClose { unregisterReceiver(1) }
            }
            fun observe(activity: Activity, injected: Context) {
                val ui = LocalContext.current
                val alias = ui
                val app = ui.applicationContext
                alias.changes()
                activity.changes()
                activity.applicationContext.changes()
                app.changes()
                injected.changes()
            }
        """
        sites(code) shouldBe listOf("alias.changes()", "activity.changes()")
    }

    @Test
    fun `tracks a stable alias inside a helper but stops at the application context`() {
        val code = """
            import android.content.Context
            import android.app.Activity
            import kotlinx.coroutines.flow.callbackFlow

            private fun Context.risky() = callbackFlow<Unit> {
                val context = this@risky
                context.registerReceiver(1, 2)
            }
            private fun Context.safe() = callbackFlow<Unit> {
                val context = this@safe.applicationContext
                context.registerReceiver(1, 2)
            }
            fun observe(activity: Activity) {
                activity.risky()
                activity.safe()
            }
        """
        sites(code) shouldBe listOf("activity.risky()")
    }

    @Test
    fun `checks Android registrations in a resolved callbackFlow including implicit activities`() {
        val code = """
            import android.app.Activity
            import androidx.compose.ui.platform.LocalContext
            import kotlinx.coroutines.flow.callbackFlow as callbacks
            class Other { fun registerReceiver(x: Int, y: Int) = Unit }
            class Screen : Activity() {
                fun work() = callbacks<Unit> {
                    registerReceiver(1, 2)
                    this@Screen.registerReceiver(2, 3)
                    registerReceiver(null, 2)
                    applicationContext.registerReceiver(3, 4)
                    LocalContext.current.registerReceiver(4, 5)
                    LocalContext.current.applicationContext.registerReceiver(5, 6)
                    Other().registerReceiver(6, 7)
                }
                fun elsewhere() = registerReceiver(7, 8)
            }
        """
        sites(code) shouldBe listOf(
            "registerReceiver(1, 2)", "this@Screen.registerReceiver(2, 3)", "LocalContext.current.registerReceiver(4, 5)",
        )
    }

    @Test
    fun `checks registrations in nested lambdas and through ContextCompat`() {
        val code = """
            import android.app.Activity
            import android.content.Context
            import androidx.core.content.ContextCompat
            import kotlinx.coroutines.flow.callbackFlow

            class Screen : Activity() {
                fun work(injected: Context) = callbackFlow<Unit> {
                    run { registerReceiver(1, 2) }
                    with(this@Screen) { registerReceiver(2, 3) }
                    this@Screen.apply { registerReceiver(3, 4) }
                    this@Screen.let { it.registerReceiver(4, 5) }
                    registerReceiver((null), 5)
                    ContextCompat.registerReceiver(this@Screen, 6, 7, 8)
                    ContextCompat.registerReceiver(this@Screen, (null), 7, 8)
                    ContextCompat.registerReceiver(applicationContext, 8, 9, 10)
                    ContextCompat.registerReceiver(injected, 9, 10, 11)
                    injected.run { registerReceiver(10, 11) }
                    fun later() = registerReceiver(11, 12)
                }
            }
            private fun Context.nested() = callbackFlow<Unit> {
                run { ContextCompat.registerReceiver(this@nested, 12, 13, 14) }
            }
            fun observe(activity: Activity, injected: Context) {
                activity.nested()
                injected.nested()
            }
        """
        sites(code) shouldBe listOf(
            "registerReceiver(1, 2)",
            "registerReceiver(2, 3)",
            "registerReceiver(3, 4)",
            "it.registerReceiver(4, 5)",
            "ContextCompat.registerReceiver(this@Screen, 6, 7, 8)",
            "activity.nested()",
        )
    }

    @Test
    fun `follows a scope function to the context it runs on and an import alias to ContextCompat`() {
        val code = """
            import android.app.Activity
            import android.content.Context
            import androidx.compose.ui.platform.LocalContext
            import androidx.core.content.ContextCompat.registerReceiver as registerCompat
            import kotlinx.coroutines.flow.callbackFlow

            private fun Context.changes(tag: Int) = callbackFlow<Unit> { registerReceiver(tag, 1) }
            fun observe(activity: Activity, injected: Context) {
                val ui = LocalContext.current
                val app = ui.applicationContext
                callbackFlow<Unit> {
                    with(ui) { registerReceiver(2, 3) }
                    ui.run { registerReceiver(3, 4) }
                    ui.apply { this.registerReceiver(4, 5) }
                    ui.let { it.registerReceiver(5, 6) }
                    ui.also { context -> context.registerReceiver(6, 7) }
                    with(app) { registerReceiver(7, 8) }
                    app.let { it.registerReceiver(8, 9) }
                    injected.run { registerReceiver(9, 10) }
                    registerCompat(activity, 10, 11, 12)
                    registerCompat(app, 11, 12, 13)
                }
                with(ui) { changes(12) }
                with(app) { changes(13) }
            }
        """
        sites(code) shouldBe listOf(
            "registerReceiver(2, 3)",
            "registerReceiver(3, 4)",
            "this.registerReceiver(4, 5)",
            "it.registerReceiver(5, 6)",
            "context.registerReceiver(6, 7)",
            "registerCompat(activity, 10, 11, 12)",
            "changes(12)",
        )
    }

    @Test
    fun `traces implicit scope subjects and quoted registration names`() {
        val code = """
            import android.app.Activity
            import android.content.Context
            import androidx.compose.ui.platform.LocalContext
            import androidx.core.content.ContextCompat.registerReceiver as registerCompat
            import kotlinx.coroutines.flow.callbackFlow

            private fun Context.changes() = callbackFlow<Unit> {
                apply { registerReceiver(1, 2) }
            }

            fun observe(activity: Activity) {
                val ui = LocalContext.current
                val app = ui.applicationContext
                with(ui) { apply { changes() } }
                with(app) { apply { changes() } }
                callbackFlow<Unit> {
                    with(ui) {
                        apply { registerReceiver(2, 3) }
                        apply { this.registerReceiver(3, 4) }
                        let { it.registerReceiver(4, 5) }
                    }
                    with(app) { apply { registerReceiver(5, 6) } }
                    `registerCompat`(activity, 6, 7, 8)
                    `registerCompat`(app, 7, 8, 9)
                }
            }
        """
        sites(code) shouldBe listOf(
            "changes()",
            "registerReceiver(2, 3)",
            "this.registerReceiver(3, 4)",
            "it.registerReceiver(4, 5)",
            "`registerCompat`(activity, 6, 7, 8)",
        )
    }

    @Test
    fun `checks eager object construction and callbacks that run in the flow`() {
        val code = """
            import android.app.Activity
            import kotlinx.coroutines.flow.callbackFlow
            import kotlinx.coroutines.launch

            open class Holder(result: Unit)
            fun observe(activity: Activity) = callbackFlow<Unit> {
                val base = object : Holder(activity.registerReceiver(1, 2)) {}
                val owned = object {
                    val result = activity.registerReceiver(2, 3)
                    init { activity.registerReceiver(3, 4) }
                    fun deferred() = activity.registerReceiver(4, 5)
                    val delayed get() = activity.registerReceiver(5, 6)
                }
                val stored = { activity.registerReceiver(6, 7) }
                class Local { init { activity.registerReceiver(7, 8) } }
                run(fun() { activity.registerReceiver(8, 9) })
                launch { activity.registerReceiver(9, 10) }
                val sticky = object : Holder(activity.registerReceiver((null), 11)) {}
            }
        """
        sites(code) shouldBe listOf(
            "activity.registerReceiver(1, 2)",
            "activity.registerReceiver(2, 3)",
            "activity.registerReceiver(3, 4)",
            "activity.registerReceiver(8, 9)",
            "activity.registerReceiver(9, 10)",
        )
    }

    @Test
    fun `checks a callback that runs in the flow even when a default saves it`() {
        val code = """
            import android.app.Activity
            import kotlinx.coroutines.flow.callbackFlow

            var saved: () -> Unit = {}
            fun save(callback: () -> Unit) { saved = callback }
            fun runNow(callback: () -> Unit, before: Unit = save(callback)) = callback()

            fun observe(activity: Activity) = callbackFlow<Unit> {
                runNow(callback = { activity.registerReceiver(1, 2) })
            }
        """
        sites(code) shouldBe listOf("activity.registerReceiver(1, 2)")
    }

    @Test
    fun `checks known coroutine callbacks and collected flow chains`() {
        val code = """
            import android.app.Activity
            import kotlinx.coroutines.Dispatchers
            import kotlinx.coroutines.flow.Flow
            import kotlinx.coroutines.flow.callbackFlow
            import kotlinx.coroutines.flow.collectLatest
            import kotlinx.coroutines.flow.first
            import kotlinx.coroutines.flow.launchIn
            import kotlinx.coroutines.flow.onEach
            import kotlinx.coroutines.withContext

            fun observe(activity: Activity, ready: Flow<Boolean>) = callbackFlow<Unit> {
                ready.collect { activity.registerReceiver(1, 2) }
                ready.collectLatest { activity.registerReceiver(2, 3) }
                ready.first {
                    activity.registerReceiver(3, 4)
                    it
                }
                ready.onEach { activity.registerReceiver(4, 5) }.launchIn(this)
                withContext(Dispatchers.Default) { activity.registerReceiver(5, 6) }
                val stored = { activity.registerReceiver(6, 7) }
                val lazily = sequenceOf(1).map { activity.registerReceiver(7, 8) }
            }
        """
        sites(code) shouldBe (1..5).map { "activity.registerReceiver($it, ${it + 1})" }
    }

    @Test
    fun `deferred flow callbacks and lambda values stay outside callbackFlow`() {
        val code = """
            import android.app.Activity
            import kotlinx.coroutines.channels.SendChannel
            import kotlinx.coroutines.channels.awaitClose
            import kotlinx.coroutines.flow.Flow
            import kotlinx.coroutines.flow.callbackFlow
            import kotlinx.coroutines.flow.collect
            import kotlinx.coroutines.flow.flow
            import kotlinx.coroutines.flow.flowOf
            import kotlinx.coroutines.flow.map
            import kotlinx.coroutines.flow.onEach as each
            import kotlinx.coroutines.flow.take

            fun observe(activity: Activity, ready: Flow<Int>, channel: SendChannel<() -> Unit>) = callbackFlow<Unit> {
                val pending = ready.each { activity.registerReceiver(1, 2) }.take(1)
                val cold = flow { emit(activity.registerReceiver(2, 3)) }
                channel.send { activity.registerReceiver(3, 4) }
                flowOf({ activity.registerReceiver(4, 5) }).collect()
                (ready.each { activity.registerReceiver(5, 6) }).map { it + 1 }.take(1).collect()
                flow { emit(activity.registerReceiver(6, 7)) }.collect()
                awaitClose { activity.registerReceiver(7, 8) }
            }
        """
        sites(code) shouldBe (5..7).map { "activity.registerReceiver($it, ${it + 1})" }
    }

    @Test
    fun `checks the callbacks of suspend functions but not a lambda passed as a value`() {
        val code = """
            import android.app.Activity
            import kotlinx.coroutines.Dispatchers
            import kotlinx.coroutines.channels.SendChannel
            import kotlinx.coroutines.flow.callbackFlow
            import kotlinx.coroutines.invoke
            import kotlinx.coroutines.runInterruptible
            import kotlinx.coroutines.withTimeoutOrNull

            typealias Attempt = suspend () -> Unit
            interface Events : SendChannel<() -> Unit>
            interface Library {
                suspend fun retrying(times: Int, attempt: Attempt)
                suspend fun <T> offer(value: T): T
                fun later(action: () -> Unit)
            }

            fun observe(activity: Activity, events: Events, library: Library) = callbackFlow<Unit> {
                withTimeoutOrNull(1000) { activity.registerReceiver(1, 2) }
                runInterruptible { activity.registerReceiver(2, 3) }
                Dispatchers.Default { activity.registerReceiver(3, 4) }
                library.retrying(2) { activity.registerReceiver(4, 5) }
                events.send { activity.registerReceiver(5, 6) }
                library.offer { activity.registerReceiver(6, 7) }
                library.later { activity.registerReceiver(7, 8) }
            }
        """
        sites(code) shouldBe (1..4).map { "activity.registerReceiver($it, ${it + 1})" }
    }

    @Test
    fun `follows callbacks deferred into a cold flow returned by a suspend helper`() {
        val code = """
            import android.app.Activity
            import kotlinx.coroutines.flow.Flow
            import kotlinx.coroutines.flow.callbackFlow
            import kotlinx.coroutines.flow.collect
            import kotlinx.coroutines.flow.flow

            suspend fun defer(action: () -> Unit): Flow<Unit> = flow { emit(action()) }
            suspend fun deferWithBlock(action: () -> Unit): Flow<Unit> {
                return flow { emit(action()) }
            }
            suspend fun eager(action: () -> Unit): Flow<Unit> {
                action()
                return flow { emit(action()) }
            }
            suspend fun eagerDefault(action: () -> Unit, before: Unit = action()): Flow<Unit> =
                flow { emit(action()) }
            interface Deferrer {
                suspend fun defer(action: () -> Unit, before: Unit = action()): Flow<Unit>
            }
            class Implementation : Deferrer {
                override suspend fun defer(action: () -> Unit, before: Unit): Flow<Unit> = flow { emit(action()) }
            }

            fun observe(activity: Activity) = callbackFlow<Unit> {
                defer { activity.registerReceiver(1, 2) }
                val unused = deferWithBlock { activity.registerReceiver(2, 3) }
                val used = defer { activity.registerReceiver(3, 4) }
                used.collect()
                eager { activity.registerReceiver(4, 5) }
                eagerDefault(action = { activity.registerReceiver(5, 6) })
                Implementation().defer(action = { activity.registerReceiver(6, 7) })
            }
        """
        sites(code) shouldBe (3..6).map { "activity.registerReceiver($it, ${it + 1})" }
    }

    @Test
    fun `does not trust a deferring body when a delegate or an enum entry can run the callback`() {
        val code = """
            import android.app.Activity
            import kotlinx.coroutines.flow.Flow
            import kotlinx.coroutines.flow.callbackFlow
            import kotlinx.coroutines.flow.emptyFlow
            import kotlinx.coroutines.flow.flow

            interface Deferrer<T> {
                suspend fun defer(action: () -> T): Flow<T> = flow { emit(action()) }
            }
            class Plain : Deferrer<Unit>
            class Eager<T> : Deferrer<T> {
                override suspend fun defer(action: () -> T): Flow<T> {
                    action()
                    return emptyFlow()
                }
            }
            open class Delegating<T>(deferrer: Deferrer<T>) : Deferrer<T> by deferrer
            class Inheriting(deferrer: Deferrer<Unit>) : Delegating<Unit>(deferrer)
            class Overriding(deferrer: Deferrer<Unit>) : Deferrer<Unit> by deferrer {
                override suspend fun defer(action: () -> Unit): Flow<Unit> = flow { emit(action()) }
            }
            enum class Mode {
                LAZY,
                EAGER {
                    override suspend fun defer(action: () -> Unit): Flow<Unit> {
                        action()
                        return emptyFlow()
                    }
                };

                open suspend fun defer(action: () -> Unit): Flow<Unit> = flow { emit(action()) }
                suspend fun always(action: () -> Unit): Flow<Unit> = flow { emit(action()) }
            }

            fun observe(activity: Activity, mode: Mode, inheriting: Inheriting) = callbackFlow<Unit> {
                Plain().defer { activity.registerReceiver(1, 2) }
                Delegating(Eager<Unit>()).defer { activity.registerReceiver(2, 3) }
                Inheriting(Eager()).defer { activity.registerReceiver(3, 4) }
                inheriting.defer { activity.registerReceiver(4, 5) }
                mode.defer { activity.registerReceiver(5, 6) }
                Mode.EAGER.defer { activity.registerReceiver(6, 7) }
                mode.always { activity.registerReceiver(7, 8) }
                Overriding(Eager()).defer { activity.registerReceiver(8, 9) }
                Mode.LAZY.defer { activity.registerReceiver(9, 10) }
                (Mode.LAZY).defer { activity.registerReceiver(10, 11) }
            }
        """
        sites(code) shouldBe (2..6).map { "activity.registerReceiver($it, ${it + 1})" }
    }

    @Test
    fun `follows the implementation inherited by a known enum entry or by every entry`() {
        val code = """
            import android.app.Activity
            import kotlinx.coroutines.flow.Flow
            import kotlinx.coroutines.flow.callbackFlow
            import kotlinx.coroutines.flow.emptyFlow
            import kotlinx.coroutines.flow.flow

            interface Helper {
                fun run(action: () -> Unit) = action()
                suspend fun defer(action: () -> Unit): Flow<Unit> = flow { emit(action()) }
            }

            enum class Mode : Helper {
                DEFAULT,
                DIFFERENT {
                    override fun run(action: () -> Unit) {}
                    override suspend fun defer(action: () -> Unit): Flow<Unit> {
                        action()
                        return emptyFlow()
                    }
                }
            }

            enum class Uniform : Helper {
                DEFAULT,
                CUSTOM {
                    override fun run(value: Int) = value + 1
                };

                open fun run(value: Int) = value
            }

            enum class Bodyless : Helper { FIRST, SECOND }

            fun observe(activity: Activity, mode: Mode, uniform: Uniform, bodyless: Bodyless) = callbackFlow<Unit> {
                Mode.DEFAULT.run { activity.registerReceiver(1, 2) }
                Mode.DEFAULT.defer { activity.registerReceiver(2, 3) }
                Mode.DIFFERENT.run { activity.registerReceiver(3, 4) }
                Mode.DIFFERENT.defer { activity.registerReceiver(4, 5) }
                mode.run { activity.registerReceiver(5, 6) }
                mode.defer { activity.registerReceiver(6, 7) }
                uniform.run { activity.registerReceiver(7, 8) }
                uniform.defer { activity.registerReceiver(8, 9) }
                bodyless.defer { activity.registerReceiver(9, 10) }
            }
        """
        sites(code) shouldBe listOf(1, 4, 6, 7).map { "activity.registerReceiver($it, ${it + 1})" }
    }

    @Test
    fun `checks the callbacks of every operator in a collected flow chain`() {
        val code = """
            import android.app.Activity
            import kotlinx.coroutines.flow.Flow
            import kotlinx.coroutines.flow.callbackFlow
            import kotlinx.coroutines.flow.collect
            import kotlinx.coroutines.flow.combine
            import kotlinx.coroutines.flow.debounce
            import kotlinx.coroutines.flow.distinctUntilChangedBy
            import kotlinx.coroutines.flow.flatMapLatest
            import kotlinx.coroutines.flow.flowOf
            import kotlinx.coroutines.flow.onEach
            import kotlinx.coroutines.flow.sample
            import kotlinx.coroutines.flow.scan
            import kotlinx.coroutines.flow.zip

            fun observe(activity: Activity, ready: Flow<Int>) = callbackFlow<Unit> {
                ready.onEach { activity.registerReceiver(1, 2) }.debounce(10).collect()
                ready.flatMapLatest {
                    activity.registerReceiver(2, 3)
                    flowOf(it)
                }.collect()
                ready.scan(0) { total, next ->
                    activity.registerReceiver(3, 4)
                    total + next
                }.distinctUntilChangedBy { it / 2 }.collect()
                combine(ready, ready) { first, second ->
                    activity.registerReceiver(4, 5)
                    first + second
                }.sample(10).collect()
                ready.zip(ready.onEach { activity.registerReceiver(5, 6) }) { first, second -> first + second }.collect()
                ready.onEach { activity.registerReceiver(6, 7) }.debounce(10)
                val unused = ready.flatMapLatest {
                    activity.registerReceiver(7, 8)
                    flowOf(it)
                }.sample(10)
                ready.scan(0) { total, next ->
                    activity.registerReceiver(8, 9)
                    total + next
                }
            }
        """
        sites(code) shouldBe (1..5).map { "activity.registerReceiver($it, ${it + 1})" }
    }

    @Test
    fun `checks a flow that starts collecting in a scope`() {
        val code = """
            import android.app.Activity
            import kotlinx.coroutines.flow.Flow
            import kotlinx.coroutines.flow.SharingStarted
            import kotlinx.coroutines.flow.callbackFlow
            import kotlinx.coroutines.flow.onEach
            import kotlinx.coroutines.flow.produceIn
            import kotlinx.coroutines.flow.shareIn
            import kotlinx.coroutines.flow.stateIn

            fun observe(activity: Activity, ready: Flow<Int>) = callbackFlow<Unit> {
                ready.onEach { activity.registerReceiver(1, 2) }.stateIn(this)
                ready.onEach { activity.registerReceiver(2, 3) }.stateIn(this, SharingStarted.Eagerly, 0)
                ready.onEach { activity.registerReceiver(3, 4) }.shareIn(this, SharingStarted.Eagerly)
                ready.onEach { activity.registerReceiver(4, 5) }.produceIn(this)
            }
        """
        sites(code) shouldBe (1..4).map { "activity.registerReceiver($it, ${it + 1})" }
    }

    @Test
    fun `follows a shared flow that waits for a subscriber`() {
        val code = """
            import android.app.Activity
            import kotlinx.coroutines.flow.Flow
            import kotlinx.coroutines.flow.SharingStarted
            import kotlinx.coroutines.flow.WhileSubscribed as whileSubscribed
            import kotlinx.coroutines.flow.callbackFlow
            import kotlinx.coroutines.flow.collect
            import kotlinx.coroutines.flow.onEach
            import kotlinx.coroutines.flow.shareIn
            import kotlinx.coroutines.flow.stateIn
            import kotlin.time.Duration

            fun observe(activity: Activity, ready: Flow<Int>, strategy: SharingStarted) = callbackFlow<Unit> {
                ready.onEach { activity.registerReceiver(1, 2) }.shareIn(this, started = SharingStarted.Lazily)
                val idle = ready.onEach { activity.registerReceiver(2, 3) }
                    .stateIn(this, initialValue = 0, started = SharingStarted.WhileSubscribed())
                val idleDuration = ready.onEach { activity.registerReceiver(6, 7) }
                    .shareIn(this, started = SharingStarted.whileSubscribed(stopTimeout = Duration.ZERO))
                val shared = ready.onEach { activity.registerReceiver(3, 4) }.shareIn(this, SharingStarted.Lazily)
                val state = ready.onEach { activity.registerReceiver(4, 5) }
                    .stateIn(this, SharingStarted.WhileSubscribed(), 0)
                shared.collect()
                state.collect()
                ready.onEach { activity.registerReceiver(5, 6) }.shareIn(this, strategy)
            }
        """
        sites(code) shouldBe (3..5).map { "activity.registerReceiver($it, ${it + 1})" }
    }

    @Test
    fun `follows a flow to where it is collected and leaves out one that is dropped`() {
        val code = """
            import android.app.Activity
            import kotlinx.coroutines.flow.Flow
            import kotlinx.coroutines.flow.callbackFlow
            import kotlinx.coroutines.flow.collect
            import kotlinx.coroutines.flow.merge
            import kotlinx.coroutines.flow.onEach
            import kotlinx.coroutines.flow.take
            import kotlinx.coroutines.launch

            suspend fun drain(flow: Flow<Int>) = flow.collect()
            fun observe(activity: Activity, ready: Flow<Int>, isFast: Boolean) = callbackFlow<Unit> {
                val updates = ready.onEach { activity.registerReceiver(1, 2) }
                updates.collect()
                merge(ready.onEach { activity.registerReceiver(2, 3) }, ready).collect()
                ready.onEach { activity.registerReceiver(3, 4) }.let { it.collect() }
                val chosen = if (isFast) ready.onEach { activity.registerReceiver(4, 5) } else ready
                launch { chosen.take(1).collect() }
                drain(ready.onEach { activity.registerReceiver(5, 6) })
                val first = ready.onEach { activity.registerReceiver(6, 7) }
                val second = first.take(1)
                merge(ready.onEach { activity.registerReceiver(7, 8) }, ready)
                if (isFast) ready.onEach { activity.registerReceiver(8, 9) } else ready
                ready.onEach { activity.registerReceiver(9, 10) }
            }
        """
        sites(code) shouldBe (1..5).map { "activity.registerReceiver($it, ${it + 1})" }
    }

    @Test
    fun `checks a flow that another flow collects when that one is collected`() {
        val code = """
            import android.app.Activity
            import kotlinx.coroutines.flow.Flow
            import kotlinx.coroutines.flow.callbackFlow
            import kotlinx.coroutines.flow.collect
            import kotlinx.coroutines.flow.emitAll
            import kotlinx.coroutines.flow.flatMapLatest
            import kotlinx.coroutines.flow.flow
            import kotlinx.coroutines.flow.onEach

            fun observe(activity: Activity, ready: Flow<Int>) = callbackFlow<Unit> {
                val inner = ready.onEach { activity.registerReceiver(1, 2) }
                ready.flatMapLatest { inner }.collect()
                ready.flatMapLatest { ready.onEach { activity.registerReceiver(2, 3) } }.collect()
                flow { emitAll(ready.onEach { activity.registerReceiver(3, 4) }) }.collect()
                val ready = ready.onEach { activity.registerReceiver(4, 5) }
                ready.collect()
                flow { emitAll(ready.onEach { activity.registerReceiver(5, 6) }) }
                ready.flatMapLatest { ready.onEach { activity.registerReceiver(6, 7) } }
            }
        """
        sites(code) shouldBe (1..4).map { "activity.registerReceiver($it, ${it + 1})" }
    }

    @Test
    fun `distinguishes a flow emitted as a value from one that is collected`() {
        val code = """
            @file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
            import android.app.Activity
            import kotlinx.coroutines.flow.Flow
            import kotlinx.coroutines.flow.FlowCollector
            import kotlinx.coroutines.flow.callbackFlow
            import kotlinx.coroutines.flow.collect
            import kotlinx.coroutines.flow.emitAll
            import kotlinx.coroutines.flow.first
            import kotlinx.coroutines.flow.flattenConcat
            import kotlinx.coroutines.flow.flattenMerge
            import kotlinx.coroutines.flow.flow
            import kotlinx.coroutines.flow.flowOf
            import kotlinx.coroutines.flow.onEach
            import kotlinx.coroutines.flow.take

            suspend fun drain(outer: Flow<Flow<Int>>) = outer.collect()

            fun observe(
                activity: Activity, ready: Flow<Int>, choose: Boolean, external: FlowCollector<Flow<Int>>
            ) = callbackFlow<Unit> {
                flowOf(ready.onEach { activity.registerReceiver(1, 2) }).collect()
                flow { emit(ready.onEach { activity.registerReceiver(2, 3) }) }.collect()
                val outer = flowOf(ready.onEach { activity.registerReceiver(3, 4) })
                val alias = outer.take(1)
                alias.collect()
                flowOf(ready.onEach { activity.registerReceiver(4, 5) }).first()
                flowOf(ready.onEach { activity.registerReceiver(5, 6) }).flattenConcat().collect()
                flow { this.emit(ready.onEach { activity.registerReceiver(6, 7) }) }.flattenMerge().collect()
                flowOf(ready.onEach { activity.registerReceiver(7, 8) }).first().collect()
                flowOf(ready.onEach { activity.registerReceiver(8, 9) }).collect { it.collect() }
                flow { emitAll(ready.onEach { activity.registerReceiver(9, 10) }) }.collect()
                drain(flowOf(ready.onEach { activity.registerReceiver(10, 11) }))
                val inner = ready.onEach { activity.registerReceiver(11, 12) }
                val either: Flow<Any> = if (choose) flowOf(inner) else inner
                either.collect()
                flow {
                    external.emit(ready.onEach { activity.registerReceiver(12, 13) })
                    emit(0)
                }.collect()
                flow { emitAll(flowOf(ready.onEach { activity.registerReceiver(13, 14) })) }.collect()
            }
        """
        sites(code) shouldBe (5..12).map { "activity.registerReceiver($it, ${it + 1})" }
    }

    @Test
    fun `checks a collector written with the SAM constructor`() {
        val code = """
            import android.app.Activity
            import kotlinx.coroutines.flow.Flow
            import kotlinx.coroutines.flow.FlowCollector
            import kotlinx.coroutines.flow.callbackFlow

            fun keep(collector: FlowCollector<Int>) = collector
            fun observe(activity: Activity, ready: Flow<Int>) = callbackFlow<Unit> {
                ready.collect(FlowCollector { activity.registerReceiver(1, 2) })
                ready.collect { activity.registerReceiver(2, 3) }
                val stored = FlowCollector<Int> { activity.registerReceiver(3, 4) }
                keep(FlowCollector { activity.registerReceiver(4, 5) })
                keep { activity.registerReceiver(5, 6) }
            }
        """
        sites(code) shouldBe (1..2).map { "activity.registerReceiver($it, ${it + 1})" }
    }

    @Test
    fun `follows a flow through a try and a callback through a branch`() {
        val code = """
            import android.app.Activity
            import kotlinx.coroutines.flow.Flow
            import kotlinx.coroutines.flow.callbackFlow
            import kotlinx.coroutines.flow.collect
            import kotlinx.coroutines.flow.onEach
            import kotlinx.coroutines.runInterruptible

            fun observe(activity: Activity, ready: Flow<Int>, isFast: Boolean) = callbackFlow<Unit> {
                runInterruptible(block = if (isFast) { { activity.registerReceiver(1, 2) } } else { {} })
                ready.onEach(if (isFast) { { activity.registerReceiver(2, 3) } } else { {} }).collect()
                val guarded = try {
                    ready.onEach { activity.registerReceiver(3, 4) }
                } catch (e: IllegalStateException) {
                    ready.onEach { activity.registerReceiver(4, 5) }
                }
                guarded.collect()
                val pending = try {
                    ready.onEach { activity.registerReceiver(5, 6) }
                } catch (e: IllegalStateException) {
                    ready.onEach { activity.registerReceiver(6, 7) }
                } finally {
                    ready.onEach { activity.registerReceiver(7, 8) }
                }
                ready.onEach(if (isFast) { { activity.registerReceiver(8, 9) } } else { {} })
            }
        """
        sites(code) shouldBe (1..4).map { "activity.registerReceiver($it, ${it + 1})" }
    }

    @Test
    @Timeout(60)
    fun `follows each local flow once however often it is merged`() {
        val merges = (1..28).joinToString("\n") { "val merged$it = merge(merged${it - 1}, merged${it - 1})" }
        fun code(end: String) = """
            import android.app.Activity
            import kotlinx.coroutines.flow.Flow
            import kotlinx.coroutines.flow.callbackFlow
            import kotlinx.coroutines.flow.collect
            import kotlinx.coroutines.flow.merge
            import kotlinx.coroutines.flow.onEach

            fun observe(activity: Activity, ready: Flow<Int>) = callbackFlow<Unit> {
                val merged0 = ready.onEach { activity.registerReceiver(1, 2) }
                ${merges.prependIndent("                ").trim()}
                $end
            }
        """
        sites(code("merged28.collect()")) shouldBe listOf("activity.registerReceiver(1, 2)")
        sites(code("merged28")) shouldBe emptyList()
    }

    private fun sites(code: String) =
        NoActivityContextInCallbackFlow(Config.empty).lintWithContext(env, code, *ANDROID_STUBS)
            .map { it.entity.ktElement.text }
}

private val ANDROID_STUBS = arrayOf(
    """
        package android.content
        open class Context {
            val applicationContext: Context get() = this
            open fun registerReceiver(receiver: Int?, filter: Int) = Unit
            fun unregisterReceiver(receiver: Int) = Unit
        }
    """,
    """
        package android.app
        open class Activity : android.content.Context()
    """,
    """
        package androidx.core.content
        object ContextCompat {
            fun registerReceiver(context: android.content.Context, receiver: Int?, filter: Int, flags: Int) = Unit
        }
    """,
    """
        package androidx.compose.ui.platform
        class Local<T>(val current: T)
        val LocalContext = Local(android.content.Context())
    """,
)
