package ca.saboor.discs.jellyfin

import java.io.DataInput
import java.io.DataOutput
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.net.URI
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import su.plo.voice.lavaplayer.libs.com.sedmelluq.discord.lavaplayer.container.MediaContainer
import su.plo.voice.lavaplayer.libs.com.sedmelluq.discord.lavaplayer.container.MediaContainerRegistry
import su.plo.voice.lavaplayer.libs.com.sedmelluq.discord.lavaplayer.player.AudioPlayerManager
import su.plo.voice.lavaplayer.libs.com.sedmelluq.discord.lavaplayer.source.AudioSourceManager
import su.plo.voice.lavaplayer.libs.com.sedmelluq.discord.lavaplayer.source.http.HttpAudioSourceManager
import su.plo.voice.lavaplayer.libs.com.sedmelluq.discord.lavaplayer.source.http.HttpAudioTrack
import su.plo.voice.lavaplayer.libs.com.sedmelluq.discord.lavaplayer.tools.FriendlyException
import su.plo.voice.lavaplayer.libs.com.sedmelluq.discord.lavaplayer.tools.io.HttpInterface
import su.plo.voice.lavaplayer.libs.com.sedmelluq.discord.lavaplayer.tools.io.PersistentHttpStream
import su.plo.voice.lavaplayer.libs.com.sedmelluq.discord.lavaplayer.track.*
import su.plo.voice.lavaplayer.libs.com.sedmelluq.discord.lavaplayer.track.playback.LocalAudioTrackExecutor
import su.plo.voice.lavaplayer.libs.org.apache.http.HttpResponse
import su.plo.voice.lavaplayer.libs.org.apache.http.client.ServiceUnavailableRetryStrategy
import su.plo.voice.lavaplayer.libs.org.apache.http.client.config.RequestConfig
import su.plo.voice.lavaplayer.libs.org.apache.http.client.methods.HttpGet
import su.plo.voice.lavaplayer.libs.org.apache.http.message.BasicHeader
import su.plo.voice.lavaplayer.libs.org.apache.http.protocol.HttpContext

