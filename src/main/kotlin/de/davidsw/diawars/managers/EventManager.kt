package de.davidsw.diawars.managers

import de.davidsw.diawars.Diawars
import de.davidsw.diawars.stores.EventConfig
import de.davidsw.diawars.stores.EventSpawnPoint
import de.davidsw.diawars.stores.EventGameRules
import de.davidsw.diawars.stores.EventState
import de.davidsw.diawars.stores.GameEvent
import de.davidsw.diawars.util.DateTimeParser
import de.davidsw.diawars.util.MiniMessageHelper.escape
import de.davidsw.diawars.util.MiniMessageHelper.mm
import de.davidsw.diawars.util.PotionEffectParser
import org.bukkit.Bukkit.broadcast
import org.bukkit.Bukkit.getPlayer
import org.bukkit.Bukkit.getWorld
import org.bukkit.Bukkit.getWorldContainer
import org.bukkit.Bukkit.unloadWorld
import org.bukkit.GameMode
import org.bukkit.GameRules
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.World
import org.bukkit.WorldCreator
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import org.bukkit.potion.PotionEffect
import java.io.File
import java.util.UUID

class EventManager(private val plugin: Diawars) {
    enum class SessionMode { BUILD, REVIEW, PLAY }
    data class Session(val eventId: String, val mode: SessionMode)

    sealed class Result {
        data class Success(val message: String): Result()
        data class Error(val message: String): Result()
    }

    // player -> which event/world they are currently inside
    private val sessions = mutableMapOf<UUID, Session>()

    private val store get() = plugin.store.eventStore
    private val states get() = plugin.store.eventStateStore

    fun getSession(playerId: UUID): Session? = sessions[playerId]
    fun isEventWorld(worldName: String): Boolean = store.getByWorld(worldName) != null

    /**
     * Expected world name for the player's active event session, or null when
     * they have no session or the event no longer exists.
     */
    fun getSessionWorldName(playerId: UUID): String? {
        val session = sessions[playerId] ?: return null
        return store.getEvent(session.eventId)?.worldName
    }

    /**
     * Returns an error when [player] is tagged in a fight and therefore must neither
     * enter nor leave an event world, or null when travel is allowed.
     */
    /**
     * While a server-start countdown runs, non-admin players are held in the
     * lobby and must not slip into an event world. Returns an error to show
     * the player, or null when entering an event is allowed.
     */
    /** True when [player] is held in the lobby by a running countdown (admins exempt). */
    fun countdownBlockedFor(player: Player): Boolean =
        !player.hasPermission("diawars.admin") && plugin.countdownManager.isRunning()

    fun countdownBlock(player: Player, creating: Boolean = false): Result.Error? {
        if (!countdownBlockedFor(player)) return null
        val countdown = plugin.countdownManager
        val remaining = CountdownManager.formatRemaining(countdown.remainingSeconds())
        val verb = if (creating) "kein Event erstellen" else "kein Event betreten"
        return Result.Error(
            "<red>Während des Serverstart-Countdowns (noch <yellow>$remaining</yellow>) " +
                "kannst du $verb. Warte, bis der Server gestartet ist!</red>"
        )
    }

    /**
     * While a war is preparing, running or finishing, nobody (admins included)
     * may enter or create an event world. Returns an error to show the
     * player, or null when entering an event is allowed.
     */
    fun warBlock(player: Player, creating: Boolean = false): Result.Error? {
        if (!plugin.warManager.blocksEvents()) return null
        val verb = if (creating) "kein Event erstellen" else "kein Event betreten"
        return Result.Error(
            "<red>Während der ${plugin.warManager.displayName()} ${plugin.warManager.blockPhaseText()} " +
                "kannst du $verb. Du kannst nur in der Hauptwelt oder Lobby spielen!</red>"
        )
    }

    /**
     * While the lobby is locked (manual admin lock, or effectively via
     * countdown/war), non-admin players inside the lobby must not slip out
     * through an event world either. The countdown/war cases are already
     * refused by [countdownBlock]/[warBlock] above; this covers the manual
     * lock. Returns an error to show the player, or null when allowed.
     */
    fun lobbyBlock(player: Player): Result.Error? {
        if (!plugin.lobbyManager.locked || !plugin.lobbyManager.isInLobby(player.uniqueId)) return null
        if (player.hasPermission("diawars.admin")) return null
        return Result.Error("<red>Die Lobby ist derzeit gesperrt! Du kannst sie nicht verlassen.</red>")
    }

    private fun fightBlock(player: Player, entering: Boolean): Result.Error? {
        if (!plugin.pvpManager.isInFight(player.uniqueId)) return null
        val remaining = plugin.pvpManager.fightTimeRemainingText(player.uniqueId)
        val action = if (entering) "betreten" else "verlassen"
        return Result.Error(
            "<red>Du kannst eine Event-Welt während eines Kampfes nicht $action!</red>\n" +
                "<gray>Verbleibende Zeit:</gray><yellow>$remaining</yellow>"
        )
    }

    // ------------------------------------------------------------------
    // Creation / building
    // ------------------------------------------------------------------

