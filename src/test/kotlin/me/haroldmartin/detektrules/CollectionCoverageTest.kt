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
        for (order in listOf(nodes, nodes.toList().reversed().toMap())) {
            val result = CollectionCoverage(order).solve()
            result.selected shouldBe setOf("fromA", "fromB")
            result.covered shouldBe nodes.keys
        }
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

    @Test
    fun `a malformed cycle propagates through non call wrappers before downstream uses`() {
        val nodes = mapOf(
            "factory" to Node<String>(Kind.CALL),
            "read" to Node(Kind.READ, listOf("factory", "later")),
            "first" to Node(Kind.CALL, listOf("read", "hidden")),
            "hidden" to Node(Kind.ALL, listOf("first")),
            "later" to Node(Kind.CALL, listOf("hidden")),
        )
        for (order in listOf(nodes, nodes.toList().reversed().toMap())) {
            val result = CollectionCoverage(order).solve()
            result.selected shouldBe setOf("factory", "first")
            result.covered shouldBe nodes.keys
        }
    }

    @Test
    fun `propagation on cyclic shared diamonds and hubs is linear in nodes and edges`() {
        for (depth in listOf(20, 1_000)) {
            val diamond = buildMap {
                put(0, Node(Kind.READ, listOf(depth * 3)))
                for (index in 1..depth) {
                    val next = index * 3
                    put(next - 2, Node(Kind.ALL, listOf(next - 3)))
                    put(next - 1, Node(Kind.ALL, listOf(next - 3)))
                    put(next, Node(Kind.CALL, listOf(next - 1, next - 2)))
                }
            }
            val diamondResult = CollectionCoverage(diamond.toList().reversed().toMap()).solve()
            diamondResult.selected shouldBe setOf(3)
            diamondResult.covered shouldBe diamond.keys
            diamondResult.visits shouldBeLessThanOrEqual (2 * diamond.size)
            diamondResult.edgeVisits shouldBeLessThanOrEqual (4 * diamond.values.sumOf { it.sources.size })

            val hub = buildMap {
                put(0, Node(Kind.READ, (1..depth).map { it * 2 }))
                for (index in 1..depth) {
                    put(index * 2 - 1, Node(Kind.ALL, listOf(0)))
                    put(index * 2, Node(Kind.CALL, listOf(index * 2 - 1)))
                }
            }
            val hubResult = CollectionCoverage(hub.toList().reversed().toMap()).solve()
            hubResult.selected shouldBe (1..depth).map { it * 2 }.toSet()
            hubResult.covered shouldBe hub.keys
            hubResult.visits shouldBeLessThanOrEqual (2 * hub.size)
            hubResult.edgeVisits shouldBeLessThanOrEqual (4 * hub.values.sumOf { it.sources.size })
        }
    }

    @Test
    fun `handles nested overlapping cycles, duplicate edges, and empty ALL nodes`() {
        val nodes = mapOf(
            "factory" to Node<String>(Kind.CALL),
            "r1" to Node(Kind.READ, listOf("factory", "c1", "c2")),
            "r2" to Node(Kind.READ, listOf("r1", "c2")),
            "c1" to Node(Kind.CALL, listOf("r1", "r1")),
            "c2" to Node(Kind.CALL, listOf("r2", "c1")),
            "emptyAll" to Node(Kind.ALL, emptyList()),
            "afterEmpty" to Node(Kind.CALL, listOf("emptyAll")),
        )
        for (order in listOf(nodes, nodes.toList().reversed().toMap())) {
            val result = CollectionCoverage(order).solve()
            result.selected shouldBe setOf("factory", "c1", "c2", "afterEmpty")
            result.covered shouldBe nodes.keys - "emptyAll"
        }
    }
}
