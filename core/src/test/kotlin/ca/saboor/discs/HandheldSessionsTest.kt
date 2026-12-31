package ca.saboor.discs

import java.util.UUID
import kotlinx.coroutines.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class HandheldSessionsTest {
    private val sessions = HandheldSessions()
    private val owner = UUID.randomUUID()
    private val device = HandheldJukeboxes.Device()
    private val id = UUID.fromString(device.id)

    @Test fun `manual skip preserves pause and shuffle history while a new play starts a fresh pass`() = runBlocking {
        device.shuffle = true
        device.enqueue(HandheldJukeboxes.Song("a", "A"))
        device.enqueue(HandheldJukeboxes.Song("b", "B"))
        try {
            val first = sessions.start(this, owner, device, { true }) { awaitCancellation() }
            val controls = sessions[id, owner]!!.controls
            controls.togglePause()
            assertTrue(device.advance())
            sessions.start(this, owner, device, { true }, skipFrom = controls) { awaitCancellation() }
            assertTrue(first.isCancelled)
            val skipped = sessions[id, owner]!!.controls
            assertNotSame(controls, skipped)
            assertTrue(skipped.paused)
            assertFalse(device.advance(), "Both discs have been visited")

            assertTrue(device.advance())
            sessions.start(this, owner, device, { true }) { awaitCancellation() }
            assertFalse(sessions[id, owner]!!.controls.paused)
            assertTrue(device.advance(), "An explicit play starts a fresh pass")
        } finally {
            sessions.stopAll()
        }
    }

    @Test fun `a late inventory check cannot stop a replacement session`() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val previous = sessions.start(this, owner, device, {
            withContext(NonCancellable) {
                entered.complete(Unit)
                finish.await()
            }
            false
        }) { awaitCancellation() }
        try {
            withTimeout(3000) { entered.await() }
            val next = sessions.start(this, owner, device, { true }) { awaitCancellation() }
            finish.complete(Unit)
            withTimeout(3000) { previous.join() }
            assertTrue(previous.isCancelled)
            assertSame(next, sessions[id, owner]?.job)
            assertTrue(next.isActive)
        } finally {
            finish.complete(Unit)
            sessions.stopAll()
        }
    }

    @Test fun `an old owner cannot control or stop a transferred device`() = runBlocking {
        val nextOwner = UUID.randomUUID()
        val old = sessions.start(this, owner, device, { true }) { awaitCancellation() }
        val current = sessions.start(this, nextOwner, device, { true }) { awaitCancellation() }
        sessions.stop(id, owner)
        sessions.stopAll(owner)
        assertNull(sessions[id, owner])
        assertTrue(old.isCancelled)
        assertTrue(current.isActive)
        sessions.stop(id, nextOwner)
        assertTrue(current.isCancelled)
        assertNull(sessions[id, nextOwner])
    }

    @Test fun `death or quit stops every device belonging to the player`() = runBlocking {
        val first = sessions.start(this, owner, device, { true }) { awaitCancellation() }
        val second = sessions.start(this, owner, HandheldJukeboxes.Device(), { true }) { awaitCancellation() }
        val other = sessions.start(this, UUID.randomUUID(), HandheldJukeboxes.Device(), { true }) { awaitCancellation() }
        sessions.stopAll(owner)
        assertTrue(first.isCancelled)
        assertTrue(second.isCancelled)
        assertTrue(other.isActive)
        sessions.stopAll()
        assertTrue(other.isCancelled)
    }

    @Test fun `a retired player or missing device ends only its own playback`() = runBlocking {
        val present = sessions.start(this, owner, device, { true }) { awaitCancellation() }
        val missing = sessions.start(this, owner, HandheldJukeboxes.Device(), { false }) { awaitCancellation() }
        val retired = sessions.start(this, UUID.randomUUID(), HandheldJukeboxes.Device(), {
            throw CancellationException("retired")
        }) { awaitCancellation() }
        withTimeout(3000) { joinAll(missing, retired) }
        assertTrue(missing.isCancelled)
        assertTrue(retired.isCancelled)
        assertTrue(present.isActive)
        sessions.stopAll()
    }

    @Test fun `natural completion releases the device and its monitor`() = runBlocking {
        val job = sessions.start(this, owner, device, { true }) {}
        withTimeout(3000) { job.join() }
        assertFalse(job.isCancelled)
        assertNull(sessions[id, owner])
    }
}
