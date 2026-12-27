package ca.saboor.discs.command.subcommand

/** Follow the same occurrence when identical discs appear more than once. */
internal fun <T> remapQueueIndex(previous: List<T>, updated: List<T>, index: Int, current: T): Int {
    val occurrence = if (index >= 0) previous.take(index).count { it == current } else 0
    return updated.indices.filter { updated[it] == current }.getOrNull(occurrence) ?: -1
}

internal data class QueueTrackKey(val identifier: String, val occurrence: Int)

/** Identify repeated copies of a song by their position among discs with the same identifier. */
internal fun <T> queueTrackKeys(discs: List<T>, identifier: (T) -> String): List<QueueTrackKey> {
    val counts = HashMap<String, Int>()
    return discs.map { disc ->
        val id = identifier(disc)
        val occurrence = counts[id] ?: 0
        counts[id] = occurrence + 1
        QueueTrackKey(id, occurrence)
    }
}
