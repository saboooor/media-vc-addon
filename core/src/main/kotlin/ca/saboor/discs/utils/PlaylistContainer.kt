package ca.saboor.discs.utils

import org.bukkit.Material
import org.bukkit.block.Block
import org.bukkit.block.BlockFace
import org.bukkit.block.BlockState
import org.bukkit.block.Chest
import org.bukkit.block.Container
import org.bukkit.block.DoubleChest
import org.bukkit.block.ShulkerBox

/** Containers supported as disc queues above a jukebox, including every shulker color. */
fun BlockState?.playlistContainer(): Container? = when (this) {
    is Chest, is ShulkerBox -> this as Container
    else -> null
}

/** Prefer the targeted half when a double chest sits over two jukeboxes. */
internal fun Container.queueJukebox(): Block? {
    val below = block.getRelative(BlockFace.DOWN)
    if (below.type == Material.JUKEBOX) return below
    val chest = inventory.holder as? DoubleChest ?: return null
    for (side in listOf(chest.leftSide, chest.rightSide)) {
        val candidate = (side as? Chest)?.block?.getRelative(BlockFace.DOWN) ?: continue
        if (candidate.type == Material.JUKEBOX) return candidate
    }
    return null
}
