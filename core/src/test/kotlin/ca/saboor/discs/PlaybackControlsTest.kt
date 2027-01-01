package ca.saboor.discs

import java.lang.reflect.Proxy
import kotlinx.coroutines.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import su.plo.voice.lavaplayer.libs.com.sedmelluq.discord.lavaplayer.player.AudioPlayer
import su.plo.voice.lavaplayer.libs.com.sedmelluq.discord.lavaplayer.track.AudioTrack
import su.plo.voice.lavaplayer.libs.com.sedmelluq.discord.lavaplayer.track.AudioTrackInfo

class PlaybackControlsTest {
    @Test fun `pause suspends until resume failure or cancellation`() = runBlocking {
        val controls = PlaybackControls()
        fun waitForResume() = async(start = CoroutineStart.UNDISPATCHED) { controls.awaitResume() }
        controls.togglePause()
        val paused = waitForResume()
        assertFalse(paused.isCompleted)
        controls.togglePause()
        withTimeout(1000) { paused.await() }
        controls.togglePause()
        val cancelled = waitForResume()
        cancelled.cancelAndJoin()
        assertTrue(controls.paused)
        val failed = waitForResume()
        assertFalse(failed.isCompleted)
        controls.fail("decoder stopped")
        withTimeout(1000) { failed.await(); controls.awaitResume() }
        assertEquals("decoder stopped", controls.failure)
    }


    @Test fun `startup uses the pre-play duration and waits for the first transmitted clock`() {
        val decoder = Decoder()
        val controls = PlaybackControls()
        controls.attach(decoder.player, null, 87_000L)
        assertEquals(87_000L, controls.duration)
        assertEquals(0L, controls.position)
        controls.frameSent(decoder.player, 20L)
        assertEquals(90_000L, controls.duration)
        controls.detach(decoder.player)
        assertEquals(0L, controls.duration)
    }

    @Test fun `cuts and crossfades both preserve pause without inheriting the old position`() {
        val controls = PlaybackControls(initialVolume = 70, initialPositionMs = 12_000)
        controls.togglePause()
        val cut = controls.nextTrack()
        val fade = controls.nextTrack(gain = 0.0, cueMs = 2500)
        assertTrue(cut.paused)
        assertTrue(fade.paused)
        assertEquals(70, cut.volume)
        assertEquals(0L, cut.initialPositionMs)
        assertEquals(2500L, fade.initialPositionMs)
        assertEquals(0.0, fade.currentGain)
    }

    @Test fun `decoder failures do not wait for the frame transmission monitor`() {
        val controls = PlaybackControls()
        val decoder = java.util.concurrent.Executors.newSingleThreadExecutor { task ->
            Thread(task, "decoder-failure-test").apply { isDaemon = true }
        }
        try {
            synchronized(controls) {
                // Model transmission holding controls while waiting for a decoder whose
                // error callback must finish before releasing its own player lock.
                val callback = decoder.submit {
                    controls.fail("Sign-in required")
                    controls.fail("Later cleanup failure")
                }
                callback.get(2, java.util.concurrent.TimeUnit.SECONDS)
                assertEquals("Sign-in required", controls.failure)
            }
        } finally {
            decoder.shutdownNow()
        }
    }

    internal class Decoder(val seekable: Boolean = true, val stream: Boolean = false) {
        var filterFactory: su.plo.voice.lavaplayer.libs.com.sedmelluq.discord.lavaplayer.filter.PcmFilterFactory? = null
        var paused = false
        var volume = 100
        var position = 30_000L
        val track = proxy(AudioTrack::class.java) { name, args ->
            when (name) {
                "isSeekable" -> seekable
                "getInfo" -> AudioTrackInfo("Song", "Artist", 90_000L, "id", stream, null, null, null)
                "getDuration" -> 90_000L
                "getPosition" -> position
                "setPosition" -> { position = args!![0] as Long; null }
                else -> null
            }
        }
        val player = proxy(AudioPlayer::class.java) { name, args ->
            when (name) {
                "setFilterFactory" -> { filterFactory = args!![0] as? su.plo.voice.lavaplayer.libs.com.sedmelluq.discord.lavaplayer.filter.PcmFilterFactory; null }
                "getPlayingTrack" -> track
                "isPaused" -> paused
                "setPaused" -> { paused = args!![0] as Boolean; null }
                "getVolume" -> volume
                "setVolume" -> { volume = args!![0] as Int; null }
                else -> null
            }
        }
        companion object {
            private fun <T> proxy(type: Class<T>, call: (String, Array<out Any?>?) -> Any?): T = type.cast(
                Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { instance, method, args ->
                    when (method.name) {
                        "equals" -> instance === args!![0]
                        "hashCode" -> System.identityHashCode(instance)
                        else -> call(method.name, args)
                    }
                })
        }
    }

