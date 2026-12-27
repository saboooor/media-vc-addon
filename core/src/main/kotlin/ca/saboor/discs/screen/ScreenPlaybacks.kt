package ca.saboor.discs.screen

import kotlinx.coroutines.Job
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** ScreenManager serializes lifecycle changes. Packet and progress readers can inspect the current player directly. */
internal class ScreenPlaybacks(private val stopSubtitles: (String) -> Unit) {
    class Request(var positionMs: Long) {
        var resolution: Job? = null
        @Volatile var player: VideoPlayer? = null
        @Volatile var paused = false
            set(value) {
                field = value
                player?.isPaused = value
            }

        fun start(video: VideoPlayer) {
            player = video
            video.start(positionMs, paused)
        }
    }

    private val requests = ConcurrentHashMap<String, Request>()

    operator fun get(name: String) = requests[name]

    fun begin(name: String, positionMs: Long): Request {
        stop(name)
        return Request(positionMs).also { requests[name] = it }
    }

    fun isVideoMapFor(viewerId: UUID, mapId: Int) =
        requests.values.any { it.player?.isDisplayingMap(viewerId, mapId) == true }

    fun finish(name: String, owner: Request) {
        // A delayed callback may belong to a replaced player or a decoder that has since restarted.
        if (requests[name] === owner && owner.player?.isPlaying != true) stop(name)
    }

    fun stop(name: String) {
        val request = requests.remove(name) ?: return
        request.resolution?.cancel()
        val player = request.player ?: return
        try {
            stopSubtitles(name)
        } finally {
            player.stop()
        }
    }

    fun shutdown() = requests.keys.forEach(::stop)
}
