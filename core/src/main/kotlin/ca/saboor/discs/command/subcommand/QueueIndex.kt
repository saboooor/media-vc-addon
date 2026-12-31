package ca.saboor.discs.command.subcommand

/** Match each physical disc at most once, even when multiple copies have identical data. */
internal class QueueIndexMap(
    previousSlots: List<Int>,
    updatedSlots: List<Int>,
    sameDisc: (Int, Int) -> Boolean,
) {
    private val indices = IntArray(previousSlots.size) { -1 }

    init {
        val remaining = updatedSlots.indices.sortedBy { updatedSlots[it] }.toMutableList()
        // Reserve stationary copies (including the record in slot -1) before matching moves.
        for ((from, slot) in previousSlots.withIndex()) {
            val to = remaining.firstOrNull { updatedSlots[it] == slot && sameDisc(from, it) } ?: continue
            indices[from] = to
            remaining.remove(to)
        }
        // If several indistinguishable copies moved together, pair them in physical slot order.
        for (from in previousSlots.indices.sortedBy { previousSlots[it] }) {
            if (indices[from] >= 0) continue
            val to = remaining.firstOrNull { sameDisc(from, it) } ?: continue
            indices[from] = to
            remaining.remove(to)
        }
    }

    operator fun get(index: Int): Int = indices.getOrNull(index) ?: -1

    fun remap(visited: Set<Int>) = visited.mapNotNullTo(mutableSetOf()) { index ->
        this[index].takeIf { it >= 0 }
    }
}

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
