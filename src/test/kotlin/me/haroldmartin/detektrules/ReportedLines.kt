package me.haroldmartin.detektrules

import dev.detekt.api.RequiresAnalysisApi
import dev.detekt.api.Rule
import dev.detekt.test.lintWithContext
import dev.detekt.test.utils.KotlinEnvironmentContainer
import io.kotest.matchers.shouldBe

// Lints the snippet and expects one finding on every line marked `// reported`, and none anywhere else.
internal fun <T> T.shouldReportMarkedLines(env: KotlinEnvironmentContainer, code: String)
    where T : Rule, T : RequiresAnalysisApi {
    val snippet = code.trimIndent()
    lintWithContext(env, snippet).map { it.entity.location.source.line } shouldBe expectedReportedLines(snippet)
}

internal fun expectedReportedLines(snippet: String): List<Int> =
    snippet.lines().mapIndexedNotNull { index, line -> (index + 1).takeIf { "// reported" in line } }