    fun createEvent(player: Player, name: String): Result {
        if (sessions.containsKey(player.uniqueId)) {
            return Result.Error("<red>Du befindest dich bereits in einem Event!</red>")
        }
        countdownBlock(player, creating = true)?.let { return it }
        warBlock(player, creating = true)?.let { return it }
        lobbyBlock(player)?.let { return it }
        fightBlock(player, entering = true)?.let { return it }
        val limit = plugin.config.getInt("diamond-limit", 32)
        if (plugin.diamondLimitManager.countDiamonds(player) > limit) {
            return Result.Error("<red>Du hast zu viele Diamanten im Inventar!</red>")
        }


        val id = try {
            store.generateId(name)
        } catch (e: IllegalArgumentException) {
            return Result.Error("<red>${e.message ?: "Ungültiger Event-Name!"}</red>")
        }

        val worldName = "event_$id"
        val world = WorldCreator(worldName).generateStructures(false).createWorld()
            ?: return Result.Error("<red>Die Event-Welt konnte nicht erstellt werden!</red>")
        suppressAdvancementAnnounce(world)

        val event = GameEvent(
            id = id,
            name = name,
            creator = player.uniqueId,
            state = EventState.BUILDING,
            worldName = worldName,
        )
        store.addEvent(event)

        states.saveState(player)
        sessions[player.uniqueId] = Session(id, SessionMode.BUILD)
        plugin.pvpManager.enterEvent(player.uniqueId, id)

        player.teleport(world.spawnLocation)
        player.gameMode = GameMode.CREATIVE
        player.inventory.clear()
        player.enderChest.clear()

        return Result.Success("<green>Event <gold>${escape(name)}</gold> wurde erstellt! Du wurdest in die Event-Welt teleportiert.</green>")
    }

    fun resumeBuilding(player: Player, eventId: String? = null): Result {
        if (sessions.containsKey(player.uniqueId)) {
            return Result.Error("<red>Du befindest dich bereits in einem Event!</red>")
        }
        countdownBlock(player)?.let { return it }
        warBlock(player)?.let { return it }
        lobbyBlock(player)?.let { return it }
        fightBlock(player, entering = true)?.let { return it }
        val limit = plugin.config.getInt("diamond-limit", 32)
        if (plugin.diamondLimitManager.countDiamonds(player) > limit) {
            return Result.Error("<red>Du hast zu viele Diamanten im Inventar!</red>")
        }
        val building = store.getByCreator(player.uniqueId).filter { it.state == EventState.BUILDING }
        val event = when {
            building.isEmpty() -> return Result.Error("<red>Du hast kein Event in Bearbeitung!</red>")
            eventId != null -> building.firstOrNull { it.id.equals(eventId, ignoreCase = true) }
                ?: return Result.Error("<red>Kein Event in Bearbeitung mit der ID <gold>${escape(eventId)}</gold> gefunden!</red>")
            building.size == 1 -> building.first()
            else -> return Result.Error(
                "<red>Du hast mehrere Events in Bearbeitung. Bitte gib eine ID an:</red>\n" +
                    building.joinToString("\n") { "<gray>- <yellow>${it.id}</yellow> <white>${escape(it.name)}</white></gray>" } +
                    "\n<gray>Nutze <yellow>/event resume <id></yellow></gray>"
            )
        }

        val world = getWorld(event.worldName)
            ?: WorldCreator(event.worldName).createWorld()
            ?: return Result.Error("<red>Die Event-Welt konnte nicht geladen werden!</red>")

        suppressAdvancementAnnounce(world)
        states.saveState(player)
        sessions[player.uniqueId] = Session(event.id, SessionMode.BUILD)
        plugin.pvpManager.enterEvent(player.uniqueId, event.id)

        player.teleport(spawnLocation(world, event.id))
        player.gameMode = GameMode.CREATIVE
        player.inventory.clear()
        player.enderChest.clear()

        if (!plugin.store.eventInventoryStore.restoreInventory(event.id, player)) {
            player.inventory.clear()
            player.enderChest.clear()
        }

        applyWorldConfig(event)

        return Result.Success("<green>Du bist zu deinem Event <gold>${escape(event.name)}</gold> zurückgekehrt.</green>")
    }

