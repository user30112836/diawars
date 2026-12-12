package de.davidsw.diawars.menu

import de.davidsw.diawars.Diawars
import de.davidsw.diawars.managers.CountdownManager
import de.davidsw.diawars.managers.EventManager
import de.davidsw.diawars.managers.TextInputManager
import de.davidsw.diawars.util.BedrockUtil
import de.davidsw.diawars.util.MenuUtils.item
import de.davidsw.diawars.util.MiniMessageHelper.mm
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.ItemStack

class MainMenu(private val plugin: Diawars) {
    companion object {
        const val BUTTON_IMAGES = "images"
        const val BUTTON_EVENTS = "events"
        const val BUTTON_LOBBY = "lobby"
        const val BUTTON_SETTINGS = "settings"
        const val BUTTON_VAULT = "vault"
        const val BUTTON_TOGGLES = "toggles"
        const val BUTTON_REPORT = "report"
        const val BUTTON_BUG_REPORT = "bug"
        const val BUTTON_PLAYTIME = "playtime"
        const val BUTTON_LEADERBOARD = "leaderboard"
        const val BUTTON_MODS = "mods"
        const val BUTTON_CLIENT_MENU = "client_menu"
    }

    private fun layout(player: Player): MenuLayout =
        plugin.store.menuLayoutStore.getLayout(player.uniqueId, EditableMenus.MAIN)

    private fun place(inv: Inventory, layout: MenuLayout, buttonId: String, stack: ItemStack) {
        layout.slotOf(buttonId)?.let { inv.setItem(it, stack) }
    }