class JellyfinAudioSourceManager(private val library: JellyfinLibrary,
    private val ffmpeg: () -> String = { "ffmpeg" }) : AudioSourceManager {
    private class Backend(val session: JellyfinClient.Session, val source: HttpAudioSourceManager) {
        private var users = 0
        private var retired = false

        fun <T> use(action: () -> T): T {
            synchronized(this) {
                if (retired) throw JellyfinException("Jellyfin connection changed. Restart playback.")
                users++
            }
            try { return action() }
            finally {
                synchronized(this) {
                    if (--users == 0 && retired) source.shutdown()
                }
            }
        }
        @Synchronized fun retire() {
            if (retired) return
            retired = true
            if (users == 0) source.shutdown()
        }

        fun load(manager: AudioPlayerManager, url: String, label: String,
                 resumable: Boolean = false): InternalAudioTrack = use {
            val track = source.loadItem(manager, AudioReference(url, label)) as? InternalAudioTrack ?: run {
                // A missing movie stream (e.g. HTTP 404) is a failed media probe.
                // Keep it distinct from a revoked grant or a retired connection.
                val message = "Jellyfin did not return a supported audio file."
                if (resumable) throw FriendlyException(message, FriendlyException.Severity.COMMON, null)
                throw JellyfinException(message)
            }
            ManagedTrack(track, this, resumable)
        }
    }

    // A prepared or discarded clone owns no resource. Actual decoding pins the backend.
    private class ManagedTrack(
        val track: InternalAudioTrack, val backend: Backend, val resumable: Boolean
    ) : DelegatedAudioTrack(track.info) {
        override fun getSourceManager() = track.sourceManager
        override fun isSeekable() = track.isSeekable
        override fun getDuration() = track.duration
        override fun makeShallowClone() = ManagedTrack(track.makeClone() as InternalAudioTrack, backend, resumable)
        override fun process(executor: LocalAudioTrackExecutor) = backend.use {
            if (!resumable || track !is HttpAudioTrack) return@use processDelegate(track, executor)
            backend.source.httpInterface.use { http ->
                MovieStream(http, URI(info.identifier)).use { input ->
                    val audio = track.containerTrackFactory.createTrack(info, input)
                    processDelegate(audio as InternalAudioTrack, executor)
                }
            }
        }
    }

    // The normal probe and response headers can take up to a minute to start a transcode.
    // Once streaming, leave enough queued audio to reopen an idle response.
    private class MovieStream(http: HttpInterface, uri: URI) : PersistentHttpStream(http, uri, Long.MAX_VALUE) {
        override fun createContentInputStream(response: HttpResponse): InputStream {
            httpInterface.context.connection?.socketTimeout = JellyfinTranscodedTrack.BUFFER_MS / 4
            return super.createContentInputStream(response)
        }

        override fun getConnectRequest(): HttpGet {
            // A byte range can replay the beginning of a progressive transcode.
            // Restart at the next audio timestamp through JellyfinTranscodedTrack.
            if (position > 0) throw InterruptedMovieStream()
            return super.getConnectRequest()
        }
    }

    private class ServiceUnavailable(status: Int) : FriendlyException(
        "Jellyfin audio is temporarily unavailable (HTTP $status).", Severity.COMMON, null)

    // LavaPlayer discards the status when a media GET fails. Preserve temporary
    // failures so they cannot trigger a second batch of requests in another codec.
    private object AudioRequestRetry : ServiceUnavailableRetryStrategy {
        override fun retryRequest(response: HttpResponse, executionCount: Int, context: HttpContext): Boolean {
            val status = response.statusLine.statusCode
            if (status == 429) throw ServiceUnavailable(status)
            if (status != 408 && status !in 502..504) return false
            if (executionCount >= 3 || response.containsHeader("Retry-After")) throw ServiceUnavailable(status)
            return true
        }

        // Leave most of the queued five seconds for a cold reopen.
        override fun getRetryInterval() = 200L
    }

    private val client = JellyfinClient()
    private val backends = ConcurrentHashMap<UUID, Backend>()
    private val retirement = library.onRetire { old ->
        backends.computeIfPresent(old.id) { _, backend ->
            if (backend.session !== old.session) backend else { backend.retire(); null }
        }
    }
    internal val backendCount get() = backends.size
    override fun getSourceName() = "jellyfin"
    override fun loadItem(manager: AudioPlayerManager, reference: AudioReference): AudioItem? {
        if (!reference.identifier.startsWith("jellyfin:")) return null
        val (connection, grant) = library.resolve(reference.identifier)
        val backend = backends.compute(connection.id) { _, old ->
            if (library.connection(connection.owner)?.session !== connection.session)
                throw JellyfinException("Jellyfin connection changed. Restart playback.")
            if (old?.session === connection.session) old else {
                old?.retire()
                val registry = MediaContainerRegistry(MediaContainer.asList().map {
                    if (it === MediaContainer.MKV.probe) ProgressiveMatroskaContainerProbe() else it
                })
                Backend(connection.session, HttpAudioSourceManager(registry).apply {
                    // Jellyfin may need to start FFmpeg before sending response headers.
                    configureRequests { request -> RequestConfig.copy(request)
                        .setConnectTimeout(10_000)
                        .setConnectionRequestTimeout(10_000)
                        .setSocketTimeout(60_000)
                        .build()
                    }
                    configureBuilder { builder ->
                        builder.disableRedirectHandling()
                        builder.setServiceUnavailableRetryStrategy(AudioRequestRetry)
                        builder.setDefaultHeaders(listOf(BasicHeader("Authorization",
                            JellyfinClient.authorization(connection.session.deviceId, connection.session.token))))
                    }
                })
            }
        }!!
        // Only this trusted, fixed Jellyfin route receives the user's header. Never follow references/redirects.
        val type = grant.type ?: "Audio"
        return try {
            if (!connection.transcodingEnabled || type == "Audio" || type == "AudioBook") {
                val url = client.streamUrl(connection.session, grant.mediaId, type, transcode = connection.transcodingEnabled)
                return backend.load(manager, url, grant.label)
            }
            fun reload(position: Long, selected: JellyfinClient.AudioTrack?): InternalAudioTrack {
                // Recheck the grant on every language switch/restart, including disconnected owners.
                val current = library.resolve(reference.identifier)
                if (current.first.session !== connection.session) throw JellyfinException("Jellyfin connection changed. Restart playback.")
                return loadMovieAudio(backend, manager, connection, grant, selected, position)
            }
            val track = loadMovieAudio(backend, manager, connection, grant, null, 0)
            JellyfinTranscodedTrack(track, grant.durationMs, { reload(it, null) }, audioTracks = {
                val current = library.resolve(reference.identifier)
                client.getAudioTracks(current.first.session, current.second.mediaId)
            }, reloadAudio = ::reload)
        } catch (e: FriendlyException) {
            if (!connection.transcodingEnabled && e.message?.contains("supported audio tracks", true) == true) {
                return JellyfinLocalAudioTrack(AudioTrackInfo(grant.label, "Jellyfin", grant.durationMs,
                    reference.identifier, false, reference.identifier), this, ffmpeg) {
                    val (current, media) = library.resolve(reference.identifier)
                    if (current.session !== connection.session) throw JellyfinException("Jellyfin connection changed. Restart playback.")
                    client.streamUrl(current.session, media.mediaId, media.type ?: "Audio", transcode = false) to
                        JellyfinClient.authorization(current.session.deviceId, current.session.token)
                }
            }
            if (generateSequence<Throwable>(e) { it.cause }.any { it is SocketTimeoutException }) {
                throw FriendlyException("Jellyfin took too long to start the audio stream. Check the Jellyfin server and its transcoding logs, then try again.",
                    FriendlyException.Severity.COMMON, e)
            }
            throw e
        }
    }

    private fun loadMovieAudio(
        backend: Backend, manager: AudioPlayerManager, connection: JellyfinLibrary.Connection,
        grant: JellyfinLibrary.Grant, track: JellyfinClient.AudioTrack?, position: Long
    ): InternalAudioTrack {
        fun load(preferred: Boolean): InternalAudioTrack {
            val url = if (track == null) client.movieAudioUrl(connection.session, grant.mediaId, position, opus = preferred)
                else client.selectedAudioStreamUrl(connection.session, grant.mediaId, track, position, limitVideo = preferred)
            return backend.load(manager, url, grant.label, resumable = grant.durationMs > 0)
        }
        if (track != null && connection.videoMaxHeight == 0) return load(preferred = false)
        return try {
            // Opus avoids a brief silence at each MP3 or AAC restart.
            load(preferred = true)
        } catch (e: Exception) {
            // Some servers reject Matroska audio or only allow copying the selected track's video.
            if (e is ServiceUnavailable) throw e
            if (e !is FriendlyException && e !is JellyfinException) throw e
            val causes = generateSequence<Throwable>(e) { it.cause }
            if (Thread.currentThread().isInterrupted || causes.any { it is InterruptedException || it is InterruptedIOException }) throw e
            load(preferred = false)
        }
    }

    override fun isTrackEncodable(track: AudioTrack) = false
    override fun encodeTrack(track: AudioTrack, output: DataOutput) { throw UnsupportedOperationException() }
    override fun decodeTrack(info: AudioTrackInfo, input: DataInput): AudioTrack? = null
    override fun shutdown() {
        retirement.close()
        backends.values.forEach { it.retire() }
        backends.clear()
    }
}
