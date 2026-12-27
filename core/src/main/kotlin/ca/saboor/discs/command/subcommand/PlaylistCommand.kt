package ca.saboor.discs.command.subcommand

import ca.saboor.discs.PlaybackControls
import ca.saboor.discs.utils.playlistContainer
import ca.saboor.discs.utils.queueJukebox
import org.bukkit.event.block.BlockExplodeEvent
import org.bukkit.event.entity.EntityExplodeEvent
import ca.saboor.discs.audio.AutoMix
import ca.saboor.discs.audio.MixEnvelope
import ca.saboor.discs.audio.MixFeatures
import ca.saboor.discs.audio.MixPlan
import ca.saboor.discs.audio.PlaybackFailure
import ca.saboor.discs.utils.extend.burnMetadata
import ca.saboor.discs.utils.extend.formatTrackDisplay
import ca.saboor.discs.utils.extend.suspendSyncAt
import ca.saboor.discs.utils.extend.suspendSyncFor
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*
import kotlinx.coroutines.future.await
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.block.Block
import org.bukkit.block.BlockFace
import org.bukkit.block.Jukebox
import org.bukkit.block.Container
import org.bukkit.block.Chest
import org.bukkit.block.DoubleChest
import org.bukkit.command.CommandSender
import org.bukkit.entity.Player
import org.bukkit.event.Event
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.block.Action
import org.bukkit.event.block.BlockBreakEvent
import org.bukkit.event.block.BlockPlaceEvent
import org.bukkit.event.inventory.InventoryMoveItemEvent
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.event.world.ChunkLoadEvent
import org.bukkit.event.world.ChunkUnloadEvent
import org.bukkit.inventory.EquipmentSlot
import org.bukkit.inventory.ItemStack
import org.bukkit.persistence.PersistentDataType
import org.koin.core.component.inject
import su.plo.slib.api.permission.PermissionDefault
import su.plo.voice.discs.AddonKeys
import su.plo.voice.discs.api.PlayerBurnEvent
import su.plo.voice.discs.api.PrePlayerBurnEvent
import su.plo.voice.discs.command.SubCommand
import su.plo.voice.discs.event.JukeboxEventListener
import su.plo.voice.discs.item.DiscHelper
import su.plo.voice.discs.item.NativePlaylist
import su.plo.voice.discs.utils.extend.*
import su.plo.voice.lavaplayer.libs.com.sedmelluq.discord.lavaplayer.track.AudioTrack

/** Playlist inventories are only inspected/edited on their region's server thread. */
class PlaylistCommand(private val jukeboxes: JukeboxEventListener, private val native: NativePlaylist? = null) : SubCommand(), Listener {
    private val discHelper: DiscHelper by inject()
    init {
        jukeboxes.shouldLoop = { playbackModes(it).first }
        jukeboxes.hasPlaylist = { container(it) != null }
    }

    fun container(block: Block): Container? {
        if (block.type != Material.JUKEBOX) return null
        if (native != null) return native.container(block)
        return block.getRelative(BlockFace.UP).getState(false).playlistContainer()
    }

    private fun cursor(box: Jukebox) = native?.cursor(box)
        ?: box.persistentDataContainer.get(AddonKeys.playlistPosition, PersistentDataType.INTEGER) ?: -1

    private fun playable(item: ItemStack) = item.amount == 1 && (native?.playable(item) ?: discHelper.isRecord(item))
    private fun contents(chest: Container): Map<Int, ItemStack> = buildMap {
        chest.inventory.contents.forEachIndexed { slot, item ->
            if (item != null && playable(item)) put(slot, item.clone())
        }
    }

    // Stop and decoder failure park the current custom disc. Calling stopPlaying on 26.4
    // would immediately swap it, so keep the clock held until Play, replacement or eject.
    private val stopped = ConcurrentHashMap<Block, ItemStack>()
    fun onPlaylistSongPlaying(block: Block) {
        val box = block.getState(false) as? Jukebox ?: return
        val record = box.record
        val custom = record.isCustomDisc(discHelper)
        val parked = stopped[block] == record
        if (custom || parked) native?.holdClock(box)
        if (isQueued(block) || jukeboxes.isPlaying(block) || parked) return
        val chest = container(block) ?: return
        if (custom || modes[block]?.let { !it.first || it.second } == true ||
            chest.inventory.contents.any { it?.hasIdentifier() == true })
            startChestQueue(block, chest)
    }

    /** The backport uses a single synchronous exchange, with no addItem/drop fallback. */
    private fun select(block: Block, layout: DiscLayout<ItemStack>, index: Int, replay: Boolean = false): Boolean {
        val box = block.asJukebox() ?: return false
        val chest = container(block) ?: return false
        val previous = box.record.takeUnless { it.type.isAir }
        if (previous != layout.tracks.getOrNull(layout.current)) return false
        val slot = layout.slot(index)
        val disc = layout.tracks[index]
        if (slot < 0) {
            if (replay && !disc.hasIdentifier()) {
                if (native != null) native.restart(box)
                else {
                    box.setRecord(disc.clone())
                    return box.update(false, false)
                }
            }
            return true
        }
        val inventory = chest.inventory
        if (slot >= inventory.size || inventory.getItem(slot) != disc) return false
        if (native != null) {
            if (!native.advance(box, chest, slot)) return false
        } else {
            box.setRecord(disc.clone())
            box.persistentDataContainer.set(AddonKeys.playlistPosition, PersistentDataType.INTEGER, slot)
            inventory.setItem(slot, previous?.clone())
            try {
                if (!box.update(false, false)) {
                    inventory.setItem(slot, disc.clone())
                    return false
                }
            } catch (error: Exception) {
                if (block.asJukebox()?.record != disc) inventory.setItem(slot, disc.clone())
                throw error
            }
        }
        if (block.asJukebox()?.record != disc) return false
        layout.swapped(index)
        return true
    }

    private class Pending(val overwrite: Boolean = false, @Volatile var created: Long = System.currentTimeMillis()) {
        @Volatile var tracks: List<AudioTrack>? = null
        @Volatile var songs: List<ca.saboor.discs.playlist.CatalogPlaylistClient.Song>? = null
        val matching = java.util.concurrent.atomic.AtomicBoolean(false)
    }
    private val pending = ConcurrentHashMap<UUID, Pending>()
    private val queueStates = ConcurrentHashMap<Block, QueueState>()
    data class QueueItem(val title: String, val sprite: String)
    data class QueueView(val items: List<QueueItem>, val currentIndex: Int, val crossfadeSeconds: Int)
    /** Commands belong to a running queue. Unloading the block retires them with its job. */
    internal class QueueState(items: List<QueueItem>) {
        lateinit var job: Job
        private var items = items
        @Volatile var currentIndex = 0
        @Volatile var crossfadeSeconds = 3
        @Volatile var lastCrossfadeSeconds = 3
        val inventoryChanged = java.util.concurrent.atomic.AtomicBoolean()
        val restart = java.util.concurrent.atomic.AtomicBoolean()
        data class Skip(val target: Int?)
        private var skip: Skip? = null

