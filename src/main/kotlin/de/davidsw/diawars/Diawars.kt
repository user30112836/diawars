package de.davidsw.diawars

import de.davidsw.diawars.commands.AdminCommand
import de.davidsw.diawars.commands.BugCommand
import de.davidsw.diawars.commands.CountdownCommand
import de.davidsw.diawars.commands.EventCommand
import de.davidsw.diawars.commands.ImageCommand
import de.davidsw.diawars.commands.InvCommand
import de.davidsw.diawars.commands.LobbyCommand
import de.davidsw.diawars.commands.MenuCommand
import de.davidsw.diawars.commands.ModsCommand
import de.davidsw.diawars.commands.NightVisionCommand
import de.davidsw.diawars.commands.PlaytimeCommand
import de.davidsw.diawars.commands.PvPCommand
import de.davidsw.diawars.commands.ReportCommand
import de.davidsw.diawars.commands.ScoresCommand
import de.davidsw.diawars.commands.SelfKillCommand
import de.davidsw.diawars.commands.TeamZonesCommand
import de.davidsw.diawars.commands.VaultCommand
import de.davidsw.diawars.listeners.AdminModListener
import de.davidsw.diawars.listeners.AfkActivityListener
import de.davidsw.diawars.listeners.BugListener
import de.davidsw.diawars.listeners.ClientInfoListener
import de.davidsw.diawars.listeners.ContainerExplosionListener
import de.davidsw.diawars.listeners.DiamondBundleListener
import de.davidsw.diawars.listeners.DiamondLimitListener
import de.davidsw.diawars.listeners.DiamondListener
import de.davidsw.diawars.listeners.EventListener
import de.davidsw.diawars.listeners.HandshakeListener
import de.davidsw.diawars.listeners.ImageListener
import de.davidsw.diawars.listeners.InventoryInspectListener
import de.davidsw.diawars.listeners.LeaderboardListener
import de.davidsw.diawars.listeners.LobbyListener
import de.davidsw.diawars.listeners.MenuListener
import de.davidsw.diawars.listeners.MessageListener
import de.davidsw.diawars.listeners.MenuModListener
import de.davidsw.diawars.listeners.NightVisionListener
import de.davidsw.diawars.listeners.PlayerEventListener
import de.davidsw.diawars.listeners.PlayerRespawnListener
import de.davidsw.diawars.listeners.PlayerSpawnChangeListener
import de.davidsw.diawars.listeners.PlaytimeListener
import de.davidsw.diawars.listeners.PvPListener
import de.davidsw.diawars.listeners.ReportListener
import de.davidsw.diawars.listeners.RewardListener
import de.davidsw.diawars.listeners.VaultListener
import de.davidsw.diawars.listeners.WhitelistListener
import de.davidsw.diawars.listeners.WorldProtectionListener
import de.davidsw.diawars.managers.AdminGuiManager
import de.davidsw.diawars.managers.AfkManager
import de.davidsw.diawars.managers.BorderManager
import de.davidsw.diawars.managers.BugManager
import de.davidsw.diawars.managers.ConfigManager
import de.davidsw.diawars.managers.ContainerExplosionManager
import de.davidsw.diawars.managers.CountdownManager
import de.davidsw.diawars.managers.DiamondLimitManager
import de.davidsw.diawars.managers.DiamondLogManager
import de.davidsw.diawars.managers.DiamondScoreboardManager
import de.davidsw.diawars.managers.EventManager
import de.davidsw.diawars.managers.ImageManager
import de.davidsw.diawars.managers.InventoryInspectManager
import de.davidsw.diawars.managers.LeaderboardManager
import de.davidsw.diawars.managers.LobbyManager
import de.davidsw.diawars.managers.MenuGuiManager
import de.davidsw.diawars.managers.MenuManager
import de.davidsw.diawars.managers.MessageManager
import de.davidsw.diawars.managers.ModWhitelistManager
import de.davidsw.diawars.managers.NightVisionManager
import de.davidsw.diawars.managers.PlaytimeManager
import de.davidsw.diawars.managers.ReportManager
import de.davidsw.diawars.stores.PlayerDiamondStore
import de.davidsw.diawars.managers.PvPManager
import de.davidsw.diawars.managers.RecipeManager
import de.davidsw.diawars.managers.RewardManager
import de.davidsw.diawars.managers.ScoresManager
import de.davidsw.diawars.managers.ShulkerAccessManager
import de.davidsw.diawars.managers.TeamManager
import de.davidsw.diawars.managers.TextInputManager
import de.davidsw.diawars.managers.VaultManager
import de.davidsw.diawars.managers.ZoneManager
import de.davidsw.diawars.menu.BorderMenu
import de.davidsw.diawars.menu.EventConfigMenu
import de.davidsw.diawars.menu.EventMenu
import de.davidsw.diawars.menu.ImageMenu
import de.davidsw.diawars.menu.MainMenu
import de.davidsw.diawars.menu.MenuEditorMenu
import de.davidsw.diawars.menu.ScoreboardMenu
import de.davidsw.diawars.menu.SettingsMenu
import de.davidsw.diawars.menu.TogglesMenu
import de.davidsw.diawars.menu.VaultListMenu
import de.davidsw.diawars.menu.VaultMenu
import de.davidsw.diawars.menu.VaultSelectMenu
import de.davidsw.diawars.stores.BorderPreferencesStore
import de.davidsw.diawars.stores.BugShotStore
import de.davidsw.diawars.stores.BugStore
import de.davidsw.diawars.stores.ClientInfoStore
import de.davidsw.diawars.stores.CountdownStore
import de.davidsw.diawars.stores.DiamondLogStore
import de.davidsw.diawars.stores.EventConfigStore
import de.davidsw.diawars.stores.EventInventoryStore
import de.davidsw.diawars.stores.EventStore
import de.davidsw.diawars.stores.ImageBanStore
import de.davidsw.diawars.stores.ImageDisplayNameStore
import de.davidsw.diawars.stores.ImageLimitStore
import de.davidsw.diawars.stores.ImageMapStore
import de.davidsw.diawars.stores.ImageSplitPatternStore
import de.davidsw.diawars.stores.LeaderboardStore
import de.davidsw.diawars.stores.MenuLayoutStore
import de.davidsw.diawars.stores.MessageStore
import de.davidsw.diawars.stores.ModRequestStore
import de.davidsw.diawars.stores.NightVisionStore
import de.davidsw.diawars.stores.OnboardingStore
import de.davidsw.diawars.stores.PlayerSpawnStore
import de.davidsw.diawars.stores.PlayerStateStore
import de.davidsw.diawars.stores.PlaytimeStore
import de.davidsw.diawars.stores.PvPStatusStore
import de.davidsw.diawars.stores.RewardStore
import de.davidsw.diawars.stores.ReportStore
import de.davidsw.diawars.stores.ReportShotStore
import de.davidsw.diawars.stores.ScoreboardPreferencesStore
import de.davidsw.diawars.stores.VaultClaimStore
import de.davidsw.diawars.stores.VaultDiamondStore
import de.davidsw.diawars.stores.SqlStore
import de.davidsw.diawars.util.SqliteDatabase
import org.bukkit.Bukkit.getWorlds
import org.bukkit.GameRules
import org.bukkit.plugin.java.JavaPlugin

