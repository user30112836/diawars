package de.davidsw.diawars.menu

import org.bukkit.Material

/**
 * The menus whose buttons the players may rearrange or hide. Every button lives
 * in a content slot of the 54-slot menu ([contentSlots]); the navigation row
 * (back/close/forward) and the fixed editor button ([EDITOR_SLOT]) are never
 * part of a layout, so they cannot be moved or hidden.
 */
object EditableMenus {
    const val MAIN = "main"
    const val SETTINGS = "settings"
    const val TOGGLES = "toggles"
    const val VAULT = "vault"

    /** Bottom-right field inside the outer ring: opens the layout editor. */
    const val EDITOR_SLOT = 43

    /**
     * All slots a menu button may be placed in. [EDITOR_SLOT] is excluded: the
     * editor entry point occupies it in every editable menu.
     */
    val contentSlots: List<Int> = listOf(
        10, 11, 12, 13, 14, 15, 16,
        19, 20, 21, 22, 23, 24, 25,
        28, 29, 30, 31, 32, 33, 34,
        37, 38, 39, 40, 41, 42,
    )

    const val LEVEL_CORE = 0
    const val LEVEL_SECONDARY = 1
    const val LEVEL_ADVANCED = 2

    data class MenuButton(
        val id: String,
        val defaultSlot: Int,
        val material: Material,
        val label: String,
        /** 0 = core, 1 = secondary, 2 = advanced; presets hide the higher levels. */
        val level: Int = LEVEL_CORE,
    )

    data class EditableMenuDef(
        val id: String,
        val displayName: String,
        val buttons: List<MenuButton>,
    ) {
        val allowedSlots: List<Int> = contentSlots
        val buttonIds: Set<String> = buttons.map { it.id }.toSet()

        fun button(buttonId: String): MenuButton? = buttons.firstOrNull { it.id == buttonId }

        fun defaultSlots(): Map<String, Int> = buttons.associate { it.id to it.defaultSlot }
    }

    val main = EditableMenuDef(
        id = MAIN,
        displayName = "Hauptmenü",
        buttons = listOf(
            MenuButton("images", 20, Material.FILLED_MAP, "Bilder", LEVEL_SECONDARY),
            MenuButton("leaderboard", 21, Material.NETHER_STAR, "Bestenliste", LEVEL_SECONDARY),
            MenuButton("events", 22, Material.BEACON, "Events", LEVEL_CORE),
            MenuButton("lobby", 24, Material.LIME_BED, "Lobby", LEVEL_CORE),
            MenuButton("settings", 29, Material.COMPARATOR, "Einstellungen", LEVEL_CORE),
            MenuButton("vault", 31, Material.VAULT, "Vault-Verwaltung", LEVEL_ADVANCED),
            MenuButton("toggles", 33, Material.LEVER, "Trigger/Toggles", LEVEL_SECONDARY),
            MenuButton("report", 38, Material.COMPASS, "Melden", LEVEL_SECONDARY),
            MenuButton("bug", 40, Material.WRITABLE_BOOK, "Bug melden", LEVEL_ADVANCED),
            MenuButton("playtime", 41, Material.CLOCK, "Spielzeit", LEVEL_SECONDARY),
            MenuButton("mods", 42, Material.SPYGLASS, "Erlaubte Mods", LEVEL_ADVANCED),
            MenuButton("client_menu", 39, Material.CRAFTING_TABLE, "Client-Menü", LEVEL_SECONDARY),
        ),
    )

    val settings = EditableMenuDef(
        id = SETTINGS,
        displayName = "Einstellungen",
        buttons = listOf(
            MenuButton("border", 21, Material.END_ROD, "Border-Einstellungen", LEVEL_CORE),
            MenuButton("scoreboard", 23, Material.OAK_SIGN, "Sidebar-Einstellungen", LEVEL_CORE),
        ),
    )

    val toggles = EditableMenuDef(
        id = TOGGLES,
        displayName = "Trigger/Toggles",
        buttons = listOf(
            MenuButton("pvp", 19, Material.IRON_SWORD, "PvP", LEVEL_CORE),
            MenuButton("selfkill", 21, Material.BONE, "Self-kill", LEVEL_CORE),
            MenuButton("nightvision", 23, Material.ENDER_EYE, "Nachtsicht", LEVEL_SECONDARY),
            MenuButton("inventory", 25, Material.CHEST, "Inventar öffnen", LEVEL_ADVANCED),
        ),
    )

