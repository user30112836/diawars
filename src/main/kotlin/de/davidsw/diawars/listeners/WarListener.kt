package de.davidsw.diawars.listeners

import de.davidsw.diawars.Diawars
import org.bukkit.entity.Item
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.entity.EntityDamageEvent
import org.bukkit.event.entity.EntityDamageByEntityEvent
import org.bukkit.event.entity.EntityPickupItemEvent
import org.bukkit.event.entity.ItemMergeEvent
import org.bukkit.event.inventory.InventoryPickupItemEvent
import org.bukkit.event.player.PlayerChangedWorldEvent
import org.bukkit.event.player.PlayerDropItemEvent
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.event.player.PlayerTeleportEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.event.world.ChunkLoadEvent
import de.davidsw.diawars.util.MiniMessageHelper.mm

/**
 * War reward items and war lifecycle hooks: reward diamonds only despawn
 * never and can only be picked up by the winning team. Merges involving
 * them are cancelled so their labels/tags cannot be lost into a normal stack.
 */
class WarListener(private val plugin: Diawars) : Listener {
    private val dropHints = mutableMapOf<java.util.UUID, Long>()

    @EventHandler
    fun onPlayerJoin(event: PlayerJoinEvent) {
        plugin.warManager.handlePlayerJoin(event.player)
    }

    @EventHandler
    fun onPlayerQuit(event: PlayerQuitEvent) {
        plugin.warManager.handlePlayerQuit(event.player)
    }

    /**
     * From the warning phase on (for the whole war), players cannot drop items
     * in the lobby anymore. The lobby spawn area is kept permanently loaded
     * from then on, so nothing dropped there is ever lost to an unload cycle.
     */
    /**
     * During preparation phase 2, every hit that actually triggers the fight
     * timer asks the attacker to stop fighting (fights delay the
     * evacuation/backup). No throttle on purpose: the request repeats on
     * every hit while tagged. Hits in the lobby never tag (damage there is
     * cancelled and `PvPListener` skips fight detection), so they stay silent.
     */
    @EventHandler(priority = EventPriority.HIGH)
    fun onHit(event: EntityDamageByEntityEvent) {
        if (!plugin.warManager.isPreparing()) return
        val victim = event.entity as? Player ?: return
        val attacker = resolveAttacker(event.damager) ?: return
        if (attacker.uniqueId == victim.uniqueId) return
        if (!plugin.pvpManager.isInFight(attacker.uniqueId)) return
        attacker.sendMessage(mm("<yellow>Bitte hören Sie auf zu kämpfen! Die Vorbereitung der Kriegszeit läuft – Kämpfe verzögern den Start.</yellow>"))
    }

    private fun resolveAttacker(damager: org.bukkit.entity.Entity): Player? = when (damager) {
        is Player -> damager
        is org.bukkit.entity.Projectile -> damager.shooter as? Player
        is org.bukkit.entity.AreaEffectCloud -> damager.source as? Player
        else -> null
    }

    @EventHandler(priority = EventPriority.HIGH)
    fun onDropItem(event: PlayerDropItemEvent) {
        if (!plugin.warManager.isActivePhase()) return
        val player = event.player
        if (!plugin.lobbyManager.isLobbyWorld(player.world.name)) return
        event.isCancelled = true
        val now = System.currentTimeMillis()
        if (now - (dropHints[player.uniqueId] ?: 0L) >= 5000) {
            dropHints[player.uniqueId] = now
            player.sendMessage(mm("<yellow>Während der Kriegszeit (inkl. Vorbereitung) kannst du in der Lobby keine Items ablegen.</yellow>"))
        }
    }

    @EventHandler(priority = EventPriority.HIGH)
    fun onPickup(event: EntityPickupItemEvent) {
        val team = plugin.warManager.rewardTeam(event.item) ?: return
        val player = event.entity as? Player ?: return
        if (plugin.teamManager.getPlayerTeam(player.uniqueId) != team) {
            event.isCancelled = true
            plugin.warManager.notifyWrongTeamPickup(player, team)
        }
    }

    @EventHandler(priority = EventPriority.HIGH)
    fun onTeleport(event: PlayerTeleportEvent) {
        plugin.warManager.handleTeleport(event)
    }

    @EventHandler
    fun onChangedWorld(event: PlayerChangedWorldEvent) {
        plugin.warManager.handleChangedWorld(event.player)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onPickupSuccess(event: EntityPickupItemEvent) {
        if (plugin.warManager.isRewardItem(event.item)) {
            plugin.warManager.removeRewardLabel(event.item)
        }
    }

    @EventHandler(priority = EventPriority.HIGH)
    fun onInventoryPickup(event: InventoryPickupItemEvent) {
        if (plugin.warManager.isRewardItem(event.item)) {
            event.isCancelled = true
        }
    }

    @EventHandler(priority = EventPriority.HIGH)
    fun onItemMerge(event: ItemMergeEvent) {
        if (plugin.warManager.isRewardItem(event.entity) || plugin.warManager.isRewardItem(event.target)) {
            event.isCancelled = true
        }
    }

    @EventHandler(priority = EventPriority.HIGH)
    fun onItemDamage(event: EntityDamageEvent) {
        val item = event.entity as? Item ?: return
        if (plugin.warManager.isRewardItem(item)) {
            event.isCancelled = true
        }
    }

    @EventHandler
    fun onChunkLoad(event: ChunkLoadEvent) {
        plugin.warManager.handleStagingChunkLoad(event.chunk)
        val rewards = event.chunk.entities.filterIsInstance<Item>()
            .filter { plugin.warManager.isRewardItem(it) }
        if (rewards.isEmpty()) return
        plugin.server.scheduler.runTask(plugin, Runnable {
            rewards.forEach { plugin.warManager.registerRewardItem(it) }
        })
    }
}