    fun submitEvent(player: Player, target: String? = null): Result {
        val session = sessions[player.uniqueId]
        val ownBuilding = store.getByCreator(player.uniqueId).filter { it.state == EventState.BUILDING }

        val toSubmit: List<GameEvent> = when {
            target.equals("all", ignoreCase = true) -> ownBuilding
            target != null -> {
                val event = ownBuilding.firstOrNull { it.id.equals(target, ignoreCase = true) }
                    ?: return Result.Error("<red>Kein Event in Bearbeitung mit der ID <gold>${escape(target)}</gold> gefunden!</red>")
                listOf(event)
            }
            session != null && session.mode == SessionMode.BUILD -> {
                val event = store.getEvent(session.eventId)
                    ?: return Result.Error("<red>Dieses Event existiert nicht mehr!</red>")
                listOf(event)
            }
            session != null -> return Result.Error("<red>Du kannst nur ein Event einreichen, an dem du gerade baust!</red>")
            else -> return Result.Error("<red>Du befindest dich in keinem Event! Nutze <yellow>/event submit <id|all></yellow> um ein Event einzureichen.</red>")
        }

        if (toSubmit.isEmpty()) return Result.Error("<red>Du hast kein Event in Bearbeitung!</red>")

        val submittingCurrent = session != null && session.mode == SessionMode.BUILD && toSubmit.any { it.id == session.eventId }
        if (submittingCurrent) {
            fightBlock(player, entering = false)?.let { return it }
        }

        toSubmit.forEach { it.state = EventState.SUBMITTED }
        store.markDirty()

        if (submittingCurrent) {
            leaveWorld(player)
        }

        return if (toSubmit.size == 1) {
            Result.Success("<green>Dein Event <gold>${escape(toSubmit.first().name)}</gold> wurde zur Prüfung eingereicht!</green>")
        } else {
            val names = toSubmit.joinToString("<gray>, </gray>") { "<gold>${escape(it.name)}</gold>" }
            Result.Success("<green>${toSubmit.size} Events wurden zur Prüfung eingereicht: $names</green>")
        }
    }

    fun cancelEvent(player: Player): Result {
        val session = sessions[player.uniqueId]
            ?: return Result.Error("<red>Du befindest dich in keinem Event!</red>")
        if (session.mode != SessionMode.BUILD) {
            return Result.Error("<red>Du kannst nur ein Event abbrechen, an dem du gerade baust!</red>")
        }
        fightBlock(player, entering = false)?.let { return it }
        val event = store.getEvent(session.eventId)

        leaveWorld(player)

        if (event != null) {
            val deleted = deleteEventWorld(event)
            store.removeEvent(event.id)
            plugin.store.eventInventoryStore.clearEvent(event.id)
            plugin.store.eventConfigStore.clearEvent(event.id)

            if (!deleted) {
                return Result.Success(
                    "<yellow>Dein Event wurde abgebrochen. Die Event-Welt konnte allerdings nicht " +
                            "vollständig gelöscht werden - bitte melde dich bei einem Admin.</yellow>"
                )
            }
        }

        return Result.Success("<yellow>Dein Event wurde abgebrochen und gelöscht.</yellow>")
    }

    // ------------------------------------------------------------------
    // Review / admin
    // ------------------------------------------------------------------

    fun listByState(state: EventState): List<GameEvent> = store.getByState(state)

    fun reviewEvent(admin: Player, id: String): Result {
        if (sessions.containsKey(admin.uniqueId)) {
            return Result.Error("<red>Du befindest dich bereits in einem Event!</red>")
        }
        warBlock(admin)?.let { return it }
        lobbyBlock(admin)?.let { return it }
        fightBlock(admin, entering = true)?.let { return it }
        val event = store.getEvent(id) ?: return Result.Error("<red>Unbekanntes Event!</red>")
        if (event.state != EventState.SUBMITTED && event.state != EventState.ACCEPTED) {
            return Result.Error("<red>Dieses Event kann gerade nicht geprüft werden!</red>")
        }

        val world = getWorld(event.worldName)
            ?: WorldCreator(event.worldName).createWorld()
            ?: return Result.Error("<red>Die Event-Welt konnte nicht geladen werden!</red>")

        suppressAdvancementAnnounce(world)
        states.saveState(admin)
        sessions[admin.uniqueId] = Session(event.id, SessionMode.REVIEW)
        plugin.pvpManager.enterEvent(admin.uniqueId, event.id)

        admin.teleport(spawnLocation(world, event.id))
        admin.gameMode = GameMode.SPECTATOR

        return Result.Success("<green>Du prüfst nun das Event <gold>${escape(event.name)}</gold>. Mit <yellow>/event leave</yellow> beendest du die Prüfung.</green>")
    }

    fun acceptEvent(id: String, startEpoch: Long, endEpoch: Long): Result {
        val event = store.getEvent(id) ?: return Result.Error("<red>Unbekanntes Event!</red>")
        if (event.state != EventState.SUBMITTED) {
            return Result.Error("<red>Dieses Event wartet nicht auf eine Prüfung!</red>")
        }
        val now = System.currentTimeMillis() / 1000
        if (endEpoch <= startEpoch) return Result.Error("<red>Das Ende muss nach dem Start liegen!</red>")
        if (endEpoch <= now) return Result.Error("<red>Das Ende darf nicht in der Vergangenheit liegen!</red>")

        event.startTime = startEpoch
        event.endTime = endEpoch
        event.state = EventState.ACCEPTED
        store.markDirty()

        val rewardAmount = plugin.config.getInt("event.accept-reward-diamonds", 10)
        if (rewardAmount > 0) {
            plugin.rewardManager.grantDiamondReward(event.creator, rewardAmount)
        }

        val startText = DateTimeParser.parseToString(startEpoch)
        val endText = DateTimeParser.parseToString(endEpoch)

        plugin.messageManager.sendOrQueue(
            event.creator,
            "<green>Dein Event <gold>${escape(event.name)}</gold> wurde angenommen! Start: <yellow>$startText</yellow>, Ende: <yellow>$endText</yellow></green>"
        )

        return Result.Success("<green>Event <gold>${escape(event.name)}</gold> wurde angenommen. Start: $startText, Ende: $endText. Belohnung: $rewardAmount Diamant(en).</green>")
    }

