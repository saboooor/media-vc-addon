package su.plo.voice.discs.item

import org.bukkit.block.Block
import org.bukkit.block.Container
import org.bukkit.block.Jukebox
import org.bukkit.inventory.ItemStack

/** Only loaded on servers with Minecraft's playlist block entity. All calls run on the owning region. */
interface NativePlaylist {
    fun container(block: Block): Container?
    fun playable(item: ItemStack): Boolean
    fun cursor(box: Jukebox): Int
    fun nextSlot(box: Jukebox, chest: Container): Int
    fun replaceRecord(box: Jukebox, item: ItemStack)
    fun holdClock(box: Jukebox)
    fun atEnd(box: Jukebox): Boolean
    fun restart(box: Jukebox)
    fun advance(box: Jukebox, chest: Container, slot: Int): Boolean
}
