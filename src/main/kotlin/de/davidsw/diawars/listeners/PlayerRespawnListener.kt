package de.davidsw.diawars.listeners

import de.davidsw.diawars.Diawars
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.Tag
import org.bukkit.block.data.type.RespawnAnchor
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerRespawnEvent

class PlayerRespawnListener(private val plugin: Diawars): Listener {
    @EventHandler
    fun onRespawn(event: PlayerRespawnEvent) {
        val player = event.player
        val deathWorld = player.world
        val spawnStore = plugin.store.playerSpawnStore
        // Vanilla's own respawn resolution before our override: a forced
        // spawnpoint (neither bed nor anchor) is only trusted when vanilla
        // resolved to exactly that spot.
        val vanillaLocation = event.respawnLocation

        if (plugin.lobbyManager.isLobbyWorld(deathWorld.name) || plugin.eventManager.isEventWorld(deathWorld.name)) {
            val storedWorldSpawn = spawnStore.getWorldSpawn(deathWorld.name, player.uniqueId)
            val worldBed = storedWorldSpawn?.takeIf { isUsableSpawn(event, vanillaLocation, it) }
            if (storedWorldSpawn != null && worldBed == null) {
                spawnStore.clearWorldSpawn(deathWorld.name, player.uniqueId)
            }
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

        val storedMainSpawn = spawnStore.getMainSpawn(player.uniqueId)
        val mainBed = storedMainSpawn?.takeIf { isUsableSpawn(event, vanillaLocation, it) }
        if (storedMainSpawn != null && mainBed == null) {
            spawnStore.clearMainSpawn(player.uniqueId)
        }
        if (mainBed != null) {
            event.respawnLocation = mainBed
            return
        }

        val team = plugin.teamManager.getPlayerTeam(player.uniqueId) ?: return
        val location = plugin.teamManager.getSpawnLocation(team) ?: return

        event.respawnLocation = location
    }

    /**
     * Whether a stored bed/anchor spawn still points at a usable spawn block.
     * Vanilla fires no event when a bed is destroyed (it re-validates at
     * respawn time), so without this check a broken bed would keep winning
     * over the team/event spawn for the first respawn after its destruction.
     * A stored spawn that is neither bed nor anchor (forced spawnpoint) is
     * only trusted when vanilla itself resolved this respawn to that block.
     */
    private fun isUsableSpawn(event: PlayerRespawnEvent, vanillaLocation: Location, stored: Location): Boolean {
        val block = stored.block
        val type = block.type
        if (Tag.BEDS.isTagged(type)) return true
        if (type == Material.RESPAWN_ANCHOR) {
            return (block.blockData as? RespawnAnchor)?.charges?.let { it > 0 } ?: false
        }
        if (event.isMissingRespawnBlock) return false
        return stored.world == vanillaLocation.world &&
                stored.blockX == vanillaLocation.blockX &&
                stored.blockY == vanillaLocation.blockY &&
                stored.blockZ == vanillaLocation.blockZ
    }
}