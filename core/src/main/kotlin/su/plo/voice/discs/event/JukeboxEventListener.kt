package su.plo.voice.discs.event

import ca.saboor.discs.PlaybackControls
import ca.saboor.discs.audio.PlaybackFailure
import ca.saboor.discs.bridge.VoiceBridgeCompat
import ca.saboor.discs.event.JukeboxBassLamps
import ca.saboor.discs.screen.ScreenManager
import ca.saboor.discs.svc.SvcDiscsPlugin
import ca.saboor.discs.utils.extend.cleanArtistName
import ca.saboor.discs.utils.extend.cleanTrackName
import ca.saboor.discs.utils.extend.containsArtist
import ca.saboor.discs.utils.extend.suspendSyncAt
import ca.saboor.discs.utils.extend.suspendSyncFor
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*
import kotlinx.coroutines.future.await
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.TextComponent
import net.kyori.adventure.text.format.NamedTextColor
import org.bukkit.Bukkit
import org.bukkit.GameEvent
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.block.Block
import org.bukkit.block.BlockFace
import org.bukkit.block.Jukebox
import org.bukkit.entity.Player
import org.bukkit.entity.minecart.HopperMinecart
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.block.Action
import org.bukkit.event.block.BlockBreakEvent
import org.bukkit.event.block.BlockExplodeEvent
import org.bukkit.event.entity.EntityExplodeEvent
import org.bukkit.event.inventory.InventoryMoveItemEvent
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.event.world.ChunkLoadEvent
import org.bukkit.event.world.ChunkUnloadEvent
import org.bukkit.event.world.GenericGameEvent
import org.bukkit.inventory.meta.ItemMeta
import org.bukkit.plugin.java.JavaPlugin
import org.koin.core.component.inject
import su.plo.slib.api.chat.component.McTextComponent
import su.plo.slib.api.chat.style.McTextStyle
import su.plo.slib.api.server.position.ServerPos3d
import su.plo.voice.api.logging.DebugLogger
import su.plo.voice.api.server.PlasmoVoiceServer
import su.plo.voice.api.server.audio.line.ServerSourceLine
import su.plo.voice.api.server.player.VoicePlayer
import su.plo.voice.discs.AddonConfig
import su.plo.voice.discs.PlasmoAudioPlayerManager
import su.plo.voice.discs.api.PlayTrackFromDiscEvent
import su.plo.voice.discs.block.JukeboxHelper
import su.plo.voice.discs.item.DiscHelper
import su.plo.voice.discs.utils.DiscChunkUnloadCause
import su.plo.voice.discs.utils.DiscEjectCause
import su.plo.voice.discs.utils.DiscPlaylistStopCause
import su.plo.voice.discs.utils.DiscPullCause
import su.plo.voice.discs.utils.DiscReplaceCause
import su.plo.voice.discs.utils.PluginKoinComponent
import su.plo.voice.discs.utils.extend.*

class JukeboxEventListener : Listener, PluginKoinComponent {

    private val config: AddonConfig by getter()
    private val plugin: JavaPlugin by inject()
    private val voiceServer: PlasmoVoiceServer? by getterOrNull()
    private val scope: CoroutineScope by inject()
    private val audioPlayerManager: PlasmoAudioPlayerManager by getter()
    private val screenManager: ScreenManager? by getterOrNull<ScreenManager>()
    private val debugLogger: DebugLogger by getter()
    private val sourceLine: ServerSourceLine? by getterOrNull()
    private val svcPlugin: SvcDiscsPlugin? by getterOrNull()
    private val discHelper: DiscHelper by inject()
    private val jukeboxHelper: JukeboxHelper by inject()

    var shouldLoop: (Block) -> Boolean = { false }

