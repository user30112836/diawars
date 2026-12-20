package de.davidsw.diawars.managers

import com.google.gson.JsonObject
import de.davidsw.diawars.Diawars
import de.davidsw.diawars.listeners.ImageListener
import de.davidsw.diawars.stores.BugReport
import de.davidsw.diawars.util.ImageDimensions
import de.davidsw.diawars.util.InventorySpace
import de.davidsw.diawars.util.MiniMessageHelper.escape
import de.davidsw.diawars.util.MiniMessageHelper.mm
import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.meta.MapMeta
import java.io.ByteArrayInputStream
import java.io.File
import java.util.Base64
import java.util.UUID
import javax.imageio.ImageIO

/**
 * Bug reports with an optional screenshot attachment (mirrors the player
 * report flow in [ReportManager]).
 *
 * <p>Two submission paths:</p>
 * <ul>
 *   <li><b>Menu + client mod</b>: the "Bug melden" main-menu buttons ask the
 *   mod to open the bug dialog ([DIALOG_CHANNEL], JSON: description cap). The
 *   dialog collects the description plus a screenshot checkbox (pre-checked).
 *   On submit the dialog sends everything to [SUBMIT_CHANNEL]; the server
 *   creates the bug and requests the screenshot immediately when chosen.</li>
 *   <li><b>Command line</b> ({@code /bug report <beschreibung>}, also the
 *   fallback for Bedrock/outdated mods via [TextInputManager]): the
 *   screenshot is always taken when the mod can do it.</li>
 * </ul>
 *
 * <p>Screenshot upload reuses the regular chunked image pipeline tagged with
 * the {@code bug} field (see [ImageListener]); the attachment is stored as a
 * PNG BLOB in {@code bug_shots} instead of the gallery. Admins review with
 * {@code /admin bug list|shot|resolve}; the screenshot is handed out as a map
 * rendered by [ReportShotRenderer].</p>
 */
class BugManager(private val plugin: Diawars) {
    companion object {
        /** Server -> client signal asking the mod to capture a screenshot (shared with player reports). */
        const val SHOT_CHANNEL = "diawars:screenshot"

        /** Server -> client signal to open the bug dialog in the mod. */
        const val DIALOG_CHANNEL = "diawars:bug_dialog"

        /** Client -> server submit of a completed bug dialog. */
        const val SUBMIT_CHANNEL = "diawars:bug_submit"

        /** Upload-JSON field marking offer/chunks as a bug screenshot. */
        const val BUG_FIELD = "bug"

        /** Upper bound for the bug description (dialog field + dialog submit). */
        const val MAX_DESCRIPTION_LENGTH = 240

        /** Upload session timeout in millis (mirrors ReportManager). */
        private const val SESSION_TIMEOUT_MILLIS = 120_000L
    }

    private val store get() = plugin.store.bugStore

    private val shotStore get() = plugin.store.bugShotStore

    sealed class Result {
        data class Success(val message: String): Result()
        data class Error(val message: String): Result()
    }

    private class ShotSession(
        val bugId: String,
        val file: String,
        val total: Int,
        /** Announced byte count. */
        val bytesExpected: Long,
        /** Announced SHA-256 hex. */
        val hashExpected: String?,
    ) {
        val received = mutableSetOf<Int>()
        var lastUpdate = System.currentTimeMillis()
    }

    private val sessions = mutableMapOf<UUID, ShotSession>()
    private val sessionLock = Any()

    init {
        // Orphaned part files from a crash never belong to a session again.
        try {
            tmpRoot().deleteRecursively()
        } catch (_: Exception) {
        }
    }

    // ------------------------------------------------------------------
    // files
    // ------------------------------------------------------------------

    private fun tmpRoot(): File = File(File(plugin.dataFolder, "bugs"), ".tmp")

    /**
     * Staging directory for one upload. The file name comes from the client,
     * so the resolved path is containment-checked against the player's own
     * staging folder — a crafted name must never escape it (deleting session
     * files would otherwise delete whatever the name points at).
     */
    private fun tmpDir(playerId: UUID, file: String): File {
        val base = File(tmpRoot(), playerId.toString()).canonicalFile
        val dir = File(base, file).canonicalFile
        require(dir.path == base.path || dir.path.startsWith(base.path + File.separator)) {
            "screenshot staging path escapes its directory"
        }
        return dir
    }

