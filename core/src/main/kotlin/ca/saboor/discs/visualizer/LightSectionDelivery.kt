package ca.saboor.discs.visualizer

import java.util.Collections
import java.util.IdentityHashMap

/** Owned by the light publisher. Rejoining or changing visibility creates a fresh viewer snapshot. */
internal class LightSectionDelivery<V : Any> {
    private var previous = Collections.newSetFromMap(IdentityHashMap<V, Boolean>())
    private var current = Collections.newSetFromMap(IdentityHashMap<V, Boolean>())

    fun <P> deliver(nearby: List<P>, changed: Boolean, session: (P) -> V?, send: (P) -> Boolean) {
        current.clear()
        for (player in nearby) {
            val viewer = session(player) ?: continue
            if ((!changed && viewer in previous) || send(player)) current.add(viewer)
        }
        val old = previous
        previous = current
        current = old
    }
}
