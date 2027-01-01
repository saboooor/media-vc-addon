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
    private var skipNext = false

    @Synchronized fun acceptPicture(): Boolean {
        val accept = !reduceFps || !skipNext
        skipNext = reduceFps && accept
        return accept
    }

    @Synchronized fun resetTiming() {
        // A reset clears client negotiation state. Send an extended clock again even
        // if this listener lost their voice signal before the seek.
        if (lead == 0) lead = config.initial
        lastReport = null
        skipNext = false
    }

    @Synchronized fun report(headroomMs: Int, overloaded: Boolean, now: Long) {
        if (lastReport?.let { now - it < 1_000_000_000L } == true) return
        lastReport = now
        if (headroomMs == Int.MIN_VALUE) {
            // No voice clock, e.g. the player walked out of speaker range.
            lead = 0
            reduceFps = false
            slow = 0
            stable = 0
            return
        }
        lead = when {
            lead == 0 -> config.initial
            headroomMs < 35 -> lead + (65 - headroomMs).coerceAtMost(100)
            headroomMs > 110 -> lead - 15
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
}
