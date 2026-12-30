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
}
