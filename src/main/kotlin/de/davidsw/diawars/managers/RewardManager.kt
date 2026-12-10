package de.davidsw.diawars.managers

import de.davidsw.diawars.Diawars
import de.davidsw.diawars.util.DiamondGlow
import de.davidsw.diawars.util.InventorySpace
import de.davidsw.diawars.util.MiniMessageHelper.pmm
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class RewardManager(private val plugin: Diawars) {
    private val store = plugin.store.rewardStore
    private var taskId = ConcurrentHashMap<UUID, Int>()

    fun startPlaytimeReward(player: Player) {
        if (taskId[player.uniqueId] != null) return
        if (!plugin.config.getBoolean("playtime-reward.enabled", false)) return
        if (!plugin.teamManager.isPlayerInTeam(player.uniqueId)) return

        // Guard against a zero/negative interval: a 0-period task throws.
        val intervalMinutes = plugin.config.getInt("playtime-reward.interval-minutes", 30).coerceAtLeast(1)
        val intervalTicks = intervalMinutes * 60 * 20L
        taskId[player.uniqueId] = plugin.server.scheduler.runTaskTimer(plugin, Runnable {
            val amount = plugin.config.getInt("playtime-reward.amount", 1)
            grantDiamondReward(player, amount)
        }, intervalTicks, intervalTicks).taskId
    }

    fun stopPlaytimeReward(player: Player) {
        if (taskId[player.uniqueId] != null) {
            plugin.server.scheduler.cancelTask(taskId[player.uniqueId]!!)
            taskId.remove(player.uniqueId)
        }
    }

    fun checkPendingPlayer(player: Player) {
        val pendingReward = store.getPending(player.uniqueId)
        if (pendingReward <= 0) return
        // Event worlds hold payouts back until the player returns.
        if (plugin.eventManager.isEventWorld(player.world.name)) return
        // Pending stays untouched unless the whole payout fits; otherwise the
        // player is told and it is retried on the next trigger.
        if (giveDiamonds(player, pendingReward)) {
            store.clearPending(player.uniqueId)
        }
    }

    fun grantDiamondReward(player: Player, amount: Int): Boolean = grantDiamondReward(player.uniqueId, amount)

    fun grantDiamondReward(playerId: UUID, amount: Int): Boolean {
        // Non-positive amounts must never reach the pending balance (a negative
        // addPending would silently reduce what the player is owed).
        if (amount <= 0) return false
        val player = plugin.server.getPlayer(playerId)
        if (player == null || !player.isOnline || plugin.eventManager.isEventWorld(player.world.name)) {
            store.addPending(playerId, amount)
            return false
        }
        if (giveDiamonds(player, amount)) return true
        // No inventory space: nothing was given (error message sent); keep the
        // reward pending so it can be paid out once space is free. It is not
        // counted twice because checkPendingPlayer does not re-add it.
        store.addPending(playerId, amount)
        return false
    }

    /**
     * Gives [amount] diamonds atomically: only when the whole amount fits in
     * the inventory. Otherwise nothing is given and an error message is sent.
     */
    private fun giveDiamonds(player: Player, amount: Int): Boolean {
        if (amount <= 0) return false
        val stacks = diamondStacks(amount)
        if (!InventorySpace.hasSpaceFor(player.inventory, stacks)) {
            player.sendMessage(pmm(InventorySpace.FULL_INVENTORY_MESSAGE))
            return false
        }
        // Split into legal max-stacks: a single oversized ItemStack exceeds the
        // 64 max-stack size and can throw before addItem ever sees it.
        for (stack in stacks) {
            player.inventory.addItem(stack)
        }
        plugin.diamondLogManager.log(DiamondAction.REWARD, Material.DIAMOND, amount, player)
        player.sendMessage(pmm("<green>Du hast <gold>$amount Diamant(en)</gold> erhalten!</green>"))
        return true
    }

    private fun diamondStacks(amount: Int): List<ItemStack> {
        val stacks = mutableListOf<ItemStack>()
        var rest = amount
        while (rest > 0) {
            val stackSize = minOf(rest, Material.DIAMOND.maxStackSize)
            stacks += DiamondGlow.applyGlow(ItemStack(Material.DIAMOND, stackSize))
            rest -= stackSize
        }
        return stacks
    }
}
