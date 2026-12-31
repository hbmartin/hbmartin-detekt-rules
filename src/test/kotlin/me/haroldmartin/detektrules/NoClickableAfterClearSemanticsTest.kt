package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.test.junit.KotlinCoreEnvironmentTest
import dev.detekt.test.lintWithContext
import dev.detekt.test.utils.KotlinEnvironmentContainer
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

@KotlinCoreEnvironmentTest
internal class NoClickableAfterClearSemanticsTest(private val env: KotlinEnvironmentContainer) {
    @Test
    fun `reports a click modifier that comes after clearAndSetSemantics in its chain`() {
        val code = """
            import androidx.compose.foundation.clickable
            import androidx.compose.foundation.combinedClickable
            import androidx.compose.foundation.layout.padding
            import androidx.compose.foundation.selection.selectable
            import androidx.compose.foundation.selection.toggleable
            import androidx.compose.foundation.selection.triStateToggleable
            import androidx.compose.ui.Modifier
            import androidx.compose.ui.semantics.clearAndSetSemantics

            fun modifiers(base: Modifier, onClick: () -> Unit) {
                Modifier.clearAndSetSemantics { }.clickable(onClick = onClick)
                Modifier.clearAndSetSemantics { }.padding().combinedClickable(onClick = onClick)
                base.clearAndSetSemantics { }.selectable(selected = true, onClick = onClick)
                (Modifier.clearAndSetSemantics { }).toggleable(value = true, onValueChange = { })
                Modifier.clearAndSetSemantics { }.then(base).triStateToggleable(state = true, onClick = onClick)
                Modifier
                    .clearAndSetSemantics { }
                    .clickable { onClick() }
            }
        """.trimIndent()
        val findings = NoClickableAfterClearSemantics(Config.empty).lintWithContext(env, code, *COMPOSE_MODIFIER_STUBS)
        findings.map { it.entity.location.source.line } shouldBe listOf(11, 12, 13, 14, 15, 18)
        findings.map { it.message.substringBefore(" comes after") } shouldBe listOf(
            "`clickable`",
            "`combinedClickable`",
            "`selectable`",
            "`toggleable`",
            "`triStateToggleable`",
            "`clickable`",
        )
    }

    @Test
    fun `does not report a click modifier that clearAndSetSemantics does not come before`() {
        val code = """
            import androidx.compose.foundation.clickable
            import androidx.compose.ui.Modifier
            import androidx.compose.ui.semantics.clearAndSetSemantics
            import androidx.compose.ui.semantics.semantics

            class Chain {
                fun clearAndSetSemantics(properties: () -> Unit): Chain = also { properties() }
                fun clickable(onClick: () -> Unit): Chain = also { onClick() }
            }

            fun modifiers(base: Modifier, onClick: () -> Unit) {
                Modifier.clickable(onClick = onClick).clearAndSetSemantics { }
                Modifier.semantics { }.clickable(onClick = onClick)
                val cleared = Modifier.clearAndSetSemantics { }
                cleared.clickable(onClick = onClick)
                base.then(Modifier.clearAndSetSemantics { }).clickable(onClick = onClick)
                Modifier.clickable(onClick = onClick)
                Chain().clearAndSetSemantics { }.clickable(onClick)
                Modifier.clearAndSetSemantics { }.clickable(onClick = onClick)
            }
        """.trimIndent()
        val findings = NoClickableAfterClearSemantics(Config.empty).lintWithContext(env, code, *COMPOSE_MODIFIER_STUBS)
        findings.map { it.entity.location.source.line } shouldBe listOf(19)
    }

    @Test
    fun `does not report a chain whose clearing block sets the click action itself`() {
        val code = """
            import androidx.compose.foundation.clickable
            import androidx.compose.foundation.selection.toggleable
            import androidx.compose.ui.Modifier
            import androidx.compose.ui.semantics.clearAndSetSemantics
            import androidx.compose.ui.semantics.onClick

            fun open(): Boolean = true

            fun modifiers(onOpen: () -> Unit, isShown: Boolean, action: (() -> Boolean)?) {
                Modifier.clearAndSetSemantics { onClick { open() } }.clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        contentDescription = "Open"
                        onClick(label = "Open") { open() }
                    }
                    .toggleable(value = true, onValueChange = { })
                Modifier.clearAndSetSemantics { onClick { open() } }.clearAndSetSemantics { }.clickable(onClick = onOpen)
                Modifier.clearAndSetSemantics { }.clearAndSetSemantics { onClick { open() } }.clickable(onClick = onOpen)
                Modifier.clearAndSetSemantics { contentDescription = "Open" }.clickable(onClick = onOpen)
                Modifier.clearAndSetSemantics { open() }.clickable(onClick = onOpen)
                Modifier.clearAndSetSemantics { if (isShown) onClick { open() } }.clickable(onClick = onOpen)
                Modifier.clearAndSetSemantics { onClick(action = null) }.clickable(onClick = onOpen)
                Modifier.clearAndSetSemantics { onClick(label = "Open", action = action) }.clickable(onClick = onOpen)
                Modifier.clearAndSetSemantics { this.onClick { open() } }.clickable(onClick = onOpen)
                if (action != null) Modifier.clearAndSetSemantics { onClick(action = action) }.clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        if (isShown) onClick(label = "Hide") { open() } else onClick(label = "Show") { open() }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        when {
                            isShown -> onClick(label = "Hide") { open() }
                            else -> {
                                contentDescription = "Show"
                                onClick { open() }
                            }
                        }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics { if (isShown) onClick { open() } else onClick(action = action) }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        when {
                            isShown -> onClick { open() }
                        }
                    }
                    .clickable(onClick = onOpen)
            }
        """.trimIndent()
        val findings = NoClickableAfterClearSemantics(Config.empty).lintWithContext(env, code, *COMPOSE_MODIFIER_STUBS)
        findings.map { it.entity.location.source.line } shouldBe listOf(18, 19, 20, 21, 22, 23, 44, 51)
    }

