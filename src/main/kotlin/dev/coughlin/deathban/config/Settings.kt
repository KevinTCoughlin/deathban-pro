package dev.coughlin.deathban.config

import dev.coughlin.deathban.util.TimeUtil
import org.bukkit.configuration.InvalidConfigurationException
import org.bukkit.configuration.file.FileConfiguration
import org.bukkit.configuration.file.YamlConfiguration
import org.yaml.snakeyaml.error.YAMLException
import java.io.File
import java.time.Duration
import java.time.Instant
import java.util.Locale

enum class BanMode {
    INDIVIDUAL,
    SHARED,
}

/**
 * config.yml, validated. [damageTypes] are the damage type keys `death-causes` may name:
 * the server's registry at runtime, the Paper API's vanilla list by default.
 */
class Settings(
    config: FileConfiguration,
    damageTypes: Set<String> = DamageTypes.API,
) : OffenseConfig {
    private val errors = mutableListOf<String>()

    init {
        // A scalar where a section belongs hides every key under it: `rolling-window: false`
        // read as the defaults, with the window still on.
        for (path in SECTIONS) {
            if (config.contains(path) && !config.isConfigurationSection(path)) reject("$path must be a section")
        }
    }

    val debug: Boolean = bool(config, "debug", false)
    val updateCheck: Boolean = bool(config, "update-check", true)
    val metrics: Boolean = bool(config, "metrics", true)

    // Mode configuration
    val mode: BanMode =
        if (config.isConfigurationSection("mode") || config.isList("mode")) {
            reject("mode must be 'individual' or 'shared'")
            BanMode.INDIVIDUAL
        } else {
            when (config.getString("mode")?.lowercase()) {
                null, "individual" -> BanMode.INDIVIDUAL
                "shared" -> BanMode.SHARED
                else -> {
                    reject("mode must be 'individual' or 'shared'")
                    BanMode.INDIVIDUAL
                }
            }
        }

    // Shared lives configuration
    val sharedLivesMax: Int = positive("shared-lives.max-lives", int(config, "shared-lives.max-lives", 20))
    val sharedLivesDefault: Int =
        int(config, "shared-lives.default-lives", 10).also { value ->
            if (value !in 0..sharedLivesMax) {
                reject("shared-lives.default-lives must be between 0 and $sharedLivesMax")
            }
        }
    val sharedLivesAllowTeams: Boolean = bool(config, "shared-lives.allow-teams", true)
    val sharedLivesEmptyPoolBan: Duration = duration(config, "shared-lives.empty-pool-ban", "1h")

    override val rollingWindowEnabled: Boolean = bool(config, "rolling-window.enabled", true)
    override val rollingWindowDuration: Duration = duration(config, "rolling-window.duration", "24h")
    override val maxDeathsInWindow: Int = positive("rolling-window.max-deaths", int(config, "rolling-window.max-deaths", 3))

    val banDurations: Map<Int, Duration> = loadBanDurations(config)

    override val offenseResetEnabled: Boolean = bool(config, "offense-reset.enabled", true)
    override val offenseResetPeriod: Duration = duration(config, "offense-reset.clean-period", "168h")

    // getStringList reads one name, not in a list, as no names: every world enabled.
    val enabledWorlds: Set<String> = worlds(config, "enabled-worlds")
    val disabledWorlds: Set<String> = worlds(config, "disabled-worlds")

    val bypassPermission: String = string(config, "bypass-permission", "deathban.bypass")

    // Theme configuration
    // Theme ids are lowercase, and /deathban theme set lowercases what it is given.
    val themeId: String = string(config, "theme", "default").trim().lowercase()
    val themeSoundsEnabled: Boolean = bool(config, "theme-sounds", true)
    val themeParticlesEnabled: Boolean = bool(config, "theme-particles", true)

    /** How long after first joining the server a player's deaths do not count, or null when off. */
    val gracePeriod: Duration? =
        if (bool(config, "grace-period.enabled", false)) {
            duration(config, "grace-period.duration", "1h")
        } else {
            null
        }

    val webhook: WebhookSettings = loadWebhook(config)

    /** Per-cause rules. Without a `death-causes` section every death counts, as before. */
    val deathCauses: DeathCauseRules =
        if (config.contains("death-causes", true)) {
            if (config.get("death-causes") != null && !config.isConfigurationSection("death-causes")) {
                reject("death-causes must be a section with types, killed-by-player or environment")
            }
            DeathCauseRules.parse(config.getConfigurationSection("death-causes"), damageTypes, ::reject)
        } else {
            DeathCauseRules.NONE
        }

    init {
        if (errors.isNotEmpty()) {
            // A duration error quotes its value, which may be a webhook URL pasted into the wrong key.
            throw IllegalArgumentException(
                WebhookUrl.redact(errors.joinToString(prefix = "Invalid configuration:\n", separator = "\n")),
            )
        }
    }

    private fun loadBanDurations(config: FileConfiguration): Map<Int, Duration> {
        // Left out of the file, the section is the default. getConfigurationSection would
        // instead make an empty one from the shipped config.yml's, which is refused below.
        if (!config.contains("ban-durations", true)) return defaultBanDurations()
        val section =
            config.getConfigurationSection("ban-durations")
                ?: run {
                    reject("ban-durations must be a section")
                    return defaultBanDurations()
                }
        val keys = section.getKeys(false)
        if (keys.isEmpty()) {
            reject("ban-durations must contain at least one offense level")
            return defaultBanDurations()
        }
        val durations = linkedMapOf<Int, Duration>()
        for (key in keys) {
            val level = key.toIntOrNull()
            if (level == null || level <= 0) {
                reject("ban-durations keys must be positive offense levels: '$key'")
                continue
            }
            if (section.isConfigurationSection(key) || section.isList(key)) {
                reject("ban-durations.$key: expected a duration string such as 30m, 24h, or 7d")
                continue
            }
            val raw =
                section.getString(key)
                    ?: run {
                        reject("ban-durations.$key: expected a duration string such as 30m, 24h, or 7d")
                        continue
                    }
            try {
                durations[level] = TimeUtil.parseDuration(raw)
            } catch (e: IllegalArgumentException) {
                reject("ban-durations.$key: ${e.message}")
            }
        }
        return durations.ifEmpty { defaultBanDurations() }
    }

    private fun loadWebhook(config: FileConfiguration): WebhookSettings {
        if (!bool(config, "discord-webhook.enabled", false)) return WebhookSettings.DISABLED
        val raw = config.getString("discord-webhook.url").orEmpty()
        if (raw.isBlank()) {
            reject("discord-webhook.url is required when discord-webhook.enabled is true")
            return WebhookSettings.DISABLED
        }
        val url =
            try {
                WebhookUrl.parse(raw)
            } catch (e: IllegalArgumentException) {
                // The message names the rule, never the URL: config errors are logged.
                reject(e.message ?: "discord-webhook.url is invalid")
                return WebhookSettings.DISABLED
            }
        val events =
            WebhookEvents(
                ban = bool(config, "discord-webhook.events.ban", true),
                expiry = bool(config, "discord-webhook.events.expiry", true),
                pardon = bool(config, "discord-webhook.events.pardon", true),
                sharedLives = bool(config, "discord-webhook.events.shared-lives", true),
            )
        return WebhookSettings(url, events)
    }

    private fun defaultBanDurations() =
        mapOf(
            1 to Duration.ofHours(1),
            2 to Duration.ofHours(6),
            3 to Duration.ofHours(24),
            4 to Duration.ofHours(72),
            5 to Duration.ofHours(168),
        )

    /**
     * Bukkit's getBoolean returns the default for a value of another type and says
     * nothing, so `enabled: "false"` (quoted) stayed on. Such a value is refused.
     */
    private fun bool(
        config: FileConfiguration,
        path: String,
        default: Boolean,
    ): Boolean {
        if (config.contains(path) && !config.isBoolean(path)) {
            reject("$path must be true or false, without quotes")
            return default
        }
        return config.getBoolean(path, default)
    }

    /** As [bool]: getInt read `"5"` as the default, `2.5` as 2 and 3000000000 as a negative number. */
    private fun int(
        config: FileConfiguration,
        path: String,
        default: Int,
    ): Int {
        if (config.contains(path) && !config.isInt(path)) {
            reject("$path must be a whole number")
            return default
        }
        return config.getInt(path, default)
    }

    private fun worlds(
        config: FileConfiguration,
        path: String,
    ): Set<String> {
        if (config.contains(path) && !config.isList(path)) {
            reject("$path must be a list of world names, such as [world, world_nether]")
            return emptySet()
        }
        return config.getStringList(path).toSet()
    }

    private fun positive(
        path: String,
        value: Int,
    ): Int {
        if (value <= 0) reject("$path must be greater than 0")
        return value
    }

    private fun string(
        config: FileConfiguration,
        path: String,
        default: String,
    ): String {
        if (config.isConfigurationSection(path) || config.isList(path)) {
            reject("$path must be a string")
            return default
        }
        return config.getString(path) ?: default
    }

    private fun duration(
        config: FileConfiguration,
        path: String,
        default: String,
    ): Duration {
        if (config.isConfigurationSection(path) || config.isList(path)) {
            reject("$path: expected a duration string such as 30m, 24h, or 7d")
            return Duration.ofHours(1)
        }
        return duration(path, config.getString(path) ?: default)
    }

    private fun duration(
        path: String,
        raw: String,
    ): Duration =
        try {
            TimeUtil.parseDuration(raw)
        } catch (e: IllegalArgumentException) {
            reject("$path: ${e.message}")
            Duration.ofHours(1)
        }

    private fun reject(message: String) {
        errors += message
    }

    fun getBanDuration(offenseLevel: Int): Duration =
        banDurations[offenseLevel]
            ?: banDurations.keys
                .filter { it < offenseLevel }
                .maxOrNull()
                ?.let(banDurations::get)
            ?: banDurations.keys.minOrNull()?.let(banDurations::get)
            ?: Duration.ofHours(1)

    /**
     * Time left in the new-player grace period for a player who first joined at
     * [firstPlayedMillis] (Bukkit's `getFirstPlayed`), or null when grace is off, has
     * ended, or the first join is unknown (0).
     */
    fun graceRemaining(
        firstPlayedMillis: Long,
        now: Instant = Instant.now(),
    ): Duration? {
        val grace = gracePeriod ?: return null
        if (firstPlayedMillis <= 0) return null
        val remaining = Duration.between(now, Instant.ofEpochMilli(firstPlayedMillis).plus(grace))
        return remaining.takeIf { !it.isNegative && !it.isZero }
    }

    private companion object {
        val SECTIONS =
            listOf("shared-lives", "rolling-window", "offense-reset", "grace-period", "discord-webhook", "discord-webhook.events")
    }

    // Bukkit finds worlds by name without regard to case (getWorld("World") is "world"), and
    // so do commands such as /mv tp. Matched exactly, `disabled-worlds: [World_Lobby]` left
    // deaths counting in world_lobby, and `enabled-worlds: [Hardcore]` counted none at all.
    private val enabledLower = enabledWorlds.mapTo(HashSet()) { it.lowercase(Locale.ROOT) }
    private val disabledLower = disabledWorlds.mapTo(HashSet()) { it.lowercase(Locale.ROOT) }

    fun isWorldEnabled(worldName: String): Boolean {
        val name = worldName.lowercase(Locale.ROOT)
        if (name in disabledLower) return false
        if (enabledLower.isEmpty()) return true
        return name in enabledLower
    }
}

