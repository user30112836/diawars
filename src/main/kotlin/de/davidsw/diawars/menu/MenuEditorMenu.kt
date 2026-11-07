package de.davidsw.diawars.menu

import de.davidsw.diawars.Diawars
import de.davidsw.diawars.util.MenuUtils.item
import de.davidsw.diawars.util.MiniMessageHelper.mm
import org.bukkit.Material
import org.bukkit.enchantments.Enchantment
import org.bukkit.entity.Player
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.ItemStack
import java.util.UUID

/**
 * The layout editor: a live preview of one editable menu whose buttons can be
 * moved (click, then click the target field; occupied fields swap) or hidden
 * (hide mode). The editor also offers the complexity presets.
 */
class MenuEditorMenu(private val plugin: Diawars) {

    private enum class Mode { MOVE, HIDE }

    private data class Session(
        var menuId: String,
        /** Menu the editor was opened from; drives the history entry on finish. */
        val originMenuId: String = menuId,
        var mode: Mode = Mode.MOVE,
        var selected: String? = null,
        var presets: Boolean = false,
    )

    private val sessions = mutableMapOf<UUID, Session>()

    fun begin(player: Player, menuId: String) {
        if (EditableMenus.menu(menuId) == null) return
        sessions[player.uniqueId] = Session(menuId)
    }

    fun clear(playerId: UUID) {
        sessions.remove(playerId)
    }

    fun populate(inv: Inventory, player: Player) {
        val session = sessions[player.uniqueId] ?: return
        val def = EditableMenus.menu(session.menuId) ?: return

        EditableMenus.contentSlots.forEach { inv.setItem(it, null) }
        for (slot in 45..53) inv.setItem(slot, null)

        if (session.presets) {
            populatePresets(inv, player, session, def)
        } else {
            populateLayout(inv, player, session, def)
        }
    }

    fun handleClick(player: Player, slot: Int, inv: Inventory) {
        val session = sessions[player.uniqueId] ?: return
        val def = EditableMenus.menu(session.menuId) ?: return

        if (session.presets) {
            handlePresetClick(player, slot, inv, session)
            return
        }

        when (slot) {
            45 -> setMode(player, inv, session, Mode.MOVE)
            46 -> setMode(player, inv, session, Mode.HIDE)
            47 -> {
                session.presets = true
                session.selected = null
                populate(inv, player)
            }
            48 -> switchMenu(player, inv, session, -1)
            49 -> finish(player, session)
            50 -> switchMenu(player, inv, session, 1)
            51 -> {
                plugin.store.menuLayoutStore.resetMenu(player.uniqueId, session.menuId)
                session.selected = null
                populate(inv, player)
                player.sendMessage(mm("<green>Das Menü wurde auf den Standard zurückgesetzt.</green>"))
            }
            52 -> {
                plugin.store.menuLayoutStore.resetAll(player.uniqueId)
                session.selected = null
                populate(inv, player)
                player.sendMessage(mm("<green>Alle Menüs wurden auf den Standard zurückgesetzt.</green>"))
            }
            in EditableMenus.contentSlots -> handleContentClick(player, inv, session, def, slot)
        }
    }

    /** Called when the edited menu changed or the editor inventory is closed. */
    private fun setMode(player: Player, inv: Inventory, session: Session, mode: Mode) {
        session.mode = mode
        session.selected = null
        populate(inv, player)
    }

    private fun handleContentClick(
        player: Player,
        inv: Inventory,
        session: Session,
        def: EditableMenus.EditableMenuDef,
        slot: Int,
    ) {
        val layout = plugin.store.menuLayoutStore.getLayout(player.uniqueId, session.menuId)
        val clicked = layout.buttonAtSlot(slot)

        if (session.mode == Mode.HIDE) {
            if (clicked != null) {
                plugin.store.menuLayoutStore.toggleHidden(player.uniqueId, session.menuId, clicked)
                if (session.selected == clicked) session.selected = null
                populate(inv, player)
            }
            return
        }

        val selected = session.selected
        if (selected == null) {
            // Hidden buttons are only editable in hide mode.
            if (clicked != null && !layout.isHidden(clicked)) {
                session.selected = clicked
                populate(inv, player)
            }
            return
        }
        if (clicked == selected) {
            session.selected = null
            populate(inv, player)
            return
        }
        if (slot in def.allowedSlots) {
            plugin.store.menuLayoutStore.moveButton(player.uniqueId, session.menuId, selected, slot)
            session.selected = null
            populate(inv, player)
        }
    }

