package de.davidsw.diawars.managers

import de.davidsw.diawars.Diawars
import de.davidsw.diawars.util.ConfigFiles
import org.bukkit.Location
import org.bukkit.configuration.file.YamlConfiguration
import java.util.UUID

enum class Team(val configKey: String, var displayName: String) {
    TEAM_A("team-a", "Team A"),
    TEAM_B("team-b", "Team B");

    fun opponent(): Team = when (this) {
        TEAM_A -> TEAM_B
        TEAM_B -> TEAM_A
    }
}

class TeamManager(private val plugin: Diawars) {
    // ConcurrentHashMap: read from the async chat thread as well as main.
    private val playerTeams = java.util.concurrent.ConcurrentHashMap<UUID, Team>()
    private val teamSpawns = mutableMapOf<Team, CachedTeamSpawn>()
    private val teamsFile = ConfigFiles.resolve(plugin, "teams.yml")

    init {
        loadTeamsFromConfig()
    }

    private fun loadTeamFromConfig(config: YamlConfiguration, team: Team) {
        team.displayName = config.getString("${team.configKey}.display-name") ?: team.displayName
        config.getStringList("${team.configKey}.players").forEach { uuidString ->
            try {
                val uuid = UUID.fromString(uuidString)
                if (playerTeams.containsKey(uuid)) {
                    plugin.logger.warning("$uuidString exists in multiple teams, current team: $team")
                }
                playerTeams[uuid] = team
            } catch (_: IllegalArgumentException) {
                plugin.logger.warning("Invalid UUID in config for ${team.configKey}: $uuidString")
            }
        }
    }

    fun loadTeamsFromConfig() {
        playerTeams.clear()
        teamSpawns.clear()

        val config = YamlConfiguration.loadConfiguration(teamsFile)
        loadTeamFromConfig(config, Team.TEAM_A)
        loadTeamFromConfig(config, Team.TEAM_B)
        loadSpawnFromConfig(config, Team.TEAM_A)
        loadSpawnFromConfig(config, Team.TEAM_B)

        // Membership may have changed: cached team diamond totals are stale.
        // Guarded because this runs from init before Diawars.store exists;
        // PlayerDiamondStore.loadFrom() invalidates lazily in that case.
        try {
            plugin.store.playerDiamondStore.invalidateTeamTotals()
        } catch (_: UninitializedPropertyAccessException) {
        }

        plugin.logger.info("Loaded teams: ${playerTeams.values}")
    }

    private fun loadSpawnFromConfig(config: YamlConfiguration, team: Team) {
        val section = config.getConfigurationSection("${team.configKey}.spawn-point") ?: return
        teamSpawns[team] = CachedTeamSpawn(
            worldName = section.getString("world"),
            x = section.getDouble("x"),
            y = section.getDouble("y"),
            z = section.getDouble("z"),
            yaw = section.getDouble("yaw").toFloat(),
            pitch = section.getDouble("pitch").toFloat(),
        )
    }

    fun getPlayerTeam(playerId: UUID): Team? {
        return playerTeams[playerId]
    }

    fun isPlayerInTeam(playerId: UUID): Boolean {
        return playerTeams.containsKey(playerId)
    }

    fun arePlayersInSameTeam(playerA: UUID, playerB: UUID): Boolean {
        // Two teamless players are NOT in the same team: null == null must
        // not satisfy same-team checks (vault invites must not let a
        // teamless owner invite a teamless target).
        val team = getPlayerTeam(playerA) ?: return false
        return team == getPlayerTeam(playerB)
    }

    fun getTeamMembers(team: Team): Set<UUID> = playerTeams.filterValues { it == team }.keys

    fun getSpawnLocation(team: Team): Location? {
        val cached = teamSpawns[team] ?: return null
        val world = cached.worldName?.let { plugin.server.getWorld(it) }
            ?: plugin.server.worlds.firstOrNull()
            ?: return null

        return Location(world, cached.x, cached.y, cached.z, cached.yaw, cached.pitch)
    }

    private data class CachedTeamSpawn(
        val worldName: String?,
        val x: Double,
        val y: Double,
        val z: Double,
        val yaw: Float,
        val pitch: Float,
    )
    fun setDisplayName(team: Team, name: String) {
        val config = YamlConfiguration.loadConfiguration(teamsFile)
        config.set("${team.configKey}.display-name", name)
        config.save(teamsFile)
        loadTeamsFromConfig()
    }

    fun setSpawn(team: Team, world: String?, x: Double, y: Double, z: Double, yaw: Float, pitch: Float) {
        val config = YamlConfiguration.loadConfiguration(teamsFile)
        val path = "${team.configKey}.spawn-point"
        if (world != null) config.set("$path.world", world)
        config.set("$path.x", x)
        config.set("$path.y", y)
        config.set("$path.z", z)
        config.set("$path.yaw", yaw.toDouble())
        config.set("$path.pitch", pitch.toDouble())
        config.save(teamsFile)
        loadTeamsFromConfig()
    }

    fun addPlayer(team: Team, uuid: UUID) {
        val config = YamlConfiguration.loadConfiguration(teamsFile)
        val path = "${team.configKey}.players"
        val list = config.getStringList(path).toMutableList()
        val s = uuid.toString()
        if (s !in list) list.add(s)
        config.set(path, list)
        config.save(teamsFile)
        loadTeamsFromConfig()
    }

    fun removePlayer(team: Team, uuid: UUID) {
        val config = YamlConfiguration.loadConfiguration(teamsFile)
        val path = "${team.configKey}.players"
        val list = config.getStringList(path).toMutableList()
        list.remove(uuid.toString())
        config.set(path, list)
        config.save(teamsFile)
        loadTeamsFromConfig()
    }
}
