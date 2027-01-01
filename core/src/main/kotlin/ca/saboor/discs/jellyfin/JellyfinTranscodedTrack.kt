package ca.saboor.discs.jellyfin

import ca.saboor.discs.PlaybackControls
import ca.saboor.discs.PlaybackRecoveryPolicy
import java.io.EOFException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicReference
import su.plo.voice.lavaplayer.libs.com.sedmelluq.discord.lavaplayer.tools.FriendlyException
import su.plo.voice.lavaplayer.libs.com.sedmelluq.discord.lavaplayer.track.AudioTrack
import su.plo.voice.lavaplayer.libs.com.sedmelluq.discord.lavaplayer.track.DelegatedAudioTrack
import su.plo.voice.lavaplayer.libs.com.sedmelluq.discord.lavaplayer.track.InternalAudioTrack
import su.plo.voice.lavaplayer.libs.com.sedmelluq.discord.lavaplayer.track.playback.AudioFrame
import su.plo.voice.lavaplayer.libs.com.sedmelluq.discord.lavaplayer.track.playback.AudioFrameBuffer
import su.plo.voice.lavaplayer.libs.com.sedmelluq.discord.lavaplayer.track.playback.ImmutableAudioFrame
import su.plo.voice.lavaplayer.libs.com.sedmelluq.discord.lavaplayer.track.playback.LocalAudioTrackExecutor

/** Progressive transcodes have no stable byte offsets for seeking. */
internal class JellyfinTranscodedTrack(
    private val delegate: InternalAudioTrack,
    private val durationMs: Long,
    private val reload: (Long) -> InternalAudioTrack,
    private val startPositionMs: Long = 0,
    private val deferred: Boolean = false,
    val audioTracks: (() -> List<JellyfinClient.AudioTrack>)? = null,
    private val reloadAudio: ((Long, JellyfinClient.AudioTrack?) -> InternalAudioTrack)? = null,
    selectedAudioTrack: JellyfinClient.AudioTrack? = null,
) : DelegatedAudioTrack(delegate.info) {
    private val selection = AtomicReference(selectedAudioTrack)
    val selectedAudioTrack: JellyfinClient.AudioTrack? get() = selection.get()
    val canRestart: Boolean get() = durationMs > 0
    @Volatile internal var priming = canRestart
        private set

    fun queueLanguage(track: JellyfinClient.AudioTrack?, positionMs: Long): Boolean {
        // The decoder may already have finished and be waiting for its final frames to drain.
        if (reloadAudio == null || durationMs - positionMs <= BUFFER_MS) return false
        selection.set(track)
        return true
    }

    fun restartAt(positionMs: Long): JellyfinTranscodedTrack =
        JellyfinTranscodedTrack(delegate, durationMs, reload,
            positionMs.coerceIn(0, (durationMs - 1).coerceAtLeast(0)), true, audioTracks, reloadAudio, selectedAudioTrack)
    fun withAudioTrack(track: JellyfinClient.AudioTrack?, positionMs: Long): JellyfinTranscodedTrack {
        check(reloadAudio != null)
        return JellyfinTranscodedTrack(delegate, durationMs, reload, positionMs.coerceAtLeast(0), true,
            audioTracks, reloadAudio, track)
    }
    fun absoluteFramePosition(timecodeMs: Long): Long = startPositionMs + timecodeMs
    override fun getPosition() = startPositionMs + super.getPosition()
    override fun isSeekable() = false
    // Ignore even zero-position assignments used when cloning speakers/backends: a zero-frame
    // Xing header can make LavaPlayer divide by zero for any seek, including a seek to zero.
    override fun setPosition(position: Long) = Unit
    override fun getDuration() = if (durationMs > 0) durationMs else super.getDuration()
    override fun getSourceManager() = delegate.sourceManager

    override fun process(executor: LocalAudioTrackExecutor) {
        var language = selectedAudioTrack
        fun load(at: Long, selected: JellyfinClient.AudioTrack?) = reloadAudio?.invoke(at, selected) ?: reload(at)
        fun position(end: Long): Long {
            val rawEnd = startPositionMs + end
            return (userData as? PlaybackControls)?.decodedEndMs(rawEnd) ?: rawEnd
        }
        val initial = if (deferred) load(startPositionMs, language) else delegate
        if (!canRestart) return processDelegate(initial, executor)
        // Jellyfin may close a progressive transcode cleanly or mid-frame.
        // Only the complete movie should signal end-of-track to the player.
        executor.executeProcessingLoop({
            var source = initial
            val recovery = PlaybackRecoveryPolicy()
            var offset = 0L
            while (true) {
                if (Thread.interrupted()) throw InterruptedException()
                val audio = PartBuffer(executor.audioBuffer, offset) { end ->
                    // An early disconnect can leave just a handful of playable frames.
                    if (priming && (end >= BUFFER_MS || executor.audioBuffer.remainingCapacity == 0)) priming = false
                    val requested = selectedAudioTrack
                    if (language != requested) {
                        // Probe before closing the current stream. Switching back while
                        // Jellyfin prepares the new track can then keep the old one.
                        val replacement = try {
                            load(position(end), requested)
                        } catch (e: FriendlyException) {
                            if (e.wasCancelled()) throw e
                            // The existing stream is still readable. A second selection
                            // made during the probe must survive its predecessor's failure.
                            if (selection.compareAndSet(requested, language))
                                logger.warn("Jellyfin audio track unavailable, keeping the current language")
                            return@PartBuffer
                        }
                        if (selectedAudioTrack == requested) throw LanguageChange(replacement, requested)
                    }
                }
                try {
                    processDelegate(source, PartExecutor(source, executor, audio))
                    if (audio.nextMs == offset) break
                } catch (change: LanguageChange) {
                    language = change.language
                    source = change.track
                    offset = audio.nextMs
                    continue
                } catch (e: Exception) {
                    if (Thread.currentThread().isInterrupted) throw e
                    val started = audio.nextMs > offset
                    val interrupted = generateSequence<Throwable>(e) { it.cause }.any {
                        it is InterruptedMovieStream || started &&
                            (it is EOFException || it is SocketException || it is SocketTimeoutException)
                    }
                    if (!interrupted) throw e
                }
                if (Thread.interrupted()) throw InterruptedException()
                val next = position(audio.nextMs)
                if (!PlaybackRecoveryPolicy.endedEarly(durationMs, next)) break
                check(recovery.allow(audio.nextMs - offset)) { "Jellyfin audio repeatedly ended before the movie" }
                logger.warn("Jellyfin audio ended early, resuming at ${next}ms (attempt ${recovery.attempts}/3)")
                language = selectedAudioTrack
                source = load(next, language)
                offset = audio.nextMs
            }
            priming = false // A short final part must drain even if the queue never filled.
        }, null)
    }

    override fun makeShallowClone(): AudioTrack =
        JellyfinTranscodedTrack(delegate.makeClone() as InternalAudioTrack, durationMs, reload, startPositionMs,
            deferred || selectedAudioTrack != null, audioTracks, reloadAudio, selectedAudioTrack)

    companion object {
        // Allow for an idle socket and a cold transcode, which can take over three seconds.
        const val BUFFER_MS = 5000
        private val logger = org.slf4j.LoggerFactory.getLogger(JellyfinTranscodedTrack::class.java)
    }
}

