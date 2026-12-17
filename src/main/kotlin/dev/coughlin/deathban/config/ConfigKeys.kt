package dev.coughlin.deathban.config

import org.bukkit.configuration.ConfigurationSection
import java.util.Locale

/**
 * Warnings for config.yml settings that do nothing: keys DeathBan Pro does not read, and
 * world names that match no loaded world. Bukkit reads a key it does not know as nothing,
 * so `rolling-window.max-death: 1` (no `s`) left the threshold at 3, and `enabled-world:
 * [hardcore]` left deaths counting in every world, without a word. These are warnings, not
 * errors: the setting keeps its default and the rest of the file loads.
 */
object ConfigKeys {
    // Sections whose keys are the owner's own (offense levels, damage types). Settings
    // validates those keys itself.
    private val FREE_FORM = setOf("ban-durations", "death-causes")

    // A key is quoted in a log line and a reply; a pasted URL or a paragraph is cut.
    private const val MAX_SHOWN = 64

    /**
     * Keys set in [config] that are not in [shipped] (the plugin's own config.yml), each as
     * a warning with a "Did you mean" hint when a known key is close. Only the outermost
     * unknown key of a section is named.
     */
    fun unknown(
        config: ConfigurationSection,
        shipped: ConfigurationSection,
    ): List<String> {
        val known = shipped.getKeys(true)
        val warnings = mutableListOf<String>()

        fun walk(
            section: ConfigurationSection,
            prefix: String,
        ) {
            for (key in section.getKeys(false)) {
                val path = prefix + key
                when {
                    path in FREE_FORM -> continue
                    path !in known -> {
                        val hint = suggestion(path, known)?.let { " Did you mean '$it'?" }.orEmpty()
                        warnings += "config.yml: '${shown(path)}' is not a setting, so it is ignored.$hint"
                    }
                    shipped.isConfigurationSection(path) ->
                        section.getConfigurationSection(key)?.let { walk(it, "$path.") }
                }
            }
        }
        walk(config, "")
        return warnings
    }

    /**
     * World names in `enabled-worlds` and `disabled-worlds` that match no world in [loaded].
     * Every unknown enabled world is named: deaths count only in the listed worlds, so a
     * misspelled one never counts. A disabled world is named only when it is close to a
     * loaded one, since the shipped `world_lobby` is absent on most servers.
     */
    fun unknownWorlds(
        settings: Settings,
        loaded: Collection<String>,
    ): List<String> {
        val worlds = loaded.associateBy { it.lowercase(Locale.ROOT) }
        val warnings = mutableListOf<String>()
        for ((path, names, always) in listOf(
            Triple("enabled-worlds", settings.enabledWorlds, true),
            Triple("disabled-worlds", settings.disabledWorlds, false),
        )) {
            for (name in names) {
                if (name.lowercase(Locale.ROOT) in worlds) continue
                val near = closest(name, worlds.values)
                if (near == null && !always) continue
                val hint = near?.let { " Did you mean '$it'?" }.orEmpty()
                warnings += "config.yml: $path names '${shown(name)}', which is not a loaded world.$hint"
            }
        }
        return warnings
    }

    private fun shown(text: String): String = WebhookUrl.redact(if (text.length <= MAX_SHOWN) text else text.take(MAX_SHOWN) + "...")

    /** A known key next to [path] that it nearly matches, else one with the same last part elsewhere. */
    private fun suggestion(
        path: String,
        known: Set<String>,
    ): String? {
        val parent = path.substringBeforeLast('.', "")
        val siblings = known.filter { it.substringBeforeLast('.', "") == parent }
        closest(path, siblings)?.let { return it }
        // A setting written at the wrong level, such as max-deaths outside rolling-window.
        val leaf = loose(path.substringAfterLast('.'))
        return known.filter { loose(it.substringAfterLast('.')) == leaf }.minByOrNull { it.length }
    }

    private fun closest(
        name: String,
        candidates: Collection<String>,
    ): String? {
        val target = loose(name)
        candidates.firstOrNull { loose(it) == target }?.let { return it }
        val limit = (target.length / 4).coerceIn(1, 2)
        return candidates
            .map { it to distance(loose(it), target) }
            .filter { it.second <= limit }
            .minByOrNull { it.second }
            ?.first
    }

    // Case, `-` and `_` are the usual slips: `Max_Deaths` is `max-deaths`.
    private fun loose(key: String): String = key.lowercase(Locale.ROOT).filter { it.isLetterOrDigit() || it == '.' }

    /** Levenshtein distance. */
    internal fun distance(
        a: String,
        b: String,
    ): Int {
        var previous = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val current = IntArray(b.length + 1)
            current[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                current[j] = minOf(previous[j] + 1, current[j - 1] + 1, previous[j - 1] + cost)
            }
            previous = current
        }
        return previous[b.length]
    }
}
