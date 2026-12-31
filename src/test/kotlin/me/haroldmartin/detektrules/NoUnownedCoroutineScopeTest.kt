package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.test.junit.KotlinCoreEnvironmentTest
import dev.detekt.test.lintWithContext
import dev.detekt.test.utils.KotlinEnvironmentContainer
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

@KotlinCoreEnvironmentTest
internal class NoUnownedCoroutineScopeTest(private val env: KotlinEnvironmentContainer) {
    @Test
    fun `reports a coroutine started in a scope that is created on the spot`() {
        val code = """
            import kotlinx.coroutines.CoroutineScope
            import kotlinx.coroutines.Dispatchers
            import kotlinx.coroutines.MainScope
            import kotlinx.coroutines.SupervisorJob
            import kotlinx.coroutines.async
            import kotlinx.coroutines.flow.Flow
            import kotlinx.coroutines.flow.SharingStarted
            import kotlinx.coroutines.flow.launchIn
            import kotlinx.coroutines.flow.shareIn
            import kotlinx.coroutines.flow.stateIn
            import kotlinx.coroutines.launch

            fun fire(events: Flow<Int>) {
                CoroutineScope(Dispatchers.Default).launch { println("a") }
                (CoroutineScope(Dispatchers.Default + SupervisorJob())).async { 1 }
                MainScope().launch { println("b") }
                kotlinx.coroutines.CoroutineScope(Dispatchers.Default).launch { println("c") }
                events.launchIn(CoroutineScope(Dispatchers.Default))
                events.stateIn(MainScope(), SharingStarted.Eagerly, 0)
                events.shareIn(scope = CoroutineScope(Dispatchers.Default), started = SharingStarted.Lazily)
            }
        """.trimIndent()
        val findings = NoUnownedCoroutineScope(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.location.source.line } shouldBe listOf(14, 15, 16, 17, 18, 19, 20)
        findings.map { it.message.substringBefore(". Launch") } shouldBe listOf(
            "launch" to "CoroutineScope(...)",
            "async" to "CoroutineScope(...)",
            "launch" to "MainScope()",
            "launch" to "CoroutineScope(...)",
            "launchIn" to "CoroutineScope(...)",
            "stateIn" to "MainScope()",
            "shareIn" to "CoroutineScope(...)",
        ).map { (builder, scope) ->
            "Nothing keeps the scope from `$scope`, so the coroutine that `$builder` starts in it can never be cancelled"
        }
    }

    @Test
    fun `does not report a scope that something keeps`() {
        val code = """
            import kotlinx.coroutines.CoroutineScope
            import kotlinx.coroutines.Dispatchers
            import kotlinx.coroutines.MainScope
            import kotlinx.coroutines.SupervisorJob
            import kotlinx.coroutines.cancel
            import kotlinx.coroutines.flow.Flow
            import kotlinx.coroutines.flow.launchIn
            import kotlinx.coroutines.launch

            class Owner(private val injected: CoroutineScope) {
                private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

                fun start(events: Flow<Int>) {
                    scope.launch { println("a") }
                    injected.launch { println("b") }
                    events.launchIn(scope)
                }

                fun stop() = scope.cancel()
            }

            class Holder(val scope: CoroutineScope)

            fun stored(): Holder = Holder(CoroutineScope(Dispatchers.Default))

            fun returned(): CoroutineScope = MainScope()

            fun local() {
                val scope = CoroutineScope(Dispatchers.Default)
                scope.launch { println("c") }
                scope.cancel()
            }

            fun context() = CoroutineScope(Dispatchers.Default).coroutineContext

            fun shouldError() {
                CoroutineScope(Dispatchers.Default).launch { println("d") }
            }
        """.trimIndent()
        val findings = NoUnownedCoroutineScope(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.location.source.line } shouldBe listOf(37)
    }

