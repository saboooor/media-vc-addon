package ca.saboor.discs.audio

import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.Job
import org.slf4j.LoggerFactory
import su.plo.voice.api.server.audio.source.ServerProximitySource

/** The caller owns partially constructed outputs until the audio job takes over.
 * An entity task can still allocate a source after its awaiting coroutine was cancelled. */
internal class VoiceSourceSetup(private val owner: Job) {
    private val pending = ArrayList<DisposableHandle>(2)

    fun register(source: ServerProximitySource<*>) {
        pending.add(source.removeAfter(owner))
    }

    fun handOff() {
        pending.forEach { it.dispose() }
        pending.clear()
    }
}

internal fun ServerProximitySource<*>.removeAfter(owner: Job) = owner.invokeOnCompletion {
    try {
        remove()
    } catch (failure: Exception) {
        LoggerFactory.getLogger("Discs").warn("Could not remove a voice source", failure)
    }
}
