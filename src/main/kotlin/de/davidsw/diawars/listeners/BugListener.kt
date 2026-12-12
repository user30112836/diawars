package de.davidsw.diawars.listeners

import com.google.gson.Gson
import com.google.gson.JsonObject
import de.davidsw.diawars.Diawars
import de.davidsw.diawars.managers.BugManager
import de.davidsw.diawars.util.MiniMessageHelper.mm
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.plugin.messaging.PluginMessageListener

/**
 * Bug-system hooks: admins get a notice about open bugs on join (mirrors
 * ReportListener), quitting players drop their screenshot upload session,
 * and the client-mod bug dialog submits whole bug reports through
 * [BugManager.SUBMIT_CHANNEL] here (JSON: description, shot).
 */
class BugListener(private val plugin: Diawars): Listener, PluginMessageListener {

    companion object {
        private val GSON = Gson()
    }

    @EventHandler
    fun onPlayerJoin(event: PlayerJoinEvent) {
        plugin.bugManager.handleAdminJoin(event.player)
    }

    @EventHandler
    fun onPlayerQuit(event: PlayerQuitEvent) {
        plugin.bugManager.clearPlayer(event.player.uniqueId)
    }

    override fun onPluginMessageReceived(channel: String, player: Player, message: ByteArray) {
        if (channel != BugManager.SUBMIT_CHANNEL) return

        val text = try {
            ImageListener.readVarIntPrefixedUtf8(message)
        } catch (_: Exception) {
            return
        }
        val doc: JsonObject = try {
            GSON.fromJson(text, JsonObject::class.java) ?: return
        } catch (_: Exception) {
            return
        }

        val description = doc.get("description")?.takeIf { it.isJsonPrimitive }?.asString
        val shot = doc.get("shot")?.takeIf { it.isJsonPrimitive }?.asBoolean ?: false

        val result = plugin.bugManager.handleSubmit(player, description, shot)
        val messageText = when (result) {
            is BugManager.Result.Success -> result.message
            is BugManager.Result.Error -> result.message
        }
        player.sendMessage(mm(messageText))
    }
}