    fun rejectEvent(id: String, reason: String): Result {
        val event = store.getEvent(id) ?: return Result.Error("<red>Unbekanntes Event!</red>")
        if (event.state != EventState.SUBMITTED && event.state != EventState.ACCEPTED) {
            return Result.Error("<red>Dieses Event kann gerade nicht abgelehnt werden!</red>")
        }

        event.state = EventState.BUILDING
        event.startTime = 0L
        event.endTime = 0L
        store.markDirty()

        plugin.messageManager.sendOrQueue(
            event.creator,
            "<red>Dein Event <gold>${escape(event.name)}</gold> wurde abgelehnt: <white>${escape(reason)}</white></red>\n" +
                    "<gray>Nutze <yellow>/event resume ${event.id}</yellow> um weiterzubauen und es erneut einzureichen.</gray>"
        )

        return Result.Success("<yellow>Event <gold>${escape(event.name)}</gold> wurde abgelehnt und zurück in die Bearbeitung versetzt.</yellow>")
    }

    /**
     * The creator withdraws a submitted event themselves: back to BUILDING
     * (times cleared, like an admin reject without the reason), so it can be
     * resumed and resubmitted. No world/session changes — the creator is not
     * inside the event world while it waits for review.
     */
    fun withdrawSubmission(player: Player, id: String): Result {
        val event = store.getEvent(id) ?: return Result.Error("<red>Unbekanntes Event!</red>")
        if (event.creator != player.uniqueId) {
            return Result.Error("<red>Du kannst nur deine eigenen Events zurückziehen!</red>")
        }
        if (event.state != EventState.SUBMITTED) {
            return Result.Error("<red>Dieses Event ist nicht zur Prüfung eingereicht!</red>")
        }

        event.state = EventState.BUILDING
        event.startTime = 0L
        event.endTime = 0L
        store.markDirty()

        return Result.Success(
            "<yellow>Dein Event <gold>${escape(event.name)}</gold> wurde zurückgezogen und ist wieder in Bearbeitung. " +
                "Nutze <yellow>/event resume ${event.id}</yellow> um weiterzubauen.</yellow>"
        )
    }

    /**
     * Admin state change for past events: puts an ENDED (or live) event back
     * into BUILDING — the creator resumes with `/event resume`; live ones get
     * the same teardown as a normal end (sessions kicked, world saved and
     * unloaded, folder kept) — or into ACCEPTED with a fresh timeframe.
     * Re-accepting grants no new accept reward and must end in the future,
     * otherwise the checker would end the event again immediately.
     */
    fun adminSetState(id: String, building: Boolean, startEpoch: Long, endEpoch: Long): Result {
        val event = store.getEvent(id) ?: return Result.Error("<red>Unbekanntes Event!</red>")

        if (building) {
            endEvent(id) // no-op for ENDED events; kicks sessions and unloads the world otherwise
            event.state = EventState.BUILDING
            event.startTime = 0L
            event.endTime = 0L
            store.markDirty()

            plugin.messageManager.sendOrQueue(
                event.creator,
                "<green>Dein Event <gold>${escape(event.name)}</gold> wurde von einem Admin zurück in die Bearbeitung versetzt! " +
                        "Nutze <yellow>/event resume ${event.id}</yellow> um weiterzubauen.</green>"
            )
            return Result.Success(
                "<green>Event <gold>${escape(event.name)}</gold> wurde zurück in die Bearbeitung versetzt. " +
                        "Der Ersteller kann mit <yellow>/event resume ${event.id}</yellow> weiterbauen.</green>"
            )
        }

        if (endEpoch <= startEpoch) return Result.Error("<red>Das Ende muss nach dem Start liegen!</red>")
        val now = System.currentTimeMillis() / 1000
        if (endEpoch <= now) return Result.Error("<red>Das Ende darf nicht in der Vergangenheit liegen!</red>")

        event.startTime = startEpoch
        event.endTime = endEpoch
        event.state = EventState.ACCEPTED
        store.markDirty()

        val startText = DateTimeParser.parseToString(startEpoch)
        val endText = DateTimeParser.parseToString(endEpoch)

        plugin.messageManager.sendOrQueue(
            event.creator,
            "<green>Dein Event <gold>${escape(event.name)}</gold> wurde von einem Admin neu terminiert! " +
                    "Start: <yellow>$startText</yellow>, Ende: <yellow>$endText</yellow></green>"
        )

        return Result.Success(
            "<green>Event <gold>${escape(event.name)}</gold> wurde auf 'angenommen' gesetzt. " +
                    "Start: $startText, Ende: $endText (keine neue Annehmen-Belohnung).</green>"
        )
    }