        @Synchronized fun view() = QueueView(items, currentIndex, crossfadeSeconds)
        @Synchronized fun requestSkip(target: Int? = null) {
            if (target == null || target in items.indices) skip = Skip(target)
        }
        @Synchronized fun takeSkip(): Skip? = skip.also { skip = null }
        @Synchronized fun refresh(updated: List<QueueItem>, index: Int, remap: (Int) -> Int) {
            // A removed jump target must not turn into an unintended skip.
            skip?.target?.let { skip = remap(it).takeIf(updated.indices::contains)?.let(::Skip) }
            items = updated
            currentIndex = index
        }
    }
    private val crossfadeDefaults = ConcurrentHashMap<Block, Pair<Int, Int>>()
    fun crossfadeSettings(block: Block): Pair<Int, Int> = queueStates[block]?.let { it.crossfadeSeconds to it.lastCrossfadeSeconds }
        ?: crossfadeDefaults[block] ?: (3 to 3)
    fun restoreCrossfade(block: Block, seconds: Int, last: Int) { crossfadeDefaults[block] = seconds.coerceIn(0, 30) to last.coerceIn(1, 30) }
    private val autoMixSettings = ConcurrentHashMap<Block, Boolean>()
    fun autoMixEnabled(block: Block) = autoMixSettings[block] ?: false
    fun restoreAutoMix(block: Block, enabled: Boolean) { autoMixSettings[block] = enabled }
    fun toggleAutoMix(block: Block) { restoreAutoMix(block, !autoMixEnabled(block)) }
    private data class PreparedMix(val track: AudioTrack, val sections: List<MixFeatures>)
    private data class MixCommitKey(val controls: PlaybackControls, val nextIdentifier: String, val occurrence: Int,
                                    val baseRate: Double)

    private val modes = ConcurrentHashMap<Block, Pair<Boolean, Boolean>>()
    fun playbackModes(block: Block) = modes[block] ?: (isQueued(block) to false)
    fun displayedModes(block: Block) = modes[block] ?: ((container(block) != null) to false)
    fun restoreModes(block: Block, loop: Boolean, shuffle: Boolean) { modes[block] = loop to shuffle }
    fun toggleLoop(block: Block) {
        val mode = displayedModes(block)
        val newLoop = !mode.first
        restoreModes(block, newLoop, mode.second)
    }
    fun toggleShuffle(block: Block) { val mode = displayedModes(block); restoreModes(block, mode.first, !mode.second) }
    fun hasSettings(block: Block) = modes.containsKey(block) || autoMixSettings.containsKey(block) ||
        crossfadeDefaults.containsKey(block) || queueStates.containsKey(block)
    fun unloadSettings(block: Block) {
        crossfadeDefaults.remove(block)
        autoMixSettings.remove(block)
        modes.remove(block)
    }
    fun clearSettings(block: Block) {
        unloadSettings(block)
        stopped.remove(block)
        pendingLoopQueues.remove(block)
    }
    private data class QueueResume(val disc: ItemStack, val positionMs: Long, val paused: Boolean)
    private val pendingLoopQueues = ConcurrentHashMap<Block, QueueResume>()

    fun queueView(block: Block): QueueView? = queueStates[block]?.view()

    fun changeCrossfade(block: Block, delta: Int) {
        queueStates[block]?.let { state ->
            synchronized(state) {
                state.crossfadeSeconds = (state.crossfadeSeconds + delta).coerceIn(0, 30)
                if (state.crossfadeSeconds > 0) state.lastCrossfadeSeconds = state.crossfadeSeconds
                crossfadeDefaults[block] = state.crossfadeSeconds to state.lastCrossfadeSeconds
            }
        }
    }

    fun toggleCrossfade(block: Block) {
        queueStates[block]?.let { state ->
            synchronized(state) {
                state.crossfadeSeconds = if (state.crossfadeSeconds > 0) 0 else state.lastCrossfadeSeconds
                crossfadeDefaults[block] = state.crossfadeSeconds to state.lastCrossfadeSeconds
            }
        }
    }

    fun restartTrack(block: Block): Boolean = queueStates[block]?.restart?.compareAndSet(false, true) == true

    fun isQueued(block: Block) = queueStates.containsKey(block)
    fun stopQueue(block: Block, park: Boolean = true) {
        if (park && isQueued(block)) {
            block.asJukebox()?.let { box ->
                stopped[block] = box.record.clone()
                if (native == null) box.stopPlaying()
            }
        } else stopped.remove(block)
        pendingLoopQueues.remove(block)
        queueStates.remove(block)?.job?.cancel()
    }

    fun jumpToTrack(block: Block, index: Int) {
        queueStates[block]?.requestSkip(index)
    }

    fun skipTrack(block: Block) {
        queueStates[block]?.requestSkip()
    }

    override val name = "playlist"
    override val permissions = listOf("playlist" to PermissionDefault.OP)

    private fun Player.allowed(permission: String) =
        hasPermission("pv.addon.discs.$permission") || hasPermission("vc.addon.discs.$permission")

    private fun message(player: Player, text: String, error: Boolean = false) =
        player.sendMessage(Component.text(text, if (error) NamedTextColor.RED else NamedTextColor.GREEN))

    override fun checkCanExecute(sender: CommandSender) =
        (sender.hasPermission("pv.addon.discs.playlist") || sender.hasPermission("vc.addon.discs.playlist")) &&
            (sender.hasPermission("pv.addon.discs.burn") || sender.hasPermission("vc.addon.discs.burn"))

    override fun suggest(source: CommandSender, arguments: Array<out String>): List<String> {
        if (!checkCanExecute(source)) return emptyList()
        return when (arguments.size) {
            2 -> listOf("<playlisturl>")
            3, 4 -> listOf("shuffle", "reverse", "overwrite").filter { option ->
                option !in arguments.drop(2).dropLast(1).map { it.lowercase(java.util.Locale.ROOT) } &&
                    !(option in listOf("shuffle", "reverse") && arguments.drop(2).dropLast(1).any { it.equals("shuffle", true) || it.equals("reverse", true) }) &&
                    option.startsWith(arguments.last(), ignoreCase = true)
            }
            else -> emptyList()
        }
    }