data class Menu(
    var mainMenu: MainMenu,
    var borderMenu: BorderMenu,
    var scoreboardMenu: ScoreboardMenu,
    var settingsMenu: SettingsMenu,
    var togglesMenu: TogglesMenu,
    var eventMenu: EventMenu,
    var eventConfigMenu: EventConfigMenu,
    var vaultMenu: VaultMenu,
    var vaultSelectMenu: VaultSelectMenu,
    var vaultListMenu: VaultListMenu,
    var imageMenu: ImageMenu,
    var menuEditor: MenuEditorMenu,
)

class Store(
    val playerDiamondStore: PlayerDiamondStore,
    val borderPreferencesStore: BorderPreferencesStore,
    val pvpStatusStore: PvPStatusStore,
    val lobbyStateStore: PlayerStateStore,
    val eventStateStore: PlayerStateStore,
    val eventStore: EventStore,
    val eventInventoryStore: EventInventoryStore,
    val eventConfigStore: EventConfigStore,
    val playerSpawnStore: PlayerSpawnStore,
    val rewardStore: RewardStore,
    val scoreboardPreferencesStore: ScoreboardPreferencesStore,
    val messageStore: MessageStore,
    val vaultDiamondStore: VaultDiamondStore,
    val vaultClaimStore: VaultClaimStore,
    val bugStore: BugStore,
    val onboardingStore: OnboardingStore,
    val clientInfoStore: ClientInfoStore,
    val imageLimitStore: ImageLimitStore,
    val imageDisplayNameStore: ImageDisplayNameStore,
    val imageSplitPatternStore: ImageSplitPatternStore,
    val imageMapStore: ImageMapStore,
    val imageBanStore: ImageBanStore,
    val nightVisionStore: NightVisionStore,
    val reportStore: ReportStore,
    val reportShotStore: ReportShotStore,
    val bugShotStore: BugShotStore,
    val diamondLogStore: DiamondLogStore,
    val modRequestStore: ModRequestStore,
    val menuLayoutStore: MenuLayoutStore,
    val playtimeStore: PlaytimeStore,
    val countdownStore: CountdownStore,
    val leaderboardStore: LeaderboardStore,
) {
    // reportShotStore/bugShotStore are missing here on purpose: screenshots are
    // written inline on upload (custody write), so there is nothing to flush periodically.
    private val all: List<SqlStore> = listOf(
        playerDiamondStore, borderPreferencesStore, pvpStatusStore,
        lobbyStateStore, eventStateStore, eventStore, eventInventoryStore, eventConfigStore,
        playerSpawnStore, rewardStore, scoreboardPreferencesStore, messageStore,
        vaultDiamondStore, vaultClaimStore, bugStore, onboardingStore, clientInfoStore,
        imageLimitStore, imageDisplayNameStore, imageSplitPatternStore, imageMapStore, imageBanStore, nightVisionStore, reportStore,
        modRequestStore, diamondLogStore, menuLayoutStore, playtimeStore, countdownStore, leaderboardStore,
    )

    fun flushDirty(): Int = all.count { it.flushIfDirty() }

    fun flushAllNow() = all.forEach { it.flushNow(isFinal = true) }
}

