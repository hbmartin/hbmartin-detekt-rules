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
        package androidx.compose.ui.platform
        class Local<T>(val current: T)
        val LocalContext = Local(android.content.Context())
    """,
)