    @Test
    fun `reports a clearing block that can leave before it sets the click action`() {
        val code = """
            import androidx.compose.foundation.clickable
            import androidx.compose.ui.Modifier
            import androidx.compose.ui.semantics.SemanticsPropertyReceiver
            import androidx.compose.ui.semantics.clearAndSetSemantics
            import androidx.compose.ui.semantics.onClick

            fun open(): Boolean = true

            fun modifiers(onOpen: () -> Unit, isShown: Boolean, labels: List<String>) {
                Modifier
                    .clearAndSetSemantics {
                        if (!isShown) return@clearAndSetSemantics
                        onClick { open() }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        if (isShown) {
                            if (labels.isEmpty()) return@clearAndSetSemantics
                            onClick(label = "Hide") { open() }
                        } else {
                            onClick(label = "Show") { open() }
                        }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        labels.forEach { if (it.isEmpty()) return@clearAndSetSemantics }
                        onClick { open() }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics(
                        fun SemanticsPropertyReceiver.() {
                            if (!isShown) return
                            onClick { open() }
                        },
                    )
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        onClick(label = labels.firstOrNull() ?: return@clearAndSetSemantics) { open() }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        if (labels.firstOrNull()?.isEmpty() ?: return@clearAndSetSemantics) {
                            onClick(label = "Empty") { open() }
                        } else {
                            onClick { open() }
                        }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        labels.forEach { if (it.isEmpty()) return@forEach }
                        onClick { open() }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        onClick { open() }
                        if (!isShown) return@clearAndSetSemantics
                        contentDescription = "Open"
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        if (isShown) {
                            onClick(label = "Hide") { open() }
                            return@clearAndSetSemantics
                        } else {
                            onClick(label = "Show") { open() }
                        }
                        contentDescription = "Open"
                    }
                    .clickable(onClick = onOpen)
                Modifier.clearAndSetSemantics { run { onClick { open() } } }.clickable(onClick = onOpen)
            }
        """.trimIndent()
        val findings = NoClickableAfterClearSemantics(Config.empty).lintWithContext(env, code, *COMPOSE_MODIFIER_STUBS)
        findings.map { it.entity.location.source.line } shouldBe listOf(15, 25, 31, 39, 44, 53, 78)
    }

    @Test
    fun `tells a when that always runs a branch from one that can skip them all`() {
        val code = """
            import androidx.compose.foundation.clickable
            import androidx.compose.ui.Modifier
            import androidx.compose.ui.semantics.clearAndSetSemantics
            import androidx.compose.ui.semantics.onClick

            fun open(): Boolean = true

            enum class Mode { VIEW, EDIT }

            sealed interface Target

            class Item(val name: String) : Target

            class Group(val size: Int) : Target

            fun modifiers(onOpen: () -> Unit, isShown: Boolean, mode: Mode, target: Target, count: Int, any: Any) {
                Modifier
                    .clearAndSetSemantics {
                        when (mode) {
                            Mode.VIEW -> onClick(label = "View") { open() }
                            Mode.EDIT -> onClick(label = "Edit") { open() }
                        }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        when (isShown) {
                            true -> onClick(label = "Hide") { open() }
                            false -> onClick(label = "Show") { open() }
                        }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        when (target) {
                            is Item -> onClick(label = target.name) { open() }
                            is Group -> onClick(label = "Group") { open() }
                        }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        when (count) {
                            0 -> onClick { open() }
                        }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        when (mode) {
                            Mode.VIEW -> onClick(label = "View") { open() }
                            Mode.EDIT -> open()
                        }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        when (any) {
                            is Item -> onClick(label = any.name) { open() }
                            is Group -> onClick(label = "Group") { open() }
                        }
                    }
                    .clickable(onClick = onOpen)
                if (any !is Target) return
                Modifier
                    .clearAndSetSemantics {
                        when (any) {
                            is Item -> onClick(label = any.name) { open() }
                            is Group -> onClick(label = "Group") { open() }
                        }
                    }
                    .clickable(onClick = onOpen)
            }
        """.trimIndent()
        val findings = NoClickableAfterClearSemantics(Config.empty).lintWithContext(env, code, *COMPOSE_MODIFIER_STUBS)
        findings.map { it.entity.location.source.line } shouldBe listOf(47, 55, 63)
    }

    @Test
    fun `does not report a block that has set the click action by the time it returns`() {
        val code = """
            import androidx.compose.foundation.clickable
            import androidx.compose.ui.Modifier
            import androidx.compose.ui.semantics.SemanticsPropertyReceiver
            import androidx.compose.ui.semantics.clearAndSetSemantics
            import androidx.compose.ui.semantics.onClick

            fun open(): Boolean = true

            fun modifiers(
                onOpen: () -> Unit,
                isShown: Boolean,
                isEmpty: Boolean,
                action: (() -> Boolean)?,
                other: SemanticsPropertyReceiver,
            ) {
                Modifier
                    .clearAndSetSemantics {
                        if (isShown) {
                            onClick(label = "Hide") { open() }
                            return@clearAndSetSemantics
                        }
                        onClick(label = "Show") { open() }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        if (isShown) {
                            onClick(label = "Hide") { open() }
                            if (isEmpty) return@clearAndSetSemantics
                            contentDescription = "Hide"
                            return@clearAndSetSemantics
                        }
                        onClick(label = "Show") { open() }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        if (isShown) {
                            onClick(label = "Hide", action = action)
                            return@clearAndSetSemantics
                        }
                        onClick(label = "Show") { open() }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        if (isShown) {
                            if (isEmpty) {
                                onClick(label = "Hide") { open() }
                                return@clearAndSetSemantics
                            }
                            return@clearAndSetSemantics
                        }
                        onClick(label = "Show") { open() }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        if (isShown) {
                            if (isEmpty) return@clearAndSetSemantics
                            onClick(label = "Hide") { open() }
                            return@clearAndSetSemantics
                        }
                        onClick(label = "Show") { open() }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        if (isShown) {
                            with(other) {
                                onClick(label = "Hide") { open() }
                                return@clearAndSetSemantics
                            }
                        }
                        onClick(label = "Show") { open() }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        if (isShown) {
                            onClick(label = "Hide") { open() }
                            with(other) { return@clearAndSetSemantics }
                        }
                        onClick(label = "Show") { open() }
                    }
                    .clickable(onClick = onOpen)
            }
        """.trimIndent()
        val findings = NoClickableAfterClearSemantics(Config.empty).lintWithContext(env, code, *COMPOSE_MODIFIER_STUBS)
        findings.map { it.entity.location.source.line } shouldBe listOf(44, 56, 66, 77)
    }

