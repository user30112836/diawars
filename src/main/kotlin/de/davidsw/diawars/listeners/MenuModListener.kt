package de.davidsw.diawars.listeners

import com.google.gson.Gson
import com.google.gson.JsonObject
import de.davidsw.diawars.Diawars
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.plugin.messaging.PluginMessageListener

/**
 * Server side of the player menu client GUI (separate channels, same pattern
 * as the admin GUI): {@code diawars:menu_fetch} pulls a section,
 * {@code diawars:menu_action} executes one button/action, answers go out as
 * {@code diawars:menu_data}. The bare {@code /menu} command sends
 * {@code diawars:menu_open} when the player has the mod.
 */
class MenuModListener(private val plugin: Diawars) : Listener, PluginMessageListener {

    companion object {
        /** Clientbound: open the menu GUI (sent by /menu for modded players). */
        const val OPEN_CHANNEL = "diawars:menu_open"

        /** Serverbound: {"section": "...", "filter": "..."} GUI data request. */
        const val FETCH_CHANNEL = "diawars:menu_fetch"

        /** Clientbound: {"section", "filter", "data"} answer to a fetch. */
        const val DATA_CHANNEL = "diawars:menu_data"

        /** Serverbound: {"menu": "...", "action": "...", ...} GUI action. */
        const val ACTION_CHANNEL = "diawars:menu_action"

        /** Serverbound: {"file": "..."} request for a gallery image thumbnail. */
        const val PREVIEW_REQ_CHANNEL = "diawars:menu_preview_req"

        /** Clientbound: {"file", "hash", "index", "total", "chunk"} thumbnail part. */
        const val PREVIEW_DATA_CHANNEL = "diawars:menu_preview_data"

        /** Serverbound: {"rows": N} how many gallery rows fit on the client GUI. */
        const val PAGE_SIZE_CHANNEL = "diawars:menu_page_size"

        private val GSON = Gson()
    }

    override fun onPluginMessageReceived(channel: String, player: Player, message: ByteArray) {
        when (channel) {
            FETCH_CHANNEL -> {
                val doc = parse(message) ?: return
                val section = doc.string("section") ?: return
                val filter = doc.string("filter") ?: ""
                plugin.menuGuiManager.handleFetch(player, section, filter)
            }

            ACTION_CHANNEL -> {
                val doc = parse(message) ?: return
                plugin.menuGuiManager.handleAction(player, doc)
            }

            PREVIEW_REQ_CHANNEL -> {
                val doc = parse(message) ?: return
                val file = doc.string("file") ?: return
                plugin.menuGuiManager.handlePreviewRequest(player, file)
            }

            PAGE_SIZE_CHANNEL -> {
                val doc = parse(message) ?: return
                val rows = doc.get("rows")?.takeIf { it.isJsonPrimitive }?.asInt ?: return
                plugin.menuGuiManager.setImageRows(player, rows)
            }
        }
    }

    /** Drops per-player client-GUI view state (e.g. armed cancel confirms). */
    @EventHandler
    fun onPlayerQuit(event: PlayerQuitEvent) {
        plugin.menuGuiManager.clearPlayer(event.player.uniqueId)
    }

    private fun parse(message: ByteArray): JsonObject? = try {
        GSON.fromJson(ImageListener.readVarIntPrefixedUtf8(message), JsonObject::class.java)
    } catch (_: Exception) {
        null
    }

    private fun JsonObject.string(key: String): String? =
        get(key)?.takeIf { it.isJsonPrimitive }?.asString
}
