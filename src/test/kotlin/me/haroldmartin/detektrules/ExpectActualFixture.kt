package me.haroldmartin.detektrules

import dev.detekt.api.RequiresAnalysisApi
import dev.detekt.api.Rule
import dev.detekt.test.lintWithContext
import dev.detekt.test.utils.KotlinEnvironmentContainer
import io.kotest.matchers.shouldBe

// The sources of a multiplatform build as detekt analyzes them: in one module, in the order of the file paths. A name
// that both sides declare then means the side that comes first, so the types are in files of their own, and both orders
// are checked. Such a module does not compile.
internal class ExpectActualFixture(
    private val commonTypes: String,
    private val platformTypes: String,
    private val commonApi: String,
    private val platformApi: String,
) {
    // Expects the same findings in both orders: one on every line marked `// reported`, and none anywhere else.
    fun <T> shouldReportMarkedLines(env: KotlinEnvironmentContainer, rule: () -> T)
        where T : Rule, T : RequiresAnalysisApi {
        val commonFirst = arrayOf(commonTypes, platformTypes)
        val platformFirst = arrayOf(platformTypes, commonTypes)
        listOf("common first" to commonFirst, "platform first" to platformFirst).forEach { (order, types) ->
            val inCommon = rule().lintWithContext(env, commonApi, *types, platformApi, allowCompilationErrors = true)
            val onPlatform = rule().lintWithContext(env, platformApi, *types, commonApi, allowCompilationErrors = true)
            val lines = listOf(commonApi to inCommon, platformApi to onPlatform).map { (code, findings) ->
                findings.map { code.lines()[it.entity.location.source.line - 1].trim() }
            }
            order to lines shouldBe (order to listOf(commonApi, platformApi).map(::markedLines))
        }
    }

    private fun markedLines(code: String): List<String> =
        code.lines().map(String::trim).filter { it.endsWith("// reported") }
}
