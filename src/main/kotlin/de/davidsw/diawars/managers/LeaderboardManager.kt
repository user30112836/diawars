package de.davidsw.diawars.managers

import de.davidsw.diawars.Diawars
import de.davidsw.diawars.stores.LeaderboardCategory
import de.davidsw.diawars.stores.LeaderboardPeriod
import de.davidsw.diawars.stores.LeaderboardPeriodStatus
import de.davidsw.diawars.stores.LeaderboardStore
import de.davidsw.diawars.stores.PlaytimeCategory
import de.davidsw.diawars.stores.leaderboardDayStart
import de.davidsw.diawars.util.ConfigFiles
import de.davidsw.diawars.util.MiniMessageHelper.escape
import de.davidsw.diawars.util.MiniMessageHelper.mm
import de.davidsw.diawars.util.PlayerNameCache
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.entity.Player
import java.io.File
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.TemporalAdjusters
import java.util.UUID

/**
 * Leaderboards: daily counters (see [LeaderboardStore]) summed into day, week
 * (Monday-Sunday) and season ("month") standings. Day and week rounds pay out
 * automatically at their deadline; an admin can stop a running round, which
 * then closes without any payout at the deadline and the next round starts
 * normally. The month board never resets on its own — an admin finishes it
 * (payout) and may then start a new season.
 *
 * Eligibility: a score of at least 1 is required everywhere (for deaths that
 * means the playtime minimum below, since 0 deaths can still win). Tied
 * players share the better place's prize; the next place is skipped
 * (competition ranking 1, 1, 3).
 */
class LeaderboardManager(private val plugin: Diawars) {

    data class Standing(val player: UUID, val place: Int, val value: Int)

    enum class PayoutOutcome { PAID, CANCELLED, ALREADY_DONE, STOPPED, EMPTY }

    private val store: LeaderboardStore get() = plugin.store.leaderboardStore

    private val configFile: File get() = ConfigFiles.resolve(plugin, CONFIG_FILE)
    private var yaml: YamlConfiguration = YamlConfiguration.loadConfiguration(configFile)

    /** prizes[category][period] = amounts for places 1..3. */
    private val prizes = mutableMapOf<Pair<LeaderboardCategory, LeaderboardPeriod>, IntArray>()
    private val deathsMinPlaytimeSeconds = mutableMapOf<LeaderboardPeriod, Long>()

    private var taskId = -1

    init {
        loadConfig()
    }

    // ------------------------------------------------------------------
    // Config (leaderboards.yml)
    // ------------------------------------------------------------------

    fun loadConfig() {
        yaml = YamlConfiguration.loadConfiguration(configFile)
        prizes.clear()
        for (category in LeaderboardCategory.entries) {
            for (period in LeaderboardPeriod.entries) {
                val defaults = DEFAULT_PRIZES.getValue(category to period)
                prizes[category to period] = IntArray(3) { place ->
                    yaml.getInt("prizes.${category.key}.${period.key}.${place + 1}", defaults[place])
                        .coerceAtLeast(0)
                }
            }
        }
        deathsMinPlaytimeSeconds.clear()
        for (period in LeaderboardPeriod.entries) {
            val fallback = DEFAULT_DEATHS_MIN_PLAYTIME_SECONDS.getValue(period)
            deathsMinPlaytimeSeconds[period] =
                yaml.getLong("deaths-min-playtime-seconds.${period.key}", fallback).coerceAtLeast(0)
        }
    }

    fun prize(category: LeaderboardCategory, period: LeaderboardPeriod, place: Int): Int =
        prizes[category to period]?.getOrNull(place - 1) ?: 0

    fun prizes(category: LeaderboardCategory, period: LeaderboardPeriod): List<Int> =
        prizes[category to period]?.toList() ?: listOf(0, 0, 0)

    fun deathsMinPlaytimeSeconds(period: LeaderboardPeriod): Long =
        deathsMinPlaytimeSeconds[period] ?: 0L

    fun setPrize(category: LeaderboardCategory, period: LeaderboardPeriod, place: Int, amount: Int) {
        yaml.set("prizes.${category.key}.${period.key}.$place", amount.coerceAtLeast(0))
        saveConfig()
        loadConfig()
    }

