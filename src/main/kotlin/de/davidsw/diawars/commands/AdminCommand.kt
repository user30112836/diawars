package de.davidsw.diawars.commands

import de.davidsw.diawars.Diawars
import de.davidsw.diawars.managers.BugManager
import de.davidsw.diawars.managers.CountdownManager
import de.davidsw.diawars.managers.EventManager
import de.davidsw.diawars.managers.LeaderboardManager
import de.davidsw.diawars.managers.Team
import de.davidsw.diawars.stores.EventState
import de.davidsw.diawars.stores.LeaderboardCategory
import de.davidsw.diawars.stores.LeaderboardPeriod
import de.davidsw.diawars.util.DateTimeParser
import de.davidsw.diawars.util.MiniMessageHelper.escape
import de.davidsw.diawars.util.MiniMessageHelper.mm
import de.davidsw.diawars.util.ServerClock
import org.bukkit.Bukkit
import org.bukkit.OfflinePlayer
import org.bukkit.command.Command
import org.bukkit.command.CommandExecutor
import org.bukkit.command.CommandSender
import org.bukkit.command.TabCompleter
import org.bukkit.entity.Player

class AdminCommand(private val plugin: Diawars) : CommandExecutor, TabCompleter {
    override fun onCommand(sender: CommandSender, command: Command, label: String, args: Array<out String>): Boolean {
        if (!sender.hasPermission("diawars.admin")) {
            sender.sendMessage(mm("<red>Du hast keine Berechtigung für diesen Befehl!</red>"))
            return true
        }

        if (args.isEmpty()) {
            // Admin-mod admins get the client mod GUI here; everyone else keeps
            // the chat help (also the fallback for outdated/missing admin mod).
            if (sender is Player && plugin.adminGuiManager.openGui(sender)) {
                return true
            }
            sendHelp(sender)
            return true
        }

        when (args[0].lowercase()) {
            "reload" -> handleReload(sender)
            "inv" -> handleInv(sender, args.drop(1))
            "log" -> handleLog(sender, args.drop(1))
            "bug" -> handleBug(sender, args.drop(1))
            "report" -> handleReport(sender, args.drop(1))
            "mods" -> handleMods(sender, args.drop(1))
            "event" -> handleEvent(sender, args.drop(1))
            "pvp" -> handlePvp(sender, args.drop(1))
            "lobby" -> handleLobby(sender, args.drop(1))
            "countdown" -> handleCountdown(sender, args.drop(1))
            "war" -> handleWar(sender, args.drop(1))
            "leaderboard" -> handleLeaderboard(sender, args.drop(1))
            "msg" -> handleMsg(sender, args.drop(1))
            "image" -> handleImage(sender, args.drop(1))
            "team" -> handleTeam(sender, args.drop(1))
            "vault" -> handleVaultConfig(sender, args.drop(1))
            "config" -> handleConfig(sender, args.drop(1))
            "rules" -> handleRules(sender, args.drop(1))
            "playtime" -> handlePlaytime(sender, args.drop(1))
            "realtime" -> handleRealtime(sender, args.drop(1))
            else -> sendHelp(sender)
        }

        return true
    }

    // ------------------------------------------------------------------
    // reload
    // ------------------------------------------------------------------

    /**
     * Non-blocking player resolution: online players first, then the local
     * UserCache. Never triggers a (blocking) Mojang profile lookup like the
     * deprecated getOfflinePlayer(String) does. Returns null for unknown names.
     */
    private fun resolveKnownPlayer(name: String): OfflinePlayer? {
        Bukkit.getPlayerExact(name)?.let { return it }
        val cached = Bukkit.getOfflinePlayerIfCached(name) ?: return null
        if (!cached.hasPlayedBefore() && !cached.isOnline) return null
        return cached
    }

    private fun handleReload(sender: CommandSender) {
        try {
            plugin.reloadPluginConfigs()
            sender.sendMessage(mm("<green>✓ Konfiguration erfolgreich neu geladen!</green>"))
        } catch (e: Exception) {
            plugin.logger.severe("Failed to reload configs: ${e.message}")
            sender.sendMessage(mm("<red>Fehler beim Neuladen der Konfiguration! Siehe Konsole für Details.</red>"))
        }
    }

    // ------------------------------------------------------------------
    // inv (moved from /admininv)
    // ------------------------------------------------------------------

    private fun handleInv(sender: CommandSender, args: List<String>) {
        if (sender !is Player) {
            sender.sendMessage("Dieser Befehl kann nur von Spielern ausgeführt werden!")
            return
        }
        if (args.size < 2) {
            sendInvHelp(sender)
            return
        }

        val target = resolveKnownPlayer(args[1])
        if (target == null) {
            sender.sendMessage(mm("<red>Dieser Spieler ist unbekannt!</red>"))
            return
        }

        when (args[0].lowercase()) {
            "main" -> plugin.inventoryInspectManager.openMainInventory(sender, target)

            "event" -> {
                val eventId = args.getOrNull(2)
                if (eventId == null) {
                    sender.sendMessage(mm("<red>Verwendung: /admin inv event <spieler> <event-id></red>"))
                    return
                }
                plugin.inventoryInspectManager.openEventInventory(sender, target, eventId)
            }

            "enderchest" -> plugin.inventoryInspectManager.openEnderChest(sender, target, args.getOrNull(2))

            else -> sendInvHelp(sender)
        }
    }

    private fun sendInvHelp(player: Player) {
        player.sendMessage(
            mm(
                """
                <gold>=== Inventar-Inspektion ===</gold>
                <yellow>/admin inv main <spieler></yellow><gray> - Hauptinventar (Normalwelt)</gray>
                <yellow>/admin inv event <spieler> <event-id></yellow><gray> - Event-Inventar</gray>
                <yellow>/admin inv enderchest <spieler> [event-id]</yellow><gray> - Enderkiste</gray>
                """.trimIndent(),
            ),
        )
    }

    // ------------------------------------------------------------------
    // log (moved from /log)
    // ------------------------------------------------------------------

    private fun handleLog(sender: CommandSender, args: List<String>) {
        val limit = args.getOrNull(0)?.toIntOrNull()?.coerceIn(1, 100) ?: 15
        val entries = plugin.diamondLogManager.getRecentEntries(limit)

        if (entries.isEmpty()) {
            sender.sendMessage(mm("<gray>Es gibt heute noch keine Log-Einträge.</gray>"))
            return
        }

        val lines = mutableListOf("<gold>=== Diamond-Log (letzte ${entries.size}) ===</gold>")
        entries.forEach { lines += "<gray>$it</gray>" }
        sender.sendMessage(mm(lines.joinToString("\n")))
    }

    // ------------------------------------------------------------------
    // bug (moved from /bug list|resolve; /bug report stays player command)
    // ------------------------------------------------------------------

    private fun handleBug(sender: CommandSender, args: List<String>) {
        if (sender !is Player) {
            sender.sendMessage("Dieser Befehl kann nur von Spielern ausgeführt werden!")
            return
        }

        when (args.getOrNull(0)?.lowercase()) {
            "list" -> {
                plugin.store.bugStore.markRead(sender.uniqueId)
                sender.sendMessage(mm(plugin.bugManager.formatList().joinToString("\n")))
            }

            "resolve", "fix" -> {
                if (args.size < 2) {
                    sender.sendMessage(mm("<red>Verwendung: /admin bug resolve <id></red>"))
                    return
                }
                respondBug(sender, plugin.bugManager.resolveBug(args[1]))
            }

            "shot" -> {
                if (args.size < 2) {
                    sender.sendMessage(mm("<red>Verwendung: /admin bug shot <id></red>"))
                    return
                }
                respondBug(sender, plugin.bugManager.giveShotMap(sender, args[1]))
            }

            else -> sendBugHelp(sender)
        }
    }

    private fun respondBug(player: Player, result: BugManager.Result) {
        when (result) {
            is BugManager.Result.Success -> player.sendMessage(mm(result.message))
            is BugManager.Result.Error -> player.sendMessage(mm(result.message))
        }
    }

    private fun sendBugHelp(player: Player) {
        player.sendMessage(
            mm(
                """
                <gold>=== Bug-Administration ===</gold>
                <yellow>/admin bug list</yellow><gray> - Offene Bugs auflisten</gray>
                <yellow>/admin bug shot <id></yellow><gray> - Screenshot-Karte erhalten</gray>
                <yellow>/admin bug resolve <id></yellow><gray> - Bug als behoben markieren</gray>
                """.trimIndent(),
            ),
        )
    }

    // ------------------------------------------------------------------
    // report (player reports incl. screenshot attachments)
    // ------------------------------------------------------------------

    private fun handleReport(sender: CommandSender, args: List<String>) {
        if (sender !is Player) {
            sender.sendMessage("Dieser Befehl kann nur von Spielern ausgeführt werden!")
            return
        }

        when (args.getOrNull(0)?.lowercase()) {
            "list" -> {
                plugin.store.reportStore.markRead(sender.uniqueId)
                sender.sendMessage(mm(plugin.reportManager.formatList().joinToString("\n")))
            }

            "view" -> {
                if (args.size < 2) {
                    sender.sendMessage(mm("<red>Verwendung: /admin report view <id></red>"))
                    return
                }
                respondReport(sender, plugin.reportManager.formatView(args[1]))
            }

            "shot" -> {
                if (args.size < 2) {
                    sender.sendMessage(mm("<red>Verwendung: /admin report shot <id></red>"))
                    return
                }
                respondReport(sender, plugin.reportManager.giveShotMap(sender, args[1]))
            }

            "resolve", "close" -> {
                if (args.size < 2) {
                    sender.sendMessage(mm("<red>Verwendung: /admin report resolve <id></red>"))
                    return
                }
                respondReport(sender, plugin.reportManager.resolve(args[1]))
            }

            else -> sendReportHelp(sender)
        }
    }

    private fun respondReport(player: Player, result: de.davidsw.diawars.managers.ReportManager.Result) {
        when (result) {
            is de.davidsw.diawars.managers.ReportManager.Result.Success -> player.sendMessage(mm(result.message))
            is de.davidsw.diawars.managers.ReportManager.Result.Error -> player.sendMessage(mm(result.message))
        }
    }

    private fun sendReportHelp(player: Player) {
        player.sendMessage(
            mm(
                """
                <gold>=== Report-Administration ===</gold>
                <yellow>/admin report list</yellow><gray> - Offene Reports auflisten</gray>
                <yellow>/admin report view <id></yellow><gray> - Report-Details ansehen</gray>
                <yellow>/admin report shot <id></yellow><gray> - Screenshot-Karte erhalten</gray>
                <yellow>/admin report resolve <id></yellow><gray> - Report als behandelt markieren</gray>
                """.trimIndent(),
            ),
        )
    }

    // ------------------------------------------------------------------
    // mods (whitelist requests from the client-mod dialog)
    // ------------------------------------------------------------------

    private fun handleMods(sender: CommandSender, args: List<String>) {
        when (args.getOrNull(0)?.lowercase()) {
            "list" -> {
                if (sender is Player) plugin.store.modRequestStore.markRead(sender.uniqueId)
                sender.sendMessage(mm(plugin.modWhitelistManager.formatRequestList().joinToString("\n")))
            }

            "resolve", "close" -> {
                if (args.size < 2) {
                    sender.sendMessage(mm("<red>Verwendung: /admin mods resolve <id></red>"))
                    return
                }
                respondMods(sender, plugin.modWhitelistManager.resolveRequest(args[1]))
            }

            "whitelist" -> handleModWhitelist(sender, args.drop(1))

            else -> sendModsHelp(sender)
        }
    }

    private fun handleRules(sender: CommandSender, args: List<String>) {
        val manager = plugin.rulesManager
        when (args.getOrNull(0)?.lowercase()) {
            null, "list" -> sender.sendMessage(mm(manager.formatAdminList().joinToString("\n")))
            "add" -> {
                val text = args.drop(1).joinToString(" ")
                if (text.isBlank()) {
                    sender.sendMessage(mm("<red>Verwendung: /admin rules add <name> [| erklärung]</red>"))
                    return
                }
                sender.sendMessage(mm(manager.addRule(text)))
            }
            "addsub" -> {
                val label = args.getOrNull(1)
                val text = args.drop(2).joinToString(" ")
                if (label == null || text.isBlank()) {
                    sender.sendMessage(mm("<red>Verwendung: /admin rules addsub <§nr> [name |] <text></red>"))
                    return
                }
                sender.sendMessage(mm(manager.addSubRule(label, text)))
            }
            "setname" -> {
                val label = args.getOrNull(1)
                val text = args.drop(2).joinToString(" ")
                if (label == null || text.isBlank()) {
                    sender.sendMessage(mm("<red>Verwendung: /admin rules setname <§label> <name> (\"-\" = löschen)</red>"))
                    return
                }
                sender.sendMessage(mm(manager.setName(label, text)))
            }
            "settext" -> {
                val label = args.getOrNull(1)
                val text = args.drop(2).joinToString(" ")
                if (label == null || text.isBlank()) {
                    sender.sendMessage(mm("<red>Verwendung: /admin rules settext <§label> <text> (\"-\" = löschen, \\n = Zeilenumbruch)</red>"))
                    return
                }
                sender.sendMessage(mm(manager.setText(label, text)))
            }
            "remove" -> {
                val label = args.getOrNull(1)
                if (label == null) {
                    sender.sendMessage(mm("<red>Verwendung: /admin rules remove <§label></red>"))
                    return
                }
                sender.sendMessage(mm(manager.removeByLabel(label)))
            }
            "title" -> {
                val text = args.drop(1).joinToString(" ")
                if (text.isBlank()) {
                    sender.sendMessage(mm("<red>Verwendung: /admin rules title <titel></red>"))
                    return
                }
                sender.sendMessage(mm(manager.setTitle(text)))
            }
            else -> sendRulesHelp(sender)
        }
    }

