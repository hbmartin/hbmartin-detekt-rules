package me.haroldmartin.detektrules

// The subtrees that one walk of a type stopped above although they can have a mutable position.
@Suppress("AvoidMutableCollections", "AvoidVarsExceptWithDelegate")
internal class CollectionCutoffs {
    private val cutoffs = linkedSetOf<List<Int>>()
    private val recurrences = linkedSetOf<List<Int>>()
    private val dependents = linkedSetOf<List<Int>>()

    // Where a star occurs again in its own bounds, with the path of that star.
    private val starRecurrences = linkedSetOf<Pair<List<Int>, List<Int>>>()

    // Counts repeats, unlike the size of the sets, since two bounds of a star can be cut off at one path. The walk
    // stops on it too: the routes to one path can double with every class on the way.
    var count = 0
        private set
    val isOverflow: Boolean get() = count > MAX_COVERAGE_PATHS || cutoffs.size > MAX_COVERAGE_PATHS

    // Hides a mutable position.
    fun addCutoff(path: List<Int>) {
        count++
        cutoffs.add(path)
    }

    // The places that one star hides a mutable position at. They count once, as cutting off the whole star would.
    fun addCutoffs(paths: List<List<Int>>) {
        if (paths.isNotEmpty()) count++
        cutoffs.addAll(paths)
    }

    // The type whose bounds are being walked.
    fun addRecurrence(path: List<Int>) {
        count++
        recurrences.add(path)
    }

    // Hides the type whose bounds are being walked.
    fun addDependent(path: List<Int>) {
        count++
        dependents.add(path)
    }

    // A star that the walk itself expanded at `starPath`.
    fun addStarRecurrence(path: List<Int>, starPath: List<Int>) {
        count++
        starRecurrences.add(path to starPath)
    }

    // A star that recurs in its own bounds stands for the same type there, so it hides something only if the star has
    // anything left where it was expanded: one of `positions`, or a cutoff, which can be a recurrence of another star.
    fun settle(positions: Set<List<Int>>, isOverflow: Boolean): CollectionTypes.Uncovered {
        val hiding = hidingRecurrences(left = cutoffs + positions, found = emptySet())
        val dependent = hidingRecurrences(left = recurrences + dependents + hiding, found = hiding)
        return CollectionTypes.Uncovered(
            positions = positions,
            cutoffs = cutoffs + hiding,
            recurrences = recurrences,
            dependents = dependents + (dependent - hiding),
            isOverflow = isOverflow || this.isOverflow,
        )
    }

    private tailrec fun hidingRecurrences(left: Set<List<Int>>, found: Set<List<Int>>): Set<List<Int>> {
        val open = starRecurrences.filter { (path, _) -> path !in found }
        val stars = open.map { (_, star) -> star }.toSet()
        val hidingStars = stars.filter { star -> left.any { it.startsWithPrefix(star) } }.toSet()
        val added = open.filter { (_, star) -> star in hidingStars }.map { (path, _) -> path }.toSet()
        return if (added.isEmpty()) found else hidingRecurrences(left = left + added, found = found + added)
    }
}