    @Test
    fun `keeps the action of an earlier onClick when a later one passes none`() {
        val code = """
            import androidx.compose.foundation.clickable
            import androidx.compose.ui.Modifier
            import androidx.compose.ui.semantics.clearAndSetSemantics
            import androidx.compose.ui.semantics.onClick

            fun open(): Boolean = true

            fun modifiers(onOpen: () -> Unit, isShown: Boolean, action: (() -> Boolean)?) {
                Modifier
                    .clearAndSetSemantics {
                        if (isShown) {
                            onClick(label = "Hide") { open() }
                            onClick(label = "Hide", action = null)
                            return@clearAndSetSemantics
                        }
                        onClick(label = "Show") { open() }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        onClick(label = "Show") { open() }
                        onClick(label = "Show", action = action)
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        onClick(label = "Show") { open() }
                        if (isShown) onClick(label = "Hide", action = null)
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        onClick(label = "Show") { open() }
                        if (isShown) {
                            onClick(label = "Hide", action = null)
                            return@clearAndSetSemantics
                        }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        onClick(label = "Show", action = action)
                        onClick(label = "Show") { open() }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        onClick(label = "Show") { open() }
                        if (isShown) onClick(label = "Hide") { open() }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        if (isShown) {
                            onClick(label = "Hide", action = null)
                            onClick(label = "Hide") { open() }
                            return@clearAndSetSemantics
                        }
                        onClick(label = "Show") { open() }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        onClick(label = "Show") { open() }
                        if (isShown) return@clearAndSetSemantics
                        contentDescription = "Show"
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        onClick(label = "Show", action = action)
                        onClick(label = "Hide", action = null)
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        if (isShown) {
                            onClick(label = "Hide", action = null)
                            return@clearAndSetSemantics
                        }
                        onClick(label = "Show") { open() }
                    }
                    .clickable(onClick = onOpen)
            }
        """.trimIndent()
        // Since Compose 1.5 an onClick keeps the action of an earlier one when its own is null, so only the last two
        // chains can end with none.
        val findings = NoClickableAfterClearSemantics(Config.empty).lintWithContext(env, code, *COMPOSE_MODIFIER_STUBS)
        findings.map { it.entity.location.source.line } shouldBe listOf(74, 83)
    }

    @Test
    fun `steps over non-call Modifier extension properties in the chain`() {
        val code = """
            import androidx.compose.foundation.clickable
            import androidx.compose.ui.Modifier
            import androidx.compose.ui.semantics.clearAndSetSemantics

            val Modifier.fillMaxSize: Modifier
                get() = this

            fun modifiers(onOpen: () -> Unit) {
                Modifier.clearAndSetSemantics { contentDescription = "Open" }.fillMaxSize.clickable(onClick = onOpen)
                Modifier.clickable(onClick = onOpen).fillMaxSize.clearAndSetSemantics { contentDescription = "Open" }
            }
        """.trimIndent()
        val findings = NoClickableAfterClearSemantics(Config.empty).lintWithContext(env, code, *COMPOSE_MODIFIER_STUBS)
        findings.map { it.entity.location.source.line } shouldBe listOf(9)
    }

    @Test
    fun `judges a when by the type that its subject has where it stands`() {
        val code = """
            import androidx.compose.foundation.clickable
            import androidx.compose.ui.Modifier
            import androidx.compose.ui.semantics.clearAndSetSemantics
            import androidx.compose.ui.semantics.onClick

            fun open(): Boolean = true

            enum class Mode { VIEW, EDIT }

            interface Marker

            sealed interface Target

            open class Item(val name: String) : Target

            class Special(name: String) : Item(name)

            class Group(val size: Int) : Target

            fun find(): Mode = Mode.VIEW

            fun <T : Mode, N : Mode?> typedModifiers(onOpen: () -> Unit, mode: T, maybeMode: N) {
                Modifier
                    .clearAndSetSemantics {
                        when (mode) {
                            Mode.VIEW -> onClick(label = "View") { open() }
                            Mode.EDIT -> onClick(label = "Edit") { open() }
                        }
                    }
                    .clickable(onClick = onOpen)
                if (maybeMode != null) {
                    Modifier
                        .clearAndSetSemantics {
                            when (maybeMode) {
                                Mode.VIEW -> onClick(label = "View") { open() }
                                Mode.EDIT -> onClick(label = "Edit") { open() }
                            }
                        }
                        .clickable(onClick = onOpen)
                }
            }

            fun modifiers(onOpen: () -> Unit, mode: Mode?, target: Target, any: Any) {
                if (mode != null) {
                    Modifier
                        .clearAndSetSemantics {
                            when (mode) {
                                Mode.VIEW -> onClick(label = "View") { open() }
                                Mode.EDIT -> onClick(label = "Edit") { open() }
                            }
                        }
                        .clickable(onClick = onOpen)
                }
                Modifier
                    .clearAndSetSemantics {
                        when (val found = find()) {
                            Mode.VIEW -> onClick(label = found.name) { open() }
                            Mode.EDIT -> onClick(label = "Edit") { open() }
                        }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        when (val size = target.hashCode()) {
                            0 -> onClick(label = "None") { open() }
                            1 -> onClick(label = size.toString()) { open() }
                        }
                    }
                    .clickable(onClick = onOpen)
                if (target is Item) {
                    Modifier
                        .clearAndSetSemantics {
                            when (target) {
                                is Special -> onClick(label = target.name) { open() }
                            }
                        }
                        .clickable(onClick = onOpen)
                }
                if (any is Target && any is Marker) {
                    Modifier
                        .clearAndSetSemantics {
                            when (any) {
                                is Item -> onClick(label = any.name) { open() }
                                is Group -> onClick(label = "Group") { open() }
                            }
                        }
                        .clickable(onClick = onOpen)
                }
                if (any is Target) {
                    Modifier
                        .clearAndSetSemantics {
                            when (val found = any) {
                                is Item -> onClick(label = found.name) { open() }
                                is Group -> onClick(label = "Group") { open() }
                            }
                        }
                        .clickable(onClick = onOpen)
                    Modifier
                        .clearAndSetSemantics {
                            when (val found: Any = any) {
                                is Item -> onClick(label = found.name) { open() }
                            }
                        }
                        .clickable(onClick = onOpen)
                }
            }
        """.trimIndent()
        val findings = NoClickableAfterClearSemantics(Config.empty).lintWithContext(env, code, *COMPOSE_MODIFIER_STUBS)
        findings.map { it.entity.location.source.line } shouldBe listOf(69, 77, 104)
    }