    override fun execute(sender: CommandSender, arguments: Array<out String>) {
        val player = sender as? Player ?: run { sender.sendMessage("Player only command"); return }
        if (!checkCanExecute(player)) { message(player, "No permission.", true); return }
        val url = arguments.getOrNull(1)
        val options = arguments.drop(2).map { it.lowercase(java.util.Locale.ROOT) }
        val order = options.firstOrNull { it == "shuffle" || it == "reverse" }
        if (url == null || arguments.size !in 2..4 || options.any { it !in listOf("shuffle", "reverse", "overwrite") } ||
            options.distinct().size != options.size || options.count { it == "shuffle" || it == "reverse" } > 1) {
            message(player, "Usage: /disc playlist <playlisturl> [shuffle|reverse] [overwrite]", true)
            return
        }
        val request = Pending(overwrite = "overwrite" in options)
        pending[player.uniqueId] = request
        message(player, if (request.overwrite) "Loading playlist (overwrite enabled: existing disc songs can be replaced)..." else "Loading playlist (existing disc songs will be preserved)...")
        scope.launch {
            try {
                val voicePlayer = voiceServer?.let { player.asVoicePlayer(it) }
                if (voicePlayer != null && !suspendSyncFor(player, voiceServer, plugin) {
                    PrePlayerBurnEvent(voicePlayer, url).callEvent()
                }) {
                    pending.remove(player.uniqueId, request)
                    return@launch
                }
                val catalog = ca.saboor.discs.playlist.CatalogPlaylistClient.parse(url)
                val loadedTracks = if (catalog == null) audioPlayerManager.getPlaylist(url).await().tracks else {
                    val settings = config.playlistSources
                    val token = if (catalog.service == "Spotify")
                        System.getenv("SPOTIFY_ACCESS_TOKEN")?.takeIf { it.isNotBlank() } ?: settings.spotifyAccessToken
                    else System.getenv("APPLE_MUSIC_DEVELOPER_TOKEN")?.takeIf { it.isNotBlank() } ?: settings.appleMusicDeveloperToken
                    val imported = withContext(Dispatchers.IO) {
                        if (token.isBlank()) ca.saboor.discs.playlist.PublicPlaylistClient().load(catalog)
                        else ca.saboor.discs.playlist.PublicPlaylistClient.Result(
                            ca.saboor.discs.playlist.CatalogPlaylistClient().load(catalog, token))
                    }
                    imported.notice?.let { notice -> suspendSyncFor(player, voiceServer, plugin) { message(player, notice) } }
                    request.songs = when (order) {
                        "shuffle" -> imported.songs.shuffled()
                        "reverse" -> imported.songs.reversed()
                        else -> imported.songs
                    }
                    emptyList()
                }
                val tracks = when (order) {
                    "shuffle" -> loadedTracks.shuffled()
                    "reverse" -> loadedTracks.reversed()
                    else -> loadedTracks.toList()
                }
                require(tracks.isNotEmpty() || !request.songs.isNullOrEmpty()) { "Playlist has no tracks." }
                request.created = System.currentTimeMillis()
                request.tracks = tracks
                suspendSyncFor(player, voiceServer, plugin) {
                    if (pending[player.uniqueId] === request) {
                        message(player, "Loaded ${request.songs?.size ?: tracks.size} tracks (${order ?: "playlist order"}). Right-click a chest or shulker box above a jukebox within 2 minutes to burn blank discs and play. Sneak-click opens the container.")
                    }
                }
            } catch (e: CancellationException) {
                pending.remove(player.uniqueId, request)
                throw e
            } catch (e: Exception) {
                if (pending.remove(player.uniqueId, request)) suspendSyncFor(player, voiceServer, plugin) {
                    message(player, "Failed to load playlist: ${e.message ?: "Unknown error"}", true)
                }
            }
        }
    }

    // Respect protection plugins' block-use decisions, including events where item use alone is denied.
    @EventHandler(priority = EventPriority.HIGHEST)
    fun onChestClick(event: PlayerInteractEvent) {
        if (event.action != Action.RIGHT_CLICK_BLOCK || event.hand != EquipmentSlot.HAND ||
            event.useInteractedBlock() == Event.Result.DENY || event.player.isSneaking) return
        val clicked = event.clickedBlock ?: return
        val clickedChest = clicked.getState(false).playlistContainer() ?: return
        val block = clickedChest.queueJukebox() ?: return
        val chest = container(block) ?: return
        val player = event.player
        val request = pending[player.uniqueId]
        if (request != null && !request.matching.get() && System.currentTimeMillis() - request.created > 120_000) {
            pending.remove(player.uniqueId, request)
            message(player, "Playlist selection expired. Run /disc playlist again.", true)
            return
        }
        if (!player.allowed("play") || request == null) return
        if (jukeboxes.isPlaying(block) || isQueued(block) && block.asJukebox()?.record?.hasIdentifier() == true) {
            message(player, "This jukebox is busy. Sneak-right-click with empty hands for controls.", true)
            return
        }
        if (!checkCanExecute(player)) { message(player, "No permission to burn playlists.", true); return }
        val tracks = request.tracks ?: run { message(player, "Playlist is still loading.", true); return }
        val songs = request.songs
        if (songs != null) {
            if (!request.matching.compareAndSet(false, true)) {
                message(player, "Playlist songs are already being matched.")
                return
            }
            val slots = burnSlots(block, chest).mapNotNull { slot ->
                discAt(block, chest, slot)?.takeIf { eligibleDisc(player, it, request.overwrite) }?.clone()?.let { slot to it }
            }.take(songs.size).toMap()
            if (slots.isEmpty()) {
                request.matching.set(false)
                message(player, "No eligible blank music discs found.", true)
                return
            }
            event.isCancelled = true
            message(player, "Matching ${slots.size} songs for ${slots.size} ${if (request.overwrite) "eligible" else "blank"} discs...")
            scope.launch {
                try {
                    val matched = songs.take(slots.size).mapIndexed { index, song ->
                        ensureActive()
                        if (pending[player.uniqueId] !== request) throw CancellationException("Playlist selection replaced")
                        withTimeout(30_000L) {
                            runCatching { audioPlayerManager.getPlaylist("ytsearch:${song.query}").await().tracks.firstOrNull() }.getOrNull()
                                ?: runCatching { audioPlayerManager.getPlaylist("scsearch:${song.query}").await().tracks.firstOrNull() }.getOrNull()
                                ?: error("No playable match for song ${index + 1}: ${song.artist} - ${song.title}")
                        }
                    }
                    suspendSyncAt(block.location, voiceServer, plugin) {
                        if (pending[player.uniqueId] !== request) return@suspendSyncAt
                        val liveChest = container(block) ?: return@suspendSyncAt
                        if (block.type != Material.JUKEBOX || jukeboxes.isPlaying(block) ||
                            !checkCanExecute(player) || !player.allowed("play")) {
                            message(player, "Container or jukebox changed while matching. Try clicking again.", true)
                            return@suspendSyncAt
                        }
                        burnPlaylist(player, block, liveChest, request, matched, slots)
                    }
                } catch (e: TimeoutCancellationException) {
                    messageOnPlayerThread(player, "Song matching timed out. Try clicking the container again.")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    messageOnPlayerThread(player, "Failed to match playlist: ${e.message ?: "Unknown error"}")
                } finally {
                    request.matching.set(false)
                    request.created = System.currentTimeMillis()
                }
            }
            return
        }
        burnPlaylist(player, block, chest, request, tracks)
    }

