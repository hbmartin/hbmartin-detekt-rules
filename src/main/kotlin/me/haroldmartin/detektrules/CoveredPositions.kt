package me.haroldmartin.detektrules

// Positions covered by visible/accepted sites. Exact paths record individual mutable positions, while
// prefixes represent reported implicit types that hit MAX_MUTABLE_POSITIONS without enumerating every leaf.
internal class CoveredPositions(val exact: Set<List<Int>> = emptySet(), val prefixes: List<Prefix> = emptyList()) {
    data class Prefix(
        val path: List<Int>,
        val excluded: Set<List<Int>> = emptySet(),
        val isRootIncluded: Boolean = true,
    )

    val isEmpty: Boolean
        get() = exact.isEmpty() && prefixes.isEmpty()

    val size: Int
        get() = exact.size + prefixes.size

    fun contains(position: List<Int>): Boolean = position in exact || prefixes.any { it.matches(position) }

    fun coversSubtree(position: List<Int>): Boolean = prefixes.any { it.matchesSubtree(position) }

    fun prepend(prefix: List<Int>): CoveredPositions = if (prefix.isEmpty() || isEmpty) {
        this
    } else {
        CoveredPositions(
            exact = buildSet { exact.mapTo(this) { prefix + it } },
            prefixes = prefixes.map { Prefix(prefix + it.path, it.excluded, it.isRootIncluded) },
        )
    }

    fun forChild(index: Int): CoveredPositions = if (isEmpty) {
        EMPTY
    } else {
        CoveredPositions(
            exact = buildSet {
                exact.forEach { path -> if (path.firstOrNull() == index) add(path.drop(1)) }
            },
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

        val ALL = CoveredPositions(prefixes = listOf(Prefix(emptyList())))

        private const val MAX_COVERED_EXACT = MAX_MUTABLE_POSITIONS * 4

        fun merge(parts: Iterable<CoveredPositions>): CoveredPositions =
            mergeBounded(parts = parts, maxExact = MAX_COVERED_EXACT, maxPrefixes = MAX_MUTABLE_POSITIONS)

        fun mergeCapped(parts: Iterable<CoveredPositions>, limit: Int = MAX_MUTABLE_POSITIONS): CoveredPositions =
            mergeBounded(parts = parts, maxExact = limit, maxPrefixes = limit)

        private fun mergeBounded(
            parts: Iterable<CoveredPositions>,
            maxExact: Int,
            maxPrefixes: Int,
        ): CoveredPositions {
            val nonEmpty = parts.filterNot { it.isEmpty }
            if (nonEmpty.isEmpty()) return EMPTY
            val uniquePrefixes = collectPrefixes(nonEmpty, maxPrefixes)
            return if (uniquePrefixes.any { it.path.isEmpty() && it.excluded.isEmpty() && it.isRootIncluded }) {
                ALL
            } else {
                val exactPaths = collectExact(nonEmpty, uniquePrefixes, maxExact)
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

private fun CoveredPositions.Prefix.matches(position: List<Int>): Boolean {
    val isAtRoot = !isRootIncluded && position.size == path.size
    return position.startsWithPrefix(path) && !isAtRoot &&
        excluded.none { position.startsWithPrefix(it, offset = path.size) }
}

private fun CoveredPositions.Prefix.matchesSubtree(position: List<Int>): Boolean {
    val isAtRoot = !isRootIncluded && position.size == path.size
    return position.startsWithPrefix(path) && !isAtRoot &&
        excluded.none { position.overlapsFrom(path.size, it) }
}

private fun CoveredPositions.Prefix.child(index: Int): CoveredPositions.Prefix? = when {
    path.isNotEmpty() -> {
        takeIf { path.firstOrNull() == index }?.let {
            CoveredPositions.Prefix(path = path.drop(1), excluded = excluded, isRootIncluded = isRootIncluded)
        }
    }

    excluded.any { it.isEmpty() || it == listOf(index) } -> {
        null
    }

    else -> {
        CoveredPositions.Prefix(
            path = emptyList(),
            excluded = buildSet {
                excluded.forEach { rule -> if (rule.firstOrNull() == index) add(rule.drop(1)) }
            },
            isRootIncluded = true,
        )
    }
}
