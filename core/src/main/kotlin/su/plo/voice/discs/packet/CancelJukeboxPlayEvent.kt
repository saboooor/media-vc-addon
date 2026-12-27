package su.plo.voice.discs.packet

import ca.saboor.discs.utils.extend.suspendSyncAt
import com.github.retrooper.packetevents.event.PacketListener
import com.github.retrooper.packetevents.event.PacketSendEvent
import com.github.retrooper.packetevents.protocol.packettype.PacketType
import com.github.retrooper.packetevents.util.Vector3i
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEffect
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.block.Jukebox
import org.bukkit.plugin.java.JavaPlugin
import org.koin.core.component.inject
import su.plo.voice.api.server.PlasmoVoiceServer
import su.plo.voice.discs.item.DiscHelper
import su.plo.voice.discs.utils.PluginKoinComponent
import su.plo.voice.discs.utils.extend.isCustomDisc
import su.plo.voice.discs.utils.extend.getValue
import su.plo.voice.discs.utils.extend.getterOrNull
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class CancelJukeboxPlayEvent : PacketListener, PluginKoinComponent {

    private data class Key(val viewer: UUID, val position: Vector3i)
    private val pending = ConcurrentHashMap<Key, WrapperPlayServerEffect>()

    private val scope: CoroutineScope by inject()
    private val plugin: JavaPlugin by inject()
    private val voiceServer: PlasmoVoiceServer? by getterOrNull()
    private val discHelper: DiscHelper by inject()

    override fun onPacketSend(event: PacketSendEvent) {
        if (event.packetType != PacketType.Play.Server.EFFECT || event.isCancelled) return

        val packet = WrapperPlayServerEffect(event)

        // https://minecraft.wiki/w/Java_Edition_protocol#World_Event
        // 1010: Play record
        // 1011: Stop record
        if (packet.type != 1010 && packet.type != 1011) return

        val user = event.user ?: return
        val key = Key(user.uuid ?: return, packet.position)
        if (packet.type == 1011) {
            pending.remove(key)
            return
        }

        val player = Bukkit.getPlayer(key.viewer) ?: return
        val world = player.world
        val pos = packet.position
        val location = Location(world, pos.x.toDouble(), pos.y.toDouble(), pos.z.toDouble())

        // A playlist swap can precede JUKEBOX_PLAY. Inspect the live record on its region
        // for both native playlists and the older-server backport.
        event.isCancelled = true

        val newPacket = WrapperPlayServerEffect(packet.type, packet.position, packet.data, packet.isGlobalEvent)
        pending[key] = newPacket
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                suspendSyncAt(location, voiceServer, plugin) {
                    if (!player.isOnline || player.world != world) return@suspendSyncAt
                    if (!world.isChunkLoaded(pos.x shr 4, pos.z shr 4)) return@suspendSyncAt
                    val jukebox = location.block.getState(false) as? Jukebox ?: return@suspendSyncAt
                    if (!pending.remove(key, newPacket)) return@suspendSyncAt
                    // Burning over a playing vanilla disc does not always produce a stop packet.
                    if (jukebox.record.isCustomDisc(discHelper)) {
                        user.sendPacketSilently(WrapperPlayServerEffect(1011, pos, 0, false))
                    } else {
                        user.sendPacketSilently(newPacket)
                    }
                }
            } finally {
                pending.remove(key, newPacket)
            }
        }
    }
}
