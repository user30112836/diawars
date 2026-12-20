package de.davidsw.diawars.stores

import de.davidsw.diawars.Diawars
import de.davidsw.diawars.util.SqlOp
import java.sql.Connection
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

/** The four leaderboard categories. [lessIsBetter] is only true for deaths. */
enum class LeaderboardCategory(val key: String, val label: String, val lessIsBetter: Boolean) {
    ADVANCEMENTS("advancements", "Advancements", false),
    PLAYTIME("playtime", "Spielzeit", false),
    KILLS("kills", "Gegnerkills", false),
    DEATHS("deaths", "Tode", true);

    companion object {
        fun fromKey(key: String?): LeaderboardCategory? =
            entries.firstOrNull { it.key == key?.lowercase() }

        /** Accepts the config key plus the German labels/abbreviations players and admins type. */
        fun fromInput(input: String?): LeaderboardCategory? = when (input?.lowercase()) {
            "advancements", "fortschritte", "advancement" -> ADVANCEMENTS
            "playtime", "spielzeit" -> PLAYTIME
            "kills", "kills", "gegnerkills", "gegner-kills" -> KILLS
            "deaths", "tode", "death" -> DEATHS
            else -> fromKey(input)
        }
    }
}

/** Day = calendar day, Week = Monday to Sunday, Month = the whole season (no calendar reset). */
enum class LeaderboardPeriod(val key: String, val label: String) {
    DAY("day", "Tag"),
    WEEK("week", "Woche"),
    MONTH("month", "Unbegrenzt");

    companion object {
        fun fromKey(key: String?): LeaderboardPeriod? =
            entries.firstOrNull { it.key == key?.lowercase() }

        fun fromInput(input: String?): LeaderboardPeriod? = when (input?.lowercase()) {
            "day", "tag", "daily", "taeglich", "täglich" -> DAY
            "week", "woche", "weekly", "woechentlich", "wöchentlich" -> WEEK
            "month", "monat", "monthly", "monatlich", "unbegrenzt", "unlimited" -> MONTH
            else -> fromKey(input)
        }
    }
}

/** Lifecycle of one category within one concrete period. No row means ACTIVE. */
enum class LeaderboardPeriodStatus {
    /** Admin stopped this round: it exists, but pays nothing at its deadline. */
    STOPPED,

    /** Prizes were handed out (or there was nobody to pay). */
    PAID,

    /** A stopped round reached its deadline and was closed without a payout. */
    DONE,
}

/** Epoch second of the start of [date] in the server time zone. Day buckets are keyed by this. */
private val SERVER_ZONE: ZoneId = ZoneId.systemDefault()

fun leaderboardDayStart(date: LocalDate = LocalDate.now()): Long =
    date.atStartOfDay(SERVER_ZONE).toEpochSecond()

/**
 * Leaderboard persistence (schema v15): daily counters per player/category, the
 * per-period state rows, the payout record and the season meta values. Week and
 * month standings are computed by summing day buckets, so no period ever has to
 * be "reset" — a new day/week simply starts with empty buckets.
 */
class LeaderboardStore(plugin: Diawars) : SqlStore(plugin, "leaderboards") {

    private data class StatKey(val player: UUID, val category: LeaderboardCategory, val dayStart: Long)
    private data class PeriodKey(val period: LeaderboardPeriod, val periodStart: Long, val category: LeaderboardCategory)
    private data class PayoutKey(val period: LeaderboardPeriod, val periodStart: Long, val category: LeaderboardCategory, val player: UUID)

    data class PeriodState(val status: LeaderboardPeriodStatus, val updatedAt: Long, val updatedBy: String?)
    data class PayoutRecord(
        val period: LeaderboardPeriod,
        val periodStart: Long,
        val category: LeaderboardCategory,
        val player: UUID,
        val placeRank: Int,
        val amount: Int,
        val paidAt: Long,
    )

    private val daily = mutableMapOf<StatKey, Int>()
    private val periods = mutableMapOf<PeriodKey, PeriodState>()
    private val payouts = mutableMapOf<PayoutKey, PayoutRecord>()
    private val dirtyDaily = DirtyKeys<StatKey>()
    private val dirtyPeriods = DirtyKeys<PeriodKey>()
    private val dirtyPayouts = mutableSetOf<PayoutKey>()
    private val meta = mutableMapOf<String, String>()
    private var metaDirty = false

