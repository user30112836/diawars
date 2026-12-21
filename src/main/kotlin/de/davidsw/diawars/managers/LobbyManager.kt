package de.davidsw.diawars.managers

import de.davidsw.diawars.Diawars
import de.davidsw.diawars.util.MiniMessageHelper.mm
import org.bukkit.Bukkit.getWorld
import org.bukkit.Location
import org.bukkit.WorldCreator
import org.bukkit.WorldType
import org.bukkit.entity.Player
import java.util.UUID

class LobbyManager(private val plugin: Diawars) {
    private val playersInLobby = mutableSetOf<UUID>()
    private val states get() = plugin.store.lobbyStateStore

    /** Cached lobby world name (refreshed on config reload). */
    var worldName: String = plugin.config.getString("lobby.world", "lobby") ?: "lobby"
        private set

    fun refreshWorldName() {
        worldName = plugin.config.getString("lobby.world", "lobby") ?: "lobby"
    }

    fun isLobbyWorld(worldName: String): Boolean = worldName == this.worldName

    fun isInLobby(playerId: UUID): Boolean = playerId in playersInLobby

    /** Drops the lobby tracking without teleporting (war return teleport). */
    fun forgetLobby(playerId: UUID) {
        playersInLobby.remove(playerId)
    }

    /** Marks [playerId] as in-lobby without teleporting (war end: lobby spawn). */
    fun markInLobby(playerId: UUID) {
        playersInLobby.add(playerId)
    }

    /**
     * Manual admin lock (`/admin lobby lock`), independent of a running
     * countdown. Persisted in config.yml (`lobby.manual-locked`) so a
     * restart does not silently release a locked lobby; every assignment
     * through the admin commands writes it back.
     */
    var manualLocked: Boolean = plugin.config.getBoolean("lobby.manual-locked", false)
        set(value) {
            field = value
            plugin.config.set("lobby.manual-locked", value)
            plugin.saveConfig()
        }

    /**
     * Effective lobby lock: true while manually locked by an admin OR while a
     * server-start countdown is running. Non-admin players cannot leave the
     * lobby then; admins always pass. The countdown manager is created right
     * after this manager in `Diawars.onEnable`, before anything reads this.
     */
    val locked: Boolean
        get() = manualLocked || plugin.countdownManager.isRunning() || plugin.warManager.holdsLobby

    fun lobbyPlayerCount(): Int = playersInLobby.size

    /** Lobby spawn from config, or null when world/section are missing. */
    fun getSpawnLocation(): Location? {
        val world = getWorld(worldName)
            ?: WorldCreator(worldName)
                .type(WorldType.FLAT)
                .generatorSettings("""{"layers":[],"biome":"minecraft:the_void"}""")
                .generateStructures(false)
                .createWorld()
            ?: return null
        val section = plugin.config.getConfigurationSection("lobby.spawn-point") ?: return null
        return Location(
            world,
            section.getDouble("x"),
            section.getDouble("y"),
            section.getDouble("z"),
            section.getDouble("yaw").toFloat(),
            section.getDouble("pitch").toFloat(),
        )
    }

    fun setSpawnToLocation(location: org.bukkit.Location) {
        plugin.config.set("lobby.world", location.world?.name ?: plugin.config.getString("lobby.world", "lobby"))
        plugin.config.set("lobby.spawn-point.x", location.x)
        plugin.config.set("lobby.spawn-point.y", location.y)
        plugin.config.set("lobby.spawn-point.z", location.z)
        plugin.config.set("lobby.spawn-point.yaw", location.yaw.toDouble())
        plugin.config.set("lobby.spawn-point.pitch", location.pitch.toDouble())
        plugin.saveConfig()
    }

    fun ensureWorldLoaded() {
        val world = getWorld(worldName) ?: WorldCreator(worldName)
            .type(WorldType.FLAT)
            .generatorSettings("""{"layers":[],"biome":"minecraft:the_void"}""")
            .generateStructures(false)
            .createWorld()
        if (world == null) {
            plugin.logger.severe("Could not create/load the lobby world '$worldName'!")
        } else {
            plugin.logger.info("Lobby world '$worldName' is ready.")
        }
    }

    fun sendToLobby(player: Player, saveState: Boolean = true): Boolean {
        if (plugin.warManager.isInspecting(player.uniqueId)) return false
        if (isInLobby(player.uniqueId)) return false
        if (plugin.eventManager.getSession(player.uniqueId) != null) return false
        // No escape to the safe lobby while tagged in a fight.
        if (plugin.pvpManager.isInFight(player.uniqueId)) return false

        val location = getSpawnLocation() ?: return false

        // The war finish passes saveState = false: the saved return state still
        // holds the pre-war location (terrain matches the restored world), while
        // the live inventory travels with the player either way.
        if (saveState) states.saveState(player)
        player.teleport(location)
        playersInLobby.add(player.uniqueId)

        return true
    }

