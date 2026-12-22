package de.davidsw.diawars.managers

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import de.davidsw.diawars.Diawars
import de.davidsw.diawars.listeners.ImageListener
import de.davidsw.diawars.listeners.MenuModListener
import de.davidsw.diawars.stores.EventPotionEffect
import de.davidsw.diawars.stores.EventState
import de.davidsw.diawars.stores.LeaderboardCategory
import de.davidsw.diawars.stores.LeaderboardPeriod
import de.davidsw.diawars.stores.PlaytimeMode
import de.davidsw.diawars.stores.ScoreboardComponent
import de.davidsw.diawars.stores.ScoreboardPreference
import de.davidsw.diawars.stores.VaultClaim
import de.davidsw.diawars.util.DateTimeParser
import de.davidsw.diawars.util.MiniMessageHelper.escape
import de.davidsw.diawars.util.MiniMessageHelper.mm
import de.davidsw.diawars.util.PlayerNameCache
import org.bukkit.GameMode
import org.bukkit.entity.Player
import java.util.Base64
import java.util.UUID

/**
 * Bridges the player menus into the client-mod GUI. The mod fetches
 * sections (JSON) and sends actions; answers go out as
 * {@code diawars:menu_data}. Actions call the managers/stores directly.
 */
class MenuGuiManager(private val plugin: Diawars) {

    companion object {
        /** Fallback until the client mod reports how many rows fit on screen. */
        private const val DEFAULT_IMAGE_GUI_ROWS = 6
    }

    /** Rows the client mod can actually show, reported once per screen/init. */
    private val pageRows = mutableMapOf<UUID, Int>()

    /** One-shot image-get error, carried by the next "image" section instead of chat. */
    private val pendingImageErrors = mutableMapOf<UUID, String>()

    /** One-shot image-get success, carried by the next "image" section instead of chat. */
    private val pendingImageSuccesses = mutableMapOf<UUID, String>()

    private data class GalleryEntry(val file: String, val label: String, var mapId: Int)
    private data class GalleryGroup(val label: String, val parts: MutableList<GalleryEntry>, val isGroup: Boolean)

    /** Split uploads are stored as "base (k)" — show them as one gallery row. */
    private val splitPartRegex = Regex("^(.+) \\((\\d+)\\)$")

    fun setImageRows(player: Player, rows: Int) {
        pageRows[player.uniqueId] = rows.coerceIn(1, 12)
    }

    /** Page size reported by the current client screen (gallery-style handshakes). */
    private fun reportedRows(player: Player): Int =
        pageRows[player.uniqueId] ?: DEFAULT_IMAGE_GUI_ROWS

    fun canOpenGui(player: Player): Boolean =
        MenuModListener.OPEN_CHANNEL in player.listeningPluginChannels

    fun openGui(player: Player, screen: String = "main"): Boolean {
        if (!canOpenGui(player)) return false
        // Whenever an invitation exists the mod gets the chooser first
        // (including a lone foreign invitation, without an owned vault).
        val target = if (screen == "vault" &&
            plugin.store.vaultClaimStore.getClaimsInvitedTo(player.uniqueId).isNotEmpty()) {
            "vault_select"
        } else {
            screen
        }
        val payload = JsonObject().apply { addProperty("screen", target) }
        return send(player, MenuModListener.OPEN_CHANNEL, payload)
    }

    fun handleFetch(player: Player, section: String, filter: String) {
        plugin.server.scheduler.runTask(plugin, Runnable {
            // Section data (including gallery image names) is client-mod only.
            if (!player.isOnline || !canOpenGui(player)) return@Runnable
            val data = try {
                buildSection(player, section, filter)
            } catch (e: Exception) {
                plugin.logger.warning("Menu GUI section '$section' failed for ${player.name}: ${e.message}")
                JsonObject().apply { addProperty("error", "Daten konnten nicht geladen werden.") }
            }
            sendData(player, section, filter, data)
        })
    }

    fun handleAction(player: Player, doc: JsonObject) {
        plugin.server.scheduler.runTask(plugin, Runnable {
            // Same gates as fetch/preview: client-mod only (canOpenGui) plus
            // the standard player permission. Payloads are forgeable by any
            // modified client, so a revoked diawars.use must cut menu actions
            // off here too, not just at the command declarations.
            if (!player.isOnline || !canOpenGui(player)) return@Runnable
            if (!player.hasPermission("diawars.use")) {
                player.sendMessage(mm("<red>Keine Berechtigung für das Menü.</red>"))
                return@Runnable
            }
            val menu = doc.string("menu") ?: return@Runnable
            val action = doc.string("action") ?: return@Runnable
            try {
                dispatchAction(player, menu, action, doc)
            } catch (e: Exception) {
                plugin.logger.warning("Menu GUI action '$menu/$action' failed for ${player.name}: ${e.message}")
                player.sendMessage(mm("<red>Aktion konnte nicht ausgeführt werden.</red>"))
            }
        })
    }

    private fun buildSection(player: Player, section: String, filter: String): JsonObject = when (section) {
        "main" -> buildMain(player)
        "settings" -> buildSettings(player)
        "toggles" -> buildToggles(player)
        "vault" -> buildVault(player, filter)
        "vault_select" -> buildVaultSelect(player, filter)
        "vault_list" -> buildVaultList(player, filter)
        "vault_detail" -> buildVaultDetail(player, filter)
        "border" -> buildBorder(player)
        "scoreboard" -> buildScoreboard(player)
        "events" -> buildEvents(player)
        "event_config" -> buildEventConfig(player, filter)
        "leaderboard" -> buildLeaderboard(player, filter)
        "rules" -> plugin.rulesManager.buildSection(filter)
        "image" -> buildImage(player, filter)
        else -> JsonObject().apply { addProperty("error", "Unbekannter Bereich.") }
    }

    // ------------------------------------------------------------------
    // Sections
    // ------------------------------------------------------------------

    private fun buildMain(player: Player): JsonObject {
        val session = plugin.eventManager.getSession(player.uniqueId)
        val inEvent = session != null
        val inLobby = plugin.lobbyManager.isInLobby(player.uniqueId)
        val ownClaim = plugin.store.vaultClaimStore.getClaimByOwner(player.uniqueId)
        val imageBanned = plugin.imageManager.isBanned(player.uniqueId)

        // Slot order only (the client groups by tab and sorts by slot).
        val defaultSlots = mapOf(
            "images" to 20, "leaderboard" to 21, "events" to 22, "lobby" to 24,
            "settings" to 29, "vault" to 31, "toggles" to 33, "report" to 38,
            "bug" to 40, "playtime" to 41, "mods" to 42, "rules" to 43,
        )

        val buttons = JsonArray()
        fun btn(id: String, label: String, icon: String, lore: List<String>, enabled: Boolean = true, glow: Boolean = false) {
            val slot = defaultSlots[id] ?: return
            buttons.add(JsonObject().apply {
                addProperty("id", id)
                addProperty("label", label)
                addProperty("icon", icon)
                addProperty("enabled", enabled)
                addProperty("glow", glow)
                addProperty("slot", slot)
                add("lore", JsonArray().apply { lore.forEach { add(it) } })
            })
        }

        if (imageBanned) {
            btn("images", "Bilder", "barrier", listOf("Du bist für die Bilder-Funktion gesperrt!", "Wende dich an einen Admin."), enabled = false)
        } else {
            val count = plugin.imageManager.getImageCount(player.uniqueId)
            val limit = plugin.store.imageLimitStore.getLimit(player.uniqueId)
            btn("images", "Bilder", "filled_map", listOf("Deine hochgeladenen Bilder: $count/$limit", "Bild per Klick erhalten", "Upload über die Client-Mod"))
        }

        val sessionText = when (session?.mode) {
            EventManager.SessionMode.BUILD -> "Baue an einem Event"
            EventManager.SessionMode.REVIEW -> "Prüfst ein Event"
            EventManager.SessionMode.PLAY -> "Nimmst an einem Event teil"
            null -> "Kein aktives Event"
        }
        btn("events", "Events", "beacon", listOf("Status: $sessionText"))

        val countdown = plugin.countdownManager
        val lobbyLockedOut = inLobby && !inEvent && plugin.lobbyManager.locked &&
            !player.hasPermission("diawars.admin")
        val lobbyLabel = when {
            inEvent -> "Lobby"
            inLobby -> "Lobby verlassen"
            else -> "Lobby betreten"
        }
        val lobbyIcon = when {
            inEvent -> "barrier"
            lobbyLockedOut -> "barrier"
            inLobby -> "red_bed"
            else -> "lime_bed"
        }
        val lobbyLore = when {
            inEvent -> listOf("Verlasse zuerst dein Event", "um die Lobby zu betreten")
            lobbyLockedOut && plugin.warManager.holdsLobby -> listOf(
                "Die Kriegszeit wird vorbereitet bzw. die Welt zurückgesetzt",
                "Lobby verlassen erst danach moeglich",
            )
            lobbyLockedOut && countdown.isRunning() -> listOf(
                "Serverstart in ${CountdownManager.formatRemaining(countdown.remainingSeconds())}",
                "Lobby verlassen erst nach dem Start möglich",
            )
            lobbyLockedOut -> listOf("Die Lobby ist derzeit gesperrt", "Verlassen erst nach der Freigabe möglich")
            else -> listOf("Status: ${if (inLobby) "In der Lobby" else "Nicht in der Lobby"}", "Klicken zum ${if (inLobby) "Verlassen" else "Betreten"}")
        }
        btn("lobby", lobbyLabel, lobbyIcon, lobbyLore, enabled = !inEvent && !lobbyLockedOut)

        btn("settings", "Einstellungen", "comparator", listOf("Border und Sidebar anpassen"))

        val invitedCount = plugin.store.vaultClaimStore.getClaimsInvitedTo(player.uniqueId).size
        val vaultLore = buildList {
            if (ownClaim != null) {
                val vaultName = plugin.vaultManager.getVaultById(ownClaim.vaultId)?.displayName ?: ownClaim.vaultId
                val vaultDiamonds = plugin.store.vaultDiamondStore.getVaultCount(ownClaim.vaultId)
                add("Dein Vault: $vaultName")
                add("Diamanten: $vaultDiamonds")
            } else {
                add("Du hast noch kein Vault beansprucht")
            }
            if (invitedCount > 0) add("Eingeladen zu: $invitedCount Vault(s)")
        }
        btn("vault", "Vault-Verwaltung", "vault", vaultLore)

        btn("toggles", "Trigger/Toggles", "lever", listOf("PvP, Self-kill, Nachtsicht", "und Inventar"))
        btn("report", "Melden", "compass", listOf("Melde Bilder oder Spieler", "mit Grund und Screenshot"))
        btn("bug", "Bug melden", "writable_book", listOf("Melde einen Fehler im Plugin"))

        val playtimeTotal = plugin.playtimeManager.getLiveTotalMs(player.uniqueId)
        val playtimeSession = plugin.playtimeManager.getCurrentLoginDuration(player.uniqueId)
        val playtimeModes = plugin.playtimeManager.getLiveTotalsByMode(player.uniqueId)
        btn("playtime", "Spielzeit", "clock", listOf(
            "Gesamt: ${plugin.playtimeManager.formatDuration(playtimeTotal)}",
            "Spielen: ${plugin.playtimeManager.formatDuration(playtimeModes[PlaytimeMode.PLAYING] ?: 0L)}",
            "Bauen: ${plugin.playtimeManager.formatDuration(playtimeModes[PlaytimeMode.BUILDING] ?: 0L)}",
            "Aktuelle Sitzung: ${playtimeSession?.let { plugin.playtimeManager.formatDuration(it) } ?: "offline"}",
        ))

        btn("leaderboard", "Bestenliste", "nether_star", listOf(
            "Advancements, Spielzeit, Gegnerkills & Tode",
            "Preise täglich, wöchentlich & monatlich",
            "Die Top 3 erhalten Diamanten",
        ))

        val count = plugin.modWhitelistManager.getAllowedMods().size
        val plural = "$count Mod${if (count == 1) "" else "s"}"
        btn("mods", "Erlaubte Mods", "spyglass", listOf("$plural auf diesem Server erlaubt", "Neue Mods kannst du im Dialog als Anfrage einreichen"))

        val ruleCount = plugin.rulesManager.ruleCount()
        btn("rules", "Serverregeln", "book", listOf(
            if (ruleCount == 1) "1 Regel" else "$ruleCount Regeln",
            "Klicken zum Ansehen",
            "Auch mit /rules im Chat",
        ))

        return JsonObject().apply {
            addProperty("title", "Diawars")
            addProperty("countdownActive", countdown.isRunning())
            addProperty("countdownRemainingSeconds", countdown.remainingSeconds())
            addProperty("countdownTargetEpochSeconds", countdown.targetEpochSeconds() ?: 0L)
            addProperty("countdownServerNowEpochSeconds", System.currentTimeMillis() / 1000)
            addProperty("warActive", plugin.warManager.isRunning())
            addProperty("warRemainingSeconds", plugin.warManager.remainingSeconds())
            addProperty("warTargetEpochSeconds", plugin.warManager.activeRun()?.actualEnd ?: 0L)
            addProperty("warServerNowEpochSeconds", System.currentTimeMillis() / 1000)
            addProperty("warDisplayName", plugin.warManager.rawDisplayName())
            add("buttons", buttons)
        }
    }