    /** First day the feature ran; completions before this are never paid out. */
    var featureStartDayStart: Long = leaderboardDayStart()
        private set

    /** Inclusive start of the current month (season) board. */
    var seasonStartDayStart: Long = leaderboardDayStart()
        private set

    /** Inclusive end of a finished season, or null while the season still runs. */
    var seasonEndDayStart: Long? = null
        private set

    init {
        load()
        if ("feature_start" !in meta) {
            featureStartDayStart = leaderboardDayStart()
            seasonStartDayStart = featureStartDayStart
            metaDirty = true
            markDirty()
        }
    }

    // ------------------------------------------------------------------
    // Daily counters
    // ------------------------------------------------------------------

    fun add(player: UUID, category: LeaderboardCategory, dayStart: Long, delta: Int = 1) {
        if (delta == 0) return
        val key = StatKey(player, category, dayStart)
        daily[key] = (daily[key] ?: 0) + delta
        dirtyDaily.touch(key)
        markDirty()
    }

    fun getDayValue(player: UUID, category: LeaderboardCategory, dayStart: Long): Int =
        daily[StatKey(player, category, dayStart)] ?: 0

    /** Sums one category over the inclusive day-start range [fromDayStart]..[toDayStart]. */
    fun aggregate(category: LeaderboardCategory, fromDayStart: Long, toDayStart: Long): Map<UUID, Int> {
        val sums = mutableMapOf<UUID, Int>()
        for ((key, value) in daily) {
            if (key.category == category && key.dayStart in fromDayStart..toDayStart) {
                sums[key.player] = (sums[key.player] ?: 0) + value
            }
        }
        return sums
    }

    // ------------------------------------------------------------------
    // Period state / payouts / meta
    // ------------------------------------------------------------------

    fun periodState(period: LeaderboardPeriod, periodStart: Long, category: LeaderboardCategory): PeriodState? =
        periods[PeriodKey(period, periodStart, category)]

    fun setPeriodState(
        period: LeaderboardPeriod,
        periodStart: Long,
        category: LeaderboardCategory,
        status: LeaderboardPeriodStatus,
        updatedAt: Long = System.currentTimeMillis() / 1000,
        updatedBy: String? = null,
    ) {
        val key = PeriodKey(period, periodStart, category)
        periods[key] = PeriodState(status, updatedAt, updatedBy)
        dirtyPeriods.touch(key)
        markDirty()
    }

    fun recordPayouts(records: List<PayoutRecord>) {
        for (record in records) {
            val key = PayoutKey(record.period, record.periodStart, record.category, record.player)
            if (payouts.putIfAbsent(key, record) == null) {
                dirtyPayouts += key
            }
        }
        if (records.isNotEmpty()) markDirty()
    }

    fun hasPayout(period: LeaderboardPeriod, periodStart: Long, category: LeaderboardCategory, player: UUID): Boolean =
        PayoutKey(period, periodStart, category, player) in payouts

    fun setSeasonStart(dayStart: Long) {
        seasonStartDayStart = dayStart
        seasonEndDayStart = null
        metaDirty = true
        markDirty()
    }

    fun setSeasonEnd(dayStart: Long?) {
        seasonEndDayStart = dayStart
        metaDirty = true
        markDirty()
    }

    // ------------------------------------------------------------------
    // SqlStore
    // ------------------------------------------------------------------

