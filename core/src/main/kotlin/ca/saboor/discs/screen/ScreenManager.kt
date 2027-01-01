package ca.saboor.discs.screen

import ca.saboor.discs.PlaybackControls
import ca.saboor.discs.jellyfin.JellyfinClient
import ca.saboor.discs.jellyfin.JellyfinException
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.reflect.TypeToken
import java.io.File
import java.util.*
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import ca.saboor.discs.utils.PlayerAudience
import ca.saboor.discs.utils.extend.suspendSyncFor
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.World
import org.bukkit.block.Block
import org.bukkit.entity.ItemFrame
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.meta.MapMeta
import org.bukkit.persistence.PersistentDataType
import org.bukkit.plugin.java.JavaPlugin
import org.koin.core.component.inject
import su.plo.voice.discs.AddonConfig
import su.plo.voice.discs.PlasmoAudioPlayerManager
import su.plo.voice.discs.utils.PluginKoinComponent
import su.plo.voice.discs.utils.extend.getValue
import su.plo.voice.discs.utils.extend.getter

class ScreenManager : PluginKoinComponent {

    private val plugin: JavaPlugin by inject()
    private val scope: CoroutineScope by inject()
    private val config: AddonConfig by getter()
    private val audioPlayerManager: PlasmoAudioPlayerManager by getter()

    private val jellyfinLibrary: ca.saboor.discs.jellyfin.JellyfinLibrary by inject()

    private val frameVisibilityKey by lazy { NamespacedKey(plugin, "screen_frame_visible") }
    private val screens = ConcurrentHashMap<String, Screen>()
    private val playbackLock = Any()
    @Volatile private var index = ScreenIndex(emptyList())
    private val pendingFrameRestores = ConcurrentHashMap<UUID, Int>()

    private data class SubtitleState(val session: JellyfinClient.Session, val mediaId: String,
        val tracks: List<JellyfinClient.SubtitleTrack>, val overlay: ScreenSubtitles, var download: Job? = null) {
        fun stop(immediate: Boolean = false) {
            download?.cancel()
            overlay.stop(immediate)
        }
    }
    private val subtitleStates = ConcurrentHashMap<String, SubtitleState>()
    private val playbacks = ScreenPlaybacks { subtitleStates.remove(it)?.stop() }
    private var shuttingDown = false
    private val selectionSessions = ConcurrentHashMap<UUID, ScreenSelectionSession>()

    private val gson: Gson = GsonBuilder().setPrettyPrinting().create()
    private val screensFile: File
        get() = File(plugin.dataFolder, "screens.json")

    init {
        loadScreens()
        scope.launch {
            if (config.screen.enabled && config.screen.autoInstallFfmpeg) {
                FFmpegResolver.resolve(plugin.dataFolder, config.screen.ffmpegPath, autoInstall = true)
            }
        }
    }

    fun shutdown() {
        synchronized(playbackLock) {
            shuttingDown = true
            subtitleStates.values.forEach { it.stop(immediate = true) }
            subtitleStates.clear()
            playbacks.shutdown()
        }
        selectionSessions.clear()
        saveScreens()
    }

    fun loadScreens() {
        try {
            val file = screensFile
            if (!file.exists()) return

            val json = file.readText()
            val type = object : TypeToken<Map<String, Screen>>() {}.type
            val loaded: Map<String, Screen> = gson.fromJson(json, type) ?: return

            screens.clear()
            for ((k, v) in loaded) {
                screens[k.lowercase(Locale.ROOT)] = v
            }
            rebuildIndex()
            for (id in index.frames.keys) {
                val frame = Bukkit.getEntity(id) as? ItemFrame ?: continue
                hideFrame(frame)
            }
        } catch (e: Exception) {
            plugin.slF4JLogger.error("Failed to load screens from $screensFile", e)
        }
    }

    fun saveScreens() {
        val snapshot = screens.mapValues { (_, screen) -> screen.copy() }
        ca.saboor.discs.utils.SettingsFileWriter.shared.submit(screensFile, { gson.toJson(snapshot) }) {
            plugin.slF4JLogger.error("Failed to save screens to $screensFile", it)
        }
    }