    private fun sendRulesHelp(sender: CommandSender) {
        sender.sendMessage(
            mm(
                """
                <gold>=== Serverregeln-Administration (rules.yml) ===</gold>
                <yellow>/admin rules list</yellow><gray> - Regeln mit §-Nummern anzeigen</gray>
                <yellow>/admin rules add <name> [| erklärung]</yellow><gray> - Neue Hauptregel (§n) anhängen</gray>
                <yellow>/admin rules addsub <§nr> [name |] <text></yellow><gray> - Unterregel (§n.m) zu einer Hauptregel hinzufügen</gray>
                <yellow>/admin rules setname <§label> <name></yellow><gray> - Überschrift ändern ("-" = löschen)</gray>
                <yellow>/admin rules settext <§label> <text></yellow><gray> - Erklärung/Text ändern ("-" = löschen, \n = Zeilenumbruch)</gray>
                <yellow>/admin rules remove <§label></yellow><gray> - Regel (§1, inkl. Unterregeln) oder Unterregel (§1.1) löschen</gray>
                <yellow>/admin rules title <titel></yellow><gray> - Titel setzen</gray>
                """.trimIndent(),
            ),
        )
    }

    private fun respondMods(sender: CommandSender, result: de.davidsw.diawars.managers.ModWhitelistManager.Result) {
        when (result) {
            is de.davidsw.diawars.managers.ModWhitelistManager.Result.Success -> sender.sendMessage(mm(result.message))
            is de.davidsw.diawars.managers.ModWhitelistManager.Result.Error -> sender.sendMessage(mm(result.message))
        }
    }

    private fun sendModsHelp(sender: CommandSender) {
        sender.sendMessage(
            mm(
                """
                <gold>=== Mod-Anfrage-Administration ===</gold>
                <yellow>/admin mods list</yellow><gray> - Offene Mod-Anfragen auflisten</gray>
                <yellow>/admin mods resolve <id></yellow><gray> - Anfrage als behandelt markieren</gray>
                <yellow>/admin mods whitelist list|add|addinstalled|installed|label|remove|library</yellow><gray> - Whitelist verwalten (addinstalled/label aus der eigenen Installation)</gray>
                """.trimIndent(),
            ),
        )
    }

    // ------------------------------------------------------------------
    // event (admin parts moved from /event; player parts stay in /event)
    // ------------------------------------------------------------------

    private fun handleEvent(sender: CommandSender, args: List<String>) {
        if (sender !is Player) {
            sender.sendMessage("Dieser Befehl kann nur von Spielern ausgeführt werden!")
            return
        }

        if (args.isEmpty()) {
            sendEventHelp(sender)
            return
        }

        when (args[0].lowercase()) {
            "review" -> {
                if (args.size < 2) {
                    sender.sendMessage(mm("<red>Verwendung: /admin event review <id></red>"))
                    return
                }
                respondEvent(sender, plugin.eventManager.reviewEvent(sender, args[1]))
            }

            "accept" -> {
                if (args.size < 4) {
                    sender.sendMessage(mm("<red>Verwendung: /admin event accept <id> <start> <ende></red>"))
                    return
                }
                val startEpoch = DateTimeParser.parseToEpochSeconds(args[2])
                val endEpoch = DateTimeParser.parseToEpochSeconds(args[3])
                if (startEpoch == null || endEpoch == null) {
                    sender.sendMessage(mm("<red>Ungültiges Datum/Uhrzeit! Format: ${DateTimeParser.FORMAT_HINT} (z.B. 10.07.2026-18:00)</red>"))
                    return
                }
                respondEvent(sender, plugin.eventManager.acceptEvent(args[1], startEpoch, endEpoch))
            }

            "reject" -> {
                if (args.size < 3) {
                    sender.sendMessage(mm("<red>Verwendung: /admin event reject <id> <grund></red>"))
                    return
                }
                respondEvent(sender, plugin.eventManager.rejectEvent(args[1], args.drop(2).joinToString(" ")))
            }

            "stop" -> {
                if (args.size < 2) {
                    sender.sendMessage(mm("<red>Verwendung: /admin event stop <id></red>"))
                    return
                }
                respondEvent(sender, plugin.eventManager.adminStopEvent(args[1]))
            }

            "set" -> {
                if (args.size < 3) {
                    sender.sendMessage(mm("<red>Verwendung: /admin event set <id> <building|accepted> [start] [ende]</red>"))
                    return
                }
                when (args[2].lowercase()) {
                    "building" -> respondEvent(sender, plugin.eventManager.adminSetState(args[1], building = true, 0L, 0L))
                    "accepted" -> {
                        if (args.size < 5) {
                            sender.sendMessage(mm("<red>Verwendung: /admin event set <id> accepted <start> <ende></red>"))
                            return
                        }
                        val startEpoch = DateTimeParser.parseToEpochSeconds(args[3])
                        val endEpoch = DateTimeParser.parseToEpochSeconds(args[4])
                        if (startEpoch == null || endEpoch == null) {
                            sender.sendMessage(mm("<red>Ungültiges Datum/Uhrzeit! Format: ${DateTimeParser.FORMAT_HINT} (z.B. 10.07.2026-18:00)</red>"))
                            return
                        }
                        respondEvent(sender, plugin.eventManager.adminSetState(args[1], building = false, startEpoch, endEpoch))
                    }
                    else -> sender.sendMessage(mm("<red>Verwendung: /admin event set <id> <building|accepted> [start] [ende]</red>"))
                }
            }

            "reward" -> {
                if (args.size < 3) {
                    sender.sendMessage(mm("<red>Verwendung: /admin event reward <spieler> <anzahl></red>"))
                    return
                }
                val amount = args[2].toIntOrNull()
                if (amount == null || amount <= 0) {
                    sender.sendMessage(mm("<red>Die Anzahl der Diamanten muss positiv sein!</red>"))
                    return
                }
                val target = resolveKnownPlayer(args[1])
                if (target == null) {
                    sender.sendMessage(mm("<red>Dieser Spieler ist unbekannt!</red>"))
                    return
                }

                plugin.rewardManager.grantDiamondReward(target.uniqueId, amount)

                val targetName = target.name
                sender.sendMessage(mm("<green>✓ <gold>$amount Diamant(en)</gold> wurden an <gold>$targetName</gold> vergeben!</green>"))
            }

            "list" -> handleEventList(sender, args.drop(1))

            else -> sendEventHelp(sender)
        }
    }

    private fun handleEventList(sender: Player, args: List<String>) {
        val filter = args.getOrNull(0)?.lowercase()
        if (filter == "past" || filter == "ended") {
            val past = plugin.eventManager.listPastEvents()
            if (past.isEmpty()) {
                sender.sendMessage(mm("<gray>Keine Events in diesem Status gefunden.</gray>"))
                return
            }
            val lines = mutableListOf("<gold>=== Events (VERGANGEN) ===</gold>")
            past.forEach { event ->
                val timeInfo = if (event.endTime > 0) {
                    " <dark_gray>(beendet: ${DateTimeParser.parseToString(event.endTime)})</dark_gray>"
                } else {
                    ""
                }
                lines += "<gray>- <yellow>${event.id}</yellow> <white>${escape(event.name)}</white>$timeInfo</gray>"
            }
            sender.sendMessage(mm(lines.joinToString("\n")))
            return
        }
        val state = when (filter) {
            "pending" -> EventState.SUBMITTED
            "accepted" -> EventState.ACCEPTED
            "active", null -> EventState.ACTIVE
            else -> {
                sender.sendMessage(mm("<red>Verwendung: /admin event list <pending|accepted|active|past></red>"))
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
            } else {
                ""
            }
            lines += "<gray>- <yellow>${event.id}</yellow> <white>${escape(event.name)}</white>$timeInfo</gray>"
        }
        sender.sendMessage(mm(lines.joinToString("\n")))
    }

    private fun respondEvent(player: Player, result: EventManager.Result) {
        when (result) {
            is EventManager.Result.Success -> player.sendMessage(mm(result.message))
            is EventManager.Result.Error -> player.sendMessage(mm(result.message))
        }
    }

    private fun sendEventHelp(player: Player) {
        player.sendMessage(
            mm(
                """
                <gold>=== Event-Administration ===</gold>
                <yellow>/admin event review <id></yellow><gray> - Eingereichtes Event prüfen</gray>
                <yellow>/admin event accept <id> <start> <ende></yellow><gray> - Event annehmen (Format: ${DateTimeParser.FORMAT_HINT})</gray>
                <yellow>/admin event reject <id> <grund></yellow><gray> - Event ablehnen</gray>
                <yellow>/admin event stop <id></yellow><gray> - Aktives Event stoppen und zur Prüfung zurücksetzen</gray>
                <yellow>/admin event set <id> <building|accepted> [start] [ende]</yellow><gray> - Zustand zurücksetzen (Format: ${DateTimeParser.FORMAT_HINT})</gray>
                <yellow>/admin event reward <spieler> <anzahl></yellow><gray> - Diamanten an Spieler vergeben</gray>
                <yellow>/admin event list <pending|accepted|active|past></yellow><gray> - Events auflisten</gray>
                """.trimIndent(),
            ),
        )
    }

    // ------------------------------------------------------------------
    // pvp (moved from /pvp admin)
    // ------------------------------------------------------------------

    private fun handlePvp(sender: CommandSender, args: List<String>) {
        if (sender !is Player) {
            sender.sendMessage("Dieser Befehl kann nur von Spielern ausgeführt werden!")
            return
        }

        if (args.size < 2) {
            sender.sendMessage(
                mm(
                    """
                    <gold>=== PvP Admin ===</gold>
                    <gray>/admin pvp <spieler|all> on</gray>
                    <gray>/admin pvp <spieler|all> off</gray>
                    """.trimIndent(),
                ),
            )
            return
        }

        val targetArg = args[0]
        val status = when (args[1].lowercase()) {
            "on", "enable" -> true
            "off", "disable" -> false
            else -> {
                sender.sendMessage(mm("<red>Verwende 'on' oder 'off'</red>"))
                return
            }
        }

        val manager = plugin.pvpManager
        val store = plugin.store.pvpStatusStore

        if (targetArg.equals("all", ignoreCase = true)) {
            var count = 0
            plugin.server.onlinePlayers.forEach { online ->
                plugin.messageManager.sendOrQueue(
                    online,
                    "<yellow>Dein PvP Status wurde von einem Admin geändert!</yellow>",
                    true,
                )
                manager.cancelToggle(online.uniqueId)
                store.applyPvPStatus(online.uniqueId, status)
                count++
            }
            sender.sendMessage(mm("<green>✓ PvP wurde für <gold>$count</gold> Spieler ${if (status) "aktiviert" else "deaktiviert"}!</green>"))
            return
        }

        val target = plugin.server.getPlayer(targetArg)
        if (target == null) {
            sender.sendMessage(mm("<red>Spieler nicht gefunden oder offline!</red>"))
            return
        }

        plugin.messageManager.sendOrQueue(
            target,
            "<yellow>Dein PvP Status wurde von einem Admin geändert!</yellow>",
            true,
        )
        manager.cancelToggle(target.uniqueId)
        store.applyPvPStatus(target.uniqueId, status)
        sender.sendMessage(mm("<green>✓ PvP von <gold>${target.name}</gold> wurde ${if (status) "aktiviert" else "deaktiviert"}!</green>"))
    }

    // ------------------------------------------------------------------
    // lobby lock
    // ------------------------------------------------------------------