    /** Switches the editor to the previous/next editable menu without leaving it. */
    private fun switchMenu(player: Player, inv: Inventory, session: Session, delta: Int) {
        val index = EditableMenus.menus.indexOfFirst { it.id == session.menuId }
        if (index < 0) return
        val target = EditableMenus.menus.getOrNull(index + delta) ?: return
        session.menuId = target.id
        session.selected = null
        session.presets = false
        populate(inv, player)
    }

    private fun finish(player: Player, session: Session) {
        sessions.remove(player.uniqueId)
        // A menu reached with the arrows was never part of the menu history;
        // opening it with memorize=true makes "Zurück" lead back to where the
        // player started editing.
        plugin.menuManager.openEditableMenu(
            player,
            session.menuId,
            memorize = session.menuId != session.originMenuId,
        )
    }

    /** Previous/next menu arrows in slots 48/50; grey panes when there is no neighbour. */
    private fun renderMenuNav(inv: Inventory, session: Session) {
        val index = EditableMenus.menus.indexOfFirst { it.id == session.menuId }
        val previous = EditableMenus.menus.getOrNull(index - 1)
        val next = EditableMenus.menus.getOrNull(index + 1)

        inv.setItem(48, if (previous != null) item(
            material = Material.ARROW,
            name = mm("<yellow><bold>← Vorheriges Menü</bold></yellow>"),
            lore = listOf(
                mm("<gray>Wechselt zu </gray><white>${previous.displayName}</white>"),
                mm("<gray>und bleibt im Bearbeiten-Modus.</gray>"),
            ),
        ) else item(Material.GRAY_STAINED_GLASS_PANE))

        inv.setItem(50, if (next != null) item(
            material = Material.ARROW,
            name = mm("<yellow><bold>Nächstes Menü →</bold></yellow>"),
            lore = listOf(
                mm("<gray>Wechselt zu </gray><white>${next.displayName}</white>"),
                mm("<gray>und bleibt im Bearbeiten-Modus.</gray>"),
            ),
        ) else item(Material.GRAY_STAINED_GLASS_PANE))
    }

    private fun populateLayout(
        inv: Inventory,
        player: Player,
        session: Session,
        def: EditableMenus.EditableMenuDef,
    ) {
        // Render the real menu first so the preview shows live values (counts,
        // toggle states, …), then mark hidden buttons and the current selection.
        when (def.id) {
            EditableMenus.MAIN -> plugin.menu.mainMenu.populateMainMenu(inv, player)
            EditableMenus.SETTINGS -> plugin.menu.settingsMenu.populateSettingsMenu(inv, player)
            EditableMenus.TOGGLES -> plugin.menu.togglesMenu.populateTogglesMenu(inv, player)
            EditableMenus.VAULT -> plugin.menu.vaultMenu.populateVaultMenu(inv, player)
        }

        val layout = plugin.store.menuLayoutStore.getLayout(player.uniqueId, def.id)
        for (button in def.buttons) {
            val slot = layout.slots[button.id] ?: continue
            if (layout.isHidden(button.id)) {
                inv.setItem(slot, hiddenItem(button))
            } else {
                val current = inv.getItem(slot)?.clone() ?: fallbackItem(button)
                inv.setItem(slot, decorate(current, button, session))
            }
        }
        renderLayoutControls(inv, player, session, layout)
    }

