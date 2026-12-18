package de.davidsw.diawars.listeners

import com.destroystokyo.paper.event.player.PlayerSetSpawnEvent
import de.davidsw.diawars.Diawars
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener

class PlayerSpawnChangeListener(private val plugin: Diawars): Listener {
    @EventHandler
    fun onSpawnChange(event: PlayerSetSpawnEvent) {
        val playerId = event.player.uniqueId
        val newSpawn = event.location
        if (newSpawn == null) {
            // The bed/anchor was destroyed and the spawn cleared by vanilla:
            // forget our stored copy too, so respawn falls back to the
            // configured event spawn (or world/main spawn) instead of a stale bed.
            val deathWorld = event.player.world.name
            when {
                plugin.eventManager.isEventWorld(deathWorld) ->
                    plugin.store.playerSpawnStore.clearWorldSpawn(deathWorld, playerId)
                plugin.lobbyManager.isLobbyWorld(deathWorld) ->
                    plugin.store.playerSpawnStore.clearWorldSpawn(deathWorld, playerId)
                else -> plugin.store.playerSpawnStore.clearMainSpawn(playerId)
            }
            return
        }
        val worldName = newSpawn.world?.name ?: return

        if (plugin.lobbyManager.isLobbyWorld(worldName) || plugin.eventManager.isEventWorld(worldName)) {
            plugin.store.playerSpawnStore.setWorldSpawn(worldName, playerId, newSpawn)
        } else {
            plugin.store.playerSpawnStore.setMainSpawn(playerId, newSpawn)
        }
    }
}