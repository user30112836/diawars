package de.davidsw.diawars.managers

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import de.davidsw.diawars.Diawars
import de.davidsw.diawars.listeners.AdminModListener
import de.davidsw.diawars.managers.Team
import de.davidsw.diawars.listeners.ImageListener
import de.davidsw.diawars.stores.EventState
import de.davidsw.diawars.stores.LeaderboardCategory
import de.davidsw.diawars.stores.LeaderboardPeriod
import de.davidsw.diawars.util.DateTimeParser
import de.davidsw.diawars.util.MiniMessageHelper.mm
import de.davidsw.diawars.util.PlayerNameCache
import de.davidsw.diawars.util.ServerClock
import org.bukkit.entity.Player
import java.util.UUID

/**
 * Bridges the {@code /admin} features into the Diawars Admin client mod.
 *
 * <p>The admin mod announces itself with {@code diawars:admin_client_info}
 * (see [AdminModListener]); only admins may do that — non-admins are kicked
 * and online admins are notified. The GUI itself is pulled data:
 * {@code /admin} without arguments sends {@code diawars:admin_open} and the
 * mod then fetches the lists it shows via {@code diawars:admin_fetch}
 * (sections: overview, bugs, reports, report, mods, events, images,
 * images_player, log, players, eventids, realtime). The answers go out as
 * {@code diawars:admin_data} JSON. Actions are <b>not</b> a separate channel:
 * the mod runs the regular {@code /admin ...} commands itself, so permission
 * checks, validation, logging and chat feedback stay server-side in one
 * place ([AdminCommand]).</p>
 */
class AdminGuiManager(private val plugin: Diawars) {

    companion object {
        private val SPLIT_PART = Regex("^(.*) \\((\\d+)\\)$")
        private fun splitPartOf(file: String) = SPLIT_PART.matchEntire(file)
    }

    /** Players whose client announced the admin mod (validated admin state). */
    private val adminModUsers = mutableSetOf<UUID>()

    // ------------------------------------------------------------------
    // admin mod tracking
    // ------------------------------------------------------------------

    fun markAdminModUser(id: UUID) = synchronized(adminModUsers) { adminModUsers.add(id) }

    fun clearAdminModUser(id: UUID) = synchronized(adminModUsers) { adminModUsers.remove(id) }

    fun hasAdminMod(id: UUID): Boolean = synchronized(adminModUsers) { id in adminModUsers }

    /** GUI may open only for admins whose client announced the admin mod. */
    fun canOpenGui(player: Player): Boolean =
        player.hasPermission("diawars.admin") &&
            hasAdminMod(player.uniqueId) &&
            AdminModListener.OPEN_CHANNEL in player.listeningPluginChannels

    /**
     * Opens the admin GUI in the client mod. Returns false when the player is
     * not an admin-mod admin (the command then keeps its old help output).
     */
    fun openGui(player: Player): Boolean {
        if (!canOpenGui(player)) return false
        return try {
            player.sendPluginMessage(plugin, AdminModListener.OPEN_CHANNEL, ImageListener.writeVarIntPrefixedUtf8("{}"))
            true
        } catch (e: Exception) {
            plugin.logger.warning("Could not open the admin GUI for ${player.name}: ${e.message}")
            false
        }
    }

    // ------------------------------------------------------------------
    // admin mod join validation (kick non-admins, notify admins)
    // ------------------------------------------------------------------

    /**
     * Validates an admin-mod announcement: admins are registered, everyone
     * else is kicked and the online admins are notified.
     */
    fun handleAdminModUser(player: Player) {
        if (player.hasPermission("diawars.admin")) {
            markAdminModUser(player.uniqueId)
            return
        }

        val name = player.name
        plugin.logger.warning("Kicked $name: admin mod is only allowed for diawars.admin holders.")
        plugin.server.scheduler.runTask(plugin, Runnable {
            if (player.isOnline) {
                player.kick(
                    mm(
                        "<red>Die Diawars Admin-Mod ist nur für Server-Admins! " +
                                "Bitte entferne sie und verbinde dich erneut.</red>",
                    ),
                )
            }
            plugin.server.onlinePlayers
                .filter { it.uniqueId != player.uniqueId && it.hasPermission("diawars.admin") }
                .forEach {
                    it.sendMessage(
                        mm(
                            "<yellow>⚠ <gold>$name</gold> wurde gekickt: die Diawars Admin-Mod " +
                                    "darf nur von Server-Admins verwendet werden.</yellow>",
                        ),
                    )
                }
        })
    }

