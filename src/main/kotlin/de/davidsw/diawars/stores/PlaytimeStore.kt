package de.davidsw.diawars.stores

import de.davidsw.diawars.Diawars
import de.davidsw.diawars.util.SqlOp
import java.sql.Connection
import java.util.UUID

enum class PlaytimeCategory(val label: String) {
    MAIN("Hauptwelt"),
    LOBBY("Lobby"),
    EVENT("Event-Welt");

    companion object {
        fun of(raw: String?): PlaytimeCategory? = entries.firstOrNull { it.name == raw }
    }
}

enum class PlaytimeMode(val label: String) {
    BUILDING("Bauen"),
    PLAYING("Spielen");

    companion object {
        fun of(raw: String?): PlaytimeMode? = entries.firstOrNull { it.name == raw }
    }
}

data class PlaytimeLogin(
    val player: UUID,
    val startedAt: Long,
    val endedAt: Long,
    val durationMs: Long,
)

data class PlaytimeSegment(
    val player: UUID,
    val loginAt: Long,
    val category: PlaytimeCategory,
    val mode: PlaytimeMode,
    val world: String,
    val startedAt: Long,
    val endedAt: Long,
    val durationMs: Long,
)

data class PlaytimeOnlineSample(val sampledAt: Long, val onlineCount: Int)

data class PlaytimeTopEntry(
    val player: UUID,
    val value: Long,
    val detail: String? = null,
)

data class PlaytimeWorldTotal(
    val world: String,
    val category: PlaytimeCategory,
    val mode: PlaytimeMode,
    val totalMs: Long,
)

class PlaytimeStore(plugin: Diawars) : SqlStore(plugin, "playtime") {
    private class PendingLogin(val player: UUID, val startedAt: Long, val endedAt: Long, val durationMs: Long)
    private class PendingSegment(
        val player: UUID,
        val loginAt: Long,
        val category: PlaytimeCategory,
        val mode: PlaytimeMode,
        val world: String,
        val startedAt: Long,
        val endedAt: Long,
        val durationMs: Long,
    )
    private class PendingSample(val sampledAt: Long, val onlineCount: Int)

    private val totals = mutableMapOf<UUID, EnumMapTotal>()
    private val dirtyTotals = DirtyKeys<UUID>()
    private val pendingLogins = ArrayDeque<PendingLogin>()
    private val pendingSegments = ArrayDeque<PendingSegment>()
    private val pendingSamples = ArrayDeque<PendingSample>()
    private var drainedSincePrune = 0

    init {
        load()
    }

    private class EnumMapTotal {
        val byCategoryAndMode: MutableMap<PlaytimeCategory, MutableMap<PlaytimeMode, Long>> =
            PlaytimeCategory.entries.associateWithTo(mutableMapOf()) {
                PlaytimeMode.entries.associateWithTo(mutableMapOf()) { 0L }
            }
    }

    private fun totalsFor(player: UUID): MutableMap<PlaytimeCategory, MutableMap<PlaytimeMode, Long>> =
        totals.getOrPut(player) { EnumMapTotal() }.byCategoryAndMode

    fun getTotalMs(player: UUID): Long =
        totals[player]?.byCategoryAndMode?.values?.sumOf { byMode -> byMode.values.sum() } ?: 0L

    fun getTotalMs(player: UUID, category: PlaytimeCategory): Long =
        totals[player]?.byCategoryAndMode?.get(category)?.values?.sum() ?: 0L

    fun getTotalMs(player: UUID, category: PlaytimeCategory, mode: PlaytimeMode): Long =
        totals[player]?.byCategoryAndMode?.get(category)?.get(mode) ?: 0L

    fun getTotalMs(player: UUID, mode: PlaytimeMode): Long =
        totals[player]?.byCategoryAndMode?.values?.sumOf { it[mode] ?: 0L } ?: 0L

    fun getTotals(player: UUID): Map<PlaytimeCategory, Long> =
        PlaytimeCategory.entries.associateWith { getTotalMs(player, it) }

    fun getTotalsByMode(player: UUID): Map<PlaytimeMode, Long> =
        PlaytimeMode.entries.associateWith { getTotalMs(player, it) }

    fun getTotalsDetailed(player: UUID): Map<PlaytimeCategory, Map<PlaytimeMode, Long>> =
        PlaytimeCategory.entries.associateWith { cat ->
            PlaytimeMode.entries.associateWith { mode -> getTotalMs(player, cat, mode) }
        }

