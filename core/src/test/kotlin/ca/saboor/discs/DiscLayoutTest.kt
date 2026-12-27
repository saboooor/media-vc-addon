package ca.saboor.discs

import ca.saboor.discs.command.subcommand.DiscLayout
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class DiscLayoutTest {
    @Test fun `backport pulls the first real item and exchanges the rest in cyclic slot order`() {
        val layout = DiscLayout(null, mapOf(8 to "B", 3 to "A", 22 to "C"))
        assertEquals(-1, layout.current)
        assertEquals(listOf("A", "B", "C"), layout.tracks)
        layout.swapped(layout.next())
        assertTrue(layout.matches(mapOf(8 to "B", 22 to "C")))
        layout.swapped(layout.next())
        assertTrue(layout.matches(mapOf(8 to "A", 22 to "C")))
        layout.swapped(layout.next())
        assertTrue(layout.matches(mapOf(8 to "A", 22 to "B")))
        assertEquals(0, layout.next())
    }

    @Test fun `native load resumes after the saved cursor including wrap and repeated discs`() {
        val layout = DiscLayout("A", mapOf(3 to "A", 6 to "B", 20 to "A"), 6)
        assertEquals(listOf("A", "A", "A", "B"), layout.tracks)
        assertEquals(20, layout.slot(layout.next()))
        layout.swapped(layout.next())
        assertEquals(1, layout.current)
        assertEquals(3, layout.slot(layout.next()))
        assertEquals(0, layout.atSlot(20))
    }

    @Test fun `jump or shuffle follows the new physical cursor and detects inventory edits`() {
        val layout = DiscLayout("A", mapOf(2 to "B", 9 to "C", 25 to "D"))
        layout.swapped(2)
        assertEquals(9, layout.cursor)
        assertEquals(3, layout.next())
        assertTrue(layout.matches(mapOf(2 to "B", 9 to "A", 25 to "D")))
        assertFalse(layout.matches(mapOf(2 to "B", 9 to "A")))
        assertFalse(layout.matches(mapOf(2 to "B", 10 to "A", 25 to "D")))
        assertFalse(layout.matches(mapOf(2 to "B", 9 to "A", 25 to "E")))
    }

    @Test fun `single song repeats in place without manufacturing another item`() {
        val layout = DiscLayout("A", emptyMap(), 15)
        repeat(3) {
            assertEquals(layout.current, layout.next())
            layout.swapped(layout.next())
            assertTrue(layout.matches(emptyMap()))
            assertEquals(-1, layout.slot(0))
        }
    }

    @Test fun `arbitrary jumps keep every disc exactly once including full double chests`() {
        val chest = (0..53).associateWith { it % 7 }.toMutableMap()
        var current = 99
        val layout = DiscLayout(current, chest)
        val random = kotlin.random.Random(4)
        repeat(500) {
            val index = random.nextInt(layout.tracks.size)
            val slot = layout.slot(index)
            if (slot >= 0) current = chest.put(slot, current)!!
            layout.swapped(index)
            assertEquals(current, layout.tracks[layout.current])
            assertTrue(layout.matches(chest))
            assertEquals((-1..53).toSet(), layout.tracks.indices.map(layout::slot).toSet())
        }
    }
}