    // ------------------------------------------------------------------
    // data fetches (admin mod GUI pulls)
    // ------------------------------------------------------------------

    /**
     * Answers one {@code diawars:admin_fetch} (JSON {@code {section, filter}})
     * with a {@code diawars:admin_data} answer. The section build runs on the
     * main thread (store/YAML state is main-thread data); the send itself is
     * safe from there as well.
     */
    fun handleFetch(player: Player, section: String, filter: String) {
        plugin.server.scheduler.runTask(plugin, Runnable {
            if (!player.isOnline || !player.hasPermission("diawars.admin")) return@Runnable
            if (!hasAdminMod(player.uniqueId)) return@Runnable

            val data = try {
                buildSection(section, filter, player)
                    ?: JsonObject().apply { addProperty("error", "Unbekannter Bereich.") }
            } catch (e: Exception) {
                plugin.logger.warning("Admin GUI data for section '$section' failed: ${e.message}")
                JsonObject().apply { addProperty("error", "Daten konnten nicht geladen werden.") }
            }
            sendData(player, section, filter, data)
        })
    }

    private fun sendData(player: Player, section: String, filter: String, data: JsonObject) {
        var answer = JsonObject().apply {
            addProperty("section", section)
            addProperty("filter", filter)
            add("data", data)
        }
        var json = answer.toString()
        // The plugin-message string cap is 32767 bytes; an oversized section
        // must degrade to an error answer instead of throwing on every poll.
        if (json.toByteArray(Charsets.UTF_8).size > 32000) {
            plugin.logger.warning("Admin GUI section '$section' exceeds the wire limit and was replaced by an error answer.")
            answer = JsonObject().apply {
                addProperty("section", section)
                addProperty("filter", filter)
                add("data", JsonObject().apply { addProperty("error", "Daten zu groß für die Übertragung.") })
            }
            json = answer.toString()
        }
        try {
            player.sendPluginMessage(
                plugin,
                AdminModListener.DATA_CHANNEL,
                ImageListener.writeVarIntPrefixedUtf8(json),
            )
        } catch (e: Exception) {
            plugin.logger.warning("Could not send admin GUI data '$section' to ${player.name}: ${e.message}")
        }
    }

    private fun buildSection(section: String, filter: String, admin: Player): JsonObject? = when (section) {
        "overview" -> buildOverview()
        "config" -> buildConfig()
        "teams" -> buildTeams()
        "vaults" -> buildVaults()
        "whitelist" -> buildWhitelist(admin)
        "config" -> buildConfig()
        "bugs" -> buildBugs(admin)
        "reports" -> buildReports(admin)
        "report" -> buildReport(filter)
        "mods" -> buildMods(admin)
        "events" -> buildEvents(filter)
        "images" -> buildImageOverview()
        "images_player" -> buildImagesPlayer(filter)
        "log" -> buildLog(filter)
        "players" -> buildPlayers()
        "pvp" -> buildPvp()
        "eventids" -> buildEventIds()
        "playtime" -> buildPlaytime(filter)
        "realtime" -> buildRealtime()
        "countdown" -> buildCountdown()
        "war" -> buildWar()
        "leaderboard" -> buildLeaderboard()
        else -> null
    }

    // ------------------------------------------------------------------
    // section builders
    // ------------------------------------------------------------------

    private fun buildOverview(): JsonObject = JsonObject().apply {
        addProperty("bugs", plugin.store.bugStore.getUnresolved().size)
        addProperty("reports", plugin.store.reportStore.getOpen().size)
        addProperty("mods", plugin.store.modRequestStore.getOpen().size)
        addProperty("pendingEvents", plugin.eventManager.listByState(EventState.SUBMITTED).size)
        addProperty("onlinePlayers", plugin.server.onlinePlayers.size)
        addProperty("lobbyLocked", plugin.lobbyManager.locked)
        addProperty("manualLocked", plugin.lobbyManager.manualLocked)
        addProperty("lobbyPlayers", plugin.lobbyManager.lobbyPlayerCount())
        addProperty("countdownActive", plugin.countdownManager.isRunning())
        addProperty("countdownRemainingSeconds", plugin.countdownManager.remainingSeconds())
        addProperty("countdownTargetEpochSeconds", plugin.countdownManager.targetEpochSeconds() ?: 0L)
        addProperty("nightVision", plugin.config.getBoolean("night-vision-toggle", true))
        addProperty("warActive", plugin.warManager.isRunning())
        addProperty("warPhase", plugin.warManager.activeRun()?.phase ?: "")
        addProperty("warRemainingSeconds", plugin.warManager.remainingSeconds())
        addProperty("warNextStartEpochSeconds", plugin.warManager.nextStartEpoch())
    }

