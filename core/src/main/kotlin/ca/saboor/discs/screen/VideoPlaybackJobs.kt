package ca.saboor.discs.screen

import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** A seek, FPS change or resolution upgrade replaces the decoder without ending playback. */
internal class VideoPlaybackJobs(
    private val scope: CoroutineScope,
    private val interrupt: () -> Unit,
    private val onCompletion: () -> Unit
) {
    private val transition = Mutex()
    private val requested = AtomicReference<Job?>()
    @Volatile private var running: Job? = null
    private var stopped = false
    val isPlaying: Boolean get() = requested.get() != null

    @Synchronized fun restart(play: suspend () -> Unit) {
        if (stopped) return
        val next = scope.launch(start = CoroutineStart.LAZY) {
            val self = coroutineContext.job
            transition.withLock {
                if (requested.get() !== self) return@launch
                running?.let { previous ->
                    previous.cancel()
                    interrupt() // Unblock a pending raw-frame read before joining.
                    previous.join()
                }
                if (requested.get() !== self) return@launch
                running = self
            }
            try {
                ensureActive()
                play()
            } finally {
                running = null
            }
        }
        // Publish intent before dispatch, including when the running decoder requests its own replacement.
        requested.set(next)
        // A cancelled scope may never enter the coroutine body.
        next.invokeOnCompletion { cause ->
            if (requested.compareAndSet(next, null) && cause !is CancellationException) onCompletion()
        }
        next.start()
    }

    @Synchronized fun stop(afterDecoder: (() -> Unit)? = null) {
        if (stopped) return
        stopped = true
        requested.getAndSet(null)?.cancel()
        val active = running
        active?.cancel()
        interrupt()
        // Wait for the running decoder's proxy to cancel its segment reads, even if
        // a newer seek was queued. No pending request can start another decoder now.
        if (afterDecoder != null) {
            if (active == null) afterDecoder() else active.invokeOnCompletion { afterDecoder() }
        }
    }
}
