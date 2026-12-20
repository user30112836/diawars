package de.davidsw.diawars.commands

import de.davidsw.diawars.Diawars
import de.davidsw.diawars.managers.EventManager
import de.davidsw.diawars.stores.EventConfig
import de.davidsw.diawars.stores.EventGameRules
import de.davidsw.diawars.stores.EventPotionEffect
import de.davidsw.diawars.stores.EventState
import de.davidsw.diawars.util.DateTimeParser
import de.davidsw.diawars.util.MiniMessageHelper.escape
import de.davidsw.diawars.util.MiniMessageHelper.mm
import de.davidsw.diawars.util.PotionEffectParser
import org.bukkit.GameMode
import org.bukkit.command.Command
import org.bukkit.command.CommandExecutor
import org.bukkit.command.CommandSender
import org.bukkit.command.TabCompleter
import org.bukkit.entity.Player

class EventCommand(private val plugin: Diawars): CommandExecutor, TabCompleter {
    override fun onCommand(
        sender: CommandSender,
        command: Command,
        label: String,
        args: Array<out String>
    ): Boolean {
        if (sender !is Player) {
            sender.sendMessage("Dieser Befehl kann nur von Spielern ausgeführt werden!")
            return true
        }

        if (args.isEmpty()) {
            sendHelp(sender)
            return true
        }

        when (args[0].lowercase()) {
            "create" -> {
                if (args.size < 2) {
                    sender.sendMessage(mm("<red>Verwendung: /event create <name></red>"))
                    return true
                }
                respond(sender, plugin.eventManager.createEvent(sender, args.slice(1 until args.size).joinToString(" ")))
            }

            "resume" -> respond(sender, plugin.eventManager.resumeBuilding(sender, args.getOrNull(1)))

            "submit" -> respond(sender, plugin.eventManager.submitEvent(sender, args.getOrNull(1)))

            "withdraw" -> {
                if (args.size < 2) {
                    sender.sendMessage(mm("<red>Verwendung: /event withdraw <id></red>"))
                    return true
                }
                respond(sender, plugin.eventManager.withdrawSubmission(sender, args[1]))
            }

            "cancel" -> handleCancel(sender, args.getOrNull(1)?.equals("confirm", ignoreCase = true) == true)

            "leave" -> respond(sender, plugin.eventManager.leaveEvent(sender))

            "join" -> {
                if (args.size < 2) {
                    sender.sendMessage(mm("<red>Verwendung: /event join <id></red>"))
                    return true
                }
                respond(sender, plugin.eventManager.joinEvent(sender, args[1]))
            }

            "list" -> handleList(sender, args)

            "config" -> handleConfig(sender, args)

            else -> sendHelp(sender)
        }

        return true
    }

    /**
     * Event cancellation deletes the event and its world, so `/event cancel`
     * only asks first; `/event cancel confirm` really deletes. Java players
     * get a clickable run_command button, Bedrock players the typed command
     * (they cannot click chat links). Invalid requests keep answering like
     * before instead of asking for a pointless confirmation.
     */
    private fun handleCancel(sender: Player, confirmed: Boolean) {
        if (confirmed) {
            respond(sender, plugin.eventManager.cancelEvent(sender))
            return
        }
        val session = plugin.eventManager.getSession(sender.uniqueId)
        if (session == null || session.mode != EventManager.SessionMode.BUILD) {
            respond(sender, plugin.eventManager.cancelEvent(sender))
            return
        }

        val eventName = plugin.store.eventStore.getEvent(session.eventId)?.name ?: "?"
        sender.sendMessage(
            mm(
                """
                <yellow>Dein Event <gold>${escape(eventName)}</gold> wird abgebrochen!</yellow>
                <yellow>Die Event-Welt wird dabei endgültig gelöscht!</yellow>

                <gray>Wirklich fortfahren?</gray>
                """.trimIndent()
            )
        )
        sender.sendMessage(mm("<click:run_command:'/event cancel confirm'><gold>[Ja, endgültig löschen]</gold></click>"))
    }

