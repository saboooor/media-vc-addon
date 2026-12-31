package ca.saboor.discs

import ca.saboor.discs.command.subcommand.DiscLayout
import ca.saboor.discs.command.subcommand.QueueTrackKey
import ca.saboor.discs.command.subcommand.queueTrackKeys
import ca.saboor.discs.command.subcommand.PlaylistCommand.QueueItem
import ca.saboor.discs.command.subcommand.PlaylistCommand.QueueState
import ca.saboor.discs.command.subcommand.QueueIndexMap
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class QueueIndexTest {
    @Test fun `track keys count matching identifiers across different disc items`() {
        val discs = listOf("red" to "one", "red" to "two", "blue" to "one", "green" to "one")
        assertEquals(listOf(QueueTrackKey("one", 0), QueueTrackKey("two", 0),
            QueueTrackKey("one", 1), QueueTrackKey("one", 2)), queueTrackKeys(discs) { it.second })
        assertEquals(emptyList<QueueTrackKey>(), queueTrackKeys(emptyList<String>()) { it })
    }

    @Test fun `reordered and edited queues match the previous occurrence calculation`() {
        val random = kotlin.random.Random(34)
        repeat(200) {
            val ids = List(random.nextInt(55)) { random.nextInt(8).toString() }
            val keys = queueTrackKeys(ids) { it }
            for (i in ids.indices) {
                assertEquals(QueueTrackKey(ids[i], ids.take(i).count { it == ids[i] }), keys[i])
            }
        }
    }

    @Test fun `polling the next AutoMix song never rereads item metadata`() {
        val discs = List(54) { "track-${it % 7}" }
        var reads = 0
        val keys = queueTrackKeys(discs) { reads++; it }
        repeat(1200) { assertEquals(QueueTrackKey("track-4", 7), keys.last()) }
        assertEquals(discs.size, reads)
    }

    private val items = listOf(QueueItem("A", ""), QueueItem("B", ""))

    private fun <T> indices(before: List<T>, after: List<T>) =
        QueueIndexMap(before.indices.toList(), after.indices.toList()) { from, to -> before[from] == after[to] }

    @Test fun `an unloaded queue leaves no pending commands for the next queue`() {
        val old = QueueState(items)
        old.restart.set(true)
        old.inventoryChanged.set(true)
        val selected = old.view().items[1]
        assertTrue(old.requestJump(selected))
        val fresh = QueueState(items)
        assertFalse(fresh.requestJump(selected))
        assertNull(fresh.takeSkip())
        assertEquals(false, fresh.restart.get())
        assertEquals(false, fresh.inventoryChanged.get())
        assertEquals(1, old.takeSkip()?.target)
        assertNull(old.takeSkip())
    }

    @Test fun `a jump follows the selected song and disappears when it is removed`() {
        val state = QueueState(items)
        val selected = state.view().items[1]
        assertTrue(state.requestJump(selected))
        state.refresh(items.reversed(), 1, indices(items, items.reversed()))
        assertEquals(0, state.takeSkip()?.target)
        assertTrue(state.requestJump(selected))
        state.refresh(items.take(1), 0, indices(items.reversed(), items.take(1)))
        assertNull(state.takeSkip())
        assertFalse(state.requestJump(selected))
        assertNull(state.takeSkip())
        state.requestSkip()
        state.refresh(items, 0, indices(items.take(1), items))
        assertEquals(QueueState.Skip(null), state.takeSkip())
    }

    private fun DiscLayout<String>.labels() = tracks.map { QueueItem(it, "") }

    @Test fun `a chest edit after a swap cannot redirect a pending jump to the playing copy`() {
        val before = DiscLayout("A", mapOf(2 to "B", 9 to "A"))
        before.swapped(2)
        val state = QueueState(before.labels())
        state.requestJump(state.view().items[0]) // The original A now occupies chest slot 9.
        val after = DiscLayout("A", mapOf(2 to "B", 9 to "A", 12 to "C"), before.cursor)
        state.refresh(after.labels(), after.current, before.indexMapTo(after))
        assertEquals(after.atSlot(9), state.takeSkip()?.target)
    }

    @Test fun `removing a queued copy cancels its jump even while an identical record plays`() {
        val before = DiscLayout("A", mapOf(2 to "B", 9 to "A"))
        before.swapped(2)
        val state = QueueState(before.labels())
        val selected = state.view().items[0]
        assertTrue(state.requestJump(selected))
        val after = DiscLayout("A", mapOf(2 to "B"), before.cursor)
        state.refresh(after.labels(), after.current, before.indexMapTo(after))
        assertFalse(state.requestJump(selected))
        assertNull(state.takeSkip())
    }

    @Test fun `an open queue button still selects its own disc after a reorder`() {
        val state = QueueState(items)
        val shown = state.view()
        state.refresh(items.reversed(), 1, indices(items, items.reversed()))
        assertTrue(state.requestJump(shown.items[1]))
        assertEquals(0, state.takeSkip()?.target)
    }

    @Test fun `different discs with the same title and icon remain distinct across edits`() {
        val labels = List(3) { QueueItem("Same", "same") }
        val state = QueueState(labels)
        val shown = state.view()
        state.refresh(labels, 0, indices(listOf("A", "B", "C"), listOf("A", "C", "D")))
        state.refresh(labels, 0, indices(listOf("A", "C", "D"), listOf("A", "D", "C")))
        assertTrue(state.requestJump(shown.items[2]))
        assertFalse(state.requestJump(shown.items[1]))
        assertEquals(2, state.takeSkip()?.target)
    }

    @Test fun `a reused label cannot make a removed button point to a replacement`() {
        val state = QueueState(items.take(1))
        state.refresh(items, 0, indices(listOf("A"), listOf("A", "B")))
        val shown = state.view()
        state.refresh(items, 0, indices(listOf("A", "B"), listOf("A", "C")))
        assertFalse(state.requestJump(shown.items[1]))
        assertNull(state.takeSkip())
    }

    @Test fun `moving and adding discs preserves the current song`() {
        assertEquals(2, indices(listOf("a", "b", "c"), listOf("new", "c", "b", "a"))[1])
    }

    @Test fun `removing current disc leaves it outside the queue`() {
        assertEquals(-1, indices(listOf("a", "b", "c"), listOf("a", "c"))[1])
        assertEquals(-1, indices(listOf("a"), emptyList())[0])
    }

    @Test fun `identical discs preserve their occurrence`() {
        assertEquals(3, indices(listOf("a", "b", "a"), listOf("new", "a", "b", "a"))[2])
        assertEquals(-1, indices(listOf("a", "a"), listOf("a"))[1])
    }

    @Test fun `a reinserted disc rejoins the queue without reviving old buttons or outgoing indices`() {
        val state = QueueState(items)
        val removed = state.view().items[1]
        state.refresh(items.take(1), 0, indices(items, items.take(1)))
        val added = indices(items.take(1), items)
        state.refresh(items, 0, added)
        assertEquals(-1, added[-1])
        assertFalse(state.requestJump(removed))
        assertTrue(state.requestJump(state.view().items[1]))
        assertEquals(1, state.takeSkip()?.target)
    }
}
