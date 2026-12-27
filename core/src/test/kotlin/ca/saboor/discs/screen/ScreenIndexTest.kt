package ca.saboor.discs.screen

import java.util.UUID
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class ScreenIndexTest {
    @Test fun `relinking and breaking jukeboxes retires the original position`() {
        val screen = Screen("Test", "world", "NORTH", 1, 1, emptyList(), emptyList(), "world", -1, 64, 0)
        assertSame(screen, ScreenIndex(listOf(screen)).linked("world", -1, 64, 0))
        screen.jukeboxX = 8
        val moved = ScreenIndex(listOf(screen))
        assertNull(moved.linked("world", -1, 64, 0))
        assertNull(moved.linked("nether", 8, 64, 0))
        assertSame(screen, moved.linked("world", 8, 64, 0))
        screen.unlinkJukebox()
        assertNull(ScreenIndex(listOf(screen)).linked("world", 8, 64, 0))
    }

    @Test fun `selections require distinct frames and map ids across the entire registry`() {
        val id = UUID.randomUUID()
        val other = UUID.randomUUID()
        val screen = Screen("Wall", "world", "NORTH", 1, 1, listOf(listOf(id.toString())), listOf(listOf(101)))
        val index = ScreenIndex(listOf(screen))
        val fresh = listOf(other, UUID.randomUUID())
        assertNull(index.selectionConflict(fresh, listOf(null, null)))
        assertNull(index.selectionConflict(fresh, listOf(102, 103)))
        assertNotNull(index.selectionConflict(listOf(id), listOf(null)))
        assertNotNull(index.selectionConflict(listOf(other, other), listOf(null, null)))
        assertNotNull(index.selectionConflict(fresh, listOf(null, 101)))
        assertNotNull(index.selectionConflict(fresh, listOf(102, 102)))
    }

    @Test fun `screen edits replace both lookups without stale ids`() {
        val id = UUID.randomUUID()
        val screen = Screen("Test", "world", "NORTH", 1, 1, listOf(listOf(id.toString())), listOf(listOf(101)))
        val index = ScreenIndex(listOf(screen))
        assertSame(screen, index.frames[id])
        assertEquals("test", index.maps[101])
        val after = ScreenIndex(emptyList())
        assertNull(after.frames[id])
        assertNull(after.maps[101])
    }
}