    private suspend fun messageOnPlayerThread(player: Player, text: String) {
        suspendSyncFor(player, voiceServer, plugin) { message(player, text, true) }
    }

    private fun eligibleDisc(player: Player, item: ItemStack, overwrite: Boolean): Boolean =
        discHelper.isRecord(item) && item.amount == 1 && (overwrite || !item.isCustomDisc(discHelper)) &&
            (!config.burnableTag.requireBurnableTag ||
                item.itemMeta.persistentDataContainer.has(AddonKeys.burnableKey, PersistentDataType.BYTE) ||
                player.allowed("burn.burnable_check_bypass"))

    // Minecraft may already have pulled a blank disc before the player clicks the chest.
    private fun burnSlots(block: Block, chest: Container): List<Int> {
        val box = block.asJukebox() ?: return emptyList()
        val cursor = cursor(box)
        return listOf(-1) + (0 until chest.inventory.size).sortedBy { it <= cursor }
    }

    private fun discAt(block: Block, chest: Container, slot: Int) =
        if (slot == -1) block.asJukebox()?.record?.takeUnless { it.type.isAir }
        else if (slot in 0 until chest.inventory.size) chest.inventory.getItem(slot) else null

    private fun burnPlaylist(player: Player, block: Block, chest: Container, request: Pending,
                             tracks: List<AudioTrack>, slots: Map<Int, ItemStack>? = null) {
        var burned = 0
        val inventory = chest.inventory
        // Matching reserves specific blank discs. If any changed, leave all discs untouched.
        if (slots != null && slots.any { (slot, original) -> discAt(block, chest, slot) != original || !eligibleDisc(player, original, request.overwrite) }) {
            message(player, "Container contents changed while matching. Click again to retry.", true)
            return
        }
        val voicePlayer = voiceServer?.let { player.asVoicePlayer(it) }
        for (slot in slots?.keys ?: burnSlots(block, chest)) {
            if (burned >= tracks.size) break
            val item = discAt(block, chest, slot)?.clone() ?: continue
            if (!eligibleDisc(player, item, request.overwrite)) continue
            val track = tracks[burned]
            val original = item.clone()
            if (voicePlayer != null && !PlayerBurnEvent(voicePlayer, track, item).callEvent()) continue
            if (discAt(block, chest, slot) != original) continue
            val identifier = track.info.uri?.takeIf { it.isNotBlank() } ?: track.identifier
            if (Bukkit.getServer().getMinecraftVersionInt() >= 12103) discHelper.showSongTooltip(item, false)
            item.burnMetadata(identifier, formatTrackDisplay(track.info.title, track.info.author), config, discHelper)
            if (slot == -1) {
                val box = block.asJukebox() ?: break
                if (isQueued(block)) stopQueue(block, park = false)
                if (native != null) native.replaceRecord(box, item)
                else {
                    box.setRecord(item)
                    if (!box.update(false, false)) break
                }
            } else inventory.setItem(slot, item)
            burned++
        }
        pending.remove(player.uniqueId, request)
        if (burned > 0) message(player, "Burned $burned playlist tracks in container slot order.")
        else message(player, "No eligible blank music discs found.", true)
        startChestQueue(block, chest, player)
    }

