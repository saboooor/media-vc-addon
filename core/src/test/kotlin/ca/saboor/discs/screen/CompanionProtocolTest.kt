package ca.saboor.discs.screen

import java.util.UUID
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class CompanionProtocolTest {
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
