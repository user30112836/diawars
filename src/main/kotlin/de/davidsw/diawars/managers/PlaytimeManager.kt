package de.davidsw.diawars.managers

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import de.davidsw.diawars.Diawars
import de.davidsw.diawars.listeners.ImageListener
import de.davidsw.diawars.stores.PlaytimeCategory
import de.davidsw.diawars.stores.PlaytimeLogin
import de.davidsw.diawars.stores.PlaytimeMode
import de.davidsw.diawars.stores.PlaytimeOnlineSample
import de.davidsw.diawars.stores.PlaytimeTopEntry
import de.davidsw.diawars.util.MiniMessageHelper.escape
import de.davidsw.diawars.util.MiniMessageHelper.mm
import org.bukkit.entity.Player
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class PlaytimeManager(private val plugin: Diawars) {
    companion object {
        /** Server -> client signal asking the client mod to open the playtime stats screen. */
        const val DIALOG_CHANNEL = "diawars:playtime_dialog"
        /** Client -> server request to refresh the playtime stats screen. */
        const val REQUEST_CHANNEL = "diawars:playtime_request"
    }

    private data class ActiveSession(
        val loginAt: Long,
        var segmentCategory: PlaytimeCategory,
        var segmentMode: PlaytimeMode,
        var segmentWorld: String,
        var segmentStartedAt: Long,
        var lastAccumulatedAt: Long,
    )

    private val active = ConcurrentHashMap<UUID, ActiveSession>()

    /** Recently built stats dialogs (the store reads take the global DB lock). */
    private val statsCache = ConcurrentHashMap<UUID, Pair<Long, JsonObject>>()
    private val statsCacheTtlMillis = 10_000L
    private var sampleTaskId: Int = -1

    private val store get() = plugin.store.playtimeStore

    private val dateFormatter: DateTimeFormatter =
        DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm").withZone(ZoneId.systemDefault())

    fun start() {
        stop()
        val now = System.currentTimeMillis()
        for (player in plugin.server.onlinePlayers) {
            startTracking(player, now)
        }
        sampleTaskId = plugin.server.scheduler.runTaskTimer(plugin, Runnable {
            tick()
        }, 20L * 60L, 20L * 60L).taskId
    }

    fun stop() {
        if (sampleTaskId != -1) {
            plugin.server.scheduler.cancelTask(sampleTaskId)
            sampleTaskId = -1
        }
    }

    /** Periodic sample: accumulates active time and records online-player count. */
    private fun tick() {
        val now = System.currentTimeMillis()
        for (uuid in active.keys.toList()) {
            val session = active[uuid] ?: continue
            accumulate(uuid, now, session)
            val player = plugin.server.getPlayer(uuid)
            if (player != null) {
                val newCategory = categoryFor(player.world.name)
                val newMode = modeFor(player.world.name)
                val newWorld = player.world.name
                if (newCategory != session.segmentCategory || newMode != session.segmentMode || newWorld != session.segmentWorld) {
                    queueSegment(uuid, session, now)
                    session.segmentCategory = newCategory
                    session.segmentMode = newMode
                    session.segmentWorld = newWorld
                    session.segmentStartedAt = now
                    // lastAccumulatedAt already set by accumulate()
                }
            }
        }
        store.queueSample(now, plugin.server.onlinePlayers.count { plugin.teamManager.isPlayerInTeam(it.uniqueId) || it.hasPermission("diawars.admin") })
    }

    fun handleJoin(player: Player) {
        startTracking(player, System.currentTimeMillis())
    }

    fun handleQuit(player: Player) {
        endTracking(player.uniqueId, System.currentTimeMillis())
    }

    fun handleWorldChange(player: Player) {
        val session = active[player.uniqueId] ?: return
        val now = System.currentTimeMillis()
        val newCategory = categoryFor(player.world.name)
        val newMode = modeFor(player.world.name)
        val newWorld = player.world.name
        if (newCategory == session.segmentCategory && newMode == session.segmentMode && newWorld == session.segmentWorld) return
        rolloverSegment(player.uniqueId, session, now, newCategory, newMode, newWorld)
    }

    private fun rolloverSegment(
        playerId: UUID,
        session: ActiveSession,
        now: Long,
        newCategory: PlaytimeCategory,
        newMode: PlaytimeMode,
        newWorld: String,
    ) {
        accumulate(playerId, now, session)
        queueSegment(playerId, session, now)
        session.segmentCategory = newCategory
        session.segmentMode = newMode
        session.segmentWorld = newWorld
        session.segmentStartedAt = now
        session.lastAccumulatedAt = now
    }

    fun flushActive() {
        val now = System.currentTimeMillis()
        for (uuid in active.keys.toList()) {
            accumulate(uuid, now)
        }
    }

    fun saveActiveOnShutdown() {
        val now = System.currentTimeMillis()
        for (uuid in active.keys.toList()) {
            endTracking(uuid, now)
        }
    }

    private fun startTracking(player: Player, now: Long) {
        if (active.containsKey(player.uniqueId)) return
        active[player.uniqueId] = ActiveSession(
            loginAt = now,
            segmentCategory = categoryFor(player.world.name),
            segmentMode = modeFor(player.world.name),
            segmentWorld = player.world.name,
            segmentStartedAt = now,
            lastAccumulatedAt = now,
        )
    }

    private fun endTracking(playerId: UUID, now: Long) {
        val session = active.remove(playerId) ?: return
        accumulate(playerId, now, session)
        queueSegment(playerId, session, now)
        val loginDuration = (now - session.loginAt).coerceAtLeast(0L)
        store.queueLogin(playerId, session.loginAt, now, loginDuration)
    }

    private fun accumulate(playerId: UUID, now: Long) {
        val session = active[playerId] ?: return
        accumulate(playerId, now, session)
    }

    private fun accumulate(playerId: UUID, now: Long, session: ActiveSession) {
        val delta = (now - session.lastAccumulatedAt).coerceAtLeast(0L)
        if (delta <= 0L) return
        store.addDuration(playerId, session.segmentCategory, session.segmentMode, delta)
        session.lastAccumulatedAt = now
    }

    private fun queueSegment(playerId: UUID, session: ActiveSession, endedAt: Long) {
        val duration = (endedAt - session.segmentStartedAt).coerceAtLeast(0L)
        if (duration <= 0L) return
        store.queueSegment(
            playerId,
            session.loginAt,
            session.segmentCategory,
            session.segmentMode,
            session.segmentWorld,
            session.segmentStartedAt,
            endedAt,
            duration,
        )
    }

    fun categoryFor(worldName: String): PlaytimeCategory = when {
        plugin.lobbyManager.isLobbyWorld(worldName) -> PlaytimeCategory.LOBBY
        plugin.eventManager.isEventWorld(worldName) -> PlaytimeCategory.EVENT
        else -> PlaytimeCategory.MAIN
    }

    fun modeFor(worldName: String): PlaytimeMode {
        if (plugin.lobbyManager.isLobbyWorld(worldName)) return PlaytimeMode.PLAYING
        val event = plugin.store.eventStore.getByWorld(worldName) ?: return PlaytimeMode.PLAYING
        return when (event.state) {
            de.davidsw.diawars.stores.EventState.BUILDING,
            de.davidsw.diawars.stores.EventState.SUBMITTED,
            de.davidsw.diawars.stores.EventState.REJECTED -> PlaytimeMode.BUILDING
            else -> PlaytimeMode.PLAYING
        }
    }

    fun getCurrentLoginDuration(playerId: UUID, now: Long = System.currentTimeMillis()): Long? {
        val session = active[playerId] ?: return null
        return (now - session.loginAt).coerceAtLeast(0L)
    }

    fun getActiveWorld(playerId: UUID): String? = active[playerId]?.segmentWorld

    fun getActiveCategory(playerId: UUID): PlaytimeCategory? = active[playerId]?.segmentCategory

    fun getActiveMode(playerId: UUID): PlaytimeMode? = active[playerId]?.segmentMode

    fun getLiveTotalMs(playerId: UUID, now: Long = System.currentTimeMillis()): Long {
        val base = store.getTotalMs(playerId)
        val session = active[playerId] ?: return base
        return base + (now - session.lastAccumulatedAt).coerceAtLeast(0L)
    }

    fun getLiveTotalMs(playerId: UUID, category: PlaytimeCategory, now: Long = System.currentTimeMillis()): Long {
        val base = store.getTotalMs(playerId, category)
        val session = active[playerId] ?: return base
        if (session.segmentCategory != category) return base
        return base + (now - session.lastAccumulatedAt).coerceAtLeast(0L)
    }

    fun getLiveTotalMs(playerId: UUID, category: PlaytimeCategory, mode: PlaytimeMode, now: Long = System.currentTimeMillis()): Long {
        val base = store.getTotalMs(playerId, category, mode)
        val session = active[playerId] ?: return base
        if (session.segmentCategory != category || session.segmentMode != mode) return base
        return base + (now - session.lastAccumulatedAt).coerceAtLeast(0L)
    }

    fun getLiveTotalMs(playerId: UUID, mode: PlaytimeMode, now: Long = System.currentTimeMillis()): Long {
        val base = store.getTotalMs(playerId, mode)
        val session = active[playerId] ?: return base
        if (session.segmentMode != mode) return base
        return base + (now - session.lastAccumulatedAt).coerceAtLeast(0L)
    }

    fun getLiveTotals(playerId: UUID, now: Long = System.currentTimeMillis()): Map<PlaytimeCategory, Long> =
        PlaytimeCategory.entries.associateWith { getLiveTotalMs(playerId, it, now) }

    fun getLiveTotalsByMode(playerId: UUID, now: Long = System.currentTimeMillis()): Map<PlaytimeMode, Long> =
        PlaytimeMode.entries.associateWith { getLiveTotalMs(playerId, it, now) }

    fun getLiveWorldTotals(playerId: UUID, now: Long = System.currentTimeMillis()): List<de.davidsw.diawars.stores.PlaytimeWorldTotal> {
        val base = store.getWorldTotals(playerId).toMutableList()
        val session = active[playerId] ?: return base
        val currentDuration = (now - session.segmentStartedAt).coerceAtLeast(0L)
        if (currentDuration <= 0L) return base
        val idx = base.indexOfFirst { it.world == session.segmentWorld && it.category == session.segmentCategory && it.mode == session.segmentMode }
        if (idx >= 0) {
            val existing = base[idx]
            base[idx] = de.davidsw.diawars.stores.PlaytimeWorldTotal(existing.world, existing.category, existing.mode, existing.totalMs + currentDuration)
        } else {
            base += de.davidsw.diawars.stores.PlaytimeWorldTotal(session.segmentWorld, session.segmentCategory, session.segmentMode, currentDuration)
        }
        return base.sortedByDescending { it.totalMs }
    }

    fun formatDuration(millis: Long): String {
        var remaining = millis.coerceAtLeast(0L) / 1000L
        val days = remaining / 86_400
        remaining %= 86_400
        val hours = remaining / 3_600
        remaining %= 3_600
        val minutes = remaining / 60
        val seconds = remaining % 60
        return buildString {
            if (days > 0) append("${days}d ")
            if (hours > 0 || days > 0) append("${hours}h ")
            if (minutes > 0 || hours > 0 || days > 0) append("${minutes}m ")
            append("${seconds}s")
        }.trim()
    }

    fun formatTimestamp(epochMs: Long): String = dateFormatter.format(Instant.ofEpochMilli(epochMs))

    fun formatPlayerStats(playerId: UUID, name: String): List<String> {
        val now = System.currentTimeMillis()
        val totals = getLiveTotals(playerId, now)
        val modes = getLiveTotalsByMode(playerId, now)
        val total = totals.values.sum()
        val current = getCurrentLoginDuration(playerId, now)
        val last = store.getLastLogin(playerId)
        val longest = store.getLongestLogin(playerId)

        val liveLongest = maxOf(longest?.durationMs ?: 0L, current ?: 0L)
        val liveLastDuration = current ?: last?.durationMs ?: 0L
        val liveLastStart = active[playerId]?.loginAt ?: last?.startedAt

        val lines = mutableListOf(
            "<gold>=== Spielzeit: ${escape(name)} ===</gold>",
            "<gray>Gesamt: </gray><white>${formatDuration(total)}</white>",
            "<gray>  Spielen: </gray><white>${formatDuration(modes[PlaytimeMode.PLAYING] ?: 0L)}</white>",
            "<gray>  Bauen: </gray><white>${formatDuration(modes[PlaytimeMode.BUILDING] ?: 0L)}</white>",
        )
        for (category in PlaytimeCategory.entries) {
            lines += "<gray>  ${category.label}: </gray><white>${formatDuration(totals[category] ?: 0L)}</white>"
        }
        lines += "<gray>Aktuelle Sitzung: </gray><white>${current?.let { formatDuration(it) } ?: "offline"}</white>"
        lines += "<gray>Letzte Sitzung: </gray><white>${if (liveLastDuration > 0L) formatDuration(liveLastDuration) else "keine"}</white>" +
            if (liveLastStart != null) " <dark_gray>(${formatTimestamp(liveLastStart)})</dark_gray>" else ""
        lines += "<gray>Längste Sitzung: </gray><white>${if (liveLongest > 0L) formatDuration(liveLongest) else "keine"}</white>"
        if (current != null) {
            val worldName = getActiveWorld(playerId)
            val category = getActiveCategory(playerId)
            val mode = getActiveMode(playerId)
            if (worldName != null && category != null) {
                val modeLabel = if (mode != null) ", ${mode.label}" else ""
                lines += "<gray>Aktuelle Welt: </gray><white>${escape(worldName)}</white> <dark_gray>(${category.label}$modeLabel)</dark_gray>"
            }
        }
        return lines
    }

    /**
     * Opens the playtime stats in the client mod when available, otherwise
     * falls back to chat (outdated mod, mod-less admins).
     */
    fun openStats(player: Player) {
        if (DIALOG_CHANNEL !in player.listeningPluginChannels) {
            formatPlayerStats(player.uniqueId, player.name).forEach { player.sendMessage(mm(it)) }
            return
        }
        try {
            val json = buildStatsJson(player.uniqueId, player.name)
            player.sendPluginMessage(plugin, DIALOG_CHANNEL, ImageListener.writeVarIntPrefixedUtf8(json.toString()))
        } catch (e: Exception) {
            plugin.logger.warning("Could not open playtime dialog for ${player.name}: ${e.message}")
            formatPlayerStats(player.uniqueId, player.name).forEach { player.sendMessage(mm(it)) }
        }
    }

    fun buildStatsJson(playerId: UUID, name: String): JsonObject {
        val cached = statsCache[playerId]
        if (cached != null && System.currentTimeMillis() - cached.first < statsCacheTtlMillis) {
            // Deep copy: callers embed the object into their own JSON tree.
            return com.google.gson.JsonParser.parseString(cached.second.toString()).asJsonObject
        }
        val built = buildStatsJsonUncached(playerId, name)
        statsCache[playerId] = System.currentTimeMillis() to built
        return com.google.gson.JsonParser.parseString(built.toString()).asJsonObject
    }

    private fun buildStatsJsonUncached(playerId: UUID, name: String): JsonObject {
        val now = System.currentTimeMillis()
        val totals = getLiveTotals(playerId, now)
        val modes = getLiveTotalsByMode(playerId, now)
        val total = totals.values.sum()
        val current = getCurrentLoginDuration(playerId, now)
        val last = store.getLastLogin(playerId)
        val longest = store.getLongestLogin(playerId)
        val liveLongest = maxOf(longest?.durationMs ?: 0L, current ?: 0L)

        return JsonObject().apply {
            addProperty("name", name)
            addProperty("totalMs", total)
            add("categories", JsonObject().apply {
                for (category in PlaytimeCategory.entries) {
                    addProperty(category.name, totals[category] ?: 0L)
                }
            })
            add("modes", JsonObject().apply {
                for (mode in PlaytimeMode.entries) {
                    addProperty(mode.name, modes[mode] ?: 0L)
                }
            })
            add("categoryModes", JsonObject().apply {
                for (category in PlaytimeCategory.entries) {
                    add(category.name, JsonObject().apply {
                        for (mode in PlaytimeMode.entries) {
                            addProperty(mode.name, getLiveTotalMs(playerId, category, mode, now))
                        }
                    })
                }
            })
            val worlds = JsonArray()
            for (wt in getLiveWorldTotals(playerId, now)) {
                worlds.add(JsonObject().apply {
                    addProperty("world", wt.world)
                    addProperty("category", wt.category.name)
                    addProperty("mode", wt.mode.name)
                    addProperty("totalMs", wt.totalMs)
                })
            }
            add("worlds", worlds)

            if (current != null) addProperty("currentMs", current) else add("currentMs", null)
            addProperty("longestMs", liveLongest)
            val world = getActiveWorld(playerId)
            val category = getActiveCategory(playerId)
            val mode = getActiveMode(playerId)
            if (world != null) addProperty("currentWorld", world)
            if (category != null) addProperty("currentCategory", category.name)
            if (mode != null) addProperty("currentMode", mode.name)
            if (last != null) {
                add("last", JsonObject().apply {
                    addProperty("startedAt", last.startedAt)
                    addProperty("durationMs", last.durationMs)
                })
            }

            val sessions = JsonArray()
            val activeSession = active[playerId]
            if (activeSession != null) {
                sessions.add(buildSessionJson(playerId, activeSession.loginAt, now, activeSession))
            }
            val recentLogins = store.getRecentLogins(playerId, 10)
            for (login in recentLogins) {
                if (activeSession != null && login.startedAt == activeSession.loginAt) continue
                sessions.add(buildSessionJson(playerId, login.startedAt, login.endedAt, null, login.durationMs))
            }
            add("sessions", sessions)
            // Keep "recent" for older clients/mods that only read it (same
            // query result as above, no second DB round-trip).
            val recent = JsonArray()
            for (login in recentLogins.take(5)) {
                recent.add(JsonObject().apply {
                    addProperty("startedAt", login.startedAt)
                    addProperty("durationMs", login.durationMs)
                })
            }
            add("recent", recent)
        }
    }

    private fun buildSessionJson(
        playerId: UUID,
        loginAt: Long,
        endedAt: Long,
        live: ActiveSession?,
        knownDuration: Long? = null,
    ): JsonObject {
        val now = System.currentTimeMillis()
        val duration = knownDuration ?: ((endedAt - loginAt).coerceAtLeast(0L))
        val segments = JsonArray()
        for (seg in store.getSegmentsForLogin(playerId, loginAt)) {
            segments.add(JsonObject().apply {
                addProperty("world", seg.world)
                addProperty("category", seg.category.name)
                addProperty("mode", seg.mode.name)
                addProperty("startedAt", seg.startedAt)
                addProperty("endedAt", seg.endedAt)
                addProperty("durationMs", seg.durationMs)
            })
        }
        if (live != null && live.loginAt == loginAt) {
            val liveDuration = (now - live.segmentStartedAt).coerceAtLeast(0L)
            if (liveDuration > 0L) {
                segments.add(JsonObject().apply {
                    addProperty("world", live.segmentWorld)
                    addProperty("category", live.segmentCategory.name)
                    addProperty("mode", live.segmentMode.name)
                    addProperty("startedAt", live.segmentStartedAt)
                    addProperty("endedAt", now)
                    addProperty("durationMs", liveDuration)
                })
            }
        }
        return JsonObject().apply {
            addProperty("startedAt", loginAt)
            addProperty("endedAt", if (live != null && live.loginAt == loginAt) now else endedAt)
            addProperty("durationMs", if (live != null && live.loginAt == loginAt) (now - loginAt).coerceAtLeast(0L) else duration)
            addProperty("active", live != null && live.loginAt == loginAt)
            add("segments", segments)
        }
    }

    fun topTotalEntries(limit: Int = 10): List<PlaytimeTopEntry> = mergeTopWithActive(
        dbEntries = store.getTopByTotal(limit),
        activeValue = { uuid, _ -> getLiveTotalMs(uuid) },
    ).take(limit.coerceIn(1, 100))

    fun topLongestEntries(limit: Int = 10): List<PlaytimeTopEntry> = mergeTopWithActive(
        dbEntries = store.getTopByLongestSession(limit),
        activeValue = { uuid, now -> maxOf(store.getLongestLogin(uuid)?.durationMs ?: 0L, getCurrentLoginDuration(uuid, now) ?: 0L) },
    ).take(limit.coerceIn(1, 100))

    fun topLastEntries(limit: Int = 10): List<PlaytimeTopEntry> {
        val cap = limit.coerceIn(1, 100)
        val now = System.currentTimeMillis()
        val byPlayer = linkedMapOf<UUID, PlaytimeTopEntry>()
        for (entry in store.getTopByLastSession(cap)) byPlayer[entry.player] = entry
        for ((uuid, session) in active) {
            val current = (now - session.loginAt).coerceAtLeast(0L)
            val existingStart = byPlayer[uuid]?.detail?.toLongOrNull() ?: Long.MIN_VALUE
            if (session.loginAt >= existingStart) {
                byPlayer[uuid] = PlaytimeTopEntry(uuid, current, session.loginAt.toString())
            }
        }
        return byPlayer.values.sortedByDescending { it.detail?.toLongOrNull() ?: Long.MIN_VALUE }.take(cap)
    }

    fun formatTopOverall(limit: Int = 10): List<String> =
        formatTopList("Gesamtspielzeit", topTotalEntries(limit)) { formatDuration(it.value) }

    fun formatTopLongestSession(limit: Int = 10): List<String> =
        formatTopList("Längste Sitzung", topLongestEntries(limit)) { formatDuration(it.value) }

    fun formatTopLastSession(limit: Int = 10): List<String> =
        formatTopList("Letzte Sitzung", topLastEntries(limit)) { entry ->
            val start = entry.detail?.toLongOrNull()
            formatDuration(entry.value) + if (start != null) " (${formatTimestamp(start)})" else ""
        }

    private fun mergeTopWithActive(
        dbEntries: List<PlaytimeTopEntry>,
        activeValue: (UUID, Long) -> Long,
    ): List<PlaytimeTopEntry> {
        val now = System.currentTimeMillis()
        val byPlayer = linkedMapOf<UUID, PlaytimeTopEntry>()
        for (entry in dbEntries) byPlayer[entry.player] = entry
        for (uuid in active.keys) {
            val live = activeValue(uuid, now)
            val existing = byPlayer[uuid]
            if (existing == null || live > existing.value) {
                byPlayer[uuid] = PlaytimeTopEntry(uuid, live, existing?.detail)
            }
        }
        // Include players that have totals in memory but maybe not in DB top query result
        for ((uuid, _) in storeSnapshotTotals()) {
            if (byPlayer.containsKey(uuid)) continue
            val live = activeValue(uuid, now)
            if (live > 0L) byPlayer[uuid] = PlaytimeTopEntry(uuid, live)
        }
        return byPlayer.values.sortedByDescending { it.value }
    }

    private fun storeSnapshotTotals(): Map<UUID, Long> {
        // Access totals through public API by checking online/known players is expensive;
        // we just rely on DB top query + active overlay for normal cases.
        return emptyMap()
    }

    private fun formatTopList(title: String, entries: List<PlaytimeTopEntry>, value: (PlaytimeTopEntry) -> String): List<String> {
        if (entries.isEmpty()) return listOf("<gold>=== $title ===</gold>", "<gray>Keine Daten vorhanden.</gray>")
        val lines = mutableListOf("<gold>=== $title ===</gold>")
        entries.forEachIndexed { index, entry ->
            val name = plugin.server.getOfflinePlayer(entry.player).name ?: entry.player.toString().substring(0, 8)
            lines += "<gray>#${index + 1}</gray> <white>${escape(name)}</white><gray>: </gray><yellow>${value(entry)}</yellow>"
        }
        return lines
    }

    fun formatOnlineOverview(hours: Int = 24): List<String> {
        val windowHours = hours.coerceIn(1, 24 * 14)
        val now = System.currentTimeMillis()
        val since = now - windowHours * 3_600_000L
        val samples = store.getOnlineSamples(since)
        if (samples.isEmpty()) {
            return listOf(
                "<gold>=== Spieler online (letzte ${windowHours}h) ===</gold>",
                "<gray>Noch keine Samples vorhanden.</gray>",
            )
        }
        val current = plugin.server.onlinePlayers.count { plugin.teamManager.isPlayerInTeam(it.uniqueId) || it.hasPermission("diawars.admin") }
        val min = samples.minOf { it.onlineCount }
        val max = samples.maxOf { it.onlineCount }
        val avg = samples.map { it.onlineCount }.average()
        val lines = mutableListOf(
            "<gold>=== Spieler online (letzte ${windowHours}h) ===</gold>",
            "<gray>Aktuell: </gray><white>$current</white>",
            "<gray>Minimum: </gray><white>$min</white>",
            "<gray>Maximum: </gray><white>$max</white>",
            "<gray>Durchschnitt: </gray><white>${"%.1f".format(avg)}</white>",
            "<gray>Samples: </gray><white>${samples.size}</white>",
        )
        val recent = samples.takeLast(12)
        if (recent.isNotEmpty()) {
            lines += "<gray>Letzte Werte:</gray>"
            for (sample in recent) {
                lines += "<dark_gray>  ${formatTimestamp(sample.sampledAt)}</dark_gray> <white>${sample.onlineCount}</white>"
            }
        }
        return lines
    }
}
