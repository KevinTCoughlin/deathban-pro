package dev.coughlin.deathban.command

import dev.coughlin.deathban.DeathBanPlugin
import dev.coughlin.deathban.data.PlayerDataManager
import dev.coughlin.deathban.data.SharedLivesPool
import dev.coughlin.deathban.manager.BanManager
import org.bukkit.Bukkit
import org.bukkit.command.Command
import org.bukkit.command.CommandSender
import org.bukkit.command.TabCompleter
import org.bukkit.plugin.IllegalPluginAccessException

class DeathBanTabCompleter(
    private val plugin: DeathBanPlugin,
    private val dataManager: PlayerDataManager,
    private val banManager: BanManager,
    // Monotonic: on the wall clock, a clock set back stopped every refresh until it caught up.
    private val nanoTime: () -> Long = System::nanoTime,
) : TabCompleter {
    @Volatile private var cachedStoredNames: List<String> = emptyList()

    @Volatile private var cachedBannedNames: List<String> = emptyList()

    @Volatile private var lastCacheRefresh: Long? = null

    override fun onTabComplete(
        sender: CommandSender,
        command: Command,
        alias: String,
        args: Array<String>,
    ): List<String> =
        when (args.size) {
            1 -> filterStartsWith(getSubcommands(sender), args[0])
            2 -> filterStartsWith(getSecondArg(sender, args[0]), args[1])
            3 -> filterStartsWith(getThirdArg(sender, args[0], args[1]), args[2])
            else -> emptyList()
        }

    private fun getSubcommands(sender: CommandSender): List<String> =
        buildList {
            if (sender.hasPermission("deathban.check")) add("check")
            if (sender.hasPermission("deathban.use")) {
                add("help")
                add("theme")
                if (plugin.sharedLivesManager != null) {
                    add("lives")
                    if (plugin.settings.sharedLivesAllowTeams && sender.hasPermission("deathban.team.manage")) add("team")
                }
            }
            if (sender.hasPermission("deathban.admin")) {
                add("history")
                add("reset")
                add("pardon")
                add("reload")
                add("webhook")
            }
        }

    private fun getSecondArg(
        sender: CommandSender,
        subcommand: String,
    ): List<String> =
        when (subcommand.lowercase()) {
            "check" ->
                if (sender.hasPermission("deathban.check.others")) {
                    getKnownPlayerNames()
                } else {
                    emptyList()
                }

            "reset", "history" ->
                if (sender.hasPermission("deathban.admin")) {
                    getKnownPlayerNames()
                } else {
                    emptyList()
                }

            "pardon" ->
                if (sender.hasPermission("deathban.admin")) {
                    getBannedPlayerNames()
                } else {
                    emptyList()
                }

            "lives" ->
                if (plugin.sharedLivesManager == null) {
                    emptyList()
                } else {
                    buildList {
                        if (sender.hasPermission("deathban.use") && sender.hasPermission("deathban.lives.add")) add("add")
                        if (sender.hasPermission("deathban.use") && sender.hasPermission("deathban.admin")) add("set")
                    }
                }

            "team" ->
                if (
                    plugin.sharedLivesManager != null &&
                    plugin.settings.sharedLivesAllowTeams &&
                    sender.hasPermission("deathban.use") &&
                    sender.hasPermission("deathban.team.manage")
                ) {
                    listOf("create", "join", "leave")
                } else {
                    emptyList()
                }

            "webhook" ->
                if (sender.hasPermission("deathban.admin")) listOf("status", "test") else emptyList()

            "theme" ->
                if (!sender.hasPermission("deathban.use")) {
                    emptyList()
                } else {
                    buildList {
                        add("list")
                        if (sender.hasPermission("deathban.admin")) add("set")
                        add("preview")
                    }
                }

            else -> emptyList()
        }

    @Suppress("UNUSED_PARAMETER")
    fun getThirdArg(
        sender: CommandSender,
        subcommand: String,
        secondArg: String,
    ): List<String> =
        when (subcommand.lowercase()) {
            "theme" ->
                if (!sender.hasPermission("deathban.use")) {
                    emptyList()
                } else {
                    when (secondArg.lowercase()) {
                        "set" ->
                            if (sender.hasPermission("deathban.admin")) {
                                plugin.themeManager.getAvailableThemeIds()
                            } else {
                                emptyList()
                            }
                        "preview" -> plugin.themeManager.getAvailableThemeIds()
                        else -> emptyList()
                    }
                }
            "team" ->
                if (
                    secondArg.equals("join", ignoreCase = true) &&
                    plugin.settings.sharedLivesAllowTeams &&
                    sender.hasPermission("deathban.use") &&
                    sender.hasPermission("deathban.team.manage")
                ) {
                    plugin.sharedLivesManager
                        ?.getAllPools()
                        ?.map { it.id }
                        ?.filter { it != SharedLivesPool.GLOBAL_POOL_ID }
                        .orEmpty()
                } else {
                    emptyList()
                }
            else -> emptyList()
        }

    private fun getKnownPlayerNames(): List<String> {
        val online = getOnlinePlayerNames()
        val seen = online.mapTo(HashSet()) { it.lowercase() }
        return online + getStoredPlayerNames().filter { seen.add(it.lowercase()) }
    }

    private fun getOnlinePlayerNames(): List<String> = Bukkit.getOnlinePlayers().map { it.name }

    /**
     * Returns cached stored player names, refreshing asynchronously if stale.
     * Avoids filesystem I/O on the main thread during tab completion.
     */
    private fun getStoredPlayerNames(): List<String> {
        refreshCacheIfStale()
        return cachedStoredNames
    }

    /**
     * Returns cached banned player names, refreshing asynchronously if stale.
     */
    private fun getBannedPlayerNames(): List<String> {
        refreshCacheIfStale()
        return cachedBannedNames
    }

    private fun refreshCacheIfStale() {
        val now = nanoTime()
        val last = lastCacheRefresh
        if (last != null && now - last < CACHE_TTL_NANOS) return
        lastCacheRefresh = now

        plugin.server.scheduler.runTaskAsynchronously(
            plugin,
            Runnable {
                if (!plugin.isEnabled) return@Runnable
                val storedUuids = dataManager.getAllStoredPlayers()
                val bannedUuids = banManager.getActiveBans()
                runOnMainThread {
                    cachedStoredNames = storedUuids.mapNotNull { Bukkit.getOfflinePlayer(it).name }
                    cachedBannedNames = bannedUuids.mapNotNull { Bukkit.getOfflinePlayer(it).name }
                }
            },
        )
    }

    private fun runOnMainThread(task: Runnable) {
        if (!plugin.isEnabled) return
        try {
            plugin.server.scheduler.runTask(plugin, task)
        } catch (e: IllegalPluginAccessException) {
            plugin.logger.fine("Dropped tab-complete refresh after disable: ${e.message}")
        }
    }

    private fun filterStartsWith(
        options: List<String>,
        prefix: String,
    ): List<String> = options.filter { it.lowercase().startsWith(prefix.lowercase()) }

    companion object {
        private const val CACHE_TTL_NANOS = 30_000_000_000L // 30 seconds
    }
}
