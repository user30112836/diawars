package de.davidsw.diawars.managers

import de.davidsw.diawars.Diawars
import de.davidsw.diawars.util.MiniMessageHelper.mm
import net.kyori.adventure.text.Component
import net.kyori.adventure.title.Title
import org.bukkit.Bukkit
import org.bukkit.Sound
import org.bukkit.entity.Player
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Admin-started server-start countdown.
 *
 * While a countdown is scheduled (persisted in `CountdownStore`, so it
 * survives restarts), non-admin players are held in the lobby: the lobby is
 * effectively locked (see `LobbyManager.locked`), joining players are moved
 * into the lobby, events cannot be entered and anyone currently inside an
 * event world is pulled out of it first. The remaining time is shown
 * in the action bar, announced in chat at a few marks and as titles in the
 * last seconds. At zero the start sequence runs (reset time/weather in the
 * main worlds, unlock the lobby, announce the start).
 */
class CountdownManager(private val plugin: Diawars) {
    companion object {
        /** Longest accepted countdown duration: 30 days. */
        const val MAX_DURATION_SECONDS: Long = 30L * 24 * 3600

        /** Chat announcements at these remaining-seconds marks (last 5 s use titles). */
        private val ANNOUNCE_AT = listOf(300L, 60L, 30L, 10L)

        private val TARGET_FORMAT: DateTimeFormatter =
            DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm:ss").withZone(ZoneId.systemDefault())

        /**
         * Parses a duration argument: a plain number counts as seconds,
         * a trailing `s`/`m`/`h` switches the unit (e.g. `45s`, `10m`, `2h`).
         * Returns null for invalid input and for durations over 30 days.
         */
        fun parseDurationSeconds(input: String): Long? {
            val match = Regex("""^(\d+)([smh])?$""", RegexOption.IGNORE_CASE).matchEntire(input.trim()) ?: return null
            val amount = match.groupValues[1].toLongOrNull() ?: return null
            val multiplier = when (match.groupValues[2].lowercase()) {
                "m" -> 60L
                "h" -> 3600L
                else -> 1L
            }
            val seconds = amount * multiplier
            return seconds.takeIf { it in 1..MAX_DURATION_SECONDS }
        }

        /** Compact remaining-time text: `0:47`, `9:41`, `1:05:03` or `2d 3:04:05`. */
        fun formatRemaining(totalSeconds: Long): String {
            val remaining = totalSeconds.coerceAtLeast(0L)
            val days = remaining / 86_400
            val hours = (remaining % 86_400) / 3_600
            val minutes = (remaining % 3_600) / 60
            val seconds = remaining % 60
            val mm = minutes.toString().padStart(2, '0')
            val ss = seconds.toString().padStart(2, '0')
            return when {
                days > 0 -> "${days}d $hours:$mm:$ss"
                hours > 0 -> "$hours:$mm:$ss"
                else -> "$minutes:$ss"
            }
        }
    }

    private val store get() = plugin.store.countdownStore

    private var taskId: Int = -1
    private val announced = mutableSetOf<Long>()
    private var lastTitleSecond = -1L

    fun isRunning(): Boolean = store.targetEpochSeconds != null

    fun targetEpochSeconds(): Long? = store.targetEpochSeconds

    fun startedBy(): String? = store.startedBy

    fun startedAtEpochSeconds(): Long = store.startedAtEpochSeconds

    fun remainingSeconds(): Long {
        val target = store.targetEpochSeconds ?: return 0L
        return (target - nowSeconds()).coerceAtLeast(0L)
    }

    fun formatTargetTime(epochSeconds: Long): String =
        TARGET_FORMAT.format(Instant.ofEpochSecond(epochSeconds))

    /**
     * Reconciles a persisted countdown after (re)enable: resumes the tick task
     * when the target is still ahead, or runs the start sequence right away
     * when it passed while the server was offline.
     */
    fun restore() {
        val target = store.targetEpochSeconds ?: return
        if (target <= nowSeconds()) {
            plugin.logger.info("Server-start countdown expired while the server was offline; running the start sequence now.")
            finish()
        } else {
            primeAnnouncements(remainingSeconds())
            startTask()
            plugin.logger.info(
                "Resumed server-start countdown (${formatRemaining(remainingSeconds())} remaining, " +
                    "target ${formatTargetTime(target)}).",
            )
        }
    }

