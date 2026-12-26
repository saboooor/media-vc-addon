package ca.saboor.discs.screen

import kotlin.random.Random
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class MapTileDeltaTest {
    @Test fun `first frame is complete and identical frames send nothing`() {
        val delta = MapTileDelta()
        val frame = ByteArray(16384) { (it % 251).toByte() }
        val region = delta.update(frame)!!
        assertEquals(listOf(0, 0, 128, 128), listOf(region.x, region.y, region.width, region.height))
        assertArrayEquals(frame, region.colors)
        assertNull(delta.update(frame))
        frame[16383] = 99
        assertNotEquals(frame[16383], region.colors[16383], "Packet colors must survive buffer reuse")
        val corner = delta.update(frame)!!
        assertEquals(listOf(127, 127, 1, 1), listOf(corner.x, corner.y, corner.width, corner.height))
        assertArrayEquals(byteArrayOf(99), corner.colors)
    }

    @Test fun `packed region covers changes on multiple rows without including outer columns`() {
        val delta = MapTileDelta()
        val frame = ByteArray(16384)
        delta.update(frame)
        frame[5 * 128 + 3] = 7
        frame[7 * 128 + 6] = 8
        val region = delta.update(frame)!!
        assertEquals(listOf(3, 5, 4, 3), listOf(region.x, region.y, region.width, region.height))
        assertArrayEquals(byteArrayOf(7, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 8), region.colors)
        assertNull(delta.update(frame))
    }

    @Test fun `inner rows can extend both edges and packets never alias the cache`() {
        val delta = MapTileDelta()
        val colors = ByteArray(128 * 128)
        delta.update(colors)
        colors[128 + 50] = 1
        colors[2 * 128 + 12] = 2
        colors[3 * 128 + 97] = 3
        colors[4 * 128 + 50] = 4
        val region = delta.update(colors)!!
        assertEquals(listOf(12, 1, 86, 4), listOf(region.x, region.y, region.width, region.height))
        region.colors.fill(99)
        assertNull(delta.update(colors))
        colors[0] = 5
        colors[127] = 6
        val row = delta.update(colors)!!
        assertArrayEquals(colors.copyOfRange(0, 128), row.colors)
        row.colors.fill(99)
        assertNull(delta.update(colors))
    }

    @Test fun `packet bounds and contents match a full scan across random edits`() {
        val random = Random(83)
        val delta = MapTileDelta()
        val colors = ByteArray(128 * 128)
        delta.update(colors)
        repeat(200) { step ->
            val previous = colors.copyOf()
            val left = random.nextInt(128)
            val top = random.nextInt(128)
            val right = random.nextInt(left, 128)
            val bottom = random.nextInt(top, 128)
            repeat(step % 31) {
                val x = random.nextInt(left, right + 1)
                val y = random.nextInt(top, bottom + 1)
                colors[y * 128 + x] = random.nextInt(256).toByte()
            }
            val edits = colors.indices.filter { previous[it] != colors[it] }
            val region = delta.update(colors)
            if (edits.isEmpty()) assertNull(region)
            else {
                val x = edits.minOf { it % 128 }
                val y = edits.first() / 128
                val width = edits.maxOf { it % 128 } - x + 1
                val height = edits.last() / 128 - y + 1
                val expected = ByteArray(width * height) { colors[(y + it / width) * 128 + x + it % width] }
                assertEquals(listOf(x, y, width, height), listOf(region!!.x, region.y, region.width, region.height))
                assertArrayEquals(expected, region.colors)
            }
        }
    }

    @Test fun `client reconstructs exact frames through sparse changes full changes and unchanged frames`() {
        val delta = MapTileDelta()
        val source = ByteArray(16384)
        val client = ByteArray(16384)
        val random = Random(42)
        repeat(60) { step ->
            when (step % 3) {
                0 -> repeat(4) { source[random.nextInt(source.size)] = random.nextInt(256).toByte() }
                1 -> random.nextBytes(source)
            }
            delta.update(source)?.let { region ->
                for (row in 0 until region.height) {
                    region.colors.copyInto(client, (region.y + row) * 128 + region.x,
                        row * region.width, (row + 1) * region.width)
                }
            }
            assertArrayEquals(source, client, "Frame $step")
        }
    }
}
