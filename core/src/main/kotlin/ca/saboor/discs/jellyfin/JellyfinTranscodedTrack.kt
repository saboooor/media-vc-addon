package ca.saboor.discs.jellyfin

import ca.saboor.discs.PlaybackControls
import ca.saboor.discs.PlaybackRecoveryPolicy
import java.io.EOFException
import java.net.SocketException
import java.net.SocketTimeoutException
import su.plo.voice.lavaplayer.libs.com.sedmelluq.discord.lavaplayer.track.AudioTrack
import su.plo.voice.lavaplayer.libs.com.sedmelluq.discord.lavaplayer.track.DelegatedAudioTrack
import su.plo.voice.lavaplayer.libs.com.sedmelluq.discord.lavaplayer.track.InternalAudioTrack
import su.plo.voice.lavaplayer.libs.com.sedmelluq.discord.lavaplayer.track.playback.AudioFrame
import su.plo.voice.lavaplayer.libs.com.sedmelluq.discord.lavaplayer.track.playback.AudioFrameBuffer
import su.plo.voice.lavaplayer.libs.com.sedmelluq.discord.lavaplayer.track.playback.ImmutableAudioFrame
import su.plo.voice.lavaplayer.libs.com.sedmelluq.discord.lavaplayer.track.playback.LocalAudioTrackExecutor

/** Progressive transcodes have no finalized MP3 seek table or stable byte offsets. */
internal class JellyfinTranscodedTrack(
    private val delegate: InternalAudioTrack,
    private val durationMs: Long,
    private val reload: (Long) -> InternalAudioTrack,
    private val startPositionMs: Long = 0,
    private val deferred: Boolean = false,
    val audioTracks: (() -> List<JellyfinClient.AudioTrack>)? = null,
    private val reloadAudio: ((Long, JellyfinClient.AudioTrack?) -> InternalAudioTrack)? = null,
    val selectedAudioTrack: JellyfinClient.AudioTrack? = null,
) : DelegatedAudioTrack(delegate.info) {
    val canRestart: Boolean get() = durationMs > 0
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
        fun load(at: Long) = reloadAudio?.invoke(at, selectedAudioTrack) ?: reload(at)
        val initial = if (deferred) load(startPositionMs) else delegate
        if (!canRestart) return processDelegate(initial, executor)
        // Jellyfin may close a progressive transcode cleanly or mid-frame.
        // Only the complete movie should signal end-of-track to the player.
        executor.executeProcessingLoop({
            var source = initial
            val recovery = PlaybackRecoveryPolicy()
            var offset = 0L
            while (true) {
                val audio = PartBuffer(executor.audioBuffer, offset)
                try {
                    processDelegate(source, PartExecutor(source, executor, audio))
                } catch (e: Exception) {
                    if (audio.nextMs == offset || Thread.currentThread().isInterrupted ||
                        generateSequence<Throwable>(e) { it.cause }.none {
                            it is EOFException || it is SocketException || it is SocketTimeoutException
                        }) throw e
                }
                if (Thread.interrupted()) throw InterruptedException()
                val rawEnd = startPositionMs + audio.nextMs
                val next = (userData as? PlaybackControls)?.decodedEndMs(rawEnd) ?: rawEnd
                if (!PlaybackRecoveryPolicy.endedEarly(durationMs, next) || audio.nextMs == offset) break
                check(recovery.allow(audio.nextMs - offset)) { "Jellyfin audio repeatedly ended before the movie" }
                logger.warn("Jellyfin audio ended early, resuming at ${next}ms (attempt ${recovery.attempts}/3)")
                source = load(next)
                offset = audio.nextMs
            }
        }, null)
    }

    override fun makeShallowClone(): AudioTrack =
        JellyfinTranscodedTrack(delegate.makeClone() as InternalAudioTrack, durationMs, reload, startPositionMs, deferred, audioTracks, reloadAudio, selectedAudioTrack)

    private companion object {
        val logger = org.slf4j.LoggerFactory.getLogger(JellyfinTranscodedTrack::class.java)
    }
}

// Reuse the player's actual queue. Each Jellyfin response starts its timestamps at zero.
private class PartBuffer(private val output: AudioFrameBuffer, private val offset: Long) : AudioFrameBuffer by output {
    var nextMs = offset
        private set
    override fun consume(frame: AudioFrame) {
        val time = offset + frame.timecode
        output.consume(if (offset == 0L) frame else ImmutableAudioFrame(time, frame.data, frame.volume, frame.format))
        nextMs = time + frame.format.frameDuration()
    }
}

// Run the container's read in the outer movie's processing loop, which owns
// interruption and termination. A seek always replaces the entire transcode.
private class PartExecutor(source: InternalAudioTrack, parent: LocalAudioTrackExecutor, audio: PartBuffer) :
    LocalAudioTrackExecutor(source, parent.processingContext.configuration.copy().apply {
        frameBufferFactory = { _, _, _ -> audio }
    }, parent.processingContext.playerOptions, false, 0) {
    override fun executeProcessingLoop(read: ReadExecutor, seek: SeekExecutor?, waitOnEnd: Boolean) = read.performRead()
}
