package de.davidsw.diawars.stores

import de.davidsw.diawars.Diawars
import de.davidsw.diawars.util.SqlOp
import java.sql.Connection
import java.util.UUID

object WarPhase {
    /** Phase 1: warning period before preparation (drop ban in lobby, lobby kept loaded). */
    const val WARNING = "WARNING"
    const val PREPARING = "PREPARING"
    const val BACKING_UP = "BACKING_UP"
    const val RUNNING = "RUNNING"
    const val FINISHING = "FINISHING"
    const val DONE = "DONE"
    const val ABORTED = "ABORTED"
    const val CANCELLED = "CANCELLED"
    const val FAILED = "FAILED"

    val terminal = setOf(DONE, ABORTED, CANCELLED, FAILED)
}

/**
 * One scheduled or manually started war run. All fields are plain values
 * (snapshots are JSON text), so the store can simply rewrite every row on
 * flush — the run count stays tiny.
 */
class WarRun(
    val id: String,
    var phase: String = WarPhase.PREPARING,
    var scheduledStart: Long = 0L,
    var scheduledEnd: Long = 0L,
    var actualStart: Long = 0L,
    var actualEnd: Long = 0L,
    var startedBy: String? = null,
    var manual: Boolean = false,
    var startTeamA: Int = 0,
    var startTeamB: Int = 0,
    var endTeamA: Int = 0,
    var endTeamB: Int = 0,
    var winnerTeam: String? = null,
    var rewardAmount: Int = 0,
    var rewardDroppedAt: Long = 0L,
    var worldsJson: String = "[]",
    var vaultCountsJson: String = "{}",
    var vaultClaimsJson: String = "{}",
    var backupComplete: Boolean = false,
    var archiveComplete: Boolean = false,
    var restoreComplete: Boolean = false,
    /** True when FINISHING should pay the winner, false for abort-without-reward. */
    var finishWithReward: Boolean = true,
    var warningStart: Long = 0L,
    var prepStart: Long = 0L,
    var skipRequested: Boolean = false,
) {
    val isTerminal: Boolean get() = phase in WarPhase.terminal
    val isActive: Boolean get() = !isTerminal

    fun startBalance(teamName: String): Int = if (teamName == "TEAM_A") startTeamA else startTeamB
    fun endBalance(teamName: String): Int = if (teamName == "TEAM_A") endTeamA else endTeamB
    fun delta(teamName: String): Int = endBalance(teamName) - startBalance(teamName)
}

data class WarReturnLocation(
    val world: String,
    val x: Double,
    val y: Double,
    val z: Double,
    val yaw: Float,
    val pitch: Float,
)

/**
 * War runs (schema v19). The latest non-terminal row is the current run;
 * terminal rows are the history shown by `/admin war list`.
 */
class WarStore(plugin: Diawars) : SqlStore(plugin, "war_runs") {
    private val runs = mutableListOf<WarRun>()

    /** Players still owed their pre-war inventory (they were offline at the finish). */
    private val pendingRestores = mutableMapOf<UUID, String>()

    /** Pre-war real-world positions, consumed when leaving the lobby after a war. */
    private val returnLocations = mutableMapOf<UUID, WarReturnLocation>()

    init {
        load()
    }

    fun allRuns(): List<WarRun> = runs.sortedByDescending { it.id }
    fun getRun(id: String): WarRun? = runs.firstOrNull { it.id == id }
    fun activeRun(): WarRun? = runs.firstOrNull { it.isActive }
    fun latestRun(): WarRun? = runs.maxByOrNull { it.id }

    fun hasScheduledStart(epochSeconds: Long): Boolean =
        epochSeconds > 0 && runs.any { it.scheduledStart == epochSeconds }

    fun addRun(run: WarRun) {
        runs += run
        persist(run)
    }

    /** Persists one run immediately (phase/balance transitions must survive a crash). */
    fun persist(run: WarRun) {
        markDirty()
        saveImmediately()
    }

    fun pendingRunFor(playerId: UUID): String? = pendingRestores[playerId]

    fun addPendingRestore(playerId: UUID, runId: String) {
        pendingRestores[playerId] = runId
        markDirty()
        saveImmediately()
    }

    fun putReturnLocation(playerId: UUID, location: WarReturnLocation) {
        returnLocations[playerId] = location
        markDirty()
        saveImmediately()
    }

    fun getReturnLocation(playerId: UUID): WarReturnLocation? = returnLocations[playerId]

    fun removeReturnLocation(playerId: UUID) {
        if (returnLocations.remove(playerId) != null) {
            markDirty()
            saveImmediately()
        }
    }

    fun clearPendingRestore(playerId: UUID) {
        if (pendingRestores.remove(playerId) != null) {
            markDirty()
            saveImmediately()
        }
    }

