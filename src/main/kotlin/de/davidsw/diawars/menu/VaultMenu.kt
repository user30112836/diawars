package de.davidsw.diawars.menu

import de.davidsw.diawars.Diawars
import de.davidsw.diawars.managers.Team
import de.davidsw.diawars.managers.TextInputManager
import de.davidsw.diawars.stores.VaultClaim
import de.davidsw.diawars.util.MenuUtils.item
import de.davidsw.diawars.util.MiniMessageHelper.escape
import de.davidsw.diawars.util.MiniMessageHelper.mm
import de.davidsw.diawars.util.PlayerNameCache
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.ItemStack

class VaultMenu(private val plugin: Diawars) {
    companion object {
        const val BUTTON_LIST = "list"
        const val BUTTON_CLAIM = "claim"
        const val BUTTON_INVITE = "invite"
        const val BUTTON_BAN = "ban"
        const val BUTTON_STATUS = "status"
        const val BUTTON_LEAVE = "leave"
    }

    private fun layout(player: Player): MenuLayout =
        plugin.store.menuLayoutStore.getLayout(player.uniqueId, EditableMenus.VAULT)

    private fun place(inv: Inventory, layout: MenuLayout, buttonId: String, stack: ItemStack) {
        layout.slotOf(buttonId)?.let { inv.setItem(it, stack) }
    }

    /** Vault currently viewed: the chooser's pick, else the owned vault (or the only invitation). */
    private fun selectedClaim(player: Player): VaultClaim? {
        val claims = plugin.store.vaultClaimStore
        val selectedId = plugin.menu.vaultSelectMenu.selected(player)
        return selectedId?.let { claims.getClaim(it) }
            ?.takeIf { it.owner == player.uniqueId || player.uniqueId in it.invited }
            ?: claims.getClaimByOwner(player.uniqueId)
            ?: claims.getClaimsInvitedTo(player.uniqueId).singleOrNull()
    }

    fun populateVaultMenu(inv: Inventory, player: Player) {
        EditableMenus.contentSlots.forEach { inv.setItem(it, null) }
        val layout = layout(player)

        val claims = plugin.store.vaultClaimStore
        val team = plugin.teamManager.getPlayerTeam(player.uniqueId)
        val ownClaim = claims.getClaimByOwner(player.uniqueId)
        val invitedClaims = claims.getClaimsInvitedTo(player.uniqueId)
        val selectedClaim = selectedClaim(player)

        place(inv, layout, BUTTON_LIST, item(
            material = Material.CHEST,
            name     = mm("<gold><bold>Vault-Liste</bold></gold>"),
            glow = false,
        ))

        populateActions(
            inv, layout, team, ownClaim,
            canManage = selectedClaim?.owner == player.uniqueId,
            isMemberView = selectedClaim != null && selectedClaim.owner != player.uniqueId,
        )
        populateStatus(inv, layout, player, selectedClaim, invitedClaims)
    }

    private fun populateActions(
        inv: Inventory,
        layout: MenuLayout,
        team: Team?,
        ownClaim: VaultClaim?,
        canManage: Boolean,
        isMemberView: Boolean,
    ) {
        if (isMemberView) {
            place(inv, layout, BUTTON_CLAIM, actionItem(
                enabled = false,
                material = Material.BARRIER,
                name = "<red><bold>Vault freigeben</bold></red>",
                lore = listOf(mm("<gray>Nur der Besitzer kann dieses Vault freigeben</gray>")),
            ))
        } else if (ownClaim != null) {
            place(inv, layout, BUTTON_CLAIM, item(
                material = Material.BARRIER,
                name = mm("<red><bold>Vault freigeben</bold></red>"),
                lore = listOf(
                    mm("<gray>Gibt dein beanspruchtes Vault frei</gray>"),
                    mm(""),
                    mm("<yellow>Klicken zum Freigeben</yellow>"),
                ),
            ))
        } else {
            val canClaim = team != null
            place(inv, layout, BUTTON_CLAIM, actionItem(
                enabled = canClaim,
                material = Material.DIAMOND_BLOCK,
                name = "<green><bold>Vault beanspruchen</bold></green>",
                lore = if (canClaim) listOf(
                    mm("<gray>Beansprucht das Vault in deiner Nähe</gray>"),
                    mm(""),
                    mm("<yellow>Klicken zum Beanspruchen</yellow>"),
                ) else listOf(mm("<dark_gray>Du bist in keinem Team oder hast bereits ein Vault</dark_gray>")),
            ))
        }

        val canInvite = canManage
        place(inv, layout, BUTTON_INVITE, actionItem(
            enabled = canInvite,
            material = Material.PLAYER_HEAD,
            name = "<aqua><bold>Spieler einladen</bold></aqua>",
            lore = if (canInvite) listOf(
                mm("<gray>Lädt ein Teammitglied zu deinem Vault ein</gray>"),
                mm(""),
                mm("<yellow>Klicken zur Eingabe</yellow>"),
            ) else listOf(mm("<dark_gray>${if (isMemberView) "Nur der Besitzer kann Spieler einladen" else "Du hast kein Vault beansprucht"}</dark_gray>")),
        ))

        val canBan = canManage && ownClaim?.invited?.isNotEmpty() == true
        place(inv, layout, BUTTON_BAN, actionItem(
            enabled = canBan,
            material = Material.IRON_BARS,
            name = "<gold><bold>Spieler entfernen</bold></gold>",
            lore = if (canBan) listOf(
                mm("<gray>Entfernt einen eingeladenen Spieler</gray>"),
                mm(""),
                mm("<yellow>Klicken zur Eingabe</yellow>"),
            ) else listOf(mm("<dark_gray>${if (isMemberView) "Nur der Besitzer kann Spieler entfernen" else "Niemand ist eingeladen"}</dark_gray>")),
        ))

        place(inv, layout, BUTTON_LEAVE, actionItem(
            enabled = isMemberView,
            material = Material.OAK_DOOR,
            name = "<red><bold>Vault verlassen</bold></red>",
            lore = if (isMemberView) listOf(
                mm("<gray>Verlässt dieses eingeladene Vault</gray>"),
                mm(""),
                mm("<yellow>Klicken zum Verlassen</yellow>"),
            ) else listOf(mm("<dark_gray>Nur bei eingeladenen Vaults verfügbar</dark_gray>")),
        ))
    }

