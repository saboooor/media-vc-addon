package ca.saboor.discs.command.subcommand

/** Follow the same occurrence when identical discs appear more than once. */
internal fun <T> remapQueueIndex(previous: List<T>, updated: List<T>, index: Int, current: T): Int {
    var occurrence = 0
    for (i in 0 until minOf(index, previous.size)) if (previous[i] == current) occurrence++
    for (i in updated.indices) if (updated[i] == current && occurrence-- == 0) return i
    return -1
}

internal data class QueueTrackKey(val identifier: String, val occurrence: Int)

/** Identify repeated copies of a song by their position among discs with the same identifier. */
internal fun <T> queueTrackKeys(discs: List<T>, identifier: (T) -> String?): List<QueueTrackKey?> {
    val counts = HashMap<String, Int>()
    return discs.map { disc ->
        val id = identifier(disc) ?: return@map null
        val occurrence = counts[id] ?: 0
        counts[id] = occurrence + 1
        QueueTrackKey(id, occurrence)
    }
}