    private val savedVolumes = ConcurrentHashMap<Block, Int>()
    fun volumeSetting(block: Block) = controlsByBlock[block]?.volume ?: savedVolumes[block] ?: 100
    fun restoreVolume(block: Block, volume: Int) { savedVolumes[block] = volume.coerceIn(0, 100) }
    // 0: mono/default, 1/2: note block + jukebox, 3: two note blocks.
    private val stereoModes = ConcurrentHashMap<Block, Int>()
    fun stereoMode(block: Block) = stereoModes[block] ?: 0
    fun restoreStereo(block: Block, mode: Int) { stereoModes[block] = if (mode == 3) 3 else 0 }
    fun cycleStereo(block: Block) { restoreStereo(block, if (stereoMode(block) == 3) 0 else 3) }
    private val noteLinks = ConcurrentHashMap<Block, JukeboxBassLamps.Position>()
    fun noteLink(block: Block) = noteLinks[block]
    fun linkNote(block: Block, position: JukeboxBassLamps.Position?) {
        if (position == null) noteLinks.remove(block) else noteLinks[block] = position
    }
    private val leftNoteLinks = ConcurrentHashMap<Block, JukeboxBassLamps.Position>()
    private val rightNoteLinks = ConcurrentHashMap<Block, JukeboxBassLamps.Position>()
    fun channelNoteLink(block: Block, left: Boolean) = (if (left) leftNoteLinks else rightNoteLinks)[block]
    fun linkChannelNote(block: Block, left: Boolean, position: JukeboxBassLamps.Position?) {
        val links = if (left) leftNoteLinks else rightNoteLinks
        if (position == null) links.remove(block) else links[block] = position
    }
    val savedFilters = ConcurrentHashMap<Block, ca.saboor.discs.audio.AudioFilterConfig>()
    fun filterConfig(block: Block): ca.saboor.discs.audio.AudioFilterConfig = controlsByBlock[block]?.filterConfig ?: savedFilters[block] ?: ca.saboor.discs.audio.AudioFilterConfig()
    fun setFilterConfig(block: Block, config: ca.saboor.discs.audio.AudioFilterConfig) {
        savedFilters[block] = config
        controlsByBlock[block]?.applyFilterConfig(config)
    }
    fun clearVolume(block: Block) { pendingLoopResumes.remove(block); savedVolumes.remove(block); savedFilters.remove(block); stereoModes.remove(block); noteLinks.remove(block); leftNoteLinks.remove(block); rightNoteLinks.remove(block) }
    val controlsByBlock: MutableMap<Block, PlaybackControls> = ConcurrentHashMap()

    data class PendingLoopResume(
        val identifier: String,
        val itemMeta: ItemMeta?,
        val positionMs: Long,
        val paused: Boolean = false
    )
    val pendingLoopResumes = ConcurrentHashMap<Block, PendingLoopResume>()

    fun cancelPendingLoopResume(block: Block) {
        pendingLoopResumes.remove(block)
    }

    fun stopPlayback(block: Block) {
        pendingLoopResumes.remove(block)
        jobByBlock.remove(block)?.cancel(DiscEjectCause())
    }

    private val autoplaySkips = ConcurrentHashMap.newKeySet<PlaybackControls>()

    /** End this song normally so the autoplay continuation selects the next recommendation. */
    fun skipAutoplayTrack(block: Block): Boolean {
        if (!isAutoplayEnabled(block)) return false
        val controls = controlsByBlock[block] ?: return false
        autoplaySkips.add(controls)
        return true
    }

    private val jobByBlock: MutableMap<Block, Job> = ConcurrentHashMap()