    /** Starts a countdown from a duration. Returns false when one is already running. */
    fun start(durationSeconds: Long, startedBy: String?): Boolean {
        val duration = durationSeconds.coerceIn(1L, MAX_DURATION_SECONDS)
        return startAt(nowSeconds() + duration, startedBy)
    }

    /**
     * Starts a countdown for an absolute target time (epoch seconds). This is
     * the same countdown as [start] — only the way the target is chosen differs
     * (duration vs. picked start time); display, lobby lock and the start
     * sequence at zero are identical. Returns false when one is already
     * running, the target is not in the future, or it is over 30 days away.
     */
    fun startAt(targetEpochSeconds: Long, startedBy: String?): Boolean {
        if (isRunning()) return false
        val now = nowSeconds()
        val duration = targetEpochSeconds - now
        if (duration !in 1..MAX_DURATION_SECONDS) return false
        store.set(targetEpochSeconds, startedBy, now)
        // Persist immediately: the countdown must survive a crash, not just a clean restart.
        store.saveImmediately()
        announced.clear()
        lastTitleSecond = -1L
        primeAnnouncements(duration)
        startTask()
        Bukkit.broadcast(
            mm(
                "<gold><bold>Serverstart-Countdown gestartet!</bold></gold> " +
                    "<gray>Der Server startet in</gray> <yellow>${formatRemaining(duration)}</yellow><gray>. " +
                    "Bis dahin bleiben alle Spieler in der Lobby.</gray>",
            ),
        )
        enforceLobbyLock()
        sendActionBars(duration)
        plugin.logger.info("Server-start countdown started by ${startedBy ?: "?"} (${duration}s).")
        return true
    }

    /** Cancels a running countdown without the start sequence. */
    fun cancel(): Boolean {
        if (!isRunning()) return false
        store.clear()
        store.saveImmediately()
        stopTask()
        announced.clear()
        lastTitleSecond = -1L
        Bukkit.broadcast(mm("<yellow>Der Serverstart-Countdown wurde abgebrochen. Die Lobby ist wieder geöffnet!</yellow>"))
        for (player in plugin.server.onlinePlayers) player.sendActionBar(Component.empty())
        plugin.logger.info("Server-start countdown cancelled.")
        return true
    }

    /**
     * Moves a freshly joined non-admin player into the lobby while a countdown
     * runs, first pulling them out of an event world when they (re)joined
     * inside one (the per-second enforcement in [enforceLobbyLock] is the
     * safety net for players who were somewhere else).
     */
    fun handlePlayerJoin(player: Player) {
        if (!isRunning()) return
        if (player.hasPermission("diawars.admin")) return
        exitEventWorld(player)
        val remaining = formatRemaining(remainingSeconds())
        if (plugin.lobbyManager.isInLobby(player.uniqueId) ||
            plugin.lobbyManager.isLobbyWorld(player.world.name)
        ) {
            player.sendMessage(
                mm("<gold>Serverstart in <yellow>$remaining</yellow></gold><gray> – du kannst die Lobby erst nach dem Start verlassen.</gray>"),
            )
        } else if (plugin.lobbyManager.sendToLobby(player)) {
            player.sendMessage(
                mm("<gold>Der Server startet in <yellow>$remaining</yellow></gold><gray>. Bis dahin bleibst du in der Lobby.</gray>"),
            )
        }
    }

    /**
     * While the countdown runs, every non-admin player outside the lobby is
     * brought into it — including players currently inside an event world,
     * who are first exited properly (event inventory saved, pre-event
     * main-world state restored). The lobby lock itself is the effective
     * `LobbyManager.locked` (manual lock OR countdown).
     */
    fun enforceLobbyLock() {
        if (!isRunning()) return
        for (player in plugin.server.onlinePlayers) {
            if (player.hasPermission("diawars.admin")) continue
            exitEventWorld(player)
            if (plugin.lobbyManager.isInLobby(player.uniqueId)) continue
            if (plugin.lobbyManager.isLobbyWorld(player.world.name)) continue
            // sendToLobby refuses players in a PvP fight; the next tick retries.
            plugin.lobbyManager.sendToLobby(player)
        }
    }

