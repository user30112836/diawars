package de.davidsw.diawars.managers

import de.davidsw.diawars.Diawars
import de.davidsw.diawars.stores.EventPvPMode
import de.davidsw.diawars.util.MiniMessageHelper.mm
import org.bukkit.Bukkit
import org.bukkit.Bukkit.getCurrentTick
import org.bukkit.entity.Player
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.collections.component1
import kotlin.collections.component2
import kotlin.math.floor

class PvPManager(private val plugin: Diawars) {
    private val store = plugin.store.pvpStatusStore
    private val fightTime = 2 * 60 * 20
    private val actionbarTasks = ConcurrentHashMap<UUID, Int>()
    private val toggleTasks = ConcurrentHashMap<UUID, Int>()
    private val lastFight = ConcurrentHashMap<UUID, Int>()
    /**
     * Players currently inside an event world. The stored status is never
     * rewritten for the event override: effective status comes from the
     * event config, and leaving simply drops the entry (any toggle that was
     * pending at entry was discarded then, so nothing resumes afterwards).
     */
    private val eventSnapshots = ConcurrentHashMap<UUID, Boolean>()

    /** Marks [playerId] as inside event [eventId]; any pending toggle is discarded. */
    fun enterEvent(playerId: UUID, eventId: String) {
        if (eventSnapshots.containsKey(playerId)) return
        if (store.hasPendingToggle(playerId)) {
            cancelToggle(playerId)
        }
        eventSnapshots[playerId] = true
    }

    /** Drops the event override; the main-world status resumes exactly as stored. */
    fun leaveEvent(playerId: UUID) {
        eventSnapshots.remove(playerId)
    }

    fun inEvent(playerId: UUID): Boolean = eventSnapshots.containsKey(playerId)

    /**
     * True when the organizer mode of the player's event overrules their
     * personal PvP status (FORCED_ON/FORCED_OFF); false under DEFAULT and
     * outside events, where personal toggling works as usual.
     */
    fun eventForcesPvP(playerId: UUID): Boolean {
        if (!eventSnapshots.containsKey(playerId)) return false
        val eventId = plugin.eventManager.getSession(playerId)?.eventId ?: return false
        return plugin.store.eventConfigStore.getConfig(eventId).pvpMode != EventPvPMode.DEFAULT
    }

    /**
     * PvP status as enforced right now: the organizer mode of the player's
     * event session wins (FORCED_ON/FORCED_OFF); DEFAULT and outside events
     * use the stored personal status.
     */
    fun isEffectivePvPEnabled(playerId: UUID): Boolean {
        if (eventSnapshots.containsKey(playerId)) {
            val eventId = plugin.eventManager.getSession(playerId)?.eventId
            if (eventId != null) {
                return when (plugin.store.eventConfigStore.getConfig(eventId).pvpMode) {
                    EventPvPMode.FORCED_ON -> true
                    EventPvPMode.FORCED_OFF -> false
                    EventPvPMode.DEFAULT -> store.isPvPEnabled(playerId)
                }
            }
        }
        // War mode forces PvP for everyone (no admin exemption); the stored
        // personal status is never rewritten and applies again afterwards.
        if (plugin.warManager.isRunning()) return true
        return store.isPvPEnabled(playerId)
    }

    /** True while the war overrules the player's personal PvP toggle. */
    fun warForcesPvP(playerId: UUID): Boolean =
        !eventSnapshots.containsKey(playerId) && plugin.warManager.isRunning()

    /** True when neither an event organizer mode nor the war allows toggling. */
    fun pvpToggleBlocked(playerId: UUID): Boolean = eventForcesPvP(playerId) || warForcesPvP(playerId)

    /** Discards every pending personal toggle (called when the war starts). */
    fun beginWar() {
        for ((playerId, status) in store.getAll().entries.toList()) {
            if (status.toggleActive) cancelToggle(playerId)
        }
    }

    /** Clears every fight tag (called when a war ends, so nobody stays combat-tagged afterwards). */
    fun resetFightTimers() {
        lastFight.clear()
    }

    fun isInFight(playerId: UUID): Boolean {
        val lastFightTime = lastFight[playerId] ?: return false
        if (getCurrentTick() - lastFightTime < fightTime) return true
        // Opportunistic eviction: expired entries would otherwise live forever.
        lastFight.remove(playerId)
        return false
    }

    fun fightTimeRemaining(playerId: UUID): Int {
        val lastFightTime = lastFight[playerId] ?: return 0
        val ticksLeft = (fightTime - getCurrentTick() + lastFightTime).coerceAtLeast(0)
        // Convert ticks to seconds (round up so the display ticks in 1s steps, e.g. 2:00, 1:59, ...).
        return (ticksLeft + 19) / 20
    }

    /** Remaining fight time formatted as M:SS (e.g. 2:00, 1:05, 42), for block messages. */
    fun fightTimeRemainingText(playerId: UUID): String {
        val total = fightTimeRemaining(playerId)
        val minutes = total / 60
        val seconds = total % 60
        return if (minutes != 0) "$minutes:${if (seconds < 10) "0$seconds" else "$seconds"}" else "$seconds"
    }