    private fun handleLobby(sender: CommandSender, args: List<String>) {
        val countdown = plugin.countdownManager
        when (args.getOrNull(0)?.lowercase()) {
            "lock" -> {
                if (plugin.lobbyManager.manualLocked) {
                    sender.sendMessage(mm("<yellow>Die Lobby ist bereits manuell gesperrt!</yellow>"))
                    return
                }
                plugin.lobbyManager.manualLocked = true
                sender.sendMessage(mm("<green>✓ Die Lobby wurde gesperrt! Spieler können sie nicht mehr verlassen.</green>"))
                if (!countdown.isRunning()) {
                    Bukkit.broadcast(mm("<red><bold>Die Lobby wurde von einem Admin gesperrt! Ihr könnt sie vorerst nicht verlassen.</bold></red>"))
                }
            }

            "unlock" -> {
                if (!plugin.lobbyManager.manualLocked) {
                    if (countdown.isRunning()) {
                        val remaining = CountdownManager.formatRemaining(countdown.remainingSeconds())
                        sender.sendMessage(
                            mm("<yellow>Es liegt keine manuelle Sperre vor. Die Lobby bleibt durch den laufenden Serverstart-Countdown (noch <yellow>$remaining</yellow>) gesperrt.</yellow>"),
                        )
                    } else {
                        sender.sendMessage(mm("<yellow>Die Lobby ist derzeit nicht gesperrt!</yellow>"))
                    }
                    return
                }
                plugin.lobbyManager.manualLocked = false
                sender.sendMessage(mm("<green>✓ Die manuelle Lobby-Sperre wurde aufgehoben!</green>"))
                if (countdown.isRunning()) {
                    val remaining = CountdownManager.formatRemaining(countdown.remainingSeconds())
                    sender.sendMessage(
                        mm("<yellow>Die Lobby bleibt durch den laufenden Serverstart-Countdown (noch <yellow>$remaining</yellow>) gesperrt.</yellow>"),
                    )
                } else {
                    Bukkit.broadcast(mm("<green>Die Lobby wurde wieder freigegeben!</green>"))
                }
            }

            "spawn" -> {
                val p = sender as? org.bukkit.entity.Player
                    ?: run { sender.sendMessage(mm("<red>Nur als Spieler moeglich.</red>")); return }
                plugin.lobbyManager.setSpawnToLocation(p.location)
                sender.sendMessage(mm("<green>OK Lobby-Spawn auf deine Position gesetzt.</green>"))
            }

            "status" -> {
                val state = if (plugin.lobbyManager.locked) "<red>gesperrt</red>" else "<green>offen</green>"
                val manual = if (plugin.lobbyManager.manualLocked) "<red>aktiv</red>" else "<green>inaktiv</green>"
                val count = plugin.lobbyManager.lobbyPlayerCount()
                val lines = mutableListOf(
                    "<gray>Lobby-Status: $state <dark_gray>($count Spieler in der Lobby)</dark_gray></gray>",
                    "<gray>Manuelle Sperre: $manual</gray>",
                )
                val target = countdown.targetEpochSeconds()
                if (countdown.isRunning() && target != null) {
                    val remaining = CountdownManager.formatRemaining(countdown.remainingSeconds())
                    lines += "<gray>Serverstart-Countdown: <yellow>$remaining</yellow> <dark_gray>(Ziel: ${countdown.formatTargetTime(target)})</dark_gray></gray>"
                }
                lines.forEach { sender.sendMessage(mm(it)) }
            }

            else -> sendLobbyHelp(sender)
        }
    }

    // ------------------------------------------------------------------
    // server-start countdown
    // ------------------------------------------------------------------

    private fun handleCountdown(sender: CommandSender, args: List<String>) {
        val countdown = plugin.countdownManager
        when (args.getOrNull(0)?.lowercase()) {
            "start" -> {
                if (plugin.warManager.isActivePhase()) {
                    sender.sendMessage(mm("<red>Während einer Kriegszeit kann kein Serverstart-Countdown gestartet werden.</red>"))
                    return
                }
                val durationArg = args.getOrNull(1)
                val duration = if (durationArg != null) {
                    CountdownManager.parseDurationSeconds(durationArg)
                } else {
                    plugin.config.getInt("countdown.default-seconds", 600).toLong()
                        .takeIf { it in 1..CountdownManager.MAX_DURATION_SECONDS }
                }
                if (duration == null) {
                    sender.sendMessage(
                        mm(
                            "<red>Ungültige Dauer${durationArg?.let { " '<yellow>${escape(it)}</yellow>'" } ?: ""}!</red> " +
                                "<gray>Erlaubt sind z. B. <yellow>45s</yellow>, <yellow>10m</yellow> oder <yellow>2h</yellow> " +
                                "(ohne Einheit zählen Sekunden, maximal 30 Tage). Ohne Angabe gilt der Config-Wert " +
                                "<yellow>countdown.default-seconds</yellow>.</gray>",
                        ),
                    )
                    return
                }
                if (countdown.isRunning()) {
                    val remaining = CountdownManager.formatRemaining(countdown.remainingSeconds())
                    sender.sendMessage(
                        mm("<red>Es läuft bereits ein Serverstart-Countdown (noch <yellow>$remaining</yellow>)!</red> " +
                            "<gray>Breche ihn zuerst mit <yellow>/admin countdown cancel</yellow> ab.</gray>"),
                    )
                    return
                }
                if (countdown.start(duration, sender.name)) {
                    sender.sendMessage(
                        mm("<green>✓ Serverstart-Countdown gestartet: Start in <yellow>${CountdownManager.formatRemaining(duration)}</yellow>.</green>"),
                    )
                }
            }

            "at" -> {
                if (plugin.warManager.isActivePhase()) {
                    sender.sendMessage(mm("<red>Während einer Kriegszeit kann kein Serverstart-Countdown gestartet werden.</red>"))
                    return
                }
                if (countdown.isRunning()) {
                    val remaining = CountdownManager.formatRemaining(countdown.remainingSeconds())
                    sender.sendMessage(
                        mm("<red>Es läuft bereits ein Serverstart-Countdown (noch <yellow>$remaining</yellow>)!</red> " +
                            "<gray>Breche ihn zuerst mit <yellow>/admin countdown cancel</yellow> ab.</gray>"),
                    )
                    return
                }
                val whenArg = args.getOrNull(1)
                val target = whenArg?.let { DateTimeParser.parseToEpochSeconds(it) }
                if (target == null) {
                    sender.sendMessage(
                        mm(
                            "<red>Ungültige Uhrzeit${whenArg?.let { " '<yellow>${escape(it)}</yellow>'" } ?: ""}!</red> " +
                                "<gray>Erwartet wird <yellow>${DateTimeParser.FORMAT_HINT}</yellow> (z. B. <yellow>12.12.2026-18:00</yellow>).</gray>",
                        ),
                    )
                    return
                }
                val duration = target - System.currentTimeMillis() / 1000
                if (duration <= 0) {
                    sender.sendMessage(mm("<red>Die Startzeit liegt in der Vergangenheit!</red>"))
                    return
                }
                if (duration > CountdownManager.MAX_DURATION_SECONDS) {
                    sender.sendMessage(mm("<red>Die Startzeit liegt mehr als 30 Tage in der Zukunft!</red>"))
                    return
                }
                if (countdown.startAt(target, sender.name)) {
                    sender.sendMessage(
                        mm(
                            "<green>✓ Serverstart-Countdown gestartet: Start am <yellow>${countdown.formatTargetTime(target)}</yellow> " +
                                "(in <yellow>${CountdownManager.formatRemaining(duration)}</yellow>).</green>",
                        ),
                    )
                }
            }

            "cancel", "stop" -> {
                if (!countdown.isRunning()) {
                    sender.sendMessage(mm("<yellow>Es läuft aktuell kein Serverstart-Countdown!</yellow>"))
                    return
                }
                countdown.cancel()
                sender.sendMessage(mm("<green>✓ Serverstart-Countdown abgebrochen. Die Lobby ist wieder geöffnet!</green>"))
            }

            "status" -> {
                val target = countdown.targetEpochSeconds()
                if (!countdown.isRunning() || target == null) {
                    sender.sendMessage(mm("<gray>Aktuell läuft kein Serverstart-Countdown.</gray>"))
                    return
                }
                val remaining = CountdownManager.formatRemaining(countdown.remainingSeconds())
                val startedBy = countdown.startedBy()?.let { " von <white>${escape(it)}</white>" } ?: ""
                sender.sendMessage(
                    mm(
                        "<gold>Serverstart-Countdown:</gold> <yellow>$remaining</yellow> " +
                            "<gray>(Ziel: ${countdown.formatTargetTime(target)}, gestartet$startedBy)</gray>",
                    ),
                )
            }

            else -> sendCountdownHelp(sender)
        }
    }

    private fun sendCountdownHelp(sender: CommandSender) {
        sender.sendMessage(
            mm(
                """
                <gold>=== Serverstart-Countdown ===</gold>
                <yellow>/admin countdown start [dauer]</yellow><gray> - Countdown starten (z. B. 45s, 10m, 2h; ohne Einheit Sekunden, ohne Angabe Config-Standard). Spieler werden in die Lobby gesperrt, bis der Countdown endet.</gray>
                <yellow>/admin countdown at <zeit></yellow><gray> - Countdown auf eine feste Startzeit setzen (TT.MM.JJJJ-HH:mm, z. B. 12.12.2026-18:00)</gray>
                <yellow>/admin countdown cancel</yellow><gray> - Countdown abbrechen (Lobby wird wieder geöffnet, kein Start)</gray>
                <yellow>/admin countdown status</yellow><gray> - Verbleibende Zeit und Zielzeit anzeigen</gray>
                """.trimIndent(),
            ),
        )
    }

    // ------------------------------------------------------------------
    // war mode (Kriegszeit)
    // ------------------------------------------------------------------

    private fun handleWar(sender: CommandSender, args: List<String>) {
        val war = plugin.warManager
        fun reply(error: String?) {
            if (error != null) sender.sendMessage(mm(error))
        }
        when (args.getOrNull(0)?.lowercase()) {
            "start" -> {
                val durationArg = args.getOrNull(1)
                val duration = if (durationArg != null) {
                    CountdownManager.parseDurationSeconds(durationArg)
                } else {
                    plugin.config.getInt("war.manual-duration-seconds", 3600).toLong()
                        .takeIf { it in 1..CountdownManager.MAX_DURATION_SECONDS }
                }
                if (duration == null) {
                    sender.sendMessage(mm("<red>Ungültige Dauer${durationArg?.let { " '<yellow>${escape(it)}</yellow>'" } ?: ""}!</red> <gray>Erlaubt sind z. B. <yellow>45s</yellow>, <yellow>10m</yellow> oder <yellow>2h</yellow>.</gray>"))
                    return
                }
                val error = war.startManual(duration, sender.name)
                reply(error)
                if (error == null) {
                    sender.sendMessage(mm("<green>✓ ${war.displayName()}: Vorbereitung gestartet (Dauer ${CountdownManager.formatRemaining(duration)} nach der Sicherungsphase).</green>"))
                }
            }
            "skip" -> {
                val error = war.skipPhase()
                reply(error)
                if (error == null) sender.sendMessage(mm("<green>✓ Phase übersprungen.</green>"))
            }
            "stop" -> {
                val error = war.stop()
                reply(error)
                if (error == null) sender.sendMessage(mm("<green>✓ Kriegszeit wird beendet, Welt wird zurückgesetzt und die Belohnung verteilt.</green>"))
            }
            "abort", "cancel" -> {
                val error = war.abort()
                reply(error)
                if (error == null) sender.sendMessage(mm("<green>✓ Kriegszeit wird abgebrochen (Welt-Restore ohne Belohnung).</green>"))
            }
            "retry" -> {
                val error = war.retry()
                reply(error)
                if (error == null) sender.sendMessage(mm("<green>✓ Finish wird erneut versucht.</green>"))
            }
            "spot" -> {
                val player = sender as? Player
                    ?: run { sender.sendMessage(mm("<red>Nur als Spieler möglich.</red>")); return }
                if (!plugin.lobbyManager.isLobbyWorld(player.world.name)) {
                    sender.sendMessage(mm("<red>Der Belohnungs-Spot muss in der Lobby gesetzt werden.</red>"))
                    return
                }
                if (war.setRewardSpot(player.location)) {
                    sender.sendMessage(mm("<green>✓ Belohnungs-Spot der Kriegszeit auf deine Position gesetzt.</green>"))
                } else {
                    sender.sendMessage(mm("<red>Spot konnte nicht gespeichert werden.</red>"))
                }
            }
            "inspect" -> {
                val player = sender as? Player
                    ?: run { sender.sendMessage(mm("<red>Nur als Spieler möglich.</red>")); return }
                val runId = args.getOrNull(1)
                    ?: run { sender.sendMessage(mm("<red>Verwendung: /admin war inspect &lt;run-id&gt;</red>")); return }
                war.inspect(player, runId)?.let { sender.sendMessage(mm(it)) }
            }
            "leave" -> {
                val player = sender as? Player
                    ?: run { sender.sendMessage(mm("<red>Nur als Spieler möglich.</red>")); return }
                if (!war.leaveInspect(player)) {
                    sender.sendMessage(mm("<yellow>Du siehst dir aktuell kein Kriegszeit-Archiv an.</yellow>"))
                }
            }
            "list" -> {
                war.listLines(args.getOrNull(1)?.toIntOrNull() ?: 10).forEach { sender.sendMessage(mm(it)) }
            }
            "worlds" -> {
                war.listArchiveWorldLines().forEach { sender.sendMessage(mm(it)) }
            }
            "delete" -> {
                val target = args.getOrNull(1)
                    ?: run { sender.sendMessage(mm("<red>Verwendung: /admin war delete &lt;run-id|all&gt;</red>")); return }
                war.deleteWarArchives(target).forEach { sender.sendMessage(mm(it)) }
            }
            "status", null -> {
                war.statusLines().forEach { sender.sendMessage(mm(it)) }
            }
            else -> sendWarHelp(sender)
        }
    }

