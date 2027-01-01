package ca.saboor.discs.screen

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.URI
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class JellyfinHlsBufferTest {
    private fun movie(serve: (HttpExchange) -> Unit, test: (VideoSeekProxy) -> Unit) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val workers = Executors.newFixedThreadPool(3)
        server.executor = workers
        server.createContext("/") { exchange ->
            exchange.use {
                if (it.requestHeaders.getFirst("Authorization") != "MediaBrowser Token=\"test\"")
                    it.sendResponseHeaders(401, -1)
                else serve(it)
            }
        }
        server.start()
        try {
            VideoSeekProxy("http://127.0.0.1:${server.address.port}/main.m3u8", "player",
                "MediaBrowser Token=\"test\"", skipSegments = 0).use(test)
        } finally {
            server.stop(0)
            workers.shutdownNow()
        }
    }

    private fun HttpExchange.reply(content: ByteArray) {
        sendResponseHeaders(200, content.size.toLong())
        responseBody.write(content)
    }

    private val playlist = ("#EXTM3U\n" + (0..7).joinToString("") { "#EXTINF:3,\n$it.ts?session=private\n" } +
        "#EXT-X-ENDLIST\n").encodeToByteArray()

    @Test fun `retries stalled playlist headers and accepts complete chunked movies`() {
        val requests = AtomicInteger()
        val release = CountDownLatch(1)
        movie({ exchange ->
            if (requests.incrementAndGet() == 1) release.await(15, TimeUnit.SECONDS)
            else {
                exchange.sendResponseHeaders(200, 0)
                exchange.responseBody.write(playlist)
            }
        }) { proxy ->
            try {
                val response = URI(proxy.url).toURL().openConnection().apply { readTimeout = 7500 }
                val manifest = response.getInputStream().bufferedReader().use { it.readText() }
                assertTrue(manifest.trimEnd().endsWith("#EXT-X-ENDLIST"))
                assertEquals(2, requests.get())
            } finally { release.countDown() }
        }
    }

    @Test fun `a blocked first segment can recover inside the startup gate`() {
        val attempts = AtomicInteger()
        val release = CountDownLatch(1)
        val data = ByteArray(188)
        movie({ exchange ->
            when {
                exchange.requestURI.path == "/main.m3u8" -> exchange.reply(playlist)
                exchange.requestURI.path == "/0.ts" && attempts.incrementAndGet() == 1 ->
                    release.await(15, TimeUnit.SECONDS)
                else -> exchange.reply(data)
            }
        }) { proxy ->
            try {
                val first = URI(proxy.url).toURL().readText().lines().first { it.startsWith("http") }
                val response = URI(first).toURL().openConnection().apply { readTimeout = 9500 }
                assertArrayEquals(data, response.getInputStream().use { it.readBytes() })
                assertEquals(2, attempts.get())
            } finally { release.countDown() }
        }
    }

    @Test fun `retries a stalled playlist body and never caches an incomplete movie`() {
        val requests = AtomicInteger()
        val release = CountDownLatch(1)
        movie({ exchange ->
            when (requests.incrementAndGet()) {
                1 -> {
                    exchange.sendResponseHeaders(200, playlist.size.toLong())
                    exchange.responseBody.write(playlist, 0, 16)
                    exchange.responseBody.flush()
                    release.await(15, TimeUnit.SECONDS)
                }
                2 -> {
                    // A clean chunked response can still end in the middle of a movie.
                    exchange.sendResponseHeaders(200, 0)
                    exchange.responseBody.write(playlist, 0, playlist.size / 2)
                }
                else -> exchange.reply(playlist)
            }
        }) { proxy ->
            try {
                val url = URI(proxy.url).toURL()
                val response = url.openConnection().apply { readTimeout = 7500 }
                val manifest = response.getInputStream().bufferedReader().use { it.readText() }
                assertTrue(manifest.trimEnd().endsWith("#EXT-X-ENDLIST"))
                assertEquals(8, manifest.lineSequence().count { it.startsWith("http") })
                assertEquals(manifest, url.readText())
                assertEquals(3, requests.get())
            } finally { release.countDown() }
        }
    }

    @Test fun `retries short and temporarily unavailable segments before serving, reading only two ahead`() {
        val requests = LinkedBlockingQueue<String>()
        val first = AtomicInteger()
        val second = AtomicInteger()
        val segment = ByteArray(188) { 0x47 }
        movie({ exchange ->
            val path = exchange.requestURI.path
            requests.add(path)
            when {
                path == "/main.m3u8" -> exchange.reply(playlist)
                path == "/0.ts" && first.incrementAndGet() == 1 -> {
                    // A full TS packet is still a short read if Content-Length promised two.
                    exchange.responseHeaders.set("Connection", "close")
                    exchange.sendResponseHeaders(200, 376)
                    exchange.responseBody.write(segment)
                }
                path == "/1.ts" && second.incrementAndGet() == 1 -> exchange.sendResponseHeaders(503, -1)
                else -> exchange.reply(segment + segment)
            }
        }) { proxy ->
            val manifest = URI(proxy.url).toURL().readText()
            assertEquals(manifest, URI(proxy.url).toURL().readText())
            assertFalse(manifest.contains("private"))
            val parts = manifest.lines().filter { it.startsWith("http") }.map { URI(it).toURL() }
            assertArrayEquals(segment + segment, parts[0].readBytes())
            for (expected in listOf("/main.m3u8", "/0.ts", "/0.ts", "/1.ts", "/1.ts", "/2.ts"))
                assertEquals(expected, requests.poll(3, TimeUnit.SECONDS))
            assertNull(requests.poll(100, TimeUnit.MILLISECONDS))
            assertArrayEquals(segment + segment, parts[1].readBytes())
            assertEquals("/3.ts", requests.poll(3, TimeUnit.SECONDS))
        }
    }

    @Test fun `failed prefetch can recover on demand without retrying rejected requests`() {
        val failed = AtomicInteger()
        val denied = AtomicInteger()
        val advanced = CountDownLatch(1)
        val segment = ByteArray(188) { 0x47 }
        movie({ exchange ->
            when (exchange.requestURI.path) {
                "/main.m3u8" -> exchange.reply(playlist)
                "/1.ts" -> if (failed.incrementAndGet() <= 3) exchange.sendResponseHeaders(503, -1)
                    else exchange.reply(segment)
                "/2.ts" -> {
                    denied.incrementAndGet()
                    exchange.sendResponseHeaders(403, -1)
                    advanced.countDown()
                }
                else -> exchange.reply(segment)
            }
        }) { proxy ->
            val parts = URI(proxy.url).toURL().readText().lines().filter { it.startsWith("http") }
            assertArrayEquals(segment, URI(parts[0]).toURL().readBytes())
            assertTrue(advanced.await(3, TimeUnit.SECONDS))
            assertArrayEquals(segment, URI(parts[1]).toURL().readBytes())
            assertEquals(4, failed.get())
            repeat(2) {
                val request = URI(parts[2]).toURL().openConnection() as HttpURLConnection
                assertEquals(502, request.responseCode)
                request.disconnect()
            }
            assertEquals(1, denied.get())
        }
    }

    @Test fun `startup waits for the first prefetched segment but does not block decoding`() {
        val allowNext = CountDownLatch(1)
        val segment = ByteArray(188) { 0x47 }
        movie({ exchange ->
            when (exchange.requestURI.path) {
                "/main.m3u8" -> exchange.reply(playlist)
                "/1.ts" -> {
                    allowNext.await(5, TimeUnit.SECONDS)
                    exchange.reply(segment)
                }
                else -> exchange.reply(segment)
            }
        }) { proxy ->
            try {
                val parts = URI(proxy.url).toURL().readText().lines().filter { it.startsWith("http") }
                assertArrayEquals(segment, URI(parts[0]).toURL().readBytes())
                val ready = CompletableFuture<Unit>()
                proxy.whenBuffered { ready.complete(Unit) }
                assertFalse(ready.isDone)
                allowNext.countDown()
                ready.get(2, TimeUnit.SECONDS)
                assertArrayEquals(segment, URI(parts[1]).toURL().readBytes())
                val again = CompletableFuture<Unit>()
                proxy.whenBuffered { again.complete(Unit) }
                assertTrue(again.isDone)
            } finally { allowNext.countDown() }
        }
    }

    @Test fun `stalled bodies and headers retry before returning incomplete video`() {
        val blocked = CountDownLatch(1)
        val bodies = AtomicInteger()
        val headers = AtomicInteger()
        val prefetched = LinkedBlockingQueue<String>()
        val data = ByteArray(376) { 0x47 }
        movie({ exchange ->
            when (exchange.requestURI.path) {
                "/main.m3u8" -> exchange.reply(playlist)
                "/1.ts" -> if (bodies.incrementAndGet() == 1) {
                    // Even a whole TS packet is unusable when a chunked response stalls.
                    exchange.sendResponseHeaders(200, 0)
                    exchange.responseBody.write(data, 0, 188)
                    exchange.responseBody.flush()
                    blocked.await(15, TimeUnit.SECONDS)
                } else exchange.reply(data)
                "/2.ts" -> if (headers.incrementAndGet() == 1) {
                    blocked.await(15, TimeUnit.SECONDS)
                } else exchange.reply(data)
                else -> {
                    prefetched.add(exchange.requestURI.path)
                    exchange.reply(data)
                }
            }
        }) { proxy ->
            try {
                val parts = URI(proxy.url).toURL().readText().lines().filter { it.startsWith("http") }
                for (url in parts.take(3)) {
                    val response = URI(url).toURL().openConnection().apply { readTimeout = 7500 }
                    assertArrayEquals(data, response.getInputStream().use { it.readBytes() })
                }
                assertEquals(2, bodies.get())
                assertEquals(2, headers.get())
                // Slow reads expand the window to four ahead of segment 2 and no further.
                for (number in listOf(0, 3, 4, 5, 6)) {
                    assertEquals("/$number.ts", prefetched.poll(2, TimeUnit.SECONDS))
                }
                assertNull(prefetched.poll(100, TimeUnit.MILLISECONDS))
            } finally { blocked.countDown() }
        }
    }

    @Test fun `segment redirects cannot forward credentials`() {
        val redirected = AtomicInteger()
        movie({ exchange ->
            when (exchange.requestURI.path) {
                "/main.m3u8" -> exchange.reply(playlist)
                "/0.ts" -> {
                    exchange.responseHeaders.set("Location", "/forbidden")
                    exchange.sendResponseHeaders(302, -1)
                }
                "/forbidden" -> redirected.incrementAndGet()
                else -> exchange.reply(ByteArray(188))
            }
        }) { proxy ->
            val first = URI(proxy.url).toURL().readText().lines().first { it.startsWith("http") }
            val request = URI(first).toURL().openConnection() as HttpURLConnection
            assertEquals(502, request.responseCode)
            request.disconnect()
            assertEquals(0, redirected.get())
        }
    }

    @Test fun `closing playback releases a segment request even when its body is blocked`() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        movie({ exchange ->
            if (exchange.requestURI.path == "/main.m3u8") exchange.reply(playlist)
            else {
                exchange.sendResponseHeaders(200, 376)
                exchange.responseBody.write(ByteArray(188))
                exchange.responseBody.flush()
                started.countDown()
                release.await(10, TimeUnit.SECONDS)
            }
        }) { proxy ->
            try {
                val first = URI(proxy.url).toURL().readText().lines().first { it.startsWith("http") }
                val response = CompletableFuture.runAsync { runCatching { URI(first).toURL().readBytes() } }
                assertTrue(started.await(3, TimeUnit.SECONDS))
                CompletableFuture.runAsync { proxy.close() }.get(2, TimeUnit.SECONDS)
                response.get(2, TimeUnit.SECONDS)
            } finally { release.countDown() }
        }
    }
}
