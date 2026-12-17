package me.haroldmartin.detektrules

import dev.detekt.test.utils.compileContentForTest
import io.kotest.matchers.shouldBe
import org.jetbrains.kotlin.psi.KtDeclaration
import org.junit.jupiter.api.Test

internal class CoverageQueriesTest {
    @Test
    fun `preserves cycle answers after warming the cache from another entry`() {
        val (a, b, h, x) = compileContentForTest(
            """
            val a = false
            val b = false
            val h = false
            val x = false
            """.trimIndent(),
        ).declarations

        fun answerForX(warmCache: Boolean): Boolean {
            val coverage = CoverageQueries()
            val query = coverage.query<KtDeclaration, Boolean>(onCycle = false)

            fun resolve(key: KtDeclaration): Boolean = query.resolve(key) {
                when (this) {
                    a -> resolve(h) || resolve(b)
                    b -> resolve(a)
                    h -> resolve(x) || resolve(a)
                    x -> !resolve(h)
                    else -> error("Unexpected query key")
                }
            }

            if (warmCache) resolve(b) shouldBe true
            return resolve(x)
        }

        answerForX(warmCache = false) shouldBe true
        answerForX(warmCache = true) shouldBe true
    }

    @Test
    fun `evaluates each shared cycle entry once when sibling frames differ`() {
        val depth = 28
        val keys = compileContentForTest(
            (0..depth).joinToString("\n") { level ->
                """
                val items$level = false
                val left$level = false
                val right$level = false
                """.trimIndent()
            },
        ).declarations.chunked(3)
        val coverage = CoverageQueries()
        val getters = coverage.query<KtDeclaration, Boolean>(onCycle = false)
        val expressions = coverage.query<KtDeclaration, Boolean>(onCycle = false, cacheCompleted = false)
        val evaluations = IntArray(depth + 1)

        fun covered(level: Int): Boolean {
            val (getter, left, right) = keys[level]
            return getters.resolve(getter) {
                evaluations[level] += 1
                evaluations[level] shouldBe 1
                val predecessorsCovered = level == 0 || listOf(left, right).all { branch ->
                    expressions.resolve(branch) { covered(level - 1) }
                }
                predecessorsCovered && !covered(level)
            }
        }

        covered(depth) shouldBe true
        evaluations.toList() shouldBe List(depth + 1) { 1 }
    }
}