    @Test
    fun `takes a when over a subject of more than one type to run a branch only when they cover one of them`() {
        val code = """
            import androidx.compose.foundation.clickable
            import androidx.compose.ui.Modifier
            import androidx.compose.ui.semantics.clearAndSetSemantics
            import androidx.compose.ui.semantics.onClick

            fun open(): Boolean = true

            interface Marker

            enum class Mode : Marker { VIEW, EDIT }

            sealed interface Target

            open class Item : Target

            open class Group : Target

            sealed interface Other

            open class Left : Other

            fun smartCast(onOpen: () -> Unit, target: Target, any: Any) {
                if (target is Marker) {
                    Modifier.clearAndSetSemantics {
                        when (target) { is Item -> onClick(label = "partial smart cast") { open() } }
                    }.clickable(onClick = onOpen)
                    Modifier.clearAndSetSemantics {
                        when (target) {
                            is Item -> onClick(label = "whole smart cast") { open() }
                            is Group -> onClick { open() }
                        }
                    }.clickable(onClick = onOpen)
                }
                if (any is Marker && any is Mode) {
                    Modifier.clearAndSetSemantics {
                        when (any) {
                            Mode.VIEW -> onClick(label = "whole enum") { open() }
                            Mode.EDIT -> onClick { open() }
                        }
                    }.clickable(onClick = onOpen)
                }
                if (any is Target && any is Other) {
                    Modifier.clearAndSetSemantics {
                        when (any) {
                            is Item -> onClick(label = "one of two sealed types") { open() }
                            is Group -> onClick { open() }
                        }
                    }.clickable(onClick = onOpen)
                }
                if (target !is Marker) return
                Modifier.clearAndSetSemantics {
                    when (target) { is Group -> onClick(label = "partial after return") { open() } }
                }.clickable(onClick = onOpen)
            }

            fun <T> laterBound(onOpen: () -> Unit, target: T) where T : Marker, T : Target {
                Modifier.clearAndSetSemantics {
                    when (target) { is Item -> onClick(label = "partial later bound") { open() } }
                }.clickable(onClick = onOpen)
                Modifier.clearAndSetSemantics {
                    when (target) {
                        is Item -> onClick(label = "whole later bound") { open() }
                        is Group -> onClick { open() }
                    }
                }.clickable(onClick = onOpen)
            }

            fun <T> laterEnum(onOpen: () -> Unit, mode: T) where T : Marker, T : Mode {
                Modifier.clearAndSetSemantics {
                    when (mode) { Mode.VIEW -> onClick(label = "partial later enum") { open() } }
                }.clickable(onClick = onOpen)
            }

            fun <T> laterBoolean(onOpen: () -> Unit, isOpen: T) where T : Comparable<Boolean>, T : Boolean {
                Modifier.clearAndSetSemantics {
                    when (isOpen) { true -> onClick(label = "partial later Boolean") { open() } }
                }.clickable(onClick = onOpen)
            }

            fun ruledOut(onOpen: () -> Unit, target: Target) {
                if (target is Item) return
                Modifier.clearAndSetSemantics {
                    when (target) { is Group -> onClick(label = "ruled out before") { open() } }
                }.clickable(onClick = onOpen)
            }
        """.trimIndent()
        reportedLabels(code) shouldBe listOf(
            "partial smart cast",
            "partial after return",
            "partial later bound",
            "partial later enum",
            "partial later Boolean",
        )
    }

