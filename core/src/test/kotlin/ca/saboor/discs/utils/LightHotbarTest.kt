package ca.saboor.discs.utils

import java.lang.reflect.Proxy
import org.bukkit.Material
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.PlayerInventory
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class LightHotbarTest {
    private val slots = arrayOfNulls<ItemStack>(36)
    private var held = 5
    private val inventory = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(PlayerInventory::class.java)) { _, method, args ->
        when (method.name) {
            "getHeldItemSlot" -> held
            "setHeldItemSlot" -> { held = args[0] as Int; null }
            "getItem" -> slots[args[0] as Int]
            "setItem" -> { slots[args[0] as Int] = args[1] as ItemStack?; null }
            "addItem" -> {
                val overflow = hashMapOf<Int, ItemStack>()
                (args[0] as Array<*>).forEachIndexed { index, value ->
                    val slot = slots.indexOfFirst { it == null }
                    if (slot < 0) overflow[index] = value as ItemStack
                    else slots[slot] = value as ItemStack
                }
                overflow
            }
            else -> error(method.name)
        }
    } as PlayerInventory
    private val tools = mapOf(0 to ItemStack(Material.STICK), 8 to ItemStack(Material.SHEARS))
    private fun tool(item: ItemStack) = tools.values.any { it === item }

    @Test fun `finishing or keeping inventory restores the borrowed slots and leaves pickups alone`() {
        slots[0] = ItemStack(Material.DIAMOND, 7)
        slots[3] = ItemStack(Material.IRON_INGOT)
        val bar = LightHotbar(inventory, tools, 0)
        assertEquals(0, held)
        assertEquals(Material.IRON_INGOT, slots[3]?.type)
        slots[2] = ItemStack(Material.APPLE)
        bar.finish(inventory, null, ::tool) { fail<Unit>("unexpected overflow") }
        assertEquals(5, held)
        assertEquals(7, slots[0]?.amount)
        assertEquals(Material.DIAMOND, slots[0]?.type)
        assertEquals(Material.APPLE, slots[2]?.type)
        assertNull(slots[8])
    }

    @Test fun `a replacement is returned after all nine dye slots have been restored`() {
        val dyes = (0..8).associateWith { ItemStack(Material.RED_DYE) }
        for (i in 0..8) slots[i] = ItemStack(Material.EMERALD, i + 1)
        val bar = LightHotbar(inventory, dyes, 2)
        slots[0] = ItemStack(Material.RED_DYE, 7)
        slots[2] = ItemStack(Material.IRON_INGOT, 3)
        bar.finish(inventory, null, { item -> dyes.values.any { it === item } }) {
            fail<Unit>("there is room in the main inventory")
        }
        assertEquals((1..9).toList(), slots.take(9).map { it?.amount })
        assertEquals(7, slots.single { it?.type == Material.RED_DYE }?.amount)
        assertEquals(3, slots.single { it?.type == Material.IRON_INGOT }?.amount)
        assertEquals(5, held)
    }

    @Test fun `normal death replaces temporary tools in the drops exactly once`() {
        slots[8] = ItemStack(Material.DIAMOND)
        slots[4] = ItemStack(Material.APPLE)
        val bar = LightHotbar(inventory, tools, 8)
        val drops = slots.filterNotNull().toMutableList()
        bar.finish(inventory, drops, ::tool) { fail<Unit>("unexpected overflow") }
        assertEquals(listOf(Material.APPLE, Material.DIAMOND), drops.map { it.type })
    }

    @Test fun `an item given in a borrowed slot is returned even when storage is full`() {
        slots.fill(ItemStack(Material.STONE))
        val bar = LightHotbar(inventory, tools, 8)
        slots[8] = ItemStack(Material.GOLD_INGOT, 9)
        val overflow = mutableListOf<ItemStack>()
        bar.finish(inventory, null, ::tool, overflow::add)
        assertEquals(Material.STONE, slots[8]?.type)
        assertEquals(Material.GOLD_INGOT, overflow.single().type)
        assertEquals(9, overflow.single().amount)
    }
}
