package de.davidsw.diawars.stores

import de.davidsw.diawars.Diawars
import de.davidsw.diawars.util.SqlOp
import java.sql.Connection

/**
 * The single server-start countdown (one row in `server_countdown`).
 *
 * Only the absolute start time is persisted (epoch seconds), so a countdown
 * survives server restarts: on enable the manager either resumes it or, when
 * the target already passed while the server was offline, runs the start
 * sequence immediately. `null` target means no countdown is scheduled.
 */
class CountdownStore(plugin: Diawars) : SqlStore(plugin, "server_countdown") {
    var targetEpochSeconds: Long? = null
        private set
    var startedBy: String? = null
        private set
    var startedAtEpochSeconds: Long = 0L
        private set

    init {
        load()
    }

    fun set(targetEpochSeconds: Long, startedBy: String?, startedAtEpochSeconds: Long) {
        this.targetEpochSeconds = targetEpochSeconds
        this.startedBy = startedBy
        this.startedAtEpochSeconds = startedAtEpochSeconds
        markDirty()
    }

    fun clear() {
        if (targetEpochSeconds == null) return
        targetEpochSeconds = null
        startedBy = null
        startedAtEpochSeconds = 0L
        markDirty()
    }

    override fun loadFrom(connection: Connection) {
        targetEpochSeconds = null
        startedBy = null
        startedAtEpochSeconds = 0L
        connection.prepareStatement(
            "SELECT target_epoch_seconds, started_by, started_at FROM server_countdown WHERE id = 1"
        ).use { statement ->
            statement.executeQuery().use { rs ->
                if (rs.next()) {
                    targetEpochSeconds = rs.getLong("target_epoch_seconds")
                    startedBy = rs.getString("started_by")
                    startedAtEpochSeconds = rs.getLong("started_at")
                }
            }
        }
        targetEpochSeconds?.let {
            plugin.logger.info("Loaded server-start countdown (target epoch $it, started by ${startedBy ?: "?"}).")
        }
    }

    override fun writeTo(ops: MutableList<SqlOp>) {
        val target = targetEpochSeconds
        if (target == null) {
            ops += SqlOp("DELETE FROM server_countdown WHERE id = 1")
        } else {
            ops += SqlOp(
                """
                INSERT INTO server_countdown (id, target_epoch_seconds, started_by, started_at)
                VALUES (1, ?, ?, ?)
                ON CONFLICT(id) DO UPDATE SET
                    target_epoch_seconds = excluded.target_epoch_seconds,
                    started_by = excluded.started_by,
                    started_at = excluded.started_at
                """.trimIndent(),
                listOf(target, startedBy, startedAtEpochSeconds),
            )
        }
    }
}