    @Test
    fun `checks a projected when with a later sealed bound or a smart cast to an open class`() {
        val code = """
            import androidx.compose.foundation.clickable
            import androidx.compose.ui.Modifier
            import androidx.compose.ui.semantics.clearAndSetSemantics
            import androidx.compose.ui.semantics.onClick

            interface Marker
            sealed interface Target
            open class OpenItem : Target
            class Special : OpenItem(), Marker
            class Other : OpenItem(), Marker
            class Group : Target, Marker
            class Holder<T>(val value: T)
            class MarkerFirst<T>(val value: T) where T : Marker, T : Target

            fun <T> projected(onOpen: () -> Unit, h: Holder<out T>) where T : Marker, T : Target {
                Modifier.clearAndSetSemantics {
                    when (h.value) {
                        is Special -> onClick(label = "out") { true }
                    }
                }.clickable(onClick = onOpen)
                Modifier.clearAndSetSemantics {
                    when (h.value) {
                        is OpenItem -> onClick(label = "whole out") { true }
                        is Group -> onClick { true }
                    }
                }.clickable(onClick = onOpen)
                Modifier.clearAndSetSemantics {
                    when (h.value) {
                        is Special -> onClick(label = "misses Other") { true }
                        is Group -> onClick { true }
                    }
                }.clickable(onClick = onOpen)
            }

            fun star(onOpen: () -> Unit, h: MarkerFirst<*>) {
                Modifier.clearAndSetSemantics {
                    when (h.value) {
                        is Special -> onClick(label = "star") { true }
                    }
                }.clickable(onClick = onOpen)
                Modifier.clearAndSetSemantics {
                    when (h.value) {
                        is OpenItem -> onClick(label = "whole star") { true }
                        is Group -> onClick { true }
                    }
                }.clickable(onClick = onOpen)
            }

            fun narrowed(onOpen: () -> Unit, h: Holder<out Target>) {
                if (h.value !is OpenItem) return
                Modifier.clearAndSetSemantics {
                    when (h.value) {
                        is Special -> onClick(label = "smart cast") { true }
                    }
                }.clickable(onClick = onOpen)
                Modifier.clearAndSetSemantics {
                    when (h.value) {
                        is Special -> onClick(label = "smart cast with else") { true }
                        else -> onClick { true }
                    }
                }.clickable(onClick = onOpen)
                Modifier.clearAndSetSemantics {
                    when (val f = h.value) {
                        is Special -> onClick(label = "subject variable") { true }
                    }
                }.clickable(onClick = onOpen)
                Modifier.clearAndSetSemantics {
                    when (val f = h.value) {
                        is Special -> onClick(label = "subject variable with else") { true }
                        else -> onClick { true }
                    }
                }.clickable(onClick = onOpen)
            }
        """.trimIndent()
        reportedLabels(code) shouldBe listOf("out", "misses Other", "star", "smart cast", "subject variable")
    }

    @Test
    fun `requires unguarded coverage of each direct subtype of a projected sealed bound`() {
        val code = """
            import androidx.compose.foundation.clickable
            import androidx.compose.ui.Modifier
            import androidx.compose.ui.semantics.clearAndSetSemantics
            import androidx.compose.ui.semantics.onClick

            interface Marker
            sealed interface Target {
                object Empty : Target, Marker
            }
            sealed class Group : Target, Marker
            class Small : Group()
            class Large : Group()
            class Holder<T>(val value: T)

            fun <T> modifiers(onOpen: () -> Unit, h: Holder<out T>, enabled: Boolean) where T : Marker, T : Target {
                Modifier.clearAndSetSemantics {
                    when (h.value) {
                        is Group -> onClick(label = "missing singleton") { true }
                    }
                }.clickable(onClick = onOpen)
                Modifier.clearAndSetSemantics {
                    when (h.value) {
                        is Group -> onClick(label = "whole") { true }
                        Target.Empty -> onClick { true }
                    }
                }.clickable(onClick = onOpen)
                Modifier.clearAndSetSemantics {
                    when (h.value) {
                        is Group if enabled -> onClick(label = "guard") { true }
                        Target.Empty -> onClick { true }
                    }
                }.clickable(onClick = onOpen)
                Modifier.clearAndSetSemantics {
                    when (h.value) {
                        !is Group -> onClick(label = "negated") { true }
                        Target.Empty -> onClick { true }
                    }
                }.clickable(onClick = onOpen)
                Modifier.clearAndSetSemantics {
                    when (h.value) {
                        is Group -> onClick(label = "missing action") { true }
                        Target.Empty -> Unit
                    }
                }.clickable(onClick = onOpen)
                Modifier.clearAndSetSemantics {
                    when (h.value) {
                        is Small, is Large -> onClick(label = "nested") { true }
                        Target.Empty -> onClick { true }
                    }
                }.clickable(onClick = onOpen)
            }

            fun <T> sealedFirst(onOpen: () -> Unit, h: Holder<out T>) where T : Target, T : Marker {
                Modifier.clearAndSetSemantics {
                    when (h.value) {
                        is Small, is Large -> onClick(label = "sealed first") { true }
                        Target.Empty -> onClick { true }
                    }
                }.clickable(onClick = onOpen)
            }

            fun <T> nullable(onOpen: () -> Unit, h: Holder<out T>) where T : Marker?, T : Target? {
                Modifier.clearAndSetSemantics {
                    when (h.value) {
                        is Group -> onClick(label = "missing null") { true }
                        Target.Empty -> onClick { true }
                    }
                }.clickable(onClick = onOpen)
                Modifier.clearAndSetSemantics {
                    when (h.value) {
                        is Group -> onClick(label = "includes null") { true }
                        Target.Empty, null -> onClick { true }
                    }
                }.clickable(onClick = onOpen)
            }
        """.trimIndent()
        // Only the compiler can prove the nested cases here. It requires coverage when Target comes first.
        reportedLabels(code) shouldBe listOf(
            "missing singleton",
            "guard",
            "negated",
            "missing action",
            "nested",
            "missing null",
        )
    }

    @Test
    fun `takes an onClick that a return hands back as run before that exit`() {
        val code = """
            import androidx.compose.foundation.clickable
            import androidx.compose.ui.Modifier
            import androidx.compose.ui.semantics.SemanticsPropertyReceiver
            import androidx.compose.ui.semantics.clearAndSetSemantics
            import androidx.compose.ui.semantics.onClick

            fun open(): Boolean = true

            fun modifiers(
                onOpen: () -> Unit,
                isShown: Boolean,
                action: (() -> Boolean)?,
                other: SemanticsPropertyReceiver,
            ) {
                Modifier
                    .clearAndSetSemantics {
                        onClick(label = "Show") { open() }
                        if (isShown) return@clearAndSetSemantics onClick(label = "Hide", action = null)
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        if (isShown) return@clearAndSetSemantics onClick(label = "Hide") { open() }
                        onClick(label = "Show") { open() }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        onClick(label = "Show") { open() }
                        if (isShown) return@clearAndSetSemantics onClick(label = "Hide", action = action)
                        contentDescription = "Show"
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        if (isShown) return@clearAndSetSemantics with(other) { onClick(label = "Hide") { open() } }
                        onClick(label = "Show") { open() }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics(
                        fun SemanticsPropertyReceiver.() {
                            if (isShown) return onClick(label = "Hide") { open() }
                            onClick(label = "Show") { open() }
                        },
                    )
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        onClick(label = "Show") { open() }
                        if (isShown) return@clearAndSetSemantics run { onClick(label = "Hide", action = null) }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        if (isShown) return@clearAndSetSemantics onClick(label = "Hide", action = action)
                        onClick(label = "Show") { open() }
                    }
                    .clickable(onClick = onOpen)
            }
        """.trimIndent()
        val findings = NoClickableAfterClearSemantics(Config.empty).lintWithContext(env, code, *COMPOSE_MODIFIER_STUBS)
        findings.map { it.entity.location.source.line } shouldBe listOf(39, 59)
    }

