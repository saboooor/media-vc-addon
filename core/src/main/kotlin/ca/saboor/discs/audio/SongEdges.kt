package ca.saboor.discs.audio

internal data class SongEdges(val startMs: Long = 0L, val endMs: Long)

/** Conservative frame-level bounds: never infer silence across a gap in decoded audio. */
internal class EdgeSilenceScan(private val durationMs: Long, val limitMs: Long = 15_000L) {
    private var leadingEnd = 0L
    var headComplete = false
        private set
    private val tailStart = (durationMs - limitMs).coerceAtLeast(0L)
    private var tailEnd = -1L
    private var tailContiguous = true
    private var lastAudibleEnd = tailStart

    fun head(timeMs: Long, silent: Boolean) {
        if (headComplete) return
        if (!silent || timeMs != leadingEnd) {
            headComplete = true
            return
        }
        leadingEnd = (timeMs + FRAME_MS).coerceAtMost(limitMs)
        headComplete = leadingEnd >= limitMs
    }

    fun tail(timeMs: Long, silent: Boolean) {
        if (!tailContiguous) return
        if (tailEnd < 0) {
            // A seek can land either side of the requested point. Ignore pre-roll and
            // never trim before the first frame actually observed in the window.
            if (timeMs + FRAME_MS <= tailStart) return
            if (timeMs >= tailStart + FRAME_MS) tailContiguous = false
            lastAudibleEnd = maxOf(tailStart, timeMs)
        } else if (timeMs != tailEnd) {
            tailContiguous = false
        }
        tailEnd = timeMs + FRAME_MS
        if (!silent) lastAudibleEnd = tailEnd
    }

    fun result(): SongEdges {
        val start = if (headComplete && leadingEnd >= MIN_TRIM_MS) leadingEnd else 0L
        val completeTail = tailContiguous && tailEnd >= durationMs
        val end = if (completeTail && durationMs - lastAudibleEnd >= MIN_TRIM_MS) lastAudibleEnd else durationMs
        return if (end > start) SongEdges(start, end) else SongEdges(endMs = durationMs)
    }

    private companion object {
        // The stereo probe emits 960 samples at 48 kHz per frame.
        const val FRAME_MS = 20L
        const val MIN_TRIM_MS = 100L
    }
}
