package ca.saboor.discs.command.subcommand

import ca.saboor.discs.PlaybackControls
import ca.saboor.discs.PlaybackControlsTest.Decoder
import ca.saboor.discs.event.JukeboxVisualizer
import java.lang.reflect.Proxy
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.World
import org.bukkit.block.Block
import org.bukkit.block.Chest
import org.bukkit.block.DoubleChest
import org.bukkit.entity.Player
import org.bukkit.inventory.DoubleChestInventory
import org.bukkit.inventory.Inventory
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import su.plo.voice.discs.event.JukeboxEventListener

class SeekCommandTest {
    @Test fun `absolute and signed times parse without wrapping`() {
        assertEquals(0L, SeekTime.parse("0")!!.resolve(1000))
        assertEquals(90_000L, SeekTime.parse("90")!!.resolve(1000))
        assertEquals(90_000L, SeekTime.parse("1:30")!!.resolve(1000))
        assertEquals(3_723_000L, SeekTime.parse("1:02:03")!!.resolve(1000))
        assertEquals(3_601_000L, SeekTime.parse("+60:00")!!.resolve(1000))
        assertEquals(500L, SeekTime.parse("-15")!!.resolve(15_500))
        assertEquals(0L, SeekTime.parse("-1:00")!!.resolve(10))
        assertEquals(Long.MAX_VALUE, SeekTime.parse("+15")!!.resolve(Long.MAX_VALUE - 1))
    }

    @Test fun `bad fields and timestamp overflow are rejected`() {
        for (text in listOf("", "-", "+", "-+5", "++3", " 1", "1.5", "1:1", ":00", "1:",
                "0:60", "1:60:00", "1::00", "1:2:03", "1:02:03:04", "9223372036854776", "999999999999999:00")) {
            assertNull(SeekTime.parse(text), text)
        }
    }

    private fun <T> proxy(type: Class<T>, call: (String, Array<out Any?>) -> Any?): T =
        type.cast(Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { self, method, args ->
            when (method.name) {
                "hashCode" -> System.identityHashCode(self)
                "equals" -> self === args?.firstOrNull()
                "toString" -> type.simpleName
                else -> call(method.name, args.orEmpty())
            }
        })

    private val world = proxy(World::class.java) { _, _ -> null }
    private val block = proxy(Block::class.java) { name, _ ->
        when (name) {
            "getType" -> Material.JUKEBOX
            "getLocation" -> Location(world, 0.0, 64.0, 0.0)
            else -> error(name)
        }
    }
    private var target: Block? = block
    private var mode = GameMode.SURVIVAL
    private var distance = 2.0
    private val permissions = mutableSetOf("vc.addon.discs.control", "vc.addon.discs.play")
    private val player = proxy(Player::class.java) { name, args ->
        when (name) {
            "getLocation" -> Location(world, distance, 64.0, 0.0)
            "getTargetBlockExact" -> target
            "getGameMode" -> mode
            "hasPermission" -> args.first() as String in permissions
            "sendMessage" -> null
            else -> error(name)
        }
    }
    private val jukeboxes = JukeboxEventListener()
    private val command = SeekCommand(jukeboxes,
        ControlCommand(jukeboxes, PlaylistCommand(jukeboxes), VisualizerCommand(JukeboxVisualizer(jukeboxes))))
    private fun seek(text: String) = command.execute(player, arrayOf("seek", text))

    @Test fun `uses transmitted position and sends one clamped seek to both decoders and video`() {
        val pv = Decoder()
        val svc = Decoder()
        val controls = PlaybackControls()
        jukeboxes.controlsByBlock[block] = controls
        controls.attach(pv.player)
        controls.attach(svc.player)
        controls.setSongEdges(2_000, 80_000)
        val video = mutableListOf<Long>()
        controls.onSeek = { video.add(it) }
        controls.frameSent(pv.player, 12_500)
        seek("+15")
        assertEquals(27_500L, pv.position)
        assertEquals(pv.position, svc.position)
        seek("1:05")
        seek("-5:00")
        seek("1:00:00")
        assertEquals(listOf(27_500L, 65_000L, 2_000L, 79_999L), video)
        assertEquals(79_999L, pv.position)
        assertEquals(pv.position, svc.position)
    }

    @Test fun `invalid requests live streams missing permissions and nearby untargeted jukeboxes never seek`() {
        val decoder = Decoder()
        jukeboxes.controlsByBlock[block] = PlaybackControls().apply { attach(decoder.player) }
        seek("1:70")
        target = null
        seek("5")
        target = block
        distance = 10.0
        seek("5")
        distance = 2.0
        mode = GameMode.SPECTATOR
        seek("5")
        mode = GameMode.SURVIVAL
        permissions.remove("vc.addon.discs.play")
        seek("5")
        assertEquals(30_000L, decoder.position)
        permissions.add("vc.addon.discs.play")
        for (live in listOf(Decoder(stream = true), Decoder(seekable = false))) {
            jukeboxes.controlsByBlock[block] = PlaybackControls().apply { attach(live.player) }
            seek("5")
            assertEquals(30_000L, live.position)
        }
    }

    @Test fun `a second relative command before new audio uses the first seek target`() {
        val decoder = Decoder()
        val controls = PlaybackControls()
        jukeboxes.controlsByBlock[block] = controls
        controls.attach(decoder.player, null, 90_000L)
        controls.frameSent(decoder.player, 30_000L)
        val video = mutableListOf<Long>()
        controls.onSeek = { video += it }
        seek("0")
        decoder.position = 30_000L
        seek("+5")
        assertEquals(listOf(0L, 5_000L), video)
        assertEquals(5_000L, controls.position)
        assertEquals(5_000L, decoder.position)
        assertNull(controls.transmittedPositionMs)
    }

    @Test fun `the far half of a double chest controls the jukebox beneath its partner`() {
        val air = proxy(Block::class.java) { _, _ -> Material.AIR }
        val partner = proxy(Block::class.java) { _, _ -> block }
        val left = proxy(Chest::class.java) { _, _ -> partner }
        lateinit var right: Chest
        lateinit var holder: DoubleChest
        val combined = proxy(DoubleChestInventory::class.java) { name, _ ->
            when (name) {
                "getHolder" -> holder
                "getLeftSide" -> proxy(Inventory::class.java) { _, _ -> left }
                "getRightSide" -> proxy(Inventory::class.java) { _, _ -> right }
                else -> error(name)
            }
        }
        holder = DoubleChest(combined)
        right = proxy(Chest::class.java) { name, _ -> if (name == "getInventory") combined else target }
        target = proxy(Block::class.java) { name, _ ->
            when (name) {
                "getType" -> Material.CHEST
                "getState" -> right
                "getRelative" -> air
                else -> error(name)
            }
        }
        val decoder = Decoder()
        jukeboxes.controlsByBlock[block] = PlaybackControls().apply { attach(decoder.player) }
        seek("5")
        assertEquals(5_000L, decoder.position)
    }
}
