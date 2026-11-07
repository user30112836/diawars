package de.davidsw.diawars.stores

import com.google.gson.Gson
import de.davidsw.diawars.Diawars
import de.davidsw.diawars.menu.EditableMenus
import de.davidsw.diawars.menu.MenuLayout
import de.davidsw.diawars.menu.MenuPreset
import de.davidsw.diawars.util.JsonColumn
import de.davidsw.diawars.util.SqlOp
import java.sql.Connection
import java.util.UUID

/**
 * Per-player menu layouts: which button sits in which content slot, which
 * buttons are hidden, and the selected complexity preset.
 *
 * Menus that have no stored layout fall back to the player's preset (or the
 * standard layout), so adding buttons or whole menus later never leaves an
 * empty menu behind. A stored layout is materialised for every editable menu as
 * soon as a player edits something manually; this keeps a preset intact across
 * the menus the player did not touch.
 */
class MenuLayoutStore(plugin: Diawars) : SqlStore(plugin, "menu_layouts") {

    data class StoredMenu(
        val slots: Map<String, Int> = emptyMap(),
        val hidden: List<String> = emptyList(),
    )

    data class StoredPlayer(
        val preset: String = MenuPreset.STANDARD.name,
        val menus: Map<String, StoredMenu> = emptyMap(),
    )

    private val gson = Gson()
    private val players = mutableMapOf<UUID, StoredPlayer>()
    private val dirty = DirtyKeys<UUID>()

    init {
        load()
    }

    fun preset(playerId: UUID): MenuPreset {
        val name = players[playerId]?.preset ?: return MenuPreset.STANDARD
        return MenuPreset.entries.firstOrNull { it.name == name } ?: MenuPreset.STANDARD
    }

    /** Resolved layout for [menuId]; defaults/preset when the player never edited it. */
    fun getLayout(playerId: UUID, menuId: String): MenuLayout {
        val def = EditableMenus.menu(menuId) ?: return MenuLayout(emptyMap(), emptySet())
        val stored = players[playerId]?.menus?.get(menuId)
        val fallback = EditableMenus.presetLayout(def, preset(playerId))
        return if (stored == null) fallback else sanitize(def, stored, fallback)
    }

    fun moveButton(playerId: UUID, menuId: String, buttonId: String, targetSlot: Int): Boolean {
        val def = EditableMenus.menu(menuId) ?: return false
        if (buttonId !in def.buttonIds || targetSlot !in def.allowedSlots) return false
        ensureCustom(playerId)

        val layout = getLayout(playerId, menuId)
        val from = layout.slots[buttonId] ?: return false
        if (from == targetSlot) return true

        val slots = layout.slots.toMutableMap()
        val occupant = slots.entries.firstOrNull { it.value == targetSlot }?.key
        slots[buttonId] = targetSlot
        if (occupant != null && occupant != buttonId) slots[occupant] = from
        store(playerId, menuId, slots, layout.hidden)
        return true
    }

    fun toggleHidden(playerId: UUID, menuId: String, buttonId: String): Boolean {
        val def = EditableMenus.menu(menuId) ?: return false
        if (buttonId !in def.buttonIds) return false
        ensureCustom(playerId)

        val layout = getLayout(playerId, menuId)
        val hidden = layout.hidden.toMutableSet()
        if (!hidden.add(buttonId)) hidden.remove(buttonId)
        store(playerId, menuId, layout.slots, hidden)
        return true
    }

    fun setHidden(playerId: UUID, menuId: String, buttonId: String, hidden: Boolean): Boolean {
        val def = EditableMenus.menu(menuId) ?: return false
        if (buttonId !in def.buttonIds) return false
        ensureCustom(playerId)

        val layout = getLayout(playerId, menuId)
        val hiddenIds = layout.hidden.toMutableSet()
        if (hidden) hiddenIds.add(buttonId) else hiddenIds.remove(buttonId)
        store(playerId, menuId, layout.slots, hiddenIds)
        return true
    }

    /** Applies a preset to every editable menu (STANDARD also clears the stored overrides). */
    fun applyPreset(playerId: UUID, preset: MenuPreset) {
        if (preset == MenuPreset.CUSTOM) return
        if (preset == MenuPreset.STANDARD) {
            players.remove(playerId)
        } else {
            players[playerId] = StoredPlayer(preset = preset.name)
        }
        dirty.touch(playerId)
        markDirty()
    }

    /** Restores one menu to the standard layout (all buttons visible). */
    fun resetMenu(playerId: UUID, menuId: String) {
        val def = EditableMenus.menu(menuId) ?: return
        ensureCustom(playerId)
        val layout = EditableMenus.presetLayout(def, MenuPreset.STANDARD)
        store(playerId, menuId, layout.slots, layout.hidden)
    }