    @Test
    fun `does not report a scope that takes its job from an owner`() {
        val code = """
            import kotlin.coroutines.coroutineContext
            import kotlinx.coroutines.CoroutineScope
            import kotlinx.coroutines.Dispatchers
            import kotlinx.coroutines.Job
            import kotlinx.coroutines.MainScope
            import kotlinx.coroutines.SupervisorJob
            import kotlinx.coroutines.currentCoroutineContext
            import kotlinx.coroutines.flow.Flow
            import kotlinx.coroutines.flow.SharingStarted
            import kotlinx.coroutines.flow.stateIn
            import kotlinx.coroutines.launch

            class Service(private val owner: CoroutineScope, private val job: Job) : CoroutineScope by owner {
                fun start(scopes: Flow<CoroutineScope>) {
                    CoroutineScope(owner.coroutineContext).launch { println("a") }
                    CoroutineScope(owner.coroutineContext + Dispatchers.Default).launch { println("b") }
                    CoroutineScope(coroutineContext).launch { println("c") }
                    CoroutineScope(Dispatchers.Default + job).launch { println("d") }
                    CoroutineScope(SupervisorJob(job)).launch { println("e") }
                    CoroutineScope(SupervisorJob() + (owner.coroutineContext)).launch { println("f") }
                    scopes.stateIn(owner, SharingStarted.Lazily, MainScope())
                    CoroutineScope(owner.coroutineContext + SupervisorJob()).launch { println("g") }
                    CoroutineScope(job + Dispatchers.Default + Job(null)).launch { println("h") }
                    CoroutineScope(owner.coroutineContext.minusKey(Job)).launch { println("i") }
                    scopes.stateIn(MainScope(), SharingStarted.Lazily, owner)
                }
            }

            suspend fun inside() {
                CoroutineScope(coroutineContext).launch { println("j") }
                CoroutineScope(currentCoroutineContext() + Dispatchers.Default).launch { println("k") }
                CoroutineScope(Dispatchers.Default).launch { println("l") }
            }

            fun maybe(parent: Job?) {
                CoroutineScope(SupervisorJob(parent)).launch { println("m") }
                if (parent != null) CoroutineScope(SupervisorJob(parent)).launch { println("n") }
            }

            fun replaced(owner: CoroutineScope, job: Job) {
                CoroutineScope(owner.coroutineContext).launch(SupervisorJob()) { println("o") }
                CoroutineScope(owner.coroutineContext).launch(context = Job()) { println("p") }
                CoroutineScope(owner.coroutineContext + kotlinx.coroutines.NonCancellable).launch { println("q") }
                CoroutineScope(owner.coroutineContext).launch(Dispatchers.Default) { println("r") }
                CoroutineScope(Dispatchers.Default).launch(job) { println("s") }
                CoroutineScope(Dispatchers.Default)
                    .launch(SupervisorJob(kotlinx.coroutines.NonCancellable)) { println("t") }
                CoroutineScope(SupervisorJob(Job())).launch { println("u") }
                CoroutineScope(Dispatchers.Default).launch(SupervisorJob(job)) { println("v") }
            }
        """.trimIndent()
        val findings = NoUnownedCoroutineScope(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.location.source.line } shouldBe listOf(22, 23, 24, 25, 32, 36, 41, 42, 43, 46, 48)
    }

    @Test
    fun `reports a scope whose context or job comes from nothing that owns it`() {
        val code = """
            import kotlinx.coroutines.CompletableDeferred
            import kotlinx.coroutines.CoroutineScope
            import kotlinx.coroutines.DelicateCoroutinesApi
            import kotlinx.coroutines.Dispatchers
            import kotlinx.coroutines.GlobalScope
            import kotlinx.coroutines.Job
            import kotlinx.coroutines.launch

            @OptIn(DelicateCoroutinesApi::class)
            fun start(owner: CoroutineScope, job: Job) {
                CoroutineScope(GlobalScope.coroutineContext).launch { println("a") }
                CoroutineScope(GlobalScope.coroutineContext + Dispatchers.Default).launch { println("b") }
                CoroutineScope(owner.coroutineContext).launch { println("c") }
                CoroutineScope(owner.coroutineContext + GlobalScope.coroutineContext).launch { println("d") }
                CoroutineScope(CompletableDeferred<Unit>()).launch { println("e") }
                CoroutineScope(CompletableDeferred(Unit)).launch { println("f") }
                CoroutineScope(CompletableDeferred<Unit>(job)).launch { println("g") }
                CoroutineScope(CompletableDeferred(value = job)).launch { println("g2") }
                CoroutineScope(Dispatchers.Default + CompletableDeferred<Unit>(parent = null)).launch { println("h") }
                CoroutineScope(Dispatchers.Default).launch(CompletableDeferred<Unit>(parent = job)) { println("i") }
                CoroutineScope(made()).launch { println("j") }
                with(GlobalScope) { CoroutineScope(coroutineContext).launch { println("k") } }
            }

            fun made(): Job = Job()
        """.trimIndent()
        val findings = NoUnownedCoroutineScope(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.location.source.line } shouldBe listOf(11, 12, 15, 16, 18, 19, 22)
    }

