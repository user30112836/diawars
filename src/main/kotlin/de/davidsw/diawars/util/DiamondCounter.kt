package de.davidsw.diawars.util

import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack

object DiamondCounter {
    fun countForPlayer(player: Player): Int {
        var total = 0
        for (item in player.inventory.contents) {
            if (item != null) total += countInItem(item)
        }
        return total
    }

    fun countInItem(item: ItemStack): Int = when (item.type) {
        Material.DIAMOND -> item.amount
        Material.DIAMOND_BLOCK -> item.amount * 9
        else -> 0
    }
}