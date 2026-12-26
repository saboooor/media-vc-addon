package ca.saboor.discs.visualizer

import ca.saboor.discs.event.JukeboxBassLamps.Position
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class LightSectionDeliveryTest {
    private data class Session(val world: String)

    @Test fun `unchanged frames reach new sessions and retry only failed sends`() {
        val delivery = LightSectionDelivery<Session>()
        val sessions = mutableMapOf("Alice" to Session("world"), "Bob" to Session("world"))
        fun tick(players: List<String>, changed: Boolean = false, fail: String? = null): List<String> {
            val sent = mutableListOf<String>()
            delivery.deliver(players, changed, sessions::get) {
                sent.add(it)
                it != fail
            }
            return sent
        }

        val near = listOf("Alice", "Bob", "Hidden")
        assertEquals(listOf("Alice", "Bob"), tick(near))
        assertTrue(tick(near).isEmpty())
        assertEquals(listOf("Alice", "Bob"), tick(near, changed = true, fail = "Bob"))
        assertEquals(listOf("Bob"), tick(near))
        assertTrue(tick(near).isEmpty())
        sessions["Alice"] = Session("world")
        assertEquals(listOf("Alice"), tick(near))
        assertTrue(tick(listOf("Bob")).isEmpty())
        assertEquals(listOf("Alice"), tick(near))
        sessions["Hidden"] = Session("world")
        assertEquals(listOf("Hidden"), tick(near))
        assertTrue(tick(emptyList()).isEmpty())
        assertEquals(near, tick(near))
    }

    @Test fun `detects only the changed section regardless of block iteration order`() {
        val a = Position("world", -1, 64, 0)
        val b = Position("world", -2, 64, 0)
        val c = Position("world", 0, 64, 0)
        val left = LightBlockFrame.Section("world", -1, 4, 0)
        val right = LightBlockFrame.Section("world", 0, 4, 0)
        val frame = LightBlockFrame(mapOf(a to "on", b to "off", c to "off"))
        val next = LightBlockFrame(mapOf(b to "off", a to "on", c to "on"))
        assertFalse(next.changed(left, frame))
        assertTrue(next.changed(right, frame))
        assertFalse(next.changed(right, next))
        val smaller = LightBlockFrame(mapOf(a to "on"))
        assertTrue(smaller.changed(left, frame))
        assertTrue(smaller.changed(right, frame))
        assertTrue(frame.changed(right, smaller))
    }

    @Test fun `steady sections send once per arrival or state change`() {
        val delivery = LightSectionDelivery<Session>()
        val audience = List(12) { Session("world") }
        var packets = 0
        repeat(200) { tick ->
            delivery.deliver(audience, tick == 100, { it }) { packets++; true }
        }
        assertEquals(24, packets)
    }
}
