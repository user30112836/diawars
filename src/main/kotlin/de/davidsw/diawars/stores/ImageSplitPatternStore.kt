package de.davidsw.diawars.stores

import de.davidsw.diawars.Diawars
import de.davidsw.diawars.util.SqlOp
import java.sql.Connection
import java.util.UUID

/** Stored grid layout for split uploads, so the gallery can render the real pattern. */
class ImageSplitPatternStore(plugin: Diawars) : SqlStore(plugin, "image_split_patterns") {
    data class Pattern(val rows: Int, val cols: Int)

    private data class Key(val owner: UUID, val base: String)

    private val patterns = mutableMapOf<Key, Pattern>()
    private val dirty = DirtyKeys<Key>()

    init {
        load()
    }

    fun get(owner: UUID, base: String): Pattern? = patterns[Key(owner, base)]

    fun set(owner: UUID, base: String, rows: Int, cols: Int) {
        val key = Key(owner, base)
        patterns[key] = Pattern(rows, cols)
        dirty.touch(key)
        markDirty()
    }

    fun remove(owner: UUID, base: String) {
        val key = Key(owner, base)
        if (patterns.remove(key) != null) {
            dirty.touch(key)
            markDirty()
        }
    }

    fun removeAll(owner: UUID) {
        val removed = patterns.keys.filter { it.owner == owner }
        removed.forEach { key ->
            patterns.remove(key)
            dirty.touch(key)
        }
        if (removed.isNotEmpty()) markDirty()
    }

    override fun loadFrom(connection: Connection) {
        patterns.clear()
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT owner, base, rows, cols FROM image_split_patterns").use { rs ->
                while (rs.next()) {
                    try {
                        val owner = UUID.fromString(rs.getString("owner"))
                        val base = rs.getString("base")
                        val rows = rs.getInt("rows").coerceAtLeast(1)
                        val cols = rs.getInt("cols").coerceAtLeast(1)
                        patterns[Key(owner, base)] = Pattern(rows, cols)
                    } catch (e: Exception) {
                        plugin.logger.warning("Could not load image split pattern: ${e.message}")
                    }
                }
            }
        }
        plugin.logger.info("Loaded ${patterns.size} image split pattern(s).")
    }

    override fun writeTo(ops: MutableList<SqlOp>) {
        for (key in dirty.drain()) {
            val pattern = patterns[key]
            if (pattern == null) {
                ops += SqlOp(
                    "DELETE FROM image_split_patterns WHERE owner = ? AND base = ?",
                    listOf(key.owner, key.base),
                )
            } else {
                ops += SqlOp(
                    "INSERT INTO image_split_patterns (owner, base, rows, cols) VALUES (?, ?, ?, ?) " +
                        "ON CONFLICT(owner, base) DO UPDATE SET rows = excluded.rows, cols = excluded.cols",
                    listOf(key.owner, key.base, pattern.rows, pattern.cols),
                )
            }
        }
    }
}
