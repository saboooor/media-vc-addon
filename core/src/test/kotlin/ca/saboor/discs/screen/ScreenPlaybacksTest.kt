package ca.saboor.discs.screen

import kotlinx.coroutines.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class ScreenPlaybacksTest {
    private val stopped = mutableListOf<String>()
    private val playbacks = ScreenPlaybacks { stopped += it }
    private val screen = Screen("tv", "world", "NORTH", 1, 1, emptyList(), emptyList())

    @Test fun `natural completion releases the player even before a later jukebox stop`() = runBlocking {
        val request = playbacks.begin("tv", 0)
        val done = CompletableDeferred<Unit>()
        val player = VideoPlayer(screen, "", coroutineScope = this, onCompletion = {
            playbacks.finish("tv", request)
            done.complete(Unit)
        })
        request.player = player
        player.start()
        withTimeout(5000) { done.await() }
        assertNull(playbacks["tv"])
        playbacks.stop("tv")
        assertEquals(listOf("tv"), stopped)
        player.seek(1000)
        assertEquals(0L, player.displayedPositionMs, "A released player cannot start another decoder")
    }

    @Test fun `a late completion cannot clear a replacement or its subtitles`() = runBlocking {
        val original = playbacks.begin("tv", 0)
        original.player = VideoPlayer(screen, "", coroutineScope = this)
        val next = playbacks.begin("tv", 3500)
        next.player = VideoPlayer(screen, "", coroutineScope = this)
        playbacks.finish("tv", original)
        assertSame(next, playbacks["tv"])
        assertEquals(3500L, next.positionMs)
        assertEquals(listOf("tv"), stopped)
        playbacks.shutdown()
        assertNull(playbacks["tv"])
        assertEquals(listOf("tv", "tv"), stopped)
    }

    @Test fun `an old completion cannot stop the same player after a restart`() = runBlocking {
        val request = playbacks.begin("tv", 0)
        val player = VideoPlayer(screen, "", coroutineScope = this)
        request.player = player
        // The stale callback must see a live replacement even on a fast decoder.
        player.start(0, initiallyPaused = true)
        assertTrue(player.isPlaying)
        playbacks.finish("tv", request)
        assertSame(request, playbacks["tv"])
        assertTrue(stopped.isEmpty())
        playbacks.stop("tv")
    }

    @Test fun `failed source resolution removes only its own pending request`() {
        val old = playbacks.begin("tv", 0)
        val replacement = playbacks.begin("tv", 2500)
        playbacks.finish("tv", old)
        assertSame(replacement, playbacks["tv"])
        playbacks.finish("tv", replacement)
        assertNull(playbacks["tv"])
        assertTrue(stopped.isEmpty())
    }

    @Test fun `replacing or stopping a pending lookup cancels only its own work`() {
        val first = Job()
        playbacks.begin("tv", 0).resolution = first
        val next = Job()
        playbacks.begin("tv", 1000).resolution = next
        assertTrue(first.isCancelled)
        assertTrue(next.isActive)
        playbacks.shutdown()
        assertTrue(next.isCancelled)
        assertTrue(stopped.isEmpty())
    }
}
