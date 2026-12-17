package dev.coughlin.deathban.data

import org.bukkit.configuration.InvalidConfigurationException
import org.bukkit.configuration.file.YamlConfiguration
import org.yaml.snakeyaml.error.YAMLException
import java.io.File
import java.io.IOException
import java.time.Instant
import java.util.Date
import java.util.concurrent.ConcurrentHashMap
import java.util.logging.Logger

/** Reads the plugin's own YAML files without mistaking an unreadable one for an empty one. */
object YamlFiles {
    // Unreadable files already copied aside and reported, by path, with the length and
    // modification time they had then.
    private val reported = ConcurrentHashMap<String, Pair<Long, Long>>()

    /**
     * The file's contents, or null if it can't be read or parsed.
     *
     * `YamlConfiguration.loadConfiguration` logs a parse error and returns an empty
     * configuration, so one mistyped line read as "no ban, offense level 0", and the
     * next save replaced the record. A YAML tag (`!x`) got past it as an exception.
     * An unreadable file is copied aside as `<name>.corrupt-<time>` before the
     * caller carries on without it, so the record can be repaired by hand.
     *
     * The copy and the log line are made once per version of the file. Nothing caches an
     * unreadable record, so every read came here: each login read it three times, and tab
     * completion and the expiry scans read every player file every 30 seconds. Each read
     * left another `.corrupt-` copy and another SEVERE line, without end.
     */
    fun read(
        file: File,
        logger: Logger,
    ): YamlConfiguration? {
        val config = YamlConfiguration()
        val key = file.absolutePath
        val error =
            try {
                config.loadFromString(file.readText())
                reported.remove(key)
                return config
            } catch (e: InvalidConfigurationException) {
                e
            } catch (e: YAMLException) {
                e
            } catch (e: IOException) {
                e
            } catch (e: RuntimeException) {
                // A standard tag on a bad value, such as `offense-level: !!int x`, throws the
                // JDK's NumberFormatException. It escaped the read, so a banned player's
                // login check failed with an exception and let them join.
                e
            }
        val version = file.length() to file.lastModified()
        if (reported.put(key, version) == version) return null
        val kept = File(file.parentFile, "${file.name}.corrupt-${Instant.now().toEpochMilli()}")
        val copied = runCatching { file.copyTo(kept) }.isSuccess
        logger.severe(
            "Could not read ${file.path}: ${error.message?.lineSequence()?.firstOrNull()}. " +
                if (copied) "A copy is kept at ${kept.path}; fix it and move it back." else "It could not be copied aside.",
        )
        return null
    }

    /**
     * A timestamp as the plugin saves it (a quoted ISO-8601 string), or as YAML reads one
     * written by hand without quotes: SnakeYAML makes `end-time: 2026-12-20T00:00:00Z` a
     * Date, whose getString is in the server's time zone and did not parse, so the ban was
     * dropped. Null for anything else.
     */
    fun instant(value: Any?): Instant? =
        when (value) {
            is Date -> value.toInstant()
            is String -> runCatching { Instant.parse(value.trim()) }.getOrNull()
            else -> null
        }
}
