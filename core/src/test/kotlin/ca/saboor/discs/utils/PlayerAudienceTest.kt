package ca.saboor.discs.utils

import com.google.common.collect.ImmutableSet
import java.lang.reflect.Proxy
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import net.kyori.adventure.text.Component
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.entity.Player
import org.bukkit.event.player.PlayerChangedWorldEvent
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.event.player.PlayerMoveEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.event.player.PlayerRespawnEvent
import org.bukkit.event.player.PlayerTeleportEvent
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class PlayerAudienceTest {
    @AfterEach fun clear() { PlayerAudience.shutdown() }
    private fun world(name: String, id: UUID): World = Proxy.newProxyInstance(
        javaClass.classLoader, arrayOf(World::class.java)) { self, method, args ->
        when (method.name) {
            "getName" -> name
            "getUID" -> id
            "equals" -> self === args[0]
            "hashCode" -> System.identityHashCode(self)
            "toString" -> name
            else -> null
        }
    } as World
    private fun player(location: Location, reads: AtomicInteger, id: UUID = UUID.randomUUID()): Player =
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Player::class.java)) { self, method, args ->
            when (method.name) {
                "getLocation" -> { reads.incrementAndGet(); location }
                "getUniqueId" -> id
                "equals" -> self === args[0]
                "hashCode" -> System.identityHashCode(self)
                "toString" -> id.toString()
                else -> null
            }
        } as Player

    @Test fun `audience queries use captured positions and respect worlds range and teleports`() {
        val worldId = UUID.randomUUID()
        val first = world("first", worldId)
        val second = world("second", UUID.randomUUID())
        val reads = AtomicInteger()
        val location = Location(first, 3.0, 4.0, 0.0)
        val viewer = player(location, reads)
        PlayerAudience.onJoin(PlayerJoinEvent(viewer, Component.empty()))
        repeat(10) {
            assertEquals(listOf(viewer), PlayerAudience.nearby("first", 0.0, 0.0, 0.0, 5.0))
            assertTrue(PlayerAudience.hasNearby(worldId.toString(), 0.0, 0.0, 0.0, 5.0))
            assertFalse(PlayerAudience.hasNearby("second", 0.0, 0.0, 0.0, 100.0))
            assertFalse(PlayerAudience.hasNearby("first", 0.0, 0.0, 0.0, 4.9))
        }
        assertEquals(1, reads.get(), "Background audience queries must never read live player locations")
        val destination = Location(second, 1.0, 0.0, 0.0)
        PlayerAudience.onTeleport(PlayerTeleportEvent(viewer, location, destination, PlayerTeleportEvent.TeleportCause.PLUGIN))
        assertFalse(PlayerAudience.hasNearby("first", 0.0, 0.0, 0.0, 100.0))
        assertTrue(PlayerAudience.hasNearby("second", 0.0, 0.0, 0.0, 5.0))
        PlayerAudience.onQuit(PlayerQuitEvent(viewer, Component.empty(), PlayerQuitEvent.QuitReason.DISCONNECTED))
        assertFalse(PlayerAudience.hasNearby("second", 0.0, 0.0, 0.0, 5.0))
        assertEquals(1, reads.get())
    }

    @Test fun `rotation alone preserves the snapshot and reconnect replaces the player instance`() {
        val world = world("world", UUID.randomUUID())
        val location = Location(world, 0.0, 0.0, 0.0)
        val id = UUID.randomUUID()
        val reads = AtomicInteger()
        val original = player(location, reads, id)
        PlayerAudience.onJoin(PlayerJoinEvent(original, Component.empty()))
        val before = PlayerAudience.positions("world", 0.0, 0.0, 0.0, 10.0).single()
        PlayerAudience.onMove(PlayerMoveEvent(original, location, location.clone().apply { yaw = 90f }))
        assertSame(before, PlayerAudience.positions("world", 0.0, 0.0, 0.0, 10.0).single())
        PlayerAudience.onQuit(PlayerQuitEvent(original, Component.empty(), PlayerQuitEvent.QuitReason.DISCONNECTED))
        val replacement = player(location, reads, id)
        PlayerAudience.onJoin(PlayerJoinEvent(replacement, Component.empty()))
        assertSame(replacement, PlayerAudience.nearby("world", 0.0, 0.0, 0.0, 10.0).single())
    }

    @Test fun `loaded players can see screens without moving after login world change and respawn`() {
        val location = Location(world("spawn", UUID.randomUUID()), 0.0, 64.0, 0.0)
        val reads = AtomicInteger()
        val viewer = player(location, reads)
        PlayerAudience.onJoin(PlayerJoinEvent(viewer, Component.empty()))
        assertFalse(PlayerAudience.canReceiveScreen(viewer))
        PlayerAudience.levelReady(viewer.uniqueId, viewer)
        assertTrue(PlayerAudience.canReceiveScreen(viewer))

        PlayerAudience.onWorld(PlayerChangedWorldEvent(viewer, world("old", UUID.randomUUID())))
        assertFalse(PlayerAudience.canReceiveScreen(viewer))
        PlayerAudience.levelReady(viewer.uniqueId, viewer)
        assertTrue(PlayerAudience.canReceiveScreen(viewer))

        PlayerAudience.onRespawn(PlayerRespawnEvent(viewer, location, false, false, ImmutableSet.builder()))
        assertFalse(PlayerAudience.canReceiveScreen(viewer))
        PlayerAudience.levelReady(viewer.uniqueId, viewer)
        assertTrue(PlayerAudience.canReceiveScreen(viewer))
        assertEquals(2, reads.get(), "A network acknowledgement must not query a live location")
    }

    @Test fun `late acknowledgements and disconnects cannot replace the current viewer`() {
        val location = Location(world("spawn", UUID.randomUUID()), 0.0, 64.0, 0.0)
        val id = UUID.randomUUID()
        val first = player(location, AtomicInteger(), id)
        val next = player(location, AtomicInteger(), id)
        PlayerAudience.onJoin(PlayerJoinEvent(first, Component.empty()))
        PlayerAudience.onJoin(PlayerJoinEvent(next, Component.empty()))
        PlayerAudience.levelReady(id, first)
        assertFalse(PlayerAudience.canReceiveScreen(first))
        assertFalse(PlayerAudience.canReceiveScreen(next))
        PlayerAudience.levelReady(id, next)
        PlayerAudience.onMove(PlayerMoveEvent(first, location, location.clone().apply { yaw = 90f }))
        PlayerAudience.onTeleport(PlayerTeleportEvent(first, location, location.clone().add(100.0, 0.0, 0.0)))
        assertSame(next, PlayerAudience.viewer(id)?.player)
        PlayerAudience.onRespawn(PlayerRespawnEvent(first, location, false, false, ImmutableSet.builder()))
        PlayerAudience.onWorld(PlayerChangedWorldEvent(first, location.world!!))
        PlayerAudience.onQuit(PlayerQuitEvent(first, Component.empty(), PlayerQuitEvent.QuitReason.DISCONNECTED))
        assertTrue(PlayerAudience.canReceiveScreen(next))
        assertSame(next, PlayerAudience.viewer(id)?.player)
        PlayerAudience.onQuit(PlayerQuitEvent(next, Component.empty(), PlayerQuitEvent.QuitReason.DISCONNECTED))
        PlayerAudience.levelReady(id, next)
        PlayerAudience.onTeleport(PlayerTeleportEvent(next, location, location))
        assertNull(PlayerAudience.viewer(id))
        assertFalse(PlayerAudience.canReceiveScreen(next))
    }
}
