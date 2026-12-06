package me.haroldmartin.detektrules

import org.jetbrains.kotlin.psi.KtExpression

// Visit each definition once and lower dependencies before their users. Back edges stay inside one component.
@Suppress("AvoidMutableCollections")
internal class ProducerDependencies(root: KtExpression, dependencies: (KtExpression) -> List<KtExpression>) {
    val components: List<List<KtExpression>> = buildList {
        val users = mutableMapOf<KtExpression, MutableList<KtExpression>>()
        val visited = mutableSetOf<KtExpression>()
        val finished = buildList {
            val visit = DeepRecursiveFunction<KtExpression, Unit> { node ->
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
                    val visit = DeepRecursiveFunction<KtExpression, Unit> { node ->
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
