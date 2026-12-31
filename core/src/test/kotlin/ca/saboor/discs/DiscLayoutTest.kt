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

    @Test fun `edits after arbitrary swaps match every surviving copy once and keep stationary slots`() {
        val random = kotlin.random.Random(45)
        repeat(250) {
            val before = DiscLayout(0, (0..53).associateWith { random.nextInt(8) })
            repeat(10) { before.swapped(random.nextInt(before.tracks.size)) }
            val updated = (0..53).associateWith { slot ->
                if (random.nextBoolean()) before.tracks[before.atSlot(slot)] else random.nextInt(8)
            }.filterKeys { random.nextInt(4) > 0 }
            val after = DiscLayout(before.tracks[before.current], updated, before.cursor)
            val indices = before.indexMapTo(after)
            val targets = mutableSetOf<Int>()
            for (from in before.tracks.indices) {
                val to = indices[from]
                val sameSlot = after.atSlot(before.slot(from))
                if (sameSlot >= 0 && before.tracks[from] == after.tracks[sameSlot]) assertEquals(sameSlot, to)
                if (to < 0) continue
                assertTrue(targets.add(to), "Two old discs claimed the same new entry")
                assertEquals(before.tracks[from], after.tracks[to])
            }
            val expected = (0..7).sumOf { disc ->
                minOf(before.tracks.count { it == disc }, after.tracks.count { it == disc })
            }
            assertEquals(expected, targets.size)
        }
    }
}
