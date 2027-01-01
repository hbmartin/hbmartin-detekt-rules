package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.test.junit.KotlinCoreEnvironmentTest
import dev.detekt.test.lintWithContext
import dev.detekt.test.utils.KotlinEnvironmentContainer
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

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
