package ca.saboor.discs.screen

import com.github.retrooper.packetevents.PacketEvents
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerPluginMessage
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import org.bukkit.Bukkit
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerChangedWorldEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.event.player.PlayerRespawnEvent
import org.bukkit.plugin.java.JavaPlugin
import org.bukkit.plugin.messaging.PluginMessageListener

/** A client discards its screen layouts when it changes level. */
internal class ScreenSubscriptions {
    private val viewers = ConcurrentHashMap<Int, MutableSet<UUID>>()

    fun join(anchor: Int, id: UUID) =
        viewers.computeIfAbsent(anchor) { ConcurrentHashMap.newKeySet() }.add(id)

    fun contains(anchor: Int, id: UUID) = viewers[anchor]?.contains(id) == true
    fun leave(anchor: Int, id: UUID) = viewers[anchor]?.remove(id) == true
    fun departed(anchor: Int, nearby: Set<UUID>): List<UUID> {
        val known = viewers[anchor] ?: return emptyList()
        return known.filter { it !in nearby && known.remove(it) }
    }
    fun hasViewers(anchor: Int) = !viewers[anchor].isNullOrEmpty()
    fun retire(anchor: Int): Set<UUID> = viewers.remove(anchor).orEmpty()
    fun forget(id: UUID) = viewers.values.forEach { it.remove(id) }
    fun clear() = viewers.clear()
}

/** Only negotiated clients receive RGB. No media URL or authentication token leaves the server. */
object CompanionScreens : Listener, PluginMessageListener {
    const val PROTOCOL = 5
    private const val MAX_SCREEN_MAPS = 32 * 32
    internal fun supportsProtocol(message: ByteArray) = message.contentEquals(byteArrayOf(PROTOCOL.toByte()))
    const val HELLO = "vcb:screen_hello"
    const val FRAME = "vcb:screen_rgb"
    const val METADATA = "vcb:screen_metadata"
    const val CLEAR = "vcb:screen_clear"
    private val clients = ConcurrentHashMap.newKeySet<UUID>()
    private val subscribers = ScreenSubscriptions()
    fun start(plugin: JavaPlugin) {
        plugin.server.messenger.registerIncomingPluginChannel(plugin, HELLO, this)
        plugin.server.messenger.registerOutgoingPluginChannel(plugin, FRAME)
        plugin.server.messenger.registerOutgoingPluginChannel(plugin, METADATA)
        plugin.server.messenger.registerOutgoingPluginChannel(plugin, CLEAR)
        plugin.server.pluginManager.registerEvents(this, plugin)
    }
    override fun onPluginMessageReceived(channel: String, player: Player, message: ByteArray) {
        if (channel == HELLO && supportsProtocol(message)) {
            clients.add(player.uniqueId)
        }
    }
    fun capable(player: Player) = clients.contains(player.uniqueId)
    internal fun subscribed(anchor: Int, player: Player) = subscribers.contains(anchor, player.uniqueId)
    private val sequence = java.util.concurrent.atomic.AtomicInteger()
    fun frame(screen: Screen, jpeg: ByteArray, players: List<Player>, codec: Int = 0, width: Int = 0, height: Int = 0, stream: Int = 0, frame: Int = 0, keyframe: Boolean = true) {
        require(jpeg.size <= 4 * 1024 * 1024)
        val ids = screen.flatMapIds
        require(ids.size == screen.columns * screen.rows && ids.size in 1..MAX_SCREEN_MAPS)
        val viewers = players.filter(::capable)
        if (viewers.isEmpty()) return
        val anchor = ids.first()
        // Queue the layout and first frame on the same transport, in that order.
        val manager = PacketEvents.getAPI().playerManager
        var layout: WrapperPlayServerPluginMessage? = null
        for (viewer in viewers) {
            if (!subscribers.join(anchor, viewer.uniqueId)) continue
            try {
                val packet = layout ?: metadataPacket(screen).also { layout = it }
                manager.sendPacketSilently(viewer, packet)
            } catch (failure: Exception) {
                subscribers.leave(anchor, viewer.uniqueId)
                throw failure
            }
        }
        val body = ByteBuffer.allocate(36 + jpeg.size)
            .putInt(screen.columns).putInt(screen.rows)
            .putInt(codec).putInt(width).putInt(height).putInt(stream).putInt(frame).putInt(if (keyframe) 1 else 0).putInt(0)
        body.put(jpeg)
        val bytes = body.array()
        val number = sequence.incrementAndGet()
        for (offset in bytes.indices step 32748) {
            val length = minOf(32748, bytes.size - offset)
            val chunk = ByteBuffer.allocate(16 + length).putInt(anchor).putInt(number)
                .putInt(bytes.size).putInt(offset).put(bytes, offset, length).array()
            val packet = WrapperPlayServerPluginMessage(FRAME, chunk)
            viewers.forEach { manager.sendPacketSilently(it, packet) }
        }
    }

    internal fun retainViewers(anchor: Int, nearby: List<Player>) {
        if (!subscribers.hasViewers(anchor)) return
        val departed = subscribers.departed(anchor, nearby.mapTo(HashSet()) { it.uniqueId })
        if (departed.isNotEmpty()) clearViewers(anchor, departed)
    }

    fun clear(mapId: Int) {
        val viewers = subscribers.retire(mapId)
        if (viewers.isNotEmpty()) clearViewers(mapId, viewers)
    }

    private fun clearViewers(anchor: Int, viewers: Collection<UUID>) {
        val packet = WrapperPlayServerPluginMessage(CLEAR, ByteBuffer.allocate(4).putInt(anchor).array())
        viewers.forEach { id ->
            Bukkit.getPlayer(id)?.let { PacketEvents.getAPI().playerManager.sendPacketSilently(it, packet) }
        }
    }

    @EventHandler fun onWorld(event: PlayerChangedWorldEvent) = subscribers.forget(event.player.uniqueId)
    @EventHandler fun onRespawn(event: PlayerRespawnEvent) = subscribers.forget(event.player.uniqueId)
    @EventHandler fun onQuit(event: PlayerQuitEvent) {
        clients.remove(event.player.uniqueId)
        subscribers.forget(event.player.uniqueId)
    }

    fun shutdown() {
        subscribers.clear()
        clients.clear()
    }

    private fun metadataPacket(screen: Screen): WrapperPlayServerPluginMessage {
        val ids = screen.flatMapIds
        val body = ByteBuffer.allocate(16 + ids.size * 4)
            .putInt(ids.first()).putInt(screen.columns).putInt(screen.rows).putInt(ids.size)
        ids.forEach { body.putInt(it) }
        return WrapperPlayServerPluginMessage(METADATA, body.array())
    }
}