    private fun sendWarHelp(sender: CommandSender) {
        sender.sendMessage(
            mm(
                """
                <gold>=== Kriegszeit ===</gold>
                <yellow>/admin war start [dauer]</yellow><gray> - Kriegszeit sofort starten (Vorbereitung + Sicherung, dann Dauer)</gray>
                <yellow>/admin war skip</yellow><gray> - Aktuelle Phase überspringen (Vorwarnung/Vorbereitung/Kriegszeit)</gray>
                <yellow>/admin war stop</yellow><gray> - Kriegszeit regulär beenden (Restore + Belohnung)</gray>
                <yellow>/admin war abort|cancel</yellow><gray> - Abbrechen: Welt-Restore ohne Belohnung</gray>
                <yellow>/admin war retry</yellow><gray> - Fehlgeschlagenes Zurücksetzen erneut versuchen</gray>
                <yellow>/admin war status</yellow><gray> - Zeitfenster, Phase, Bilanzen und Archive anzeigen</gray>
                <yellow>/admin war list [anzahl]</yellow><gray> - Frühere Runs auflisten</gray>
                <yellow>/admin war worlds</yellow><gray> - Archivierte Kriegszeit-Welten auf der Platte auflisten (mit Größe)</gray>
                <yellow>/admin war delete &lt;run-id|all&gt;</yellow><gray> - Archiv-Welten eines Runs (oder alle) löschen und Speicher freigeben</gray>
                <yellow>/admin war spot</yellow><gray> - Belohnungs-Spot in der Lobby auf deine Position setzen</gray>
                <yellow>/admin war inspect &lt;run-id&gt;</yellow><gray> - Archiv-Welt einer beendeten Kriegszeit im Spectator-Modus ansehen</gray>
                <yellow>/admin war leave</yellow><gray> - Archiv-Ansicht beenden</gray>
                <gray>Zeitfenster werden in der config.yml unter <yellow>war.windows</yellow> konfiguriert.</gray>
                """.trimIndent(),
            ),
        )
    }

    // ------------------------------------------------------------------
    // leaderboards (Bestenlisten)
    // ------------------------------------------------------------------

    private fun handleLeaderboard(sender: CommandSender, args: List<String>) {
        val manager = plugin.leaderboardManager

        fun categoriesArg(arg: String?): List<LeaderboardCategory>? = when {
            arg == null || arg.equals("all", true) -> LeaderboardCategory.entries
            else -> LeaderboardCategory.fromInput(arg)?.let { listOf(it) }
        }

        fun amountArg(arg: String?): Int? =
            arg?.toIntOrNull()?.takeIf { it in 0..100_000 }

        when (args.getOrNull(0)?.lowercase()) {
            "status" -> {
                val lines = buildString {
                    for (period in LeaderboardPeriod.entries) {
                        val start = manager.currentPeriodStart(period)
                        val stopped = LeaderboardCategory.entries
                            .filter { !manager.isRunning(period, start, it) }
                            .joinToString(", ") { it.label }
                        append("<yellow>${period.label}</yellow><gray> (${escape(manager.periodLabel(period, start))})</gray>")
                        append(" <gray>– Frist:</gray> <white>${escape(manager.deadlineLabel(period, start))}</white>")
                        if (stopped.isNotEmpty()) {
                            append(" <red>(beendet: $stopped – keine Preise)</red>")
                        }
                        append("\n")
                    }
                }
                sender.sendMessage(mm("<gold>=== Bestenlisten-Status ===</gold>\n$lines"))
            }

            "prizes" -> {
                val category = args.getOrNull(1)?.let { LeaderboardCategory.fromInput(it) }
                val period = args.getOrNull(2)?.let { LeaderboardPeriod.fromInput(it) }
                if ((args.size >= 2 && category == null) || (args.size >= 3 && period == null)) {
                    sender.sendMessage(mm("<red>Unbekannte Kategorie/Zeitraum! Erlaubt: ${LeaderboardCategory.entries.joinToString(", ") { it.key }} und day|week|month.</red>"))
                    return
                }
                val sb = StringBuilder("<gold>=== Bestenlisten-Preise (Diamanten) ===</gold>")
                for (cat in if (category != null) listOf(category) else LeaderboardCategory.entries) {
                    for (per in if (period != null) listOf(period) else LeaderboardPeriod.entries) {
                        val p = manager.prizes(cat, per)
                        sb.append("\n<white>${escape(cat.label)}</white> <gray>(${per.label}):</gray> " +
                            "<yellow>1. ${p.getOrElse(0) { 0 }}</yellow> · <yellow>2. ${p.getOrElse(1) { 0 }}</yellow> · <yellow>3. ${p.getOrElse(2) { 0 }}</yellow>")
                    }
                }
                if (category == LeaderboardCategory.DEATHS || (category == null && period == null)) {
                    val per = period ?: LeaderboardPeriod.DAY
                    sb.append("\n<gray>Tode-Mindestspielzeit: Tag ${manager.formatValue(LeaderboardCategory.PLAYTIME, manager.deathsMinPlaytimeSeconds(LeaderboardPeriod.DAY).toInt())}" +
                        " · Woche ${manager.formatValue(LeaderboardCategory.PLAYTIME, manager.deathsMinPlaytimeSeconds(LeaderboardPeriod.WEEK).toInt())}" +
                        " · Unbegrenzt ${manager.formatValue(LeaderboardCategory.PLAYTIME, manager.deathsMinPlaytimeSeconds(LeaderboardPeriod.MONTH).toInt())} (ohne AFK)</gray>")
                }
                sender.sendMessage(mm(sb.toString()))
            }

            "prize" -> {
                val category = LeaderboardCategory.fromInput(args.getOrNull(1))
                val period = LeaderboardPeriod.fromInput(args.getOrNull(2))
                val place = args.getOrNull(3)?.toIntOrNull()
                val amount = amountArg(args.getOrNull(4))
                if (category == null || period == null || place == null || place !in 1..3 || amount == null) {
                    sender.sendMessage(mm("<red>Verwendung: /admin leaderboard prize <kategorie> <day|week|month> <1|2|3> <anzahl></red>"))
                    return
                }
                manager.setPrize(category, period, place, amount)
                sender.sendMessage(mm("<green>✓ Preis gesetzt: ${escape(category.label)} (${period.label}), Platz $place = <yellow>$amount</yellow> Diamanten (leaderboards.yml).</green>"))
            }

            "setprizes" -> {
                val category = LeaderboardCategory.fromInput(args.getOrNull(1))
                val period = LeaderboardPeriod.fromInput(args.getOrNull(2))
                val amounts = listOfNotNull(amountArg(args.getOrNull(3)), amountArg(args.getOrNull(4)), amountArg(args.getOrNull(5)))
                if (category == null || period == null || amounts.size != 3) {
                    sender.sendMessage(mm("<red>Verwendung: /admin leaderboard setprizes <kategorie> <day|week|month> <platz1> <platz2> <platz3></red>"))
                    return
                }
                manager.setPrizes(category, period, amounts)
                sender.sendMessage(mm("<green>✓ Preise gesetzt: ${escape(category.label)} (${period.label}) = <yellow>${amounts.joinToString(" / ")}</yellow> Diamanten (leaderboards.yml).</green>"))
            }

            "stop" -> {
                val period = LeaderboardPeriod.fromInput(args.getOrNull(1))
                val categories = categoriesArg(args.getOrNull(2))
                if (period == null || categories == null) {
                    sender.sendMessage(mm("<red>Verwendung: /admin leaderboard stop <day|week|month> [kategorie|all] – die Runde zahlt dann nichts aus und startet zur nächsten Frist neu.</red>"))
                    return
                }
                val stopped = manager.stopCurrent(period, categories, sender.name)
                if (stopped.isEmpty()) {
                    sender.sendMessage(mm("<yellow>Keine laufende ${period.label}-Runde zum Anhalten (schon beendet oder ausgezahlt).</yellow>"))
                } else {
                    sender.sendMessage(mm("<green>✓ ${period.label}-Runde angehalten: ${escape(stopped.joinToString(", ") { it.label })} – keine Preise, Neustart zur nächsten Frist.</green>"))
                }
            }

            "paynow" -> {
                val period = LeaderboardPeriod.fromInput(args.getOrNull(1))
                val categories = categoriesArg(args.getOrNull(2))
                if (period == null || categories == null) {
                    sender.sendMessage(mm("<red>Verwendung: /admin leaderboard paynow <day|week|month> [kategorie|all]</red>"))
                    return
                }
                if (period == LeaderboardPeriod.MONTH && categories.size == LeaderboardCategory.entries.size) {
                    finishMonthMessage(sender, manager.finishMonth(sender.name))
                    return
                }
                val start = manager.currentPeriodStart(period)
                for (category in categories) {
                    when (manager.payout(period, start, category, updatedBy = sender.name)) {
                        LeaderboardManager.PayoutOutcome.PAID ->
                            sender.sendMessage(mm("<green>✓ ${escape(category.label)} (${period.label}) sofort ausgezahlt.</green>"))
                        LeaderboardManager.PayoutOutcome.EMPTY ->
                            sender.sendMessage(mm("<yellow>${escape(category.label)} (${period.label}): keine Preisträger – Runde als ausgezahlt markiert.</yellow>"))
                        LeaderboardManager.PayoutOutcome.STOPPED ->
                            sender.sendMessage(mm("<red>${escape(category.label)} (${period.label}) ist angehalten und zahlt nichts aus.</red>"))
                        LeaderboardManager.PayoutOutcome.ALREADY_DONE ->
                            sender.sendMessage(mm("<yellow>${escape(category.label)} (${period.label}) war schon beendet.</yellow>"))
                        LeaderboardManager.PayoutOutcome.CANCELLED ->
                            sender.sendMessage(mm("<yellow>${escape(category.label)} (${period.label}) abgebrochen.</yellow>"))
                    }
                }
            }

            "finishmonth", "finish" -> {
                if (args.getOrNull(1) != null && !args.getOrNull(1).equals("month", true)) {
                    sendLeaderboardHelp(sender)
                    return
                }
                finishMonthMessage(sender, manager.finishMonth(sender.name))
            }

            "newseason" -> {
                if (manager.newSeason(sender.name)) {
                    sender.sendMessage(mm("<green>✓ Neue Saison gestartet – die Unbegrenzt-Bestenliste zählt ab heute neu.</green>"))
                } else {
                    sender.sendMessage(mm("<red>Die Unbegrenzt-Runde läuft noch. Erst mit <yellow>/admin leaderboard finishmonth</yellow> beenden.</red>"))
                }
            }

            "list" -> {
                val category = LeaderboardCategory.fromInput(args.getOrNull(1)) ?: LeaderboardCategory.PLAYTIME
                val period = LeaderboardPeriod.fromInput(args.getOrNull(2)) ?: LeaderboardPeriod.DAY
                val limit = (args.getOrNull(3)?.toIntOrNull() ?: 10).coerceIn(1, 50)
                val start = manager.currentPeriodStart(period)
                val status = manager.periodStatus(period, start, category)?.name ?: "ACTIVE"
                val lines = manager.standings(period, start, category).take(limit).joinToString("\n") { standing ->
                    "<gray>#${standing.place}</gray> <white>${escape(manager.playerName(standing.player))}</white><gray>:</gray> <yellow>${manager.formatValue(category, standing.value)}</yellow>"
                }
                sender.sendMessage(mm(
                    "<gold>=== ${escape(category.label)} (${escape(period.label)}) ===</gold> " +
                        "<gray>${escape(manager.periodLabel(period, start))} · Frist: ${escape(manager.deadlineLabel(period, start))} · Status: $status</gray>\n" +
                        (lines.ifEmpty { "<gray>Noch keine Wertungen.</gray>" }) +
                        if (category == LeaderboardCategory.DEATHS) {
                            "\n<gray>Mindestspielzeit (ohne AFK): ${manager.formatValue(LeaderboardCategory.PLAYTIME, manager.deathsMinPlaytimeSeconds(period).toInt())}</gray>"
                        } else {
                            ""
                        },
                ))
            }

            else -> sendLeaderboardHelp(sender)
        }
    }