    private fun buildCountdown(): JsonObject = JsonObject().apply {
        val countdown = plugin.countdownManager
        val target = countdown.targetEpochSeconds()
        addProperty("active", countdown.isRunning())
        addProperty("remainingSeconds", countdown.remainingSeconds())
        addProperty("targetEpochSeconds", target ?: 0L)
        addProperty("targetFormatted", target?.let { countdown.formatTargetTime(it) } ?: "")
        addProperty("startedBy", countdown.startedBy() ?: "")
        addProperty("startedAtEpochSeconds", countdown.startedAtEpochSeconds())
        addProperty("serverNowEpochSeconds", System.currentTimeMillis() / 1000)
        addProperty("zoneOffsetSeconds", java.time.ZoneId.systemDefault().rules.getOffset(java.time.Instant.now()).totalSeconds)
        addProperty("defaultSeconds", plugin.config.getInt("countdown.default-seconds", 600))
        addProperty("lobbyLocked", plugin.lobbyManager.locked)
        addProperty("manualLocked", plugin.lobbyManager.manualLocked)
        addProperty("lobbyPlayers", plugin.lobbyManager.lobbyPlayerCount())
    }

    private fun buildWar(): JsonObject = JsonObject().apply {
        val war = plugin.warManager
        val run = war.activeRun()
        addProperty("enabled", war.isEnabled())
        addProperty("windowsText", war.windowsDescription())
        addProperty("nextStartEpochSeconds", war.nextStartEpoch())
        addProperty("preparationSeconds", plugin.config.getInt("war.preparation-seconds", 300))
        addProperty("active", run != null)
        addProperty("phase", run?.phase ?: "")
        addProperty("runId", run?.id ?: "")
        addProperty("manual", run?.manual ?: false)
        addProperty("startedBy", run?.startedBy ?: "")
        addProperty("remainingSeconds", war.remainingSeconds())
        addProperty("actualStartEpochSeconds", run?.actualStart ?: 0L)
        addProperty("actualEndEpochSeconds", run?.actualEnd ?: 0L)
        addProperty("backupComplete", run?.backupComplete ?: false)
        addProperty("archiveComplete", run?.archiveComplete ?: false)
        addProperty("restoreComplete", run?.restoreComplete ?: false)
        val teams = JsonArray()
        for (team in Team.entries) {
            val total = plugin.store.playerDiamondStore.getTotalTeamCount(team) +
                plugin.store.vaultDiamondStore.getTeamTotal(team)
            teams.add(JsonObject().apply {
                addProperty("key", team.name)
                addProperty("displayName", team.displayName)
                addProperty("start", run?.startBalance(team.name) ?: 0)
                addProperty("current", total)
                addProperty("deltaCurrent", if (run != null) total - run.startBalance(team.name) else 0)
                addProperty("end", run?.endBalance(team.name) ?: 0)
                addProperty("deltaFinal", if (run != null) run.delta(team.name) else 0)
            })
        }
        add("teams", teams)
        val spot = plugin.config.getConfigurationSection("war.reward-spot")
        addProperty("spotConfigured", spot != null)
        addProperty("spotText", if (spot != null) "${spot.getString("world", "?")} ${spot.getInt("x")} | ${spot.getInt("z")}" else "Lobby-Spawn (Fallback)")
        val archives = JsonArray()
        val last = plugin.store.warStore.latestRun()
        if (last != null) {
            archives.add(JsonObject().apply {
                addProperty("runId", last.id)
                addProperty("phase", last.phase)
                addProperty("winnerTeam", last.winnerTeam ?: "")
                addProperty("rewardAmount", last.rewardAmount)
                addProperty("actualStartEpochSeconds", last.actualStart)
            })
        }
        add("lastRun", last?.let {
            JsonObject().apply {
                addProperty("runId", it.id)
                addProperty("phase", it.phase)
                addProperty("winnerTeam", it.winnerTeam ?: "")
                addProperty("rewardAmount", it.rewardAmount)
                addProperty("actualStartEpochSeconds", it.actualStart)
                addProperty("actualEndEpochSeconds", it.actualEnd)
            }
        } ?: JsonObject())
        val history = JsonArray()
        for (past in plugin.store.warStore.allRuns().take(10)) {
            history.add(JsonObject().apply {
                addProperty("runId", past.id)
                addProperty("phase", past.phase)
                addProperty("winnerTeam", past.winnerTeam ?: "")
                addProperty("rewardAmount", past.rewardAmount)
                addProperty("actualStartEpochSeconds", past.actualStart)
                addProperty("actualEndEpochSeconds", past.actualEnd)
                addProperty("deltaA", past.delta(Team.TEAM_A.name))
                addProperty("deltaB", past.delta(Team.TEAM_B.name))
            })
        }
        add("history", history)
    }