    fun storeFight(player: Player) {
        lastFight[player.uniqueId] = getCurrentTick()
        if (store.hasPendingToggle(player.uniqueId)) {
            cancelToggle(player.uniqueId)
            val message = mm("""
                <red>Dein PvP Status wird nicht mehr geändert, da du dich in einem Kampf befindest!</red>
            """.trimIndent())
            player.sendMessage(message)
        }
    }

    fun togglePvP(playerId: UUID): ToggleResult {
        if (store.hasPendingToggle(playerId)) {
            return ToggleResult.ALREADY_PENDING
        }
        if (isInFight(playerId)) {
            return ToggleResult.IN_FIGHT
        }

        val currentStatus = store.isPvPEnabled(playerId)
        val targetStatus = !currentStatus

        val taskId = Bukkit.getScheduler().runTaskLater(plugin, Runnable {
            store.applyPvPStatus(playerId, targetStatus)
        }, plugin.config.getInt("pvp-toggle.delay-seconds", 300) * 20L).taskId
        toggleTasks[playerId] = taskId

        store.applyToggle(playerId, targetStatus)

        return if (targetStatus) {
            ToggleResult.ENABLING
        } else {
            ToggleResult.DISABLING
        }
    }

    fun continueToggle(playerId: UUID, targetStatus: Boolean, delaySeconds: Int) {
        val taskId = Bukkit.getScheduler().runTaskLater(plugin, Runnable {
            store.applyPvPStatus(playerId, targetStatus)
        }, delaySeconds * 20L).taskId
        toggleTasks[playerId] = taskId
    }

    fun cancelToggle(playerId: UUID): Boolean {
        store.removeToggle(playerId)
        val taskId = toggleTasks.remove(playerId) ?: return false
        Bukkit.getScheduler().cancelTask(taskId)
        return true
    }

    fun cleanupPlayer(playerId: UUID) {
        cancelToggle(playerId)
        leaveEvent(playerId)
        lastFight.remove(playerId)
        stopActionbar(Bukkit.getPlayer(playerId) ?: return)
    }

    fun startActionbar(player: Player) {
        val actionBarTaskId = Bukkit.getScheduler().runTaskTimer(plugin, Runnable {
            // While a server-start countdown runs, its action bar (sent every
            // second by the countdown manager) stays permanently visible
            // instead of alternating with the PvP status here.
            if (plugin.countdownManager.isRunning() || plugin.warManager.isRunning() || plugin.warManager.isPreparing()) return@Runnable
            if (store.hasPendingToggle(player.uniqueId)) {
                val minutes = floor(store.getRemainingTime(player.uniqueId).toDouble() / 60).toInt()
                val seconds = (store.getRemainingTime(player.uniqueId).toDouble() % 60).toInt()
                val timeText = if (minutes != 0) "${minutes}:${if (seconds < 10) "0${seconds}" else seconds.toString()}" else seconds.toString()
                if (store.getToggleDestination(player.uniqueId) ?: false) {
                    player.sendActionBar(mm("<yellow>PvP-Aktivierung in ${timeText}</yellow>"))
                } else {
                    player.sendActionBar(mm("<yellow>PvP-Deaktivierung in ${timeText}</yellow>"))
                }
            } else {
                if (isEffectivePvPEnabled(player.uniqueId)) {
                    if (isInFight(player.uniqueId)) {
                        val timeLeft = fightTimeRemaining(player.uniqueId)
                        val minutes = floor(timeLeft.toDouble() / 60).toInt()
                        val seconds = (timeLeft % 60)
                        val timeText = if (minutes != 0) "${minutes}:${if (seconds < 10) "0${seconds}" else seconds.toString()}" else seconds.toString()
                        player.sendActionBar(mm("<yellow>Du bist in einem Kampf für ${timeText}</yellow> <gray>|</gray> <red><bold>Nicht ausloggen!</bold></red>"))
                    } else {
                        player.sendActionBar(mm("<green>PvP aktiviert</green>"))
                    }
                } else {
                    player.sendActionBar(mm("<red>PvP deaktiviert</red>"))
                }
            }
        }, 0, 20).taskId
        actionbarTasks[player.uniqueId] = actionBarTaskId
    }

    fun stopActionbar(player: Player): Boolean {
        val task = actionbarTasks.remove(player.uniqueId) ?: return false
        Bukkit.getScheduler().cancelTask(task)
        return true
    }

    fun reactivateTasks() {
        for ((playerId, status) in store.getAll().entries) {
            if (status.toggleActive) {
                val secondsLeft = status.oldTimeRemaining
                    .coerceAtMost(plugin.config.getInt("pvp-toggle.delay-seconds", 300))
                if (secondsLeft <= 0) {
                    store.applyPvPStatus(playerId, status.toggleDestination)
                } else {
                    store.setRemainingTimeSeconds(playerId, secondsLeft)
                    continueToggle(playerId, status.toggleDestination, secondsLeft)
                }
            }
        }
    }

    enum class ToggleResult {
        ALREADY_PENDING, ENABLING, DISABLING, IN_FIGHT
    }
}