    fun startSelection(player: Player, screenName: String, preLinkedJukebox: Block? = null): Boolean {
        val lower = screenName.lowercase(Locale.ROOT)
        if (screens.containsKey(lower)) {
            player.sendMessage(Component.text("A screen named '$screenName' already exists.", NamedTextColor.RED))
            return false
        }

        val session = ScreenSelectionSession(player.uniqueId, screenName, preLinkedJukebox) { completedSession ->
            completeSelection(completedSession)
        }
        selectionSessions[player.uniqueId] = session

        if (preLinkedJukebox != null) {
            player.sendMessage(Component.text("Started screen setup for this Jukebox ('$screenName').", NamedTextColor.GREEN))
        } else {
            player.sendMessage(Component.text("Started screen creation for '$screenName'.", NamedTextColor.GREEN))
        }
        player.sendMessage(Component.text("Right-click the first corner item frame of the screen wall.", NamedTextColor.YELLOW))
        return true
    }

    fun getSelectionSession(playerUuid: UUID): ScreenSelectionSession? {
        val session = selectionSessions[playerUuid] ?: return null
        if (session.isExpired()) {
            selectionSessions.remove(playerUuid, session)
            return null
        }
        return session
    }

    fun cancelSelection(player: Player): Boolean {
        val removed = selectionSessions.remove(player.uniqueId)
        if (removed != null) {
            player.sendMessage(Component.text("Cancelled screen selection.", NamedTextColor.YELLOW))
            return true
        }
        return false
    }

    fun finishSelection(player: Player): Boolean {
        val session = getSelectionSession(player.uniqueId) ?: return false
        return session.finishWithoutJukebox()
    }

    private fun completeSelection(session: ScreenSelectionSession) {
        if (!selectionSessions.remove(session.playerUuid, session)) return
        val result = session.detectionResult ?: return
        val player = Bukkit.getPlayer(session.playerUuid) ?: return
        val source = session.linkedJukebox
        if (source != null && source.type != Material.JUKEBOX) {
            player.sendMessage(Component.text("The selected jukebox is gone.", NamedTextColor.RED))
            return
        }

        val frameIds = result.orderedFrames.map { row -> row.map { it.uniqueId } }
        val existing = index.frames[frameIds.first().first()]
        if (session.preLinkedJukebox != null && existing != null &&
            existing.frameUuids == frameIds.map { row -> row.map(UUID::toString) }) {
            if (linkJukebox(existing, session.preLinkedJukebox, replace = false))
                player.sendMessage(Component.text("Linked existing screen '${existing.name}'.", NamedTextColor.GREEN))
            else player.sendMessage(Component.text("The screen or jukebox is already linked.", NamedTextColor.RED))
            return
        }
        createScreen(session.screenName, result, frameIds, source, player)
    }