    val vault = EditableMenuDef(
        id = VAULT,
        displayName = "Vault-Verwaltung",
        buttons = listOf(
            MenuButton("list", 22, Material.CHEST, "Vault-Liste", LEVEL_CORE),
            MenuButton("claim", 38, Material.DIAMOND_BLOCK, "Vault beanspruchen", LEVEL_CORE),
            MenuButton("invite", 39, Material.PLAYER_HEAD, "Spieler einladen", LEVEL_SECONDARY),
            MenuButton("ban", 40, Material.IRON_BARS, "Spieler entfernen", LEVEL_ADVANCED),
            MenuButton("status", 41, Material.NETHER_STAR, "Vault-Status", LEVEL_SECONDARY),
            MenuButton("leave", 42, Material.OAK_DOOR, "Vault verlassen", LEVEL_CORE),
        ),
    )

    val menus: List<EditableMenuDef> = listOf(main, settings, toggles, vault)

    fun menu(menuId: String): EditableMenuDef? = menus.firstOrNull { it.id == menuId }

    /** Resolves a preset into concrete slots (all buttons, hidden ones included) and hidden ids. */
    fun presetLayout(def: EditableMenuDef, preset: MenuPreset): MenuLayout {
        val hidden = when (preset) {
            MenuPreset.STANDARD, MenuPreset.CUSTOM -> emptySet()
            MenuPreset.SIMPLE -> def.buttons
                .filter { it.level >= LEVEL_ADVANCED }
                .map { it.id }
                .toSet()
            MenuPreset.COMPACT -> def.buttons
                .filter { it.level >= LEVEL_SECONDARY }
                .map { it.id }
                .toSet()
        }
        val slots = if (preset == MenuPreset.COMPACT) compactSlots(def, hidden) else def.defaultSlots()
        return MenuLayout(slots = slots, hidden = hidden)
    }

    /** Centres the remaining core buttons on one content row. */
    private fun compactSlots(def: EditableMenuDef, hidden: Set<String>): Map<String, Int> {
        val slots = LinkedHashMap<String, Int>()
        val used = mutableSetOf<Int>()
        val visible = def.buttons.filter { it.id !in hidden }.sortedBy { it.defaultSlot }
        val start = (22 - (visible.size - 1) / 2).coerceAtLeast(19)
        visible.forEachIndexed { index, button ->
            val slot = start + index
            if (slot in contentSlots && used.add(slot)) slots[button.id] = slot
        }
        def.buttons.filter { it.id !in slots }.forEach { button ->
            val free = contentSlots.firstOrNull { used.add(it) } ?: button.defaultSlot
            slots[button.id] = free
        }
        return slots
    }
}

/**
 * One player's resolved layout for a menu: every button has a slot (so unhiding
 * is always possible and positions stay collision-free) and hidden buttons are
 * simply not rendered.
 */
data class MenuLayout(
    val slots: Map<String, Int>,
    val hidden: Set<String>,
) {
    /** Slot to draw the button in, or null when the button is hidden. */
    fun slotOf(buttonId: String): Int? = if (buttonId in hidden) null else slots[buttonId]

    /** Button whose resolved slot is [slot], regardless of whether it is hidden. */
    fun buttonAtSlot(slot: Int): String? = slots.entries.firstOrNull { it.value == slot }?.key

    /** Visible button at [slot]; hidden buttons do not react to normal menu clicks. */
    fun visibleButtonAt(slot: Int): String? =
        slots.entries.firstOrNull { it.value == slot && it.key !in hidden }?.key

    fun isHidden(buttonId: String): Boolean = buttonId in hidden
}

enum class MenuPreset(val displayName: String, val description: String) {
    STANDARD("Standard", "Alle Buttons an ihren Standardpositionen."),
    SIMPLE("Übersichtlich", "Blendet selten genutzte Buttons aus."),
    COMPACT("Kompakt", "Nur die wichtigsten Buttons, kompakt in der Mitte."),
    CUSTOM("Eigene Anordnung", "Vom Spieler selbst angepasst."),
}
