package ca.saboor.discs.event

import ca.saboor.discs.command.subcommand.PlaylistCommand
import ca.saboor.discs.screen.ScreenManager
import ca.saboor.discs.settings.SavedJukeboxSettings
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import org.bukkit.Bukkit
import org.bukkit.Chunk
import org.bukkit.GameMode
import org.bukkit.Material
import org.bukkit.block.Block
import org.bukkit.block.TileState
import org.bukkit.event.*
import org.bukkit.event.block.BlockBreakEvent
import org.bukkit.event.block.BlockDropItemEvent
import org.bukkit.event.block.BlockExplodeEvent
import org.bukkit.event.entity.EntityExplodeEvent
import org.bukkit.event.block.BlockPlaceEvent
import org.bukkit.event.world.ChunkLoadEvent
import org.bukkit.event.world.ChunkUnloadEvent
import org.bukkit.inventory.ItemStack
import org.koin.core.component.inject
import su.plo.voice.discs.event.JukeboxEventListener
import su.plo.voice.discs.utils.PluginKoinComponent

/** Settings travel with the jukebox drop, including a custom drop for creative breaks. */
class JukeboxSettingsListener(
    private val playback: JukeboxEventListener,
    private val playlists: PlaylistCommand,
    private val visualizers: JukeboxVisualizer,
    private val holograms: JukeboxProgressDisplay,
    private val lamps: JukeboxBassLamps,
    private val screens: ScreenManager,
) : Listener, PluginKoinComponent {
    private val scope: CoroutineScope by inject()
    private val pending = ConcurrentHashMap<Block, SavedJukeboxSettings>()

    private fun capture(block: Block, portable: Boolean = false): SavedJukeboxSettings {
        val fade = playlists.crossfadeSettings(block)
        val modes = playlists.displayedModes(block)
        // Take one snapshot so each band stays paired with its lamp, even during an edit.
        val lights = if (portable) lamps.linkedLights(block) else emptyList()
        return SavedJukeboxSettings(
            volume = playback.volumeSetting(block),
            loop = modes.first, shuffle = modes.second, stereo = playback.stereoMode(block),
            autoMix = playlists.autoMixEnabled(block), crossfade = fade.first, lastCrossfade = fade.second,
            hologram = holograms.getOffset(block).copy(),
            queueHologram = holograms.getOffset(block, queue = true).copy(),
            hologramVisibility = holograms.visibility(block), visualizers = visualizers.instances(block),
            lightFalloff = if (lamps.isAutoFalloff(block)) null else lamps.falloff(block),
            lightMotion = lamps.motion(block),
            lamps = lights.map { it.lamp },
            lampBands = lights.map { it.band ?: ca.saboor.discs.visualizer.LightBand.BASS },
            theatreLamps = lights.mapNotNull { if (it.theatre) it.lamp else null },
            screenName = if (portable) screens.getScreenForJukebox(block)?.name else null,
            noteBlock = playback.noteLink(block),
            leftNoteBlock = playback.channelNoteLink(block, true),
            rightNoteBlock = playback.channelNoteLink(block, false),
            filterConfig = playback.filterConfig(block)
        )
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun beforeBreak(event: BlockBreakEvent) {
        if (event.block.type != Material.JUKEBOX) return
        val settings = capture(event.block, portable = true)
        pending[event.block] = settings
        scope.launch { delay(2000); pending.remove(event.block, settings) }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun afterBreak(event: BlockBreakEvent) {
        if (event.block.type != Material.JUKEBOX) return
        if (event.player.gameMode == GameMode.CREATIVE) {
            pending.remove(event.block)?.let { settings ->
                event.block.world.dropItemNaturally(event.block.location.add(0.5, 0.5, 0.5),
                    savedItem(ItemStack(Material.JUKEBOX), settings))
            }
        }
        clearSettings(event.block)
    }

    private fun clearSettings(block: Block) {
        visualizers.clearSettings(block)
        holograms.clearSettings(block)
        playlists.clearSettings(block)
        playback.clearSettings(block)
        screens.detachJukebox(block)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onExplode(event: EntityExplodeEvent) {
        // Wind charges trigger blocks without breaking them.
        when (event.entityType.name) {
            "WIND_CHARGE", "BREEZE_WIND_CHARGE" -> return
            else -> destroyed(event.blockList())
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onBlockExplode(event: BlockExplodeEvent) = destroyed(event.blockList())

    private fun destroyed(blocks: List<Block>) {
        lamps.unlinkBroken(blocks)
        for (block in blocks) {
            playlists.stopForRemoval(block)
            if (block.type != Material.JUKEBOX) continue
            pending.remove(block)
            playback.stopPlayback(block)
            clearSettings(block)
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onDrop(event: BlockDropItemEvent) {
        if (event.blockState.type != Material.JUKEBOX) return
        val settings = pending.remove(event.block) ?: return
        event.items.filter { it.itemStack.type == Material.JUKEBOX }.forEach { drop ->
            drop.itemStack = savedItem(drop.itemStack, settings)
        }
    }

    private fun savedItem(item: ItemStack, settings: SavedJukeboxSettings): ItemStack {
        item.editMeta { meta ->
            settings.writeTo(meta.persistentDataContainer)
            meta.lore((meta.lore() ?: emptyList()) + Component.text("Saved jukebox settings", NamedTextColor.GRAY))
        }
        return item
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onPlace(event: BlockPlaceEvent) {
        if (event.blockPlaced.type != Material.JUKEBOX) return
        val data = event.itemInHand.itemMeta?.persistentDataContainer ?: return
        val settings = SavedJukeboxSettings.readFrom(data) ?: return
        apply(event.blockPlaced, settings, placing = true)
        val tile = event.blockPlaced.getState(false) as? TileState ?: return
        settings.forBlock().writeTo(tile.persistentDataContainer)
    }

    private fun apply(block: Block, settings: SavedJukeboxSettings, placing: Boolean = false) {
        playback.restoreVolume(block, settings.volume)
        playback.restoreStereo(block, settings.stereo)
        fun nearby(position: JukeboxBassLamps.Position?) = position?.takeIf {
            it.world == block.world.uid.toString() &&
                (it.x.toDouble() - block.x).let { x -> (it.y.toDouble() - block.y).let { y ->
                    (it.z.toDouble() - block.z).let { z -> x*x + y*y + z*z <= 1024 }
                } }
        }
        playback.linkNote(block, nearby(settings.noteBlock))
        playback.linkChannelNote(block, true, nearby(settings.leftNoteBlock))
        playback.linkChannelNote(block, false, nearby(settings.rightNoteBlock))
        playback.setFilterConfig(block, settings.filterConfig)
        playlists.restoreModes(block, settings.loop, settings.shuffle)
        playlists.restoreCrossfade(block, settings.crossfade, settings.lastCrossfade)
        playlists.restoreAutoMix(block, settings.autoMix)
        visualizers.restore(block, settings.visualizers)
        holograms.setOffset(block, settings.hologram.x, settings.hologram.y, settings.hologram.z, persist = placing)
        holograms.setOffset(block, settings.queueHologram.x, settings.queueHologram.y, settings.queueHologram.z, persist = placing, queue = true)
        holograms.setVisibility(block, settings.hologramVisibility, persist = placing)
        if (settings.lightFalloff == null) lamps.setAutoFalloff(block, true)
        else lamps.setFalloff(block, settings.lightFalloff)
        lamps.restoreMotion(block, settings.lightMotion)
        // Normal loads use the link registries, including unlinks made since the last tile save.
        if (!placing) return
        if (settings.lamps.isNotEmpty()) lamps.restoreLinks(block, settings.lamps, settings.lampBands, settings.theatreLamps)
        settings.screenName?.let { name ->
            if (screens.getScreen(name)?.worldName == block.world.name)
                screens.linkJukebox(name, block, replace = false)
        }
    }

    private fun restore(tile: TileState) {
        SavedJukeboxSettings.readFrom(tile.persistentDataContainer)?.let { apply(tile.block, it) }
    }

    private inline fun forJukebox(chunk: Chunk, visit: (TileState) -> Unit) {
        for (state in chunk.getTileEntities({ it.type == Material.JUKEBOX }, false))
            if (state is TileState) visit(state)
    }

    private fun persist(tile: TileState) {
        val block = tile.block
        if (playback.hasSettings(block) || playlists.hasSettings(block) || visualizers.hasSettings(block) ||
            holograms.hasSettings(block) || lamps.hasSettings(block)) {
            // Write through the live tile. CraftJukebox.update() restarts the current song.
            capture(block).writeTo(tile.persistentDataContainer)
        }
    }

    @EventHandler(priority = EventPriority.LOWEST) fun onLoad(event: ChunkLoadEvent) {
        forJukebox(event.chunk, ::restore)
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onUnload(event: ChunkUnloadEvent) {
        forJukebox(event.chunk, ::persist)
    }

    // Queue/disc resume entries outlive the loaded tile. Evict only persisted settings.
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun afterUnload(event: ChunkUnloadEvent) {
        if (!event.isSaveChunk) return
        forJukebox(event.chunk) { tile ->
            val block = tile.block
            playback.unloadSettings(block)
            playlists.unloadSettings(block)
            visualizers.clearSettings(block)
            lamps.unloadSettings(block)
        }
    }

    fun start() {
        for (world in Bukkit.getWorlds()) for (chunk in world.loadedChunks) forJukebox(chunk, ::restore)
    }

    fun shutdown() {
        for (world in Bukkit.getWorlds()) for (chunk in world.loadedChunks) forJukebox(chunk, ::persist)
        pending.clear()
    }
}