    /**
     * Stops a live event and puts it back into the review queue (SUBMITTED) so
     * admins can accept it again with a new timeframe. Same teardown as a normal
     * end (sessions kicked, world saved and unloaded, folder kept).
     */
    fun adminStopEvent(id: String): Result {
        val event = store.getEvent(id) ?: return Result.Error("<red>Unbekanntes Event!</red>")
        if (event.state != EventState.ACTIVE) {
            return Result.Error("<red>Nur aktive Events können gestoppt werden!</red>")
        }

        event.state = EventState.SUBMITTED
        event.startTime = 0L
        event.endTime = 0L
        store.markDirty()

        sessions.filter { it.value.eventId == id }.keys.toList().forEach { uuid ->
            val player = getPlayer(uuid)
            if (player != null) {
                leaveWorld(player)
            } else {
                sessions.remove(uuid)
                plugin.pvpManager.leaveEvent(uuid)
            }
            plugin.messageManager.sendOrQueue(uuid, "<gray>Das Event <gold>${escape(event.name)}</gold> wurde von einem Admin gestoppt.</gray>")
        }

        getWorld(event.worldName)?.let { world ->
            evacuate(world)
            if (!unloadWorld(world, true)) {
                plugin.logger.warning("Could not unload the stopped event world '${event.worldName}'.")
            }
        }

        plugin.messageManager.sendOrQueue(
            event.creator,
            "<yellow>Dein Event <gold>${escape(event.name)}</gold> wurde von einem Admin gestoppt und zurück zur Prüfung gesetzt.</yellow>"
        )

        return Result.Success("<green>Event <gold>${escape(event.name)}</gold> wurde gestoppt und zurück zur Prüfung gesetzt.</green>")
    }

    /**
     * All past events: today nothing lives in REJECTED (rejects go back to
     * BUILDING), but legacy entries stay visible. Newest first by end time.
     */
    fun listPastEvents(): List<GameEvent> = store.getAll()
        .filter { it.state == EventState.ENDED || it.state == EventState.REJECTED }
        .sortedByDescending { it.endTime }

    // ------------------------------------------------------------------
    // Scheduling (start/end of the timeframe)
    // ------------------------------------------------------------------

    private var checkerTaskId: Int = -1

    fun startEventChecker() {
        stopEventChecker()
        checkerTaskId = plugin.server.scheduler.runTaskTimer(plugin, Runnable {
            checkEventTransitions()
        }, 20L, 20L).taskId // check once per real second
    }

    fun stopEventChecker() {
        if (checkerTaskId != -1) {
            plugin.server.scheduler.cancelTask(checkerTaskId)
            checkerTaskId = -1
        }
    }

    private fun checkEventTransitions() {
        val now = System.currentTimeMillis() / 1000
        for ((id, _, _, state, _, startTime, endTime) in store.getAll().toList()) {
            when (state) {
                EventState.ACCEPTED -> {
                    if (endTime <= now) {
                        endEvent(id)
                    } else if (startTime <= now) {
                        activateEvent(id)
                    }
                }
                EventState.ACTIVE -> {
                    if (endTime <= now) {
                        endEvent(id)
                    }
                }
                else -> {}
            }
        }
    }

    fun activateEvent(id: String) {
        val event = store.getEvent(id) ?: return
        if (event.state != EventState.ACCEPTED) return

        event.state = EventState.ACTIVE
        store.markDirty()

        applyWorldConfig(event)

        broadcast(mm("<gold><bold>Das Event <yellow>${escape(event.name)}</yellow> ist jetzt live!</bold></gold> <gray>Beitreten mit</gray> <yellow>/event join ${event.id}</yellow>"))
    }

    fun endEvent(id: String) {
        val event = store.getEvent(id) ?: return
        if (event.state == EventState.ENDED) return

        event.state = EventState.ENDED
        store.markDirty()

        sessions.filter { it.value.eventId == id }.keys.toList().forEach { uuid ->
            val player = getPlayer(uuid)
            if (player != null) {
                leaveWorld(player, deferred = true)
            } else {
                sessions.remove(uuid)
                plugin.pvpManager.leaveEvent(uuid)
            }
            plugin.messageManager.sendOrQueue(uuid, "<gray>Das Event <gold>${escape(event.name)}</gold> ist zu Ende.</gray>")
        }
        // One custody transaction for the whole end-of-event batch instead
        // of two inline transactions per player on the main thread.
        plugin.store.eventInventoryStore.flushNow()
        states.flushNow()

        getWorld(event.worldName)?.let { world ->
            evacuate(world)
            if (!unloadWorld(world, true)) {
                plugin.logger.warning("Could not unload the ended event world '${event.worldName}'.")
            }
        }
    }

    // ------------------------------------------------------------------
    // Joining / leaving an active event
    // ------------------------------------------------------------------

