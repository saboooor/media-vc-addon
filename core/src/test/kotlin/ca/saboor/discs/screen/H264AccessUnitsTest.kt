package ca.saboor.discs.screen

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class H264AccessUnitsTest {
    private val aud = byteArrayOf(0, 0, 0, 1, 9)
    private val maxFrame = 4 * 1024 * 1024

    @Test fun `buffer growth and mixed start codes preserve earlier pictures and their key flags`() {
        val frames = mutableListOf<Pair<ByteArray, Boolean>>()
        val parser = H264AccessUnits { bytes, key -> frames += bytes to key }
        val first = aud + byteArrayOf(-16, 0, 0, 1, 0x65, 0, 0, 3, 1, 9)
        val second = aud + byteArrayOf(-16, 0, 0, 0, 1, 0x41) + ByteArray(128 * 1024) { 42 }
        val third = aud + byteArrayOf(-16, 0, 0, 1, 0x65, 7)
        // A three-byte delimiter is normalized to the same four-byte start code as FFmpeg's AUD.
        (first + second.copyOfRange(1, second.size) + third).forEach { parser.accept(it.toInt()) }
        parser.finish()
        assertEquals(listOf(true, false, true), frames.map { it.second })
        listOf(first, second, third).forEachIndexed { i, expected -> assertArrayEquals(expected, frames[i].first) }
    }

    @Test fun `a maximum size picture leaves room for the next delimiter`() {
        val sizes = mutableListOf<Int>()
        val parser = H264AccessUnits { bytes, _ -> sizes.add(bytes.size) }
        aud.forEach { parser.accept(it.toInt()) }
        repeat(maxFrame - aud.size) { parser.accept(42) }
        aud.forEach { parser.accept(it.toInt()) }
        assertEquals(listOf(maxFrame), sizes)
    }

    @Test fun `lookahead bytes cannot leak into an oversized final picture`() {
        val parser = H264AccessUnits { _, _ -> fail<Unit>("Oversized picture was emitted") }
        assertThrows(IllegalArgumentException::class.java) {
            repeat(maxFrame + 1) { parser.accept(42) }
            parser.finish()
        }
    }
}
