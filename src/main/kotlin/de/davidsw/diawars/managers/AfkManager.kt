package de.davidsw.diawars.managers

import de.davidsw.diawars.Diawars
import de.davidsw.diawars.listeners.AfkActivityListener
import de.davidsw.diawars.util.MiniMessageHelper.pmm
import org.bukkit.Bukkit.getCurrentTick
import org.bukkit.Bukkit.getPlayer
import org.bukkit.entity.Player
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * AFK tracking with two activity sources:
 *
 * - Players whose client mod listens on [AfkActivityListener.CHANNEL] report
 *   real local input (see the mods' AfkActivityTracker): only those reports
 *   keep them non-AFK. Server-visible events (look changes, swings, toggles,
 *   interacts) are ignored for them, so fabricated movement packets from a
 *   bot or hacked client no longer reset the timer.
 * - Everyone else (Bedrock, outdated mod, mod-less admins) keeps the legacy
 *   server-side detection via [recordActivity].
 *
 * Both paths only advance the shared [lastActivity] stamp; [checkAfk] marks
 * a player AFK once that stamp is older than the configured threshold.
 */
class AfkManager(private val plugin: Diawars) {
    private val lastActivity = ConcurrentHashMap<UUID, Int>()
    private val afkPlayers = Collections.newSetFromMap(ConcurrentHashMap<UUID, Boolean>())
    private val lastRecorded = ConcurrentHashMap<UUID, Int>()
    // Client-reported input counters: last accepted value and its tick, used
    // to drop replays/stale reports and to throttle report floods.
    private val lastClientInputs = ConcurrentHashMap<UUID, Long>()
    private val lastClientAcceptedTick = ConcurrentHashMap<UUID, Int>()
    private var taskId = -1

    private val afkThresholdTicks get() = plugin.config.getInt("afk.threshold-seconds", 300) * 20

    /** Whether the player's client mod reports local input itself. */
    fun usesClientActivity(player: Player): Boolean {
        return AfkActivityListener.CHANNEL in player.listeningPluginChannels
    }

    /** Join stamp: a player who never touches anything still goes AFK. */
    fun seedPlayer(playerId: UUID) {
        lastActivity[playerId] = getCurrentTick()
    }

    /**
     * Legacy server-side activity (look/interact/... events). Ignored for
     * players with the client activity channel — their mod is authoritative.
     */
    fun recordActivity(playerId: UUID) {
        // Async chat reaches this too: clearAfk's side effects (list names,
        // pending-message delivery, reward restart) are main-thread work.
        if (!org.bukkit.Bukkit.isPrimaryThread()) {
            org.bukkit.Bukkit.getScheduler().runTask(plugin, Runnable { recordActivity(playerId) })
            return
        }
        val player = getPlayer(playerId)
        if (player != null && usesClientActivity(player)) {
            return
        }
        val now = getCurrentTick()
        if (lastRecorded[playerId] == now) return
        lastRecorded[playerId] = now
        lastActivity[playerId] = now
        clearAfk(playerId)
    }

    /**
     * Client-reported activity: [inputs] is the mod's cumulative input-tick
     * counter, which must strictly advance. Reports arriving faster than
     * [MIN_CLIENT_REPORT_INTERVAL_TICKS] after the last accepted one are
     * dropped without consuming the counter, so a flooding client cannot
     * starve its own later reports.
     */
    fun recordClientActivity(playerId: UUID, inputs: Long) {
        if (inputs <= 0) return
        val now = getCurrentTick()
        val last = lastClientInputs[playerId]
        if (last != null) {
            if (inputs <= last) return
            val lastAccepted = lastClientAcceptedTick[playerId] ?: 0
            if (now - lastAccepted < MIN_CLIENT_REPORT_INTERVAL_TICKS) return
        }
        lastClientInputs[playerId] = inputs
        lastClientAcceptedTick[playerId] = now
        lastActivity[playerId] = now
        clearAfk(playerId)
    }

    private fun clearAfk(playerId: UUID) {
        if (afkPlayers.remove(playerId)) {
            getPlayer(playerId)?.let {
                updateListName(it, false)
                plugin.messageManager.deliverPending(it)
            }
            val player = getPlayer(playerId) ?: return
            plugin.rewardManager.startPlaytimeReward(player)
        }
    }

    fun isAfk(playerId: UUID): Boolean {
        return afkPlayers.contains(playerId)
    }

    fun cleanupPlayer(playerId: UUID) {
        lastActivity.remove(playerId)
        afkPlayers.remove(playerId)
        lastRecorded.remove(playerId)
        lastClientInputs.remove(playerId)
        lastClientAcceptedTick.remove(playerId)
    }

    fun start() {
        stop()
        taskId = plugin.server.scheduler.runTaskTimer(plugin, Runnable { checkAfk() }, 20L, 20L).taskId
    }

    fun stop() {
        if (taskId != -1) {
            plugin.server.scheduler.cancelTask(taskId)
            taskId = -1
        }
    }

    private fun checkAfk() {
        val now = getCurrentTick()
        for (player in plugin.server.onlinePlayers) {
            val last = lastActivity[player.uniqueId] ?: now
            val isAfkNow = now - last >= afkThresholdTicks
            val wasAfk = afkPlayers.contains(player.uniqueId)

            if (isAfkNow && !wasAfk) {
                afkPlayers.add(player.uniqueId)
                updateListName(player, true)
                plugin.rewardManager.stopPlaytimeReward(player)
            }
        }
    }

    private fun updateListName(player: Player, isAfk: Boolean) {
        plugin.diamondScoreboardManager.update()
        if (isAfk) {
            player.sendMessage(pmm("<dark_gray>Du bist jetzt als AFK markiert</dark_gray>"))
        }
    }

    companion object {
        /** Real mods report once per second; faster reports are flood noise. */
        private const val MIN_CLIENT_REPORT_INTERVAL_TICKS = 10
    }
}