    fun joinEvent(player: Player, id: String): Result {
        if (sessions.containsKey(player.uniqueId)) {
            return Result.Error("<red>Du befindest dich bereits in einem Event!</red>")
        }
        countdownBlock(player)?.let { return it }
        warBlock(player)?.let { return it }
        lobbyBlock(player)?.let { return it }
        fightBlock(player, entering = true)?.let { return it }

        val limit = plugin.config.getInt("diamond-limit", 32)
        if (plugin.diamondLimitManager.countDiamonds(player) > limit) {
            return Result.Error("<red>Du hast zu viele Diamanten im Inventar!</red>")
        }

        val event = store.getEvent(id) ?: return Result.Error("<red>Unbekanntes Event!</red>")
        if (event.state != EventState.ACTIVE) {
            return Result.Error("<red>Dieses Event ist derzeit nicht aktiv!</red>")
        }

        val world = getWorld(event.worldName)
            ?: WorldCreator(event.worldName).createWorld()
            ?: return Result.Error("<red>Die Event-Welt konnte nicht geladen werden!</red>")

        suppressAdvancementAnnounce(world)
        states.saveState(player)
        sessions[player.uniqueId] = Session(event.id, SessionMode.PLAY)
        plugin.pvpManager.enterEvent(player.uniqueId, event.id)

        val config = plugin.store.eventConfigStore.getConfig(event.id)

        player.teleport(spawnLocation(world, event.id))
        player.gameMode = config.gameMode
        if (!plugin.store.eventInventoryStore.restoreInventory(event.id, player)) {
            applyStartingInventory(player, config)
        }
        applyConfiguredEffects(player, config)

        return Result.Success("<green>Du bist dem Event <gold>${escape(event.name)}</gold> beigetreten!</green>")
    }

    fun leaveEvent(player: Player): Result {
        if (!sessions.containsKey(player.uniqueId)) {
            return Result.Error("<red>Du befindest dich in keinem Event!</red>")
        }
        fightBlock(player, entering = false)?.let { return it }
        leaveWorld(player)
        return Result.Success("<green>Du hast das Event verlassen.</green>")
    }

    /**
     * Safe exit from an event world: persists the event inventory, then restores
     * the pre-event main-world state. Public so world-change safety nets
     * (teleport/portal guards) can convert an illegal exit into a legal one
     * instead of leaking event items into the main world.
     */
    fun leaveWorld(player: Player, deferred: Boolean = false) {
        plugin.pvpManager.leaveEvent(player.uniqueId)
        val session = sessions.remove(player.uniqueId)
        if (session != null && session.mode != SessionMode.REVIEW) {
            plugin.store.eventInventoryStore.saveInventory(session.eventId, player, deferred)
        }
        if (session != null && session.mode == SessionMode.PLAY) {
            player.activePotionEffects.toList().forEach { player.removePotionEffect(it.type) }
        }
        if (!states.restoreState(player, deferred = deferred)) {
            // No saved main-world state (wiped storage, desync): never carry the
            // live event inventory into the main world - clear it first.
            clearLiveInventory(player)
            player.gameMode = GameMode.SURVIVAL
            player.teleport(plugin.server.worlds.first().spawnLocation)
        }
        // Event effects are stripped above; opted-in players get their
        // night vision back right away.
        plugin.nightVisionManager.reapply(player)
        // Pending diamonds (e.g. playtime or accept rewards earned inside the event
        // world) are owed as soon as the player is back in the main world/lobby.
        // PlayerChangedWorldEvent in RewardListener is the primary payout trigger;
        // this delayed check is a fallback for teleports that don't fire a world
        // change (same-world restore, teleport edge cases).
        plugin.server.scheduler.runTaskLater(plugin, Runnable {
            if (player.isOnline && !isEventWorld(player.world.name)) {
                plugin.rewardManager.checkPendingPlayer(player)
            }
        }, 1L)
    }

    // ------------------------------------------------------------------
    // Cleanup / safety
    // ------------------------------------------------------------------

    private fun evacuate(world: World) {
        for (player in world.players.toList()) {
            if (sessions.containsKey(player.uniqueId)) {
                leaveWorld(player)
            } else {
                // Untracked player inside an event world (admin TP, portal glitch):
                // try a proper state restore, otherwise strip the live inventory so
                // no event items ride along into the main world.
                if (!states.restoreState(player)) {
                    clearLiveInventory(player)
                    player.gameMode = GameMode.SURVIVAL
                    player.teleport(plugin.server.worlds.first().spawnLocation)
                }
            }
        }
    }

    /**
     * Strips everything a player could carry across worlds: storage, armor,
     * offhand and ender chest. Used whenever someone ends up outside an event
     * world without a restorable main-world snapshot.
     */
    private fun clearLiveInventory(player: Player) {
        player.inventory.clear()
        player.inventory.armorContents = arrayOf<ItemStack?>(null, null, null, null)
        player.inventory.setItemInOffHand(ItemStack(Material.AIR))
        player.enderChest.clear()
    }

    private fun deleteEventWorld(event: GameEvent): Boolean {
        val world = getWorld(event.worldName)
        if (world != null) {
            evacuate(world)
            if (!unloadWorld(world, false)) {
                plugin.logger.severe(
                    "Could not unload event world '${event.worldName}'. Skipping deletion to " +
                            "avoid leaving a partially deleted world behind."
                )
                return false
            }
        }

        val folder = File(getWorldContainer(), event.worldName)
        if (folder.exists() && !folder.deleteRecursively()) {
            plugin.logger.severe("Could not fully delete the event world folder '${folder.absolutePath}'.")
            return false
        }

        plugin.store.playerSpawnStore.clearWorldSpawns(event.worldName)
        return true
    }

