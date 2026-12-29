package me.haroldmartin.detektrules

// A node depends on every listed source. READ marks the boundary at which a property can
// re-enter its own getter. CALL is an eligible, visible site. A hidden call is just ALL.
internal class CollectionCoverage<K : Any>(private val nodes: Map<K, Node<K>>) {
    enum class Kind { COVERED, UNKNOWN, ALL, READ, CALL }

    data class Node<K>(val kind: Kind, val sources: List<K> = emptyList())

    data class Solution<K>(val selected: Set<K>, val covered: Set<K>, val visits: Int, val edgeVisits: Int)

    private val consumers = nodes.flatMap { (key, node) -> node.sources.map { it to key } }
        .groupBy(keySelector = { it.first }, valueTransform = { it.second })

    fun solve(): Solution<K> = Work().solve()

    // Every key the solver handles comes from `nodes`, so a missing one means the graph was built wrong.
    private fun node(key: K): Node<K> = nodes[key] ?: error("No node for $key")

    // Iterative Kosaraju traversal. Process components in dependency order. Neither long
    // receiver chains nor deep getter graphs consume the JVM call stack.
    @Suppress("AvoidMutableCollections")
    private fun finishOrder(): List<K> = buildList {
        val seen = mutableSetOf<K>()
        val stack = ArrayDeque<Pair<K, Iterator<K>>>()

        fun push(key: K) {
            val entry = nodes[key]
            if (entry != null && seen.add(key)) stack.addLast(key to entry.sources.iterator())
        }

        for (root in nodes.keys) {
            push(root)
            while (stack.isNotEmpty()) {
                val (key, edges) = stack.lastOrNull() ?: break
                if (edges.hasNext()) {
                    push(edges.next())
                } else {
                    stack.removeLast()
                    add(key)
                }
            }
        }
    }

    @Suppress("AvoidMutableCollections")
    private fun components(): List<Set<K>> = buildList {
        val seen = mutableSetOf<K>()
        val queue = ArrayDeque<K>()
        for (root in finishOrder().asReversed()) {
            if (!seen.add(root)) continue
            val component = mutableSetOf<K>()
            queue.addLast(root)
            while (queue.isNotEmpty()) {
                val key = queue.removeFirst()
                component.add(key)
                consumers[key].orEmpty().filterTo(queue) { seen.add(it) }
            }
            add(component)
        }
    }.asReversed()

    // Work and counters belong to a single solve. Each component takes at most two passes.
    @Suppress("AvoidMutableCollections", "AvoidVarsExceptWithDelegate")
    private inner class Work {
        private val selected = mutableSetOf<K>()
        private val covered = mutableSetOf<K>()
        private var visits = 0
        private var edgeVisits = 0

        fun solve(): Solution<K> {
            for (group in components()) {
                val key = group.singleOrNull()
                if (key != null && key !in node(key).sources) {
                    decide(key, isPlanning = true, isCut = false)
                } else {
                    propagate(group, isPlanning = true)
                    // A read inside this component cannot justify a report decision in it.
                    // Recompute downstream proof using only the sites actually selected.
                    group.forEach { covered.remove(it) }
                    propagate(group, isPlanning = false)
                }
            }
            return Solution(selected = selected, covered = covered, visits = visits, edgeVisits = edgeVisits)
        }

        private fun dependencyCount(key: K, group: Set<K>, isPlanning: Boolean): Int {
            val node = node(key)
            // Fixed facts never wait for a proof, even if malformed input attaches edges.
            val isSeed = when (node.kind) {
                Kind.COVERED, Kind.UNKNOWN -> true
                Kind.READ -> isPlanning
                Kind.ALL, Kind.CALL -> !isPlanning && key in selected
            }
            return if (isSeed) 0 else node.sources.count(group::contains)
        }

        private fun propagate(group: Set<K>, isPlanning: Boolean) {
            val pending = mutableMapOf<K, Int>()
            val ready = ArrayDeque<K>()
            for (key in group) {
                val count = dependencyCount(key, group, isPlanning)
                if (count == 0) ready.addLast(key) else pending[key] = count
            }
            while (ready.isNotEmpty()) {
                val key = ready.removeFirst()
                decide(key, isPlanning, isCut = isPlanning && node(key).kind == Kind.READ)
                for (consumer in consumers[key].orEmpty()) {
                    edgeVisits++
                    val count = pending[consumer] ?: continue
                    if (count == 1) ready.addLast(consumer)
                    pending[consumer] = count - 1
                }
            }
            if (isPlanning && pending.values.any { it > 0 }) planUnresolved(pending)
        }

        // Cutting reads can leave a malformed loop and ordinary consumers waiting on it.
        // Retain the calls inside that loop in either insertion order, then propagate coverage
        // through its non-call wrappers before evaluating downstream components.
        private fun planUnresolved(pending: Map<K, Int>) {
            val stuck = pending.filterValues { it > 0 }.keys
            val residual = stuck.associateWith { key ->
                val node = node(key)
                node.copy(sources = node.sources.filter(stuck::contains))
            }
            for (component in CollectionCoverage(residual).components()) {
                val single = component.singleOrNull()
                if (single != null && single !in node(single).sources) {
                    decide(single, isPlanning = true, isCut = false)
                } else {
                    for (key in component) decide(key, isPlanning = true, isCut = true)
                    component.forEach { covered.remove(it) }
                    propagate(component, isPlanning = false)
                }
            }
        }

        private fun decide(key: K, isPlanning: Boolean, isCut: Boolean) {
            visits++
            val node = node(key)
            edgeVisits += node.sources.size
            val hasProof = !isCut && node.sources.isNotEmpty() && node.sources.all(covered::contains)
            if (node.kind == Kind.CALL && isPlanning && !hasProof) selected.add(key)
            val isForwarded = node.kind != Kind.UNKNOWN && hasProof
            if (node.kind == Kind.COVERED || isForwarded || key in selected) covered.add(key)
        }
    }
}