    private fun handleList(sender: Player, args: Array<out String>) {
        val filter = args.getOrNull(1)?.lowercase()
        val state = when (filter) {
            "accepted" -> EventState.ACCEPTED
            "active", null -> EventState.ACTIVE
            else -> {
                sender.sendMessage(mm("<red>Verwendung: /event list <accepted|active></red>"))
                return
            }
        }

        val events = plugin.eventManager.listByState(state)
        if (events.isEmpty()) {
            sender.sendMessage(mm("<gray>Keine Events in diesem Status gefunden.</gray>"))
            return
        }

        val lines = mutableListOf("<gold>=== Events (${state.name}) ===</gold>")
        events.forEach { event ->
            val timeInfo = if (event.startTime > 0) {
                " <dark_gray>(${DateTimeParser.parseToString(event.startTime)} - ${DateTimeParser.parseToString(event.endTime)})</dark_gray>"
            } else ""
            lines += "<gray>- <yellow>${event.id}</yellow> <white>${escape(event.name)}</white>$timeInfo</gray>"
        }
        sender.sendMessage(mm(lines.joinToString("\n")))
    }

    private fun sendHelp(player: Player) {
        val lines = mutableListOf(
            "<gold>=== Event-Befehle ===</gold>",
            "<yellow>/event create <name></yellow><gray> - Neues Event erstellen</gray>",
            "<yellow>/event config <option></yellow><gray> - Event während des Bauens konfigurieren</gray>",
            "<yellow>/event resume [id]</yellow><gray> - Weiterbauen an einem deiner Events</gray>",
            "<yellow>/event submit [id|all]</yellow><gray> - Event(s) zur Prüfung einreichen</gray>",
            "<yellow>/event withdraw <id></yellow><gray> - Eingereichtes Event zurück in die Bearbeitung ziehen</gray>",
            "<yellow>/event cancel</yellow><gray> - Event abbrechen und löschen (Bestätigung nötig)</gray>",
            "<yellow>/event join <id></yellow><gray> - Aktivem Event beitreten</gray>",
            "<yellow>/event leave</yellow><gray> - Event verlassen</gray>",
            "<yellow>/event list <accepted|active></yellow><gray> - Events auflisten</gray>",
        )
        player.sendMessage(mm(lines.joinToString("\n")))
    }