// Keep network interruptions distinct from invalid container headers, even before the first frame.
internal class InterruptedMovieStream : IOException("Interrupted Jellyfin movie audio")

private fun FriendlyException.wasCancelled() = Thread.currentThread().isInterrupted ||
    generateSequence<Throwable>(this) { it.cause }.any {
        it is InterruptedException || it is CancellationException ||
            (it is InterruptedIOException && it !is SocketTimeoutException)
    }

// Reuse the player's queue. The first Opus frame can be stamped at its end.
// Anchor each response to the next queued timestamp, keeping relative timing.
private class PartBuffer(
    private val output: AudioFrameBuffer,
    private val offset: Long,
    private val onQueued: (Long) -> Unit,
) : AudioFrameBuffer by output {
    private var origin: Long? = null
    var nextMs = offset
        private set
    override fun consume(frame: AudioFrame) {
        val first = origin ?: frame.timecode.also { origin = it }
        val time = offset + (frame.timecode - first)
        output.consume(if (time == frame.timecode) frame else ImmutableAudioFrame(time, frame.data, frame.volume, frame.format))
        nextMs = time + frame.format.frameDuration()
        onQueued(nextMs)
    }
}

// Stop only the current container read at a complete frame boundary.
private class LanguageChange(val track: InternalAudioTrack, val language: JellyfinClient.AudioTrack?) :
    RuntimeException(null, null, false, false)

// Run the container's read in the outer movie's processing loop, which owns
// interruption and termination. A seek always replaces the entire transcode.
private class PartExecutor(source: InternalAudioTrack, parent: LocalAudioTrackExecutor, audio: PartBuffer) :
    LocalAudioTrackExecutor(source, parent.processingContext.configuration.copy().apply {
        frameBufferFactory = { _, _, _ -> audio }
    }, parent.processingContext.playerOptions, false, 0) {
    override fun executeProcessingLoop(read: ReadExecutor, seek: SeekExecutor?, waitOnEnd: Boolean) = read.performRead()
}
