package de.davidsw.diawars.listeners

import de.davidsw.diawars.Diawars
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.entity.PlayerDeathEvent
import org.bukkit.event.player.PlayerAdvancementDoneEvent

/**
 * Feeds the leaderboards: finished advancements (revoked outside the main
 * world by the manager) and deaths/kills in the main world. Playtime is
 * accrued by [de.davidsw.diawars.managers.LeaderboardManager]'s own tick.
 */
class LeaderboardListener(private val plugin: Diawars) : Listener {

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onAdvancementDone(event: PlayerAdvancementDoneEvent) {
        plugin.leaderboardManager.handleAdvancement(event.player, event.advancement)
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onPlayerDeath(event: PlayerDeathEvent) {
        plugin.leaderboardManager.handleDeath(event.entity, event.entity.killer)
    }
}
