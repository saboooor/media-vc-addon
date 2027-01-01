package ca.saboor.discs.screen

import java.util.concurrent.atomic.AtomicLong

/** A bounded start gate. An old decoder must never unblock a subsequent seek. */
class VideoPreroll(private val audioReady: () -> Boolean = { true }) {
    private val generation = AtomicLong()
    private var deadline = 0L
    private var videoReady = false
    private var leadMs = 0
    private var opening = false
    private var started = 0L

    @Synchronized fun begin(now: Long = System.nanoTime()) {
        generation.incrementAndGet()
        started = now
        videoReady = false
        leadMs = 0
        opening = false
        deadline = now + 500_000_000L
    }

    // A cold remote transcode can take seconds. Only extend a live startup/seek
    // gate, never pause audio that has already started or reset the timeout on retry.
    @Synchronized internal fun allowJellyfinStartup(ticket: Long, now: Long = System.nanoTime()) {
        if (ticket == generation.get() && waiting(now) && !opening) deadline = started + 10_000_000_000L
    }

    // Reserve the opening frames only for a buffered viewer on a fresh movie.
    @Synchronized internal fun requestLead(ticket: Long, ms: Int) {
        if (ticket == generation.get() && !opening) leadMs = ms
    }

    @Synchronized internal fun openingMs(now: Long = System.nanoTime()): Int? =
        if (opening && now < deadline) ((deadline - now) / 1_000_000L).toInt() else null

    fun ticket() = generation.get()
    @Synchronized fun waiting(now: Long = System.nanoTime()): Boolean {
        if (deadline == 0L || now >= deadline) return false
        if (opening || !videoReady || !audioReady()) return true
        if (leadMs > 0) {
            opening = true
            deadline = minOf(deadline, now + leadMs * 1_000_000L)
            return true
        }
        deadline = 0L // A later language change must not reopen the startup gate.
        return false
    }

    @Synchronized fun ready(ticket: Long) {
        if (ticket == generation.get()) videoReady = true
    }
}

data class AdaptiveSync(val enabled: Boolean, val initialMs: Int, val minMs: Int, val maxMs: Int) {
    val minimum = minMs.coerceIn(40, 500)
    val maximum = maxMs.coerceIn(minimum, 500)
    val initial = initialMs.coerceIn(minimum, maximum)
}

/** Build lead over successive frames. A sudden increase would submit a burst
 * to the encoder and overwrite pictures even after startup. */
internal class VideoLeadRamp(private var previousMs: Long) {
    private var leadMs = 0L

    fun prime(lead: Long) { leadMs = lead }

    fun advance(timeMs: Long, requestedMs: Int): Long {
        val elapsed = (timeMs - previousMs).coerceAtLeast(0)
        previousMs = timeMs
        leadMs = minOf(requestedMs.toLong(), leadMs + elapsed / 2)
        return leadMs
    }
}

/** Each viewer reports the lower tenth percentile of time left before presentation. */
internal class ViewerLead(private val config: AdaptiveSync) {
    @Volatile var lead = config.initial
        private set
    @Volatile var reduceFps = false
        private set
    private var lastReport: Long? = null
    private var slow = 0
    private var stable = 0
    private var previousMargin = TARGET_MS
    private var share = 1.0
    private var skip = 0.0
    private var goodReports = 0
    private var missingReports = 0
    private val draining get() = share < 1.0 && previousMargin < -LATE_MS

    @Synchronized fun acceptPicture(): Boolean {
        // Only independent pictures reach this method. Spread omissions across
        // the stream and give a backed-up connection room to drain.
        val rate = minOf(if (reduceFps) 0.5 else 1.0, if (draining) share / 2 else share)
        skip += 1.0 - rate
        if (skip < 1.0) return true
        skip -= 1.0
        return false
    }

    @Synchronized fun resetTiming() {
        // A reset clears client negotiation state. Send an extended clock again even
        // if this listener lost their voice signal before the seek.
        if (lead == 0) lead = config.initial
        lastReport = null
        resetSamples()
    }

    private fun resetSamples() {
        previousMargin = TARGET_MS
        skip = 0.0
        goodReports = 0
        missingReports = 0
    }

    @Synchronized fun report(headroomMs: Int, overloaded: Boolean, now: Long) {
        val elapsedMs = lastReport?.let { (now - it) / 1_000_000L } ?: REPORT_MS
        if (elapsedMs < REPORT_MS / 2) return
        lastReport = now
        if (headroomMs == Int.MIN_VALUE) {
            // Past two seconds of backlog the companion cannot identify the voice
            // clock. Allow a bounded drain before falling back to untimed video.
            if (draining && ++missingReports < MAX_MISSING_REPORTS) return
            // No voice clock, e.g. the player walked out of speaker range.
            lead = 0
            reduceFps = false
            slow = 0
            stable = 0
            share = 1.0
            resetSamples()
            return
        }
        missingReports = 0
        adjustRate(headroomMs, elapsedMs, overloaded)
        lead = when {
            lead == 0 -> config.initial
            headroomMs < LOW_MS -> lead + (TARGET_MS - headroomMs).coerceAtMost(LATE_MS)
            headroomMs > 110 && share == 1.0 -> lead - 15
            else -> lead
        }.coerceIn(config.minimum, config.maximum)
        if (overloaded) {
            stable = 0
            if (++slow >= 2) reduceFps = true
        } else {
            slow = 0
            if (++stable >= 4) reduceFps = false
        }
    }

    private fun adjustRate(headroomMs: Int, elapsedMs: Long, overloaded: Boolean) {
        // If pictures get later despite more lead, estimate the unsustainable
        // fraction from the margin lost during the last reporting window.
        val loss = previousMargin - headroomMs
        val falling = headroomMs < -LATE_MS || (previousMargin < LOW_MS && headroomMs < LOW_MS) ||
            (share < 1.0 && loss > LOW_MS)
        if (falling && loss > JITTER_MS) {
            // While draining, older full-rate packets may still be arriving.
            // Refine the ceiling without multiplying the same loss in twice.
            val estimate = if (draining) {
                1.0 - loss.toDouble() / elapsedMs
            } else {
                val deficit = maxOf(TARGET_MS - headroomMs, loss)
                share * (1.0 - deficit.toDouble() / elapsedMs)
            }
            share = estimate.coerceIn(MIN_SHARE, share)
            goodReports = 0
        } else if (!overloaded && (headroomMs > TARGET_MS || (lead == config.maximum && loss <= JITTER_MS))) {
            // A low configured lead may never reach the normal target.
            if (++goodReports >= 4) share = minOf(1.0, share + 0.02)
        } else goodReports = 0
        previousMargin = headroomMs
    }

    private companion object {
        // AdaptiveBuffer samples arrival times before intentional buffering.
        const val REPORT_MS = 2000L
        const val JITTER_MS = 10
        const val LOW_MS = 35
        const val TARGET_MS = 65
        const val LATE_MS = 100
        const val MAX_MISSING_REPORTS = 8
        const val MIN_SHARE = 0.2
    }
}
