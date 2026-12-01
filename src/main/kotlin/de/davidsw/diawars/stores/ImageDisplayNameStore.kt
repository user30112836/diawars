package de.davidsw.diawars.stores

import de.davidsw.diawars.Diawars
import de.davidsw.diawars.util.SqlOp
import java.sql.Connection
import java.util.UUID

/**
 * Display-name aliases for gallery images. Renaming never touches the stored
 * file (or its thumbnail/hash), so client caches keyed by the real file name
 * stay valid and need no update.
 */
class ImageDisplayNameStore(plugin: Diawars) : SqlStore(plugin, "image_display_names") {
    private data class Key(val owner: UUID, val file: String)

    private val names = mutableMapOf<Key, String>()
    private val dirty = DirtyKeys<Key>()

    init {
        load()
    }

    /** The name shown in the UI; falls back to the real file name. */
    fun displayName(owner: UUID, file: String): String = names[Key(owner, file)] ?: file

    fun setName(owner: UUID, file: String, name: String) {
        val key = Key(owner, file)
        if (name == file) {
            names.remove(key)
        } else {
            names[key] = name
        }
        dirty.touch(key)
        markDirty()
    }

    fun remove(owner: UUID, file: String) {
        val key = Key(owner, file)
        if (names.remove(key) != null) {
            dirty.touch(key)
            markDirty()
        }
    }

    fun removeAll(owner: UUID) {
        val removed = names.keys.filter { it.owner == owner }
        removed.forEach { key ->
            names.remove(key)
            dirty.touch(key)
        }
        if (removed.isNotEmpty()) markDirty()
    }

    override fun loadFrom(connection: Connection) {
        names.clear()
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT owner, file, display_name FROM image_display_names").use { rs ->
                while (rs.next()) {
                    try {
                        names[Key(UUID.fromString(rs.getString("owner")), rs.getString("file"))] =
                            rs.getString("display_name")
                    } catch (e: Exception) {
                        plugin.logger.warning("Could not load image display name: ${e.message}")
                    }
                }
            }
        }
        plugin.logger.info("Loaded image display names for ${names.size} image(s).")
    }

    override fun writeTo(ops: MutableList<SqlOp>) {
        for (key in dirty.drain()) {
            val name = names[key]
            if (name == null) {
                ops += SqlOp(
                    "DELETE FROM image_display_names WHERE owner = ? AND file = ?",
                    listOf(key.owner, key.file),
                )
            } else {
                ops += SqlOp(
                    "INSERT INTO image_display_names (owner, file, display_name) VALUES (?, ?, ?) " +
                        "ON CONFLICT(owner, file) DO UPDATE SET display_name = excluded.display_name",
                    listOf(key.owner, key.file, name),
                )
            }
        }
    }
}
