package de.davidsw.diawars.managers

import de.davidsw.diawars.Diawars
import de.davidsw.diawars.menu.EditableMenus
import de.davidsw.diawars.util.BedrockUtil
import de.davidsw.diawars.util.MenuUtils
import de.davidsw.diawars.util.MiniMessageHelper.mm
import net.kyori.adventure.text.Component
import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.inventory.Inventory
import java.util.UUID

class MenuManager(private val plugin: Diawars) {
    private var taskId = mutableMapOf<UUID, Int>()
    private var position = mutableMapOf<UUID, Int>()
    private val history = mutableMapOf<UUID, MutableList<Component>>()
    private val menuInvSwap = mutableMapOf<UUID, Boolean>()
    companion object {
        val TITLE_MAIN = mm("<green>Diawars</green>")
        val TITLE_BORDER = mm("<green>Border-Einstellungen</green>")
        val TITLE_SCOREBOARD = mm("<green>Sidebar-Einstellungen</green>")
        val TITLE_SETTINGS = mm("<green>Einstellungen</green>")
        val TITLE_TOGGLES = mm("<green>Trigger/Toggles</green>")
        val TITLE_EVENT = mm("<green>Events</green>")
        val TITLE_EVENT_CONFIG = mm("<green>Event-Konfiguration</green>")
        val TITLE_VAULT = mm("<green>Vault-Verwaltung</green>")
        val TITLE_VAULT_SELECT = mm("<green>Vault auswählen</green>")
        val TITLE_VAULT_LIST = mm("<green>Vault-Liste</green>")
        val TITLE_IMAGE = mm("<green>Bilder</green>")
        val TITLE_MENU_EDITOR = mm("<green>Menü bearbeiten</green>")

        /** Titles of menus whose buttons may be rearranged/hidden. */
        private val EDITABLE_TITLES = mapOf(
            TITLE_MAIN to EditableMenus.MAIN,
            TITLE_SETTINGS to EditableMenus.SETTINGS,
            TITLE_TOGGLES to EditableMenus.TOGGLES,
            TITLE_VAULT to EditableMenus.VAULT,
        )
    }

    fun openMainMenu(player: Player, memorize: Boolean = true) {
        val inv = openMenuInv(player, TITLE_MAIN, memorize)
        startUpdater({ plugin.menu.mainMenu.populateMainMenu(inv, player) }, player)
    }

    fun openBorderMenu(player: Player, memorize: Boolean = true) {
        val inv = openMenuInv(player, TITLE_BORDER, memorize)
        startUpdater({ plugin.menu.borderMenu.populateBorderMenu(inv, player) }, player)
    }

    fun openScoreboardMenu(player: Player, memorize: Boolean = true) {
        val inv = openMenuInv(player, TITLE_SCOREBOARD, memorize)
        startUpdater({ plugin.menu.scoreboardMenu.populateScoreboardMenu(inv, player) }, player)
    }

    fun openSettingsMenu(player: Player, memorize: Boolean = true) {
        val inv = openMenuInv(player, TITLE_SETTINGS, memorize)
        startUpdater({ plugin.menu.settingsMenu.populateSettingsMenu(inv, player) }, player)
    }

    fun openTogglesMenu(player: Player, memorize: Boolean = true) {
        val inv = openMenuInv(player, TITLE_TOGGLES, memorize)
        startUpdater({ plugin.menu.togglesMenu.populateTogglesMenu(inv, player) }, player)
    }

    fun openEventMenu(player: Player, memorize: Boolean = true) {
        val inv = openMenuInv(player, TITLE_EVENT, memorize)
        startUpdater({ plugin.menu.eventMenu.populateEventMenu(inv, player) }, player)
    }

    fun openEventConfigMenu(player: Player, memorize: Boolean = true) {   // NEW
        val inv = openMenuInv(player, TITLE_EVENT_CONFIG, memorize)
        startUpdater({ plugin.menu.eventConfigMenu.populateEventConfigMenu(inv, player) }, player)
    }

    /** Opens the vault menu, or the chooser first whenever an invitation exists. */
    fun openVaultMenu(player: Player, memorize: Boolean = true) {
        if (plugin.menu.vaultSelectMenu.needsSelection(player)) {
            openVaultSelectMenu(player, memorize)
            return
        }
        val inv = openMenuInv(player, TITLE_VAULT, memorize)
        startUpdater({ plugin.menu.vaultMenu.populateVaultMenu(inv, player) }, player)
    }

    /** Opens the vault menu for a vault picked in the chooser ("" = default/claim). */
    fun openVaultMenuSelected(player: Player, vaultId: String, memorize: Boolean = true) {
        plugin.menu.vaultSelectMenu.select(player, vaultId)
        val inv = openMenuInv(player, TITLE_VAULT, memorize)
        startUpdater({ plugin.menu.vaultMenu.populateVaultMenu(inv, player) }, player)
    }

