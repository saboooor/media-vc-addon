package ca.saboor.discs

import ca.saboor.discs.event.JukeboxBassLamps.Link
import ca.saboor.discs.event.JukeboxBassLamps.Position
import ca.saboor.discs.event.LightEffectMaskSnapshot
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import ca.saboor.discs.visualizer.*
import com.github.retrooper.packetevents.protocol.world.chunk.LightData
import java.util.BitSet

class PlayerLightEffectsTest {
    @Test fun `beacon mask includes shutter across section boundary and isolates worlds`() {
        val lamp = Position("world", -1, 15, -17)
        val snapshot = LightEffectMaskSnapshot(listOf(Link(lamp, lamp, originalData = "minecraft:beacon", shutterData = "minecraft:glass")))
        assertEquals("minecraft:beacon", snapshot.blocks[lamp])
        assertEquals("minecraft:glass", snapshot.blocks[lamp.copy(y = 16)])
        assertEquals(2, snapshot.chunk("world", -1, -2).size)
        assertTrue(snapshot.chunk("other", -1, -2).isEmpty())
        val window = LightWindow()
        val spill = LightChunk("world", 0, -1)
        assertFalse(window.active(spill))
        window.mark("world", -1, -2, 0)
        assertTrue(window.active(spill, 499_999_999L))
        assertFalse(window.active(spill, 500_000_000L))
        assertFalse(window.active(LightChunk("other", -1, -2), 0))
        assertFalse(window.active(LightChunk("world", 1, -2), 0))
        window.expire(500_000_000L)
        assertFalse(window.active(spill))
    }

    @Test fun `unlinking removes masks while old immutable snapshot remains valid`() {
        val lamp = Position("world", 0, -64, 0)
        val links = mutableListOf(Link(lamp, lamp, originalData = "minecraft:light[level=12]", theatre = true))
        val before = LightEffectMaskSnapshot(links)
        links.clear()
        val after = LightEffectMaskSnapshot(links)
        assertEquals("minecraft:light[level=12]", before.blocks[lamp])
        assertTrue(after.blocks.isEmpty())
        assertTrue(after.chunk("world", 0, 0).isEmpty())
    }

    @Test fun `legacy sky light uses section indices and keeps the latest update`() {
        val pending = DeferredLighting()
        for (value in 1..2) {
            val sky = Array(18) { byteArrayOf() }
            sky[9] = byteArrayOf(value.toByte())
            pending.merge(LightData(true, BitSet(), BitSet().apply { set(9) },
                BitSet(), BitSet(), 18, 18, sky, Array(18) { byteArrayOf() }))
        }
        val snapshot = pending.snapshot()
        assertEquals(18, snapshot.skyLightArray.size)
        assertArrayEquals(byteArrayOf(2), snapshot.skyLightArray[9])
        assertTrue(snapshot.skyLightMask[9])
    }

    @Test fun `deferred sections merge in mask order and empty updates supersede old arrays`() {
        val pending = DeferredLighting()
        fun add(bit: Int, clear: Int) {
            pending.merge(LightData(true, BitSet().apply { set(bit) }, BitSet(),
                BitSet().apply { set(clear) }, BitSet(), 0, 1, emptyArray(), arrayOf(byteArrayOf(bit.toByte()))))
        }
        add(6, 4)
        add(3, 2)
        add(4, 6)
        val result = pending.snapshot()
        assertEquals(listOf(3, 4), result.blockLightArray.map { it.single().toInt() })
        assertTrue(result.emptyBlockLightMask[6])
        assertFalse(result.emptyBlockLightMask[4])
        assertEquals(2, result.blockLightCount)
    }

    @Test fun `loading a chunk visits only its linked positions and skips inactive lights`() {
        val lamps = List(1024) { Position("world", it * 16 - 1, 15, -17) }
        val lamp = lamps.first()
        val shutter = lamp.copy(y = 16)
        val links = lamps.map { Link(it, it, originalData = "beacon", shutterData = "glass") }
        val snapshot = LightEffectMaskSnapshot(links)
        val active = lamps.associateWith { "active" }
        val reads = mutableListOf<Position>()
        val visible = object : Map<Position, String> by active {
            override val entries: Set<Map.Entry<Position, String>> get() = error("Unexpected full frame scan")
            override fun get(key: Position): String? = active[key].also { reads.add(key) }
        }
        val updates = mutableMapOf<Position, String>()
        snapshot.forEachVisibleBlock("other", -1, -2, visible) { pos, data -> updates[pos] = data }
        snapshot.forEachVisibleBlock("world", -2, -2, visible) { pos, data -> updates[pos] = data }
        assertTrue(reads.isEmpty())
        snapshot.forEachVisibleBlock("world", -1, -2, visible) { pos, data -> updates[pos] = data }
        assertEquals(setOf(lamp, shutter), reads.toSet())
        assertEquals(2, reads.size)
        assertEquals(mapOf(lamp to "active"), updates)

        snapshot.forEachVisibleBlock("world", -1, -2, snapshot.blocks) { pos, data -> updates[pos] = data }
        assertEquals(mapOf(lamp to "beacon", shutter to "glass"), updates)
    }
}