    fun handlePlayerJoin(player: Player) {
        val existingSession = sessions[player.uniqueId]
        if (existingSession != null) {
            // Quit removed the PvP event snapshot (PvPListener cleanup);
            // restore it so FORCED PvP modes keep blocking personal toggles.
            plugin.pvpManager.enterEvent(player.uniqueId, existingSession.eventId)
            return
        }
        if (!states.hasSavedState(player.uniqueId)) return

        states.restoreState(player)
        player.sendMessage(mm("<yellow>Deine Event-Sitzung wurde durch einen Serverneustart unterbrochen. Du wurdest zurückgesetzt.</yellow>"))
    }

    fun reactivateSchedules() {
        startEventChecker()
        checkEventTransitions()
    }

    fun saveActiveInventories() {
        for ((uuid, session) in sessions) {
            if (session.mode == SessionMode.REVIEW) continue
            val player = getPlayer(uuid) ?: continue
            plugin.store.eventInventoryStore.saveInventory(session.eventId, player, deferred = true)
        }
        plugin.store.eventInventoryStore.flushNow()
    }

    fun applyTimeConfig(eventId: String) {
        val event = store.getEvent(eventId) ?: return
        val world = getWorld(event.worldName) ?: return
        val config = plugin.store.eventConfigStore.getConfig(eventId)

        world.setGameRule(GameRules.ADVANCE_TIME, config.advanceTime)
        if (!config.advanceTime) {
            world.time = config.fixedTime
        }
    }

    fun applyWeatherConfig(eventId: String) {
        val event = store.getEvent(eventId) ?: return
        val world = getWorld(event.worldName) ?: return
        val fixed = plugin.store.eventConfigStore.getConfig(eventId).fixedWeather
        world.setGameRule(GameRules.ADVANCE_WEATHER, fixed.isEmpty())
        if (fixed.isNotEmpty()) {
            when (fixed) {
                "RAIN" -> {
                    world.setStorm(true)
                    world.setThundering(false)
                }
                "THUNDER" -> {
                    world.setStorm(true)
                    world.setThundering(true)
                }
                else -> {
                    world.setStorm(false)
                    world.setThundering(false)
                }
            }
        }
    }

    private fun applyWorldConfig(event: GameEvent) {
        val world = getWorld(event.worldName) ?: return
        val config = plugin.store.eventConfigStore.getConfig(event.id)

        EventGameRules.CONFIGURABLE.forEach { (key, rule) ->
            world.setGameRule(rule, config.gameRules[key] ?: EventGameRules.DEFAULTS[key] ?: true)
        }
        suppressAdvancementAnnounce(world)
        applyTimeConfig(event.id)
        applyWeatherConfig(event.id)
    }

    /**
     * Advancements must never be earned inside event worlds (separate progression):
     * hide the chat announcements. The actual grant is revoked by the
     * advancement guard in EventListener.
     */
    private fun suppressAdvancementAnnounce(world: World) {
        world.setGameRule(GameRules.SHOW_ADVANCEMENT_MESSAGES, false)
    }

    private fun applyStartingInventory(player: Player, config: EventConfig) {
        player.inventory.clear()
        player.enderChest.clear()
        if (config.startingInventory.isNotEmpty()) {
            player.inventory.storageContents = config.startingInventory.toTypedArray()
        }
        if (config.startingArmor.isNotEmpty()) {
            player.inventory.armorContents = config.startingArmor.toTypedArray()
        }
        config.startingOffHand?.let { player.inventory.setItemInOffHand(it) }
    }

    /**
     * Re-applies the configured effects after a death in the event world
     * (death clears all effects; participants get them back on respawn).
     * Only PLAY sessions carry effects — builders (BUILD) and reviewers
     * (REVIEW) never had them.
     */
    fun reapplyConfiguredEffects(player: Player) {
        val session = getSession(player.uniqueId) ?: return
        if (session.mode != SessionMode.PLAY) return
        applyConfiguredEffects(player, plugin.store.eventConfigStore.getConfig(session.eventId))
    }

    /**
     * Stored amplifier clamped to the configurable cap, or null when the
     * effect is not configurable at all. Guards effects that commands
     * stored before the per-effect caps were enforced on every path.
     */
    private fun clampedAmplifier(type: org.bukkit.potion.PotionEffectType, amplifier: Int): Int? {
        val maxLevel = plugin.menuGuiManager.eventEffectMaxLevel(PotionEffectParser.name(type)) ?: return null
        return amplifier.coerceIn(0, maxLevel - 1)
    }

    private fun applyConfiguredEffects(player: Player, config: EventConfig) {
        config.effects.forEach { effect ->
            val type = PotionEffectParser.parse(effect.type) ?: return@forEach
            val amplifier = clampedAmplifier(type, effect.amplifier) ?: return@forEach
            player.addPotionEffect(PotionEffect(type, PotionEffect.INFINITE_DURATION, amplifier, true, false))
        }
    }