    /** The only staging name a shot for [bugId] may use (ids are numeric). */
    private fun expectedShotFile(bugId: String): String =
        if (bugId.isNotEmpty() && bugId.all { it.isDigit() }) "bug-$bugId" else ""

    private fun deleteSessionFiles(playerId: UUID, session: ShotSession) {
        try {
            tmpDir(playerId, session.file).deleteRecursively()
        } catch (_: Exception) {
        }
    }

    /**
     * Raw screenshot PNG for the admin mod viewer (see ImageManager
     * requestAdminBugShot). Ids come from the admin channel, so they are
     * strictly validated: bug-id charset only and no path tricks.
     */
    fun shotBytes(id: String): ByteArray? = shotStore.load(id)

    /** Decoded 128x128 preview of the attached screenshot for map rendering. */
    fun loadShotImage(id: String): java.awt.image.BufferedImage? {
        val bytes = shotStore.load(id) ?: return null
        val decoded = try {
            ByteArrayInputStream(bytes).use { ImageIO.read(it) }
        } catch (_: Exception) {
            null
        } ?: return null
        return plugin.imageManager.ensure128(decoded)
    }

    // ------------------------------------------------------------------
    // opening the dialog (main-menu buttons)
    // ------------------------------------------------------------------

    /**
     * Opens the client-mod bug dialog. Players without the dialog channel
     * (outdated mod, mod-less admins) keep the text-input prompt.
     */
    fun openDialog(player: Player) {
        if (DIALOG_CHANNEL !in player.listeningPluginChannels) {
            plugin.textInputManager.openPrompt(player, TextInputManager.Prompt.BUG_REPORT)
            return
        }
        val doc = JsonObject().apply {
            addProperty("descriptionMax", MAX_DESCRIPTION_LENGTH)
        }
        try {
            player.sendPluginMessage(plugin, DIALOG_CHANNEL, ImageListener.writeVarIntPrefixedUtf8(doc.toString()))
        } catch (e: Exception) {
            plugin.logger.warning("Could not open bug dialog for ${player.name}: ${e.message}")
            plugin.textInputManager.openPrompt(player, TextInputManager.Prompt.BUG_REPORT)
            return
        }
        // The dialog must show world + chat, not the menu inventory.
        player.closeInventory()
    }

    // ------------------------------------------------------------------
    // submit paths
    // ------------------------------------------------------------------

    /**
     * Completes a bug submitted through the client-mod dialog. The screenshot
     * is requested immediately when chosen.
     */
    fun handleSubmit(player: Player, description: String?, shotRequested: Boolean): Result {
        val body = description?.trim()?.take(MAX_DESCRIPTION_LENGTH)?.takeIf { it.isNotEmpty() }
            ?: return Result.Error("<red>Bitte gib eine Beschreibung des Fehlers an!</red>")
        return createBug(player, body, shotRequested)
    }

    /**
     * Completes a bug typed as a command ({@code /bug report <text>}). The
     * screenshot is always taken when the mod can do it (mirrors the player
     * report command path).
     */
    fun reportBug(player: Player, description: String): Result {
        if (description.isBlank()) {
            return Result.Error("<red>Bitte gib eine Beschreibung des Fehlers an!</red>")
        }
        return createBug(player, description, shotRequested = true)
    }

    private fun createBug(player: Player, description: String, shotRequested: Boolean): Result {
        val bug = store.addBug(player.uniqueId, description)
        val withShot = requestShot(player, bug.id, shotRequested)
        notifyAdmins(bug, player.name, withShot)
        var message = "<green>✓ Danke! Dein Bug wurde gemeldet (ID: <gold>${bug.id}</gold>).</green>"
        if (withShot) {
            message += " <gray>(Screenshot wird angehängt)</gray>"
        } else if (shotRequested && SHOT_CHANNEL in player.listeningPluginChannels) {
            message += " <red>(Screenshot konnte nicht angefragt werden — Upload läuft bereits.)</red>"
        }
        return Result.Success(message)
    }

