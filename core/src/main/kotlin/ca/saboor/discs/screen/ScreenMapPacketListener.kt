package ca.saboor.discs.screen

import ca.saboor.discs.utils.PlayerAudience
import com.github.retrooper.packetevents.event.PacketListener
import com.github.retrooper.packetevents.event.PacketReceiveEvent
import com.github.retrooper.packetevents.event.PacketSendEvent
import com.github.retrooper.packetevents.protocol.packettype.PacketType
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerMapData
import org.bukkit.entity.Player

/** Track client level readiness and block competing updates to active video maps. */
class ScreenMapPacketListener(private val screens: ScreenManager) : PacketListener {
    private val reportedConflict = java.util.concurrent.atomic.AtomicBoolean(false)

    // Minecraft 1.21.4 added this packet. Older PacketEvents builds may lack the enum constant.
    private val loaded = try { PacketType.Play.Client.PLAYER_LOADED } catch (_: NoSuchFieldError) { null }

    override fun onPacketReceive(event: PacketReceiveEvent) {
        if (event.packetType !== loaded || event.isCancelled) return
        val id = event.user.uuid ?: return
        val player = event.getPlayer<Any>() as? Player ?: return
        PlayerAudience.levelReady(id, player)
    }

    override fun onPacketSend(event: PacketSendEvent) {
        if (event.isCancelled || event.packetType != PacketType.Play.Server.MAP_DATA) return
        val viewerId = event.user?.uuid ?: return
        val mapId = WrapperPlayServerMapData(event).mapId
        if (screens.isVideoMapFor(viewerId, mapId)) {
            event.isCancelled = true
            if (reportedConflict.compareAndSet(false, true)) {
                logger.info("Blocked a competing map update for active video map $mapId")
            }
        }
    }

    companion object {
        private val logger = org.slf4j.LoggerFactory.getLogger("ScreenMapPacketListener")
    }
}
