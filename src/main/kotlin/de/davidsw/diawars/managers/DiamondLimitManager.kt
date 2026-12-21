package de.davidsw.diawars.managers

import de.davidsw.diawars.Diawars
import de.davidsw.diawars.util.DiamondCounter
import de.tr7zw.nbtapi.NBT
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import org.bukkit.Color
import org.bukkit.Material
import org.bukkit.entity.Display
import org.bukkit.entity.Item
import org.bukkit.entity.Player
import org.bukkit.entity.TextDisplay
import org.bukkit.inventory.ItemStack
import org.bukkit.scheduler.BukkitRunnable
import java.util.UUID

class DiamondLimitManager(private val plugin: Diawars) {
    val trackedDiamonds = mutableMapOf<UUID, DiamondData>()

    // Display thresholds, refreshed from config once per tracking run (and on
    // event-driven tracking) instead of per item per second.
    private var yellowThreshold = 3000
    private var redThreshold = 1200

    private fun refreshTimerThresholds() {
        yellowThreshold = plugin.config.getInt("dia-timer.yellow", 3000)
        redThreshold = plugin.config.getInt("dia-timer.red", 1200)
    }

    data class DiamondData(
        val item: Item,
        val textDisplay: TextDisplay,
        var lastPos: org.bukkit.Location? = null,
        var lastSecond: Int = -1,
    )

    fun countDiamonds(player: Player): Int = DiamondCounter.countForPlayer(player)

    fun enforceLimit(player: Player, limit: Int) {
        val total = countDiamonds(player)
        if (total <= limit) return
        dropDiamondsFromInventory(player, excess = total - limit, keepAmount = limit)
    }

    fun dropAll(player: Player) {
        val total = countDiamonds(player)
        if (total == 0) return
        dropDiamondsFromInventory(player, excess = total, keepAmount = 0)
    }

    private fun dropDiamondsFromInventory(player: Player, excess: Int, keepAmount: Int) {
        var remaining = excess
        var left = keepAmount
        val inv = player.inventory
        for (i in inv.contents.indices) {
            if (remaining <= 0) break
            val item = inv.getItem(i) ?: continue

            when (item.type) {
                Material.DIAMOND -> {
                    val keep = minOf(item.amount, left)
                    val drop = item.amount - keep
                    inv.setItem(i, if (keep == 0) null else item.clone().apply { amount = keep })
                    if (drop > 0) {
                        player.location.world?.dropItemNaturally(player.location, ItemStack(Material.DIAMOND, drop))
                            ?.also { it.pickupDelay = 40 }
                    }
                    remaining -= drop
                    left -= keep
                }
                Material.DIAMOND_BLOCK -> {
                    // Value-based: never drop more than the excess. Dropping
                    // whole blocks overshot whenever the excess was not a
                    // multiple of 9 (lost up to 8 extra diamonds).
                    val slotValue = item.amount * 9
                    val keepValue = minOf(slotValue, left)
                    val dropValue = slotValue - keepValue
                    val keepBlocks = keepValue / 9
                    val keepLoose = keepValue % 9
                    inv.setItem(
                        i,
                        when {
                            keepValue == 0 -> null
                            keepBlocks > 0 -> item.clone().apply { amount = keepBlocks }
                            else -> ItemStack(Material.DIAMOND, keepValue)
                        },
                    )
                    if (keepBlocks > 0 && keepLoose > 0) {
                        // The slot holds the kept blocks; the loose remainder
                        // goes through the normal inventory (drops if full).
                        val leftover = inv.addItem(ItemStack(Material.DIAMOND, keepLoose))
                        leftover.values.forEach { stack ->
                            player.location.world?.dropItemNaturally(player.location, stack)
                                ?.also { it.pickupDelay = 40 }
                        }
                    }
                    val dropBlocks = dropValue / 9
                    val dropLoose = dropValue % 9
                    if (dropBlocks > 0) {
                        player.location.world?.dropItemNaturally(player.location, ItemStack(Material.DIAMOND_BLOCK, dropBlocks))
                            ?.also { it.pickupDelay = 40 }
                    }
                    if (dropLoose > 0) {
                        player.location.world?.dropItemNaturally(player.location, ItemStack(Material.DIAMOND, dropLoose))
                            ?.also { it.pickupDelay = 40 }
                    }
                    remaining -= dropValue
                    left -= keepValue
                }
                else -> continue
            }
        }
    }

    fun trackDiamond(item: Item) {
        if (!item.isValid || item.isDead) return
        // War reward diamonds never despawn and carry their own team-colored
        // label; the war manager owns them instead of the despawn timer.
        if (plugin.warManager.rewardTeam(item) != null) return
        if (item.uniqueId in trackedDiamonds) return

        item.isGlowing = true
        refreshTimerThresholds()

        val textDisplay = item.location.world.spawn(item.location.clone().add(0.0, 0.6, 0.0), TextDisplay::class.java) { display ->
            display.text(formatTimer(getTicksLived(item)))
            display.isShadowed = true
            display.isVisibleByDefault = true
            display.isPersistent = false
            display.backgroundColor = Color.fromARGB(160, 0, 0, 0)
            display.textOpacity = 230.toByte()
        }

        textDisplay.billboard = Display.Billboard.CENTER
        trackedDiamonds[item.uniqueId] = DiamondData(item, textDisplay)
    }

