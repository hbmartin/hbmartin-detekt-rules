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
    fun `reads names without backticks or type arguments and keeps a lower-case annotation name`() {
        val code = """
            package com.example

            import com.example.markers.Marker as `Ui`
            import q.marker

            @`Preview` fun quoted() = Unit
            @`Ui` fun quotedAlias() = Unit
            @Tagged<String> fun typed() = Unit
            @marker fun lower() = Unit
            @q.other fun lowerQualified() = Unit
        """
        covered(code, "Preview") shouldBe listOf("quoted")
        covered(code, "com.example.markers.Marker") shouldBe listOf("quotedAlias")
        covered(code, "Tagged") shouldBe listOf("typed")
        covered(code, "marker") shouldBe listOf("lower")
        covered(code, "other") shouldBe listOf("lowerQualified")
        covered(code, "*") shouldBe listOf("quoted", "quotedAlias", "typed", "lower", "lowerQualified")
    }

    @Test
    fun `a class around the annotation may be the one that declares it`() {
        val code = """
            package demo

            class Screen {
                annotation class Skip
                @Skip fun inside() = Unit
                class Deeper { @Skip fun deeper() = Unit }
            }
            @Skip fun outside() = Unit
            @Screen.Skip fun qualified() = Unit
        """
        covered(code, "demo.Screen.Skip") shouldBe listOf("inside", "deeper", "qualified")
        covered(code, "demo.Skip") shouldBe listOf("inside", "deeper", "outside")
    }

    @Test
    fun `a class with supertypes may inherit an annotation that only its last name shows`() {
        val code = """
            package demo

            annotation class Skip
            open class Base { annotation class Skip }
            class Child : Base() {
                @Skip fun inherited() = Unit
                @Other fun other() = Unit
                class Inner { @Skip fun throughOuter() = Unit }
            }
            class Plain { @Skip fun plain() = Unit }
            @Skip fun top() = Unit
        """
        val functions = compileContentForTest(code.trimIndent()).collectDescendantsOfType<KtNamedFunction>()
        fun held(vararg patterns: String) = AnnotationPatterns(patterns.toList()).let { matcher ->
            functions.filter { matcher.mayCover(it) }.mapNotNull { it.name }
        }
        // The names in the file do not say that `Skip` in `Child` is `demo.Base.Skip`.
        covered(code, "demo.Base.Skip") shouldBe emptyList()
        held("demo.Base.Skip") shouldBe listOf("inherited", "throughOuter")
        held("**.Base.S*") shouldBe listOf("inherited", "throughOuter")
        held("demo.Skip") shouldBe listOf("inherited", "throughOuter", "plain", "top")
        held("demo.Base.Other", "demo.Base") shouldBe listOf("other")
        held() shouldBe emptyList()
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
