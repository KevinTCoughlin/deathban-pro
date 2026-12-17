package dev.coughlin.deathban

import dev.coughlin.deathban.command.DeathBanCommand
import dev.coughlin.deathban.command.DeathBanTabCompleter
import dev.coughlin.deathban.config.BanMode
import dev.coughlin.deathban.config.ConfigKeys
import dev.coughlin.deathban.config.DamageTypes
import dev.coughlin.deathban.config.Messages
import dev.coughlin.deathban.config.Settings
import dev.coughlin.deathban.config.reloadSettings
import dev.coughlin.deathban.config.requireValidYaml
import dev.coughlin.deathban.data.PlayerDataManager
import dev.coughlin.deathban.listener.DeathListener
import dev.coughlin.deathban.listener.JoinListener
import dev.coughlin.deathban.manager.BanManager
import dev.coughlin.deathban.manager.DeathBanService
import dev.coughlin.deathban.manager.EventCaller
import dev.coughlin.deathban.manager.ExpiryWatcher
import dev.coughlin.deathban.manager.OffenseManager
import dev.coughlin.deathban.manager.SharedLivesManager
import dev.coughlin.deathban.theme.ThemeManager
import dev.coughlin.deathban.util.ColorUtil
import dev.coughlin.deathban.util.UpdateChecker
import dev.coughlin.deathban.webhook.WebhookNotifier
import net.kyori.adventure.text.Component
import org.bstats.bukkit.Metrics
import org.bstats.charts.SimplePie
import org.bstats.charts.SingleLineChart
import org.bukkit.event.HandlerList
import org.bukkit.event.player.PlayerKickEvent
import org.bukkit.plugin.java.JavaPlugin
import java.io.File

class DeathBanPlugin : JavaPlugin() {
    lateinit var settings: Settings
        private set

    lateinit var messages: Messages
        private set

    lateinit var dataManager: PlayerDataManager
        private set

    lateinit var offenseManager: OffenseManager
        private set

    lateinit var banManager: BanManager
        private set

    var sharedLivesManager: SharedLivesManager? = null
        private set

    lateinit var themeManager: ThemeManager
        private set

    lateinit var webhook: WebhookNotifier
        private set

    /** Fires the plugin API's events, on the server thread. */
    val events: EventCaller = EventCaller.bukkit { server }

    lateinit var expiries: ExpiryWatcher
        private set

    private lateinit var joinListener: JoinListener
    private var unregisterExpansion: (() -> Unit)? = null
    private var updateNotification: Component? = null

    override fun onEnable() {
        // Save default configs
        saveDefaultConfig()
        if (!File(dataFolder, "messages.yml").exists()) {
            saveResource("messages.yml", false)
        }

        // Initialize configuration. Invalid files disable the plugin with one message
        // instead of continuing with a half-initialized server.
        try {
            requireValidYaml(File(dataFolder, "config.yml"))
            settings = Settings(config, DamageTypes.fromRegistry())
        } catch (e: IllegalArgumentException) {
            logger.severe("Invalid config.yml: ${e.message}")
            logger.severe("DeathBan Pro was not enabled. Fix plugins/DeathBanPro/config.yml and restart.")
            server.pluginManager.disablePlugin(this)
            return
        }
        messages = Messages(File(dataFolder, "messages.yml"), logger)
        warnUnknownCauseNames()
        unknownKeys().forEach(logger::warning)
        // Worlds other plugins load (Multiverse) exist once every plugin is enabled.
        server.scheduler.runTask(this, Runnable { unknownWorlds().forEach(logger::warning) })

        // Initialize theme manager
        themeManager = ThemeManager(dataFolder, logger)
        if (!themeManager.setActiveTheme(settings.themeId)) {
            logger.warning("Theme '${settings.themeId}' not found, using default")
        }

        // Initialize data manager
        dataManager = PlayerDataManager(dataFolder, logger, this)

        // Discord notifications run on their own thread; this only starts it when configured.
        webhook = WebhookNotifier(this, logger, messages, dataManager)
        webhook.configure(settings.webhook)
        expiries = ExpiryWatcher(dataManager, events, runAsync = { server.scheduler.runTaskAsynchronously(this, it) })
        server.scheduler.runTaskTimer(
            this,
            Runnable {
                webhook.checkExpiries()
                expiries.check()
            },
            EXPIRY_CHECK_TICKS,
            EXPIRY_CHECK_TICKS,
        )

        // Initialize managers
        offenseManager = OffenseManager(settings)
        banManager = BanManager(this, settings, messages, dataManager)

        // Initialize shared lives manager if in shared mode
        if (settings.mode == BanMode.SHARED) {
            sharedLivesManager =
                SharedLivesManager(
                    dataFolder,
                    logger,
                    settings.sharedLivesDefault,
                    settings.sharedLivesMax,
                    this,
                    events,
                )
        }

        // The plugin API. It reads the managers on each call, so it survives reload.
        DeathBanService.register(server.servicesManager, this)

        // Register listeners
        registerListeners()

        // Register commands
        registerCommands()

        if (server.pluginManager.isPluginEnabled("PlaceholderAPI")) {
            val expansion =
                Class
                    .forName("dev.coughlin.deathban.integration.DeathBanExpansion")
                    .getConstructor(DeathBanPlugin::class.java)
                    .newInstance(this)
            val registered = expansion.javaClass.getMethod("register").invoke(expansion) as Boolean
            if (registered) {
                unregisterExpansion = { expansion.javaClass.getMethod("unregister").invoke(expansion) }
                logger.info("PlaceholderAPI expansion registered")
            } else {
                logger.warning("Could not register PlaceholderAPI expansion")
            }
        }

        // Initialize metrics
        if (settings.metrics) {
            initializeMetrics()
        }

        // Check for updates
        if (settings.updateCheck) {
            checkForUpdates()
        }

        // Process any pending bans from crash recovery
        processPendingBans()

        logger.info("DeathBan Pro v${pluginMeta.version} enabled!")
        logger.info("Mode: ${settings.mode.name.lowercase()}")
        logger.info("Theme: ${themeManager.getActiveTheme().name}")
        if (settings.mode == BanMode.INDIVIDUAL) {
            logger.info("Rolling window: ${if (settings.rollingWindowEnabled) "enabled" else "disabled"}")
            logger.info("Max deaths before ban: ${settings.maxDeathsInWindow}")
        } else {
            val pool = sharedLivesManager!!.getGlobalPool()
            logger.info("Shared lives: ${pool.lives}/${pool.maxLives}")
        }
    }

