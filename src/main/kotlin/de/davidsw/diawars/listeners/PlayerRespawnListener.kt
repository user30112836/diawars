package de.davidsw.diawars.listeners

import de.davidsw.diawars.Diawars
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerRespawnEvent

class PlayerRespawnListener(private val plugin: Diawars): Listener {
    @EventHandler
    fun onRespawn(event: PlayerRespawnEvent) {
        val player = event.player
        val deathWorld = player.world
        val spawnStore = plugin.store.playerSpawnStore

        if (plugin.lobbyManager.isLobbyWorld(deathWorld.name) || plugin.eventManager.isEventWorld(deathWorld.name)) {
            val worldBed = spawnStore.getWorldSpawn(deathWorld.name, player.uniqueId)
            // Event worlds: a bed wins, then the builder-set spawn, then the world spawn.
            val eventSpawn = if (worldBed == null && plugin.eventManager.isEventWorld(deathWorld.name)) {
                plugin.eventManager.getSession(player.uniqueId)?.let { session ->
                    plugin.eventManager.spawnLocation(deathWorld, session.eventId)
                }
            } else {
                null
            }
            event.respawnLocation = worldBed ?: eventSpawn ?: deathWorld.spawnLocation
            if (plugin.eventManager.isEventWorld(deathWorld.name)) {
                // Death cleared the configured event effects; restore them a tick after
                // respawn (same pattern as the night-vision listener).
                plugin.server.scheduler.runTaskLater(plugin, Runnable {
                    if (player.isOnline) plugin.eventManager.reapplyConfiguredEffects(player)
                }, 1L)
            }
            return
        }

        val mainBed = spawnStore.getMainSpawn(player.uniqueId)
        if (mainBed != null) {
            event.respawnLocation = mainBed
            return
        }

        val team = plugin.teamManager.getPlayerTeam(player.uniqueId) ?: return
        val location = plugin.teamManager.getSpawnLocation(team) ?: return

        event.respawnLocation = location
    }
}