    /** Adds [deltaMs] to the player's category/mode total and marks it dirty. */
    fun addDuration(player: UUID, category: PlaytimeCategory, mode: PlaytimeMode, deltaMs: Long) {
        if (deltaMs <= 0L) return
        val byCategory = totalsFor(player)
        val byMode = byCategory.getOrPut(category) { PlaytimeMode.entries.associateWithTo(mutableMapOf()) { 0L } }
        byMode[mode] = (byMode[mode] ?: 0L) + deltaMs
        dirtyTotals.touch(player)
        markDirty()
    }

    fun queueLogin(player: UUID, startedAt: Long, endedAt: Long, durationMs: Long) {
        if (durationMs < 0L) return
        synchronized(pendingLogins) {
            pendingLogins.addLast(PendingLogin(player, startedAt, endedAt, durationMs))
        }
        markDirty()
    }

    fun queueSegment(
        player: UUID,
        loginAt: Long,
        category: PlaytimeCategory,
        mode: PlaytimeMode,
        world: String,
        startedAt: Long,
        endedAt: Long,
        durationMs: Long,
    ) {
        if (durationMs < 0L) return
        synchronized(pendingSegments) {
            pendingSegments.addLast(PendingSegment(player, loginAt, category, mode, world, startedAt, endedAt, durationMs))
        }
        markDirty()
    }

    fun queueSample(sampledAt: Long, onlineCount: Int) {
        synchronized(pendingSamples) {
            pendingSamples.addLast(PendingSample(sampledAt, onlineCount.coerceAtLeast(0)))
        }
        markDirty()
    }

    fun getRecentLogins(player: UUID, limit: Int = 10): List<PlaytimeLogin> {
        val cap = limit.coerceIn(1, 100)
        return try {
            db.read { connection ->
                connection.prepareStatement(
                    "SELECT player, started_at, ended_at, duration_ms FROM playtime_logins " +
                        "WHERE player = ? ORDER BY started_at DESC LIMIT ?",
                ).use { statement ->
                    statement.setString(1, player.toString())
                    statement.setInt(2, cap)
                    statement.executeQuery().use { rs ->
                        val out = mutableListOf<PlaytimeLogin>()
                        while (rs.next()) {
                            out += PlaytimeLogin(
                                player = UUID.fromString(rs.getString("player")),
                                startedAt = rs.getLong("started_at"),
                                endedAt = rs.getLong("ended_at"),
                                durationMs = rs.getLong("duration_ms"),
                            )
                        }
                        out
                    }
                }
            }
        } catch (e: Exception) {
            plugin.logger.severe("Could not read playtime logins for $player: ${e.message}")
            emptyList()
        }
    }

    fun getLongestLogin(player: UUID): PlaytimeLogin? {
        return try {
            db.read { connection ->
                connection.prepareStatement(
                    "SELECT player, started_at, ended_at, duration_ms FROM playtime_logins " +
                        "WHERE player = ? ORDER BY duration_ms DESC LIMIT 1",
                ).use { statement ->
                    statement.setString(1, player.toString())
                    statement.executeQuery().use { rs ->
                        if (!rs.next()) null else PlaytimeLogin(
                            player = UUID.fromString(rs.getString("player")),
                            startedAt = rs.getLong("started_at"),
                            endedAt = rs.getLong("ended_at"),
                            durationMs = rs.getLong("duration_ms"),
                        )
                    }
                }
            }
        } catch (e: Exception) {
            plugin.logger.severe("Could not read longest playtime login for $player: ${e.message}")
            null
        }
    }

    fun getLastLogin(player: UUID): PlaytimeLogin? = getRecentLogins(player, 1).firstOrNull()

    fun getSegmentsForLogin(player: UUID, loginAt: Long): List<PlaytimeSegment> {
        return try {
            db.read { connection ->
                connection.prepareStatement(
                    "SELECT player, login_at, category, mode, world, started_at, ended_at, duration_ms " +
                        "FROM playtime_segments WHERE player = ? AND login_at = ? ORDER BY started_at ASC",
                ).use { statement ->
                    statement.setString(1, player.toString())
                    statement.setLong(2, loginAt)
                    statement.executeQuery().use { rs ->
                        val out = mutableListOf<PlaytimeSegment>()
                        while (rs.next()) {
                            val category = PlaytimeCategory.of(rs.getString("category")) ?: continue
                            val mode = PlaytimeMode.of(rs.getString("mode")) ?: PlaytimeMode.PLAYING
                            out += PlaytimeSegment(
                                player = UUID.fromString(rs.getString("player")),
                                loginAt = rs.getLong("login_at"),
                                category = category,
                                mode = mode,
                                world = rs.getString("world"),
                                startedAt = rs.getLong("started_at"),
                                endedAt = rs.getLong("ended_at"),
                                durationMs = rs.getLong("duration_ms"),
                            )
                        }
                        out
                    }
                }
            }
        } catch (e: Exception) {
            plugin.logger.severe("Could not read playtime segments for $player/$loginAt: ${e.message}")
            emptyList()
        }
    }