    // Another selection may have finished while the player was choosing a jukebox.
    @Synchronized
    private fun createScreen(
        screenName: String, result: ScreenGridDetector.DetectionResult, frameIds: List<List<UUID>>,
        source: Block?, player: Player
    ) {
        val lower = screenName.lowercase(Locale.ROOT)
        fun reject(reason: String) = player.sendMessage(Component.text(reason, NamedTextColor.RED))
        if (screens.containsKey(lower)) return reject("A screen named '$screenName' already exists.")
        if (source != null && getScreenForJukebox(source) != null) return reject("This jukebox already has a screen.")
        val world = result.orderedFrames.first().first().world
        val existingMaps = result.orderedFrames.flatten().map { frame ->
            if (!frame.isValid) return reject("An item frame is missing. Select the wall again.")
            val item = frame.item
            if (item.type.isAir) null
            else (item.itemMeta as? MapMeta)?.takeIf { it.hasMapId() }?.mapId
                ?: return reject("Remove non-map items from the selected frames first.")
        }
        index.selectionConflict(frameIds.flatten(), existingMaps)?.let { return reject(it) }

        val mapIds = ArrayList<List<Int>>(result.rows)
        for (r in 0 until result.rows) {
            val idRow = ArrayList<Int>(result.columns)

            for (c in 0 until result.columns) {
                val frame = result.orderedFrames[r][c]
                hideFrame(frame)

                val existingMapId = existingMaps[r * result.columns + c]
                val mapId = if (existingMapId != null) {
                    existingMapId
                } else {
                    val mapView = Bukkit.createMap(world)
                    try {
                        mapView.renderers.toList().forEach { mapView.removeRenderer(it) }
                    } catch (_: Exception) {}
                    val mapItem = ItemStack(Material.FILLED_MAP)
                    val meta = mapItem.itemMeta as? MapMeta
                    meta?.mapView = mapView
                    mapItem.itemMeta = meta
                    frame.setItem(mapItem, false)
                    mapView.id
                }
                idRow.add(mapId)

                try {
                    frame.isFixed = true
                } catch (_: Throwable) {}
            }
            mapIds.add(idRow)
        }

        val screen = Screen(
            name = screenName,
            worldName = world.name,
            facingName = result.facing.name,
            columns = result.columns,
            rows = result.rows,
            frameUuids = frameIds.map { row -> row.map(UUID::toString) },
            mapIds = mapIds,
            jukeboxWorld = source?.world?.name,
            jukeboxX = source?.x,
            jukeboxY = source?.y,
            jukeboxZ = source?.z,
            centerX = result.centerX,
            centerY = result.centerY,
            centerZ = result.centerZ
        )

        screens[lower] = screen
        rebuildIndex()
        saveScreens()

        player.sendMessage(
            Component.text(
                "Screen '$screenName' (${result.columns}x${result.rows}) created successfully" +
                        if (screen.hasLinkedJukebox()) " and linked to jukebox at (${screen.jukeboxX}, ${screen.jukeboxY}, ${screen.jukeboxZ})!" else "!",
                NamedTextColor.GREEN
            )
        )
    }

    fun deleteScreen(screenName: String): Boolean {
        val lower = screenName.lowercase(Locale.ROOT)
        val screen = screens[lower] ?: return false
        synchronized(screen) {
            if (screens[lower] !== screen) return false
            stopVideo(screen)
            clearItemFrames(screen)
            screens.remove(lower)
        }
        rebuildIndex()
        saveScreens()
        return true
    }

    fun getScreen(screenName: String): Screen? = screens[screenName.lowercase(Locale.ROOT)]

    fun getAllScreens(): Collection<Screen> = screens.values

    fun isVideoMapFor(viewerId: UUID, mapId: Int): Boolean =
        index.maps[mapId]?.let { playbacks[it]?.player?.isDisplayingMap(viewerId, mapId) } == true

    @Synchronized
    private fun rebuildIndex() {
        index = ScreenIndex(screens.values.toList())
    }

    fun getScreenForJukebox(block: Block): Screen? =
        index.linked(block.world.name, block.x, block.y, block.z)

    fun detachJukebox(block: Block): Boolean =
        getScreenForJukebox(block)?.let { detach(it, block) } ?: false

    fun unlinkJukebox(screenName: String): Boolean =
        getScreen(screenName)?.let { detach(it, null) } ?: false

    private fun detach(screen: Screen, expected: Block?): Boolean = synchronized(screen) {
        if (getScreen(screen.name) !== screen || (expected != null && !screen.isLinkedTo(expected))) return false
        if (!screen.hasLinkedJukebox()) return true
        stopVideo(screen)
        synchronized(this) {
            screen.unlinkJukebox()
            rebuildIndex()
        }
        saveScreens()
        true
    }

    fun getScreenForFrame(frameUuid: UUID): Screen? = index.frames[frameUuid]

    fun linkJukebox(screenName: String, block: Block) = linkJukebox(screenName, block, replace = true)

    fun linkJukebox(screenName: String, block: Block, replace: Boolean): Boolean =
        getScreen(screenName)?.let { linkJukebox(it, block, replace) } ?: false

    private fun linkJukebox(screen: Screen, block: Block, replace: Boolean): Boolean = synchronized(screen) {
        if (getScreen(screen.name) !== screen) return false
        if (screen.isLinkedTo(block)) return true
        val moving = screen.hasLinkedJukebox()
        if (moving && !replace) return false
        synchronized(this) {
            if (getScreenForJukebox(block) != null) return false
            screen.linkJukebox(block)
            rebuildIndex()
        }
        if (moving) stopVideo(screen)
        saveScreens()
        true
    }

