package ca.saboor.discs.visualizer

import com.github.retrooper.packetevents.protocol.world.chunk.LightData
import java.util.BitSet
import java.util.concurrent.ConcurrentHashMap

internal data class LightChunk(val world: String, val x: Int, val z: Int)

/** Light propagation can arrive several ticks after the corresponding block change. */
internal class LightWindow {
    private val until = ConcurrentHashMap<LightChunk, Long>()

    fun mark(world: String, x: Int, z: Int, now: Long = System.nanoTime()) {
        val deadline = now + 500_000_000L
        for (dx in -1..1) for (dz in -1..1) until[LightChunk(world, x + dx, z + dz)] = deadline
    }

    fun active(key: LightChunk, now: Long = System.nanoTime()) = until[key]?.let { now < it } == true
    fun expire(now: Long) = until.entries.removeIf { now >= it.value }
    fun empty() = until.isEmpty()
}

/** Merge partial updates by section. A later empty mask supersedes an earlier data array. */
internal class DeferredLighting {
    private class Plane {
        val mask = BitSet()
        val empty = BitSet()
        private val values = HashMap<Int, ByteArray>()
        private var indexed = false

        fun merge(present: BitSet, cleared: BitSet, arrays: Array<ByteArray>) {
            // 1.16 uses a fixed array indexed by section. Later versions pack set bits in order.
            if (arrays.size != present.cardinality()) indexed = true
            var idx = 0
            var bit = present.nextSetBit(0)
            while (bit >= 0) {
                values[bit] = arrays[if (indexed) bit else idx++]
                bit = present.nextSetBit(bit + 1)
            }
            values.keys.removeIf { cleared[it] && !present[it] }
            mask.andNot(cleared)
            mask.or(present)
            empty.or(cleared)
            empty.andNot(present)
        }

        fun data(): Array<ByteArray> {
            if (indexed) return Array(18) { values[it] ?: byteArrayOf() }
            var bit = -1
            return Array(mask.cardinality()) {
                bit = mask.nextSetBit(bit + 1)
                values.getValue(bit)
            }
        }
    }

    private val block = Plane()
    private val sky = Plane()
    private var trust = false

    fun merge(data: LightData) {
        trust = data.isTrustEdges
        block.merge(data.blockLightMask, data.emptyBlockLightMask, data.blockLightArray)
        sky.merge(data.skyLightMask, data.emptySkyLightMask, data.skyLightArray)
    }

    fun snapshot(): LightData {
        val skyData = sky.data()
        val blockData = block.data()
        return LightData(trust, block.mask, sky.mask, block.empty, sky.empty,
            skyData.size, blockData.size, skyData, blockData)
    }
}
