package de.davidsw.diawars.menu

import de.davidsw.diawars.Diawars
import de.davidsw.diawars.managers.VaultRegion
import de.davidsw.diawars.stores.VaultClaim
import de.davidsw.diawars.util.MenuUtils.item
import de.davidsw.diawars.util.MiniMessageHelper.mm
import de.davidsw.diawars.util.PlayerNameCache
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.inventory.Inventory
import java.util.UUID

/**
 * Shown before the vault menu when a player can access several vaults at once
 * (one owned plus any number of invitations). Selection is per-player view
 * state, like VaultListMenu's page — no persistence needed.
 */
class VaultSelectMenu(private val plugin: Diawars) {
    companion object {
        private val LIST_SLOTS = listOf(
            10, 11, 12, 13, 14, 15, 16,
            19, 20, 21, 22, 23, 24, 25,
            28, 29, 30, 31, 32, 33, 34,
        )
        private const val SLOT_CLAIM = 40
        private const val SLOT_PREV_PAGE = 37
        private const val SLOT_PAGE_INFO = 39
        private const val SLOT_NEXT_PAGE = 43
        private val ALL_SLOTS = LIST_SLOTS + listOf(SLOT_CLAIM, SLOT_PREV_PAGE, SLOT_PAGE_INFO, SLOT_NEXT_PAGE)
        private val PAGE_SIZE = LIST_SLOTS.size
    }

    private val selected = mutableMapOf<UUID, String>()
    private val choices = mutableMapOf<UUID, List<Pair<VaultClaim, Boolean>>>()
    private val currentPage = mutableMapOf<UUID, Int>()

    fun selected(player: Player): String? = selected[player.uniqueId]

    fun select(player: Player, vaultId: String) {
        selected[player.uniqueId] = vaultId
    }

    /** All vaults the player owns or was invited to, owned one first. */
    fun accessibleClaims(player: Player): List<Pair<VaultClaim, Boolean>> {
        val claims = plugin.store.vaultClaimStore
        val own = claims.getClaimByOwner(player.uniqueId)
        val result = mutableListOf<Pair<VaultClaim, Boolean>>()
        if (own != null) result += own to true
        claims.getClaimsInvitedTo(player.uniqueId)
            .filter { it.vaultId != own?.vaultId }
            .sortedBy { vaultDisplayName(it, plugin.vaultManager.getVaultById(it.vaultId)).lowercase() }
            .forEach { result += it to false }
        return result
    }

    /**
     * Selection first whenever the player was invited somewhere — including
     * being only invited to a single foreign vault without owning one (then
     * the chooser also offers claiming a nearby vault of their own).
     */
    fun needsSelection(player: Player): Boolean =
        plugin.store.vaultClaimStore.getClaimsInvitedTo(player.uniqueId).isNotEmpty()

    /** Drops per-player view state; logout may skip the close event. */
    fun clearCache(playerId: UUID) {
        selected.remove(playerId)
        choices.remove(playerId)
        currentPage.remove(playerId)
    }

