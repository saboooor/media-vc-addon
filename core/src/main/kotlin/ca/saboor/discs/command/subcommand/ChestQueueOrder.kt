package ca.saboor.discs.command.subcommand

/** Shuffle visits every slot once per pass; peek reserves the same choice for crossfade. */
class ChestQueueOrder {
    private var visited = mutableSetOf<Int>()
    private data class Choice(val index: Int, val wrapped: Boolean)
    private var reserved: Choice? = null
    private var lastShuffle: Boolean? = null
    fun reset() { visited.clear(); reserved = null }
    internal fun remap(indices: QueueIndexMap) {
        visited = indices.remap(visited)
        reserved = reserved?.let { choice ->
            indices[choice.index].takeIf { it >= 0 }?.let { choice.copy(index = it) }
        }
    }
    fun peek(size: Int, current: Int, loop: Boolean, shuffle: Boolean, removedNext: Int = 0): Int? {
        if (size == 0) return null
        if (lastShuffle != shuffle) { reset(); lastShuffle = shuffle }
        if (!shuffle) return (if (current >= 0) current + 1 else removedNext).let {
            if (it < size) it else if (loop) 0 else null
        }
        if (current >= 0) visited.add(current)
        val wrap = visited.size >= size
        if (wrap && !loop) {
            reserved = null
            return null
        }
        fun eligible(index: Int) = if (wrap) size == 1 || index != current else index !in visited
        reserved?.takeIf { it.wrapped == wrap && it.index in 0 until size && eligible(it.index) }
            ?.let { return it.index }

        // Only choose once per transition. Repeated previews reuse the reservation.
        val candidates = (0 until size).filter(::eligible)
        return candidates.randomOrNull().also { reserved = it?.let { Choice(it, wrap) } }
    }
    fun next(size: Int, current: Int, loop: Boolean, shuffle: Boolean, removedNext: Int = 0): Int? {
        val index = peek(size, current, loop, shuffle, removedNext)
        if (reserved?.wrapped == true) visited.clear()
        reserved = null
        return index
    }
}