    private fun renderLayoutControls(inv: Inventory, player: Player, session: Session, layout: MenuLayout) {
        inv.setItem(45, modeItem(
            label = "Verschieben",
            active = session.mode == Mode.MOVE,
            description = "Klicke einen Button und dann ein Zielfeld.",
        ))
        inv.setItem(46, modeItem(
            label = "Ausblenden",
            active = session.mode == Mode.HIDE,
            description = "Klicke einen Button, um ihn ein-/auszublenden.",
        ))
        inv.setItem(47, item(
            material = Material.BOOK,
            name = mm("<light_purple><bold>Vorlagen</bold></light_purple>"),
            lore = listOf(
                mm("<gray>Fertige Anordnungen mit</gray>"),
                mm("<gray>unterschiedlicher Komplexität</gray>"),
                mm(""),
                mm("<yellow>Klicken zum Öffnen</yellow>"),
            ),
        ))
        renderMenuNav(inv, session)
        inv.setItem(49, item(
            material = Material.LIME_DYE,
            name = mm("<green><bold>Fertig</bold></green>"),
            lore = listOf(
                mm("<gray>Kehrt zum Menü zurück</gray>"),
            ),
            glow = true,
        ))
        inv.setItem(51, item(
            material = Material.ANVIL,
            name = mm("<red><bold>Menü zurücksetzen</bold></red>"),
            lore = listOf(
                mm("<gray>Stellt die Standardpositionen her</gray>"),
                mm("<gray>und zeigt alle Buttons wieder an</gray>"),
            ),
        ))
        inv.setItem(52, item(
            material = Material.TNT,
            name = mm("<red><bold>Alle Menüs zurücksetzen</bold></red>"),
            lore = listOf(
                mm("<gray>Setzt Positionen und Ausblendungen</gray>"),
                mm("<gray>in allen anpassbaren Menüs zurück</gray>"),
            ),
        ))

        val hiddenCount = layout.hidden.size
        inv.setItem(53, item(
            material = Material.PAPER,
            name = mm("<white><bold>${EditableMenus.menu(session.menuId)?.displayName ?: "Menü"}</bold></white>"),
            lore = listOf(
                mm("<gray>Vorlage: </gray><white>${plugin.store.menuLayoutStore.preset(player.uniqueId).displayName}</white>"),
                mm("<gray>Ausgeblendet: </gray><white>$hiddenCount</white>"),
                mm(""),
                mm("<gray>Mit den Pfeilen wechselst du das</gray>"),
                mm("<gray>Menü, ohne den Editor zu verlassen.</gray>"),
                mm("<dark_gray>Die Navigationsleiste bleibt fest.</dark_gray>"),
            ),
        ))
    }

    private fun populatePresets(
        inv: Inventory,
        player: Player,
        session: Session,
        def: EditableMenus.EditableMenuDef,
    ) {
        val current = plugin.store.menuLayoutStore.preset(player.uniqueId)
        val presets = listOf(MenuPreset.STANDARD, MenuPreset.SIMPLE, MenuPreset.COMPACT)
        presets.forEachIndexed { index, preset ->
            val slot = 21 + index * 2
            val hidden = EditableMenus.presetLayout(def, preset).hidden
            val hiddenText = if (hidden.isEmpty()) {
                "<gray>Alle Buttons sichtbar</gray>"
            } else {
                val labels = def.buttons.filter { it.id in hidden }.joinToString(", ") { it.label }
                "<gray>Ausgeblendet: </gray><white>$labels</white>"
            }
            inv.setItem(slot, item(
                material = presetMaterial(preset),
                name = mm("<aqua><bold>${preset.displayName}</bold></aqua>"),
                lore = listOf(
                    mm("<gray>${preset.description}</gray>"),
                    mm(hiddenText),
                    mm(""),
                    mm(if (current == preset) "<green>Ausgewählt</green>" else "<yellow>Klicken zum Anwenden</yellow>"),
                ),
                glow = current == preset,
            ))
        }
        inv.setItem(47, item(
            material = Material.ARROW,
            name = mm("<yellow><bold>Zurück zur Bearbeitung</bold></yellow>"),
            lore = listOf(mm("<gray>Kehrt zur Menü-Vorschau zurück</gray>")),
        ))
        renderMenuNav(inv, session)
        inv.setItem(49, item(
            material = Material.LIME_DYE,
            name = mm("<green><bold>Fertig</bold></green>"),
            lore = listOf(mm("<gray>Kehrt zum Menü zurück</gray>")),
            glow = true,
        ))
        inv.setItem(53, item(
            material = Material.PAPER,
            name = mm("<white><bold>Vorlagen</bold></white>"),
            lore = listOf(
                mm("<gray>Vorlagen gelten für alle</gray>"),
                mm("<gray>anpassbaren Menüs.</gray>"),
            ),
        ))
    }