    override fun onDisable() {
        // Enable can fail before managers exist. Bukkit still calls onDisable after that.
        server.scheduler.cancelTasks(this)
        server.servicesManager.unregisterAll(this)
        HandlerList.unregisterAll(this)
        unregisterExpansion?.invoke()
        unregisterExpansion = null
        if (this::dataManager.isInitialized) {
            dataManager.saveAll()
            dataManager.clearCache()
        }
        sharedLivesManager?.saveAll()
        // Gives queued Discord messages up to two seconds, then stops the thread.
        if (this::webhook.isInitialized) {
            webhook.shutdown()
        }
        if (this::themeManager.isInitialized) {
            themeManager.close()
        }
        logger.info("DeathBan Pro disabled")
    }

    /**
     * Reloads every file. Returns the warnings it logged about config.yml (unknown keys,
     * unknown worlds), so /deathban reload can show them to whoever ran it.
     */
    fun reload(): List<String> {
        settings =
            reloadSettings({ config }, DamageTypes.fromRegistry()) {
                // Bukkit loads a file it cannot parse as empty. Report the YAML error instead.
                requireValidYaml(File(dataFolder, "config.yml"))
                reloadConfig()
            }
        messages.reload()
        warnUnknownCauseNames()
        themeManager.reload()
        if (!themeManager.setActiveTheme(settings.themeId)) {
            // Startup warns and uses the default. Reload kept whatever theme was active, silently.
            themeManager.setActiveTheme("default")
            logger.warning("Theme '${settings.themeId}' not found, using default")
        }
        webhook.configure(settings.webhook)
        dataManager.saveAll()
        dataManager.clearCache()

        // Rebuild managers so they pick up the new Settings
        offenseManager = OffenseManager(settings)
        banManager = BanManager(this, settings, messages, dataManager)

        // Rebuild shared lives manager based on current mode
        sharedLivesManager?.saveAll()
        sharedLivesManager =
            if (settings.mode == BanMode.SHARED) {
                SharedLivesManager(
                    dataFolder,
                    logger,
                    settings.sharedLivesDefault,
                    settings.sharedLivesMax,
                    this,
                    events,
                )
            } else {
                null
            }

        // Re-register listeners and commands with the new manager instances
        unregisterListeners()
        registerListeners()
        registerCommands()

        return (unknownKeys() + unknownWorlds()).onEach(logger::warning)
    }

    private fun unknownKeys(): List<String> = config.defaults?.let { ConfigKeys.unknown(config, it) }.orEmpty()

    private fun unknownWorlds(): List<String> = ConfigKeys.unknownWorlds(settings, server.worlds.map { it.name })

