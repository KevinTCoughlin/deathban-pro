package dev.coughlin.deathban.data

import org.bukkit.configuration.InvalidConfigurationException
import org.bukkit.configuration.file.YamlConfiguration
import org.yaml.snakeyaml.error.YAMLException
import java.io.File
import java.io.IOException
import java.time.Instant
import java.util.logging.Logger

/** Reads the plugin's own YAML files without mistaking an unreadable one for an empty one. */
object YamlFiles {
    /**
     * The file's contents, or null if it can't be read or parsed.
     *
     * `YamlConfiguration.loadConfiguration` logs a parse error and returns an empty
     * configuration, so one mistyped line read as "no ban, offense level 0", and the
     * next save replaced the record. A YAML tag (`!x`) got past it as an exception.
     * An unreadable file is copied aside as `<name>.corrupt-<time>` before the
     * caller carries on without it, so the record can be repaired by hand.
     */
    fun read(
        file: File,
        logger: Logger,
    ): YamlConfiguration? {
        val config = YamlConfiguration()
        val error =
            try {
                config.loadFromString(file.readText())
                return config
            } catch (e: InvalidConfigurationException) {
                e
            } catch (e: YAMLException) {
                e
            } catch (e: IOException) {
                e
            }
        val kept = File(file.parentFile, "${file.name}.corrupt-${Instant.now().toEpochMilli()}")
        val copied = runCatching { file.copyTo(kept) }.isSuccess
        logger.severe(
            "Could not read ${file.path}: ${error.message?.lineSequence()?.firstOrNull()}. " +
                if (copied) "A copy is kept at ${kept.path}; fix it and move it back." else "It could not be copied aside.",
        )
        return null
    }
}
