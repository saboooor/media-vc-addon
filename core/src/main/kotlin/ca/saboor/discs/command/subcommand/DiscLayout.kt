package ca.saboor.discs.command.subcommand

/** Logical tracks keep their identity through physical swaps, including identical copies.
 * A slot of -1 is the actual jukebox inventory. No item is stored outside the world. */
internal class DiscLayout<T>(record: T?, slots: Map<Int, T>, var cursor: Int = -1) {
    private val locations = mutableListOf<Int>()
    val tracks: List<T> = buildList {
        if (record != null) { add(record); locations.add(-1) }
        for (slot in slots.keys.sortedWith(compareBy<Int> { it <= cursor }.thenBy { it })) {
            add(slots.getValue(slot))
            locations.add(slot)
        }
    }
    val current get() = locations.indexOf(-1)
    fun slot(index: Int) = locations[index]
    fun atSlot(slot: Int) = locations.indexOf(slot)
    fun matches(slots: Map<Int, T>) = slots.size == locations.count { it >= 0 } &&
        locations.indices.all { locations[it] < 0 || slots[locations[it]] == tracks[it] }

    fun indexMapTo(updated: DiscLayout<T>) = QueueIndexMap(locations, updated.locations) { from, to ->
        tracks[from] == updated.tracks[to]
    }

    /** Commit only after observing the selected item in the jukebox. */
    fun swapped(index: Int) {
        val source = slot(index)
        if (source < 0) return
        val previous = current
        if (previous >= 0) locations[previous] = source
        locations[index] = -1
        cursor = source
    }

    fun next(): Int {
        var first = -1
        var next = -1
        for (index in locations.indices) {
            val slot = locations[index]
            if (slot < 0) continue
            if (first < 0 || slot < locations[first]) first = index
            if (slot > cursor && (next < 0 || slot < locations[next])) next = index
        }
        return when {
            next >= 0 -> next
            first >= 0 -> first
            else -> current
        }
    }
}