class Diawars : JavaPlugin() {

    lateinit var teamManager: TeamManager
    lateinit var zoneManager: ZoneManager
    lateinit var borderManager: BorderManager
    lateinit var pvpManager: PvPManager
    lateinit var containerExplosionManager: ContainerExplosionManager
    lateinit var diamondLimitManager: DiamondLimitManager
    lateinit var diamondScoreboardManager: DiamondScoreboardManager
    lateinit var diamondLogManager: DiamondLogManager
    lateinit var menuManager: MenuManager
    lateinit var scoresManager: ScoresManager
    lateinit var eventManager: EventManager
    lateinit var rewardManager: RewardManager
    lateinit var lobbyManager: LobbyManager
    lateinit var countdownManager: CountdownManager
    lateinit var afkManager: AfkManager
    lateinit var shulkerAccessManager: ShulkerAccessManager
    lateinit var messageManager: MessageManager
    lateinit var vaultManager: VaultManager
    lateinit var bugManager: BugManager
    lateinit var inventoryInspectManager: InventoryInspectManager
    lateinit var modWhitelistManager: ModWhitelistManager
    lateinit var imageManager: ImageManager
    lateinit var textInputManager: TextInputManager
    lateinit var reportManager: ReportManager
    lateinit var nightVisionManager: NightVisionManager
    lateinit var configManager: ConfigManager
    lateinit var recipeManager: RecipeManager
    lateinit var adminGuiManager: AdminGuiManager
    lateinit var playtimeManager: PlaytimeManager
    lateinit var menuGuiManager: MenuGuiManager
    lateinit var leaderboardManager: LeaderboardManager

