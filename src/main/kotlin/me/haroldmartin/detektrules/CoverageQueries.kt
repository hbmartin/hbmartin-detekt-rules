package me.haroldmartin.detektrules

import com.intellij.psi.PsiElement
import java.util.IdentityHashMap

/**
 * Memoized queries for one file visit. A recursive read of an active key returns its query's `onCycle` answer.
 *
 * Results that encounter no cycle cutoffs are settled for the rest of the visit. Cycle-dependent results record
 * the active keys that supplied cutoffs and the cyclic inactive keys entered normally, and are reused whenever
 * the current active stack has the same active/inactive state for those keys — even if unrelated frames have
 * entered or left the stack. A chain that adds a distinct cycle at each level can retain a quadratic number
 * of dependency entries.
 *
 * Callers must pass deterministic, key-consistent `evaluate` lambdas on a single thread. Queries created with
 * `cacheCompleted = false` still participate in cycle detection and propagate dependencies to enclosing queries
 * without caching their own completed results.
 */
internal class CoverageQueries {
    // Matching can iterate this set. LinkedHashSet keeps iteration proportional to the live stack depth.
    @Suppress("AvoidMutableCollections")
    private val active = LinkedHashSet<Entry<*>>()

    @Suppress("AvoidVarsExceptWithDelegate")
    private var current: Dependencies? = null

    fun <K : PsiElement, V> query(onCycle: V, cacheCompleted: Boolean = true): Query<K, V> =
        Query(onCycle, isCaching = cacheCompleted)

    inner class Query<K : PsiElement, V>(private val onCycle: V, private val isCaching: Boolean) {
        @Suppress("AvoidMutableCollections")
        private val entries = IdentityHashMap<K, Entry<V>>()

        fun resolve(key: K, evaluate: K.() -> V): V {
            val entry = entries.getOrPut(key) { Entry() }
            val enclosing = current
            if (enclosing != null && entry in active) {
                enclosing.observeCutoff(entry)
                return onCycle
            }

            val settled = entry.settled
            val completed = if (settled == null) entry.findMatch(active) else null
            return when {
                settled != null -> {
                    settled.value
                }

                completed != null -> {
                    enclosing?.include(
                        activeSet = completed.requiredActive,
                        inactiveSet = completed.requiredInactive,
                    )
                    completed.value
                }

                else -> {
                    evaluateRunning(key, entry, evaluate)
                }
            }
        }

        private fun evaluateRunning(key: K, entry: Entry<V>, evaluate: K.() -> V): V {
            val enclosing = current
            val dependencies = Dependencies()
            active.add(entry)
            current = dependencies
            val value = try {
                key.evaluate()
            } finally {
                current = enclosing
                active.remove(entry)
                dependencies.complete(entry)
                enclosing?.include(
                    activeSet = dependencies.requiredActive,
                    inactiveSet = dependencies.requiredInactive,
                )
            }
            if (isCaching) entry.remember(value, dependencies)
            return value
        }
    }

    // Object identity distinguishes the same PSI element used by different queries.
    private class Entry<V> {
        @Suppress("AvoidVarsExceptWithDelegate")
        var settled: Settled<V>? = null
            private set

        @Suppress("AvoidVarsExceptWithDelegate")
        private var baseCompleted: Completed<V>? = null

        @Suppress("AvoidVarsExceptWithDelegate")
        private var contextual: List<Completed<V>> = emptyList()

        fun findMatch(active: Set<Entry<*>>): Completed<V>? {
            val base = baseCompleted
            if (base != null && base.matches(active)) return base
            val match = contextual.firstOrNull { it.matches(active) }
            if (match != null && match !== contextual.firstOrNull()) {
                contextual = listOf(match) + contextual.filter { it !== match }
            }
            return match
        }

        fun remember(value: V, dependencies: Dependencies) {
            val requiredInactive = dependencies.requiredInactive
            if (requiredInactive == null) {
                settled = Settled(value)
                baseCompleted = null
                contextual = emptyList()
                return
            }

            val requiredActive = dependencies.requiredActive
            requiredActive?.isShared = true
            requiredInactive.isShared = true
            val completed = Completed(value, requiredActive, requiredInactive)
            if (requiredActive == null) {
                baseCompleted = completed
            } else {
                contextual = listOf(completed) + contextual.take(MAX_CONTEXTUAL_ENTRIES - 1)
            }
        }
    }

    private data class Settled<V>(val value: V)

    private class Completed<V>(val value: V, val requiredActive: EntrySet?, val requiredInactive: EntrySet) {
        fun matches(active: Set<Entry<*>>): Boolean {
            val reqActive = requiredActive?.view
            if (reqActive != null) {
                val hasActive = reqActive.size <= active.size && active.containsAll(reqActive)
                if (!hasActive) return false
            }
            val reqInactive = requiredInactive.view
            return if (active.size <= reqInactive.size) {
                active.none(reqInactive::contains)
            } else {
                reqInactive.none(active::contains)
            }
        }
    }

    private class EntrySet(
        @Suppress("AvoidMutableCollections")
        val items: HashSet<Entry<*>> = HashSet(),
    ) {
        @Suppress("AvoidVarsExceptWithDelegate")
        var isShared: Boolean = false

        val view: Set<Entry<*>>
            get() = items

        fun toMutable(): EntrySet = if (isShared) {
            @Suppress("AvoidMutableCollections")
            EntrySet(HashSet(items))
        } else {
            this
        }
    }

    private class Dependencies {
        @Suppress("AvoidVarsExceptWithDelegate")
        var requiredActive: EntrySet? = null
            private set

        @Suppress("AvoidVarsExceptWithDelegate")
        var requiredInactive: EntrySet? = null
            private set

        fun observeCutoff(entry: Entry<*>) {
            val currentSet = requiredActive
            if (currentSet == null || entry !in currentSet.view) {
                val mutable = currentSet?.toMutable() ?: EntrySet()
                mutable.items.add(entry)
                requiredActive = mutable
            }
        }

        fun include(activeSet: EntrySet?, inactiveSet: EntrySet?) {
            requiredActive = mergeSets(target = requiredActive, source = activeSet)
            requiredInactive = mergeSets(target = requiredInactive, source = inactiveSet)
        }

        fun complete(entry: Entry<*>) {
            val activeSet = requiredActive ?: return
            val mutableInactive = requiredInactive?.toMutable() ?: EntrySet()
            mutableInactive.items.add(entry)
            requiredInactive = mutableInactive
            if (entry !in activeSet.view) return
            requiredActive = if (activeSet.view.size == 1) {
                null
            } else {
                val mutableActive = activeSet.toMutable()
                mutableActive.items.remove(entry)
                mutableActive
            }
        }
    }

    private companion object {
        const val MAX_CONTEXTUAL_ENTRIES = 4

        fun mergeSets(target: EntrySet?, source: EntrySet?): EntrySet? = when {
            source == null || source === target -> {
                target
            }

            target == null -> {
                source.isShared = true
                source
            }

            else -> {
                val mutable = target.toMutable()
                mutable.items.addAll(source.view)
                mutable
            }
        }
    }
}
