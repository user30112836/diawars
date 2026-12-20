package de.davidsw.diawars.managers

import de.davidsw.diawars.Diawars
import de.davidsw.diawars.listeners.ImageListener
import de.davidsw.diawars.listeners.MenuModListener
import de.davidsw.diawars.util.ImageDimensions
import de.davidsw.diawars.util.InventorySpace
import de.davidsw.diawars.util.MiniMessageHelper.escape
import com.google.gson.JsonObject
import de.davidsw.diawars.util.MiniMessageHelper.mm
import net.kyori.adventure.text.TextComponent
import net.kyori.adventure.text.format.NamedTextColor
import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.meta.MapMeta
import org.bukkit.map.MapView
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.File
import java.security.MessageDigest
import java.util.ArrayDeque
import java.util.Base64
import java.util.UUID
import javax.imageio.ImageIO

class ImageManager(private val plugin: Diawars) {

    companion object {
        const val MAP_SIZE = 128

        /** Max decoded image bytes per legacy (offer-less) upload. */
        const val MAX_IMAGE_BYTES = 2 * 1024 * 1024

        /**
         * Max decoded bytes per negotiated upload (64 MB). Parts assemble
         * into temp files instead of heap, so uploads are bounded by disk —
         * effectively as large as the player wants.
         */
        const val MAX_UPLOAD_BYTES = 64L * 1024 * 1024

        /** Max image width/height in pixels (bounds decode RAM). */
        const val MAX_IMAGE_DIMENSION = 8192

        /** Max chunk payloads without a prior offer (legacy clients stream blind). */
        const val MAX_PARTS = 256

        /** Max chunk payloads of a negotiated upload (agreed via offer/accept). */
        const val MAX_NEGOTIATED_PARTS = 8192

        /** Max base64 chars per chunk (keeps each payload well below packet limits). */
        const val MAX_CHUNK_CHARS = 20_000

        /** Download chunks per player per tick (large images need throughput). */
        const val DOWNLOAD_CHUNKS_PER_TICK = 32

        /** Max chunks queued per player across all pending downloads. */
        const val MAX_QUEUED_DOWNLOAD_CHUNKS = 8192

        /**
         * Pseudo owner the admin mod's report screenshot pulls use (file
         * {@code "<reportId>.png"}); the admin mod caches those like any other
         * image under this owner key, so it must match the client's constant.
         */
        const val SHOT_OWNER = "reports"

        /**
         * Pseudo owner the admin mod's bug screenshot pulls use (file
         * {@code "<bugId>.png"}); see [SHOT_OWNER].
         */
        const val BUG_SHOT_OWNER = "bugshots"

        /** Upload session timeout in millis. */
        const val SESSION_TIMEOUT_MILLIS = 120_000L

        /** Max segments of a split (N×N) upload: 5×5 = 25 (mirrors the mods). */
        const val MAX_SPLIT_SEGMENTS = 25

        private val FILE_NAME_REGEX = Regex("^[A-Za-z0-9 ._()-]{1,32}$")

        /** Names the player types may not contain brackets — those are reserved for split parts. */
        private val SPLIT_PART_REGEX = Regex("^[A-Za-z0-9 ._-]{1,26} \\(\\d+\\)$")

        /** Expected part count for B decoded bytes at [MAX_CHUNK_CHARS] chars each. */
        fun expectedParts(bytes: Long): Long {
            val b64len = 4 * ((bytes + 2) / 3)
            return (b64len + MAX_CHUNK_CHARS - 1) / MAX_CHUNK_CHARS
        }
    }

    sealed interface Result {
        data class Success(val message: String) : Result
        data class Error(val message: String) : Result
    }

    private data class UploadSession(
        val file: String,
        val total: Int,
        /** Announced byte count, or -1 for legacy (offer-less) sessions. */
        val bytesExpected: Long,
        /** Announced SHA-256 hex, or null for legacy sessions. */
        val hashExpected: String?,
        val received: MutableSet<Int> = mutableSetOf(),
        var lastUpdate: Long = System.currentTimeMillis(),
    )

    private val sessions = mutableMapOf<UUID, UploadSession>()
    private val sessionLock = Any()

    init {
        // Orphaned part files from a crash never belong to a session again.
        try {
            tmpRoot().deleteRecursively()
        } catch (_: Exception) {
        }
    }

    /** Staging area for in-flight uploads: images/.tmp/<uuid>/<file>/p<part>.bin. */
    private fun tmpRoot(): File = File(imagesDir(), ".tmp")

    private fun tmpDir(playerId: UUID, file: String): File = File(File(tmpRoot(), playerId.toString()), file)

    private fun deleteSessionFiles(playerId: UUID, session: UploadSession) {
        try {
            tmpDir(playerId, session.file).deleteRecursively()
        } catch (_: Exception) {
        }
    }

    // Cached per-player file lists: menus re-render every 40 ticks, so the
    // hot paths (menu, main-menu count, tab completion) must not hit the disk.
    private val imageListCache = mutableMapOf<UUID, MutableList<String>>()
    private val imageListLock = Any()

    // ------------------------------------------------------------------
    // storage
    // ------------------------------------------------------------------

    fun imagesDir(): File = File(plugin.dataFolder, "images")

    fun playerDir(owner: UUID): File = File(imagesDir(), owner.toString())

    fun imageFile(owner: UUID, file: String): File = File(playerDir(owner), "$file.png")

    /** 128x128 map thumbnail derived from the full image (what maps render). */
    fun thumbFile(owner: UUID, file: String): File = File(playerDir(owner), "thumbs/$file.png")

    /** Lazily built placeholder shown on maps whose image was deleted. */
    private val placeholder by lazy { createPlaceholderImage() }

    fun placeholderImage(): BufferedImage = placeholder

