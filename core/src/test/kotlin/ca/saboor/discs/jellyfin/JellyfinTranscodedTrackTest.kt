package ca.saboor.discs.jellyfin

import ca.saboor.discs.PlaybackControls
import ca.saboor.discs.audio.AudioFilterConfig
import java.io.EOFException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import su.plo.voice.lavaplayer.libs.com.sedmelluq.discord.lavaplayer.format.StandardAudioDataFormats
import su.plo.voice.lavaplayer.libs.com.sedmelluq.discord.lavaplayer.player.AudioPlayer
import su.plo.voice.lavaplayer.libs.com.sedmelluq.discord.lavaplayer.player.DefaultAudioPlayerManager
import su.plo.voice.lavaplayer.libs.com.sedmelluq.discord.lavaplayer.player.event.AudioEventAdapter
import su.plo.voice.lavaplayer.libs.com.sedmelluq.discord.lavaplayer.tools.FriendlyException
import su.plo.voice.lavaplayer.libs.com.sedmelluq.discord.lavaplayer.track.AudioTrack
import su.plo.voice.lavaplayer.libs.com.sedmelluq.discord.lavaplayer.track.AudioTrackInfo
import su.plo.voice.lavaplayer.libs.com.sedmelluq.discord.lavaplayer.track.BaseAudioTrack
import su.plo.voice.lavaplayer.libs.com.sedmelluq.discord.lavaplayer.track.playback.ImmutableAudioFrame
import su.plo.voice.lavaplayer.libs.com.sedmelluq.discord.lavaplayer.track.playback.LocalAudioTrackExecutor

class JellyfinTranscodedTrackTest {
    private class Response(val frames: Int, val error: Exception? = null, val firstMs: Long = 0,
        val data: ByteArray = byteArrayOf(1)) :
        BaseAudioTrack(AudioTrackInfo("Movie", "", 0, "audio", true, null)) {
        override fun process(executor: LocalAudioTrackExecutor) {
            val format = executor.processingContext.outputFormat
            executor.executeProcessingLoop({
                repeat(frames) { n ->
                    executor.audioBuffer.consume(ImmutableAudioFrame(firstMs + n * format.frameDuration(), data, 100, format))
                }
                if (error != null) throw error
            }, null)
        }
    }

    private fun play(
        track: JellyfinTranscodedTrack,
        expectError: Boolean = false,
        pcm: MutableList<ByteArray>? = null,
        onFirstFrame: ((AudioPlayer) -> Unit)? = null,
    ): List<Long> {
        val manager = DefaultAudioPlayerManager()
        if (pcm != null) manager.configuration.outputFormat = StandardAudioDataFormats.DISCORD_PCM_S16_LE
        val player = manager.createPlayer()
        player.setFrameBufferDuration(JellyfinTranscodedTrack.BUFFER_MS)
        val errors = ConcurrentLinkedQueue<FriendlyException>()
        player.addListener(object : AudioEventAdapter() {
            override fun onTrackException(player: AudioPlayer, track: AudioTrack, exception: FriendlyException) {
                errors.add(exception)
            }
        })
        try {
            player.playTrack(track)
            val frames = mutableListOf<Long>()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (System.nanoTime() < deadline && (player.playingTrack != null || (expectError && errors.isEmpty()))) {
                val frame = player.provide()
                if (frame != null) {
                    if (frames.isEmpty()) onFirstFrame?.invoke(player)
                    pcm?.add(frame.data)
                    frames.add(frame.timecode)
                } else Thread.sleep(2)
            }
            assertNull(player.playingTrack)
            assertEquals(expectError, errors.isNotEmpty())
            return frames
        } finally {
            player.destroy()
            manager.shutdown()
        }
    }

    @Test fun `a movie reconnect blends the last stereo frame once and drains the final frame`() {
        fun stereo(sample: Int) = ByteBuffer.allocate(3840).order(ByteOrder.LITTLE_ENDIAN).apply {
            repeat(960) { putShort(sample.toShort()); putShort((-sample).toShort()) }
        }.array()
        val before = stereo(12_000)
        val after = stereo(-12_000)
        val resumed = mutableListOf<Long>()
        val track = JellyfinTranscodedTrack(Response(150, data = before), 6_000, { at ->
            resumed.add(at)
            if (resumed.size == 1) Response(0, InterruptedMovieStream())
            else Response(151, firstMs = 20, data = after)
        })
        track.userData = PlaybackControls()
        val pcm = mutableListOf<ByteArray>()
        val frames = play(track, pcm = pcm)
        assertEquals(listOf(2980L, 2980L), resumed)
        assertEquals((0L until 6000L step 20).toList(), frames)
        assertArrayEquals(stereo(12_000), pcm[148])
        val join = ByteBuffer.wrap(pcm[149]).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        assertEquals(12_000, join[0].toInt())
        assertEquals(-12_000, join[1].toInt())
        assertEquals(12_000, join[960].toInt())
        assertTrue(join[1440].toInt() in -30..0)
        assertEquals(-12_000, join[1918].toInt())
        assertEquals(12_000, join[1919].toInt())
        assertTrue((2..1918 step 2).all { join[it] <= join[it - 2] && join[it] == (-join[it + 1]).toShort() })
        assertArrayEquals(stereo(-12_000), pcm[150])
        assertArrayEquals(stereo(-12_000), pcm.last())
    }