    private fun finishMonthMessage(sender: CommandSender, outcome: LeaderboardManager.PayoutOutcome) {
        when (outcome) {
            LeaderboardManager.PayoutOutcome.PAID ->
                sender.sendMessage(mm("<green>✓ Unbegrenzt-Bestenliste beendet und Preise ausgezahlt. Mit <yellow>/admin leaderboard newseason</yellow> startet eine neue Saison.</green>"))
            LeaderboardManager.PayoutOutcome.CANCELLED ->
                sender.sendMessage(mm("<yellow>Unbegrenzt-Bestenliste beendet. Angehaltete Kategorien erhielten keine Preise, laufende wurden ausgezahlt.</yellow>"))
            LeaderboardManager.PayoutOutcome.ALREADY_DONE ->
                sender.sendMessage(mm("<yellow>Die Saison ist schon beendet. Mit <yellow>/admin leaderboard newseason</yellow> startet eine neue Saison.</yellow>"))
            LeaderboardManager.PayoutOutcome.EMPTY ->
                sender.sendMessage(mm("<yellow>Unbegrenzt-Bestenliste beendet – keine Preisträger.</yellow>"))
            LeaderboardManager.PayoutOutcome.STOPPED ->
                sender.sendMessage(mm("<red>Unbegrenzt ist angehalten – keine Auszahlung.</red>"))
        }
    }

    private fun sendLeaderboardHelp(sender: CommandSender) {
        sender.sendMessage(
            mm(
                """
                <gold>=== Bestenlisten (Leaderboards) ===</gold>
                <yellow>/admin leaderboard status</yellow><gray> - Laufende Runden, Fristen und angehaltene Runden anzeigen</gray>
                <yellow>/admin leaderboard prizes [kategorie] [day|week|month]</yellow><gray> - Preise (Diamanten pro Platz) anzeigen, Datei leaderboards.yml</gray>
                <yellow>/admin leaderboard prize <kategorie> <day|week|month> <1|2|3> <anzahl></yellow><gray> - Einen Preis ändern</gray>
                <yellow>/admin leaderboard setprizes <kategorie> <day|week|month> <platz1> <platz2> <platz3></yellow><gray> - Alle drei Preise einer Kategorie setzen (Admin-GUI)</gray>
                <yellow>/admin leaderboard stop <day|week|month> [kategorie|all]</yellow><gray> - Laufende Runde anhalten: keine Preise, Neustart zur nächsten Frist</gray>
                <yellow>/admin leaderboard paynow <day|week|month> [kategorie|all]</yellow><gray> - Runde sofort auszahlen und beenden</gray>
                <yellow>/admin leaderboard finishmonth</yellow><gray> - Unbegrenzt (Saison) jetzt beenden und auszahlen</gray>
                <yellow>/admin leaderboard newseason</yellow><gray> - Neue Saison starten (nur nach finishmonth)</gray>
                <yellow>/admin leaderboard list <kategorie> <day|week|month> [anzahl]</yellow><gray> - Aktuelle Rangliste anzeigen</gray>
                <gray>Kategorien: advancements, playtime, kills, deaths. Tag/Woche zahlen automatisch zur Frist aus, Unbegrenzt nur manuell.</gray>
                """.trimIndent(),
            ),
        )
    }

    private fun sendLobbyHelp(sender: CommandSender) {
        sender.sendMessage(
            mm(
                """
                <gold>=== Lobby-Administration ===</gold>
                <yellow>/admin lobby lock</yellow><gray> - Lobby sperren (Spieler können nicht raus)</gray>
                <yellow>/admin lobby unlock</yellow><gray> - Lobby wieder freigeben</gray>
                <yellow>/admin lobby spawn</yellow><gray> - Lobby-Spawn auf deine Position setzen</gray>
                <yellow>/admin lobby status</yellow><gray> - Sperrstatus anzeigen</gray>
                <gray>Während eines Serverstart-Countdowns (siehe <yellow>/admin countdown</yellow>) bleibt die Lobby zusätzlich gesperrt.</gray>
                """.trimIndent(),
            ),
        )
    }

    // ------------------------------------------------------------------
    // msg (server announcements to a player, a team or everyone)
    // ------------------------------------------------------------------

    private fun handleMsg(sender: CommandSender, args: List<String>) {
        if (args.size < 2) {
            sender.sendMessage(mm("<red>Verwendung: /admin msg <spieler|team-a|team-b|all> <nachricht></red>"))
            return
        }

        val text = args.drop(1).joinToString(" ")
        // Same bracket style as the shared prefix helper, but tagged [Server].
        val tagged = "<dark_gray>[<gold>Server</gold>]</dark_gray> ${escape(text)}"
        val targetArg = args[0]

        if (targetArg.equals("all", ignoreCase = true)) {
            val count = plugin.server.onlinePlayers.size
            Bukkit.broadcast(mm(tagged))
            sender.sendMessage(mm("<green>✓ Nachricht an <gold>$count</gold> Spieler gesendet!</green>"))
            return
        }

        resolveTeam(targetArg)?.let { team ->
            var count = 0
            plugin.server.onlinePlayers.forEach { online ->
                if (plugin.teamManager.getPlayerTeam(online.uniqueId) == team) {
                    online.sendMessage(mm(tagged))
                    count++
                }
            }
            sender.sendMessage(mm("<green>✓ Nachricht an <gold>$count</gold> Online-Spieler von <gold>${escape(team.displayName)}</gold> gesendet!</green>"))
            return
        }

        val target = resolveKnownPlayer(targetArg)
        if (target == null) {
            sender.sendMessage(mm("<red>Dieser Spieler ist unbekannt! Verwende einen Spielernamen, team-a, team-b oder all.</red>"))
            return
        }
        // Queued when the player is offline or AFK, like other admin messages.
        plugin.messageManager.sendOrQueue(target.uniqueId, tagged)
        sender.sendMessage(mm("<green>✓ Nachricht an <gold>${target.name}</gold> gesendet!</green>"))
    }

    private fun resolveTeam(arg: String): Team? = Team.entries.firstOrNull { team ->
        arg.equals(team.configKey, ignoreCase = true) ||
            arg.equals(team.displayName.replace(" ", ""), ignoreCase = true) ||
            arg.equals(team.name.removePrefix("TEAM_"), ignoreCase = true)
    }

    // ------------------------------------------------------------------
    // image
    // ------------------------------------------------------------------

    private fun handleImage(sender: CommandSender, args: List<String>) {
        when (args.getOrNull(0)?.lowercase()) {
            "limit" -> handleImageLimit(sender, args.drop(1))
            "list" -> handleImageList(sender, args.drop(1))
            "inspect" -> handleImageInspect(sender, args.drop(1))
            "remove" -> handleImageRemove(sender, args.drop(1))
            "removegroup" -> handleImageRemoveGroup(sender, args.drop(1))
            "ban" -> handleImageBan(sender, args.drop(1))
            "unban" -> handleImageUnban(sender, args.drop(1))
            else -> sendImageHelp(sender)
        }
    }

    private fun handleImageBan(sender: CommandSender, args: List<String>) {
        if (args.size != 1) {
            sender.sendMessage(mm("<red>Verwendung: /admin image ban <spieler></red>"))
            return
        }
        val target = resolveKnownPlayer(args[0])
        if (target == null) {
            sender.sendMessage(mm("<red>Dieser Spieler ist unbekannt!</red>"))
            return
        }
        if (plugin.store.imageBanStore.isBanned(target.uniqueId)) {
            sender.sendMessage(mm("<red>${escape(target.name ?: "?")} ist bereits für die Bilder-Funktion gesperrt!</red>"))
            return
        }
        plugin.imageManager.banPlayer(target.uniqueId)
        val name = escape(target.name ?: "?")
        sender.sendMessage(mm("<green>✓ <gold>$name</gold> ist jetzt für die Bilder-Funktion gesperrt!</green>"))
        target.player?.sendMessage(mm("<red>Du wurdest für die Bilder-Funktion gesperrt! Deine Bilder und Karten sind vorerst deaktiviert.</red>"))
    }

    private fun handleImageUnban(sender: CommandSender, args: List<String>) {
        if (args.size != 1) {
            sender.sendMessage(mm("<red>Verwendung: /admin image unban <spieler></red>"))
            return
        }
        val target = resolveKnownPlayer(args[0])
        if (target == null) {
            sender.sendMessage(mm("<red>Dieser Spieler ist unbekannt!</red>"))
            return
        }
        if (!plugin.store.imageBanStore.isBanned(target.uniqueId)) {
            sender.sendMessage(mm("<red>${escape(target.name ?: "?")} ist nicht für die Bilder-Funktion gesperrt!</red>"))
            return
        }
        plugin.imageManager.unbanPlayer(target.uniqueId)
        val name = escape(target.name ?: "?")
        sender.sendMessage(mm("<green>✓ <gold>$name</gold> ist wieder für die Bilder-Funktion freigeschaltet!</green>"))
        target.player?.sendMessage(mm("<green>Du bist wieder für die Bilder-Funktion freigeschaltet! Deine Bilder und Karten funktionieren wieder.</green>"))
    }

    private fun handleImageLimit(sender: CommandSender, args: List<String>) {
        if (args.size < 2) {
            sender.sendMessage(mm("<red>Verwendung: /admin image limit <inc|dec> <spieler></red>"))
            return
        }
        val target = resolveKnownPlayer(args[1])
        if (target == null) {
            sender.sendMessage(mm("<red>Dieser Spieler ist unbekannt!</red>"))
            return
        }
        val newLimit = when (args[0].lowercase()) {
            "inc", "increase", "+" -> plugin.store.imageLimitStore.increaseLimit(target.uniqueId)
            "dec", "decrease", "-" -> plugin.store.imageLimitStore.decreaseLimit(target.uniqueId)
            else -> {
                sender.sendMessage(mm("<red>Verwendung: /admin image limit <inc|dec> <spieler></red>"))
                return
            }
        }
        val count = plugin.imageManager.getImageCount(target.uniqueId)
        sender.sendMessage(mm("<green>✓ Bildlimit von <gold>${escape(target.name ?: "?")}</gold> auf <gold>$newLimit</gold> gesetzt! ($count/$newLimit Bilder)</green>"))
    }

    private fun handleImageList(sender: CommandSender, args: List<String>) {
        if (args.isEmpty()) {
            val entries = plugin.imageManager.getAllKnownPlayers()
                .map { uuid ->
                    val count = plugin.imageManager.getImageCount(uuid)
                    val limit = plugin.store.imageLimitStore.getLimit(uuid)
                    Triple(uuid, count, limit)
                }
                // Exclude zero-image players, except when their limit is also 0
                // or they are banned (admins want to see those).
                .filter { (uuid, count, limit) ->
                    count > 0 || limit == 0 || plugin.store.imageBanStore.isBanned(uuid)
                }
                .sortedBy { (uuid, _, _) -> plugin.server.getOfflinePlayer(uuid).name?.lowercase() ?: uuid.toString() }

            if (entries.isEmpty()) {
                sender.sendMessage(mm("<gray>Keine Spieler mit Bildern gefunden.</gray>"))
                return
            }
            val lines = mutableListOf("<gold>=== Bilder-Übersicht ===</gold>")
            entries.forEach { (uuid, count, limit) ->
                val name = escape(plugin.server.getOfflinePlayer(uuid).name ?: uuid.toString())
                val nameTag = if (plugin.store.imageBanStore.isBanned(uuid)) "<red>$name</red>" else "<yellow>$name</yellow>"
                lines += "<gray>- $nameTag <white>$count/$limit</white></gray>"
            }
            sender.sendMessage(mm(lines.joinToString("\n")))
            return
        }

        // /admin image list <player>
        val target = resolveKnownPlayer(args[0])
        if (target == null) {
            sender.sendMessage(mm("<red>Dieser Spieler ist unbekannt!</red>"))
            return
        }
        val images = plugin.imageManager.listImages(target.uniqueId)
        val limit = plugin.store.imageLimitStore.getLimit(target.uniqueId)
        val banSuffix = if (plugin.store.imageBanStore.isBanned(target.uniqueId)) " <red>[GESPERRT]</red>" else ""
        if (images.isEmpty()) {
            sender.sendMessage(mm("<gray>${escape(target.name ?: "?")} hat keine Bilder gespeichert. (Limit: $limit)</gray>$banSuffix"))
            return
        }
        val lines = mutableListOf("<gold>=== Bilder von ${escape(target.name ?: "?")} (${images.size}/$limit) ===</gold>$banSuffix")
        images.forEach { lines += "<gray>- <yellow>${escape(it)}</yellow></gray>" }
        sender.sendMessage(mm(lines.joinToString("\n")))
    }

