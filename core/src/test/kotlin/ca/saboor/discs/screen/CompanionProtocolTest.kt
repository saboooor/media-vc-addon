package ca.saboor.discs.screen

import java.util.UUID
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class CompanionProtocolTest {
    @Test fun `an extra screen keeps its maps until the viewer has a free decoder`() {
        val subscriptions = ScreenSubscriptions()
        val viewer = UUID.randomUUID()
        for (id in 1..8) assertTrue(subscriptions.join(id, viewer))
        assertTrue(subscriptions.available(1, viewer))
        assertFalse(subscriptions.available(9, viewer))
        assertFalse(subscriptions.join(9, viewer))
        assertFalse(subscriptions.contains(9, viewer))
        assertTrue(subscriptions.join(9, UUID.randomUUID()))
        assertTrue(subscriptions.contains(8, viewer))

        assertEquals(listOf(viewer), subscriptions.departed(4, emptySet()))
        assertTrue(subscriptions.available(9, viewer))
        assertTrue(subscriptions.join(9, viewer))
        assertFalse(subscriptions.join(10, viewer))
        subscriptions.retire(3)
        assertTrue(subscriptions.join(10, viewer))
        subscriptions.forget(viewer)
        for (id in 11..18) assertTrue(subscriptions.join(id, viewer))
    }

    @Test fun `simultaneous screens cannot claim the same free slot`() {
        val subscriptions = ScreenSubscriptions()
        val viewer = UUID.randomUUID()
        val pool = java.util.concurrent.Executors.newFixedThreadPool(4)
        try {
            repeat(7) { assertTrue(subscriptions.join(it, viewer)) }
            val start = java.util.concurrent.CountDownLatch(1)
            val attempts = (8..39).map { anchor ->
                pool.submit<Boolean> {
                    start.await()
                    subscriptions.join(anchor, viewer)
                }
            }
            start.countDown()
            assertEquals(1, attempts.count { it.get(10, java.util.concurrent.TimeUnit.SECONDS) })
            subscriptions.clear()
            assertTrue(subscriptions.join(40, viewer))
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun `full and existing screens send no extra layout and failed sends leave room for retry`() {
        val subscriptions = ScreenSubscriptions()
        val viewer = UUID.randomUUID()
        var layouts = 0
        repeat(7) { assertTrue(subscriptions.subscribe(it, viewer) { layouts++ }) }
        assertThrows(IllegalStateException::class.java) {
            subscriptions.subscribe(7, viewer) { error("disconnected") }
        }
        assertFalse(subscriptions.contains(7, viewer))
        assertTrue(subscriptions.subscribe(7, viewer) { layouts++ })
        assertTrue(subscriptions.subscribe(7, viewer) { layouts++ })
        assertFalse(subscriptions.subscribe(8, viewer) { layouts++ })
        assertEquals(8, layouts)
    }

    @Test fun `metadata is sent once per viewer and level and cleanup only reaches current subscribers`() {
        val subscriptions = ScreenSubscriptions()
        val a = UUID.randomUUID()
        val b = UUID.randomUUID()
        assertTrue(subscriptions.join(1, a))
        assertFalse(subscriptions.join(1, a))
        assertTrue(subscriptions.join(2, a))
        assertTrue(subscriptions.join(1, b))
        subscriptions.forget(a)
        assertFalse(subscriptions.join(1, b))
        assertTrue(subscriptions.join(1, a))
        assertTrue(subscriptions.join(2, a))
        assertTrue(subscriptions.leave(1, a))
        assertFalse(subscriptions.leave(1, a))
        assertEquals(setOf(b), subscriptions.retire(1))
        assertTrue(subscriptions.retire(1).isEmpty())
        assertEquals(setOf(a), subscriptions.retire(2))
    }

    @Test fun `a departed viewer releases just that screen and can subscribe again`() {
        val subscriptions = ScreenSubscriptions()
        val a = UUID.randomUUID()
        val b = UUID.randomUUID()
        subscriptions.join(1, a)
        subscriptions.join(2, a)
        subscriptions.join(1, b)
        assertEquals(listOf(a), subscriptions.departed(1, setOf(b)))
        assertTrue(subscriptions.departed(1, setOf(b)).isEmpty())
        assertTrue(subscriptions.contains(2, a))
        assertTrue(subscriptions.join(1, a))
        assertEquals(setOf(a, b), subscriptions.retire(1))
        assertFalse(subscriptions.hasViewers(1))
        assertTrue(subscriptions.join(1, b))
        subscriptions.clear()
        assertFalse(subscriptions.hasViewers(2))
    }

    @Test fun `only the current companion protocol negotiates RGB video`() {
        assertTrue(CompanionScreens.supportsProtocol(byteArrayOf(5)))
        assertFalse(CompanionScreens.supportsProtocol(byteArrayOf(4)))
        assertFalse(CompanionScreens.supportsProtocol(byteArrayOf(3)))
        assertFalse(CompanionScreens.supportsProtocol(byteArrayOf(2)))
        assertFalse(CompanionScreens.supportsProtocol(byteArrayOf(1)))
        assertFalse(CompanionScreens.supportsProtocol(byteArrayOf()))
        assertFalse(CompanionScreens.supportsProtocol(byteArrayOf(4, 0)))
    }
}
