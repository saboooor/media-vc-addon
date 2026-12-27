package ca.saboor.discs.visualizer

import ca.saboor.discs.event.JukeboxBassLamps.Link
import ca.saboor.discs.event.JukeboxBassLamps.Position
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class LightBlockFrameTest {
    @Test fun `bulk release removes beacon shutters but preserves independent stacked lights`() {
        val source = Position("world", 0, 64, 0)
        val lamp = source.copy(x = 3, z = 4)
        val above = lamp.copy(y = 65)
        val beacon = source.copy(x = -2)
        val shutter = beacon.copy(y = 65)
        val frame = LightBlockFrame(listOf(lamp, above, beacon, shutter).associateWith { "minecraft:black_concrete" })
        val ordinary = Link(lamp, source)
        val affected = listOf(ordinary, Link(beacon, source, shutterData = "minecraft:air"))
        val reduced = frame.without(affected)
        assertEquals(setOf(above), reduced.blocks.keys)
        assertSame(reduced, reduced.without(affected))
        assertEquals(4, frame.blocks.size)
        assertEquals(5.0, ordinary.distance)
        assertEquals(0.0, ordinary.copy(lamp = source).distance)
    }

    @Test fun `paired lamps in a section are sent together in one immutable batch`() {
        val left = Position("world", 1, 64, 1)
        val right = Position("world", 14, 64, 1)
        val pending = mutableMapOf(left to "minecraft:pearlescent_froglight[axis=y]", right to "minecraft:pearlescent_froglight[axis=y]")
        val completed = LightBlockFrame(pending)
        pending[right] = "minecraft:black_concrete"
        val changed = LightBlockFrame(pending)
        assertTrue(changed.changed(changed.sections.keys.single(), completed))
        assertFalse(changed.changed(changed.sections.keys.single(), LightBlockFrame(pending)))
        assertEquals(1, completed.sections.size)
        assertEquals(setOf(left, right), completed.sections.values.single().map { it.key }.toSet())
        assertEquals(completed.blocks[left], completed.blocks[right], "Subsequent writes must not split a published frame")
    }

    @Test fun `packet sections respect negative coordinates height and world`() {
        val positions = listOf(Position("world", -1, -1, -1), Position("world", -16, -16, -16),
            Position("world", -17, -16, -1), Position("world", -1, 0, -1), Position("other", -1, -1, -1))
        val frame = LightBlockFrame(positions.associateWith { "minecraft:black_concrete" })
        assertEquals(4, frame.sections.size)
        assertEquals(2, frame.sections[LightBlockFrame.Section("world", -1, -1, -1)]?.size)
        assertEquals(1, frame.sections[LightBlockFrame.Section("other", -1, -1, -1)]?.size)
    }
}
