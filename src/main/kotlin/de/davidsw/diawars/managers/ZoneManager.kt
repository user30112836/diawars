package de.davidsw.diawars.managers

import de.davidsw.diawars.Diawars
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.entity.Player

class ZoneManager(private val plugin: Diawars) {
    companion object {
        const val ZONE_BOUNDARY = 0.0
    }

    fun isZoneWorld(world: World): Boolean {
        if (world.environment == World.Environment.THE_END) return false
        if (plugin.lobbyManager.isLobbyWorld(world.name)) return false
        if (plugin.warManager.isArchiveWorld(world.name)) return false
        return !plugin.eventManager.isEventWorld(world.name)
    }

    fun isInOwnZone(player: Player): Boolean {
        val team = plugin.teamManager.getPlayerTeam(player.uniqueId) ?: return false
        return isInTeamZone(player, team)
    }

    fun isInTeamZone(player: Player, team: Team): Boolean {
        if (!isZoneWorld(player.world)) return true
        // During the war the team halves are inactive: everyone may be and
        // act everywhere (vault claim rules are separate and stay in force).
        if (plugin.warManager.isRunning()) return true
        val x = player.location.x

        return when (team) {
            Team.TEAM_A -> x > ZONE_BOUNDARY
            Team.TEAM_B -> x <= ZONE_BOUNDARY
        }
    }

    fun isInPlayerZone(player: Player, location: Location): Boolean {
        val world = location.world ?: player.world
        if (!isZoneWorld(world)) return true
        if (plugin.warManager.isRunning()) return true
        val team = plugin.teamManager.getPlayerTeam(player.uniqueId) ?: return false
        val x = location.x

        return when (team) {
            Team.TEAM_A -> x > ZONE_BOUNDARY
            Team.TEAM_B -> x <= ZONE_BOUNDARY
        }
    }

    /**
     * Purely geographic own-half check (ignores the war override): used only
     * for displaying Heimatzone/Gegnerzone during the war, where the halves
     * have no gameplay meaning anymore.
     */
    fun isInOwnHalfGeographic(player: Player): Boolean {
        if (!isZoneWorld(player.world)) return false
        val team = plugin.teamManager.getPlayerTeam(player.uniqueId) ?: return false
        val x = player.location.x
        return when (team) {
            Team.TEAM_A -> x > ZONE_BOUNDARY
            Team.TEAM_B -> x <= ZONE_BOUNDARY
        }
    }

    fun hasCrossedBoundary(from: Location, to: Location): Boolean {
        if (plugin.warManager.isRunning()) return false
        return isZoneWorld(to.world) && (from.x > ZONE_BOUNDARY) != (to.x > ZONE_BOUNDARY)
    }
}