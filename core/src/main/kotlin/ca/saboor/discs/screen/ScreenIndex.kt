package ca.saboor.discs.screen

import java.util.Locale
import java.util.UUID

/** Published atomically after edits. Map packets and chunk events only perform lookups. */
internal class ScreenIndex(screens: Collection<Screen>) {
    private data class Jukebox(val world: String, val x: Int, val y: Int, val z: Int)
    private val jukeboxes = buildMap {
        for (screen in screens) {
            val key = Jukebox(screen.jukeboxWorld ?: continue, screen.jukeboxX ?: continue,
                screen.jukeboxY ?: continue, screen.jukeboxZ ?: continue)
            putIfAbsent(key, screen)
        }
    }

    fun linked(world: String, x: Int, y: Int, z: Int): Screen? =
        if (jukeboxes.isEmpty()) null else jukeboxes[Jukebox(world, x, y, z)]

    fun selectionConflict(frameIds: List<UUID>, mapIds: List<Int?>): String? {
        val selectedFrames = HashSet<UUID>()
        for (id in frameIds) {
            frames[id]?.let { return "This wall overlaps screen '${it.name}'." }
            if (!selectedFrames.add(id)) return "Each tile needs a separate item frame."
        }
        val selectedMaps = HashSet<Int>()
        for (id in mapIds) {
            if (id == null) continue
            maps[id]?.let { return "Map $id already belongs to screen '$it'." }
            if (!selectedMaps.add(id)) return "Map $id appears twice. Use empty frames or unique maps."
        }
        return null
    }

    val frames = buildMap {
        for (screen in screens) for (row in screen.frameUuids) for (id in row) {
            runCatching { UUID.fromString(id) }.getOrNull()?.let { put(it, screen) }
        }
    }
    val maps = buildMap {
        for (screen in screens) {
            val key = screen.name.lowercase(Locale.ROOT)
            for (id in screen.flatMapIds) put(id, key)
        }
    }
}