    @Test
    fun `does not take an onClick that can be null to undo the action wherever it stands`() {
        val code = """
            import androidx.compose.foundation.clickable
            import androidx.compose.ui.Modifier
            import androidx.compose.ui.semantics.SemanticsPropertyReceiver
            import androidx.compose.ui.semantics.clearAndSetSemantics
            import androidx.compose.ui.semantics.onClick

            fun open(): Boolean = true

            fun modifiers(onOpen: () -> Unit, labels: List<String>, other: SemanticsPropertyReceiver) {
                Modifier
                    .clearAndSetSemantics {
                        onClick { open() }
                        run { onClick(label = "Hide", action = null) }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        onClick { open() }
                        try {
                            open()
                        } finally {
                            onClick(action = null)
                        }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        onClick { open() }
                        for (label in labels) if (label.isEmpty()) onClick(label = label, action = null)
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        onClick { open() }
                        for (label in labels) {
                            if (label.isEmpty()) return@clearAndSetSemantics
                            onClick(label = label, action = null)
                        }
                        onClick { open() }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        onClick { open() }
                        labels.forEach {
                            onClick(label = it, action = null)
                            if (it.isEmpty()) return@clearAndSetSemantics
                        }
                        onClick { open() }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        onClick { open() }
                        try {
                            onClick(action = null)
                            open()
                        } catch (expected: IllegalStateException) {
                            return@clearAndSetSemantics
                        }
                        onClick { open() }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        run { onClick(label = "Hide", action = null) }
                        onClick { open() }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        onClick { open() }
                        other.onClick(label = "Hide", action = null)
                        labels.forEach { other.onClick(label = it, action = null) }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        for (label in labels) {
                            onClick(label = label, action = null)
                            onClick(label = label) { open() }
                            if (label.isEmpty()) return@clearAndSetSemantics
                        }
                        onClick { open() }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        onClick { open() }
                        labels.forEach { if (it.isEmpty()) return@clearAndSetSemantics }
                        run { contentDescription = "Open" }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        run { onClick { open() } }
                        for (label in labels) onClick(label = label) { open() }
                        labels.forEach { onClick(label = it) { open() } }
                    }
                    .clickable(onClick = onOpen)
            }
        """.trimIndent()
        // An onClick in a place that the rule does not read is not taken to set the action, as in the last chain, and
        // one there that passes none does not undo an earlier one either.
        val findings = NoClickableAfterClearSemantics(Config.empty).lintWithContext(env, code, *COMPOSE_MODIFIER_STUBS)
        findings.map { it.entity.location.source.line } shouldBe listOf(100)
    }

    @Test
    fun `counts an onClick only on the receiver of the clearing block`() {
        val code = """
            import androidx.compose.foundation.clickable
            import androidx.compose.ui.Modifier
            import androidx.compose.ui.semantics.SemanticsPropertyReceiver
            import androidx.compose.ui.semantics.clearAndSetSemantics
            import androidx.compose.ui.semantics.onClick

            fun open(): Boolean = true

            fun SemanticsPropertyReceiver.decorate(onOpen: () -> Unit) {
                Modifier.clearAndSetSemantics { this@decorate.onClick { open() } }.clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        onClick { open() }
                        this@decorate.onClick(action = null)
                    }
                    .clickable(onClick = onOpen)
            }

            fun modifiers(onOpen: () -> Unit, other: SemanticsPropertyReceiver) {
                Modifier.clearAndSetSemantics { this@clearAndSetSemantics.onClick { open() } }.clickable(onClick = onOpen)
                Modifier.clearAndSetSemantics { (this).onClick { open() } }.clickable(onClick = onOpen)
                Modifier.clearAndSetSemantics { other.onClick { open() } }.clickable(onClick = onOpen)
                Modifier.clearAndSetSemantics block@{ this@block.onClick { open() } }.clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics(fun SemanticsPropertyReceiver.() { this.onClick { open() } })
                    .clickable(onClick = onOpen)
                with(other) {
                    Modifier.clearAndSetSemantics { this@with.onClick { open() } }.clickable(onClick = onOpen)
                }
            }
        """.trimIndent()
        val findings = NoClickableAfterClearSemantics(Config.empty).lintWithContext(env, code, *COMPOSE_MODIFIER_STUBS)
        findings.map { it.entity.location.source.line } shouldBe listOf(10, 22, 28)
    }

    @Test
    fun `judges an action of a type parameter by its bounds`() {
        val code = """
            import androidx.compose.foundation.clickable
            import androidx.compose.ui.Modifier
            import androidx.compose.ui.semantics.clearAndSetSemantics
            import androidx.compose.ui.semantics.onClick

            fun <T : (() -> Boolean)?> maybe(onOpen: () -> Unit, action: T) {
                Modifier.clearAndSetSemantics { onClick(action = action) }.clickable(onClick = onOpen)
                if (action != null) Modifier.clearAndSetSemantics { onClick(action = action) }.clickable(onClick = onOpen)
            }

            fun <T : () -> Boolean> sure(onOpen: () -> Unit, action: T) {
                Modifier.clearAndSetSemantics { onClick(action = action) }.clickable(onClick = onOpen)
            }
        """.trimIndent()
        val findings = NoClickableAfterClearSemantics(Config.empty).lintWithContext(env, code, *COMPOSE_MODIFIER_STUBS)
        findings.map { it.entity.location.source.line } shouldBe listOf(7)
    }

