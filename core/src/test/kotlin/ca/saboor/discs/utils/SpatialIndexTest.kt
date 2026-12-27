package ca.saboor.discs.utils

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class SpatialIndexTest {
    @Test fun `moving worlds cells and disconnecting leave no old audience entries`() {
        val index = SpatialIndex<String, String>()
        index.put("player", "world", -32.1, 64.0, 31.9, "old")
        assertEquals(listOf("old"), index.nearby("world", -32.0, 64.0, 32.0, 1.0))
        index.put("player", "nether", 100.0, 50.0, 100.0, "new")
        assertTrue(index.nearby("world", -32.0, 64.0, 32.0, 2.0).isEmpty())
        assertEquals(listOf("new"), index.nearby("nether", 100.0, 50.0, 100.0, 0.0))
        index.remove("player")
        assertTrue(index.nearby("nether", 100.0, 50.0, 100.0, 64.0).isEmpty())
    }

    @Test fun `indexed audience matches a full three dimensional scan at cell boundaries`() {
        val index = SpatialIndex<Int, Int>()
        val random = kotlin.random.Random(123)
        val points = List(1000) { Triple(random.nextDouble(-256.0, 256.0), random.nextDouble(-50.0, 150.0), random.nextDouble(-256.0, 256.0)) }
        points.forEachIndexed { i, (x, y, z) -> index.put(i, if (i % 2 == 0) "world" else "other", x, y, z, i) }
        for (range in listOf(0.0, 1.0, 32.0, 64.0, 128.0)) for (x in listOf(-32.0, -0.01, 0.0, 31.99)) {
            val expected = points.indices.filter { i ->
                val p = points[i]
                i % 2 == 0 && (p.first - x) * (p.first - x) + (p.second - 50) * (p.second - 50) + p.third * p.third <= range * range
            }.toSet()
            assertEquals(expected, index.nearby("world", x, 50.0, 0.0, range).toSet())
            assertEquals(expected.isNotEmpty(), index.hasNearby("world", x, 50.0, 0.0, range))
        }
        index.clear()
        assertTrue(index.nearby("world", 0.0, 0.0, 0.0, 256.0).isEmpty())
    }

    @Test fun `in-cell moves replace the value without retaining old positions or disturbing neighbors`() {
        val index = SpatialIndex<Int, String>()
        index.put(1, "world", -1.0, 64.0, 0.0, "old")
        index.put(2, "world", -3.0, 64.0, 0.0, "neighbor")
        index.put(1, "world", -2.0, 67.0, 0.0, "new")
        assertFalse(index.hasNearby("world", -1.0, 64.0, 0.0, 1.0))
        assertEquals(listOf("new"), index.nearby("world", -2.0, 67.0, 0.0, 0.0))
        assertEquals(setOf("new", "neighbor"), index.nearby("world", -2.0, 64.0, 0.0, 3.0).toSet())
        index.remove(1)
        assertEquals(listOf("neighbor"), index.nearby("world", -3.0, 64.0, 0.0, 1.0))
    }

    @Test fun `sparse queries stay bounded across the entire coordinate range`() {
        val index = SpatialIndex<Int, String>()
        index.put(1, "world", -1.0, 64.0, 32.0, "near")
        index.put(2, "world", 10_000.0, 64.0, 0.0, "far")
        index.put(3, "other", 0.0, 64.0, 0.0, "different world")
        assertEquals(listOf("near"), index.nearby("world", 0.0, 64.0, 0.0, 256.0))
        assertEquals(setOf("near", "far"), index.nearby("world", 0.0, 64.0, 0.0, Double.MAX_VALUE).toSet())
        assertFalse(index.hasNearby("empty", 0.0, 64.0, 0.0, Double.MAX_VALUE))
        assertFalse(index.hasNearby("world", -1.0, 64.0, 32.0, -1.0))
        assertTrue(index.nearby("world", 0.0, 64.0, 0.0, Double.NaN).isEmpty())
    }
}