    private fun hideFrame(frame: ItemFrame) {
        val data = frame.persistentDataContainer
        if (!data.has(frameVisibilityKey, PersistentDataType.BYTE))
            data.set(frameVisibilityKey, PersistentDataType.BYTE, if (frame.isVisible) 1.toByte() else 0.toByte())
        frame.isVisible = false
    }

    private fun restoreFrameVisibility(frame: ItemFrame) {
        val data = frame.persistentDataContainer
        val original = data.get(frameVisibilityKey, PersistentDataType.BYTE) ?: return
        frame.isVisible = original != 0.toByte()
        data.remove(frameVisibilityKey)
    }

    fun updateFrameVisibility(frame: ItemFrame) {
        val removedMap = pendingFrameRestores.remove(frame.uniqueId)
        if (getScreenForFrame(frame.uniqueId) != null) hideFrame(frame)
        else if (removedMap != null) clearFrame(frame, removedMap)
        else restoreFrameVisibility(frame)
    }

    private fun clearFrame(frame: ItemFrame, mapId: Int) {
        // Only clear our map. A different item may have been inserted while the screen was unloaded.
        val meta = frame.item.itemMeta as? MapMeta
        if (meta != null && meta.hasMapId() && meta.mapId == mapId) {
            frame.setItem(ItemStack(Material.AIR), false)
        }
        restoreFrameVisibility(frame)
        runCatching { frame.isFixed = false }
    }

    fun clearItemFrames(screen: Screen) {
        for (r in 0 until screen.rows) {
            for (c in 0 until screen.columns) {
                val uuidStr = screen.frameUuids.getOrNull(r)?.getOrNull(c) ?: continue
                val uuid = runCatching { UUID.fromString(uuidStr) }.getOrNull() ?: continue
                val mapId = screen.mapIds.getOrNull(r)?.getOrNull(c) ?: continue
                val frame = Bukkit.getEntity(uuid) as? ItemFrame
                if (frame == null) pendingFrameRestores[uuid] = mapId
                else clearFrame(frame, mapId)
            }
        }
    }

    internal fun prepareVideo(block: Block, gate: VideoPreroll, identifier: String) {
        val settings = config.screen
        if (!settings.enabled || !settings.companionAdaptiveSync) return
        val jellyfin = identifier.startsWith("jellyfin:")
        if (!settings.companionRgb && !jellyfin) return
        val screen = getScreenForJukebox(block) ?: return
        val range = settings.maxDistance.coerceIn(8, 128) + kotlin.math.hypot(screen.columns.toDouble(), screen.rows.toDouble()) / 2
        val viewers = PlayerAudience.nearby(screen.worldName, screen.centerX, screen.centerY, screen.centerZ, range)
        if (settings.companionRgb && viewers.any(CompanionScreens::buffered)) {
            gate.begin()
        } else if (jellyfin && viewers.any(PlayerAudience::canReceiveScreen)) {
            // Map viewers also need the first video frame aligned with voice playback.
            val grant = try { jellyfinLibrary.resolve(identifier).second } catch (_: JellyfinException) { return }
            if (grant.isVideo) gate.begin()
        }
    }

    internal fun onJukeboxPlay(
        block: Block, identifier: String, artworkUrl: String?, isYouTubeMusic: Boolean, controls: PlaybackControls, voiceIds: List<UUID> = emptyList()
    ) {
        val screen = getScreenForJukebox(block) ?: return
        // A restored queue can already be paused before its callbacks are attached.
        synchronized(playbackLock) {
            startVideo(screen, identifier, controls.initialPositionMs, artworkUrl, isYouTubeMusic,
                { controls.transmittedPositionMs }, controls, voiceIds)
            playbacks[screen.name.lowercase(Locale.ROOT)]?.paused = controls.paused
        }
    }

    fun onJukeboxPlay(
        block: Block,
        identifier: String,
        artworkUrl: String? = null,
        isYouTubeMusic: Boolean = false,
        playbackPositionMs: (() -> Long?)? = null,
        startPositionMs: Long? = null
    ) {
        val screen = getScreenForJukebox(block) ?: return
        val startPos = startPositionMs ?: playbackPositionMs?.invoke() ?: 0L
        playVideo(screen, identifier, startPos, artworkUrl, isYouTubeMusic, playbackPositionMs)
    }