    fun populateMainMenu(inv: Inventory, player: Player) {
        EditableMenus.contentSlots.forEach { inv.setItem(it, null) }
        val layout = layout(player)

        // Images (disabled on Bedrock: no client mod for uploads; disabled
        // while banned: uploads and the menu are locked)
        if (BedrockUtil.isBedrock(player)) {
            place(inv, layout, BUTTON_IMAGES, item(
                material = Material.BARRIER,
                name = mm("<gray><bold>Bilder</bold></gray>"),
                lore = listOf(
                    mm("<gray>Auf Bedrock nicht verfügbar</gray>"),
                ),
                glow = false,
            ))
        } else if (plugin.imageManager.isBanned(player.uniqueId)) {
            place(inv, layout, BUTTON_IMAGES, item(
                material = Material.BARRIER,
                name = mm("<red><bold>Bilder</bold></red>"),
                lore = listOf(
                    mm("<red>Du bist für die Bilder-Funktion gesperrt!</red>"),
                    mm("<gray>Wende dich an einen Admin.</gray>"),
                ),
                glow = false,
            ))
        } else {
            val imageCount = plugin.imageManager.getImageCount(player.uniqueId)
            val imageLimit = plugin.store.imageLimitStore.getLimit(player.uniqueId)
            place(inv, layout, BUTTON_IMAGES, item(
                material = Material.FILLED_MAP,
                name = mm("<white><bold>Bilder</bold></white>"),
                lore = listOf(
                    mm("<gray>Deine hochgeladenen Bilder: </gray><white>$imageCount/$imageLimit</white>"),
                    mm("<gray>Karte per Klick erhalten</gray>"),
                    mm("<gray>Upload über die Client-Mod</gray>"),
                    mm(""),
                    mm("<yellow>Klicken zum Öffnen</yellow>"),
                ),
                glow = false,
            ))
        }

        // Events
        val eventSession = plugin.eventManager.getSession(player.uniqueId)
        val sessionText = when (eventSession?.mode) {
            EventManager.SessionMode.BUILD -> "<yellow>Baue an einem Event</yellow>"
            EventManager.SessionMode.REVIEW -> "<light_purple>Prüfst ein Event</light_purple>"
            EventManager.SessionMode.PLAY -> "<green>Nimmst an einem Event teil</green>"
            null -> "<gray>Kein aktives Event</gray>"
        }
        place(inv, layout, BUTTON_EVENTS, item(
            material = Material.BEACON,
            name = mm("<gold><bold>Events</bold></gold>"),
            lore = listOf(
                mm("<gray>Status: </gray>$sessionText"),
                mm(""),
                mm("<yellow>Klicken zum Öffnen</yellow>"),
            ),
            glow = false,
        ))

        // Lobby toggle (deactivated while the lobby is locked for this player,
        // e.g. during a running server-start countdown)
        val inEventSession = plugin.eventManager.getSession(player.uniqueId) != null
        val inLobby = plugin.lobbyManager.isInLobby(player.uniqueId)
        val lobbyLockedOut = inLobby && !inEventSession && plugin.lobbyManager.locked &&
            !player.hasPermission("diawars.admin")
        val countdown = plugin.countdownManager
        place(inv, layout, BUTTON_LOBBY, item(
            material = when {
                inEventSession -> Material.BARRIER
                lobbyLockedOut -> Material.BARRIER
                inLobby -> Material.RED_BED
                else -> Material.LIME_BED
            },
            name = mm(when {
                inEventSession -> "<gray><bold>Lobby</bold></gray>"
                lobbyLockedOut -> "<gray><bold>Lobby verlassen</bold></gray>"
                inLobby -> "<red><bold>Lobby verlassen</bold></red>"
                else -> "<green><bold>Lobby betreten</bold></green>"
            }),
            lore = when {
                inEventSession -> listOf(
                    mm("<gray>Verlasse zuerst dein Event</gray>"),
                    mm("<gray>um die Lobby zu betreten</gray>"),
                )
                lobbyLockedOut && countdown.isRunning() -> listOf(
                    mm("<gray>Serverstart in </gray><yellow>${CountdownManager.formatRemaining(countdown.remainingSeconds())}</yellow>"),
                    mm("<gray>Lobby verlassen erst nach dem Start möglich</gray>"),
                )
                lobbyLockedOut -> listOf(
                    mm("<gray>Die Lobby ist derzeit gesperrt</gray>"),
                    mm("<gray>Verlassen erst nach der Freigabe möglich</gray>"),
                )
                else -> listOf(
                    mm("<gray>Status: </gray>${if (inLobby) "<green>In der Lobby</green>" else "<red>Nicht in der Lobby</red>"}"),
                    mm(""),
                    mm("<yellow>Klicken zum ${if (inLobby) "Verlassen" else "Betreten"}</yellow>"),
                )
            },
            glow = false,
        ))

        // Settings
        place(inv, layout, BUTTON_SETTINGS, item(
            material = Material.COMPARATOR,
            name = mm("<green><bold>Einstellungen</bold></green>"),
            lore = listOf(
                mm("<gray>Border und Sidebar anpassen</gray>"),
                mm(""),
                mm("<yellow>Klicken zum Öffnen</yellow>"),
            ),
            glow = false,
        ))

        // Vault management
        val ownClaim = plugin.store.vaultClaimStore.getClaimByOwner(player.uniqueId)
        val invitedCount = plugin.store.vaultClaimStore.getClaimsInvitedTo(player.uniqueId).size
        val vaultLore = buildList {
            if (ownClaim != null) {
                val vaultName = plugin.vaultManager.getVaultById(ownClaim.vaultId)?.displayName ?: ownClaim.vaultId
                val vaultDiamonds = plugin.store.vaultDiamondStore.getVaultCount(ownClaim.vaultId)
                add(mm("<gray>Dein Vault: </gray><gold>$vaultName</gold>"))
                add(mm("<gray>Diamanten: </gray><aqua>$vaultDiamonds</aqua>"))
            } else {
                add(mm("<gray>Du hast noch kein Vault beansprucht</gray>"))
            }
            if (invitedCount > 0) add(mm("<gray>Eingeladen zu: </gray><aqua>$invitedCount Vault(s)</aqua>"))
            add(mm(""))
            add(mm("<yellow>Klicken zum Öffnen</yellow>"))
        }
        place(inv, layout, BUTTON_VAULT, item(
            material = Material.VAULT,
            name = mm("<gold><bold>Vault-Verwaltung</bold></gold>"),
            lore = vaultLore,
            glow = false,
        ))

        // Toggles
        place(inv, layout, BUTTON_TOGGLES, item(
            material = Material.LEVER,
            name = mm("<yellow><bold>Trigger/Toggles</bold></yellow>"),
            lore = listOf(
                mm("<gray>PvP, Self-kill, Nachtsicht</gray>"),
                mm("<gray>und Inventar</gray>"),
                mm(""),
                mm("<yellow>Klicken zum Öffnen</yellow>"),
            ),
            glow = false,
        ))

        // Report
        place(inv, layout, BUTTON_REPORT, item(
            material = Material.COMPASS,
            name = mm("<gold><bold>Melden</bold></gold>"),
            lore = listOf(
                mm("<gray>Melde Bild-Karten oder Spieler</gray>"),
                mm("<gray>mit Grund und Screenshot</gray>"),
                mm(""),
                mm("<yellow>Klicken öffnet den Report-Dialog</yellow>"),
            ),
            glow = false,
        ))

        // Bug report
        place(inv, layout, BUTTON_BUG_REPORT, item(
            material = Material.WRITABLE_BOOK,
            name = mm("<yellow><bold>Bug melden</bold></yellow>"),
            lore = listOf(
                mm("<gray>Melde einen Fehler im Plugin</gray>"),
                mm(""),
                mm("<yellow>Klicken zur Eingabe</yellow>"),
            ),
            glow = false,
        ))

        // Playtime
        val playtimeTotal = plugin.playtimeManager.getLiveTotalMs(player.uniqueId)
        val playtimeSession = plugin.playtimeManager.getCurrentLoginDuration(player.uniqueId)
        place(inv, layout, BUTTON_PLAYTIME, item(
            material = Material.CLOCK,
            name = mm("<aqua><bold>Spielzeit</bold></aqua>"),
            lore = listOf(
                mm("<gray>Gesamt: </gray><white>${plugin.playtimeManager.formatDuration(playtimeTotal)}</white>"),
                mm("<gray>Aktuelle Sitzung: </gray><white>${playtimeSession?.let { plugin.playtimeManager.formatDuration(it) } ?: "offline"}</white>"),
                mm(""),
                mm("<yellow>Klicken für Statistik</yellow>"),
            ),
            glow = false,
        ))

        // Leaderboards live in the client-mod menu; from here the button only
        // switches over (or explains why it cannot).
        if (plugin.menuGuiManager.canOpenGui(player)) {
            place(inv, layout, BUTTON_LEADERBOARD, item(
                material = Material.NETHER_STAR,
                name = mm("<gold><bold>Bestenliste</bold></gold>"),
                lore = listOf(
                    mm("<gray>Advancements, Spielzeit, Gegnerkills & Tode</gray>"),
                    mm("<gray>Die Top 3 erhalten Diamanten</gray>"),
                    mm(""),
                    mm("<yellow>Klicken zum Öffnen (Client-Mod)</yellow>"),
                ),
                glow = true,
            ))
        } else {
            place(inv, layout, BUTTON_LEADERBOARD, item(
                material = Material.BARRIER,
                name = mm("<gray><bold>Bestenliste</bold></gray>"),
                lore = listOf(
                    mm("<gray>Nur im Client-Mod-Menü verfügbar</gray>"),
                ),
                glow = false,
            ))
        }

        // Mod whitelist (disabled on Bedrock: no client mod for the dialog
        // and its requests)
        if (BedrockUtil.isBedrock(player)) {
            place(inv, layout, BUTTON_MODS, item(
                material = Material.BARRIER,
                name = mm("<gray><bold>Erlaubte Mods</bold></gray>"),
                lore = listOf(
                    mm("<gray>Auf Bedrock nicht verfügbar</gray>"),
                ),
                glow = false,
            ))
        } else {
            place(inv, layout, BUTTON_MODS, item(
                material = Material.SPYGLASS,
                name = mm("<aqua><bold>Erlaubte Mods</bold></aqua>"),
                lore = listOf(
                    mm("<gray>${pluralMods(plugin.modWhitelistManager.getAllowedMods().size)} auf diesem Server erlaubt</gray>"),
                    mm(""),
                    mm("<gray>Neue Mods kannst du im Dialog</gray>"),
                    mm("<gray>als Anfrage einreichen</gray>"),
                    mm(""),
                    mm("<yellow>Klicken zum Öffnen</yellow>"),
                ),
                glow = false,
            ))
        }
        // Switch back to the client-mod menu (modded Java players only).
        if (plugin.menuGuiManager.canOpenGui(player)) {
            place(inv, layout, BUTTON_CLIENT_MENU, item(
                material = Material.CRAFTING_TABLE,
                name = mm("<aqua><bold>Client-Menü</bold></aqua>"),
                lore = listOf(
                    mm("<gray>Öffnet das Menü der Client-Mod</gray>"),
                    mm(""),
                    mm("<yellow>Klicken zum Wechseln</yellow>"),
                ),
                glow = false,
            ))
        }
    }