    @Test fun `resume and seek wait for transmitted audio regardless of the decoder position`() {
        val decoder = Decoder()
        val controls = PlaybackControls(initialPositionMs = 30_000)
        controls.attach(decoder.player)
        assertTrue(controls.position > 0L)
        assertTrue(controls.awaitingAudio)
        controls.togglePause()
        assertFalse(controls.awaitingAudio)
        controls.togglePause()
        assertTrue(controls.awaitingAudio)
        controls.frameSent(decoder.player, 30_000)
        assertFalse(controls.awaitingAudio)
        controls.seekTo(45_000)
        assertTrue(controls.awaitingAudio)
        controls.frameSent(decoder.player, 45_000)
        assertFalse(controls.awaitingAudio)
    }

    @Test fun `only the opening of a movie can target voice sequence zero before transmission`() {
        val decoder = Decoder()
        val controls = PlaybackControls()
        val ids = listOf(java.util.UUID.randomUUID())
        val gate = controls.videoPreroll
        controls.attach(decoder.player)
        gate.begin()
        gate.requestLead(gate.ticket(), 500)
        assertNull(controls.videoTiming(0, ids))
        gate.ready(gate.ticket())
        assertTrue(gate.waiting())
        val first = controls.videoTiming(0, ids)!!
        assertEquals(0L, first.targetMs)
        assertTrue(first.leadMs in 1..500)
        assertEquals(42L, controls.videoTiming(42, ids)!!.targetMs)
        assertNull(controls.transmittedPositionMs)
        controls.frameSent(decoder.player, 0, 0)
        assertEquals(42, controls.videoTiming(42, ids)!!.leadMs)
        controls.seekTo(0)
        assertNull(controls.videoTiming(0, ids))
    }

    @Test fun `screens follow voice sequence across late joins and invalidate timing at seek`() {
        val decoder = Decoder()
        val controls = PlaybackControls()
        val ids = listOf(java.util.UUID.randomUUID(), java.util.UUID.randomUUID())
        controls.attach(decoder.player)
        assertNull(controls.videoTiming(30_000, ids))
        controls.frameSent(decoder.player, 30_000, 1234)
        val timing = controls.videoTiming(30_040, ids)!!
        assertEquals(24_720L, timing.targetMs)
        val bytes = java.nio.ByteBuffer.wrap(timing.encode(17, 42))
        assertEquals(17, bytes.int)
        assertEquals(42, bytes.int)
        assertEquals(24_720L, bytes.long)
        assertEquals(ids, List(2) { java.util.UUID(bytes.long, bytes.long) })
        assertFalse(bytes.hasRemaining())
        assertNull(controls.videoTiming(45_000, ids))
        controls.seekTo(12_000)
        assertNull(controls.videoTiming(12_000, ids))
        controls.frameSent(decoder.player, 12_000, 1235)
        assertEquals(24_700L, controls.videoTiming(12_000, ids)?.targetMs)
    }

    @Test fun `background silence scan updates the ending without resetting transmitted playback`() {
        val decoder = Decoder()
        val controls = PlaybackControls()
        controls.attach(decoder.player)
        controls.frameSent(decoder.player, 42_000)
        controls.setSongEnd(80_000)
        assertEquals(80_000L, controls.duration)
        assertEquals(42_000L, controls.transmittedPositionMs)
        assertEquals(42_000L, controls.position)
        assertEquals(0L, controls.initialPositionMs)
        controls.frameSent(decoder.player, 42_020)
        assertEquals(42_020L, controls.transmittedPositionMs)
    }

    @Test fun `restart during the final second resumes there instead of wrapping to the beginning`() {
        val old = Decoder()
        val controls = PlaybackControls()
        controls.attach(old.player)
        controls.frameSent(old.player, 89_500)
        val restarted = controls.copyForRestart()
        val fresh = Decoder()
        restarted.attach(fresh.player)
        assertEquals(89_500L, fresh.position)
    }