    override fun loadFrom(connection: Connection) {
        runs.clear()
        pendingRestores.clear()
        returnLocations.clear()
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT player, world, x, y, z, yaw, pitch FROM war_return_locations").use { rs ->
                while (rs.next()) {
                    runCatching { UUID.fromString(rs.getString("player")) }.getOrNull()
                        ?.let { uuid ->
                            returnLocations[uuid] = WarReturnLocation(
                                world = rs.getString("world") ?: plugin.server.worlds.first().name,
                                x = rs.getDouble("x"), y = rs.getDouble("y"), z = rs.getDouble("z"),
                                yaw = rs.getFloat("yaw"), pitch = rs.getFloat("pitch"),
                            )
                        }
                }
            }
        }
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT player, run_id FROM war_pending_inventories").use { rs ->
                while (rs.next()) {
                    runCatching { UUID.fromString(rs.getString("player")) }.getOrNull()
                        ?.let { pendingRestores[it] = rs.getString("run_id") }
                }
            }
        }
        connection.createStatement().use { statement ->
            statement.executeQuery(
                """
                SELECT id, phase, scheduled_start, scheduled_end, actual_start, actual_end, warning_start, prep_start, skip_requested,
                       started_by, manual, start_team_a, start_team_b, end_team_a, end_team_b,
                       winner_team, reward_amount, reward_dropped_at, worlds_json,
                       vault_counts_json, vault_claims_json, backup_complete,
                       archive_complete, restore_complete, finish_with_reward
                FROM war_runs
                """.trimIndent(),
            ).use { rs ->
                while (rs.next()) {
                    runs += WarRun(
                        id = rs.getString("id"),
                        phase = rs.getString("phase") ?: WarPhase.FAILED,
                        scheduledStart = rs.getLong("scheduled_start"),
                        scheduledEnd = rs.getLong("scheduled_end"),
                        actualStart = rs.getLong("actual_start"),
                        actualEnd = rs.getLong("actual_end"),
                        warningStart = rs.getLong("warning_start"),
                        prepStart = rs.getLong("prep_start"),
                        skipRequested = rs.getInt("skip_requested") != 0,
                        startedBy = rs.getString("started_by"),
                        manual = rs.getInt("manual") != 0,
                        startTeamA = rs.getInt("start_team_a"),
                        startTeamB = rs.getInt("start_team_b"),
                        endTeamA = rs.getInt("end_team_a"),
                        endTeamB = rs.getInt("end_team_b"),
                        winnerTeam = rs.getString("winner_team"),
                        rewardAmount = rs.getInt("reward_amount"),
                        rewardDroppedAt = rs.getLong("reward_dropped_at"),
                        worldsJson = rs.getString("worlds_json") ?: "[]",
                        vaultCountsJson = rs.getString("vault_counts_json") ?: "{}",
                        vaultClaimsJson = rs.getString("vault_claims_json") ?: "{}",
                        backupComplete = rs.getInt("backup_complete") != 0,
                        archiveComplete = rs.getInt("archive_complete") != 0,
                        restoreComplete = rs.getInt("restore_complete") != 0,
                        finishWithReward = rs.getInt("finish_with_reward") != 0,
                    )
                }
            }
        }
        plugin.logger.info("Loaded ${runs.size} war run(s).")
    }

    override fun writeTo(ops: MutableList<SqlOp>) {
        ops += SqlOp("DELETE FROM war_pending_inventories")
        ops += SqlOp("DELETE FROM war_return_locations")
        for ((playerId, loc) in returnLocations) {
            ops += SqlOp(
                "INSERT INTO war_return_locations (player, world, x, y, z, yaw, pitch) VALUES (?, ?, ?, ?, ?, ?, ?)",
                listOf(playerId, loc.world, loc.x, loc.y, loc.z, loc.yaw, loc.pitch),
            )
        }
        for ((playerId, runId) in pendingRestores) {
            ops += SqlOp(
                "INSERT INTO war_pending_inventories (player, run_id) VALUES (?, ?)",
                listOf(playerId, runId),
            )
        }
        for (run in runs) {
            ops += SqlOp(
                """
                INSERT INTO war_runs (id, phase, scheduled_start, scheduled_end, actual_start, actual_end, warning_start, prep_start, skip_requested,
                    started_by, manual, start_team_a, start_team_b, end_team_a, end_team_b,
                    winner_team, reward_amount, reward_dropped_at, worlds_json,
                    vault_counts_json, vault_claims_json, backup_complete,
                    archive_complete, restore_complete, finish_with_reward)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(id) DO UPDATE SET
                    phase = excluded.phase,
                    scheduled_start = excluded.scheduled_start,
                    scheduled_end = excluded.scheduled_end,
                    actual_start = excluded.actual_start,
                    actual_end = excluded.actual_end,
                    warning_start = excluded.warning_start,
                    prep_start = excluded.prep_start,
                    skip_requested = excluded.skip_requested,
                    started_by = excluded.started_by,
                    manual = excluded.manual,
                    start_team_a = excluded.start_team_a,
                    start_team_b = excluded.start_team_b,
                    end_team_a = excluded.end_team_a,
                    end_team_b = excluded.end_team_b,
                    winner_team = excluded.winner_team,
                    reward_amount = excluded.reward_amount,
                    reward_dropped_at = excluded.reward_dropped_at,
                    worlds_json = excluded.worlds_json,
                    vault_counts_json = excluded.vault_counts_json,
                    vault_claims_json = excluded.vault_claims_json,
                    backup_complete = excluded.backup_complete,
                    archive_complete = excluded.archive_complete,
                    restore_complete = excluded.restore_complete,
                    finish_with_reward = excluded.finish_with_reward
                """.trimIndent(),
                listOf(
                    run.id, run.phase, run.scheduledStart, run.scheduledEnd, run.actualStart, run.actualEnd,
                    run.warningStart, run.prepStart, if (run.skipRequested) 1 else 0,
                    run.startedBy, if (run.manual) 1 else 0,
                    run.startTeamA, run.startTeamB, run.endTeamA, run.endTeamB,
                    run.winnerTeam, run.rewardAmount, run.rewardDroppedAt, run.worldsJson,
                    run.vaultCountsJson, run.vaultClaimsJson,
                    if (run.backupComplete) 1 else 0,
                    if (run.archiveComplete) 1 else 0,
                    if (run.restoreComplete) 1 else 0,
                    if (run.finishWithReward) 1 else 0,
                ),
            )
        }
    }
}
