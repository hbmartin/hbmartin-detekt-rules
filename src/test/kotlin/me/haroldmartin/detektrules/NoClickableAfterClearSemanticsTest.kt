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
    fun `takes the last onClick before the block ends or returns as the one that counts`() {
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
            }
        """.trimIndent()
        val findings = NoClickableAfterClearSemantics(Config.empty).lintWithContext(env, code, *COMPOSE_MODIFIER_STUBS)
        findings.map { it.entity.location.source.line } shouldBe listOf(18, 24, 30, 39)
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

            sealed interface Target

            open class Item(val name: String) : Target

            class Special(name: String) : Item(name)

            class Group(val size: Int) : Target

            fun find(): Mode = Mode.VIEW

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
        findings.map { it.entity.location.source.line } shouldBe listOf(46, 54, 71)
    }

    @Test
    fun `takes an onClick that a return hands back as the last one before that exit`() {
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
            }
        """.trimIndent()
        val findings = NoClickableAfterClearSemantics(Config.empty).lintWithContext(env, code, *COMPOSE_MODIFIER_STUBS)
        findings.map { it.entity.location.source.line } shouldBe listOf(20, 33, 39, 53)
    }

    @Test
    fun `takes an onClick that can be null in a place it does not read as one that may undo the action`() {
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
            }
        """.trimIndent()
        val findings = NoClickableAfterClearSemantics(Config.empty).lintWithContext(env, code, *COMPOSE_MODIFIER_STUBS)
        findings.map { it.entity.location.source.line } shouldBe listOf(15, 25, 31, 41, 51, 63)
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
    fun `tells a receiver that a scope function hands on from another one`() {
        val code = """
            import androidx.compose.foundation.clickable
            import androidx.compose.ui.Modifier
            import androidx.compose.ui.semantics.SemanticsPropertyReceiver
            import androidx.compose.ui.semantics.clearAndSetSemantics
            import androidx.compose.ui.semantics.onClick

            fun open(): Boolean = true

            fun SemanticsPropertyReceiver.styled(block: SemanticsPropertyReceiver.() -> Unit) = block()

            fun modifiers(onOpen: () -> Unit, other: SemanticsPropertyReceiver) {
                Modifier
                    .clearAndSetSemantics {
                        onClick { open() }
                        with(other) { onClick(action = null) }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        onClick { open() }
                        other.run { onClick(action = null) }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        onClick { open() }
                        other.apply { run { onClick(action = null) } }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        onClick { open() }
                        with(other) {
                            onClick(action = null)
                            return@clearAndSetSemantics
                        }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        onClick { open() }
                        with(this) { onClick(action = null) }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        onClick { open() }
                        apply { run { onClick(action = null) } }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        onClick { open() }
                        run { with((this)) { onClick(action = null) } }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        onClick { open() }
                        styled { onClick(action = null) }
                    }
                    .clickable(onClick = onOpen)
                Modifier
                    .clearAndSetSemantics {
                        onClick { open() }
                        with(this) {
                            onClick(action = null)
                            return@clearAndSetSemantics
                        }
                    }
                    .clickable(onClick = onOpen)
            }
        """.trimIndent()
        val findings = NoClickableAfterClearSemantics(Config.empty).lintWithContext(env, code, *COMPOSE_MODIFIER_STUBS)
        findings.map { it.entity.location.source.line } shouldBe listOf(44, 50, 56, 62, 71)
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
    fun `reports clearing in finally after early return, in receiver before selector return, and via omitted action`() {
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
                        onClick(label = "Show") { open() }
                        onClick(label = "Hide")
                    }
                    .clickable(onClick = onOpen)
            }
        """.trimIndent()
        val findings = NoClickableAfterClearSemantics(Config.empty).lintWithContext(env, code, *COMPOSE_MODIFIER_STUBS)
        findings.map { it.entity.location.source.line } shouldBe listOf(18, 31, 41, 48, 54)
    }
}