    private fun handleImageInspect(sender: CommandSender, args: List<String>) {
        if (sender !is Player) {
            sender.sendMessage("Dieser Befehl kann nur von Spielern ausgeführt werden!")
            return
        }
        if (args.size < 2) {
            sender.sendMessage(mm("<red>Verwendung: /admin image inspect <spieler> <datei></red>"))
            return
        }
        val target = resolveKnownPlayer(args[0])
        if (target == null) {
            sender.sendMessage(mm("<red>Dieser Spieler ist unbekannt!</red>"))
            return
        }
        // File names may contain spaces: join everything after the player name.
        val file = args.drop(1).joinToString(" ").trim()
        val result = plugin.imageManager.giveImage(sender, target.uniqueId, file)
        when (result) {
            is de.davidsw.diawars.managers.ImageManager.Result.Success -> sender.sendMessage(mm(result.message))
            is de.davidsw.diawars.managers.ImageManager.Result.Error -> sender.sendMessage(mm(result.message))
        }
    }

    private fun handleImageRemove(sender: CommandSender, args: List<String>) {
        if (args.size < 2) {
            sender.sendMessage(mm("<red>Verwendung: /admin image remove <spieler> <datei|all></red>"))
            return
        }
        val target = resolveKnownPlayer(args[0])
        if (target == null) {
            sender.sendMessage(mm("<red>Dieser Spieler ist unbekannt!</red>"))
            return
        }
        // File names may contain spaces: join everything after the player name.
        val file = args.drop(1).joinToString(" ").trim()
        if (file.equals("all", ignoreCase = true)) {
            val removed = plugin.imageManager.deleteAllImages(target.uniqueId)
            sender.sendMessage(mm("<green>✓ <gold>$removed</gold> Bild(er) von <gold>${escape(target.name ?: "?")}</gold> gelöscht!</green>"))
            return
        }
        if (!plugin.imageManager.hasImage(target.uniqueId, file)) {
            sender.sendMessage(mm("<red>Dieses Bild existiert nicht!</red>"))
            return
        }
        plugin.imageManager.deleteImage(target.uniqueId, file)
        sender.sendMessage(mm("<green>✓ Bild <gold>${escape(file)}</gold> von <gold>${escape(target.name ?: "?")}</gold> gelöscht!</green>"))
    }

    private fun handleImageRemoveGroup(sender: CommandSender, args: List<String>) {
        if (args.isEmpty()) {
            sender.sendMessage(mm("<red>Verwendung: /admin image removegroup <spieler> <basisname></red>"))
            return
        }
        val target = resolveKnownPlayer(args[0])
        if (target == null) {
            sender.sendMessage(mm("<red>Dieser Spieler ist unbekannt!</red>"))
            return
        }
        // Base names may contain spaces: join everything after the player name.
        val base = args.drop(1).joinToString(" ").trim()
        val removed = plugin.imageManager.deleteImageGroup(target.uniqueId, base)
        if (removed == 0) {
            sender.sendMessage(mm("<red>Kein Bild oder keine Bildgruppe <gold>${escape(base)}</gold> gefunden!</red>"))
            return
        }
        sender.sendMessage(mm("<green>✓ <gold>$removed</gold> Bild(er) der Gruppe <gold>${escape(base)}</gold> von <gold>${escape(target.name ?: "?")}</gold> gelöscht!</green>"))
    }

    private fun sendImageHelp(sender: CommandSender) {
        sender.sendMessage(
            mm(
                """
                <gold>=== Bilder-Administration ===</gold>
                <yellow>/admin image limit <inc|dec> <spieler></yellow><gray> - Bildlimit um 10 erhöhen/senken</gray>
                <yellow>/admin image list</yellow><gray> - Alle Spieler mit Bildanzahl und Limit</gray>
                <yellow>/admin image list <spieler></yellow><gray> - Bilder eines Spielers auflisten</gray>
                <yellow>/admin image inspect <spieler> <datei></yellow><gray> - Bild eines Spielers ansehen</gray>
                <yellow>/admin image remove <spieler> <datei|all></yellow><gray> - Bild(er) löschen</gray>
                <yellow>/admin image ban <spieler></yellow><gray> - Spieler für die Bilder-Funktion sperren</gray>
                <yellow>/admin image unban <spieler></yellow><gray> - Sperre aufheben</gray>
                """.trimIndent(),
            ),
        )
    }

    // ------------------------------------------------------------------
    // config (server settings persisted to config.yml)
    // ------------------------------------------------------------------

    private fun handleConfig(sender: CommandSender, args: List<String>) {
        if (args.isEmpty() || args[0].equals("list", ignoreCase = true)) {
            val prefix = args.getOrNull(1)
            sender.sendMessage(mm("<gold>=== Konfiguration ===</gold>"))
            plugin.configManager.all()
                .filter { prefix == null || it.key.startsWith(prefix, ignoreCase = true) }
                .forEach { opt ->
                    sender.sendMessage(mm("<yellow>${opt.key}</yellow><gray> = </gray><white>${plugin.configManager.displayValue(opt.key)}</white><gray> (${opt.type}, Standard: ${opt.default})</gray>"))
                }
            sender.sendMessage(mm("<gray>/admin config set <schluessel> <wert> zum Aendern, /admin config get <schluessel></gray>"))
            return
        }
        if (args[0].equals("get", ignoreCase = true)) {
            if (args.size < 2) {
                sender.sendMessage(mm("<red>Verwendung: /admin config get <schluessel></red>"))
                return
            }
            val key = args[1]
            val opt = plugin.configManager.option(key)
            if (opt == null) {
                sender.sendMessage(mm("<red>Unbekannte Einstellung: $key</red>"))
                return
            }
            sender.sendMessage(mm("<yellow>$key</yellow><gray> = </gray><white>${plugin.configManager.displayValue(key)}</white>"))
            return
        }
        if (args[0].equals("set", ignoreCase = true)) {
            if (args.size < 3) {
                sender.sendMessage(mm("<red>Verwendung: /admin config set <schluessel> <wert></red>"))
                return
            }
            val key = args[1]
            val value = args.drop(2).joinToString(" ")
            sender.sendMessage(mm(plugin.configManager.set(key, value)))
            return
        }
        // Backwards-compatible shorthand: /admin config <key> <value...>
        if (args.size >= 2) {
            val key = args[0]
            val value = args.drop(1).joinToString(" ")
            sender.sendMessage(mm(plugin.configManager.set(key, value)))
            return
        }
        sender.sendMessage(mm("<red>Verwendung: /admin config [list|get|set] ...</red>"))
    }


    // ------------------------------------------------------------------
    // team config (teams.yml)
    // ------------------------------------------------------------------

    private fun handleTeam(sender: CommandSender, args: List<String>) {
        if (args.isEmpty()) {
            sender.sendMessage(mm("<red>Verwendung: /admin team list|name|spawn|player ...</red>"))
            return
        }
        when (args[0].lowercase()) {
            "list" -> {
                Team.entries.forEach { team ->
                    val members = plugin.teamManager.getTeamMembers(team).size
                    val spawn = plugin.teamManager.getSpawnLocation(team)
                    sender.sendMessage(mm("<yellow>${team.configKey}</yellow><gray>: ${escape(team.displayName)}, Spawn=${escape(spawn?.world?.name ?: "?")} ${spawn?.blockX ?: 0}/${spawn?.blockY ?: 0}/${spawn?.blockZ ?: 0}, Mitglieder=$members</gray>"))
                }
            }
            "name" -> {
                if (args.size < 3) {
                    sender.sendMessage(mm("<red>Verwendung: /admin team name <team-a|team-b> <name></red>"))
                    return
                }
                val team = Team.entries.firstOrNull { it.configKey.equals(args[1], ignoreCase = true) }
                    ?: run { sender.sendMessage(mm("<red>Unbekanntes Team: ${args[1]}</red>")); return }
                val name = args.drop(2).joinToString(" ")
                plugin.teamManager.setDisplayName(team, name)
                sender.sendMessage(mm("<green>OK ${team.configKey} display-name = $name</green>"))
            }
            "spawn" -> {
                if (args.size < 2) {
                    sender.sendMessage(mm("<red>Verwendung: /admin team spawn <team-a|team-b> [world x y z yaw pitch] (oder am eigenen Standort)</red>"))
                    return
                }
                val team = Team.entries.firstOrNull { it.configKey.equals(args[1], ignoreCase = true) }
                    ?: run { sender.sendMessage(mm("<red>Unbekanntes Team: ${args[1]}</red>")); return }
                if (args.size >= 8) {
                    val world = args[2]
                    val x = args[3].toDoubleOrNull(); val y = args[4].toDoubleOrNull(); val z = args[5].toDoubleOrNull()
                    val yaw = args[6].toFloatOrNull(); val pitch = args[7].toFloatOrNull()
                    if (x == null || y == null || z == null || yaw == null || pitch == null) {
                        sender.sendMessage(mm("<red>Ungueltige Koordinaten.</red>"))
                        return
                    }
                    plugin.teamManager.setSpawn(team, world, x, y, z, yaw, pitch)
                } else {
                    val p = sender as? org.bukkit.entity.Player
                        ?: run { sender.sendMessage(mm("<red>Standort nur als Spieler oder Koordinaten angeben.</red>")); return }
                    plugin.teamManager.setSpawn(team, p.world.name, p.location.x, p.location.y, p.location.z, p.location.yaw, p.location.pitch)
                }
                sender.sendMessage(mm("<green>OK Spawn fuer ${team.configKey} gesetzt.</green>"))
            }
            "player" -> {
                if (args.size < 4) {
                    sender.sendMessage(mm("<red>Verwendung: /admin team player add|remove <team> <spieler></red>"))
                    return
                }
                val action = args[1].lowercase()
                val team = Team.entries.firstOrNull { it.configKey.equals(args[2], ignoreCase = true) }
                    ?: run { sender.sendMessage(mm("<red>Unbekanntes Team: ${args[2]}</red>")); return }
                val target = resolveKnownPlayer(args[3])
                    ?: run { sender.sendMessage(mm("<red>Unbekannter Spieler: ${args[3]}</red>")); return }
                when (action) {
                    "add" -> { plugin.teamManager.addPlayer(team, target.uniqueId); sender.sendMessage(mm("<green>OK Spieler hinzugefuegt.</green>")) }
                    "remove" -> { plugin.teamManager.removePlayer(team, target.uniqueId); sender.sendMessage(mm("<green>OK Spieler entfernt.</green>")) }
                    else -> sender.sendMessage(mm("<red>add oder remove.</red>"))
                }
            }
            else -> sender.sendMessage(mm("<red>Unbekannter Unterbefehl.</red>"))
        }
    }

    // ------------------------------------------------------------------
    // vault config (vaults.yml)
    // ------------------------------------------------------------------

    private fun handleVaultConfig(sender: CommandSender, args: List<String>) {
        if (args.isEmpty()) {
            sender.sendMessage(mm("<red>Verwendung: /admin vault list|set|add|remove ...</red>"))
            return
        }
        when (args[0].lowercase()) {
            "list" -> {
                plugin.vaultManager.getAllVaults().forEach { v ->
                    sender.sendMessage(mm("<yellow>${escape(v.id)}</yellow><gray>: ${escape(v.displayName)}, team=${v.team.configKey}, world=${escape(v.world)}, X ${v.minX}..${v.maxX}, Z ${v.minZ}..${v.maxZ}</gray>"))
                }
            }
            "set" -> {
                if (args.size < 4) {
                    sender.sendMessage(mm("<red>Verwendung: /admin vault set <id> <feld> <wert></red>"))
                    return
                }
                val id = args[1]; val field = args[2]; val value = args.drop(3).joinToString(" ")
                sender.sendMessage(mm(plugin.vaultManager.setVaultField(id, field, value)))
            }
            "remove" -> {
                if (args.size < 2) {
                    sender.sendMessage(mm("<red>Verwendung: /admin vault remove <id></red>"))
                    return
                }
                if (plugin.vaultManager.removeVault(args[1])) sender.sendMessage(mm("<green>OK Vault entfernt.</green>"))
                else sender.sendMessage(mm("<red>Vault nicht gefunden.</red>"))
            }
            "add" -> {
                // /admin vault add <team> — id/name are generated, the 11x11
                // area is centred on the admin's current block position.
                if (args.size < 2) {
                    sender.sendMessage(mm("<red>Verwendung: /admin vault add <team> (erstellt einen 11x11-Vault an deiner Position)</red>"))
                    return
                }
                if (sender !is Player) {
                    sender.sendMessage(mm("<red>Dieser Befehl funktioniert nur als Spieler.</red>"))
                    return
                }
                sender.sendMessage(mm(plugin.vaultManager.addVaultAt(sender, args[1])))
            }
            else -> sender.sendMessage(mm("<red>Unbekannter Unterbefehl.</red>"))
        }
    }

