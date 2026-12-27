package ca.saboor.discs.screen

/** Plain SRT/WebVTT captions. Lookup is stateless so backwards seeks work too. */
class SubtitleCues private constructor(private val cues: List<Cue>) {
    data class Cue(val start: Long, val end: Long, val text: String)
    val isEmpty get() = cues.isEmpty()
    // Find the first cue whose prefix can still overlap, including nested captions.
    private val latestEnd = LongArray(cues.size).also { ends ->
        for (i in cues.indices) ends[i] = maxOf(cues[i].end, if (i == 0) 0L else ends[i - 1])
    }
    fun textAt(positionMs: Long): String {
        var lo = 0
        var hi = cues.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (latestEnd[mid] <= positionMs) lo = mid + 1 else hi = mid
        }
        if (lo == cues.size || cues[lo].start > positionMs) return ""
        val first = cues[lo]
        if (lo == cues.lastIndex || cues[lo + 1].start > positionMs) return first.text
        val lines = linkedSetOf<String>()
        for (i in lo until cues.size) {
            val cue = cues[i]
            if (cue.start > positionMs) break
            if (positionMs < cue.end) lines.add(cue.text)
        }
        return lines.joinToString("\n").take(1000)
    }

    companion object {
        val EMPTY = SubtitleCues(emptyList())
        private val timing = Regex("(?:(\\d+):)?(\\d{2}):(\\d{2})[,.](\\d{3})")
        private fun millis(value: String): Long? {
            val m = timing.matchEntire(value.trim()) ?: return null
            val (h, min, sec, ms) = m.destructured
            if (min.toInt() > 59 || sec.toInt() > 59) return null
            return (h.toLongOrNull() ?: 0) * 3600000 + min.toLong() * 60000 + sec.toLong() * 1000 + ms.toLong()
        }
        fun parse(content: String): SubtitleCues {
            val cues = content.removePrefix("\uFEFF").replace("\r\n", "\n").split(Regex("\n[ \\t]*\n")).mapNotNull { block ->
                val lines = block.lines()
                val i = lines.indexOfFirst { " --> " in it }
                if (i < 0) return@mapNotNull null
                val times = lines[i].split(" --> ", limit = 2)
                val start = millis(times[0]) ?: return@mapNotNull null
                val end = millis(times[1].trim().substringBefore(' ')) ?: return@mapNotNull null
                val text = lines.drop(i + 1).joinToString("\n").replace(Regex("<[^>]*>|\\{[^}]*}"), "")
                    .replace("&lt;", "<").replace("&gt;", ">").replace("&nbsp;", " ").replace("&amp;", "&").trim()
                if (end <= start || text.isBlank()) null else Cue(start, end, text.take(1000))
            }.sortedBy { it.start }
            return SubtitleCues(cues)
        }
    }
}