    private fun handlePresetClick(
        player: Player,
        slot: Int,
        inv: Inventory,
        session: Session,
    ) {
        val presets = listOf(MenuPreset.STANDARD, MenuPreset.SIMPLE, MenuPreset.COMPACT)
        val index = when (slot) {
            21 -> 0
            23 -> 1
            25 -> 2
            else -> -1
        }
        if (index >= 0) {
            plugin.store.menuLayoutStore.applyPreset(player.uniqueId, presets[index])
            session.presets = false
            session.selected = null
            populate(inv, player)
            player.sendMessage(mm("<green>Vorlage </green><white>${presets[index].displayName}</white><green> angewendet.</green>"))
            return
        }
        if (slot == 47) {
            session.presets = false
            populate(inv, player)
            return
        }
        if (slot == 48 || slot == 50) {
            switchMenu(player, inv, session, if (slot == 48) -1 else 1)
            return
        }
        if (slot == 49) finish(player, session)
    }

    private fun modeItem(label: String, active: Boolean, description: String): ItemStack = item(
        material = if (active) Material.LIME_DYE else Material.GRAY_DYE,
        name = mm(if (active) "<green><bold>$label</bold></green>" else "<gray><bold>$label</bold></gray>"),
        lore = listOf(
            mm("<gray>$description</gray>"),
            mm(""),
            mm(if (active) "<yellow>Aktiv</yellow>" else "<yellow>Klicken zum Aktivieren</yellow>"),
        ),
        glow = active,
    )

    private fun presetMaterial(preset: MenuPreset): Material = when (preset) {
        MenuPreset.STANDARD -> Material.NETHER_STAR
        MenuPreset.SIMPLE -> Material.OAK_SIGN
        MenuPreset.COMPACT -> Material.SHULKER_BOX
        MenuPreset.CUSTOM -> Material.BARRIER
    }

    private fun fallbackItem(button: EditableMenus.MenuButton): ItemStack = item(
        material = button.material,
        name = mm("<white><bold>${button.label}</bold></white>"),
    )

    private fun hiddenItem(button: EditableMenus.MenuButton): ItemStack = item(
        material = button.material,
        name = mm("<gray><bold>${button.label}</bold></gray>"),
        lore = listOf(
            mm("<red>Ausgeblendet</red>"),
            mm(""),
            mm("<yellow>Im Ausblenden-Modus klicken,</yellow>"),
            mm("<yellow>um den Button wieder anzuzeigen.</yellow>"),
        ),
    )

    private fun decorate(item: ItemStack, button: EditableMenus.MenuButton, session: Session): ItemStack {
        val meta = item.itemMeta ?: return item
        val lore = (meta.lore() ?: emptyList()).toMutableList()
        lore += mm("")
        if (session.mode == Mode.MOVE) {
            lore += if (session.selected == button.id) {
                mm("<yellow>Ausgewählt – klicke ein Zielfeld</yellow>")
            } else {
                mm("<yellow>Klicken zum Auswählen</yellow>")
            }
            if (session.selected == button.id) {
                meta.addEnchant(Enchantment.UNBREAKING, 1, true)
            }
        } else {
            lore += mm("<yellow>Klicken zum Ausblenden</yellow>")
        }
        meta.lore(lore)
        item.itemMeta = meta
        return item
    }
}