    // ------------------------------------------------------------------
    // mod whitelist config (mod_whitelist.yml)
    // ------------------------------------------------------------------

    private fun handleModWhitelist(sender: CommandSender, args: List<String>) {
        if (args.isEmpty()) {
            sender.sendMessage(mm("<red>Verwendung: /admin mods whitelist list|add|addinstalled|installed|label|remove|library ...</red>"))
            return
        }
        when (args[0].lowercase()) {
            "list" -> {
                sender.sendMessage(mm("<gold>=== Erlaubte Mods ===</gold>"))
                plugin.modWhitelistManager.getAllowedMods().forEach { m ->
                    sender.sendMessage(mm("<gray>- ${escape(m.checkId)} = ${escape(m.displayName)}</gray>"))
                }
                sender.sendMessage(mm("<gold>=== Libraries ===</gold>"))
                plugin.modWhitelistManager.getLibraries().forEach { id -> sender.sendMessage(mm("<gray>- ${escape(id)}</gray>")) }
            }
            "add" -> {
                if (args.size < 2) {
                    sender.sendMessage(mm("<red>Verwendung: /admin mods whitelist add <check> [display]</red>"))
                    return
                }
                val check = args[1]
                val display = if (args.size > 2) args.drop(2).joinToString(" ") else null
                sender.sendMessage(mm(plugin.modWhitelistManager.addAllowedMod(check, display)))
            }
            "installed" -> {
                if (sender !is Player) {
                    sender.sendMessage(mm("<red>Dieser Befehl funktioniert nur als Spieler (eigene Installation).</red>"))
                    return
                }
                plugin.modWhitelistManager.formatInstalledMods(sender).forEach { sender.sendMessage(mm(it)) }
            }
            "addinstalled", "addall" -> {
                if (sender !is Player) {
                    sender.sendMessage(mm("<red>Dieser Befehl funktioniert nur als Spieler (eigene Installation).</red>"))
                    return
                }
                val asLibrary = when (args.getOrNull(1)?.lowercase()) {
                    null, "allowed", "mod", "mods" -> false
                    "library", "libraries", "lib" -> true
                    else -> {
                        sender.sendMessage(mm("<red>Verwendung: /admin mods whitelist addinstalled [allowed|library]</red>"))
                        return
                    }
                }
                sender.sendMessage(mm(plugin.modWhitelistManager.addInstalledMods(sender, asLibrary)))
            }
            "label", "setlabel", "set-label" -> {
                if (args.size < 3) {
                    sender.sendMessage(mm("<red>Verwendung: /admin mods whitelist label <check> <label></red>"))
                    return
                }
                sender.sendMessage(mm(plugin.modWhitelistManager.setDisplayName(args[1], args.drop(2).joinToString(" "))))
            }
            "remove" -> {
                if (args.size < 2) {
                    sender.sendMessage(mm("<red>Verwendung: /admin mods whitelist remove <check></red>"))
                    return
                }
                if (plugin.modWhitelistManager.removeAllowedMod(args[1])) sender.sendMessage(mm("<green>OK Mod entfernt.</green>"))
                else sender.sendMessage(mm("<red>Mod nicht gefunden.</red>"))
            }
            "library" -> {
                when (args.getOrNull(1)?.lowercase()) {
                    "addall", "addinstalled" -> {
                        if (sender !is Player) {
                            sender.sendMessage(mm("<red>Dieser Befehl funktioniert nur als Spieler (eigene Installation).</red>"))
                            return
                        }
                        sender.sendMessage(mm(plugin.modWhitelistManager.addInstalledMods(sender, asLibrary = true)))
                    }
                    "add", "remove" -> {
                        if (args.size < 3) {
                            sender.sendMessage(mm("<red>Verwendung: /admin mods whitelist library add|remove <id></red>"))
                            return
                        }
                        if (args[1].lowercase() == "add") {
                            sender.sendMessage(mm(plugin.modWhitelistManager.addLibrary(args[2])))
                        } else if (plugin.modWhitelistManager.removeLibrary(args[2])) {
                            sender.sendMessage(mm("<green>OK Library entfernt.</green>"))
                        } else {
                            sender.sendMessage(mm("<red>Library nicht gefunden.</red>"))
                        }
                    }
                    else -> sender.sendMessage(mm("<red>Verwendung: /admin mods whitelist library add|remove <id>|addall</red>"))
                }
            }
            else -> sender.sendMessage(mm("<red>Unbekannter Unterbefehl.</red>"))
        }
    }

    // ------------------------------------------------------------------
    // playtime
    // ------------------------------------------------------------------