    fun onJukeboxStop(block: Block) {
        val screen = getScreenForJukebox(block) ?: return
        stopVideo(screen)
    }

    fun onJukeboxPause(block: Block, paused: Boolean) {
        val screen = getScreenForJukebox(block) ?: return
        synchronized(playbackLock) {
            playbacks[screen.name.lowercase(Locale.ROOT)]?.paused = paused
        }
    }

    fun onJukeboxSeek(block: Block, positionMs: Long) {
        val screen = getScreenForJukebox(block) ?: return
        val lower = screen.name.lowercase(Locale.ROOT)
        synchronized(playbackLock) {
            val request = playbacks[lower] ?: return
            request.positionMs = positionMs.coerceAtLeast(0)
            request.player?.seek(request.positionMs)
        }
    }

    fun playVideo(
        screen: Screen,
        identifier: String,
        startPositionMs: Long = 0L,
        artworkUrl: String? = null,
        isYouTubeMusic: Boolean = false,
        playbackPositionMs: (() -> Long?)? = null
    ) = startVideo(screen, identifier, startPositionMs, artworkUrl, isYouTubeMusic, playbackPositionMs, null, emptyList())

    private fun startVideo(
        screen: Screen, identifier: String, startPositionMs: Long, artworkUrl: String?, isYouTubeMusic: Boolean,
        playbackPositionMs: (() -> Long?)?, controls: PlaybackControls?, voiceIds: List<UUID>
    ) {
        val lower = screen.name.lowercase(Locale.ROOT)
        val request = synchronized(playbackLock) {
            if (shuttingDown) return
            if (!config.screen.enabled) {
                playbacks.stop(lower)
                return
            }
            playbacks.begin(lower, startPositionMs)
        }

        val resolution = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            val stage = java.util.concurrent.atomic.AtomicReference("Resolving video source")
            val started = System.nanoTime()
            val progress = launch {
                while (isActive) {
                    if (playbacks[lower] !== request || request.paused || request.player?.hasRenderedFrame == true) break
                    val message = Component.text(
                        "Loading video '${screen.name}': ${stage.get()}… (${(System.nanoTime() - started) / 1_000_000_000}s)",
                        NamedTextColor.YELLOW
                    )
                    for (viewer in PlayerAudience.nearby(screen.worldName, screen.centerX, screen.centerY,
                        screen.centerZ, config.screen.maxDistance.coerceIn(8, 128).toDouble())) {
                        suspendSyncFor(viewer, null, plugin) {
                            if (viewer.isOnline && playbacks[lower] === request && !request.paused)
                                viewer.sendActionBar(message)
                        }
                    }
                    delay(1000L)
                }
            }
            try {
                val videoId = VideoSourceResolver.extractYouTubeVideoId(identifier)
                val fallbackImg = artworkUrl ?: videoId?.let { VideoSourceResolver.getYouTubeThumbnailUrl(it) }

                val jellyfin = if (identifier.startsWith("jellyfin:")) {
                    try { jellyfinLibrary.resolve(identifier) } catch (e: Exception) {
                        plugin.slF4JLogger.warn("Cannot open Jellyfin video for screen '${screen.name}': ${e.message}")
                        return@launch
                    }
                } else null
                if (jellyfin != null && !jellyfin.second.isVideo) return@launch
                val sourceAuthorization = jellyfin?.first?.session?.let {
                    ca.saboor.discs.jellyfin.JellyfinClient.authorization(it.deviceId, it.token)
                }
                val externalYoutube = if (jellyfin == null && videoId != null) audioPlayerManager.youtubeExtractor() else null
                val requestedVideoSize = CompanionResolution.cappedSize(
                    screen.totalWidthPixels,
                    screen.totalHeightPixels,
                    if (config.screen.companionRgb) config.screen.companionResolution else "map",
                    config.screen.maxResolution
                )
                val externalVideo = externalYoutube?.let { extractor ->
                    try {
                        runInterruptible { extractor.video(videoId!!, requestedVideoSize.height) }
                    } catch (e: Exception) {
                        ensureActive()
                        plugin.slF4JLogger.warn("yt-dlp video extraction failed for screen '${screen.name}'; displaying artwork if available")
                        null
                    }
                }
                val jfClient = if (jellyfin != null) JellyfinClient() else null
                val jfVideoMaxHeight: Int? = if (jellyfin != null) {
                    when (val configured = jellyfin.first.videoMaxHeight) {
                        0 -> null
                        null -> if (!jellyfin.first.transcodingEnabled) null
                        else requestedVideoSize.height
                        else -> configured
                    }
                } else null
                val playlist = if (jellyfin != null && jfClient != null && jfVideoMaxHeight != null) {
                    jfClient.cappedVideoPlaylist(jellyfin.first.session, jellyfin.second.mediaId, jfVideoMaxHeight)
                } else null
                val initialScreenFps = screen.effectiveVideoFps(maxVideoFps)
                val resolvedUrl = if (externalYoutube != null) externalVideo?.url ?: fallbackImg.orEmpty()
                else if (jellyfin != null && jfClient != null) {
                    playlist?.url ?: jfClient.videoStreamUrl(jellyfin.first.session, jellyfin.second.mediaId)
                } else runInterruptible { VideoSourceResolver.resolveVideoUrl(
                    identifier = identifier,
                    audioPlayerManager = audioPlayerManager,
                    ytdlpPath = config.screen.ytdlpPath,
                    artworkUrl = artworkUrl,
                    isYouTubeMusic = isYouTubeMusic,
                    highResolution = requestedVideoSize.height > screen.totalHeightPixels,
                    maxVideoHeight = requestedVideoSize.height
                ) }

                ensureActive()
                if (resolvedUrl.isBlank()) return@launch
                val artwork = resolvedUrl == fallbackImg || VideoPlayer.isImageUrl(resolvedUrl)
                stage.set(if (artwork) "Loading artwork" else "Preparing video decoder")
                val resolvedFfmpegPath = if (artwork) null else FFmpegResolver.resolve(
                    dataFolder = plugin.dataFolder,
                    configuredPath = config.screen.ffmpegPath,
                    autoInstall = config.screen.autoInstallFfmpeg,
                    onProgress = { stage.set(it) }
                )

                val videoPlayer = VideoPlayer(
                    screen = screen,
                    sourceUrl = resolvedUrl,
                    sourceAuthorization = sourceAuthorization,
                    durationMs = jellyfin?.second?.durationMs ?: 0L,
                    sourceHeaders = externalVideo?.headers.orEmpty(),
                    playbackPositionMs = playbackPositionMs,
                    companionRgb = config.screen.companionRgb,
                    companionQuality = config.screen.companionQuality,
                    companionResolution = config.screen.companionResolution,
                    maxResolution = config.screen.maxResolution,
                    mapSizeLimit = config.screen.mapSizeLimit,
                    companionCodec = config.screen.companionCodec,
                    companionBitrateKbps = config.screen.companionBitrateKbps,
                    ditherStrength = effectiveDitherStrength(screen),
                    ditherMode = effectiveDitherMode(screen),
                    distanceAdaptiveDithering = isDistanceAdaptiveDithering(screen),
                    fps = initialScreenFps,
                    maxDistance = config.screen.maxDistance.coerceIn(8, 128),
                    ffmpegPath = resolvedFfmpegPath ?: config.screen.ffmpegPath,
                    hasFfmpeg = resolvedFfmpegPath != null,
                    companionDownloadUrl = config.screen.companionDownloadUrl,
                    preroll = controls?.videoPreroll,
                    seekable = { controls?.seekable == true && !controls.isStream },
                    videoTiming = if (controls == null || voiceIds.isEmpty()) null else
                        { time -> controls.videoTiming(time, voiceIds) },
                    sync = with(config.screen) {
                        AdaptiveSync(companionAdaptiveSync, companionInitialLeadMs, companionMinLeadMs, companionMaxLeadMs)
                    },
                    fallbackImageUrl = fallbackImg,
                    coroutineScope = scope,
                    sourceUrlForSeek = if (jellyfin != null && jfClient != null && jfVideoMaxHeight != null) {
                        { posMs -> jfClient.videoStreamUrl(jellyfin.first.session, jellyfin.second.mediaId, jfVideoMaxHeight, posMs) }
                    } else null,
                    onCompletion = {
                        synchronized(playbackLock) { playbacks.finish(lower, request) }
                    }
                )

                synchronized(playbackLock) {
                    // URL resolution and FFmpeg setup can finish after a stop or newer play request.
                    if (shuttingDown || playbacks[lower] !== request) return@launch
                    plugin.slF4JLogger.info(
                        "Screen '${screen.name}' playback starting: source='${VideoPlayer.describeSource(resolvedUrl)}', ffmpeg='$resolvedFfmpegPath'"
                    )
                    stage.set("Buffering first frame")
                    videoPlayer.onStopped = playlist?.stop
                    request.start(videoPlayer)
                }
                if (jellyfin != null) {
                    val tracks = try {
                        runInterruptible { JellyfinClient().getSubtitleTracks(jellyfin.first.session, jellyfin.second.mediaId) }
                    } catch (_: Exception) {
                        ensureActive()
                        plugin.slF4JLogger.warn("Could not list subtitles for screen '${screen.name}'.")
                        emptyList()
                    }
                    synchronized(playbackLock) {
                        if (shuttingDown || playbacks[lower] !== request) return@launch
                        if (tracks.isEmpty()) return@synchronized
                        val overlay = ScreenSubtitles(screen, videoPlayer)
                        subtitleStates[lower] = SubtitleState(jellyfin.first.session, jellyfin.second.mediaId, tracks, overlay)
                        overlay.start()
                        reloadSubtitles(screen)
                    }
                }
                // Keep reporting while FFmpeg opens the stream and decodes its first frame.
                while (playbacks[lower] === request && !request.paused && !videoPlayer.hasRenderedFrame) delay(250L)
            } finally {
                progress.cancel()
                if (request.player == null) {
                    synchronized(playbackLock) { playbacks.finish(lower, request) }
                }
            }
        }
        synchronized(playbackLock) {
            if (playbacks[lower] !== request) {
                resolution.cancel()
                return
            }
            request.resolution = resolution
        }
        resolution.start()
    }

    fun stopVideo(screen: Screen) {
        val lower = screen.name.lowercase(Locale.ROOT)
        synchronized(playbackLock) { playbacks.stop(lower) }
    }

    val maxVideoFps: Int get() = config.screen.fps.coerceIn(5, 30)

    val defaultDithering: Boolean get() = config.screen.dithering && config.screen.ditherStrength > 0

    fun isDitheringEnabled(screen: Screen): Boolean = screen.effectiveDithering(defaultDithering)

    fun effectiveDitherMode(screen: Screen): DitherMode = screen.effectiveDitherMode(config.screen.ditherMode)

    fun isDistanceAdaptiveDithering(screen: Screen): Boolean =
        screen.effectiveDistanceAdaptiveDithering(config.screen.distanceAdaptiveDithering)

    fun effectiveDitherStrength(screen: Screen): Int =
        if (isDitheringEnabled(screen)) config.screen.ditherStrength.takeIf { it > 0 }?.coerceIn(1, 32) ?: 12 else 0

    private fun refreshActivePlayerDithering(screen: Screen) {
        playbacks[screen.name.lowercase(Locale.ROOT)]?.player?.updateDithering(
            strength = effectiveDitherStrength(screen),
            mode = effectiveDitherMode(screen),
            distanceAdaptive = isDistanceAdaptiveDithering(screen)
        )
    }

    fun setDithering(screen: Screen, enabled: Boolean): Boolean {
        synchronized(playbackLock) {
            screen.dithering = enabled
            refreshActivePlayerDithering(screen)
        }
        saveScreens()
        return enabled
    }

    fun toggleDithering(screen: Screen): Boolean = setDithering(screen, !isDitheringEnabled(screen))

    fun setDitherMode(screen: Screen, mode: DitherMode): DitherMode {
        synchronized(playbackLock) {
            screen.ditherMode = mode.id
            screen.dithering = true
            refreshActivePlayerDithering(screen)
        }
        saveScreens()
        return mode
    }

    fun cycleDitherMode(screen: Screen): DitherMode =
        setDitherMode(screen, effectiveDitherMode(screen).next())

    fun setDistanceAdaptiveDithering(screen: Screen, enabled: Boolean): Boolean {
        synchronized(playbackLock) {
            screen.distanceAdaptiveDithering = enabled
            refreshActivePlayerDithering(screen)
        }
        saveScreens()
        return enabled
    }

    fun toggleDistanceAdaptiveDithering(screen: Screen): Boolean =
        setDistanceAdaptiveDithering(screen, !isDistanceAdaptiveDithering(screen))

    fun setVideoFps(screen: Screen, fps: Int?): Boolean {
        if (fps != null && fps !in 1..maxVideoFps) return false
        synchronized(playbackLock) {
            screen.videoFps = fps
            playbacks[screen.name.lowercase(Locale.ROOT)]?.player?.updateFrameRate(screen.effectiveVideoFps(maxVideoFps))
        }
        saveScreens()
        return true
    }

    fun toggleSubtitles(screen: Screen): Boolean {
        screen.subtitlesEnabled = !screen.subtitlesEnabled
        saveScreens()
        reloadSubtitles(screen)
        return screen.subtitlesEnabled
    }

    fun subtitleTracks(screen: Screen): List<JellyfinClient.SubtitleTrack> =
        subtitleStates[screen.name.lowercase(Locale.ROOT)]?.tracks.orEmpty()

    fun selectSubtitle(screen: Screen, index: Int?): Boolean {
        val state = subtitleStates[screen.name.lowercase(Locale.ROOT)] ?: return false
        val track = index?.let { wanted -> state.tracks.firstOrNull { it.index == wanted } ?: return false }
        screen.subtitlesEnabled = true
        screen.subtitleTrackIndex = index
        screen.subtitleMediaId = if (index != null) state.mediaId else null
        screen.subtitleLanguage = track?.language
        saveScreens()
        reloadSubtitles(screen)
        return true
    }

    private fun reloadSubtitles(screen: Screen) {
        val lower = screen.name.lowercase(Locale.ROOT)
        synchronized(playbackLock) {
            val state = subtitleStates[lower] ?: return
            state.download?.cancel()
            state.overlay.cues = SubtitleCues.EMPTY
            if (!screen.subtitlesEnabled) return
            val track = state.tracks.firstOrNull { screen.subtitleMediaId == state.mediaId && it.index == screen.subtitleTrackIndex }
                ?: state.tracks.firstOrNull { screen.subtitleLanguage != null && it.language.equals(screen.subtitleLanguage, true) }
                ?: state.tracks.firstOrNull { it.isDefault } ?: state.tracks.firstOrNull { it.isForced } ?: state.tracks.firstOrNull() ?: return
            state.download = scope.launch(Dispatchers.IO) {
                try {
                    val content = runInterruptible { JellyfinClient().downloadSubtitle(state.session, state.mediaId, track) }
                        ?: return@launch
                    val cues = SubtitleCues.parse(content)
                    synchronized(playbackLock) {
                        if (isActive && subtitleStates[lower] === state) state.overlay.cues = cues
                    }
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { plugin.slF4JLogger.warn("Could not load subtitle track ${track.index} for screen '${screen.name}'.") }
            }
        }
    }

    fun onSubtitleChunkUnload(event: org.bukkit.event.world.ChunkUnloadEvent) {
        subtitleStates.values.forEach { it.overlay.onUnload(event) }
    }

    fun clearScreen(screen: Screen) {
        stopVideo(screen)
        val dummyPlayer = VideoPlayer(
            screen = screen,
            sourceUrl = "",
            coroutineScope = scope
        )
        dummyPlayer.clearScreen()
    }

    fun initializeItemFrames(screen: Screen, world: World) {
        for (r in 0 until screen.rows) {
            for (c in 0 until screen.columns) {
                val uuidStr = screen.frameUuids.getOrNull(r)?.getOrNull(c) ?: continue
                val uuid = try { UUID.fromString(uuidStr) } catch (_: Exception) { null } ?: continue
                val entity = Bukkit.getEntity(uuid) as? ItemFrame ?: continue
                val mapId = screen.mapIds.getOrNull(r)?.getOrNull(c) ?: continue

                val mapItem = ItemStack(Material.FILLED_MAP)
                val meta = mapItem.itemMeta as? MapMeta
                meta?.mapId = mapId
                mapItem.itemMeta = meta
                entity.setItem(mapItem, false)
                hideFrame(entity)
                try {
                    entity.isFixed = true
                } catch (_: Throwable) {}
            }
        }
    }
}