    @Test fun `restart preserves transmitted position pause user filters and volume in fresh controls`() {
        val decoder = Decoder()
        val controls = PlaybackControls(initialVolume = 65)
        controls.attach(decoder.player)
        controls.frameSent(decoder.player, 12_340)
        val effects = ca.saboor.discs.audio.AudioFilterConfig(tempo = 1.25, pitchSemitones = 2.0)
        controls.applyFilterConfig(effects)
        controls.autoMixAnalysis = true
        controls.tempoAnalysis = true
        controls.setVisualizing(true, "lights")
        controls.setMixTempoFactor(0.95)
        controls.setGain(0.25)
        controls.togglePause()
        controls.fail("Old decoder failure")
        val restarted = controls.copyForRestart()
        assertEquals(12_340L, restarted.initialPositionMs)
        assertEquals(65, restarted.volume)
        assertEquals(effects, restarted.filterConfig)
        assertTrue(restarted.paused)
        assertTrue(restarted.autoMixAnalysis)
        assertFalse(restarted.tempoAnalysis, "Linked lights renew tempo requests; stale requests must not survive restart")
        assertTrue(restarted.visualizing)
        assertNull(restarted.failure)
        assertNull(restarted.transmittedPositionMs)
        assertNull(restarted.transitionPartner)
        assertEquals(0L, restarted.sentAudioMs)
        assertEquals(1.0, restarted.currentGain)
        assertEquals(1.0, restarted.mixTempoFactor)
        val fresh = Decoder()
        restarted.attach(fresh.player)
        assertEquals(12_340L, fresh.position)
        assertTrue(fresh.paused)
        assertEquals(65, fresh.volume)
        assertTrue(decoder.paused)
    }

    @Test fun `restart of non-seekable audio reconnects live without inventing a seek position`() {
        val decoder = Decoder(seekable = false)
        val controls = PlaybackControls()
        controls.attach(decoder.player)
        controls.frameSent(decoder.player, 42_000)
        assertEquals(0L, controls.copyForRestart().initialPositionMs)
    }

    @Test fun `restart while loading retains the requested starting position`() {
        val controls = PlaybackControls(initialPositionMs = 27_000)
        assertEquals(27_000L, controls.copyForRestart().initialPositionMs)
    }

    @Test fun `mix clock advances only for attached transmitted frames and is independent of seeks`() {
        val controls = PlaybackControls()
        val decoder = Decoder()
        controls.attach(decoder.player)
        assertEquals(0L, controls.sentAudioMs)
        controls.frameSent(decoder.player, 30_000)
        assertEquals(20L, controls.sentAudioMs)
        controls.seekTo(60_000)
        assertEquals(20L, controls.sentAudioMs)
        controls.frameSent(decoder.player, 60_000)
        assertEquals(40L, controls.sentAudioMs)
        controls.detach(decoder.player)
        controls.frameSent(decoder.player, 60_020)
        assertEquals(40L, controls.sentAudioMs)
    }

    @Test fun `video clock waits for transmitted audio after a seek`() {
        val controls = PlaybackControls()
        val decoder = Decoder()
        controls.attach(decoder.player)
        assertNull(controls.transmittedPositionMs)
        controls.frameSent(decoder.player, 30_000)
        assertEquals(30_000L, controls.transmittedPositionMs)
        controls.seekTo(60_000)
        assertEquals(60_000L, controls.position)
        assertNull(controls.transmittedPositionMs)
        controls.frameSent(decoder.player, 60_000)
        assertEquals(60_000L, controls.transmittedPositionMs)
    }

    @Test fun `pause and volume apply to both voice backends and late attachments`() {
        val controls = PlaybackControls()
        val pv = Decoder()
        controls.attach(pv.player)
        controls.togglePause()
        controls.changeVolume(-30)
        val svc = Decoder()
        controls.attach(svc.player)
        assertTrue(pv.paused)
        assertTrue(svc.paused)
        assertEquals(70, pv.volume)
        assertEquals(70, svc.volume)
        controls.togglePause()
        assertFalse(pv.paused)
        assertFalse(svc.paused)
    }

