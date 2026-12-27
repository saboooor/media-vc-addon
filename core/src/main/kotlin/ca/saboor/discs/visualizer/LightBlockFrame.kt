package ca.saboor.discs.visualizer

import ca.saboor.discs.event.JukeboxBassLamps.Link
import ca.saboor.discs.event.JukeboxBassLamps.Position

/** A complete frame is published only after all region writes have finished. */
internal class LightBlockFrame(blocks: Map<Position, String>) {
    data class Section(val world: String, val x: Int, val y: Int, val z: Int)
    val blocks = blocks.toMap()
    val sections = this.blocks.entries.groupBy { (pos, _) ->
        Section(pos.world, pos.x shr 4, pos.y shr 4, pos.z shr 4)
    }

    fun changed(section: Section, previous: LightBlockFrame): Boolean {
        if (this === previous) return false
        val entries = sections[section].orEmpty()
        return entries.size != previous.sections[section].orEmpty().size ||
            entries.any { (pos, data) -> previous.blocks[pos] != data }
    }

    /** Remove the affected entries in one pass, including only actual beacon shutters. */
    fun without(links: Collection<Link>): LightBlockFrame {
        if (blocks.isEmpty() || links.isEmpty()) return this
        val removed = HashSet<Position>()
        for (link in links) {
            if (blocks.containsKey(link.lamp)) removed.add(link.lamp)
            if (link.shutterData != null) {
                val shutter = link.lamp.copy(y = link.lamp.y + 1)
                if (blocks.containsKey(shutter)) removed.add(shutter)
            }
        }
        return if (removed.isEmpty()) this else LightBlockFrame(blocks.filterKeys { it !in removed })
    }
}
