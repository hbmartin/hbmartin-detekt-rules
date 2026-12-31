package me.haroldmartin.detektrules

// Stand-ins for the Compose declarations that the rules look for, declared in the packages that Compose declares them
// in, so that snippets resolve to the same fully qualified names. Pass them to `lintWithContext` as extra files.
internal val COMPOSE_MODIFIER_STUBS = arrayOf(
    """
    package androidx.compose.ui

    interface Modifier {
        infix fun then(other: Modifier): Modifier = other

        companion object : Modifier
    }
    """,
    """
    package androidx.compose.ui.semantics

    import androidx.compose.ui.Modifier

    interface SemanticsPropertyReceiver {
        var contentDescription: String
    }

    // Compose gives `action` no default value, so `onClick(label = "Open")` does not compile.
    fun SemanticsPropertyReceiver.onClick(label: String? = null, action: (() -> Boolean)?) {
        contentDescription = label + action?.invoke()
    }

    fun Modifier.clearAndSetSemantics(properties: (SemanticsPropertyReceiver.() -> Unit)): Modifier =
        also { properties.hashCode() }

    fun Modifier.semantics(mergeDescendants: Boolean = false, properties: (SemanticsPropertyReceiver.() -> Unit)): Modifier =
        also { properties.hashCode() + mergeDescendants.hashCode() }
    """,
    """
    package androidx.compose.foundation

    import androidx.compose.ui.Modifier

    fun Modifier.clickable(enabled: Boolean = true, onClick: () -> Unit): Modifier = also { if (enabled) onClick() }

    fun Modifier.combinedClickable(onLongClick: (() -> Unit)? = null, onClick: () -> Unit): Modifier =
        also { onLongClick?.invoke() ?: onClick() }
    """,
    """
    package androidx.compose.foundation.layout

    import androidx.compose.ui.Modifier

    fun Modifier.padding(): Modifier = this
    """,
    """
    package androidx.compose.foundation.selection

    import androidx.compose.ui.Modifier

    fun Modifier.selectable(selected: Boolean, onClick: () -> Unit): Modifier = also { if (selected) onClick() }

    fun Modifier.toggleable(value: Boolean, onValueChange: (Boolean) -> Unit): Modifier = also { onValueChange(!value) }

    fun Modifier.triStateToggleable(state: Boolean, onClick: () -> Unit): Modifier = also { if (state) onClick() }
    """,
)

internal const val COMPOSE_RUNTIME_STUBS = """
    package androidx.compose.runtime

    import kotlin.reflect.KProperty

    annotation class Composable

    interface State<out T> {
        val value: T
    }

    interface MutableState<T> : State<T> {
        override var value: T
    }

    operator fun <T> State<T>.getValue(thisObj: Any?, property: KProperty<*>): T = value

    operator fun <T> MutableState<T>.setValue(thisObj: Any?, property: KProperty<*>, value: T) {
        this.value = value
    }

    fun <T> mutableStateOf(value: T): MutableState<T> = object : MutableState<T> {
        override var value: T = value
    }

    fun <T> rememberUpdatedState(newValue: T): State<T> = mutableStateOf(newValue)

    fun <T> derivedStateOf(calculation: () -> T): State<T> = mutableStateOf(calculation())

    inline fun <T> remember(crossinline calculation: () -> T): T = calculation()

    inline fun <T> remember(key1: Any?, crossinline calculation: () -> T): T = calculation().also { key1.hashCode() }

    inline fun <T> remember(key1: Any?, key2: Any?, crossinline calculation: () -> T): T =
        calculation().also { key1.hashCode() + key2.hashCode() }

    inline fun <T> remember(key1: Any?, key2: Any?, key3: Any?, crossinline calculation: () -> T): T =
        calculation().also { key1.hashCode() + key2.hashCode() + key3.hashCode() }

    inline fun <T> remember(vararg keys: Any?, crossinline calculation: () -> T): T = calculation().also { keys.size }
"""
