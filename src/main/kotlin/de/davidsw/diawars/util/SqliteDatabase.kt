package de.davidsw.diawars.util

import de.davidsw.diawars.Diawars
import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * One prepared statement queued for the database thread.
 *
 * Statements are built on the main thread (so ItemStack/NBT serialization stays
 * there, exactly like the YAML stores used to do) and only executed off-thread.
 * [params] entries may be null, UUID, Enum, Boolean, String, Number or byte[];
 * everything else is handed to [PreparedStatement.setObject].
 */
data class SqlOp(val sql: String, val params: List<Any?>) {
    constructor(sql: String, vararg params: Any?) : this(sql, params.toList())
}

internal fun PreparedStatement.bind(params: List<Any?>) {
    params.forEachIndexed { index, value ->
        val i = index + 1
        when (value) {
            null -> setObject(i, null)
            is UUID -> setString(i, value.toString())
            is Enum<*> -> setString(i, value.name)
            is Boolean -> setInt(i, if (value) 1 else 0)
            else -> setObject(i, value)
        }
    }
}

/**
 * The plugin's single SQLite connection (`plugins/Diawars/diawars.db`, next to
 * the plugin's YAML files).
 *
 * SQLite is a single-writer database, so one connection guarded by one lock is
 * both the simplest and the fastest setup here — no pool is needed. Reads only
 * happen at startup (every store keeps its data in memory), writes happen on
 * the dedicated `diawars-db` thread (periodic flush) or synchronously on the
 * caller's thread ([execute], used by `flushNow`).
 *
 * The file is opened in WAL mode so a crash cannot corrupt the last committed
 * transaction and readers never block the writer.
 */
class SqliteDatabase(private val plugin: Diawars, private val file: File) {
    companion object {
        /**
         * Cap for [retryOps]. A broken database (read-only file, full disk) would
         * otherwise grow the queue with every flush; past this point the oldest
         * statements are dropped and the loss is logged loudly.
         */
        private const val MAX_RETRY_OPS = 20_000
    }

    private val lock = ReentrantLock()
    private val executor: ExecutorService =
        // Bounded queue: a wedged DB thread must not accumulate writes
        // without limit. Rejected batches fall back to inline execution in
        // [submit] (and land in the retry queue there if the DB is broken).
        java.util.concurrent.ThreadPoolExecutor(
            1, 1, 0L, java.util.concurrent.TimeUnit.MILLISECONDS,
            java.util.concurrent.LinkedBlockingQueue(10_000),
            java.util.concurrent.ThreadFactory { runnable ->
                Thread(runnable, "diawars-db").apply { isDaemon = true }
            },
            java.util.concurrent.ThreadPoolExecutor.AbortPolicy(),
        )

    private var connection: Connection? = null

    /**
     * Batches that failed to commit, replayed before the next write. The in-memory
     * caches are unaffected by a failed flush, so without this the affected rows
     * would only reach disk again on their next mutation.
     */
    private val retryOps = mutableListOf<SqlOp>()
    private var retryDropped = 0

