package me.haroldmartin.detektrules

import com.intellij.psi.PsiElement
import java.util.IdentityHashMap

/**
 * Memoized queries for one file visit that recurse through one another. A query that reaches a key it is still
 * resolving gets that query's `onCycle` answer, which cuts the cycle off, and each result is kept only as long as
 * the provisional answers it observed:
 *
 * - A result that observed none is final.
 * - A result that observed its own query's answer is the entry point of a cycle. Entering the cycle elsewhere can
 *   give its members other results, so this one is resolved again on its next use.
 * - A result that observed only the answers of queries that enclose it is reused while those queries still run, so
 *   paths that meet inside a cycle are resolved once for each entry into it.
 */
internal class CoverageQueries {
    // The id of each running query, by depth.
    @Suppress("AvoidMutableCollections")
    private val running = mutableListOf<Int>()

    @Suppress("AvoidVarsExceptWithDelegate")
    private var started = 0

    // The depths of the running queries whose provisional answers the innermost query has observed.
    @Suppress("AvoidVarsExceptWithDelegate")
    private var observed = emptySet<Int>()

    fun <K : PsiElement, V> query(onCycle: V, cacheCompleted: Boolean = true): Query<K, V> =
        Query(onCycle, isCaching = cacheCompleted)

    inner class Query<K : PsiElement, V>(private val onCycle: V, private val isCaching: Boolean) {
        @Suppress("AvoidMutableCollections")
        private val active = IdentityHashMap<K, Int>()

        @Suppress("AvoidMutableCollections")
        private val settled = IdentityHashMap<K, V>()

        @Suppress("AvoidMutableCollections")
        private val provisional = IdentityHashMap<K, Provisional<V>>()

        fun resolve(key: K, evaluate: K.() -> V): V {
            val activeDepth = active[key]
            val reusable = provisional[key]?.takeIf { running.getOrNull(it.depth) == it.id }
            return when {
                settled.containsKey(key) -> {
                    settled.getValue(key)
                }

                activeDepth != null -> {
                    observed += activeDepth
                    onCycle
                }

                reusable != null -> {
                    observed += reusable.observed
                    reusable.result
                }

                else -> {
                    evaluateRunning(key, evaluate)
                }
            }
        }

        private fun evaluateRunning(key: K, evaluate: K.() -> V): V {
            val depth = running.size
            val enclosingObserved = observed
            active[key] = depth
            running += started
            started += 1
            observed = emptySet()
            try {
                return key.evaluate().also { remember(key, it, depth) }
            } finally {
                running.removeAt(depth)
                active.remove(key)
                // A cycle cut off at this query ends here, so its callers only see what this query saw outside it.
                observed = enclosingObserved + (observed - depth)
            }
        }

        private fun remember(key: K, result: V, depth: Int) {
            if (!isCaching || depth in observed) return
            val deepest = observed.maxOrNull()
            val deepestId = deepest?.let(running::getOrNull)
            if (deepest == null) {
                settled[key] = result
            } else if (deepestId != null) {
                provisional[key] = Provisional(result = result, observed = observed, depth = deepest, id = deepestId)
            }
        }
    }

    // Valid while the running query at `depth`, the deepest one it observed, is still the one with this `id`. Queries
    // run nested, so every query it observed is then still running too.
    private data class Provisional<V>(val result: V, val observed: Set<Int>, val depth: Int, val id: Int)
}