    /**
     * Leaderboard administration data: every period with its deadline, and per
     * category its round status, prizes and current top standings. The admin
     * screen edits prizes and stops/pays rounds through the plain
     * {@code /admin leaderboard ...} commands.
     */
    private fun buildLeaderboard(): JsonObject {
        val manager = plugin.leaderboardManager
        val periods = JsonArray()
        for (period in LeaderboardPeriod.entries) {
            val periodStart = manager.currentPeriodStart(period)
            val categories = JsonArray()
            for (category in LeaderboardCategory.entries) {
                val top = JsonArray()
                manager.standings(period, periodStart, category).take(10).forEach { standing ->
                    top.add(JsonObject().apply {
                        addProperty("rank", standing.place)
                        addProperty("name", manager.playerName(standing.player))
                        addProperty("value", standing.value)
                        addProperty("formatted", manager.formatValue(category, standing.value))
                    })
                }
                categories.add(JsonObject().apply {
                    addProperty("category", category.key)
                    addProperty("label", category.label)
                    addProperty("lessIsBetter", category.lessIsBetter)
                    addProperty("status", manager.periodStatus(period, periodStart, category)?.name ?: "ACTIVE")
                    addProperty("hint", manager.hintText(category))
                    addProperty("minPlaytimeSeconds", manager.deathsMinPlaytimeSeconds(period))
                    add("prizes", JsonArray().apply { manager.prizes(category, period).forEach { add(it) } })
                    add("top", top)
                })
            }
            periods.add(JsonObject().apply {
                addProperty("type", period.key)
                addProperty("label", period.label)
                addProperty("periodStartEpochSeconds", periodStart)
                addProperty("periodLabel", manager.periodLabel(period, periodStart))
                addProperty("deadlineEpochSeconds", manager.deadlineEpochSeconds(period, periodStart))
                addProperty("deadlineLabel", manager.deadlineLabel(period, periodStart))
                add("categories", categories)
            })
        }
        return JsonObject().apply {
            addProperty("serverNowEpochSeconds", System.currentTimeMillis() / 1000)
            addProperty("seasonStartEpochSeconds", plugin.store.leaderboardStore.seasonStartDayStart)
            addProperty("seasonEndEpochSeconds", plugin.store.leaderboardStore.seasonEndDayStart ?: 0L)
            addProperty("monthFinished", manager.monthFinished())
            add("periods", periods)
        }
    }

    private fun buildConfig(): JsonObject {
        val items = com.google.gson.JsonArray()
        plugin.configManager.all().forEach { opt ->
            items.add(com.google.gson.JsonObject().apply {
                addProperty("key", opt.key)
                addProperty("type", opt.type.name)
                addProperty("value", plugin.configManager.displayValue(opt.key))
                addProperty("default", opt.default.toString())
                addProperty("description", opt.description)
            })
        }
        return com.google.gson.JsonObject().apply { add("items", items) }
    }


    private fun buildTeams(): JsonObject {
        val items = com.google.gson.JsonArray()
        Team.entries.forEach { team ->
            val spawn = plugin.teamManager.getSpawnLocation(team)
            val members = com.google.gson.JsonArray()
            plugin.teamManager.getTeamMembers(team).forEach { members.add(it.toString()) }
            items.add(com.google.gson.JsonObject().apply {
                addProperty("key", team.configKey)
                addProperty("displayName", team.displayName)
                addProperty("spawnWorld", spawn?.world?.name)
                addProperty("spawnX", spawn?.x ?: 0.0)
                addProperty("spawnY", spawn?.y ?: 0.0)
                addProperty("spawnZ", spawn?.z ?: 0.0)
                addProperty("spawnYaw", spawn?.yaw ?: 0f)
                addProperty("spawnPitch", spawn?.pitch ?: 0f)
                add("members", members)
            })
        }
        return com.google.gson.JsonObject().apply { add("items", items) }
    }

