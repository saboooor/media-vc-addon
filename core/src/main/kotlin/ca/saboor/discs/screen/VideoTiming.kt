package ca.saboor.discs.screen

import java.nio.ByteBuffer
import java.util.UUID

/** Target on the voice channel's 20 ms packet timeline, independent of wall clocks. */
data class VideoTiming(val targetMs: Long, val sources: List<UUID>, val leadMs: Int = 0) {
    fun encode(anchor: Int, frame: Int, buffered: Boolean = false): ByteArray {
        require(sources.size in 1..4)
        val buffer = ByteBuffer.allocate((if (buffered) 20 else 16) + 16 * sources.size)
            .putInt(anchor).putInt(frame).putLong(targetMs)
        if (buffered) buffer.putInt(leadMs.coerceIn(0, 500))
        sources.forEach { buffer.putLong(it.mostSignificantBits).putLong(it.leastSignificantBits) }
        return buffer.array()
    }
}
