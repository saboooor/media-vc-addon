package ca.saboor.discs.screen

import java.nio.ByteBuffer
import java.util.UUID
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class AdaptiveSyncTest {
    private val config = AdaptiveSync(true, 200, 75, 500)
    private val viewer = ViewerLead(config)
    private val second = 1_000_000_000L

    @Test fun `preroll expires and old decoder cannot release a new seek`() {
        val gate = VideoPreroll()
        assertFalse(gate.waiting(0))
        gate.begin(0)
        val old = gate.ticket()
        gate.begin(second)
        gate.ready(old)
        assertTrue(gate.waiting(second + 499_999_999))
        assertFalse(gate.waiting(second + 500_000_000))
        gate.begin(2 * second)
        gate.ready(gate.ticket())
        assertFalse(gate.waiting(2 * second))
    }

    @Test fun `a ready picture waits for voice only during the bounded startup`() {
        var primed = false
        val gate = VideoPreroll { primed }
        gate.begin(0)
        gate.allowJellyfinStartup(gate.ticket(), 0)
        gate.ready(gate.ticket())
        assertTrue(gate.waiting(second))
        primed = true
        assertFalse(gate.waiting(2 * second))
        primed = false
        assertFalse(gate.waiting(3 * second))
        gate.begin(4 * second)
        gate.allowJellyfinStartup(gate.ticket(), 4 * second)
        gate.ready(gate.ticket())
        assertFalse(gate.waiting(14 * second))
    }

    @Test fun `the opening lead runs once after both buffers fill and stays inside the original timeout`() {
        var audioReady = false
        val gate = VideoPreroll { audioReady }
        gate.begin(0)
        val ticket = gate.ticket()
        gate.allowJellyfinStartup(ticket, 0)
        gate.requestLead(ticket, 200)
        gate.ready(ticket)
        assertTrue(gate.waiting(second))
        assertNull(gate.openingMs(second))
        audioReady = true
        val late = 10 * second - 120_000_000L
        assertTrue(gate.waiting(late))
        assertEquals(120, gate.openingMs(late))
        gate.allowJellyfinStartup(ticket, late)
        assertEquals(20, gate.openingMs(late + 100_000_000L))
        assertFalse(gate.waiting(10 * second))
        assertNull(gate.openingMs(10 * second))
        gate.begin(11 * second)
        gate.requestLead(ticket, 200)
        gate.ready(gate.ticket())
        assertFalse(gate.waiting(11 * second))
    }

    @Test fun `cold Jellyfin startup is bounded from the initial request even across retries`() {
        val gate = VideoPreroll()
        gate.begin(second)
        val ticket = gate.ticket()
        gate.allowJellyfinStartup(ticket, second + 100_000_000)
        assertTrue(gate.waiting(10 * second))
        gate.allowJellyfinStartup(ticket, 10 * second)
        assertFalse(gate.waiting(11 * second))
    }

    @Test fun `Jellyfin startup cannot reopen a released expired or superseded gate`() {
        val gate = VideoPreroll()
        gate.begin(0)
        val first = gate.ticket()
        gate.allowJellyfinStartup(first, second)
        assertFalse(gate.waiting(second))
        gate.begin(2 * second)
        gate.allowJellyfinStartup(first, 2 * second)
        assertFalse(gate.waiting(3 * second))
        gate.begin(4 * second)
        val current = gate.ticket()
        gate.allowJellyfinStartup(current, 4 * second)
        gate.ready(current)
        gate.allowJellyfinStartup(current, 4 * second)
        assertFalse(gate.waiting(4 * second))
    }

    @Test fun `later lead increases ramp like startup and a returning viewer starts fresh`() {
        val ramp = VideoLeadRamp(60_000)
        assertEquals(0L, ramp.advance(60_000, 200))
        assertEquals(21L, ramp.advance(60_042, 200))
        assertEquals(200L, ramp.advance(62_000, 200))
        viewer.report(-50, false, second)
        assertEquals(221L, ramp.advance(62_042, viewer.lead))
        assertEquals(221L, ramp.advance(62_042, viewer.lead))
        assertEquals(300L, ramp.advance(62_215, viewer.lead))
        assertEquals(100L, ramp.advance(62_256, 100))
        assertEquals(0L, ramp.advance(62_298, 0))
        assertEquals(21L, ramp.advance(62_340, 200))
    }

    @Test fun `late reports grow quickly and repeated early ones shrink slowly`() {
        viewer.report(-100, false, 0)
        assertEquals(300, viewer.lead)
        viewer.report(-20, false, second / 2)
        viewer.report(70, false, second)
        assertEquals(300, viewer.lead)
        repeat(4) { viewer.report(-100, false, (2 + it) * second) }
        assertEquals(500, viewer.lead)
        viewer.report(150, false, 6 * second)
        assertEquals(485, viewer.lead)
        repeat(40) { viewer.report(150, false, (7 + it) * second) }
        assertEquals(75, viewer.lead)
        assertEquals(40, AdaptiveSync(true, 0, 0, -5).initial)
        assertEquals(500, AdaptiveSync(true, 700, 800, 900).initial)
    }

    @Test fun `lost voice switches to normal delivery and seek can renegotiate`() {
        viewer.report(Int.MIN_VALUE, false, 0)
        assertEquals(0, viewer.lead)
        viewer.report(10, false, second)
        assertEquals(200, viewer.lead)
        viewer.report(Int.MIN_VALUE, false, second * 2)
        viewer.resetTiming()
        assertEquals(200, viewer.lead)
        viewer.report(-20, false, second * 3)
        viewer.resetTiming()
        assertEquals(285, viewer.lead)
    }

    @Test fun `pressure halves only the affected viewer and stable windows restore cadence`() {
        val other = ViewerLead(config)
        viewer.report(70, true, 0)
        assertFalse(viewer.reduceFps)
        viewer.report(70, true, second)
        assertEquals(listOf(true, false, true, false), List(4) { viewer.acceptPicture() })
        assertTrue(List(4) { other.acceptPicture() }.all { it })
        repeat(4) { viewer.report(70, false, (2 + it) * second) }
        assertTrue(List(4) { viewer.acceptPicture() }.all { it })
    }

    @Test fun `a congested viewer drains its backlog then probes for spare bandwidth`() {
        val other = ViewerLead(config)
        viewer.report(-480, false, 0)
        assertTrue((1..100).count { viewer.acceptPicture() } in 36..37)
        assertTrue((1..100).all { other.acceptPicture() })
        assertFalse(viewer.reduceFps) // No decoder overload.

        viewer.report(-778, false, 2 * second)
        viewer.report(218, false, 4 * second)
        assertTrue((1..100).count { viewer.acceptPicture() } in 72..73)
        repeat(20) { viewer.report(218, false, (6 + it * 2) * second) }
        assertTrue((1..100).all { viewer.acceptPicture() })
    }

    @Test fun `a partial window at the start of congestion can underestimate the drop`() {
        viewer.report(105, false, 0)
        viewer.report(-300, false, 2 * second)
        viewer.report(-1200, false, 4 * second)
        viewer.report(230, false, 6 * second)
        assertTrue((1..100).count { viewer.acceptPicture() } in 54..56)
    }

    @Test fun `absorb jitter with lead before reducing the picture rate`() {
        viewer.report(-18, false, 0)
        assertTrue((1..100).all { viewer.acceptPicture() })
        viewer.report(-31, false, 2 * second)
        assertTrue((1..100).count { viewer.acceptPicture() } in 95..96)
        viewer.resetTiming()
        assertTrue(viewer.acceptPicture())
        assertTrue((1..100).count { viewer.acceptPicture() } in 95..96)
    }

    @Test fun `a low fixed lead with ordinary jitter does not ratchet down the picture rate`() {
        val short = ViewerLead(AdaptiveSync(true, 40, 40, 40))
        repeat(30) { short.report(8 + it % 4, false, it * 2 * second) }
        assertTrue((1..100).all { short.acceptPicture() })
        short.report(-350, false, 60 * second)
        assertFalse((1..100).all { short.acceptPicture() })
        repeat(20) { short.report(8 + it % 4, false, (31 + it) * 2 * second) }
        assertTrue((1..100).all { short.acceptPicture() })
    }

    @Test fun `an overflowing connection can regain its clock but lost voice still times out`() {
        viewer.report(-1700, false, 0)
        repeat(6) { viewer.report(Int.MIN_VALUE, false, (it + 1) * 2 * second) }
        assertTrue(viewer.lead > 0)
        assertTrue((1..100).count { viewer.acceptPicture() } in 9..11)
        viewer.report(115, false, 14 * second)
        assertTrue((1..100).count { viewer.acceptPicture() } in 19..21)

        viewer.report(-1800, false, 16 * second)
        repeat(8) { viewer.report(Int.MIN_VALUE, false, (it + 9) * 2 * second) }
        assertEquals(0, viewer.lead)
        assertTrue((1..100).all { viewer.acceptPicture() })
    }

    @Test fun `only opted in clients get the extra lead field`() {
        val source = UUID(1, 2)
        val clock = VideoTiming(222, listOf(source), 210)
        for (early in listOf(false, true)) {
            val wire = ByteBuffer.wrap(clock.encode(7, 8, early))
            assertEquals(7, wire.int)
            assertEquals(8, wire.int)
            assertEquals(222L, wire.long)
            if (early) assertEquals(210, wire.int)
            assertEquals(source, UUID(wire.long, wire.long))
            assertFalse(wire.hasRemaining())
        }
    }
}
