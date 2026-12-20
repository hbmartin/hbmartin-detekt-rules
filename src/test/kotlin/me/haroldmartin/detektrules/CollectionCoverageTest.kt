package me.haroldmartin.detektrules

import io.kotest.matchers.shouldBe
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import me.haroldmartin.detektrules.CollectionCoverage.Kind
import me.haroldmartin.detektrules.CollectionCoverage.Node
import org.junit.jupiter.api.Test

internal class CollectionCoverageTest {
    @Test
    fun `requires every producing alternative and leaves unknown or hidden sources uncovered`() {
        val nodes = mapOf(
            "accepted" to Node<String>(Kind.COVERED),
            "opaque" to Node(Kind.UNKNOWN),
            "hiddenAlias" to Node(Kind.ALL, listOf("accepted")),
            "hiddenFactory" to Node(Kind.ALL, listOf("opaque")),
            "both" to Node(Kind.CALL, listOf("accepted", "hiddenAlias")),
            "mixed" to Node(Kind.CALL, listOf("accepted", "hiddenFactory")),
            "after" to Node(Kind.CALL, listOf("mixed", "both")),
        )
        val result = CollectionCoverage(nodes).solve()
        result.selected shouldBe setOf("mixed")
        result.covered shouldBe nodes.keys - setOf("opaque", "hiddenFactory")
    }

    @Test
    fun `self and mutual reads cannot cover their first forwarding site`() {
        for (depth in listOf(1, 2, 28)) {
            val nodes = buildMap {
                put("factory", Node<String>(Kind.CALL))
                put("read", Node(Kind.READ, listOf("factory", "use$depth")))
                put("missing", Node(Kind.READ, listOf("missing")))
                put("afterMissing", Node(Kind.CALL, listOf("missing")))
                put("a", Node(Kind.READ, listOf("b")))
                put("b", Node(Kind.READ, listOf("a")))
                put("afterCycle", Node(Kind.CALL, listOf("a")))
                put("use1", Node(Kind.CALL, listOf("read")))
                for (index in 2..depth) put("use$index", Node(Kind.CALL, listOf("use${index - 1}")))
                put("outside", Node(Kind.CALL, listOf("read")))
            }
            for (order in listOf(nodes, nodes.toList().reversed().toMap())) {
                val result = CollectionCoverage(order).solve()
                result.selected shouldBe setOf("factory", "use1", "afterMissing", "afterCycle")
                result.covered shouldBe nodes.keys - setOf("missing", "a", "b")
            }
        }
    }

    @Test
    fun `separate recursive paths each need an anchor`() {
        val nodes = mapOf(
            "a" to Node(Kind.READ, listOf("fromB")),
            "b" to Node(Kind.READ, listOf("fromA")),
            "fromA" to Node(Kind.CALL, listOf("a")),
            "fromB" to Node(Kind.CALL, listOf("b")),
            "outside" to Node(Kind.CALL, listOf("a", "b")),
        )
        CollectionCoverage(nodes).solve().selected shouldBe setOf("fromA", "fromB")
    }

    @Test
    fun `propagation on deep shared diamonds is linear in nodes and edges`() {
        for (depth in listOf(10, 100, 10_000)) {
            val graph = buildMap {
                put(0, Node<Int>(Kind.COVERED))
                for (index in 1..depth) {
                    val next = index * 3
                    put(next - 2, Node(Kind.ALL, listOf(next - 3)))
                    put(next - 1, Node(Kind.ALL, listOf(next - 3)))
                    put(next, Node(Kind.CALL, listOf(next - 1, next - 2)))
                }
            }
            val proof = CollectionCoverage(graph.toList().reversed().toMap()).solve()
            proof.selected shouldBe emptySet<Int>()
            proof.covered.size shouldBe graph.size
            proof.visits shouldBeLessThanOrEqual (2 * graph.size)
            proof.edgeVisits shouldBeLessThanOrEqual (4 * graph.values.sumOf { it.sources.size })
        }
    }

    @Test
    fun `fixed facts remain seeds even in a malformed recursive component`() {
        val nodes = mapOf(
            "a" to Node(Kind.COVERED, listOf("b")),
            "b" to Node(Kind.READ, listOf("c")),
            "c" to Node(Kind.CALL, listOf("a")),
            "out" to Node(Kind.CALL, listOf("a")),
            "unknown" to Node(Kind.UNKNOWN, listOf("unknown")),
            "visible" to Node(Kind.CALL, listOf("unknown")),
        )
        for (order in listOf(nodes, nodes.toList().reversed().toMap())) {
            val result = CollectionCoverage(order).solve()
            result.selected shouldBe setOf("visible")
            result.covered shouldBe nodes.keys - "unknown"
        }
    }

    @Test
    fun `a malformed cycle keeps its calls without selecting downstream duplicates`() {
        val nodes = mapOf(
            "factory" to Node<String>(Kind.CALL),
            "x" to Node(Kind.CALL, listOf("factory", "y")),
            "y" to Node(Kind.CALL, listOf("x")),
            "read" to Node(Kind.READ, listOf("factory", "later")),
            "first" to Node(Kind.CALL, listOf("read", "hidden")),
            "hidden" to Node(Kind.ALL, listOf("first")),
            "later" to Node(Kind.CALL, listOf("first")),
        )
        for (order in listOf(nodes, nodes.toList().reversed().toMap())) {
            val result = CollectionCoverage(order).solve()
            result.selected shouldBe setOf("factory", "x", "y", "first")
            result.covered shouldBe nodes.keys
        }
    }
}
