package de.davidsw.diawars.listeners

import com.google.gson.Gson
import com.google.gson.JsonObject
import de.davidsw.diawars.Diawars
import de.davidsw.diawars.managers.BugManager
import de.davidsw.diawars.managers.ImageManager
import de.davidsw.diawars.managers.ImageMapRenderer
import de.davidsw.diawars.managers.ReportManager
import de.davidsw.diawars.util.MiniMessageHelper.mm
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.entity.EntityPickupItemEvent
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.event.server.MapInitializeEvent
import org.bukkit.event.world.WorldLoadEvent
import org.bukkit.plugin.messaging.PluginMessageListener
import java.util.UUID

class ImageListener(
    private val plugin: Diawars,
) : Listener, PluginMessageListener {

    companion object {
        const val CHANNEL = "diawars:image"
        const val OPEN_CHANNEL = "diawars:image_open"

        /** Modded clients pull full-resolution images through this channel. */
        const val REQ_CHANNEL = "diawars:image_req"

        /** Server answers full-resolution downloads through this channel. */
        const val DATA_CHANNEL = "diawars:image_data"

        /** Clients announce uploads here; the server agrees on the part count. */
        const val OFFER_CHANNEL = "diawars:image_offer"

        /** Server accepts or rejects announced uploads through this channel. */
        const val ACCEPT_CHANNEL = "diawars:image_accept"

        /** Mods pre-check split upload names through this channel. */
        const val CHECK_CHANNEL = "diawars:image_check"

        /** Server answers split name checks (ok/error) through this channel. */
        const val CHECK_OK_CHANNEL = "diawars:image_check_ok"

        /** Diawars Admin client mod: full image pulls (admin image inspection). */
        const val ADMIN_REQ_CHANNEL = "diawars:admin_img_req"

        /** Server answers admin mod full image pulls through this channel. */
        const val ADMIN_DATA_CHANNEL = "diawars:admin_img_data"

        private val GSON = Gson()

        fun writeVarIntPrefixedUtf8(text: String): ByteArray {
            val bytes = text.toByteArray(Charsets.UTF_8)
            var value = bytes.size
            val out = mutableListOf<Byte>()
            do {
                var part = (value and 0x7F).toByte()
                value = value ushr 7
                if (value != 0) part = (part.toInt() or 0x80).toByte()
                out.add(part)
            } while (value != 0)
            return out.toByteArray() + bytes
        }

        fun readVarIntPrefixedUtf8(bytes: ByteArray): String {
            var index = 0
            var length = 0
            var shift = 0

            while (true) {
                if (index >= bytes.size) throw IllegalArgumentException("Missing VarInt")
                val byte = bytes[index++].toInt()
                length = length or ((byte and 0x7F) shl shift)
                if (byte and 0x80 == 0) break
                shift += 7
                if (shift >= 35) throw IllegalArgumentException("VarInt too big")
            }

            if (length < 0 || index + length > bytes.size) throw IllegalArgumentException("Invalid message length")
            return String(bytes, index, length, Charsets.UTF_8)
        }
    }

    override fun onPluginMessageReceived(channel: String, player: Player, message: ByteArray) {
        when (channel) {
            CHANNEL -> handleUpload(player, message)
            REQ_CHANNEL -> handleDownloadRequest(player, message)
            OFFER_CHANNEL -> handleOffer(player, message)
            CHECK_CHANNEL -> handleSplitNameCheck(player, message)
            ADMIN_REQ_CHANNEL -> handleAdminDownloadRequest(player, message)
            else -> return
        }
    }

    /**
     * Split upload pre-check: the mod asks whether every grid name is free
     * (see ImageManager#handleNameCheck); the whole upload is cancelled when
     * the answer is negative.
     */
    private fun handleSplitNameCheck(player: Player, message: ByteArray) {
        val json = try {
            readVarIntPrefixedUtf8(message)
        } catch (e: Exception) {
            plugin.logger.warning("Invalid image name check from ${player.name}: ${e.message}")
            // Never leave the mod waiting: answer with a rejection.
            plugin.imageManager.handleNameCheck(player, emptyList())
            return
        }
        try {
            val root = GSON.fromJson(json, JsonObject::class.java)
                ?: throw IllegalArgumentException("JSON is null")
            val array = root.get("names")?.takeIf { it.isJsonArray }?.asJsonArray
                ?: throw IllegalArgumentException("Missing names")
            val names = array.mapNotNull { element ->
                element.takeIf { it.isJsonPrimitive }?.asString
            }
            val rows = root.get("rows")?.takeIf { it.isJsonPrimitive }?.asInt ?: 0
            val cols = root.get("cols")?.takeIf { it.isJsonPrimitive }?.asInt ?: 0
            val base = root.get("base")?.takeIf { it.isJsonPrimitive }?.asString
            plugin.imageManager.handleNameCheck(player, names, rows, cols, base)
        } catch (e: Exception) {
            plugin.logger.warning("Invalid image name check from ${player.name}: ${e.message}")
            plugin.imageManager.handleNameCheck(player, emptyList())
        }
    }

    private fun handleOffer(player: Player, message: ByteArray) {
        val json = try {
            readVarIntPrefixedUtf8(message)
        } catch (e: Exception) {
            plugin.logger.warning("Invalid image offer from ${player.name}: ${e.message}")
            return
        }
        try {
            val root = GSON.fromJson(json, JsonObject::class.java)
                ?: throw IllegalArgumentException("JSON is null")
            val file = root.get("file")?.takeIf { it.isJsonPrimitive }?.asString
                ?: throw IllegalArgumentException("Missing file")
            val bytes = root.get("bytes")?.takeIf { it.isJsonPrimitive }?.asLong
                ?: throw IllegalArgumentException("Missing bytes")
            val total = root.get("total")?.takeIf { it.isJsonPrimitive }?.asInt
                ?: throw IllegalArgumentException("Missing total")
            val hash = root.get("hash")?.takeIf { it.isJsonPrimitive }?.asString
            val bug = root.get(BugManager.BUG_FIELD)?.takeIf { it.isJsonPrimitive }?.asString
            if (bug != null) {
                // Bug screenshot attachment: negotiated upload stored under
                // the bug, not the player's image gallery (see BugManager).
                plugin.bugManager.handleShotOffer(player, bug, file, bytes, total, hash)
                return
            }
            val report = root.get(ReportManager.REPORT_FIELD)?.takeIf { it.isJsonPrimitive }?.asString
            if (report != null) {
                // Report screenshot attachment: negotiated upload stored under
                // the report, not the player's image gallery (see ReportManager).
                plugin.reportManager.handleShotOffer(player, report, file, bytes, total, hash)
                return
            }
            plugin.imageManager.handleOffer(player, file, bytes, total, hash)
        } catch (e: Exception) {
            plugin.logger.warning("Invalid image offer from ${player.name}: ${e.message}")
        }
    }

    private fun handleDownloadRequest(player: Player, message: ByteArray) {
        val json = try {
            readVarIntPrefixedUtf8(message)
        } catch (e: Exception) {
            plugin.logger.warning("Invalid image request from ${player.name}: ${e.message}")
            return
        }
        try {
            val root = GSON.fromJson(json, JsonObject::class.java)
                ?: throw IllegalArgumentException("JSON is null")
            val mapId = root.get("mapId")?.takeIf { it.isJsonPrimitive }?.asInt
            val owner = root.get("owner")?.takeIf { it.isJsonPrimitive }?.asString?.let {
                try {
                    UUID.fromString(it)
                } catch (_: IllegalArgumentException) {
                    null
                }
            }
            val file = root.get("file")?.takeIf { it.isJsonPrimitive }?.asString
            val knownHash = root.get("knownHash")?.takeIf { it.isJsonPrimitive }?.asString
            if (mapId == null && (owner == null || file == null)) {
                throw IllegalArgumentException("Missing mapId or owner/file")
            }
            plugin.imageManager.requestFullImage(player, mapId, owner, file, knownHash)
        } catch (e: Exception) {
            plugin.logger.warning("Invalid image request from ${player.name}: ${e.message}")
        }
    }

    /**
     * Admin mod image inspection: full-resolution pull by owner UUID + file
     * name. Direct addressing is admin-only on this dedicated channel; the
     * public map channel ([REQ_CHANNEL]) stays map-id-only for players.
     * Answers flow out through [ADMIN_DATA_CHANNEL].
     */
    private fun handleAdminDownloadRequest(player: Player, message: ByteArray) {
        if (!player.hasPermission("diawars.admin") || !plugin.adminGuiManager.hasAdminMod(player.uniqueId)) {
            return
        }
        val json = try {
            readVarIntPrefixedUtf8(message)
        } catch (e: Exception) {
            plugin.logger.warning("Invalid admin image request from ${player.name}: ${e.message}")
            return
        }
        try {
            val root = GSON.fromJson(json, JsonObject::class.java)
                ?: throw IllegalArgumentException("JSON is null")
            val knownHash = root.get("knownHash")?.takeIf { it.isJsonPrimitive }?.asString
            val shotId = root.get("shot")?.takeIf { it.isJsonPrimitive }?.asString
            if (shotId != null) {
                // Report screenshot pull (explicit shot form).
                plugin.imageManager.requestAdminShot(player, shotId, knownHash)
                return
            }
            val bugShotId = root.get("bugShot")?.takeIf { it.isJsonPrimitive }?.asString
            if (bugShotId != null) {
                // Bug screenshot pull (explicit bugShot form).
                plugin.imageManager.requestAdminBugShot(player, bugShotId, knownHash)
                return
            }
            val ownerRaw = root.get("owner")?.takeIf { it.isJsonPrimitive }?.asString
            val fileRaw = root.get("file")?.takeIf { it.isJsonPrimitive }?.asString
            if (ownerRaw != null && ownerRaw.equals(ImageManager.SHOT_OWNER, ignoreCase = true)) {
                // Admin mod report-shot pull: pseudo owner + "<reportId>.png"
                // file (the client sends the same owner/file shape as images).
                val reportId = fileRaw?.removeSuffix(".png")
                if (reportId.isNullOrBlank()) {
                    throw IllegalArgumentException("Missing file")
                }
                plugin.imageManager.requestAdminShot(player, reportId, knownHash)
                return
            }
            if (ownerRaw != null && ownerRaw.equals(ImageManager.BUG_SHOT_OWNER, ignoreCase = true)) {
                // Admin mod bug-shot pull: pseudo owner + "<bugId>.png" file.
                val bugId = fileRaw?.removeSuffix(".png")
                if (bugId.isNullOrBlank()) {
                    throw IllegalArgumentException("Missing file")
                }
                plugin.imageManager.requestAdminBugShot(player, bugId, knownHash)
                return
            }
            val owner = ownerRaw?.let {
                try {
                    UUID.fromString(it)
                } catch (_: IllegalArgumentException) {
                    null
                }
            } ?: throw IllegalArgumentException("Missing owner")
            val file = fileRaw ?: throw IllegalArgumentException("Missing file")
            plugin.imageManager.requestAdminImage(player, owner, file, knownHash)
        } catch (e: Exception) {
            plugin.logger.warning("Invalid admin image request from ${player.name}: ${e.message}")
        }
    }

    private fun handleUpload(player: Player, message: ByteArray) {

        val json = try {
            readVarIntPrefixedUtf8(message)
        } catch (e: Exception) {
            plugin.logger.warning("Invalid image message from ${player.name}: ${e.message}")
            return
        }

        val (file, part, total, data, report, bug) = try {
            parseChunk(json)
        } catch (e: Exception) {
            plugin.logger.warning("Invalid image chunk from ${player.name}: ${e.message}")
            player.sendMessage(mm("<red>Ungültige Bilddaten vom Client!</red>"))
            return
        }

        if (bug != null) {
            // Bug screenshot attachment (see BugManager#handleShotOffer).
            val result = plugin.bugManager.handleShotChunk(player, bug, file, part, total, data)
            when (result) {
                is BugManager.Result.Success -> player.sendMessage(mm(result.message))
                is BugManager.Result.Error -> player.sendMessage(mm(result.message))
                null -> return
            }
            return
        }

        if (report != null) {
            // Report screenshot attachment (see ReportManager#handleShotOffer).
            val result = plugin.reportManager.handleShotChunk(player, report, file, part, total, data)
            when (result) {
                is ReportManager.Result.Success -> player.sendMessage(mm(result.message))
                is ReportManager.Result.Error -> player.sendMessage(mm(result.message))
                null -> return
            }
            return
        }

        val result = try {
            plugin.imageManager.handleChunk(player, file, part, total, data)
        } catch (e: Exception) {
            plugin.logger.warning("Failed to handle image chunk from ${player.name}: ${e.message}")
            plugin.imageManager.clearSession(player.uniqueId)
            player.sendMessage(mm("<red>Fehler beim Verarbeiten des Bildes!</red>"))
            return
        }

        when (result) {
            is ImageManager.Result.Success -> player.sendMessage(mm(result.message))
            is ImageManager.Result.Error -> player.sendMessage(mm(result.message))
            null -> { /* waiting for more parts */ }
        }
    }

    private data class Chunk(val file: String, val part: Int, val total: Int, val data: String, val report: String?, val bug: String?)

    private fun parseChunk(json: String): Chunk {
        val root = GSON.fromJson(json, JsonObject::class.java)
            ?: throw IllegalArgumentException("JSON is null")
        val file = root.get("file")?.takeIf { it.isJsonPrimitive }?.asString
            ?: throw IllegalArgumentException("Missing file")
        val part = root.get("part")?.takeIf { it.isJsonPrimitive }?.asInt
            ?: throw IllegalArgumentException("Missing part")
        val total = root.get("total")?.takeIf { it.isJsonPrimitive }?.asInt
            ?: throw IllegalArgumentException("Missing total")
        val data = root.get("data")?.takeIf { it.isJsonPrimitive }?.asString
            ?: throw IllegalArgumentException("Missing data")
        val report = root.get(ReportManager.REPORT_FIELD)?.takeIf { it.isJsonPrimitive }?.asString
        val bug = root.get(BugManager.BUG_FIELD)?.takeIf { it.isJsonPrimitive }?.asString
        return Chunk(file, part, total, data, report, bug)
    }

    @EventHandler
    fun onPlayerQuit(event: PlayerQuitEvent) {
        plugin.imageManager.clearSession(event.player.uniqueId)
        plugin.imageManager.cancelDownloads(event.player.uniqueId)
    }

    /**
     * Picks up image maps issued before tracking existed (see
     * [de.davidsw.diawars.managers.ImageManager.tryAdoptMap]): once adopted
     * they are restored like any other map.
     */
    @EventHandler
    fun onPlayerJoin(event: PlayerJoinEvent) {
        val adopted = plugin.imageManager.adoptPlayerMaps(event.player)
        if (adopted > 0) {
            plugin.logger.info("Adopted $adopted previously untracked image map(s) for ${event.player.name}.")
        }
    }

    @EventHandler
    fun onItemPickup(event: EntityPickupItemEvent) {
        val player = event.entity as? Player ?: return
        val stack = event.item.itemStack
        if (stack.type != Material.FILLED_MAP) return
        plugin.imageManager.tryAdoptMap(player, stack)
    }

    /**
     * Re-attaches our renderer whenever one of our maps initializes (freshly
     * created or loaded from disk). Loaded views only carry the vanilla
     * terrain renderer, which would otherwise repaint them as normal maps.
     */
    @EventHandler
    fun onMapInitialize(event: MapInitializeEvent) {
        val map = event.map
        if (map.renderers.any { it is ImageMapRenderer }) return
        val ref = plugin.store.imageMapStore.get(map.id) ?: return
        if (ref.deleted) {
            // Image deleted by an admin: show the placeholder.
            map.renderers.clear()
            map.addRenderer(ImageMapRenderer(plugin, ref.owner, ref.file, placeholder = true))
            return
        }
        if (!plugin.imageManager.hasImage(ref.owner, ref.file)) {
            plugin.store.imageMapStore.removeMap(map.id)
            return
        }
        map.renderers.clear()
        map.addRenderer(ImageMapRenderer(plugin, ref.owner, ref.file))
    }

    /** Late-loading worlds (e.g. event worlds): retry the startup restore. */
    @EventHandler
    fun onWorldLoad(event: WorldLoadEvent) {
        plugin.imageManager.restoreMapRenderers()
    }
}