    private fun notifyAdmins(bug: BugReport, reporterName: String, withShot: Boolean) {
        val shotMark = if (withShot) " <dark_aqua>+ Screenshot</dark_aqua>" else ""
        plugin.server.onlinePlayers
            .filter { it.hasPermission("diawars.admin") }
            .forEach {
                it.sendMessage(mm("<yellow>⚠ <gold>${escape(reporterName)}</gold> hat einen neuen Bug gemeldet (ID: <white>${bug.id}</white>)${shotMark}. Nutze <white>/admin bug list</white> für Details.</yellow>"))
            }
    }

    /**
     * Sends the screenshot capture request; returns whether one started
     * (needs the mod channel and no upload running).
     */
    private fun requestShot(player: Player, bugId: String, shotRequested: Boolean): Boolean {
        if (!shotRequested || SHOT_CHANNEL !in player.listeningPluginChannels) {
            return false
        }
        if (hasActiveSession(player.uniqueId)) {
            return false
        }
        val doc = JsonObject().apply {
            addProperty("bug", bugId)
            addProperty("file", "bug-$bugId")
        }
        try {
            player.sendPluginMessage(plugin, SHOT_CHANNEL, ImageListener.writeVarIntPrefixedUtf8(doc.toString()))
        } catch (e: Exception) {
            plugin.logger.warning("Could not request screenshot for bug $bugId: ${e.message}")
            return false
        }
        return true
    }

    private fun hasActiveSession(playerId: UUID): Boolean =
        synchronized(sessionLock) {
            purgeExpiredLocked()
            sessions[playerId] != null
        }

    /** Drops any shot session (player quit / cleanup). */
    fun clearPlayer(playerId: UUID) {
        synchronized(sessionLock) {
            sessions.remove(playerId)?.let { deleteSessionFiles(playerId, it) }
        }
    }

    // ------------------------------------------------------------------
    // screenshot attachment (request -> offer/accept -> chunks)
    // ------------------------------------------------------------------

    /**
     * Handles a bug-screenshot upload offer (routed here by [ImageListener]
     * when the offer carries the {@code bug} field). Always answers on
     * {@code diawars:image_accept}.
     */
    fun handleShotOffer(player: Player, bugId: String, file: String, bytes: Long, total: Int, hash: String?) {
        val bug = store.get(bugId)
        val reject: String? = when {
            bug == null || bug.reporter != player.uniqueId || bug.resolved ->
                "Dieser Bug ist unbekannt, abgeschlossen oder gehört dir nicht."

            bug.shot -> "An diesem Bug hängt bereits ein Screenshot."

            // The staging name is server-derived, never free client input:
            // anything else (path separators, "..", other ids) is rejected.
            file != expectedShotFile(bugId) -> "Ungültige Bilddaten!"

            bytes < 1 || bytes > ImageManager.MAX_UPLOAD_BYTES || total < 1 ||
                    total > ImageManager.MAX_NEGOTIATED_PARTS || total.toLong() != ImageManager.expectedParts(bytes) ->
                "Ungültige Bildgröße (max. ${ImageManager.MAX_UPLOAD_BYTES / 1024 / 1024} MB)!"

            hash != null && !hash.matches(Regex("[0-9a-fA-F]{64}")) -> "Ungültige Bilddaten!"

            synchronized(sessionLock) { sessions[player.uniqueId] != null } -> "Bereits ein Upload aktiv, bitte warten."

            else -> null
        }
        if (reject != null) {
            sendAccept(player, file, false, null, reject)
            return
        }
        synchronized(sessionLock) {
            purgeExpiredLocked()
            sessions[player.uniqueId]?.let { deleteSessionFiles(player.uniqueId, it) }
            sessions[player.uniqueId] = ShotSession(bugId, file, total, bytes, hash?.lowercase())
        }
        sendAccept(player, file, true, total, null)
    }