    private fun handleConfig(player: Player, args: Array<out String>) {
        val session = plugin.eventManager.getSession(player.uniqueId)
        if (session == null || !plugin.eventManager.canEditEventConfig(player, session.eventId)) {
            player.sendMessage(mm("<red>Du kannst die Event-Konfiguration nur als Er\u00f6ffner w\u00e4hrend des Bauens oder als Organisator im laufenden Event \u00e4ndern!</red>"))
            return
        }

        val eventId = session.eventId
        val configStore = plugin.store.eventConfigStore

        if (args.size < 2) {
            sendConfigHelp(player)
            return
        }

        when (args[1].lowercase()) {
            "info" -> sendConfigInfo(player, configStore.getConfig(eventId))

            "gamemode" -> {
                val mode = args.getOrNull(2)?.uppercase()?.let { runCatching { GameMode.valueOf(it) }.getOrNull() }
                if (mode == null) {
                    player.sendMessage(mm("<red>Verwendung: /event config gamemode <survival|creative|adventure|spectator></red>"))
                    return
                }
                configStore.update(eventId) { it.copy(gameMode = mode) }
                if (session.mode == EventManager.SessionMode.PLAY) {
                    plugin.eventManager.applyLiveConfig(eventId)
                }
                player.sendMessage(mm("<green>✓ Spielmodus für Beitretende wurde auf <gold>${mode.name}</gold> gesetzt!</green>"))
            }

            "mygamemode" -> {
                val mode = args.getOrNull(2)?.uppercase()?.let { runCatching { GameMode.valueOf(it) }.getOrNull() }
                if (mode == null) {
                    player.sendMessage(mm("<red>Verwendung: /event config mygamemode <survival|creative|adventure|spectator></red>"))
                    return
                }
                respond(player, plugin.eventManager.setPersonalGamemode(player, mode))
            }

            "pvp" -> {
                val mode = when (args.getOrNull(2)?.lowercase()) {
                    "default", "standard" -> de.davidsw.diawars.stores.EventPvPMode.DEFAULT
                    "on", "an", "forced_on" -> de.davidsw.diawars.stores.EventPvPMode.FORCED_ON
                    "off", "aus", "forced_off" -> de.davidsw.diawars.stores.EventPvPMode.FORCED_OFF
                    else -> null
                }
                if (mode == null) {
                    player.sendMessage(mm("<red>Verwendung: /event config pvp <default|on|off></red>"))
                    return
                }
                configStore.update(eventId) { it.copy(pvpMode = mode) }
                val label = when (mode) {
                    de.davidsw.diawars.stores.EventPvPMode.DEFAULT -> "Standard (jeder nach eigenem Status)"
                    de.davidsw.diawars.stores.EventPvPMode.FORCED_ON -> "immer aktiv"
                    de.davidsw.diawars.stores.EventPvPMode.FORCED_OFF -> "immer aus"
                }
                player.sendMessage(mm("<green>✓ PvP-Modus wurde auf <gold>$label</gold> gesetzt!</green>"))
            }

            "spawn" -> {
                if (args.getOrNull(2).equals("clear", ignoreCase = true)) {
                    respond(player, plugin.eventManager.clearEventSpawn(player))
                } else {
                    respond(player, plugin.eventManager.setEventSpawn(player))
                }
            }

            "time" -> {
                when (args.getOrNull(2)?.lowercase()) {
                    "advance" -> {
                        configStore.update(eventId) { it.copy(advanceTime = true) }
                        player.sendMessage(mm("<green>✓ Die Tageszeit läuft jetzt normal weiter.</green>"))
                    }
                    "fixed" -> {
                        val ticks = args.getOrNull(3)?.toLongOrNull()
                        if (ticks == null || ticks !in 0..24000) {
                            player.sendMessage(mm("<red>Verwendung: /event config time fixed <0-24000></red>"))
                            return
                        }
                        configStore.update(eventId) { it.copy(advanceTime = false, fixedTime = ticks) }
                        player.sendMessage(mm("<green>✓ Die Tageszeit wurde fixiert auf <gold>$ticks</gold> Ticks.</green>"))
                    }
                    else -> player.sendMessage(mm("<red>Verwendung: /event config time <advance|fixed> [ticks]</red>"))
                }
            }

            "gamerule" -> {
                val key = args.getOrNull(2)?.lowercase()
                if (key == null || key !in EventGameRules.CONFIGURABLE.keys) {
                    player.sendMessage(mm("<red>Verwendung: /event config gamerule <${EventGameRules.CONFIGURABLE.keys.joinToString("|")}> <on|off></red>"))
                    return
                }
                val boolValue = when (args.getOrNull(3)?.lowercase()) {
                    "on", "true" -> true
                    "off", "false" -> false
                    else -> {
                        player.sendMessage(mm("<red>Verwendung: /event config gamerule $key <on|off></red>"))
                        return
                    }
                }
                configStore.update(eventId) { it.copy(gameRules = it.gameRules + (key to boolValue)) }
                player.sendMessage(mm("<green>✓ Gamerule <gold>$key</gold> wurde auf <gold>${if (boolValue) "an" else "aus"}</gold> gesetzt!</green>"))
            }

            "effect" -> handleEffectConfig(player, eventId, args)

            "inventory" -> handleInventoryConfig(player, eventId, args)

            else -> sendConfigHelp(player)
        }
    }

    private fun handleEffectConfig(player: Player, eventId: String, args: Array<out String>) {
        val configStore = plugin.store.eventConfigStore
        when (args.getOrNull(2)?.lowercase()) {
            "add" -> {
                val type = args.getOrNull(3)?.let { PotionEffectParser.parse(it) }
                if (type == null) {
                    player.sendMessage(mm("<red>Verwendung: /event config effect add <effekt> [level]</red>"))
                    return
                }
                // Same caps as the client menu: only configurable effects,
                // clamped to their per-effect maximum (no amplifier-255 abuse).
                val typeName = PotionEffectParser.name(type)
                val maxLevel = plugin.menuGuiManager.eventEffectMaxLevel(typeName)
                if (maxLevel == null) {
                    player.sendMessage(mm("<red>Dieser Effekt kann nicht konfiguriert werden. Nutze <yellow>/event config effect list</yellow> für die Liste.</red>"))
                    return
                }
                val amplifier = (args.getOrNull(4)?.toIntOrNull() ?: 1).coerceIn(1, maxLevel) - 1
                configStore.update(eventId) { config ->
                    val filtered = config.effects.filterNot { it.type == PotionEffectParser.name(type) }
                    config.copy(effects = filtered + EventPotionEffect(typeName, amplifier))
                }
                player.sendMessage(mm("<green>✓ Effekt <gold>$typeName ${amplifier + 1}</gold> hinzugefügt!</green>"))
            }
            "remove" -> {
                val type = args.getOrNull(3)?.let { PotionEffectParser.parse(it) }
                if (type == null) {
                    player.sendMessage(mm("<red>Verwendung: /event config effect remove <effekt></red>"))
                    return
                }
                configStore.update(eventId) { config -> config.copy(effects = config.effects.filterNot { it.type == PotionEffectParser.name(type) }) }
                player.sendMessage(mm("<green>✓ Effekt <gold>${PotionEffectParser.name(type)}</gold> entfernt!</green>"))
            }
            "list" -> {
                val effects = configStore.getConfig(eventId).effects
                if (effects.isEmpty()) {
                    player.sendMessage(mm("<gray>Keine Effekte konfiguriert.</gray>"))
                    return
                }
                val lines = mutableListOf("<gold>=== Konfigurierte Effekte ===</gold>")
                effects.forEach { lines += "<gray>- <white>${it.type}</white> <gray>Level</gray> <white>${it.amplifier + 1}</white>" }
                player.sendMessage(mm(lines.joinToString("\n")))
            }
            else -> player.sendMessage(mm("<red>Verwendung: /event config effect <add|remove|list></red>"))
        }
    }

