package me.haroldmartin.detektrules

import io.gitlab.arturbosch.detekt.rules.KotlinCoreEnvironmentTest
import io.gitlab.arturbosch.detekt.test.TestConfig
import io.gitlab.arturbosch.detekt.test.compileAndLintWithContext
import io.kotest.matchers.shouldBe
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreEnvironment
import org.jetbrains.kotlin.psi.KtParameter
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

    private fun names(code: String): List<String?> =
        AvoidMutableCollections(TestConfig("allowPrivateAndLocal" to "true")).compileAndLintWithContext(env, code)
            .mapNotNull { (it.entity.ktElement?.parent as? KtParameter)?.name }
}