    /**
     * Cause names in messages.yml only change wording, so a damage type the server does
     * not know is a warning, not a refused file. config.yml's death-causes rules are
     * refused instead.
     */
    private fun warnUnknownCauseNames() {
        val known = DamageTypes.fromRegistry()
        val unknown = messages.causeNameKeys().filter { DamageTypes.normalize(it) !in known }
        if (unknown.isNotEmpty()) {
            logger.warning(
                "messages.yml death-causes.names: unknown damage type ${unknown.joinToString { "'$it'" }}; " +
                    "those names are never shown. Use Minecraft's damage types, such as out_of_world or player_attack.",
            )
        }
    }

    private fun unregisterListeners() {
        HandlerList.unregisterAll(this)
    }

    private fun registerListeners() {
        val deathListener =
            DeathListener(
                this,
                settings,
                messages,
                dataManager,
                offenseManager,
                banManager,
                sharedLivesManager,
                webhook,
            )
        joinListener = JoinListener(this, messages, dataManager, settings = settings)

        server.pluginManager.registerEvents(deathListener, this)
        server.pluginManager.registerEvents(joinListener, this)
    }

    private fun registerCommands() {
        val command = getCommand("deathban") ?: return
        val executor = DeathBanCommand(this, messages, dataManager, offenseManager, banManager)
        val tabCompleter = DeathBanTabCompleter(this, dataManager, banManager)

        command.setExecutor(executor)
        command.tabCompleter = tabCompleter
    }

    private fun initializeMetrics() {
        if (BSTATS_PLUGIN_ID == 0) {
            logger.info("bStats metrics disabled (plugin ID not configured)")
            return
        }

        val metrics = Metrics(this, BSTATS_PLUGIN_ID)

        metrics.addCustomChart(
            SimplePie("ban_mode") {
                settings.mode.name.lowercase()
            },
        )

        metrics.addCustomChart(
            SimplePie("active_theme") {
                themeManager.getActiveThemeId()
            },
        )

        metrics.addCustomChart(
            SimplePie("rolling_window") {
                if (settings.rollingWindowEnabled) "enabled" else "disabled"
            },
        )

        metrics.addCustomChart(
            SimplePie("max_deaths_threshold") {
                settings.maxDeathsInWindow.toString()
            },
        )

        metrics.addCustomChart(
            SingleLineChart("total_bans") {
                banManager.getTotalBansIssued()
            },
        )

        logger.info("bStats metrics initialized")
    }

    private fun checkForUpdates() {
        if (SPIGOT_RESOURCE_ID == 0) {
            logger.info("Update check disabled (SpigotMC resource ID not configured)")
            return
        }

        // Skip update check for SNAPSHOT/beta versions during development
        if (pluginMeta.version.contains("SNAPSHOT") || pluginMeta.version.contains("beta")) {
            logger.info("Skipping update check for development version")
            return
        }

        UpdateChecker(this, SPIGOT_RESOURCE_ID) { current, latest ->
            updateNotification =
                ColorUtil.component(
                    "&e[DeathBan Pro] &fUpdate available: &a$latest &f(running &c$current&f)",
                )
            logger.warning("━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━")
            logger.warning("  DeathBan Pro Update Available!")
            logger.warning("  Current: $current → Latest: $latest")
            logger.warning("  Download: https://spigotmc.org/resources/$SPIGOT_RESOURCE_ID")
            logger.warning("━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━")

            joinListener.updateNotification = updateNotification
        }.checkForUpdates()
    }

    private fun processPendingBans() {
        val pending = dataManager.getPendingBans()
        if (pending.isEmpty()) return

        logger.info("Processing ${pending.size} pending bans from previous session...")

        for (uuid in pending) {
            val player = server.getPlayer(uuid)
            if (player != null && player.isOnline) {
                val data = dataManager.get(uuid)
                // The 60-tick kick did not survive the crash. Kick the ban that was already
                // saved. Do not apply another one: an active currentBan is the ban to enforce.
                if (data?.isBanned() == true) {
                    player.kick(messages.getKickMessage(data.currentBan!!), PlayerKickEvent.Cause.PLUGIN)
                }
            }
            dataManager.removePendingBan(uuid)
        }
    }

    companion object {
        /**
         * bStats plugin ID. Register at https://bstats.org/getting-started
         * Set to 0 to disable metrics reporting.
         */
        const val BSTATS_PLUGIN_ID = 0

        /**
         * SpigotMC resource ID for update checking.
         * Set after publishing to SpigotMC. Set to 0 to disable update checks.
         */
        const val SPIGOT_RESOURCE_ID = 0

        /** How often ended bans are checked for the Discord expiry message and event: 10 seconds. */
        private const val EXPIRY_CHECK_TICKS = 200L
    }
}
