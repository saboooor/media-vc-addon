package ca.saboor.discs.audio

import java.lang.reflect.Proxy
import kotlinx.coroutines.Job
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import su.plo.voice.api.server.audio.source.ServerProximitySource

class VoiceSourceTest {
    @Test fun `a source is removed once on success cancellation or late allocation`() {
        var removals = 0
        val source = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(ServerProximitySource::class.java)) { _, method, _ ->
            check(method.name == "remove")
            removals++
            null
        } as ServerProximitySource<*>
        val first = Job()
        val sender = Job()
        val setup = VoiceSourceSetup(first)
        setup.register(source)
        source.removeAfter(sender)
        setup.handOff()
        assertEquals(0, removals)
        sender.complete()
        assertEquals(1, removals)
        first.complete()
        first.cancel()
        assertEquals(1, removals)
        val cancelled = Job()
        VoiceSourceSetup(cancelled).register(source)
        cancelled.cancel()
        assertEquals(2, removals)
        VoiceSourceSetup(cancelled).register(source)
        assertEquals(3, removals)
    }
}
