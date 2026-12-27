package ca.saboor.discs.screen

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.nio.ByteBuffer

class ScreenFramePacketsTest {
    @Test fun `direct fragments match the protocol at every header boundary`() {
        for (size in listOf(1, 32711, 32712, 32713, 65460, 65461, ScreenFramePackets.MAX_BYTES)) {
            val data = ByteArray(size) { (it * 23).toByte() }
            val expected = ByteBuffer.allocate(36 + size)
            for (word in intArrayOf(3, 2, 1, 1280, 720, 7, 11, 1, 0)) expected.putInt(word)
            expected.put(data)
            val body = ByteBuffer.allocate(expected.capacity())
            ScreenFramePackets.emit(14, 18, 3, 2, 1, 1280, 720, 7, 11, true, data) { bytes ->
                assertTrue(bytes.size in 17..32764)
                val packet = ByteBuffer.wrap(bytes)
                assertEquals(14, packet.int)
                assertEquals(18, packet.int)
                assertEquals(expected.capacity(), packet.int)
                assertEquals(body.position(), packet.int)
                body.put(packet)
            }
            assertEquals(body.capacity(), body.position())
            assertArrayEquals(expected.array(), body.array())
            assertArrayEquals(expected.array().copyOfRange(36, expected.capacity()), data)
        }
    }

    @Test fun `jpeg defaults and predictive frames retain their codec and keyframe flags`() {
        for ((codec, keyframe) in listOf(0 to true, 1 to false)) {
            var fragments = 0
            ScreenFramePackets.emit(1, 2, 1, 1, codec, 32, 32, 3, 4, keyframe, byteArrayOf(42)) { bytes ->
                val packet = ByteBuffer.wrap(bytes)
                assertEquals(codec, packet.getInt(24))
                assertEquals(if (keyframe) 1 else 0, packet.getInt(44))
                assertEquals(42.toByte(), bytes.last())
                fragments++
            }
            assertEquals(1, fragments)
        }
    }
}