    private fun handleInventoryConfig(player: Player, eventId: String, args: Array<out String>) {
        val configStore = plugin.store.eventConfigStore
        when (args.getOrNull(2)?.lowercase()) {
            "set" -> {
                configStore.update(eventId) {
                    it.copy(
                        startingInventory = player.inventory.storageContents.toList(),
                        startingArmor = player.inventory.armorContents.toList(),
                        startingOffHand = player.inventory.itemInOffHand.clone(),
                    )
                }
                player.sendMessage(mm("<green>✓ Dein aktuelles Inventar wurde als Start-Inventar für neue Beitretende gespeichert!</green>"))
            }
            "clear" -> {
                configStore.update(eventId) { it.copy(startingInventory = emptyList(), startingArmor = emptyList(), startingOffHand = null) }
                player.sendMessage(mm("<green>✓ Start-Inventar wurde zurückgesetzt (leer).</green>"))
            }
            else -> player.sendMessage(mm("<red>Verwendung: /event config inventory <set|clear></red>"))
        }
    }

    private fun sendConfigHelp(player: Player) {
        player.sendMessage(mm("""
            <gold>=== Event-Konfiguration ===</gold>
            <yellow>/event config info</yellow><gray> - Aktuelle Konfiguration anzeigen</gray>
            <yellow>/event config gamemode <modus></yellow><gray> - Spielmodus für Beitretende</gray>
            <yellow>/event config mygamemode <modus></yellow><gray> - Dein eigener Spielmodus hier</gray>
            <yellow>/event config pvp <default|on|off></yellow><gray> - PvP-Modus für alle Teilnehmenden</gray>
            <yellow>/event config spawn</yellow><gray> - Aktuelle Position als Spawn setzen</gray>
            <yellow>/event config spawn clear</yellow><gray> - Spawn zurücksetzen (Welt-Spawn)</gray>
            <yellow>/event config time advance</yellow><gray> - Tageszeit läuft normal</gray>
            <yellow>/event config time fixed <ticks></yellow><gray> - Tageszeit fixieren</gray>
            <yellow>/event config gamerule <regel> <on|off></yellow><gray> - Gamerule setzen</gray>
            <yellow>/event config effect add <effekt> [level]</yellow><gray> - Effekt hinzufügen</gray>
            <yellow>/event config effect remove <effekt></yellow><gray> - Effekt entfernen</gray>
            <yellow>/event config effect list</yellow><gray> - Konfigurierte Effekte anzeigen</gray>
            <yellow>/event config inventory set</yellow><gray> - Aktuelles Inventar als Start-Inventar speichern</gray>
            <yellow>/event config inventory clear</yellow><gray> - Start-Inventar zurücksetzen</gray>
        """.trimIndent()))
    }