    @Test fun `a stereo language switch overlaps one frame without repeating its timecode`() {
        val selected = JellyfinClient.AudioTrack(2, "German", "deu", false, "item")
        val before = ByteArray(3840) { 1 }
        val after = ByteArray(3840) { 2 }
        var switchAt = -1L
        val track = JellyfinTranscodedTrack(Response(600, data = before), 12_000, { error("Lost selection") },
            reloadAudio = { at, language ->
                check(language == selected)
                switchAt = at
                Response((12_000 - at.toInt()) / 20, data = after)
            })
        track.userData = PlaybackControls()
        val pcm = mutableListOf<ByteArray>()
        val frames = play(track, pcm = pcm) { assertTrue(track.queueLanguage(selected, 0)) }
        assertEquals((0L until 12_000L step 20).toList(), frames)
        val join = pcm[frames.indexOf(switchAt)]
        assertEquals(1, join.first().toInt())
        assertEquals(2, join.last().toInt())
        assertArrayEquals(after, pcm.last())
    }

    @Test fun `a tempo filter keeps its own sample clock on movie reconnect`() {
        val resumed = mutableListOf<Long>()
        val frame = ByteArray(3840)
        val track = JellyfinTranscodedTrack(Response(150, data = frame), 6_000, { at ->
            resumed.add(at)
            Response(150, data = frame)
        })
        track.userData = PlaybackControls(initialFilterConfig = AudioFilterConfig(tempo = 1.25))
        val frames = play(track, pcm = mutableListOf())
        assertEquals(listOf(3000L), resumed)
        assertEquals((0L until 6000L step 20).toList(), frames)
    }

    @Test fun `Opus responses timestamped at the end of each frame never add gaps on reconnect`() {
        val resumed = mutableListOf<Long>()
        val track = JellyfinTranscodedTrack(Response(160, firstMs = 20), 9600, { at ->
            resumed.add(at)
            Response(160, firstMs = 20)
        })
        assertEquals((0L until 9600L step 20).toList(), play(track))
        assertEquals(listOf(3200L, 6400L), resumed)
    }

    @Test fun `a clean cut and a partial frame both resume the selected language on one timeline`() {
        val selected = JellyfinClient.AudioTrack(2, "English", "eng", false, "item")
        val resumed = mutableListOf<Long>()
        val track = JellyfinTranscodedTrack(Response(50), 67_000, { error("Lost selection") },
            startPositionMs = 60_000, selectedAudioTrack = selected, reloadAudio = { at, language ->
                check(selected == language)
                resumed.add(at)
                if (at == 61_000L) Response(100, RuntimeException(EOFException())) else Response(200)
            })
        assertEquals((0L until 7000L step 20).toList(), play(track))
        assertEquals(listOf(61_000L, 63_000L), resumed)
    }

    @Test fun `changing language during playback keeps the voice clock and queued frames`() {
        val controls = PlaybackControls()
        val selected = JellyfinClient.AudioTrack(2, "German", "deu", false, "item")
        val requests = mutableListOf<Long>()
        val track = JellyfinTranscodedTrack(Response(600), 12_000, { error("Lost selection") },
            audioTracks = { listOf(selected) }, reloadAudio = { at, language ->
                check(language == selected)
                requests.add(at)
                Response((12_000 - at.toInt()) / 20)
            })
        track.userData = controls
        val frames = play(track) { player ->
            controls.attach(player)
            controls.frameSent(player, 0)
            assertTrue(controls.selectJellyfinAudioTrack(selected))
            assertSame(track, player.playingTrack)
            assertEquals(0L, controls.transmittedPositionMs)
            assertEquals(selected, track.restartAt(5000).selectedAudioTrack)
        }
        assertEquals((0L until 12_000L step 20).toList(), frames)
        assertTrue(requests.single() in 20L until 12_000L)
    }

    @Test fun `switching back during a language probe keeps the original stream`() {
        val selected = JellyfinClient.AudioTrack(2, "German", "deu", false, "item")
        lateinit var track: JellyfinTranscodedTrack
        var probes = 0
        track = JellyfinTranscodedTrack(Response(600), 12_000, { error("Discarded the original stream") },
            reloadAudio = { _, language ->
                check(language == selected)
                probes++
                check(track.queueLanguage(null, 100))
                Response(0, IllegalStateException("Canceled track was played"))
            })
        val frames = play(track) { assertTrue(track.queueLanguage(selected, 0)) }
        assertEquals(1, probes)
        assertNull(track.selectedAudioTrack)
        assertEquals((0L until 12_000L step 20).toList(), frames)
    }