    fun setPrizes(category: LeaderboardCategory, period: LeaderboardPeriod, amounts: List<Int>) {
        amounts.take(3).forEachIndexed { index, amount ->
            yaml.set("prizes.${category.key}.${period.key}.${index + 1}", amount.coerceAtLeast(0))
        }
        saveConfig()
        loadConfig()
    }

    private fun saveConfig() {
        try {
            yaml.save(configFile)
        } catch (e: Exception) {
            plugin.logger.severe("Could not save $CONFIG_FILE: ${e.message}")
        }
    }

    // ------------------------------------------------------------------
    // Periods and deadlines (server time zone)
    // ------------------------------------------------------------------

    fun today(): LocalDate = LocalDate.now()

    fun dayStartOf(date: LocalDate): Long = leaderboardDayStart(date)

    fun dateOfDayStart(dayStart: Long): LocalDate =
        Instant.ofEpochSecond(dayStart).atZone(SERVER_ZONE).toLocalDate()

    fun weekStartDate(date: LocalDate): LocalDate =
        date.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))

    /** The day-start epoch second identifying the period that contains [date]. */
    fun periodStart(period: LeaderboardPeriod, date: LocalDate = today()): Long = when (period) {
        LeaderboardPeriod.DAY -> dayStartOf(date)
        LeaderboardPeriod.WEEK -> dayStartOf(weekStartDate(date))
        LeaderboardPeriod.MONTH -> store.seasonStartDayStart
    }

    fun currentPeriodStart(period: LeaderboardPeriod): Long = periodStart(period)

    /**
     * Inclusive day-start range summed for this period. The month board is the
     * season: from its start until today, or until its finishing day once an
     * admin ended it (later days then belong to the next day/week boards only).
     */
    fun periodRange(period: LeaderboardPeriod, periodStart: Long): Pair<Long, Long> = when (period) {
        LeaderboardPeriod.DAY -> periodStart to periodStart
        LeaderboardPeriod.WEEK -> periodStart to dayStartOf(dateOfDayStart(periodStart).plusDays(6))
        LeaderboardPeriod.MONTH -> {
            val end = if (periodStart == store.seasonStartDayStart) {
                store.seasonEndDayStart ?: dayStartOf(today())
            } else {
                periodStart
            }
            periodStart to end
        }
    }

    /** Epoch second at which this period ends, or 0 for the month (ends only manually). */
    fun deadlineEpochSeconds(period: LeaderboardPeriod, periodStart: Long): Long = when (period) {
        LeaderboardPeriod.DAY -> dayStartOf(dateOfDayStart(periodStart).plusDays(1))
        LeaderboardPeriod.WEEK -> dayStartOf(dateOfDayStart(periodStart).plusDays(7))
        LeaderboardPeriod.MONTH -> 0L
    }

    fun formatDate(dayStart: Long): String =
        DATE_FORMAT.format(dateOfDayStart(dayStart))

    fun formatDateTime(epochSeconds: Long): String =
        DATE_TIME_FORMAT.format(Instant.ofEpochSecond(epochSeconds).atZone(SERVER_ZONE))

    fun deadlineLabel(period: LeaderboardPeriod, periodStart: Long): String {
        val deadline = deadlineEpochSeconds(period, periodStart)
        return if (deadline > 0L) formatDateTime(deadline) else "manuell durch einen Admin"
    }

    fun periodLabel(period: LeaderboardPeriod, periodStart: Long): String = when (period) {
        LeaderboardPeriod.DAY -> formatDate(periodStart)
        LeaderboardPeriod.WEEK -> {
            val end = dateOfDayStart(periodStart).plusDays(6)
            "${formatDate(periodStart)} - ${DATE_FORMAT.format(end)}"
        }
        LeaderboardPeriod.MONTH -> "ab ${formatDate(periodStart)}"
    }

    fun periodStatus(period: LeaderboardPeriod, periodStart: Long, category: LeaderboardCategory): LeaderboardPeriodStatus? =
        store.periodState(period, periodStart, category)?.status

    fun isRunning(period: LeaderboardPeriod, periodStart: Long, category: LeaderboardCategory): Boolean =
        periodStatus(period, periodStart, category) == null

    // ------------------------------------------------------------------
    // Standings
    // ------------------------------------------------------------------

    /**
     * Ranked, eligible standings for one category/period. Deaths ranks ascending
     * and only counts players whose (AFK-free) playtime in the same period reaches
     * the configured minimum; every other category needs a value of at least 1.
     */
    fun standings(period: LeaderboardPeriod, periodStart: Long, category: LeaderboardCategory): List<Standing> {
        val (from, to) = periodRange(period, periodStart)
        if (category == LeaderboardCategory.DEATHS) {
            val playtime = store.aggregate(LeaderboardCategory.PLAYTIME, from, to)
            val deaths = store.aggregate(category, from, to)
            val minimum = deathsMinPlaytimeSeconds(period)
            val eligible = playtime.entries
                .filter { it.value >= minimum }
                .map { it.key to (deaths[it.key] ?: 0) }
                .sortedWith(
                    compareBy<Pair<UUID, Int>> { it.second }
                        .thenByDescending { playtime[it.first] ?: 0 }
                        .thenBy { playerName(it.first).lowercase() },
                )
            return withCompetitionRanks(eligible)
        }
        val values = store.aggregate(category, from, to)
            .entries
            .filter { it.value >= 1 }
            .map { it.key to it.value }
            .sortedWith(
                compareByDescending<Pair<UUID, Int>> { it.second }
                    .thenBy { playerName(it.first).lowercase() },
            )
        return withCompetitionRanks(values)
    }

    private fun withCompetitionRanks(sorted: List<Pair<UUID, Int>>): List<Standing> {
        val result = ArrayList<Standing>(sorted.size)
        var previousValue: Int? = null
        var previousPlace = 0
        sorted.forEachIndexed { index, (player, value) ->
            val place = if (previousValue == value) previousPlace else index + 1
            result += Standing(player, place, value)
            previousValue = value
            previousPlace = place
        }
        return result
    }

    fun myStanding(period: LeaderboardPeriod, periodStart: Long, category: LeaderboardCategory, player: UUID): Standing? =
        standings(period, periodStart, category).firstOrNull { it.player == player }

    fun valueOf(period: LeaderboardPeriod, periodStart: Long, category: LeaderboardCategory, player: UUID): Int {
        val (from, to) = periodRange(period, periodStart)
        if (category == LeaderboardCategory.DEATHS) {
            return store.aggregate(category, from, to)[player] ?: 0
        }
        return store.aggregate(category, from, to)[player] ?: 0
    }

    fun formatValue(category: LeaderboardCategory, value: Int): String =
        if (category == LeaderboardCategory.PLAYTIME) {
            formatDurationCompact(value.toLong())
        } else {
            value.toString()
        }

    /** Compact duration ("5h", "1h 30m", "45s"): zero components are omitted entirely. */
    fun formatDurationCompact(totalSeconds: Long): String {
        val seconds = totalSeconds.coerceAtLeast(0)
        val parts = mutableListOf<String>()
        val days = seconds / 86_400
        val hours = (seconds % 86_400) / 3_600
        val minutes = (seconds % 3_600) / 60
        val rest = seconds % 60
        if (days > 0) parts += "${days}d"
        if (hours > 0) parts += "${hours}h"
        if (minutes > 0) parts += "${minutes}m"
        if (rest > 0 || parts.isEmpty()) parts += "${rest}s"
        return parts.joinToString(" ")
    }

    fun playerName(player: UUID): String = PlayerNameCache.nameOf(player)

    fun hintText(category: LeaderboardCategory): String = when (category) {
        LeaderboardCategory.ADVANCEMENTS ->
            "Mehr ist besser · Nur Hauptwelt – Fortschritte in Lobby/Events werden widerrufen"
        LeaderboardCategory.PLAYTIME ->
            "Mehr ist besser · Nur aktive Zeit ohne AFK"
        LeaderboardCategory.KILLS ->
            "Mehr ist besser · Nur Hauptwelt, nur Gegnerkills"
        LeaderboardCategory.DEATHS ->
            "Weniger ist besser · Nur Hauptwelt"
    }

    // ------------------------------------------------------------------
    // Counting (called from LeaderboardListener and the playtime tick)
    // ------------------------------------------------------------------

    fun isMainWorld(player: Player): Boolean =
        plugin.playtimeManager.categoryFor(player.world.name) == PlaytimeCategory.MAIN

    private fun addStat(player: UUID, category: LeaderboardCategory, dayStart: Long = dayStartOf(today()), delta: Int = 1) {
        store.add(player, category, dayStart, delta)
    }

    /** One finished advancement. Recipe unlocks are neither counted nor revoked. */
    fun handleAdvancement(player: Player, advancement: org.bukkit.advancement.Advancement) {
        if (advancement.key.toString().contains(":recipes/")) return
        if (!isMainWorld(player)) {
            // Outside the main world advancements do not count and are revoked,
            // so they can only be earned (and counted) in the main world.
            plugin.server.scheduler.runTask(plugin, Runnable {
                if (!player.isOnline) return@Runnable
                try {
                    val progress = player.getAdvancementProgress(advancement)
                    progress.awardedCriteria.toList().forEach { criteria ->
                        try {
                            progress.revokeCriteria(criteria)
                        } catch (_: Exception) {
                        }
                    }
                } catch (_: Exception) {
                }
            })
            return
        }
        addStat(player.uniqueId, LeaderboardCategory.ADVANCEMENTS)
    }

    fun handleDeath(victim: Player, killer: Player?) {
        if (!isMainWorld(victim)) return
        addStat(victim.uniqueId, LeaderboardCategory.DEATHS)
        val attacker = killer ?: return
        if (attacker.uniqueId == victim.uniqueId) return
        if (!isMainWorld(attacker)) return
        if (plugin.eventManager.getSession(attacker.uniqueId) != null) return
        if (plugin.teamManager.arePlayersInSameTeam(attacker.uniqueId, victim.uniqueId)) return
        if (!plugin.store.pvpStatusStore.isPvPEnabled(attacker.uniqueId)) return
        if (!plugin.store.pvpStatusStore.isPvPEnabled(victim.uniqueId)) return
        addStat(attacker.uniqueId, LeaderboardCategory.KILLS)
    }

    // ------------------------------------------------------------------
    // Scheduler: AFK-free playtime + automatic payouts at period ends
    // ------------------------------------------------------------------

    fun start() {
        stop()
        taskId = plugin.server.scheduler.runTaskTimer(plugin, Runnable { tick() }, 20L, 20L).taskId
    }

    fun stop() {
        if (taskId != -1) {
            plugin.server.scheduler.cancelTask(taskId)
            taskId = -1
        }
    }

    private fun tick() {
        val todayStart = dayStartOf(today())
        for (player in plugin.server.onlinePlayers) {
            if (!plugin.afkManager.isAfk(player.uniqueId)) {
                store.add(player.uniqueId, LeaderboardCategory.PLAYTIME, todayStart, 1)
            }
        }
        checkBoundaries()
    }

    /**
     * Pays out (or cancels) the rounds that ended most recently. Checking the
     * previous day/week every tick makes this self-healing: a server that was
     * down over midnight pays the missed round on its next start, and the
     * persisted period state guarantees a round is never paid twice.
     */
    private fun checkBoundaries() {
        val previousDay = dayStartOf(today().minusDays(1))
        if (previousDay >= store.featureStartDayStart) {
            for (category in LeaderboardCategory.entries) {
                completePeriod(LeaderboardPeriod.DAY, previousDay, category)
            }
        }
        val previousWeek = dayStartOf(weekStartDate(today()).minusDays(7))
        // The previous week is fully over by construction; it counts if the
        // feature already ran during it (its deadline is after the feature start).
        val previousWeekDeadline = dayStartOf(dateOfDayStart(previousWeek).plusDays(7))
        if (previousWeekDeadline > store.featureStartDayStart) {
            for (category in LeaderboardCategory.entries) {
                completePeriod(LeaderboardPeriod.WEEK, previousWeek, category)
            }
        }
    }

    /** Closes a finished round: pays it out, or marks a stopped round DONE without paying. */
    private fun completePeriod(period: LeaderboardPeriod, periodStart: Long, category: LeaderboardCategory) {
        when (periodStatus(period, periodStart, category)) {
            LeaderboardPeriodStatus.PAID, LeaderboardPeriodStatus.DONE -> return
            LeaderboardPeriodStatus.STOPPED -> {
                store.setPeriodState(period, periodStart, category, LeaderboardPeriodStatus.DONE, updatedBy = "system")
                store.flushNow()
                plugin.logger.info(
                    "Leaderboard ${category.key}/${period.key} from ${formatDate(periodStart)} was stopped; closed without payout.",
                )
                announceCancelled(period, periodStart, category)
            }
            null -> payout(period, periodStart, category, updatedBy = "system")
        }
    }

    // ------------------------------------------------------------------
    // Payouts, stopping, season handling (admin commands / GUI)
    // ------------------------------------------------------------------

    /**
     * Hands out the prizes for one round. Payout rows and the PAID state are
     * flushed to SQLite *before* any diamond moves, so a crash can lose a prize
     * (recorded winner with full inventory goes to the pending rewards queue,
     * which is durable too) but can never pay a round twice.
     */
    fun payout(
        period: LeaderboardPeriod,
        periodStart: Long,
        category: LeaderboardCategory,
        updatedBy: String? = null,
    ): PayoutOutcome {
        when (periodStatus(period, periodStart, category)) {
            LeaderboardPeriodStatus.PAID, LeaderboardPeriodStatus.DONE -> return PayoutOutcome.ALREADY_DONE
            LeaderboardPeriodStatus.STOPPED -> return PayoutOutcome.STOPPED
            null -> Unit
        }
        val winners = standings(period, periodStart, category)
            .filter { it.place in 1..3 }
            .mapNotNull { standing ->
                val amount = prize(category, period, standing.place)
                if (amount <= 0) null else standing to amount
            }
        if (winners.isEmpty()) {
            store.setPeriodState(period, periodStart, category, LeaderboardPeriodStatus.PAID, updatedBy = updatedBy)
            store.flushNow()
            return PayoutOutcome.EMPTY
        }
        val now = System.currentTimeMillis() / 1000
        store.recordPayouts(winners.map { (standing, amount) ->
            LeaderboardStore.PayoutRecord(period, periodStart, category, standing.player, standing.place, amount, now)
        })
        store.setPeriodState(period, periodStart, category, LeaderboardPeriodStatus.PAID, updatedBy = updatedBy)
        store.flushNow()
        for ((standing, amount) in winners) {
            plugin.rewardManager.grantDiamondReward(standing.player, amount)
        }
        announceWinners(period, periodStart, category, winners)
        return PayoutOutcome.PAID
    }

    /** Stops the currently running round(s): no payout at the deadline, next round restarts normally. */
    fun stopCurrent(period: LeaderboardPeriod, categories: List<LeaderboardCategory>, by: String?): List<LeaderboardCategory> {
        val start = currentPeriodStart(period)
        val stopped = mutableListOf<LeaderboardCategory>()
        for (category in categories) {
            val status = periodStatus(period, start, category)
            if (status == LeaderboardPeriodStatus.PAID || status == LeaderboardPeriodStatus.DONE) continue
            store.setPeriodState(period, start, category, LeaderboardPeriodStatus.STOPPED, updatedBy = by)
            stopped += category
        }
        if (stopped.isNotEmpty()) store.flushNow()
        return stopped
    }

    /**
     * Ends the month (season) board now: stopped categories close without a
     * payout, running ones are paid out. The season stays visible as the final
     * standings until an admin starts a new season.
     */
    fun finishMonth(by: String?): PayoutOutcome {
        val start = store.seasonStartDayStart
        if (store.seasonEndDayStart != null) return PayoutOutcome.ALREADY_DONE
        val statuses = LeaderboardCategory.entries.map { periodStatus(LeaderboardPeriod.MONTH, start, it) }
        if (LeaderboardCategory.entries.all { category ->
                val status = periodStatus(LeaderboardPeriod.MONTH, start, category)
                status == LeaderboardPeriodStatus.PAID || status == LeaderboardPeriodStatus.DONE
            }
        ) {
            // Every category was already paid out individually (paynow): only
            // the season end date is still missing to freeze the final standings.
            store.setSeasonEnd(dayStartOf(today()))
            store.flushNow()
            return PayoutOutcome.ALREADY_DONE
        }
        store.setSeasonEnd(dayStartOf(today()))
        store.flushNow()
        for (category in LeaderboardCategory.entries) {
            if (periodStatus(LeaderboardPeriod.MONTH, start, category) == LeaderboardPeriodStatus.STOPPED) {
                store.setPeriodState(LeaderboardPeriod.MONTH, start, category, LeaderboardPeriodStatus.DONE, updatedBy = by)
            } else {
                payout(LeaderboardPeriod.MONTH, start, category, updatedBy = by)
            }
        }
        store.flushNow()
        return if (statuses.any { it == LeaderboardPeriodStatus.STOPPED }) PayoutOutcome.CANCELLED else PayoutOutcome.PAID
    }

    fun monthFinished(): Boolean {
        if (store.seasonEndDayStart != null) return true
        val start = store.seasonStartDayStart
        return LeaderboardCategory.entries.all { category ->
            val status = periodStatus(LeaderboardPeriod.MONTH, start, category)
            status == LeaderboardPeriodStatus.PAID || status == LeaderboardPeriodStatus.DONE
        }
    }

    /** Starts a fresh month board. Only possible once the current season is finished. */
    fun newSeason(by: String?): Boolean {
        if (!monthFinished()) return false
        store.setSeasonStart(dayStartOf(today()))
        store.flushNow()
        plugin.logger.info("Leaderboard season restarted by ${by ?: "system"}.")
        return true
    }

    private fun announceWinners(
        period: LeaderboardPeriod,
        periodStart: Long,
        category: LeaderboardCategory,
        winners: List<Pair<Standing, Int>>,
    ) {
        val lines = winners.joinToString("\n") { (standing, amount) ->
            "<gray>Platz ${standing.place}:</gray> <white>${escape(playerName(standing.player))}</white> " +
                "<gray>–</gray> <aqua>$amount Diamanten</aqua>"
        }
        val message = mm(
            "<gold><bold>Bestenliste ${escape(category.label)} (${escape(period.label)})</bold></gold> " +
                "<gray>${escape(periodLabel(period, periodStart))} – Preise wurden vergeben:</gray>\n$lines",
        )
        for (player in plugin.server.onlinePlayers) {
            player.sendMessage(message)
        }
    }

    private fun announceCancelled(period: LeaderboardPeriod, periodStart: Long, category: LeaderboardCategory) {
        val message = mm(
            "<red><bold>Bestenliste ${escape(category.label)} (${escape(period.label)})</bold></red> " +
                "<gray>${escape(periodLabel(period, periodStart))} wurde abgebrochen – keine Preise für diese Runde.</gray>",
        )
        for (player in plugin.server.onlinePlayers) {
            player.sendMessage(message)
        }
    }

    companion object {
        private val SERVER_ZONE: ZoneId = ZoneId.systemDefault()
        const val CONFIG_FILE = "leaderboards.yml"

        private val DATE_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("dd.MM.yyyy")
        private val DATE_TIME_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm")

        private val DEFAULT_PRIZES: Map<Pair<LeaderboardCategory, LeaderboardPeriod>, IntArray> = mapOf(
            (LeaderboardCategory.ADVANCEMENTS to LeaderboardPeriod.DAY) to intArrayOf(10, 5, 2),
            (LeaderboardCategory.ADVANCEMENTS to LeaderboardPeriod.WEEK) to intArrayOf(20, 10, 5),
            (LeaderboardCategory.ADVANCEMENTS to LeaderboardPeriod.MONTH) to intArrayOf(70, 50, 30),
            (LeaderboardCategory.PLAYTIME to LeaderboardPeriod.DAY) to intArrayOf(5, 3, 2),
            (LeaderboardCategory.PLAYTIME to LeaderboardPeriod.WEEK) to intArrayOf(15, 10, 5),
            (LeaderboardCategory.PLAYTIME to LeaderboardPeriod.MONTH) to intArrayOf(75, 50, 20),
            (LeaderboardCategory.KILLS to LeaderboardPeriod.DAY) to intArrayOf(10, 3, 2),
            (LeaderboardCategory.KILLS to LeaderboardPeriod.WEEK) to intArrayOf(25, 10, 5),
            (LeaderboardCategory.KILLS to LeaderboardPeriod.MONTH) to intArrayOf(100, 20, 5),
            (LeaderboardCategory.DEATHS to LeaderboardPeriod.DAY) to intArrayOf(5, 2, 1),
            (LeaderboardCategory.DEATHS to LeaderboardPeriod.WEEK) to intArrayOf(15, 10, 5),
            (LeaderboardCategory.DEATHS to LeaderboardPeriod.MONTH) to intArrayOf(60, 40, 20),
        )

        private val DEFAULT_DEATHS_MIN_PLAYTIME_SECONDS: Map<LeaderboardPeriod, Long> = mapOf(
            LeaderboardPeriod.DAY to 3600L,
            LeaderboardPeriod.WEEK to 18000L,
            LeaderboardPeriod.MONTH to 54000L,
        )
    }
}