    fun leaveLobby(player: Player): Boolean {
        if (!isInLobby(player.uniqueId)) return false
        // Locked lobby: regular players stay inside, admins always pass.
        if (locked && !player.hasPermission("diawars.admin")) return false
        playersInLobby.remove(player.uniqueId)

        // After a war, players wait in the lobby; leaving it returns them to
        // their last real-world position from before the war (persisted at war
        // entry), not to the team spawn. The staging-era lobby saved state is
        // stale by then and gets discarded.
        val warReturn = plugin.warManager.consumeReturnLocation(player)
        if (warReturn != null) {
            states.clearState(player.uniqueId)
            plugin.store.onboardingStore.markEnteredMainWorld(player.uniqueId)
            player.teleport(warReturn)
            return true
        }

        val onboarding = plugin.store.onboardingStore
        if (!onboarding.hasEnteredMainWorld(player.uniqueId)) {
            onboarding.markEnteredMainWorld(player.uniqueId)
            if (!sendPlayerToOwnZone(player)) {
                player.teleport(plugin.server.worlds.first().spawnLocation)
            }
            return true
        }

        if (!states.restoreState(player, true)) {
            if (!sendPlayerToOwnZone(player)) {
                player.teleport(plugin.server.worlds.first().spawnLocation)
            }
        }

        return true
    }

    fun handlePlayerJoin(player: Player) {
        if (isInLobby(player.uniqueId)) return
        if (!states.hasSavedState(player.uniqueId)) return

        playersInLobby.add(player.uniqueId)
        player.sendMessage(mm(
            "<yellow>Deine Lobby-Sitzung wurde durch einen Serverneustart unterbrochen. Du wurdest wieder in die Lobby gesetzt.</yellow>"
        ))
    }

    fun handleOnboardingJoin(player: Player) {
        if (plugin.store.onboardingStore.hasEnteredMainWorld(player.uniqueId)) return
        if (plugin.eventManager.getSession(player.uniqueId) != null) return

        playersInLobby.add(player.uniqueId)

        if (player.world.name != worldName) {
            val world = getWorld(worldName)
                ?: WorldCreator(worldName)
                    .type(WorldType.FLAT)
                    .generatorSettings("""{"layers":[],"biome":"minecraft:the_void"}""")
                    .generateStructures(false)
                    .createWorld()
            val section = plugin.config.getConfigurationSection("lobby.spawn-point")
            if (world != null && section != null) {
                player.teleport(Location(
                    world,
                    section.getDouble("x"),
                    section.getDouble("y"),
                    section.getDouble("z"),
                    section.getDouble("yaw").toFloat(),
                    section.getDouble("pitch").toFloat(),
                ))
            }
        }

        sendWelcomeMessage(player)
        grantStarterDiamonds(player)
    }

    /** One-time starter grant on first join. Marked before granting so a rejoin
     * before leaving the lobby cannot pay out twice; a full inventory or event
     * world is covered by RewardManager's pending balance. */
    private fun grantStarterDiamonds(player: Player) {
        val onboarding = plugin.store.onboardingStore
        if (onboarding.hasReceivedStarterDiamonds(player.uniqueId)) return
        // Players without a team are kicked on join: don't consume their
        // one-time reward, they receive it on the join after being added.
        if (!plugin.teamManager.isPlayerInTeam(player.uniqueId) && !player.hasPermission("diawars.admin")) return
        onboarding.markStarterDiamondsReceived(player.uniqueId)
        val amount = plugin.config.getInt("starter-diamonds", 32)
        if (amount > 0) {
            plugin.rewardManager.grantDiamondReward(player, amount)
        }
    }

    private fun sendPlayerToOwnZone(player: Player): Boolean {
        val team = plugin.teamManager.getPlayerTeam(player.uniqueId) ?: return false
        val location = plugin.teamManager.getSpawnLocation(team) ?: return false
        player.teleport(location)
        return true
    }

    private fun sendWelcomeMessage(player: Player) {
        player.sendMessage(mm("""
            <gold><bold>Willkommen auf dem Server!</bold></gold>
            
            <gray>Du befindest dich aktuell in der Lobby. Verlasse sie mit <yellow>/lobby</yellow> oder über das Menü mit <yellow>/menu</yellow> um in deine Zone zu gelangen.</gray>
            
            <gray>Damit du die Zonengrenze richtig sehen kannst, stelle deine Partikel im Spiel (Grafikeinstellungen) auf <yellow>Alle</yellow> oder <yellow>Verringert</yellow> und deaktiviere partikelreduzierende Resourcenpakete/Mods.</gray>
            
            <gray>Es gibt ein Handbuch zum Plugin welches im Menü unter <yellow>/menu</yellow> zu finden ist. Dieses beinhaltet eine kurze Einführung, ausfürliche Anleitungen zu allen Features und die Regeln dieses Servers welche du durch das Spielen akzeptierst.</gray>
            
            <aqua>Viel Spaß!</aqua>
        """.trimIndent()))
    }
}