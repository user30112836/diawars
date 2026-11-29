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

class PlaytimeStore(plugin: Diawars) : SqlStore(plugin, "playtime") {
    private class PendingLogin(val player: UUID, val startedAt: Long, val endedAt: Long, val durationMs: Long)
    private class PendingSegment(
        val player: UUID,
        val loginAt: Long,
        val category: PlaytimeCategory,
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

    init {
        load()
    }

    private class EnumMapTotal {
        val byCategory: MutableMap<PlaytimeCategory, Long> = enumValuesMap()

        companion object {
            fun enumValuesMap(): MutableMap<PlaytimeCategory, Long> =
                PlaytimeCategory.entries.associateWithTo(mutableMapOf()) { 0L }
        }
    }

    private fun totalsFor(player: UUID): MutableMap<PlaytimeCategory, Long> =
        totals.getOrPut(player) { EnumMapTotal() }.byCategory

    fun getTotalMs(player: UUID): Long = totals[player]?.byCategory?.values?.sum() ?: 0L

    fun getTotalMs(player: UUID, category: PlaytimeCategory): Long =
        totals[player]?.byCategory?.get(category) ?: 0L

    fun getTotals(player: UUID): Map<PlaytimeCategory, Long> =
        PlaytimeCategory.entries.associateWith { getTotalMs(player, it) }

    /** Adds [deltaMs] to the player's category total and marks it dirty. */
    fun addDuration(player: UUID, category: PlaytimeCategory, deltaMs: Long) {
        if (deltaMs <= 0L) return
        val byCategory = totalsFor(player)
        byCategory[category] = (byCategory[category] ?: 0L) + deltaMs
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
        world: String,
        startedAt: Long,
        endedAt: Long,
        durationMs: Long,
    ) {
        if (durationMs < 0L) return
        synchronized(pendingSegments) {
            pendingSegments.addLast(PendingSegment(player, loginAt, category, world, startedAt, endedAt, durationMs))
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
            statement.executeQuery("SELECT player, category, total_ms FROM playtime_totals").use { rs ->
                while (rs.next()) {
                    try {
                        val player = UUID.fromString(rs.getString("player"))
                        val category = PlaytimeCategory.of(rs.getString("category")) ?: continue
                        totalsFor(player)[category] = rs.getLong("total_ms").coerceAtLeast(0L)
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
            val byCategory = totals[player]?.byCategory
            if (byCategory == null) {
                ops += SqlOp("DELETE FROM playtime_totals WHERE player = ?", listOf(player))
                continue
            }
            for ((category, totalMs) in byCategory) {
                if (totalMs <= 0L) {
                    ops += SqlOp(
                        "DELETE FROM playtime_totals WHERE player = ? AND category = ?",
                        listOf(player, category.name),
                    )
                } else {
                    ops += SqlOp(
                        "INSERT INTO playtime_totals (player, category, total_ms) VALUES (?, ?, ?) " +
                            "ON CONFLICT(player, category) DO UPDATE SET total_ms = excluded.total_ms",
                        listOf(player, category.name, totalMs),
                    )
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
                "INSERT INTO playtime_segments (player, login_at, category, world, started_at, ended_at, duration_ms) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?)",
                listOf(
                    segment.player,
                    segment.loginAt,
                    segment.category.name,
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
    }
}