    /** Called only on the inventory's server thread, after the inventory mutation commits. */
    fun startChestQueue(block: Block, chest: Container, player: Player? = null, initialIndex: Int? = null, initialPositionMs: Long = 0L, initiallyPaused: Boolean = false) {
        if (isQueued(block) || jukeboxes.isPlaying(block)) return
        val box = block.asJukebox() ?: return
        val live = container(block) ?: return
        if (live.block != chest.block && live.inventory.holder !is DoubleChest) return
        val record = box.record.takeUnless { it.type.isAir }?.clone()
        // An empty native jukebox will pull its own first disc on the next server tick.
        if (native != null && record == null) return
        if (record != null && !playable(record)) return
        var layout = DiscLayout(record, contents(live), cursor(box))
        val discs = layout.tracks
        if (discs.isEmpty()) return
        val resumeParked = stopped.remove(block) == record && record != null
        if (record != null && (resumeParked || !box.isPlaying)) {
            if (native != null) native.restart(box)
            else {
                box.setRecord(record)
                if (!box.update(false, false)) return
            }
        }
        fun queueItems(discs: List<ItemStack>) = discs.map { disc ->
            QueueItem(disc.itemMeta.lore()?.firstOrNull()?.let { PlainTextComponentSerializer.plainText().serialize(it) }
                ?.takeIf { it.isNotBlank() } ?: disc.customDiscIdentifier(discHelper) ?: disc.type.name.removePrefix("MUSIC_DISC_").replace('_', ' '),
                "item/${disc.type.name.lowercase(java.util.Locale.ROOT)}")
        }
        fun mixKeys(tracks: List<ItemStack>) = queueTrackKeys(tracks) { it.customDiscIdentifier(discHelper) }
        val initialKeys = mixKeys(discs)
        val state = QueueState(queueItems(discs))
        crossfadeSettings(block).let { (seconds, last) -> state.crossfadeSeconds = seconds; state.lastCrossfadeSeconds = last }
        val queue = scope.launch(start = CoroutineStart.LAZY) {
            val queueJob = coroutineContext.job
            var current: Job? = null
            var outgoing: Job? = null
            var controls = PlaybackControls(initialFilterConfig = jukeboxes.filterConfig(block), initialPositionMs = initialPositionMs)
            if (initiallyPaused) controls.togglePause()
            var oldControls: PlaybackControls? = null
            var liveDiscs = discs
            var keys = initialKeys
            val order = ChestQueueOrder()
            var index = initialIndex?.takeIf { it in discs.indices } ?: layout.current.coerceAtLeast(0)
            var activeDisc = discs[index]
            val played = mutableSetOf<Int>()
            // Read the same next slot as Minecraft's chest menu on the owning region.
            var nativeNext: Int? = null
            suspend fun next(commit: Boolean): Int? {
                val (loop, shuffle) = playbackModes(block)
                if (shuffle) return if (commit) order.next(liveDiscs.size, index, loop, true)
                    else order.peek(liveDiscs.size, index, loop, true)
                order.reset()
                played.add(index)
                if (commit && native != null) {
                    nativeNext = suspendSyncAt(block.location, voiceServer, plugin) {
                        if (queueStates[block] !== state || !block.world.isChunkLoaded(block.x shr 4, block.z shr 4)) return@suspendSyncAt null
                        val box = block.getState(false) as? Jukebox ?: return@suspendSyncAt null
                        container(block)?.let { native.nextSlot(box, it) }
                    }
                }
                val target = nativeNext?.let(layout::atSlot) ?: layout.next()
                if (target < 0) return null
                if (target in played) {
                    if (!loop) return null
                    if (commit) played.clear()
                }
                return target
            }
            var parkOnEnd = false
            var refreshTicks = 0
            var envelope: MixEnvelope? = null
            var outgoingDisc: ItemStack? = null
            var outgoingIndex = 0
            var recoveryStart = 0L
            var recoveryGain = 1.0
            var recoveryTempo = 1.0
            var haltAtEnd = false
            var fadeOutStart: Long? = null
            var fadeOutGain = 1.0
            var fadeOutMs = 0L
            val mixCommitment = ca.saboor.discs.audio.MixPlanCommitment<MixCommitKey>()
            var preparing: Deferred<PreparedMix?>? = null
            var preparingKey: QueueTrackKey? = null
            var preparingForAutoMix = false
            fun fadeDuration() = if (autoMixEnabled(block)) 2_000L else state.crossfadeSeconds * 1_000L
            fun prepare(target: Int) {
                val key = keys.getOrNull(target) ?: return
                val identifier = key.identifier
                val analyze = autoMixEnabled(block)
                if (preparing != null && preparingKey == key && preparingForAutoMix == analyze) return
                preparing?.cancel()
                preparingKey = key
                preparingForAutoMix = analyze
                preparing = async(Dispatchers.IO) {
                    try {
                        val track = withTimeout(15_000L) {
                            audioPlayerManager.getTrack(identifier).await()
                        }
                        audioPlayerManager.prepareSongEdges(track)
                        // No beat estimate is a normal fallback; a decoder/load exception is a failed song.
                        val features = if (analyze) audioPlayerManager.analyzeMixSections(track) else emptyList()
                        PreparedMix(track, features)
                    } catch (e: CancellationException) {
                        if (e !is TimeoutCancellationException) throw e
                        null
                    } catch (e: Exception) {
                        // Retry through normal playback for a useful error, without erasing a valid URL.
                        ensureActive()
                        audioPlayerManager.reportPlaybackFailure(identifier,
                            PlaybackFailure.message(e, "Next-song preload failed"), e, "Next-song preload")
                        null
                    }
                }
            }
            suspend fun prepared(target: Int): PreparedMix? =
                if (preparingKey == keys.getOrNull(target) && preparing?.isCompleted == true) preparing?.await() else null
            suspend fun start(index: Int, nextControls: PlaybackControls, overlap: Boolean, prepared: PreparedMix? = null, replay: Boolean = false): Job? =
                suspendSyncAt(block.location, voiceServer, plugin) {
                    if (!queueJob.isActive || queueStates[block] !== state || !block.world.isChunkLoaded(block.x shr 4, block.z shr 4) ||
                        (!overlap && jukeboxes.isPlaying(block)) || !select(block, layout, index, replay)) return@suspendSyncAt null
                    state.currentIndex = index
                    val disc = liveDiscs[index]
                    activeDisc = disc
                    nativeNext = native?.let { bridge ->
                        val box = block.getState(false) as? Jukebox ?: return@let null
                        container(block)?.let { bridge.nextSlot(box, it) }
                    }
                    val id = keys[index]?.identifier
                    // A vanilla song has no voice stream. Its real jukebox timer drives completion.
                    if (id == null) Job()
                    else jukeboxes.playChestTrack(id, block, disc.itemMeta, player, controls = nextControls,
                        overlap = overlap, preparedTrack = prepared?.track)
                }
            suspend fun recoverOutgoing(): Boolean {
                val old = outgoing ?: return false
                val oldState = oldControls ?: return false
                if (!old.isActive) return false
                if (outgoingIndex !in liveDiscs.indices || !suspendSyncAt(block.location, voiceServer, plugin) {
                        queueStates[block] === state && select(block, layout, outgoingIndex)
                    }) return false
                current?.cancelAndJoin()
                controls.transitionPartner = null
                current = old; controls = oldState
                activeDisc = outgoingDisc ?: activeDisc
                index = remapQueueIndex(liveDiscs, liveDiscs, outgoingIndex, activeDisc)
                state.currentIndex = index
                outgoing = null; oldControls = null; outgoingDisc = null; envelope = null
                controls.setMixBassGain(1.0)
                controls.setMixPasses()
                recoveryGain = controls.currentGain; recoveryTempo = controls.mixTempoFactor; recoveryStart = controls.sentAudioMs
                suspendSyncAt(block.location, voiceServer, plugin) { jukeboxes.restorePlayback(block, old, controls) }
                return true
            }
            suspend fun transition(target: Int, plan: MixPlan?): Boolean {
                controls.goodAutoMixUpcoming = false
                controls.autoMixStatus = null
                mixCommitment.clear()
                // Repeated skips while loading retain the song that is actually audible.
                if (controls.sentAudioMs == 0L && outgoing != null) recoverOutgoing()
                controls.transitionPartner = null
                outgoing?.cancelAndJoin(); outgoing = null; oldControls = null
                val ready = prepared(target)
                val overlap = current?.isActive == true && keys.getOrNull(index) != null && keys.getOrNull(target) != null
                val mixPlan = plan ?: if (overlap && autoMixEnabled(block) && ready != null) {
                    val features = controls.mixAnalysis.snapshot()
                    val rate = controls.filterConfig.speed * controls.filterConfig.tempo
                    AutoMix.chooseSection(features, ready.sections, ready.track.duration, rate)?.let {
                        AutoMix.plan(controls.duration, ready.track.duration, features, it, controls.playbackRate, rate)
                    }
                } else null
                val fade = if (overlap) mixPlan?.durationMs ?: fadeDuration() else 0L
                if (fade <= 0) {
                    current?.cancelAndJoin()
                    controls = if (keys[target] != null) controls.nextTrack()
                        else PlaybackControls(initialVolume = controls.volume, initialFilterConfig = controls.filterConfig)
                    controls.autoMixAnalysis = autoMixEnabled(block)
                    current = start(target, controls, false, ready, replay = true) ?: return false
                } else {
                    val previous = current
                    val previousControls = controls
                    val previousDisc = activeDisc
                    val previousIndex = index
                    val cue = if (ready?.track?.isSeekable == true) mixPlan?.cueMs ?: 0L else 0L
                    val nextControls = controls.nextTrack(gain = 0.0, cueMs = cue)
                    nextControls.autoMixAnalysis = autoMixEnabled(block)
                    nextControls.setMixBassGain(if (mixPlan?.beatAligned == true) 0.0 else 1.0)
                    previousControls.setMixBassGain(1.0)
                    previousControls.setMixPasses()
                    nextControls.setMixPasses(highHz = if (mixPlan?.beatAligned == true) 800.0 else 0.0)
                    nextControls.setMixTempoFactor(mixPlan?.tempoFactor ?: 1.0)
                    nextControls.transitionPartner = previousControls
                    val next = start(target, nextControls, true, ready) ?: return false
                    envelope = MixEnvelope(fade, previousControls.currentGain, mixPlan?.incomingGain ?: 1.0,
                        mixPlan?.beatAligned == true, mixPlan?.tempoFactor ?: 1.0, previousControls.mixTempoFactor)
                    outgoing = previous; oldControls = previousControls
                    outgoingDisc = previousDisc; outgoingIndex = previousIndex
                    controls = nextControls; current = next
                }
                preparing?.cancel(); preparing = null; preparingKey = null
                index = target; fadeOutStart = null; haltAtEnd = false; parkOnEnd = false; recoveryGain = 1.0; recoveryTempo = 1.0
                return true
            }
            try {
                controls.autoMixAnalysis = autoMixEnabled(block)
                current = start(index, controls, false) ?: return@launch
                while (isActive) {
                    delay(50)
                    val vanilla = keys[index] == null
                    val status = suspendSyncAt(block.location, voiceServer, plugin) {
                        if (!queueJob.isActive || queueStates[block] !== state || !block.world.isChunkLoaded(block.x shr 4, block.z shr 4)) return@suspendSyncAt null
                        if (container(block) == null) return@suspendSyncAt null
                        val box = block.getState(false) as? Jukebox ?: return@suspendSyncAt null
                        val cursor = native?.cursor(box) ?: layout.cursor
                        if (box.record != activeDisc || cursor != layout.cursor) {
                            // Vanilla already advanced. Adopt that exact slot, never swap twice.
                            val adopted = layout.atSlot(cursor)
                            if (!vanilla || native == null || adopted < 0 || liveDiscs[adopted] != box.record) return@suspendSyncAt null
                            layout.swapped(adopted)
                            return@suspendSyncAt adopted
                        }
                        if (vanilla) {
                            val (loop, shuffle) = playbackModes(block)
                            // Vanilla normally swaps on its own. In advanced modes claim only
                            // its one-second grace period after the music has already finished.
                            if (!box.isPlaying || ((!loop || shuffle) && native?.atEnd(box) == true)) {
                                native?.holdClock(box)
                                (current as? CompletableJob)?.complete()
                            }
                        }
                        if (!vanilla && native == null && !box.isPlaying) {
                            val snapshot = block.asJukebox() ?: return@suspendSyncAt null
                            snapshot.setRecord(activeDisc.clone())
                            snapshot.update(false, false)
                        }
                        -1
                    } ?: break
                    if (status >= 0) {
                        current?.cancelAndJoin()
                        index = status
                        controls = PlaybackControls(initialVolume = controls.volume, initialFilterConfig = controls.filterConfig)
                        current = start(index, controls, false) ?: break
                        continue
                    }
                    if (state.restart.getAndSet(false)) {
                        state.takeSkip()
                        // During an incoming load, retain the song that is still audible.
                        if (controls.sentAudioMs == 0L && outgoing != null) recoverOutgoing()
                        val resumed = controls.copyForRestart()
                        controls.transitionPartner = null
                        preparing?.cancelAndJoin(); preparing = null; preparingKey = null
                        current?.cancelAndJoin()
                        outgoing?.cancelAndJoin(); outgoing = null; oldControls = null; outgoingDisc = null; envelope = null
                        mixCommitment.clear()
                        fadeOutStart = null; haltAtEnd = false
                        recoveryGain = 1.0; recoveryTempo = 1.0; recoveryStart = 0L
                        controls = resumed
                        current = start(index, controls, false) ?: break
                        continue
                    }
                    controls.autoMixAnalysis = autoMixEnabled(block)
                    if (!controls.autoMixAnalysis) {
                        controls.goodAutoMixUpcoming = false
                        controls.autoMixStatus = null
                        mixCommitment.clear()
                    }
                    if (state.inventoryChanged.getAndSet(false) || ++refreshTicks >= 40 || current?.isActive != true) {
                        refreshTicks = 0
                        val updated = suspendSyncAt(block.location, voiceServer, plugin) {
                            if (queueStates[block] !== state) return@suspendSyncAt null
                            val liveChest = container(block) ?: return@suspendSyncAt null
                            val box = block.getState(false) as? Jukebox ?: return@suspendSyncAt null
                            if (box.record != activeDisc) return@suspendSyncAt null
                            nativeNext = native?.nextSlot(box, liveChest)
                            contents(liveChest)
                        } ?: break
                        if (!layout.matches(updated)) {
                            val previous = liveDiscs
                            layout = DiscLayout(activeDisc, updated, layout.cursor)
                            liveDiscs = layout.tracks
                            val (newKeys, items) = suspendSyncAt(block.location, voiceServer, plugin) {
                                mixKeys(liveDiscs) to queueItems(liveDiscs)
                            }
                            keys = newKeys
                            index = layout.current
                            state.refresh(items, index) { target ->
                                remapQueueIndex(previous, liveDiscs, target, previous[target])
                            }
                            outgoingDisc?.let { outgoingIndex = remapQueueIndex(previous, liveDiscs, outgoingIndex, it) }
                            order.reset()
                            played.clear()
                            preparing?.cancel(); preparing = null; preparingKey = null
                        }
                    }
                    var playing = current ?: break
                    val skip = state.takeSkip()
                    if (skip != null) {
                        val target = skip.target ?: next(true)
                        if (target == null) {
                            if (controls.sentAudioMs == 0L && outgoing != null) recoverOutgoing()
                            playing = current ?: break
                            parkOnEnd = true
                            if (vanilla || controls.paused || fadeDuration() <= 0) break
                            controls.transitionPartner = null
                            outgoing?.cancelAndJoin(); outgoing = null; oldControls = null; envelope = null
                            if (fadeOutStart == null) {
                                fadeOutStart = controls.sentAudioMs; fadeOutGain = controls.currentGain; fadeOutMs = fadeDuration()
                            }
                        } else {
                            if (!transition(target, null)) break
                            continue
                        }
                    }
                    fadeOutStart?.let { began ->
                        val progress = (controls.sentAudioMs - began).toDouble() / fadeOutMs.coerceAtLeast(1)
                        controls.setGain(AutoMix.gains(progress, fadeOutGain).first)
                    }
                    if (fadeOutStart != null) {
                        controls.goodAutoMixUpcoming = false
                        if (!playing.isActive || controls.sentAudioMs - fadeOutStart!! >= fadeOutMs) break
                        continue
                    }
                    if (outgoing != null) {
                        if (controls.failure != null || !playing.isActive && controls.sentAudioMs == 0L) {
                            if (recoverOutgoing()) { haltAtEnd = true; continue }
                        }
                        val fade = envelope!!
                        if (controls.sentAudioMs > 0L) {
                            val gains = fade.gains(controls.sentAudioMs)
                            oldControls?.setGain(gains.first); controls.setGain(gains.second)
                            val passes = fade.passCutoffs(controls.sentAudioMs)
                            oldControls?.setMixPasses(lowHz = passes.first)
                            controls.setMixPasses(highHz = passes.second)
                            val bass = fade.bassGains(controls.sentAudioMs)
                            oldControls?.setMixBassGain(bass.first); controls.setMixBassGain(bass.second)
                            if (fade.beatMatched) {
                                val tempos = fade.tempos(controls.sentAudioMs)
                                oldControls?.setMixTempoFactor(tempos.first)
                                controls.setMixTempoFactor(tempos.second)
                            }
                        }
                        // No fade clock advances until incoming audio is transmitted, including live streams.
                        if (fade.complete(controls.sentAudioMs) || outgoing?.isActive != true) {
                            outgoing?.cancelAndJoin(); outgoing = null; oldControls = null; outgoingDisc = null
                            controls.transitionPartner = null
                            controls.setMixBassGain(1.0)
                            controls.setMixPasses()
                            recoveryGain = controls.currentGain
                            recoveryTempo = controls.mixTempoFactor
                            recoveryStart = controls.sentAudioMs
                            if (controls.sentAudioMs == 0L) { controls.setGain(1.0); recoveryGain = 1.0 }
                            envelope = null
                        }
                    } else if (recoveryGain < 1.0 || recoveryTempo != 1.0) {
                        val progress = ((controls.sentAudioMs - recoveryStart) / 2_000.0).coerceIn(0.0, 1.0)
                        controls.setGain(recoveryGain + (1.0 - recoveryGain) * progress)
                        if (progress >= 1.0) recoveryGain = 1.0
                        controls.setMixTempoFactor(AutoMix.releaseTempo(recoveryTempo, controls.sentAudioMs - recoveryStart))
                        if (controls.sentAudioMs - recoveryStart >= 4_000) recoveryTempo = 1.0
                    }
                    playing = current ?: break
                    if (!playing.isActive) {
                        playing.join()
                        if (playing.isCancelled || haltAtEnd || controls.failure != null) {
                            parkOnEnd = true
                            break
                        }
                        val target = next(true)
                        if (target == null) {
                            parkOnEnd = true
                            break
                        }
                        if (!transition(target, null)) break
                        continue
                    }
                    if (outgoing != null || haltAtEnd) {
                        controls.goodAutoMixUpcoming = false
                        controls.autoMixStatus = if (outgoing != null) "AutoMix: transition in progress" else "AutoMix: no next transition"
                        continue
                    }
                    if (vanilla || controls.paused) continue
                    val autoMix = controls.autoMixAnalysis
                    val duration = controls.duration
                    val position = controls.position
                    val remaining = duration - position
                    val crossfadeMs = state.crossfadeSeconds * 1_000L
                    // Plain crossfades need neither beat analysis nor a next-song preview
                    // until the preload window. A disabled crossfade advances on completion.
                    if (!autoMix && (crossfadeMs == 0L || remaining !in 1L..45_000L)) continue
                    val nextIndex = next(false)
                    if (nextIndex == null || keys[nextIndex] == null) {
                        mixCommitment.clear()
                        if (autoMix) controls.autoMixStatus = "AutoMix: no next song"
                        controls.goodAutoMixUpcoming = false
                        continue
                    }
                    if (duration > 0 && remaining > 0) prepare(nextIndex)
                    if (!autoMix) {
                        if (remaining <= crossfadeMs && controls.seekable && !controls.isStream) {
                            val target = next(true) ?: continue
                            if (!transition(target, null)) break
                        }
                        continue
                    }
                    val ready = prepared(nextIndex)
                    val outgoingFeatures = controls.mixAnalysis.snapshot()
                    val rate = controls.filterConfig.speed * controls.filterConfig.tempo
                    val incomingFeatures = ready?.let {
                        AutoMix.chooseSection(outgoingFeatures, it.sections, it.track.duration, rate)
                    }
                    val candidatePlan = AutoMix.plan(duration, ready?.track?.duration ?: 0L, outgoingFeatures,
                        incomingFeatures, controls.playbackRate, rate)
                    val context = ready?.takeIf { controls.seekable && !controls.isStream }?.let {
                        val (identifier, occurrence) = keys[nextIndex]!!
                        MixCommitKey(controls, identifier, occurrence, rate)
                    }
                    val committedPlan = mixCommitment.resolve(context, candidatePlan)
                    val committedSection = ready?.sections?.minByOrNull {
                        kotlin.math.abs((it.mixCueMs ?: it.audibleStartMs) - committedPlan.cueMs)
                    }
                    val earlierPlan = AutoMix.earlierExit(committedPlan, duration, position, outgoingFeatures,
                        committedSection, controls.playbackRate, rate)
                    val plan = mixCommitment.resolve(context, earlierPlan)
                    controls.goodAutoMixUpcoming = ready != null && plan.beatAligned &&
                        controls.seekable && !controls.isStream && remaining > 0
                    controls.autoMixStatus = when {
                        !controls.seekable || controls.isStream -> "AutoMix: unavailable for live/non-seekable audio"
                        ready == null && preparingKey == keys[nextIndex] && preparing?.isCompleted == true ->
                            "AutoMix: next-song preload failed; retrying on playback"
                        ready == null -> "AutoMix: analyzing next song"
                        plan.beatAligned -> plan.readyDescription
                        incomingFeatures == null -> "AutoMix: intro analysis unavailable; smooth fade"
                        outgoingFeatures.beatMs == null -> "AutoMix: current beat uncertain; listening further"
                        incomingFeatures.beatMs == null -> "AutoMix: next intro beat uncertain; smooth fade"
                        else -> "AutoMix: tempos too far apart; smooth fade"
                    }
                    if (plan.durationMs > 0 && controls.seekable && !controls.isStream && duration > 0 &&
                        position >= plan.startMs && remaining > 0) {
                        val target = next(true) ?: continue
                        if (!transition(target, plan.takeIf { target == nextIndex })) break
                    }
                }
            } finally {
                controls.goodAutoMixUpcoming = false
                controls.transitionPartner = null
                if (parkOnEnd && queueStates[block] === state) stopped[block] = activeDisc
                withContext(NonCancellable) {
                    preparing?.cancelAndJoin()
                    current?.cancelAndJoin()
                    outgoing?.cancelAndJoin()
                }
            }
        }
        state.job = queue
        if (queueStates.putIfAbsent(block, state) != null) {
            queue.cancel()
            return
        }
        queue.invokeOnCompletion { queueStates.remove(block, state) }
        queue.start()

    }