    @Test fun `seeking synchronizes both decoders and clamps to playable track bounds`() {
        val controls = PlaybackControls()
        val pv = Decoder()
        val svc = Decoder()
        controls.attach(pv.player)
        controls.attach(svc.player)
        controls.seekTo(45_000)
        assertEquals(45_000L, pv.position)
        assertEquals(pv.position, svc.position)
        controls.seekTo(-15_000)
        assertEquals(0L, pv.position)
        controls.seekTo(Long.MAX_VALUE)
        assertEquals(89_999L, pv.position)
        assertEquals(pv.position, svc.position)
    }

    @Test fun `live streams cannot seek and detached decoders receive no updates`() {
        val controls = PlaybackControls()
        val stream = Decoder(seekable = false)
        controls.attach(stream.player)
        controls.seekTo(0)
        assertEquals(30_000L, stream.position)
        controls.detach(stream.player)
        controls.togglePause()
        assertFalse(stream.paused)
    }

    @Test fun `a late backend joins the current playback position`() {
        val controls = PlaybackControls()
        val pv = Decoder()
        controls.attach(pv.player)
        controls.seekTo(60_000)
        val svc = Decoder()
        controls.attach(svc.player)
        assertEquals(60_000L, svc.position)
    }

    @Test fun `fade gain scales volume without changing the listener volume setting`() {
        val controls = PlaybackControls(initialVolume = 80, initialGain = 0.0)
        val decoder = Decoder()
        controls.attach(decoder.player)
        assertEquals(0, decoder.volume)
        controls.setGain(0.5)
        assertEquals(40, decoder.volume)
        assertEquals(80, controls.volume)
        controls.changeVolume(-20)
        assertEquals(30, decoder.volume)
        val late = Decoder()
        controls.attach(late.player)
        assertEquals(30, late.volume)
        controls.setGain(1.0)
        assertEquals(60, decoder.volume)
        controls.setGain(-1.0)
        assertEquals(0, decoder.volume)
    }

    @Test fun `pause and volume changes control both sides of a crossfade`() {
        val outgoing = PlaybackControls()
        val incoming = PlaybackControls(initialGain = 0.25)
        val oldDecoder = Decoder()
        val newDecoder = Decoder()
        outgoing.attach(oldDecoder.player)
        incoming.attach(newDecoder.player)
        incoming.transitionPartner = outgoing
        incoming.togglePause()
        assertTrue(oldDecoder.paused)
        assertTrue(newDecoder.paused)
        incoming.changeVolume(-20)
        assertEquals(80, oldDecoder.volume)
        assertEquals(20, newDecoder.volume)
        incoming.togglePause()
        assertFalse(oldDecoder.paused)
        assertFalse(newDecoder.paused)
    }

    @Test fun `video seek callback gets the same clamped position as both audio backends`() {
        val controls = PlaybackControls()
        val pv = Decoder()
        val svc = Decoder()
        controls.attach(pv.player)
        controls.attach(svc.player)
        val videoPositions = mutableListOf<Long>()
        controls.onSeek = { target ->
            assertEquals(target, pv.position)
            assertEquals(target, svc.position)
            videoPositions += target
        }
        controls.seekTo(-300_000)
        controls.seekTo(60_000)
        controls.seekTo(300_000)
        assertEquals(listOf(0L, 60_000L, 89_999L), videoPositions)
    }

    @Test fun `unseekable tracks do not seek the video`() {
        val controls = PlaybackControls()
        controls.attach(Decoder(seekable = false).player)
        var called = false
        controls.onSeek = { called = true }
        controls.seekTo(15_000)
        assertFalse(called)
    }

    @Test fun `visualizer requests do not attach a decoder lookahead filter`() {
        val controls = PlaybackControls()
        val pv = Decoder()
        val svc = Decoder()
        controls.attach(pv.player)
        controls.attach(svc.player)
        controls.setVisualizing(true)
        assertTrue(controls.visualizing)
        assertNull(pv.filterFactory)
        assertNull(svc.filterFactory)
        assertTrue(controls.spectrum.levels.all { it == 0f })
        controls.setVisualizing(false)
        assertFalse(controls.visualizing)
    }

