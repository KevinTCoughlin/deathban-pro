package dev.coughlin.deathban.config

import dev.coughlin.deathban.data.BanRecord
import dev.coughlin.deathban.util.ColorUtil
import dev.coughlin.deathban.util.TimeUtil
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.TextReplacementConfig
import org.bukkit.configuration.file.YamlConfiguration
import java.io.File
import java.time.Duration
import java.util.logging.Logger
import java.util.regex.Pattern

class Messages(
    private val file: File,
    private val logger: Logger = Logger.getLogger(Messages::class.java.name),
) {
    private var config: YamlConfiguration = load()
    private var causeNames: Map<String, String> = loadCauseNames(config)

    private fun load(): YamlConfiguration =
        try {
            YamlConfiguration.loadConfiguration(file)
        } catch (e: RuntimeException) {
            // loadConfiguration logs a syntax error and reads the file as empty, but a tag
            // got through and broke startup and reload: `ignored: !Not counted` as
            // SnakeYAML's YAMLException, `prefix: !!int x` as a NumberFormatException.
            logger.severe("Cannot load ${file.name}, so the default messages are used: ${e.message?.lineSequence()?.firstOrNull()}")
            YamlConfiguration()
        }.also { loaded ->
            Messages::class.java.getResourceAsStream("/messages.yml")?.reader()?.use { reader ->
                loaded.setDefaults(YamlConfiguration.loadConfiguration(reader))
            }
        }

    val prefix: Component
        get() = ColorUtil.component(config.getString("prefix") ?: "&8[&cDeathBan&8]&r ")

    fun reload() {
        config = load()
        causeNames = loadCauseNames(config)
    }

    fun get(path: String): Component = render(config.getString(path) ?: "Missing message: $path")

    fun get(
        path: String,
        vararg replacements: Pair<String, Any>,
    ): Component = render(config.getString(path) ?: "Missing message: $path", replacements)

    fun prefixed(
        path: String,
        vararg replacements: Pair<String, Any>,
    ): Component = prefix.append(get(path, *replacements))

    /**
     * The value at [path] when the server owner changed it from the shipped default.
     * The active theme supplies the death-ban title, subtitle and kick text, and the
     * shipped messages.yml repeats the default theme's wording. So an unchanged value
     * must not hide the theme, and a changed one is the owner's choice and wins.
     */
    private fun edited(path: String): String? {
        val value = config.getString(path) ?: return null
        return value.takeIf { it != config.defaults?.getString(path) }
    }

    /** The death-ban title from messages.yml, or null to use the theme's. */
    fun editedBanTitle(): Component? = edited("ban.title")?.let { render(it) }

    /** The death-ban subtitle from messages.yml, or null to use the theme's. */
    fun editedBanSubtitle(duration: Duration): Component? =
        edited("ban.subtitle")?.let { render(it, arrayOf("duration" to TimeUtil.formatDuration(duration))) }

    /** The kick message from messages.yml, or null to use the theme's. */
    fun editedKickMessage(ban: BanRecord): Component? =
        edited("ban.kick-message")?.let {
            get(
                "ban.kick-message",
                "duration" to TimeUtil.formatDuration(Duration.between(ban.startTime, ban.endTime)),
                "offense_level" to ban.offenseLevel,
                "return_time" to TimeUtil.formatInstant(ban.endTime),
            )
        }

    /** The shared-lives kick message from messages.yml, or null to use the theme's. */
    fun editedSharedLivesKickMessage(
        duration: Duration,
        returnTime: String,
    ): Component? = edited("shared-lives.kick-message")?.let { getSharedLivesKickMessage(duration, returnTime) }

    /**
     * The Discord template at `discord.[key]`, unparsed. It is Discord markdown, not
     * MiniMessage; the webhook escapes the values it inserts into it.
     */
    fun discordTemplate(key: String): String = config.getString("discord.$key").orEmpty()

    /**
     * The name `death-causes.names` gives [damageType] (`minecraft:out_of_world` or its
     * short form `out_of_world`), or null when it has none. Plain text.
     */
    fun causeName(damageType: String?): String? {
        val type = damageType?.takeIf { it.isNotBlank() } ?: return null
        return causeNames[DamageTypes.normalize(type)]
    }

    private fun loadCauseNames(config: YamlConfiguration): Map<String, String> {
        val section = config.getConfigurationSection("death-causes.names") ?: return emptyMap()
        val names = linkedMapOf<String, String>()
        for (key in section.getKeys(false)) {
            val value = section.getString(key)?.takeIf { it.isNotBlank() } ?: continue
            names.putIfAbsent(DamageTypes.normalize(key), value)
        }
        return names
    }

    /** The configured name of a death cause, or the recorded cause in lower case (`fall`, `fire tick`). */
    fun causeText(
        legacyCause: String,
        damageType: String?,
    ): String = causeName(damageType) ?: legacyCause.lowercase().replace('_', ' ')

    /** The damage types `death-causes.names` names, as written. */
    fun causeNameKeys(): Set<String> = config.getConfigurationSection("death-causes.names")?.getKeys(false).orEmpty()

    /** Told to a player whose death was of an ignored cause, or null when the message is empty. */
    fun getCauseIgnored(cause: String): Component? =
        config.getString("death-causes.ignored")?.takeIf { it.isNotBlank() }?.let { prefixed("death-causes.ignored", "cause" to cause) }

    fun getBanTitle(): Component = get("ban.title")

    fun getBanSubtitle(duration: Duration): Component = get("ban.subtitle", "duration" to TimeUtil.formatDuration(duration))

    fun getKickMessage(ban: BanRecord): Component {
        val remaining = TimeUtil.durationUntil(ban.endTime)
        if (ban.poolId != null) {
            return getSharedLivesKickMessage(remaining, TimeUtil.formatInstant(ban.endTime))
        }
        return get(
            "ban.kick-message",
            "duration" to TimeUtil.formatDuration(remaining),
            "offense_level" to ban.offenseLevel,
            "return_time" to TimeUtil.formatInstant(ban.endTime),
        )
    }

    fun getReturnTitle(): Component = get("return.title")

    fun getReturnSubtitle(): Component = get("return.subtitle")

    fun getReturnMessage(): Component = prefixed("return.message")

    fun getWarningFinalLife(): Component = prefixed("warnings.final-life")

    fun getWarningNearLimit(remaining: Int): Component = prefixed("warnings.near-limit", "remaining" to remaining)

    fun getHelp(): Component = get("commands.help")

    fun getGraceDeath(remaining: Duration): Component = prefixed("grace.death", "remaining" to TimeUtil.formatDuration(remaining))

    fun getGraceJoin(remaining: Duration): Component = prefixed("grace.join", "remaining" to TimeUtil.formatDuration(remaining))

    fun getGraceCheckSelf(remaining: Duration): Component = prefixed("grace.check-self", "remaining" to TimeUtil.formatDuration(remaining))

    fun getGraceCheckOther(
        player: String,
        remaining: Duration,
    ): Component = prefixed("grace.check-other", "player" to player, "remaining" to TimeUtil.formatDuration(remaining))

    fun getCheckSelf(
        offenseLevel: Int,
        deaths: Int,
        max: Int,
    ): Component =
        prefixed(
            "commands.check-self",
            "offense_level" to offenseLevel,
            "deaths" to deaths,
            "max" to max,
        )

    fun getCheckOther(
        player: String,
        offenseLevel: Int,
        deaths: Int,
        max: Int,
    ): Component =
        prefixed(
            "commands.check-other",
            "player" to player,
            "offense_level" to offenseLevel,
            "deaths" to deaths,
            "max" to max,
        )

    fun getCheckBanned(
        player: String,
        ban: BanRecord,
    ): Component =
        prefixed(
            "commands.check-banned",
            "player" to player,
            "return_time" to TimeUtil.formatInstant(ban.endTime),
        )

    fun getResetSuccess(player: String): Component = prefixed("commands.reset-success", "player" to player)

    fun getPardonSuccess(player: String): Component = prefixed("commands.pardon-success", "player" to player)

    fun getPardonNotBanned(player: String): Component = prefixed("commands.pardon-not-banned", "player" to player)

    fun getPardonNotification(): Component = prefixed("commands.pardon-notification")

    fun getReloadSuccess(): Component = prefixed("commands.reload-success")

    fun getNoPermission(): Component = prefixed("errors.no-permission")

    fun getPlayerNotFound(player: String): Component = prefixed("errors.player-not-found", "player" to player)

    fun getInvalidUsage(usage: String): Component = prefixed("errors.invalid-usage", "usage" to usage)

    // Shared Lives messages
    fun getPoolStatus(
        pool: String,
        lives: Int,
        max: Int,
    ): Component =
        prefixed(
            "shared-lives.pool-status",
            "pool" to pool,
            "lives" to lives,
            "max" to max,
        )

    fun getLifeAdded(
        lives: Int,
        max: Int,
    ): Component = prefixed("shared-lives.life-added", "lives" to lives, "max" to max)

    fun getLifeConsumed(
        lives: Int,
        max: Int,
    ): Component = prefixed("shared-lives.life-consumed", "lives" to lives, "max" to max)

    fun getPoolEmpty(): Component = prefixed("shared-lives.pool-empty")

    fun getPoolFull(max: Int): Component = prefixed("shared-lives.pool-full", "max" to max)

    fun getNoPool(): Component = prefixed("shared-lives.no-pool")

    fun getTeamCreated(team: String): Component = prefixed("shared-lives.team-created", "team" to team)

    fun getTeamJoined(team: String): Component = prefixed("shared-lives.team-joined", "team" to team)

    fun getTeamLeft(): Component = prefixed("shared-lives.team-left")

    fun getTeamExists(): Component = prefixed("shared-lives.team-exists")

    fun getTeamNotFound(team: String): Component = prefixed("shared-lives.team-not-found", "team" to team)

    fun getTeamsDisabled(): Component = prefixed("shared-lives.teams-disabled")

    fun getSharedLivesKickMessage(
        duration: Duration,
        returnTime: String,
    ): Component =
        get(
            "shared-lives.kick-message",
            "duration" to TimeUtil.formatDuration(duration),
            "return_time" to returnTime,
        )

    /**
     * Formats the template before placeholder replacement, matching the previous
     * colorize-then-replace order. Replacement values are plain text unless the
     * caller already built a [Component].
     */
    private fun render(
        raw: String,
        replacements: Array<out Pair<String, Any>> = emptyArray(),
    ): Component {
        val rendered = ColorUtil.component(raw)
        if (replacements.isEmpty()) return rendered
        val values = linkedMapOf<String, Component>()
        for ((key, value) in replacements) {
            val replacement =
                when (value) {
                    is Component -> value
                    else -> Component.text(value.toString())
                }
            values.putIfAbsent("{$key}", replacement)
        }
        val pattern = Pattern.compile(values.keys.joinToString("|") { Pattern.quote(it) })
        return rendered.replaceText(
            TextReplacementConfig
                .builder()
                .match(pattern)
                .replacement { result, _ -> values.getValue(result.group()) }
                .build(),
        )
    }
}