    private fun buildVaults(): JsonObject {
        val items = com.google.gson.JsonArray()
        plugin.vaultManager.getAllVaults().forEach { v ->
            items.add(com.google.gson.JsonObject().apply {
                addProperty("id", v.id)
                addProperty("displayName", v.displayName)
                addProperty("world", v.world)
                addProperty("team", v.team.configKey)
                addProperty("minX", v.minX); addProperty("minZ", v.minZ)
                addProperty("maxX", v.maxX); addProperty("maxZ", v.maxZ)
            })
        }
        return com.google.gson.JsonObject().apply { add("items", items) }
    }

    private fun buildWhitelist(admin: Player): JsonObject {
        val mods = com.google.gson.JsonArray()
        plugin.modWhitelistManager.getAllowedMods().forEach { m ->
            mods.add(com.google.gson.JsonObject().apply {
                addProperty("check", m.checkId)
                addProperty("display", m.displayName)
            })
        }
        val libs = com.google.gson.JsonArray()
        plugin.modWhitelistManager.getLibraries().forEach { libs.add(it) }
        // The requesting admin's own installation (last client_info), so the
        // GUI can offer every not-yet-whitelisted mod for bulk/per-mod adding
        // with its suggested label.
        val installed = com.google.gson.JsonArray()
        var missingCount = 0
        plugin.modWhitelistManager.getInstalledMods(admin).forEach { m ->
            if (m.status == "missing") missingCount++
            installed.add(com.google.gson.JsonObject().apply {
                addProperty("id", m.checkId)
                addProperty("version", m.version)
                addProperty("name", m.reportedName ?: "")
                addProperty("suggestedDisplay", m.suggestedDisplay)
                addProperty("status", m.status)
            })
        }
        return com.google.gson.JsonObject().apply {
            add("mods", mods)
            add("libraries", libs)
            add("installed", installed)
            addProperty("hasInstalledData", plugin.modWhitelistManager.hasInstalledData(admin))
            addProperty("missingCount", missingCount)
        }
    }

    private fun buildBugs(admin: Player): JsonObject {
        // Same read-mark behavior as /admin bug list: viewed lists stay read.
        plugin.store.bugStore.markRead(admin.uniqueId)
        val items = JsonArray()
        plugin.store.bugStore.getUnresolved().forEach { bug ->
            items.add(JsonObject().apply {
                addProperty("id", bug.id)
                addProperty("reporter", PlayerNameCache.nameOf(bug.reporter))
                addProperty("time", DateTimeParser.parseToString(bug.reportedAt))
                addProperty("text", bug.description)
                addProperty("shot", bug.shot)
            })
        }
        return JsonObject().apply { add("items", items) }
    }

    private fun buildReports(admin: Player): JsonObject {
        // Same read-mark behavior as /admin report list.
        plugin.store.reportStore.markRead(admin.uniqueId)
        val items = JsonArray()
        plugin.store.reportStore.getOpen().forEach { report ->
            items.add(JsonObject().apply {
                addProperty("id", report.id)
                addProperty("reporter", PlayerNameCache.nameOf(report.reporter))
                addProperty("source", report.source.name)
                addProperty("player", report.targetName)
                addProperty("imageOwner", report.targetOwner?.let { PlayerNameCache.nameOf(it) })
                addProperty("image", report.targetFile)
                addProperty("reason", report.reason)
                addProperty("shot", report.shot)
                addProperty("time", DateTimeParser.parseToString(report.reportedAt))
            })
        }
        return JsonObject().apply { add("items", items) }
    }

    private fun buildReport(id: String): JsonObject {
        val report = plugin.store.reportStore.get(id)
            ?: return JsonObject().apply {
                addProperty("error", "Dieser Report existiert nicht!")
            }
        return JsonObject().apply {
            addProperty("id", report.id)
            addProperty("reporter", PlayerNameCache.nameOf(report.reporter))
            addProperty("time", DateTimeParser.parseToString(report.reportedAt))
            addProperty("source", report.source.name)
            addProperty("player", report.targetName)
            addProperty("imageOwner", report.targetOwner?.let { PlayerNameCache.nameOf(it) })
            // Raw owner UUID for the admin mod's image viewer pull.
            addProperty("imageOwnerUuid", report.targetOwner?.toString())
            addProperty("image", report.targetFile)
            addProperty("reason", report.reason)
            addProperty("shot", report.shot)
            addProperty("resolved", report.resolved)
        }
    }