    fun getWorldTotals(player: UUID): List<PlaytimeWorldTotal> {
        return try {
            db.read { connection ->
                connection.prepareStatement(
                    "SELECT world, category, mode, SUM(duration_ms) AS total_ms FROM playtime_segments " +
                        "WHERE player = ? GROUP BY world, category, mode ORDER BY total_ms DESC",
                ).use { statement ->
                    statement.setString(1, player.toString())
                    statement.executeQuery().use { rs ->
                        val out = mutableListOf<PlaytimeWorldTotal>()
                        while (rs.next()) {
                            val category = PlaytimeCategory.of(rs.getString("category")) ?: continue
                            val mode = PlaytimeMode.of(rs.getString("mode")) ?: PlaytimeMode.PLAYING
                            out += PlaytimeWorldTotal(
                                world = rs.getString("world"),
                                category = category,
                                mode = mode,
                                totalMs = rs.getLong("total_ms"),
                            )
                        }
                        out
                    }
                }
            }
        } catch (e: Exception) {
            plugin.logger.severe("Could not read playtime world totals for $player: ${e.message}")
            emptyList()
        }
    }

    fun getOnlineSamples(sinceMillis: Long, limit: Int = 500): List<PlaytimeOnlineSample> {
        val cap = limit.coerceIn(1, 5000)
        return try {
            db.read { connection ->
                connection.prepareStatement(
                    "SELECT sampled_at, online_count FROM playtime_online_samples " +
                        "WHERE sampled_at >= ? ORDER BY sampled_at ASC LIMIT ?",
                ).use { statement ->
                    statement.setLong(1, sinceMillis)
                    statement.setInt(2, cap)
                    statement.executeQuery().use { rs ->
                        val out = mutableListOf<PlaytimeOnlineSample>()
                        while (rs.next()) {
                            out += PlaytimeOnlineSample(
                                sampledAt = rs.getLong("sampled_at"),
                                onlineCount = rs.getInt("online_count"),
                            )
                        }
                        out
                    }
                }
            }
        } catch (e: Exception) {
            plugin.logger.severe("Could not read playtime online samples: ${e.message}")
            emptyList()
        }
    }

    fun getTopByTotal(limit: Int = 10): List<PlaytimeTopEntry> {
        val cap = limit.coerceIn(1, 100)
        return try {
            db.read { connection ->
                connection.prepareStatement(
                    "SELECT player, SUM(total_ms) AS total FROM playtime_totals " +
                        "GROUP BY player ORDER BY total DESC LIMIT ?",
                ).use { statement ->
                    statement.setInt(1, cap)
                    statement.executeQuery().use { rs ->
                        val out = mutableListOf<PlaytimeTopEntry>()
                        while (rs.next()) {
                            out += PlaytimeTopEntry(
                                player = UUID.fromString(rs.getString("player")),
                                value = rs.getLong("total"),
                            )
                        }
                        out
                    }
                }
            }
        } catch (e: Exception) {
            plugin.logger.severe("Could not read playtime total top list: ${e.message}")
            emptyList()
        }
    }

    fun getTopByLongestSession(limit: Int = 10): List<PlaytimeTopEntry> {
        val cap = limit.coerceIn(1, 100)
        return try {
            db.read { connection ->
                connection.prepareStatement(
                    "SELECT player, MAX(duration_ms) AS longest " +
                        "FROM playtime_logins GROUP BY player ORDER BY longest DESC LIMIT ?",
                ).use { statement ->
                    statement.setInt(1, cap)
                    statement.executeQuery().use { rs ->
                        val out = mutableListOf<PlaytimeTopEntry>()
                        while (rs.next()) {
                            out += PlaytimeTopEntry(
                                player = UUID.fromString(rs.getString("player")),
                                value = rs.getLong("longest"),
                            )
                        }
                        out
                    }
                }
            }
        } catch (e: Exception) {
            plugin.logger.severe("Could not read playtime longest-session top list: ${e.message}")
            emptyList()
        }
    }

