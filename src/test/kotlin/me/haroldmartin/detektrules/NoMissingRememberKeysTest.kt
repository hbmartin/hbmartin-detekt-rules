package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.test.junit.KotlinCoreEnvironmentTest
import dev.detekt.test.lintWithContext
import dev.detekt.test.utils.KotlinEnvironmentContainer
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

@KotlinCoreEnvironmentTest
internal class NoMissingRememberKeysTest(private val env: KotlinEnvironmentContainer) {
    @Test
    fun `reports a calculation that reads a parameter or a delegated state which no key mentions`() {
        val code = """
            import androidx.compose.runtime.Composable
            import androidx.compose.runtime.getValue
            import androidx.compose.runtime.mutableStateOf
            import androidx.compose.runtime.remember
            import androidx.compose.runtime.setValue

            class User(val id: Int, val name: String)

            @Composable
            fun Screen(user: User, items: List<String>, suffix: String, onPick: (String) -> Unit): Int {
                var query by remember { mutableStateOf("") }
                val missingParameter = remember(items) { items.map { it + suffix } }
                val missingState = remember(items) { items.filter { it.contains(query) } }
                val missingBoth = remember(user.id) { user.name + suffix + query + suffix }
                val staleCallback = remember(items) { { onPick(items.joinToString()) } }
                val nested = items.map { item -> remember(user) { item.length } }
                val implicit = items.map { remember(user) { it.length } }
                val varargs = remember(items, user, user.id, user.name) { items.size + suffix.length }
                val named = remember(key1 = items, calculation = { suffix })
                query = suffix
                staleCallback()
                return missingParameter.size + missingState.size + missingBoth.length + nested.size + implicit.size +
                    varargs + named.length
            }
        """.trimIndent()
        val findings = NoMissingRememberKeys(Config.empty).lintWithContext(env, code, COMPOSE_RUNTIME_STUBS)
        findings.map { it.entity.location.source.line to it.message.substringBefore(", which no key") } shouldBe listOf(
            12 to "The remember calculation reads `suffix`",
            13 to "The remember calculation reads `query`",
            14 to "The remember calculation reads `suffix`, `query`",
            15 to "The remember calculation reads `onPick`",
            16 to "The remember calculation reads `item`",
            17 to "The remember calculation reads `it`",
            18 to "The remember calculation reads `suffix`",
            19 to "The remember calculation reads `suffix`",
        )
    }

    @Test
    fun `does not report a calculation whose inputs are keys or are declared inside it`() {
        val code = """
            import androidx.compose.runtime.Composable
            import androidx.compose.runtime.getValue
            import androidx.compose.runtime.mutableStateOf
            import androidx.compose.runtime.remember
            import androidx.compose.runtime.rememberUpdatedState
            import androidx.compose.runtime.setValue

            class User(val id: Int, val name: String)

            val shared = listOf("a")

            fun remember(key: String, block: () -> Int): Int = block() + key.length

            @Composable
            fun Screen(user: User, items: List<String>, suffix: String, onPick: (String) -> Unit): Int {
                var query by remember { mutableStateOf("") }
                val currentOnPick by rememberUpdatedState(onPick)
                val prefix = suffix.trim()
                val unkeyed = remember { items.size + suffix.length + query.length }
                val keyed = remember(items, suffix, query) { items.map { it + suffix + query } }
                val byMember = remember(user.id) { user.name }
                val updated = remember(items) { { currentOnPick(items.joinToString()) } }
                val inner = remember(items) { items.map { item -> item.length } }
                val local = remember(items) {
                    val count = items.size
                    count * 2
                }
                val plain = remember(items) { items.size + prefix.length + shared.size }
                val other = remember(suffix) { shared.size }
                val shouldError = remember(items) { suffix }
                query = suffix
                updated()
                return unkeyed + keyed.size + byMember.length + inner.size + local + plain + other + shouldError.length
            }
        """.trimIndent()
        val findings = NoMissingRememberKeys(Config.empty).lintWithContext(env, code, COMPOSE_RUNTIME_STUBS)
        findings.map { it.entity.location.source.line } shouldBe listOf(30)
    }
}
