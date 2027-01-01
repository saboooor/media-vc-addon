package ca.saboor.discs.screen

import ca.saboor.discs.PlaybackRecoveryPolicy
import ca.saboor.discs.jellyfin.JellyfinClient
import ca.saboor.discs.utils.cleanPlaybackDetail
import ca.saboor.discs.utils.PlayerAudience
import com.github.retrooper.packetevents.PacketEvents
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerMapData
import java.awt.Color
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.util.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.imageio.ImageIO
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.event.ClickEvent
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.format.TextDecoration
import org.bukkit.Bukkit
import org.bukkit.entity.Player

internal fun companionLink(value: String): String? = runCatching {
    URI(value.trim()).takeIf {
        it.scheme?.lowercase() in setOf("http", "https") && it.host != null && it.userInfo == null
    }?.toASCIIString()
}.getOrNull()

class VideoPlayer(
    val screen: Screen,
    val sourceUrl: String,
    fps: Int = 15,
    val maxDistance: Int = 48,
    val ffmpegPath: String = "ffmpeg",
    val fallbackImageUrl: String? = null,
    val coroutineScope: CoroutineScope,
    val onCompletion: (() -> Unit)? = null,
    private val sourceAuthorization: String? = null,
    ditherStrength: Int = 12,
    ditherMode: DitherMode = DitherMode.IGN,
    distanceAdaptiveDithering: Boolean = true,
    private val companionRgb: Boolean = true,
    private val companionQuality: Int = 85,
    private val companionCodec: String = "h264",
    private val companionBitrateKbps: Int = 4000,
    private val companionResolution: String = "map",
    private val maxResolution: String = "1080p",
    private val mapSizeLimit: String = "0x0",
    val playbackPositionMs: (() -> Long?)? = null,
    private val sourceHeaders: Map<String, String> = emptyMap(),
    private val durationMs: Long = 0L,
    private val streamUrlProvider: ((width: Int, height: Int, fps: Int, startPositionMs: Long) -> String)? = null,
    private val sourceUrlForSeek: ((Long) -> String)? = null,
    private val hasFfmpeg: Boolean = true,
    companionDownloadUrl: String = "",
    private val seekable: () -> Boolean = { false },
    private val preroll: VideoPreroll? = null,
    private val sync: AdaptiveSync = AdaptiveSync(false, 200, 75, 500),
    private val videoTiming: ((Long) -> VideoTiming?)? = null,
) {
    @Volatile var hasRenderedFrame: Boolean = false
        private set

    @Volatile var fps: Int = fps.coerceIn(1, 30)
        private set

    fun updateFrameRate(value: Int) {
        val next = value.coerceIn(1, 30)
        if (fps == next) return
        fps = next
        if (isPlaying && !stopped.get()) {
            restartPlayback(playbackPositionMs?.invoke() ?: displayedPositionMs)
        }
    }

    @Volatile
    private var process: Process? = null

    val isPlaying: Boolean get() = playback.isPlaying

    private val paused = MutableStateFlow(false)
    var isPaused: Boolean
        get() = paused.value
        set(value) {
            if (paused.value == value) return
            if (isPlaying) {
                logger.info("Video on screen '${screen.name}' ${if (value) "paused" else "resumed"}")
            }
            paused.value = value
            if (value) {
                closeCompanionOutputs()
                val position = playbackPositionMs?.invoke()
                if (isPlaying && adaptive && seekable() && !isCurrentlyImage && position != null &&
                    getNearbyPlayers().any(CompanionScreens::buffered)) {
                    // Buffered clients discard pictures sent past the pause point. Refill
                    // from there during the pause and hold a quick resume until ready.
                    val prime = preferPlaylist && hasFfmpeg
                    if (prime) preroll?.begin()
                    restartPlayback(position, primePaused = prime)
                } else if (adaptive) CompanionScreens.resetTiming(anchor)
            }
        }

    @Volatile
    private var isCurrentlyImage = false

    internal var onStopped: (() -> Unit)? = null
    private val stopped = AtomicBoolean(false)
    private val playback = VideoPlaybackJobs(
        coroutineScope + Dispatchers.IO,
        interrupt = {
            closeCompanionOutputs()
            process?.destroyForcibly()
        },
        onCompletion = { if (!stopped.get()) onCompletion?.invoke() }
    )

    private val totalWidth = screen.totalWidthPixels
    private val totalHeight = screen.totalHeightPixels
    private val mapVideoSize = CompanionResolution.cappedSize(totalWidth, totalHeight, "map", maxResolution)
    private val videoSize = CompanionResolution.cappedSize(
        totalWidth,
        totalHeight,
        if (companionRgb) companionResolution else "map",
        maxResolution
    )
    private val mapScaler = RgbFrameScaler()
    private val parsedMapSizeLimit = CompanionResolution.parseMapSizeLimit(mapSizeLimit)
    private var mapLayout: MapFrameLayout? = null
    private val rows = screen.rows
    private val cols = screen.columns

    // One instance per immutable cover image. Video buffers are mutable and never use this cache.
    private class Artwork {
        var jpeg: ByteArray? = null
        var mappedRevision: Int? = null
    }
    private var paletteRevision = 0

    private class MapTile {
        val colors = ByteArray(128 * 128)
        val rgb = RgbTileCache()
        val delta = MapTileDelta()
    }
    private val tiles = Array(rows) { arrayOfNulls<MapTile>(cols) }

    @Volatile private var configuredDitherStrength = ditherStrength.coerceIn(0, 32)
    @Volatile private var configuredDitherMode = ditherMode
    @Volatile private var adaptiveDithering = distanceAdaptiveDithering
    @Volatile private var activeDither = if (configuredDitherStrength > 0) {
        OrderedMapDither(configuredDitherStrength, configuredDitherMode)
    } else null
    private var lastAdaptiveSwitchNanos = Long.MIN_VALUE

    @Synchronized
    fun updateDithering(
        strength: Int,
        mode: DitherMode = configuredDitherMode,
        distanceAdaptive: Boolean = adaptiveDithering
    ) {
        val clamped = strength.coerceIn(0, 32)
        val changed = configuredDitherStrength != clamped ||
            configuredDitherMode != mode ||
            adaptiveDithering != distanceAdaptive
        configuredDitherStrength = clamped
        configuredDitherMode = mode
        adaptiveDithering = distanceAdaptive
        if (changed) {
            activeDither = if (clamped > 0) OrderedMapDither(clamped, mode) else null
            paletteRevision++
            for (row in tiles) for (tile in row) tile?.rgb?.invalidate()
        }
    }

    @Synchronized
    fun updateDitherStrength(strength: Int) = updateDithering(strength)
    private val normal = CompanionOutput(false)
    private val ahead = CompanionOutput(true)
    private val adaptive get() = sync.enabled && companionRgb && videoTiming != null && playbackPositionMs != null
    private val anchor get() = screen.flatMapIds.first()
    private fun canSendRgb(player: Player) = CompanionScreens.available(anchor, player)
    private val generation = AtomicLong()
    private val promptedCompanionPlayers = ConcurrentHashMap.newKeySet<UUID>()
    private var audienceChecked = Long.MIN_VALUE
    private var cachedAudience: List<Player> = emptyList()
    private var previousViewers: Set<PlayerAudience.ScreenSession> = emptySet()
    private val mapRecipients = mutableSetOf<UUID>()
    private val mapViewers = ScreenMapViewers(screen.flatMapIds)

    internal fun isDisplayingMap(viewerId: UUID, mapId: Int): Boolean =
        isPlaying && mapViewers.owns(viewerId, mapId)

    @Volatile var displayedPositionMs: Long = 0L
        private set

    fun start(startPositionMs: Long = 0L) = start(startPositionMs, isPaused)

    internal fun start(startPositionMs: Long, initiallyPaused: Boolean) {
        if (stopped.get()) return
        isPaused = initiallyPaused
        restartPlayback(startPositionMs)
    }

    private suspend fun awaitResume() {
        if (isPaused) paused.first { !it }
    }

    // A capped Jellyfin source offers a full VOD playlist plus a position-specific
    // MKV fallback. A temporary playlist failure must not pin a movie to a broken MKV.
    private val hasPlaylist = sourceUrlForSeek != null && sourceUrl.substringBefore('?').endsWith(".m3u8", true)

    @Volatile private var preferPlaylist = hasPlaylist
    private var playlistNeedsToneMapping = false

    private fun restartPlayback(positionMs: Long, primePaused: Boolean = false) {
        val version = generation.incrementAndGet()
        val ticket = preroll?.ticket()
        if (ticket != null && hasPlaylist && hasFfmpeg) preroll.allowJellyfinStartup(ticket)
        displayedPositionMs = positionMs.coerceAtLeast(0)
        playback.restart {
            if (adaptive) CompanionScreens.resetTiming(anchor)
            isCurrentlyImage = false
            var resumePositionMs = positionMs.coerceAtLeast(0)
            val recovery = PlaybackRecoveryPolicy()
            var prime = primePaused
            while (currentCoroutineContext().isActive && !stopped.get()) {
                try {
                    // Presentation still waits for resume. Never retry in the background while paused.
                    if (!prime) awaitResume()
                    prime = false
                    while (seekable() && getNearbyPlayers().isEmpty()) {
                        if (ticket != null) preroll.ready(ticket)
                        delay(250)
                        awaitResume()
                    }
                    runPlayback(resumePositionMs, ticket, version)
                    break
                } catch (e: ResyncPlayback) {
                    resumePositionMs = e.positionMs
                } catch (e: StalledPlayback) {
                    if (e.decodedDurationMs > 0) preferPlaylist = hasPlaylist
                    resumePositionMs = playbackPositionMs?.invoke()?.coerceAtLeast(0) ?: e.positionMs
                    if (!recovery.allow(e.decodedDurationMs)) {
                        logger.error("Video for screen '${screen.name}' repeatedly failed to advance; stopping playback")
                        break
                    }
                    logger.warn("Restarting interrupted video for screen '${screen.name}' at ${resumePositionMs}ms (${e.message}; attempt ${recovery.attempts}/3)")
                    delay(500L)
                }
            }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun runPlayback(startPositionMs: Long, ticket: Long?, version: Long) {
        if (sourceUrl.isBlank() && fallbackImageUrl.isNullOrBlank()) {
            return
        }

        val isImage = sourceUrl == fallbackImageUrl || isImageUrl(sourceUrl)

        if (isImage || !hasFfmpeg) {
            if (ticket != null) preroll?.ready(ticket)
            isCurrentlyImage = true
            val imgUrl = if (isImage) sourceUrl else fallbackImageUrl
            if (imgUrl != null) {
                if (!hasFfmpeg && !isImage) {
                    if (!warnedNoFfmpeg.getAndSet(true)) {
                        logger.warn("FFmpeg is not installed or accessible at '$ffmpegPath'. Video streaming is unavailable; displaying track artwork/thumbnail instead. (To enable video, install ffmpeg or configure screen.ffmpeg_path in discs.toml)")
                    }
                } else if (isImage) {
                    logger.info("Displaying static image on screen '${screen.name}': ${describeSource(imgUrl)}")
                }
                renderImagePlayback(imgUrl)
                return
            } else if (!hasFfmpeg) {
                if (!warnedNoFfmpeg.getAndSet(true)) {
                    logger.warn("FFmpeg is not installed or accessible at '$ffmpegPath' and no image could be resolved for screen '${screen.name}'.")
                }
                return
            }
        }

        var artworkFallback: String? = null
        val isNetworkStream = sourceUrl.startsWith("http://") || sourceUrl.startsWith("https://")

        // Decode at the companion target only when a negotiated companion client is viewing;
        // otherwise decode at the capped map target to avoid unnecessary scaling and tone-mapping work.
        val usingHighResolution = companionRgb && getNearbyPlayers().any(::canSendRgb)
        val activeVideoSize = if (usingHighResolution) videoSize else mapVideoSize

        val effectiveStartMs = maxOf(startPositionMs, playbackPositionMs?.invoke() ?: 0L)
        val activeSourceUrl = if (preferPlaylist) sourceUrl else sourceUrlForSeek?.invoke(effectiveStartMs) ?: sourceUrl
        logger.info("Screen '${screen.name}' playback check: source='${describeSource(activeSourceUrl)}', start=${effectiveStartMs}ms")
        // FFmpeg 6 probes segment zero before an HLS input seek and can report
        // timestamps several seconds ahead. Open at the target segment instead.
        val segmentMs = JellyfinClient.VIDEO_SEGMENT_SECONDS * 1000L
        val playlistStartMs = if (preferPlaylist) effectiveStartMs else 0L
        // MP4 metadata can live after the media data, including on initial playback.
        // Keep every network input seekable so FFmpeg can probe the end and return
        // to the first packet without buffering the entire original-quality file.
        val seekProxy = if (isNetworkStream) VideoSeekProxy(
            activeSourceUrl,
            chooseUserAgent(activeSourceUrl),
            sourceAuthorization,
            sourceHeaders,
            skipSegments = if (preferPlaylist) (playlistStartMs / segmentMs).toInt() else null
        ) else null

        val outputSizeReady = CompletableDeferred<CompanionResolution.Size>()
        val colorInfoReady = CompletableDeferred<VideoColorInfo>()
        val rgb24 = preferPlaylist && !playlistNeedsToneMapping

        val command = mutableListOf<String>()
        command.add(ffmpegPath)
        command.add("-hide_banner")
        command.add("-nostats")
        command.addAll(listOf("-progress", "pipe:2"))
        if (sourceUrlForSeek == null && effectiveStartMs > 0) {
            val sec = effectiveStartMs / 1000.0
            command.add("-ss")
            command.add(String.format(Locale.US, "%.3f", sec))
        }
        if (seekProxy != null) {
            command.addAll(proxiedInputOptions())
            if (preferPlaylist) {
                // The proxy already reads ahead. Opening a second segment here delays
                // the first frame until both HTTP responses have started.
                command.addAll(listOf("-http_multiple", "0"))
            } else if (activeSourceUrl.contains(".m3u8", ignoreCase = true)) {
                command.addAll(listOf("-allowed_extensions", "ALL"))
            }
        }
        // Keep normal probing and decoder filtering for original Jellyfin files.
        command.addAll(decoderInputOptions())
        command.add("-i")
        command.add(seekProxy?.url ?: activeSourceUrl)
        // Jellyfin can repeat the last GOP for a partial final segment. Never
        // queue frames past the end of the audio clock.
        if (preferPlaylist && durationMs > effectiveStartMs) {
            command.addAll(listOf("-t", "${durationMs - effectiveStartMs}ms"))
        }
        command.addAll(listOf("-map", "0:v:0", "-an", "-sn", "-dn"))
        command.addAll(listOf("-sws_flags", "fast_bilinear"))
        command.add("-vf")
        // Drop surplus source frames before scaling and padding.
        val audioClock = playbackPositionMs
        val frameTimes = Channel<Long>(Channel.UNLIMITED)
        val filter = videoFilter(fps, activeVideoSize.width, activeVideoSize.height, playlistStartMs % segmentMs)
        // With linked audio, pace by decoded frame timestamps rather than a second wall clock.
        command.add((if (audioClock != null) filter.removeSuffix(",realtime") else filter) + ",showinfo=checksum=0")
        // Raw RGB needs no frame-threaded encoder queue; flush each frame to the renderer.
        command.addAll(rawVideoOutputOptions())
        command.add("-f")
        command.add("rawvideo")
        command.add("-pix_fmt")
        command.add(if (rgb24) "rgb24" else "rgb48le")
        command.add("pipe:1")

        logger.info("Starting FFmpeg video stream for screen '${screen.name}' at up to $fps FPS using $ffmpegPath")

        var proc: Process? = null
        val stderrLines = ConcurrentLinkedQueue<String>()
        var lastFrameTimestampMs = effectiveStartMs
        var retryingPlaylist = false
        var framesRendered = 0L
        var framesDelivered = 0L
        val decodedFrames = AtomicLong()
        val firstDecodedAtNanos = AtomicLong()
        val demand = VideoDemand()
        var lastLagWarning: Long? = null
        var watchdogJob: Job? = null
        var decoderJob: Job? = null
        var advanceJob: Job? = null
        // Allow initial container probing / keyframe seek up to 30s before the first frame arrives;
        // once decoding starts, enforce a 15s per-frame read timeout.
        val readMonitor = VideoReadMonitor(TimeUnit.SECONDS.toNanos(30))
        val renderMonitor = VideoReadMonitor(TimeUnit.SECONDS.toNanos(15))
        val renderWarning = AtomicBoolean(false)
        val stalled = AtomicBoolean(false)
        val waitingForPresentation = AtomicBoolean(false)
        val outputPositionUs = AtomicLong(0L)

        try {
            proc = FFmpegResolver.start(ProcessBuilder(command))
            process = proc

            val stderrJob = coroutineScope.launch(Dispatchers.IO) {
                var inputColor: VideoColorInfo? = null
                var outputStarted = false
                try {
                    proc.errorStream.bufferedReader().useLines { lines ->
                        lines.forEach { line ->
                            if (!outputSizeReady.isCompleted) CompanionResolution.parseOutputSize(line)?.let { outputSizeReady.complete(it) }
                            VideoAudioSync.timestamp(line)?.let { frameTimes.trySend(it) }
                            if (!colorInfoReady.isCompleted) {
                                if (line.startsWith("Output #0,")) outputStarted = true
                                val streamColor = VideoColorInfo.fromStreamLine(line)
                                if (outputStarted && streamColor != null) {
                                    // Some decoders expose transfer metadata only after decoding
                                    // the first frame. RGB48 retains it in the output stream header.
                                    colorInfoReady.complete(if (streamColor.transfer != VideoTransfer.SDR)
                                        streamColor else inputColor ?: streamColor)
                                } else if (!outputStarted && inputColor == null) inputColor = streamColor
                            }
                            if (line.startsWith("out_time_us=")) {
                                line.substringAfter('=').toLongOrNull()?.let { outputPositionUs.set(it) }
                            }
                            // Progress is machine-readable and must not displace decoder diagnostics.
                            if (!progressLine.matches(line) && !line.contains("showinfo")) {
                                if (stderrLines.size >= 30) stderrLines.poll()
                                stderrLines.offer(line)
                            }
                        }
                    }
                } catch (e: Exception) {
                    outputSizeReady.completeExceptionally(e)
                } finally {
                    // With no video output, retain the normal zero-frame artwork fallback.
                    outputSizeReady.complete(activeVideoSize)
                    frameTimes.close()
                    colorInfoReady.complete(inputColor ?: VideoColorInfo())
                }
            }

            // The first blank tile builds the server's map palette. Do that on this
            // IO worker while FFmpeg opens the playlist, before voice playback starts.
            if (preferPlaylist && getNearbyPlayers().any { !companionRgb || !canSendRgb(it) }) {
                blankTile
            }

            val input = proc.inputStream
            // Probing/decoder initialization may block before showinfo reports the first size.
            // Include that wait in recovery instead of leaving a silent black screen forever.
            readMonitor.beginRead(System.nanoTime())
            watchdogJob = coroutineScope.launch(Dispatchers.IO) {
                while (isActive && proc.isAlive && !stopped.get()) {
                    delay(1000L)
                    if (renderMonitor.isStalled(System.nanoTime(), false) &&
                        renderWarning.compareAndSet(false, true)) {
                        logger.warn("Video frame rendering or packet delivery has blocked for 15 seconds " +
                            "on screen '${screen.name}'; frame delivery has not completed")
                    }
                    // Pool waits happen outside beginRead/endRead and never start the read timer.
                    val intentionallyWaiting = isPaused || waitingForPresentation.get()
                    if (readMonitor.isStalled(System.nanoTime(), intentionallyWaiting) &&
                        stalled.compareAndSet(false, true)) {
                        val details = ffmpegDiagnostics(stderrLines, activeSourceUrl)
                        logger.warn("No video frame received for ${readMonitor.timeoutSeconds} seconds on screen '${screen.name}' " +
                            "(FFmpeg alive=${proc.isAlive}, position=${effectiveStartMs + outputPositionUs.get() / 1000}ms). " +
                            "Restarting decoder. Recent FFmpeg output:\n$details")
                        proc.destroyForcibly() // Coroutine cancellation alone cannot unblock InputStream.read.
                        break
                    }
                }
            }

            val outputSize = try {
                val size = outputSizeReady.await()
                // Capped Jellyfin H.264 is normally SDR. If the server passed HDR
                // through, reopen once at full precision before presenting anything.
                if (rgb24 && colorInfoReady.await().transfer != VideoTransfer.SDR) {
                    playlistNeedsToneMapping = true
                    retryingPlaylist = true
                    throw ResyncPlayback(effectiveStartMs)
                }
                size
            } finally { readMonitor.endRead() }
            if (stalled.get()) throw StalledPlayback(effectiveStartMs + outputPositionUs.get() / 1000)
            readMonitor.timeoutNanos = TimeUnit.SECONDS.toNanos(15)
            val frameSizeBytes = outputSize.width * outputSize.height * 3
            val frameBytes = if (rgb24) frameSizeBytes else frameSizeBytes * 2
            val buffer = VideoDecodeBuffer(frameBytes)
            val renderer = FrameRgb(frameSizeBytes, colorInfoReady)
            logger.info("Screen '${screen.name}': using ${buffer.capacity} reusable frame buffers " +
                "(${buffer.capacity.toLong() * frameBytes / 1024 / 1024} MiB)")
            decoderJob = coroutineScope.launch(Dispatchers.IO) {
                var first = true
                var primed = false
                buffer.decode { pixels ->
                    readMonitor.beginRead(System.nanoTime())
                    try {
                        val ok = readFully(input, pixels)
                        if (stalled.get()) throw StalledPlayback(effectiveStartMs + outputPositionUs.get() / 1000)
                        if (!ok) null else {
                            val relativeMs = frameTimes.receiveCatching().getOrNull()
                                ?: throw IOException("Missing video frame timestamp")
                            val count = decodedFrames.incrementAndGet()
                            if (!primed && ticket != null && preroll?.waiting() == true &&
                                (count >= buffer.capacity || relativeMs >= maxOf(300, sync.initial))) {
                                primed = true
                                if (preferPlaylist && seekProxy != null) seekProxy.whenBuffered { preroll.ready(ticket) }
                                else preroll.ready(ticket)
                            }
                            if (first) {
                                firstDecodedAtNanos.set(System.nanoTime())
                                first = false
                                logger.info("Screen '${screen.name}': first decoded video frame (${outputSize.width}x${outputSize.height})")
                            }
                            effectiveStartMs + relativeMs
                        }
                    } finally { readMonitor.endRead() }
                }
                // A short final segment might never fill the normal preroll.
                if (!first && ticket != null) preroll?.ready(ticket)
            }

            // Keep the normal map/subtitle clock intact. Only opted-in clients get early
            // frames. With no legacy viewers, release the decode buffers immediately.
            val prepared = Channel<Prepared>(24)
            advanceJob = CoroutineScope(currentCoroutineContext()).launch(Dispatchers.IO) {
                try {
                    val deliveryAhead = AdvanceDelivery(version, outputSize, colorInfoReady, effectiveStartMs, ticket)
                    for (raw in buffer.frames) {
                        val frame = deliveryAhead.prepare(raw)
                        if (frame.raw == null) buffer.release(raw)
                        prepared.send(frame)
                    }
                    prepared.close()
                } catch (e: Exception) { prepared.close(e) }
            }
            for (frame in prepared) {
                try {
                    awaitResume()
                    currentCoroutineContext().ensureActive()
                    if (stopped.get()) break
                    framesRendered++
                    val videoMs = frame.timestampMs
                    lastFrameTimestampMs = videoMs
                    if (audioClock != null) {
                        val syncStarted = System.nanoTime()
                        var syncWarned = false
                        waitingForPresentation.set(true)
                        try {
                            while (!stopped.get() && currentCoroutineContext().isActive) {
                                awaitResume()
                                val audioMs = audioClock()
                                if (!syncWarned && System.nanoTime() - syncStarted >= TimeUnit.SECONDS.toNanos(5)) {
                                    logger.warn("Screen '${screen.name}' is waiting for audio synchronization: video=${videoMs}ms, audio=${audioMs?.let { "${it}ms" } ?: "not available"}")
                                    syncWarned = true
                                }
                                if (audioMs == null) { delay(20L); continue }
                                val waitMs = VideoAudioSync.waitMillis(videoMs, audioMs)
                                if (waitMs == 0L) break
                                delay(waitMs)
                            }
                        } finally {
                            waitingForPresentation.set(false)
                        }
                        currentCoroutineContext().ensureActive()
                        if (stopped.get()) break
                        val audioMs = audioClock() ?: 0L
                        when (VideoAudioSync.delivery(videoMs, audioMs) { prepared.hasReplacement() }) {
                            VideoAudioSync.Delivery.SHOW -> Unit
                            VideoAudioSync.Delivery.DROP -> continue
                            VideoAudioSync.Delivery.SHOW_LATE -> {
                                val now = System.nanoTime()
                                if (lastLagWarning == null || now - lastLagWarning >= TimeUnit.SECONDS.toNanos(30)) {
                                    lastLagWarning = now
                                    val elapsed = (now - firstDecodedAtNanos.get()).coerceAtLeast(1_000_000_000L) / 1_000_000_000.0
                                    val rates = String.format(Locale.US, "decoded=%.1f FPS, delivered=%.1f FPS",
                                        decodedFrames.get() / elapsed, framesDelivered / elapsed)
                                    logger.warn("Video on screen '${screen.name}' is ${audioMs - videoMs}ms behind audio " +
                                        "with no newer frame queued ($rates)")
                                }
                            }
                        }
                    }
                    hasRenderedFrame = true
                    displayedPositionMs = videoMs
                    // Process frame and send packets
                    renderWarning.set(false)
                    renderMonitor.beginRead(System.nanoTime())
                    try {
                        val nearbyPlayers = getNearbyPlayers()
                        val hasRgb = companionRgb && nearbyPlayers.any(::canSendRgb)
                        if (seekable() && demand.shouldReopen(nearbyPlayers.isEmpty(),
                                usingHighResolution && !hasRgb && videoSize != mapVideoSize, System.nanoTime())) {
                            throw ResyncPlayback(videoMs)
                        }
                        if (nearbyPlayers.isEmpty()) {
                            // Drain decoded frames to preserve timing, but do no color/render work.
                            noViewers()
                            continue
                        }
                        promptForCompanion(nearbyPlayers)
                        if (!usingHighResolution && hasRgb && videoSize != mapVideoSize) {
                            restartPlayback(videoMs)
                            return
                        }

                        if (frame.raw == null) {
                            mapViewers.updatePlayers(nearbyPlayers)
                            previousViewers = emptySet()
                            framesDelivered++
                            continue
                        }
                        sliceAndSend(renderer.pixels(frame.raw), nearbyPlayers, outputSize.width, outputSize.height, frame.sent)
                        if (++framesDelivered == 1L) logger.info("Screen '${screen.name}': first video frame delivered " +
                            "to ${nearbyPlayers.size} viewer(s) at ${videoMs}ms (${outputSize.width}x${outputSize.height})")
                    } finally {
                        renderMonitor.endRead()
                    }
                } finally { frame.raw?.let(buffer::release) }
            }

            currentCoroutineContext().ensureActive()
            if (preferPlaylist && framesRendered == 0L) throw StalledPlayback(effectiveStartMs, "playlist produced no video")
            if (!stopped.get() && isNetworkStream && PlaybackRecoveryPolicy.endedEarly(durationMs, lastFrameTimestampMs)) {
                withTimeoutOrNull(2000L) { stderrJob.join() }
                val details = ffmpegDiagnostics(stderrLines, activeSourceUrl)
                val exit = if (!proc.isAlive) runCatching { proc.exitValue() }.getOrNull() else null
                logger.warn("Video stream ended early on screen '${screen.name}' at ${lastFrameTimestampMs}ms " +
                    "of ${durationMs}ms (FFmpeg exit=$exit). Reopening at the audio position. Recent FFmpeg output:\n$details")
                throw StalledPlayback(lastFrameTimestampMs, "stream ended before the media finished",
                    (lastFrameTimestampMs - effectiveStartMs).coerceAtLeast(0))
            }
            if (!stopped.get() && framesRendered > 0L) {
                logger.info("Video stream ended on screen '${screen.name}' after $framesRendered frames " +
                    "at ${effectiveStartMs + outputPositionUs.get() / 1000}ms")
            }
            if (framesRendered == 0L && !stopped.get()) {
                withTimeoutOrNull(2000L) {
                    stderrJob.join()
                }
                val exitCode = try {
                    if (proc.isAlive) {
                        proc.waitFor(1, TimeUnit.SECONDS)
                    }
                    proc.exitValue()
                } catch (_: Exception) {
                    -1
                }
                val err = ffmpegDiagnostics(stderrLines, activeSourceUrl)
                if (fallbackImageUrl != null) {
                    logger.warn("FFmpeg failed to produce video frames for screen '${screen.name}' (exit code: $exitCode). Stderr:\n$err\nFalling back to track artwork/thumbnail.")
                    artworkFallback = fallbackImageUrl
                } else {
                    logger.warn("FFmpeg failed to produce video frames for screen '${screen.name}' (exit code: $exitCode). Stderr:\n$err")
                    return
                }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            if (e is ResyncPlayback) throw e
            if (!currentCoroutineContext().isActive || stopped.get()) return
            if (preferPlaylist && proc != null && framesRendered == 0L && e is IOException) {
                preferPlaylist = false
                retryingPlaylist = true
                val exit = runCatching { proc.exitValue() }.getOrNull()
                val details = ffmpegDiagnostics(stderrLines.toList().takeLast(8), activeSourceUrl)
                logger.warn("Jellyfin playlist failed on screen '${screen.name}' at ${effectiveStartMs}ms " +
                    "(FFmpeg exit=$exit, ${cleanPlaybackDetail(e.message.orEmpty())}). Falling back to progressive video.\n$details")
                throw ResyncPlayback(effectiveStartMs)
            }
            if (e is StalledPlayback) throw StalledPlayback(e.positionMs, e.message ?: "video interrupted",
                maxOf(e.decodedDurationMs, lastFrameTimestampMs - effectiveStartMs))
            if (stalled.get()) throw StalledPlayback(lastFrameTimestampMs,
                decodedDurationMs = (lastFrameTimestampMs - effectiveStartMs).coerceAtLeast(0))
            if (proc == null && e is IOException) {
                if (!warnedNoFfmpeg.getAndSet(true)) {
                    logger.warn("FFmpeg failed to execute: ${cleanPlaybackDetail(e.message.orEmpty())}. Video streaming is disabled; displaying track artwork/thumbnail instead.")
                }
                artworkFallback = fallbackImageUrl
            } else if (isNetworkStream && e is IOException && PlaybackRecoveryPolicy.endedEarly(durationMs, lastFrameTimestampMs)) {
                logger.warn("Video input interrupted on screen '${screen.name}' at ${lastFrameTimestampMs}ms; reopening stream (${e.javaClass.simpleName})")
                throw StalledPlayback(lastFrameTimestampMs, "video input interrupted",
                    (lastFrameTimestampMs - effectiveStartMs).coerceAtLeast(0))
            } else if (e !is CancellationException && !stopped.get()) {
                logger.error("Error during video playback for screen '${screen.name}' (${e.javaClass.simpleName}): " +
                    cleanPlaybackDetail(e.message.orEmpty()) + e.stackTrace.joinToString("\n\tat ", prefix = "\n\tat "))
            }
        } finally {
            advanceJob?.cancel()
            closeCompanionOutputs()
            watchdogJob?.cancel()
            decoderJob?.cancel()
            if (ticket != null && !retryingPlaylist) preroll?.ready(ticket)
            val p = proc
            if (p != null) {
                // Inspect the exit BEFORE cleanup kills a still-running process. A seek cancels
                // this job before terminating FFmpeg and must not look like an external failure.
                val exit = if (!p.isAlive) runCatching { p.exitValue() }.getOrNull() else null
                if (p.isAlive) p.destroyForcibly()
                if (!stalled.get() && shouldReportExit(exit, !currentCoroutineContext().isActive, stopped.get()) &&
                    framesRendered > 0L && stderrLines.isNotEmpty()) {
                    val details = ffmpegDiagnostics(stderrLines, activeSourceUrl)
                    logger.warn("FFmpeg exited with code $exit for screen '${screen.name}'. Log:\n$details")
                }
            }
            seekProxy?.close()
            if (process === proc) process = null
        }
        artworkFallback?.let {
            currentCoroutineContext().ensureActive()
            if (stopped.get() || generation.get() != version) return
            isCurrentlyImage = true
            renderImagePlayback(it)
        }
    }

    private class StalledPlayback(val positionMs: Long, reason: String = "video frame read stalled",
        val decodedDurationMs: Long = 0L) : IOException(reason)
    private class ResyncPlayback(val positionMs: Long) : IOException("Video resynchronizing with audio")

    private suspend fun renderImagePlayback(imgUrl: String) {
        closeCompanionOutputs()
        val imgWidth = videoSize.width
        val imgHeight = videoSize.height
        val rawFrameBuffer = ByteArray(imgWidth * imgHeight * 3)
        val loaded = withContext(Dispatchers.IO) {
            loadAndScaleImage(imgUrl, imgWidth, imgHeight, rawFrameBuffer)
        }

        if (!loaded) {
            return
        }

        // The player may have paused while the image was downloading.
        awaitResume()
        hasRenderedFrame = true
        val artwork = Artwork()
        sliceAndSend(rawFrameBuffer, getNearbyPlayers(), imgWidth, imgHeight, artwork = artwork)

        while (!stopped.get() && currentCoroutineContext().isActive) {
            delay(1000L)
            awaitResume()
            val nearbyPlayers = getNearbyPlayers()
            sliceAndSend(rawFrameBuffer, nearbyPlayers, imgWidth, imgHeight, artwork = artwork)
        }
    }

    private fun loadAndScaleImage(
        urlStr: String,
        targetWidth: Int,
        targetHeight: Int,
        outBuffer: ByteArray
    ): Boolean {
        return try {
            val image: BufferedImage? = if (urlStr.startsWith("file://") || File(urlStr).exists()) {
                val path = if (urlStr.startsWith("file://")) urlStr.removePrefix("file://") else urlStr
                ImageIO.read(File(path))
            } else {
                val url = URI(urlStr).toURL()
                val conn = url.openConnection() as? HttpURLConnection
                conn?.apply {
                    setRequestProperty("User-Agent", "Mozilla/5.0")
                    setRequestProperty("Accept", "image/jpeg,image/png,image/*;q=0.8")
                    connectTimeout = 5000
                    readTimeout = 10000
                }
                val stream = conn?.inputStream ?: url.openStream()
                stream.use { ImageIO.read(it) }
            }

            if (image == null) return false

            val scaled = BufferedImage(targetWidth, targetHeight, BufferedImage.TYPE_INT_RGB)
            val g = scaled.createGraphics()
            try {
                g.color = Color.BLACK
                g.fillRect(0, 0, targetWidth, targetHeight)

                val scale = minOf(targetWidth.toDouble() / image.width, targetHeight.toDouble() / image.height)
                val sw = (image.width * scale).toInt()
                val sh = (image.height * scale).toInt()
                val ox = (targetWidth - sw) / 2
                val oy = (targetHeight - sh) / 2

                g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
                g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
                g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                g.drawImage(image, ox, oy, sw, sh, null)
            } finally {
                g.dispose()
            }

            for (y in 0 until targetHeight) {
                for (x in 0 until targetWidth) {
                    val rgb = scaled.getRGB(x, y)
                    val offset = (y * targetWidth + x) * 3
                    outBuffer[offset] = ((rgb shr 16) and 0xFF).toByte()
                    outBuffer[offset + 1] = ((rgb shr 8) and 0xFF).toByte()
                    outBuffer[offset + 2] = (rgb and 0xFF).toByte()
                }
            }
            true
        } catch (e: Exception) {
            logger.warn("Failed to load image from '${describeSource(urlStr)}' for screen '${screen.name}' (${e.javaClass.simpleName})")
            false
        }
    }

    @Volatile internal var hasViewers = false
        private set
    @Volatile internal var audienceChanged: (() -> Unit)? = null

    @Synchronized
    private fun getNearbyPlayers(): List<Player> {
        val now = System.nanoTime()
        if (audienceChecked == Long.MIN_VALUE || now - audienceChecked >= 250_000_000L) {
            val screenRadius = kotlin.math.hypot(cols.toDouble(), rows.toDouble()) * 0.5
            val previous = cachedAudience
            cachedAudience = PlayerAudience.nearby(
                screen.worldName, screen.centerX, screen.centerY, screen.centerZ, maxDistance.toDouble() + screenRadius)
            if (previous.isNotEmpty() && !stopped.get()) {
                val current = cachedAudience.mapTo(HashSet()) { it.uniqueId }
                for (player in previous) if (player.uniqueId !in current) {
                    mapRecipients.remove(player.uniqueId)
                    CompanionScreens.leave(anchor, player.uniqueId)
                }
            }
            audienceChecked = now
        }
        val viewers = cachedAudience.filter(PlayerAudience::canReceiveScreen)
        if (hasViewers != viewers.isNotEmpty()) {
            hasViewers = viewers.isNotEmpty()
            audienceChanged?.invoke()
        }
        return viewers
    }

    private data class Prepared(val timestampMs: Long, val raw: VideoDecodeBuffer.Frame?, val sent: Set<UUID>)

    /** Each delivery path owns its conversion buffer. SDR playlists already arrive in display format. */
    private inner class FrameRgb(private val bytes: Int, private val color: Deferred<VideoColorInfo>) {
        private var mapper: VideoToneMapper? = null
        private var converted: ByteArray? = null

        suspend fun pixels(raw: VideoDecodeBuffer.Frame): ByteArray {
            if (raw.pixels.size == bytes) return raw.pixels
            val output = converted ?: ByteArray(bytes).also { converted = it }
            val converter = mapper ?: VideoToneMapper(color.await().also { info ->
                if (info.transfer != VideoTransfer.SDR) {
                    logger.info("Screen '${screen.name}': tone mapping ${info.transfer} HDR to SDR")
                }
            }).also { mapper = it }
            converter.convert(raw.pixels, output)
            return output
        }
    }

    private inner class AdvanceDelivery(
        val version: Long,
        val size: CompanionResolution.Size,
        color: Deferred<VideoColorInfo>,
        startMs: Long,
        val ticket: Long?,
    ) {
        private val renderer = FrameRgb(size.width * size.height * 3, color)
        private val ramp = if (hasPlaylist) VideoLeadRamp(startMs) else null

        suspend fun prepare(raw: VideoDecodeBuffer.Frame): Prepared {
            val time = raw.timestampMs
            val normalFrame = Prepared(time, raw, emptySet())
            if (!adaptive) return normalFrame
            val viewers = getNearbyPlayers()
            val leads = viewers.filter(::canSendRgb).associateWith { CompanionScreens.lead(anchor, it, sync) }
            val lead = leads.values.maxOrNull() ?: 0
            // Only the original movie opening has a known first voice sequence.
            if (ramp != null && version == 1L && time == 0L && ticket != null && lead > 0) {
                preroll?.requestLead(ticket, lead)
            }
            val targetLead = ramp?.advance(time, lead) ?: lead.toLong()
            if (lead == 0) return normalFrame

            // Buffered clients share one encode. Each times presentation against its own audio.
            while (generation.get() == version) {
                awaitResume()
                val position = playbackPositionMs?.invoke()
                val timing = videoTiming?.invoke(time)
                val currentLead = when {
                    position == null -> if (timing != null && preroll?.openingMs() != null) timing.leadMs.toLong() else null
                    preroll?.waiting() == true -> null
                    else -> timing?.leadMs?.toLong() ?: (time - position)
                }
                if (currentLead == null) {
                    delay(10)
                    continue
                }
                if (position == null && time == 0L) {
                    // Only carry the lead we actually got before the startup deadline.
                    ramp?.prime(currentLead.coerceIn(0, lead.toLong()))
                    break
                }
                val remaining = currentLead - targetLead
                if (remaining <= 0) break
                delay(remaining.coerceAtMost(30))
            }
            val context = currentCoroutineContext()
            context.ensureActive()
            if (generation.get() != version) throw CancellationException("Playback replaced")
            val timing = videoTiming?.invoke(time) ?: return normalFrame
            if (timing.leadMs < -200) return normalFrame
            val target = renderer.pixels(raw)
            val recipients = leads.filterValues { it > 0 }.keys.toList()
            synchronized(this@VideoPlayer) {
                context.ensureActive()
                if (isPaused || stopped.get() || generation.get() != version ||
                    !ahead.send(target, recipients, size.width, size.height, timing)) return normalFrame
            }
            val retained = raw.takeUnless { recipients.size == viewers.size && recipients.all { CompanionScreens.subscribed(anchor, it) } }
            return Prepared(time, retained, recipients.filter { CompanionScreens.subscribed(anchor, it) }.mapTo(HashSet()) { it.uniqueId })
        }
    }

    @Synchronized
    private fun noViewers() {
        mapViewers.updatePlayers(emptyList())
        closeCompanionOutputs()
        previousViewers = emptySet()
    }

    @Synchronized
    private fun sliceAndSend(sourceFrame: ByteArray, players: List<Player>, width: Int = totalWidth, height: Int = totalHeight, sent: Set<UUID> = emptySet(), artwork: Artwork? = null) {
        if (stopped.get()) return
        if (players.isEmpty()) return noViewers()
        mapViewers.updatePlayers(players)
        val remaining = players.filterNot { it.uniqueId in sent }
        val capable = if (companionRgb) remaining.filter(::canSendRgb) else emptyList()
        val timing = if (isCurrentlyImage) null else videoTiming?.invoke(displayedPositionMs)
        val rgbDelivered = capable.isNotEmpty() && normal.send(sourceFrame, capable, width, height, timing, artwork)
        val mapPlayers = if (rgbDelivered) remaining.filterNot { CompanionScreens.subscribed(anchor, it) } else remaining
        if (mapPlayers.isEmpty()) {
            previousViewers = emptySet()
            return
        }
        mapPlayers.mapTo(mapRecipients) { it.uniqueId }
        val sessions = HashSet<PlayerAudience.ScreenSession>(mapPlayers.size)
        val (existingViewers, newViewers) = mapPlayers.partition { player ->
            val session = PlayerAudience.session(player) ?: return@partition false
            sessions.add(session)
            session in previousViewers
        }
        if (artwork?.mappedRevision == paletteRevision) {
            // The tiles already hold the full palette image. Only new levels need a copy.
            if (newViewers.isNotEmpty()) for (r in 0 until rows) for (c in 0 until cols) {
                val id = screen.mapIds.getOrNull(r)?.getOrNull(c) ?: continue
                val tile = tiles[r][c]
                sendMapTile(id, if (tile == null) blankTile else MapTileRegion(0, 0, 128, 128, tile.colors.copyOf()), newViewers)
            }
            previousViewers = sessions
            return
        }
        val currentDither = activeDither
        val previousStrength = currentDither?.strength ?: 0
        val effectiveStrength = if (configuredDitherStrength <= 0) {
            0
        } else if (adaptiveDithering) {
            val now = System.nanoTime()
            if (lastAdaptiveSwitchNanos != Long.MIN_VALUE && now - lastAdaptiveSwitchNanos < 1_000_000_000L) {
                previousStrength
            } else {
                val minDistance = mapPlayers.minOfOrNull { player ->
                    val v = PlayerAudience.viewer(player.uniqueId)
                    if (v != null) screen.distanceTo(v.x, v.y, v.z) else 0.0
                } ?: 0.0
                val target = OrderedMapDither.adaptiveStrength(
                    baseStrength = configuredDitherStrength,
                    distanceBlocks = minDistance,
                    previousStrength = previousStrength
                )
                if (target != previousStrength) lastAdaptiveSwitchNanos = now
                target
            }
        } else {
            configuredDitherStrength
        }
        // Do not invalidate RGB tiles on automatic distance changes: invalidating all tiles
        // forces a full-screen 16 KiB/tile packet burst that saturates the client's connection.
        val dither = if (effectiveStrength <= 0) {
            activeDither = null
            null
        } else if (currentDither == null || currentDither.strength != effectiveStrength || currentDither.mode != configuredDitherMode) {
            OrderedMapDither(effectiveStrength, configuredDitherMode).also { activeDither = it }
        } else {
            currentDither
        }
        val layout = mapLayout?.takeIf { it.sourceWidth == width && it.sourceHeight == height }
            ?: MapFrameLayout(width, height, cols, rows, parsedMapSizeLimit).also { mapLayout = it }
        val rawFrame = layout.scale(sourceFrame, mapScaler)
        for (r in 0 until rows) {
            val startY = r * 128
            for (c in 0 until cols) {
                val startX = c * 128
                val mapId = screen.mapIds.getOrNull(r)?.getOrNull(c) ?: continue
                if (!layout.contains(c, r)) {
                    val recipients = if (tiles[r][c] != null) mapPlayers else newViewers
                    tiles[r][c] = null
                    if (recipients.isNotEmpty()) sendMapTile(mapId, blankTile, recipients)
                    continue
                }
                val tile = tiles[r][c] ?: MapTile().also { tiles[r][c] = it }
                val tileBuffer = tile.colors
                val localX = startX - layout.left
                val localY = startY - layout.top
                val rgbChanged = tile.rgb.update(rawFrame, layout.width, localX, localY)
                if (rgbChanged) for (y in 0 until 128) {
                    val globalY = startY + y
                    val rowOffset = ((localY + y) * layout.width + localX) * 3
                    val tileRowOffset = y * 128
                    for (x in 0 until 128) {
                        val p = rowOffset + x * 3
                        val red = rawFrame[p].toInt() and 0xFF
                        val green = rawFrame[p + 1].toInt() and 0xFF
                        val blue = rawFrame[p + 2].toInt() and 0xFF
                        tileBuffer[tileRowOffset + x] = dither?.lookup(red, green, blue, startX + x, globalY)
                            ?: MapPaletteLookup.lookup(red, green, blue)
                    }

                }

                val changed = if (rgbChanged) tile.delta.update(tileBuffer) else null
                // New and returning viewers need a complete tile, even if nothing changed.
                if (newViewers.isNotEmpty()) {
                    val full = if (changed?.width == 128 && changed.height == 128) changed
                        else MapTileRegion(0, 0, 128, 128, tileBuffer.copyOf())
                    sendMapTile(mapId, full, newViewers)
                }
                if (changed != null && existingViewers.isNotEmpty()) sendMapTile(mapId, changed, existingViewers)
            }
        }
        previousViewers = sessions
        artwork?.mappedRevision = paletteRevision
    }

    private val downloadButton by lazy {
        companionLink(companionDownloadUrl)?.let { link ->
            Component.text("[ DOWNLOAD SCREEN COMPANION ]", NamedTextColor.AQUA)
                .decorate(TextDecoration.BOLD)
                .decorate(TextDecoration.UNDERLINED)
                .clickEvent(ClickEvent.openUrl(link))
        } ?: Component.empty()
    }

    private fun promptForCompanion(players: List<Player>) {
        val limit = parsedMapSizeLimit ?: return
        if (limit.columns >= cols && limit.rows >= rows) return
        for (player in players) {
            if (CompanionScreens.capable(player) || !promptedCompanionPlayers.add(player.uniqueId)) continue
            player.sendMessage(
                Component.text("\n=== SCREEN COMPANION RECOMMENDED ===\n", NamedTextColor.GOLD)
                    .decorate(TextDecoration.BOLD)
                    .append(Component.text(
                        "This screen is larger than the vanilla map display limit. " +
                            "You are seeing a reduced, letterboxed version.\n",
                        NamedTextColor.YELLOW
                    ))
                    .append(Component.text(
                        "Install the Fabric Screen Companion to view the complete screen at full size.\n",
                        NamedTextColor.WHITE
                    ))
                    .append(downloadButton)
                    .append(Component.text("\n", NamedTextColor.GRAY))
            )
        }
    }

    private fun sendMapTile(mapId: Int, region: MapTileRegion, viewers: List<Player>) {
        val packet = WrapperPlayServerMapData(
            mapId, 0.toByte(), false, false, emptyList(),
            region.width, region.height, region.x, region.y, region.colors
        )
        val playerManager = PacketEvents.getAPI().playerManager
        for (player in viewers) {
            if (PlayerAudience.canReceiveScreen(player))
                playerManager.sendPacketSilently(player, packet)
        }
    }

    // Separate encoders only when old and buffered companions watch together.
    private inner class CompanionOutput(val early: Boolean) {
        @Volatile private var active: H264StreamEncoder? = null
        var failed = false
        private val recipientsCache = FrameRecipients<Player> { CompanionScreens.subscribed(anchor, it) }
        private val fallbackScaler = RgbFrameScaler()
        private val rgbEncoder = CompanionFrameEncoder()
        private val fallbackRgbEncoder = CompanionFrameEncoder()

        fun send(sourceFrame: ByteArray, capable: List<Player>, width: Int, height: Int, timing: VideoTiming?, artwork: Artwork? = null): Boolean {
            try {
                if (companionCodec.equals("h264", true) && !isCurrentlyImage && !failed) {
                    var encoder = active
                    if (encoder == null || encoder.width != width || encoder.height != height || encoder.fps != fps) {
                        close()
                        // Independent frames let overloaded/returning clients recover immediately,
                        // rather than displaying only the once-per-second keyframes.
                        encoder = H264StreamEncoder(ffmpegPath, width, height, fps, companionBitrateKbps,
                            keyframeInterval = 1, output = ::sendH264)
                        active = encoder
                    }
                    if (encoder.submit(sourceFrame, timing)) return true
                    failed = true
                    close()
                    logger.warn("H.264 encoding unavailable, using JPEG for screen '${screen.name}'")
                }
                val jpeg = artwork?.jpeg ?: try { rgbEncoder.encode(sourceFrame, width, height, companionQuality) }
                catch (_: IllegalArgumentException) {
                    fallbackRgbEncoder.encode(
                        fallbackScaler.scale(sourceFrame, width, height, mapVideoSize.width, mapVideoSize.height),
                        mapVideoSize.width,
                        mapVideoSize.height,
                        companionQuality
                    )
                }
                if (artwork != null && artwork.jpeg == null) {
                    artwork.jpeg = jpeg
                    rgbEncoder.close()
                    fallbackRgbEncoder.close()
                }
                val recipients = recipientsCache.select(jpeg, capable, System.nanoTime())
                if (recipients.isNotEmpty()) CompanionScreens.frame(screen, jpeg, recipients, timing = timing, early = early)
                return true
            } catch (e: Exception) {
                failed = true
                close()
                logger.debug("RGB screen encoding failed; palette fallback remains available", e)
                return false
            }
        }

        private fun sendH264(encoder: H264StreamEncoder, number: Int, data: ByteArray, keyframe: Boolean, timing: VideoTiming?) {
            synchronized(this@VideoPlayer) {
                if (stopped.get() || active !== encoder || !isPlaying || isPaused) return
                val viewers = getNearbyPlayers().filter {
                    canSendRgb(it) &&
                        (adaptive && timing != null && timing.leadMs >= -200 && CompanionScreens.lead(anchor, it, sync) > 0) == early
                }
                if (viewers.isNotEmpty()) CompanionScreens.frame(screen, data, viewers, 1,
                    encoder.encodedWidth, encoder.encodedHeight, encoder.streamId, number, keyframe, timing, early)
            }
        }

        fun close() {
            val old = active
            active = null
            old?.close()
            rgbEncoder.close()
            fallbackRgbEncoder.close()
            recipientsCache.clear()
        }
    }

    @Synchronized private fun closeCompanionOutputs() { normal.close(); ahead.close() }

    @Synchronized
    fun clearScreen() = clearScreen(false)

    @Synchronized
    private fun clearScreen(onlyRecipients: Boolean) {
        audienceChecked = Long.MIN_VALUE
        mapViewers.update(emptyList())
        // Also release overrides held by clients that have already left viewing range.
        if (screen.flatMapIds.isEmpty()) return
        CompanionScreens.clear(anchor)
        if (onlyRecipients && mapRecipients.isEmpty()) return
        val players = getNearbyPlayers().filter { !onlyRecipients || it.uniqueId in mapRecipients }
        mapRecipients.clear()
        if (players.isEmpty()) return

        for (mapId in screen.flatMapIds) sendMapTile(mapId, blankTile, players)
    }

    companion object {
        private val blankTile by lazy {
            MapTileRegion(0, 0, 128, 128, ByteArray(128 * 128).also { MapPaletteLookup.fillBlank(it) })
        }

        internal fun isImageUrl(url: String): Boolean {
            if (url.isBlank()) return false
            val lower = url.lowercase(Locale.ROOT)
            return lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png") ||
                    lower.endsWith(".webp") || lower.endsWith(".bmp") || lower.endsWith(".gif") ||
                    lower.contains("/vi/") || lower.contains("ytimg.com") ||
                    lower.contains("googleusercontent.com") || lower.contains("ggpht.com")
        }

        internal fun chooseUserAgent(url: String, fallback: String = "Mozilla/5.0"): String = when {
            url.contains("c=TVHTML5") -> "Mozilla/5.0 (ChromiumStylePlatform) Cobalt/Version"
            url.contains("c=ANDROID") -> "com.google.android.youtube/19.09.37 (Linux; U; Android 11) gzip"
            else -> fallback
        }

        internal fun proxiedInputOptions(): List<String> = listOf(
            // Skip nearby MKV data by reading ahead rather than opening another HTTP range.
            "-short_seek_size", "1048576",
            "-reconnect", "1",
            "-reconnect_on_network_error", "1",
            "-reconnect_delay_max", "5"
        )

        internal fun decoderInputOptions(processors: Int = Runtime.getRuntime().availableProcessors()): List<String> =
            listOf(
                "-threads", processors.coerceIn(2, 12).toString(),
                "-flags2", "+fast",
                "-skip_loop_filter", "noref"
            )

        // Each raw frame must have exactly one showinfo timestamp. FFmpeg's default
        // output sync can duplicate frames after the filter, leaving no timestamp to read.
        internal fun rawVideoOutputOptions(): List<String> =
            listOf("-fps_mode", "passthrough", "-threads:v", "1", "-flush_packets", "1")

        internal fun videoFilter(fps: Int, width: Int, height: Int, trimMs: Long = 0): String {
            val trim = if (trimMs > 0) "trim=start=${trimMs}ms,setpts=PTS-STARTPTS," else ""
            val scale = "scale='min(iw,$width)':'min(ih,$height)':force_original_aspect_ratio=decrease,"
            val pad = "pad=w='max(iw,ceil(ih*$width/$height))':h='max(ih,ceil(iw*$height/$width))':x=(ow-iw)/2:y=(oh-ih)/2:color=black"
            return trim + "fps='if(gt(source_fps,0),min(source_fps,$fps),$fps)',$scale$pad,realtime"
        }

        internal fun shouldReportExit(exit: Int?, cancelled: Boolean, stopped: Boolean): Boolean =
            exit != null && exit != 0 && !cancelled && !stopped

        internal fun ffmpegDiagnostics(lines: Iterable<String>, source: String): String {
            val label = describeSource(source)
            return lines.joinToString("\n") { line ->
                cleanPlaybackDetail(if (source.isBlank()) line else line.replace(source, label))
            }.ifBlank { "(No stderr output)" }
        }

        internal fun describeSource(url: String): String = runCatching {
            val uri = URI(url)
            when {
                uri.host != null -> "${uri.scheme}://${uri.host}${uri.rawPath.orEmpty()}"
                uri.scheme == null || uri.scheme.equals("file", true) -> File(uri.rawPath.orEmpty()).name
                else -> "video source"
            }
        }.getOrDefault("video source")

        private val progressLine = Regex("[a-zA-Z0-9_]+=.*")
        private val logger = org.slf4j.LoggerFactory.getLogger("VideoPlayer")
        private val warnedNoFfmpeg = AtomicBoolean(false)
        fun isFFmpegAvailable(ffmpegPath: String): Boolean = FFmpegResolver.testExecutable(ffmpegPath)
        fun clearFFmpegCache() = FFmpegResolver.clearCache()
    }

    fun seek(positionMs: Long) {
        if (stopped.get() || (isCurrentlyImage && (sourceUrl == fallbackImageUrl || isImageUrl(sourceUrl)))) return
        restartPlayback(positionMs, primePaused = isPaused && preferPlaylist && preroll?.waiting() == true)
    }

    fun stop() {
        if (stopped.compareAndSet(false, true)) {
            playback.stop(onStopped)
            clearScreen(true)
        }
    }

    private fun readFully(input: InputStream, buffer: ByteArray): Boolean {
        var offset = 0
        while (offset < buffer.size) {
            val count = input.read(buffer, offset, buffer.size - offset)
            if (count < 0) return false
            offset += count
        }
        return true
    }

}