    private fun handlePlaytime(sender: CommandSender, args: List<String>) {
        if (args.isEmpty()) {
            sender.sendMessage(
                mm(
                    """
                    <gold>=== Playtime-Administration ===</gold>
                    <yellow>/admin playtime <spieler></yellow><gray> - Spielzeit eines Spielers anzeigen</gray>
                    <yellow>/admin playtime top <total|longest|last> [anzahl]</yellow><gray> - Spielzeit-Rangliste</gray>
                    <yellow>/admin playtime server [stunden]</yellow><gray> - Online-Spieler über Zeit</gray>
                    """.trimIndent(),
                ),
            )
            return
        }

        when (args[0].lowercase()) {
            "server" -> {
                val hours = args.getOrNull(1)?.toIntOrNull()?.coerceIn(1, 24 * 14) ?: 24
                plugin.playtimeManager.formatOnlineOverview(hours).forEach { sender.sendMessage(mm(it)) }
            }

            "top" -> {
                if (args.size < 2) {
                    sender.sendMessage(mm("<red>Verwendung: /admin playtime top <total|longest|last> [anzahl]</red>"))
                    return
                }
                val limit = args.getOrNull(2)?.toIntOrNull()?.coerceIn(1, 50) ?: 10
                val lines = when (args[1].lowercase()) {
                    "total", "gesamt" -> plugin.playtimeManager.formatTopOverall(limit)
                    "longest", "laengste" -> plugin.playtimeManager.formatTopLongestSession(limit)
                    "last", "letzte" -> plugin.playtimeManager.formatTopLastSession(limit)
                    else -> {
                        sender.sendMessage(mm("<red>Verwendung: /admin playtime top <total|longest|last> [anzahl]</red>"))
                        return
                    }
                }
                lines.forEach { sender.sendMessage(mm(it)) }
            }

            else -> {
                val target = resolveKnownPlayer(args[0])
                if (target == null) {
                    sender.sendMessage(mm("<red>Dieser Spieler ist unbekannt!</red>"))
                    return
                }
                val name = target.name ?: args[0]
                plugin.playtimeManager.formatPlayerStats(target.uniqueId, name).forEach {
                    sender.sendMessage(mm(it))
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // realtime (current real-world server time)
    // ------------------------------------------------------------------

    private fun handleRealtime(sender: CommandSender, args: List<String>) {
        if (args.isNotEmpty()) {
            sender.sendMessage(mm("<red>Verwendung: /admin realtime</red>"))
            return
        }
        val now = ServerClock.now()
        sender.sendMessage(
            mm(
                """
                <gold>=== Echtzeit ===</gold>
                <gray>Serverzeit: <white>${escape(now.weekday)}, ${now.date} ${now.time}</white></gray>
                <dark_gray>Zeitzone: ${escape(now.zoneId)} · Epoch-Sekunden: ${now.epochSeconds}</dark_gray>
                <dark_gray>Im Event-Format: ${now.dateTimeShort} Uhr</dark_gray>
                """.trimIndent(),
            ),
        )
    }

    // ------------------------------------------------------------------
    // help
    // ------------------------------------------------------------------

    private fun sendHelp(sender: CommandSender) {
        sender.sendMessage(
            mm(
                """
                <gold>=== Admin-Befehle ===</gold>
                <yellow>/admin reload</yellow><gray> - Lädt alle Konfigurationsdateien neu</gray>
                <yellow>/admin inv main <spieler></yellow><gray> - Hauptinventar (Normalwelt)</gray>
                <yellow>/admin inv event <spieler> <event-id></yellow><gray> - Event-Inventar</gray>
                <yellow>/admin inv enderchest <spieler> [event-id]</yellow><gray> - Enderkiste</gray>
                <yellow>/admin log [anzahl]</yellow><gray> - Diamond-Log anzeigen</gray>
                <yellow>/admin bug list</yellow><gray> - Offene Bugs auflisten</gray>
                <yellow>/admin bug shot <id></yellow><gray> - Screenshot-Karte erhalten</gray>
                <yellow>/admin bug resolve <id></yellow><gray> - Bug als behoben markieren</gray>
                <yellow>/admin report list</yellow><gray> - Offene Reports auflisten</gray>
                <yellow>/admin report view <id></yellow><gray> - Report-Details ansehen</gray>
                <yellow>/admin report shot <id></yellow><gray> - Screenshot-Karte erhalten</gray>
                <yellow>/admin report resolve <id></yellow><gray> - Report als behandelt markieren</gray>
                <yellow>/admin mods list</yellow><gray> - Offene Mod-Anfragen auflisten</gray>
                <yellow>/admin mods resolve <id></yellow><gray> - Mod-Anfrage als behandelt markieren</gray>
                <yellow>/admin event review <id></yellow><gray> - Eingereichtes Event prüfen</gray>
                <yellow>/admin event accept <id> <start> <ende></yellow><gray> - Event annehmen</gray>
                <yellow>/admin event reject <id> <grund></yellow><gray> - Event ablehnen</gray>
                <yellow>/admin event stop <id></yellow><gray> - Aktives Event stoppen und zur Prüfung zurücksetzen</gray>
                <yellow>/admin event set <id> <building|accepted> [start] [ende]</yellow><gray> - Zustand zurücksetzen</gray>
                <yellow>/admin event reward <spieler> <anzahl></yellow><gray> - Diamanten vergeben</gray>
                <yellow>/admin event list <pending|accepted|active|past></yellow><gray> - Events auflisten</gray>
                <yellow>/admin pvp <spieler|all> <on|off></yellow><gray> - PvP-Status setzen</gray>
                <yellow>/admin lobby lock|unlock|status</yellow><gray> - Lobby sperren/freigeben</gray>
                <yellow>/admin countdown start [dauer]|at <zeit>|cancel|status</yellow><gray> - Serverstart-Countdown starten/abbrechen/anzeigen (Lobby-Sperre bis zum Start)</gray>
                <yellow>/admin war start [dauer]|skip|stop|abort|cancel|status|spot|list|inspect &lt;run&gt;|leave|retry</yellow><gray> - Kriegszeit (Zeitfenster in config.yml war.windows): Vorbereitung mit Welt-Sicherung, PvP für alle, keine Events/Teamhälften, danach Restore + Belohnung</gray>
                <yellow>/admin leaderboard status|prizes|prize|setprizes|stop|paynow|finishmonth|newseason|list</yellow><gray> - Bestenlisten-Preise (leaderboards.yml), Runden anhalten/auszahlen, Unbegrenzt beenden</gray>
                <yellow>/admin msg <spieler|team-a|team-b|all> <nachricht></yellow><gray> - Nachricht mit [Server]-Tag senden</gray>
                <yellow>/admin image limit <inc|dec> <spieler></yellow><gray> - Bildlimit ändern</gray>
                <yellow>/admin image list [spieler]</yellow><gray> - Bilder-Übersicht</gray>
                <yellow>/admin image inspect <spieler> <datei></yellow><gray> - Bild ansehen</gray>
                <yellow>/admin image remove <spieler> <datei|all></yellow><gray> - Bild(er) löschen</gray>
                <yellow>/admin image ban|unban <spieler></yellow><gray> - Bilder-Funktion sperren/entsperren</gray>
                <yellow>/admin vault list</yellow><gray> - Vaults auflisten</gray>
                <yellow>/admin vault add <team></yellow><gray> - 11x11-Vault an deiner Position erstellen</gray>
                <yellow>/admin config list [präfix]</yellow><gray> - Alle Einstellungen auflisten</gray>
                <yellow>/admin config get <schluessel></yellow><gray> - Wert anzeigen</gray>
                <yellow>/admin config set <schluessel> <wert></yellow><gray> - Wert ändern</gray>
                <yellow>/admin playtime <spieler></yellow><gray> - Spielzeit eines Spielers anzeigen</gray>
                <yellow>/admin playtime top <total|longest|last> [anzahl]</yellow><gray> - Spielzeit-Rangliste</gray>
                <yellow>/admin playtime server [stunden]</yellow><gray> - Online-Spieler über Zeit</gray>
                <yellow>/admin realtime</yellow><gray> - Aktuelle Server-Echtzeit anzeigen</gray>
                <yellow>/admin rules list|add|addsub|setname|settext|remove|title</yellow><gray> - Serverregeln verwalten (rules.yml, siehe auch /rules)</gray>
                """.trimIndent(),
            ),
        )
    }

    // ------------------------------------------------------------------
    // tab completion
    // ------------------------------------------------------------------

    override fun onTabComplete(
        sender: CommandSender,
        command: Command,
        alias: String,
        args: Array<out String>,
    ): List<String> {
        if (args.size == 1) {
            return listOf("reload", "inv", "log", "bug", "report", "mods", "event", "pvp", "lobby", "countdown", "war", "leaderboard", "msg", "image", "vault", "config", "playtime", "realtime", "rules")
                .filter { it.startsWith(args[0].lowercase()) }
        }

        when (args[0].lowercase()) {
            "inv" -> {
                if (args.size == 2) {
                    return listOf("main", "event", "enderchest").filter { it.startsWith(args[1].lowercase()) }
                }
                if (args.size == 3) {
                    return plugin.server.onlinePlayers.map { it.name }
                        .filter { it.startsWith(args[2], ignoreCase = true) }
                }
                if (args.size == 4 &&
                    (args[1].equals("event", ignoreCase = true) || args[1].equals("enderchest", ignoreCase = true))
                ) {
                    return plugin.store.eventStore.getAll().map { it.id }
                        .filter { it.startsWith(args[3].lowercase()) }
                }
            }

            "bug" -> {
                if (args.size == 2) {
                    return listOf("list", "resolve").filter { it.startsWith(args[1].lowercase()) }
                }
                if (args.size == 3 && args[1].equals("resolve", ignoreCase = true)) {
                    return plugin.store.bugStore.getUnresolved().map { it.id }
                        .filter { it.startsWith(args[2]) }
                }
            }

            "report" -> {
                if (args.size == 2) {
                    return listOf("list", "view", "shot", "resolve").filter { it.startsWith(args[1].lowercase()) }
                }
                if (args.size == 3) {
                    return plugin.store.reportStore.getOpen().map { it.id }
                        .filter { it.startsWith(args[2]) }
                }
            }

            "mods" -> {
                if (args.size == 2) {
                    return listOf("list", "resolve").filter { it.startsWith(args[1].lowercase()) }
                }
                if (args.size == 3 && args[1].equals("resolve", ignoreCase = true)) {
                    return plugin.store.modRequestStore.getOpen().map { it.id }
                        .filter { it.startsWith(args[2]) }
                }
            }

            "event" -> {
                if (args.size == 2) {
                    return listOf("review", "accept", "reject", "stop", "set", "reward", "list")
                        .filter { it.startsWith(args[1].lowercase()) }
                }
                if (args.size == 3) {
                    when (args[1].lowercase()) {
                        "review", "accept", "reject" ->
                            return plugin.eventManager.listByState(EventState.SUBMITTED).map { it.id }
                                .filter { it.startsWith(args[2].lowercase()) }
                        "stop" ->
                            return plugin.eventManager.listByState(EventState.ACTIVE).map { it.id }
                                .filter { it.startsWith(args[2].lowercase()) }
                        "set" ->
                            return plugin.store.eventStore.getAll().sortedBy { it.id }.map { it.id }
                                .filter { it.startsWith(args[2].lowercase()) }
                        "reward" ->
                            return plugin.server.onlinePlayers.map { it.name }
                                .filter { it.startsWith(args[2], ignoreCase = true) }
                        "list" ->
                            return listOf("pending", "accepted", "active", "past")
                                .filter { it.startsWith(args[2].lowercase()) }
                    }
                }
                if (args.size == 4 && args[1].equals("set", ignoreCase = true)) {
                    return listOf("building", "accepted")
                        .filter { it.startsWith(args[3].lowercase()) }
                }
            }

            "pvp" -> {
                if (args.size == 2) {
                    val names = plugin.server.onlinePlayers.map { it.name } + "all"
                    return names.filter { it.startsWith(args[1], ignoreCase = true) }
                }
                if (args.size == 3) {
                    return listOf("on", "off").filter { it.startsWith(args[2].lowercase()) }
                }
            }

            "lobby" -> {
                if (args.size == 2) {
                    return listOf("lock", "unlock", "spawn", "status").filter { it.startsWith(args[1].lowercase()) }
                }
            }

            "rules" -> {
                if (args.size == 2) {
                    return listOf("list", "add", "addsub", "setname", "settext", "remove", "title").filter { it.startsWith(args[1].lowercase()) }
                }
                if (args.size == 3 && args[1].equals("addsub", ignoreCase = true)) {
                    return plugin.rulesManager.mainLabels()
                        .filter { it.startsWith(args[2], ignoreCase = true) }
                }
                if (args.size == 3 && (args[1].equals("remove", ignoreCase = true) ||
                    args[1].equals("setname", ignoreCase = true) ||
                    args[1].equals("settext", ignoreCase = true))) {
                    return plugin.rulesManager.labels()
                        .filter { it.startsWith(args[2], ignoreCase = true) }
                }
            }

            "countdown" -> {
                if (args.size == 2) {
                    return listOf("start", "at", "cancel", "stop", "status").filter { it.startsWith(args[1].lowercase()) }
                }
                if (args.size == 3 && args[1].equals("start", ignoreCase = true)) {
                    return listOf("30s", "1m", "5m", "10m", "30m", "1h").filter { it.startsWith(args[2].lowercase()) }
                }
            }

            "war" -> {
                if (args.size == 2) {
                    return listOf("start", "skip", "stop", "abort", "cancel", "status", "spot", "list", "inspect", "leave", "retry", "worlds", "delete")
                        .filter { it.startsWith(args[1].lowercase()) }
                }
                if (args.size == 3 && args[1].equals("start", ignoreCase = true)) {
                    return listOf("30s", "5m", "30m", "1h", "2h").filter { it.startsWith(args[2].lowercase()) }
                }
                if (args.size == 3 && (args[1].equals("inspect", ignoreCase = true) || args[1].equals("delete", ignoreCase = true))) {
                    return (plugin.store.warStore.allRuns().map { it.id } + "all")
                        .filter { it.startsWith(args[2]) }
                }
            }

            "leaderboard" -> {
                val categories = LeaderboardCategory.entries.map { it.key } + listOf("all")
                val periods = LeaderboardPeriod.entries.map { it.key }
                if (args.size == 2) {
                    return listOf("status", "prizes", "prize", "setprizes", "stop", "paynow", "finishmonth", "newseason", "list")
                        .filter { it.startsWith(args[1].lowercase()) }
                }
                if (args.size == 3) {
                    return when (args[1].lowercase()) {
                        "prizes", "prize", "setprizes", "list" -> categories.filter { it.startsWith(args[2].lowercase()) }
                        "stop", "paynow" -> periods.filter { it.startsWith(args[2].lowercase()) }
                        else -> emptyList()
                    }
                }
                if (args.size == 4) {
                    return when (args[1].lowercase()) {
                        "prizes", "list" -> periods.filter { it.startsWith(args[3].lowercase()) }
                        "prize", "setprizes" -> periods.filter { it.startsWith(args[3].lowercase()) }
                        "stop", "paynow" -> categories.filter { it.startsWith(args[3].lowercase()) }
                        else -> emptyList()
                    }
                }
                if (args.size == 5 && args[1].equals("prize", true)) {
                    return listOf("1", "2", "3").filter { it.startsWith(args[4]) }
                }
                if (args.size == 5 && args[1].equals("list", true)) {
                    return listOf("5", "10", "20").filter { it.startsWith(args[4]) }
                }
            }

            "msg" -> {
                if (args.size == 2) {
                    val names = plugin.server.onlinePlayers.map { it.name } +
                        listOf("all", "team-a", "team-b")
                    return names.filter { it.startsWith(args[1], ignoreCase = true) }
                }
            }

            "image" -> {
                if (args.size == 2) {
                    return listOf("limit", "list", "inspect", "remove", "ban", "unban")
                        .filter { it.startsWith(args[1].lowercase()) }
                }
                if (args.size == 3) {
                    when (args[1].lowercase()) {
                        "limit" -> return listOf("inc", "dec").filter { it.startsWith(args[2].lowercase()) }
                        "list", "inspect", "remove", "ban", "unban" ->
                            return plugin.server.onlinePlayers.map { it.name }
                                .filter { it.startsWith(args[2], ignoreCase = true) }
                    }
                }
                if (args.size == 4) {
                    when (args[1].lowercase()) {
                        "limit" ->
                            return plugin.server.onlinePlayers.map { it.name }
                                .filter { it.startsWith(args[3], ignoreCase = true) }
                        "inspect", "remove" -> {
                            val target = plugin.server.getPlayer(args[2])
                                ?: return emptyList()
                            val files = plugin.imageManager.listImages(target.uniqueId).toMutableList()
                            if (args[1].equals("remove", ignoreCase = true)) files.add("all")
                            return files.filter { it.startsWith(args[3], ignoreCase = true) }
                        }
                    }
                }
            }

            "team" -> {
                if (args.size == 2) {
                    return (Team.entries.map { it.configKey } + listOf("list", "name", "spawn", "player"))
                        .filter { it.startsWith(args[1].lowercase(), ignoreCase = true) }
                }
                if (args.size == 3 && (args[1].equals("name", true) || args[1].equals("spawn", true))) {
                    return Team.entries.map { it.configKey }
                        .filter { it.startsWith(args[2].lowercase(), ignoreCase = true) }
                }
                if (args.size == 3 && args[1].equals("player", true)) {
                    return listOf("add", "remove").filter { it.startsWith(args[2].lowercase()) }
                }
                if (args.size == 4 && args[1].equals("player", true)) {
                    return Team.entries.map { it.configKey }
                        .filter { it.startsWith(args[3].lowercase(), ignoreCase = true) }
                }
            }

            "vault" -> {
                if (args.size == 2) {
                    return listOf("list", "set", "add", "remove").filter { it.startsWith(args[1].lowercase()) }
                }
                if (args.size == 3 && (args[1].equals("set", true) || args[1].equals("remove", true))) {
                    return plugin.vaultManager.getAllVaults().map { it.id }
                        .filter { it.startsWith(args[2].lowercase(), ignoreCase = true) }
                }
                if (args.size == 3 && args[1].equals("set", true)) {
                    return listOf("display-name", "world", "team", "corner1.x", "corner1.z", "corner2.x", "corner2.z")
                        .filter { it.startsWith(args[2].lowercase(), ignoreCase = true) }
                }
                if (args.size == 3 && args[1].equals("add", true)) {
                    return Team.entries.map { it.configKey }
                        .filter { it.startsWith(args[2].lowercase(), ignoreCase = true) }
                }
            }

            "playtime" -> {
                if (args.size == 2) {
                    val options = mutableListOf("top", "server")
                    options += plugin.server.onlinePlayers.map { it.name }
                    return options.filter { it.startsWith(args[1], ignoreCase = true) }
                }
                if (args.size == 3 && args[1].equals("top", ignoreCase = true)) {
                    return listOf("total", "longest", "last").filter { it.startsWith(args[2].lowercase()) }
                }
                if (args.size == 3 && args[1].equals("server", ignoreCase = true)) {
                    return listOf("24", "72", "168").filter { it.startsWith(args[2]) }
                }
                if (args.size == 4 && args[1].equals("top", ignoreCase = true)) {
                    return listOf("5", "10", "20").filter { it.startsWith(args[3]) }
                }
            }

            "config" -> {
                if (args.size == 2) {
                    val subs = listOf("list", "get", "set") + plugin.configManager.all().map { it.key }
                    return subs.filter { it.startsWith(args[1].lowercase(), ignoreCase = true) }
                }
                if (args.size == 3 && (args[1].equals("get", ignoreCase = true) || args[1].equals("set", ignoreCase = true))) {
                    return plugin.configManager.all().map { it.key }
                        .filter { it.startsWith(args[2].lowercase(), ignoreCase = true) }
                }
                if (args.size == 3) {
                    val opt = plugin.configManager.option(args[1])
                    if (opt != null && opt.type == de.davidsw.diawars.managers.ConfigManager.Type.BOOL) {
                        return listOf("true", "false").filter { it.startsWith(args[2].lowercase()) }
                    }
                }
                if (args.size >= 4 && args[1].equals("set", ignoreCase = true)) {
                    val opt = plugin.configManager.option(args[2])
                    if (opt != null && opt.type == de.davidsw.diawars.managers.ConfigManager.Type.BOOL) {
                        return listOf("true", "false").filter { it.startsWith(args[3].lowercase()) }
                    }
                }
            }
        }

        return emptyList()
    }
}