    fun openVaultSelectMenu(player: Player, memorize: Boolean = true) {
        val inv = openMenuInv(player, TITLE_VAULT_SELECT, memorize)
        startUpdater({ plugin.menu.vaultSelectMenu.populateVaultSelectMenu(inv, player) }, player)
    }

    fun openVaultListMenu(player: Player, memorize: Boolean = true) {
        val inv = openMenuInv(player, TITLE_VAULT_LIST, memorize)
        startUpdater({ plugin.menu.vaultListMenu.populateVaultListMenu(inv, player) }, player)
    }

    fun openImageMenu(player: Player, memorize: Boolean = true) {
        // Bedrock players have no client mod for uploads; the whole image
        // feature is disabled for them (see ImageCommand).
        if (BedrockUtil.isBedrock(player)) {
            player.sendMessage(mm("<red>Die Bilder-Funktion ist auf Bedrock nicht verfügbar.</red>"))
            return
        }
        if (plugin.imageManager.isBanned(player.uniqueId)) {
            player.sendMessage(mm("<red>Du bist für die Bilder-Funktion gesperrt! Wende dich an einen Admin.</red>"))
            return
        }
        if (memorize) plugin.menu.imageMenu.resetPage(player)
        val inv = openMenuInv(player, TITLE_IMAGE, memorize)
        startUpdater({ plugin.menu.imageMenu.populateImageMenu(inv, player) }, player)
    }

    /** Opens the layout editor for [menuId]; it is not part of the back/forward history. */
    fun openMenuEditor(player: Player, menuId: String) {
        if (EditableMenus.menu(menuId) == null) return
        plugin.menu.menuEditor.begin(player, menuId)
        val inv = openMenuInv(player, TITLE_MENU_EDITOR, memorize = false)
        plugin.menu.menuEditor.populate(inv, player)
    }

    /** Opens an editable menu by its layout id (used by the editor's "Fertig" button). */
    fun openEditableMenu(player: Player, menuId: String, memorize: Boolean = false) {
        when (menuId) {
            EditableMenus.MAIN -> openMainMenu(player, memorize)
            EditableMenus.SETTINGS -> openSettingsMenu(player, memorize)
            EditableMenus.TOGGLES -> openTogglesMenu(player, memorize)
            EditableMenus.VAULT -> openVaultMenu(player, memorize)
        }
    }

    /** Layout id when [title] belongs to an editable menu, otherwise null. */
    fun editableMenuId(title: Component): String? = EDITABLE_TITLES[title]

    private fun openMenuInv(player: Player, title: Component, memorize: Boolean): Inventory {
        menuInvSwap[player.uniqueId] = true
        if (memorize) {
            val playerHistory: MutableList<Component> = history[player.uniqueId] ?: mutableListOf()
            val playerPosition = position[player.uniqueId] ?: -1
            while (playerHistory.size > playerPosition + 1) playerHistory.removeLast()
            playerHistory.add(title)
            history[player.uniqueId] = playerHistory
            position[player.uniqueId] = playerPosition + 1
        }
        val inv = Bukkit.createInventory(null, 54, title)
        fillBorder(inv, player)
        player.openInventory(inv)
        return inv
    }

    private fun startUpdater(func: () -> Unit, player: Player) {
        stopUpdater(player)
        func()
        // 40 ticks = 2 seconds (matches the scoreboard cadence): every open menu
        // re-renders all slots, so 1Hz doubled the cost of team sums, name
        // lookups and MiniMessage builds per viewer for no visible benefit.
        taskId[player.uniqueId] = plugin.server.scheduler.runTaskTimer(plugin, Runnable { func() }, 0L, 40L).taskId
    }

    fun stopUpdater(player: Player) {
        val playerTaskId = taskId[player.uniqueId] ?: return
        if (playerTaskId != -1) {
            plugin.server.scheduler.cancelTask(playerTaskId)
            taskId[player.uniqueId] = -1
        }
    }

    /** Removes all per-player menu state. Call on quit: logout may skip the close event. */
    fun cleanupPlayer(playerId: UUID) {
        taskId.remove(playerId)?.takeIf { it != -1 }?.let { plugin.server.scheduler.cancelTask(it) }
        position.remove(playerId)
        history.remove(playerId)
        menuInvSwap.remove(playerId)
        plugin.menu.menuEditor.clear(playerId)
    }

    fun navigate(player: Player, slot: Int) {
        when (slot) {
            48 -> back(player)
            49 -> close(player)
            50 -> next(player)
        }
    }

    fun emptyHistory(player: Player) {
        if (menuInvSwap[player.uniqueId] ?: false) {
            menuInvSwap[player.uniqueId] = false
            return
        }
        if (!history.containsKey(player.uniqueId) || !position.containsKey(player.uniqueId)) return
        history.remove(player.uniqueId)
        position.remove(player.uniqueId)
    }

