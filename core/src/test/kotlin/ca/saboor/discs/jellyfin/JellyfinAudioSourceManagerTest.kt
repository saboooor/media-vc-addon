package ca.saboor.discs.jellyfin

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import su.plo.voice.lavaplayer.libs.com.sedmelluq.discord.lavaplayer.player.DefaultAudioPlayerManager
import su.plo.voice.lavaplayer.libs.com.sedmelluq.discord.lavaplayer.tools.FriendlyException
import su.plo.voice.lavaplayer.libs.com.sedmelluq.discord.lavaplayer.track.AudioReference
import su.plo.voice.lavaplayer.libs.com.sedmelluq.discord.lavaplayer.track.AudioTrack

class JellyfinAudioSourceManagerTest {
    @TempDir lateinit var folder: Path

    private fun wav(bytes: Int) = ByteBuffer.allocate(44 + bytes).order(ByteOrder.LITTLE_ENDIAN).apply {
        put("RIFF".toByteArray()); putInt(36 + bytes); put("WAVEfmt ".toByteArray()); putInt(16)
        putShort(1); putShort(1); putInt(8000); putInt(16000); putShort(2); putShort(16)
        put("data".toByteArray()); putInt(bytes)
    }.array()

    @Test fun `a stalled movie survives a temporary outage and reopens by timestamp without byte ranges`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val threads = Executors.newCachedThreadPool()
        server.executor = threads
        val release = CountDownLatch(1)
        val resumed = CountDownLatch(1)
        val requests = AtomicInteger()
        val retries = AtomicInteger()
        val range = AtomicReference<String?>()
        val wav = wav(8 * 16_000)
        server.createContext("/Audio/") { exchange ->
            val position = exchange.requestURI.rawQuery.substringAfter("startTimeTicks=").substringBefore('&').toLong()
            exchange.requestHeaders.getFirst("Range")?.let { range.set(it) }
            val playback = requests.incrementAndGet() == 2 // First request probes the container.
            // Two unavailable responses used to exhaust both container probes.
            if (position > 0 && retries.incrementAndGet() <= 2) {
                exchange.sendResponseHeaders(503, -1)
                exchange.close()
                return@createContext
            }
            exchange.responseHeaders.set("Content-Type", "audio/wav")
            exchange.sendResponseHeaders(200, wav.size.toLong())
            exchange.responseBody.use { out ->
                if (playback) {
                    out.write(wav, 0, 44 + 2 * 16_000)
                    out.flush()
                    release.await(10, TimeUnit.SECONDS)
                } else {
                    if (position in 1..20_000_000L) resumed.countDown()
                    out.write(wav)
                }
            }
        }
        server.start()
        val manager = DefaultAudioPlayerManager()
        val player = manager.createPlayer()
        val library = JellyfinLibrary(folder.resolve("movie.json"))
        val source = JellyfinAudioSourceManager(library)
        try {
            val session = JellyfinClient.Session("http://127.0.0.1:${server.address.port}/",
                "0123456789abcdef0123456789abcdef", "token", "device")
            val connection = library.connect(UUID.randomUUID(), session)
            val ref = library.grant(connection, JellyfinClient.Media(
                "abcdef0123456789abcdef0123456789", "Movie", "", "", 8_000, "Movie"))
            val track = source.loadItem(manager, AudioReference(ref, null)) as AudioTrack
            player.setFrameBufferDuration(JellyfinTranscodedTrack.BUFFER_MS)
            player.playTrack(track.makeClone())
            assertTrue(resumed.await(6, TimeUnit.SECONDS))
            assertTrue(retries.get() >= 3)
            assertNull(range.get())
        } finally {
            release.countDown()
            player.destroy()
            source.shutdown()
            manager.shutdown()
            server.stop(0)
            threads.shutdownNow()
        }
    }

    @Test fun `gateway retries are bounded and respect access errors and retry after`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val status = AtomicInteger()
        val requests = AtomicInteger()
        server.createContext("/Audio/") { exchange ->
            requests.incrementAndGet()
            val code = status.get()
            if (code == 503) exchange.responseHeaders.add("Retry-After", "30")
            exchange.sendResponseHeaders(code, -1)
            exchange.close()
        }
        server.start()
        val manager = DefaultAudioPlayerManager()
        val library = JellyfinLibrary(folder.resolve("retry.json"))
        val source = JellyfinAudioSourceManager(library)
        try {
            val session = JellyfinClient.Session("http://127.0.0.1:${server.address.port}/",
                "0123456789abcdef0123456789abcdef", "token", "device")
            val connection = library.connect(UUID.randomUUID(), session)
            val movie = library.grant(connection, JellyfinClient.Media(
                "abcdef0123456789abcdef0123456789", "Movie", "", "", 8_000, "Movie"))
            val audio = library.grant(connection, JellyfinClient.Media(
                "0123456789abcdef0123456789abcdef", "Audio", "", "", 8_000, "Audio"))
            for ((code, expected) in listOf(408 to 3, 502 to 3, 504 to 3, 503 to 1, 429 to 1, 403 to 1)) {
                status.set(code)
                requests.set(0)
                val ref = if (code == 403) audio else movie
                assertThrows(FriendlyException::class.java) {
                    source.loadItem(manager, AudioReference(ref, null))
                }
                assertEquals(expected, requests.get(), "HTTP $code")
            }
        } finally {
            source.shutdown()
            manager.shutdown()
            server.stop(0)
        }
    }

    @Test fun `registered disc tolerates slow stream startup and keeps authentication out of URLs`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val serverExecutor = Executors.newCachedThreadPool()
        server.executor = serverExecutor
        val authorization = AtomicReference<String?>()
        val requestedPath = AtomicReference<String?>()
        val rejectedSeek = AtomicReference<String?>()
        val wav = wav(16_000)
        server.createContext("/jellyfin/Audio/") { exchange ->
            // Exceed LavaPlayer's default three-second socket timeout.
            if (requestedPath.get() == null) Thread.sleep(3_500)
            val path = exchange.requestURI.toString()
            if (path.contains("container=mka") && path.contains("startTimeTicks=500000000")) {
                rejectedSeek.set(path)
                exchange.sendResponseHeaders(415, -1)
                exchange.close()
                return@createContext
            }
            authorization.set(exchange.requestHeaders.getFirst("Authorization"))
            requestedPath.set(exchange.requestURI.toString())
            exchange.responseHeaders.set("Content-Type", "audio/wav")
            exchange.sendResponseHeaders(200, wav.size.toLong())
            exchange.responseBody.use { it.write(wav) }; exchange.close()
        }
        server.createContext("/jellyfin/Videos/") { exchange ->
            authorization.set(exchange.requestHeaders.getFirst("Authorization"))
            requestedPath.set(exchange.requestURI.toString())
            exchange.responseHeaders.set("Content-Type", "audio/wav")
            exchange.sendResponseHeaders(200, wav.size.toLong())
            exchange.responseBody.use { it.write(wav) }; exchange.close()
        }
        server.start()
        val playerManager = DefaultAudioPlayerManager()
        val library = JellyfinLibrary(folder.resolve("jellyfin.json"))
        val source = JellyfinAudioSourceManager(library)
        try {
            val session = JellyfinClient.Session("http://127.0.0.1:${server.address.port}/jellyfin/",
                "0123456789abcdef0123456789abcdef", "private-token", "device")
            val connection = library.connect(UUID.randomUUID(), session)
            val ref = library.grant(connection, JellyfinClient.Media("abcdef0123456789abcdef0123456789", "Song", "", "", 1000))
            val track = source.loadItem(playerManager, AudioReference(ref, null)) as AudioTrack
            assertTrue(authorization.get()!!.contains("Token=\"private-token\""))
            assertTrue(requestedPath.get()!!.endsWith("/stream?static=true"))
            assertFalse(track.info.uri.contains("private-token"))
            assertFalse(track.identifier.contains("private-token"))
            assertNotNull(track.makeClone())
            assertTrue(track.isSeekable)
            assertEquals(1, source.backendCount)
            library.disconnect(connection.owner)
            assertEquals(0, source.backendCount)
            val restored = library.connect(connection.owner, session)
            assertNotNull(source.loadItem(playerManager, AudioReference(ref, null)))
            assertEquals(1, source.backendCount)
            val videoRef = library.grant(restored, JellyfinClient.Media(
                "abcdef0123456789abcdef0123456789", "Movie", "", "", 120_000, "Movie"))
            val video = source.loadItem(playerManager, AudioReference(videoRef, null)) as AudioTrack
            assertTrue(requestedPath.get()!!.contains("container=mka&audioCodec=opus"))
            assertTrue(requestedPath.get()!!.contains("audioChannels=2"))
            assertFalse(video.isSeekable)
            assertEquals(120_000L, video.duration)
            video.position = 0
            video.position = 50_000
            assertEquals(0L, video.position)
            val clone = video.makeClone()
            assertFalse(clone.isSeekable)
            assertEquals(120_000L, clone.duration)
            clone.position = 50_000
            assertEquals(0L, clone.position)
            val controls = ca.saboor.discs.PlaybackControls(initialVolume = 65)
            val player = playerManager.createPlayer()
            try {
                player.playTrack(video)
                controls.attach(player)
                assertTrue(controls.seekable)
                controls.togglePause()
                var videoSeek: Long? = null
                controls.onSeek = { videoSeek = it }
                controls.seekTo(50_000)
                assertEquals(50_000L, controls.position)
                assertEquals(50_000L, videoSeek)
                assertTrue(player.isPaused)
                assertEquals(65, player.volume)
                assertFalse(player.playingTrack.isSeekable) // Native byte seeking stays disabled.
                assertEquals(50_000L, player.playingTrack.makeClone().position)
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                var path: String? = null
                while (System.nanoTime() < deadline) {
                    val current = requestedPath.get()
                    if (current != null && current.contains("startTimeTicks=500000000")) {
                        path = current
                        break
                    }
                    Thread.sleep(20)
                }
                assertNotNull(path)
                assertNotNull(rejectedSeek.get())
                assertTrue(path!!.contains("container=mp3&audioCodec=mp3"))
                assertTrue(path.contains("startTimeTicks=500000000"))
                assertTrue(authorization.get()!!.contains("Token=\"private-token\""))
            } finally { controls.detach(player); player.destroy() }
            library.setTranscoding(connection.owner, false)
            val directVideo = source.loadItem(playerManager, AudioReference(videoRef, null)) as AudioTrack
            assertTrue(requestedPath.get()!!.startsWith("/jellyfin/Videos/"))
            assertTrue(requestedPath.get()!!.endsWith("/stream?static=true"))
            assertTrue(authorization.get()!!.contains("Token=\"private-token\""))
            assertFalse(directVideo is JellyfinTranscodedTrack)
            assertTrue(directVideo.isSeekable)
            assertNull(source.loadItem(playerManager, AudioReference("https://example.com/", null)))
            library.disconnect(connection.owner)
            assertThrows(JellyfinException::class.java) { source.loadItem(playerManager, AudioReference(ref, null)) }
        } finally {
            source.shutdown()
            playerManager.shutdown()
            server.stop(0)
            serverExecutor.shutdownNow()
        }
    }
}
