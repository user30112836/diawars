package de.davidsw.diawars.util

import org.bukkit.inventory.Inventory
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.PlayerInventory

/**
 * Pre-checks whether an inventory has room for a set of items, mirroring
 * Bukkit's [Inventory.addItem] stacking rules (matching partial stacks first,
 * then empty slots, per-item max stack size, storage slots only).
 *
 * Used to hand out items atomically: a player only receives items when
 * everything fits, otherwise an error message is shown and nothing is given.
 */
object InventorySpace {

    /** MiniMessage error shown when the inventory cannot hold the incoming items. */
    const val FULL_INVENTORY_MESSAGE =
        "<red>Dein Inventar ist voll! Mache mindestens einen Platz frei, um das Item zu erhalten.</red>"

    fun hasSpaceFor(inventory: Inventory, items: List<ItemStack>): Boolean =
        hasSpaceFor(inventory, *items.toTypedArray())

    fun hasSpaceFor(inventory: Inventory, vararg items: ItemStack): Boolean {
        if (items.isEmpty()) return true
        val slots = storageContents(inventory).map { it?.clone() }.toMutableList()
        val inventoryMaxStack = inventory.maxStackSize
        for (item in items) {
            if (item.type.isAir || item.amount <= 0) continue
            var remaining = item.amount
            val maxStack = minOf(item.maxStackSize, inventoryMaxStack).coerceAtLeast(1)
            while (remaining > 0) {
                // Fill matching partial stacks first (re-scan after each mutation,
                // like Bukkit's firstPartial loop); order does not affect feasibility.
                for (i in slots.indices) {
                    val slot = slots[i] ?: continue
                    if (slot.amount >= maxStack || !slot.isSimilar(item)) continue
                    val move = minOf(maxStack - slot.amount, remaining)
                    slot.amount += move
                    remaining -= move
                    if (remaining <= 0) break
                }
                if (remaining <= 0) break
                // Then take an empty slot.
                val empty = slots.indexOfFirst { it == null }
                if (empty == -1) return false
                val move = minOf(maxStack, remaining)
                val placed = item.clone()
                placed.amount = move
                slots[empty] = placed
                remaining -= move
            }
        }
        return true
    }

    /** Slots [Inventory.addItem] can actually use. */
    private fun storageContents(inventory: Inventory): Array<ItemStack?> =
        if (inventory is PlayerInventory) inventory.storageContents else inventory.contents
}