    private fun createPlaceholderImage(): BufferedImage {
        val image = BufferedImage(MAP_SIZE, MAP_SIZE, BufferedImage.TYPE_INT_RGB)
        val g = image.createGraphics()
        try {
            g.color = Color(28, 28, 32)
            g.fillRect(0, 0, MAP_SIZE, MAP_SIZE)
            g.color = Color(70, 70, 78)
            g.stroke = BasicStroke(3f)
            g.drawRect(1, 1, MAP_SIZE - 3, MAP_SIZE - 3)
            g.color = Color(198, 62, 62)
            g.stroke = BasicStroke(10f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
            g.drawLine(30, 30, MAP_SIZE - 30, MAP_SIZE - 30)
            g.drawLine(MAP_SIZE - 30, 30, 30, MAP_SIZE - 30)
        } finally {
            g.dispose()
        }
        return image
    }

    fun isValidFileName(file: String): Boolean {
        if (file.equals("all", ignoreCase = true)) return false
        if (file == "." || file == "..") return false
        if (file.contains("/") || file.contains("\\")) return false
        return FILE_NAME_REGEX.matches(file)
    }

    /** User-chosen upload names; generated "base (k)" split parts stay valid. */
    fun isValidUploadName(file: String): Boolean =
        isValidFileName(file) && (!file.contains('(') && !file.contains(')') || SPLIT_PART_REGEX.matches(file))

    fun listImages(owner: UUID): List<String> {
        synchronized(imageListLock) {
            imageListCache[owner]?.let { return it.toList() }
            val scanned = scanDisk(owner)
            imageListCache[owner] = scanned.toMutableList()
            return scanned
        }
    }

    private fun scanDisk(owner: UUID): List<String> {
        val dir = playerDir(owner)
        if (!dir.isDirectory) return emptyList()
        return dir.listFiles { f -> f.isFile && f.extension.equals("png", ignoreCase = true) }
            .orEmpty()
            .map { it.nameWithoutExtension }
            .sortedWith(String.CASE_INSENSITIVE_ORDER)
    }

    fun getImageCount(owner: UUID): Int = listImages(owner).size

    fun hasImage(owner: UUID, file: String): Boolean = imageFile(owner, file).isFile

    /** True while the player is banned from the image feature. */
    fun isBanned(playerId: UUID): Boolean = plugin.store.imageBanStore.isBanned(playerId)

    /**
     * 128x128 thumbnail for map rendering. Generated from the full image on
     * first use, which also migrates images stored before thumbnails existed.
     */
    fun loadImage(owner: UUID, file: String): BufferedImage? {
        val thumb = thumbFile(owner, file)
        if (thumb.isFile) {
            try {
                thumb.inputStream().use { ImageIO.read(it) }?.let { return ensure128(it) }
            } catch (_: Exception) {
                // fall through and regenerate below
            }
        }
        val full = loadFullImage(owner, file) ?: return null
        val resized = ensure128(full)
        // Map rendering may run off the main thread: never write the
        // thumbnail file from there (concurrent writers would corrupt it).
        // The resized image is returned either way; main-thread callers
        // still populate the thumbnail cache.
        if (org.bukkit.Bukkit.isPrimaryThread()) {
            try {
                thumb.parentFile.mkdirs()
                ImageIO.write(resized, "png", thumb)
            } catch (e: Exception) {
                plugin.logger.warning("Could not write thumbnail for $file of $owner: ${e.message}")
            }
        }
        return resized
    }

    /** Full-resolution image as stored (no resize). Null when missing/unreadable. */
    fun loadFullImage(owner: UUID, file: String): BufferedImage? {
        val f = imageFile(owner, file)
        if (!f.isFile) return null
        return try {
            f.inputStream().use { ImageIO.read(it) }
        } catch (_: Exception) {
            null
        }
    }

    /** Raw full-resolution PNG bytes. Null when missing/unreadable. */
    fun fullImageBytes(owner: UUID, file: String): ByteArray? {
        val f = imageFile(owner, file)
        if (!f.isFile) return null
        return try {
            f.readBytes()
        } catch (_: Exception) {
            null
        }
    }

    private val hashCache = mutableMapOf<String, String>()
    private val hashCacheLock = Any()

    /** SHA-256 hex of the stored full-resolution PNG (for client cache checks). */
    fun fullImageHash(owner: UUID, file: String): String? {
        val key = "$owner/$file"
        synchronized(hashCacheLock) { hashCache[key]?.let { return it } }
        val bytes = fullImageBytes(owner, file) ?: return null
        return hashForBytes(owner, file, bytes)
    }

    /** Hash of already-read [bytes] (avoids re-reading the file just to hash it). */
    private fun hashForBytes(owner: UUID, file: String, bytes: ByteArray): String {
        val key = "$owner/$file"
        synchronized(hashCacheLock) { hashCache[key]?.let { return it } }
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val hex = digest.joinToString("") { "%02x".format(it) }
        synchronized(hashCacheLock) {
            if (hashCache.size > 1024) hashCache.clear()
            hashCache[key] = hex
        }
        return hex
    }

    private fun dropHash(owner: UUID, file: String) {
        synchronized(hashCacheLock) { hashCache.remove("$owner/$file") }
    }

    fun deleteImage(owner: UUID, file: String): Boolean {
        val f = imageFile(owner, file)
        if (!f.isFile) return false
        val deleted = f.delete()
        try {
            thumbFile(owner, file).delete()
        } catch (_: Exception) {
        }
        dropHash(owner, file)
        if (deleted) {
            synchronized(imageListLock) { imageListCache[owner]?.remove(file) }
            plugin.store.imageDisplayNameStore.remove(owner, file)
            cleanupSplitPattern(owner, file)
            replaceMapsWithPlaceholder(owner, file)
        }
        return deleted
    }

    private fun cleanupSplitPattern(owner: UUID, file: String) {
        val base = splitPartBase(file) ?: return
        val hasOther = listImages(owner).any { splitPartBase(it) == base }
        if (!hasOther) plugin.store.imageSplitPatternStore.remove(owner, base)
    }

    private fun splitPartBase(file: String): String? {
        val match = Regex("^(.*) \\(\\d+\\)$").matchEntire(file) ?: return null
        return match.groupValues[1]
    }

    /**
     * Deletes one image or a whole split group ([base] plus its ` (k)` parts)
     * in one pass: files first, then a single map sweep + broadcast instead
     * of per-part commands each rescanning every map.
     */
    fun deleteImageGroup(owner: UUID, base: String): Int {
        val group = listImages(owner).filter { it == base || splitPartBase(it) == base }
        if (group.isEmpty()) return 0
        var count = 0
        for (file in group) {
            val f = imageFile(owner, file)
            if (!f.isFile) continue
            if (f.delete()) count++
            try {
                thumbFile(owner, file).delete()
            } catch (_: Exception) {
            }
            dropHash(owner, file)
            plugin.store.imageDisplayNameStore.remove(owner, file)
        }
        if (count > 0) {
            synchronized(imageListLock) {
                imageListCache[owner]?.removeAll(group.toSet())
            }
            plugin.store.imageSplitPatternStore.remove(owner, base)
            replaceMapsWithPlaceholder(owner, null)
        }
        return count
    }

    fun deleteAllImages(owner: UUID): Int {
        val dir = playerDir(owner)
        if (!dir.isDirectory) {
            synchronized(imageListLock) { imageListCache.remove(owner) }
            return 0
        }
        val files = dir.listFiles { f -> f.isFile && f.extension.equals("png", ignoreCase = true) }.orEmpty()
        var count = 0
        files.forEach { if (it.delete()) count++ }
        try {
            File(dir, "thumbs").deleteRecursively()
        } catch (_: Exception) {
        }
        synchronized(hashCacheLock) {
            hashCache.keys.removeIf { it.startsWith("$owner/") }
        }
        synchronized(imageListLock) { imageListCache.remove(owner) }
        plugin.store.imageDisplayNameStore.removeAll(owner)
        plugin.store.imageSplitPatternStore.removeAll(owner)
        if (count > 0) {
            replaceMapsWithPlaceholder(owner, null)
        }
        return count
    }

    /**
     * Called after image deletion: every map of the deleted image (all of the
     * owner's maps when [file] is null) is switched to the placeholder and the
     * mapping is marked deleted so the placeholder survives restarts. Clients
     * are told to drop their cached copy of the image.
     */
    private fun replaceMapsWithPlaceholder(owner: UUID, file: String?) {
        val affected = mutableSetOf<Int>()
        for ((mapId, ref) in plugin.store.imageMapStore.getAll()) {
            if (ref.owner != owner) continue
            if (file != null && ref.file != file) continue
            plugin.store.imageMapStore.markDeleted(mapId)
            affected += mapId
            val view = try {
                Bukkit.getMap(mapId)
            } catch (_: Exception) {
                null
            } ?: continue
            view.renderers.clear()
            view.addRenderer(ImageMapRenderer(plugin, owner, ref.file, placeholder = true))
        }
        // Notify even when no map referenced the image: admin/other viewers
        // may still hold a cached copy that must be purged.
        notifyImageDeleted(owner, file)
        if (affected.isEmpty()) return
        plugin.store.imageMapStore.saveImmediately()
        plugin.logger.info("Replaced ${affected.size} map(s) with the placeholder after deleting ${file ?: "all images"} of $owner.")
    }

    /** Asks every modded client to drop its cached copy of a deleted image. */
    private fun notifyImageDeleted(owner: UUID, file: String?) {
        val root = JsonObject()
        root.addProperty("deleted", true)
        root.addProperty("owner", owner.toString())
        if (file != null) root.addProperty("file", file)
        val json = root.toString()
        for (player in plugin.server.onlinePlayers) {

            try {
                player.sendPluginMessage(plugin, ImageListener.DATA_CHANNEL, ImageListener.writeVarIntPrefixedUtf8(json))
            } catch (e: Exception) {
                plugin.logger.warning("Could not notify ${player.name} about the deleted image: ${e.message}")
            }
            try {
                // The admin mod viewer caches the same way; admins with both
                // mods purge twice (harmless).
                if (plugin.adminGuiManager.hasAdminMod(player.uniqueId)) {
                    player.sendPluginMessage(
                        plugin,
                        ImageListener.ADMIN_DATA_CHANNEL,
                        ImageListener.writeVarIntPrefixedUtf8(json),
                    )
                }
            } catch (e: Exception) {
                plugin.logger.warning("Could not notify ${player.name} about the deleted image (admin): ${e.message}")
            }
        }
    }

    // ------------------------------------------------------------------
    // bans
    // ------------------------------------------------------------------

    /**
     * Bans a player from the image feature: uploading, the image menu and
     * /image stop working for them. Their existing images stay on disk, but
     * every map of theirs shows the placeholder (like a deletion) and modded
     * clients drop their cached copies; the files themselves are untouched.
     */
    fun banPlayer(owner: UUID) {
        plugin.store.imageBanStore.ban(owner)
        plugin.store.imageBanStore.saveImmediately()
        refreshMapsOf(owner)
        notifyImageDeleted(owner, null)
        plugin.logger.info("Banned player $owner from the image feature.")
    }

    /**
     * Lifts the ban: the stored images become usable again and every map of
     * theirs shows its image again. Modded clients drop their negative state
     * so they re-fetch the full-resolution copies.
     */
    fun unbanPlayer(owner: UUID) {
        plugin.store.imageBanStore.unban(owner)
        plugin.store.imageBanStore.saveImmediately()
        refreshMapsOf(owner)
        notifyImageRefresh()
        plugin.logger.info("Unbanned player $owner from the image feature.")
    }

    /**
     * Re-attaches fresh renderers to all non-deleted maps of the owner. The
     * renderer paints the placeholder while banned and the image otherwise, so
     * replacing it forces exactly the right repaint.
     */
    private fun refreshMapsOf(owner: UUID) {
        for ((mapId, ref) in plugin.store.imageMapStore.getAll()) {
            if (ref.owner != owner || ref.deleted) continue
            val view = try {
                Bukkit.getMap(mapId)
            } catch (_: Exception) {
                null
            } ?: continue
            view.renderers.clear()
            view.addRenderer(ImageMapRenderer(plugin, ref.owner, ref.file))
        }
    }

    /** Tells modded clients to forget negative/deleted state and re-request images. */
    private fun notifyImageRefresh() {
        val root = JsonObject()
        root.addProperty("refresh", true)
        val json = root.toString()
        for (player in plugin.server.onlinePlayers) {

            try {
                player.sendPluginMessage(plugin, ImageListener.DATA_CHANNEL, ImageListener.writeVarIntPrefixedUtf8(json))
            } catch (e: Exception) {
                plugin.logger.warning("Could not notify ${player.name} about the image refresh: ${e.message}")
            }
            try {
                // Like the deleted broadcast, admins with the admin mod get
                // it on their channel too so their viewer clears error marks.
                if (plugin.adminGuiManager.hasAdminMod(player.uniqueId)) {
                    player.sendPluginMessage(plugin, ImageListener.ADMIN_DATA_CHANNEL, ImageListener.writeVarIntPrefixedUtf8(json))
                }
            } catch (e: Exception) {
                plugin.logger.warning("Could not notify admin ${player.name} about the image refresh: ${e.message}")
            }
        }
    }

    /** All player UUIDs known to the image system (have files or a custom limit). */
    fun getAllKnownPlayers(): Set<UUID> {
        val result = mutableSetOf<UUID>()
        imagesDir().listFiles()?.forEach { dir ->
            if (dir.isDirectory) {
                try {
                    result += UUID.fromString(dir.name)
                } catch (_: IllegalArgumentException) {
                    // ignore non-uuid folders
                }
            }
        }
        result += plugin.store.imageLimitStore.getAllLimits().keys
        result += plugin.store.imageBanStore.getAll()
        return result
    }

    // ------------------------------------------------------------------
    // split upload name pre-check (diawars:image_check ->
    // diawars:image_check_ok)
    // ------------------------------------------------------------------
    //
    // The mods can split one upload into an N×N grid ("name(1)".."name(N²)")
    // and check every target name up front, so the whole split is cancelled
    // (client-side) instead of failing segments one by one mid-upload.

    /**
     * Handles a split upload name pre-check. Rejects the whole grid when any
     * name is invalid or already taken, or when the image limit has no
     * headroom for all segments; answers with ok = true otherwise. When the
     * client also sends the grid layout (rows/cols/base), the pattern is stored
     * so the gallery can render it in the correct shape.
     */
    fun handleNameCheck(player: Player, names: List<String>, rows: Int = 0, cols: Int = 0, base: String? = null) {
        if (isBanned(player.uniqueId)) {
            sendCheckOk(player, false, "<red>Du bist für die Bilder-Funktion gesperrt!</red>")
            return
        }
        if (names.isEmpty() || names.size > MAX_SPLIT_SEGMENTS) {
            sendCheckOk(player, false, "<red>Ungültige Aufteilung (1 bis $MAX_SPLIT_SEGMENTS Teile)!</red>")
            return
        }
        val invalid = names.firstOrNull { !isValidUploadName(it) }
        if (invalid != null) {
            sendCheckOk(player, false, "<red>Ungültiger Dateiname!</red>")
            return
        }
        val count = getImageCount(player.uniqueId)
        val limit = plugin.store.imageLimitStore.getLimit(player.uniqueId)
        if (count + names.size > limit) {
            sendCheckOk(player, false,
                "<red>Dein Bildlimit reicht nicht für die Aufteilung.</red>")
            return
        }
        val taken = names.firstOrNull { hasImage(player.uniqueId, it) }
        if (taken != null) {
            sendCheckOk(player, false,
                "<red>Du hast bereits ein Bild mit dem Namen <yellow>$taken</yellow>!</red>")
            return
        }
        // Split collision: a single image may not reuse the base name of an
        // existing split group ("base (k)" parts), and a split part may not
        // use a base that already exists as a single image — the gallery
        // would show base and group side by side under the same name.
        val existing = listImages(player.uniqueId)
        // NB: SPLIT_PART_REGEX has no capturing groups (boolean matching
        // only), so the base is derived textually, not via groupValues.
        val splitBase = names.firstNotNullOfOrNull { candidate ->
            if (SPLIT_PART_REGEX.matchEntire(candidate) != null) {
                candidate.substringBeforeLast(" (").takeIf { base -> existing.contains(base) }
            } else {
                candidate.takeIf { name ->
                    existing.any {
                        SPLIT_PART_REGEX.matchEntire(it) != null && it.substringBeforeLast(" (") == name
                    }
                }
            }
        }
        if (splitBase != null) {
            sendCheckOk(player, false,
                "<red>Du hast bereits ein Bild mit dem Namen <yellow>$splitBase</yellow>!</red>")
            return
        }
        if (rows > 0 && cols > 0 && rows * cols == names.size) {
            val patternBase = base?.trim()?.takeIf { isValidUploadNameBase(it) }
            if (patternBase != null) {
                plugin.store.imageSplitPatternStore.set(player.uniqueId, patternBase, rows, cols)
            }
        }
        sendCheckOk(player, true, null)
    }

    /** Base name for a split group (no brackets), used for pattern metadata. */
    private fun isValidUploadNameBase(name: String): Boolean =
        name.isNotEmpty() && name.length <= 32 && !name.contains('(') && !name.contains(')') && isValidFileName(name)

    private fun sendCheckOk(player: Player, ok: Boolean, error: String?) {
        val root = JsonObject().apply {
            addProperty("ok", ok)
            if (error != null) addProperty("error", error)
        }
        try {
            player.sendPluginMessage(plugin, ImageListener.CHECK_OK_CHANNEL, ImageListener.writeVarIntPrefixedUtf8(root.toString()))
        } catch (e: Exception) {
            plugin.logger.warning("Could not send image check answer to ${player.name}: ${e.message}")
        }
    }

    // ------------------------------------------------------------------
    // chunked upload (diawars:image_offer -> diawars:image_accept, then
    // diawars:image payload)
    // ------------------------------------------------------------------
    //
    // Transfers have no fixed size: client and server agree on the part count
    // up front (offer/accept handshake), then chunks assemble into temp files
    // instead of heap. Legacy clients that stream without an offer keep
    // working up to MAX_PARTS/MAX_IMAGE_BYTES.

    /**
     * Handles an upload offer. Expected JSON fields (parsed by the listener):
     * file, bytes (decoded size), total (part count), hash (SHA-256 hex,
     * optional). Always answers on [ImageListener.ACCEPT_CHANNEL].
     */
    fun handleOffer(player: Player, file: String, bytes: Long, total: Int, hash: String?) {
        if (isBanned(player.uniqueId)) {
            sendAccept(player, file, false, null,
                "<red>Du bist für die Bilder-Funktion gesperrt!</red>")
            return
        }
        if (!isValidUploadName(file)) {
            sendAccept(player, file, false, null,
                "<red>Ungültiger Dateiname!</red>")
            return
        }
        if (bytes < 1 || bytes > MAX_UPLOAD_BYTES || total < 1 || total > MAX_NEGOTIATED_PARTS ||
            total.toLong() != expectedParts(bytes)
        ) {
            sendAccept(player, file, false, null,
                "<red>Ungültige Bildgröße (max. ${MAX_UPLOAD_BYTES / 1024 / 1024} MB)!</red>")
            return
        }
        if (hash != null && !hash.matches(Regex("[0-9a-fA-F]{64}"))) {
            sendAccept(player, file, false, null, "<red>Ungültige Bilddaten!</red>")
            return
        }
        val count = getImageCount(player.uniqueId)
        val limit = plugin.store.imageLimitStore.getLimit(player.uniqueId)
        if (count >= limit) {
            sendAccept(player, file, false, null,
                "<red>Dein Bildlimit ist erreicht! Bitte einen Admin um eine Erhöhung.</red>")
            return
        }
        if (hasImage(player.uniqueId, file)) {
            sendAccept(player, file, false, null,
                "<red>Du hast bereits ein Bild mit diesem Namen!</red>")
            return
        }

        synchronized(sessionLock) {
            purgeExpiredLocked()
            sessions[player.uniqueId]?.let { deleteSessionFiles(player.uniqueId, it) }
            sessions[player.uniqueId] = UploadSession(file, total, bytes, hash?.lowercase())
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
            if (!accepted) clearSession(player.uniqueId)
        }
    }

    /**
     * Handles one upload chunk. Expected JSON fields (parsed by the listener):
     * file, part (0-based), total, data (base64 chunk).
     * Returns a [Result] only when the upload completes or fails fatally;
     * null means "chunk accepted, waiting for more".
     */
    fun handleChunk(player: Player, file: String, part: Int, total: Int, data: String): Result? {
        if (isBanned(player.uniqueId)) {
            clearSession(player.uniqueId)
            return Result.Error("<red>Du bist für die Bilder-Funktion gesperrt!</red>")
        }
        if (!isValidFileName(file)) {
            clearSession(player.uniqueId)
            return Result.Error("<red>Ungültiger Dateiname! Erlaubt sind Buchstaben, Zahlen sowie . _ - (max. 32 Zeichen). \"all\" ist reserviert.</red>")
        }
        if (data.length > MAX_CHUNK_CHARS) {
            failSession(player.uniqueId)
            return Result.Error("<red>Bildteil ist zu groß!</red>")
        }

        val playerId = player.uniqueId
        var completed = false
        var completedSession: UploadSession? = null
        synchronized(sessionLock) {
            purgeExpiredLocked()
            var session = sessions[playerId]
            if (session != null && (session.file != file || session.total != total)) {
                // New upload started while another was in progress: replace it.
                deleteSessionFiles(playerId, session)
                sessions.remove(playerId)
                session = null
            }
            if (session == null) {
                // Legacy clients stream without an offer: small uploads only,
                // large ones must negotiate first (client shows how).
                if (total < 1 || total > MAX_PARTS) {
                    return Result.Error("<red>Dieses Bild braucht einen Upload-Handshake — bitte aktualisiere die Diawars-Client-Mod!</red>")
                }
                session = UploadSession(file, total, -1, null)
                sessions[playerId] = session
            }
            if (part < 0 || part >= session.total) {
                failSession(playerId)
                return Result.Error("<red>Ungültige Bilddaten (Teilnummer)!</red>")
            }
            val decoded = try {
                Base64.getDecoder().decode(data)
            } catch (_: IllegalArgumentException) {
                failSession(playerId)
                return Result.Error("<red>Ungültige Bilddaten (Base64)!</red>")
            }
            try {
                val dir = tmpDir(playerId, session.file)
                dir.mkdirs()
                File(dir, "p$part.bin").writeBytes(decoded)
            } catch (e: Exception) {
                plugin.logger.warning("Could not stage image part for ${player.name}: ${e.message}")
                failSession(playerId)
                return Result.Error("<red>Das Bild konnte nicht zwischengespeichert werden!</red>")
            }
            session.lastUpdate = System.currentTimeMillis()
            session.received.add(part)

            if (session.received.size < session.total) return null
            sessions.remove(playerId)
            completedSession = session
            completed = true
            null
        }
        if (completed && completedSession != null) {
            // Finishing (assemble/hash/decode/encode/write) runs async; the
            // session lock is already released and the tick no longer stalls
            // behind a multi-MB decode.
            scheduleFinish(player, file, completedSession!!)
        }
        return null
    }

    /**
     * Finishes a completed upload off the main thread: assembly, hashing,
     * decoding and PNG writing are pure file/image work, so they run in the
     * async scheduler pool. Only cache bookkeeping and the result message
     * hop back to the main thread.
     */
    private fun scheduleFinish(player: Player, file: String, session: UploadSession) {
        val playerId = player.uniqueId
        // Limit/existence pre-checks read main-thread caches: do them here.
        val count = getImageCount(playerId)
        val limit = plugin.store.imageLimitStore.getLimit(playerId)
        if (count >= limit) {
            deleteSessionFilesAsync(playerId, session)
            deliverResult(playerId, Result.Error("<red>Dein Bildlimit ist erreicht! Bitte einen Admin um eine Erhöhung.</red>"))
            return
        }
        if (hasImage(playerId, file)) {
            deleteSessionFilesAsync(playerId, session)
            deliverResult(playerId, Result.Error("<red>Du hast bereits ein Bild mit diesem Namen!</red>"))
            return
        }
        plugin.server.scheduler.runTaskAsynchronously(plugin, Runnable {
            val error: Result.Error? = try {
                finishUploadAsync(playerId, file, session)
            } catch (e: Exception) {
                plugin.logger.warning("Could not finish image upload $file for ${player.name}: ${e.message}")
                Result.Error("<red>Das Bild konnte nicht gespeichert werden!</red>")
            }
            plugin.server.scheduler.runTask(plugin, Runnable {
                if (error != null) {
                    deliverResult(playerId, error)
                    return@Runnable
                }
                dropHash(playerId, file)
                synchronized(imageListLock) {
                    val cached = imageListCache.getOrPut(playerId) { mutableListOf() }
                    if (!cached.any { it.equals(file, ignoreCase = true) }) {
                        cached.add(file)
                        cached.sortWith(String.CASE_INSENSITIVE_ORDER)
                    }
                }
                val newCount = getImageCount(playerId)
                val newLimit = plugin.store.imageLimitStore.getLimit(playerId)
                val safeFile = escape(file)
                deliverResult(
                    playerId,
                    Result.Success("<green>✓ Bild <gold>$safeFile</gold> hochgeladen! ($newCount/$newLimit) Nutze <yellow>/image get $safeFile</yellow> oder das Bilder-Menü.</green>"),
                )
            })
        })
    }

    private fun deliverResult(playerId: UUID, result: Result) {
        val online = plugin.server.getPlayer(playerId) ?: return
        val message = when (result) {
            is Result.Success -> result.message
            is Result.Error -> result.message
        }
        online.sendMessage(mm(message))
    }

    private fun deleteSessionFilesAsync(playerId: UUID, session: UploadSession) {
        plugin.server.scheduler.runTaskAsynchronously(plugin, Runnable {
            deleteSessionFiles(playerId, session)
        })
    }

    /** Async part of [scheduleFinish]: returns null on success, the error otherwise. */
    private fun finishUploadAsync(playerId: UUID, file: String, session: UploadSession): Result.Error? {
        val negotiated = session.bytesExpected >= 0
        val cap = if (negotiated) MAX_UPLOAD_BYTES else MAX_IMAGE_BYTES.toLong()
        val bytes = try {
            assembleParts(playerId, session)
        } catch (e: Exception) {
            plugin.logger.warning("Could not assemble image $file: ${e.message}")
            deleteSessionFiles(playerId, session)
            return Result.Error("<red>Ungültige Bilddaten (Teile unvollständig)!</red>")
        }
        deleteSessionFiles(playerId, session)
        if (bytes.isEmpty() || bytes.size > cap) {
            val capMb = cap / 1024 / 1024
            return Result.Error("<red>Das Bild ist zu groß oder leer (max. $capMb MB)!</red>")
        }
        if (negotiated && bytes.size.toLong() != session.bytesExpected) {
            return Result.Error("<red>Ungültige Bilddaten (Größe weicht vom Angebot ab)!</red>")
        }
        if (session.hashExpected != null && !sha256Hex(bytes).equals(session.hashExpected, ignoreCase = true)) {
            return Result.Error("<red>Ungültige Bilddaten (Prüfsumme stimmt nicht, bitte erneut hochladen)!</red>")
        }

        // Cheap dimension pre-check from the image header (PNG IHDR /
        // JPEG SOF), no decode needed — a compressed bomb must be rejected
        // before ImageIO allocates the decoded raster.
        ImageDimensions.read(bytes)?.let { (w, h) ->
            if (w < 1 || h < 1 || w > MAX_IMAGE_DIMENSION || h > MAX_IMAGE_DIMENSION) {
                return Result.Error("<red>Das Bild hat eine ungültige Größe (max. $MAX_IMAGE_DIMENSION×$MAX_IMAGE_DIMENSION Pixel)!</red>")
            }
        }

        val decoded = try {
            ByteArrayInputStream(bytes).use { ImageIO.read(it) }
        } catch (_: Exception) {
            null
        } ?: return Result.Error("<red>Die Datei ist kein gültiges Bild (PNG/JPG erwartet)!</red>")

        if (decoded.width < 1 || decoded.height < 1 ||
            decoded.width > MAX_IMAGE_DIMENSION || decoded.height > MAX_IMAGE_DIMENSION
        ) {
            return Result.Error("<red>Das Bild hat eine ungültige Größe (max. $MAX_IMAGE_DIMENSION×$MAX_IMAGE_DIMENSION Pixel)!</red>")
        }

        return try {
            val dir = playerDir(playerId)
            dir.mkdirs()
            val target = imageFile(playerId, file)
            if (target.exists()) {
                return Result.Error("<red>Du hast bereits ein Bild mit diesem Namen!</red>")
            }
            // Full resolution is stored as-is; the 128x128 map thumbnail is derived.
            ImageIO.write(decoded, "png", target)
            val thumbDir = File(dir, "thumbs")
            thumbDir.mkdirs()
            ImageIO.write(ensure128(decoded), "png", File(thumbDir, "$file.png"))
            null
        } catch (e: Exception) {
            plugin.logger.warning("Could not save image $file: ${e.message}")
            Result.Error("<red>Das Bild konnte nicht gespeichert werden!</red>")
        }
    }

    /** Concatenates staged part files 0..total-1 in order. */
    private fun assembleParts(playerId: UUID, session: UploadSession): ByteArray {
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
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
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

    fun clearSession(playerId: UUID) {
        failSession(playerId)
    }

    // ------------------------------------------------------------------
    // maps
    // ------------------------------------------------------------------

    fun ensure128(source: BufferedImage): BufferedImage {
        if (source.width == MAP_SIZE && source.height == MAP_SIZE) return source
        val out = BufferedImage(MAP_SIZE, MAP_SIZE, BufferedImage.TYPE_INT_RGB)
        val g = out.graphics as Graphics2D
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
        g.drawImage(source, 0, 0, MAP_SIZE, MAP_SIZE, null)
        g.dispose()
        return out
    }

    /** Returns an existing map id for the image, or creates a hidden view (no item handed out). */
    fun ensureMapId(player: Player, owner: UUID, file: String): Int? {
        if (!isValidFileName(file)) return null
        val existing = plugin.store.imageMapStore.getAll().entries.firstOrNull { (_, map) ->
            !map.deleted && map.owner == owner && map.file == file
        }?.key
        if (existing != null) return existing
        loadImage(owner, file) ?: return null
        val mapView: MapView = Bukkit.createMap(player.world)
        mapView.renderers.clear()
        mapView.addRenderer(ImageMapRenderer(plugin, owner, file))
        plugin.store.imageMapStore.putMap(mapView.id, owner, file)
        return mapView.id
    }

    /** Gives the player a map with the stored image, or an error message. */
    fun giveImage(player: Player, owner: UUID, file: String): Result {
        if (!isValidFileName(file)) {
            return Result.Error("<red>Ungültiger Dateiname!</red>")
        }
        loadImage(owner, file)
            ?: return Result.Error("<red>Dieses Bild existiert nicht!</red>")
        val mapView: MapView = Bukkit.createMap(player.world)
        mapView.renderers.clear()
        mapView.addRenderer(ImageMapRenderer(plugin, owner, file))
        val stack = ItemStack(Material.FILLED_MAP)
        val meta = stack.itemMeta as MapMeta
        meta.mapView = mapView
        // File name goes into the lore, NOT the display name: item frames
        // render the display name above the map, lore stays hidden.
        meta.lore(listOf(mm("<white>${escape(file)}</white>")))
        stack.itemMeta = meta
        // Only hand out the map when the whole thing fits; otherwise error.
        if (!InventorySpace.hasSpaceFor(player.inventory, listOf(stack))) {
            return Result.Error(InventorySpace.FULL_INVENTORY_MESSAGE)
        }
        plugin.store.imageMapStore.putMap(mapView.id, owner, file)
        val safeFile = escape(file)
        player.inventory.addItem(stack)
        return Result.Success("<green>✓ Karte <gold>$safeFile</gold> erhalten!</green>")
    }

    /**
     * Gives [count] copies of one image (1..64). All copies share a single
     * map view, so the image map store gains one entry rather than 64.
     */
    fun giveImages(player: Player, owner: UUID, file: String, count: Int): Result {
        if (!isValidFileName(file)) return Result.Error("<red>Ungültiger Dateiname!</red>")
        if (count !in 1..64) return Result.Error("<red>Die Anzahl muss zwischen 1 und 64 liegen!</red>")
        loadImage(owner, file)
            ?: return Result.Error("<red>Dieses Bild existiert nicht!</red>")
        val mapView: MapView = Bukkit.createMap(player.world)
        mapView.renderers.clear()
        mapView.addRenderer(ImageMapRenderer(plugin, owner, file))
        val base = ItemStack(Material.FILLED_MAP)
        val meta = base.itemMeta as MapMeta
        meta.mapView = mapView
        meta.lore(listOf(mm("<white>${escape(file)}</white>")))
        base.itemMeta = meta
        // Only hand out anything when ALL copies fit; otherwise error.
        if (!InventorySpace.hasSpaceFor(player.inventory, List(count) { base.clone() })) {
            return Result.Error(InventorySpace.FULL_INVENTORY_MESSAGE)
        }
        plugin.store.imageMapStore.putMap(mapView.id, owner, file)
        repeat(count) {
            player.inventory.addItem(base.clone())
        }
        val safeFile = escape(file)
        val label = if (count == 1) "Bild" else "Bilder"
        return Result.Success("<green>✓ $count $label <gold>$safeFile</gold> erhalten!</green>")
    }

    /**
     * Gives [count] copies of every file in [files] (split receiving),
     * atomically: all files are validated up front and the TOTAL item
     * count is space-checked before anything is handed out, so a full
     * inventory never leaves a half-given split behind.
     */
    fun giveImagesMulti(player: Player, owner: UUID, files: List<String>, count: Int): Result {
        if (files.isEmpty()) return Result.Error("<red>Keine Bilder ausgewählt!</red>")
        if (count !in 1..64) return Result.Error("<red>Die Anzahl muss zwischen 1 und 64 liegen!</red>")
        for (file in files) {
            if (!isValidFileName(file)) return Result.Error("<red>Ungültiger Dateiname!</red>")
            // Existence only: decoding every part here (loadImage) blocked
            // the main thread for seconds on large splits. The renderer
            // loads lazily when the map actually renders.
            if (!hasImage(owner, file)) return Result.Error("<red>Dieses Bild existiert nicht!</red>")
        }
        // One amount-stacked stack per part (copies of a part are identical
        // and stack to 64): the space simulation then runs over `files`
        // stacks instead of files*count clones, with the same result.
        val stacks = mutableListOf<ItemStack>()
        val views = mutableListOf<Pair<Int, String>>()
        for (file in files) {
            val mapView: MapView = Bukkit.createMap(player.world)
            mapView.renderers.clear()
            mapView.addRenderer(ImageMapRenderer(plugin, owner, file))
            val base = ItemStack(Material.FILLED_MAP)
            val meta = base.itemMeta as MapMeta
            meta.mapView = mapView
            meta.lore(listOf(mm("<white>${escape(file)}</white>")))
            base.itemMeta = meta
            base.amount = count
            views += mapView.id to file
            stacks += base
        }
        val total = files.size * count
        if (!InventorySpace.hasSpaceFor(player.inventory, stacks)) {
            return Result.Error(
                if (total == 1) InventorySpace.FULL_INVENTORY_MESSAGE
                else "<red>Inventar voll – nicht genug Platz für alle Karten.</red>"
            )
        }
        views.forEach { (id, file) -> plugin.store.imageMapStore.putMap(id, owner, file) }
        stacks.forEach { player.inventory.addItem(it) }
        return if (files.size == 1) {
            val safeFile = escape(files[0])
            val label = if (count == 1) "Bild" else "Bilder"
            Result.Success("<green>✓ $count $label <gold>$safeFile</gold> erhalten!</green>")
        } else {
            Result.Success("<green>✓ $total Karten erhalten!</green>")
        }
    }

    /**
     * Re-attaches our renderer to every known image map whose view exists.
     * Runs at startup and whenever a world loads (late-loading worlds);
     * per-map [org.bukkit.event.server.MapInitializeEvent] covers the rest.
     * Drops mappings whose image file is gone. Idempotent.
     */
    fun restoreMapRenderers() {
        var restored = 0
        var dropped = 0
        for ((mapId, ref) in plugin.store.imageMapStore.getAll()) {
            val view = try {
                Bukkit.getMap(mapId)
            } catch (e: Exception) {
                plugin.logger.warning("Could not load map $mapId: ${e.message}")
                continue
            } ?: continue
            if (view.renderers.any { it is ImageMapRenderer }) continue
            if (ref.deleted) {
                // Image deleted by an admin: keep the placeholder.
                view.renderers.clear()
                view.addRenderer(ImageMapRenderer(plugin, ref.owner, ref.file, placeholder = true))
                restored++
                continue
            }
            if (!hasImage(ref.owner, ref.file)) {
                plugin.store.imageMapStore.removeMap(mapId)
                dropped++
                continue
            }
            // No thumbnail warming here: decoding every map's image at
            // startup stalls enable. The renderer loads lazily on first
            // view (and main-thread renders still populate the thumbnail).
            view.renderers.clear()
            view.addRenderer(ImageMapRenderer(plugin, ref.owner, ref.file))
            restored++
        }
        if (restored > 0 || dropped > 0) {
            plugin.logger.info("Restored $restored image map(s), dropped $dropped stale entr(ies).")
        }
    }

    /**
     * Adopts a previously untracked image map (issued before tracking
     * existed): our maps carry their file name either as a single white lore
     * line (current scheme) or as a white display name (legacy scheme, from
     * before the name moved into the lore for item frames), so a filled map
     * with such a marker can be matched back to its file. Only adopts when
     * unambiguous — the holder's own file wins, otherwise exactly one owner
     * may have the file. Anvil-renamed vanilla maps are gray and never match,
     * so real terrain maps are never touched. Adopted items are normalized to
     * the lore scheme (display name cleared). Idempotent.
     *
     * @return true when the map is now tracked (or already was)
     */
    fun tryAdoptMap(player: Player, stack: ItemStack): Boolean {
        if (stack.type != Material.FILLED_MAP) return false
        val meta = stack.itemMeta as? MapMeta ?: return false
        val view = meta.mapView ?: return false
        val tracked = plugin.store.imageMapStore.get(view.id) != null
        val fileName = extractOurFileName(meta) ?: return false

        val ownerId = if (hasImage(player.uniqueId, fileName)) {
            player.uniqueId
        } else {
            val owners = getAllKnownPlayers().filter { hasImage(it, fileName) }
            if (owners.size != 1) return false
            owners.first()
        }

        if (!tracked) {
            view.renderers.clear()
            view.addRenderer(ImageMapRenderer(plugin, ownerId, fileName))
            plugin.store.imageMapStore.putMap(view.id, ownerId, fileName)
        }
        normalizeMapMeta(stack, meta, fileName)
        return true
    }

    /**
     * Reads our file name marker off a map item: either the single white lore
     * line (current) or the white display name (legacy). Returns null for
     * anything else, including anvil-renamed (gray) vanilla maps.
     */
    private fun extractOurFileName(meta: MapMeta): String? {
        meta.lore()?.let { lore ->
            if (lore.size == 1) {
                val line = lore[0] as? TextComponent ?: return null
                if (line.color() == NamedTextColor.WHITE && line.children().isEmpty()) {
                    val fileName = line.content()
                    if (isValidFileName(fileName)) return fileName
                }
            }
            return null
        }
        val name = meta.displayName() as? TextComponent ?: return null
        if (name.color() != NamedTextColor.WHITE || name.children().isNotEmpty()) return null
        val fileName = name.content()
        if (!isValidFileName(fileName)) return null
        return fileName
    }

    /** Rewrites a map item to the lore scheme (display name cleared). */
    private fun normalizeMapMeta(stack: ItemStack, meta: MapMeta, fileName: String) {
        if (meta.displayName() == null) {
            val lore = meta.lore()
            if (lore != null && lore.size == 1) return
        }
        meta.displayName(null)
        meta.lore(listOf(mm("<white>${escape(fileName)}</white>")))
        stack.itemMeta = meta
    }

    /** Scans the player's belongings for image maps, adopts and normalizes them. */
    fun adoptPlayerMaps(player: Player): Int {
        var adopted = 0
        val seen = mutableSetOf<Int>()
        val all = player.inventory.contents + player.enderChest.contents
        for (stack in all) {
            if (stack == null || stack.type != Material.FILLED_MAP) continue
            val meta = stack.itemMeta as? MapMeta ?: continue
            val id = meta.mapView?.id ?: continue
            if (!seen.add(id)) continue
            if (tryAdoptMap(player, stack)) adopted++
        }
        return adopted
    }

    /**
     * Read-only image lookup for a filled-map item (no adoption side effects,
     * used when a player wants to report the image they are holding): first
     * the tracked map id, then the file-name marker exactly like
     * [tryAdoptMap] would match it.
     *
     * @return owner to file name, or null when the item is not one of our maps
     */
    fun findImageRef(stack: ItemStack): Pair<UUID, String>? {
        if (stack.type != Material.FILLED_MAP) return null
        val meta = stack.itemMeta as? MapMeta ?: return null
        val view = meta.mapView
        if (view != null) {
            plugin.store.imageMapStore.get(view.id)?.let { return it.owner to it.file }
        }
        val fileName = extractOurFileName(meta) ?: return null
        val owners = getAllKnownPlayers().filter { hasImage(it, fileName) }
        if (owners.size != 1) return null
        return owners.first() to fileName
    }

    // ------------------------------------------------------------------
    // full-resolution download (diawars:image_req -> diawars:image_data)
    // ------------------------------------------------------------------
    //
    // Modded Java clients pull the stored full-resolution PNG on demand and
    // render it instead of the 128x128 map texture. Vanilla and Bedrock
    // (Geyser) clients never request anything, so they keep seeing the maps.

    private data class Download(
        val mapId: Int?,
        /** Owner UUID string; report shots use the [SHOT_OWNER] pseudo owner. */
        val owner: String,
        val file: String,
        val hash: String,
        val chunks: List<String>,
        /** Plugin channel the chunks go out on (player mod or admin mod). */
        val outChannel: String,
        var next: Int = 0,
    )

    private val downloadQueues = mutableMapOf<UUID, ArrayDeque<Download>>()
    private var downloadPump: org.bukkit.scheduler.BukkitTask? = null
    private var downloadPumpRunning = false

    /**
     * Queues the full-resolution image for download. The public map channel
     * resolves only via the map id ([de.davidsw.diawars.stores.ImageMapStore]);
     * direct owner/file addressing belongs to the admin mod's dedicated
     * channel pair ([requestAdminImage]), so no client can name arbitrary
     * images of other players. A matching [knownHash] short-circuits the
     * transfer ("unchanged").
     */
    fun requestFullImage(player: Player, mapId: Int?, owner: UUID?, file: String?, knownHash: String?) {
        if (mapId == null) {
            // Menu full-res pulls may address the player's own gallery image
            // before a map item exists; public channel still never exposes
            // other players' images.
            val ownOwner = owner ?: player.uniqueId
            if (ownOwner != player.uniqueId || file == null || !isValidFileName(file)) return
            val resolved = ensureMapId(player, ownOwner, file)
            if (resolved == null) {
                sendDownloadJson(player, errorJson(null, ownOwner.toString(), file, "unknown"), ImageListener.DATA_CHANNEL)
                return
            }
            fullDownload(player, ownOwner, file, knownHash, resolved, ImageListener.DATA_CHANNEL)
            return
        }
        val ref = plugin.store.imageMapStore.get(mapId)
        if (ref == null) {
            sendDownloadJson(player, errorJson(mapId, null, null, "unknown"), ImageListener.DATA_CHANNEL)
            return
        }
        if (ref.deleted) {
            // Keep the mapping (it carries the placeholder) and answer
            // with the file name so the client can purge its cache.
            sendDownloadJson(player, errorJson(mapId, ref.owner.toString(), ref.file, "unknown"), ImageListener.DATA_CHANNEL)
            return
        }
        fullDownload(player, ref.owner, ref.file, knownHash, mapId, ImageListener.DATA_CHANNEL)
    }

    /**
     * Admin mod image inspection: full-resolution pull with direct owner/file
     * addressing on the dedicated admin channel pair. Same pipeline, hash
     * negotiation and chunked answers as the map downloads; the caller (see
     * [ImageListener]) has already enforced the admin permission.
     */
    fun requestAdminImage(player: Player, owner: UUID, file: String, knownHash: String?) {
        if (!isValidFileName(file)) {
            sendDownloadJson(player, errorJson(null, owner.toString(), file, "unknown"), ImageListener.ADMIN_DATA_CHANNEL)
            return
        }
        fullDownload(player, owner, file, knownHash, null, ImageListener.ADMIN_DATA_CHANNEL)
    }

    /**
     * Resolves, validates and queues one full image download; the answer
     * goes out on the given plugin channel (unchanged/error singles and the
     * chunked {@code diawars:*_data} alike).
     */
    private fun fullDownload(player: Player, owner: UUID, file: String, knownHash: String?, mapId: Int?, outChannel: String) {
        val playerId = player.uniqueId
        plugin.server.scheduler.runTaskAsynchronously(plugin, Runnable {
            val bytes = fullImageBytes(owner, file)
            if (bytes == null) {
                plugin.server.scheduler.runTask(plugin, Runnable {
                    if (mapId != null) plugin.store.imageMapStore.removeMap(mapId)
                    val online = plugin.server.getPlayer(playerId) ?: return@Runnable
                    sendDownloadJson(online, errorJson(mapId, owner.toString(), file, "unknown"), outChannel)
                })
                return@Runnable
            }
            val hash = hashForBytes(owner, file, bytes)
            enqueueDownload(player, mapId, owner.toString(), file, knownHash, outChannel, bytes, hash)
        })
    }

    /**
     * Hash/knownHash check + chunk budget + queue for one ready download.
     * Shared by player images ([fullDownload]) and report shots
     * ([requestAdminShot]).
     */
    private fun enqueueDownload(
        player: Player,
        mapId: Int?,
        owner: String,
        file: String,
        knownHash: String?,
        outChannel: String,
        bytes: ByteArray,
        hash: String,
    ) {
        if (knownHash != null && knownHash.equals(hash, ignoreCase = true)) {
            sendDownloadJson(player, unchangedJson(mapId, owner, file, hash), outChannel)
            return
        }
        val playerId = player.uniqueId
        plugin.server.scheduler.runTaskAsynchronously(plugin, Runnable {
            val base64 = Base64.getEncoder().encodeToString(bytes)
            val total = (base64.length + MAX_CHUNK_CHARS - 1) / MAX_CHUNK_CHARS
            if (total > MAX_NEGOTIATED_PARTS) {
                plugin.logger.warning("Image $file of $owner exceeds download chunk budget ($total parts).")
                plugin.server.scheduler.runTask(plugin, Runnable {
                    val online = plugin.server.getPlayer(playerId) ?: return@Runnable
                    sendDownloadJson(online, errorJson(mapId, owner, file, "too-big"), outChannel)
                })
                return@Runnable
            }
            val chunks = (0 until total).map { idx ->
                base64.substring(idx * MAX_CHUNK_CHARS, minOf(base64.length, (idx + 1) * MAX_CHUNK_CHARS))
            }
            plugin.server.scheduler.runTask(plugin, Runnable {
                val online = plugin.server.getPlayer(playerId) ?: return@Runnable
                var accepted = false
                synchronized(downloadQueues) {
                    val queued = downloadQueues[playerId]?.sumOf { it.chunks.size - it.next } ?: 0
                    if (queued + chunks.size <= MAX_QUEUED_DOWNLOAD_CHUNKS) {
                        downloadQueues.getOrPut(playerId) { ArrayDeque() }
                            .add(Download(mapId, owner, file, hash, chunks, outChannel))
                        accepted = true
                    }
                }
                if (accepted) {
                    startDownloadPump()
                } else {
                    // Bound total queued work per player so repeated requests
                    // cannot accumulate unbounded Base64 copies in memory.
                    sendDownloadJson(online, errorJson(mapId, owner, file, "queue-full"), outChannel)
                }
            })
        })
    }

    /**
     * Admin mod report screenshots: pulls the raw report shot PNG through the
     * dedicated admin image channel with the pseudo owner [SHOT_OWNER] and
     * the file "<reportId>.png", so the client caches it like any other
     * image (same hash negotiation, same disk layout). Report ids are
     * validated by [ReportManager.shotBytes].
     */
    fun requestAdminShot(player: Player, reportId: String, knownHash: String?) {
        val file = "$reportId.png"
        val bytes = plugin.reportManager.shotBytes(reportId)
        if (bytes == null) {
            sendDownloadJson(player, errorJson(null, SHOT_OWNER, file, "unknown"), ImageListener.ADMIN_DATA_CHANNEL)
            return
        }
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        enqueueDownload(player, null, SHOT_OWNER, file, knownHash, ImageListener.ADMIN_DATA_CHANNEL, bytes, hash)
    }

    /**
     * Admin mod bug screenshots: like [requestAdminShot], but pulled with the
     * pseudo owner [BUG_SHOT_OWNER] and the file "<bugId>.png". Bug ids are
     * validated by [BugManager.shotBytes].
     */
    fun requestAdminBugShot(player: Player, bugId: String, knownHash: String?) {
        val file = "$bugId.png"
        val bytes = plugin.bugManager.shotBytes(bugId)
        if (bytes == null) {
            sendDownloadJson(player, errorJson(null, BUG_SHOT_OWNER, file, "unknown"), ImageListener.ADMIN_DATA_CHANNEL)
            return
        }
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        enqueueDownload(player, null, BUG_SHOT_OWNER, file, knownHash, ImageListener.ADMIN_DATA_CHANNEL, bytes, hash)
    }

    fun cancelDownloads(playerId: UUID) {
        synchronized(downloadQueues) { downloadQueues.remove(playerId) }
    }

    private fun startDownloadPump() {
        synchronized(downloadQueues) {
            if (downloadPump != null) return
            downloadPump = plugin.server.scheduler.runTaskTimer(plugin, Runnable { pumpDownloads() }, 1L, 2L)
        }
    }

    private fun pumpDownloads() {
        val done = mutableListOf<UUID>()
        synchronized(downloadQueues) {
            for ((playerId, queue) in downloadQueues) {
                val player = plugin.server.getPlayer(playerId)
                if (player == null || !player.isOnline) {
                    done.add(playerId)
                    continue
                }
                var sent = 0
                while (sent < DOWNLOAD_CHUNKS_PER_TICK) {
                    val head = queue.peekFirst() ?: break
                    if (head.next >= head.chunks.size) {
                        queue.removeFirst()
                        continue
                    }
                    val json = dataJson(head, head.next, head.chunks.size)
                    head.next++
                    sent++
                    sendDownloadJson(player, json, head.outChannel)
                    if (head.next >= head.chunks.size) queue.removeFirst()
                }
                if (queue.isEmpty()) done.add(playerId)
            }
            done.forEach { downloadQueues.remove(it) }
            if (downloadQueues.isEmpty()) {
                downloadPump?.cancel()
                downloadPump = null
            }
        }
    }

    private fun dataJson(d: Download, part: Int, total: Int): String {
        val root = JsonObject()
        if (d.mapId != null) root.addProperty("mapId", d.mapId)
        root.addProperty("owner", d.owner)
        root.addProperty("file", d.file)
        root.addProperty("hash", d.hash)
        root.addProperty("part", part)
        root.addProperty("total", total)
        root.addProperty("data", d.chunks[part])
        return root.toString()
    }

    private fun unchangedJson(mapId: Int?, owner: String?, file: String?, hash: String): String {
        val root = JsonObject()
        if (mapId != null) root.addProperty("mapId", mapId)
        if (owner != null) root.addProperty("owner", owner)
        if (file != null) root.addProperty("file", file)
        root.addProperty("hash", hash)
        root.addProperty("unchanged", true)
        return root.toString()
    }

    private fun errorJson(mapId: Int?, owner: String?, file: String?, reason: String): String {
        val root = JsonObject()
        if (mapId != null) root.addProperty("mapId", mapId)
        if (owner != null) root.addProperty("owner", owner)
        if (file != null) root.addProperty("file", file)
        root.addProperty("error", reason)
        return root.toString()
    }

    private fun sendDownloadJson(player: Player, json: String, outChannel: String) {
        try {
            player.sendPluginMessage(plugin, outChannel, ImageListener.writeVarIntPrefixedUtf8(json))
        } catch (e: Exception) {
            plugin.logger.warning("Could not send image data to ${player.name}: ${e.message}")
            cancelDownloads(player.uniqueId)
        }
    }

    /**
     * Asks the player's client mod to open the image upload UI. Routing is
     * done through the shared `diawars:menu_open` channel: `screen` selects
     * the (still separate) image-upload dialog, `target` carries an optional
     * in-screen destination (here: a pre-filled upload name). Falls back to
     * the legacy empty `diawars:image_open` signal for older clients.
     * Every player needs the mod anyway, so clients without it simply ignore
     * the packet.
     */
    fun requestUploadUi(player: Player) {
        player.closeInventory()
        try {
            val payload = JsonObject().apply {
                addProperty("screen", "image_upload")
                addProperty("target", "")
            }
            player.sendPluginMessage(plugin, MenuModListener.OPEN_CHANNEL, ImageListener.writeVarIntPrefixedUtf8(payload.toString()))
        } catch (e: Exception) {
            plugin.logger.warning("Could not request image upload UI for ${player.name}: ${e.message}")
            player.sendMessage(mm("<red>Der Upload konnte nicht geöffnet werden! Stelle sicher, dass du die Diawars-Client-Mod installiert hast.</red>"))
        }
    }
}
