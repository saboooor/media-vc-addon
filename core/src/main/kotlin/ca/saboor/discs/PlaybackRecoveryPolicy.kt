package ca.saboor.discs

/** Bound retries without giving a long movie a lifetime limit on recovered interruptions. */
internal class PlaybackRecoveryPolicy {
    var attempts: Int = 0
        private set
    fun allow(decodedDurationMs: Long): Boolean {
        // Count progress in the interrupted stream, independent of the other clock.
        if (decodedDurationMs >= 10_000L) attempts = 0
        return ++attempts <= 3
    }

    companion object {
        fun endedEarly(durationMs: Long, positionMs: Long) =
            durationMs > 0 && positionMs < durationMs - 2_000L
    }
}
