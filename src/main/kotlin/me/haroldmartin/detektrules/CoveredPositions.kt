package me.haroldmartin.detektrules

// Positions covered by visible/accepted sites. Exact paths record individual mutable positions, while
// prefixes represent reported implicit types that hit MAX_MUTABLE_POSITIONS without enumerating every leaf.
internal class CoveredPositions(val exact: Set<List<Int>> = emptySet(), val prefixes: List<Prefix> = emptyList()) {
    // Covers everything below `path` except the subtrees at `excluded` and the single positions at `holes`. Both are
    // relative to `path`, so an empty hole leaves out only the root itself.
    data class Prefix(
        val path: List<Int>,
        val excluded: Set<List<Int>> = emptySet(),
        val holes: Set<List<Int>> = emptySet(),
    )

    val isEmpty: Boolean
        get() = exact.isEmpty() && prefixes.isEmpty()

    fun contains(position: List<Int>): Boolean = position in exact || prefixes.any { it.matches(position) }

    fun coversSubtree(position: List<Int>): Boolean = prefixes.any { it.matchesSubtree(position) }

    fun prepend(prefix: List<Int>): CoveredPositions = if (prefix.isEmpty() || isEmpty) {
        this
    } else {
        CoveredPositions(
            exact = buildSet { exact.mapTo(this) { prefix + it } },
            prefixes = prefixes.map { it.copy(path = prefix + it.path) },
        )
    }

    // The same coverage with its prefixes no longer covering the given positions. Exact paths are unaffected.
    fun withHoles(positions: Set<List<Int>>): CoveredPositions = if (positions.isEmpty() || prefixes.isEmpty()) {
        this
    } else {
        CoveredPositions(
            exact = exact,
            prefixes = prefixes.map { prefix ->
                val below = positions.filter { it.startsWithPrefix(prefix.path) }.map { it.drop(prefix.path.size) }
                prefix.copy(holes = prefix.holes + below)
            },
        )
    }

    fun forChild(index: Int): CoveredPositions = if (isEmpty) {
        EMPTY
    } else {
        CoveredPositions(
            exact = exact.below(index),
            prefixes = prefixes.mapNotNull { it.child(index) },
        )
    }

    override fun equals(other: Any?): Boolean = when {
        this === other -> true
        other is CoveredPositions -> exact == other.exact && prefixes == other.prefixes
        else -> false
    }

    override fun hashCode(): Int = 31 * exact.hashCode() + prefixes.hashCode()

    companion object {
        val EMPTY = CoveredPositions()

        val ROOT = CoveredPositions(exact = setOf(emptyList()))

        private val WHOLE = Prefix(emptyList())

        val ALL = CoveredPositions(prefixes = listOf(WHOLE))

        // Past the limit the remaining coverage is dropped, so the worst case is a duplicate finding, not a missed one.
        fun merge(parts: Iterable<CoveredPositions>, limit: Int = MAX_COVERAGE_PATHS): CoveredPositions {
            val nonEmpty = parts.filterNot { it.isEmpty }
            if (nonEmpty.isEmpty()) return EMPTY
            val uniquePrefixes = collectPrefixes(nonEmpty, limit)
            return if (WHOLE in uniquePrefixes) {
                ALL
            } else {
                val exactPaths = collectExact(nonEmpty, uniquePrefixes, limit)
                if (exactPaths.isEmpty() && uniquePrefixes.isEmpty()) {
                    EMPTY
                } else {
                    CoveredPositions(exact = exactPaths, prefixes = uniquePrefixes)
                }
            }
        }

        private fun collectPrefixes(parts: List<CoveredPositions>, limit: Int): List<Prefix> = parts
            .asSequence()
            .flatMap { it.prefixes.asSequence() }
            .filterNot { it.isDead() }
            .distinct()
            .take(limit)
            .toList()

        private fun collectExact(parts: List<CoveredPositions>, prefixes: List<Prefix>, limit: Int): Set<List<Int>> =
            parts
                .asSequence()
                .flatMap { it.exact.asSequence() }
                .filter { path -> prefixes.none { it.matches(path) } }
                .distinct()
                .take(limit)
                .toSet()
    }
}

internal fun List<Int>.startsWithPrefix(prefix: List<Int>, offset: Int = 0): Boolean =
    size - offset >= prefix.size && prefix.indices.all { index -> this[offset + index] == prefix[index] }

// True when `this` starting at `offset` and `other` share a common prefix up to the shorter of the two.
private fun List<Int>.overlapsFrom(offset: Int, other: List<Int>): Boolean {
    val length = minOf(a = size - offset, b = other.size)
    return length >= 0 && (0 until length).all { index -> this[offset + index] == other[index] }
}

private fun CoveredPositions.Prefix.isDead(): Boolean = emptyList<Int>() in excluded

private fun CoveredPositions.Prefix.matches(position: List<Int>): Boolean = position.startsWithPrefix(path) &&
    excluded.none { position.startsWithPrefix(it, offset = path.size) } &&
    (holes.isEmpty() || position.drop(path.size) !in holes)

private fun CoveredPositions.Prefix.matchesSubtree(position: List<Int>): Boolean = position.startsWithPrefix(path) &&
    excluded.none { position.overlapsFrom(path.size, it) } &&
    (holes.isEmpty() || position.drop(path.size).let { relative -> holes.none { it.startsWithPrefix(relative) } })

private fun CoveredPositions.Prefix.child(index: Int): CoveredPositions.Prefix? = when {
    path.isNotEmpty() -> {
        takeIf { path.firstOrNull() == index }?.copy(path = path.drop(1))
    }

    excluded.any { it.isEmpty() || it == listOf(index) } -> {
        null
    }

    else -> {
        CoveredPositions.Prefix(
            path = emptyList(),
            excluded = excluded.below(index),
            holes = holes.below(index),
        )
    }
}

// The paths that start with `index`, relative to that child.
internal fun Set<List<Int>>.below(index: Int): Set<List<Int>> = buildSet {
    this@below.forEach { path -> if (path.firstOrNull() == index) add(path.drop(1)) }
}
