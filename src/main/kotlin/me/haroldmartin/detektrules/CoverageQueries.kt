package me.haroldmartin.detektrules

import com.intellij.psi.PsiElement
import java.util.IdentityHashMap

/**
 * Memoized queries for one file visit. A recursive read of an active key returns its query's `onCycle` answer.
 * Cache entries record both the active keys that supplied cutoffs and the inactive keys that were entered normally.
 * Reuse requires the same answers for those keys, even if unrelated frames have entered or left the stack.
 */
internal class CoverageQueries {
    @Suppress("AvoidMutableCollections")
    private val active = mutableSetOf<Entry<*>>()

    @Suppress("AvoidVarsExceptWithDelegate")
    private var current: Dependencies? = null

    fun <K : PsiElement, V> query(onCycle: V, cacheCompleted: Boolean = true): Query<K, V> =
        Query(onCycle, isCaching = cacheCompleted)

    inner class Query<K : PsiElement, V>(private val onCycle: V, private val isCaching: Boolean) {
        @Suppress("AvoidMutableCollections")
        private val entries = IdentityHashMap<K, Entry<V>>()

        fun resolve(key: K, evaluate: K.() -> V): V {
            val entry = entries.getOrPut(key) { Entry() }
            if (entry in active) {
                current?.observeCutoff(entry)
                return onCycle
            }

            val completed = entry.completed?.takeIf { it.dependencies.matches(active) }
            return if (completed == null) {
                evaluateRunning(key, entry, evaluate)
            } else {
                current?.include(completed.dependencies)
                completed.value
            }
        }

        private fun evaluateRunning(key: K, entry: Entry<V>, evaluate: K.() -> V): V {
            val enclosing = current
            val dependencies = Dependencies(entry)
            active.add(entry)
            current = dependencies
            val value = try {
                key.evaluate()
            } finally {
                current = enclosing
                active.remove(entry)
                dependencies.complete(entry)
                enclosing?.include(dependencies)
            }
            if (isCaching) entry.completed = Completed(value, dependencies)
            return value
        }
    }

    // Object identity distinguishes the same PSI element used by different queries.
    private class Entry<V> {
        @Suppress("AvoidVarsExceptWithDelegate")
        var completed: Completed<V>? = null
    }

    private data class Completed<V>(val value: V, val dependencies: Dependencies)

    private class Dependencies(entry: Entry<*>) {
        @Suppress("AvoidMutableCollections")
        private val requiredActive = mutableSetOf<Entry<*>>()

        @Suppress("AvoidMutableCollections")
        private val requiredInactive = mutableSetOf(entry)

        fun observeCutoff(entry: Entry<*>) {
            requiredActive.add(entry)
        }

        fun include(other: Dependencies) {
            requiredActive.addAll(other.requiredActive)
            requiredInactive.addAll(other.requiredInactive)
        }

        fun complete(entry: Entry<*>) {
            // This frame supplied its own cutoff, so callers only need the key to be inactive on entry.
            requiredActive.remove(entry)
        }

        fun matches(active: Set<Entry<*>>): Boolean =
            active.containsAll(requiredActive) && active.none(requiredInactive::contains)
    }
}
