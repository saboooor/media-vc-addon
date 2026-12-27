package ca.saboor.discs.screen

/** Audio is the master clock; retain a small tolerance for frame boundaries. */
internal object VideoAudioSync {
    fun waitMillis(videoMs: Long, audioMs: Long): Long = (videoMs - audioMs - 40).coerceIn(0, 50)
    fun stale(videoMs: Long, audioMs: Long): Boolean = audioMs - videoMs > 200
    enum class Delivery { SHOW, DROP, SHOW_LATE }

    inline fun delivery(videoMs: Long, audioMs: Long, hasReplacement: () -> Boolean): Delivery = when {
        !stale(videoMs, audioMs) -> Delivery.SHOW
        hasReplacement() -> Delivery.DROP
        else -> Delivery.SHOW_LATE
    }

    fun timestamp(line: String): Long? = if (line.contains("showinfo"))
        pts.find(line)?.groupValues?.get(1)?.toDoubleOrNull()?.takeIf { it.isFinite() }?.let { (it * 1000).toLong() }
        else null
    private val pts = Regex("\\bpts_time:([^\\s]+)")
}

/** Avoid restarting FFmpeg for brief crossings of a screen's viewing radius. */
internal class VideoDemand {
    private var excessSince: Long? = null
    fun shouldReopen(empty: Boolean, excessResolution: Boolean, now: Long): Boolean {
        if (!empty && !excessResolution) {
            excessSince = null
            return false
        }
        val start = excessSince ?: now.also { excessSince = it }
        return now - start >= 3_000_000_000L
    }
}