    private fun buildMods(admin: Player): JsonObject {
        // Same read-mark behavior as /admin mods list.
        plugin.store.modRequestStore.markRead(admin.uniqueId)
        val items = JsonArray()
        plugin.store.modRequestStore.getOpen().forEach { request ->
            items.add(JsonObject().apply {
                addProperty("id", request.id)
                addProperty("requester", request.requesterName)
                addProperty("mod", request.displayName)
                addProperty("time", DateTimeParser.parseToString(request.requestedAt))
            })
        }
        return JsonObject().apply { add("items", items) }
    }

    private fun buildEvents(stateFilter: String): JsonObject {
        val filter = stateFilter.lowercase()
        val items = JsonArray()
        if (filter == "past") {
            // Past events: ENDED (plus legacy REJECTED entries), newest first.
            plugin.eventManager.listPastEvents().forEach { event ->
                items.add(JsonObject().apply {
                    addProperty("id", event.id)
                    addProperty("name", event.name)
                    addProperty("creator", PlayerNameCache.nameOf(event.creator))
                    addProperty("start", if (event.startTime > 0) DateTimeParser.parseToString(event.startTime) else "")
                    addProperty("end", if (event.endTime > 0) DateTimeParser.parseToString(event.endTime) else "")
                })
            }
        } else {
            val state = when (filter) {
                "pending" -> EventState.SUBMITTED
                "accepted" -> EventState.ACCEPTED
                else -> EventState.ACTIVE
            }
            plugin.eventManager.listByState(state).forEach { event ->
                items.add(JsonObject().apply {
                    addProperty("id", event.id)
                    addProperty("name", event.name)
                    addProperty("creator", PlayerNameCache.nameOf(event.creator))
                    addProperty("start", if (event.startTime > 0) DateTimeParser.parseToString(event.startTime) else "")
                    addProperty("end", if (event.endTime > 0) DateTimeParser.parseToString(event.endTime) else "")
                })
            }
        }
        return JsonObject().apply {
            addProperty("serverNowEpochSeconds", System.currentTimeMillis() / 1000)
            addProperty("zoneOffsetSeconds", java.time.ZoneId.systemDefault().rules.getOffset(java.time.Instant.now()).totalSeconds)
            add("items", items)
            add("counts", JsonObject().apply {
                addProperty("pending", plugin.eventManager.listByState(EventState.SUBMITTED).size)
                addProperty("accepted", plugin.eventManager.listByState(EventState.ACCEPTED).size)
                addProperty("active", plugin.eventManager.listByState(EventState.ACTIVE).size)
                addProperty("past", plugin.eventManager.listPastEvents().size)
            })
        }
    }

    private fun buildImageOverview(): JsonObject {
        val items = JsonArray()
        // Same filter as /admin image list: players with images, a zero limit
        // or a ban are shown (admins want to see those).
        plugin.imageManager.getAllKnownPlayers()
            .map { uuid -> Triple(uuid, plugin.imageManager.getImageCount(uuid), plugin.store.imageLimitStore.getLimit(uuid)) }
            .filter { (uuid, count, limit) -> count > 0 || limit == 0 || plugin.store.imageBanStore.isBanned(uuid) }
            .sortedBy { (uuid, _, _) -> plugin.server.getOfflinePlayer(uuid).name?.lowercase() ?: uuid.toString() }
            .forEach { (uuid, count, limit) ->
                items.add(JsonObject().apply {
                    addProperty("uuid", uuid.toString())
                    addProperty("name", plugin.server.getOfflinePlayer(uuid).name ?: uuid.toString())
                    addProperty("count", count)
                    addProperty("limit", limit)
                    addProperty("banned", plugin.store.imageBanStore.isBanned(uuid))
                })
            }
        return JsonObject().apply { add("items", items) }
    }