    private fun populateStatus(
        inv: Inventory,
        layout: MenuLayout,
        player: Player,
        selectedClaim: VaultClaim?,
        invitedClaims: List<VaultClaim>,
    ) {
        val diamonds = plugin.store.vaultDiamondStore
        val lore = mutableListOf<net.kyori.adventure.text.Component>()

        if (selectedClaim != null) {
            val vault = plugin.vaultManager.getVaultById(selectedClaim.vaultId)
            val vaultName = selectedClaim.displayName.ifBlank { vault?.displayName ?: selectedClaim.vaultId }
            val vaultDiamonds = diamonds.getVaultCount(selectedClaim.vaultId)
            val isOwner = selectedClaim.owner == player.uniqueId

            if (isOwner) {
                lore += mm("<gray>Dein Vault: </gray><gold>$vaultName</gold>")
            } else {
                lore += mm("<gray>Vault von </gray><yellow>${PlayerNameCache.nameOf(selectedClaim.owner)}</yellow><gray>: </gray><gold>$vaultName</gold>")
            }
            lore += mm("<gray>Diamanten: </gray><aqua>$vaultDiamonds</aqua>")
            // The owner always heads the player list, also in their own vault.
            val memberNames = listOf(PlayerNameCache.nameOf(selectedClaim.owner) + " (Besitzer)") +
                selectedClaim.invited.filter { it != selectedClaim.owner }.map { PlayerNameCache.nameOf(it) }
            lore += mm("<gray>Mitnutzer: </gray><white>${memberNames.joinToString(", ")}</white>")
        } else {
            lore += mm("<gray>Du hast kein Vault beansprucht</gray>")
        }

        if (invitedClaims.isNotEmpty()) {
            lore += mm("")
            lore += mm("<gray>Eingeladen zu:</gray>")
            invitedClaims.forEach { claim ->
                val vaultName = plugin.vaultManager.getVaultById(claim.vaultId)?.displayName ?: claim.vaultId
                val ownerName = PlayerNameCache.nameOf(claim.owner)
                lore += mm("<gray>- </gray><gold>$vaultName</gold> <gray>(von <white>$ownerName</white>)</gray>")
            }
        }

        place(inv, layout, BUTTON_STATUS, item(
            material = Material.NETHER_STAR,
            name = mm("<light_purple><bold>Dein Vault-Status</bold></light_purple>"),
            lore = lore,
        ))
    }

    fun handleVaultClick(player: Player, slot: Int, inv: Inventory) {
        when (layout(player).visibleButtonAt(slot)) {
            BUTTON_LIST -> plugin.menuManager.openVaultListMenu(player)

            BUTTON_CLAIM -> {
                val viewing = selectedClaim(player)
                if (viewing != null && viewing.owner != player.uniqueId) {
                    // Invited vault: nothing to claim/unclaim here — back to the chooser.
                    if (plugin.menu.vaultSelectMenu.needsSelection(player)) {
                        plugin.menuManager.openVaultSelectMenu(player)
                    }
                    return
                }
                handleClaim(player, inv)
            }

            BUTTON_INVITE -> {
                if (selectedClaim(player)?.owner != player.uniqueId) return
                plugin.textInputManager.openPrompt(player, TextInputManager.Prompt.VAULT_INVITE)
            }

            BUTTON_BAN -> {
                val claim = selectedClaim(player) ?: return
                if (claim.owner != player.uniqueId || claim.invited.isEmpty()) return
                plugin.textInputManager.openPrompt(player, TextInputManager.Prompt.VAULT_BAN)
            }

            BUTTON_LEAVE -> handleLeave(player, inv)
        }
    }

