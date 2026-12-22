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

    // The same coverage without the given positions, and without anything at or below the given subtrees. Matching
    // exact paths are removed, and prefixes record holes and exclusions for what lies below them; a prefix with more
    // of either than the cap is dropped rather than leaving a gap.
    fun without(positions: Set<List<Int>>, subtrees: Set<List<Int>> = emptySet()): CoveredPositions {
        val hasExclusions = positions.isNotEmpty() || subtrees.isNotEmpty()
        return if (isEmpty || !hasExclusions) {
            this
        } else {
            CoveredPositions(
                exact = (exact - positions).filterNot { it.isWithin(subtrees) }.toSet(),
                prefixes = prefixes.mapNotNull { it.without(positions = positions, subtrees = subtrees) },
            )
        }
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
        fun merge(parts: Iterable<CoveredPositions>): CoveredPositions {
            val nonEmpty = parts.filterNot { it.isEmpty }
            if (nonEmpty.isEmpty()) return EMPTY
            val uniquePrefixes = collectPrefixes(nonEmpty)
            return if (WHOLE in uniquePrefixes) {
                ALL
            } else {
                val exactPaths = collectExact(nonEmpty, uniquePrefixes)
                if (exactPaths.isEmpty() && uniquePrefixes.isEmpty()) {
                    EMPTY
                } else {
                    CoveredPositions(exact = exactPaths, prefixes = uniquePrefixes)
                }
            }
        }

        private fun collectPrefixes(parts: List<CoveredPositions>): List<Prefix> = parts
            .asSequence()
            .flatMap { it.prefixes.asSequence() }
            .filterNot { it.isDead() }
            .distinct()
            .take(MAX_COVERAGE_PATHS)
            .toList()

        private fun collectExact(parts: List<CoveredPositions>, prefixes: List<Prefix>): Set<List<Int>> = parts
            .asSequence()
            .flatMap { it.exact.asSequence() }
            .filter { path -> prefixes.none { it.matches(path) } }
            .distinct()
            .take(MAX_COVERAGE_PATHS)
            .toSet()
    }
}

internal fun List<Int>.startsWithPrefix(prefix: List<Int>, offset: Int = 0): Boolean =
    size - offset >= prefix.size && prefix.indices.all { index -> this[offset + index] == prefix[index] }

// True when `this` is one of the subtrees or below one.
private fun List<Int>.isWithin(subtrees: Set<List<Int>>): Boolean =
    subtrees.isNotEmpty() && (0..size).any { length -> subList(fromIndex = 0, toIndex = length) in subtrees }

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

internal fun CoveredPositions.Prefix.child(index: Int): CoveredPositions.Prefix? = when {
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

private fun CoveredPositions.Prefix.without(
    positions: Set<List<Int>>,
    subtrees: Set<List<Int>>,
): CoveredPositions.Prefix? {
    val nextHoles = holes + positions.mapNotNull(::relativeToPath)
    val nextExcluded = excluded + subtrees.mapNotNull(::relativeToPath)
    val isUnusable = path.isWithin(subtrees) ||
        nextHoles.size > MAX_COVERAGE_PATHS ||
        nextExcluded.size > MAX_COVERAGE_PATHS
    return if (isUnusable) null else copy(excluded = nextExcluded, holes = nextHoles)
}

// The part of a position below this prefix, or null when the prefix does not cover it anyway.
private fun CoveredPositions.Prefix.relativeToPath(position: List<Int>): List<Int>? {
    val relative = if (position.startsWithPrefix(path)) position.drop(path.size) else null
    return relative?.takeUnless { excluded.any { rule -> relative.startsWithPrefix(rule) } }
}

// The paths that start with `index`, relative to that child.
internal fun Set<List<Int>>.below(index: Int): Set<List<Int>> = buildSet {
    this@below.forEach { path -> if (path.firstOrNull() == index) add(path.drop(1)) }
}
