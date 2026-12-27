package ca.saboor.discs.svc

import java.util.UUID
import org.bukkit.Location
import org.bukkit.entity.Player

/** Keep optional Simple Voice Chat API types out of listener and player method signatures.
 * Bukkit reflects over those methods even on Plasmo-only servers. */
interface VoiceChatOutput {
    fun hasClient(playerId: UUID): Boolean
    fun createLocationalChannel(location: Location, distance: Float): Channel?
    fun createEntityChannel(player: Player, distance: Float): Channel?
    fun suspend()
    fun resume()
    fun attachToRunningServer()

    interface Channel {
        val id: UUID
        fun send(packet: ByteArray)
        fun flush()
        fun updateLocation(location: Location) {}
    }
}
