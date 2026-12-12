package de.davidsw.diawars.stores

import de.davidsw.diawars.Diawars
import de.davidsw.diawars.util.SqlOp
import java.sql.Connection

/**
 * Screenshot attachments of bug reports, stored as PNG BLOBs (mirrors
 * [ReportShotStore] for player reports; a separate table because bug and
 * report ids are independent sequences starting at 1).
 *
 * Shots are written once and never modified, so there is no cache: [load]
 * reads on demand (map handout, admin-mod viewer) and [save] commits inline —
 * a finished upload is a custody handoff, a crash right after it must not lose
 * the screenshot the player just sent.
 */
class BugShotStore(plugin: Diawars) : SqlStore(plugin, "bug_shots") {
    private companion object {
        /** Bug ids come from the admin channel, so validate before touching SQL. */
        val ID_PATTERN = Regex("[A-Za-z0-9_-]{1,64}")
    }

    init {
        load()
    }

    fun save(bugId: String, png: ByteArray) {
        if (!ID_PATTERN.matches(bugId)) return
        db.execute(
            listOf(
                SqlOp(
                    "INSERT INTO bug_shots (bug, data, saved_at) VALUES (?, ?, ?) " +
                        "ON CONFLICT(bug) DO UPDATE SET data = excluded.data, saved_at = excluded.saved_at",
                    listOf(bugId, png, System.currentTimeMillis() / 1000),
                ),
            ),
        )
    }

    fun load(bugId: String): ByteArray? {
        if (!ID_PATTERN.matches(bugId)) return null
        return try {
            db.read { connection ->
                connection.prepareStatement("SELECT data FROM bug_shots WHERE bug = ?").use { statement ->
                    statement.setString(1, bugId)
                    statement.executeQuery().use { rs -> if (rs.next()) rs.getBytes(1) else null }
                }
            }
        } catch (e: Exception) {
            plugin.logger.warning("Could not read the screenshot of bug $bugId: ${e.message}")
            null
        }
    }

    /** True when a screenshot is attached (used by `/admin bug shot`). */
    fun contains(bugId: String): Boolean {
        if (!ID_PATTERN.matches(bugId)) return false
        return try {
            db.read { connection ->
                connection.prepareStatement("SELECT 1 FROM bug_shots WHERE bug = ?").use { statement ->
                    statement.setString(1, bugId)
                    statement.executeQuery().use { rs -> rs.next() }
                }
            }
        } catch (e: Exception) {
            plugin.logger.warning("Could not check the screenshot of bug $bugId: ${e.message}")
            false
        }
    }

    fun delete(bugId: String) {
        if (!ID_PATTERN.matches(bugId)) return
        db.execute(listOf(SqlOp("DELETE FROM bug_shots WHERE bug = ?", listOf(bugId))))
    }

    /** Nothing to load: the blobs are only read on demand. */
    override fun loadFrom(connection: Connection) = Unit

    /** Shots are written through [save] (inline custody write), not the flush task. */
    override fun writeTo(ops: MutableList<SqlOp>) = Unit
}
