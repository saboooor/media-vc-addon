package ca.saboor.discs

import ca.saboor.discs.command.subcommand.PlaylistCommand.QueueItem
import ca.saboor.discs.command.subcommand.PlaylistCommand.QueueView
import ca.saboor.discs.event.JukeboxProgressDisplay
import net.kyori.adventure.text.TextComponent
import java.lang.reflect.Proxy
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.World
import org.bukkit.block.Block
import org.bukkit.block.BlockFace
import org.bukkit.block.Chest
import org.bukkit.block.DoubleChest
import org.bukkit.inventory.DoubleChestInventory
import org.bukkit.inventory.Inventory
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class JukeboxProgressDisplayTest {
    @Test fun `queue hologram reads just the five displayed entries and reports the remaining count`() {
        val reads = mutableListOf<Int>()
        val items = object : AbstractList<QueueItem>() {
            override val size = 10000
            override fun get(index: Int): QueueItem {
                reads.add(index)
                return QueueItem("Track $index", "")
            }
        }
        val text = JukeboxProgressDisplay.queueText(QueueView(items, 4000, 0))
        assertEquals((4000..4004).toList(), reads)
        assertEquals("\n▶ 4001. Track 4000", (text.children().first() as TextComponent).content())
        assertEquals("\n+5995 more", (text.children().last() as TextComponent).content())
        assertEquals(1, JukeboxProgressDisplay.queueText(QueueView(items, 9999, 0)).children().size)
    }


    private fun <T> proxy(type: Class<T>, call: (String, Array<out Any?>?) -> Any?): T = type.cast(
        Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { instance, method, args ->
            when (method.name) {
                "equals" -> instance === args!![0]
                "hashCode" -> System.identityHashCode(instance)
                "toString" -> "Proxy<${type.simpleName}>"
                else -> call(method.name, args)
            }
        }
    )

    private fun mockWorld(name: String = "world"): World {
        return proxy(World::class.java) { methodName, _ ->
            when (methodName) {
                "getName" -> name
                else -> null
            }
        }
    }

    private fun mockBlock(x: Int, y: Int, z: Int, world: World, type: Material = Material.AIR): Block {
        val loc = Location(world, x.toDouble(), y.toDouble(), z.toDouble())
        return proxy(Block::class.java) { methodName, args ->
            when (methodName) {
                "getX" -> x
                "getY" -> y
                "getZ" -> z
                "getWorld" -> world
                "getLocation" -> loc
                "getType" -> type
                "getRelative" -> {
                    when (args?.size) {
                        1 -> {
                            val face = args[0] as BlockFace
                            mockBlock(x + face.modX, y + face.modY, z + face.modZ, world)
                        }
                        3 -> {
                            val modX = (args[0] as Number).toInt()
                            val modY = (args[1] as Number).toInt()
                            val modZ = (args[2] as Number).toInt()
                            mockBlock(x + modX, y + modY, z + modZ, world)
                        }
                        else -> null
                    }
                }
                else -> null
            }
        }
    }

    @Test
    fun `single jukebox without chest centers at height 1_35`() {
        val world = mockWorld()
        val jukebox = mockBlock(10, 64, 20, world, Material.JUKEBOX)

        val loc = JukeboxProgressDisplay.getDisplayLocation(jukebox)
        assertEquals(10.5, loc.x, 0.001)
        assertEquals(65.35, loc.y, 0.001)
        assertEquals(20.5, loc.z, 0.001)
    }

    @Test
    fun `shulker box above jukebox raises display above the box`() {
        val world = mockWorld()
        val inventory = proxy(Inventory::class.java) { _, _ -> null }
        val shulker = proxy(org.bukkit.block.ShulkerBox::class.java) { name, _ ->
            if (name == "getInventory") inventory else null
        }
        val above = proxy(Block::class.java) { name, _ ->
            if (name == "getState") shulker else null
        }
        val jukebox = proxy(Block::class.java) { name, _ ->
            when (name) {
                "getRelative" -> above
                "getLocation" -> Location(world, 10.0, 64.0, 20.0)
                else -> null
            }
        }
        val location = JukeboxProgressDisplay.getDisplayLocation(jukebox)
        assertEquals(10.5, location.x, 0.001)
        assertEquals(66.35, location.y, 0.001)
        assertEquals(20.5, location.z, 0.001)
    }

    @Test
    fun `double chest above jukebox centers at midpoint of both chest blocks`() {
        val world = mockWorld()
        val leftBlock = mockBlock(10, 65, 20, world, Material.CHEST)
        val rightBlock = mockBlock(11, 65, 20, world, Material.CHEST)

        val leftChest = proxy(Chest::class.java) { methodName, _ ->
            when (methodName) {
                "getBlock" -> leftBlock
                "getLocation" -> leftBlock.location
                else -> null
            }
        }

        val rightChest = proxy(Chest::class.java) { methodName, _ ->
            when (methodName) {
                "getBlock" -> rightBlock
                "getLocation" -> rightBlock.location
                else -> null
            }
        }

        var doubleChest: DoubleChest? = null
        val doubleChestInv = proxy(DoubleChestInventory::class.java) { methodName, _ ->
            when (methodName) {
                "getHolder" -> doubleChest
                "getLeftSide" -> proxy(Inventory::class.java) { name, _ ->
                    if (name == "getHolder") leftChest else null
                }
                "getRightSide" -> proxy(Inventory::class.java) { name, _ ->
                    if (name == "getHolder") rightChest else null
                }
                else -> null
            }
        }

        doubleChest = DoubleChest(doubleChestInv)

        val aboveBlock = proxy(Block::class.java) { methodName, _ ->
            when (methodName) {
                "getX" -> 10
                "getY" -> 65
                "getZ" -> 20
                "getWorld" -> world
                "getType" -> Material.CHEST
                "getState" -> proxy(Chest::class.java) { name, _ ->
                    when (name) {
                        "getBlock" -> leftBlock
                        "getInventory" -> doubleChestInv
                        else -> null
                    }
                }
                else -> null
            }
        }

        val jukebox = proxy(Block::class.java) { methodName, args ->
            when (methodName) {
                "getX" -> 10
                "getY" -> 64
                "getZ" -> 20
                "getWorld" -> world
                "getType" -> Material.JUKEBOX
                "getLocation" -> Location(world, 10.0, 64.0, 20.0)
                "getRelative" -> {
                    val modY = (args?.getOrNull(1) as? Number)?.toInt() ?: 0
                    if (modY == 1) aboveBlock else null
                }
                else -> null
            }
        }

        val loc = JukeboxProgressDisplay.getDisplayLocation(jukebox)
        // Midpoint of x=10 and x=11: (10 + 11)/2 + 0.5 = 11.0
        assertEquals(11.0, loc.x, 0.001)
        assertEquals(66.35, loc.y, 0.001)
        assertEquals(20.5, loc.z, 0.001)
    }

    @Test
    fun `hologram offset data class stores coordinates properly`() {
        val offset = ca.saboor.discs.event.HologramOffset(1.25, -0.5, 0.75)
        assertEquals(1.25, offset.x, 0.001)
        assertEquals(-0.5, offset.y, 0.001)
        assertEquals(0.75, offset.z, 0.001)
    }
}