    @Test
    fun `reads a try by what its blocks set and keeps the action that a finally block passes none for`() {
        val code = """
            import androidx.compose.foundation.clickable
            import androidx.compose.ui.Modifier
            import androidx.compose.ui.semantics.clearAndSetSemantics
            import androidx.compose.ui.semantics.onClick

            fun open(): Boolean = true

            fun modifiers(onOpen: () -> Unit, isShown: Boolean) {
                Modifier
                    .clearAndSetSemantics {
                        try {
                            onClick(label = "Show") { open() }
                            return@clearAndSetSemantics
                        } finally {
                            onClick(label = "Clear", action = null)
                        }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        try {
                            if (isShown) {
                                onClick(label = "Show") { open() }
                                return@clearAndSetSemantics
                            }
                        } finally {
                            onClick(label = "Clear", action = null)
                        }
                        onClick(label = "Fallback") { open() }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        try {
                            if (isShown) return@clearAndSetSemantics onClick(label = "Show") { open() }
                        } finally {
                            onClick(label = "Clear", action = null)
                        }
                        onClick(label = "Fallback") { open() }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        onClick(label = "Show") { open() }
                        if (isShown) onClick(label = "Hide", action = null).also { return@clearAndSetSemantics }
                        onClick(label = "Fallback") { open() }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        try {
                            if (isShown) return@clearAndSetSemantics
                            open()
                        } finally {
                            onClick(label = "Show") { open() }
                        }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        try {
                            open()
                            onClick(label = "Show") { open() }
                        } catch (expected: IllegalStateException) {
                            onClick(label = "Retry") { open() }
                        } catch (expected: IllegalArgumentException) {
                            onClick(label = "Fallback") { open() }
                        }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        try {
                            open()
                        } catch (expected: IllegalStateException) {
                            if (isShown) return@clearAndSetSemantics
                        } finally {
                            onClick(label = "Show") { open() }
                        }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        try {
                            if (isShown) return@clearAndSetSemantics
                        } finally {
                            onClick(label = "Clear", action = null)
                        }
                        onClick(label = "Fallback") { open() }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        try {
                            open()
                            onClick(label = "Show") { open() }
                        } catch (expected: IllegalStateException) {
                            onClick(label = "Retry") { open() }
                        } catch (expected: IllegalArgumentException) {
                            open()
                        }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        try {
                            open()
                        } finally {
                            if (isShown) return@clearAndSetSemantics
                            onClick(label = "Show") { open() }
                        }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        apply { onClick { open() } }
                        with(this) { onClick { open() } }
                    }
                    .clickable(onClick = onOpen)
            }
        """.trimIndent()
        val findings = NoClickableAfterClearSemantics(Config.empty).lintWithContext(env, code, *COMPOSE_MODIFIER_STUBS)
        // The first seven chains have an action however they end. Since Compose 1.5 an `onClick` that passes no action
        // keeps the one that an earlier `onClick` set, in a `finally` block as anywhere else. The last four can end
        // with none: a return before any `onClick`, a second `catch` block without one, a return inside the `finally`
        // block, and `onClick` calls inside `apply`/`with` scope functions.
        findings.map { it.entity.location.source.line } shouldBe listOf(91, 103, 113, 119)
    }

    @Test
    fun `takes a when over a value from Java to run a branch when its branches cover every value`() {
        // A platform type is the subject here, so this snippet needs Java types. CI checks it on Ubuntu and Windows.
        val code = """
            import androidx.compose.foundation.clickable
            import androidx.compose.ui.Modifier
            import androidx.compose.ui.semantics.clearAndSetSemantics
            import androidx.compose.ui.semantics.onClick
            import java.net.Proxy
            import java.util.concurrent.atomic.AtomicReference

            fun open(): Boolean = true

            enum class Mode { VIEW, EDIT }

            sealed interface Target

            class Item(val name: String) : Target

            class Group(val size: Int) : Target

            fun <T : Mode> typedJavaModifier(
                onOpen: () -> Unit,
                ref: AtomicReference<T>,
                outRef: AtomicReference<out Mode>,
            ) {
                Modifier
                    .clearAndSetSemantics {
                        when (ref.get()) {
                            Mode.VIEW -> onClick(label = "View") { open() }
                            Mode.EDIT -> onClick(label = "Edit") { open() }
                        }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        when (outRef.get()) {
                            Mode.VIEW -> onClick(label = "View") { open() }
                            Mode.EDIT -> onClick(label = "Edit") { open() }
                        }
                    }
                    .clickable(onClick = onOpen)
            }

            fun modifiers(onOpen: () -> Unit, proxy: Proxy, text: String, target: Target) {
                Modifier
                    .clearAndSetSemantics {
                        when (java.lang.Boolean.valueOf(text)) {
                            true -> onClick(label = "Hide") { open() }
                            false -> onClick(label = "Show") { open() }
                        }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        when (java.lang.Boolean.valueOf(text)) {
                            true -> onClick(label = "Hide") { open() }
                            false -> onClick(label = "Show") { open() }
                            null -> onClick(label = "Open") { open() }
                        }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        when (val type = proxy.type()) {
                            Proxy.Type.DIRECT -> onClick(label = type.name) { open() }
                            Proxy.Type.HTTP, Proxy.Type.SOCKS -> onClick(label = "Proxy") { open() }
                        }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        when (AtomicReference(target).get()) {
                            is Item -> onClick(label = "Item") { open() }
                            is Group -> onClick(label = "Group") { open() }
                        }
                        contentDescription = "Target"
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        when (val type: Proxy.Type? = proxy.type()) {
                            Proxy.Type.DIRECT -> onClick(label = type.name) { open() }
                            Proxy.Type.HTTP, Proxy.Type.SOCKS -> onClick(label = "Proxy") { open() }
                            null -> onClick(label = "None") { open() }
                        }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        when (java.lang.Boolean.valueOf(text)) {
                            true -> onClick(label = "Hide") { open() }
                            false -> open()
                        }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        when (java.lang.Boolean.valueOf(text)) {
                            true -> onClick(label = "Hide") { open() }
                            false -> onClick(label = "Show") { open() }
                            null -> open()
                        }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        when (val raw: Any = proxy.type()) {
                            Proxy.Type.DIRECT -> onClick(label = raw.toString()) { open() }
                        }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        when (java.lang.String.valueOf(proxy)) {
                            "DIRECT" -> onClick { open() }
                        }
                    }
                    .clickable(onClick = onOpen)
            }
        """.trimIndent()
        val findings = NoClickableAfterClearSemantics(Config.empty).lintWithContext(env, code, *COMPOSE_MODIFIER_STUBS)
        // The last four can end with no action: a `false` branch sets none, an explicit `null` branch sets none, a
        // subject widened to `Any` can skip all branches, and a `when` over a `String` can skip them all.
        findings.map { it.entity.location.source.line } shouldBe listOf(92, 101, 108, 115)
    }

