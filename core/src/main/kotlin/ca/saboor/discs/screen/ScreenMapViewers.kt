package ca.saboor.discs.screen

import java.util.UUID
import org.bukkit.entity.Player

/** The immutable viewer snapshot is read by PacketEvents' network threads. */
internal class ScreenMapViewers(mapIds: Collection<Int>) {
    private val maps = mapIds.toSet()
    @Volatile private var viewers: Set<UUID> = emptySet()

    fun update(viewerIds: Collection<UUID>) = publish(viewerIds) { it }
    fun updatePlayers(players: Collection<Player>) = publish(players) { it.uniqueId }

    private inline fun <T> publish(current: Collection<T>, id: (T) -> UUID) {
        val previous = viewers
        if (previous.size == current.size && current.all { id(it) in previous }) return
        viewers = if (current.isEmpty()) emptySet() else current.mapTo(HashSet(current.size), id)
    }

    fun owns(viewerId: UUID, mapId: Int): Boolean = mapId in maps && viewerId in viewers
}
