package su.plo.voice.discs.mcver

//? if >=26.4 {
/*import org.bukkit.block.Block
import org.bukkit.block.Container
import org.bukkit.block.Jukebox
import org.bukkit.inventory.ItemStack
import su.plo.voice.discs.block.JukeboxHelper
import su.plo.voice.discs.item.NativePlaylist
import java.util.Optional
import java.util.OptionalInt

@Suppress("UnstableApiUsage")
class NativePlaylistImpl(private val jukeboxHelper: JukeboxHelper) : NativePlaylist {
    override fun container(block: Block): Container? {
        if (!jukeboxHelper.isPlaylistMode(block)) return null
        return block.getRelative(0, 1, 0).getState(false) as? Container
    }

    override fun playable(item: ItemStack) =
        item.hasData(io.papermc.paper.datacomponent.DataComponentTypes.JUKEBOX_PLAYABLE)

    // Only the cursor and song clock need Mojang internals. Use the live block entity, never
    // CraftJukebox.update(), which calls setTheItem and starts playback a second time.
    private val entity = Class.forName("org.bukkit.craftbukkit.block.CraftBlockEntityState").getMethod("getBlockEntity")
    private val boxType = Class.forName("net.minecraft.world.level.block.entity.JukeboxBlockEntity")
    private val data = boxType.getField("dataAccess")
    private val get = data.type.getMethod("get", Int::class.javaPrimitiveType)
    private val set = data.type.getMethod("set", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
    private val next = boxType.getMethod("findNextPlaylistPosition", Class.forName("net.minecraft.world.Container"), Int::class.javaPrimitiveType)
    private val songPlayer = boxType.getMethod("getSongPlayer")
    private val item = boxType.getMethod("getTheItem")
    private val reset = songPlayer.returnType.getMethod("setSongWithoutPlaying",
        Class.forName("net.minecraft.core.Holder"), Long::class.javaPrimitiveType)

    private val play = boxType.getMethod("tryForcePlaySong")
    private val elapsed = songPlayer.returnType.getMethod("getTicksSinceSongStarted")
    private val current = songPlayer.returnType.getMethod("getSong")
    private val fromStack = current.returnType.getMethod("fromStack", item.returnType)
    private val duration = current.returnType.getMethod("lengthInTicks")

    override fun restart(box: Jukebox) {
        play.invoke(entity.invoke(box))
    }

    override fun atEnd(box: Jukebox): Boolean {
        val player = songPlayer.invoke(entity.invoke(box))
        val active = current.invoke(player) ?: return false
        return (elapsed.invoke(player) as Long) >= (duration.invoke(active) as Int)
    }

    override fun cursor(box: Jukebox) = get.invoke(data.get(entity.invoke(box)), 0) as Int

    override fun nextSlot(box: Jukebox, chest: Container) =
        (next.invoke(null, entity.invoke(chest), cursor(box)) as OptionalInt).orElse(-1)

    override fun replaceRecord(box: Jukebox, item: ItemStack) {
        box.inventory.setRecord(item)
    }

    override fun holdClock(box: Jukebox) {
        val live = entity.invoke(box)
        val holder = (fromStack.invoke(null, item.invoke(live)) as Optional<*>).orElse(null) ?: return
        reset.invoke(songPlayer.invoke(live), holder, 0L)
    }

    override fun advance(box: Jukebox, chest: Container, slot: Int): Boolean {
        if (!box.isPlaying || container(box.block)?.block != chest.block) return false
        if (nextSlot(box, chest) != slot) {
            // A jump or shuffle changes only the cursor. Minecraft still selects and swaps the disc.
            if (slot < 0 || chest.inventory.getItem(slot)?.let(::playable) != true) return false
            set.invoke(data.get(entity.invoke(box)), 0, slot - 1)
        }
        box.stopPlaying()
        return true
    }
}
*///?}