    private fun buildSettings(player: Player): JsonObject {
        val borderPref = plugin.store.borderPreferencesStore.getPreference(player.uniqueId)
        val scoreboardPref = plugin.store.scoreboardPreferencesStore.getPreference(player.uniqueId)
        val buttons = JsonArray()
        buttons.add(buttonJson("border", "Border-Einstellungen", "end_rod", listOf(
            "Status: ${if (borderPref.enabled) "Aktiviert" else "Deaktiviert"}",
            "Partikel: ${borderPref.particleType}",
            "Farbe: ${colorToName(borderPref.color)}",
            "Sichtweite: ${borderPref.renderDistance} Blöcke",
        ), 21))
        buttons.add(buttonJson("scoreboard", "Sidebar-Einstellungen", "oak_sign", listOf(
            "Status: ${if (scoreboardPref.sidebarEnabled) "Aktiviert" else "Deaktiviert"}",
            "Angezeigte Komponenten: ${scoreboardPref.enabledComponents.size}/5",
        ), 23))
        return JsonObject().apply {
            addProperty("title", "Einstellungen")
            add("buttons", buttons)
        }
    }

    private fun buildToggles(player: Player): JsonObject {
        val pvpEnabled = plugin.store.pvpStatusStore.isPvPEnabled(player.uniqueId)
        val hasPending = plugin.store.pvpStatusStore.hasPendingToggle(player.uniqueId)
        val inFight = plugin.pvpManager.isInFight(player.uniqueId)
        val nvAvailable = plugin.nightVisionManager.isAvailable()
        val nvEnabled = plugin.nightVisionManager.hasEnabled(player.uniqueId)
        val heldItem = player.inventory.itemInMainHand
        val canOpenInv = de.davidsw.diawars.util.MaterialSets.isShulkerBox(heldItem.type) || heldItem.type == org.bukkit.Material.ENDER_CHEST
        val pvpForced = plugin.pvpManager.pvpToggleBlocked(player.uniqueId)
        val pvpWarForced = plugin.pvpManager.warForcesPvP(player.uniqueId)

        val buttons = JsonArray()
        run { val slot = 19
            if (pvpForced) {
                buttons.add(buttonJson("pvp", "PvP", "barrier", listOf(if (pvpWarForced) "Während der Kriegszeit ist PvP für alle aktiviert" else "Wird vom Event-Er\u00f6ffner gesteuert"), slot, enabled = false))
            } else if (hasPending) {
                val destination = plugin.store.pvpStatusStore.getToggleDestination(player.uniqueId) ?: true
                val remaining = plugin.store.pvpStatusStore.getRemainingTime(player.uniqueId)
                val minutes = remaining / 60
                val seconds = remaining % 60
                val duration = buildString {
                    if (minutes.toInt() != 0) append(" ${minutes}m")
                    if (seconds.toInt() != 0) append(" ${seconds}s")
                }
                buttons.add(buttonJson("pvp", if (destination) "PvP Aktivierung abbrechen" else "PvP Deaktivierung abbrechen", "barrier",
                    listOf("Verbleibend:$duration"), slot))
            } else if (!inFight) {
                val delayMinutes = plugin.config.getInt("pvp-toggle.delay-seconds", 300) / 60
                buttons.add(buttonJson("pvp", if (pvpEnabled) "PvP deaktivieren" else "PvP aktivieren",
                    if (pvpEnabled) "netherite_sword" else "wooden_sword",
                    listOf("Status: ${if (pvpEnabled) "Aktiviert" else "Deaktiviert"}", "($delayMinutes Min. Verzögerung)"), slot))
            } else {
                buttons.add(buttonJson("pvp", "PvP", "barrier", listOf("Im Kampf nicht verfügbar"), slot, enabled = false))
            }
        }

        run { val slot = 21
            if (inFight) {
                buttons.add(buttonJson("selfkill", "Self-kill", "barrier", listOf("Diese Funktion ist im Kampf deaktiviert"), slot, enabled = false))
            } else {
                buttons.add(buttonJson("selfkill", "Self-kill", "bone", listOf("Hier kannst du dich selbst killen wenn du feststeckst"), slot))
            }
        }

        run { val slot = 23
            val lore = when {
                !nvAvailable -> listOf("Derzeit deaktiviert")
                nvEnabled -> listOf("Status: Aktiviert", "Klicken zum Deaktivieren")
                else -> listOf("Status: Deaktiviert", "Klicken zum Aktivieren")
            }
            buttons.add(buttonJson("nightvision", "Nachtsicht", "ender_eye", lore, slot, enabled = nvAvailable, glow = nvAvailable && nvEnabled))
        }

        run { val slot = 25
            if (canOpenInv) {
                buttons.add(buttonJson("inventory", "Inventar öffnen", heldItem.type.key.key, listOf("Öffnet die gehaltene Shulker-Box", "oder Enderkiste"), slot))
            } else {
                buttons.add(buttonJson("inventory", "Inventar öffnen", "chest", listOf("Halte eine Shulker-Box oder", "eine Enderkiste in der Hand"), slot, enabled = false))
            }
        }

        return JsonObject().apply {
            addProperty("title", "Trigger/Toggles")
            add("buttons", buttons)
        }
    }

    /** Data for one vault in the chooser (owned or invited). */
    private fun vaultChoice(claim: VaultClaim, owner: Boolean): JsonObject {
        val vault = plugin.vaultManager.getVaultById(claim.vaultId)
        return JsonObject().apply {
            addProperty("id", claim.vaultId)
            addProperty("name", vaultDisplayName(claim, vault))
            addProperty("owner", PlayerNameCache.nameOf(claim.owner))
            addProperty("ownerUuid", claim.owner.toString())
            addProperty("role", if (owner) "owner" else "member")
            addProperty("diamonds", plugin.store.vaultDiamondStore.getVaultCount(claim.vaultId))
            addProperty("location", vault?.let { vaultLocation(it) } ?: "")
        }
    }

