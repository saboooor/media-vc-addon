package ca.saboor.discs.screen

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import kotlinx.coroutines.*
import java.nio.file.Path

class VideoPlayerExitTest {
    @Test fun `paused startup waits and decoder closes its proxy before artwork playback`(@TempDir folder: Path) = runBlocking {
        org.junit.jupiter.api.Assumptions.assumeTrue(java.io.File("/bin/sh").canExecute())
        val captured = folder.resolve("input").toFile()
        val ffmpeg = folder.resolve("decoder").toFile()
        ffmpeg.writeText("""#!/bin/sh
for arg; do
  case "${'$'}arg" in http://127.0.0.1:*) echo "${'$'}arg" > '${captured.path}' ;; esac
done
exit 1
""")
        assertTrue(ffmpeg.setExecutable(true))
        val image = folder.resolve("cover.png").toFile()
        javax.imageio.ImageIO.write(java.awt.image.BufferedImage(1, 1, java.awt.image.BufferedImage.TYPE_INT_RGB), "png", image)
        val screen = Screen("test", "empty", "NORTH", 1, 1, emptyList(), listOf(listOf(27)))
        val gate = VideoPreroll()
        val player = VideoPlayer(screen, "http://example.invalid/video", ffmpegPath = ffmpeg.path,
            fallbackImageUrl = image.path, coroutineScope = this, onCompletion = {}, preroll = gate,
            hasFfmpeg = true, companionDownloadUrl = "")
        try {
            player.isPaused = true
            gate.begin(1L)
            player.start()
            withTimeout(5000) { while (!player.isPlaying) delay(10) }
            assertTrue(player.isPaused)
            assertFalse(captured.exists())
            player.isPaused = false
            withTimeout(5000) { while (!player.hasRenderedFrame) delay(10) }
            assertFalse(gate.waiting(2L))
            val proxy = java.net.URI(captured.readText().trim())
            assertTrue(player.isPlaying)
            assertThrows(java.net.ConnectException::class.java) {
                java.net.Socket(proxy.host, proxy.port).close()
            }
        } finally { player.stop() }
        Unit
    }

    @Test fun `unavailable playlist falls back once at the audio position without a double seek`(@TempDir folder: Path) = runBlocking {
        org.junit.jupiter.api.Assumptions.assumeTrue(java.io.File("/bin/sh").canExecute())
        val calls = folder.resolve("calls").toFile()
        val ffmpeg = folder.resolve("decoder").toFile()
        ffmpeg.writeText("#!/bin/sh\necho \"\$*\" >> '${calls.path}'\nexit 1\n")
        assertTrue(ffmpeg.setExecutable(true))
        val positions = mutableListOf<Long>()
        val done = CompletableDeferred<Unit>()
        val screen = Screen("test", "empty", "NORTH", 1, 1, emptyList(), listOf(listOf(27)))
        val player = VideoPlayer(screen, "http://example.invalid/main.m3u8?segmentContainer=ts",
            ffmpegPath = ffmpeg.path, coroutineScope = this, playbackPositionMs = { 95_121L }, durationMs = 96_121L,
            sourceUrlForSeek = { positions.add(it); "http://example.invalid/stream.mkv" },
            onCompletion = { done.complete(Unit) })
        try {
            player.start(94_580L)
            withTimeout(5000) { done.await() }
            assertEquals(listOf(95_121L), positions)
            val commands = calls.readLines()
            assertEquals(2, commands.size)
            assertTrue(commands.first().contains("-ss 95.121 "))
            assertTrue(commands.first().contains("-t 1000ms "))
            assertFalse(commands.last().contains("-ss "))
            assertFalse(commands.last().contains("-t "))
        } finally { player.stop() }
    }

    @Test fun `truncated movie stream is recovered but real endings remain finished`() {
        assertTrue(VideoPlayer.streamEndedEarly(6_420_000, 49_299))
        assertTrue(VideoPlayer.streamEndedEarly(6_420_000, 0))
        assertFalse(VideoPlayer.streamEndedEarly(6_420_000, 6_419_000))
        assertFalse(VideoPlayer.streamEndedEarly(6_420_000, 6_420_000))
        assertFalse(VideoPlayer.streamEndedEarly(0, 49_299))
    }

    @Test fun `repeated failures without progress stop after three retries`() {
        val recovery = VideoRecoveryPolicy()
        assertTrue(recovery.allow(0))
        assertTrue(recovery.allow(1_000))
        assertTrue(recovery.allow(2_000))
        assertFalse(recovery.allow(3_000))
    }

    @Test fun `long movies can recover later interruptions after making progress`() {
        val recovery = VideoRecoveryPolicy()
        repeat(120) {
            assertTrue(recovery.allow(50_000))
            assertEquals(1, recovery.attempts)
        }
    }

    @Test fun `seek and stop termination are not playback failures`() {
        assertFalse(VideoPlayer.shouldReportExit(137, cancelled = true, stopped = false))
        assertFalse(VideoPlayer.shouldReportExit(137, cancelled = false, stopped = true))
        assertFalse(VideoPlayer.shouldReportExit(null, cancelled = false, stopped = false))
        assertFalse(VideoPlayer.shouldReportExit(0, cancelled = false, stopped = false))
    }

    @Test fun `unexpected SIGKILL and decoder failures remain visible`() {
        assertTrue(VideoPlayer.shouldReportExit(137, cancelled = false, stopped = false))
        assertTrue(VideoPlayer.shouldReportExit(1, cancelled = false, stopped = false))
    }

    @Test fun `a nonstandard server hostname never exposes an image query or fragment`() {
        val description = VideoPlayer.describeSource("https://media_server/art.jpg?signature=private#private")
        assertFalse(description.contains("private"))
        assertFalse(description.contains("signature"))
    }

    @Test fun `media paths cannot insert line breaks in diagnostic messages`() {
        val description = VideoPlayer.describeSource("https://user:private@example.org/art%0Aimage.png?key=private")
        assertFalse(description.contains("private"))
        assertFalse(description.contains('\n'))
    }

    @Test fun `decoder diagnostics keep failure details but remove signed sources and proxy targets`() {
        val details = VideoPlayer.ffmpegDiagnostics(listOf(
            "Opening 'https://media.example/movie?sig=private'",
            "GET http://127.0.0.1:9001/fetch-example?u=https%3A%2F%2Fexample.org%3Fkey%3Dprivate",
            "HTTP error 403 Forbidden"
        ), "https://media.example/movie?sig=private")
        assertFalse(details.contains("private"))
        assertFalse(details.contains("fetch-example"))
        assertTrue(details.contains("403 Forbidden"))
        assertEquals(3, details.lines().size)
        assertEquals("(No stderr output)", VideoPlayer.ffmpegDiagnostics(emptyList(), ""))
        assertEquals("Failed movie.mp4", VideoPlayer.ffmpegDiagnostics(listOf("Failed /private/path/movie.mp4"),
            "/private/path/movie.mp4"))
    }

    @Test fun `source diagnostics omit signed query parameters`() {
        assertEquals("https://example.com/videoplayback", VideoPlayer.describeSource(
            "https://example.com/videoplayback?ip=127.0.0.1&sig=secret#fragment"))
    }
}
