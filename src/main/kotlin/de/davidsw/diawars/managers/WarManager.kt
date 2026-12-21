package de.davidsw.diawars.managers

import com.google.gson.reflect.TypeToken
import de.davidsw.diawars.Diawars
import de.davidsw.diawars.stores.VaultClaimSnapshot
import de.davidsw.diawars.stores.WarPhase
import de.davidsw.diawars.stores.WarReturnLocation
import de.davidsw.diawars.stores.WarRun
import de.davidsw.diawars.util.DiamondGlow
import de.davidsw.diawars.util.JsonColumn
import de.davidsw.diawars.util.MiniMessageHelper.escape
import de.davidsw.diawars.util.MiniMessageHelper.mm
import de.tr7zw.nbtapi.NBT
import net.kyori.adventure.bossbar.BossBar
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import org.bukkit.Bukkit
import org.bukkit.Color
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.Sound
import org.bukkit.World
import org.bukkit.Chunk
import org.bukkit.WorldCreator
import org.bukkit.entity.Display
import org.bukkit.entity.Item
import org.bukkit.entity.Player
import org.bukkit.entity.TextDisplay
import org.bukkit.inventory.ItemStack
import org.bukkit.persistence.PersistentDataType
import org.bukkit.event.player.PlayerTeleportEvent
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import java.io.File
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.Executors

data class WarWorldSpec(
    val name: String,
    val environment: String,
    val seed: Long,
    val folder: String,
    val archiveName: String,
    /** Staging world the war actually runs in (null in pre-staging saved runs). */
    val warName: String? = null,
)

/**
 * Scheduled war mode ("Kriegszeit" by default).
 *
 * Configuration: independent weekly windows in `war.windows` (plus manual
 * `/admin war start`). Preparation locks the lobby, pulls everyone out of
 * event worlds and backs up all vanilla dimension worlds; the war then runs
 * with forced PvP, inactive team halves and a top-of-screen BossBar showing
 * each team's diamond delta. At the end the final world is archived for
 * admin inspection in spectator mode, the pre-war backup is restored
 * (including vault counts and claims), and the winning team’s earned
 * diamonds are dropped as non-despawning, team-restricted reward items in
 * the lobby. A tie pays nothing.
 */
class WarManager(private val plugin: Diawars) {
    companion object {
        const val ARCHIVE_PREFIX = "wararchive_"
        private val ANNOUNCE_AT = listOf(300L, 60L, 30L, 10L)
        private val SPEC_LIST = object : TypeToken<List<WarWorldSpec>>() {}
        private val COUNTS_MAP = object : TypeToken<Map<String, Int>>() {}
        private val CLAIMS_MAP = object : TypeToken<Map<String, VaultClaimSnapshot>>() {}
    }

    private data class WarWindow(val days: Set<DayOfWeek>, val start: LocalTime, val end: LocalTime)
    private data class RewardLabel(val item: Item, val display: TextDisplay, val team: Team)

    private val store get() = plugin.store.warStore
    private val rewardTeamKey = NamespacedKey(plugin, "war_reward_team")
    private val rewardRunKey = NamespacedKey(plugin, "war_reward_run")

    private var windows: List<WarWindow> = emptyList()
    private var taskId: Int = -1
    private var tickCounter = 0

