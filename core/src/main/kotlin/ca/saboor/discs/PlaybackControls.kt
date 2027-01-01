package ca.saboor.discs

import ca.saboor.discs.audio.AudioFilterChain
import ca.saboor.discs.audio.AudioFilterConfig
import ca.saboor.discs.jellyfin.JellyfinTranscodedTrack
import ca.saboor.discs.visualizer.SpectrumAnalyzer
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import su.plo.voice.lavaplayer.libs.com.sedmelluq.discord.lavaplayer.filter.FloatPcmAudioFilter
import su.plo.voice.lavaplayer.libs.com.sedmelluq.discord.lavaplayer.filter.PcmFilterFactory
import su.plo.voice.lavaplayer.libs.com.sedmelluq.discord.lavaplayer.player.AudioPlayer
import su.plo.voice.lavaplayer.libs.com.sedmelluq.discord.lavaplayer.track.AudioTrack

/** One logical playback, shared by the PV and SVC decoders. */
class PlaybackControls(
    initialVolume: Int = 100,
    initialGain: Double = 1.0,
    initialPositionMs: Long = 0L,
    initialFilterConfig: AudioFilterConfig = AudioFilterConfig(),
    private val exactInitialPosition: Boolean = false
) {
    private val playbackFailure = java.util.concurrent.atomic.AtomicReference<String?>()
    val failure: String? get() = playbackFailure.get()

    // LavaPlayer can report errors while holding its player lock. Never acquire the
    // controls monitor here: frame fetching holds it while calling into that player.
    fun fail(message: String) {
        playbackFailure.compareAndSet(null, message)
        pauseSignal?.complete(Unit)
    }
    val spectrum = SpectrumAnalyzer()
    private val timescaleClock = ca.saboor.discs.audio.TimescaleClock()
    internal fun decodedEndMs(rawEndMs: Long) = timescaleClock.decodedEnd(rawEndMs)

    @Volatile var mixTempoFactor = 1.0
        private set
    fun setMixTempoFactor(value: Double) {
        require(value.isFinite())
        val wasActive = mixTempoFactor != 1.0
        mixTempoFactor = value.coerceIn(0.92, 1.08)
        if (!autoMixAnalysis && wasActive != (mixTempoFactor != 1.0)) refreshTimescaleFilters()
    }
    val playbackRate: Double get() = filterConfig.speed * filterConfig.tempo * mixTempoFactor
    val mixAnalysis = ca.saboor.discs.audio.MixAnalysis(scanPastUncertainSections = true)
    @Volatile var autoMixAnalysis = false
        set(value) { if (field != value) { field = value; refreshTimescaleFilters() } }
    @Volatile var tempoAnalysis = false
    @Volatile var lastDetectedBpm: Double? = null
        private set

    val currentBpm: Double?
        get() {
            val beatMs = mixAnalysis.snapshot().beatMs
            if (beatMs != null) {
                val rate = playbackRate.takeIf { it > 0.0 } ?: 1.0
                val bpm = 60_000.0 / (beatMs / rate)
                lastDetectedBpm = bpm
                return bpm
            }
            return lastDetectedBpm
        }

    fun tempoFalloff(): Double? = currentBpm?.let { falloffForBpm(it) }

    companion object {
        fun falloffForBpm(bpm: Double): Double {
            val raw = 0.85 - (bpm.coerceIn(60.0, 180.0) / 240.0)
            return (kotlin.math.round(raw * 100) / 100.0).coerceIn(0.10, 0.70)
        }

        fun falloffForBeatMs(beatMs: Long, playbackRate: Double = 1.0): Double {
            val rate = playbackRate.takeIf { it > 0.0 } ?: 1.0
            val bpm = 60_000.0 / (beatMs / rate)
            return falloffForBpm(bpm)
        }
    }
    @Synchronized private fun refreshTimescaleFilters() { players.forEach { updateFilter(it) } }
    @Volatile var sentAudioMs = 0L
        private set
    @Volatile var mixBassGain = 1.0
        private set
    fun setMixBassGain(value: Double) { mixBassGain = value.coerceIn(0.0, 1.0) }
    @Volatile private var mixLowPassHz = 0.0
    @Volatile private var mixHighPassHz = 0.0
    fun setMixPasses(lowHz: Double = 0.0, highHz: Double = 0.0) {
        mixLowPassHz = lowHz; mixHighPassHz = highHz
    }
    val currentGain: Double get() = gain
    val analysisScale: Double get() = if (volume * gain > 0.01) 100.0 / (volume * gain) else 1.0
    @Volatile var visualizing = false
        private set
    private val analysisConsumers = mutableSetOf<String>()
    @Synchronized fun setVisualizing(enabled: Boolean, consumer: String = "visualizer") {
        if (enabled) analysisConsumers.add(consumer) else analysisConsumers.remove(consumer)
        val active = analysisConsumers.isNotEmpty()
        if (visualizing == active) return
        visualizing = active
        spectrum.reset()
    }
    private val channels = java.util.concurrent.ConcurrentHashMap<AudioPlayer, Int>()
    @Volatile var filterConfig: AudioFilterConfig = initialFilterConfig
        private set

    @Synchronized fun applyFilterConfig(config: AudioFilterConfig) {
        filterConfig = config
        players.forEach { updateFilter(it) }
        transitionPartner?.applyFilterConfig(config)
    }

    internal val usesTimescale get() = autoMixAnalysis || mixTempoFactor != 1.0 || filterConfig.tempo != 1.0 ||
        filterConfig.speed != 1.0 || filterConfig.pitchSemitones != 0.0

    private fun updateFilter(player: AudioPlayer) {
        val channel = channels[player]
        player.setFilterFactory(AudioFilterChain.buildFactory(filterConfig, channel, onSeek = { spectrum.reset() },
            timescale = if (usesTimescale) ({ ca.saboor.discs.audio.TimescaleParameters(
                filterConfig.tempo * mixTempoFactor, filterConfig.pitchSemitones, filterConfig.speed) }) else null, onTimescaleOutput = timescaleClock::decoded,
            mixBass = if (autoMixAnalysis) ({ mixBassGain }) else null,
            mixLowPass = if (autoMixAnalysis) ({ mixLowPassHz }) else null,
            mixHighPass = if (autoMixAnalysis) ({ mixHighPassHz }) else null))
    }
    @Volatile var sourceFormatDescription: String? = null
    @Volatile var sourceAvailableFormats: String? = null
    @Volatile private var gain = initialGain.coerceIn(0.0, 1.0)
    @Volatile var transitionPartner: PlaybackControls? = null
    var onPauseChanged: ((Boolean) -> Unit)? = null
    var onVolumeChanged: ((Int) -> Unit)? = null
    var onSeek: ((Long) -> Unit)? = null
    private fun effectiveVolume() = (volume * gain).toInt().coerceIn(0, 100)
    @Synchronized fun setGain(value: Double) {
        gain = value.coerceIn(0.0, 1.0)
        players.forEach { it.volume = effectiveVolume() }
    }
    @Synchronized private fun applyPaused(value: Boolean) {
        val previous = pauseSignal
        if (value == (previous != null)) return
        pauseSignal = if (value) CompletableDeferred() else null
        previous?.complete(Unit)
        players.forEach { it.isPaused = paused }
        onPauseChanged?.invoke(paused)
    }
    @Synchronized private fun applyVolume(value: Int) {
        volume = value.coerceIn(0, 100)
        onVolumeChanged?.invoke(volume)
        players.forEach { it.volume = effectiveVolume() }
    }

    private val players = CopyOnWriteArrayList<AudioPlayer>()
    @Volatile var title: String = "Loading..."
    /** A confident, beat-aligned transition to the prepared next track is approaching. */
    @Volatile var autoMixStatus: String? = null
    @Volatile var goodAutoMixUpcoming = false
    val displayTitle: String get() = title + if (autoMixAnalysis && goodAutoMixUpcoming) " ✨" else ""
    @Volatile private var pauseSignal: CompletableDeferred<Unit>? = null
    val paused: Boolean get() = pauseSignal != null
    internal suspend fun awaitResume() {
        val signal = pauseSignal ?: return
        if (failure == null) signal.await()
    }

    @Volatile var volume: Int = initialVolume.coerceIn(0, 100)
        private set
    @Volatile var initialPositionMs: Long = initialPositionMs
        private set
    /** Position of audio actually transmitted, unavailable while a new stream/seek buffers. */
    internal val videoPreroll = ca.saboor.discs.screen.VideoPreroll {
        players.none { (it.playingTrack as? JellyfinTranscodedTrack)?.priming == true }
    }
    private data class Transmission(val positionMs: Long, val sequence: Long, val rate: Double)
    @Volatile private var transmission: Transmission? = null
    val transmittedPositionMs: Long? get() = transmission?.positionMs
    internal val awaitingAudio: Boolean get() = !paused && transmission == null

    internal fun videoTiming(videoMs: Long, sources: List<java.util.UUID>): ca.saboor.discs.screen.VideoTiming? {
        if (sources.isEmpty() || paused) return null
        val audio = transmission
        // The first voice packet starts at sequence zero. After a seek or
        // pause the sequence must come from a real transmission again.
        val opening = if (audio != null) 0 else {
            if (sentAudioMs != 0L || players.isEmpty()) return null
            videoPreroll.openingMs() ?: return null
        }
        val offset = (videoMs - (audio?.positionMs ?: initialPositionMs)) / (audio?.rate ?: playbackRate)
        if (!offset.isFinite() || kotlin.math.abs(offset) > 1000) return null
        return ca.saboor.discs.screen.VideoTiming((audio?.sequence ?: 0L) * 20 + offset.toLong(), sources, opening + offset.toInt())
    }

    @Synchronized internal fun frameSent(player: AudioPlayer, timecodeMs: Long, sequence: Long = 0) {
        if (player !in players) return
        val track = player.playingTrack ?: return
        sentAudioMs += 20
        val rawPosition = if (track is JellyfinTranscodedTrack) track.absoluteFramePosition(timecodeMs) else timecodeMs
        transmission = Transmission(timescaleClock.sent(rawPosition), sequence, playbackRate)
        bufferingDuration = null
    }
    // During startup and seeks the decoder may still report its old position or hold its
    // monitor until frames drain. Use the requested clock until a frame is transmitted.
    @Volatile private var bufferingDuration: Long? = null
    val position: Long get() = transmittedPositionMs ?: if (bufferingDuration != null) initialPositionMs
        else players.firstOrNull()?.playingTrack?.position?.takeIf { it > 0 } ?: initialPositionMs
    @Volatile private var trimmedEndMs: Long? = null
    @Volatile private var trimmedStartMs = 0L
    internal fun setSongEdges(startMs: Long, endMs: Long) {
        trimmedStartMs = startMs
        trimmedEndMs = endMs
        initialPositionMs = maxOf(initialPositionMs, startMs).coerceAtMost((endMs - 1).coerceAtLeast(0))
        timescaleClock.reset(initialPositionMs)
    }
    /** Late background scans can trim the end without resetting a running seek clock. */
    internal fun setSongEnd(endMs: Long) { trimmedEndMs = endMs }
    val duration: Long get() = (bufferingDuration ?: players.firstOrNull()?.playingTrack?.duration ?: 0).let { raw ->
        trimmedEndMs?.let { minOf(raw, it) } ?: raw
    }
    val isStream: Boolean get() = players.firstOrNull()?.playingTrack?.let {
        it.info.isStream && (it as? JellyfinTranscodedTrack)?.canRestart != true
    } == true
    private fun AudioTrack.canSeek() = isSeekable || (this as? JellyfinTranscodedTrack)?.canRestart == true
    val seekable: Boolean get() = players.firstOrNull()?.playingTrack?.canSeek() == true

    private fun jellyfinTrack() = players.firstOrNull()?.playingTrack as? JellyfinTranscodedTrack
    val hasJellyfinAudioTracks: Boolean get() = jellyfinTrack()?.audioTracks != null
    val selectedJellyfinAudioTrack: Int? get() = jellyfinTrack()?.selectedAudioTrack?.index
    fun loadJellyfinAudioTracks() = jellyfinTrack()?.audioTracks?.invoke().orEmpty()

    @Synchronized fun selectJellyfinAudioTrack(track: ca.saboor.discs.jellyfin.JellyfinClient.AudioTrack?): Boolean {
        val movie = jellyfinTrack() ?: return false
        if (transitionPartner != null || movie.audioTracks == null) return false
        if (movie.selectedAudioTrack == track) return true
        val target = position
        // With one active clock the decoder can switch behind queued audio.
        // A paused or starting player needs its old queue discarded immediately.
        if (players.size == 1 && !paused && transmission != null && movie.queueLanguage(track, target)) return true
        val replacements = players.map { player ->
            val current = player.playingTrack as? JellyfinTranscodedTrack ?: return false
            player to current.withAudioTrack(track, target).also { it.userData = current.userData }
        }
        // The movie position hasn't changed. Hold the existing video queue on
        // the unavailable audio clock until the replacement track sends a frame.
        restartAudio(target, duration) {
            replacements.forEach { (player, replacement) -> player.stopTrack(); player.playTrack(replacement) }
        }
        return true
    }

    private fun seekPlayer(player: AudioPlayer, position: Long) {
        val track = player.playingTrack ?: return
        if (track is JellyfinTranscodedTrack && track.canRestart) {
            val replacement = track.restartAt(position).also { it.userData = track.userData }
            // Clear LavaPlayer's shadow track so old audio cannot leak into the new seek clock.
            player.stopTrack()
            player.playTrack(replacement)
        } else if (track.isSeekable) track.position = position
    }

    fun attach(player: AudioPlayer, channel: Int? = null) = attach(player, channel, null)

    /** Resolve the same resume position for linked video and the asynchronous audio startup. */
    internal fun normalizeStartPosition(track: AudioTrack, durationBeforeStart: Long? = null) {
        if (initialPositionMs <= 0L) return
        val length = durationBeforeStart ?: track.duration
        val target = when {
            !track.canSeek() -> 0L
            length <= 0L || initialPositionMs < length - 1_000L -> return
            exactInitialPosition -> initialPositionMs.coerceAtMost(length - 1)
            else -> 0L
        }
        initialPositionMs = target
        timescaleClock.reset(target)
    }

    @Synchronized internal fun attach(player: AudioPlayer, channel: Int?, durationBeforeStart: Long?) {
        if (players.isEmpty()) bufferingDuration = durationBeforeStart
        val current = players.firstOrNull()?.playingTrack
        if (current != null) {
            seekPlayer(player, position)
        } else if (initialPositionMs > 0L) {
            player.playingTrack?.let { normalizeStartPosition(it, durationBeforeStart) }
            if (initialPositionMs > 0L) seekPlayer(player, initialPositionMs)
        }
        player.isPaused = paused
        player.volume = effectiveVolume()
        if (channel != null) channels[player] = channel
        players.add(player)
        updateFilter(player)
    }

    @Synchronized fun detach(player: AudioPlayer) {
        players.remove(player)
        if (players.isEmpty()) bufferingDuration = null
        channels.remove(player)
    }

    fun togglePause() {
        applyPaused(!paused)
        transitionPartner?.applyPaused(paused)
    }

    fun changeVolume(delta: Int) {
        applyVolume(volume + delta)
        transitionPartner?.applyVolume(volume)
    }

    @Synchronized internal fun nextTrack(gain: Double = 1.0, cueMs: Long = 0L): PlaybackControls =
        PlaybackControls(initialVolume = volume, initialGain = gain, initialPositionMs = cueMs,
            initialFilterConfig = filterConfig).also { if (paused) it.togglePause() }

    /** Restart at the last transmitted position with the current user settings. */
    @Synchronized fun copyForRestart(): PlaybackControls {
        val resumePosition = if (players.isEmpty() || seekable) position else 0L
        return PlaybackControls(initialVolume = volume, initialPositionMs = resumePosition,
            initialFilterConfig = filterConfig, exactInitialPosition = true).also { restarted ->
            restarted.title = title
            restarted.autoMixAnalysis = autoMixAnalysis
            analysisConsumers.forEach { restarted.setVisualizing(true, it) }
            if (paused) restarted.togglePause()
        }
    }

    @Synchronized fun seekTo(positionMs: Long) {
        if (!seekable) return
        val length = duration
        val last = (length - 1).coerceAtLeast(0)
        val target = positionMs.coerceIn(trimmedStartMs.coerceAtMost(last), last)
        restartAudio(target, length) { players.forEach { seekPlayer(it, target) } }
        onSeek?.invoke(target)
    }

    private inline fun restartAudio(target: Long, length: Long, updatePlayers: () -> Unit) {
        initialPositionMs = target
        bufferingDuration = length
        transmission = null
        timescaleClock.reset(target)
        updatePlayers()
        spectrum.reset()
        mixAnalysis.reset()
        lastDetectedBpm = null
    }
}


