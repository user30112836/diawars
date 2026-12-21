package de.davidsw.diawars.listeners

import de.davidsw.diawars.Diawars
import de.davidsw.diawars.managers.DiamondAction
import de.davidsw.diawars.managers.EventManager
import org.bukkit.GameRules
import org.bukkit.Material
import org.bukkit.entity.Item
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.entity.EntityDamageEvent
import org.bukkit.event.entity.EntityRemoveEvent
import org.bukkit.event.entity.ItemMergeEvent
import org.bukkit.event.entity.ItemSpawnEvent
import org.bukkit.event.entity.PlayerDeathEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.event.world.ChunkLoadEvent

class DiamondLimitListener(private val plugin: Diawars): Listener {
    @EventHandler
    fun onPlayerQuit(event: PlayerQuitEvent) {
        val player = event.player
        val session = plugin.eventManager.getSession(player.uniqueId)
        if (session != null || plugin.eventManager.isEventWorld(player.world.name)) {
            // Inside an event world the live inventory is the event inventory:
            // persist it for the next join instead of enforcing the main-world
            // diamond limit on it or snapshotting event dias as main score.
            // REVIEW sessions hold no event inventory (spectator), nothing to save.
            if (session != null && session.mode != EventManager.SessionMode.REVIEW) {
                plugin.store.eventInventoryStore.saveInventory(session.eventId, player)
            }
            return
        }
        val limit = if (plugin.pvpManager.isInFight(player.uniqueId)) 0 else plugin.config.getInt("diamond-limit", 32)
        plugin.diamondLimitManager.enforceLimit(player, limit)
        plugin.store.playerDiamondStore.snapshot(player)
    }

    @EventHandler
    fun onItemSpawn(event: ItemSpawnEvent) {
        val item = event.entity.itemStack
        if (item.type == Material.DIAMOND) {
            plugin.diamondLogManager.log(DiamondAction.DROP, item.type, item.amount, location = event.entity.location)
            plugin.server.scheduler.runTask(plugin, Runnable {
                plugin.diamondLimitManager.resetTicksLived(event.entity)
                plugin.diamondLimitManager.trackDiamond(event.entity)
            })
        }
        if (item.type == Material.DIAMOND_BLOCK) {
            plugin.diamondLogManager.log(DiamondAction.DROP, item.type, item.amount, location = event.entity.location)
            plugin.server.scheduler.runTask(plugin, Runnable {
                plugin.diamondLimitManager.convertDiamondBlocks(event.entity)
            })
        }
    }

    @EventHandler
    fun onEntityRemove(event: EntityRemoveEvent) {
        // Vanilla removes age-expired items (Age >= 6000) before the 1s
        // tracking task can observe an expired timer, so despawns must be
        // logged here. Paper fires DESPAWN specifically for the item
        // lifespan expiry, distinct from PICKUP/MERGE/UNLOAD removals.
        if (event.cause != EntityRemoveEvent.Cause.DESPAWN) return
        val item = event.entity as? Item ?: return
        if (item.uniqueId !in plugin.diamondLimitManager.trackedDiamonds) return
        val stack = item.itemStack
        plugin.diamondLogManager.log(
            DiamondAction.DESPAWN, stack.type, stack.amount, location = item.location
        )
        plugin.diamondLimitManager.removeTracking(item)
    }

    @EventHandler
    fun onEntityDamage(event: EntityDamageEvent) {
        val entity = event.entity
        if (entity is Item && entity.uniqueId in plugin.diamondLimitManager.trackedDiamonds) {
            event.isCancelled = true
        }
    }

    @EventHandler
    fun onItemMerge(event: ItemMergeEvent) {
        val item = event.entity
        val target = event.target

        if (target.itemStack.type != Material.DIAMOND && item.itemStack.type != Material.DIAMOND) return

        plugin.server.scheduler.runTaskLater(plugin, Runnable {
            plugin.diamondLimitManager.reTrackDiamond(target)
        }, 2L)
    }

    @EventHandler
    fun onChunkLoad(event: ChunkLoadEvent) {
        // Snapshot now, track next tick: spawning a TextDisplay (+ NBT reads) per
        // diamond inline stalls chunk loading and can cascade into lag.
        val diamonds = event.chunk.entities
            .filterIsInstance<Item>()
            .filter { it.itemStack.type == Material.DIAMOND }
            .filter { it.uniqueId !in plugin.diamondLimitManager.trackedDiamonds }
        if (diamonds.isEmpty()) return
        plugin.server.scheduler.runTask(plugin, Runnable {
            diamonds.forEach { plugin.diamondLimitManager.trackDiamond(it) }
        })
    }

    @EventHandler
    fun onPlayerDeath(event: PlayerDeathEvent) {
        // Event-world deaths must not touch the main-world diamond score, and the
        // main-world drop-on-death rule does not apply to event inventories
        // (governed by the event's own keep-inventory gamerule instead).
        if (plugin.eventManager.isEventWorld(event.player.world.name)) return
        if (!(event.player.world.getGameRuleValue(GameRules.KEEP_INVENTORY))) return
        val player = event.entity
        plugin.diamondLimitManager.dropAll(player)
        plugin.store.playerDiamondStore.saveCount(player, 0)
    }
}