    lateinit var store: Store
    lateinit var menu: Menu
    lateinit var database: SqliteDatabase

    override fun onEnable() {
        saveDefaultConfig()
        // A store that starts without a working database would load empty and later
        // overwrite good data, so a failed open aborts the enable instead.
        if (!openDatabase()) return

        teamManager = TeamManager(this)

        store = Store(
            playerDiamondStore = PlayerDiamondStore(this),
            borderPreferencesStore = BorderPreferencesStore(this),
            pvpStatusStore = PvPStatusStore(this),
            lobbyStateStore = PlayerStateStore(this, "lobby_player_states.yml"),
            eventStateStore = PlayerStateStore(this, "event_player_states.yml"),
            eventStore = EventStore(this),
            eventInventoryStore = EventInventoryStore(this),
            eventConfigStore = EventConfigStore(this),
            playerSpawnStore = PlayerSpawnStore(this),
            rewardStore = RewardStore(this),
            scoreboardPreferencesStore = ScoreboardPreferencesStore(this),
            messageStore = MessageStore(this),
            vaultDiamondStore = VaultDiamondStore(this),
            vaultClaimStore = VaultClaimStore(this),
            bugStore = BugStore(this),
            onboardingStore = OnboardingStore(this),
            clientInfoStore = ClientInfoStore(this),
            imageLimitStore = ImageLimitStore(this),
            imageDisplayNameStore = ImageDisplayNameStore(this),
            imageSplitPatternStore = ImageSplitPatternStore(this),
            imageMapStore = ImageMapStore(this),
            imageBanStore = ImageBanStore(this),
            nightVisionStore = NightVisionStore(this),
            reportStore = ReportStore(this),
            reportShotStore = ReportShotStore(this),
            bugShotStore = BugShotStore(this),
            diamondLogStore = DiamondLogStore(this),
            modRequestStore = ModRequestStore(this),
            menuLayoutStore = MenuLayoutStore(this),
            playtimeStore = PlaytimeStore(this),
            countdownStore = CountdownStore(this),
            leaderboardStore = LeaderboardStore(this),
        )

        zoneManager = ZoneManager(this)
        borderManager = BorderManager(this)
        pvpManager = PvPManager(this)
        containerExplosionManager = ContainerExplosionManager(this)
        diamondLimitManager = DiamondLimitManager(this)
        diamondScoreboardManager = DiamondScoreboardManager(this)
        diamondLogManager = DiamondLogManager(this)
        menuManager = MenuManager(this)
        scoresManager = ScoresManager(this)
        eventManager = EventManager(this)
        rewardManager = RewardManager(this)
        lobbyManager = LobbyManager(this)
        // Right after the lobby manager: LobbyManager.locked reads the countdown state.
        countdownManager = CountdownManager(this)
        afkManager = AfkManager(this)
        shulkerAccessManager = ShulkerAccessManager()
        messageManager = MessageManager(this)
        vaultManager = VaultManager(this)
        bugManager = BugManager(this)
        inventoryInspectManager = InventoryInspectManager(this)
        modWhitelistManager = ModWhitelistManager(this)
        imageManager = ImageManager(this)
        textInputManager = TextInputManager(this)
        // ReportManager needs imageManager (image lookups, thumbnail scaling)
        // and textInputManager (reason dialog).
        reportManager = ReportManager(this)
        nightVisionManager = NightVisionManager(this)
        configManager = ConfigManager(this)
        recipeManager = RecipeManager(this)
        // Needs the managers and stores above (GUI data pulls).
        adminGuiManager = AdminGuiManager(this)
        playtimeManager = PlaytimeManager(this)
        menuGuiManager = MenuGuiManager(this)
        leaderboardManager = LeaderboardManager(this)

        menu = Menu(
            mainMenu = MainMenu(this),
            borderMenu = BorderMenu(this),
            scoreboardMenu = ScoreboardMenu(this),
            settingsMenu = SettingsMenu(this),
            togglesMenu = TogglesMenu(this),
            eventMenu = EventMenu(this),
            eventConfigMenu = EventConfigMenu(this),
            vaultMenu = VaultMenu(this),
            vaultSelectMenu = VaultSelectMenu(this),
            vaultListMenu = VaultListMenu(this),
            imageMenu = ImageMenu(this),
            menuEditor = MenuEditorMenu(this),
        )

        startStoreFlushTask()

        diamondLimitManager.startTrackingTask()
        diamondLimitManager.trackExistingDiamonds()
        diamondScoreboardManager.start()
        pvpManager.reactivateTasks()
        eventManager.reactivateSchedules()
        lobbyManager.ensureWorldLoaded()
        // Resumes a persisted server-start countdown (or runs its start sequence
        // when the target passed while the server was offline).
        countdownManager.restore()
        afkManager.start()
        playtimeManager.start()
        leaderboardManager.start()
        imageManager.restoreMapRenderers()
        recipeManager.registerRecipes()

        server.pluginManager.registerEvents(PlayerEventListener(this), this)
        server.pluginManager.registerEvents(PlayerRespawnListener(this), this)
        server.pluginManager.registerEvents(PlayerSpawnChangeListener(this), this)
        server.pluginManager.registerEvents(PlaytimeListener(this), this)
        server.pluginManager.registerEvents(LeaderboardListener(this), this)
        server.pluginManager.registerEvents(PvPListener(this), this)
        server.pluginManager.registerEvents(DiamondLimitListener(this), this)
        server.pluginManager.registerEvents(ContainerExplosionListener(this), this)
        server.pluginManager.registerEvents(WorldProtectionListener(this), this)
        server.pluginManager.registerEvents(MenuListener(this), this)
        server.pluginManager.registerEvents(EventListener(this), this)
        server.pluginManager.registerEvents(RewardListener(this), this)
        server.pluginManager.registerEvents(DiamondListener(this), this)
        server.pluginManager.registerEvents(LobbyListener(this), this)
        server.pluginManager.registerEvents(MessageListener(this), this)
        server.pluginManager.registerEvents(VaultListener(this), this)
        server.pluginManager.registerEvents(BugListener(this), this)
        server.pluginManager.registerEvents(DiamondBundleListener(this), this)
        server.pluginManager.registerEvents(AfkActivityListener(this), this)
        server.pluginManager.registerEvents(InventoryInspectListener(), this)
        server.pluginManager.registerEvents(ClientInfoListener(this), this)
        server.pluginManager.registerEvents(ImageListener(this), this)
        server.pluginManager.registerEvents(ReportListener(this), this)
        server.pluginManager.registerEvents(WhitelistListener(this), this)
        server.pluginManager.registerEvents(NightVisionListener(this), this)
        server.pluginManager.registerEvents(AdminModListener(this), this)
        server.pluginManager.registerEvents(MenuModListener(this), this)
        server.pluginManager.registerEvents(recipeManager, this)

        server.messenger.registerIncomingPluginChannel(this, ClientInfoListener.CHANNEL, ClientInfoListener(this))
        server.messenger.registerIncomingPluginChannel(this, HandshakeListener.CHANNEL, HandshakeListener(this))
        // Client-reported local input for AFK detection (newer mods only;
        // everyone else keeps the legacy server-side detection).
        server.messenger.registerIncomingPluginChannel(this, AfkActivityListener.CHANNEL, AfkActivityListener(this))
        server.messenger.registerIncomingPluginChannel(this, ImageListener.CHANNEL, ImageListener(this))
        server.messenger.registerIncomingPluginChannel(this, ImageListener.REQ_CHANNEL, ImageListener(this))
        server.messenger.registerIncomingPluginChannel(this, ImageListener.OFFER_CHANNEL, ImageListener(this))
        server.messenger.registerIncomingPluginChannel(this, ImageListener.CHECK_CHANNEL, ImageListener(this))
        // Diawars Admin client mod image inspection (see ImageListener).
        server.messenger.registerIncomingPluginChannel(this, ImageListener.ADMIN_REQ_CHANNEL, ImageListener(this))
        server.messenger.registerIncomingPluginChannel(this, ReportManager.SUBMIT_CHANNEL, ReportListener(this))
        server.messenger.registerIncomingPluginChannel(this, BugManager.SUBMIT_CHANNEL, BugListener(this))
        server.messenger.registerOutgoingPluginChannel(this, ImageListener.OPEN_CHANNEL)
        server.messenger.registerOutgoingPluginChannel(this, ImageListener.DATA_CHANNEL)
        server.messenger.registerOutgoingPluginChannel(this, ImageListener.ADMIN_DATA_CHANNEL)
        server.messenger.registerOutgoingPluginChannel(this, ImageListener.ACCEPT_CHANNEL)
        server.messenger.registerOutgoingPluginChannel(this, ImageListener.CHECK_OK_CHANNEL)
        server.messenger.registerOutgoingPluginChannel(this, HandshakeListener.ACK_CHANNEL)
        server.messenger.registerOutgoingPluginChannel(this, TextInputManager.CHANNEL)
        server.messenger.registerOutgoingPluginChannel(this, ReportManager.SHOT_CHANNEL)
        server.messenger.registerOutgoingPluginChannel(this, ReportManager.DIALOG_CHANNEL)
        server.messenger.registerOutgoingPluginChannel(this, BugManager.DIALOG_CHANNEL)
        server.messenger.registerOutgoingPluginChannel(this, ModWhitelistManager.DIALOG_CHANNEL)
        server.messenger.registerOutgoingPluginChannel(this, PlaytimeManager.DIALOG_CHANNEL)
        server.messenger.registerIncomingPluginChannel(this, PlaytimeManager.REQUEST_CHANNEL) { _, player, _ ->
            playtimeManager.openStats(player)
        }
        server.messenger.registerIncomingPluginChannel(
            this,
            ModWhitelistManager.REQUEST_CHANNEL,
            WhitelistListener(this),
        )
        // Diawars Admin client mod: handshake, admin-only registration and GUI data pulls.
        server.messenger.registerIncomingPluginChannel(this, AdminModListener.HANDSHAKE_CHANNEL, AdminModListener(this))
        server.messenger.registerIncomingPluginChannel(this, AdminModListener.CLIENT_INFO_CHANNEL, AdminModListener(this))
        server.messenger.registerIncomingPluginChannel(this, AdminModListener.FETCH_CHANNEL, AdminModListener(this))
        server.messenger.registerOutgoingPluginChannel(this, AdminModListener.ACK_CHANNEL)
        server.messenger.registerOutgoingPluginChannel(this, AdminModListener.OPEN_CHANNEL)
        server.messenger.registerOutgoingPluginChannel(this, AdminModListener.DATA_CHANNEL)

        // Player menu client GUI: open/fetch/data/action + image previews (inventory fallback stays).
        server.messenger.registerOutgoingPluginChannel(this, MenuModListener.OPEN_CHANNEL)
        server.messenger.registerOutgoingPluginChannel(this, MenuModListener.DATA_CHANNEL)
        server.messenger.registerOutgoingPluginChannel(this, MenuModListener.PREVIEW_DATA_CHANNEL)
        server.messenger.registerIncomingPluginChannel(this, MenuModListener.FETCH_CHANNEL, MenuModListener(this))
        server.messenger.registerIncomingPluginChannel(this, MenuModListener.ACTION_CHANNEL, MenuModListener(this))
        server.messenger.registerIncomingPluginChannel(this, MenuModListener.PREVIEW_REQ_CHANNEL, MenuModListener(this))
        server.messenger.registerIncomingPluginChannel(this, MenuModListener.PAGE_SIZE_CHANNEL, MenuModListener(this))

        getCommand("teamzones")?.setExecutor(TeamZonesCommand(this))
        getCommand("pvp")?.setExecutor(PvPCommand(this))
        getCommand("scores")?.setExecutor(ScoresCommand(this))
        getCommand("menu")?.setExecutor(MenuCommand(this))
        getCommand("selfkill")?.setExecutor(SelfKillCommand(this))
        getCommand("event")?.setExecutor(EventCommand(this))
        getCommand("lobby")?.setExecutor(LobbyCommand(this))
        getCommand("inv")?.setExecutor(InvCommand(this))
        getCommand("vault")?.setExecutor(VaultCommand(this))
        getCommand("bug")?.setExecutor(BugCommand(this))
        getCommand("admin")?.setExecutor(AdminCommand(this))
        getCommand("image")?.setExecutor(ImageCommand(this))
        getCommand("report")?.setExecutor(ReportCommand(this))
        getCommand("nightvision")?.setExecutor(NightVisionCommand(this))
        getCommand("mods")?.setExecutor(ModsCommand(this))
        getCommand("playtime")?.setExecutor(PlaytimeCommand(this))
        getCommand("countdown")?.setExecutor(CountdownCommand(this))

        if (config.getBoolean("border.enabled", true)) {
            borderManager.startBorderDisplay()
        }

        val worlds = getWorlds()
        for (world in worlds) {
            world.setGameRule(GameRules.KEEP_INVENTORY, true)
        }

        logger.info("The Diawars-Plugin got activated!")
    }