    private fun sendAccept(player: Player, file: String, accepted: Boolean, total: Int?, error: String?) {
        val root = JsonObject()
        root.addProperty("file", file)
        root.addProperty("accepted", accepted)
        if (total != null) root.addProperty("total", total)
        if (error != null) root.addProperty("error", error)
        try {
            player.sendPluginMessage(plugin, ImageListener.ACCEPT_CHANNEL, ImageListener.writeVarIntPrefixedUtf8(root.toString()))
        } catch (e: Exception) {
            plugin.logger.warning("Could not send image accept to ${player.name}: ${e.message}")
            if (!accepted) synchronized(sessionLock) { sessions.remove(player.uniqueId)?.let { deleteSessionFiles(player.uniqueId, it) } }
        }
    }

    /**
     * Handles one bug-screenshot chunk (routed by [ImageListener] when the
     * chunk carries the {@code bug} field). Returns a [Result] only on fatal
     * errors and completion; null keeps waiting for more parts.
     */
    fun handleShotChunk(player: Player, bugId: String, file: String, part: Int, total: Int, data: String): Result? {
        if (data.length > ImageManager.MAX_CHUNK_CHARS) {
            failSession(player.uniqueId)
            return Result.Error("<red>Ungültige Screenshot-Daten (Teil zu groß)!</red>")
        }
        val playerId = player.uniqueId
        var completedSession: ShotSession? = null
        synchronized(sessionLock) {
            purgeExpiredLocked()
            val session = sessions[playerId]
            if (session == null || session.bugId != bugId || session.file != file || session.total != total) {
                // No matching session: leftover from a failed offer or stale
                // upload — drop it silently so retrying can start fresh.
                return null
            }
            if (part < 0 || part >= session.total) {
                failSession(playerId)
                return Result.Error("<red>Ungültige Screenshot-Daten (Teilnummer)!</red>")
            }
            val decoded = try {
                Base64.getDecoder().decode(data)
            } catch (_: IllegalArgumentException) {
                failSession(playerId)
                return Result.Error("<red>Ungültige Screenshot-Daten (Base64)!</red>")
            }
            try {
                val dir = tmpDir(playerId, session.file)
                dir.mkdirs()
                File(dir, "p$part.bin").writeBytes(decoded)
            } catch (e: Exception) {
                plugin.logger.warning("Could not stage screenshot part for ${player.name}: ${e.message}")
                failSession(playerId)
                return Result.Error("<red>Der Screenshot konnte nicht zwischengespeichert werden!</red>")
            }
            session.lastUpdate = System.currentTimeMillis()
            session.received.add(part)

            if (session.received.size < session.total) return null
            sessions.remove(playerId)
            completedSession = session
            null
        }
        completedSession?.let { scheduleFinish(player, it) }
        return null
    }

    /** Outcome of the async screenshot preparation. */
    private class AsyncFinish(val png: ByteArray?, val error: Result.Error?)

    /**
     * Finishes a completed screenshot off the main thread (assemble/hash/
     * decode/encode), then hops back to save it and answer. Validity checks
     * against the main-thread store cache run on the main thread both times.
     */
    private fun scheduleFinish(player: Player, session: ShotSession) {
        val playerId = player.uniqueId
        if (!isStillAttachable(playerId, session)) {
            plugin.server.scheduler.runTaskAsynchronously(plugin, Runnable {
                deleteSessionFiles(playerId, session)
            })
            deliverResult(playerId, Result.Error("<red>Der Bug ist nicht mehr offen (Screenshot verworfen).</red>"))
            return
        }
        plugin.server.scheduler.runTaskAsynchronously(plugin, Runnable {
            val finish = try {
                finishShotAsync(playerId, session)
            } catch (e: Exception) {
                plugin.logger.warning("Could not finish screenshot for ${player.name}: ${e.message}")
                AsyncFinish(null, Result.Error("<red>Der Screenshot konnte nicht gespeichert werden!</red>"))
            }
            plugin.server.scheduler.runTask(plugin, Runnable {
                if (finish.error != null) {
                    deliverResult(playerId, finish.error)
                    return@Runnable
                }
                deliverResult(playerId, saveShot(playerId, session, finish.png!!))
            })
        })
    }

    private fun isStillAttachable(playerId: UUID, session: ShotSession): Boolean {
        val bug = store.get(session.bugId) ?: return false
        return bug.reporter == playerId && !bug.resolved && !bug.shot
    }

