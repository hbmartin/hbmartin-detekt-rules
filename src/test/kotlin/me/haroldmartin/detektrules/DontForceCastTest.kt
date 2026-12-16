package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.test.lint
import io.kotest.matchers.collections.shouldHaveSize
import org.junit.jupiter.api.Test

internal class DontForceCastTest {
    @Test
    fun `reports unsafe casting`() {
        val code = """
        val y = 1
        val shouldError: String = y as String
        val shouldNotError: String? = y as? String
        """
        val findings = DontForceCast(Config.empty).lint(code)
        findings shouldHaveSize 1
    }

    @Test
    fun `reports unsafe casting for sealed classes`() {
        val code = """
        sealed class LoadingState<T : Any> {
            class Loading<T : Any> : LoadingState<T>()
            data class Success<T : Any>(val payload: T) : LoadingState<T>()
            data class ErrorOnLoad<T : Any>(val error: String) : LoadingState<T>()
        }

        fun shouldError(state: LoadingState<Int>): Unit {
            val isLoading = state is LoadingState.Loading<*>
            val payload = if (!isLoading) {
                (state as LoadingState.Success<Int>).payload
            } else {
                null
            }
            println(payload)
        }
        """
        val findings = DontForceCast(Config.empty).lint(code)
        findings shouldHaveSize 1
    }
}