    private fun scheduleChest(chest: Container, player: Player? = null) {
        scope.launch {
            delay(100)
            suspendSyncAt(chest.location, voiceServer, plugin) {
                if (!chest.world.isChunkLoaded(chest.x shr 4, chest.z shr 4)) return@suspendSyncAt
                val live = chest.block.getState(false).playlistContainer() ?: return@suspendSyncAt
                val halves = (live.inventory.holder as? DoubleChest)?.let {
                    listOfNotNull(it.leftSide as? Chest, it.rightSide as? Chest)
                } ?: listOf(live)
                halves.firstOrNull { it.block.getRelative(BlockFace.DOWN).type == Material.JUKEBOX }?.let {
                    val block = it.block.getRelative(BlockFace.DOWN)
                    if (stopped[block] != block.asJukebox()?.record && !isQueued(block)) startChestQueue(block, live, player)
                }
            }
        }
    }

    private fun markInventoryChanged(inventory: org.bukkit.inventory.Inventory) {
        val holder = inventory.holder
        val containers = if (holder is DoubleChest) listOfNotNull(holder.leftSide as? Chest, holder.rightSide as? Chest)
            else listOfNotNull((holder as? org.bukkit.block.BlockState)?.playlistContainer())
        for (container in containers) {
            val block = container.block.getRelative(BlockFace.DOWN)
            val state = queueStates[block]
            if (state != null) state.inventoryChanged.set(true)
            else if (native == null && block.type == Material.JUKEBOX) scheduleChest(container)
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onQueueClick(event: org.bukkit.event.inventory.InventoryClickEvent) {
        markInventoryChanged(event.view.topInventory)
    }
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onQueueDrag(event: org.bukkit.event.inventory.InventoryDragEvent) {
        markInventoryChanged(event.view.topInventory)
    }
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onQueuePickup(event: org.bukkit.event.inventory.InventoryPickupItemEvent) {
        markInventoryChanged(event.inventory)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onChestTransfer(event: InventoryMoveItemEvent) {
        markInventoryChanged(event.source)
        markInventoryChanged(event.destination)
        val box = event.destination.holder as? Jukebox ?: return
        stopped.remove(box.block)
        if (native == null) container(box.block)?.let { scheduleChest(it) }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onChestPlace(event: BlockPlaceEvent) {
        val placed = event.blockPlaced
        val block = if (placed.type == Material.JUKEBOX) placed else placed.getRelative(BlockFace.DOWN)
        if (block.type != Material.JUKEBOX) return
        val chest = container(block) ?: return
        if (!isQueued(block) && jukeboxes.isPlaying(block)) {
            val controls = jukeboxes.controlsByBlock[block]
            jukeboxes.stopPlayback(block)
            startChestQueue(block, chest, event.player, initialPositionMs = controls?.position ?: 0L, initiallyPaused = controls?.paused ?: false)
        }
        if (native == null) scheduleChest(chest, event.player)
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onCustomInsert(event: PlayerInteractEvent) {
        if (event.action != Action.RIGHT_CLICK_BLOCK || event.player.isSneaking) return
        val block = event.clickedBlock?.takeIf { it.type == Material.JUKEBOX } ?: return
        if (event.item?.hasIdentifier() == true && !event.player.allowed("play") &&
            block.asJukebox()?.record?.type == Material.AIR) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onPlaylistUse(event: PlayerInteractEvent) {
        if (event.action != Action.RIGHT_CLICK_BLOCK || event.hand != EquipmentSlot.HAND ||
            event.useInteractedBlock() == Event.Result.DENY || event.player.isSneaking) return
        val block = event.clickedBlock?.takeIf { it.type == Material.JUKEBOX } ?: return
        val chest = container(block) ?: return
        if (event.player.gameMode == org.bukkit.GameMode.SPECTATOR) return
        if (block.asJukebox()?.record?.type != Material.AIR) stopQueue(block, park = false)
        if (native == null) scheduleChest(chest, event.player)
    }

    fun eject(block: Block) {
        stopQueue(block, park = false)
        jukeboxes.stopPlayback(block)
        if (block.asJukebox()?.eject() == true && native == null) container(block)?.let { scheduleChest(it) }
    }

    internal fun stopForRemoval(block: Block) {
        if (queueStates.isEmpty() && stopped.isEmpty() && pendingLoopQueues.isEmpty()) return
        if (block.type == Material.JUKEBOX) stopQueue(block, park = false)
        stopQueue(block.getRelative(BlockFace.DOWN), park = false)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onBreak(event: BlockBreakEvent) = stopForRemoval(event.block)

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onExplode(event: EntityExplodeEvent) {
        if (event.entityType.name in setOf("WIND_CHARGE", "BREEZE_WIND_CHARGE")) return
        event.blockList().forEach(::stopForRemoval)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onBlockExplode(event: BlockExplodeEvent) = event.blockList().forEach(::stopForRemoval)

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onUnload(event: ChunkUnloadEvent) {
        queueStates.keys.filter { it.inChunk(event.chunk) }.forEach { block ->
            val controls = jukeboxes.controlsByBlock[block]
            block.asJukebox()?.record?.let { disc ->
                pendingLoopQueues[block] = QueueResume(disc.clone(), controls?.position ?: 0L, controls?.paused ?: false)
            }
            queueStates.remove(block)?.job?.cancel()
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onLoad(event: ChunkLoadEvent) {
        event.chunk.getTileEntities({ it.isJukebox() }, false).forEach { state ->
            val box = state as? Jukebox ?: return@forEach
            val block = box.block
            val resume = pendingLoopQueues.remove(block)
            val chest = container(block) ?: return@forEach
            if (stopped[block] == box.record) return@forEach
            if (resume != null && resume.disc == box.record) {
                startChestQueue(block, chest, initialPositionMs = resume.positionMs, initiallyPaused = resume.paused)
            } else if (native == null) scheduleChest(chest)
        }
    }

    @EventHandler
    fun onQuit(event: PlayerQuitEvent) { pending.remove(event.player.uniqueId) }
}
