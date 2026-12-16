package dev.coughlin.deathban.config

import org.bukkit.configuration.file.YamlConfiguration
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.logging.Level
import java.util.logging.Logger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A standard YAML tag on a value it cannot hold (`!!int abc`) throws the JDK's
 * NumberFormatException, which neither Bukkit nor SnakeYAML wraps. #110 caught
 * SnakeYAML's own exception for custom tags (`!x`), not this one.
 */
class StandardTagTest {
    @TempDir
    lateinit var tempDir: File

    @Test
    fun `a standard tag on a bad value is a config error, not an exception`() {
        for (line in listOf("max-deaths: !!int abc", "max-deaths: !!float 1x", "max-deaths: !!int 1_x")) {
            val file = File(tempDir, "config.yml").apply { writeText("rolling-window:\n  $line\n") }
            val error = assertThrows<IllegalArgumentException>(line) { requireValidYaml(file) }
            assertTrue(error.message!!.startsWith("config.yml is not valid YAML"), error.message)
        }
    }

    @Test
    fun `a standard tag on the webhook url does not show the token`() {
        for (tag in listOf("!!int", "!!float")) {
            val file =
                File(tempDir, "config.yml").apply {
                    writeText("discord-webhook:\n  enabled: true\n  url: $tag $PREFIX$TOKEN\n")
                }
            val error = assertThrows<IllegalArgumentException>(tag) { requireValidYaml(file) }
            for (start in 0..TOKEN.length - 8) {
                val piece = TOKEN.substring(start, start + 8)
                assertFalse(piece in error.message!!, "$tag: token piece '$piece' in ${error.message}")
            }
        }
    }

    @Test
    fun `a standard tag in messages yml falls back to the default messages`() {
        val file = File(tempDir, "messages.yml").apply { writeText("prefix: !!int x\n") }
        val loaded = Messages(file, Logger.getLogger("StandardTagTest").apply { level = Level.OFF })
        val defaults = Messages(File(tempDir, "absent.yml"))
        assertEquals(defaults.discordTemplate("ban"), loaded.discordTemplate("ban"))
        assertEquals(defaults.prefix, loaded.prefix)
    }

    @Test
    fun `the theme is matched without regard to case`() {
        for (written in listOf("Halloween", "HALLOWEEN", " halloween ")) {
            val settings = Settings(YamlConfiguration().apply { set("theme", written) })
            assertEquals("halloween", settings.themeId, written)
        }
    }

    private companion object {
        const val PREFIX = "https://discord.com/api/webhooks/123456789012345678/"
        const val TOKEN = "Ab3dEfGhIjKlMnOpQrStUvWxYz0123456789-_AbCdEfGhIjKlMnOpQrStUvWxYz0123"
    }
}