    private fun handleLeave(player: Player, inv: Inventory) {
        val viewing = selectedClaim(player) ?: return
        if (viewing.owner == player.uniqueId || player.uniqueId !in viewing.invited) return
        val vault = plugin.vaultManager.getVaultById(viewing.vaultId)
        val name = viewing.displayName.ifBlank { vault?.displayName ?: viewing.vaultId }
        val ownerId = viewing.owner
        plugin.store.vaultClaimStore.leave(viewing.vaultId, player.uniqueId)
        player.sendMessage(mm("<yellow>Du hast das Vault <gold>${escape(name)}</gold> verlassen.</yellow>"))
        plugin.messageManager.sendOrQueue(
            ownerId,
            "<yellow><yellow>${escape(player.name)}</yellow> hat dein Vault <gold>${escape(name)}</gold> verlassen.</yellow>",
            true,
            player,
        )
        val remaining = plugin.menu.vaultSelectMenu.accessibleClaims(player)
        plugin.menu.vaultSelectMenu.select(player, remaining.singleOrNull()?.first?.vaultId ?: "")
        if (plugin.menu.vaultSelectMenu.needsSelection(player)) {
            plugin.menuManager.openVaultSelectMenu(player)
        } else {
            populateVaultMenu(inv, player)
        }
    }

    private fun handleClaim(player: Player, inv: Inventory) {
        val claims = plugin.store.vaultClaimStore
        val team = plugin.teamManager.getPlayerTeam(player.uniqueId)
        if (team == null) {
            player.sendMessage(mm("<red>Du bist in keinem Team!</red>"))
            return
        }
        if (claims.hasClaimedAnyVault(player.uniqueId)) {
            val claim = claims.getClaimByOwner(player.uniqueId)
            if (claim == null) {
                player.sendMessage(mm("<red>Du hast kein Vault beansprucht!</red>"))
                return
            }
            val vaultName = plugin.vaultManager.getVaultById(claim.vaultId)?.displayName ?: claim.vaultId
            claims.unclaim(claim.vaultId)
            player.sendMessage(mm("<yellow>Du hast dein Vault <gold>$vaultName</gold> freigegeben.</yellow>"))
            populateVaultMenu(inv, player)
            return
        }

        claimNearby(player)?.let { vaultId ->
            plugin.menu.vaultSelectMenu.select(player, vaultId)
            populateVaultMenu(inv, player)
        }
    }

    /** Claims the nearby free vault for the player; returns its id, or null (reason already messaged). */
    fun claimNearby(player: Player): String? {
        val claims = plugin.store.vaultClaimStore
        val team = plugin.teamManager.getPlayerTeam(player.uniqueId)
        if (team == null) {
            player.sendMessage(mm("<red>Du bist in keinem Team!</red>"))
            return null
        }
        if (claims.hasClaimedAnyVault(player.uniqueId)) {
            player.sendMessage(mm("<red>Du hast bereits einen Vault beansprucht!</red>"))
            return null
        }
        val vault = plugin.vaultManager.findNearbyVault(player.location)
        if (vault == null) {
            player.sendMessage(mm("<red>Du musst in der Nähe eines Vaults stehen um es zu beanspruchen!</red>"))
            return null
        }
        if (vault.team != team) {
            player.sendMessage(mm("<red>Dieses Vault gehört nicht deinem Team!</red>"))
            return null
        }
        val existingClaim = claims.getClaim(vault.id)
        if (existingClaim != null) {
            val owner = PlayerNameCache.nameOf(existingClaim.owner)
            player.sendMessage(mm("<red>Dieses Vault wurde bereits von <yellow>$owner</yellow> beansprucht!</red>"))
            return null
        }
        claims.claim(vault.id, player.uniqueId)
        player.sendMessage(mm("<green>✓ Du hast das Vault <gold>${vault.displayName}</gold> beansprucht!</green>"))
        return vault.id
    }

    private fun actionItem(
        enabled: Boolean,
        material: Material,
        name: String,
        lore: List<net.kyori.adventure.text.Component>,
    ) = item(
        material = if (enabled) material else Material.GRAY_DYE,
        name = if (enabled) mm(name) else mm("<dark_gray><bold>Nicht verfügbar</bold></dark_gray>"),
        lore = lore,
        glow = false,
    )
}