    private fun startStoreFlushTask() {
        val intervalTicks = config.getInt("storage.flush-interval-seconds", 30).coerceAtLeast(1) * 20L
        server.scheduler.runTaskTimer(this, Runnable { store.flushDirty() }, intervalTicks, intervalTicks)
    }

    fun reloadPluginConfigs() {
        reloadConfig()
        leaderboardManager.loadConfig()
        teamManager.loadTeamsFromConfig()
        vaultManager.loadFromConfig()
        modWhitelistManager.loadFromConfig()
        nightVisionManager.refreshGlobalState()

        if (config.getBoolean("border.enabled", true)) {
            borderManager.startBorderDisplay()
        } else {
            borderManager.stopBorderDisplay()
        }
    }

    override fun onDisable() {
        if (::eventManager.isInitialized) eventManager.saveActiveInventories()
        if (::playtimeManager.isInitialized) playtimeManager.saveActiveOnShutdown()
        if (::store.isInitialized) store.flushAllNow()
        if (::diamondLogManager.isInitialized) diamondLogManager.flushSync()
        if (::database.isInitialized) database.close()
        server.scheduler.cancelTasks(this)
        logger.info("The Diawars-Plugin got deactivated!")
    }

    /**
     * Opens the shared SQLite database before any store is constructed.
     * Returns false when the database could not be opened (the plugin is then
     * disabled and [onEnable] stops before building any store).
     */
    private fun openDatabase(): Boolean {
        database = SqliteDatabase(this, java.io.File(dataFolder, "diawars.db"))
        return try {
            database.open()
            true
        } catch (e: Exception) {
            logger.severe("Could not open the database: ${e.message}")
            e.printStackTrace()
            server.pluginManager.disablePlugin(this)
            false
        }
    }
}
