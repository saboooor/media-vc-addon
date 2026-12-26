package ca.saboor.discs.utils

import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.PlayerInventory

/** Only borrow the slots occupied by editor tools. Restore the selected slot too. */
internal class LightHotbar(inventory: PlayerInventory, tools: Map<Int, ItemStack>, selected: Int) {
    private val held = inventory.heldItemSlot
    private val saved = tools.keys.associateWith { inventory.getItem(it)?.clone() }

    init {
        tools.forEach { (slot, item) -> inventory.setItem(slot, item) }
        inventory.heldItemSlot = selected
    }

    fun finish(
        inventory: PlayerInventory,
        drops: MutableList<ItemStack>?,
        isTool: (ItemStack) -> Boolean,
        overflow: (ItemStack) -> Unit
    ) {
        if (drops != null) {
            drops.removeIf(isTool)
            saved.values.filterNotNull().filterNot { it.type.isAir }.forEach(drops::add)
            return
        }

        // Another plugin or a pickup may have put a real item into a borrowed slot.
        val displaced = mutableListOf<ItemStack>()
        for ((slot, original) in saved) {
            val current = inventory.getItem(slot)
            if (current != null && !current.type.isAir && !isTool(current)) displaced.add(current.clone())
            inventory.setItem(slot, original)
        }
        inventory.heldItemSlot = held
        if (displaced.isNotEmpty()) inventory.addItem(*displaced.toTypedArray()).values.forEach(overflow)
    }
}