    private fun buildImagesPlayer(uuidFilter: String): JsonObject {
        val uuid = try {
            UUID.fromString(uuidFilter)
        } catch (_: IllegalArgumentException) {
            return JsonObject().apply { addProperty("error", "Unbekannter Spieler!") }
        }
        val offline = plugin.server.getOfflinePlayer(uuid)
        val images = plugin.imageManager.listImages(uuid)
        // Split uploads are shown as one admin row per group (same grouping as
        // the player gallery). The count stays the real file count, so a
        // deleted part does not make the section count look like the row count.
        val order = mutableListOf<Pair<String, Boolean>>()
        val singles = mutableSetOf<String>()
        val byBase = linkedMapOf<String, MutableList<String>>()
        for (file in images) {
            val match = splitPartOf(file)
            if (match == null) {
                if (singles.add(file)) order += file to false
            } else {
                val base = match.groupValues[1]
                val group = byBase.getOrPut(base) { mutableListOf() }
                if (group.isEmpty()) order += base to true
                group += file
            }
        }
        val items = JsonArray()
        for ((label, isGroup) in order) {
            if (!isGroup) {
                items.add(JsonObject().apply {
                    addProperty("file", label)
                    addProperty("label", label)
                    addProperty("group", false)
                    addProperty("count", 1)
                })
                continue
            }
            val files = byBase.getValue(label).sortedBy { file ->
                splitPartOf(file)?.groupValues?.get(2)?.toIntOrNull() ?: Int.MAX_VALUE
            }
            items.add(JsonObject().apply {
                addProperty("label", label)
                addProperty("group", true)
                addProperty("count", files.size)
                val partsArray = JsonArray()
                files.forEach { file ->
                    partsArray.add(JsonObject().apply {
                        addProperty("file", file)
                        splitPartOf(file)?.groupValues?.get(2)?.toIntOrNull()?.let { addProperty("no", it) }
                    })
                }
                add("parts", partsArray)
            })
        }
        return JsonObject().apply {
            addProperty("uuid", uuid.toString())
            addProperty("name", offline.name ?: "?")
            addProperty("limit", plugin.store.imageLimitStore.getLimit(uuid))
            addProperty("banned", plugin.store.imageBanStore.isBanned(uuid))
            addProperty("count", images.size)
            add("items", items)
        }
    }

    private fun buildLog(limitFilter: String): JsonObject {
        val limit = limitFilter.toIntOrNull()?.coerceIn(1, 100) ?: 15
        return JsonObject().apply {
            addProperty("limit", limit)
            val entries = JsonArray()
            plugin.diamondLogManager.getRecentEntries(limit).forEach { entry -> entries.add(entry) }
            add("items", entries)
        }
    }

    private fun buildPlayers(): JsonObject {
        val items = JsonArray()
        plugin.server.onlinePlayers
            .sortedBy { it.name.lowercase() }
            .forEach { player ->
                items.add(JsonObject().apply {
                    addProperty("name", player.name)
                    addProperty("uuid", player.uniqueId.toString())
                })
            }
        return JsonObject().apply { add("items", items) }
    }

    /** Online players with their current PvP state (PvP-Verwaltung list). */
    private fun buildPvp(): JsonObject {
        val items = JsonArray()
        plugin.server.onlinePlayers
            .sortedBy { it.name.lowercase() }
            .forEach { player ->
                items.add(JsonObject().apply {
                    addProperty("name", player.name)
                    addProperty("uuid", player.uniqueId.toString())
                    addProperty("pvp", plugin.store.pvpStatusStore.isPvPEnabled(player.uniqueId))
                })
            }
        return JsonObject().apply { add("items", items) }
    }

    private fun buildEventIds(): JsonObject {
        val items = JsonArray()
        plugin.store.eventStore.getAll()
            .sortedBy { it.id }
            .forEach { event ->
                items.add(JsonObject().apply {
                    addProperty("id", event.id)
                    addProperty("name", event.name)
                    addProperty("state", event.state.name)
                })
            }
        return JsonObject().apply { add("items", items) }
    }

    private fun buildPlaytime(filter: String): JsonObject {
        val parts = filter.split(":", limit = 3)
        return when (parts.getOrNull(0)?.lowercase()) {
            "player" -> buildPlaytimePlayer(parts.getOrNull(1) ?: "")
            "top" -> buildPlaytimeTop(parts.getOrNull(1) ?: "total", parts.getOrNull(2)?.toIntOrNull() ?: 10)
            "server" -> buildPlaytimeServer(parts.getOrNull(1)?.toIntOrNull() ?: 1440)
            else -> buildPlaytimeServer(1440)
        }
    }

