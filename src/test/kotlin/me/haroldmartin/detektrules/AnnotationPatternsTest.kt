package me.haroldmartin.detektrules

import dev.detekt.test.utils.compileContentForTest
import io.kotest.matchers.shouldBe
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.junit.jupiter.api.Test

internal class AnnotationPatternsTest {
    private fun covered(code: String, vararg patterns: String): List<String> {
        val matcher = AnnotationPatterns(patterns.toList())
        return compileContentForTest(code.trimIndent())
            .collectDescendantsOfType<KtNamedFunction>()
            .sortedBy { it.textOffset }
            .filter { matcher.covers(it) }
            .mapNotNull { it.name }
    }

    @Test
    fun `globs stay within one name and match short, nested and qualified names`() {
        val code = """
            package com.example

            import androidx.compose.ui.tooling.preview.Preview
            import dagger.Component

            @Preview fun preview() = Unit
            @WidgetPreview fun widget() = Unit
            @Previewer fun previewer() = Unit
            @Component.Factory fun factory() = Unit
            fun plain() = Unit
        """
        covered(code) shouldBe emptyList()
        covered(code, "Preview") shouldBe listOf("preview")
        covered(code, "*Preview") shouldBe listOf("preview", "widget")
        covered(code, "Preview?*") shouldBe listOf("previewer")
        covered(code, "com.example.*Preview") shouldBe listOf("widget")
        covered(code, "androidx.*.Preview") shouldBe emptyList()
        covered(code, "androidx.**.Preview") shouldBe listOf("preview")
        listOf("Factory", "Component.Factory", "dagger.Component.Factory").forEach { pattern ->
            covered(code, pattern) shouldBe listOf("factory")
        }
    }

    @Test
    fun `imports decide which annotation a written name stands for`() {
        val code = """
            package com.example

            import androidx.compose.runtime.Composable as Ui
            import com.example.markers.Marker as Composable
            import com.example.widgets.*

            @Ui fun aliased() = Unit
            @Composable fun renamedMarker() = Unit
            @androidx.compose.runtime.Composable fun qualified() = Unit
            @Widget fun starImported() = Unit
            @Deprecated("old") fun builtIn() = Unit
        """
        covered(code, "Composable") shouldBe listOf("aliased", "qualified")
        covered(code, "androidx.compose.runtime.Composable") shouldBe listOf("aliased", "qualified")
        covered(code, "Marker") shouldBe listOf("renamedMarker")
        // Without type resolution a name that is not imported may come from the package or a star import.
        covered(code, "com.example.widgets.Widget") shouldBe listOf("starImported")
        covered(code, "com.example.Widget") shouldBe listOf("starImported")
        covered(code, "kotlin.Deprecated") shouldBe listOf("builtIn")
    }

    @Test
    fun `an annotation covers everything it encloses, the file included`() {
        val code = """
            class Plain { fun outside() = Unit }
            @Generated class Screen {
                fun member() { fun local() = Unit }
            }
        """
        covered(code, "Generated") shouldBe listOf("member", "local")
        covered("@file:Generated\n\nfun top() = Unit\nclass Box { fun member() = Unit }", "Generated") shouldBe
            listOf("top", "member")
    }
}
