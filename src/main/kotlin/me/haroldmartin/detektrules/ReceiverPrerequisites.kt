package me.haroldmartin.detektrules

internal fun ReceiverResolution.requiringAny(paths: List<List<ReachabilityFact>>): ReceiverResolution {
    if (paths.any { it.isEmpty() }) return this
    val alternatives = paths.map { it.toSet() }.distinct()
    val expanded = candidates.groupBy { it.copy(prerequisites = emptyList()) }.flatMap { (candidate, sameReceiver) ->
        combineReceiverPaths(sameReceiver.map(ReceiverCandidate::prerequisites), alternatives).map {
            candidate.copy(prerequisites = it)
        }
    }
    val unknown = unknownPaths.groupBy(UnknownReceiverPath::bounds).flatMap { (bounds, pathsWithSameBounds) ->
        combineReceiverPaths(pathsWithSameBounds.map(UnknownReceiverPath::prerequisites), alternatives).map {
            UnknownReceiverPath(it, bounds)
        }
    }
    return ReceiverResolution(
        expanded,
        combineReceiverPaths(nullPaths, alternatives),
        unknown,
    )
}

// Prerequisites are a conjunction. Keep only the weakest paths that provide the same invocation bindings.
@Suppress("AvoidMutableCollections")
private fun combineReceiverPaths(
    paths: List<List<ReachabilityFact>>,
    alternatives: List<Set<ReachabilityFact>>,
): List<List<ReachabilityFact>> {
    val minimal = mutableMapOf<Set<ReachabilityActivation>, MutableSet<Set<ReachabilityFact>>>()
    paths.forEach { path ->
        val required = path.toSet()
        // If the value already requires an input path, the call adds no prerequisites.
        val unions = if (alternatives.any(required::containsAll)) {
            sequenceOf(required)
        } else {
            alternatives.asSequence().map { required + it }
        }
        unions.forEach { union ->
            // A return can use these facts to identify which invocation receives the value.
            val bindings = union.filterIsInstance<ReachabilityActivation>().filter { it.hasReceiverBinding }.toSet()
            minimal.getOrPut(bindings) { linkedSetOf() }.addMinimal(union)
        }
    }
    return minimal.values.flatMap { pathsForBinding -> pathsForBinding.map { it.toList() } }
}

@Suppress("AvoidMutableCollections")
private fun MutableSet<Set<ReachabilityFact>>.addMinimal(path: Set<ReachabilityFact>) {
    if (path in this || any { it.size < path.size && path.containsAll(it) }) return
    removeAll { it.size > path.size && it.containsAll(path) }
    add(path)
}
