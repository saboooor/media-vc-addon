package ca.saboor.discs.screen

import kotlinx.coroutines.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class PendingScreenPauseTest {
    private val screen = Screen("tv", "world", "NORTH", 1, 1, emptyList(), emptyList())

    @Test fun `pause and seek during source resolution take effect before decoder startup`() = runBlocking {
        val request = ScreenPlaybacks.Request(0)
        request.paused = true
        request.positionMs = 4500
        val finished = CompletableDeferred<Unit>()
        val player = VideoPlayer(screen, "", coroutineScope = this, onCompletion = { finished.complete(Unit) })
        try {
            request.start(player)
            assertTrue(player.isPaused)
            assertTrue(player.isPlaying)
            assertEquals(4500L, player.displayedPositionMs)
            request.paused = false
            withTimeout(5000) { finished.await() }
            assertFalse(player.isPaused)
        } finally {
            player.stop()
        }
    }

    @Test fun `resume before the player attaches wins over an earlier pause`() = runBlocking {
        val request = ScreenPlaybacks.Request(0)
        request.paused = true
        request.paused = false
        val finished = CompletableDeferred<Unit>()
        val player = VideoPlayer(screen, "", coroutineScope = this, onCompletion = { finished.complete(Unit) })
        try {
            request.start(player)
            withTimeout(5000) { finished.await() }
            assertFalse(player.isPaused)
        } finally {
            player.stop()
        }
    }

    @Test fun `stopping a paused request cancels its wait without completing or starting another track`() = runBlocking {
        val playbacks = ScreenPlaybacks {}
        val request = playbacks.begin("tv", 3000)
        request.paused = true
        val player = VideoPlayer(screen, "", coroutineScope = this)
        request.start(player)
        player.seek(6000)
        assertTrue(player.isPaused)
        assertEquals(6000L, player.displayedPositionMs)
        playbacks.stop("tv")
        assertFalse(player.isPlaying)
        assertFalse(playbacks.begin("tv", 0).paused)
    }
}