    fun getTopByLastSession(limit: Int = 10): List<PlaytimeTopEntry> {
        val cap = limit.coerceIn(1, 100)
        return try {
            db.read { connection ->
                connection.prepareStatement(
                    "SELECT l.player, l.started_at, l.ended_at, l.duration_ms FROM playtime_logins l " +
                        "INNER JOIN (SELECT player, MAX(started_at) AS max_started FROM playtime_logins GROUP BY player) m " +
                        "ON l.player = m.player AND l.started_at = m.max_started " +
                        "ORDER BY l.started_at DESC LIMIT ?",
                ).use { statement ->
                    statement.setInt(1, cap)
                    statement.executeQuery().use { rs ->
                        val out = mutableListOf<PlaytimeTopEntry>()
                        while (rs.next()) {
                            out += PlaytimeTopEntry(
                                player = UUID.fromString(rs.getString("player")),
                                value = rs.getLong("duration_ms"),
                                detail = rs.getLong("started_at").toString(),
                            )
                        }
                        out
                    }
                }
            }
        } catch (e: Exception) {
            plugin.logger.severe("Could not read playtime last-session top list: ${e.message}")
            emptyList()
        }
    }

    override fun loadFrom(connection: Connection) {
        totals.clear()
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT player, category, mode, total_ms FROM playtime_totals").use { rs ->
                while (rs.next()) {
                    try {
                        val player = UUID.fromString(rs.getString("player"))
                        val category = PlaytimeCategory.of(rs.getString("category")) ?: continue
                        val mode = PlaytimeMode.of(rs.getString("mode")) ?: PlaytimeMode.PLAYING
                        totalsFor(player)
                            .getOrPut(category) { PlaytimeMode.entries.associateWithTo(mutableMapOf()) { 0L } }[mode] =
                            rs.getLong("total_ms").coerceAtLeast(0L)
                    } catch (e: Exception) {
                        plugin.logger.warning("Could not load playtime total for ${rs.getString("player")}: ${e.message}")
                    }
                }
            }
        }
        plugin.logger.info("Loaded playtime totals for ${totals.size} player(s).")
    }

    override fun writeTo(ops: MutableList<SqlOp>) {
        for (player in dirtyTotals.drain()) {
            val byCategory = totals[player]?.byCategoryAndMode
            if (byCategory == null) {
                ops += SqlOp("DELETE FROM playtime_totals WHERE player = ?", listOf(player))
                continue
            }
            for ((category, byMode) in byCategory) {
                for ((mode, totalMs) in byMode) {
                    if (totalMs <= 0L) {
                        ops += SqlOp(
                            "DELETE FROM playtime_totals WHERE player = ? AND category = ? AND mode = ?",
                            listOf(player, category.name, mode.name),
                        )
                    } else {
                        ops += SqlOp(
                            "INSERT INTO playtime_totals (player, category, mode, total_ms) VALUES (?, ?, ?, ?) " +
                                "ON CONFLICT(player, category, mode) DO UPDATE SET total_ms = excluded.total_ms",
                            listOf(player, category.name, mode.name, totalMs),
                        )
                    }
                }
            }
        }

        val drainedLogins = synchronized(pendingLogins) { pendingLogins.toList().also { pendingLogins.clear() } }
        for (login in drainedLogins) {
            ops += SqlOp(
                "INSERT OR REPLACE INTO playtime_logins (player, started_at, ended_at, duration_ms) VALUES (?, ?, ?, ?)",
                listOf(login.player, login.startedAt, login.endedAt, login.durationMs),
            )
        }

        val drainedSegments = synchronized(pendingSegments) { pendingSegments.toList().also { pendingSegments.clear() } }
        for (segment in drainedSegments) {
            ops += SqlOp(
                "INSERT INTO playtime_segments (player, login_at, category, mode, world, started_at, ended_at, duration_ms) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                listOf(
                    segment.player,
                    segment.loginAt,
                    segment.category.name,
                    segment.mode.name,
                    segment.world,
                    segment.startedAt,
                    segment.endedAt,
                    segment.durationMs,
                ),
            )
        }

        val drainedSamples = synchronized(pendingSamples) { pendingSamples.toList().also { pendingSamples.clear() } }
        for (sample in drainedSamples) {
            ops += SqlOp(
                "INSERT INTO playtime_online_samples (sampled_at, online_count) VALUES (?, ?)",
                listOf(sample.sampledAt, sample.onlineCount),
            )
        }
        // Retention: samples back the admin chart, whose window caps at 45
        // days. Prune roughly daily (every ~1440 drained samples = 1 day at
        // one sample/minute) so the table cannot grow without bound.
        drainedSincePrune += drainedSamples.size
        if (drainedSincePrune >= 1440) {
            drainedSincePrune = 0
            val cutoff = System.currentTimeMillis() - 45L * 24 * 60 * 60 * 1000
            ops += SqlOp("DELETE FROM playtime_online_samples WHERE sampled_at < ?", listOf(cutoff))
        }
    }
}
