package ca.saboor.discs.screen

import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test

class H264StreamEncoderTest {
    @Test fun `AUD parser survives fragmented start codes and finds IDR units`() {
        val result = mutableListOf<Pair<ByteArray, Boolean>>()
        val parser = H264AccessUnits { data, key -> result += data to key }
        val first = byteArrayOf(0, 0, 0, 1, 9, -16, 0, 0, 1, 0x65, 5, 6)
        val second = byteArrayOf(0, 0, 0, 1, 9, -16, 0, 0, 1, 0x41, 7)
        (first + second).forEach { parser.accept(it.toInt()) }
        parser.finish()
        assertEquals(2, result.size)
        assertArrayEquals(first, result[0].first); assertTrue(result[0].second)
        assertArrayEquals(second, result[1].first); assertFalse(result[1].second)
    }

    @Test fun `native encoder emits bounded dependent frames and stops accepting input on close`() {
        val frames = encodeFrames(fps = 10) { index ->
            val raw = ByteArray(128 * 72 * 3) { 40 }
            val left = index % 20
            for (y in 10..30) for (x in left..left + 20) raw[(y * 128 + x) * 3] = 200.toByte()
            raw
        }
        assertTrue(frames.first().second)
        assertTrue(frames.any { !it.second })
        assertTrue(frames.all { it.first.size <= 4 * 1024 * 1024 })
        val keySize = frames.first().first.size
        assertTrue(frames.filterNot { it.second }.map { it.first.size }.average() < keySize)
    }

    @Test fun `independent screen frames recover immediately after client queue drops`() {
        val frames = encodeFrames(fps = 30, keyframeInterval = 1) { index ->
            ByteArray(128 * 72 * 3) { (it + index).toByte() }
        }
        assertTrue(frames.all { it.second }, "Every screen frame must be independently decodable after a gap")
    }

    private fun encodeFrames(
        fps: Int,
        keyframeInterval: Int = fps,
        input: (Int) -> ByteArray
    ): List<Pair<ByteArray, Boolean>> {
        val available = runCatching {
            val process = ProcessBuilder("ffmpeg", "-hide_banner", "-encoders").redirectErrorStream(true).start()
            val text = process.inputStream.bufferedReader().use { it.readText() }
            process.waitFor() == 0 && text.contains("libx264")
        }.getOrDefault(false)
        assumeTrue(available, "FFmpeg libx264 required")

        val output = LinkedBlockingQueue<Pair<ByteArray, Boolean>>()
        val frames = mutableListOf<Pair<ByteArray, Boolean>>()
        val encoder = H264StreamEncoder("ffmpeg", 128, 72, fps, 1000, keyframeInterval) { _, _, data, key ->
            output.add(data to key)
        }
        try {
            // Startup can coalesce pending raw frames. Keep feeding until eight pictures actually arrive.
            val started = System.nanoTime()
            var index = 0
            while (frames.size < 8 && System.nanoTime() - started < TimeUnit.SECONDS.toNanos(5)) {
                assertTrue(encoder.submit(input(index++)), "Encoder stopped after ${frames.size} pictures")
                output.poll(1000L / fps, TimeUnit.MILLISECONDS)?.let(frames::add)
            }
            assertEquals(8, frames.size, "Timed out waiting for encoded pictures")
            assertFalse(encoder.failed)
        } finally {
            encoder.close()
        }
        assertFalse(encoder.submit(ByteArray(128 * 72 * 3)))
        return frames
    }
}
