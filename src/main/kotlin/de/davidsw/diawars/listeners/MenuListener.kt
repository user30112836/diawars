package de.davidsw.diawars.listeners

import de.davidsw.diawars.Diawars
import de.davidsw.diawars.managers.MenuManager
import de.davidsw.diawars.menu.EditableMenus
import net.kyori.adventure.text.Component
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.inventory.InventoryClickEvent
import org.bukkit.event.inventory.InventoryCloseEvent
import org.bukkit.event.player.PlayerQuitEvent

class MenuListener(private val plugin: Diawars): Listener {
    private val clickHandlers: Map<Component, (InventoryClickEvent, Player, Int) -> Unit> = mapOf(
        MenuManager.TITLE_MAIN to { _, player, slot ->
            plugin.menu.mainMenu.handleMainClick(player, slot)
        },
        MenuManager.TITLE_BORDER to { event, player, slot ->
            plugin.menu.borderMenu.handleBorderClick(player, slot, event.inventory)
        },
        MenuManager.TITLE_SCOREBOARD to { event, player, slot ->
            plugin.menu.scoreboardMenu.handleScoreboardClick(player, slot, event.inventory)
        },
        MenuManager.TITLE_SETTINGS to { _, player, slot ->
            plugin.menu.settingsMenu.handleSettingsClick(player, slot)
        },
        MenuManager.TITLE_TOGGLES to { event, player, slot ->
            plugin.menu.togglesMenu.handleTogglesClick(player, slot, event.inventory)
        },
        MenuManager.TITLE_EVENT to { event, player, slot ->
            plugin.menu.eventMenu.handleEventClick(player, slot, event.inventory)
        },
        MenuManager.TITLE_EVENT_CONFIG to { event, player, slot ->
            plugin.menu.eventConfigMenu.handleEventConfigClick(player, slot, event.inventory, event.click.isRightClick)
        },
        MenuManager.TITLE_VAULT to { event, player, slot ->
            plugin.menu.vaultMenu.handleVaultClick(player, slot, event.inventory)
        },
        MenuManager.TITLE_VAULT_LIST to { event, player, slot ->
            plugin.menu.vaultListMenu.handleVaultListClick(player, slot, event.inventory)
        },
        MenuManager.TITLE_IMAGE to { event, player, slot ->
            plugin.menu.imageMenu.handleImageClick(player, slot, event.inventory)
        },
        MenuManager.TITLE_MENU_EDITOR to { event, player, slot ->
            plugin.menu.menuEditor.handleClick(player, slot, event.inventory)
        },
    )

    private val managedMenus: Set<Component> = clickHandlers.keys

    @EventHandler(priority = EventPriority.HIGH)
    fun onInventoryClick(event: InventoryClickEvent) {
        val handler = clickHandlers[event.view.title()] ?: return

        event.isCancelled = true

        val slot = event.rawSlot
        if (slot !in 0 until 54) return

        val player = event.whoClicked as Player

        // Editor navigation buttons live in the same bottom row as back/close/
        // next, so the editor handles its own control slots.
        val inEditor = event.view.title() == MenuManager.TITLE_MENU_EDITOR
        if (!inEditor && slot in 48..50) {
            plugin.menuManager.navigate(player, slot)
            return
        }

        // Fixed "Menü anpassen" button: opens the layout editor for the current menu.
        if (slot == EditableMenus.EDITOR_SLOT) {
            val menuId = plugin.menuManager.editableMenuId(event.view.title())
            if (menuId != null) {
                plugin.menuManager.openMenuEditor(player, menuId)
                return
            }
        }

        handler(event, player, slot)
    }

    @EventHandler(priority = EventPriority.LOWEST)
    fun onInventoryClose(event: InventoryCloseEvent) {
        if (event.view.title() !in managedMenus) return

        val player = event.player as Player
        plugin.menuManager.stopUpdater(player)
        plugin.menuManager.emptyHistory(player)
        if (event.view.title() == MenuManager.TITLE_MENU_EDITOR) {
            plugin.menu.menuEditor.clear(player.uniqueId)
        }
    }

    @EventHandler
    fun onPlayerQuit(event: PlayerQuitEvent) {
        // Logout may skip InventoryCloseEvent: cancel the per-viewer updater and
        // drop all per-player view state so neither tasks nor caches leak.
        val playerId = event.player.uniqueId
        plugin.menuManager.cleanupPlayer(playerId)
        plugin.menu.menuEditor.clear(playerId)
        plugin.menu.vaultListMenu.clearCache(playerId)
        plugin.menu.eventMenu.clearCache(playerId)
        plugin.menu.imageMenu.clearCache(playerId)
        runCatching { plugin.menuGuiManager.clearPlayer(playerId) }
    }
}