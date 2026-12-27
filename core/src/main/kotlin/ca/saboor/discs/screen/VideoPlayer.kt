package ca.saboor.discs.screen

import ca.saboor.discs.utils.cleanPlaybackDetail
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.event.ClickEvent
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.format.TextDecoration
import org.bukkit.Bukkit
import org.bukkit.World
import org.bukkit.entity.Player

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

    @Volatile
    var isPlaying = false
        private set

    @Volatile
    var isPaused = false
        set(value) {
            if (field != value && isPlaying) {
                logger.info("Video on screen '${screen.name}' ${if (value) "paused" else "resumed"}")
            }
            if (value) closeH264()
            field = value
        }

    @Volatile
    private var isCurrentlyImage = false

    private val stopped = AtomicBoolean(false)
    @Volatile private var playbackJob: Job? = null
    private val playbackMutex = Mutex()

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
    private var mapCanvas = ByteArray(0)
    private val fallbackRgbEncoder = CompanionFrameEncoder()
    private val rows = screen.rows
    private val cols = screen.columns

    // Lazily allocated tile buffers for vanilla map viewers (128x128 = 16,384 bytes per frame)
    private val tileBuffers by lazy { Array(rows) { Array(cols) { ByteArray(16384) } } }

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
            for (row in rgbTiles) for (tile in row) tile.invalidate()
        }
    }

    @Synchronized
    fun updateDitherStrength(strength: Int) = updateDithering(strength)
    @Volatile private var h264Encoder: H264StreamEncoder? = null
    private var h264Failed = false
    private val rgbEncoder = CompanionFrameEncoder()
    private val tileDeltas = Array(rows) { Array(cols) { MapTileDelta() } }
    private val rgbTiles = Array(rows) { Array(cols) { RgbTileCache() } }
    private val companionAnchor = screen.flatMapIds.firstOrNull()
    private val companionRecipients = FrameRecipients<Player> { viewer ->
        companionAnchor != null && CompanionScreens.subscribed(companionAnchor, viewer)
    }
    private fun canSendRgb(player: Player) = companionAnchor != null && CompanionScreens.available(companionAnchor, player)
    private val promptedCompanionPlayers = ConcurrentHashMap.newKeySet<UUID>()
    private var audienceChecked = Long.MIN_VALUE
    private var cachedAudience: List<Player> = emptyList()
    private var previousViewers: Map<UUID, Player> = emptyMap()
    private val mapViewers = ScreenMapViewers(screen.flatMapIds)

    internal fun isDisplayingMap(viewerId: UUID, mapId: Int): Boolean =
        isPlaying && mapViewers.owns(viewerId, mapId)

    @Volatile var displayedPositionMs: Long = 0L
        private set

    fun start(startPositionMs: Long = 0L) {
        if (stopped.get()) return
        isPaused = false
        restartPlayback(startPositionMs)
    }

    private fun restartPlayback(positionMs: Long) {
        displayedPositionMs = positionMs.coerceAtLeast(0)
        coroutineScope.launch(Dispatchers.IO) {
            playbackMutex.withLock {
                closeH264()
                h264Failed = false
                val previous = playbackJob
                playbackJob = null
                previous?.cancel()
                process?.destroyForcibly() // Unblock a pending raw-frame read before joining.
                previous?.join()
                if (stopped.get()) return@withLock
                isPlaying = true
                isCurrentlyImage = false
                val next = coroutineScope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                    try {
                        var resumePositionMs = positionMs.coerceAtLeast(0)
                        val recovery = VideoRecoveryPolicy()
                        while (currentCoroutineContext().isActive && !stopped.get()) {
                            try {
                                runPlayback(resumePositionMs)
                                break
                            } catch (e: StalledPlayback) {
                                resumePositionMs = playbackPositionMs?.invoke()?.coerceAtLeast(0) ?: e.positionMs
                                if (!recovery.allow(e.decodedDurationMs)) {
                                    logger.error("Video for screen '${screen.name}' repeatedly failed to advance; stopping playback")
                                    break
                                }
                                logger.warn("Restarting interrupted video for screen '${screen.name}' at ${resumePositionMs}ms (${e.message}; attempt ${recovery.attempts}/3)")
                                delay(500L)
                            }
                        }
                    } finally {
                        if (playbackJob === currentCoroutineContext()[Job]) {
                            playbackJob = null
                            isPlaying = false
                            if (!stopped.get()) onCompletion?.invoke()
                        }
                    }
                }
                playbackJob = next
                if (stopped.get()) next.cancel() else next.start()
            }
        }
    }

    private suspend fun runPlayback(startPositionMs: Long) {
        if (sourceUrl.isBlank() && fallbackImageUrl.isNullOrBlank()) {
            clearScreen()
            return
        }

        val isImage = isImageUrl(sourceUrl)
        val hasFfmpeg = isFFmpegAvailable(ffmpegPath)

        logger.info("Screen '${screen.name}' playback check: source='${describeSource(sourceUrl)}', isImage=$isImage, hasFfmpeg=$hasFfmpeg, ffmpegPath='$ffmpegPath'")

        if (isImage || !hasFfmpeg) {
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
                clearScreen()
                return
            }
        }

        val isNetworkStream = sourceUrl.startsWith("http://") || sourceUrl.startsWith("https://")

        // Decode at the companion target only when a negotiated companion client is viewing;
        // otherwise decode at the capped map target to avoid unnecessary scaling and tone-mapping work.
        val usingHighResolution = companionRgb && getNearbyPlayers().any(::canSendRgb)
        val activeVideoSize = if (usingHighResolution) videoSize else mapVideoSize

        val effectiveStartMs = maxOf(startPositionMs, playbackPositionMs?.invoke() ?: 0L)
        val activeSourceUrl = sourceUrlForSeek?.invoke(effectiveStartMs) ?: sourceUrl
        // MP4 metadata can live after the media data, including on initial playback.
        // Keep every network input seekable so FFmpeg can probe the end and return
        // to the first packet without buffering the entire original-quality file.
        val seekProxy = if (isNetworkStream) VideoSeekProxy(
            activeSourceUrl,
            chooseUserAgent(activeSourceUrl),
            sourceAuthorization,
            sourceHeaders
        ) else null

        val outputSizeReady = CompletableDeferred<CompanionResolution.Size>()
        val colorInfoReady = CompletableDeferred<VideoColorInfo>()
        var toneMapper: VideoToneMapper? = null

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
            if (activeSourceUrl.contains(".m3u8", ignoreCase = true)) {
                command.addAll(listOf("-allowed_extensions", "ALL"))
            }
        }
        // Keep normal probing and decoder filtering for original Jellyfin files. Bounded
        // a two-frame handoff keeps reads separate from presentation without a deep queue.
        command.addAll(decoderInputOptions())
        command.add("-i")
        command.add(seekProxy?.url ?: activeSourceUrl)
        command.addAll(listOf("-map", "0:v:0", "-an", "-sn", "-dn"))
        command.addAll(listOf("-sws_flags", "fast_bilinear"))
        command.add("-vf")
        // Drop surplus source frames before scaling and padding.
        val audioClock = playbackPositionMs
        val frameTimes = Channel<Long>(Channel.UNLIMITED)
        val filter = videoFilter(fps, activeVideoSize.width, activeVideoSize.height, activeVideoSize.width != totalWidth || activeVideoSize.height != totalHeight)
        // With linked audio, pace by decoded frame timestamps rather than a second wall clock.
        command.add((if (audioClock != null) filter.removeSuffix(",realtime") else filter) + ",showinfo=checksum=0")
        // Raw RGB needs no frame-threaded encoder queue; flush each frame to the renderer.
        command.addAll(rawVideoOutputOptions())
        command.add("-f")
        command.add("rawvideo")
        command.add("-pix_fmt")
        command.add("rgb48le")
        command.add("pipe:1")

        logger.info("Starting FFmpeg video stream for screen '${screen.name}' at up to $fps FPS using $ffmpegPath")

        var proc: Process? = null
        val stderrLines = ConcurrentLinkedQueue<String>()
        var lastFrameTimestampMs = effectiveStartMs
        var framesRendered = 0L
        var framesDelivered = 0L
        val decodedFrames = AtomicLong()
        val firstDecodedAtNanos = AtomicLong()
        var lastLagWarning: Long? = null
        var watchdogJob: Job? = null
        var decoderJob: Job? = null
        // Allow initial container probing / keyframe seek up to 30s before the first frame arrives;
        // once decoding starts, enforce a 15s per-frame read timeout.
        val readMonitor = VideoReadMonitor(TimeUnit.SECONDS.toNanos(30))
        val renderMonitor = VideoReadMonitor(TimeUnit.SECONDS.toNanos(15))
        val renderWarning = AtomicBoolean(false)
        val stalled = AtomicBoolean(false)
        val waitingForPresentation = AtomicBoolean(false)
        val outputPositionUs = AtomicLong(0L)

        try {
            proc = ProcessBuilder(command).start()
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

            val input = proc.inputStream
            // Probing/decoder initialization may block before showinfo reports the first size.
            // Include that wait in recovery instead of leaving a silent black screen forever.
            readMonitor.beginRead(System.nanoTime())
            var decodeBuffer: VideoDecodeBuffer? = null
            watchdogJob = coroutineScope.launch(Dispatchers.IO) {
                while (isActive && proc.isAlive && !stopped.get()) {
                    delay(1000L)
                    if (renderMonitor.isStalled(System.nanoTime(), false) &&
                        renderWarning.compareAndSet(false, true)) {
                        logger.warn("Video frame rendering or packet delivery has blocked for 15 seconds " +
                            "on screen '${screen.name}'; frame delivery has not completed")
                    }
                    // When the decode-ahead buffer is full or presentation is waiting for audio sync,
                    // FFmpeg's stdout pipe is intentionally backpressured; do not count that as a decoder stall.
                    val intentionallyWaiting = isPaused || waitingForPresentation.get() || decodeBuffer?.waitingForBuffer == true
                    if (readMonitor.isStalled(System.nanoTime(), intentionallyWaiting) &&
                        stalled.compareAndSet(false, true)) {
                        val details = ffmpegDiagnostics(stderrLines, sourceUrl)
                        logger.warn("No video frame received for ${readMonitor.timeoutSeconds} seconds on screen '${screen.name}' " +
                            "(FFmpeg alive=${proc.isAlive}, position=${effectiveStartMs + outputPositionUs.get() / 1000}ms). " +
                            "Restarting decoder. Recent FFmpeg output:\n$details")
                        proc.destroyForcibly() // Coroutine cancellation alone cannot unblock InputStream.read.
                        break
                    }
                }
            }

            val outputSize = try { outputSizeReady.await() } finally { readMonitor.endRead() }
            if (stalled.get()) throw StalledPlayback(effectiveStartMs + outputPositionUs.get() / 1000)
            readMonitor.timeoutNanos = TimeUnit.SECONDS.toNanos(15)
            val frameSizeBytes = outputSize.width * outputSize.height * 3
            val rawFrameBuffer = ByteArray(frameSizeBytes)
            val buffer = VideoDecodeBuffer(frameSizeBytes * 2)
            logger.info("Screen '${screen.name}': using ${buffer.capacity} reusable frame buffers " +
                "(${buffer.capacity.toLong() * frameSizeBytes * 2 / 1024 / 1024} MiB)")
            decoderJob = coroutineScope.launch(Dispatchers.IO) {
                var first = true
                buffer.decode { pixels ->
                    readMonitor.beginRead(System.nanoTime())
                    try {
                        val ok = readFully(input, pixels)
                        if (stalled.get()) throw StalledPlayback(effectiveStartMs + outputPositionUs.get() / 1000)
                        if (!ok) null else {
                            val relativeMs = frameTimes.receiveCatching().getOrNull()
                                ?: throw IOException("Missing video frame timestamp")
                            decodedFrames.incrementAndGet()
                            if (first) {
                                firstDecodedAtNanos.set(System.nanoTime())
                                first = false
                                logger.info("Screen '${screen.name}': first decoded video frame (${outputSize.width}x${outputSize.height})")
                            }
                            effectiveStartMs + relativeMs
                        }
                    } finally { readMonitor.endRead() }
                }
            }

            for (frame in buffer.frames) {
                try {
                    while (isPaused && !stopped.get()) delay(20L)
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
                                if (isPaused) { delay(20L); continue }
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
                        when (VideoAudioSync.delivery(videoMs, audioMs) { buffer.hasQueuedFrames }) {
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
                        if (nearbyPlayers.isEmpty()) {
                            // Drain decoded frames to preserve timing, but do no color/render work.
                            sliceAndSend(rawFrameBuffer, nearbyPlayers, outputSize.width, outputSize.height)
                            continue
                        }
                        promptForCompanion(nearbyPlayers)
                        if (!usingHighResolution && companionRgb &&
                            (videoSize.width != totalWidth || videoSize.height != totalHeight) &&
                            nearbyPlayers.any(::canSendRgb)) {
                            restartPlayback(videoMs)
                            return
                        }

                        val mapper = toneMapper ?: VideoToneMapper(colorInfoReady.await().also { color ->
                            if (color.transfer != VideoTransfer.SDR) {
                                logger.info("Screen '${screen.name}': tone mapping ${color.transfer} HDR to SDR")
                            }
                        }).also { toneMapper = it }
                        mapper.convert(frame.pixels, rawFrameBuffer)
                        sliceAndSend(rawFrameBuffer, nearbyPlayers, outputSize.width, outputSize.height)
                        if (++framesDelivered == 1L) logger.info("Screen '${screen.name}': first video frame delivered " +
                            "to ${nearbyPlayers.size} viewer(s) at ${videoMs}ms (${outputSize.width}x${outputSize.height})")
                    } finally {
                        renderMonitor.endRead()
                    }
                } finally { buffer.release(frame) }
            }

            currentCoroutineContext().ensureActive()
            if (!stopped.get() && isNetworkStream && streamEndedEarly(durationMs, lastFrameTimestampMs)) {
                withTimeoutOrNull(2000L) { stderrJob?.join() }
                val details = ffmpegDiagnostics(stderrLines, sourceUrl)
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
                val err = ffmpegDiagnostics(stderrLines, sourceUrl)
                if (fallbackImageUrl != null) {
                    logger.warn("FFmpeg failed to produce video frames for screen '${screen.name}' (exit code: $exitCode). Stderr:\n$err\nFalling back to track artwork/thumbnail.")
                    isCurrentlyImage = true
                    renderImagePlayback(fallbackImageUrl)
                    return
                } else {
                    logger.warn("FFmpeg failed to produce video frames for screen '${screen.name}' (exit code: $exitCode). Stderr:\n$err")
                    clearScreen()
                    return
                }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            if (e is ResyncPlayback) throw e
            if (e is StalledPlayback) throw StalledPlayback(e.positionMs, e.message ?: "video interrupted",
                maxOf(e.decodedDurationMs, lastFrameTimestampMs - effectiveStartMs))
            if (!currentCoroutineContext().isActive || stopped.get()) return
            if (stalled.get()) throw StalledPlayback(lastFrameTimestampMs,
                decodedDurationMs = (lastFrameTimestampMs - effectiveStartMs).coerceAtLeast(0))
            if (e is java.io.IOException && (e.message?.contains("Cannot run program") == true || e.message?.contains("error: 2") == true || e.message?.contains("error: 13") == true)) {
                ffmpegCache[ffmpegPath] = false
                if (!warnedNoFfmpeg.getAndSet(true)) {
                    logger.warn("FFmpeg failed to execute: ${cleanPlaybackDetail(e.message.orEmpty())}. Video streaming is disabled; displaying track artwork/thumbnail instead.")
                }
                val fallback = if (isImage) sourceUrl else fallbackImageUrl
                if (fallback != null) {
                    isCurrentlyImage = true
                    renderImagePlayback(fallback)
                    return
                } else {
                    clearScreen()
                    return
                }
            } else if (isNetworkStream && e is IOException && streamEndedEarly(durationMs, lastFrameTimestampMs)) {
                logger.warn("Video input interrupted on screen '${screen.name}' at ${lastFrameTimestampMs}ms; reopening stream (${e.javaClass.simpleName})")
                throw StalledPlayback(lastFrameTimestampMs, "video input interrupted",
                    (lastFrameTimestampMs - effectiveStartMs).coerceAtLeast(0))
            } else if (e !is CancellationException && !stopped.get()) {
                logger.error("Error during video playback for screen '${screen.name}' (${e.javaClass.simpleName}): " +
                    cleanPlaybackDetail(e.message.orEmpty()) + e.stackTrace.joinToString("\n\tat ", prefix = "\n\tat "))
            }
        } finally {
            closeH264()
            watchdogJob?.cancel()
            decoderJob?.cancel()
            val p = proc
            if (p != null) {
                // Inspect the exit BEFORE cleanup kills a still-running process. A seek cancels
                // this job before terminating FFmpeg and must not look like an external failure.
                val exit = if (!p.isAlive) runCatching { p.exitValue() }.getOrNull() else null
                if (p.isAlive) p.destroyForcibly()
                if (!stalled.get() && shouldReportExit(exit, !currentCoroutineContext().isActive, stopped.get()) &&
                    framesRendered > 0L && stderrLines.isNotEmpty()) {
                    val details = ffmpegDiagnostics(stderrLines, sourceUrl)
                    logger.warn("FFmpeg exited with code $exit for screen '${screen.name}'. Log:\n$details")
                }
            }
            seekProxy?.close()
            if (process === proc) process = null
        }
    }

    private class StalledPlayback(val positionMs: Long, reason: String = "video frame read stalled",
        val decodedDurationMs: Long = 0L) : IOException(reason)
    private class ResyncPlayback(val positionMs: Long) : IOException("Video resynchronizing with audio")

    private suspend fun renderImagePlayback(imgUrl: String) {
        closeH264()
        val imgWidth = videoSize.width
        val imgHeight = videoSize.height
        val rawFrameBuffer = ByteArray(imgWidth * imgHeight * 3)
        val loaded = withContext(Dispatchers.IO) {
            loadAndScaleImage(imgUrl, imgWidth, imgHeight, rawFrameBuffer)
        }

        if (!loaded) {
            clearScreen()
            return
        }

        hasRenderedFrame = true
        val initialPlayers = getNearbyPlayers()
        sliceAndSend(rawFrameBuffer, initialPlayers, imgWidth, imgHeight)

        while (!stopped.get() && currentCoroutineContext().isActive) {
            delay(1000L)
            if (isPaused) continue
            val nearbyPlayers = getNearbyPlayers()
            sliceAndSend(rawFrameBuffer, nearbyPlayers, imgWidth, imgHeight)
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

    @Synchronized
    private fun getNearbyPlayers(): List<Player> {
        val now = System.nanoTime()
        if (audienceChecked == Long.MIN_VALUE || now - audienceChecked >= 250_000_000L) {
            val screenRadius = kotlin.math.hypot(cols.toDouble(), rows.toDouble()) * 0.5
            cachedAudience = ca.saboor.discs.utils.PlayerAudience.nearby(
                screen.worldName, screen.centerX, screen.centerY, screen.centerZ, maxDistance.toDouble() + screenRadius)
            if (companionRgb && companionAnchor != null) CompanionScreens.retainViewers(companionAnchor, cachedAudience)
            audienceChecked = now
        }
        return cachedAudience.filter(ca.saboor.discs.utils.PlayerAudience::canReceiveScreen)
    }

    @Synchronized
    private fun sliceAndSend(sourceFrame: ByteArray, players: List<Player>, width: Int = totalWidth, height: Int = totalHeight) {
        if (stopped.get()) return
        mapViewers.update(players.map { it.uniqueId })
        if (players.isEmpty()) {
            closeH264()
            previousViewers = emptyMap()
            companionRecipients.clear()
            return
        }
        var rgbDelivered = false

        val capable = if (companionRgb) players.filter(::canSendRgb) else emptyList()
        if (capable.isEmpty()) {
            // An idle encoder would report a stall when a slot becomes available again.
            closeH264()
            companionRecipients.clear()
        } else {
            try {
                if (companionCodec.equals("h264", true) && !isCurrentlyImage && !h264Failed) {
                    var encoder = h264Encoder
                    if (encoder == null || encoder.width != width || encoder.height != height || encoder.fps != fps) {
                        closeH264()
                        // Independent frames let overloaded/returning clients recover immediately,
                        // rather than displaying only the once-per-second keyframes.
                        encoder = H264StreamEncoder(ffmpegPath, width, height, fps, companionBitrateKbps,
                            keyframeInterval = 1, output = ::sendH264)
                        h264Encoder = encoder
                    }
                    if (encoder.submit(sourceFrame)) rgbDelivered = true
                    else { h264Failed = true; closeH264(); logger.warn("H.264 encoding unavailable; using JPEG for screen '${screen.name}'") }
                }
                if (!rgbDelivered) {
                    val jpeg = try { rgbEncoder.encode(sourceFrame, width, height, companionQuality) }
                    catch (_: IllegalArgumentException) {
                        fallbackRgbEncoder.encode(
                            mapScaler.scale(sourceFrame, width, height, totalWidth, totalHeight),
                            totalWidth,
                            totalHeight,
                            companionQuality
                        )
                    }
                    val recipients = companionRecipients.select(jpeg, capable, System.nanoTime())
                    if (recipients.isNotEmpty()) CompanionScreens.frame(screen, jpeg, recipients)
                    rgbDelivered = true
                }
            } catch (e: Exception) {
                h264Failed = true; closeH264()
                // A stale RGB texture would cover the palette fallback.
                companionAnchor?.let(CompanionScreens::clear)
                logger.debug("RGB screen encoding failed; palette fallback remains available", e)
            }
        }

        // An asynchronous encoder can lose the last slot to another screen before its first frame.
        val mapPlayers = if (rgbDelivered && companionAnchor != null) {
            players.filterNot { CompanionScreens.subscribed(companionAnchor, it) }
        } else players
        if (mapPlayers.isEmpty()) {
            previousViewers = emptyMap()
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
                    val v = ca.saboor.discs.utils.PlayerAudience.viewer(player.uniqueId)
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
        // Do not invalidate rgbTiles on automatic distance changes: invalidating all tiles
        // forces a full-screen 16 KiB/tile packet burst that saturates the client's connection.
        val dither = if (effectiveStrength <= 0) {
            activeDither = null
            null
        } else if (currentDither == null || currentDither.strength != effectiveStrength || currentDither.mode != configuredDitherMode) {
            OrderedMapDither(effectiveStrength, configuredDitherMode).also { activeDither = it }
        } else {
            currentDither
        }
        val rawFrame = mapFrame(sourceFrame, width, height)
        val (existingViewers, newViewers) = mapPlayers.partition { previousViewers[it.uniqueId] === it }
        for (r in 0 until rows) {
            val startY = r * 128
            for (c in 0 until cols) {
                val startX = c * 128
                val mapId = screen.mapIds.getOrNull(r)?.getOrNull(c) ?: continue
                val tileBuffer = tileBuffers[r][c]

                val rgbChanged = rgbTiles[r][c].update(rawFrame, totalWidth, startX, startY)
                if (rgbChanged) for (y in 0 until 128) {
                    val globalY = startY + y
                    val rowOffset = (globalY * totalWidth + startX) * 3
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

                val changed = if (rgbChanged) tileDeltas[r][c].update(tileBuffer) else null
                // New and returning viewers need a complete tile, even if nothing changed.
                if (newViewers.isNotEmpty()) {
                    val full = if (changed?.width == 128 && changed.height == 128) changed
                        else MapTileRegion(0, 0, 128, 128, tileBuffer.copyOf())
                    sendMapTile(mapId, full, newViewers)
                }
                if (changed != null && existingViewers.isNotEmpty()) sendMapTile(mapId, changed, existingViewers)
            }
        }
        previousViewers = mapPlayers.associateBy { it.uniqueId }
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
                    .append(
                        Component.text("[ DOWNLOAD SCREEN COMPANION ]", NamedTextColor.AQUA)
                            .decorate(TextDecoration.BOLD)
                            .decorate(TextDecoration.UNDERLINED)
                            .clickEvent(ClickEvent.openUrl(COMPANION_DOWNLOAD_URL))
                    )
                    .append(Component.text("\n", NamedTextColor.GRAY))
            )
        }
    }

    private fun mapFrame(sourceFrame: ByteArray, width: Int, height: Int): ByteArray {
        val limit = parsedMapSizeLimit ?: return mapScaler.scale(sourceFrame, width, height, totalWidth, totalHeight)
        val boxWidth = minOf(limit.columns, cols) * 128
        val boxHeight = minOf(limit.rows, rows) * 128
        val content = CompanionResolution.fitWithin(width, height, boxWidth, boxHeight)
        val scaled = mapScaler.scale(sourceFrame, width, height, content.width, content.height)
        if (mapCanvas.size != totalWidth * totalHeight * 3) mapCanvas = ByteArray(totalWidth * totalHeight * 3)
        java.util.Arrays.fill(mapCanvas, 0)
        val offsetX = (totalWidth - content.width) / 2
        val offsetY = (totalHeight - content.height) / 2
        for (y in 0 until content.height) {
            System.arraycopy(
                scaled, y * content.width * 3,
                mapCanvas, ((offsetY + y) * totalWidth + offsetX) * 3,
                content.width * 3
            )
        }
        return mapCanvas
    }

    private fun sendMapTile(mapId: Int, region: MapTileRegion, viewers: List<Player>) {
        val packet = WrapperPlayServerMapData(
            mapId, 0.toByte(), false, false, emptyList(),
            region.width, region.height, region.x, region.y, region.colors
        )
        val playerManager = PacketEvents.getAPI().playerManager
        for (player in viewers) {
            if (ca.saboor.discs.utils.PlayerAudience.canReceiveScreen(player))
                playerManager.sendPacketSilently(player, packet)
        }
    }

    @Synchronized
    private fun sendH264(encoder: H264StreamEncoder, number: Int, data: ByteArray, keyframe: Boolean) {
        if (stopped.get() || h264Encoder !== encoder || !isPlaying || isPaused) return
        val viewers = getNearbyPlayers().filter(::canSendRgb)
        if (viewers.isNotEmpty()) CompanionScreens.frame(screen, data, viewers, 1,
            encoder.encodedWidth, encoder.encodedHeight, encoder.streamId, number, keyframe)
    }

    private fun closeH264() { val old = h264Encoder; h264Encoder = null; old?.close() }

    @Synchronized
    fun clearScreen() {
        companionRecipients.clear()
        audienceChecked = Long.MIN_VALUE
        mapViewers.update(emptyList())
        // The companion releases the entire texture and all its tiles by anchor.
        companionAnchor?.let(CompanionScreens::clear)
        val players = getNearbyPlayers()
        if (players.isEmpty()) return

        val playerManager = PacketEvents.getAPI().playerManager
        val blankBuffer = ByteArray(16384)
        MapPaletteLookup.fillBlank(blankBuffer)

        for (r in 0 until rows) {
            for (c in 0 until cols) {
                val mapId = screen.mapIds.getOrNull(r)?.getOrNull(c) ?: continue
                val packet = WrapperPlayServerMapData(
                    mapId,
                    0.toByte(),
                    false,
                    false,
                    emptyList(),
                    128,
                    128,
                    0,
                    0,
                    blankBuffer
                )
                for (player in players) {
                    if (ca.saboor.discs.utils.PlayerAudience.canReceiveScreen(player))
                        playerManager.sendPacketSilently(player, packet)
                }
            }
        }
    }

    companion object {
        private const val COMPANION_DOWNLOAD_URL = "https://drive.proton.me/urls/B1Q1P4K464#y310qg8itvhl"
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

        internal fun videoFilter(fps: Int, width: Int, height: Int, preventUpscale: Boolean = false): String {
            val scale = if (preventUpscale) "scale='min(iw,$width)':'min(ih,$height)':force_original_aspect_ratio=decrease,"
                else "scale=$width:$height:force_original_aspect_ratio=decrease,"
            val pad = if (preventUpscale) "pad=w='max(iw,ceil(ih*$width/$height))':h='max(ih,ceil(iw*$height/$width))':x=(ow-iw)/2:y=(oh-ih)/2:color=black"
                else "pad=$width:$height:(ow-iw)/2:(oh-ih)/2:black"
            return "fps='if(gt(source_fps,0),min(source_fps,$fps),$fps)',$scale$pad,realtime"
        }

        internal fun streamEndedEarly(durationMs: Long, positionMs: Long): Boolean =
            durationMs > 0 && positionMs < durationMs - 2_000L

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
        private val ffmpegCache = ConcurrentHashMap<String, Boolean>()

        fun isFFmpegAvailable(ffmpegPath: String): Boolean {
            return ffmpegCache.computeIfAbsent(ffmpegPath) { path ->
                FFmpegResolver.testExecutable(path)
            }
        }

        fun clearFFmpegCache() {
            ffmpegCache.clear()
        }
    }

    fun seek(positionMs: Long) {
        if (stopped.get() || (isCurrentlyImage && isImageUrl(sourceUrl))) return
        restartPlayback(positionMs)
    }

    fun stop() {
        if (stopped.compareAndSet(false, true)) {
            isPlaying = false
            cleanup()
            clearScreen()
        }
    }

    private fun cleanup() {
        closeH264()
        isPlaying = false
        playbackJob?.cancel()
        process?.let {
            it.destroyForcibly()
            process = null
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

    private fun isImageUrl(url: String): Boolean {
        if (url.isBlank()) return false
        val lower = url.lowercase(Locale.ROOT)
        return lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png") ||
                lower.endsWith(".webp") || lower.endsWith(".bmp") || lower.endsWith(".gif") ||
                lower.contains("/vi/") || lower.contains("ytimg.com") ||
                lower.contains("googleusercontent.com") || lower.contains("ggpht.com")
    }
}