    private fun formatTimer(age: Int): Component {
        val ticks = 6000 - age
        val secondsLeft = (ticks / 20).coerceAtLeast(0)
        val minutes = secondsLeft / 60
        val seconds = secondsLeft % 60
        val color = when {
            ticks > yellowThreshold -> NamedTextColor.GREEN // green
            ticks > redThreshold -> NamedTextColor.YELLOW // yellow
            else -> NamedTextColor.RED // red
        }
        return Component.text("⏱ ${"%d:%02d".format(minutes, seconds)}", color)
    }

    fun startTrackingTask() {
        object: BukkitRunnable() {
            override fun run() {
                // Read once per run, not once per tracked item below.
                refreshTimerThresholds()
                val despawnTime = plugin.config.getInt("dia-timer.despawn-time", 6000)
                val toRemove = mutableListOf<UUID>()

                trackedDiamonds.forEach { (uuid, data) ->
                    val item = data.item

                    if (!item.isValid || item.isDead) {
                        data.textDisplay.remove()
                        toRemove.add(uuid)
                        return@forEach
                    }

                    val ticksLived = getTicksLived(item)
                    val ticksLeft = despawnTime - ticksLived

                    if (ticksLeft <= 0) {
                        plugin.diamondLogManager.log(
                            DiamondAction.DESPAWN, item.itemStack.type, item.itemStack.amount, location = item.location
                        )
                        data.textDisplay.remove()
                        toRemove.add(uuid)
                        return@forEach
                    }

                    // Only move/retext the label when it actually changed:
                    // teleporting + re-setting text every second per diamond
                    // spammed entities packets for static items.
                    val itemLoc = item.location.clone().add(0.0, 0.6, 0.0)
                    val secondsLeft = (6000 - ticksLived) / 20
                    if (data.lastPos == null || data.lastPos!!.distanceSquared(itemLoc) > 1.0) {
                        data.textDisplay.teleport(itemLoc)
                        data.lastPos = itemLoc
                    }
                    if (secondsLeft != data.lastSecond) {
                        data.lastSecond = secondsLeft
                        data.textDisplay.text(formatTimer(ticksLived))
                    }
                }
                toRemove.forEach { trackedDiamonds.remove(it) }
            }
        }.runTaskTimer(plugin, 0L, 20L)
    }

    fun removeTracking(item: Item) {
        val data  = trackedDiamonds.remove(item.uniqueId) ?: return
        data.textDisplay.remove()
    }

    fun reTrackDiamond(item: Item) {
        removeTracking(item)
        resetTicksLived(item)
        trackDiamond(item)
    }

    fun resetTicksLived(item: Item) {
        try {
            NBT.modify(item) { nbt ->
                nbt.setInteger("Age", 6000 - plugin.config.getInt("dia-timer.despawn-time", 6000))
            }
        } catch (e: Exception) {
            plugin.logger.warning("Failed to reset item ticks: ${e.message}")
        }
    }

    fun getTicksLived(item: Item): Int {
        var age = 0
        NBT.get(item) { nbt ->
            age = nbt.getInteger("Age")
        }
        return age
    }

    fun trackExistingDiamonds() {
        // Spread the startup entity scan over ticks (one world per tick) so
        // enable does not stall on a full entity sweep of every world.
        val worlds = plugin.server.worlds.toList()
        var index = 0
        object : org.bukkit.scheduler.BukkitRunnable() {
            override fun run() {
                if (index >= worlds.size) {
                    cancel()
                    return
                }
                val world = worlds[index++]
                world.entities
                    .filterIsInstance<Item>()
                    .filter { it.itemStack.type == Material.DIAMOND }
                    .forEach { trackDiamond(it) }
            }
        }.runTaskTimer(plugin, 1L, 1L)
    }

    fun convertDiamondBlocks(item: Item) {
        val stack = item.itemStack
        val diamondCount = stack.amount * 9
        if (diamondCount <= 64) {
            val newStack = ItemStack(Material.DIAMOND, diamondCount)
            item.itemStack = newStack
        } else {
            val stacks = diamondCount / 64
            val left = diamondCount % 64
            repeat(stacks) {
                val drop = item.location.world.dropItem(item.location, ItemStack(Material.DIAMOND, 64))
                drop.velocity = item.velocity
                drop.pickupDelay = item.pickupDelay
                drop.thrower = item.thrower
            }
            if (left > 0) {
                item.itemStack = ItemStack(Material.DIAMOND, left)
            } else {
                item.remove()
                return
            }
        }
        plugin.server.scheduler.runTaskLater(plugin, Runnable {
            resetTicksLived(item)
            trackDiamond(item)
        }, 2L)
    }
}