    /** Main-thread save after the async preparation produced a validated PNG. */
    private fun saveShot(playerId: UUID, session: ShotSession, png: ByteArray): Result {
        if (!isStillAttachable(playerId, session)) {
            return Result.Error("<red>Der Bug ist nicht mehr offen (Screenshot verworfen).</red>")
        }
        val bug = store.get(session.bugId) ?: return Result.Error("<red>Der Bug ist nicht mehr offen (Screenshot verworfen).</red>")
        return try {
            shotStore.save(bug.id, png)
            if (!store.setShot(bug.id)) {
                shotStore.delete(bug.id)
                return Result.Error("<red>An diesem Bug hängt bereits ein Screenshot.</red>")
            }
            Result.Success("<green>✓ Screenshot an Bug <gold>#${bug.id}</gold> angehängt!</green>")
        } catch (e: Exception) {
            plugin.logger.warning("Could not save screenshot for bug ${bug.id}: ${e.message}")
            Result.Error("<red>Der Screenshot konnte nicht gespeichert werden!</red>")
        }
    }

    private fun deliverResult(playerId: UUID, result: Result) {
        val online = plugin.server.getPlayer(playerId) ?: return
        val message = when (result) {
            is Result.Success -> result.message
            is Result.Error -> result.message
        }
        online.sendMessage(mm(message))
    }

    /** Async part of [scheduleFinish]: assemble/validate/re-encode, no store access. */
    private fun finishShotAsync(playerId: UUID, session: ShotSession): AsyncFinish {
        val bytes = try {
            assembleParts(playerId, session)
        } catch (e: Exception) {
            plugin.logger.warning("Could not assemble screenshot: ${e.message}")
            deleteSessionFiles(playerId, session)
            return AsyncFinish(null, Result.Error("<red>Ungültige Screenshot-Daten (Teile unvollständig)!</red>"))
        }
        deleteSessionFiles(playerId, session)
        if (bytes.isEmpty() || bytes.size > ImageManager.MAX_UPLOAD_BYTES) {
            return AsyncFinish(null, Result.Error("<red>Der Screenshot ist zu groß oder leer!</red>"))
        }
        if (bytes.size.toLong() != session.bytesExpected) {
            return AsyncFinish(null, Result.Error("<red>Ungültige Screenshot-Daten (Größe weicht vom Angebot ab)!</red>"))
        }
        if (session.hashExpected != null && !sha256Hex(bytes).equals(session.hashExpected, ignoreCase = true)) {
            return AsyncFinish(null, Result.Error("<red>Ungültige Screenshot-Daten (Prüfsumme stimmt nicht)!</red>"))
        }

        // Header dimension pre-check BEFORE decoding: a small compressed file
        // can claim huge dimensions and decoding it would exhaust the heap.
        ImageDimensions.read(bytes)?.let { (w, h) ->
            if (w < 1 || h < 1 || w > ImageManager.MAX_IMAGE_DIMENSION || h > ImageManager.MAX_IMAGE_DIMENSION) {
                return AsyncFinish(null, Result.Error("<red>Der Screenshot hat eine ungültige Größe!</red>"))
            }
        }

        val decoded = try {
            ByteArrayInputStream(bytes).use { ImageIO.read(it) }
        } catch (_: Exception) {
            null
        } ?: return AsyncFinish(null, Result.Error("<red>Der Screenshot ist kein gültiges Bild (PNG erwartet)!</red>"))
        if (decoded.width < 1 || decoded.height < 1 ||
            decoded.width > ImageManager.MAX_IMAGE_DIMENSION || decoded.height > ImageManager.MAX_IMAGE_DIMENSION
        ) {
            return AsyncFinish(null, Result.Error("<red>Der Screenshot hat eine ungültige Größe!</red>"))
        }

        return try {
            // Re-encode so only a validated PNG reaches the database.
            val png = java.io.ByteArrayOutputStream()
            ImageIO.write(decoded, "png", png)
            AsyncFinish(png.toByteArray(), null)
        } catch (e: Exception) {
            plugin.logger.warning("Could not encode screenshot: ${e.message}")
            AsyncFinish(null, Result.Error("<red>Der Screenshot konnte nicht gespeichert werden!</red>"))
        }
    }

