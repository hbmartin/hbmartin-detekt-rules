package me.haroldmartin.detektrules

// What leaves a coroutine with nothing that can cancel it. Keeping the scope and cancelling it helps only when the
// job is the scope's own.
internal enum class UnownedCause {
    SCOPE,
    JOB_OF_BUILDER,
    NON_CANCELLABLE,
    ;

    fun advice(builder: String): String = when (this) {
        SCOPE -> {
            "Launch from a scope that has an owner, or keep this one and cancel it"
        }

        JOB_OF_BUILDER -> {
            "The job passed to `$builder` replaces the scope's own, so keeping the scope would not help. " +
                "Launch from a scope that has an owner and leave the job out"
        }

        NON_CANCELLABLE -> {
            "`NonCancellable` takes no cancellation, so keeping the scope would not help. Launch from a scope that " +
                "has an owner, and keep `NonCancellable` to `withContext(NonCancellable) { }` around the part that " +
                "has to finish"
        }
    }
}