    /** Drops every layout and returns to the standard menu. */
    fun resetAll(playerId: UUID) {
        players.remove(playerId)
        dirty.touch(playerId)
        markDirty()
    }

    /**
     * Switches the player to a custom layout. On the first manual edit all
     * editable menus are materialised from the active preset, otherwise the
     * preset would be lost for the menus that were not edited.
     */
    private fun ensureCustom(playerId: UUID) {
        val current = players[playerId]
        if (current?.preset == MenuPreset.CUSTOM.name &&
            EditableMenus.menus.all { it.id in current.menus }
        ) return

        val source = preset(playerId)
        val menus = EditableMenus.menus.associate { def ->
            val layout = EditableMenus.presetLayout(def, source)
            def.id to StoredMenu(layout.slots, layout.hidden.toList())
        }
        players[playerId] = StoredPlayer(preset = MenuPreset.CUSTOM.name, menus = menus)
        dirty.touch(playerId)
        markDirty()
    }

    private fun store(playerId: UUID, menuId: String, slots: Map<String, Int>, hidden: Set<String>) {
        val current = players[playerId] ?: StoredPlayer(preset = MenuPreset.CUSTOM.name)
        val menus = current.menus.toMutableMap()
        menus[menuId] = StoredMenu(slots = slots, hidden = hidden.toList())
        players[playerId] = current.copy(preset = MenuPreset.CUSTOM.name, menus = menus)
        dirty.touch(playerId)
        markDirty()
    }

    /** Keeps foreign/legacy data from breaking a menu: valid unique slots only, fallback fills the rest. */
    private fun sanitize(def: EditableMenus.EditableMenuDef, stored: StoredMenu, fallback: MenuLayout): MenuLayout {
        val slots = LinkedHashMap<String, Int>()
        val used = mutableSetOf<Int>()

        for (button in def.buttons) {
            val slot = stored.slots[button.id]
            if (slot != null && slot in def.allowedSlots && used.add(slot)) slots[button.id] = slot
        }
        for (button in def.buttons) {
            if (button.id in slots) continue
            val preferred = fallback.slots[button.id] ?: button.defaultSlot
            val slot = if (preferred in def.allowedSlots && used.add(preferred)) {
                preferred
            } else {
                def.allowedSlots.firstOrNull { used.add(it) }
            } ?: continue
            slots[button.id] = slot
        }
        val hidden = stored.hidden.toSet().intersect(def.buttonIds)
        return MenuLayout(slots, hidden)
    }

    override fun loadFrom(connection: Connection) {
        players.clear()
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT player, preset, data FROM menu_layouts").use { rs ->
                while (rs.next()) {
                    try {
                        val playerId = UUID.fromString(rs.getString("player"))
                        players[playerId] = normalize(rs.getString("preset"), rs.getString("data"))
                    } catch (e: Exception) {
                        plugin.logger.warning(
                            "Could not load the menu layout for ${rs.getString("player")}: ${e.message}",
                        )
                    }
                }
            }
        }
        plugin.logger.info("Loaded menu layouts for ${players.size} player(s).")
    }

    private fun normalize(presetName: String?, data: String?): StoredPlayer {
        val preset = MenuPreset.entries.firstOrNull { it.name == presetName } ?: MenuPreset.STANDARD
        val decoded = try {
            if (data.isNullOrBlank()) null else gson.fromJson<StoredPlayer?>(data, StoredPlayer::class.java)
        } catch (e: Exception) {
            plugin.logger.warning("Ignoring malformed menu layout data: ${e.message}")
            null
        }
        val menus = decoded?.menus.orEmpty()
            .filterKeys { EditableMenus.menu(it) != null }
            .mapValues { (_, stored) ->
                val entry: StoredMenu? = stored
                StoredMenu(
                    slots = entry?.slots.orEmpty(),
                    hidden = entry?.hidden.orEmpty(),
                )
            }
        return StoredPlayer(preset = preset.name, menus = menus)
    }

    override fun writeTo(ops: MutableList<SqlOp>) {
        for (playerId in dirty.drain()) {
            val config = players[playerId]
            if (config == null || (config.preset == MenuPreset.STANDARD.name && config.menus.isEmpty())) {
                ops += SqlOp("DELETE FROM menu_layouts WHERE player = ?", playerId)
                continue
            }
            ops += SqlOp(
                "INSERT INTO menu_layouts (player, preset, data) VALUES (?, ?, ?) " +
                    "ON CONFLICT(player) DO UPDATE SET preset = excluded.preset, data = excluded.data",
                listOf(playerId, config.preset, JsonColumn.encode(config)),
            )
        }
    }
}