    private val copyExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "diawars-war-copy").apply { isDaemon = true }
    }

    private var backupInProgress = false
    private var finishInProgress = false
    private var cancelRequested = false
    private val announced = mutableSetOf<Long>()

    private val bossBars = mutableMapOf<UUID, BossBar>()
    private val fightBarShown = mutableSetOf<UUID>()
    private val rewardLabels = mutableMapOf<UUID, RewardLabel>()
    private val inspecting = mutableMapOf<UUID, String>()
    private val pickupHints = mutableMapOf<UUID, Long>()
    private val autoSaveStates = mutableMapOf<String, Boolean>()
    /** Staging chunk keys already seen this war (first-load diamond purge). */
    private val seenWarChunks = mutableSetOf<String>()

    /** Pre-war real-world locations to send players back to after the war. */
    private val returnLocations = mutableMapOf<UUID, Location>()

    init {
        reloadSchedule()
    }

    // ------------------------------------------------------------------
    // configuration / schedule
    // ------------------------------------------------------------------

    fun displayName(): String = escape(plugin.config.getString("war.display-name", "Kriegszeit") ?: "Kriegszeit")

    /** Unescaped display name for plain-text consumers (client menu header). */
    fun rawDisplayName(): String = plugin.config.getString("war.display-name", "Kriegszeit") ?: "Kriegszeit"

    fun isEnabled(): Boolean = plugin.config.getBoolean("war.enabled", true)

    fun reloadSchedule() {
        windows = parseWindows()
        plugin.logger.info("War schedule loaded: ${windows.size} window(s).")
    }

    private fun parseWindows(): List<WarWindow> {
        if (!isEnabled()) return emptyList()
        val result = mutableListOf<WarWindow>()
        for (raw in plugin.config.getMapList("war.windows")) {
            fun asTime(value: Any?): LocalTime? {
                val text = value?.toString()?.trim() ?: return null
                val parts = text.split(":")
                if (parts.size !in 2..3) return null
                val hour = parts[0].toIntOrNull() ?: return null
                val minute = parts[1].toIntOrNull() ?: return null
                val second = parts.getOrNull(2)?.toIntOrNull() ?: 0
                if (hour !in 0..23 || minute !in 0..59 || second !in 0..59) return null
                return LocalTime.of(hour, minute, second)
            }
            val start = asTime(raw["start"] ?: raw["start-time"])
            val end = asTime(raw["end"] ?: raw["end-time"])
            val daysRaw = raw["days"] as? List<*> ?: emptyList<Any>()
            val days = daysRaw.mapNotNull { dayOfWeekOf(it.toString()) }.toSet()
            if (start == null || end == null || days.isEmpty()) {
                plugin.logger.warning("Ignoring invalid war window $raw (days/start/end missing or unparsable).")
                continue
            }
            if (!end.isAfter(start)) {
                plugin.logger.warning("Ignoring war window $raw: end must be after start (no overnight windows).")
                continue
            }
            result += WarWindow(days, start, end)
        }
        return result
    }

    private fun dayOfWeekOf(token: String): DayOfWeek? {
        val t = token.trim().uppercase()
        return when (t) {
            "MONDAY", "MON", "MONTAG", "MO" -> DayOfWeek.MONDAY
            "TUESDAY", "TUE", "TUES", "DIENSTAG", "DI" -> DayOfWeek.TUESDAY
            "WEDNESDAY", "WED", "MITTWOCH", "MI" -> DayOfWeek.WEDNESDAY
            "THURSDAY", "THU", "THUR", "DONNERSTAG", "DO" -> DayOfWeek.THURSDAY
            "FRIDAY", "FRI", "FREITAG", "FR" -> DayOfWeek.FRIDAY
            "SATURDAY", "SAT", "SAMSTAG", "SONNABEND", "SA" -> DayOfWeek.SATURDAY
            "SUNDAY", "SUN", "SONNTAG", "SO" -> DayOfWeek.SUNDAY
            else -> null
        }
    }

    /** (warning start, preparation start, window start, window end) as epoch seconds. */
    private fun occurrenceEpochs(window: WarWindow, date: LocalDate): LongArray {
        val zone = ZoneId.systemDefault()
        val prepSeconds = plugin.config.getInt("war.preparation-seconds", 300).coerceAtLeast(0).toLong()
        val warningSeconds = plugin.config.getInt("war.warning-seconds", 900).coerceAtLeast(0).toLong()
        val startEpoch = date.atTime(window.start).atZone(zone).toEpochSecond()
        val endEpoch = date.atTime(window.end).atZone(zone).toEpochSecond()
        return longArrayOf(startEpoch - prepSeconds - warningSeconds, startEpoch - prepSeconds, startEpoch, endEpoch)
    }

    /** Epoch second of the next window start (0 when none is scheduled). */
    fun nextStartEpoch(): Long {
        val now = nowSeconds()
        val today = LocalDate.now(ZoneId.systemDefault())
        var next = 0L
        for (window in windows) {
            for (offset in 0..8) {
                val date = today.plusDays(offset.toLong())
                if (date.dayOfWeek !in window.days) continue
                val start = occurrenceEpochs(window, date)[2]
                if (start > now && (next == 0L || start < next)) next = start
            }
        }
        return next
    }

    fun windowsDescription(): String =
        if (windows.isEmpty()) "keine"
        else windows.joinToString(", ") { w ->
            "${w.days.joinToString("/") { it.name.take(2) }} ${w.start}-${w.end}"
        }

    // ------------------------------------------------------------------
    // state accessors used by the other managers
    // ------------------------------------------------------------------

    fun activeRun(): WarRun? = store.activeRun()

    fun isActivePhase(): Boolean = store.activeRun() != null

    fun isRunning(): Boolean = store.activeRun()?.phase == WarPhase.RUNNING

    /** True during preparation phase 2 (PREPARING/BACKING_UP). */
    fun isPreparing(): Boolean =
        store.activeRun()?.phase in listOf(WarPhase.PREPARING, WarPhase.BACKING_UP)

    /** Events are only blocked from preparation phase 2 on (not during the warning phase). */
    fun blocksEvents(): Boolean =
        store.activeRun()?.phase in listOf(WarPhase.PREPARING, WarPhase.BACKING_UP, WarPhase.RUNNING, WarPhase.FINISHING)

    /** Lobby hold during preparation/backup/finishing (not during the war itself). */
    val holdsLobby: Boolean
        get() = store.activeRun()?.phase in listOf(WarPhase.PREPARING, WarPhase.BACKING_UP, WarPhase.FINISHING)

    fun isArchiveWorld(worldName: String): Boolean = worldName.startsWith(ARCHIVE_PREFIX)

    fun isInspecting(playerId: UUID): Boolean = playerId in inspecting

    fun remainingSeconds(): Long {
        val run = store.activeRun() ?: return 0L
        val end = if (run.phase == WarPhase.RUNNING || run.phase == WarPhase.FINISHING) run.actualEnd else run.actualStart
        return (end - nowSeconds()).coerceAtLeast(0L)
    }

    /** Short parenthetical used in the event-entry refusal message. */
    fun blockPhaseText(): String = when (activeRun()?.phase) {
        WarPhase.RUNNING -> "(noch ${CountdownManager.formatRemaining(remainingSeconds())})"
        WarPhase.WARNING -> "(Vorwarnphase)"
        WarPhase.PREPARING, WarPhase.BACKING_UP -> "(Vorbereitung läuft)"
        WarPhase.FINISHING -> "(Welt wird zurückgesetzt)"
        else -> ""
    }

    // ------------------------------------------------------------------
    // lifecycle
    // ------------------------------------------------------------------

    fun start() {
        stopTask()
        taskId = plugin.server.scheduler.runTaskTimer(plugin, Runnable { tick() }, 20L, 20L).taskId
    }

    fun shutdown() {
        copyExecutor.shutdownNow()
        stopTask()
    }

    private fun stopTask() {
        if (taskId != -1) {
            plugin.server.scheduler.cancelTask(taskId)
            taskId = -1
        }
    }

    /**
     * Reconciles a persisted run after (re)enable: preparation restarts its
     * evacuation/backup, a running war resumes (or finishes when its end
     * passed offline), a finishing war continues at the persisted substep.
     */
    fun restore() {
        start()
        if (store.activeRun() != null) ensureLobbyPermanentlyLoaded()
        plugin.server.scheduler.runTaskLater(plugin, Runnable { scanRewardItems() }, 20L)
        val run = store.activeRun() ?: return
        when (run.phase) {
            WarPhase.BACKING_UP -> {
                run.phase = WarPhase.PREPARING
                store.persist(run)
                plugin.logger.info("War run ${run.id} was backing up at shutdown; preparation restarted.")
            }
            WarPhase.RUNNING -> {
                loadStagingWorlds(decodeSpecs(run))
                if (run.actualEnd <= nowSeconds()) {
                    plugin.logger.info("War run ${run.id} ended while the server was offline; finishing now.")
                    beginFinish(run, withReward = true)
                } else {
                    primeAnnouncements(remainingSeconds())
                    plugin.logger.info("Resumed war run ${run.id} (${remainingSeconds()}s remaining).")
                }
            }
            WarPhase.FINISHING -> {
                if (!run.archiveComplete) loadStagingWorlds(decodeSpecs(run))
                plugin.logger.info("Resuming war finish for run ${run.id} at shutdown-safe substep.")
            }
            WarPhase.WARNING -> plugin.logger.info("Resuming war warning phase for run ${run.id}.")
            WarPhase.PREPARING -> plugin.logger.info("Resuming war preparation for run ${run.id}.")
        }
    }

    private fun nowSeconds(): Long = System.currentTimeMillis() / 1000

    private fun primeAnnouncements(remaining: Long) {
        announced.addAll(ANNOUNCE_AT.filter { it >= remaining })
    }

    // ------------------------------------------------------------------
    // tick
    // ------------------------------------------------------------------

    private fun tick() {
        tickCounter++
        tickRewardLabels()
        val run = store.activeRun()
        if (run == null) {
            maybeStartScheduled()
            return
        }
        when (run.phase) {
            WarPhase.WARNING -> tickWarning(run)
            WarPhase.PREPARING -> {
                tickPrepCountdown(run)
                enforceEvacuation(run, saveState = true)
                if (!run.backupComplete && !backupInProgress && selectedWorldsEmpty(run)) {
                    startBackup(run)
                }
                if (run.backupComplete && (nowSeconds() >= run.actualStart || run.skipRequested)) {
                    if (run.skipRequested && nowSeconds() < run.actualStart) {
                        run.actualStart = nowSeconds()
                        store.persist(run)
                    }
                    beginRunning(run)
                }
            }
            WarPhase.BACKING_UP -> {
                tickPrepCountdown(run)
                enforceEvacuation(run, saveState = true)
            }
            WarPhase.RUNNING -> tickRunning(run)
            WarPhase.FINISHING -> {
                enforceEvacuation(run, saveState = false, warWorlds = true)
                if (!finishInProgress) {
                    if (run.archiveComplete && run.restoreComplete) {
                        finalizeFinish(run)
                    } else if (selectedWorldsEmpty(run, warWorlds = true)) {
                        startFinish(run)
                    }
                }
            }
        }
    }

    private fun maybeStartScheduled() {
        if (!isEnabled() || windows.isEmpty()) return
        // A running server-start countdown takes precedence; the war starts
        // (shortened) once it ends, or is skipped when its window has passed.
        if (plugin.countdownManager.isRunning()) return
        val now = nowSeconds()
        val today = LocalDate.now(ZoneId.systemDefault())
        for (window in windows) {
            for (offset in -1..1) {
                val date = today.plusDays(offset.toLong())
                if (date.dayOfWeek !in window.days) continue
                val epochs = occurrenceEpochs(window, date)
                val warningStart = epochs[0]
                val windowStart = epochs[2]
                val windowEnd = epochs[3]
                if (now in warningStart until windowEnd && !store.hasScheduledStart(windowStart)) {
                    beginRun(
                        scheduledStart = windowStart,
                        scheduledEnd = windowEnd,
                        plannedStart = windowStart,
                        warningStartEpoch = warningStart,
                        prepStartEpoch = epochs[1],
                        manual = false,
                        startedBy = null,
                    )?.let { error ->
                        plugin.logger.warning("Could not start scheduled war: $error")
                        // Persist a FAILED marker row so the same window is not retried every second.
                        val failed = WarRun(
                            id = uniqueRunId(windowStart),
                            phase = WarPhase.FAILED,
                            scheduledStart = windowStart,
                            scheduledEnd = windowEnd,
                        )
                        store.addRun(failed)
                    }
                    return
                }
            }
        }
    }

    /**
     * Phase-2 countdown like the server-start countdown: action bar with the
     * remaining time every second and chat marks on the way. No titles are
     * used anywhere for war information (chat/boss bar/action bar only).
     */
    private fun tickPrepCountdown(run: WarRun) {
        val remaining = (run.actualStart - nowSeconds()).coerceAtLeast(0L)
        if (remaining > 0) {
            for (mark in ANNOUNCE_AT) {
                if (remaining <= mark && announced.add(mark)) {
                    Bukkit.broadcast(mm("<yellow>Vorbereitung: Die ${displayName()} startet in <bold>${CountdownManager.formatRemaining(remaining)}</bold>!</yellow>"))
                }
            }
        }
        val prepBar = if (remaining > 0) {
            mm("<gold>Vorbereitung: <yellow>Start in ${CountdownManager.formatRemaining(remaining)}</yellow></gold>")
        } else {
            mm("<gold>Vorbereitung: <yellow>Die Welt wird noch gesichert …</yellow></gold>")
        }
        for (player in plugin.server.onlinePlayers) {
            // Players in a fight see their fight timer instead of the countdown
            // (the PvP action bar itself stays suppressed during preparation).
            val bar = if (plugin.pvpManager.isInFight(player.uniqueId)) {
                mm("<yellow>Du bist in einem Kampf für ${plugin.pvpManager.fightTimeRemainingText(player.uniqueId)}</yellow> <gray>|</gray> <red><bold>Nicht ausloggen!</bold></red>")
            } else {
                prepBar
            }
            player.sendActionBar(bar)
        }
    }

    private fun tickRunning(run: WarRun) {
        val remaining = (run.actualEnd - nowSeconds()).coerceAtLeast(0L)
        if (remaining <= 0) {
            beginFinish(run, withReward = true)
            return
        }
        for (mark in ANNOUNCE_AT) {
            if (remaining <= mark && announced.add(mark)) {
                Bukkit.broadcast(mm("<yellow>${displayName()} endet in <bold>${CountdownManager.formatRemaining(remaining)}</bold>!</yellow>"))
            }
        }
        updateBossBars(run)
        // The PvP action-bar task stays suppressed during the war, so the war
        // tick itself shows the fight timer to combat-tagged players.
        for (player in plugin.server.onlinePlayers) {
            if (plugin.pvpManager.isInFight(player.uniqueId)) {
                player.sendActionBar(mm("<yellow>Du bist in einem Kampf für ${plugin.pvpManager.fightTimeRemainingText(player.uniqueId)}</yellow> <gray>|</gray> <red><bold>Nicht ausloggen!</bold></red>"))
                fightBarShown.add(player.uniqueId)
            } else if (fightBarShown.remove(player.uniqueId)) {
                player.sendActionBar(Component.empty())
            }
        }
    }

    // ------------------------------------------------------------------
    // starting a run
    // ------------------------------------------------------------------

    /**
     * Starts preparation for a run. Returns a MiniMessage error, or null on success.
     */
    fun startManual(durationSeconds: Long, startedBy: String?): String? {
        if (plugin.countdownManager.isRunning()) {
            return "<red>Während eines Serverstart-Countdowns kann keine Kriegszeit gestartet werden.</red>"
        }
        val now = nowSeconds()
        val prep = plugin.config.getInt("war.preparation-seconds", 300).coerceAtLeast(0).toLong()
        val warning = plugin.config.getInt("war.warning-seconds", 900).coerceAtLeast(0).toLong()
        return beginRun(
            scheduledStart = 0L,
            scheduledEnd = now + warning + prep + durationSeconds,
            plannedStart = now + warning + prep,
            warningStartEpoch = now,
            prepStartEpoch = now + warning,
            manual = true,
            startedBy = startedBy,
        )
    }

    private fun beginRun(
        scheduledStart: Long,
        scheduledEnd: Long,
        plannedStart: Long,
        warningStartEpoch: Long,
        prepStartEpoch: Long,
        manual: Boolean,
        startedBy: String?,
    ): String? {
        if (store.activeRun() != null) return "<red>Es läuft bereits eine Kriegszeit (oder ihre Vorbereitung)!</red>"
        if (!isEnabled() && !manual) return "<red>Die Kriegszeit ist deaktiviert (war.enabled).</red>"
        val runId = uniqueRunId(if (scheduledStart > 0) scheduledStart else nowSeconds())
        val specs = captureSpecs(runId)
        if (specs.isEmpty()) return "<red>Keine Hauptwelten für die Sicherung gefunden!</red>"
        val run = WarRun(
            id = runId,
            phase = WarPhase.WARNING,
            warningStart = warningStartEpoch,
            prepStart = prepStartEpoch,
            scheduledStart = scheduledStart,
            scheduledEnd = scheduledEnd,
            actualStart = plannedStart,
            actualEnd = scheduledEnd,
            startedBy = startedBy,
            manual = manual,
            worldsJson = JsonColumn.gson.toJson(specs),
        )
        store.addRun(run)
        cancelRequested = false
        announced.clear()
        enterWarning(run, announce = true)
        plugin.logger.info("War warning phase started (run ${run.id}, manual=$manual, worlds=${specs.map { it.name }}).")
        return null
    }

    /**
     * Phase 1 (warning): players are told the preparation is about to start.
     * From here on, item dropping in the lobby is blocked and the lobby spawn
     * area is kept permanently loaded (plugin chunk tickets). Gameplay itself
     * (events, PvP, zones) is still normal until phase 2.
     */
    private fun enterWarning(run: WarRun, announce: Boolean) {
        ensureLobbyPermanentlyLoaded()
        if (!announce) return
        val toPrep = (run.prepStart - nowSeconds()).coerceAtLeast(0L)
        Bukkit.broadcast(
            mm("<gold><bold>${displayName()} steht bevor!</bold></gold> <gray>In <yellow>${CountdownManager.formatRemaining(toPrep)}</yellow> beginnt die Vorbereitung.</gray>"),
        )
    }

    private fun tickWarning(run: WarRun) {
        val remainingToPrep = (run.prepStart - nowSeconds()).coerceAtLeast(0L)
        if (remainingToPrep <= 0) {
            enterPrep(run)
            return
        }
        for (mark in listOf(300L, 60L)) {
            if (remainingToPrep <= mark && announced.add(mark)) {
                Bukkit.broadcast(mm("<yellow>Die Vorbereitung der ${displayName()} beginnt in <bold>${CountdownManager.formatRemaining(remainingToPrep)}</bold>!</yellow>"))
            }
        }
    }

    /** Phase 2: the actual preparation (event block, evacuation, staging copy). */
    private fun enterPrep(run: WarRun) {
        run.phase = WarPhase.PREPARING
        store.persist(run)
        announced.clear()
        primeAnnouncements((run.actualStart - nowSeconds()).coerceAtLeast(0L))
        ensureLobbyPermanentlyLoaded()
        Bukkit.broadcast(
            mm("<gold><bold>${displayName()}!</bold></gold> <gray>Die Vorbereitung läuft: Start in <yellow>${CountdownManager.formatRemaining((run.actualStart - nowSeconds()).coerceAtLeast(0L))}</yellow>.</gray>"),
        )
        plugin.logger.info("War preparation phase started (run ${run.id}).")
    }

    /**
     * Keeps the lobby spawn area loaded for good (plugin chunk tickets around
     * the lobby spawn, radius 4 chunks). Called when the warning phase starts
     * at the latest; tickets are never removed again.
     */
    fun ensureLobbyPermanentlyLoaded() {
        val spawn = plugin.lobbyManager.getSpawnLocation() ?: return
        val world = spawn.world ?: return
        val centerX = spawn.blockX shr 4
        val centerZ = spawn.blockZ shr 4
        for (dx in -4..4) {
            for (dz in -4..4) {
                runCatching { world.addPluginChunkTicket(centerX + dx, centerZ + dz, plugin) }
            }
        }
    }

    private fun uniqueRunId(base: Long): String {
        var candidate = base.toString()
        var suffix = 0
        while (store.getRun(candidate) != null) {
            suffix++
            candidate = "$base-$suffix"
        }
        return candidate
    }

    private fun captureSpecs(runId: String): List<WarWorldSpec> {
        val configured = plugin.config.getStringList("war.worlds")
        val candidates = plugin.server.worlds.filter { world ->
            world.name != plugin.lobbyManager.worldName &&
                !plugin.eventManager.isEventWorld(world.name) &&
                !isArchiveWorld(world.name) &&
                world.environment in listOf(World.Environment.NORMAL, World.Environment.NETHER, World.Environment.THE_END) &&
                (configured.isEmpty() || world.name in configured)
        }
        return candidates.mapIndexed { index, world ->
            val isFirstNormal = world.environment == World.Environment.NORMAL &&
                index == candidates.indexOfFirst { it.environment == World.Environment.NORMAL }
            val suffix = when {
                isFirstNormal -> ""
                world.environment == World.Environment.NETHER -> "_nether"
                world.environment == World.Environment.THE_END -> "_the_end"
                else -> "_$index"
            }
            WarWorldSpec(
                name = world.name,
                environment = world.environment.name,
                seed = world.seed,
                folder = world.worldFolder.absolutePath,
                archiveName = ARCHIVE_PREFIX + runId + suffix,
                warName = "war_" + runId + suffix,
            )
        }
    }

    fun warNameOf(spec: WarWorldSpec): String =
        spec.warName?.takeIf { it.isNotBlank() } ?: ("war_" + spec.archiveName.removePrefix(ARCHIVE_PREFIX))

    private fun warFolder(spec: WarWorldSpec): File {
        val parent = File(spec.folder).parentFile ?: plugin.server.worldContainer
        return File(parent, warNameOf(spec))
    }

    fun isWarWorld(worldName: String): Boolean {
        val run = store.activeRun() ?: return false
        return decodeSpecs(run).any { warNameOf(it) == worldName }
    }

    private fun specForOriginal(run: WarRun, worldName: String): WarWorldSpec? =
        decodeSpecs(run).firstOrNull { it.name == worldName }

    private fun decodeSpecs(run: WarRun): List<WarWorldSpec> =
        try {
            JsonColumn.gson.fromJson(run.worldsJson, SPEC_LIST) ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }

    // ------------------------------------------------------------------
    // evacuation (shared by preparation and finishing)
    // ------------------------------------------------------------------

    private fun exitEventWorld(player: Player) {
        if (isInspecting(player.uniqueId)) leaveInspect(player)
        if (plugin.eventManager.getSession(player.uniqueId) != null ||
            plugin.eventManager.isEventWorld(player.world.name)
        ) {
            plugin.eventManager.leaveWorld(player)
        }
    }

    /**
     * Moves every online player out of event worlds and the selected war
     * worlds into the lobby. No admin exemption: the worlds must be empty
     * for unload/backup. Combat-tagged players are retried on the next tick.
     */
    private fun enforceEvacuation(run: WarRun, saveState: Boolean, warWorlds: Boolean = false) {
        val selected = decodeSpecs(run).map { if (warWorlds) warNameOf(it) else it.name }.toSet()
        val lobbySpawn = plugin.lobbyManager.getSpawnLocation()
        for (player in plugin.server.onlinePlayers.toList()) {
            exitEventWorld(player)
            if (plugin.lobbyManager.isLobbyWorld(player.world.name)) continue
            if (player.world.name !in selected) continue
            if (plugin.lobbyManager.isInLobby(player.uniqueId)) {
                // Tracked as in-lobby but physically in a war world (rejoin edge case).
                lobbySpawn?.let { player.teleport(it) }
                continue
            }
            plugin.lobbyManager.sendToLobby(player, saveState = saveState)
        }
    }

    private fun selectedWorldsEmpty(run: WarRun, warWorlds: Boolean = false): Boolean =
        decodeSpecs(run).all { spec ->
            val world = Bukkit.getWorld(if (warWorlds) warNameOf(spec) else spec.name)
            world == null || world.players.isEmpty()
        }

    // ------------------------------------------------------------------
    // backup phase
    // ------------------------------------------------------------------

    private fun backupDir(run: WarRun): File = File(plugin.dataFolder, "war-backups/${run.id}")

    private fun startBackup(run: WarRun) {
        val specs = decodeSpecs(run)
        run.phase = WarPhase.BACKING_UP
        store.persist(run)
        backupInProgress = true
        cancelRequested = false

        // Drop staging worlds from a crashed earlier attempt (they are copies
        // being replaced anyway), then freeze the real worlds on the main
        // thread: save, autosave off, unload all chunks without saving. The
        // real worlds stay loaded and untouched for the whole war — the war
        // runs in the staging copies, so there is nothing to restore later.
        for (spec in specs) {
            Bukkit.getWorld(warNameOf(spec))?.let { Bukkit.unloadWorld(it, false) }
        }
        if (!freezeWorlds(specs)) {
            plugin.logger.warning("Could not freeze war worlds for staging copy; retrying next tick.")
            unfreezeWorlds(specs)
            run.phase = WarPhase.PREPARING
            store.persist(run)
            backupInProgress = false
            return
        }

        val targetDir = backupDir(run)
        copyExecutor.execute {
            var success = true
            try {
                targetDir.deleteRecursively()
                targetDir.mkdirs()
                for (spec in specs) {
                    val stagingFolder = warFolder(spec)
                    stagingFolder.deleteRecursively()
                    copyFolder(File(spec.folder), stagingFolder)
                    rewriteWorldMetadataUuid(stagingFolder)
                }
                File(targetDir, "COMPLETE").writeText(nowSeconds().toString())
            } catch (e: Exception) {
                success = false
                plugin.logger.severe("War staging copy failed for run ${run.id}: ${e.message}")
            }
            plugin.server.scheduler.runTask(plugin, Runnable {
                backupInProgress = false
                unfreezeWorlds(specs)
                if (!success || !loadStagingWorlds(specs)) {
                    cleanupStaging(specs)
                    run.phase = WarPhase.FAILED
                    store.persist(run)
                    Bukkit.broadcast(mm("<red>Die Sicherung der Welt für die Kriegszeit ist fehlgeschlagen! Die Kriegszeit wurde abgebrochen.</red>"))
                    plugin.logger.severe("War run ${run.id} aborted: staging copy/load failed.")
                    return@Runnable
                }
                run.backupComplete = true
                if (cancelRequested) {
                    cleanupStaging(specs)
                    run.phase = WarPhase.CANCELLED
                    store.persist(run)
                    Bukkit.broadcast(mm("<yellow>Die Vorbereitung der Kriegszeit wurde abgebrochen. Die Lobby ist wieder offen!</yellow>"))
                    plugin.logger.info("War run ${run.id} cancelled during backup.")
                    return@Runnable
                }
                run.phase = WarPhase.PREPARING
                store.persist(run)
                plugin.logger.info("War staging worlds ready for run ${run.id}.")
            })
        }
    }

    /**
     * Gives a copied dimension folder a fresh Paper world UUID in
     * `data/paper/metadata.dat`; Paper refuses to load a second world whose
     * metadata UUID duplicates a loaded one.
     */
    private fun rewriteWorldMetadataUuid(folder: File) {
        val meta = File(folder, "data/paper/metadata.dat")
        if (!meta.exists()) return
        try {
            val data = ByteArrayInputStream(meta.readBytes()).use { GZIPInputStream(it).readBytes() }
            val asText = String(data, Charsets.ISO_8859_1)
            val idx = asText.indexOf("uuid")
            if (idx < 0) return
            val start = idx + 8 // "uuid" name + int-array count
            if (start + 16 > data.size) return
            val fresh = UUID.randomUUID()
            val uuidBytes = ByteBuffer.allocate(16)
                .putLong(fresh.mostSignificantBits).putLong(fresh.leastSignificantBits).array()
            System.arraycopy(uuidBytes, 0, data, start, 16)
            meta.outputStream().use { out -> GZIPOutputStream(out).use { it.write(data) } }
        } catch (e: Exception) {
            plugin.logger.warning("Could not rewrite world metadata UUID in $meta: ${e.message}")
        }
    }

    /** Loads the staging worlds (`war_<run>`) for [specs]; true when all are loaded. */
    private fun loadStagingWorlds(specs: List<WarWorldSpec>): Boolean {
        var allLoaded = true
        for (spec in specs) {
            val warName = warNameOf(spec)
            if (Bukkit.getWorld(warName) != null) continue
            val env = runCatching { World.Environment.valueOf(spec.environment) }.getOrDefault(World.Environment.NORMAL)
            val world = WorldCreator(warName).environment(env).seed(spec.seed).createWorld()
            if (world == null) {
                plugin.logger.severe("Could not load staging war world '$warName'!")
                allLoaded = false
            }
        }
        return allLoaded
    }

    /** Unloads and deletes the staging worlds/folders (prep abort/failure). */
    private fun cleanupStaging(specs: List<WarWorldSpec>) {
        for (spec in specs) {
            Bukkit.getWorld(warNameOf(spec))?.let { Bukkit.unloadWorld(it, false) }
            warFolder(spec).deleteRecursively()
        }
    }

    private fun sanitize(name: String): String = name.replace(Regex("[^A-Za-z0-9._-]"), "_")

    /**
     * Saves [specs] worlds, turns their autosave off and unloads all loaded
     * chunks without saving, so the world folders can be copied/overwritten
     * while the worlds stay loaded (the default world cannot be unloaded).
     * Returns false when a world could not be (re)loaded for freezing.
     */
    private fun freezeWorlds(specs: List<WarWorldSpec>): Boolean {
        var allFrozen = true
        for (spec in specs) {
            var world = Bukkit.getWorld(spec.name)
            if (world == null) {
                loadWorlds(listOf(spec))
                world = Bukkit.getWorld(spec.name)
            }
            if (world == null) {
                plugin.logger.warning("War world '${spec.name}' is not loaded; cannot freeze it for copying.")
                allFrozen = false
                continue
            }
            if (spec.name !in autoSaveStates) autoSaveStates[spec.name] = world.isAutoSave
            world.setAutoSave(false)
            // Flush variant: save() alone only queues the chunk IO, and the
            // copy below would read stale region files for just-modified chunks.
            world.save(true)
            for (chunk in world.loadedChunks.toList()) {
                runCatching { chunk.unload(false) }
            }
        }
        return allFrozen
    }

    /** Restores the autosave flags captured by [freezeWorlds]. */
    private fun unfreezeWorlds(specs: List<WarWorldSpec>) {
        for (spec in specs) {
            val world = Bukkit.getWorld(spec.name) ?: continue
            world.setAutoSave(autoSaveStates.remove(spec.name) ?: true)
        }
    }

    private fun loadWorlds(specs: List<WarWorldSpec>) {
        for (spec in specs) {
            if (Bukkit.getWorld(spec.name) != null) continue
            val env = runCatching { World.Environment.valueOf(spec.environment) }.getOrDefault(World.Environment.NORMAL)
            val world = WorldCreator(spec.name).environment(env).seed(spec.seed).createWorld()
            if (world == null) {
                plugin.logger.severe("Could not reload world '${spec.name}' after war backup/restore!")
            }
        }
    }

    // ------------------------------------------------------------------
    // running phase
    // ------------------------------------------------------------------

    private fun teamTotal(team: Team): Int =
        plugin.store.playerDiamondStore.getTotalTeamCount(team) + plugin.store.vaultDiamondStore.getTeamTotal(team)

    private fun stagingChunkKey(chunk: Chunk): String = "${chunk.world.name}#${chunk.x},${chunk.z}"

    private fun removeGroundDiamond(itemEntity: Item) {
        plugin.diamondLimitManager.removeTracking(itemEntity)
        itemEntity.remove()
    }

    private fun isRemovableGroundDiamond(itemEntity: Item): Boolean =
        itemEntity.itemStack.type in setOf(Material.DIAMOND, Material.DIAMOND_BLOCK) &&
            rewardTeam(itemEntity) == null

    /**
     * Removes diamonds that were already lying on the ground before the war
     * from the staging worlds: every diamond item in the chunks loaded at war
     * start (all copies from before the war), and — via [handleStagingChunkLoad]
     * — every diamond item in chunks loading for the first time during the war.
     * Diamonds dropped during the war itself (age 0 at spawn, chunks seen
     * before) are untouched.
     */
    private fun purgePreWarDiamondsAtStart(specs: List<WarWorldSpec>) {
        seenWarChunks.clear()
        var removed = 0
        for (spec in specs) {
            val world = Bukkit.getWorld(warNameOf(spec)) ?: continue
            for (chunk in world.loadedChunks) {
                seenWarChunks.add(stagingChunkKey(chunk))
                for (entity in chunk.entities.filterIsInstance<Item>()) {
                    if (isRemovableGroundDiamond(entity)) {
                        removeGroundDiamond(entity)
                        removed++
                    }
                }
            }
        }
        if (removed > 0) {
            plugin.logger.info("Removed $removed pre-war ground diamond(s) from the staging worlds.")
        }
    }

    /** First load of a staging chunk during the war: purge copied ground diamonds in it. */
    fun handleStagingChunkLoad(chunk: Chunk) {
        if (!isRunning()) return
        val run = store.activeRun() ?: return
        if (decodeSpecs(run).none { warNameOf(it) == chunk.world.name }) return
        if (!seenWarChunks.add(stagingChunkKey(chunk))) return
        plugin.server.scheduler.runTask(plugin, Runnable {
            if (!isRunning()) return@Runnable
            for (entity in chunk.entities.filterIsInstance<Item>()) {
                // This chunk was never loaded during the war, so every item in
                // it comes from the pre-war copy. Age cannot distinguish them:
                // fresh drops start at Age=-6000 (diamond timer reset), so a
                // diamond dropped right before the freeze still reads negative.
                if (isRemovableGroundDiamond(entity)) {
                    removeGroundDiamond(entity)
                }
            }
        })
    }

    /** Snapshots online main-world/lobby inventories, then reads both team totals. */
    private fun captureBalances(): Pair<Int, Int> {
        for (player in plugin.server.onlinePlayers) {
            if (plugin.eventManager.isEventWorld(player.world.name)) continue
            if (isArchiveWorld(player.world.name)) continue
            plugin.store.playerDiamondStore.snapshotIfChanged(player)
        }
        return teamTotal(Team.TEAM_A) to teamTotal(Team.TEAM_B)
    }

    private fun beginRunning(run: WarRun) {
        val (a, b) = captureBalances()
        run.startTeamA = a
        run.startTeamB = b
        run.vaultCountsJson = JsonColumn.gson.toJson(plugin.store.vaultDiamondStore.snapshotCounts())
        run.vaultClaimsJson = JsonColumn.gson.toJson(plugin.store.vaultClaimStore.snapshotClaims())
        run.phase = WarPhase.RUNNING
        store.persist(run)
        plugin.pvpManager.beginWar()
        purgePreWarDiamondsAtStart(decodeSpecs(run))
        // Move everyone into the staging worlds (the real worlds stay untouched).
        for (player in plugin.server.onlinePlayers.toList()) {
            exitEventWorld(player)
            if (!isWarWorld(player.world.name)) {
                redirectPlayerToWar(player, decodeSpecs(run))
            }
        }
        announced.clear()
        primeAnnouncements(remainingSeconds())
        updateBossBars(run)
        for (player in plugin.server.onlinePlayers) {
            player.sendActionBar(Component.empty())
            player.playSound(player.location, Sound.ENTITY_WITHER_SPAWN, 0.5f, 1.2f)
        }
        Bukkit.broadcast(mm("<red><bold>Die ${displayName()} hat begonnen!</bold></red>"))
        plugin.logger.info("War run ${run.id} running. Start balances A=${run.startTeamA} B=${run.startTeamB}.")
    }

    /**
     * Teleports [player] into the staging counterpart of the real world they
     * belong to (saved lobby return location, team spawn, or current spot),
     * remembering the real-world location to return to after the war.
     */
    /** Records (once per war, persisted) where [player] came from in the real world. */
    private fun recordReturnLocation(player: Player, location: Location) {
        val worldName = location.world?.name ?: return
        if (player.uniqueId in returnLocations) return
        if (isWarWorld(worldName)) return
        returnLocations[player.uniqueId] = location.clone()
        store.putReturnLocation(
            player.uniqueId,
            WarReturnLocation(worldName, location.x, location.y, location.z, location.yaw, location.pitch),
        )
    }

    /**
     * Consumes the persisted pre-war position for [player] when they leave the
     * lobby after a war. Null while a war is running (staging entry must not
     * consume it) or when none is stored.
     */
    fun consumeReturnLocation(player: Player): Location? {
        if (isRunning()) return null
        val entry = store.getReturnLocation(player.uniqueId) ?: return null
        store.removeReturnLocation(player.uniqueId)
        returnLocations.remove(player.uniqueId)
        val world = Bukkit.getWorld(entry.world) ?: plugin.server.worlds.first()
        return Location(world, entry.x, entry.y, entry.z, entry.yaw, entry.pitch)
    }

    /**
     * Snapshots the player's pre-war inventory (once per war) into the
     * dedicated war state store; restored at the finish so everything earned
     * or lost in the staging worlds is rolled back like the world itself.
     */
    private fun captureInventorySnapshot(player: Player) {
        if (!plugin.store.warStateStore.hasSavedState(player.uniqueId)) {
            plugin.store.warStateStore.saveState(player)
        }
    }

    fun redirectPlayerToWar(player: Player, specs: List<WarWorldSpec>) {
        captureInventorySnapshot(player)
        val saved = plugin.store.lobbyStateStore.getState(player.uniqueId)
        val sourceLocation: Location = when {
            saved != null -> Location(
                Bukkit.getWorld(saved.worldName) ?: plugin.server.worlds.first(),
                saved.x, saved.y, saved.z, saved.yaw, saved.pitch,
            )
            plugin.lobbyManager.isInLobby(player.uniqueId) || plugin.lobbyManager.isLobbyWorld(player.world.name) -> {
                val team = plugin.teamManager.getPlayerTeam(player.uniqueId)
                team?.let { plugin.teamManager.getSpawnLocation(it) }?.clone()
                    ?: plugin.server.worlds.first().spawnLocation.clone()
            }
            else -> player.location.clone()
        }
        val sourceWorldName = sourceLocation.world?.name
        if (specs.none { warNameOf(it) == sourceWorldName }) {
            recordReturnLocation(player, sourceLocation)
        }
        val targetSpec = specs.firstOrNull { warNameOf(it) == sourceWorldName }
            ?: specs.firstOrNull { it.name == sourceWorldName }
            ?: specs.firstOrNull { it.environment == World.Environment.NORMAL.name }
            ?: specs.firstOrNull()
            ?: return
        val targetWorld = Bukkit.getWorld(warNameOf(targetSpec)) ?: return
        if (plugin.lobbyManager.isInLobby(player.uniqueId)) {
            plugin.store.lobbyStateStore.clearState(player.uniqueId)
            plugin.lobbyManager.forgetLobby(player.uniqueId)
        }
        player.teleport(
            Location(targetWorld, sourceLocation.x, sourceLocation.y, sourceLocation.z, sourceLocation.yaw, sourceLocation.pitch),
        )
    }

    /**
     * Keeps everyone inside the staging worlds while the war runs: teleports
     * into a real counterpart world are retargeted to the staging world at the
     * same coordinates, portals between real and staging worlds are cancelled.
     */
    fun handleTeleport(event: PlayerTeleportEvent) {
        if (!isRunning()) return
        val run = store.activeRun() ?: return
        val specs = decodeSpecs(run)
        if (specs.isEmpty()) return
        val destination = event.to ?: return
        val destinationWorld = destination.world ?: return
        if (specs.any { warNameOf(it) == destinationWorld.name }) return
        val spec = specs.firstOrNull { it.name == destinationWorld.name } ?: return
        val player = event.player
        when (event.cause) {
            PlayerTeleportEvent.TeleportCause.NETHER_PORTAL,
            PlayerTeleportEvent.TeleportCause.END_PORTAL,
            -> {
                event.isCancelled = true
                player.sendMessage(mm("<red>Portale sind während der Kriegszeit gesperrt!</red>"))
            }
            else -> {
                val from = event.from
                if (specs.any { it.name == from.world?.name }) {
                    recordReturnLocation(player, from)
                }
                val target = Bukkit.getWorld(warNameOf(spec))
                if (target == null) {
                    event.isCancelled = true
                    return
                }
                event.to = Location(target, destination.x, destination.y, destination.z, destination.yaw, destination.pitch)
            }
        }
    }

    /** Safety net: a player physically in a real counterpart world gets redirected. */
    fun handleChangedWorld(player: Player) {
        if (!isRunning()) return
        val run = store.activeRun() ?: return
        val specs = decodeSpecs(run)
        if (specs.none { it.name == player.world.name }) return
        plugin.server.scheduler.runTaskLater(plugin, Runnable {
            if (player.isOnline && isRunning() && specs.none { warNameOf(it) == player.world.name }) {
                redirectPlayerToWar(player, specs)
            }
        }, 1L)
    }

    // ---- BossBar -------------------------------------------------------

    private fun teamColorName(team: Team): String = if (team == Team.TEAM_A) "green" else "blue"

    private fun teamColor(team: Team): NamedTextColor =
        if (team == Team.TEAM_A) NamedTextColor.GREEN else NamedTextColor.BLUE

    private fun signed(value: Int): String = "%+d".format(value)

    private fun updateBossBars(run: WarRun) {
        val remaining = (run.actualEnd - nowSeconds()).coerceAtLeast(0L)
        val total = (run.actualEnd - run.actualStart).coerceAtLeast(1L)
        val progress = (remaining.toFloat() / total.toFloat()).coerceIn(0f, 1f)
        for (player in plugin.server.onlinePlayers) {
            val viewerTeam = plugin.teamManager.getPlayerTeam(player.uniqueId)
            val bar = bossBars.getOrPut(player.uniqueId) {
                val color = when (viewerTeam) {
                    Team.TEAM_A -> BossBar.Color.GREEN
                    Team.TEAM_B -> BossBar.Color.BLUE
                    else -> BossBar.Color.WHITE
                }
                BossBar.bossBar(Component.empty(), 1f, color, BossBar.Overlay.PROGRESS).also { player.showBossBar(it) }
            }
            // Live deltas come from the current totals, not the final snapshot.
            val liveA = teamTotal(Team.TEAM_A) - run.startTeamA
            val liveB = teamTotal(Team.TEAM_B) - run.startTeamB
            val title = if (viewerTeam != null) {
                val own = if (viewerTeam == Team.TEAM_A) liveA else liveB
                val other = if (viewerTeam == Team.TEAM_A) liveB else liveA
                val opp = viewerTeam.opponent()
                val ownColor = when {
                    own > 0 -> "green"
                    own < 0 -> "red"
                    else -> "gray"
                }
                val otherColor = when {
                    other > 0 -> "green"
                    other < 0 -> "red"
                    else -> "gray"
                }
                mm(
                    "<${teamColorName(viewerTeam)}>${escape(viewerTeam.displayName)}</${teamColorName(viewerTeam)}> " +
                        "<$ownColor><bold>${signed(own)}</bold></$ownColor> <dark_gray>|</dark_gray> " +
                        "<${teamColorName(opp)}>${escape(opp.displayName)}</${teamColorName(opp)}> " +
                        "<$otherColor>${signed(other)}</$otherColor> <dark_gray>|</dark_gray> " +
                        "<yellow>${CountdownManager.formatRemaining(remaining)}</yellow>",
                )
            } else {
                mm(
                    "<green>${escape(Team.TEAM_A.displayName)}</green> <white>${signed(liveA)}</white> <dark_gray>|</dark_gray> " +
                        "<blue>${escape(Team.TEAM_B.displayName)}</blue> <white>${signed(liveB)}</white> <dark_gray>|</dark_gray> " +
                        "<yellow>${CountdownManager.formatRemaining(remaining)}</yellow>",
                )
            }
            if (bar.name() != title) bar.name(title)
            bar.progress(progress)
        }
    }

    private fun removeAllBossBars() {
        fightBarShown.clear()
        for ((uuid, bar) in bossBars) {
            plugin.server.getPlayer(uuid)?.hideBossBar(bar)
        }
        bossBars.clear()
    }

    fun handlePlayerJoin(player: Player) {
        if (isArchiveWorld(player.world.name)) {
            inspecting[player.uniqueId] = player.world.name.removePrefix(ARCHIVE_PREFIX)
        }
        // Owed inventory restore from a war that ended while this player was
        // offline (never apply a snapshot belonging to the currently running war).
        val pendingRun = store.pendingRunFor(player.uniqueId)
        if (pendingRun != null && store.activeRun()?.id != pendingRun) {
            if (plugin.store.warStateStore.restoreState(player)) {
                store.clearPendingRestore(player.uniqueId)
                if (store.activeRun() == null) {
                    plugin.lobbyManager.getSpawnLocation()?.let { spawn ->
                        player.teleport(spawn)
                        plugin.lobbyManager.markInLobby(player.uniqueId)
                    }
                }
                plugin.logger.info("Restored pre-war inventory for ${player.name} (run $pendingRun).")
            }
        }
        val run = store.activeRun() ?: return
        when (run.phase) {
            WarPhase.RUNNING -> {
                captureInventorySnapshot(player)
                if (!isWarWorld(player.world.name)) {
                    exitEventWorld(player)
                    if (!isWarWorld(player.world.name)) {
                        redirectPlayerToWar(player, decodeSpecs(run))
                    }
                }
                updateBossBars(run)
            }
            WarPhase.PREPARING, WarPhase.BACKING_UP, WarPhase.FINISHING -> {
                exitEventWorld(player)
                if (!plugin.lobbyManager.isLobbyWorld(player.world.name)) {
                    plugin.lobbyManager.sendToLobby(player)
                }
            }
            else -> {}
        }
    }

    fun handlePlayerQuit(player: Player) {
        bossBars.remove(player.uniqueId)
        fightBarShown.remove(player.uniqueId)
        inspecting.remove(player.uniqueId)
    }

    // ------------------------------------------------------------------
    // finishing (archive + restore + payout)
    // ------------------------------------------------------------------

    private fun beginFinish(run: WarRun, withReward: Boolean) {
        val (a, b) = captureBalances()
        run.endTeamA = a
        run.endTeamB = b
        run.finishWithReward = withReward
        run.phase = WarPhase.FINISHING
        store.persist(run)
        plugin.pvpManager.resetFightTimers()
        removeAllBossBars()
        finishInProgress = false
        if (!withReward) {
            Bukkit.broadcast(mm("<gold><bold>Die ${displayName()} wurde abgebrochen!</bold></gold> <gray>Die Welt wird ohne Belohnung zurückgesetzt …</gray>"))
        }
        plugin.logger.info("War run ${run.id} finishing (reward=$withReward). End balances A=$a B=$b.")
    }

    private fun archiveFolder(spec: WarWorldSpec): File {
        val live = File(spec.folder)
        val parent = live.parentFile ?: plugin.server.worldContainer
        return File(parent, spec.archiveName)
    }

    private fun startFinish(run: WarRun) {
        val specs = decodeSpecs(run)
        if (run.archiveComplete && run.restoreComplete) {
            finalizeFinish(run)
            return
        }
        finishInProgress = true
        // Unload the staging worlds (non-default, so this works), then rename
        // their folders to the archive names. The real worlds were never
        // modified, so archiving the staging world IS the restore.
        for (spec in specs) {
            val world = Bukkit.getWorld(warNameOf(spec)) ?: continue
            if (world.players.isNotEmpty()) {
                plugin.logger.warning("Staging world '${world.name}' still has players; retrying finish next tick.")
                finishInProgress = false
                return
            }
            world.save(true)
            if (!Bukkit.unloadWorld(world, false)) {
                plugin.logger.warning("Could not unload staging world '${world.name}'; retrying next tick.")
                finishInProgress = false
                return
            }
        }
        copyExecutor.execute {
            var success = true
            try {
                for (spec in specs) {
                    val staging = warFolder(spec)
                    val archive = archiveFolder(spec)
                    if (!staging.exists()) {
                        // Crashed after an earlier rename: the archive is already there.
                        if (archive.exists()) continue
                        throw IllegalStateException("staging folder for '${spec.name}' missing")
                    }
                    if (archive.exists()) archive.deleteRecursively()
                    if (!staging.renameTo(archive)) {
                        copyFolder(staging, archive)
                        staging.deleteRecursively()
                    }
                    val marker = File(archive.parentFile, archive.name + ".complete")
                    marker.parentFile?.mkdirs()
                    marker.writeText(nowSeconds().toString())
                }
            } catch (e: Exception) {
                success = false
                plugin.logger.severe("War archive rename failed for run ${run.id}: ${e.message}")
            }
            plugin.server.scheduler.runTask(plugin, Runnable {
                finishInProgress = false
                if (success) {
                    run.archiveComplete = true
                    run.restoreComplete = true
                    store.persist(run)
                    finalizeFinish(run)
                } else {
                    loadStagingWorlds(specs)
                    notifyFinishFailed(run)
                }
            })
        }
    }

    private fun notifyFinishFailed(run: WarRun) {
        Bukkit.broadcast(mm("<red>Zur\u00fccksetzen der Welt nach der Kriegszeit fehlgeschlagen! Bitte einen Admin informieren (Run ${run.id}).</red>"))
        for (player in plugin.server.onlinePlayers) {
            if (player.hasPermission("diawars.admin")) {
                player.sendMessage(mm("<red>War-Finish f\u00fcr Run ${run.id} fehlgeschlagen. Mit <yellow>/admin war retry</yellow> erneut versuchen.</red>"))
            }
        }
        plugin.logger.severe("War finish failed for run ${run.id}; manual retry via /admin war retry.")
    }

    private fun finalizeFinish(run: WarRun) {
        // Vault counts and claims roll back to the war start snapshot. The
        // end balances above were captured before this rollback on purpose.
        try {
            val counts = JsonColumn.gson.fromJson<Map<String, Int>>(run.vaultCountsJson, COUNTS_MAP) ?: emptyMap()
            plugin.store.vaultDiamondStore.restoreCounts(counts)
        } catch (e: Exception) {
            plugin.logger.warning("Could not restore vault counts for war run ${run.id}: ${e.message}")
        }
        try {
            val claims = JsonColumn.gson.fromJson<Map<String, VaultClaimSnapshot>>(run.vaultClaimsJson, CLAIMS_MAP) ?: emptyMap()
            plugin.store.vaultClaimStore.restoreClaims(claims)
        } catch (e: Exception) {
            plugin.logger.warning("Could not restore vault claims for war run ${run.id}: ${e.message}")
        }

        var winner: Team? = null
        var amount = 0
        if (run.finishWithReward && run.rewardDroppedAt == 0L) {
            val deltaA = run.endTeamA - run.startTeamA
            val deltaB = run.endTeamB - run.startTeamB
            winner = when {
                deltaA > deltaB && deltaA > 0 -> Team.TEAM_A
                deltaB > deltaA && deltaB > 0 -> Team.TEAM_B
                else -> null // tie (or no positive delta): nobody is paid
            }
            amount = if (winner == Team.TEAM_A) deltaA else if (winner == Team.TEAM_B) deltaB else 0
            run.winnerTeam = winner?.name
            run.rewardAmount = amount
            run.rewardDroppedAt = nowSeconds()
            store.persist(run)
            if (winner != null && amount > 0) {
                dropRewards(run, winner, amount)
            }
        } else {
            winner = run.winnerTeam?.let { runCatching { Team.valueOf(it) }.getOrNull() }
            amount = run.rewardAmount
        }

        // Roll every captured inventory back to its pre-war snapshot. This
        // runs after the reward drop above, so picked-up prize diamonds
        // (picked up later, in the lobby) are not affected. Players who are
        // offline now get their restore owed on their next join.
        restoreWarInventories(run)

        run.phase = if (run.finishWithReward) WarPhase.DONE else WarPhase.ABORTED
        store.persist(run)
        plugin.pvpManager.resetFightTimers()
        removeAllBossBars()
        // Everyone who fought in a staging world ends up in the lobby (not back
        // at their pre-war spot): teleport to the lobby spawn and track them
        // as in-lobby so leaving the lobby works normally from there.
        val returning = returnLocations.toMap()
        returnLocations.clear()
        if (returning.isNotEmpty()) {
            plugin.server.scheduler.runTaskLater(plugin, Runnable {
                val lobbySpawn = plugin.lobbyManager.getSpawnLocation()
                for ((uuid, _) in returning) {
                    val player = Bukkit.getPlayer(uuid) ?: continue
                    if (!player.isOnline) continue
                    plugin.lobbyManager.forgetLobby(uuid)
                    if (lobbySpawn != null) {
                        player.teleport(lobbySpawn)
                        plugin.lobbyManager.markInLobby(uuid)
                    }
                }
            }, 1L)
        }

        val deltaA = run.endTeamA - run.startTeamA
        val deltaB = run.endTeamB - run.startTeamB
        val resultLines = mutableListOf(
            "<gray>Team ${escape(Team.TEAM_A.displayName)}: <white>${signed(deltaA)}</white> (${run.startTeamA} \u2192 ${run.endTeamA})</gray>",
            "<gray>Team ${escape(Team.TEAM_B.displayName)}: <white>${signed(deltaB)}</white> (${run.startTeamB} \u2192 ${run.endTeamB})</gray>",
        )
        if (run.finishWithReward) {
            if (winner != null && amount > 0) {
                resultLines += "<green><bold>${escape(winner.displayName)} gewinnt ${amount} Diamant(en)!</bold></green>"
                val spot = rewardSpotLocation()
                if (spot != null) {
                    resultLines += "<gray>Die Belohnung liegt in der Lobby bei <yellow>${spot.blockX} | ${spot.blockZ}</yellow> und kann nur von <${teamColorName(winner)}>${escape(winner.displayName)}</${teamColorName(winner)}>-Spielern aufgehoben werden!</gray>"
                }
            } else {
                resultLines += "<yellow>Kein Gewinner (Gleichstand oder keine positive Differenz) \u2013 keine Belohnung.</yellow>"
            }
        } else {
            resultLines += "<yellow>Abgebrochen: Die Welt wurde zur\u00fcckgesetzt, es gibt keine Belohnung.</yellow>"
        }
        Bukkit.broadcast(mm("<gold><bold>Die ${displayName()} ist vorbei!</bold></gold>"))
        for (line in resultLines) Bukkit.broadcast(mm(line))
        for (player in plugin.server.onlinePlayers) {
            player.playSound(player.location, Sound.ENTITY_PLAYER_LEVELUP, 0.7f, 1.0f)
        }
        plugin.logger.info(
            "War run ${run.id} finished (reward=${run.finishWithReward}, winner=${winner?.name}, amount=$amount, " +
                "deltas A=$deltaA B=$deltaB). Archive: ${decodeSpecs(run).map { it.archiveName }}."
        )
    }

    // ------------------------------------------------------------------
    // admin actions
    // ------------------------------------------------------------------

    /**
     * Skips the current phase: WARNING -> preparation now, PREPARING/BACKING_UP
     * -> war starts as soon as the staging copy is ready, RUNNING -> finish
     * now (like stop). FINISHING cannot be skipped (archive must complete).
     * Returns a MiniMessage error, or null on success.
     */
    fun skipPhase(): String? {
        val run = store.activeRun() ?: return "<yellow>Es läuft aktuell keine Kriegszeit.</yellow>"
        return when (run.phase) {
            WarPhase.WARNING -> {
                enterPrep(run)
                null
            }
            WarPhase.PREPARING -> {
                run.skipRequested = true
                store.persist(run)
                if (run.backupComplete) {
                    if (nowSeconds() < run.actualStart) run.actualStart = nowSeconds()
                    store.persist(run)
                    beginRunning(run)
                }
                null
            }
            WarPhase.BACKING_UP -> {
                run.skipRequested = true
                store.persist(run)
                null
            }
            WarPhase.RUNNING -> {
                beginFinish(run, withReward = true)
                null
            }
            else -> "<red>Die Phase ${run.phase} kann nicht übersprungen werden.</red>"
        }
    }

    /** Finishes the running war early (with reward). Null = success. */
    fun stop(): String? {
        val run = store.activeRun() ?: return "<yellow>Es l\u00e4uft aktuell keine Kriegszeit.</yellow>"
        if (run.phase != WarPhase.RUNNING) return "<red>Stoppen ist nur w\u00e4hrend der laufenden Kriegszeit m\u00f6glich (Phase: ${run.phase}).</red>"
        beginFinish(run, withReward = true)
        return null
    }

    /** Aborts without reward (RUNNING) or cancels the preparation. Null = success. */
    fun abort(): String? {
        val run = store.activeRun() ?: return "<yellow>Es l\u00e4uft aktuell keine Kriegszeit.</yellow>"
        return when (run.phase) {
            WarPhase.RUNNING -> {
                beginFinish(run, withReward = false)
                null
            }
            WarPhase.PREPARING -> {
                if (backupInProgress) {
                    "<red>Die Sicherung l\u00e4uft bereits; bitte einen Moment warten oder gleich abbrechen.</red>"
                } else {
                    run.phase = WarPhase.CANCELLED
                    store.persist(run)
                    Bukkit.broadcast(mm("<yellow>Die Vorbereitung der Kriegszeit wurde abgebrochen. Die Lobby ist wieder offen!</yellow>"))
                    null
                }
            }
            WarPhase.BACKING_UP -> {
                cancelRequested = true
                null
            }
            else -> "<red>Abbrechen ist in Phase ${run.phase} nicht m\u00f6glich.</red>"
        }
    }

    /** Retries an interrupted finishing sequence. Null = success. */
    fun retry(): String? {
        val run = store.activeRun() ?: return "<yellow>Es l\u00e4uft aktuell keine Kriegszeit.</yellow>"
        if (run.phase != WarPhase.FINISHING) return "<red>Ein Retry ist nur in Phase FINISHING m\u00f6glich (Phase: ${run.phase}).</red>"
        if (finishInProgress) return "<yellow>Das Zur\u00fccksetzen l\u00e4uft bereits.</yellow>"
        if (run.archiveComplete && run.restoreComplete) {
            finalizeFinish(run)
        } else {
            startFinish(run)
        }
        return null
    }

    fun statusLines(): List<String> {
        val lines = mutableListOf<String>()
        val run = store.activeRun()
        val next = nextStartEpoch()
        lines += "<gold>=== ${displayName()} ===</gold>"
        lines += "<gray>Zeitfenster: <white>${escape(windowsDescription())}</white> <dark_gray>(nächstes: ${
            if (next > 0) plugin.countdownManager.formatTargetTime(next) else "keines"
        })</dark_gray></gray>"
        val spot = plugin.config.getConfigurationSection("war.reward-spot")
        lines += "<gray>Belohnungs-Spot: <white>${
            if (spot != null) "${spot.getString("world", "?")} ${spot.getInt("x")} | ${spot.getInt("z")}" else "nicht gesetzt (Lobby-Spawn)"
        }</white></gray>"
        if (run == null) {
            lines += "<gray>Keine aktive Kriegszeit.</gray>"
            store.latestRun()?.let { last ->
                lines += "<gray>Letzter Run <white>${last.id}</white>: Phase ${last.phase}, Gewinner ${last.winnerTeam ?: "keiner"}, Belohnung ${last.rewardAmount}</gray>"
            }
            return lines
        }
        lines += "<gray>Phase: <yellow>${run.phase}</yellow> <dark_gray>(Run ${run.id}${if (run.manual) ", manuell" else ""}${run.startedBy?.let { ", von ${escape(it)}" } ?: ""})</dark_gray></gray>"
        when (run.phase) {
            WarPhase.RUNNING -> {
                val liveA = teamTotal(Team.TEAM_A)
                val liveB = teamTotal(Team.TEAM_B)
                lines += "<gray>Start: A=${run.startTeamA} B=${run.startTeamB}</gray>"
                lines += "<gray>Aktuell: A=$liveA (${signed(liveA - run.startTeamA)}) B=$liveB (${signed(liveB - run.startTeamB)})</gray>"
                lines += "<gray>Restzeit: <yellow>${CountdownManager.formatRemaining(remainingSeconds())}</yellow></gray>"
            }
            WarPhase.WARNING ->
                lines += "<gray>Vorwarnphase: Vorbereitung in <yellow>${CountdownManager.formatRemaining((run.prepStart - nowSeconds()).coerceAtLeast(0L))}</yellow>, Start in ${CountdownManager.formatRemaining(remainingSeconds())}</gray>"
            WarPhase.PREPARING, WarPhase.BACKING_UP ->
                lines += "<gray>Start in <yellow>${CountdownManager.formatRemaining((run.actualStart - nowSeconds()).coerceAtLeast(0L))}</yellow>, Sicherung fertig: ${run.backupComplete}</gray>"
            WarPhase.FINISHING ->
                lines += "<gray>Archiv fertig: ${run.archiveComplete}, Restore fertig: ${run.restoreComplete}, Belohnung: ${run.finishWithReward}</gray>"
            else -> {}
        }
        lines += "<gray>Archive: <white>${decodeSpecs(run).joinToString(", ") { it.archiveName }}</white></gray>"
        return lines
    }

    fun listLines(limit: Int = 10): List<String> {
        val runs = store.allRuns()
        if (runs.isEmpty()) return listOf("<gray>Keine Kriegszeit-Runs vorhanden.</gray>")
        return runs.take(limit.coerceIn(1, 50)).map { run ->
            val whenText = if (run.actualStart > 0) plugin.countdownManager.formatTargetTime(run.actualStart) else run.id
            "<gray><white>${run.id}</white> ($whenText) \u2013 ${run.phase}, Gewinner: ${run.winnerTeam ?: "keiner"}, Belohnung: ${run.rewardAmount}, Archive: ${
                decodeSpecs(run).joinToString(",") { it.archiveName }
            }</gray>"
        }
    }

    /** Restores all captured pre-war inventories; offline players become pending. */
    private fun restoreWarInventories(run: WarRun) {
        val ids = plugin.store.warStateStore.savedPlayerIds()
        if (ids.isEmpty()) return
        var restoredOnline = 0
        var pending = 0
        for (uuid in ids) {
            val player = Bukkit.getPlayer(uuid)
            if (player != null && player.isOnline) {
                inspecting.remove(uuid)
                if (plugin.store.warStateStore.restoreState(player)) restoredOnline++
            } else {
                store.addPendingRestore(uuid, run.id)
                pending++
            }
        }
        plugin.logger.info("War run ${run.id}: restored $restoredOnline pre-war inventories, $pending pending for offline players.")
    }

    // ------------------------------------------------------------------
    // archive world cleanup (old war worlds on disk)
    // ------------------------------------------------------------------

    private fun formatBytes(bytes: Long): String {
        val mb = bytes / (1024.0 * 1024.0)
        return if (mb >= 1024) "%.2f GB".format(mb / 1024.0) else "${mb.toLong()} MB"
    }

    private fun folderSize(folder: File): Long {
        if (!folder.exists()) return 0L
        return folder.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    /** Archive/staging folders belonging to [run] that currently exist on disk. */
    private fun existingWarFolders(run: WarRun): List<File> {
        val folders = mutableListOf<File>()
        for (spec in decodeSpecs(run)) {
            archiveFolder(spec).takeIf { it.exists() }?.let { folders += it }
            warFolder(spec).takeIf { it.exists() }?.let { folders += it }
        }
        return folders
    }

    /** Parent dimension folders to scan for orphan war folders. */
    private fun warFolderParents(): Set<File> {
        val parents = mutableSetOf<File>()
        for (run in store.allRuns()) {
            for (spec in decodeSpecs(run)) {
                File(spec.folder).parentFile?.let { parents += it }
            }
        }
        for (world in plugin.server.worlds) {
            val parent = runCatching { world.worldFolder.parentFile }.getOrNull()
            if (parent != null) parents += parent
        }
        return parents
    }

    /** Archive/staging folders that belong to no known run. */
    private fun orphanWarFolders(): List<File> {
        val known = mutableSetOf<String>()
        for (run in store.allRuns()) {
            for (spec in decodeSpecs(run)) {
                known += spec.archiveName
                known += warNameOf(spec)
            }
        }
        val orphans = mutableListOf<File>()
        for (parent in warFolderParents()) {
            val files = parent.listFiles() ?: continue
            for (file in files) {
                if (!file.isDirectory) continue
                if (file.name.startsWith(ARCHIVE_PREFIX) || file.name.startsWith("war_")) {
                    if (file.name !in known) orphans += file
                }
            }
        }
        return orphans.sortedBy { it.name }
    }

    fun listArchiveWorldLines(): List<String> {
        val lines = mutableListOf("<gold>=== Kriegszeit-Welten (Archive) ===</gold>")
        var totalBytes = 0L
        var count = 0
        for (run in store.allRuns()) {
            val folders = existingWarFolders(run)
            if (folders.isEmpty()) continue
            count++
            val size = folders.sumOf { folderSize(it) }
            totalBytes += size
            val whenText = if (run.actualStart > 0) plugin.countdownManager.formatTargetTime(run.actualStart) else run.id
            val loaded = folders.any { Bukkit.getWorld(it.name) != null }
            lines += "<gray><white>${run.id}</white> ($whenText) – ${run.phase}, ${formatBytes(size)}${if (loaded) " <yellow>(geladen)</yellow>" else ""} <dark_gray>[${folders.joinToString(", ") { it.name }}]</dark_gray></gray>"
        }
        for (folder in orphanWarFolders()) {
            count++
            val size = folderSize(folder)
            totalBytes += size
            lines += "<gray><white>${folder.name}</white> – verwaist, ${formatBytes(size)}</gray>"
        }
        if (count == 0) {
            lines += "<gray>Keine alten Kriegszeit-Welten vorhanden.</gray>"
        } else {
            lines += "<gray>Gesamt: <white>${formatBytes(totalBytes)}</white> in $count Welt(en) (Archive, verwaiste Ordner)</gray>"
        }
        return lines
    }

    /**
     * Deletes the archived war worlds of a run (or all of them for "all",
     * including orphan folders). Loaded archive worlds are unloaded first
     * (inspecting admins are sent back to their saved state). The active
     * run is always refused. Returns player-visible status lines.
     */
    fun deleteWarArchives(target: String): List<String> {
        val lines = mutableListOf<String>()
        val activeId = store.activeRun()?.id
        val runsToDelete: List<WarRun> = if (target.equals("all", ignoreCase = true)) {
            store.allRuns().filter { it.id != activeId }
        } else {
            val run = store.getRun(target)
            if (run == null) {
                // Orphan folders without a DB run (e.g. from deleted history).
                val orphans = orphanWarFolders().filter { it.name == ARCHIVE_PREFIX + target || it.name == "war_" + target || it.name.startsWith(ARCHIVE_PREFIX + target + "_") || it.name.startsWith("war_" + target + "_") }
                if (orphans.isEmpty()) {
                    return listOf("<red>Kein Archiv für Run <yellow>${escape(target)}</yellow> gefunden.</red>")
                }
                deleteFolders(orphans, lines)
                return lines
            }
            if (run.id == activeId) {
                return listOf("<red>Der aktive Kriegszeit-Run <yellow>${run.id}</yellow> kann nicht gelöscht werden.</red>")
            }
            listOf(run)
        }

        var deletedAny = false
        for (run in runsToDelete) {
            val folders = existingWarFolders(run)
            if (folders.isEmpty()) continue
            deletedAny = true
            deleteFolders(folders, lines, run.id)
        }
        if (target.equals("all", ignoreCase = true)) {
            val orphans = orphanWarFolders().filter { folder ->
                activeId == null || !folder.name.contains(activeId)
            }
            if (orphans.isNotEmpty()) {
                deletedAny = true
                deleteFolders(orphans, lines)
            }
        }
        if (!deletedAny && runsToDelete.isNotEmpty()) {
            lines += "<gray>Keine archivierten Welten für die ausgewählten Runs vorhanden.</gray>"
        }
        return lines
    }

    private fun deleteFolders(folders: List<File>, lines: MutableList<String>, runId: String? = null) {
        for (folder in folders) {
            val size = folderSize(folder)
            // Unload a loaded copy first (inspecting admins return to their saved state).
            Bukkit.getWorld(folder.name)?.let { world ->
                for (player in world.players.toList()) {
                    if (isInspecting(player.uniqueId)) {
                        leaveInspect(player)
                    } else {
                        val lobbySpawn = plugin.lobbyManager.getSpawnLocation()
                        if (lobbySpawn != null) player.teleport(lobbySpawn)
                    }
                }
                if (world.players.isEmpty()) {
                    Bukkit.unloadWorld(world, false)
                }
            }
            val marker = File(folder.parentFile, folder.name + ".complete")
            val deleted = folder.deleteRecursively()
            marker.delete()
            if (deleted && !folder.exists()) {
                lines += "<green>✓ Welt <white>${folder.name}</white> gelöscht (${formatBytes(size)} freigegeben)${runId?.let { " – Run $it" } ?: ""}.</green>"
                plugin.logger.info("Deleted old war world folder '${folder.absolutePath}' (${formatBytes(size)}).")
            } else {
                lines += "<red>✗ Welt <white>${folder.name}</white> konnte nicht vollständig gelöscht werden (siehe Konsole).</red>"
                plugin.logger.severe("Could not delete war world folder '${folder.absolutePath}'.")
            }
        }
    }

    // ---- reward spot ---------------------------------------------------

    fun rewardSpotLocation(): Location? {
        val section = plugin.config.getConfigurationSection("war.reward-spot")
        if (section != null) {
            val world = section.getString("world")?.let { Bukkit.getWorld(it) }
            if (world != null) {
                return Location(
                    world,
                    section.getDouble("x"), section.getDouble("y"), section.getDouble("z"),
                    section.getDouble("yaw").toFloat(), section.getDouble("pitch").toFloat(),
                )
            }
        }
        return plugin.lobbyManager.getSpawnLocation()
    }

    fun setRewardSpot(location: Location): Boolean {
        plugin.config.set("war.reward-spot.world", location.world?.name ?: return false)
        plugin.config.set("war.reward-spot.x", location.x)
        plugin.config.set("war.reward-spot.y", location.y)
        plugin.config.set("war.reward-spot.z", location.z)
        plugin.config.set("war.reward-spot.yaw", location.yaw.toDouble())
        plugin.config.set("war.reward-spot.pitch", location.pitch.toDouble())
        plugin.saveConfig()
        return true
    }

    // ------------------------------------------------------------------
    // archive inspection
    // ------------------------------------------------------------------

    /** Teleports [admin] into the archived final world in spectator mode. Null = success. */
    fun inspect(admin: Player, runId: String): String? {
        val run = store.getRun(runId) ?: return "<red>Unbekannter Kriegszeit-Run <yellow>${escape(runId)}</yellow>!</red>"
        val specs = decodeSpecs(run)
        val spec = specs.firstOrNull { it.environment == World.Environment.NORMAL.name } ?: specs.firstOrNull()
            ?: return "<red>Für diesen Run ist keine Archiv-Welt gespeichert.</red>"
        val archive = archiveFolder(spec)
        if (!archive.exists()) return "<red>Kein Archiv für Run <yellow>${escape(runId)}</yellow> vorhanden.</red>"
        if (isInspecting(admin.uniqueId)) leaveInspect(admin)
        var world = Bukkit.getWorld(spec.archiveName)
        if (world == null) {
            // Archives copied by the old in-place implementation still carry the
            // live world's metadata UUID; give this copy a fresh one.
            rewriteWorldMetadataUuid(archive)
            val env = runCatching { World.Environment.valueOf(spec.environment) }.getOrDefault(World.Environment.NORMAL)
            world = WorldCreator(spec.archiveName).environment(env).seed(spec.seed).createWorld()
                ?: return "<red>Die Archiv-Welt konnte nicht geladen werden!</red>"
        }
        plugin.store.lobbyStateStore.saveState(admin)
        inspecting[admin.uniqueId] = run.id
        admin.teleport(world.spawnLocation)
        admin.gameMode = org.bukkit.GameMode.SPECTATOR
        admin.sendMessage(mm("<green>Du siehst dir jetzt das Archiv der Kriegszeit <yellow>${escape(run.id)}</yellow> an. Mit <yellow>/admin war leave</yellow> gehst du zur\u00fcck.</green>"))
        return null
    }

    /** Ends an archive inspection: restores the saved state and unloads the archive world. */
    fun leaveInspect(admin: Player): Boolean {
        val runId = inspecting.remove(admin.uniqueId) ?: return false
        val archiveWorldName = admin.world.name.takeIf { isArchiveWorld(it) }
        val restored = plugin.store.lobbyStateStore.restoreState(admin)
        if (!restored) {
            admin.gameMode = org.bukkit.GameMode.SURVIVAL
            admin.teleport(plugin.server.worlds.first().spawnLocation)
        }
        if (archiveWorldName != null) {
            plugin.server.scheduler.runTaskLater(plugin, Runnable {
                val world = Bukkit.getWorld(archiveWorldName)
                if (world != null && world.players.isEmpty()) {
                    Bukkit.unloadWorld(world, false)
                }
            }, 20L)
        }
        admin.sendMessage(mm("<gray>Archiv-Ansicht beendet (Run ${escape(runId)}).</gray>"))
        return true
    }

    // ------------------------------------------------------------------
    // reward items
    // ------------------------------------------------------------------

    fun rewardTeam(item: Item): Team? {
        val name = item.persistentDataContainer.get(rewardTeamKey, PersistentDataType.STRING) ?: return null
        return runCatching { Team.valueOf(name) }.getOrNull()
    }

    fun isRewardItem(item: Item): Boolean = rewardTeam(item) != null

    private fun tagRewardItem(item: Item, team: Team, runId: String) {
        item.persistentDataContainer.set(rewardTeamKey, PersistentDataType.STRING, team.name)
        item.persistentDataContainer.set(rewardRunKey, PersistentDataType.STRING, runId)
    }

    private fun resetRewardAge(item: Item) {
        try {
            NBT.modify(item) { nbt -> nbt.setInteger("Age", 0) }
        } catch (e: Exception) {
            plugin.logger.warning("Failed to reset war reward item age: ${e.message}")
        }
    }

    private fun dropRewards(run: WarRun, winner: Team, amount: Int) {
        val spot = rewardSpotLocation()
        if (spot == null || amount <= 0) {
            plugin.logger.severe("Cannot drop war reward for run ${run.id}: no reward spot location available.")
            return
        }
        val world = spot.world ?: return
        var remaining = amount
        while (remaining > 0) {
            val stackSize = minOf(remaining, 64)
            remaining -= stackSize
            val dropLocation = spot.clone().add(
                (Math.random() - 0.5) * 1.2,
                0.6 + Math.random() * 0.8,
                (Math.random() - 0.5) * 1.2,
            )
            val stack = DiamondGlow.applyGlow(ItemStack(Material.DIAMOND, stackSize))
            val item = world.dropItem(dropLocation, stack)
            item.velocity = item.velocity.clone().apply {
                x = (Math.random() - 0.5) * 0.25
                y = 0.35 + Math.random() * 0.3
                z = (Math.random() - 0.5) * 0.25
            }
            item.pickupDelay = 20
            tagRewardItem(item, winner, run.id)
            resetRewardAge(item)
            spawnRewardLabel(item, winner)
        }
        plugin.logger.info("Dropped war reward of $amount diamond(s) for ${winner.name} in '${world.name}' at ${spot.blockX}|${spot.blockZ}.")
    }

    private fun spawnRewardLabel(item: Item, team: Team): TextDisplay? {
        if (item.uniqueId in rewardLabels) return rewardLabels[item.uniqueId]?.display
        val world = item.location.world ?: return null
        val display = world.spawn(item.location.clone().add(0.0, 0.6, 0.0), TextDisplay::class.java) { textDisplay ->
            textDisplay.text(Component.text("\u23f1 \u221e", teamColor(team)))
            textDisplay.isShadowed = true
            textDisplay.isVisibleByDefault = true
            textDisplay.isPersistent = false
            textDisplay.backgroundColor = Color.fromARGB(160, 0, 0, 0)
            textDisplay.textOpacity = 230.toByte()
        }
        display.billboard = Display.Billboard.CENTER
        rewardLabels[item.uniqueId] = RewardLabel(item, display, team)
        return display
    }

    fun removeRewardLabel(item: Item) {
        rewardLabels.remove(item.uniqueId)?.display?.remove()
    }

    fun registerRewardItem(item: Item) {
        val team = rewardTeam(item) ?: return
        resetRewardAge(item)
        if (item.uniqueId !in rewardLabels) spawnRewardLabel(item, team)
    }

    private fun scanRewardItems() {
        for (world in plugin.server.worlds) {
            for (entity in world.entities) {
                if (entity is Item) registerRewardItem(entity)
            }
        }
    }

    private fun tickRewardLabels() {
        if (rewardLabels.isEmpty() && tickCounter % 5 != 0) return
        if (tickCounter % 5 == 0) scanRewardItems()
        val iterator = rewardLabels.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val label = entry.value
            if (!label.item.isValid || label.item.isDead) {
                label.display.remove()
                iterator.remove()
                continue
            }
            resetRewardAge(label.item)
            val target = label.item.location.clone().add(0.0, 0.6, 0.0)
            if (label.display.location.distanceSquared(target) > 0.0001) {
                label.display.teleport(target)
            }
        }
    }

    /** Throttled hint when a player of the wrong team tries to pick up a reward. */
    fun notifyWrongTeamPickup(player: Player, team: Team) {
        val now = System.currentTimeMillis()
        val last = pickupHints[player.uniqueId] ?: 0L
        if (now - last < 5000) return
        pickupHints[player.uniqueId] = now
        player.sendMessage(
            mm(
                "<red>Diese Belohnung kann nur von <${teamColorName(team)}>${escape(team.displayName)}</${teamColorName(team)}> aufgehoben werden!</red>",
            ),
        )
    }

    // ------------------------------------------------------------------
    // file helpers
    // ------------------------------------------------------------------

    private fun copyFolder(source: File, destination: File) {
        if (!source.exists()) throw IllegalStateException("source folder '${source.absolutePath}' does not exist")
        source.walkTopDown().forEach { file ->
            val relative = file.relativeTo(source)
            if (relative.path == "session.lock") return@forEach
            val target = File(destination, relative.path)
            if (file.isDirectory) {
                target.mkdirs()
            } else {
                target.parentFile?.mkdirs()
                file.copyTo(target, overwrite = true)
            }
        }
    }
}