    @Test
    fun `judges nullable, aliased, parenthesized, projected, and cyclic-bound when subjects`() {
        val code = """
            import androidx.compose.foundation.clickable
            import androidx.compose.ui.Modifier
            import androidx.compose.ui.semantics.clearAndSetSemantics
            import androidx.compose.ui.semantics.onClick

            fun open(): Boolean = true

            enum class Mode { VIEW, EDIT }

            sealed interface Target

            open class OpenItem(val name: String) : Target

            class Special(name: String) : OpenItem(name)

            class Group(val size: Int) : Target

            typealias Flag = Boolean
            typealias NullableFlag = Boolean?

            class Holder<T>(val value: T)

            class ModeHolder<T : Mode>(val value: T)

            fun <T : Comparable<T>> cyclic(onOpen: () -> Unit, item: T) {
                Modifier
                    .clearAndSetSemantics {
                        when (item) {
                            item -> onClick(label = "Same") { open() }
                        }
                    }
                    .clickable(onClick = onOpen)
            }

            fun modifiers(
                onOpen: () -> Unit,
                flag: Flag,
                maybeFlag: NullableFlag,
                mode: Mode?,
                outMode: Holder<out Mode>,
                starMode: ModeHolder<*>,
                inBoundedMode: ModeHolder<in Mode>,
                inMode: Holder<in Mode>,
                starAny: Holder<*>,
                outOpenItem: Holder<out OpenItem>,
            ) {
                Modifier
                    .clearAndSetSemantics {
                        when (flag) {
                            true -> onClick(label = "Hide") { open() }
                            false -> onClick(label = "Show") { open() }
                        }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        when (maybeFlag) {
                            true -> onClick(label = "Hide") { open() }
                            false -> onClick(label = "Show") { open() }
                            null -> onClick(label = "Open") { open() }
                        }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        when (mode) {
                            Mode.VIEW -> onClick(label = "View") { open() }
                            Mode.EDIT -> onClick(label = "Edit") { open() }
                            null -> onClick(label = "None") { open() }
                        }
                    }
                    .clickable(onClick = onOpen)
                if (mode != null) {
                    Modifier
                        .clearAndSetSemantics {
                            when ((mode)) {
                                Mode.VIEW -> onClick(label = "View") { open() }
                                Mode.EDIT -> onClick(label = "Edit") { open() }
                            }
                        }
                        .clickable(onClick = onOpen)
                }
                Modifier
                    .clearAndSetSemantics {
                        when (outMode.value) {
                            Mode.VIEW -> onClick(label = "View") { open() }
                            Mode.EDIT -> onClick(label = "Edit") { open() }
                        }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        when (starMode.value) {
                            Mode.VIEW -> onClick(label = "View") { open() }
                            Mode.EDIT -> onClick(label = "Edit") { open() }
                        }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        when (inBoundedMode.value) {
                            Mode.VIEW -> onClick(label = "View") { open() }
                            Mode.EDIT -> onClick(label = "Edit") { open() }
                        }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        when (inMode.value) {
                            Mode.VIEW -> onClick(label = "View") { open() }
                            Mode.EDIT -> onClick(label = "Edit") { open() }
                        }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        when (starAny.value) {
                            Mode.VIEW -> onClick(label = "View") { open() }
                            Mode.EDIT -> onClick(label = "Edit") { open() }
                        }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        when (outOpenItem.value) {
                            is Special -> onClick(label = "Special") { open() }
                        }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        when (mode) {
                            Mode.VIEW -> onClick(label = "View") { open() }
                            Mode.EDIT -> onClick(label = "Edit") { open() }
                            null -> open()
                        }
                    }
                    .clickable(onClick = onOpen)
            }
        """.trimIndent()
        val findings = NoClickableAfterClearSemantics(Config.empty).lintWithContext(env, code, *COMPOSE_MODIFIER_STUBS)
        // Reported: cyclic non-exhaustive bound, contravariant `Holder<in Mode>`, unbounded `Holder<*>`, open-subtype
        // `Holder<out OpenItem>`, and nullable `Mode?` whose `null` branch sets no action.
        findings.map { it.entity.location.source.line } shouldBe listOf(32, 114, 122, 129, 138)
    }

    private fun reportedLabels(code: String): List<String> =
        NoClickableAfterClearSemantics(Config.empty).lintWithContext(env, code, *COMPOSE_MODIFIER_STUBS)
            .map { it.entity.ktElement.parent.text.substringAfter("label = \"").substringBefore("\"") }
}
