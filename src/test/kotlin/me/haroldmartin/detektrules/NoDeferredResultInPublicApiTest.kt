package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.test.junit.KotlinCoreEnvironmentTest
import dev.detekt.test.lintWithContext
import io.kotest.matchers.collections.shouldHaveSize
import dev.detekt.test.utils.KotlinEnvironmentContainer
import org.junit.jupiter.api.Test

@KotlinCoreEnvironmentTest
internal class NoDeferredResultInPublicApiTest(private val env: KotlinEnvironmentContainer) {
    @Test
    fun `reports public function returning Deferred`() {
        val code = """
        import kotlinx.coroutines.CoroutineScope
        import kotlinx.coroutines.Deferred
        import kotlinx.coroutines.async

        class Repository(private val scope: CoroutineScope) {
            fun fetchThing(): Deferred<String> = scope.async { "thing" }
        }
        """
        val findings = NoDeferredResultInPublicApi(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 1
    }

    @Test
    fun `reports public property with Deferred type`() {
        val code = """
        import kotlinx.coroutines.CoroutineScope
        import kotlinx.coroutines.Deferred
        import kotlinx.coroutines.async

        class Repository(scope: CoroutineScope) {
            val thing: Deferred<String> = scope.async { "thing" }
        }
        """
        val findings = NoDeferredResultInPublicApi(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 1
    }

    @Test
    fun `does not report private or internal Deferred declarations`() {
        val code = """
        import kotlinx.coroutines.CoroutineScope
        import kotlinx.coroutines.Deferred
        import kotlinx.coroutines.async

        class Repository(private val scope: CoroutineScope) {
            private fun fetchThing(): Deferred<String> = scope.async { "thing" }
            internal fun fetchOtherThing(): Deferred<String> = fetchThing()
            suspend fun thing(): String = fetchThing().await()
        }
        """
        val findings = NoDeferredResultInPublicApi(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 0
    }

    @Test
    fun `does not report local Deferred declarations`() {
        val code = """
        import kotlinx.coroutines.CoroutineScope
        import kotlinx.coroutines.Deferred
        import kotlinx.coroutines.async

        suspend fun compute(scope: CoroutineScope): String {
            val deferred: Deferred<String> = scope.async { "thing" }
            return deferred.await()
        }
        """
        val findings = NoDeferredResultInPublicApi(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 0
    }

    @Test
    fun `uses resolved types and handles nullable Deferred`() {
        val code = """
        class Deferred<T>

        fun customDeferred(): Deferred<String> = Deferred()
        fun nullableDeferred(): kotlinx.coroutines.Deferred<String>? = null
        """
        val findings = NoDeferredResultInPublicApi(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 1
    }

    @Test
    fun `does not report overridden Deferred declarations`() {
        val code = """
        import kotlinx.coroutines.Deferred

        interface Api {
            fun fetch(): Deferred<String>
            val pending: Deferred<String>
        }

        class Repository : Api {
            override fun fetch(): Deferred<String> = TODO()
            override val pending: Deferred<String> = TODO()
        }
        """
        val findings = NoDeferredResultInPublicApi(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 2
    }

    @Test
    fun `does not report inferred non Deferred or local function results`() {
        val code = """
        import kotlinx.coroutines.CoroutineScope
        import kotlinx.coroutines.Deferred
        import kotlinx.coroutines.async

        class Repository(private val scope: CoroutineScope) {
            fun inferredDeferred() = scope.async { "thing" }
            val inferredDeferred = scope.async { "thing" }
            fun immediate(): String = "thing"
            val immediate: String = "thing"

            fun awaitLocally() {
                fun localDeferred(): Deferred<String> = scope.async { "thing" }
                localDeferred()
            }
        }
        """
        val findings = NoDeferredResultInPublicApi(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 0
    }

    @Test
    fun `reports public Deferred declared via typealias or import alias`() {
        val code = """
        import kotlinx.coroutines.Deferred as AsyncResult

        typealias PendingString = AsyncResult<String>

        fun aliased(): PendingString = TODO()
        val imported: AsyncResult<Int> = TODO()
        private fun hidden(): PendingString = TODO()
        """
        val findings = NoDeferredResultInPublicApi(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 2
    }
}