    private fun buildPlaytimePlayer(raw: String): JsonObject {
        val target = resolveKnownPlayer(raw)
            ?: return JsonObject().apply { addProperty("error", "Dieser Spieler ist unbekannt!") }
        val name = target.name ?: raw
        val uuid = target.uniqueId
        val stats = plugin.playtimeManager.buildStatsJson(uuid, name)
        stats.addProperty("mode", "player")
        stats.addProperty("uuid", uuid.toString())
        return stats
    }

    private fun buildPlaytimeTop(kind: String, limit: Int): JsonObject {
        val cap = limit.coerceIn(1, 50)
        val entries = when (kind.lowercase()) {
            "longest", "laengste" -> plugin.playtimeManager.topLongestEntries(cap)
            "last", "letzte" -> plugin.playtimeManager.topLastEntries(cap)
            else -> plugin.playtimeManager.topTotalEntries(cap)
        }
        val kindNorm = when (kind.lowercase()) {
            "longest", "laengste" -> "longest"
            "last", "letzte" -> "last"
            else -> "total"
        }
        return JsonObject().apply {
            addProperty("mode", "top")
            addProperty("kind", kindNorm)
            addProperty("limit", cap)
            val items = JsonArray()
            entries.forEach { entry ->
                items.add(JsonObject().apply {
                    addProperty("uuid", entry.player.toString())
                    addProperty("name", plugin.server.getOfflinePlayer(entry.player).name ?: entry.player.toString().substring(0, 8))
                    addProperty("value", entry.value)
                    entry.detail?.let { addProperty("detail", it) }
                })
            }
            add("items", items)
        }
    }

    private fun buildPlaytimeServer(minutes: Int): JsonObject {
        val windowMinutes = minutes.coerceIn(5, 60 * 24 * 45) // 5 min .. 45 days
        val now = System.currentTimeMillis()
        val since = now - windowMinutes * 60_000L
        val samples = plugin.store.playtimeStore.getOnlineSamples(since, 5000)
        val current = plugin.server.onlinePlayers.count { plugin.teamManager.isPlayerInTeam(it.uniqueId) || it.hasPermission("diawars.admin") }
        return JsonObject().apply {
            addProperty("mode", "server")
            addProperty("minutes", windowMinutes)
            addProperty("hours", windowMinutes / 60)
            addProperty("current", current)
            addProperty("samplesCount", samples.size)
            if (samples.isNotEmpty()) {
                addProperty("min", samples.minOf { it.onlineCount })
                addProperty("max", samples.maxOf { it.onlineCount })
                addProperty("avg", samples.map { it.onlineCount }.average())
            }
            val arr = JsonArray()
            samples.forEach { sample ->
                arr.add(JsonObject().apply {
                    addProperty("sampledAt", sample.sampledAt)
                    addProperty("onlineCount", sample.onlineCount)
                })
            }
            add("samples", arr)
            // Trim oldest samples until the section fits the 32767-byte wire
            // cap with headroom (the chart shows the most recent window).
            // (No duplicate "recent" array: it doubled the payload past the
            // cap on any server with ~6h+ of samples.)
            while (arr.size() > 1 && toString().toByteArray(Charsets.UTF_8).size > 30000) {
                val removeCount = (arr.size() / 2).coerceAtLeast(1)
                repeat(removeCount) { arr.remove(0) }
                remove("samplesCount")
                addProperty("samplesCount", arr.size())
            }
        }
    }

    private fun buildRealtime(): JsonObject {
        val now = ServerClock.now()
        return JsonObject().apply {
            addProperty("epochMillis", now.epochMillis)
            addProperty("epochSeconds", now.epochSeconds)
            addProperty("dateTime", now.dateTime)
            addProperty("dateTimeShort", now.dateTimeShort)
            addProperty("date", now.date)
            addProperty("time", now.time)
            addProperty("weekday", now.weekday)
            addProperty("zoneId", now.zoneId)
        }
    }

    private fun resolveKnownPlayer(name: String): org.bukkit.OfflinePlayer? {
        if (name.isBlank()) return null
        plugin.server.getPlayerExact(name)?.let { return it }
        val cached = plugin.server.getOfflinePlayerIfCached(name) ?: return null
        if (!cached.hasPlayedBefore() && !cached.isOnline) return null
        return cached
    }
}