    private fun back(player: Player) {
        val playerHistory = history[player.uniqueId] ?: return
        val playerPosition = position[player.uniqueId] ?: return
        if (playerPosition < 1) return
        val previousInventory = playerHistory[playerPosition - 1]
        position[player.uniqueId] = playerPosition - 1
        when (previousInventory) {
            TITLE_MAIN -> openMainMenu(player, false)
            TITLE_BORDER -> openBorderMenu(player, false)
            TITLE_SCOREBOARD -> openScoreboardMenu(player, false)
            TITLE_SETTINGS -> openSettingsMenu(player, false)
            TITLE_TOGGLES -> openTogglesMenu(player, false)
            TITLE_EVENT -> openEventMenu(player, false)
            TITLE_EVENT_CONFIG -> openEventConfigMenu(player, false)
            TITLE_VAULT -> openVaultMenuSelected(player, plugin.menu.vaultSelectMenu.selected(player) ?: "", false)
            TITLE_VAULT_SELECT -> openVaultSelectMenu(player, false)
            TITLE_VAULT_LIST -> openVaultListMenu(player, false)
            TITLE_IMAGE -> openImageMenu(player, false)
            else -> {}
        }
    }

    private fun close(player: Player) {
        player.closeInventory()
        stopUpdater(player)
    }

    private fun next(player: Player) {
        val playerHistory = history[player.uniqueId] ?: return
        val playerPosition = position[player.uniqueId] ?: return
        if (playerPosition >= playerHistory.size - 1) return
        val nextInventory = playerHistory[playerPosition + 1]
        position[player.uniqueId] = playerPosition + 1
        when (nextInventory) {
            TITLE_MAIN -> openMainMenu(player, false)
            TITLE_BORDER -> openBorderMenu(player, false)
            TITLE_SCOREBOARD -> openScoreboardMenu(player, false)
            TITLE_SETTINGS -> openSettingsMenu(player, false)
            TITLE_TOGGLES -> openTogglesMenu(player, false)
            TITLE_EVENT -> openEventMenu(player, false)
            TITLE_EVENT_CONFIG -> openEventConfigMenu(player, false)
            TITLE_VAULT -> openVaultMenuSelected(player, plugin.menu.vaultSelectMenu.selected(player) ?: "", false)
            TITLE_VAULT_SELECT -> openVaultSelectMenu(player, false)
            TITLE_VAULT_LIST -> openVaultListMenu(player, false)
            TITLE_IMAGE -> openImageMenu(player, false)
            else -> {}
        }
    }

    private fun fillBorder(inv: Inventory, player: Player) {
        val pane = MenuUtils.item(Material.GRAY_STAINED_GLASS_PANE)
        for (i in 0 until 9) inv.setItem(i, pane)
        for (i in 45 until 54) inv.setItem(i, pane)
        for (i in listOf(9, 18, 27, 36)) inv.setItem(i, pane)
        for (i in listOf(17, 26, 35, 44)) inv.setItem(i, pane)

        val playerHistory = history[player.uniqueId] ?: return
        val playerPosition = position[player.uniqueId] ?: return
        // Custom skull textures never resolve on Bedrock (Steve head) and
        // STRUCTURE_VOID has no Bedrock item at all, so Bedrock players get
        // plain vanilla items for the navigation row instead.
        val bedrock = BedrockUtil.isBedrock(player)
        if (playerPosition > 0) {
            inv.setItem(48, if (bedrock) MenuUtils.item(
                material = Material.ARROW,
                name = mm("<gray><bold>← Zurück</bold></gray>"),
            ) else MenuUtils.skullFromValue(
                value = "eyJ0ZXh0dXJlcyI6eyJTS0lOIjp7InVybCI6Imh0dHA6Ly90ZXh0dXJlcy5taW5lY3JhZnQubmV0L3RleHR1cmUvMTg5NGRhNjk1OTY1NDhjNzRkOTY0ZTk5YjdhNGM5MjE3NjEwZjFhMjdjOTkxZGZhNDRkYWE1ZGE3NzFkODI1In19fQ==",
                name = mm("<gray><bold>← Zurück</bold></gray>"),
            ))
        }
        inv.setItem(49, MenuUtils.item(
            material = if (bedrock) Material.BARRIER else Material.STRUCTURE_VOID,
            name = mm("<gray><bold>Schließen</bold></gray>"),
        ))
        if (playerHistory.size > playerPosition + 1) {
            inv.setItem(50, if (bedrock) MenuUtils.item(
                material = Material.ARROW,
                name = mm("<gray><bold>Weiter →</bold></gray>"),
            ) else MenuUtils.skullFromValue(
                value = "eyJ0ZXh0dXJlcyI6eyJTS0lOIjp7InVybCI6Imh0dHA6Ly90ZXh0dXJlcy5taW5lY3JhZnQubmV0L3RleHR1cmUvYzc0NTNhYzJkN2E0MmE5MzY3NGZiZjYyY2FmMzMxYzcxNDNkY2JiY2M0ZjJiYWJiYzJmNjViOTUxNzQyMTQifX19",
                name = mm("<gray><bold>Weiter →</bold></gray>"),
            ))
        }
    }
}