    /** Concatenates staged part files 0..total-1 in order. */
    private fun assembleParts(playerId: UUID, session: ShotSession): ByteArray {
        val dir = tmpDir(playerId, session.file)
        val out = java.io.ByteArrayOutputStream()
        for (i in 0 until session.total) {
            val part = File(dir, "p$i.bin")
            if (!part.isFile) throw IllegalStateException("missing part $i")
            part.inputStream().use { it.copyTo(out) }
        }
        return out.toByteArray()
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun purgeExpiredLocked() {
        val now = System.currentTimeMillis()
        val it = sessions.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next()
            if (now - entry.value.lastUpdate > SESSION_TIMEOUT_MILLIS) {
                deleteSessionFiles(entry.key, entry.value)
                it.remove()
            }
        }
    }

    private fun failSession(playerId: UUID) {
        synchronized(sessionLock) {
            sessions.remove(playerId)?.let { deleteSessionFiles(playerId, it) }
        }
    }

    // ------------------------------------------------------------------
    // admin review
    // ------------------------------------------------------------------

    fun formatList(): List<String> {
        val bugs = store.getUnresolved()
        if (bugs.isEmpty()) {
            return listOf("<gray>Es gibt derzeit keine offenen Bugs.</gray>")
        }

        val lines = mutableListOf("<gold>=== Offene Bugs (${bugs.size}) ===</gold>")
        bugs.forEach { bug ->
            val reporterName = Bukkit.getOfflinePlayer(bug.reporter).name ?: "Unbekannt"
            val shotMark = if (bug.shot) " <dark_aqua>[Screenshot]</dark_aqua>" else ""
            lines += "<gray>- <yellow>#${bug.id}</yellow> <white>$reporterName</white>: ${escape(bug.description)}$shotMark</gray>"
        }
        return lines
    }

    /**
     * Hands the admin a map rendering the attached screenshot. Bug shot maps
     * are review handouts: deliberately not tracked in ImageMapStore (they
     * must not appear in image browsing/adoption), the renderer paints once
     * and the pixels persist in the map data.
     */
    fun giveShotMap(admin: Player, id: String): Result {
        val bug = store.get(id) ?: return Result.Error("<red>Dieser Bug existiert nicht!</red>")
        if (!bug.shot || !shotStore.contains(id)) {
            return Result.Error("<red>Dieser Bug hat keinen Screenshot-Anhang!</red>")
        }
        val mapView = Bukkit.createMap(admin.world)
        mapView.renderers.clear()
        mapView.addRenderer(ReportShotRenderer { loadShotImage(id) })
        val stack = ItemStack(Material.FILLED_MAP)
        val meta = stack.itemMeta as MapMeta
        meta.mapView = mapView
        // Display name (not lore): a lore marker would look adoptable — see ImageManager.tryAdoptMap.
        meta.displayName(mm("<gold><bold>Bug #$id</bold></gold> <dark_gray>Screenshot</dark_gray>"))
        stack.itemMeta = meta
        // Only hand out the map when it fits; otherwise error, nothing is given.
        if (!InventorySpace.hasSpaceFor(admin.inventory, listOf(stack))) {
            return Result.Error(InventorySpace.FULL_INVENTORY_MESSAGE)
        }
        admin.inventory.addItem(stack)
        return Result.Success("<green>✓ Screenshot-Karte für Bug <gold>#$id</gold> erhalten!</green>")
    }

    fun resolveBug(id: String): Result {
        return if (store.resolve(id)) {
            Result.Success("<green>✓ Bug <gold>#$id</gold> wurde als behoben markiert.</green>")
        } else {
            Result.Error("<red>Dieser Bug existiert nicht oder wurde bereits behoben!</red>")
        }
    }

    fun handleAdminJoin(admin: Player) {
        if (!admin.hasPermission("diawars.admin")) return
        if (store.hasUnread(admin.uniqueId)) {
            val count = store.getUnresolved().size
            admin.sendMessage(mm("<yellow>⚠ Es gibt <gold>$count</gold> offene(n) Bug-Report(s). Nutze <white>/admin bug list</white> um sie anzusehen.</yellow>"))
        }
    }
}