    @Test
    fun `reports NonCancellable and accepts Continuation context`() {
        val code = """
            import kotlin.coroutines.Continuation
            import kotlinx.coroutines.CoroutineScope
            import kotlinx.coroutines.Job
            import kotlinx.coroutines.NonCancellable
            import kotlinx.coroutines.launch

            fun check(owner: CoroutineScope, continuation: Continuation<Unit>) {
                CoroutineScope(continuation.context).launch { println("a") }
                CoroutineScope(NonCancellable).launch { println("b") }
                CoroutineScope(owner.coroutineContext + NonCancellable).launch { println("c") }
                CoroutineScope(Job(NonCancellable)).launch { println("d") }
            }
        """.trimIndent()
        val findings = NoUnownedCoroutineScope(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.location.source.line } shouldBe listOf(9, 10, 11)
    }

    @Test
    fun `judges a parent of a type parameter by its bounds`() {
        val code = """
            import kotlinx.coroutines.CoroutineScope
            import kotlinx.coroutines.Job
            import kotlinx.coroutines.SupervisorJob
            import kotlinx.coroutines.launch

            fun <T : Job?> maybe(parent: T) {
                CoroutineScope(SupervisorJob(parent)).launch { println("a") }
                if (parent != null) CoroutineScope(SupervisorJob(parent)).launch { println("b") }
            }

            fun <T : Job> sure(parent: T) {
                CoroutineScope(SupervisorJob(parent)).launch { println("c") }
            }
        """.trimIndent()
        val findings = NoUnownedCoroutineScope(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.location.source.line } shouldBe listOf(7)
    }

    @Test
    fun `says what to change by what leaves the coroutine without an owner`() {
        val code = """
            import kotlinx.coroutines.CoroutineScope
            import kotlinx.coroutines.Dispatchers
            import kotlinx.coroutines.NonCancellable
            import kotlinx.coroutines.SupervisorJob
            import kotlinx.coroutines.async
            import kotlinx.coroutines.launch

            fun start(owner: CoroutineScope) {
                CoroutineScope(Dispatchers.Default + SupervisorJob()).launch { println("a") }
                CoroutineScope(owner.coroutineContext).launch(SupervisorJob()) { println("b") }
                CoroutineScope(Dispatchers.Default).async(SupervisorJob(NonCancellable)) { 1 }
                CoroutineScope(owner.coroutineContext + NonCancellable).launch { println("c") }
                CoroutineScope(owner.coroutineContext).launch(NonCancellable) { println("d") }
                CoroutineScope(SupervisorJob()).launch(owner.coroutineContext) { println("e") }
            }
        """.trimIndent()
        val findings = NoUnownedCoroutineScope(Config.empty).lintWithContext(env, code)
        val keepNonCancellable = "`NonCancellable` takes no cancellation, so keeping the scope would not help. " +
            "Launch from a scope that has an owner, and keep `NonCancellable` to `withContext(NonCancellable) { }` " +
            "around the part that has to finish"
        findings.map { it.entity.location.source.line to it.message.substringAfter("cancelled. ") } shouldBe listOf(
            9 to "Launch from a scope that has an owner, or keep this one and cancel it",
            10 to "The job passed to `launch` replaces the scope's own, so keeping the scope would not help. " +
                "Launch from a scope that has an owner and leave the job out",
            11 to "The job passed to `async` replaces the scope's own, so keeping the scope would not help. " +
                "Launch from a scope that has an owner and leave the job out",
            12 to keepNonCancellable,
            13 to keepNonCancellable,
        )
    }

    @Test
    fun `respects smart casts to Job and NonCancellable`() {
        val code = """
            import kotlin.coroutines.CoroutineContext
            import kotlinx.coroutines.CoroutineScope
            import kotlinx.coroutines.Job
            import kotlinx.coroutines.NonCancellable
            import kotlinx.coroutines.launch

            fun start(context: CoroutineContext, job: Job) {
                if (context is Job) {
                    CoroutineScope(context).launch { println("owned") }
                }
                if (job is NonCancellable) {
                    CoroutineScope(job).launch { println("non-cancellable") }
                }
            }
        """.trimIndent()
        val findings = NoUnownedCoroutineScope(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.location.source.line to ("`NonCancellable`" in it.message) } shouldBe listOf(
            12 to true,
        )
    }
}
