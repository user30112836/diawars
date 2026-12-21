package de.davidsw.diawars.managers

import de.davidsw.diawars.Diawars
import de.davidsw.diawars.stores.ScoreboardComponent
import de.davidsw.diawars.util.MiniMessageHelper.mm
import org.bukkit.entity.Player
import org.bukkit.scoreboard.DisplaySlot
import org.bukkit.scoreboard.Objective
import org.bukkit.scoreboard.Scoreboard
import io.papermc.paper.scoreboard.numbers.NumberFormat
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.minimessage.MiniMessage.miniMessage
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer
import org.bukkit.Bukkit.getOnlinePlayers
import org.bukkit.Bukkit.getScoreboardManager
import org.bukkit.scoreboard.Criteria
import java.util.UUID

class DiamondScoreboardManager(private val plugin: Diawars) {
    private var taskId: Int = -1

    private companion object {
        // Per-player scoreboard teams for the nametag above the player head.
        // Scoreboard team names are max 16 chars, so a shortened UUID is used.
        const val NAMETAG_TEAM_PREFIX = "dw_"
        const val NAMETAG_TEAM_NAME_LENGTH = 16
        const val NAMETAG_UUID_LENGTH = NAMETAG_TEAM_NAME_LENGTH - NAMETAG_TEAM_PREFIX.length
    }

    private data class BoardState(
        val playerDiamonds: Int,
        val teamDiamonds: Int,
        val opponentsDiamonds: Int,
        val ownZone: Boolean,
        val ownVaultDiamonds: Int?,
        val components: Set<ScoreboardComponent>,
    )
    private val lastState = mutableMapOf<UUID, BoardState>()
    private val lastListNames = mutableMapOf<UUID, net.kyori.adventure.text.Component>()

    fun start() {
        stop()
        taskId = plugin.server.scheduler.runTaskTimer(plugin, Runnable { update() }, 0L, 40L).taskId // 40 Ticks = 2 Second
    }

    fun stop() {
        if (taskId != -1) {
            plugin.server.scheduler.cancelTask(taskId)
            taskId = -1
        }
    }

    fun update() {
        val online = getOnlinePlayers()
        for (player in online) {
            plugin.store.playerDiamondStore.snapshotIfChanged(player)
            updateListName(player)
            updateSidebar(player)
        }
        // Drop cached list names of offline players.
        val onlineIds = online.mapTo(HashSet()) { it.uniqueId }
        lastListNames.keys.retainAll(onlineIds)
        updateNameTags()
    }

    /** Same coloring as the tab list/chat: AFK gray, PvP red, PvP-off green. */
    fun playerColor(player: Player): NamedTextColor = when {
        plugin.afkManager.isAfk(player.uniqueId) -> NamedTextColor.GRAY
        plugin.pvpManager.isEffectivePvPEnabled(player.uniqueId) -> NamedTextColor.DARK_RED
        else -> NamedTextColor.DARK_GREEN
    }

    private fun updateListName(player: Player) {
        val playerDiamonds = plugin.store.playerDiamondStore.getStoredCount(player.uniqueId)
        val playerColor = playerColor(player)

        val team = plugin.teamManager.getPlayerTeam(player.uniqueId)
        val name = if (team != null) {
            val teamColor = teamColor(team)
            val teamLabel = de.davidsw.diawars.util.MiniMessageHelper.escape(team.displayName)
            val suffix = eventWorldTabSuffix(player.world.name) ?: "<aqua>$playerDiamonds</aqua>"
            mm("<$teamColor>[$teamLabel]</$teamColor> <$playerColor>${player.name}</$playerColor> $suffix")
        } else {
            mm("<$playerColor>${player.name}</$playerColor>")
        }
        // Setting the list name unconditionally re-sends it every update
        // (2s) even when nothing changed; component equality is structural.
        if (lastListNames[player.uniqueId] != name) {
            lastListNames[player.uniqueId] = name
            player.playerListName(name)
        }
    }

    // ---- Nametag (name above the player head) ----

    /**
     * Shows the same info as the tab list/chat in the nametag: `[Team]` in team color
     * plus the name colored by AFK/PvP status. Nametag rendering uses per-client
     * scoreboard teams, so every scoreboard in use must carry the same per-player teams.
     */
    private fun updateNameTags() {
        val players = getOnlinePlayers().toList()
        val scoreboards = LinkedHashSet<Scoreboard>()
        scoreboards.add(getScoreboardManager().mainScoreboard)
        for (player in players) scoreboards.add(player.scoreboard)
        // Compute each player's nametag state once, not once per scoreboard.
        val states = players.associate { it.uniqueId to nameTagState(it) }
        for (scoreboard in scoreboards) applyNameTags(scoreboard, players, states)
    }

