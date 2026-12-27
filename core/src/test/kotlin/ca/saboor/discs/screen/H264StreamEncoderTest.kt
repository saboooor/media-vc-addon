package ca.saboor.discs.screen

import java.util.Collections
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test

class H264StreamEncoderTest {
    @Test fun `framing rejects malformed lengths and accepts the largest picture without lookahead`() {
        val limit = ScreenFramePackets.MAX_BYTES
        assertEquals(limit, H264Packet.length("0,0,0,1,$limit,0"))
        for (line in listOf("error", "0,0,0,1,0,0", "0,0,0,1,-1,0", "0,0,0,1,${limit + 1},0")) {
            assertThrows(IllegalArgumentException::class.java) { H264Packet.length(line) }
        }
        assertThrows(IllegalStateException::class.java) { H264Packet.keyframe(byteArrayOf(0, 0, 1, 9)) }
    }

    @Test fun `packet lengths are bounded and slice types handle both start code lengths`() {
        assertEquals(678, H264Packet.length("0, 0, 0, 1,  678, 0x1122, S=1"))
        assertThrows(IllegalArgumentException::class.java) { H264Packet.length("0,0,0,1,4194305,0") }
        assertTrue(H264Packet.keyframe(byteArrayOf(0,0,0,1,9,0,0,1,0x65)))
        assertFalse(H264Packet.keyframe(byteArrayOf(0,0,0,1,0x41)))
    }

    @Test fun `first picture is delivered without a second input or closing stdin`() {
        assumeTrue(runCatching { ProcessBuilder("ffmpeg", "-version").redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD).start().waitFor() == 0 }.getOrDefault(false))
        val ready = CountDownLatch(1)
        H264StreamEncoder("ffmpeg", 640, 360, 1, 4000) { _, number, data, key, _ ->
            if (number == 0 && key && data.size > 16384) ready.countDown()
        }.use { encoder ->
            assertTrue(encoder.submit(kotlin.random.Random(42).nextBytes(640 * 360 * 3)))
            assertTrue(ready.await(3, TimeUnit.SECONDS))
        }
    }

    @Test fun `startup burst preserves the first and most recent picture with their timestamps`() {
        assumeTrue(runCatching { ProcessBuilder("ffmpeg", "-version").redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD).start().waitFor() == 0 }.getOrDefault(false))
        val ready = CountDownLatch(1)
        val timestamps = Collections.synchronizedList(mutableListOf<Long>())
        val sources = listOf(java.util.UUID.randomUUID())
        H264StreamEncoder("ffmpeg", 128, 72, 25, 1000, keyframeInterval = 1) { _, _, _, _, timing ->
            timestamps.add(timing!!.targetMs)
            if (timing.targetMs == 480L) ready.countDown()
        }.use { encoder ->
            val pixels = ByteArray(128 * 72 * 3)
            repeat(13) { n -> assertTrue(encoder.submit(pixels, VideoTiming(n * 40L, sources))) }
            assertTrue(ready.await(3, TimeUnit.SECONDS))
            assertEquals(0L, timestamps.first())
            assertEquals(480L, timestamps.last())
        }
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
        val encoder = H264StreamEncoder("ffmpeg", 128, 72, fps, 1000, keyframeInterval) { _, _, data, key, _ ->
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
