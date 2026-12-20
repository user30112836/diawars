package de.davidsw.diawars.stores

import de.davidsw.diawars.Diawars
import de.davidsw.diawars.util.SqlOp
import de.davidsw.diawars.util.SqliteDatabase
import de.davidsw.diawars.util.StoreFiles
import org.bukkit.configuration.file.YamlConfiguration
import java.io.File
import java.sql.Connection
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/** Collects the keys (players, vaults, …) that changed since the last flush. */
internal class DirtyKeys<K> {
    private val keys = mutableSetOf<K>()

    val isEmpty: Boolean get() = keys.isEmpty()

    fun touch(key: K) {
        keys.add(key)
    }

    fun drain(): Set<K> {
        if (keys.isEmpty()) return emptySet()
        val drained = keys.toSet()
        keys.clear()
        return drained
    }
}

/**
 * Base class for every persisted store: the whole state lives in memory and
 * [writeTo] mirrors the changed rows into SQLite.
 *
 * Threading contract: the statements (including any ItemStack serialization)
 * are built on the main thread in [writeTo], while executing them happens on
 * the `diawars-db` thread ([flushIfDirty]) or inline on the caller's thread
 * ([flushNow], for custody transfers that must survive a crash).
 */
abstract class SqlStore(protected val plugin: Diawars, protected val storeName: String) {
    protected val db: SqliteDatabase get() = plugin.database

    private val dirty = AtomicBoolean(false)

    /** True while [flushNow] runs with `isFinal = true` (shutdown). */
    protected var finalFlush: Boolean = false
        private set

    /** Loads all rows into the in-memory cache. Runs once at startup on the main thread. */
    protected abstract fun loadFrom(connection: Connection)

    /** Appends the statements that persist the current cache state; leave it empty when nothing changed. */
    protected abstract fun writeTo(ops: MutableList<SqlOp>)

    protected fun load() {
        try {
            db.read { connection -> loadFrom(connection) }
        } catch (e: Exception) {
            plugin.logger.severe("Could not load $storeName from the database: ${e.message}")
        }
    }

    /**
     * One-time import of the legacy YAML file this store used before the SQLite
     * migration: reads it on startup when [table] is still empty, writes all rows
     * in one transaction and renames the file to `<name>.migrated` (kept as the
     * manual rollback path). A failed import keeps the file, so it retries.
     *
     * [scope] is required for tables that hold several logical stores (the
     * discriminator column and this store's value, e.g. `player_states`), so an
     * already-populated sibling store cannot make this file look migrated.
     */
    protected fun migrateLegacyYaml(
        legacyFileName: String,
        table: String,
        scope: Pair<String, String>? = null,
        isPopulated: ((Connection) -> Boolean)? = null,
        buildRows: (YamlConfiguration) -> List<SqlOp>,
    ) {
        val legacy = StoreFiles.resolve(plugin, legacyFileName)
        if (!legacy.exists()) return
        try {
            val populated = db.read { connection ->
                if (isPopulated != null) {
                    isPopulated(connection)
                } else {
                    val sql = if (scope == null) {
                        "SELECT COUNT(*) FROM $table"
                    } else {
                        "SELECT COUNT(*) FROM $table WHERE ${scope.first} = ?"
                    }
                    connection.prepareStatement(sql).use { statement ->
                        if (scope != null) statement.setString(1, scope.second)
                        statement.executeQuery().use { rs ->
                            rs.next() && rs.getInt(1) > 0
                        }
                    }
                }
            }
            if (populated) {
                plugin.logger.info("$legacyFileName was already migrated to $table.")
            } else {
                val ops = buildRows(YamlConfiguration.loadConfiguration(legacy))
                db.execute(ops)
                plugin.logger.info("Imported ${ops.size} row(s) from $legacyFileName into $table.")
            }
            val target = File(legacy.parentFile, "${legacy.name}.migrated")
            if (legacy.renameTo(target)) {
                plugin.logger.info("Kept the legacy file as ${target.name}.")
            } else {
                plugin.logger.warning("Could not rename $legacyFileName to ${target.name}.")
            }
        } catch (e: Exception) {
            plugin.logger.severe("Could not import $legacyFileName: ${e.message}")
        }
    }

    fun markDirty() {
        dirty.set(true)
    }

    fun flushIfDirty(): Boolean {
        if (!dirty.getAndSet(false)) return false
        write(isFinal = false)
        return true
    }

    /** Persists everything pending, off-thread (no crash-survival guarantee). */
    fun saveImmediately() {
        dirty.set(false)
        write(isFinal = false)
    }

    /**
     * Persists everything pending inline on the calling thread, so the write
     * has reached SQLite before this returns (custody transfers: inventories
     * leaving a player, reward payouts, …). Must NOT go through the async
     * queue — a hard kill between queueing and execution would lose already
     * drained changes and duplicate the transfer on restart.
     */
    fun flushNow(isFinal: Boolean = false) {
        dirty.set(false)
        write(isFinal, inline = true)
    }

    private fun write(isFinal: Boolean, inline: Boolean = false) {
        val ops = mutableListOf<SqlOp>()
        finalFlush = isFinal
        try {
            writeTo(ops)
        } finally {
            finalFlush = false
        }
        if (ops.isEmpty()) return
        if (isFinal || inline || !plugin.isEnabled) db.execute(ops) else db.submit(ops)
    }

    /** Last admin-reads snapshot actually written by this store instance. */
    private var lastWrittenAdminReads: Map<UUID, Long>? = null

    /** Deletes and re-inserts every row of [storeName]'s admin read marks ("markRead" state). */
    protected fun writeAdminReads(ops: MutableList<SqlOp>, reads: Map<UUID, Long>) {
        if (lastWrittenAdminReads == reads) return
        lastWrittenAdminReads = reads.toMap()
        ops += SqlOp("DELETE FROM admin_reads WHERE store = ?", storeName)
        for ((admin, lastRead) in reads) {
            ops += SqlOp(
                "INSERT INTO admin_reads (store, admin, last_read) VALUES (?, ?, ?)",
                storeName, admin, lastRead,
            )
        }
    }

    protected fun loadAdminReads(connection: Connection, into: MutableMap<UUID, Long>) {
        connection.prepareStatement("SELECT admin, last_read FROM admin_reads WHERE store = ?").use { statement ->
            statement.setString(1, storeName)
            statement.executeQuery().use { rs ->
                while (rs.next()) {
                    try {
                        into[UUID.fromString(rs.getString("admin"))] = rs.getLong("last_read")
                    } catch (e: Exception) {
                        plugin.logger.warning("Could not load admin read state for ${storeName}: ${e.message}")
                    }
                }
            }
        }
    }

    /** Highest numeric id already present, so sequential ids never restart at 1. */
    protected fun highestId(connection: Connection, table: String): Int =
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT MAX(CAST(id AS INTEGER)) FROM $table").use { rs ->
                if (rs.next()) rs.getInt(1) else 0
            }
        }
}