    // ------------------------------------------------------------------
    // Organizer settings: spawn point, personal gamemode, live application
    // ------------------------------------------------------------------

    /** The event's entry point: builder-set spawn if stored, else the world spawn. */
    fun spawnLocation(world: World, eventId: String): Location {
        val point = plugin.store.eventConfigStore.getConfig(eventId).spawnPoint ?: return world.spawnLocation
        return Location(world, point.x, point.y, point.z, point.yaw, point.pitch)
    }

    /** Who may edit an event's config: the builder while BUILD, the creator as organizer while ACTIVE. */
    fun canEditEventConfig(player: Player, eventId: String): Boolean {
        val session = getSession(player.uniqueId) ?: return false
        if (session.eventId != eventId) return false
        val event = store.getEvent(eventId) ?: return false
        if (event.creator != player.uniqueId) return false
        return when (session.mode) {
            SessionMode.BUILD -> true
            SessionMode.PLAY -> event.state == EventState.ACTIVE
            SessionMode.REVIEW -> false
        }
    }

    /** Saves the player's current location as the event spawn (BUILD or organizer-PLAY). */
    fun setEventSpawn(player: Player): Result {
        val session = getSession(player.uniqueId)
            ?: return Result.Error("<red>Du befindest dich in keinem Event!</red>")
        if (!canEditEventConfig(player, session.eventId)) {
            return Result.Error("<red>Nur der Event-Er\u00f6ffner kann den Spawn setzen!</red>")
        }
        val loc = player.location
        plugin.store.eventConfigStore.update(session.eventId) {
            it.copy(spawnPoint = EventSpawnPoint(loc.x, loc.y, loc.z, loc.yaw, loc.pitch))
        }
        val seconds = (plugin.config.getInt("pvp-toggle.delay-seconds", 300)).coerceAtLeast(0)
        return Result.Success(
            "<green>\u2713 Spawnpunkt gesetzt: <gold>${loc.blockX}, ${loc.blockY}, ${loc.blockZ}</gold>. " +
                "Neue Beitretende und Respawn landen hier (ein Bett hat Vorrang).</green>",
        )
    }

    fun clearEventSpawn(player: Player): Result {
        val session = getSession(player.uniqueId)
            ?: return Result.Error("<red>Du befindest dich in keinem Event!</red>")
        if (!canEditEventConfig(player, session.eventId)) {
            return Result.Error("<red>Nur der Event-Er\u00f6ffner kann den Spawn zur\u00fccksetzen!</red>")
        }
        plugin.store.eventConfigStore.update(session.eventId) { it.copy(spawnPoint = null) }
        return Result.Success("<green>\u2713 Spawnpunkt zur\u00fcckgesetzt \u2013 es gilt wieder der Welt-Spawn.</green>")
    }

    /** The builder/organizer's own live gamemode (never the participant entry mode). */
    fun setPersonalGamemode(player: Player, mode: GameMode): Result {
        val session = getSession(player.uniqueId)
            ?: return Result.Error("<red>Du befindest dich in keinem Event!</red>")
        if (!canEditEventConfig(player, session.eventId)) {
            return Result.Error("<red>Nur der Event-Er\u00f6ffner kann seinen Spielmodus \u00e4ndern!</red>")
        }
        player.gameMode = mode
        return Result.Success("<green>\u2713 Dein Spielmodus wurde auf <gold>${mode.name}</gold> gesetzt.</green>")
    }

    /**
     * Applies the current config to everyone already inside the event, so
     * organizer changes take effect without a rejoin: gamerules/time/weather
     * on the world, effects reconciled per participant (removed/changed
     * effects are taken away, not just added), participant gamemode synced.
     * Starting inventory and spawn intentionally only affect future joins.
     */
    fun applyLiveConfig(eventId: String) {
        val event = store.getEvent(eventId) ?: return
        applyWorldConfig(event)
        val config = plugin.store.eventConfigStore.getConfig(eventId)
        sessions.filter { it.value.eventId == eventId && it.value.mode == SessionMode.PLAY }
            .keys.toList()
            .forEach { uuid ->
                val player = getPlayer(uuid) ?: return@forEach
                reconcileConfiguredEffects(player, config)
                player.gameMode = config.gameMode
            }
    }

    private fun reconcileConfiguredEffects(player: Player, config: EventConfig) {
        val desired = config.effects.mapNotNull { effect ->
            val type = PotionEffectParser.parse(effect.type) ?: return@mapNotNull null
            clampedAmplifier(type, effect.amplifier)?.let { type to it }
        }.toMap()
        player.activePotionEffects.forEach { active ->
            val want = desired[active.type]
            if (want == null || want != active.amplifier) {
                player.removePotionEffect(active.type)
            }
        }
        desired.forEach { (type, amplifier) ->
            player.addPotionEffect(PotionEffect(type, PotionEffect.INFINITE_DURATION, amplifier, true, false))
        }
    }
}