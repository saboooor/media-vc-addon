package ca.saboor.discs

import ca.saboor.discs.command.subcommand.QueueTrackKey
import ca.saboor.discs.command.subcommand.queueTrackKeys
import ca.saboor.discs.command.subcommand.remapQueueIndex
import org.junit.jupiter.api.Assertions.assertEquals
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

    @Test fun `moving and adding discs preserves the current song`() {
        assertEquals(2, remapQueueIndex(listOf("a", "b", "c"), listOf("new", "c", "b", "a"), 1, "b"))
    }

    @Test fun `removing current disc leaves it outside the queue`() {
        assertEquals(-1, remapQueueIndex(listOf("a", "b", "c"), listOf("a", "c"), 1, "b"))
        assertEquals(-1, remapQueueIndex(listOf("a"), emptyList(), 0, "a"))
    }

    @Test fun `identical discs preserve their occurrence`() {
        assertEquals(3, remapQueueIndex(listOf("a", "b", "a"), listOf("new", "a", "b", "a"), 2, "a"))
        assertEquals(-1, remapQueueIndex(listOf("a", "a"), listOf("a"), 1, "a"))
    }

    @Test fun `reinserted current disc rejoins queue`() {
        assertEquals(1, remapQueueIndex(listOf("b"), listOf("b", "a"), -1, "a"))
    }
}
