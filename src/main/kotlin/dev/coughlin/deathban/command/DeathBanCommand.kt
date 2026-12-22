package dev.coughlin.deathban.command

import dev.coughlin.deathban.DeathBanPlugin
import dev.coughlin.deathban.config.Messages
import dev.coughlin.deathban.data.PlayerDataManager
import dev.coughlin.deathban.manager.BanManager
import dev.coughlin.deathban.manager.OffenseManager
import dev.coughlin.deathban.manager.SharedLivesManager
import dev.coughlin.deathban.manager.addLifeFrom
import dev.coughlin.deathban.util.ColorUtil
import dev.coughlin.deathban.webhook.DiscordWebhookClient
import net.kyori.adventure.text.Component
import org.bukkit.Bukkit
import org.bukkit.command.Command
import org.bukkit.command.CommandExecutor
import org.bukkit.command.CommandSender
import org.bukkit.entity.Player

class DeathBanCommand(
    private val plugin: DeathBanPlugin,
    private val messages: Messages,
    private val dataManager: PlayerDataManager,
    private val offenseManager: OffenseManager,
    private val banManager: BanManager,
) : CommandExecutor {
    override fun onCommand(
        sender: CommandSender,
        command: Command,
        label: String,
        args: Array<String>,
    ): Boolean {
        if (args.isEmpty()) {
            return handleHelp(sender)
        }

        when (args[0].lowercase()) {
            "help" -> return handleHelp(sender)
            "check" -> return handleCheck(sender, args)
            "history" -> return handleHistory(sender, args)
            "reset" -> return handleReset(sender, args)
            "pardon" -> return handlePardon(sender, args)
            "lives" -> return handleLives(sender, args)
            "team" -> return handleTeam(sender, args)
            "theme" -> return handleTheme(sender, args)
            "reload" -> return handleReload(sender)
            "webhook" -> return handleWebhook(sender, args)
            else -> {
                sender.sendMessage(
                    messages.getInvalidUsage("/deathban <help|check|history|reset|pardon|lives|team|theme|webhook|reload>"),
                )
                return true
            }
        }
    }

    private fun handleHelp(sender: CommandSender): Boolean {
        if (!sender.hasPermission("deathban.use")) {
            sender.sendMessage(messages.getNoPermission())
            return true
        }
        sender.sendMessage(messages.getHelp())
        if (sender.hasPermission("deathban.admin")) {
            sender.sendMessage(messages.get("history.help"))
            sender.sendMessage(messages.get("webhook.help"))
        }
        return true
    }

    private fun handleHistory(
        sender: CommandSender,
        args: Array<String>,
    ): Boolean {
        if (!sender.hasPermission("deathban.admin")) {
            sender.sendMessage(messages.getNoPermission())
            return true
        }
        val page = if (args.size < 3) 1 else args[2].toIntOrNull()
        if (args.size !in 2..3 || page == null || page < 1) {
            sender.sendMessage(messages.getInvalidUsage("/deathban history <player> [page]"))
            return true
        }
        @Suppress("DEPRECATION")
        val target = Bukkit.getOfflinePlayer(args[1])
        val data = dataManager.get(target.uniqueId)?.snapshot()
        if (data?.currentBan != null && !data.isBanned()) {
            data.clearExpiredBan()
            dataManager.save(data)
        }
        val entries =
            data
                ?.history
                ?.asReversed()
                ?.toList()
                .orEmpty()
        val pages = ((entries.size + 9) / 10).coerceAtLeast(1)
        if (page > pages) {
            sender.sendMessage(messages.getInvalidUsage("/deathban history ${args[1]} <1-$pages>"))
            return true
        }
        sender.sendMessage(messages.prefixed("history.header", "player" to args[1], "page" to page, "pages" to pages))
        if (entries.isEmpty()) sender.sendMessage(messages.get("history.empty"))
        entries.drop((page - 1) * 10).take(10).forEach { entry ->
            val ban = entry.ban
            sender.sendMessage(
                messages.get(
                    "history.entry",
                    "time" to entry.timestamp,
                    "action" to entry.action,
                    "cause" to (ban?.let { messages.causeName(it.damageType) ?: it.deathCause } ?: "-"),
                    "duration" to (
                        ban?.let {
                            dev.coughlin.deathban.util.TimeUtil
                                .formatDuration(java.time.Duration.between(it.startTime, it.endTime))
                        } ?: "-"
                    ),
                    "offense" to (ban?.offenseLevel ?: 0),
                    "pool" to (ban?.poolId ?: "-"),
                    "actor" to (entry.actor ?: "-"),
                ),
            )
        }
        return true
    }

    private fun handleCheck(
        sender: CommandSender,
        args: Array<String>,
    ): Boolean {
        // Check self
        if (args.size == 1) {
            if (!sender.hasPermission("deathban.check")) {
                sender.sendMessage(messages.getNoPermission())
                return true
            }
            if (sender !is Player) {
                sender.sendMessage(messages.get("errors.console-only-player"))
                return true
            }

            val data = dataManager.getOrCreate(sender.uniqueId)
            val deathsInWindow = offenseManager.getDeathsInWindow(data)

            if (data.isBanned()) {
                sender.sendMessage(messages.getCheckBanned(sender.name, data.currentBan!!))
            } else {
                sender.sendMessage(
                    messages.getCheckSelf(
                        data.offenseLevel,
                        deathsInWindow,
                        plugin.settings.maxDeathsInWindow,
                    ),
                )
            }
            plugin.settings.graceRemaining(sender.firstPlayed)?.let { sender.sendMessage(messages.getGraceCheckSelf(it)) }
            return true
        }

        // Check other player
        if (!sender.hasPermission("deathban.check.others")) {
            sender.sendMessage(messages.getNoPermission())
            return true
        }

        val targetName = args[1]

        @Suppress("DEPRECATION")
        val target = Bukkit.getOfflinePlayer(targetName)

        if (!target.hasPlayedBefore() && !target.isOnline) {
            sender.sendMessage(messages.getPlayerNotFound(targetName))
            return true
        }

        val grace = plugin.settings.graceRemaining(target.firstPlayed)
        val data = dataManager.get(target.uniqueId)
        if (data == null) {
            sender.sendMessage(messages.getCheckOther(targetName, 0, 0, plugin.settings.maxDeathsInWindow))
            grace?.let { sender.sendMessage(messages.getGraceCheckOther(targetName, it)) }
            return true
        }

        val deathsInWindow = offenseManager.getDeathsInWindow(data)

        if (data.isBanned()) {
            sender.sendMessage(messages.getCheckBanned(targetName, data.currentBan!!))
        } else {
            sender.sendMessage(
                messages.getCheckOther(
                    targetName,
                    data.offenseLevel,
                    deathsInWindow,
                    plugin.settings.maxDeathsInWindow,
                ),
            )
        }
        grace?.let { sender.sendMessage(messages.getGraceCheckOther(targetName, it)) }
        return true
    }

    private fun handleReset(
        sender: CommandSender,
        args: Array<String>,
    ): Boolean {
        if (!sender.hasPermission("deathban.admin")) {
            sender.sendMessage(messages.getNoPermission())
            return true
        }

        if (args.size < 2) {
            sender.sendMessage(messages.getInvalidUsage("/deathban reset <player>"))
            return true
        }

        val targetName = args[1]

        @Suppress("DEPRECATION")
        val target = Bukkit.getOfflinePlayer(targetName)

        if (!target.hasPlayedBefore() && !target.isOnline) {
            sender.sendMessage(messages.getPlayerNotFound(targetName))
            return true
        }

        banManager.reset(target.uniqueId, sender.name)
        sender.sendMessage(messages.getResetSuccess(targetName))
        plugin.logger.info("${sender.name} reset offense data for $targetName")
        return true
    }

    private fun handlePardon(
        sender: CommandSender,
        args: Array<String>,
    ): Boolean {
        if (!sender.hasPermission("deathban.admin")) {
            sender.sendMessage(messages.getNoPermission())
            return true
        }

        if (args.size < 2) {
            sender.sendMessage(messages.getInvalidUsage("/deathban pardon <player>"))
            return true
        }

        val targetName = args[1]

        @Suppress("DEPRECATION")
        val target = Bukkit.getOfflinePlayer(targetName)

        if (!target.hasPlayedBefore() && !target.isOnline) {
            sender.sendMessage(messages.getPlayerNotFound(targetName))
            return true
        }

        if (banManager.pardon(target.uniqueId, sender.name, target.name ?: targetName)) {
            sender.sendMessage(messages.getPardonSuccess(targetName))
            plugin.logger.info("${sender.name} pardoned $targetName")
        } else {
            sender.sendMessage(messages.getPardonNotBanned(targetName))
        }
        return true
    }

    private fun handleLives(
        sender: CommandSender,
        args: Array<String>,
    ): Boolean {
        if (!sender.hasPermission("deathban.use")) {
            sender.sendMessage(messages.getNoPermission())
            return true
        }

        val manager = plugin.sharedLivesManager
        if (manager == null) {
            sender.sendMessage(messages.prefixed("errors.shared-mode-disabled"))
            return true
        }

        // /deathban lives - show pool status
        if (args.size == 1) {
            val pool =
                if (sender is Player) {
                    manager.getPoolForPlayer(sender.uniqueId) ?: manager.getGlobalPool()
                } else {
                    manager.getGlobalPool()
                }
            sender.sendMessage(messages.getPoolStatus(pool.id, pool.lives, pool.maxLives))
            return true
        }

        when (args[1].lowercase()) {
            "add" -> {
                if (!sender.hasPermission("deathban.lives.add")) {
                    sender.sendMessage(messages.getNoPermission())
                    return true
                }
                if (sender !is Player) {
                    sender.sendMessage(messages.get("errors.console-only-player"))
                    return true
                }
                val added = manager.addLifeFrom(sender.uniqueId, sender.name, plugin.webhook)
                if (added != null) {
                    sender.sendMessage(messages.getLifeAdded(added.lives, added.maxLives))
                } else {
                    val pool = manager.getPoolForPlayer(sender.uniqueId) ?: manager.getGlobalPool()
                    sender.sendMessage(messages.getPoolFull(pool.maxLives))
                }
            }
            "set" -> {
                if (!sender.hasPermission("deathban.admin")) {
                    sender.sendMessage(messages.getNoPermission())
                    return true
                }
                if (args.size < 3) {
                    sender.sendMessage(messages.getInvalidUsage("/deathban lives set <amount>"))
                    return true
                }
                val amount = args[2].toIntOrNull()
                if (amount == null || amount < 0) {
                    sender.sendMessage(messages.getInvalidUsage("/deathban lives set <amount>"))
                    return true
                }
                val pool = manager.getGlobalPool()
                val before = pool.lives
                manager.setLives(pool.id, amount)
                sender.sendMessage(messages.getPoolStatus(pool.id, pool.lives, pool.maxLives))
                if (pool.lives != before) plugin.webhook.livesSet(sender.name, pool.id, pool.lives, pool.maxLives)
            }
            else -> {
                sender.sendMessage(messages.getInvalidUsage("/deathban lives [add|set <amount>]"))
            }
        }
        return true
    }

    private fun handleTeam(
        sender: CommandSender,
        args: Array<String>,
    ): Boolean {
        if (sender !is Player) {
            sender.sendMessage(messages.get("errors.console-only-player"))
            return true
        }

        if (!sender.hasPermission("deathban.use")) {
            sender.sendMessage(messages.getNoPermission())
            return true
        }

        if (!sender.hasPermission("deathban.team.manage")) {
            sender.sendMessage(messages.getNoPermission())
            return true
        }

        val manager = plugin.sharedLivesManager
        if (manager == null) {
            sender.sendMessage(messages.prefixed("errors.shared-mode-disabled"))
            return true
        }

        if (!plugin.settings.sharedLivesAllowTeams) {
            sender.sendMessage(messages.getTeamsDisabled())
            return true
        }

        if (args.size < 2) {
            sender.sendMessage(messages.getInvalidUsage("/deathban team <create|join|leave> [name]"))
            return true
        }

        when (args[1].lowercase()) {
            "create" -> {
                if (args.size < 3) {
                    sender.sendMessage(messages.getInvalidUsage("/deathban team create <name>"))
                    return true
                }
                val teamName = args[2].lowercase()
                if (!SharedLivesManager.isValidTeamId(teamName)) {
                    sender.sendMessage(messages.prefixed("errors.invalid-team-name"))
                    return true
                }
                val pool = manager.createTeamPool(teamName, sender.uniqueId)
                if (pool != null) {
                    sender.sendMessage(messages.getTeamCreated(teamName))
                } else {
                    sender.sendMessage(messages.getTeamExists())
                }
            }
            "join" -> {
                if (args.size < 3) {
                    sender.sendMessage(messages.getInvalidUsage("/deathban team join <name>"))
                    return true
                }
                val teamName = args[2].lowercase()
                if (!SharedLivesManager.isValidTeamId(teamName) || manager.getPool(teamName) == null) {
                    sender.sendMessage(messages.getTeamNotFound(teamName))
                    return true
                }
                manager.joinPool(sender.uniqueId, teamName)
                sender.sendMessage(messages.getTeamJoined(teamName))
            }
            "leave" -> {
                if (manager.leavePool(sender.uniqueId)) {
                    sender.sendMessage(messages.getTeamLeft())
                } else {
                    sender.sendMessage(messages.getNoPool())
                }
            }
            else -> {
                sender.sendMessage(messages.getInvalidUsage("/deathban team <create|join|leave> [name]"))
            }
        }
        return true
    }

    private fun handleTheme(
        sender: CommandSender,
        args: Array<String>,
    ): Boolean {
        if (!sender.hasPermission("deathban.use")) {
            sender.sendMessage(messages.getNoPermission())
            return true
        }

        val themeManager = plugin.themeManager

        // /deathban theme - show current theme and list available
        if (args.size == 1) {
            val active = themeManager.getActiveTheme()
            val available = themeManager.getAvailableThemeIds()
            sender.sendMessage(messages.prefixed("theme.current", "theme" to active.name))
            sender.sendMessage(messages.get("theme.available", "themes" to available.joinToString(", ")))
            return true
        }

        when (args[1].lowercase()) {
            "list" -> {
                val themes = themeManager.getAllThemes()
                sender.sendMessage(messages.prefixed("theme.list-header"))
                themes.forEach { theme ->
                    val active =
                        if (theme.id == themeManager.getActiveThemeId()) {
                            ColorUtil.component(" &a(active)")
                        } else {
                            Component.empty()
                        }
                    sender.sendMessage(
                        messages.get(
                            "theme.list-item",
                            "id" to theme.id,
                            "name" to theme.name,
                            "author" to theme.author,
                            "active" to active,
                        ),
                    )
                }
            }
            "set" -> {
                if (!sender.hasPermission("deathban.admin")) {
                    sender.sendMessage(messages.getNoPermission())
                    return true
                }
                if (args.size < 3) {
                    sender.sendMessage(messages.getInvalidUsage("/deathban theme set <id>"))
                    return true
                }
                val themeId = args[2].lowercase()
                if (themeManager.setActiveTheme(themeId)) {
                    sender.sendMessage(messages.prefixed("theme.set-success", "theme" to themeManager.getActiveTheme().name))
                    plugin.logger.info("${sender.name} changed theme to: $themeId")
                } else {
                    sender.sendMessage(messages.prefixed("theme.not-found", "id" to themeId))
                }
            }
            "preview" -> {
                if (sender !is Player) {
                    sender.sendMessage(messages.get("errors.console-only-player"))
                    return true
                }
                if (args.size < 3) {
                    sender.sendMessage(messages.getInvalidUsage("/deathban theme preview <id>"))
                    return true
                }
                val themeId = args[2].lowercase()
                val theme = themeManager.getTheme(themeId)
                if (theme == null) {
                    sender.sendMessage(messages.prefixed("theme.not-found", "id" to themeId))
                    return true
                }
                // Show preview
                sender.showTitle(ColorUtil.title(theme.getBanTitle(), theme.getBanSubtitle("1h 30m")))
                sender.sendMessage(messages.prefixed("theme.preview", "theme" to theme.name))
            }
            else -> {
                sender.sendMessage(messages.getInvalidUsage("/deathban theme [list|set <id>|preview <id>]"))
            }
        }
        return true
    }

    private fun handleWebhook(
        sender: CommandSender,
        args: Array<String>,
    ): Boolean {
        if (!sender.hasPermission("deathban.admin")) {
            sender.sendMessage(messages.getNoPermission())
            return true
        }
        val webhook = plugin.webhook
        val status = webhook.status()
        val url = status.url
        if (url == null) {
            sender.sendMessage(messages.prefixed("webhook.disabled"))
            return true
        }
        when (args.getOrNull(1)?.lowercase()) {
            null, "status" ->
                sender.sendMessage(
                    messages.prefixed(
                        "webhook.status",
                        "url" to url,
                        "queued" to status.queued,
                        "sent" to status.sent,
                        "dropped" to status.dropped,
                        "failed" to status.failed,
                    ),
                )
            "test" -> {
                webhook.test(sender.name) { outcome ->
                    sender.sendMessage(
                        when (outcome) {
                            is DiscordWebhookClient.Outcome.Sent -> messages.prefixed("webhook.test-sent", "status" to outcome.status)
                            is DiscordWebhookClient.Outcome.Failed -> messages.prefixed("webhook.test-failed", "reason" to outcome.reason)
                            DiscordWebhookClient.Outcome.Dropped ->
                                messages.prefixed(
                                    "webhook.test-failed",
                                    "reason" to "the queue is full",
                                )
                        },
                    )
                }
                sender.sendMessage(messages.prefixed("webhook.test-queued", "url" to url))
            }
            else -> sender.sendMessage(messages.getInvalidUsage("/deathban webhook [status|test]"))
        }
        return true
    }

    private fun handleReload(sender: CommandSender): Boolean {
        if (!sender.hasPermission("deathban.admin")) {
            sender.sendMessage(messages.getNoPermission())
            return true
        }

        val warnings =
            try {
                plugin.reload()
            } catch (e: IllegalArgumentException) {
                sender.sendMessage(
                    messages.prefixed(
                        "errors.invalid-config",
                        "detail" to (e.message ?: "invalid configuration"),
                    ),
                )
                plugin.logger.warning("Rejected configuration reload: ${e.message}")
                return true
            }
        sender.sendMessage(messages.getReloadSuccess())
        // A reload from a phone showed "reloaded" while a typo did nothing; the warnings
        // went only to the console.
        warnings.take(MAX_RELOAD_WARNINGS).forEach { sender.sendMessage(messages.get("commands.reload-warning", "warning" to it)) }
        if (warnings.size > MAX_RELOAD_WARNINGS) {
            sender.sendMessage(
                messages.get(
                    "commands.reload-warning",
                    "warning" to "...and ${warnings.size - MAX_RELOAD_WARNINGS} more in the console",
                ),
            )
        }
        plugin.logger.info("Configuration reloaded by ${sender.name}")
        return true
    }

    private companion object {
        const val MAX_RELOAD_WARNINGS = 8
    }
}
