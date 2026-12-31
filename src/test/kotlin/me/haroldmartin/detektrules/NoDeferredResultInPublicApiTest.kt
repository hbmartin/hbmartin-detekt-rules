package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.test.junit.KotlinCoreEnvironmentTest
import dev.detekt.test.lintWithContext
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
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
    fun `reports inferred Deferred results but not other or local ones`() {
        val code = """
        import kotlinx.coroutines.CoroutineScope
        import kotlinx.coroutines.Deferred
        import kotlinx.coroutines.async

        class Repository(private val scope: CoroutineScope) {
            fun inferredDeferred() = scope.async { "thing" }
            val inferredDeferred = scope.async { "thing" }
            fun immediate(): String = "thing"
            val immediate: String = "thing"
            private fun hidden() = scope.async { "thing" }

            fun awaitLocally() {
                fun localDeferred(): Deferred<String> = scope.async { "thing" }
                localDeferred()
                hidden()
            }
        }
        """
        val findings = NoDeferredResultInPublicApi(Config.empty).lintWithContext(env, code)
        findings.map { it.message } shouldBe listOf(
            "inferredDeferred should return the awaited value from a suspend function instead of a Deferred.",
            "inferredDeferred should not expose a Deferred, prefer exposing the awaited value.",
        )
    }

    @Test
    fun `reports a Deferred held inside another type`() {
        val code = """
        import kotlinx.coroutines.CoroutineScope
        import kotlinx.coroutines.Deferred
        import kotlinx.coroutines.async

        typealias Pending<T> = List<Deferred<T>>

        class Repository(private val scope: CoroutineScope, private val ids: List<Int>) {
            fun all(): List<Deferred<Int>> = ids.map { scope.async { it } }
            fun inferred() = ids.map { scope.async { it } }
            fun byId(): Map<Int, Deferred<Int>?> = emptyMap()
            fun aliased(): Pending<Int> = emptyList()
            fun later(): () -> Deferred<Int> = { scope.async { 1 } }
            val pending: Pair<Int, List<Deferred<Int>>> = 1 to emptyList()
            fun plain(): List<Int> = ids
            fun takes(pending: List<Deferred<Int>>): Int = pending.size
        }
        """
        val findings = NoDeferredResultInPublicApi(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.location.source.line } shouldBe listOf(9, 10, 11, 12, 13, 14)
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

    @Test
    fun `checks effective visibility, bounded type params, constructor properties, narrowing overrides, and callback params`() {
        val code = """
        import kotlinx.coroutines.CompletableDeferred
        import kotlinx.coroutines.CoroutineScope
        import kotlinx.coroutines.Deferred
        import kotlinx.coroutines.async

        interface GenericSource<T> {
            fun fetch(): T
        }

        class PublicHolder(
            val exposed: Deferred<Int>,
            private val hidden: Deferred<Int>,
            paramOnly: Deferred<Int>,
        ) : GenericSource<Deferred<Int>> {
            override fun fetch(): Deferred<Int> = exposed
            fun completable() = CompletableDeferred<Int>()
            fun <T : Deferred<Int>> bounded(value: T): T = value
            val callbackParam: (Deferred<Int>) -> Unit = { it.cancel() }
            val callbackResult: () -> Deferred<Int> = { exposed }
        }

        private class PrivateHelper(private val scope: CoroutineScope, val pending: Deferred<Int>) {
            fun fetch() = scope.async { 1 }
            val result = scope.async { 2 }
        }

        internal class InternalHelper(private val scope: CoroutineScope) {
            fun fetch() = scope.async { 1 }
        }

        fun withLocal(scope: CoroutineScope): Int {
            class LocalHelper {
                fun fetch() = scope.async { 1 }
            }
            return LocalHelper().hashCode()
        }
        """
        val findings = NoDeferredResultInPublicApi(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.location.source.line } shouldBe listOf(12, 16, 18, 20)
    }

    @Test
    fun `reports an expect declaration and not the actual one that has to match it`() {
        val code = """
        import kotlinx.coroutines.Deferred

        expect fun fetchThing(): Deferred<String>

        actual fun fetchThing(): Deferred<String> = TODO()

        expect class Loader(pending: Deferred<String>) {
            val pending: Deferred<String>
        }

        actual class Loader actual constructor(actual val pending: Deferred<String>) {
            actual val extra: Deferred<String> = TODO()

            val own: Deferred<String> = TODO()
        }

        actual typealias Handle = Deferred<String>

        actual fun handle(): Handle = TODO()

        actual fun handles(): List<Handle> = TODO()
        """.trimIndent()
        // An expect declaration and its actual one belong to different source sets, so one file with both does not
        // compile.
        val findings = NoDeferredResultInPublicApi(Config.empty)
            .lintWithContext(env, code, allowCompilationErrors = true)
        findings.map { it.entity.ktElement.text.substringBefore(" =") } shouldBe listOf(
            "expect fun fetchThing(): Deferred<String>",
            "val pending: Deferred<String>",
            "val own: Deferred<String>",
            "actual fun handle(): Handle",
            "actual fun handles(): List<Handle>",
        )
    }

    @Test
    fun `reports a Deferred inside a definitely-non-null bounded type parameter`() {
        val code = """
        import kotlinx.coroutines.Deferred

        fun <T : Deferred<Int>?> unwrapDeferred(value: T): T & Any = value ?: error("empty")
        fun <T : Int?> unwrapPlain(value: T): T & Any = value ?: error("empty")
        """.trimIndent()
        val findings = NoDeferredResultInPublicApi(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text.substringBefore(" =") } shouldBe listOf(
            "fun <T : Deferred<Int>?> unwrapDeferred(value: T): T & Any",
        )
    }
}
