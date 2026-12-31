package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.test.junit.KotlinCoreEnvironmentTest
import dev.detekt.test.lintWithContext
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldContain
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
            val extra: Deferred<String>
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
            "val extra: Deferred<String>",
            "val own: Deferred<String>",
            "actual fun handle(): Handle",
            "actual fun handles(): List<Handle>",
        )
    }

    @Test
    fun `reports a public actual declaration when its expect declaration is not public`() {
        val common = """
        package shared

        import kotlinx.coroutines.Deferred

        internal expect fun hidden(id: Int): Deferred<String>

        expect fun hidden(name: String): Deferred<String>

        internal expect fun String.hidden(id: Int): Deferred<String>

        internal expect val ready: Deferred<String>

        expect val shown: Deferred<String>

        internal expect class Loader(pending: Deferred<String>) {
            val pending: Deferred<String>

            fun load(): Deferred<String>

            class Nested {
                fun deep(): Deferred<String>
            }
        }

        expect class Half {
            internal fun load(): Deferred<String>

            fun start(): Deferred<String>
        }
        """.trimIndent()
        val platform = """
        package shared

        import kotlinx.coroutines.Deferred

        public actual fun hidden(id: Int): Deferred<String> = TODO()

        actual fun hidden(name: String): Deferred<String> = TODO()

        internal actual fun String.hidden(id: Int): Deferred<String> = TODO()

        public actual val ready: Deferred<String> = TODO()

        actual val shown: Deferred<String> = TODO()

        public actual class Loader actual constructor(actual val pending: Deferred<String>) {
            actual fun load(): Deferred<String> = TODO()

            actual class Nested {
                actual fun deep(): Deferred<String> = TODO()
            }
        }

        actual class Half {
            public actual fun load(): Deferred<String> = TODO()

            actual fun start(): Deferred<String> = TODO()
        }

        actual fun unmatched(): Deferred<String> = TODO()
        """.trimIndent()
        val findings = NoDeferredResultInPublicApi(Config.empty)
            .lintWithContext(env, platform, common, allowCompilationErrors = true)
        findings.map { it.entity.ktElement.text.substringBefore(" =") } shouldBe listOf(
            "public actual fun hidden(id: Int): Deferred<String>",
            "public actual val ready: Deferred<String>",
            "actual val pending: Deferred<String>",
            "actual fun load(): Deferred<String>",
            "actual fun deep(): Deferred<String>",
            "public actual fun load(): Deferred<String>",
            // Nothing shows that this one is reported anywhere else.
            "actual fun unmatched(): Deferred<String>",
        )
        val inCommon = NoDeferredResultInPublicApi(Config.empty)
            .lintWithContext(env, common, platform, allowCompilationErrors = true)
        inCommon.map { it.entity.ktElement.text } shouldBe listOf(
            "expect fun hidden(name: String): Deferred<String>",
            "expect val shown: Deferred<String>",
            "fun start(): Deferred<String>",
        )
    }

    @Test
    fun `reports an actual declaration whose type leads to an actual typealias through other typealiases`() {
        // The `expect` declarations come last, since `Handle` stands for whichever of the two classes comes first.
        val code = """
        import kotlinx.coroutines.Deferred

        actual typealias Handle = Deferred<String>

        typealias Handles = List<Handle>

        typealias Same = Handle

        typealias Twice = Same

        typealias Boxed<T> = List<T>

        typealias Plain = Deferred<String>

        actual fun one(): Handle = TODO()

        actual fun all(): Handles = TODO()

        actual fun same(): Same = TODO()

        actual fun nested(): List<Same> = TODO()

        actual fun twice(): Twice? = TODO()

        actual fun boxed(): Boxed<Same> = TODO()

        actual fun start(): () -> Same = TODO()

        actual fun plain(): Plain = TODO()

        expect class Handle

        expect fun one(): Handle

        expect fun all(): Handles

        expect fun same(): Same

        expect fun nested(): List<Same>

        expect fun twice(): Twice?

        expect fun boxed(): Boxed<Same>

        expect fun start(): () -> Same

        expect fun plain(): Plain
        """.trimIndent()
        val findings = NoDeferredResultInPublicApi(Config.empty)
            .lintWithContext(env, code, allowCompilationErrors = true)
        val (actual, expected) = findings.map { it.entity.ktElement.text.substringBefore(" =") }
            .partition { it.startsWith("actual") }
        actual shouldBe listOf(
            "actual fun one(): Handle",
            "actual fun all(): Handles",
            "actual fun same(): Same",
            "actual fun nested(): List<Same>",
            "actual fun twice(): Twice?",
            "actual fun boxed(): Boxed<Same>",
            "actual fun start(): () -> Same",
        )
        expected shouldContain "expect fun plain(): Plain"
    }

    @Test
    fun `sees through an expect class to an actual typealias in either file order and reports the exposure once`() {
        val fixture = ExpectActualFixture(
            commonTypes = """
            package shared

            expect class Handle

            expect class Box<T>

            expect class Chained

            expect class Plain

            typealias Same = Handle

            typealias Handles = List<Handle>

            typealias BoxOf<T> = Box<T>
            """.trimIndent(),
            platformTypes = """
            package shared

            import kotlinx.coroutines.Deferred

            actual typealias Handle = Deferred<String>

            actual typealias Box<T> = List<T>

            actual typealias Chained = Handle

            actual typealias Plain = List<String>
            """.trimIndent(),
            commonApi = """
            package shared

            import kotlinx.coroutines.Deferred

            expect fun handle(): Handle

            expect fun same(): Same?

            expect fun handles(): Handles

            expect fun start(): () -> Handle

            expect fun chained(): Chained

            expect fun rewritten(): Handle

            expect fun <T : Handle> bounded(): T

            expect fun boxedHandle(): Box<Handle>

            expect fun boxed(): Box<Deferred<String>> // reported

            expect fun boxedThroughAlias(): BoxOf<Deferred<String>> // reported

            expect fun direct(): Deferred<String> // reported

            expect fun plain(): Plain

            internal expect fun widened(): Deferred<String>

            internal expect fun widenedHandle(): Handle

            expect class Shelf(handle: Handle) {
                val handle: Handle

                val direct: Deferred<String> // reported
            }

            // No declaration of this package has the member on the platform, so nothing else reports it.
            expect class Cabinet {
                val handle: Handle // reported
            }

            fun onlyCommon(): Handle = handle() // reported

            fun onlyCommonPlain(): Plain = plain()
            """.trimIndent(),
            platformApi = """
            package shared

            import kotlinx.coroutines.Deferred

            actual fun handle(): Handle = TODO() // reported

            actual fun same(): Same? = TODO() // reported

            actual fun handles(): Handles = TODO() // reported

            actual fun start(): () -> Handle = TODO() // reported

            actual fun chained(): Chained = TODO() // reported

            actual fun rewritten(): Deferred<String> = TODO() // reported

            actual fun <T : Handle> bounded(): T = TODO() // reported

            actual fun boxedHandle(): Box<Handle> = TODO() // reported

            actual fun boxed(): Box<Deferred<String>> = TODO()

            actual fun boxedThroughAlias(): BoxOf<Deferred<String>> = TODO()

            actual fun direct(): Deferred<String> = TODO()

            actual fun plain(): Plain = TODO()

            public actual fun widened(): Deferred<String> = TODO() // reported

            public actual fun widenedHandle(): Handle = TODO() // reported

            actual class Shelf actual constructor(
                actual val handle: Handle, // reported
                actual val direct: Deferred<String>,
            )

            actual typealias Cabinet = other.Closet

            fun onlyPlatform(): Handle = TODO() // reported

            fun onlyPlatformPlain(): Plain = TODO()
            """.trimIndent(),
        )
        fixture.shouldReportMarkedLines(env) { NoDeferredResultInPublicApi(Config.empty) }
    }

    @Test
    fun `expands actual aliases without spending a level of nested type depth`() {
        fun held(depth: Int): String = "List<".repeat(depth) + "Handle<Int>" + ">".repeat(depth)
        ExpectActualFixture(
            commonTypes = "package shared\nexpect interface Handle<out T>",
            platformTypes = """
                @file:Suppress("ACTUAL_TYPE_ALIAS_TO_CLASS_WITH_DECLARATION_SITE_VARIANCE")
                package shared
                actual typealias Handle<T> = kotlinx.coroutines.Deferred<T>
            """.trimIndent(),
            commonApi = """
                package shared
                expect fun atLimit(): ${held(8)}
                expect fun overLimit(): ${held(9)}
            """.trimIndent(),
            platformApi = """
                package shared
                actual fun atLimit(): ${held(8)} = TODO() // reported
                actual fun overLimit(): ${held(9)} = TODO()
            """.trimIndent(),
        ).shouldReportMarkedLines(env) { NoDeferredResultInPublicApi(Config.empty) }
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
