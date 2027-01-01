package ca.saboor.discs.jellyfin

import java.io.EOFException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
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
    private class Response(val frames: Int, val error: Exception? = null) :
        BaseAudioTrack(AudioTrackInfo("Movie", "", 0, "audio", true, null)) {
        override fun process(executor: LocalAudioTrackExecutor) {
            val format = executor.processingContext.outputFormat
            executor.executeProcessingLoop({
                repeat(frames) { n ->
                    executor.audioBuffer.consume(ImmutableAudioFrame(n * format.frameDuration(), byteArrayOf(1), 100, format))
                }
                if (error != null) throw error
            }, null)
        }
    }

    private fun play(track: JellyfinTranscodedTrack, expectError: Boolean = false): List<Long> {
        val manager = DefaultAudioPlayerManager()
        val player = manager.createPlayer()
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
                if (frame != null) frames.add(frame.timecode) else Thread.sleep(2)
            }
            assertNull(player.playingTrack)
            assertEquals(expectError, errors.isNotEmpty())
            return frames
        } finally {
            player.destroy()
            manager.shutdown()
        }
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

    @Test fun `startup and decoder errors are not treated as interruptions`() {
        for (response in listOf(Response(0, EOFException()), Response(10, IllegalArgumentException()))) {
            var resumed = false
            val track = JellyfinTranscodedTrack(response, 120_000, { resumed = true; Response(0) })
            play(track, expectError = true)
            assertFalse(resumed)
        }
    }
}
