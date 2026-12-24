package me.haroldmartin.detektrules

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

internal class CoveredPositionsTest {
    @Test
    fun `leaving out a subtree removes exact paths at and below it`() {
        val covered = CoveredPositions(exact = setOf(listOf(0), listOf(0, 1), listOf(0, 1, 2), listOf(0, 2), listOf(1)))
        covered.without(positions = emptySet(), subtrees = setOf(listOf(0, 1))).exact shouldBe
            setOf(listOf(0), listOf(0, 2), listOf(1))
        covered.without(positions = setOf(listOf(1)), subtrees = setOf(listOf(0, 1))).exact shouldBe
            setOf(listOf(0), listOf(0, 2))
        covered.without(positions = emptySet(), subtrees = setOf(emptyList())).isEmpty shouldBe true
    }

    @Test
    fun `leaving out a subtree narrows prefixes above it and drops those at or below it`() {
        val covered = CoveredPositions(prefixes = listOf(CoveredPositions.Prefix(path = listOf(0, 1))))
        fun without(vararg subtree: Int) = covered.without(positions = emptySet(), subtrees = setOf(subtree.toList()))

        val narrowed = without(0, 1, 2)
        narrowed.contains(listOf(0, 1)) shouldBe true
        narrowed.contains(listOf(0, 1, 3)) shouldBe true
        narrowed.contains(listOf(0, 1, 2)) shouldBe false
        narrowed.contains(listOf(0, 1, 2, 0)) shouldBe false
        narrowed.coversSubtree(listOf(0, 1)) shouldBe false
        narrowed.coversSubtree(listOf(0, 1, 3)) shouldBe true

        without(0, 1).isEmpty shouldBe true
        without(0).isEmpty shouldBe true
        without(1) shouldBe covered
    }

    @Test
    fun `a prefix with more exclusions than the cap is dropped`() {
        val covered = CoveredPositions(prefixes = listOf(CoveredPositions.Prefix(path = emptyList())))
        fun subtrees(count: Int) = (0 until count).map(::listOf).toSet()
        covered.without(positions = emptySet(), subtrees = subtrees(MAX_COVERAGE_PATHS)).isEmpty shouldBe false
        covered.without(positions = emptySet(), subtrees = subtrees(MAX_COVERAGE_PATHS + 1)).isEmpty shouldBe true
    }

    @Test
    fun `batched slot cutoffs still overflow once stored cutoffs exceed the cap`() {
        val log = CollectionCutoffs()
        val batchSize = 16
        val batches = MAX_COVERAGE_PATHS / batchSize
        repeat(batches) { batch ->
            val start = batch * batchSize
            log.addCutoffs((start..<(start + batchSize)).map(::listOf))
        }
        log.count shouldBe batches
        log.isOverflow shouldBe false

        log.addCutoffs(listOf(listOf(MAX_COVERAGE_PATHS)))
        log.count shouldBe batches + 1
        log.isOverflow shouldBe true
        log.settle(positions = emptySet(), isOverflow = false).isOverflow shouldBe true
    }
}