    @EventHandler
    fun onChunkLoad(event: ChunkLoadEvent): Unit {
        event.chunk.getTileEntities({ it.isJukebox() }, true)
            .forEach {
                val jukebox = it as? Jukebox ?: return@forEach
                if (jukeboxHelper.isPlaylistMode(jukebox.block) || !it.record.isCustomDisc(discHelper)) {
                    pendingLoopResumes.remove(jukebox.block)
                    return@forEach
                }

                jukebox.stopPlaying()

                val block = jukebox.block
                val pending = pendingLoopResumes.remove(block)
                if (pending != null) {
                    val record = jukebox.record
                    val identifier = record.customDiscIdentifier(discHelper)
                    if (identifier != null && identifier == pending.identifier && !isPlaying(block)) {
                        scope.launch {
                            delay(100)
                            suspendSyncAt(block.location, voiceServer, plugin) {
                                val currentJukebox = block.asJukebox() ?: return@suspendSyncAt
                                val currentRecord = currentJukebox.record
                                if (!isPlaying(block) &&
                                    currentRecord.customDiscIdentifier(discHelper) == pending.identifier) {
                                    val controls = PlaybackControls(
                                        initialPositionMs = pending.positionMs,
                                        initialVolume = savedVolumes[block] ?: 100,
                                        initialFilterConfig = filterConfig(block)
                                    )
                                    savedVolumes[block]?.let { controls.changeVolume(it - controls.volume) }
                                    if (pending.paused) controls.togglePause()
                                    playChestTrack(
                                        identifier = pending.identifier,
                                        block = block,
                                        itemMeta = pending.itemMeta ?: currentRecord.itemMeta,
                                        player = null,
                                        chestQueue = false,
                                        controls = controls
                                    )
                                }
                            }
                        }
                    }
                }
            }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onChunkUnload(event: ChunkUnloadEvent) {
        val chunk = event.chunk

        jobByBlock.keys
            .filter { it.inChunk(chunk) }
            .forEach { block ->
                val controls = controlsByBlock[block]
                val record = block.asJukebox()?.record
                val identifier = record?.takeIf { it.isCustomDisc(discHelper) }?.customDiscIdentifier(discHelper)
                if (identifier != null && !jukeboxHelper.isPlaylistMode(block)) {
                    pendingLoopResumes[block] = PendingLoopResume(
                        identifier = identifier,
                        itemMeta = record.itemMeta,
                        positionMs = controls?.position ?: 0L,
                        paused = controls?.paused ?: false
                    )
                }
                jobByBlock.remove(block)?.cancel(DiscChunkUnloadCause())
            }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onDiscInsert(event: PlayerInteractEvent) {

        if (event.action != Action.RIGHT_CLICK_BLOCK) return

        if (event.player.gameMode == GameMode.ADVENTURE && Bukkit.getServer().getMinecraftVersionInt() < 12100) return

        val block = event.clickedBlock ?: return

        val jukebox = block.asJukebox() ?: return

        if (jukebox.record.type != Material.AIR || jukeboxHelper.isPlaylistMode(block)) return

        val item = event.item?.takeIf { it.isCustomDisc(discHelper) } ?: return

        val player = event.player
            .takeIf {
                Bukkit.getServer().getMinecraftVersionInt() < 12100 || !it.isSneaking
            } ?: return

        if (!player.hasPermission("pv.addon.discs.play") && !player.hasPermission("vc.addon.discs.play")) return

        val identifier = item.customDiscIdentifier(discHelper) ?: return

        val isPvPlayer = (svcPlugin?.hasClient(player.uniqueId) != true && VoiceBridgeCompat.isPlayerListeningOnPv(player.uniqueId, voiceServer))
        val voicePlayer = if (isPvPlayer) voiceServer?.let { player.asVoicePlayer(it) } else null

        if (voicePlayer != null) {
            voicePlayer.instance.sendActionBar(
                McTextComponent.translatable("pv.addon.discs.actionbar.loading")
                    .withStyle(McTextStyle.YELLOW)
            )
        } else {
            player.sendActionBar(Component.text("Loading...", NamedTextColor.YELLOW))
        }

        pendingLoopResumes.remove(block)
        jobByBlock[block]?.cancel(DiscReplaceCause())
        val playbackJob = playTrack(identifier, block, item.itemMeta, voicePlayer, player)
        jobByBlock[block] = playbackJob
        playbackJob.invokeOnCompletion { failure ->
            if (failure != null && failure !is CancellationException) {
                plugin.slF4JLogger.error("Failed to play disc at ${block.location}", failure)
                scope.launch {
                    suspendSyncFor(player, voiceServer, plugin) {
                        player.sendActionBar(Component.text("Disc playback failed. Check the server console.", NamedTextColor.RED))
                    }
                }
            }
            jobByBlock.remove(block, playbackJob)
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onDiskEject(event: PlayerInteractEvent) {
        if (event.action != Action.RIGHT_CLICK_BLOCK) return

        if (
            (event.player.inventory.itemInMainHand.type != Material.AIR ||
                    event.player.inventory.itemInOffHand.type != Material.AIR) &&
            event.player.isSneaking
        ) return

        val block = event.clickedBlock ?: return

        block.asJukebox()?.takeIf { it.isPlaying } ?: return

        pendingLoopResumes.remove(block)
        jobByBlock.remove(block)?.cancel(DiscEjectCause())
    }

    @EventHandler
    fun onJukeboxBreak(event: BlockBreakEvent) {
        event.block
            .takeIf { it.isJukebox() }
            ?.also { block ->
                pendingLoopResumes.remove(block)
                if (!jukeboxHelper.isPlaylistMode(block)) block.asJukebox()?.stopPlaying()
                val sm = screenManager ?: return@also
                sm.getScreenForJukebox(block)?.let { screen ->
                    sm.unlinkJukebox(screen.name)
                }
            }
            ?.let { jobByBlock.remove(it) }
            ?.cancel(DiscEjectCause())
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onJukeboxExplode(event: EntityExplodeEvent) {
        // Wind explosions trigger blocks without destroying them.
        if (event.entityType.name in setOf("WIND_CHARGE", "BREEZE_WIND_CHARGE")) return
        val sm = screenManager
        event.blockList()
            .filter { it.isJukebox() }
            .forEach { block ->
                pendingLoopResumes.remove(block)
                sm?.getScreenForJukebox(block)?.let { screen ->
                    sm.unlinkJukebox(screen.name)
                }
                jobByBlock.remove(block)?.cancel(DiscEjectCause())
            }
    }

    @EventHandler
    fun onBlockExplode(event: BlockExplodeEvent) {
        val sm = screenManager
        event.blockList()
            .filter { it.isJukebox() }
            .forEach { block ->
                pendingLoopResumes.remove(block)
                sm?.getScreenForJukebox(block)?.let { screen ->
                    sm.unlinkJukebox(screen.name)
                }
                jobByBlock.remove(block)?.cancel(DiscEjectCause())
            }
    }

    // GenericGameEvent is unavailable on older servers. Only register this listener on 26.4+.
    inner class PlaylistEventListener : Listener {
        @EventHandler(priority = EventPriority.MONITOR)
        fun onPlaylistGameEvent(event: GenericGameEvent) {
            if (event.isAsynchronous) return
            val gameEvent = event.event
            if (gameEvent != GameEvent.JUKEBOX_PLAY && gameEvent != GameEvent.JUKEBOX_STOP_PLAY) return

            val block = event.location.block
            if (!jukeboxHelper.isPlaylistMode(block)) return

            if (gameEvent == GameEvent.JUKEBOX_PLAY) {
                onPlaylistSongPlaying(block)
            } else {
                jobByBlock.remove(block)?.cancel(DiscPlaylistStopCause())
            }
        }

        private fun onPlaylistSongPlaying(block: Block) {
            if (jobByBlock.containsKey(block)) return

            val record = (block.getState(false) as? Jukebox)?.record ?: return
            val identifier = record.customDiscIdentifier(discHelper) ?: return

            val distance = trackDistance(block).toDouble()
            if (block.world.getNearbyPlayers(block.location, distance).isEmpty()) return

            playChestTrack(identifier, block, record.itemMeta)
        }
    }

    fun isPlaying(block: Block): Boolean =
        jobByBlock.containsKey(block)

    /** Reserve the slot until cleanup finishes so stop/eject/replacement can cancel the restart. */
    fun restartStoredDisc(block: Block, player: Player): Boolean {
        val previous = jobByBlock[block] ?: return false
        val controls = controlsByBlock[block] ?: return false
        val record = block.asJukebox()?.record?.clone() ?: return false
        val identifier = record.customDiscIdentifier(discHelper) ?: return false
        val resumed = controls.copyForRestart()
        lateinit var restarting: Job
        restarting = scope.launch(start = CoroutineStart.LAZY) {
            previous.cancelAndJoin()
            suspendSyncAt(block.location, voiceServer, plugin) {
                if (!isActive || jobByBlock[block] !== restarting ||
                    !block.world.isChunkLoaded(block.x shr 4, block.z shr 4) ||
                    block.asJukebox()?.record != record) return@suspendSyncAt
                playChestTrack(identifier, block, record.itemMeta, player, chestQueue = false,
                    controls = resumed, overlap = true)
            }
        }
        previous.cancel(DiscEjectCause())
        jobByBlock[block] = restarting
        restarting.invokeOnCompletion { jobByBlock.remove(block, restarting) }
        restarting.start()
        return true
    }

    fun playStoredDisc(block: Block, player: Player) {
        val record = block.asJukebox()?.record ?: return
        val identifier = record.customDiscIdentifier(discHelper) ?: return
        if (!isPlaying(block)) playChestTrack(identifier, block, record.itemMeta, player, chestQueue = false)
    }

    fun playChestTrack(identifier: String, block: Block, itemMeta: ItemMeta?, player: Player? = null, chestQueue: Boolean = true,
                       controls: PlaybackControls = PlaybackControls(), overlap: Boolean = false, preparedTrack: su.plo.voice.lavaplayer.libs.com.sedmelluq.discord.lavaplayer.track.AudioTrack? = null): Job {
        check(overlap || !isPlaying(block)) { "Jukebox is already playing" }
        val voicePlayer = player?.let { p -> voiceServer?.let { p.asVoicePlayer(it) } }
        val job = playTrack(identifier, block, itemMeta, voicePlayer, player, chestQueue = chestQueue, controls = controls, preparedTrack = preparedTrack)
        jobByBlock[block] = job
        job.invokeOnCompletion { jobByBlock.remove(block, job) }
        return job
    }

    /** Restore the still-audible song when an incoming decoder fails before producing audio. */
    fun restorePlayback(block: Block, job: Job, controls: PlaybackControls) {
        if (job.isActive) { jobByBlock[block] = job; controlsByBlock[block] = controls }
    }

    private fun playTrack(
        identifier: String,
        block: Block,
        itemMeta: ItemMeta?,
        voicePlayer: VoicePlayer? = null,
        player: Player? = null,
        chestQueue: Boolean = false,
        controls: PlaybackControls = PlaybackControls(),
        preparedTrack: su.plo.voice.lavaplayer.libs.com.sedmelluq.discord.lavaplayer.track.AudioTrack? = null,
        seedIdentifier: String = identifier,
        seedMeta: ItemMeta? = itemMeta,
        autoplayHistory: Set<String> = emptySet(),
    ): Job {
        savedVolumes[block]?.let { controls.changeVolume(it - controls.volume) }
        controls.onVolumeChanged = { savedVolumes[block] = it }
        val initialFilters = savedFilters[block]
        if (initialFilters != null) controls.applyFilterConfig(initialFilters)
        var completedTrack: su.plo.voice.lavaplayer.libs.com.sedmelluq.discord.lavaplayer.track.AudioTrack? = null
        var recommendation: Deferred<su.plo.voice.lavaplayer.libs.com.sedmelluq.discord.lavaplayer.track.AudioTrack?>? = null
        val playback = scope.launch(start = CoroutineStart.LAZY) {

            suspend fun failed(message: String) {
                audioPlayerManager.reportPlaybackFailure(identifier, message, context = "Jukebox ${block.world.name} (${block.x}, ${block.y}, ${block.z})")
                controls.fail(message)
                controls.title = "Failed: $message"
                suspendSyncAt(block.location, voiceServer, plugin) {
                    val jellyfin = identifier.startsWith("jellyfin:")
                    val error = Component.text(if (jellyfin) "Could not play Jellyfin media. Check the connection; the disc was kept."
                        else "Could not play song: $message. Disc kept; retry playback after resolving the error.", NamedTextColor.RED)
                    player?.sendMessage(error)
                    player?.sendActionBar(error)
                }
            }
            val track = try {
                preparedTrack ?: withTimeout(30_000L) { audioPlayerManager.getTrack(identifier).await() }
            } catch (e: Exception) {
                if (e is CancellationException && e !is TimeoutCancellationException) throw e
                currentCoroutineContext().ensureActive()
                val errorMsg = if (e is TimeoutCancellationException) "Audio lookup timed out after 30 seconds" else PlaybackFailure.message(e, "Unexpected error")
                plugin.slF4JLogger.error("Failed to load disc track", e)
                failed(errorMsg)
                return@launch
            }

            suspend fun prefetchAutoplay() {
                if (chestQueue || recommendation != null) return
                val enabled = suspendSyncAt(block.location, voiceServer, plugin) { isAutoplayEnabled(block) }
                if (enabled) {
                    val history = (autoplayHistory + track.info.identifier).toList().takeLast(50).toSet()
                    recommendation = scope.async(Dispatchers.IO) {
                        loadAutoplayRecommendation(track, history, block)
                    }
                }
            }
            prefetchAutoplay()

            if (voicePlayer != null) {
                if (!suspendSyncAt(block.location, voiceServer, plugin) {
                    PlayTrackFromDiscEvent(voicePlayer, track, block).callEvent()
                }) return@launch
            }

            val trackName = (itemMeta
                ?.lore()
                ?.getOrNull(0)
                ?.let { it as? TextComponent }
                ?.content()
                ?: track.info.title).cleanTrackName()

            val cleanAuthor = track.info.author.cleanArtistName()

            val titleHasArtist = cleanAuthor.isNotBlank() &&
                (trackName.containsArtist(cleanAuthor) || track.info.title.containsArtist(cleanAuthor))

            val displayTitle = if (cleanAuthor.isNotBlank() && !titleHasArtist) {
                "$cleanAuthor - $trackName"
            } else {
                trackName
            }

            controls.title = displayTitle

            val mode = stereoMode(block)
            val (distance, initialPosition, speakers) = suspendSyncAt(block.location, voiceServer, plugin) {
                fun resolve(position: JukeboxBassLamps.Position?) = position?.loadedBlock()?.takeIf {
                    it.type == Material.NOTE_BLOCK && it.world == block.world &&
                        it.location.distanceSquared(block.location) <= 1024
                }
                val pair = if (mode == 3) {
                    resolve(channelNoteLink(block, true)) to resolve(channelNoteLink(block, false))
                } else {
                    block to null
                }
                Triple(trackDistance(block), sourcePosition(block), pair)
            }
            if (mode == 3 && (speakers.first == null || speakers.second == null || speakers.first == speakers.second)) {
                val message = "Link two distinct, available note blocks for left and right stereo playback"
                controls.fail(message)
                suspendSyncAt(block.location, voiceServer, plugin) {
                    player?.sendMessage(Component.text(message, NamedTextColor.RED))
                }
                return@launch
            }
            val primarySpeaker = speakers.first ?: block
            val noteBlock = speakers.second
            fun position(speaker: Block) = if (speaker == block) initialPosition
                else Location(speaker.world, speaker.x + 0.5, speaker.y + 1.5, speaker.z + 0.5)
            fun pvAt(speaker: Block) = if (sourceLine != null && voiceServer != null) {
                val world = voiceServer?.minecraftServer?.getWorld(speaker.world)
                val pos = position(speaker).let { ServerPos3d(world, it.x, it.y, it.z) }
                if (config.distance.visualizeDistance) voicePlayer?.visualizeDistance(pos.toPosition(), distance.toInt(), 0xf1c40f)
                sourceLine?.createStaticSource(pos, if (noteBlock != null) false else !config.monoSources)?.apply { setName(trackName) }
            } else null
            fun svcAt(speaker: Block) = svcPlugin?.createLocationalChannel(
                position(speaker), distance.toFloat()
            )?.apply { setFilter { sp -> svcPlugin?.hasClient(sp.uuid) == true } }
            var sourceY = initialPosition.y
            val pvSource = pvAt(primarySpeaker)
            val svcChannel = svcAt(primarySpeaker)
            val notePvSource = noteBlock?.let { pvAt(it) }
            val noteSvcChannel = noteBlock?.let { svcAt(it) }

            val actionbarMessage = McTextComponent.translatable(
                "pv.addon.discs.actionbar.playing", displayTitle
            )

            debugLogger.log("Starting track job \"$displayTitle\" with distance $distance at ${block.location}")

            suspendSyncAt(block.location, voiceServer, plugin) { block.world.getNearbyPlayers(block.location, distance.toDouble()) }
                .forEach { nearby ->
                    if ((svcPlugin?.hasClient(nearby.uniqueId) != true && VoiceBridgeCompat.isPlayerListeningOnPv(nearby.uniqueId, voiceServer))) {
                        val vp = voiceServer?.let { nearby.asVoicePlayer(it) }
                        vp?.sendAnimatedActionBar(actionbarMessage)
                    } else {
                        nearby.sendActionBar(Component.text("Now playing: $displayTitle", NamedTextColor.GOLD))
                    }
                }

            val job = if (noteBlock == null) audioPlayerManager.startTrackJob(
                track = track, pvSource = pvSource, distance = distance,
                svcChannel = svcChannel, controls = controls
            ) else {
                audioPlayerManager.startStereoTrackJob(
                    track = track,
                    leftPvSource = pvSource,
                    rightPvSource = notePvSource,
                    distance = distance,
                    leftSvcChannel = svcChannel,
                    rightSvcChannel = noteSvcChannel,
                    controls = controls
                )
            }
            try {
                controls.onPauseChanged = { isPaused ->
                    screenManager?.onJukeboxPause(block, isPaused)
                }
                controls.onSeek = { targetMs ->
                    screenManager?.onJukeboxSeek(block, targetMs)
                }
                val videoIdentifier = track.info.uri?.takeIf { it.isNotBlank() } ?: track.info.identifier?.takeIf { it.isNotBlank() } ?: identifier
                val isYouTubeMusic = track.info.author.contains("- Topic", ignoreCase = true) ||
                    identifier.contains("music.youtube.com") || (track.info.uri ?: "").contains("music.youtube.com")
                screenManager?.onJukeboxPlay(block, if (identifier.startsWith("jellyfin:")) identifier else videoIdentifier,
                    artworkUrl = track.info.artworkUrl, isYouTubeMusic = isYouTubeMusic,
                    playbackPositionMs = { controls.transmittedPositionMs }, startPositionMs = controls.initialPositionMs)
                var lastExistenceCheck = System.currentTimeMillis()
                var lastRecordReset = System.currentTimeMillis()
                var lastAudioCheck = System.currentTimeMillis()
                var loadingMillis = 0L

                while (job.isActive && !(!chestQueue && autoplaySkips.contains(controls))) {
                    val currentTime = System.currentTimeMillis()
                    if (!controls.paused && controls.position == 0L) loadingMillis += currentTime - lastAudioCheck
                    else loadingMillis = 0L
                    lastAudioCheck = currentTime
                    if (loadingMillis >= 30_000L) {
                        controls.fail("Audio stream did not start within 30 seconds")
                    }
                    if (controls.failure != null) break
                    val timeSinceExistenceCheck = currentTime - lastExistenceCheck
                    val timeSinceRecordReset = currentTime - lastRecordReset

                    // Check if jukebox still exists every 3 seconds
                    if (timeSinceExistenceCheck >= 3_000L) {
                        val position = suspendSyncAt(block.location, voiceServer, plugin) {
                            when {
                                block.type != Material.JUKEBOX -> null
                                noteBlock == null -> sourcePosition(block)
                                primarySpeaker.type != Material.NOTE_BLOCK || noteBlock.type != Material.NOTE_BLOCK -> null
                                else -> initialPosition
                            }
                        }

                        if (position == null) {
                            debugLogger.log("Jukebox or speaker at ${block.location} no longer exists, stopping playback")
                            cancel(DiscEjectCause())
                            return@launch
                        }

                        if (position.y != sourceY) {
                            pvSource?.let { it.position = ServerPos3d(it.position.world, position.x, position.y, position.z) }
                            svcPlugin?.serverApi?.let { api ->
                                svcChannel?.updateLocation(api.createPosition(position.x, position.y, position.z))
                            }
                            sourceY = position.y
                        }

                        prefetchAutoplay()
                        lastExistenceCheck = System.currentTimeMillis()
                    }

                    // Reset record state every 30 seconds
                    if (!chestQueue && timeSinceRecordReset >= 30_000L) {
                        suspendSyncAt(block.location, voiceServer, plugin) {
                            val jukebox = block.asJukebox() ?: return@suspendSyncAt
                            if (jukeboxHelper.isPlaylistMode(block)) return@suspendSyncAt
                            jukebox.setRecord(jukebox.record)
                            try {
                                val startPlayingMethod = jukebox.javaClass.getMethod("startPlaying")
                                startPlayingMethod.invoke(jukebox)
                            } catch (_: ReflectiveOperationException) {
                            }
                            jukebox.update()
                        }
                        lastRecordReset = System.currentTimeMillis()
                    }

                    delay(100L)
                }
                controls.failure?.let { failed(it) }
                if (controls.failure == null) completedTrack = track
            } catch (e: CancellationException) {
                debugLogger.log("Track \"$trackName\" at ${block.location} cancelled: ${e.message}")
                throw e
            } finally {
                withContext(NonCancellable) {
                    debugLogger.log("Track \"$trackName\" at ${block.location} ended")

                    job.cancelAndJoin()
                    notePvSource?.remove()
                    pvSource?.remove()
                    if (controlsByBlock[block] === controls) screenManager?.onJukeboxStop(block)

                    if (!scope.isActive) return@withContext

                    suspendSyncAt(block.location, voiceServer, plugin) {
                        val jukebox = block.asJukebox() ?: return@suspendSyncAt
                        val currentJob = jobByBlock[block] ?: return@suspendSyncAt
                        if (currentJob != this@launch) return@suspendSyncAt
                        // Updating a playlist jukebox can duplicate its active record.
                        if (jukeboxHelper.isPlaylistMode(block)) {
                            jobByBlock.remove(block)
                            jukebox.stopPlaying()
                        } else {
                            jukebox.stopPlayingWithUpdate()
                        }
                    }

                    suspendSyncAt(block.location, voiceServer, plugin) {
                        val currentJob = jobByBlock[block] ?: return@suspendSyncAt
                        if (currentJob != this@launch) return@suspendSyncAt
                        jobByBlock.remove(block)
                    }
                }
            }
        }
        controlsByBlock[block] = controls
        playback.invokeOnCompletion { failure ->
            autoplaySkips.remove(controls)
            controlsByBlock.remove(block, controls)
            if (failure == null && controls.failure == null && completedTrack != null && !chestQueue && scope.isActive) {
                // Reserve the slot during recommendation lookup so Stop and eject cancel it too.
                lateinit var continuation: Job
                continuation = scope.launch(start = CoroutineStart.LAZY) {
                    delay(100)
                    fun intact(): Boolean {
                        if (!block.world.isChunkLoaded(block.x shr 4, block.z shr 4)) return false
                        val record = block.asJukebox()?.record ?: return false
                        return record.customDiscIdentifier(discHelper) == seedIdentifier && record.itemMeta == seedMeta
                    }
                    val autoplay = suspendSyncAt(block.location, voiceServer, plugin) {
                        intact() && isAutoplayEnabled(block)
                    }
                    if (autoplay) {
                        val previous = completedTrack ?: return@launch
                        val history = (autoplayHistory + previous.info.identifier).toList().takeLast(50).toSet()
                        val prefetched = recommendation
                        val next = (if (prefetched != null) prefetched.await()
                            else loadAutoplayRecommendation(previous, history, block)) ?: return@launch
                        suspendSyncAt(block.location, voiceServer, plugin) {
                            if (isActive && jobByBlock[block] === continuation && intact() && isAutoplayEnabled(block)) {
                                val nextJob = playTrack(next.info.uri ?: next.info.identifier, block, null,
                                    player = player, preparedTrack = next, seedIdentifier = seedIdentifier,
                                    seedMeta = seedMeta, autoplayHistory = history)
                                jobByBlock[block] = nextJob
                                nextJob.invokeOnCompletion { jobByBlock.remove(block, nextJob) }
                            }
                        }
                    } else suspendSyncAt(block.location, voiceServer, plugin) {
                        if (isActive && jobByBlock[block] === continuation && intact() && shouldLoop(block)) {
                            playChestTrack(seedIdentifier, block, seedMeta, player, chestQueue = false, overlap = true)
                        }
                    }
                }
                if (jobByBlock.putIfAbsent(block, continuation) == null) {
                    continuation.invokeOnCompletion {
                        recommendation?.cancel()
                        jobByBlock.remove(block, continuation)
                    }
                    continuation.start()
                } else { recommendation?.cancel(); continuation.cancel() }
            } else recommendation?.cancel()
        }
        playback.start()
        return playback
    }

    private suspend fun loadAutoplayRecommendation(
        previous: su.plo.voice.lavaplayer.libs.com.sedmelluq.discord.lavaplayer.track.AudioTrack,
        history: Set<String>, block: Block
    ): su.plo.voice.lavaplayer.libs.com.sedmelluq.discord.lavaplayer.track.AudioTrack? {
        return try {
            withTimeout(30_000L) {
                val videoId = previous.info.identifier
                val mix = if (videoId.matches(Regex("[A-Za-z0-9_-]{11}"))) {
                    try {
                        audioPlayerManager.getPlaylist("https://www.youtube.com/watch?v=$videoId&list=RD$videoId").await().tracks
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        emptyList()
                    }
                } else emptyList()
                val isSoundCloud = ca.saboor.discs.screen.VideoSourceResolver.isSoundCloudUrl(previous.info.uri.orEmpty())
                val artistQuery = previous.info.author.cleanArtistName()
                val scMix = if (isSoundCloud && artistQuery.isNotBlank()) {
                    runCatching {
                        audioPlayerManager.getPlaylist("scsearch:$artistQuery").await().tracks
                    }.getOrDefault(emptyList())
                } else emptyList()
                scMix.firstOrNull { !it.info.isStream && it.info.identifier !in history }
                    ?: mix.firstOrNull { !it.info.isStream && it.info.identifier !in history }
                    ?: audioPlayerManager.getPlaylist("ytsearch:$artistQuery songs").await()
                        .tracks.firstOrNull { !it.info.isStream && it.info.identifier !in history }
            }
        } catch (e: Exception) {
            if (e is CancellationException && e !is TimeoutCancellationException) throw e
            plugin.slF4JLogger.warn("Autoplay lookup failed at ${block.location}", e)
            null
        }?.also { audioPlayerManager.prepareSongEdges(it) }
    }

    fun isAutoplayEnabled(block: Block): Boolean =
        block.getRelative(BlockFace.UP).type.name.let {
            it == "COPPER_GOLEM_STATUE" || it.endsWith("_COPPER_GOLEM_STATUE")
        }

    private fun sourcePosition(block: Block): Location {
        val topBlock = if (jukeboxHelper.isPlaylistMode(block)) block.getRelative(BlockFace.UP) else block
        return Location(block.world, block.x + 0.5, topBlock.boundingBox.maxY + 0.5, block.z + 0.5)
    }

    private fun trackDistance(block: Block): Short =
        if (config.distance.enableBeaconLikeDistance) {
            config.distance.beaconLikeDistanceList[getBeaconLevel(block)]
        } else {
            config.distance.jukeboxDistance
        }

    private fun getBeaconLevel(block: Block) =
        (1 until config.distance.beaconLikeDistanceList.size).takeWhile { level ->
            (-level..level).all { xOffset ->
                (-level..level).all { zOffset ->
                    Location(
                        block.world,
                        (block.x + xOffset).toDouble(),
                        (block.y - level).toDouble(),
                        (block.z + zOffset).toDouble()
                    ).block.isBeaconBaseBlock()
                }
            }
        }.count()

    inner class HopperEventListener : Listener {

        @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
        fun onMinecartHopperPull(event: InventoryMoveItemEvent) {
            if (event.source.type.name != "JUKEBOX") return
            if (event.destination.holder !is HopperMinecart) return

            val block = event.source.location?.block ?: return

            val item = event.item
            if (!item.isCustomDisc(discHelper)) return

            pendingLoopResumes.remove(block)
            jobByBlock.remove(block)?.cancel(DiscPullCause())
        }

        @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
        fun onHopperInsertToJukebox(event: InventoryMoveItemEvent) {
            if (event.destination.type.name != "JUKEBOX") return

            val block = event.destination.location?.block ?: return
            if (jukeboxHelper.isPlaylistMode(block)) return

            val item = event.item
            val identifier = item.customDiscIdentifier(discHelper) ?: return

            pendingLoopResumes.remove(block)
            jobByBlock.remove(block)?.cancel(DiscReplaceCause())
            val job = playTrack(identifier, block, item.itemMeta)
            jobByBlock[block] = job
            job.invokeOnCompletion { jobByBlock.remove(block, job) }
        }
    }
}


