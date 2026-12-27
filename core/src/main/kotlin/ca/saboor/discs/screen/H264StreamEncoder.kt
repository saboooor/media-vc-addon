package ca.saboor.discs.screen

import java.io.DataInputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** tee writes the framecrc record first, then exactly this many Annex B bytes.
 * Never infer frame boundaries from pipe reads or wait for the next picture. */
internal object H264Packet {
    fun length(line: String): Int {
        val size = line.split(',', limit = 6).getOrNull(4)?.trim()?.toIntOrNull()
            ?: throw IllegalArgumentException("Missing H.264 packet length")
        require(size in 1..ScreenFramePackets.MAX_BYTES) { "Invalid H.264 packet length" }
        return size
    }

    fun keyframe(data: ByteArray): Boolean {
        for (i in 3 until data.size) {
            if (data[i - 1].toInt() != 1 || data[i - 2].toInt() != 0 || data[i - 3].toInt() != 0) continue
            when (data[i].toInt() and 31) {
                5 -> return true
                1 -> return false
            }
        }
        error("Missing H.264 video slice")
    }
}

/** Native low-latency encoder with three reusable input buffers and one pending raw frame. */
internal class H264StreamEncoder(
    ffmpeg: String, val width: Int, val height: Int, val fps: Int, bitrateKbps: Int,
    keyframeInterval: Int = fps,
    private val output: (H264StreamEncoder, Int, ByteArray, Boolean, VideoTiming?) -> Unit,
) : AutoCloseable {
    val streamId = streams.incrementAndGet()
    val encodedWidth = (width + 1) and -2
    val encodedHeight = (height + 1) and -2
    private val pool = ArrayBlockingQueue<ByteArray>(3)
    private data class Raw(val rgb: ByteArray, val timing: VideoTiming?, val first: Boolean)
    private data class Stamp(val timing: VideoTiming?)
    private val progress = H264OutputMonitor(TimeUnit.SECONDS.toNanos(3))
    // Keep the startup picture and only the newest following picture during a burst.
    private val pending = LinkedBlockingDeque<Raw>(2)
    private var first = true
    // FFmpeg emits in input order (no B frames). Only stamp frames actually written.
    private val submitted = ArrayBlockingQueue<Stamp>(32)
    @Volatile private var closed = false
    @Volatile var failed = false
        private set
    private val process: Process
    init {
        repeat(3) { pool.add(ByteArray(width * height * 3)) }
        val rate = bitrateKbps.coerceIn(256, 20000)
        val keyInterval = keyframeInterval.coerceIn(1, fps.coerceAtLeast(1))
        val encodeThreads = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)
        process = FFmpegResolver.start(ProcessBuilder(ffmpeg, "-hide_banner", "-loglevel", "error", "-f", "rawvideo",
            "-pix_fmt", "rgb24", "-s", "${width}x$height", "-r", fps.toString(), "-fpsprobesize", "0", "-i", "pipe:0",
            "-an", "-vf", "pad=ceil(iw/2)*2:ceil(ih/2)*2", "-c:v", "libx264", "-preset", "ultrafast",
            "-tune", "zerolatency", "-profile:v", "baseline", "-pix_fmt", "yuv420p", "-threads", encodeThreads.toString(),
            "-crf", "23", "-maxrate", "${rate}k", "-bufsize", "${rate / 4}k",
            "-x264-params", "aud=1:repeat-headers=1:keyint=$keyInterval:min-keyint=$keyInterval:scenecut=0:bframes=0:ref=1:sliced-threads=1",
            "-map", "0:v:0", "-f", "tee",
            "[f=framecrc:flush_packets=1]pipe:2|[f=h264:flush_packets=1]pipe:1"))
        thread(isDaemon = true, name = "vcb-h264-input") {
            try {
                process.outputStream.use { sink ->
                    while (!closed) {
                        val raw = pending.poll(250, TimeUnit.MILLISECONDS) ?: continue
                        try {
                            submitted.add(Stamp(raw.timing))
                            sink.write(raw.rgb)
                            sink.flush()
                        } finally { pool.offer(raw.rgb) }
                    }
                }
            } catch (_: Exception) { if (!closed) failed = true }
            finally { close() }
        }
        thread(isDaemon = true, name = "vcb-h264-output") {
            var number = 0
            try {
                DataInputStream(process.inputStream.buffered()).use { input ->
                    process.errorStream.bufferedReader().useLines { lines ->
                        for (line in lines) {
                            if (closed) break
                            if (line.startsWith('#') || line.isBlank()) continue
                            val data = ByteArray(H264Packet.length(line))
                            input.readFully(data)
                            val stamp = submitted.remove()
                            progress.onOutput(System.nanoTime())
                            if (!closed) output(this, number++, data, H264Packet.keyframe(data), stamp.timing)
                        }
                    }
                }
            } catch (_: Exception) { if (!closed) failed = true }
            finally { if (!closed) failed = true; close() }
        }
    }
    @Synchronized fun submit(rgb: ByteArray, timing: VideoTiming? = null): Boolean {
        if (closed || failed || !process.isAlive) return false
        if (progress.stalledOnInput(System.nanoTime())) {
            failed = true
            close()
            return false
        }
        val replaced = if (pending.peekLast()?.first == false) pending.pollLast() else null
        val target = replaced?.rgb ?: pool.poll() ?: return true
        rgb.copyInto(target)
        pending.addLast(Raw(target, timing, first))
        first = false
        return true
    }
    override fun close() { closed = true; process.destroyForcibly(); pending.clear(); pool.clear() }
    companion object { private val streams = AtomicInteger() }
}

/** Only expect output while the source is supplying frames. The encoder can stay idle during buffering. */
internal class H264OutputMonitor(private val timeoutNanos: Long) {
    @Volatile private var lastProgress = 0L
    private var lastInput = 0L
    private var started = false

    fun onOutput(now: Long) { lastProgress = now }

    // Called by the serialized submit path. Output arrives on the pipe reader thread.
    fun stalledOnInput(now: Long): Boolean {
        if (!started || now - lastInput >= timeoutNanos) {
            started = true
            lastProgress = now
        }
        lastInput = now
        return now - lastProgress > timeoutNanos
    }
}
