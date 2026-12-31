package ca.saboor.discs

import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*

/** A carried device can change hands while an older inventory check is still queued. */
internal class HandheldSessions {
    class Session(val owner: UUID, val device: HandheldJukeboxes.Device, skipFrom: PlaybackControls?) {
        @Volatile var controls = skipFrom?.nextTrack()
            ?: PlaybackControls(initialVolume = device.volume, initialFilterConfig = device.effects)
        val restart = AtomicReference<PlaybackControls?>()
        @Volatile var audio: Job? = null
        lateinit var job: Job
    }

    private val sessions = ConcurrentHashMap<UUID, Session>()

    operator fun get(id: UUID, owner: UUID): Session? = sessions[id]?.takeIf { it.owner == owner }

    fun start(
        scope: CoroutineScope,
        owner: UUID,
        device: HandheldJukeboxes.Device,
        stillCarried: suspend () -> Boolean,
        skipFrom: PlaybackControls? = null,
        playback: suspend CoroutineScope.(Session) -> Unit
    ): Job {
        val id = UUID.fromString(device.id)
        // A manual skip replaces the playback job but continues the same shuffle pass.
        if (skipFrom == null) device.resetOrder()
        val session = Session(owner, device, skipFrom)
        session.job = scope.launch(start = CoroutineStart.LAZY) {
            val monitor = launch {
                while (isActive) {
                    delay(250)
                    val present = try {
                        stillCarried()
                    } catch (cancelled: CancellationException) {
                        // A retired player scheduler cancels just this check.
                        ensureActive()
                        false
                    }
                    if (!present) {
                        stop(id, session)
                        break
                    }
                }
            }
            try { playback(session) } finally { monitor.cancel() }
        }
        sessions.put(id, session)?.job?.cancel()
        session.job.invokeOnCompletion { sessions.remove(id, session) }
        session.job.start()
        return session.job
    }

    private fun stop(id: UUID, session: Session) {
        if (sessions.remove(id, session)) session.job.cancel()
    }

    fun stop(id: UUID, owner: UUID) {
        get(id, owner)?.let { stop(id, it) }
    }

    fun stopAll(owner: UUID? = null) {
        for ((id, session) in sessions) if (owner == null || owner == session.owner) stop(id, session)
    }
}