    private fun sendConfigInfo(player: Player, config: EventConfig) {
        val pvpLabel = when (config.pvpMode) {
            de.davidsw.diawars.stores.EventPvPMode.DEFAULT -> "Standard"
            de.davidsw.diawars.stores.EventPvPMode.FORCED_ON -> "Immer an"
            de.davidsw.diawars.stores.EventPvPMode.FORCED_OFF -> "Immer aus"
        }
        val spawnLabel = config.spawnPoint?.let {
            "${it.x.toInt()}, ${it.y.toInt()}, ${it.z.toInt()}"
        } ?: "Welt-Spawn"
        val lines = mutableListOf(
            "<gold>=== Event-Konfiguration ===</gold>",
            "<gray>Spielmodus: <white>${config.gameMode.name}</white></gray>",
            "<gray>PvP: <white>$pvpLabel</white></gray>",
            "<gray>Spawn: <white>$spawnLabel</white></gray>",
            "<gray>Tageszeit: <white>${if (config.advanceTime) "Läuft normal" else "Fixiert auf ${config.fixedTime}"}</white></gray>",
        )
        EventGameRules.CONFIGURABLE.keys.forEach { key ->
            val value = config.gameRules[key] ?: EventGameRules.DEFAULTS[key] ?: true
            lines += "<gray>Gamerule <white>$key</white>: ${if (value) "<green>an</green>" else "<red>aus</red>"}</gray>"
        }
        lines += "<gray>Effekte: <white>${if (config.effects.isEmpty()) "Keine" else config.effects.joinToString(", ") { "${it.type} ${it.amplifier + 1}" }}</white></gray>"
        lines += "<gray>Start-Inventar: <white>${if (config.startingInventory.any { it != null }) "Konfiguriert" else "Standard (leer)"}</white></gray>"
        player.sendMessage(mm(lines.joinToString("\n")))
    }

    private fun respond(player: Player, result: EventManager.Result) {
        when (result) {
            is EventManager.Result.Success -> player.sendMessage(mm(result.message))
            is EventManager.Result.Error -> player.sendMessage(mm(result.message))
        }
    }

    override fun onTabComplete(
        sender: CommandSender,
        command: Command,
        alias: String,
        args: Array<out String>
    ): List<String> {
        if (args.size == 1) {
            val subs = mutableListOf("create", "resume", "submit", "withdraw", "cancel", "join", "leave", "list", "config")
            return subs.filter { it.startsWith(args[0].lowercase()) }
        }

        if (args.size == 2) {
            when (args[0].lowercase()) {
                "join" -> return plugin.eventManager.listByState(EventState.ACTIVE).map { it.id }
                    .filter { it.startsWith(args[1].lowercase()) }

                "resume" -> {
                    val player = sender as? Player ?: return emptyList()
                    return plugin.store.eventStore.getByCreator(player.uniqueId)
                        .filter { it.state == EventState.BUILDING }
                        .map { it.id }
                        .filter { it.startsWith(args[1].lowercase()) }
                }

                "submit" -> {
                    val player = sender as? Player ?: return emptyList()
                    val ids = plugin.store.eventStore.getByCreator(player.uniqueId)
                        .filter { it.state == EventState.BUILDING }
                        .map { it.id }
                    return (listOf("all") + ids).filter { it.startsWith(args[1].lowercase()) }
                }

                "withdraw" -> {
                    val player = sender as? Player ?: return emptyList()
                    return plugin.store.eventStore.getByCreator(player.uniqueId)
                        .filter { it.state == EventState.SUBMITTED }
                        .map { it.id }
                        .filter { it.startsWith(args[1].lowercase()) }
                }

                "list" -> {
                    return listOf("accepted", "active")
                        .filter { it.startsWith(args[1].lowercase()) }
                }

                "cancel" -> return listOf("confirm").filter { it.startsWith(args[1].lowercase()) }

                "config" -> return listOf("info", "gamemode", "mygamemode", "pvp", "spawn", "time", "gamerule", "effect", "inventory")
                    .filter { it.startsWith(args[1].lowercase()) }
            }
        }

        if (args.size == 3 && args[0].equals("config", true)) {
            return when (args[1].lowercase()) {
                "gamemode", "mygamemode" -> listOf("survival", "creative", "adventure", "spectator").filter { it.startsWith(args[2].lowercase()) }
                "pvp" -> listOf("default", "on", "off").filter { it.startsWith(args[2].lowercase()) }
                "spawn" -> listOf("clear").filter { it.startsWith(args[2].lowercase()) }
                "time" -> listOf("advance", "fixed").filter { it.startsWith(args[2].lowercase()) }
                "gamerule" -> EventGameRules.CONFIGURABLE.keys.filter { it.startsWith(args[2].lowercase()) }
                "effect" -> listOf("add", "remove", "list").filter { it.startsWith(args[2].lowercase()) }
                "inventory" -> listOf("set", "clear").filter { it.startsWith(args[2].lowercase()) }
                else -> emptyList()
            }
        }

        if (args.size == 4 && args[0].equals("config", true) && args[1].equals("gamerule", true)) {
            return listOf("on", "off").filter { it.startsWith(args[3].lowercase()) }
        }

        return emptyList()
    }
}