package ca.saboor.discs.utils

import ca.saboor.discs.utils.extend.suspendSyncFor
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerChangedWorldEvent
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.event.player.PlayerMoveEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.event.player.PlayerRespawnEvent
import org.bukkit.event.player.PlayerTeleportEvent
import org.bukkit.event.vehicle.VehicleMoveEvent
import org.bukkit.plugin.java.JavaPlugin
import su.plo.voice.api.server.PlasmoVoiceServer

/** Position snapshots are captured on the player's owning thread and queried without Bukkit calls. */
object PlayerAudience : Listener {
    data class Viewer(val player: Player, val world: String, val worldId: String, val x: Double, val y: Double,
                      val z: Double, val updated: Long) {
        fun within(x: Double, y: Double, z: Double, range: Double): Boolean {
            val dx = this.x - x; val dy = this.y - y; val dz = this.z - z
            return dx * dx + dy * dy + dz * dz <= range * range
        }
    }
    private val entries = ConcurrentHashMap<UUID, Viewer>()
    private val positions = SpatialIndex<UUID, Viewer>()
    private val worldNames = ConcurrentHashMap<String, String>()
    // Wait for the client after join, world change and respawn. Keep each
    // acknowledgement on its own session, even if a player reconnects with the same UUID.
    internal class ScreenSession(val player: Player, @Volatile var ready: Boolean = false)
    private val screenReady = ConcurrentHashMap<UUID, ScreenSession>()

    private fun session(id: UUID, player: Player) = screenReady[id]?.takeIf { it.player === player }
    internal fun session(player: Player) = session(player.uniqueId, player)?.takeIf { it.ready }
    fun canReceiveScreen(player: Player): Boolean = session(player.uniqueId, player)?.ready == true
    internal fun levelReady(id: UUID, player: Player) {
        session(id, player)?.ready = true
    }

    private fun awaitLevel(player: Player, location: Location, joining: Boolean = false) {
        if (!joining && session(player.uniqueId, player) == null) return
        screenReady[player.uniqueId] = ScreenSession(player)
        update(player, location)
    }

    fun start(plugin: JavaPlugin, scope: CoroutineScope, voiceServer: PlasmoVoiceServer?) {
        entries.clear()
        positions.clear()
        worldNames.clear()
        screenReady.clear()
        // A retired player's scheduler must not prevent the other online viewers from being initialized.
        for (player in Bukkit.getOnlinePlayers().toList()) scope.launch {
            suspendSyncFor(player, voiceServer, plugin) {
                if (!player.isOnline) return@suspendSyncFor
                val previous = screenReady.putIfAbsent(player.uniqueId, ScreenSession(player, ready = true))
                if (previous == null) update(player, player.location)
            }
        }
        plugin.server.pluginManager.registerEvents(this, plugin)
    }
    private fun update(player: Player, location: Location) {
        // Teleports and vehicle movement reach this path independently of onMove.
        if (session(player.uniqueId, player) == null) return
        val world = location.world ?: return
        val viewer = Viewer(player, world.name, world.uid.toString(), location.x, location.y, location.z, System.nanoTime())
        entries[player.uniqueId] = viewer
        worldNames[viewer.worldId] = viewer.world
        positions.put(player.uniqueId, viewer.world, viewer.x, viewer.y, viewer.z, viewer)
    }
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onMove(event: PlayerMoveEvent) {
        val current = session(event.player.uniqueId, event.player) ?: return
        // Older clients do not send PLAYER_LOADED. A server teleport is not a client acknowledgement.
        if (!current.ready && event !is PlayerTeleportEvent) current.ready = true
        val to = event.to ?: return
        val from = event.from
        if (event !is PlayerTeleportEvent && from.world == to.world && from.x == to.x && from.y == to.y && from.z == to.z) return
        if (event is PlayerTeleportEvent || System.nanoTime() - (entries[event.player.uniqueId]?.updated ?: 0L) >= 100_000_000L)
            update(event.player, to)
    }
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onTeleport(event: PlayerTeleportEvent) { event.to?.let { update(event.player, it) } }
    @EventHandler(priority = EventPriority.MONITOR)
    fun onRespawn(event: PlayerRespawnEvent) = awaitLevel(event.player, event.respawnLocation)
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onVehicleMove(event: VehicleMoveEvent) {
        fun samplePassengers(entity: org.bukkit.entity.Entity) {
            for (passenger in entity.passengers) {
                if (passenger is Player && System.nanoTime() - (entries[passenger.uniqueId]?.updated ?: 0L) >= 100_000_000L)
                    update(passenger, passenger.location)
                samplePassengers(passenger)
            }
        }
        samplePassengers(event.vehicle)
    }
    @EventHandler fun onJoin(event: PlayerJoinEvent) = awaitLevel(event.player, event.player.location, joining = true)
    @EventHandler fun onWorld(event: PlayerChangedWorldEvent) = awaitLevel(event.player, event.player.location)
    @EventHandler fun onQuit(event: PlayerQuitEvent) {
        val id = event.player.uniqueId
        val current = session(id, event.player) ?: return
        if (screenReady.remove(id, current)) {
            entries.remove(id)
            positions.remove(id)
        }
    }
    fun viewer(playerId: UUID): Viewer? = entries[playerId]
    fun positions(world: String, x: Double, y: Double, z: Double, range: Double): List<Viewer> =
        positions.nearby(worldNames[world] ?: world, x, y, z, range)
    fun nearby(world: String, x: Double, y: Double, z: Double, range: Double): List<Player> =
        positions(world, x, y, z, range).map { it.player }
    fun hasNearby(world: String, x: Double, y: Double, z: Double, range: Double): Boolean =
        positions.hasNearby(worldNames[world] ?: world, x, y, z, range)
    fun shutdown() { entries.clear(); positions.clear(); worldNames.clear(); screenReady.clear() }
}
