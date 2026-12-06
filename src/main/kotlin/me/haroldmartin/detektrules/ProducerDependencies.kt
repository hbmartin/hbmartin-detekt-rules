package me.haroldmartin.detektrules

// Visit each definition once and lower dependencies before their users. Back edges stay inside one component.
@Suppress("AvoidMutableCollections")
internal class ProducerDependencies<T : Any>(root: T, dependencies: (T) -> List<T>) {
    val components: List<List<T>> = buildList {
        val users = mutableMapOf<T, MutableList<T>>()
        val visited = mutableSetOf<T>()
        val finished = buildList {
            val visit = DeepRecursiveFunction<T, Unit> { node ->
                if (visited.add(node)) {
                    dependencies(node).forEach { input ->
                        users.getOrPut(input) { mutableListOf() }.add(node)
                        callRecursive(input)
                    }
                    add(node)
                }
            }
            visit(root)
        }
        visited.clear()
        finished.asReversed().forEach { candidate ->
            if (candidate !in visited) {
                val component = buildList {
                    val visit = DeepRecursiveFunction<T, Unit> { node ->
                        if (visited.add(node)) {
                            add(node)
                            users[node].orEmpty().forEach { callRecursive(it) }
                        }
                    }
                    visit(candidate)
                }
                add(component)
            }
        }
        reverse()
    }
}
