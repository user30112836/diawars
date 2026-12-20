package de.davidsw.diawars.listeners

import com.google.gson.Gson
import com.google.gson.JsonObject
import de.davidsw.diawars.Diawars
import de.davidsw.diawars.stores.ModEntry
import de.davidsw.diawars.util.MiniMessageHelper.escape
import de.davidsw.diawars.util.MiniMessageHelper.mm
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.plugin.messaging.PluginMessageListener

class ClientInfoListener(
    private val plugin: Diawars
) : Listener, PluginMessageListener {

    companion object {
        const val CHANNEL = "diawars:client_info"

        private val GSON = Gson()

        private fun readVarIntPrefixedUtf8(bytes: ByteArray): String {
            var index = 0
            var length = 0
            var shift = 0

            while (true) {
                if (index >= bytes.size) {
                    throw IllegalArgumentException("Missing VarInt")
                }

                val byte = bytes[index++].toInt()

                length = length or ((byte and 0x7F) shl shift)

                if (byte and 0x80 == 0) {
                    break
                }

                shift += 7

                if (shift >= 35) {
                    throw IllegalArgumentException("VarInt too big")
                }
            }

            if (length < 0 || index + length > bytes.size) {
                throw IllegalArgumentException("Invalid message length")
            }

            return String(
                bytes,
                index,
                length,
                Charsets.UTF_8
            )
        }
    }

    override fun onPluginMessageReceived(
        channel: String,
        player: Player,
        message: ByteArray
    ) {
        if (channel != CHANNEL) {
            return
        }

        try {
            val json = readVarIntPrefixedUtf8(message)

            val mods = try {
                extractMods(json)
            } catch (e: Exception) {
                plugin.logger.warning("Could not read mod list from client info for ${player.name}: ${e.message}")
                plugin.server.scheduler.runTask(plugin, Runnable {
                    if (!player.isOnline) return@Runnable
                    player.kick(
                        mm(
                            "<red>Die Authentifizierung auf dem Server ist fehlgeschlagen. Bitte versuche es erneut!</red>"
                        )
                    )
                })
                return
            }

            checkModWhitelist(player, mods)

            plugin.store.clientInfoStore.saveFromJson(
                player.uniqueId,
                json
            )
            plugin.store.clientInfoStore.addReported(player.uniqueId)
        } catch (e: Exception) {
            plugin.logger.warning(
                "Invalid client info message from ${player.name}: ${e.message}"
            )
        }
    }

    private fun extractMods(json: String): List<ModEntry> {
        val root = GSON.fromJson(json, JsonObject::class.java) ?: return emptyList()
        val modsArray = root.getAsJsonArray("mods") ?: return emptyList()

        return modsArray.mapNotNull { element ->
            if (!element.isJsonObject) return@mapNotNull null
            val obj = element.asJsonObject
            val id = obj.get("id")?.takeIf { it.isJsonPrimitive }?.asString
                ?: return@mapNotNull null
            ModEntry(
                id = id,
                name = obj.get("name")
                    ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
                    ?.asString,
                // Older client mods do not report visibility; null = unknown,
                // which the whitelist check treats as visible.
                visible = obj.get("visible")
                    ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }
                    ?.asBoolean,
            )
        }
    }

    private fun checkModWhitelist(player: Player, mods: List<ModEntry>) {
        if (player.hasPermission("diawars.admin")) return

        val disallowedMods = plugin.modWhitelistManager.findDisallowedMods(mods)
        if (disallowedMods.isEmpty()) return

        // Only mods the player can actually find in their client's mod list
        // (and remove themselves) count for the kick and are named in it.
        // Library/child/nested mods that only ride along with an allowed mod
        // stay unlisted — admins can still whitelist them from the full
        // installed list. Older clients report no visibility: null counts
        // as visible, keeping the previous behaviour for them.
        val visibleMods = disallowedMods.filter { it.visible != false }
        if (visibleMods.isEmpty()) {
            plugin.logger.info(
                "[ModWhitelist] ${player.name} has only disallowed mods that do not appear " +
                        "in their mod list, not kicking: " +
                        disallowedMods.joinToString(", ") { it.id }
            )
            return
        }

        // Show the mods by the display name the player's mod list uses
        // (reported name, else a name derived from the id), sorted, escaped.
        val displayNames = visibleMods
            .map { plugin.modWhitelistManager.suggestedDisplayName(it.id, it.name) }
            .sortedBy { it.lowercase() }
            .map { escape(it) }

        val kickMessage = when (displayNames.size) {
            1 -> {
                val mod = displayNames.first()
                mm(
                    "<red>Die Mod <gold>${escape(mod)}</gold> ist auf diesem Server nicht erlaubt! " +
                            "Bitte entferne sie und verbinde dich erneut.</red>"
                )
            }
            in 2..10 -> {
                val modList = displayNames.joinToString(", ") { escape(it) }
                mm(
                    "<red>Die folgenden Mods sind auf diesem Server nicht erlaubt: <gold>$modList</gold></red>"
                )
            }
            else -> {
                val modList = displayNames.take(5).joinToString(", ") { escape(it) }
                mm(
                    "<red>Die folgenden Mods sind auf diesem Server nicht erlaubt: <gold>$modList</gold> " +
                            "+ ${displayNames.size - 5} weitere</red>"
                )
            }
        }

        plugin.server.scheduler.runTask(plugin, Runnable {
            if (!player.isOnline) return@Runnable
            player.kick(kickMessage)
        })
    }

    @EventHandler
    fun onPlayerJoin(event: PlayerJoinEvent) {
        val player = event.player

        // Generous grace period: slow/modded clients can need several seconds
        // before their client_info packet arrives; kicking after 2.5s caused
        // false kicks on slow logins.
        plugin.server.scheduler.runTaskLater(plugin, Runnable {
            // Everyone needs the client mod to stay online — Bedrock clients
            // have no mod, so they are kicked here like any mod-less player.
            // Only admins may play without it (chat commands only).
            if (
                player.isOnline &&
                !player.hasPermission("diawars.admin") &&
                !plugin.store.clientInfoStore.hasReported(player.uniqueId)
            ) {
                player.kick(
                    mm(
                        "<red>Du musst die Diawars-Client-Mod installiert haben, " +
                                "um zu spielen! Lade sie herunter und versuche es erneut.</red>"
                    )
                )
            }
        }, 200L)
    }

    @EventHandler
    fun onPlayerQuit(event: PlayerQuitEvent) = plugin.store.clientInfoStore.removeReported(event.player.uniqueId)
}