    /**
     * Pulls [player] out of an event world, if they are in one: a tracked
     * session (or simply being physically inside an event world after a
     * rejoin/desync) ends via `EventManager.leaveWorld`, the safe exit that
     * persists the event inventory and restores the pre-event state — never
     * by teleporting with `sendToLobby` directly, which would save the live
     * event-world state (and its items) as the lobby return state.
     */
    private fun exitEventWorld(player: Player) {
        if (plugin.eventManager.getSession(player.uniqueId) != null ||
            plugin.eventManager.isEventWorld(player.world.name)
        ) {
            plugin.eventManager.leaveWorld(player)
        }
    }

    private fun nowSeconds(): Long = System.currentTimeMillis() / 1000

    private fun startTask() {
        stopTask()
        taskId = plugin.server.scheduler.runTaskTimer(plugin, Runnable { tick() }, 20L, 20L).taskId
    }

    private fun stopTask() {
        if (taskId != -1) {
            plugin.server.scheduler.cancelTask(taskId)
            taskId = -1
        }
    }

    private fun primeAnnouncements(remaining: Long) {
        // Marks already passed (e.g. after a restart) must not fire late.
        announced.addAll(ANNOUNCE_AT.filter { it >= remaining })
    }

    private fun tick() {
        val target = store.targetEpochSeconds ?: run {
            stopTask()
            return
        }
        val remaining = target - nowSeconds()
        if (remaining <= 0) {
            finish()
            return
        }

        enforceLobbyLock()

        for (mark in ANNOUNCE_AT) {
            if (remaining <= mark && announced.add(mark)) {
                Bukkit.broadcast(mm("<gold>Serverstart in <yellow>${formatRemaining(remaining)}</yellow></gold>"))
            }
        }

        sendActionBars(remaining)

        if (remaining in 1..5 && remaining != lastTitleSecond) {
            lastTitleSecond = remaining
            val title = Title.title(
                mm("<gold><bold>$remaining</bold></gold>"),
                mm("<gray>Der Server startet gleich …</gray>"),
                Title.Times.times(Duration.ofMillis(100), Duration.ofMillis(800), Duration.ofMillis(200)),
            )
            for (player in plugin.server.onlinePlayers) player.showTitle(title)
        }
    }

    private fun sendActionBars(remaining: Long) {
        val bar = mm("<gold>Serverstart in <yellow>${formatRemaining(remaining)}</yellow></gold>")
        for (player in plugin.server.onlinePlayers) player.sendActionBar(bar)
    }

    /** Countdown reached zero (or expired offline): clear, reset worlds, unlock, announce. */
    private fun finish() {
        store.clear()
        store.saveImmediately()
        stopTask()
        announced.clear()
        lastTitleSecond = -1L
        runStartSequence()
        // Unlocking is implicit: LobbyManager.locked drops once no countdown is stored
        // (a manual admin lock, if any, stays in effect).
        Bukkit.broadcast(
            mm("<green><bold>Der Server ist gestartet!</bold></green> <gray>Die Lobby ist geöffnet – viel Spaß!</gray>"),
        )
        val title = Title.title(
            mm("<green><bold>Serverstart!</bold></green>"),
            mm("<gray>Die Lobby ist geöffnet. Viel Spaß!</gray>"),
            Title.Times.times(Duration.ofMillis(200), Duration.ofMillis(2000), Duration.ofMillis(500)),
        )
        for (player in plugin.server.onlinePlayers) {
            player.showTitle(title)
            player.sendActionBar(Component.empty())
            player.playSound(player.location, Sound.ENTITY_PLAYER_LEVELUP, 0.7f, 1.0f)
        }
        plugin.logger.info("Server-start countdown finished; start sequence applied.")
    }

    /** Resets time and weather in the main worlds (never the lobby or event worlds). */
    private fun runStartSequence() {
        val resetTime = plugin.config.getBoolean("countdown.reset-time", true)
        val resetWeather = plugin.config.getBoolean("countdown.reset-weather", true)
        if (!resetTime && !resetWeather) return
        for (world in plugin.server.worlds) {
            if (plugin.lobbyManager.isLobbyWorld(world.name)) continue
            if (plugin.eventManager.isEventWorld(world.name)) continue
            if (resetTime) world.time = 0L
            if (resetWeather) {
                if (world.hasStorm()) world.setStorm(false)
                if (world.isThundering) world.setThundering(false)
            }
            plugin.logger.info(
                "Start sequence applied to world '${world.name}'" +
                    " (time reset: $resetTime, weather reset: $resetWeather).",
            )
        }
    }
}