    @Test fun `a rejected language keeps the current audio and restores the selection`() {
        val selected = JellyfinClient.AudioTrack(2, "German", "deu", false, "item")
        var probes = 0
        val track = JellyfinTranscodedTrack(Response(600), 12_000, { error("Discarded the original stream") },
            reloadAudio = { _, language ->
                check(language == selected)
                probes++
                throw FriendlyException("Unavailable", FriendlyException.Severity.COMMON, null)
            })
        val frames = play(track) { assertTrue(track.queueLanguage(selected, 0)) }
        assertEquals(1, probes)
        assertNull(track.selectedAudioTrack)
        assertEquals((0L until 12_000L step 20).toList(), frames)
    }

    @Test fun `a failed language probe never undoes a newer request`() {
        val first = JellyfinClient.AudioTrack(2, "German", "deu", false, "item")
        val next = JellyfinClient.AudioTrack(3, "French", "fra", false, "item")
        lateinit var track: JellyfinTranscodedTrack
        val probes = mutableListOf<JellyfinClient.AudioTrack?>()
        track = JellyfinTranscodedTrack(Response(600), 12_000, { error("Lost selection") },
            reloadAudio = { at, language ->
                probes.add(language)
                if (language == first) {
                    check(track.queueLanguage(next, 100))
                    throw FriendlyException("Unavailable", FriendlyException.Severity.COMMON, null)
                }
                Response((12_000 - at.toInt()) / 20)
            })
        val frames = play(track) { assertTrue(track.queueLanguage(first, 0)) }
        assertEquals(listOf(first, next), probes)
        assertEquals(next, track.selectedAudioTrack)
        assertEquals((0L until 12_000L step 20).toList(), frames)
    }

    @Test fun `losing the movie grant during a switch still stops playback`() {
        val selected = JellyfinClient.AudioTrack(2, "German", "deu", false, "item")
        val track = JellyfinTranscodedTrack(Response(600), 12_000, { error("Lost selection") },
            reloadAudio = { _, _ -> throw JellyfinException("Jellyfin connection changed") })
        val frames = play(track, expectError = true) { assertTrue(track.queueLanguage(selected, 0)) }
        assertTrue(frames.size < 600)
    }

    @Test fun `a normal last frame and unknown duration never reopen`() {
        for (duration in listOf(0L, 1000L, 1200L)) {
            val track = JellyfinTranscodedTrack(Response(50), duration, { error("Unexpected restart") })
            assertEquals(50, play(track).size)
        }
    }

    @Test fun `repeated short responses stop after the retry budget`() {
        val resumed = mutableListOf<Long>()
        val track = JellyfinTranscodedTrack(Response(10), 120_000, { at -> resumed.add(at); Response(10) })
        play(track, expectError = true)
        assertEquals(listOf(200L, 400L, 600L), resumed)
    }

    @Test fun `a linked movie waits through a short first response and releases both full and final queues`() {
        for (frames in listOf(120, 300)) {
            val manager = DefaultAudioPlayerManager()
            val player = manager.createPlayer()
            val controls = PlaybackControls()
            val gate = controls.videoPreroll
            val resume = CountDownLatch(1)
            val track = JellyfinTranscodedTrack(Response(1), (frames + 1) * 20L, {
                check(resume.await(5, TimeUnit.SECONDS))
                Response(frames)
            })
            try {
                gate.begin()
                gate.allowJellyfinStartup(gate.ticket())
                player.setFrameBufferDuration(JellyfinTranscodedTrack.BUFFER_MS)
                player.playTrack(track)
                controls.attach(player)
                gate.ready(gate.ticket())
                assertTrue(gate.waiting())
                resume.countDown()
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
                while (gate.waiting() && System.nanoTime() < deadline) Thread.sleep(2)
                assertFalse(gate.waiting())
                assertFalse(track.priming)
                assertEquals(0L, player.provide().timecode)
            } finally {
                resume.countDown()
                controls.detach(player)
                player.destroy()
                manager.shutdown()
            }
        }
    }

    @Test fun `a stalled movie header can restart at the same timestamp within the retry budget`() {
        val resumed = mutableListOf<Long>()
        val track = JellyfinTranscodedTrack(Response(0, InterruptedMovieStream()), 10_000, { at ->
            resumed.add(at)
            Response(500)
        })
        assertEquals((0L until 10_000L step 20).toList(), play(track))
        assertEquals(listOf(0L), resumed)
    }

    @Test fun `startup and decoder errors are not treated as interruptions`() {
        for (response in listOf(Response(0, EOFException()), Response(10, IllegalArgumentException()))) {
            var resumed = false
            val track = JellyfinTranscodedTrack(response, 120_000, { resumed = true; Response(0) })
            play(track, expectError = true)
            assertFalse(resumed)
        }
    }
}
