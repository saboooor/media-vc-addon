package ca.saboor.discs.screen

import ca.saboor.discs.PlaybackRecoveryPolicy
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

    @Test fun `a watched Jellyfin seek can buffer during pause without presenting a frame`(@TempDir folder: Path) = runBlocking {
        org.junit.jupiter.api.Assumptions.assumeTrue(java.io.File("/bin/sh").canExecute())
        val ffmpeg = folder.resolve("decoder").toFile()
        ffmpeg.writeText("""#!/bin/sh
echo "showinfo s:2x2 pts_time:0" >&2
head -c 12 /dev/zero
""")
        assertTrue(ffmpeg.setExecutable(true))
        val screen = Screen("test", "empty", "NORTH", 1, 1, emptyList(), listOf(listOf(27)))
        val gate = VideoPreroll()
        val done = CompletableDeferred<Unit>()
        val player = VideoPlayer(screen, "http://example.invalid/main.m3u8?segmentContainer=ts",
            ffmpegPath = ffmpeg.path, coroutineScope = this, preroll = gate,
            playbackPositionMs = { if (gate.waiting()) null else 3250L },
            sourceUrlForSeek = { error("Expected HLS") }, onCompletion = { done.complete(Unit) })
        try {
            player.start(0, initiallyPaused = true)
            gate.begin()
            player.seek(3250L)
            withTimeout(5000) { while (gate.waiting()) delay(10) }
            assertTrue(player.isPaused)
            assertFalse(player.hasRenderedFrame)
            assertFalse(done.isCompleted)
            player.isPaused = false
            withTimeout(5000) { done.await() }
            assertTrue(player.hasRenderedFrame)
            assertEquals(3250L, player.displayedPositionMs)
        } finally { player.stop() }
    }

    @Test fun `failed playlist falls back at the audio position and recovers when MKV truncates`(@TempDir folder: Path) = runBlocking {
        org.junit.jupiter.api.Assumptions.assumeTrue(java.io.File("/bin/sh").canExecute())
        val calls = folder.resolve("calls").toFile()
        val ffmpeg = folder.resolve("decoder").toFile()
        // Fail HLS, end the MKV after one second, then finish on HLS.
        ffmpeg.writeText("""#!/bin/sh
echo "${'$'}*" >> '${calls.path}'
case $(wc -l < '${calls.path}') in
  2) pts=1; bytes=24 ;;
  3) pts=3; bytes=12 ;;
  *) exit 1 ;;
esac
echo "showinfo s:2x2 pts_time:${'$'}pts" >&2
head -c "${'$'}bytes" /dev/zero
""")
        assertTrue(ffmpeg.setExecutable(true))
        val positions = mutableListOf<Long>()
        val done = CompletableDeferred<Unit>()
        val screen = Screen("test", "empty", "NORTH", 1, 1, emptyList(), listOf(listOf(27)))
        val player = VideoPlayer(screen, "http://example.invalid/main.m3u8?segmentContainer=ts",
            ffmpegPath = ffmpeg.path, coroutineScope = this, durationMs = 99_121L,
            sourceUrlForSeek = { positions.add(it); "http://example.invalid/stream.mkv" },
            onCompletion = { done.complete(Unit) })
        try {
            player.start(95_121L)
            withTimeout(5000) { done.await() }
            assertEquals(listOf(95_121L), positions)
            val commands = calls.readLines()
            assertEquals(3, commands.size)
            assertFalse(commands.first().contains("-ss "))
            assertTrue(commands.first().contains("-http_multiple 0 "))
            assertTrue(commands.first().contains("-pix_fmt rgb24 "))
            assertTrue(commands[1].contains("-pix_fmt rgb48le "))
            assertTrue(commands.last().contains("-pix_fmt rgb24 "))
            assertTrue(commands.first().contains("trim=start=2121ms,setpts=PTS-STARTPTS,"))
            assertTrue(commands.first().contains("-t 4000ms "))
            assertFalse(commands[1].contains("-ss "))
            assertFalse(commands[1].contains("-t "))
            assertFalse(commands[1].contains("trim="))
            assertTrue(commands.last().contains("trim=start=121ms,setpts=PTS-STARTPTS,"))
        } finally { player.stop() }
    }

    @Test fun `HDR detected on playlist output reopens once at full precision before display`(@TempDir folder: Path) = runBlocking {
        org.junit.jupiter.api.Assumptions.assumeTrue(java.io.File("/bin/sh").canExecute())
        val calls = folder.resolve("calls").toFile()
        val ffmpeg = folder.resolve("decoder").toFile()
        ffmpeg.writeText("""#!/bin/sh
echo "${'$'}*" >> '${calls.path}'
echo "Stream #0:0: Video: h264, yuv420p" >&2
echo "showinfo s:2x2 pts_time:0" >&2
echo "Output #0, rawvideo" >&2
echo "Stream #0:0: Video: rawvideo (gbr/bt2020/smpte2084)" >&2
case "${'$'}*" in
  *rgb24*) head -c 12 /dev/zero ;;
  *) head -c 24 /dev/zero ;;
esac
""")
        assertTrue(ffmpeg.setExecutable(true))
        val gate = VideoPreroll()
        val done = CompletableDeferred<Unit>()
        val screen = Screen("test", "empty", "NORTH", 1, 1, emptyList(), listOf(listOf(27)))
        val player = VideoPlayer(screen, "http://example.invalid/main.m3u8?segmentContainer=ts",
            ffmpegPath = ffmpeg.path, coroutineScope = this, preroll = gate,
            playbackPositionMs = { if (gate.waiting()) null else 3250L },
            sourceUrlForSeek = { error("HDR should stay on HLS") },
            onCompletion = { done.complete(Unit) })
        try {
            gate.begin()
            player.start(3250L)
            withTimeout(5000) { done.await() }
            val commands = calls.readLines()
            assertEquals(2, commands.size)
            assertTrue(commands.first().contains("-pix_fmt rgb24 "))
            assertTrue(commands.last().contains("-pix_fmt rgb48le "))
            assertTrue(commands.all { it.contains("trim=start=250ms") })
            assertTrue(player.hasRenderedFrame)
            assertFalse(gate.waiting())
        } finally { player.stop() }
    }

    @Test fun `playlist fallback keeps preroll until even a short MKV is ready`(@TempDir folder: Path) = runBlocking {
        org.junit.jupiter.api.Assumptions.assumeTrue(java.io.File("/bin/sh").canExecute())
        val marker = folder.resolve("failed").toFile()
        val ffmpeg = folder.resolve("decoder").toFile()
        ffmpeg.writeText("""#!/bin/sh
if [ ! -f '${marker.path}' ]; then touch '${marker.path}'; exit 1; fi
echo "showinfo s:2x2 pts_time:0" >&2
head -c 24 /dev/zero
""")
        assertTrue(ffmpeg.setExecutable(true))
        val gate = VideoPreroll()
        val waitingAtFallback = CompletableDeferred<Boolean>()
        val done = CompletableDeferred<Unit>()
        val screen = Screen("test", "empty", "NORTH", 1, 1, emptyList(), listOf(listOf(27)))
        val player = VideoPlayer(screen, "http://example.invalid/main.m3u8?segmentContainer=ts",
            ffmpegPath = ffmpeg.path, coroutineScope = this, preroll = gate,
            playbackPositionMs = { if (gate.waiting()) null else 0L },
            sourceUrlForSeek = {
                waitingAtFallback.complete(gate.waiting())
                "http://example.invalid/stream.mkv"
            },
            onCompletion = { done.complete(Unit) })
        try {
            gate.begin()
            player.start()
            withTimeout(5000) {
                assertTrue(waitingAtFallback.await())
                done.await()
            }
            assertFalse(gate.waiting())
        } finally { player.stop() }
    }

    @Test fun `truncated movie stream is recovered but real endings remain finished`() {
        assertTrue(PlaybackRecoveryPolicy.endedEarly(6_420_000, 49_299))
        assertTrue(PlaybackRecoveryPolicy.endedEarly(6_420_000, 0))
        assertFalse(PlaybackRecoveryPolicy.endedEarly(6_420_000, 6_419_000))
        assertFalse(PlaybackRecoveryPolicy.endedEarly(6_420_000, 6_420_000))
        assertFalse(PlaybackRecoveryPolicy.endedEarly(0, 49_299))
    }

    @Test fun `repeated failures without progress stop after three retries`() {
        val recovery = PlaybackRecoveryPolicy()
        assertTrue(recovery.allow(0))
        assertTrue(recovery.allow(1_000))
        assertTrue(recovery.allow(2_000))
        assertFalse(recovery.allow(3_000))
    }

    @Test fun `long movies can recover later interruptions after making progress`() {
        val recovery = PlaybackRecoveryPolicy()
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
