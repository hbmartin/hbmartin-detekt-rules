package me.haroldmartin.detektrules

// Positions covered by visible/accepted sites. Exact paths record individual mutable positions, while
// prefixes represent reported implicit types that hit MAX_MUTABLE_POSITIONS without enumerating every leaf.
internal class CoveredPositions(val exact: Set<List<Int>> = emptySet(), val prefixes: List<Prefix> = emptyList()) {
    data class Prefix(val path: List<Int>, val excluded: List<List<Int>> = emptyList())

    val isEmpty: Boolean
        get() = exact.isEmpty() && prefixes.isEmpty()

    fun contains(position: List<Int>): Boolean = position in exact || prefixes.any { it.matches(position) }

    fun coversSubtree(position: List<Int>): Boolean = prefixes.any { it.matchesSubtree(position) }

    fun prepend(prefix: List<Int>): CoveredPositions = if (prefix.isEmpty() || isEmpty) {
        this
    } else {
        CoveredPositions(
            exact = buildSet { exact.mapTo(this) { prefix + it } },
            prefixes = prefixes.map { Prefix(prefix + it.path, it.excluded) },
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

    companion object {
        val EMPTY = CoveredPositions()

        val ROOT = CoveredPositions(exact = setOf(emptyList()))

        fun merge(parts: Iterable<CoveredPositions>): CoveredPositions {
            val nonEmpty = parts.filterNot { it.isEmpty }
            return if (nonEmpty.isEmpty()) {
                EMPTY
            } else {
                CoveredPositions(
                    exact = buildSet { nonEmpty.forEach { addAll(it.exact) } },
                    prefixes = buildList { nonEmpty.forEach { addAll(it.prefixes) } }.distinct(),
                )
            }
        }
    }
}

private fun List<Int>.startsWithPrefix(prefix: List<Int>): Boolean = take(prefix.size) == prefix

private fun CoveredPositions.Prefix.matches(position: List<Int>): Boolean {
    if (!position.startsWithPrefix(path)) return false
    val relative = position.drop(path.size)
    return excluded.none { relative.startsWithPrefix(it) }
}

private fun CoveredPositions.Prefix.matchesSubtree(position: List<Int>): Boolean {
    if (!position.startsWithPrefix(path)) return false
    val relative = position.drop(path.size)
    return excluded.none { rule -> relative.startsWithPrefix(rule) || rule.startsWithPrefix(relative) }
}

private fun CoveredPositions.Prefix.child(index: Int): CoveredPositions.Prefix? = when {
    path.isNotEmpty() -> {
        takeIf { path.firstOrNull() == index }?.let { CoveredPositions.Prefix(path.drop(1), excluded) }
    }

    excluded.any { it.isEmpty() || it == listOf(index) } -> {
        null
    }

    else -> {
        CoveredPositions.Prefix(
            path = emptyList(),
            excluded = excluded.mapNotNull { rule -> rule.takeIf { it.firstOrNull() == index }?.drop(1) },
        )
    }
}