    @Test fun `linked bass lamps and visualizers independently request the shared audio tap`() {
        val controls = PlaybackControls()
        val decoder = Decoder()
        controls.attach(decoder.player)
        controls.setVisualizing(true, "bass_lamps")
        assertTrue(controls.visualizing)
        assertNull(decoder.filterFactory)
        controls.setVisualizing(true)
        controls.setVisualizing(false)
        assertTrue(controls.visualizing)
        assertNull(decoder.filterFactory)
        controls.setVisualizing(false, "bass_lamps")
        assertFalse(controls.visualizing)
        assertNull(decoder.filterFactory)
    }

    @Test fun `volume stays within zero to one hundred percent`() {
        val controls = PlaybackControls()
        val decoder = Decoder()
        controls.attach(decoder.player)
        controls.changeVolume(50)
        assertEquals(100, decoder.volume)
        controls.changeVolume(-200)
        assertEquals(0, decoder.volume)
    }

    @Test fun `initial position is restored on attachment for seekable tracks`() {
        val controls = PlaybackControls(initialPositionMs = 45_000L)
        assertEquals(45_000L, controls.position)
        val decoder = Decoder()
        decoder.position = 0L
        controls.attach(decoder.player)
        assertEquals(45_000L, decoder.position)
        assertEquals(45_000L, controls.position)
    }

    @Test fun `initial position near end of duration wraps to beginning`() {
        val controls = PlaybackControls(initialPositionMs = 89_500L)
        val decoder = Decoder() // duration is 90_000L
        decoder.position = 0L
        controls.attach(decoder.player)
        assertEquals(0L, decoder.position)
        assertEquals(0L, controls.initialPositionMs)
        assertEquals(0L, controls.position)
    }

    @Test fun `a shortened disc resumes at the same playable position for controls and decoder`() {
        val controls = PlaybackControls(initialPositionMs = 120_000L)
        val decoder = Decoder().apply { position = 0L }
        controls.attach(decoder.player, null, 90_000L)
        assertTrue(controls.position < controls.duration, "Playback would end before the first frame")
        assertEquals(decoder.position, controls.position)
        assertEquals(0L, controls.initialPositionMs)
        assertNull(controls.transmittedPositionMs)
    }

    @Test fun `an exact restart clamps both clocks when the new decoder is shorter`() {
        val controls = PlaybackControls(initialPositionMs = 120_000L).copyForRestart()
        val decoder = Decoder()
        controls.normalizeStartPosition(decoder.track)
        // Linked screens can read the position before the audio job has attached its player.
        assertEquals(89_999L, controls.initialPositionMs)
        controls.attach(decoder.player, null, 90_000L)
        assertEquals(89_999L, decoder.position)
        assertEquals(decoder.position, controls.position)
        assertEquals(decoder.position, controls.initialPositionMs)
    }

    @Test fun `a nonseekable resume discards the saved position before the first frame`() {
        val controls = PlaybackControls(initialPositionMs = 45_000L)
        val decoder = Decoder(seekable = false, stream = true).apply { position = 0L }
        controls.attach(decoder.player, null, 90_000L)
        assertEquals(0L, controls.position)
        assertEquals(0L, controls.initialPositionMs)
        assertNull(controls.transmittedPositionMs)
    }

    @Test fun `a pending seek is the position for restart and late attachment while the decoder catches up`() {
        val controls = PlaybackControls()
        val decoder = Decoder()
        controls.attach(decoder.player, null, 90_000L)
        controls.frameSent(decoder.player, 30_000L)
        controls.seekTo(0L)
        decoder.position = 30_000L // The decoder still reports its pre-seek clock.
        assertEquals(0L, controls.copyForRestart().initialPositionMs)
        val late = Decoder()
        controls.attach(late.player)
        assertEquals(0L, late.position)
        assertNull(controls.transmittedPositionMs)
        controls.frameSent(decoder.player, 20L)
        assertEquals(20L, controls.position)
    }

    @Test fun `a seek holds its known duration only until the first new frame`() {
        val controls = PlaybackControls()
        val decoder = Decoder()
        controls.attach(decoder.player, null, 87_000L)
        controls.seekTo(90_000L)
        assertEquals(86_999L, controls.position)
        assertEquals(87_000L, controls.duration)
        controls.frameSent(decoder.player, 86_999L)
        assertEquals(90_000L, controls.duration)
        assertEquals(86_999L, controls.transmittedPositionMs)
    }
}


