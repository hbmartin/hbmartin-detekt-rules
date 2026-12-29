package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.test.junit.KotlinCoreEnvironmentTest
import dev.detekt.test.lintWithContext
import dev.detekt.test.utils.KotlinEnvironmentContainer
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

@KotlinCoreEnvironmentTest
internal class NoDuplicateKeysInMapOfTest(private val env: KotlinEnvironmentContainer) {
    @Test
    fun `reports every entry after the first with the same constant key`() {
        val code = """
        fun probe() {
            println(mapOf("http" to 80, "https" to 443, "http" to 8080, "http" to 8081))
        }
        """
        val findings = NoDuplicateKeysInMapOf(Config.empty).lintWithContext(env, code)
        findings.map { it.message } shouldBe listOf(
            "Key `\"http\"` is already in this `mapOf`, which keeps only the last value given for it",
            "Key `\"http\"` is already in this `mapOf`, which keeps only the last value given for it",
        )
        findings.map { it.entity.location.source.column } shouldBe listOf(57, 73)
    }

    @Test
    fun `compares constants, enum entries, objects and stable names`() {
        NoDuplicateKeysInMapOf(Config.empty).shouldReportMarkedLines(
            env,
            """
            enum class Color { RED, GREEN }
            object Marker
            const val HTTP = "http"
            fun probe(key: String, other: String) {
                val local = key.trim()
                println(
                    mapOf(
                        HTTP to 1,
                        "http" to 2, // reported
                        "https" to 3,
                    ),
                )
                println(
                    mapOf(
                        Color.RED to 1,
                        Color.GREEN to 2,
                        Color.RED to 3, // reported
                    ),
                )
                println(
                    mapOf(
                        Marker to 1,
                        Marker to 2, // reported
                        key to 3,
                        other to 4,
                        (key) to 5, // reported
                        local to 6,
                        local to 7, // reported
                        null to 8,
                        null to 9, // reported
                        -1 to 10,
                        -1 to 11, // reported
                    ),
                )
            }
            """,
        )
    }

    @Test
    fun `reads keys from Pair and checks the other map builders`() {
        NoDuplicateKeysInMapOf(Config.empty).shouldReportMarkedLines(
            env,
            """
            import kotlinx.collections.immutable.persistentMapOf

            fun probe() {
                println(
                    mapOf(
                        Pair("a", 1),
                        "a" to 2, // reported
                        Pair("a", 3), // reported
                        Pair(first = "b", second = 4),
                    ),
                )
                println(
                    mutableMapOf(
                        1 to "x",
                        1 to "y", // reported
                    ),
                )
                println(
                    sortedMapOf(
                        1 to "x",
                        1 to "y", // reported
                    ),
                )
                println(
                    persistentMapOf(
                        1 to "x",
                        1 to "y", // reported
                    ),
                )
            }
            """,
        )
    }

    @Test
    fun `reads keys from a qualified Pair, named arguments, dot-qualified to, and companion objects`() {
        NoDuplicateKeysInMapOf(Config.empty).shouldReportMarkedLines(
            env,
            """
            class Host { companion object }
            fun probe() {
                println(
                    mapOf(
                        "http" to 80,
                        kotlin.Pair("http", 8080), // reported
                        Pair(second = 8081, first = "http"), // reported
                        "http".to(8082), // reported
                        Pair(second = "http", first = "https"),
                        kotlin.Pair("ftp", 21),
                        Pair(first = "ssh", second = 22),
                        "dns".to(53),
                    ),
                )
                println(
                    mapOf(
                        Host to 1,
                        Host to 2, // reported
                        Host.Companion to 3, // reported
                    ),
                )
            }
            """,
        )
    }

    @Test
    fun `does not report keys that differ, keys from calls, or other collections`() {
        NoDuplicateKeysInMapOf(Config.empty).shouldReportMarkedLines(
            env,
            """
            class Box(var changing: String)
            infix fun String.with(value: Int): Pair<String, Int> = Pair(this, value)
            fun probe(key: String, box: Box, pairs: Array<Pair<String, Int>>) {
                println(mapOf(1 to "int", 1L to "long", 1.0 to "double", "1" to "text", '1' to "char"))
                println(mapOf(key.trim() to 1, key.trim() to 2))
                println(mapOf(box.changing to 1, box.changing to 2))
                println(mapOf("a" with 1, "a" with 2))
                println(mapOf(*pairs, "a" to 1))
                println(mapOf("a" to 1) + mapOf("a" to 2))
                println(listOf("a" to 1, "a" to 2))
                println(setOf("a", "a"))
                println(mapOf("a" to 1, "b" to 1))
                println(
                    mapOf(
                        "a" to 1,
                        "a" to 2, // reported
                    ),
                )
            }
            """,
        )
    }
}