    /** Creates/updates one per-player `dw_*` team per online player on [scoreboard]. */
    fun applyNameTags(scoreboard: Scoreboard, players: List<Player>) {
        applyNameTags(scoreboard, players, players.associate { it.uniqueId to nameTagState(it) })
    }

    private fun applyNameTags(scoreboard: Scoreboard, players: List<Player>, states: Map<UUID, NameTagState>) {
        val onlineEntries = players.mapTo(HashSet()) { it.scoreboardEntryName }

        // drop leftover nametag teams for players that are no longer online
        for (team in scoreboard.teams.toList()) {
            if (!team.name.startsWith(NAMETAG_TEAM_PREFIX)) continue
            if (team.entries.none { it in onlineEntries }) team.unregister()
        }

        for (player in players) {
            val state = states[player.uniqueId] ?: nameTagState(player)
            val teamName = nameTagTeamName(player)
            val team = scoreboard.getTeam(teamName) ?: scoreboard.registerNewTeam(teamName)
            val entry = player.scoreboardEntryName
            if (team.prefix() != state.prefix) team.prefix(state.prefix)
            if (team.suffix() != Component.empty()) team.suffix(Component.empty())
            if (!team.hasColor() || team.color() != state.color) team.color(state.color)
            if (!team.hasEntry(entry)) team.addEntry(entry)
        }
    }

    private data class NameTagState(val prefix: Component, val color: NamedTextColor)

    private fun nameTagState(player: Player): NameTagState {
        val team = plugin.teamManager.getPlayerTeam(player.uniqueId)
        val prefix = if (team != null) {
            val color = teamColor(team)
            // Component.text keeps admin-set display names out of MiniMessage parsing
            Component.text("[", color)
                .append(Component.text(team.displayName, color))
                .append(Component.text("] ", color))
        } else {
            Component.empty()
        }
        return NameTagState(prefix, playerColor(player))
    }

    private fun nameTagTeamName(player: Player): String =
        NAMETAG_TEAM_PREFIX + player.uniqueId.toString().replace("-", "").take(NAMETAG_UUID_LENGTH)

    private fun eventWorldTabSuffix(worldName: String): String? {
        val event = plugin.store.eventStore.getByWorld(worldName) ?: return null
        val color = when (event.state) {
            de.davidsw.diawars.stores.EventState.BUILDING -> "yellow"
            de.davidsw.diawars.stores.EventState.ACTIVE -> "green"
            de.davidsw.diawars.stores.EventState.SUBMITTED -> "gray"
            de.davidsw.diawars.stores.EventState.REJECTED,
            de.davidsw.diawars.stores.EventState.ACCEPTED,
            de.davidsw.diawars.stores.EventState.ENDED -> "gray"
        }
        val name = event.name
        val displayName = if (name.length > 15) name.take(12) + "..." else name
        return "<$color>${de.davidsw.diawars.util.MiniMessageHelper.escape(displayName)}</$color>"
    }

    private fun updateSidebar(player: Player) {
        val pref = plugin.store.scoreboardPreferencesStore.getPreference(player.uniqueId)

        if (!pref.sidebarEnabled) {
            if (lastState.containsKey(player.uniqueId)) {
                player.scoreboard = getScoreboardManager().mainScoreboard
                lastState.remove(player.uniqueId)
            }
            return
        }

        val playerDiamonds = plugin.store.playerDiamondStore.getStoredCount(player.uniqueId)
        val team = plugin.teamManager.getPlayerTeam(player.uniqueId) ?: return
        val teamDiamonds = plugin.store.playerDiamondStore.getTotalTeamCount(team) + plugin.store.vaultDiamondStore.getTeamTotal(team)
        val opponents = team.opponent()
        val opponentsDiamonds = plugin.store.playerDiamondStore.getTotalTeamCount(opponents) + plugin.store.vaultDiamondStore.getTeamTotal(opponents)
        // Geographic display value: during the war isInOwnZone is always true,
        // but the sidebar still shows the half you're standing in (cosmetic only).
        val ownZone = plugin.zoneManager.isInOwnHalfGeographic(player)
        val ownVaultId = plugin.store.vaultClaimStore.getClaimByOwner(player.uniqueId)?.vaultId
        val ownVaultDiamonds = ownVaultId?.let { plugin.store.vaultDiamondStore.getVaultCount(it) }

        val newState = BoardState(playerDiamonds, teamDiamonds, opponentsDiamonds, ownZone, ownVaultDiamonds, pref.enabledComponents)
        if (lastState[player.uniqueId] != newState) {
            renderSidebar(
                player, playerDiamonds,
                team, teamDiamonds,
                opponents, opponentsDiamonds,
                ownZone, ownVaultDiamonds, pref.enabledComponents,
            )
            lastState[player.uniqueId] = newState
        }
    }

