package ca.saboor.discs.screen

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

private const val PIPE_BUFFER_BYTES = 16 * 1024

/** Splits Annex B access units at AUD boundaries, independent of pipe read boundaries. */
internal class H264AccessUnits(private val emit: (ByteArray, Boolean) -> Unit) {
    private companion object {
        const val MAX_FRAME_BYTES = 4 * 1024 * 1024
        val START_CODE = byteArrayOf(0, 0, 0, 1)
        // Recognizing the next AUD needs the start code and one NAL header byte.
        val MAX_BUFFER_BYTES = MAX_FRAME_BYTES + START_CODE.size + 1
    }

    // Only the pipe reader writes this buffer. Each consumer gets its own completed picture.
    private var bytes = ByteArray(PIPE_BUFFER_BYTES)
    private var size = 0
    private var zeros = 0
    private var header = false
    private var prefix = 0
    private var idr = false

    fun accept(value: Int) {
        val b = value and 255
        if (size == bytes.size) {
            require(size < MAX_BUFFER_BYTES) { "Oversized H.264 access unit" }
            bytes = bytes.copyOf(if (size >= MAX_FRAME_BYTES / 2) MAX_BUFFER_BYTES else size * 2)
        }
        bytes[size++] = b.toByte()
        if (header) {
            if (b and 31 == 9) {
                emitPicture(size - prefix - 1)
                START_CODE.copyInto(bytes)
                size = START_CODE.size
                bytes[size++] = b.toByte()
                idr = false
            } else if (b and 31 == 5) idr = true
            header = false
        }
        if (b == 1 && zeros >= 2) { header = true; prefix = if (zeros >= 3) 4 else 3 }
        zeros = if (b == 0) zeros + 1 else 0
    }

    private fun emitPicture(length: Int) {
        if (length == 0) return
        require(length <= MAX_FRAME_BYTES) { "Oversized H.264 access unit" }
        emit(bytes.copyOf(length), idr)
    }

    fun finish() {
        emitPicture(size)
        size = 0
        zeros = 0
        header = false
        idr = false
    }
}

/** Native low-latency encoder with three reusable input buffers and one pending raw frame. */
internal class H264StreamEncoder(
    ffmpeg: String, val width: Int, val height: Int, val fps: Int, bitrateKbps: Int,
    keyframeInterval: Int = fps,
    private val output: (H264StreamEncoder, Int, ByteArray, Boolean) -> Unit,
) : AutoCloseable {
    val streamId = streams.incrementAndGet()
    val encodedWidth = (width + 1) and -2
    val encodedHeight = (height + 1) and -2
    private val pool = ArrayBlockingQueue<ByteArray>(3)
    private val pending = ArrayBlockingQueue<ByteArray>(1)
    private val progress = H264OutputMonitor(TimeUnit.SECONDS.toNanos(3))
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
            "-pix_fmt", "rgb24", "-s", "${width}x$height", "-r", fps.toString(), "-i", "pipe:0",
            "-an", "-vf", "pad=ceil(iw/2)*2:ceil(ih/2)*2", "-c:v", "libx264", "-preset", "ultrafast",
            "-tune", "zerolatency", "-profile:v", "baseline", "-pix_fmt", "yuv420p", "-threads", encodeThreads.toString(),
            "-crf", "23", "-maxrate", "${rate}k", "-bufsize", "${rate / 4}k",
            "-x264-params", "aud=1:repeat-headers=1:keyint=$keyInterval:min-keyint=$keyInterval:scenecut=0:bframes=0:ref=1:sliced-threads=1",
            "-flush_packets", "1", "-f", "h264", "pipe:1")
            .redirectError(ProcessBuilder.Redirect.DISCARD))
        thread(isDaemon = true, name = "vcb-h264-input") {
            try {
                process.outputStream.use { sink ->
                    while (!closed) {
                        val raw = pending.poll(250, TimeUnit.MILLISECONDS) ?: continue
                        try { sink.write(raw); sink.flush() } finally { pool.offer(raw) }
                    }
                }
            } catch (_: Exception) { if (!closed) failed = true }
            finally { close() }
        }
        thread(isDaemon = true, name = "vcb-h264-output") {
            var number = 0
            val parser = H264AccessUnits { data, key ->
                progress.onOutput(System.nanoTime())
                if (!closed) output(this, number++, data, key)
            }
            try {
                process.inputStream.use { input ->
                    val buffer = ByteArray(PIPE_BUFFER_BYTES)
                    while (!closed) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        for (i in 0 until count) parser.accept(buffer[i].toInt())
                    }
                }
            } catch (_: Exception) { if (!closed) failed = true }
            finally { if (!closed) failed = true; close() }
        }
    }
    @Synchronized fun submit(rgb: ByteArray): Boolean {
        if (closed || failed || !process.isAlive) return false
        if (progress.stalledOnInput(System.nanoTime())) {
            failed = true
            close()
            return false
        }
        val target = pool.poll() ?: pending.poll() ?: return true // Encoder busy: skip a raw frame, never an encoded dependency.
        rgb.copyInto(target)
        if (!pending.offer(target)) { pending.poll()?.let { pool.offer(it) }; if (!pending.offer(target)) pool.offer(target) }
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
