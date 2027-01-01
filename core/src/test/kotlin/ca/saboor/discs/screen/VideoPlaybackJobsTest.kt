package ca.saboor.discs.screen

import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.*
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class VideoPlaybackJobsTest {
    private class ManualDispatcher : CoroutineDispatcher() {
        private val pending = ArrayDeque<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) { pending.addLast(block) }
        fun runNewest() = pending.removeLast().run()
        fun drain() { while (pending.isNotEmpty()) pending.removeFirst().run() }
    }

    private val dispatcher = ManualDispatcher()
    private val events = mutableListOf<String>()
    private val jobs = VideoPlaybackJobs(CoroutineScope(dispatcher), {}, { events += "finished" })

    @Test fun `a resolution upgrade requested by the current decoder only finishes once`() {
        jobs.restart {
            events += "maps"
            jobs.restart { events += "rgb" }
            assertTrue(jobs.isPlaying)
        }
        dispatcher.drain()
        assertEquals(listOf("maps", "rgb", "finished"), events)
        assertFalse(jobs.isPlaying)
    }

    @Test fun `out of order dispatch of two seeks cannot start an obsolete decoder`() {
        jobs.restart { events += "old" }
        jobs.restart { events += "new" }
        dispatcher.runNewest()
        dispatcher.drain()
        assertEquals(listOf("new", "finished"), events)
    }

    @Test fun `seek superseded while joining the old decoder never starts`() {
        val released = CompletableDeferred<Unit>()
        jobs.restart {
            try {
                awaitCancellation()
            } finally {
                withContext(NonCancellable) { released.await() }
                events += "released"
            }
        }
        dispatcher.drain()
        jobs.restart { events += "obsolete" }
        dispatcher.drain()
        jobs.restart { events += "latest" }
        dispatcher.drain()
        assertEquals(emptyList<String>(), events)
        released.complete(Unit)
        dispatcher.drain()
        assertEquals(listOf("released", "latest", "finished"), events)
    }

    @Test fun `shutdown before dispatch releases the pending request without reporting a natural end`() {
        val scope = CoroutineScope(dispatcher)
        val player = VideoPlaybackJobs(scope, {}, { events += "finished" })
        player.restart { events += "playing" }
        assertTrue(player.isPlaying)
        scope.cancel()
        dispatcher.drain()
        assertFalse(player.isPlaying)
        assertEquals(emptyList<String>(), events)
    }

    @Test fun `stopping during a seek releases the remote session once after proxy cleanup`() {
        jobs.restart {
            try { awaitCancellation() } finally { events += "proxy closed" }
        }
        dispatcher.drain()
        jobs.restart { events += "replacement" }
        jobs.stop { events += "session stopped" }
        jobs.stop { events += "duplicate stop" }
        assertTrue(events.isEmpty())
        dispatcher.drain()
        assertEquals(listOf("proxy closed", "session stopped"), events)
    }

    @Test fun `finishing a completed decoder can still release its session`() {
        jobs.restart { events += "playing" }
        dispatcher.drain()
        jobs.stop { events += "session stopped" }
        assertEquals(listOf("playing", "finished", "session stopped"), events)
    }

    @Test fun `stop cancels a pending restart without reviving the previous player`() {
        jobs.restart {
            try { awaitCancellation() } finally { events += "released" }
        }
        dispatcher.drain()
        jobs.restart { events += "replacement" }
        jobs.stop()
        jobs.restart { events += "after stop" }
        dispatcher.drain()
        assertFalse(jobs.isPlaying)
        assertEquals(listOf("released"), events)
    }
}