    /**
     * Incremental schema migrations; entry index + 1 is the schema version it
     * produces. Each entry runs inside a single transaction together with the
     * `schema_version` bump, so a failed migration never leaves half a schema.
     */
    private val migrations: List<List<String>> = listOf(
        // v1: the three admin-facing record stores (bugs, reports, mod requests).
        listOf(
            """
            CREATE TABLE bugs (
                id          TEXT PRIMARY KEY,
                reporter    TEXT NOT NULL,
                description TEXT NOT NULL,
                reported_at INTEGER NOT NULL,
                resolved    INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent(),
            """
            CREATE TABLE reports (
                id            TEXT PRIMARY KEY,
                reporter      TEXT NOT NULL,
                reported_at   INTEGER NOT NULL,
                source        TEXT NOT NULL,
                target_player TEXT,
                target_name   TEXT,
                target_owner  TEXT,
                target_file   TEXT,
                reason        TEXT,
                shot          INTEGER NOT NULL DEFAULT 0,
                resolved      INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent(),
            """
            CREATE TABLE mod_requests (
                id             TEXT PRIMARY KEY,
                requester      TEXT NOT NULL,
                requester_name TEXT NOT NULL,
                display_name   TEXT NOT NULL,
                requested_at   INTEGER NOT NULL,
                resolved       INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent(),
            """
            CREATE TABLE admin_reads (
                store     TEXT NOT NULL,
                admin     TEXT NOT NULL,
                last_read INTEGER NOT NULL,
                PRIMARY KEY (store, admin)
            )
            """.trimIndent(),
        ),
        // v2: per-player scores, states, spawns and preferences.
        listOf(
            """
            CREATE TABLE diamond_scores (
                player   TEXT PRIMARY KEY,
                diamonds INTEGER NOT NULL,
                name     TEXT NOT NULL
            )
            """.trimIndent(),
            """
            CREATE TABLE pvp_status (
                player             TEXT PRIMARY KEY,
                enabled            INTEGER NOT NULL,
                toggle_active      INTEGER NOT NULL,
                toggle_start       INTEGER NOT NULL,
                toggle_destination INTEGER NOT NULL,
                old_time           INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent(),
            """
            CREATE TABLE night_vision (
                player TEXT PRIMARY KEY
            )
            """.trimIndent(),
            """
            CREATE TABLE onboarding (
                player             TEXT PRIMARY KEY,
                entered_main_world INTEGER NOT NULL DEFAULT 0,
                starter_diamonds   INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent(),
            """
            CREATE TABLE main_spawns (
                player TEXT PRIMARY KEY,
                world  TEXT NOT NULL,
                x      REAL NOT NULL,
                y      REAL NOT NULL,
                z      REAL NOT NULL,
                yaw    REAL NOT NULL,
                pitch  REAL NOT NULL
            )
            """.trimIndent(),
            """
            CREATE TABLE world_spawns (
                world  TEXT NOT NULL,
                player TEXT NOT NULL,
                x      REAL NOT NULL,
                y      REAL NOT NULL,
                z      REAL NOT NULL,
                yaw    REAL NOT NULL,
                pitch  REAL NOT NULL,
                PRIMARY KEY (world, player)
            )
            """.trimIndent(),
            """
            CREATE TABLE player_states (
                store      TEXT NOT NULL,
                player     TEXT NOT NULL,
                inventory  BLOB,
                armor      BLOB,
                offhand    BLOB,
                enderchest BLOB,
                gamemode   TEXT NOT NULL,
                world      TEXT NOT NULL,
                x          REAL NOT NULL,
                y          REAL NOT NULL,
                z          REAL NOT NULL,
                yaw        REAL NOT NULL,
                pitch      REAL NOT NULL,
                health     REAL NOT NULL,
                food       INTEGER NOT NULL,
                saturation REAL NOT NULL,
                exp        REAL NOT NULL,
                level      INTEGER NOT NULL,
                PRIMARY KEY (store, player)
            )
            """.trimIndent(),
        ),
        // v3: preferences, queued messages, rewards, image limits/bans, vault data.
        listOf(
            """
            CREATE TABLE border_preferences (
                player            TEXT PRIMARY KEY,
                enabled           INTEGER NOT NULL,
                particle_type     TEXT NOT NULL,
                color             TEXT NOT NULL,
                render_distance   INTEGER NOT NULL,
                density_horizontal INTEGER NOT NULL,
                density_vertical  INTEGER NOT NULL,
                amount            INTEGER NOT NULL
            )
            """.trimIndent(),
            """
            CREATE TABLE scoreboard_preferences (
                player          TEXT PRIMARY KEY,
                sidebar_enabled INTEGER NOT NULL,
                components      TEXT NOT NULL
            )
            """.trimIndent(),
            """
            CREATE TABLE pending_messages (
                player   TEXT PRIMARY KEY,
                messages TEXT NOT NULL
            )
            """.trimIndent(),
            """
            CREATE TABLE rewards (
                player TEXT PRIMARY KEY,
                amount INTEGER NOT NULL
            )
            """.trimIndent(),
            """
            CREATE TABLE image_limits (
                player      TEXT PRIMARY KEY,
                limit_value INTEGER NOT NULL
            )
            """.trimIndent(),
            """
            CREATE TABLE image_bans (
                player TEXT PRIMARY KEY
            )
            """.trimIndent(),
            """
            CREATE TABLE vault_diamonds (
                vault    TEXT PRIMARY KEY,
                diamonds INTEGER NOT NULL
            )
            """.trimIndent(),
            """
            CREATE TABLE vault_claims (
                vault   TEXT PRIMARY KEY,
                owner   TEXT NOT NULL,
                invited TEXT NOT NULL
            )
            """.trimIndent(),
        ),
        // v4: reported client info (nested snapshot, kept as one JSON document).
        listOf(
            """
            CREATE TABLE client_info (
                player      TEXT PRIMARY KEY,
                data        TEXT NOT NULL,
                reported_at INTEGER NOT NULL
            )
            """.trimIndent(),
        ),
        // v5: events (incl. configs and saved player inventories) and image maps.
        listOf(
            """
            CREATE TABLE events (
                id         TEXT PRIMARY KEY,
                name       TEXT NOT NULL,
                creator    TEXT NOT NULL,
                state      TEXT NOT NULL,
                world      TEXT NOT NULL,
                start_time INTEGER NOT NULL DEFAULT 0,
                end_time   INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent(),
            """
            CREATE TABLE used_event_ids (
                id TEXT PRIMARY KEY
            )
            """.trimIndent(),
            """
            CREATE TABLE event_configs (
                event             TEXT PRIMARY KEY,
                gamemode          TEXT NOT NULL,
                advance_time      INTEGER NOT NULL,
                fixed_time        INTEGER NOT NULL,
                gamerules         TEXT NOT NULL,
                effects           TEXT NOT NULL,
                starting_inventory BLOB,
                starting_armor    BLOB,
                starting_offhand  BLOB
            )
            """.trimIndent(),
            """
            CREATE TABLE event_inventories (
                event      TEXT NOT NULL,
                player     TEXT NOT NULL,
                inventory  BLOB,
                armor      BLOB,
                offhand    BLOB,
                enderchest BLOB,
                PRIMARY KEY (event, player)
            )
            """.trimIndent(),
            """
            CREATE TABLE image_maps (
                map_id  INTEGER PRIMARY KEY,
                owner   TEXT NOT NULL,
                file    TEXT NOT NULL,
                deleted INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent(),
        ),
        // v6: report screenshots (were reports/<id>.png) and the diamond log
        // (was logs/YYYY-MM-DD.txt).
        listOf(
            """
            CREATE TABLE report_shots (
                report   TEXT PRIMARY KEY,
                data     BLOB NOT NULL,
                saved_at INTEGER NOT NULL
            )
            """.trimIndent(),
            """
            CREATE TABLE diamond_log (
                id        INTEGER PRIMARY KEY,
                logged_at INTEGER NOT NULL,
                day       TEXT NOT NULL,
                line      TEXT NOT NULL
            )
            """.trimIndent(),
        ),
        // v7: per-player editable menu layouts (button positions, hidden buttons, preset).
        listOf(
            """
            CREATE TABLE menu_layouts (
                player TEXT PRIMARY KEY,
                preset TEXT NOT NULL,
                data   TEXT NOT NULL
            )
            """.trimIndent(),
        ),
        // v8: playtime totals, login sessions, world segments and online-player samples.
        listOf(
            """
            CREATE TABLE playtime_totals (
                player     TEXT NOT NULL,
                category   TEXT NOT NULL,
                total_ms   INTEGER NOT NULL,
                PRIMARY KEY (player, category)
            )
            """.trimIndent(),
            """
            CREATE TABLE playtime_logins (
                player      TEXT NOT NULL,
                started_at  INTEGER NOT NULL,
                ended_at    INTEGER NOT NULL,
                duration_ms INTEGER NOT NULL,
                PRIMARY KEY (player, started_at)
            )
            """.trimIndent(),
            "CREATE INDEX playtime_logins_player ON playtime_logins(player)",
            "CREATE INDEX playtime_logins_ended ON playtime_logins(ended_at)",
            "CREATE INDEX playtime_logins_duration ON playtime_logins(duration_ms)",
            """
            CREATE TABLE playtime_segments (
                player      TEXT NOT NULL,
                login_at    INTEGER NOT NULL,
                category    TEXT NOT NULL,
                world       TEXT NOT NULL,
                started_at  INTEGER NOT NULL,
                ended_at    INTEGER NOT NULL,
                duration_ms INTEGER NOT NULL
            )
            """.trimIndent(),
            "CREATE INDEX playtime_segments_player ON playtime_segments(player)",
            "CREATE INDEX playtime_segments_login ON playtime_segments(player, login_at)",
            """
            CREATE TABLE playtime_online_samples (
                sampled_at   INTEGER NOT NULL,
                online_count INTEGER NOT NULL
            )
            """.trimIndent(),
            "CREATE INDEX playtime_online_samples_at ON playtime_online_samples(sampled_at)",
        ),
        // v9: repair playtime schema for servers that ran an intermediate v8 build
        // (playtime_sessions instead of playtime_logins/playtime_segments).
        listOf(
            """
            CREATE TABLE IF NOT EXISTS playtime_logins (
                player      TEXT NOT NULL,
                started_at  INTEGER NOT NULL,
                ended_at    INTEGER NOT NULL,
                duration_ms INTEGER NOT NULL,
                PRIMARY KEY (player, started_at)
            )
            """.trimIndent(),
            "CREATE INDEX IF NOT EXISTS playtime_logins_player ON playtime_logins(player)",
            "CREATE INDEX IF NOT EXISTS playtime_logins_ended ON playtime_logins(ended_at)",
            "CREATE INDEX IF NOT EXISTS playtime_logins_duration ON playtime_logins(duration_ms)",
            """
            CREATE TABLE IF NOT EXISTS playtime_segments (
                player      TEXT NOT NULL,
                login_at    INTEGER NOT NULL,
                category    TEXT NOT NULL,
                world       TEXT NOT NULL,
                started_at  INTEGER NOT NULL,
                ended_at    INTEGER NOT NULL,
                duration_ms INTEGER NOT NULL
            )
            """.trimIndent(),
            "CREATE INDEX IF NOT EXISTS playtime_segments_player ON playtime_segments(player)",
            "CREATE INDEX IF NOT EXISTS playtime_segments_login ON playtime_segments(player, login_at)",
            "DROP TABLE IF EXISTS playtime_sessions",
        ),
        // v10: differentiate building vs. playing playtime and support per-world stats.
        listOf(
            "ALTER TABLE playtime_segments ADD COLUMN mode TEXT NOT NULL DEFAULT 'PLAYING'",
            """
            CREATE TABLE playtime_totals_new (
                player   TEXT NOT NULL,
                category TEXT NOT NULL,
                mode     TEXT NOT NULL,
                total_ms INTEGER NOT NULL,
                PRIMARY KEY (player, category, mode)
            )
            """.trimIndent(),
            """
            INSERT INTO playtime_totals_new (player, category, mode, total_ms)
            SELECT player, category, 'PLAYING', total_ms FROM playtime_totals
            """.trimIndent(),
            "DROP TABLE playtime_totals",
            "ALTER TABLE playtime_totals_new RENAME TO playtime_totals",
            "CREATE INDEX IF NOT EXISTS playtime_segments_mode ON playtime_segments(mode)",
        ),
        // v11: display-name aliases for gallery images (renames leave files/caches alone).
        listOf(
            """
            CREATE TABLE image_display_names (
                owner        TEXT NOT NULL,
                file         TEXT NOT NULL,
                display_name TEXT NOT NULL,
                PRIMARY KEY (owner, file)
            )
            """.trimIndent(),
        ),
        // v12: split upload grid layout, so the gallery can render the real pattern.
        listOf(
            """
            CREATE TABLE image_split_patterns (
                owner TEXT    NOT NULL,
                base  TEXT    NOT NULL,
                rows  INTEGER NOT NULL,
                cols  INTEGER NOT NULL,
                PRIMARY KEY (owner, base)
            )
            """.trimIndent(),
        ),
        // v13: player-chosen display name for a claimed vault (client-menu rename).
        listOf(
            "ALTER TABLE vault_claims ADD COLUMN display_name TEXT NOT NULL DEFAULT ''",
        ),
        // v14: the single persisted server-start countdown (one row with id 1).
        listOf(
            """
            CREATE TABLE server_countdown (
                id                   INTEGER PRIMARY KEY CHECK (id = 1),
                target_epoch_seconds INTEGER NOT NULL,
                started_by           TEXT,
                started_at           INTEGER NOT NULL
            )
            """.trimIndent(),
        ),
        // v15: leaderboards. Daily counters are the only stored values; week and
        // month standings are sums over day ranges. Period rows carry the
        // ACTIVE/STOPPED/PAID/DONE state per category (a missing row means the
        // period simply runs), payouts record every prize handed out.
        listOf(
            """
            CREATE TABLE leaderboard_daily (
                player    TEXT NOT NULL,
                category  TEXT NOT NULL,
                day_start INTEGER NOT NULL,
                value     INTEGER NOT NULL,
                PRIMARY KEY (player, category, day_start)
            )
            """.trimIndent(),
            "CREATE INDEX leaderboard_daily_player ON leaderboard_daily(player)",
            """
            CREATE TABLE leaderboard_periods (
                period_type  TEXT NOT NULL,
                period_start INTEGER NOT NULL,
                category     TEXT NOT NULL,
                status       TEXT NOT NULL,
                updated_at   INTEGER NOT NULL,
                updated_by   TEXT,
                PRIMARY KEY (period_type, period_start, category)
            )
            """.trimIndent(),
            """
            CREATE TABLE leaderboard_payouts (
                period_type  TEXT NOT NULL,
                period_start INTEGER NOT NULL,
                category     TEXT NOT NULL,
                player       TEXT NOT NULL,
                place_rank   INTEGER NOT NULL,
                amount       INTEGER NOT NULL,
                paid_at      INTEGER NOT NULL,
                PRIMARY KEY (period_type, period_start, category, player)
            )
            """.trimIndent(),
            """
            CREATE TABLE leaderboard_meta (
                meta_key TEXT PRIMARY KEY,
                value    TEXT NOT NULL
            )
            """.trimIndent(),
        ),
        // v16: bug report screenshot attachments (shot flag on bugs plus the
        // PNG BLOBs in their own table, mirroring reports/report_shots).
        listOf(
            "ALTER TABLE bugs ADD COLUMN shot INTEGER NOT NULL DEFAULT 0",
            """
            CREATE TABLE bug_shots (
                bug      TEXT PRIMARY KEY,
                data     BLOB NOT NULL,
                saved_at INTEGER NOT NULL
            )
            """.trimIndent(),
        ),
        // v17: fixed weather per event config ("" = weather advances normally,
        // otherwise CLEAR/RAIN/THUNDER; replaces the advance-weather gamerule).
        listOf(
            "ALTER TABLE event_configs ADD COLUMN fixed_weather TEXT NOT NULL DEFAULT ''",
        ),
        // v18: organizer PvP mode (DEFAULT/FORCED_ON/FORCED_OFF) and the
        // builder-set spawn point (nullable group; null = world spawn).
        listOf(
            "ALTER TABLE event_configs ADD COLUMN pvp_mode TEXT NOT NULL DEFAULT 'DEFAULT'",
            "ALTER TABLE event_configs ADD COLUMN spawn_x REAL",
            "ALTER TABLE event_configs ADD COLUMN spawn_y REAL",
            "ALTER TABLE event_configs ADD COLUMN spawn_z REAL",
            "ALTER TABLE event_configs ADD COLUMN spawn_yaw REAL",
            "ALTER TABLE event_configs ADD COLUMN spawn_pitch REAL",
        ),
        // v19: scheduled war runs (phase machine, team diamond snapshots, vault
        // snapshots for the rollback at the end, backup/archive completion flags).
        listOf(
            """
            CREATE TABLE war_runs (
                id                TEXT PRIMARY KEY,
                phase             TEXT NOT NULL,
                scheduled_start   INTEGER NOT NULL DEFAULT 0,
                scheduled_end     INTEGER NOT NULL DEFAULT 0,
                actual_start      INTEGER NOT NULL DEFAULT 0,
                actual_end        INTEGER NOT NULL DEFAULT 0,
                started_by        TEXT,
                manual            INTEGER NOT NULL DEFAULT 0,
                start_team_a      INTEGER NOT NULL DEFAULT 0,
                start_team_b      INTEGER NOT NULL DEFAULT 0,
                end_team_a        INTEGER NOT NULL DEFAULT 0,
                end_team_b        INTEGER NOT NULL DEFAULT 0,
                winner_team       TEXT,
                reward_amount     INTEGER NOT NULL DEFAULT 0,
                reward_dropped_at INTEGER NOT NULL DEFAULT 0,
                worlds_json       TEXT NOT NULL DEFAULT '[]',
                vault_counts_json TEXT NOT NULL DEFAULT '{}',
                vault_claims_json TEXT NOT NULL DEFAULT '{}',
                backup_complete   INTEGER NOT NULL DEFAULT 0,
                archive_complete  INTEGER NOT NULL DEFAULT 0,
                restore_complete  INTEGER NOT NULL DEFAULT 0,
                finish_with_reward INTEGER NOT NULL DEFAULT 1
            )
            """.trimIndent(),
        ),
        // v20: war inventory restores still owed to players who were offline
        // when their war ended (snapshots live in player_states, store
        // 'war_player_states').
        listOf(
            """
            CREATE TABLE war_pending_inventories (
                player TEXT PRIMARY KEY,
                run_id TEXT NOT NULL
            )
            """.trimIndent(),
        ),
        // v21: two-stage preparation (warning phase start + preparation start).
        listOf(
            "ALTER TABLE war_runs ADD COLUMN warning_start INTEGER NOT NULL DEFAULT 0",
            "ALTER TABLE war_runs ADD COLUMN prep_start INTEGER NOT NULL DEFAULT 0",
        ),
        // v22: admin phase-skip flag (start the war right after the backup).
        listOf(
            "ALTER TABLE war_runs ADD COLUMN skip_requested INTEGER NOT NULL DEFAULT 0",
        ),
        // v23: pre-war real-world positions to return to when leaving the lobby after a war.
        listOf(
            """
            CREATE TABLE war_return_locations (
                player TEXT PRIMARY KEY,
                world  TEXT NOT NULL,
                x      REAL NOT NULL,
                y      REAL NOT NULL,
                z      REAL NOT NULL,
                yaw    REAL NOT NULL,
                pitch  REAL NOT NULL
            )
            """.trimIndent(),
        ),
    )

    fun open() {
        file.parentFile?.mkdirs()
        // Explicit load: the driver is shaded into the plugin jar and found through
        // its service file, but this makes a missing/blocked driver fail loudly here.
        Class.forName("org.sqlite.JDBC")

        val conn = DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}")
        conn.createStatement().use { statement ->
            statement.execute("PRAGMA journal_mode=WAL")
            statement.execute("PRAGMA synchronous=NORMAL")
            statement.execute("PRAGMA foreign_keys=ON")
            statement.execute("PRAGMA busy_timeout=5000")
        }
        lock.withLock { connection = conn }
        migrate(conn)
        plugin.logger.info("Opened database ${file.name} (schema v${schemaVersion(conn)}).")
    }

    private fun migrate(conn: Connection) {
        conn.createStatement().use {
            it.execute("CREATE TABLE IF NOT EXISTS schema_version (version INTEGER NOT NULL)")
        }
        if (conn.createStatement().use { statement ->
                statement.executeQuery("SELECT COUNT(*) FROM schema_version").use { rs -> rs.next() && rs.getInt(1) == 0 }
            }
        ) {
            conn.createStatement().use { it.execute("INSERT INTO schema_version (version) VALUES (0)") }
        }

        var current = schemaVersion(conn)
        for (index in current until migrations.size) {
            val target = index + 1
            conn.autoCommit = false
            try {
                conn.createStatement().use { statement ->
                    migrations[index].forEach { statement.execute(it) }
                    statement.execute("UPDATE schema_version SET version = $target")
                }
                conn.commit()
                plugin.logger.info("Applied database migration v$target.")
            } catch (e: Exception) {
                conn.rollback()
                throw IllegalStateException("Database migration v$target failed: ${e.message}", e)
            } finally {
                conn.autoCommit = true
            }
            current = target
        }
    }

    private fun schemaVersion(conn: Connection): Int =
        conn.createStatement().use { statement ->
            statement.executeQuery("SELECT version FROM schema_version").use { rs ->
                if (rs.next()) rs.getInt(1) else 0
            }
        }

    private fun connection(): Connection =
        connection ?: throw IllegalStateException("Database is not open")

    /** Runs [block] on the single connection (used for startup reads). */
    fun <T> read(block: (Connection) -> T): T = lock.withLock { block(connection()) }

    /**
     * Executes [ops] in one transaction on the calling thread. Used for
     * `flushNow` (custody transfers that must survive a crash) and shutdown.
     *
     * A failed batch is kept and replayed before the next write, so a transient
     * failure (locked file, full disk) does not silently lose already-drained
     * changes from the stores' dirty tracking.
     */
    fun execute(ops: List<SqlOp>) {
        if (ops.isEmpty()) return
        lock.withLock {
            // Queued writes may still arrive while the plugin is shutting down, after
            // the connection was closed; dropping them is correct then.
            val conn = connection ?: return@withLock
            val batch = if (retryOps.isEmpty()) ops else retryOps.toList() + ops
            retryOps.clear()
            retryDropped = 0
            val previousAutoCommit = conn.autoCommit
            conn.autoCommit = false
            try {
                batch.forEach { op -> conn.prepareStatement(op.sql).use { it.bind(op.params); it.executeUpdate() } }
                conn.commit()
            } catch (e: Exception) {
                try {
                    conn.rollback()
                } catch (_: Exception) {
                }
                plugin.logger.severe("Could not write to ${file.name}: ${e.message}")
                retryOps.addAll(batch)
                if (retryOps.size > MAX_RETRY_OPS) {
                    val dropped = retryOps.size - MAX_RETRY_OPS
                    retryOps.subList(0, dropped).clear()
                    retryDropped += dropped
                    plugin.logger.severe(
                        "Database write queue is full: dropped $dropped pending statement(s) " +
                            "($retryDropped in total).",
                    )
                }
            } finally {
                try {
                    conn.autoCommit = previousAutoCommit
                } catch (_: Exception) {
                }
            }
        }
    }

    /**
     * Queues [ops] for the database thread. Before the plugin is enabled (or
     * after the executor shut down) the batch runs inline instead of being lost.
     */
    fun submit(ops: List<SqlOp>) {
        if (ops.isEmpty()) return
        if (!plugin.isEnabled) {
            execute(ops)
            return
        }
        try {
            executor.execute { execute(ops) }
        } catch (_: RejectedExecutionException) {
            execute(ops)
        }
    }

    /** Drains queued writes, checkpoints the WAL and closes the connection. */
    fun close() {
        executor.shutdown()
        try {
            if (!executor.awaitTermination(10, TimeUnit.SECONDS)) {
                plugin.logger.warning("Database writes did not finish within 10s, closing anyway.")
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        lock.withLock {
            val conn = connection ?: return@withLock
            if (retryOps.isNotEmpty()) {
                plugin.logger.warning("Retrying ${retryOps.size} pending database statement(s) before shutdown.")
                val batch = retryOps.toList()
                retryOps.clear()
                try {
                    conn.autoCommit = false
                    batch.forEach { op -> conn.prepareStatement(op.sql).use { it.bind(op.params); it.executeUpdate() } }
                    conn.commit()
                } catch (e: Exception) {
                    try {
                        conn.rollback()
                    } catch (_: Exception) {
                    }
                    plugin.logger.severe("Final database write failed, ${batch.size} statement(s) lost: ${e.message}")
                } finally {
                    try {
                        conn.autoCommit = true
                    } catch (_: Exception) {
                    }
                }
            }
            try {
                conn.createStatement().use { it.execute("PRAGMA wal_checkpoint(TRUNCATE)") }
            } catch (_: Exception) {
            }
            try {
                conn.close()
            } catch (e: Exception) {
                plugin.logger.warning("Could not close the database: ${e.message}")
            }
            connection = null
        }
    }
}