/**
 * Runs [reload], then parses the configuration [config] returns.
 * [config] is read again after [reload] because JavaPlugin.reloadConfig replaces the object.
 * A configuration that fails validation leaves the previous in-memory values in place.
 */
internal fun reloadSettings(
    config: () -> FileConfiguration,
    reload: () -> Unit,
): Settings = reloadSettings(config, DamageTypes.API, reload)

/** [reloadSettings], with the damage types `death-causes` may name. */
internal fun reloadSettings(
    config: () -> FileConfiguration,
    damageTypes: Set<String>,
    reload: () -> Unit,
): Settings {
    val snapshot = config().saveToString()
    reload()
    val reloaded = config()
    return try {
        Settings(reloaded, damageTypes)
    } catch (e: IllegalArgumentException) {
        reloaded.loadFromString(snapshot)
        throw e
    }
}

/**
 * Throws [IllegalArgumentException] when [file] exists and is not valid YAML.
 * JavaPlugin.reloadConfig only logs such a file and loads it as empty over the
 * shipped config.yml. [Settings] then refused it only because ban-durations came
 * back as an empty section, and named that instead of the YAML error.
 */
internal fun requireValidYaml(file: File) {
    if (!file.isFile) return
    val error =
        try {
            YamlConfiguration().load(file)
            return
        } catch (e: InvalidConfigurationException) {
            e.cause ?: e
        } catch (e: YAMLException) {
            // A tag such as `url: !x "..."` gets past Bukkit's wrapping as SnakeYAML's own
            // exception, which escaped onEnable and /deathban reload with the line in it.
            e
        } catch (e: RuntimeException) {
            // A standard tag on a bad value gets past both: `max-deaths: !!int abc` throws
            // the JDK's NumberFormatException, which escaped onEnable and /deathban reload.
            e
        }
    // The error quotes the bad line, which may be discord-webhook.url's. It is logged
    // and sent to whoever ran /deathban reload, so the token must not be in it.
    val detail = WebhookUrl.redactQuoted(error.message?.trim().orEmpty(), file.readText())
    // Not chained: a logged cause would print the unredacted message.
    throw IllegalArgumentException("${file.name} is not valid YAML:\n$detail")
}