    /** "1 Mod" / "27 Mods" for the whitelist button lore. */
    private fun pluralMods(count: Int): String = "$count Mod${if (count == 1) "" else "s"}"

    fun handleMainClick(player: Player, slot: Int) {
        when (layout(player).visibleButtonAt(slot)) {
            BUTTON_CLIENT_MENU -> {
                player.closeInventory()
                plugin.menuGuiManager.openGui(player, "client")
            }
            BUTTON_IMAGES -> {
                // Disabled button (Bedrock or banned): the lore explains why,
                // just close instead of opening the image menu.
                if (BedrockUtil.isBedrock(player) || plugin.imageManager.isBanned(player.uniqueId)) {
                    player.closeInventory()
                } else {
                    plugin.menuManager.openImageMenu(player)
                }
            }

            BUTTON_EVENTS -> plugin.menuManager.openEventMenu(player)

            BUTTON_LOBBY -> {
                if (plugin.eventManager.getSession(player.uniqueId) != null) return

                if (plugin.lobbyManager.isInLobby(player.uniqueId)) {
                    if (plugin.lobbyManager.locked && !player.hasPermission("diawars.admin")) {
                        player.sendMessage(mm("<red>Die Lobby ist derzeit gesperrt! Du kannst sie nicht verlassen.</red>"))
                    } else if (plugin.lobbyManager.leaveLobby(player)) {
                        player.closeInventory()
                        player.sendMessage(mm("<green>Du hast die Lobby verlassen.</green>"))
                    }
                } else {
                    if (plugin.pvpManager.isInFight(player.uniqueId)) {
                        val remaining = plugin.pvpManager.fightTimeRemainingText(player.uniqueId)
                        player.sendMessage(mm("""
                            <red>Du kannst die Lobby nicht während eines Kampfes betreten!</red>

                            <gray>Verbleibende Zeit:</gray><yellow>$remaining</yellow>
                        """.trimIndent()))
                    } else if (plugin.lobbyManager.sendToLobby(player)) {
                        player.closeInventory()
                        player.sendMessage(mm("<green>Willkommen in der Lobby!</green>"))
                    } else {
                        player.sendMessage(mm("<red>Die Lobby konnte nicht geladen werden!</red>"))
                    }
                }
            }

            BUTTON_SETTINGS -> plugin.menuManager.openSettingsMenu(player)

            BUTTON_VAULT -> plugin.menuManager.openVaultMenu(player)

            BUTTON_TOGGLES -> plugin.menuManager.openTogglesMenu(player)

            BUTTON_REPORT -> plugin.reportManager.openDialog(player)

            BUTTON_BUG_REPORT -> plugin.textInputManager.openPrompt(player, TextInputManager.Prompt.BUG_REPORT)

            BUTTON_PLAYTIME -> {
                player.closeInventory()
                plugin.playtimeManager.openStats(player)
            }

            BUTTON_LEADERBOARD -> {
                if (plugin.menuGuiManager.canOpenGui(player)) {
                    player.closeInventory()
                    plugin.menuGuiManager.openGui(player, "leaderboard")
                } else {
                    player.closeInventory()
                    player.sendMessage(mm("<yellow>Die Bestenliste ist nur im Client-Mod-Menü verfügbar.</yellow>"))
                }
            }

            BUTTON_MODS -> {
                // Disabled button (Bedrock): the lore explains why, just close.
                if (BedrockUtil.isBedrock(player)) {
                    player.closeInventory()
                } else {
                    plugin.modWhitelistManager.openDialog(player)
                }
            }
        }
    }
}