    /** All vaults the player owns or was invited to, owned one first. */
    private fun accessibleClaims(player: Player): List<Pair<VaultClaim, Boolean>> {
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
     * Chooser, paginated like the gallery: the filter is the page, the rows
     * come from the client's page-size handshake; only that slice is sent.
     */
    private fun buildVaultSelect(player: Player, filter: String = ""): JsonObject {
        val claims = plugin.store.vaultClaimStore
        val team = plugin.teamManager.getPlayerTeam(player.uniqueId)
        val page = filter.split("|").getOrNull(0)?.toIntOrNull()?.coerceAtLeast(0) ?: 0
        val rows = reportedRows(player)
        val accessible = accessibleClaims(player)
        val totalPages = if (accessible.isEmpty()) 1 else ((accessible.size - 1) / rows) + 1
        val safePage = page.coerceIn(0, totalPages - 1)
        val items = JsonArray().apply {
            accessible.drop(safePage * rows).take(rows).forEach { (claim, owner) -> add(vaultChoice(claim, owner)) }
        }
        val data = JsonObject().apply {
            addProperty("title", "Vault auswählen")
            addProperty("canClaim", team != null && claims.getClaimByOwner(player.uniqueId) == null)
            addProperty("page", safePage)
            addProperty("totalPages", totalPages)
            addProperty("total", accessible.size)
            add("items", items)
        }
        // Which nearby vault the claim button would take (same data as buildVault).
        val nearby = plugin.vaultManager.findNearbyVault(player.location)
        if (nearby != null) {
            val nearbyAvailable = claims.getClaim(nearby.id) == null && nearby.team == team
            data.add("nearby", JsonObject().apply {
                addProperty("id", nearby.id)
                addProperty("name", nearby.displayName)
                addProperty("location", vaultLocation(nearby))
                addProperty("team", nearby.team.displayName)
                addProperty("available", nearbyAvailable)
            })
        }
        return data
    }

    /**
     * Vault management view. The filter is {@code vaultId|page}: part 0
     * selects one of the player's accessible vaults (blank = owned vault, or
     * the sole invitation); the page paginates the member list like the
     * gallery, with the rows from the client's page-size handshake
     * (no page part = all members, used by action refreshes).
     */
    private fun buildVault(player: Player, filter: String = ""): JsonObject {
        val claims = plugin.store.vaultClaimStore
        val diamonds = plugin.store.vaultDiamondStore
        val team = plugin.teamManager.getPlayerTeam(player.uniqueId)
        val ownClaim = claims.getClaimByOwner(player.uniqueId)
        val invitedClaims = claims.getClaimsInvitedTo(player.uniqueId)

        val filterParts = filter.split("|")
        val memberPage = filterParts.getOrNull(1)?.toIntOrNull()?.coerceAtLeast(0) ?: 0
        val memberRows = if (filterParts.size > 1) reportedRows(player) else Int.MAX_VALUE
        val requestedId = (filterParts.getOrNull(0) ?: "").ifBlank {
            ownClaim?.vaultId ?: invitedClaims.singleOrNull()?.vaultId ?: ""
        }
        val selected = requestedId.takeIf { it.isNotBlank() }?.let { id ->
            claims.getClaim(id)?.takeIf { it.owner == player.uniqueId || player.uniqueId in it.invited }
        }
        val canManage = selected?.owner == player.uniqueId

        val data = JsonObject().apply {
            addProperty("title", "Vault-Verwaltung")
            addProperty("canClaim", team != null)
            addProperty("canManage", canManage)
            addProperty("selectedId", selected?.vaultId ?: "")
        }

        if (selected != null) {
            val vault = plugin.vaultManager.getVaultById(selected.vaultId)
            data.addProperty("vaultId", selected.vaultId)
            data.addProperty("name", vaultDisplayName(selected, vault))
            data.addProperty("customName", selected.displayName)
            data.addProperty("location", vault?.let { vaultLocation(it) } ?: "")
            data.addProperty("world", vault?.world ?: "")
            data.addProperty("team", vault?.team?.displayName ?: "")
            data.addProperty("teamKey", vault?.team?.name ?: "")
            data.addProperty("diamonds", diamonds.getVaultCount(selected.vaultId))
            data.addProperty("owner", PlayerNameCache.nameOf(selected.owner))
            // The owner always heads the player list, also in their own vault;
            // only the requested page of it is sent (gallery-style paging).
            val allMembers = mutableListOf<UUID>().apply {
                add(selected.owner)
                addAll(selected.invited.filter { it != selected.owner })
            }
            val membersTotalPages = if (allMembers.isEmpty()) 1
                else ((allMembers.size - 1) / memberRows) + 1
            val safeMemberPage = memberPage.coerceIn(0, membersTotalPages - 1)
            data.addProperty("membersPage", safeMemberPage)
            data.addProperty("membersTotalPages", membersTotalPages)
            data.addProperty("membersTotal", allMembers.size)
            data.add("members", JsonArray().apply {
                allMembers.drop(safeMemberPage * memberRows).take(memberRows).forEach { id ->
                    add(JsonObject().apply {
                        addProperty("uuid", id.toString())
                        addProperty("name", PlayerNameCache.nameOf(id))
                        addProperty("owner", id == selected.owner)
                    })
                }
            })
        }

        val nearby = plugin.vaultManager.findNearbyVault(player.location)
        val nearbyAvailable = nearby != null && claims.getClaim(nearby.id) == null && nearby.team == team
        data.addProperty("canClaimHere", nearbyAvailable)
        if (nearby != null) {
            data.add("nearby", JsonObject().apply {
                addProperty("id", nearby.id)
                addProperty("name", nearby.displayName)
                addProperty("location", vaultLocation(nearby))
                addProperty("team", nearby.team.displayName)
                addProperty("available", nearbyAvailable)
            })
        }

        // An owner may also be invited to somebody else's vault, so owning one
        // no longer hides them from the invite suggestions.
        data.add("inviteSuggestions", JsonArray().apply {
            if (team != null && ownClaim != null) {
                plugin.teamManager.getTeamMembers(team).forEach { id ->
                    if (id == player.uniqueId || id in ownClaim.invited) return@forEach
                    plugin.server.getPlayer(id)?.name?.let { add(it) }
                }
            }
        })

        data.add("invited", JsonArray().apply {
            invitedClaims.forEach { claim ->
                add(vaultChoice(claim, claim.owner == player.uniqueId))
            }
        })
        return data
    }

    /**
     * Filter string is {@code page|team|usage|sort} (a plain number still means page 1/all/all/name).
     * team = all|own|enemy, usage = all|free|used, sort = name|team|status.
     */
    private fun buildVaultList(player: Player, filter: String): JsonObject {
        val parts = filter.split("|")
        val page = parts.getOrNull(0)?.toIntOrNull()?.coerceAtLeast(0) ?: 0
        val teamFilter = parts.getOrNull(1)?.takeIf { it in setOf("all", "own", "enemy") } ?: "all"
        val usageFilter = parts.getOrNull(2)?.takeIf { it in setOf("all", "free", "used") } ?: "all"
        val sort = parts.getOrNull(3)?.takeIf { it in setOf("name", "team", "status", "diamonds", "distance") } ?: "name"
        val reverse = parts.getOrNull(4)?.let { it == "1" || it.equals("true", ignoreCase = true) } ?: false

        val playerTeam = plugin.teamManager.getPlayerTeam(player.uniqueId)
        val claims = plugin.store.vaultClaimStore
        val diamonds = plugin.store.vaultDiamondStore
        var vaults = plugin.vaultManager.getSortedVaults().filter { vault ->
            val claim = claims.getClaim(vault.id)
            val teamOk = when (teamFilter) {
                "own" -> playerTeam != null && vault.team == playerTeam
                "enemy" -> playerTeam != null && vault.team != playerTeam
                else -> true
            }
            val usageOk = when (usageFilter) {
                "free" -> claim == null
                "used" -> claim != null
                else -> true
            }
            teamOk && usageOk
        }
        // Ordering must match what the list shows: claim-renamed vaults use the
        // claim name, matching is case-insensitive, id breaks ties.
        fun displayedName(vault: VaultRegion): String =
            claims.getClaim(vault.id)?.let { vaultDisplayName(it, vault) } ?: vault.displayName
        fun nameKey(vault: VaultRegion): String = displayedName(vault).lowercase()
        val byName = compareBy<VaultRegion> { nameKey(it) }.thenBy { it.id }
        // Unclaimed vaults are shown as "-" and must sort below every diamond
        // count, including claimed vaults with 0 diamonds.
        fun diamondKey(vault: VaultRegion): Int =
            if (claims.getClaim(vault.id) == null) -1 else diamonds.getVaultCount(vault.id)
        vaults = when (sort) {
            "team" -> vaults.sortedWith(compareBy<VaultRegion> { it.team.configKey }.then(byName))
            // Status: claimed vaults first ordered by owner name (case-insensitive),
            // then unclaimed ("Frei") last; vault name breaks ties.
            "status" -> vaults.sortedWith(
                compareBy<VaultRegion> { claims.getClaim(it.id) == null }
                    .thenBy { claims.getClaim(it.id)?.let { c -> PlayerNameCache.nameOf(c.owner).lowercase() } ?: "" }
                    .then(byName)
            )
            "diamonds" -> vaults.sortedWith(compareBy<VaultRegion> { diamondKey(it) }.then(byName))
            "distance" -> vaults.sortedWith(compareBy<VaultRegion> { distanceTo(it, player) }.then(byName))
            else -> vaults.sortedWith(byName)
        }
        if (reverse) vaults = vaults.reversed()

        val pageSize = 21
        val totalPages = if (vaults.isEmpty()) 1 else ((vaults.size - 1) / pageSize) + 1
        val safePage = page.coerceIn(0, totalPages - 1)
        val items = JsonArray()
        vaults.drop(safePage * pageSize).take(pageSize).forEach { vault ->
            val claim = claims.getClaim(vault.id)
            val ownerName = claim?.let { PlayerNameCache.nameOf(it.owner) }
            items.add(JsonObject().apply {
                addProperty("id", vault.id)
                addProperty("name", claim?.let { vaultDisplayName(it, vault) } ?: vault.displayName)
                addProperty("configName", vault.displayName)
                addProperty("team", vault.team.displayName)
                addProperty("teamKey", vault.team.name)
                addProperty("claimed", claim != null)
                addProperty("owner", ownerName ?: "")
                addProperty("diamonds", diamonds.getVaultCount(vault.id))
                addProperty("world", vault.world)
                addProperty("location", vaultLocation(vault))
                addProperty("x", (vault.minX + vault.maxX) / 2)
                addProperty("z", (vault.minZ + vault.maxZ) / 2)
            })
        }
        return JsonObject().apply {
            addProperty("title", "Vault-Liste")
            addProperty("page", safePage)
            addProperty("totalPages", totalPages)
            addProperty("total", vaults.size)
            addProperty("team", teamFilter)
            addProperty("usage", usageFilter)
            addProperty("sort", sort)
            addProperty("reverse", reverse)
            add("items", items)
        }
    }

    private fun buildVaultDetail(player: Player, id: String): JsonObject {
        val claim = plugin.store.vaultClaimStore.getClaim(id)
            ?: return JsonObject().apply { addProperty("error", "Dieses Vault ist nicht beansprucht.") }
        if (claim.owner != player.uniqueId && player.uniqueId !in claim.invited) {
            return JsonObject().apply { addProperty("error", "Du hast keinen Zugang zu diesem Vault.") }
        }
        val vault = plugin.vaultManager.getVaultById(id)
        val data = JsonObject().apply {
            addProperty("title", "Vault-Details")
            addProperty("id", id)
            addProperty("name", vaultDisplayName(claim, vault))
            addProperty("owner", PlayerNameCache.nameOf(claim.owner))
            addProperty("diamonds", plugin.store.vaultDiamondStore.getVaultCount(id))
            addProperty("location", vault?.let { vaultLocation(it) } ?: "")
            addProperty("world", vault?.world ?: "")
        }
        data.add("members", JsonArray().apply {
            add(JsonObject().apply {
                addProperty("name", PlayerNameCache.nameOf(claim.owner))
                addProperty("owner", true)
            })
            claim.invited.forEach { invited ->
                add(JsonObject().apply {
                    addProperty("name", PlayerNameCache.nameOf(invited))
                    addProperty("owner", false)
                })
            }
        })
        return data
    }

    private fun vaultDisplayName(claim: VaultClaim, vault: VaultRegion?): String =
        claim.displayName.ifBlank { vault?.displayName ?: claim.vaultId }

    /** Position as "x | z" (vault centre, `(min + max) / 2`, no labels). */
    private fun vaultLocation(vault: VaultRegion): String =
        "${(vault.minX + vault.maxX) / 2} | ${(vault.minZ + vault.maxZ) / 2}"

    /** Horizontal distance from the player to the vault centre (blocks). */
    private fun distanceTo(vault: VaultRegion, player: Player): Double {
        val cx = (vault.minX + vault.maxX) / 2.0 + 0.5
        val cz = (vault.minZ + vault.maxZ) / 2.0 + 0.5
        val loc = player.location
        if (loc.world?.name != vault.world) return Double.MAX_VALUE
        return kotlin.math.hypot(loc.x - cx, loc.z - cz)
    }

    private fun buildBorder(player: Player): JsonObject {
        val prefs = plugin.store.borderPreferencesStore
        val pref = prefs.getPreference(player.uniqueId)
        return JsonObject().apply {
            addProperty("title", "Border-Einstellungen")
            addProperty("enabled", pref.enabled)
            addProperty("particleType", pref.particleType)
            addProperty("color", colorToName(pref.color))
            addProperty("renderDistance", pref.renderDistance)
            addProperty("densityHorizontal", pref.density.horizontal)
            addProperty("densityVertical", pref.density.vertical)
            addProperty("amount", pref.amount)
            addProperty("isDefault", prefs.isDefault(player.uniqueId))
            add("particleTypes", JsonArray().apply { listOf("REDSTONE","FLAME","GLOW","END_ROD","SOUL","ENCHANT","PORTAL","HEART").forEach { add(it) } })
            add("colors", JsonArray().apply { listOf("YELLOW","RED","BLUE","GREEN","ORANGE","PURPLE","WHITE","AQUA").forEach { add(it) } })
            // Range metadata so clients can disable steppers/sliders at the
            // bounds instead of hardcoding them. Older clients ignore it.
            add("limits", JsonObject().apply {
                addProperty("renderDistanceMin", de.davidsw.diawars.stores.BorderPreferencesStore.RENDER_DISTANCE_MIN)
                addProperty("renderDistanceMax", de.davidsw.diawars.stores.BorderPreferencesStore.RENDER_DISTANCE_MAX)
                addProperty("densityMin", de.davidsw.diawars.stores.BorderDensity.MIN)
                addProperty("densityMax", de.davidsw.diawars.stores.BorderDensity.MAX)
                addProperty("amountMin", de.davidsw.diawars.stores.BorderPreferencesStore.AMOUNT_MIN)
                addProperty("amountMax", de.davidsw.diawars.stores.BorderPreferencesStore.AMOUNT_MAX)
            })
        }
    }

    private fun buildScoreboard(player: Player): JsonObject {
        val pref = plugin.store.scoreboardPreferencesStore.getPreference(player.uniqueId)
        // "Dein Vault" only renders with an own vault (see DiamondScoreboardManager).
        val hasOwnVault = plugin.store.vaultClaimStore.getClaimByOwner(player.uniqueId) != null
        val components = JsonArray()
        ScoreboardComponent.entries.forEach { comp ->
            val available = comp != ScoreboardComponent.OWN_VAULT || hasOwnVault
            components.add(JsonObject().apply {
                addProperty("id", comp.name)
                addProperty("label", comp.label)
                addProperty("description", comp.description)
                addProperty("icon", comp.icon)
                addProperty("enabled", comp in pref.enabledComponents)
                addProperty("available", available)
                if (!available) {
                    addProperty("hint", "Erst mit eigenem Vault sichtbar")
                }
            })
        }
        return JsonObject().apply {
            addProperty("title", "Sidebar-Einstellungen")
            addProperty("sidebarEnabled", pref.sidebarEnabled)
            addProperty("isDefault", pref == ScoreboardPreference())
            add("components", components)
            add("preview", buildScoreboardPreview(player, pref))
        }
    }

    /**
     * Live preview of the sidebar for the client-mod settings screen. Mirrors
     * the grouping of [DiamondScoreboardManager.renderSidebar] (Team header
     * only when a team row is shown, vault line only with an own vault) with
     * the player's current values. Each line is a list of `{text, color?,
     * bold?}` segments; an empty array means "nothing would be shown".
     */
    private fun buildScoreboardPreview(player: Player, pref: ScoreboardPreference): JsonArray {
        val lines = JsonArray()
        fun line(vararg segments: Triple<String, String, Boolean>) {
            lines.add(JsonArray().apply {
                segments.forEach { (text, color, bold) ->
                    add(JsonObject().apply {
                        addProperty("text", text)
                        addProperty("color", color)
                        if (bold) addProperty("bold", true)
                    })
                }
            })
        }

        if (!pref.sidebarEnabled) return lines
        val team = plugin.teamManager.getPlayerTeam(player.uniqueId)
        if (team == null) {
            line(Triple("Diawars", "gold", true))
            line(Triple("Kein Team", "gray", false))
            return lines
        }

        val enabled = pref.enabledComponents
        val limit = plugin.config.getInt("diamond-limit", 32)
        val teamColor = when (team) {
            Team.TEAM_A -> "green"
            Team.TEAM_B -> "blue"
        }
        val opponents = team.opponent()
        val opponentsColor = when (opponents) {
            Team.TEAM_A -> "green"
            Team.TEAM_B -> "blue"
        }
        val playerDiamonds = plugin.store.playerDiamondStore.getStoredCount(player.uniqueId)
        val playerColor = when {
            playerDiamonds > limit -> "red"
            playerDiamonds == limit -> "yellow"
            else -> "aqua"
        }
        val ownVaultDiamonds = plugin.store.vaultClaimStore.getClaimByOwner(player.uniqueId)
            ?.let { plugin.store.vaultDiamondStore.getVaultCount(it.vaultId) }

        line(Triple("Diawars", "gold", true))
        line(Triple(" ", "white", false))

        val showTeam = ScoreboardComponent.TEAM_DIAMONDS in enabled
        val showOpponents = ScoreboardComponent.OPPONENTS_DIAMONDS in enabled
        if (showTeam || showOpponents) {
            line(Triple("Team", "white", false))
            if (showTeam) {
                val count = plugin.store.playerDiamondStore.getTotalTeamCount(team) +
                    plugin.store.vaultDiamondStore.getTeamTotal(team)
                line(
                    Triple("  ${team.displayName}", teamColor, false),
                    Triple(" | ", "gray", false),
                    Triple(count.toString(), "aqua", false),
                )
            }
            if (showOpponents) {
                val count = plugin.store.playerDiamondStore.getTotalTeamCount(opponents) +
                    plugin.store.vaultDiamondStore.getTeamTotal(opponents)
                line(
                    Triple("  ${opponents.displayName}", opponentsColor, false),
                    Triple(" | ", "gray", false),
                    Triple(count.toString(), "aqua", false),
                )
            }
            line(Triple("  ", "white", false))
        }

        if (ScoreboardComponent.PLAYER_DIAMONDS in enabled) {
            line(Triple("Deine Diamanten", "white", false))
            line(Triple("  $playerDiamonds / $limit", playerColor, false))
            line(Triple("   ", "white", false))
        }

        if (ScoreboardComponent.OWN_VAULT in enabled && ownVaultDiamonds != null) {
            line(Triple("Dein Vault", "white", false))
            line(Triple("  $ownVaultDiamonds", "aqua", false))
            line(Triple("    ", "white", false))
        }

        if (ScoreboardComponent.ZONE_STATUS in enabled) {
            val (text, color) = when {
                !plugin.zoneManager.isZoneWorld(player.world) -> "Neutrale Zone" to "gold"
                // During the war the halves have no meaning anymore; the label
                // still shows the geographic half you're standing in.
                plugin.zoneManager.isInOwnHalfGeographic(player) -> "Heimatzone" to "dark_green"
                else -> "Gegnerzone" to "dark_red"
            }
            line(Triple(" $text", color, false))
        }

        // Trim trailing spacer lines so the panel hugs the visible content.
        while (lines.size() > 0) {
            val last = lines[lines.size() - 1].asJsonArray
            val text = last.joinToString("") { it.asJsonObject.get("text")?.asString ?: "" }
            if (text.isBlank()) lines.remove(lines.size() - 1) else break
        }
        return lines
    }

    private fun buildEvents(player: Player): JsonObject {
        val session = plugin.eventManager.getSession(player.uniqueId)
        val ownEvents = plugin.store.eventStore.getByCreator(player.uniqueId)
        val buildingEvents = ownEvents.filter { it.state == EventState.BUILDING }
        val submittedEvents = ownEvents.filter { it.state == EventState.SUBMITTED }
        val active = plugin.eventManager.listByState(EventState.ACTIVE)
        val upcoming = plugin.eventManager.listByState(EventState.ACCEPTED).sortedBy { it.startTime }

        fun eventObj(e: de.davidsw.diawars.stores.GameEvent, extra: JsonObject.() -> Unit = {}) = JsonObject().apply {
            addProperty("id", e.id)
            addProperty("name", e.name)
            addProperty("creator", PlayerNameCache.nameOf(e.creator))
            // For the creator-head rows in the client events list (vault-selection layout).
            addProperty("creatorUuid", e.creator.toString())
            addProperty("own", e.creator == player.uniqueId)
            // Timeframe for every list (the events table shows start/end columns);
            // empty while building/submitted (times are cleared until accepted).
            addProperty("start", if (e.startTime > 0) DateTimeParser.parseToString(e.startTime) ?: "" else "")
            addProperty("end", if (e.endTime > 0) DateTimeParser.parseToString(e.endTime) ?: "" else "")
            extra()
        }

        return JsonObject().apply {
            addProperty("title", "Events")
            addProperty("sessionMode", session?.mode?.name ?: "")
            addProperty("sessionEventId", session?.eventId ?: "")
            addProperty(
                "canEditConfig",
                session != null && plugin.eventManager.canEditEventConfig(player, session.eventId),
            )
            addProperty(
                "sessionEventName",
                session?.let { plugin.store.eventStore.getEvent(it.eventId)?.name ?: "" } ?: "",
            )
            add(
                "counts",
                JsonObject().apply {
                    addProperty("building", buildingEvents.size)
                    addProperty("submitted", submittedEvents.size)
                    addProperty("active", active.size)
                    addProperty("upcoming", upcoming.size)
                },
            )
            addProperty("sessionLabel", when (session?.mode) {
                EventManager.SessionMode.BUILD -> "Du baust an einem Event"
                EventManager.SessionMode.REVIEW -> "Du prüfst ein Event"
                EventManager.SessionMode.PLAY -> "Du nimmst an einem Event teil"
                null -> "Kein aktives Event"
            })
            addProperty("cancelArmed", isCancelArmed(player.uniqueId))
            // Lets the client disable create/join/resume during a server-start countdown.
            val countdownBlocked = plugin.eventManager.countdownBlockedFor(player)
            addProperty("countdownBlocked", countdownBlocked)
            addProperty(
                "countdownRemaining",
                if (countdownBlocked) {
                    CountdownManager.formatRemaining(plugin.countdownManager.remainingSeconds())
                } else {
                    ""
                },
            )
            // Same for the war: no admin exemption, so this is not permission-based.
            val warBlocked = plugin.warManager.blocksEvents()
            addProperty("warBlocked", warBlocked)
            addProperty(
                "warRemaining",
                if (warBlocked) {
                    CountdownManager.formatRemaining(plugin.warManager.remainingSeconds())
                } else {
                    ""
                },
            )
            add("building", JsonArray().apply { buildingEvents.forEach { add(eventObj(it)) } })
            add("submitted", JsonArray().apply { submittedEvents.forEach { add(eventObj(it)) } })
            add("active", JsonArray().apply { active.forEach { add(eventObj(it)) } })
            add("upcoming", JsonArray().apply {
                upcoming.forEach { e -> add(eventObj(e)) }
            })
        }
    }

    /**
     * Event config, paginated like the gallery: the filter is
     * {@code rules:<page>} or {@code effects:<page>} (empty = everything,
     * for the Allgemein tab); the slice size comes from the client's
     * page-size handshake. The last non-empty filter is remembered per
     * player so action refreshes answer on the page the client is viewing.
     */
    private fun buildEventConfig(player: Player, filter: String = ""): JsonObject {
        if (filter.isNotBlank()) eventConfigFilters[player.uniqueId] = filter
        val session = plugin.eventManager.getSession(player.uniqueId)
        val event = session?.let { plugin.store.eventStore.getEvent(it.eventId) }
        val editable = session != null && event != null && plugin.eventManager.canEditEventConfig(player, session.eventId)
        if (session == null || event == null || !editable) {
            // Read-only for participants/reviewers of this event; unavailable otherwise.
            if (session == null || event == null) {
                return JsonObject().apply {
                    addProperty("title", "Event-Konfiguration")
                    addProperty("available", false)
                    addProperty("error", "Du baust gerade an keinem Event")
                }
            }
            return JsonObject().apply {
                addProperty("title", "Event-Konfiguration")
                addProperty("available", true)
                addProperty("editable", false)
                addProperty("organizer", false)
                addProperty("eventId", session.eventId)
                addProperty("eventName", event.name)
                addProperty("error", "Nur der Event-Er\u00f6ffner kann die Konfiguration \u00e4ndern.")
                add("gamerules", JsonArray())
                add("effects", JsonArray())
            }
        }
        val config = plugin.store.eventConfigStore.getConfig(session.eventId)
        // Player-facing German names for the config screen (keys/types stay the wire ids).
        val gameruleLabels = mapOf(
            "keep-inventory" to "Inventar beim Tod behalten",
            "mob-griefing" to "Mobs zerstören Blöcke",
            "mob-drops" to "Mobs droppen Items",
            "block-drops" to "Blöcke droppen Items",
            "immediate-respawn" to "Sofortiges Respawn",
            "natural-regeneration" to "Natürliche Regeneration",
            "fall-damage" to "Fallschaden",
            "fire-damage" to "Feuerschaden",
            "drowning-damage" to "Ertrinkensschaden",
            "freeze-damage" to "Kälteschaden",
            "tnt-explodes" to "TNT-Explosionen",
            "projectiles-can-break-blocks" to "Projektile zerstören Blöcke",
            "spawn-monsters" to "Monster spawnen",
            "locator-bar" to "Locator-Leiste",
            "show-death-messages" to "Todesmeldungen",
            "spawn-phantoms" to "Phantome spawnen",
            "spawn-wardens" to "Warden spawnen",
            "raids" to "Überfälle",
            "spawner-blocks-work" to "Spawner funktionieren",
        )
        val gameruleDescriptions = mapOf(
            "keep-inventory" to "Spieler behalten ihr Inventar beim Tod (sonst wird es geleert).",
            "mob-griefing" to "Mobs k\u00f6nnen Bl\u00f6cke ver\u00e4ndern (z. B. Creeper-Explosionen).",
            "mob-drops" to "Mobs droppen ihre Beute (Items und Erfahrung).",
            "block-drops" to "Abgebaute Bl\u00f6cke droppen ihre Items.",
            "immediate-respawn" to "Spieler respawnen sofort, ohne Respawn-Bildschirm.",
            "natural-regeneration" to "Gesundheit regeneriert sich \u00fcber Hunger wie gewohnt (aus = nur \u00fcber andere Quellen).",
            "fall-damage" to "Spieler nehmen Fallschaden.",
            "fire-damage" to "Spieler nehmen Feuer- und Lavaschaden.",
            "drowning-damage" to "Spieler ertrinken ohne Luftvorrat.",
            "freeze-damage" to "Spieler erfrieren in Pulverschnee und bei K\u00e4lte.",
            "tnt-explodes" to "Gez\u00fcndetes TNT explodiert.",
            "projectiles-can-break-blocks" to "Pfeile, Dreizack & Co. k\u00f6nnen Bl\u00f6cke zerst\u00f6ren.",
            "spawn-monsters" to "Feindliche Monster spawnen nat\u00fcrlich.",
            "locator-bar" to "Die Locator-Leiste zeigt Richtungen zu anderen Spielern.",
            "show-death-messages" to "Tode werden im Chat angezeigt.",
            "spawn-phantoms" to "Phantome spawnen nachts bei Spielern, die nicht schlafen.",
            "spawn-wardens" to "Warden spawnen in Tiefdunkel-Gebieten.",
            "raids" to "\u00dcberf\u00e4lle (Raids) auf D\u00f6rfer k\u00f6nnen starten.",
            "spawner-blocks-work" to "Monster-Spawner funktionieren.",
        )
        val gamerules = JsonArray()
        de.davidsw.diawars.stores.EventGameRules.CONFIGURABLE.keys.forEach { key ->
            gamerules.add(JsonObject().apply {
                addProperty("key", key)
                addProperty("label", gameruleLabels[key] ?: key)
                addProperty("description", gameruleDescriptions[key] ?: "")
                addProperty("enabled", config.gameRules[key] ?: de.davidsw.diawars.stores.EventGameRules.DEFAULTS[key] ?: true)
                addProperty("default", de.davidsw.diawars.stores.EventGameRules.DEFAULTS[key] ?: true)
            })
        }
        val effects = JsonArray()
        effectSpecs.forEach { (name, label, maxLevel) ->
            val level = config.effects.firstOrNull { it.type == name }?.let { it.amplifier + 1 } ?: 0
            effects.add(JsonObject().apply {
                addProperty("type", name)
                addProperty("label", label)
                addProperty("level", level)
                addProperty("maxLevel", maxLevel)
            })
        }
        val hasCustomInv = config.startingInventory.any { it != null }
        // Optional paging slice for the Spielregeln/Effekte tabs (see above).
        val filterParts = filter.split(":", limit = 2)
        val pageRows = reportedRows(player)
        fun paged(all: JsonArray): Triple<JsonArray, Int, Int> {
            val totalPages = if (all.size() == 0) 1 else ((all.size() - 1) / pageRows) + 1
            val safePage = (filterParts.getOrNull(1)?.toIntOrNull() ?: 0).coerceIn(0, totalPages - 1)
            val slice = JsonArray()
            all.drop(safePage * pageRows).take(pageRows).forEach { slice.add(it) }
            return Triple(slice, safePage, totalPages)
        }
        val pagedRules = filterParts.getOrNull(0) == "rules"
        val pagedEffects = filterParts.getOrNull(0) == "effects"
        val pagedGeneral = filterParts.getOrNull(0) == "general"
        val (rulesSlice, rulesPage, rulesTotalPages) = if (pagedRules) paged(gamerules) else Triple(gamerules, 0, 1)
        val (effectsSlice, effectsPage, effectsTotalPages) = if (pagedEffects) paged(effects) else Triple(effects, 0, 1)
        // Allgemein paging: the sections have very different heights, so the
        // server sends the full sub-row list (which conditional controls exist)
        // and the client packs whole sections into pages by cumulative height.
        // No slicing/`page` fields for this tab: the client owns the page math.
        val generalRows = mutableListOf("gamemode", "pvp", "time")
        if (!config.advanceTime) {
            generalRows += "timePresets"
            val presetTicks = setOf(0L, 3000L, 6000L, 12000L, 14000L, 18000L)
            if (config.fixedTime !in presetTicks) generalRows += "timeNote"
        }
        generalRows += "weather"
        if (config.fixedWeather.isNotEmpty()) generalRows += "weatherPresets"
        generalRows += "spawn"
        if (config.spawnPoint != null) generalRows += "spawnClear"
        generalRows += "builderMode"
        generalRows += "inventory"
        val generalJson = JsonArray().apply { generalRows.forEach { add(it) } }
        return JsonObject().apply {
            if (pagedRules) {
                addProperty("page", rulesPage)
                addProperty("totalPages", rulesTotalPages)
                addProperty("total", gamerules.size())
                // Full-set aggregates: the client only sees one page slice, but its
                // header count, bulk buttons and reset state span all rules.
                addProperty("enabledCount", gamerules.count { it.asJsonObject.get("enabled").asBoolean })
                addProperty("isDefault", gamerules.all {
                    it.asJsonObject.get("enabled").asBoolean == it.asJsonObject.get("default").asBoolean
                })
            }
            if (pagedEffects) {
                addProperty("page", effectsPage)
                addProperty("totalPages", effectsTotalPages)
                addProperty("total", effects.size())
                addProperty("enabledCount", effects.count { it.asJsonObject.get("level").asInt > 0 })
            }
            add("generalRows", generalJson)
            addProperty("title", "Event-Konfiguration")
            addProperty("available", true)
            addProperty("eventId", session.eventId)
            addProperty("eventName", plugin.store.eventStore.getEvent(session.eventId)?.name ?: "")
            addProperty("gameMode", config.gameMode.name)
            addProperty(
                "gameModeLabel",
                when (config.gameMode) {
                    GameMode.SURVIVAL -> "Überleben"
                    GameMode.CREATIVE -> "Kreativ"
                    GameMode.ADVENTURE -> "Abenteuer"
                    GameMode.SPECTATOR -> "Zuschauen"
                },
            )
            addProperty("editable", true)
            addProperty("organizer", session.mode == EventManager.SessionMode.PLAY)
            addProperty("sessionMode", session.mode.name)
            addProperty("advanceTime", config.advanceTime)
            addProperty("fixedTime", config.fixedTime)
            addProperty("fixedWeather", config.fixedWeather)
            addProperty("pvpMode", config.pvpMode.name)
            addProperty("builderGameMode", player.gameMode.name)
            addProperty("hasSpawnPoint", config.spawnPoint != null)
            config.spawnPoint?.let { point ->
                addProperty("spawnX", point.x)
                addProperty("spawnY", point.y)
                addProperty("spawnZ", point.z)
                addProperty("spawnYaw", point.yaw.toDouble())
                addProperty("spawnPitch", point.pitch.toDouble())
            }
            addProperty("hasCustomInventory", hasCustomInv)
            add("gamerules", rulesSlice)
            add("effects", effectsSlice)
            add("gameModes", JsonArray().apply { GameMode.entries.filter { it != GameMode.SPECTATOR || true }.forEach { add(it.name) } })
        }
    }

    private fun buildImage(player: Player, filter: String): JsonObject {
        val page = filter.toIntOrNull()?.coerceAtLeast(0) ?: 0
        if (plugin.imageManager.isBanned(player.uniqueId)) {
            return JsonObject().apply {
                addProperty("title", "Bilder")
                addProperty("error", "Du bist für die Bilder-Funktion gesperrt!")
            }
        }
        val images = plugin.imageManager.listImages(player.uniqueId)
        val limit = plugin.store.imageLimitStore.getLimit(player.uniqueId)
        // Only the requested page goes over the wire. The client mod reports
        // how many rows fit its current GUI size; the rest go on later pages.
        val pageSize = reportedRows(player)
        val maps = plugin.store.imageMapStore.getAll()
        fun mapIdOf(file: String): Int {
            val existing = maps.entries.firstOrNull { (_, map) ->
                !map.deleted && map.owner == player.uniqueId && map.file == file
            }?.key
            if (existing != null) return existing
            return plugin.imageManager.ensureMapId(player, player.uniqueId, file) ?: -1
        }

        val groups = mutableListOf<GalleryGroup>()
        val byBase = mutableMapOf<String, GalleryGroup>()
        for (file in images) {
            val label = plugin.store.imageDisplayNameStore.displayName(player.uniqueId, file)
            val match = splitPartRegex.matchEntire(label)
            if (match == null) {
                // Map ids are resolved lazily below, only for the page that
                // is actually sent (ensureMapId can decode + create a map).
                groups += GalleryGroup(label, mutableListOf(GalleryEntry(file, label, -1)), false)
            } else {
                val base = match.groupValues[1]
                val group = byBase.getOrPut(base) {
                    GalleryGroup(base, mutableListOf(), true).also { groups += it }
                }
                group.parts += GalleryEntry(file, label, -1)
            }
        }
        val totalPages = if (groups.isEmpty()) 1 else ((groups.size - 1) / pageSize) + 1
        val safePage = page.coerceIn(0, totalPages - 1)
        val items = JsonArray()
        val pageGroups = groups.drop(safePage * pageSize).take(pageSize)
        pageGroups.forEach { group -> group.parts.forEach { it.mapId = mapIdOf(it.file) } }
        pageGroups.forEach { group ->
            if (group.isGroup) {
                group.parts.sortBy { part ->
                    splitPartRegex.matchEntire(part.file)?.groupValues?.get(2)?.toIntOrNull() ?: Int.MAX_VALUE
                }
            }
            items.add(JsonObject().apply {
                addProperty("file", group.parts.firstOrNull()?.file ?: group.label)
                addProperty("label", group.label)
                addProperty("mapId", group.parts.firstOrNull()?.mapId ?: -1)
                addProperty("group", group.isGroup)
                if (group.isGroup) {
                    val realBase = splitPartRegex.matchEntire(group.parts.firstOrNull()?.file ?: "")
                        ?.groupValues?.get(1)
                    val pattern = realBase?.let { plugin.store.imageSplitPatternStore.get(player.uniqueId, it) }
                    if (pattern != null) {
                        addProperty("rows", pattern.rows)
                        addProperty("cols", pattern.cols)
                    }
                    val partsArray = JsonArray()
                    group.parts.forEach { part ->
                        partsArray.add(JsonObject().apply {
                            addProperty("file", part.file)
                            addProperty("label", part.label)
                            addProperty("mapId", part.mapId)
                            val no = splitPartRegex.matchEntire(part.file)?.groupValues?.get(2)?.toIntOrNull()
                            if (no != null) addProperty("no", no)
                        })
                    }
                    add("parts", partsArray)
                }
            })
        }
        return JsonObject().apply {
            addProperty("title", "Bilder")
            addProperty("page", safePage)
            addProperty("totalPages", totalPages)
            addProperty("count", images.size)
            addProperty("limit", limit)
            add("items", items)
            pendingImageErrors.remove(player.uniqueId)?.let { addProperty("error", it) }
            pendingImageSuccesses.remove(player.uniqueId)?.let { addProperty("success", it) }
        }
    }

    /**
     * Leaderboard section; filter is "category|period|page". Only the requested
     * page of the ranked standings goes over the wire (page size is the row
     * count the client screen reported), plus the viewer's own standing, the
     * prizes and the deadline of the selected round.
     */
    private fun buildLeaderboard(player: Player, filter: String): JsonObject {
        val parts = filter.split("|")
        val category = LeaderboardCategory.fromKey(parts.getOrNull(0)) ?: LeaderboardCategory.ADVANCEMENTS
        val period = LeaderboardPeriod.fromKey(parts.getOrNull(1)) ?: LeaderboardPeriod.DAY
        val requestedPage = parts.getOrNull(2)?.toIntOrNull() ?: 0

        val manager = plugin.leaderboardManager
        val periodStart = manager.currentPeriodStart(period)
        val standings = manager.standings(period, periodStart, category)
        val pageSize = reportedRows(player).coerceIn(1, 12)
        val totalPages = if (standings.isEmpty()) 1 else ((standings.size - 1) / pageSize) + 1
        val safePage = requestedPage.coerceIn(0, totalPages - 1)

        val items = JsonArray()
        standings.drop(safePage * pageSize).take(pageSize).forEach { standing ->
            val team = plugin.teamManager.getPlayerTeam(standing.player)
            items.add(JsonObject().apply {
                addProperty("rank", standing.place)
                addProperty("uuid", standing.player.toString())
                addProperty("name", manager.playerName(standing.player))
                addProperty("value", standing.value)
                addProperty("formatted", manager.formatValue(category, standing.value))
                addProperty("team", team?.displayName ?: "")
                addProperty("teamKey", team?.name ?: "")
                addProperty("me", standing.player == player.uniqueId)
            })
        }

        val mine = standings.firstOrNull { it.player == player.uniqueId }
        val myValue = manager.valueOf(period, periodStart, category, player.uniqueId)
        val minPlaytime = if (category == LeaderboardCategory.DEATHS) {
            manager.deathsMinPlaytimeSeconds(period)
        } else {
            0L
        }

        return JsonObject().apply {
            addProperty("title", "Bestenliste")
            addProperty("category", category.key)
            addProperty("categoryLabel", category.label)
            addProperty("period", period.key)
            addProperty("periodLabel", manager.periodLabel(period, periodStart))
            addProperty("periodStartEpochSeconds", periodStart)
            addProperty("deadlineEpochSeconds", manager.deadlineEpochSeconds(period, periodStart))
            addProperty("deadlineLabel", manager.deadlineLabel(period, periodStart))
            addProperty("serverNowEpochSeconds", System.currentTimeMillis() / 1000)
            addProperty("status", manager.periodStatus(period, periodStart, category)?.name ?: "ACTIVE")
            addProperty("lessIsBetter", category.lessIsBetter)
            addProperty("hint", manager.hintText(category))
            addProperty("minPlaytimeSeconds", minPlaytime)
            addProperty("minPlaytimeLabel", manager.formatValue(LeaderboardCategory.PLAYTIME, minPlaytime.toInt()))
            add("prizes", JsonArray().apply { manager.prizes(category, period).forEach { add(it) } })
            addProperty("page", safePage)
            addProperty("totalPages", totalPages)
            addProperty("total", standings.size)
            addProperty("myRank", mine?.place ?: 0)
            addProperty("myValue", myValue)
            addProperty("myFormatted", manager.formatValue(category, myValue))
            add("items", items)
        }
    }

    /**
     * Sends one 128x128 map thumbnail for the requesting player's own gallery
     * image. Direct owner/file addressing stays admin-only everywhere else —
     * here the owner is always the player who sent the request.
     */
    fun handlePreviewRequest(player: Player, file: String) {
        if (!canOpenGui(player)) return
        if (!plugin.imageManager.isValidFileName(file) || !plugin.imageManager.hasImage(player.uniqueId, file)) {
            send(player, MenuModListener.PREVIEW_DATA_CHANNEL, JsonObject().apply {
                addProperty("file", file)
                addProperty("error", "unknown")
            })
            return
        }
        val thumb = plugin.imageManager.thumbFile(player.uniqueId, file)
        if (!thumb.isFile) {
            send(player, MenuModListener.PREVIEW_DATA_CHANNEL, JsonObject().apply {
                addProperty("file", file)
                addProperty("error", "unknown")
            })
            return
        }
        // Reading + Base64-encoding the thumbnail is file/CPU work: keep it
        // off the main thread, then send the chunks from main.
        plugin.server.scheduler.runTaskAsynchronously(plugin, Runnable {
            val prepared = try {
                val bytes = thumb.readBytes()
                val hash = "${thumb.length()}-${thumb.lastModified()}"
                // ByteBufCodecs.STRING_UTF8 caps a single payload string at 32767
                // chars — a base64 thumbnail can be much larger. Chunk it like the
                // full-resolution image pipeline does.
                val base64 = Base64.getEncoder().encodeToString(bytes)
                hash to base64.chunked(8_000)
            } catch (e: Exception) {
                plugin.logger.warning("Could not read preview for $file of ${player.name}: ${e.message}")
                null
            }
            plugin.server.scheduler.runTask(plugin, Runnable {
                if (prepared == null) {
                    send(player, MenuModListener.PREVIEW_DATA_CHANNEL, JsonObject().apply {
                        addProperty("file", file)
                        addProperty("error", "unknown")
                    })
                    return@Runnable
                }
                val (hash, chunks) = prepared
                for ((index, chunk) in chunks.withIndex()) {
                    send(player, MenuModListener.PREVIEW_DATA_CHANNEL, JsonObject().apply {
                        addProperty("file", file)
                        addProperty("hash", hash)
                        addProperty("index", index)
                        addProperty("total", chunks.size)
                        addProperty("chunk", chunk)
                    })
                }
            })
        })
    }

    // ------------------------------------------------------------------
    // Actions
    // ------------------------------------------------------------------

    private fun dispatchAction(player: Player, menu: String, action: String, doc: JsonObject) {
        when (menu) {
            "main" -> handleMainAction(player, action, doc)
            "settings" -> handleSettingsAction(player, action, doc)
            "toggles" -> handleTogglesAction(player, action, doc)
            "vault" -> handleVaultAction(player, action, doc)
            "vault_list" -> handleVaultListAction(player, action, doc)
            "vault_detail" -> handleVaultDetailAction(player, action, doc)
            "border" -> handleBorderAction(player, action, doc)
            "scoreboard" -> handleScoreboardAction(player, action, doc)
            "events" -> handleEventsAction(player, action, doc)
            "event_config" -> handleEventConfigAction(player, action, doc)
            "image" -> handleImageAction(player, action, doc)
        }
    }

    private fun handleMainAction(player: Player, action: String, doc: JsonObject) {
        // Legacy clients (≤ 1.19.0) with the removed inventory-menu
        // preference still ask for it — open the client GUI instead of
        // dead-ending (their screen already closed on send).
        if (action == "inventory") {
            openGui(player, "main")
            return
        }
        if (action != "click") return
        when (doc.string("button")) {
            "images" -> {
                if (plugin.imageManager.isBanned(player.uniqueId)) return
                openGui(player, "image")
            }
            "events" -> openGui(player, "events")
            "lobby" -> {
                if (plugin.eventManager.getSession(player.uniqueId) != null) return
                if (plugin.lobbyManager.isInLobby(player.uniqueId)) {
                    if (plugin.lobbyManager.locked && !player.hasPermission("diawars.admin")) {
                        player.sendMessage(mm("<red>Die Lobby ist derzeit gesperrt! Du kannst sie nicht verlassen.</red>"))
                        refresh(player, "main")
                    } else if (plugin.lobbyManager.leaveLobby(player)) {
                        player.sendMessage(mm("<green>Du hast die Lobby verlassen.</green>"))
                        closeGui(player)
                    } else {
                        refresh(player, "main")
                    }
                } else {
                    if (plugin.pvpManager.isInFight(player.uniqueId)) {
                        val remaining = plugin.pvpManager.fightTimeRemainingText(player.uniqueId)
                        player.sendMessage(mm("<red>Du kannst die Lobby nicht während eines Kampfes betreten!</red>\n\n<gray>Verbleibende Zeit:</gray> <yellow>$remaining</yellow>"))
                        refresh(player, "main")
                    } else if (plugin.lobbyManager.sendToLobby(player)) {
                        player.sendMessage(mm("<green>Willkommen in der Lobby!</green>"))
                        closeGui(player)
                    } else {
                        player.sendMessage(mm("<red>Die Lobby konnte nicht geladen werden!</red>"))
                        refresh(player, "main")
                    }
                }
            }
            "settings" -> openGui(player, "settings")
            "vault" -> openGui(player, "vault")
            "toggles" -> openGui(player, "toggles")
            "report" -> plugin.reportManager.openDialog(player)
            "bug" -> plugin.bugManager.openDialog(player)
            "playtime" -> plugin.playtimeManager.openStats(player)
            "leaderboard" -> openGui(player, "leaderboard")
            "mods" -> plugin.modWhitelistManager.openDialog(player)
            "rules" -> plugin.rulesManager.openRules(player)
        }
    }

    private fun handleSettingsAction(player: Player, action: String, doc: JsonObject) {
        if (action != "click") return
        when (doc.string("button")) {
            "border" -> openGui(player, "border")
            "scoreboard" -> openGui(player, "scoreboard")
        }
    }

    private fun handleTogglesAction(player: Player, action: String, doc: JsonObject) {
        if (action != "click") return
        // Under FORCED_ON/FORCED_OFF the organizer mode overrules the personal
        // toggle; under DEFAULT (and outside events) toggling works as usual.
        if (doc.string("button") == "pvp" && plugin.pvpManager.warForcesPvP(player.uniqueId)) {
            player.sendMessage(mm("<red>Dein PvP-Status kann w\u00e4hrend der Kriegszeit nicht ge\u00e4ndert werden. PvP ist f\u00fcr alle aktiviert.</red>"))
            refresh(player, "toggles")
            return
        }
        if (doc.string("button") == "pvp" && plugin.pvpManager.eventForcesPvP(player.uniqueId)) {
            when (doc.string("button")) {
                "pvp" -> {
                    player.sendMessage(mm("<red>Dein PvP-Status kann in einer Event-Welt nicht ge\u00e4ndert werden. Er wird vom Event-Er\u00f6ffner gesteuert.</red>"))
                    refresh(player, "toggles")
                }
            }
            return
        }
        when (doc.string("button")) {
            "pvp" -> {
                val result = plugin.pvpManager.togglePvP(player.uniqueId)
                if (result == PvPManager.ToggleResult.ALREADY_PENDING) {
                    plugin.pvpManager.cancelToggle(player.uniqueId)
                }
                refresh(player, "toggles")
            }
            "selfkill" -> {
                if (!plugin.pvpManager.isInFight(player.uniqueId)) {
                    player.health = 0.0
                    closeGui(player)
                }
            }
            "nightvision" -> {
                val next = plugin.nightVisionManager.toggle(player)
                if (next == null) {
                    player.sendMessage(mm("<red>Nachtsicht ist derzeit deaktiviert!</red>"))
                } else {
                    player.sendMessage(mm(if (next) "<green>✓ Nachtsicht aktiviert!</green>" else "<gray>Nachtsicht deaktiviert.</gray>"))
                }
                refresh(player, "toggles")
            }
            "inventory" -> {
                val item = player.inventory.itemInMainHand
                when (item.type) {
                    in de.davidsw.diawars.util.MaterialSets.SHULKER_BOXES -> {
                        if (plugin.shulkerAccessManager.openHeldShulker(player)) {
                            closeGui(player)
                        } else {
                            player.sendMessage(mm("<red>Diese Shulker-Box konnte nicht geöffnet werden!</red>"))
                        }
                    }
                    org.bukkit.Material.ENDER_CHEST -> {
                        plugin.shulkerAccessManager.openHeldEnderChest(player)
                        closeGui(player)
                    }
                    else -> player.sendMessage(mm("<red>Du musst eine Shulker-Box oder eine Enderkiste in der Hand haben!</red>"))
                }
            }
        }
    }

    private fun handleVaultAction(player: Player, action: String, doc: JsonObject) {
        if (action != "click") return
        when (doc.string("button")) {
            "list" -> openGui(player, "vault_list")
            "claim" -> {
                val id = doc.string("id")
                if (id.isNullOrBlank()) handleVaultClaim(player) else handleVaultClaim(player, id)
                refresh(player, "vault")
            }
            "unclaim" -> {
                val claims = plugin.store.vaultClaimStore
                val claim = claims.getClaimByOwner(player.uniqueId)
                if (claim != null) {
                    val name = vaultDisplayName(claim, plugin.vaultManager.getVaultById(claim.vaultId))
                    claims.unclaim(claim.vaultId)
                    player.sendMessage(mm("<yellow>Du hast dein Vault <gold>${escape(name)}</gold> freigegeben.</yellow>"))
                    reopenVault(player)
                } else {
                    refresh(player, "vault")
                }
            }
            "invite" -> {
                val name = doc.string("name")?.trim().orEmpty()
                if (name.isEmpty()) return
                val claims = plugin.store.vaultClaimStore
                val claim = claims.getClaimByOwner(player.uniqueId) ?: return
                val target = plugin.server.getPlayerExact(name)
                if (target == null) {
                    player.sendMessage(mm("<red>Dieser Spieler ist nicht online!</red>"))
                    return
                }
                if (target.uniqueId == player.uniqueId) {
                    player.sendMessage(mm("<red>Du kannst dich nicht selbst einladen!</red>"))
                    return
                }
                if (!plugin.teamManager.arePlayersInSameTeam(player.uniqueId, target.uniqueId)) {
                    player.sendMessage(mm("<red>Du kannst nur Spieler aus deinem eigenen Team einladen!</red>"))
                    return
                }
                if (target.uniqueId in claim.invited) {
                    player.sendMessage(mm("<red><yellow>${escape(target.name)}</yellow> ist bereits eingeladen!</red>"))
                    return
                }
                claims.invite(claim.vaultId, target.uniqueId)
                player.sendMessage(mm("<green>✓ <yellow>${escape(target.name)}</yellow> wurde zu deinem Vault eingeladen!</green>"))
                plugin.messageManager.sendOrQueue(
                    target.uniqueId,
                    "<green>Du wurdest von <yellow>${escape(player.name)}</yellow> zu seinem Vault eingeladen! Du kannst dort jetzt Diamantblöcke platzieren.</green>",
                    true,
                    player,
                )
                refresh(player, "vault")
            }
            "ban" -> {
                val name = doc.string("name")?.trim().orEmpty()
                if (name.isEmpty()) return
                val claims = plugin.store.vaultClaimStore
                val claim = claims.getClaimByOwner(player.uniqueId) ?: return
                val targetId = claim.invited.firstOrNull { PlayerNameCache.nameOf(it).equals(name, ignoreCase = true) }
                    ?: run {
                        player.sendMessage(mm("<red>Dieser Spieler ist nicht zu deinem Vault eingeladen!</red>"))
                        return
                    }
                claims.ban(claim.vaultId, targetId)
                player.sendMessage(mm("<yellow>✓ <yellow>${escape(name)}</yellow> wurde aus deinem Vault entfernt!</yellow>"))
                plugin.messageManager.sendOrQueue(
                    targetId,
                    "<red>Du wurdest aus dem Vault von <yellow>${escape(player.name)}</yellow> entfernt!</red>",
                    true,
                    player,
                )
                refresh(player, "vault")
            }
            "leave" -> {
                val id = doc.string("id")?.trim().orEmpty()
                if (id.isEmpty()) return
                val claims = plugin.store.vaultClaimStore
                val claim = claims.getClaim(id) ?: return
                if (claim.owner == player.uniqueId || player.uniqueId !in claim.invited) return
                val name = vaultDisplayName(claim, plugin.vaultManager.getVaultById(id))
                claims.leave(id, player.uniqueId)
                player.sendMessage(mm("<yellow>Du hast das Vault <gold>${escape(name)}</gold> verlassen.</yellow>"))
                plugin.messageManager.sendOrQueue(
                    claim.owner,
                    "<yellow><yellow>${escape(player.name)}</yellow> hat dein Vault <gold>${escape(name)}</gold> verlassen.</yellow>",
                    true,
                    player,
                )
                reopenVault(player, id)
            }
            "rename" -> {
                val name = doc.string("name")?.trim().orEmpty()
                if (name.isEmpty() || name.length > 32) {
                    player.sendMessage(mm("<red>Ungültiger Name! Bitte 1 bis 32 Zeichen eingeben.</red>"))
                    return
                }
                val claims = plugin.store.vaultClaimStore
                val claim = claims.getClaimByOwner(player.uniqueId) ?: return
                claims.rename(claim.vaultId, name)
                player.sendMessage(mm("<green>✓ Vault in <gold>${escape(name)}</gold> umbenannt.</green>"))
                refresh(player, "vault")
            }
        }
    }

    private fun handleVaultClaim(player: Player, id: String) {
        val claims = plugin.store.vaultClaimStore
        val team = plugin.teamManager.getPlayerTeam(player.uniqueId)
        if (team == null) {
            player.sendMessage(mm("<red>Du bist in keinem Team!</red>"))
            return
        }
        if (claims.hasClaimedAnyVault(player.uniqueId)) {
            player.sendMessage(mm("<red>Du hast bereits einen Vault beansprucht!</red>"))
            return
        }
        val vault = plugin.vaultManager.getVaultById(id)
        if (vault == null) {
            player.sendMessage(mm("<red>Dieses Vault existiert nicht!</red>"))
            return
        }
        if (vault.team != team) {
            player.sendMessage(mm("<red>Dieses Vault gehört nicht deinem Team!</red>"))
            return
        }
        if (plugin.vaultManager.findNearbyVault(player.location)?.id != id) {
            player.sendMessage(mm("<red>Du musst in der Nähe dieses Vaults stehen um es zu beanspruchen!</red>"))
            return
        }
        if (claims.getClaim(id) != null) {
            player.sendMessage(mm("<red>Dieses Vault wurde bereits beansprucht!</red>"))
            return
        }
        claims.claim(id, player.uniqueId)
        player.sendMessage(mm("<green>✓ Du hast das Vault <gold>${escape(vault.displayName)}</gold> beansprucht!</green>"))
    }

    private fun handleVaultClaim(player: Player) {
        val claims = plugin.store.vaultClaimStore
        val team = plugin.teamManager.getPlayerTeam(player.uniqueId)
        if (team == null) {
            player.sendMessage(mm("<red>Du bist in keinem Team!</red>"))
            return
        }
        if (claims.hasClaimedAnyVault(player.uniqueId)) {
            // Legacy no-id claim must never toggle into unclaim: a duplicate
            // or racy claim action would otherwise silently destroy the
            // player's claim (unclaiming is the explicit "unclaim" action).
            player.sendMessage(mm("<red>Du hast bereits ein Vault beansprucht! Zum Freigeben nutze die Vault-Verwaltung.</red>"))
            return
        }
        val vault = plugin.vaultManager.findNearbyVault(player.location)
        if (vault == null) {
            player.sendMessage(mm("<red>Du musst in der Nähe eines Vaults stehen um es zu beanspruchen!</red>"))
            return
        }
        if (vault.team != team) {
            player.sendMessage(mm("<red>Dieses Vault gehört nicht deinem Team!</red>"))
            return
        }
        val existingClaim = claims.getClaim(vault.id)
        if (existingClaim != null) {
            val owner = PlayerNameCache.nameOf(existingClaim.owner)
            player.sendMessage(mm("<red>Dieses Vault wurde bereits von <gold>$owner</gold> beansprucht!</red>"))
            return
        }
        claims.claim(vault.id, player.uniqueId)
        player.sendMessage(mm("<green>✓ Du hast das Vault <gold>${escape(vault.displayName)}</gold> beansprucht!</green>"))
    }

    private fun handleVaultListAction(player: Player, action: String, doc: JsonObject) {
        if (action == "click") sendVaultInfo(player, doc.string("id") ?: return)
    }

    private fun handleVaultDetailAction(player: Player, action: String, doc: JsonObject) {
        if (action == "info") sendVaultInfo(player, doc.string("id") ?: return)
    }

    private fun sendVaultInfo(player: Player, id: String) {
        val vault = plugin.vaultManager.getVaultById(id) ?: return
        val claims = plugin.store.vaultClaimStore
        val diamonds = plugin.store.vaultDiamondStore
        val claim = claims.getClaim(vault.id)
        val vaultDiamonds = diamonds.getVaultCount(vault.id)
        val statusText = if (claim != null) {
            val ownerName = PlayerNameCache.nameOf(claim.owner)
            "<green>Beansprucht</green> <gray>von</gray> <yellow>${escape(ownerName)}</yellow>"
        } else "<yellow>Frei</yellow>"
        val teamColor = when (vault.team) { Team.TEAM_A -> "green"; Team.TEAM_B -> "blue" }
        val name = claim?.let { vaultDisplayName(it, vault) } ?: vault.displayName
        player.sendMessage(mm("<$teamColor>${escape(name)}</$teamColor> <gray>-</gray> $statusText <gray>|</gray> <aqua>$vaultDiamonds</aqua><gray> Diamanten</gray> <gray>|</gray> <white>${escape(vault.world)} ${escape(vaultLocation(vault))}</white>"))
    }

    private fun handleBorderAction(player: Player, action: String, doc: JsonObject) {
        val prefs = plugin.store.borderPreferencesStore
        val particleTypes = listOf("REDSTONE","FLAME","GLOW","END_ROD","SOUL","ENCHANT","PORTAL","HEART")
        val colorNames = listOf("YELLOW","RED","BLUE","GREEN","ORANGE","PURPLE","WHITE","AQUA")
        when (action) {
            "toggle" -> prefs.setEnabled(player.uniqueId, !prefs.getPreference(player.uniqueId).enabled)
            "set_enabled" -> prefs.setEnabled(player.uniqueId, doc.bool("enabled", prefs.getPreference(player.uniqueId).enabled))
            "particle" -> {
                val current = prefs.getPreference(player.uniqueId).particleType
                val next = particleTypes[(particleTypes.indexOf(current).let { if (it >= 0) it else 0 } + 1) % particleTypes.size]
                prefs.setParticleType(player.uniqueId, next)
            }
            "particle_set" -> doc.string("value")?.takeIf { it in particleTypes }?.let { prefs.setParticleType(player.uniqueId, it) }
            "color" -> {
                val current = colorToName(prefs.getPreference(player.uniqueId).color)
                val next = colorNames[(colorNames.indexOf(current).let { if (it >= 0) it else 0 } + 1) % colorNames.size]
                prefs.setColor(player.uniqueId, de.davidsw.diawars.util.ColorParser.parseOrDefault(next))
            }
            "color_set" -> doc.string("value")?.takeIf { it in colorNames }?.let {
                prefs.setColor(player.uniqueId, de.davidsw.diawars.util.ColorParser.parseOrDefault(it))
            }
            "distance" -> {
                val delta = doc.int("delta")
                val current = prefs.getPreference(player.uniqueId).renderDistance
                prefs.setRenderDistance(player.uniqueId, current + delta)
            }
            "set_distance" -> prefs.setRenderDistance(player.uniqueId, doc.int("value", prefs.getPreference(player.uniqueId).renderDistance))
            "density_h" -> prefs.setHorizontalDensity(player.uniqueId, prefs.getPreference(player.uniqueId).density.horizontal + doc.int("delta"))
            "set_density_h" -> prefs.setHorizontalDensity(player.uniqueId, doc.int("value", prefs.getPreference(player.uniqueId).density.horizontal))
            "density_v" -> prefs.setVerticalDensity(player.uniqueId, prefs.getPreference(player.uniqueId).density.vertical + doc.int("delta"))
            "set_density_v" -> prefs.setVerticalDensity(player.uniqueId, doc.int("value", prefs.getPreference(player.uniqueId).density.vertical))
            "amount" -> prefs.setAmount(player.uniqueId, prefs.getPreference(player.uniqueId).amount + doc.int("delta"))
            "set_amount" -> prefs.setAmount(player.uniqueId, doc.int("value", prefs.getPreference(player.uniqueId).amount))
            "reset" -> prefs.resetToDefault(player.uniqueId)
        }
        refresh(player, "border")
    }

    private fun handleScoreboardAction(player: Player, action: String, doc: JsonObject) {
        val store = plugin.store.scoreboardPreferencesStore
        when (action) {
            "toggle_sidebar" -> store.setSidebarEnabled(player.uniqueId, !store.isSidebarEnabled(player.uniqueId))
            "set_sidebar" -> store.setSidebarEnabled(player.uniqueId, doc.bool("enabled", store.isSidebarEnabled(player.uniqueId)))
            "toggle_component" -> {
                val comp = runCatching { ScoreboardComponent.valueOf(doc.string("component") ?: "") }.getOrNull() ?: return
                store.toggleComponent(player.uniqueId, comp)
            }
            "set_component" -> {
                val comp = runCatching { ScoreboardComponent.valueOf(doc.string("component") ?: "") }.getOrNull() ?: return
                val enabled = comp in store.getPreference(player.uniqueId).enabledComponents
                store.setComponentEnabled(player.uniqueId, comp, doc.bool("enabled", enabled))
            }
            "set_all" -> store.setAllComponentsEnabled(player.uniqueId, doc.bool("enabled", false))
            "reset" -> store.resetToDefault(player.uniqueId)
        }
        refresh(player, "scoreboard")
    }

    // Configurable event effects with their German label and the maximum
    // level the stepper may set (binary effects cap at 1; Resistance caps at
    // 4 so nobody becomes fully invincible).
    /**
     * Maximum level of a configurable event effect (same table the client
     * steppers use), or null when the effect is not configurable at all.
     * Shared with the /event config command path and EventManager's
     * apply-time clamp so no path can exceed the menu caps.
     */
    fun eventEffectMaxLevel(typeName: String): Int? =
        effectSpecs.firstOrNull { it.first == typeName }?.third

    private val effectSpecs = listOf(
        Triple("SPEED", "Schnelligkeit", 5),
        Triple("JUMP_BOOST", "Sprungkraft", 5),
        Triple("NIGHT_VISION", "Nachtsicht", 1),
        Triple("FIRE_RESISTANCE", "Feuerresistenz", 1),
        Triple("RESISTANCE", "Resistenz", 4),
        Triple("STRENGTH", "St\u00e4rke", 5),
        Triple("SATURATION", "S\u00e4ttigung", 1),
        Triple("HASTE", "Eile", 2),
        Triple("REGENERATION", "Regeneration", 3),
        Triple("WATER_BREATHING", "Unterwasseratmung", 1),
        Triple("SLOW_FALLING", "Sanfter Fall", 1),
        Triple("GLOWING", "Leuchten", 1),
        Triple("ABSORPTION", "Absorption", 10),
        Triple("HEALTH_BOOST", "Extraenergie", 10),
        Triple("CONDUIT_POWER", "Meereskraft", 1),
        Triple("INVISIBILITY", "Unsichtbarkeit", 1),
    )

    private val cancelArmedAt = mutableMapOf<UUID, Long>()

    /** Last non-empty event_config filter per player (the tab page being viewed). */
    private val eventConfigFilters = mutableMapOf<UUID, String>()
    private fun isCancelArmed(playerId: UUID): Boolean {
        val armedAt = cancelArmedAt[playerId] ?: return false
        val armed = System.currentTimeMillis() - armedAt in 0 until 15_000L
        if (!armed) cancelArmedAt.remove(playerId)
        return armed
    }

    private fun handleEventsAction(player: Player, action: String, doc: JsonObject) {
        when (action) {
            "create" -> {
                if (plugin.eventManager.getSession(player.uniqueId) != null) return
                // Refuse up front instead of letting the player name an event that
                // the create command then rejects (createEvent re-checks anyway).
                plugin.eventManager.countdownBlock(player, creating = true)?.let {
                    respond(player, it)
                    return
                }
                plugin.eventManager.lobbyBlock(player)?.let {
                    respond(player, it)
                    return
                }
                plugin.textInputManager.openPrompt(player, TextInputManager.Prompt.EVENT_CREATE)
            }
            "resume" -> {
                if (plugin.eventManager.getSession(player.uniqueId) != null) return
                val id = doc.string("id")
                val result = if (id.isNullOrBlank()) plugin.eventManager.resumeBuilding(player)
                else plugin.eventManager.resumeBuilding(player, id)
                respond(player, result)
                refresh(player, "events")
            }
            "submit" -> {
                respond(player, plugin.eventManager.submitEvent(player))
                refresh(player, "events")
            }
            "withdraw" -> {
                val id = doc.string("id") ?: return
                respond(player, plugin.eventManager.withdrawSubmission(player, id))
                refresh(player, "events")
            }
            "cancel" -> {
                val session = plugin.eventManager.getSession(player.uniqueId)
                if (session == null || session.mode != EventManager.SessionMode.BUILD) {
                    respond(player, plugin.eventManager.cancelEvent(player))
                    refresh(player, "events")
                    return
                }
                // The client confirm dialog sends confirmed=true and deletes at once;
                // without it the two-click arm (15 s) remains the confirmation.
                if (!doc.bool("confirmed") && !isCancelArmed(player.uniqueId)) {
                    cancelArmedAt[player.uniqueId] = System.currentTimeMillis()
                    sendData(player, "events", "", buildEvents(player).apply { addProperty("cancelArmed", true) })
                } else {
                    cancelArmedAt.remove(player.uniqueId)
                    respond(player, plugin.eventManager.cancelEvent(player))
                    refresh(player, "events")
                }
            }
            "leave" -> {
                respond(player, plugin.eventManager.leaveEvent(player))
                refresh(player, "events")
            }
            "config" -> {
                val session = plugin.eventManager.getSession(player.uniqueId) ?: return
                if (!plugin.eventManager.canEditEventConfig(player, session.eventId)) return
                openGui(player, "event_config")
            }
            "join" -> {
                val id = doc.string("id") ?: return
                respond(player, plugin.eventManager.joinEvent(player, id))
                refresh(player, "events")
            }
            "upcoming_info" -> {
                val id = doc.string("id") ?: return
                val event = plugin.store.eventStore.getEvent(id) ?: return
                val startText = DateTimeParser.parseToString(event.startTime) ?: "Unbekannt"
                val endText = DateTimeParser.parseToString(event.endTime) ?: "Unbekannt"
                player.sendMessage(mm("<gold>${escape(event.name)}</gold> <gray>startet am</gray> <yellow>$startText</yellow> <gray>und endet am</gray> <yellow>$endText</yellow>"))
            }
        }
    }

    private fun handleEventConfigAction(player: Player, action: String, doc: JsonObject) {
        val session = plugin.eventManager.getSession(player.uniqueId) ?: return
        if (!plugin.eventManager.canEditEventConfig(player, session.eventId)) return
        val eventId = session.eventId
        val configStore = plugin.store.eventConfigStore
        val organizerLive = session.mode == EventManager.SessionMode.PLAY
        when (action) {
            "gamemode" -> configStore.update(eventId) { cfg ->
                val modes = GameMode.entries.toList()
                val idx = modes.indexOf(cfg.gameMode).takeIf { it >= 0 } ?: 0
                cfg.copy(gameMode = modes[(idx + 1) % modes.size])
            }
            "gamemode_set" -> {
                val mode = GameMode.entries.firstOrNull { it.name == doc.string("mode") } ?: return
                configStore.update(eventId) { it.copy(gameMode = mode) }
                if (organizerLive) plugin.eventManager.applyLiveConfig(eventId)
            }
            "builder_gamemode_set" -> {
                val mode = GameMode.entries.firstOrNull { it.name == doc.string("mode") } ?: return
                respond(player, plugin.eventManager.setPersonalGamemode(player, mode))
            }
            "pvp_mode_set" -> {
                val mode = de.davidsw.diawars.stores.EventPvPMode.entries
                    .firstOrNull { it.name == doc.string("mode") } ?: return
                configStore.update(eventId) { it.copy(pvpMode = mode) }
                // Effective PvP reads the config live; nothing else to push.
            }
            "spawn_set" -> {
                respond(player, plugin.eventManager.setEventSpawn(player))
            }
            "spawn_clear" -> {
                respond(player, plugin.eventManager.clearEventSpawn(player))
            }
            "time_mode" -> {
                configStore.update(eventId) { it.copy(advanceTime = !it.advanceTime) }
                plugin.eventManager.applyTimeConfig(eventId)
            }
            "time_delta" -> {
                val delta = doc.int("delta")
                if (!configStore.getConfig(eventId).advanceTime) {
                    configStore.update(eventId) { it.copy(fixedTime = ((it.fixedTime + delta) % 24000 + 24000) % 24000) }
                    plugin.eventManager.applyTimeConfig(eventId)
                }
            }
            "time_fixed_set" -> {
                val fixed = doc.bool("fixed")
                configStore.update(eventId) { it.copy(advanceTime = !fixed) }
                plugin.eventManager.applyTimeConfig(eventId)
            }
            "time_preset" -> {
                val ticks = doc.int("ticks").coerceIn(0, 23999).toLong()
                configStore.update(eventId) { it.copy(advanceTime = false, fixedTime = ticks) }
                plugin.eventManager.applyTimeConfig(eventId)
            }
            "weather_fixed_set" -> {
                val fixed = doc.bool("fixed")
                configStore.update(eventId) { cfg ->
                    cfg.copy(fixedWeather = if (fixed) cfg.fixedWeather.ifEmpty { "CLEAR" } else "")
                }
                plugin.eventManager.applyWeatherConfig(eventId)
            }
            "weather_preset" -> {
                val weather = doc.string("weather")?.uppercase() ?: return
                if (weather !in setOf("CLEAR", "RAIN", "THUNDER")) return
                configStore.update(eventId) { it.copy(fixedWeather = weather) }
                plugin.eventManager.applyWeatherConfig(eventId)
            }
            "inv_save" -> {
                configStore.update(eventId) {
                    it.copy(
                        startingInventory = player.inventory.storageContents.toList(),
                        startingArmor = player.inventory.armorContents.toList(),
                        startingOffHand = player.inventory.itemInOffHand.clone(),
                    )
                }
                player.sendMessage(mm("<green>✓ Aktuelles Inventar als Start-Inventar gespeichert!</green>"))
            }
            "inv_clear" -> {
                configStore.update(eventId) { it.copy(startingInventory = emptyList(), startingArmor = emptyList(), startingOffHand = null) }
                player.sendMessage(mm("<yellow>Start-Inventar wurde geleert.</yellow>"))
            }
            "gamerule" -> {
                val key = doc.string("key") ?: return
                if (key !in de.davidsw.diawars.stores.EventGameRules.CONFIGURABLE) return
                // Explicit enabled (checkbox screens) wins; without it, toggle as before.
                val explicit = doc.get("enabled")?.takeIf { it.isJsonPrimitive }?.asBoolean
                configStore.update(eventId) { cfg ->
                    val current = cfg.gameRules[key] ?: de.davidsw.diawars.stores.EventGameRules.DEFAULTS[key] ?: true
                    cfg.copy(gameRules = cfg.gameRules + (key to (explicit ?: !current)))
                }
                if (organizerLive) plugin.eventManager.applyLiveConfig(eventId)
            }
            "gamerules_set_all" -> {
                val enabled = doc.bool("enabled")
                configStore.update(eventId) { cfg ->
                    cfg.copy(gameRules = de.davidsw.diawars.stores.EventGameRules.CONFIGURABLE.keys.associateWith { enabled })
                }
                if (organizerLive) plugin.eventManager.applyLiveConfig(eventId)
            }
            "gamerules_reset" -> {
                configStore.update(eventId) { it.copy(gameRules = de.davidsw.diawars.stores.EventGameRules.DEFAULTS) }
                if (organizerLive) plugin.eventManager.applyLiveConfig(eventId)
            }
            "effects_reset" -> {
                configStore.update(eventId) { it.copy(effects = emptyList()) }
                if (organizerLive) plugin.eventManager.applyLiveConfig(eventId)
            }
            "effect" -> {
                val effectName = doc.string("type") ?: return
                val rightClick = doc.bool("rightClick")
                val maxLevel = effectSpecs.firstOrNull { it.first == effectName }?.third ?: return
                configStore.update(eventId) { cfg ->
                    val currentLevel = (cfg.effects.firstOrNull { it.type == effectName }?.amplifier ?: -1) + 1
                    // Clamp at both ends: incrementing past the cap stays there (no wrap to 0).
                    val newLevel = if (rightClick) (currentLevel - 1).coerceAtLeast(0)
                    else (currentLevel + 1).coerceAtMost(maxLevel)
                    val filtered = cfg.effects.filterNot { it.type == effectName }
                    cfg.copy(effects = if (newLevel == 0) filtered else filtered + EventPotionEffect(effectName, newLevel - 1))
                }
                if (organizerLive) plugin.eventManager.applyLiveConfig(eventId)
            }
        }
        refresh(player, "event_config", eventConfigFilters[player.uniqueId] ?: "")
    }

    private fun handleImageAction(player: Player, action: String, doc: JsonObject) {
        when (action) {
            "upload" -> plugin.imageManager.requestUploadUi(player)
            "get" -> {
                // Same ban gate as /image get and the image section itself:
                // a banned player must not pull map items through the menu.
                if (plugin.imageManager.isBanned(player.uniqueId)) {
                    pendingImageErrors[player.uniqueId] =
                        "Du bist für die Bilder-Funktion gesperrt! Wende dich an einen Admin."
                    return
                }
                val count = (doc.get("count")?.takeIf { it.isJsonPrimitive }?.asInt ?: 1).coerceIn(1, 64)
                val files = doc.get("files")?.takeIf { it.isJsonArray }?.asJsonArray
                    ?.mapNotNull { el -> el.takeIf { it.isJsonPrimitive }?.asString }
                    ?.filter { plugin.imageManager.isValidFileName(it) }
                    ?: listOfNotNull(doc.string("file")?.takeIf { plugin.imageManager.isValidFileName(it) })
                if (files.isEmpty()) return
                // Atomic multi-give: the total space for all parts x count is
                // checked before anything is handed out. Errors go to the
                // interface (pending error on the next image section, which
                // gallery/viewer render), successes stay in chat.
                when (val result = plugin.imageManager.giveImagesMulti(player, player.uniqueId, files, count)) {
                    is ImageManager.Result.Success -> pendingImageSuccesses[player.uniqueId] =
                        result.message.replace(Regex("<[^>]*>"), "")
                    is ImageManager.Result.Error -> pendingImageErrors[player.uniqueId] =
                        result.message.replace(Regex("<[^>]*>"), "")
                }
            }

            "rename" -> {
                val requested = doc.string("name")?.trim() ?: return
                if (requested.isEmpty() || requested.length > 32 || requested.contains('(') || requested.contains(')')
                    || !plugin.imageManager.isValidFileName(requested)) {
                    player.sendMessage(mm("<red>Ungültiger Name! Buchstaben, Zahlen, . _ - und Leerzeichen (max. 32 Zeichen), keine Klammern.</red>"))
                    return
                }
                val files = doc.get("files")?.takeIf { it.isJsonArray }?.asJsonArray
                    ?.mapNotNull { el -> el.takeIf { it.isJsonPrimitive }?.asString }
                    ?: listOfNotNull(doc.string("file"))
                if (files.isEmpty()) return
                val owner = player.uniqueId
                val aliases = plugin.store.imageDisplayNameStore
                if (files.size == 1) {
                    val file = files[0]
                    if (!plugin.imageManager.hasImage(owner, file)) return
                    if (aliases.displayName(owner, file) == requested) return
                    aliases.setName(owner, file, requested)
                    player.sendMessage(mm("<green>✓ Bild in <gold>${escape(requested)}</gold> umbenannt.</green>"))
                } else {
                    var changed = 0
                    files.forEachIndexed { index, file ->
                        if (!plugin.imageManager.hasImage(owner, file)) return@forEachIndexed
                        val current = aliases.displayName(owner, file)
                        val partNo = splitPartRegex.matchEntire(current)?.groupValues?.get(2)?.toIntOrNull() ?: (index + 1)
                        aliases.setName(owner, file, "$requested ($partNo)")
                        changed++
                    }
                    if (changed == 0) return
                    player.sendMessage(mm("<green>✓ $changed Teile in <gold>${escape(requested)}</gold> umbenannt.</green>"))
                }
                refresh(player, "image", doc.string("page") ?: "0")
            }
        }
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private fun buttonJson(id: String, label: String, icon: String, lore: List<String>, slot: Int, enabled: Boolean = true, glow: Boolean = false): JsonObject =
        JsonObject().apply {
            addProperty("id", id)
            addProperty("label", label)
            addProperty("icon", icon)
            addProperty("enabled", enabled)
            addProperty("glow", glow)
            addProperty("slot", slot)
            add("lore", JsonArray().apply { lore.forEach { add(it) } })
        }

    private fun refresh(player: Player, section: String, filter: String = "") {
        sendData(player, section, filter, buildSection(player, section, filter))
    }

    /**
     * After leaving/releasing a vault, reopen the vault entry point exactly as
     * the main-menu Vault button would now (selector while any invitation
     * remains, otherwise the owned/claim vault view) instead of refreshing the
     * detail of the vault just left. The client replaces that stale detail in
     * its back history (see MenuScreens). Falls back to the old refresh when
     * the GUI channel cannot be opened.
     */
    private fun reopenVault(player: Player, fallbackFilter: String = "") {
        if (!openGui(player, "vault")) refresh(player, "vault", fallbackFilter)
    }

    private fun closeGui(player: Player) {
        val payload = JsonObject().apply { addProperty("screen", "close") }
        send(player, MenuModListener.OPEN_CHANNEL, payload)
    }

    private fun sendData(player: Player, section: String, filter: String, data: JsonObject) {
        val answer = JsonObject().apply {
            addProperty("section", section)
            addProperty("filter", filter)
            add("data", data)
        }
        send(player, MenuModListener.DATA_CHANNEL, answer)
    }

    private fun send(player: Player, channel: String, payload: JsonObject): Boolean = try {
        player.sendPluginMessage(plugin, channel, ImageListener.writeVarIntPrefixedUtf8(payload.toString()))
        true
    } catch (e: Exception) {
        plugin.logger.warning("Could not send menu GUI payload '$channel' to ${player.name}: ${e.message}")
        false
    }

    private fun respond(player: Player, result: EventManager.Result) {
        when (result) {
            is EventManager.Result.Success -> player.sendMessage(mm(result.message))
            is EventManager.Result.Error -> player.sendMessage(mm(result.message))
        }
    }

    private fun colorToName(color: org.bukkit.Color): String = when (color) {
        org.bukkit.Color.RED -> "RED"
        org.bukkit.Color.BLUE -> "BLUE"
        org.bukkit.Color.GREEN -> "GREEN"
        org.bukkit.Color.YELLOW -> "YELLOW"
        org.bukkit.Color.ORANGE -> "ORANGE"
        org.bukkit.Color.PURPLE -> "PURPLE"
        org.bukkit.Color.WHITE -> "WHITE"
        org.bukkit.Color.AQUA -> "AQUA"
        else -> "${color.red},${color.green},${color.blue}"
    }

    private fun JsonObject.string(key: String): String? =
        get(key)?.takeIf { it.isJsonPrimitive }?.asString

    private fun JsonObject.int(key: String, fallback: Int = 0): Int =
        get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asInt ?: fallback

    private fun JsonObject.bool(key: String, fallback: Boolean = false): Boolean =
        get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }?.asBoolean ?: fallback

    fun clearPlayer(playerId: UUID) {
        cancelArmedAt.remove(playerId)
        pageRows.remove(playerId)
        pendingImageErrors.remove(playerId)
        pendingImageSuccesses.remove(playerId)
        eventConfigFilters.remove(playerId)
    }
}
