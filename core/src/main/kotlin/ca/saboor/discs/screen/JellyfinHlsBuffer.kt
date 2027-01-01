package ca.saboor.discs.screen

import ca.saboor.discs.jellyfin.JellyfinClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.DataInputStream
import java.io.EOFException
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.SocketTimeoutException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors

/** Buffer a bounded window of compressed TS segments from the authenticated movie origin. */
internal class JellyfinHlsBuffer(
    source: URI,
    private val userAgent: String,
    private val authorization: String,
    rewrite: (String, MutableList<URI>) -> String,
) : AutoCloseable {
    // The fixed VOD playlist can be requested more than once. Never retain a
    // partial body or an index from a failed download.
    private val manifest by lazy {
        val text = download(source, playlist = true) ?: throw IOException("Jellyfin playlist too large")
        val segments = mutableListOf<URI>()
        rewrite(text.decodeToString(), segments).encodeToByteArray() to segments
    }
    val playlist get() = manifest.first
    val urls: List<URI> get() = manifest.second
    val closed get() = reader.isShutdown

    // One reader keeps Jellyfin's transcode requests in order and lets the
    // current segment use the full bandwidth of a slow connection.
    private val reader = Executors.newSingleThreadExecutor { task ->
        Thread(task, "disc-jellyfin-segments").apply { isDaemon = true }
    }
    private val window = mutableMapOf<Int, CompletableFuture<ByteArray?>>()
    private val timers = CoroutineScope(Dispatchers.IO)
    private var started = false // Only accessed by the segment reader.
    @Volatile private var readAhead = 2

    fun read(index: Int): ByteArray? {
        val request = synchronized(this) {
            val last = minOf(index + readAhead, urls.lastIndex)
            window.keys.removeIf { it !in index..last }
            for (number in index..last) {
                if (number in window) continue
                val pending = CompletableFuture.supplyAsync({ download(urls[number]) }, reader)
                window[number] = pending
                // A prefetch can exhaust its retries before FFmpeg asks for it. Let
                // the next read try again, but retain permanent HTTP rejections.
                pending.whenComplete { _, failure ->
                    if (failure?.cause is IOException) synchronized(this) { window.remove(number, pending) }
                }
            }
            window.getValue(index)
        }
        return request.get()
    }

    // A seek may leave just a fraction of the first segment. Wait for the
    // first prefetch without holding the decoder or retaining segment bytes.
    fun whenBuffered(release: () -> Unit) {
        val next = synchronized(this) { window[1] }
        if (next == null) release() else next.whenComplete { _, _ -> release() }
    }

    private fun download(uri: URI, playlist: Boolean = false): ByteArray? {
        val limit = if (playlist) MAX_PLAYLIST_BYTES else MAX_SEGMENT_BYTES
        val start = System.nanoTime()
        val request = HttpRequest.newBuilder(uri)
            .header("User-Agent", userAgent).header("Authorization", authorization)
        for (attempt in 1..3) {
            if (reader.isShutdown) throw InterruptedException()
            try {
                // Leave room for one retry within the audio startup gate. Fetching
                // the first TS can start a transcode, so give it twice as long.
                val timeout = when {
                    !playlist && started -> SEGMENT_TIME
                    attempt > 1 -> Duration.ofSeconds(25) // Preserve the cold start allowance.
                    playlist -> SEGMENT_TIME
                    else -> SEGMENT_TIME.multipliedBy(2)
                }
                val response = http.send(request.timeout(timeout).build(), HttpResponse.BodyHandlers.ofInputStream())
                ProgressStream(response.body()).use { body ->
                    val status = response.statusCode()
                    if (status != 200) {
                        if (status !in 500..599 && status != 408 && status != 429)
                            throw IllegalStateException("HTTP $status")
                        throw IOException("HTTP $status")
                    }
                    val length = response.headers().firstValueAsLong("Content-Length").orElse(-1)
                    // An unusually large segment uses the ordinary streaming proxy.
                    if (length > limit) return null
                    val data = if (length >= 0) ByteArray(length.toInt()).also { DataInputStream(body).readFully(it) }
                        else body.readNBytes(limit + 1)
                    if (data.size > limit) return null
                    if (data.isEmpty() || (!playlist && data.size % TS_PACKET_BYTES != 0))
                        throw EOFException("Incomplete Jellyfin response")
                    // Without Content-Length a clean disconnect may look like a
                    // shorter, live playlist. Only cache a complete movie.
                    if (playlist && length < 0 && data.decodeToString().lineSequence().none { it.trim() == "#EXT-X-ENDLIST" })
                        throw EOFException("Incomplete Jellyfin playlist")
                    if (!playlist) {
                        // Once a retry would consume an entire segment of playback,
                        // double the headroom for later stalls. Ignore cold startup.
                        if (started && System.nanoTime() - start >= SEGMENT_TIME.toNanos() / 2) readAhead = 4
                        started = true
                    }
                    return data
                }
            } catch (e: IOException) {
                if (reader.isShutdown || attempt == 3) throw e
                Thread.sleep(100L * attempt)
            }
        }
        return null
    }

    // HttpRequest.timeout ends at the headers for an InputStream response.
    // Measure inactivity so a slow but steadily arriving response can finish.
    private inner class ProgressStream(input: InputStream) : FilterInputStream(input) {
        @Volatile private var lastRead = System.nanoTime()
        @Volatile private var expired = false
        private val timer = timers.launch {
            var remaining = SEGMENT_TIME.toNanos()
            while (remaining > 0) {
                delay(remaining / 1_000_000 + 1)
                remaining = SEGMENT_TIME.toNanos() - (System.nanoTime() - lastRead)
            }
            expired = true
            runCatching { input.close() }
        }

        override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
            val count = super.read(bytes, offset, length)
            if (expired) throw SocketTimeoutException("Jellyfin response stalled")
            lastRead = System.nanoTime()
            return count
        }

        override fun close() {
            timer.cancel()
            super.close()
        }
    }

    @Synchronized
    override fun close() {
        timers.cancel()
        reader.shutdownNow()
        window.values.forEach { it.cancel(true) }
        window.clear()
    }

    private companion object {
        val SEGMENT_TIME: Duration = Duration.ofSeconds(JellyfinClient.VIDEO_SEGMENT_SECONDS.toLong())
        const val TS_PACKET_BYTES = 188
        const val MAX_SEGMENT_BYTES = 6 * 1024 * 1024
        const val MAX_PLAYLIST_BYTES = 16 * 1024 * 1024
        val http: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER).build()
    }
}
