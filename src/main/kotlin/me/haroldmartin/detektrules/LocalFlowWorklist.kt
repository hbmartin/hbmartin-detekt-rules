package me.haroldmartin.detektrules

internal fun interface FlowFacts<Node, Fact> {
    operator fun get(node: Node): Fact
}

// Read a dependency's current fact, then revisit its users whenever that fact grows.
@Suppress("AvoidMutableCollections")
internal class LocalFlowWorklist<Node : Any, Fact : Any>(
    private val bottom: Fact,
    private val evaluate: (Node, FlowFacts<Node, Fact>) -> Fact,
) {
    private val facts = mutableMapOf<Node, Fact>()
    private val users = mutableMapOf<Node, MutableSet<Node>>()
    private val pending = linkedSetOf<Node>()

    fun resolve(nodes: Collection<Node>): List<Fact> {
        nodes.forEach { seed(it) }
        while (pending.isNotEmpty()) {
            val node = pending.iterator().next()
            pending.remove(node)
            val next = evaluate(node) { dependency ->
                users.getOrPut(dependency) { mutableSetOf() }.add(node)
                seed(dependency)
            }
            if (next != facts.getValue(node)) {
                facts[node] = next
                pending.addAll(users[node].orEmpty())
            }
        }
        return nodes.map(facts::getValue)
    }

    private fun seed(node: Node): Fact = facts.getOrPut(node) {
        pending.add(node)
        bottom
    }
}