    private fun renderSidebar(
        player: Player,
        playerDiamonds: Int,
        team: Team,
        teamDiamonds: Int,
        opponents: Team,
        opponentsDiamonds: Int,
        ownZone: Boolean,
        ownVaultDiamonds: Int?,
        components: Set<ScoreboardComponent>,
    ) {
        val scoreboard: Scoreboard = getScoreboardManager().newScoreboard
        val objective: Objective = scoreboard.registerNewObjective("diawars", Criteria.DUMMY, mm("<gold><bold>Diawars</bold></gold>"))
        objective.displaySlot = DisplaySlot.SIDEBAR
        objective.numberFormat(NumberFormat.blank())

        val limit = plugin.config.getInt("diamond-limit", 32)

        val teamLabel = de.davidsw.diawars.util.MiniMessageHelper.escape(team.displayName)
        val teamColor = teamColor(team)

        val playerColor = when {
            playerDiamonds > limit -> NamedTextColor.RED
            playerDiamonds == limit -> NamedTextColor.YELLOW
            else -> NamedTextColor.AQUA
        }

        val opponentsLabel = de.davidsw.diawars.util.MiniMessageHelper.escape(opponents.displayName)
        val opponentsColor = teamColor(opponents)

        val mm = miniMessage()
        val showTeam = ScoreboardComponent.TEAM_DIAMONDS in components
        val showOpponents = ScoreboardComponent.OPPONENTS_DIAMONDS in components
        val showPlayer = ScoreboardComponent.PLAYER_DIAMONDS in components
        val showZone = ScoreboardComponent.ZONE_STATUS in components
        val showOwnVault = ScoreboardComponent.OWN_VAULT in components

        val lines = mutableListOf<Component>()
        // Separator entries must be unique strings: scoreboard entries are keyed by
        // text, so identical " " lines would overwrite each other and collapse.
        lines += mm.deserialize(" ")

        if (showTeam || showOpponents) {
            lines += mm.deserialize("<white>Team</white>")
            if (showTeam) lines += mm.deserialize("  <$teamColor>$teamLabel</$teamColor> <gray>|</gray> <aqua>$teamDiamonds</aqua>")
            if (showOpponents) lines += mm.deserialize("  <$opponentsColor>$opponentsLabel</$opponentsColor> <gray>|</gray> <aqua>$opponentsDiamonds</aqua>")
            lines += mm.deserialize("  ")
        }

        if (showPlayer) {
            lines += mm.deserialize("<white>Deine Diamanten</white>")
            lines += mm.deserialize("  <$playerColor>$playerDiamonds / $limit</$playerColor>")
            lines += mm.deserialize("   ")
        }

        if (showOwnVault && ownVaultDiamonds != null) {
            lines += mm.deserialize("<white>Dein Vault</white>")
            lines += mm.deserialize("  <aqua>$ownVaultDiamonds</aqua>")
            lines += mm.deserialize("    ")
        }

        if (showZone) {
            lines += if (plugin.zoneManager.isZoneWorld(player.world)) {
                if (ownZone) {
                    mm.deserialize("<dark_green> Heimatzone</dark_green>")
                } else {
                    mm.deserialize("<dark_red> Gegnerzone</dark_red>")
                }
            } else {
                mm.deserialize("<gold> Neutrale Zone</gold>")
            }
        }

        lines.forEachIndexed { index, component ->
            val text = LegacyComponentSerializer.legacySection().serialize(component)
            objective.getScore(text).score = lines.size - index
        }

        applyNameTags(scoreboard, getOnlinePlayers().toList())
        player.scoreboard = scoreboard
    }

    private fun teamColor(team: Team) = when (team) {
        Team.TEAM_A -> NamedTextColor.GREEN
        Team.TEAM_B -> NamedTextColor.BLUE
    }

    fun clearPlayer(player: Player) {
        lastState.remove(player.uniqueId)
        player.scoreboard = getScoreboardManager().mainScoreboard
    }
}