    override fun loadFrom(connection: Connection) {
        daily.clear()
        periods.clear()
        payouts.clear()
        meta.clear()

        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT player, category, day_start, value FROM leaderboard_daily").use { rs ->
                while (rs.next()) {
                    try {
                        val category = LeaderboardCategory.fromKey(rs.getString("category")) ?: continue
                        daily[StatKey(UUID.fromString(rs.getString("player")), category, rs.getLong("day_start"))] =
                            rs.getInt("value")
                    } catch (e: Exception) {
                        plugin.logger.warning("Could not load a leaderboard_daily row: ${e.message}")
                    }
                }
            }
        }
        connection.createStatement().use { statement ->
            statement.executeQuery(
                "SELECT period_type, period_start, category, status, updated_at, updated_by FROM leaderboard_periods",
            ).use { rs ->
                while (rs.next()) {
                    try {
                        val period = LeaderboardPeriod.fromKey(rs.getString("period_type")) ?: continue
                        val category = LeaderboardCategory.fromKey(rs.getString("category")) ?: continue
                        val status = LeaderboardPeriodStatus.valueOf(rs.getString("status"))
                        periods[PeriodKey(period, rs.getLong("period_start"), category)] =
                            PeriodState(status, rs.getLong("updated_at"), rs.getString("updated_by"))
                    } catch (e: Exception) {
                        plugin.logger.warning("Could not load a leaderboard_periods row: ${e.message}")
                    }
                }
            }
        }
        connection.createStatement().use { statement ->
            statement.executeQuery(
                "SELECT period_type, period_start, category, player, place_rank, amount, paid_at FROM leaderboard_payouts",
            ).use { rs ->
                while (rs.next()) {
                    try {
                        val period = LeaderboardPeriod.fromKey(rs.getString("period_type")) ?: continue
                        val category = LeaderboardCategory.fromKey(rs.getString("category")) ?: continue
                        val record = PayoutRecord(
                            period, rs.getLong("period_start"), category,
                            UUID.fromString(rs.getString("player")), rs.getInt("place_rank"),
                            rs.getInt("amount"), rs.getLong("paid_at"),
                        )
                        payouts[PayoutKey(record.period, record.periodStart, record.category, record.player)] = record
                    } catch (e: Exception) {
                        plugin.logger.warning("Could not load a leaderboard_payouts row: ${e.message}")
                    }
                }
            }
        }
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT meta_key, value FROM leaderboard_meta").use { rs ->
                while (rs.next()) {
                    meta[rs.getString("meta_key")] = rs.getString("value")
                }
            }
        }

        meta["feature_start"]?.toLongOrNull()?.let { featureStartDayStart = it }
        meta["season_start"]?.toLongOrNull()?.let { seasonStartDayStart = it }
        meta["season_end"]?.toLongOrNull()?.let { seasonEndDayStart = it }
    }

    override fun writeTo(ops: MutableList<SqlOp>) {
        for (key in dirtyDaily.drain()) {
            val value = daily[key] ?: continue
            ops += SqlOp(
                "INSERT INTO leaderboard_daily (player, category, day_start, value) VALUES (?, ?, ?, ?) " +
                    "ON CONFLICT(player, category, day_start) DO UPDATE SET value = excluded.value",
                listOf(key.player, key.category.key, key.dayStart, value),
            )
        }
        for (key in dirtyPeriods.drain()) {
            val state = periods[key] ?: continue
            ops += SqlOp(
                "INSERT INTO leaderboard_periods (period_type, period_start, category, status, updated_at, updated_by) " +
                    "VALUES (?, ?, ?, ?, ?, ?) " +
                    "ON CONFLICT(period_type, period_start, category) DO UPDATE SET " +
                    "status = excluded.status, updated_at = excluded.updated_at, updated_by = excluded.updated_by",
                listOf(key.period.key, key.periodStart, key.category.key, state.status.name, state.updatedAt, state.updatedBy),
            )
        }
        if (dirtyPayouts.isNotEmpty()) {
            val drained = dirtyPayouts.toSet()
            dirtyPayouts.clear()
            for (key in drained) {
                val record = payouts[key] ?: continue
                ops += SqlOp(
                    "INSERT INTO leaderboard_payouts (period_type, period_start, category, player, place_rank, amount, paid_at) " +
                        "VALUES (?, ?, ?, ?, ?, ?, ?) ON CONFLICT(period_type, period_start, category, player) DO NOTHING",
                    listOf(record.period.key, record.periodStart, record.category.key, record.player, record.placeRank, record.amount, record.paidAt),
                )
            }
        }
        if (metaDirty) {
            metaDirty = false
            fun put(key: String, value: Long) {
                ops += SqlOp(
                    "INSERT INTO leaderboard_meta (meta_key, value) VALUES (?, ?) " +
                        "ON CONFLICT(meta_key) DO UPDATE SET value = excluded.value",
                    listOf(key, value.toString()),
                )
            }
            put("feature_start", featureStartDayStart)
            put("season_start", seasonStartDayStart)
            val end = seasonEndDayStart
            if (end == null) {
                ops += SqlOp("DELETE FROM leaderboard_meta WHERE meta_key = ?", listOf("season_end"))
            } else {
                put("season_end", end)
            }
        }
    }
}