    fun populateVaultSelectMenu(inv: Inventory, player: Player) {
        ALL_SLOTS.forEach { inv.setItem(it, null) }

        val accessible = accessibleClaims(player)
        val totalPages = if (accessible.isEmpty()) 1 else ((accessible.size - 1) / PAGE_SIZE) + 1
        val page = (currentPage[player.uniqueId] ?: 0).coerceIn(0, totalPages - 1)
        currentPage[player.uniqueId] = page
        val pageChoices = accessible.drop(page * PAGE_SIZE).take(PAGE_SIZE)
        choices[player.uniqueId] = pageChoices
        pageChoices.forEachIndexed { index, (claim, owner) ->
            val vault = plugin.vaultManager.getVaultById(claim.vaultId)
            val name = vaultDisplayName(claim, vault)
            val diamonds = plugin.store.vaultDiamondStore.getVaultCount(claim.vaultId)
            val role = if (owner) "<gold>Dein Vault</gold>" else "<aqua>Eingeladen</aqua>"
            inv.setItem(LIST_SLOTS[index], item(
                material = if (owner) Material.DIAMOND_BLOCK else Material.PLAYER_HEAD,
                name = if (owner) mm("<gold><bold>$name</bold></gold>") else mm("<aqua><bold>$name</bold></aqua>"),
                lore = listOf(
                    mm("<gray>Rolle: </gray>$role"),
                    mm("<gray>Besitzer: </gray><yellow>${PlayerNameCache.nameOf(claim.owner)}</yellow>"),
                    mm("<gray>Diamanten: </gray><aqua>$diamonds</aqua>"),
                    mm("<gray>Position: </gray><white>${vault?.let { vaultLocation(it) } ?: "-"}</white>"),
                    mm(""),
                    mm("<yellow>Klicken zum Öffnen</yellow>"),
                ),
                glow = owner,
            ))
        }
        if (accessible.isEmpty()) {
            inv.setItem(LIST_SLOTS[0], item(
                material = Material.GRAY_DYE,
                name = mm("<gray>Du hast Zugriff auf kein Vault</gray>"),
            ))
        }

        inv.setItem(SLOT_PREV_PAGE, item(
            material = if (page > 0) Material.ARROW else Material.GRAY_DYE,
            name = if (page > 0) mm("<yellow><bold>◄ Vorherige Seite</bold></yellow>") else mm("<dark_gray>Erste Seite</dark_gray>"),
        ))
        inv.setItem(SLOT_PAGE_INFO, item(
            material = Material.MAP,
            name = mm("<white><bold>Seite ${page + 1} / $totalPages</bold></white>"),
            lore = listOf(mm("<gray>${accessible.size} Vault(s) insgesamt</gray>")),
        ))
        inv.setItem(SLOT_NEXT_PAGE, item(
            material = if (page < totalPages - 1) Material.ARROW else Material.GRAY_DYE,
            name = if (page < totalPages - 1) mm("<yellow><bold>Nächste Seite ►</bold></yellow>") else mm("<dark_gray>Letzte Seite</dark_gray>"),
        ))

        val team = plugin.teamManager.getPlayerTeam(player.uniqueId)
        if (plugin.store.vaultClaimStore.getClaimByOwner(player.uniqueId) == null && team != null) {
            val nearby = plugin.vaultManager.findNearbyVault(player.location)
            val nearbyAvailable = nearby != null &&
                plugin.store.vaultClaimStore.getClaim(nearby.id) == null && nearby.team == team
            val claimLore = if (nearbyAvailable) {
                listOf(
                    mm("<gray>Verfügbares Vault in der Nähe:</gray>"),
                    mm("<gold>${nearby.displayName}</gold> <gray>bei</gray> <white>${vaultLocation(nearby)}</white>"),
                    mm(""),
                    mm("<yellow>Klicken zum Beanspruchen</yellow>"),
                )
            } else {
                listOf(mm("<gray>Beansprucht das Vault in deiner Nähe</gray>"))
            }
            inv.setItem(SLOT_CLAIM, item(
                material = Material.DIAMOND_BLOCK,
                name = mm("<green><bold>Vault beanspruchen</bold></green>"),
                lore = claimLore,
            ))
        }
    }

    fun handleVaultSelectClick(player: Player, slot: Int, inv: Inventory) {
        if (slot == SLOT_PREV_PAGE || slot == SLOT_NEXT_PAGE) {
            val delta = if (slot == SLOT_PREV_PAGE) -1 else 1
            currentPage[player.uniqueId] = (currentPage[player.uniqueId] ?: 0) + delta
            populateVaultSelectMenu(inv, player)
            return
        }
        if (slot == SLOT_CLAIM) {
            // Claim the nearby vault right away, then open it.
            val claimedId = plugin.menu.vaultMenu.claimNearby(player) ?: return
            plugin.menuManager.openVaultMenuSelected(player, claimedId)
            return
        }
        val index = LIST_SLOTS.indexOf(slot)
        if (index < 0) return
        val claim = choices[player.uniqueId]?.getOrNull(index) ?: return
        select(player, claim.first.vaultId)
        plugin.menuManager.openVaultMenuSelected(player, claim.first.vaultId)
    }

    private fun vaultDisplayName(claim: VaultClaim, vault: VaultRegion?) =
        claim.displayName.ifBlank { vault?.displayName ?: claim.vaultId }

    private fun vaultLocation(vault: VaultRegion): String =
        "${(vault.minX + vault.maxX) / 2} | ${(vault.minZ + vault.maxZ) / 2}"
}
