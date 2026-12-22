package dev.coughlin.deathban.config

import org.bukkit.configuration.file.YamlConfiguration
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.logging.Level
import java.util.logging.Logger
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * config.yml as the plugin reads it: the server's file over the shipped one as defaults.
 *
 * Bukkit's getBoolean, getInt and getStringList return the default for a value of the
 * wrong type and say nothing, so `enabled: "false"` stayed on and `enabled-worlds: world`
 * banned in every world. Every typed key now refuses a value of another type, naming it.
 * Seeded: the seed and case are in each failure. `DEATHBAN_FUZZ_CASES` runs more cases.
 */
class ConfigFuzzTest {
    @TempDir
    lateinit var tempDir: File

    private val shippedText = javaClass.getResource("/config.yml")!!.readText()
    private val cases = System.getenv("DEATHBAN_FUZZ_CASES")?.toIntOrNull() ?: 3_000

    private fun load(text: String): YamlConfiguration =
        YamlConfiguration().apply {
            loadFromString(text)
            setDefaults(YamlConfiguration().apply { loadFromString(shippedText) })
        }

    private fun value(token: String): Any? = YamlConfiguration().apply { loadFromString("v: $token") }.get("v")

    private fun withValue(
        path: String,
        token: String,
        base: String = WEBHOOK_ON,
    ): YamlConfiguration {
        val edited =
            YamlConfiguration().apply {
                loadFromString(base)
                set(path, value(token))
            }
        return load(edited.saveToString())
    }

    @Test
    fun `every typed key refuses a value of another type, naming the key`() {
        val wrong =
            mapOf(
                BOOLEANS to listOf("\"true\"", "\"false\"", "1", "0", "abc", "2.5", "[true]", "{a: 1}"),
                INTS to listOf("\"5\"", "2.5", "3000000000", "99999999999999999999", "abc", "true", "[1]", "{a: 1}"),
                LISTS to listOf("world", "world_nether", "5", "true", "{a: 1}"),
                SECTIONS to listOf("false", "true", "5", "abc", "[a]"),
            )
        val silent = mutableListOf<String>()
        for ((keys, tokens) in wrong) {
            for (key in keys) {
                for (token in tokens) {
                    val config = withValue(key, token)
                    val error = runCatching { Settings(config) }.exceptionOrNull()
                    if (error !is IllegalArgumentException || key !in error.message.orEmpty()) {
                        silent += "$key: $token -> ${error?.message?.replace('\n', ' ') ?: "accepted"}"
                    }
                }
            }
        }
        assertTrue(silent.isEmpty(), "wrong-typed values not refused:\n${silent.joinToString("\n")}")
    }

    @Test
    fun `values of the right type still load, including from the shipped file alone`() {
        Settings(load(shippedText))
        val settings =
            Settings(
                load(
                    "rolling-window:\n  enabled: false\n  max-deaths: 5\nenabled-worlds: [hardcore]\n" +
                        "disabled-worlds: []\n$WEBHOOK_ON",
                ),
            )
        assertFalse(settings.rollingWindowEnabled)
        assertEquals(5, settings.maxDeathsInWindow)
        assertEquals(setOf("hardcore"), settings.enabledWorlds)
        assertTrue(settings.webhook.enabled)
        assertFalse(settings.isWorldEnabled("world"))
    }

    @Test
    fun `enabled-worlds written as one name is refused rather than enabling every world`() {
        val error = assertThrows<IllegalArgumentException> { Settings(load("enabled-worlds: hardcore\n")) }
        assertTrue(error.message!!.contains("enabled-worlds must be a list"), error.message)
    }

    @Test
    fun `a quoted true does not leave the webhook silently off`() {
        val error =
            assertThrows<IllegalArgumentException> {
                Settings(load("discord-webhook:\n  enabled: \"true\"\n  url: $URL\n"))
            }
        assertTrue(error.message!!.contains("discord-webhook.enabled must be true or false"), error.message)
        assertFalse(error.message!!.contains(TOKEN.substring(0, 8)), error.message)
    }

    @Test
    fun `a YAML tag is reported as a config error without the token, not thrown`() {
        val file = File(tempDir, "config.yml")
        file.writeText(WEBHOOK_ON.replace("url: ", "url: !secret "))
        val error = assertThrows<IllegalArgumentException> { requireValidYaml(file) }
        assertTrue(error.message!!.startsWith("config.yml is not valid YAML"), error.message)
        assertFalse(error.message!!.contains(TOKEN.substring(0, 8)), error.message)
        assertFalse(error.message!!.contains(TOKEN.takeLast(8)), error.message)

        val messages = File(tempDir, "messages.yml").apply { writeText("death-causes:\n  ignored: !Not counted\n") }
        val loaded = Messages(messages, Logger.getLogger("ConfigFuzzTest").apply { level = Level.OFF })
        assertEquals(Messages(File(tempDir, "absent.yml")).discordTemplate("ban"), loaded.discordTemplate("ban"))
    }

    /**
     * Random edits of the shipped file: lines dropped, duplicated, re-indented, and values
     * swapped for random tokens. Loading either refuses the file with one
     * IllegalArgumentException, or gives settings where every typed key read has its type
     * and every value is in range. Nothing else may escape.
     */
    @Test
    fun `garbled config files are refused or load with every typed key of its type`() {
        val seed = 20261215L
        val random = Random(seed)
        val tokens =
            listOf(
                "true",
                "false",
                "\"true\"",
                "0",
                "-1",
                "3",
                "2.5",
                "3000000000",
                "abc",
                "[]",
                "[a, b]",
                "{}",
                "{a: 1}",
                "1h",
                "\"24h\"",
                "-5m",
                "0s",
                "''",
                "null",
                "~",
                "!!str 3",
                "!x y",
                "1e3",
                "0x10",
            )
        repeat(cases) { case ->
            val lines = (shippedText + WEBHOOK_ON).lines().toMutableList()
            repeat(1 + random.nextInt(4)) {
                val at = random.nextInt(lines.size)
                when (random.nextInt(5)) {
                    0 -> lines.removeAt(at)
                    1 -> lines.add(at, lines[at])
                    2 -> lines[at] = "  " + lines[at]
                    3 -> lines[at] = lines[at].trimStart()
                    else ->
                        lines[at].indexOf(": ").takeIf { it > 0 }?.let { colon ->
                            lines[at] = lines[at].substring(0, colon + 2) + tokens[random.nextInt(tokens.size)]
                        }
                }
            }
            val text = lines.joinToString("\n")
            val context = "seed=$seed case=$case\n$text"
            val file = File(tempDir, "config.yml").apply { writeText(text) }
            val settings =
                try {
                    requireValidYaml(file)
                    Settings(load(text))
                } catch (e: IllegalArgumentException) {
                    return@repeat
                } catch (e: Exception) {
                    fail("unexpected ${e.javaClass.name}: ${e.message}\n$context", e)
                }
            val config = load(text)
            for (key in BOOLEANS + INTS + LISTS) {
                val raw = config.get(key) ?: continue
                val ok =
                    when (key) {
                        in BOOLEANS -> raw is Boolean
                        in INTS -> raw is Int
                        else -> raw is List<*>
                    }
                // The webhook's own keys are read only while it is on.
                if (key.startsWith("discord-webhook.") && !settings.webhook.enabled) continue
                assertTrue(ok, "$key = $raw (${raw.javaClass.simpleName}) was accepted: $context")
            }
            assertTrue(settings.maxDeathsInWindow > 0, context)
            assertTrue(settings.sharedLivesDefault in 0..settings.sharedLivesMax, context)
            assertTrue(settings.banDurations.isNotEmpty() && settings.banDurations.values.all { it.isPositive }, context)
        }
    }

    /**
     * The webhook token never reaches a config error, whatever the edit near the url line:
     * a stray character, a lost quote or colon, or the line moved under another section.
     */
    @Test
    fun `no config error quotes the webhook token`() {
        val seed = 1215L
        val random = Random(seed)
        val noise = "\"':# -{}[]x\t"
        repeat(cases) { case ->
            val lines = (shippedText + WEBHOOK_ON).lines().toMutableList()
            val urlLine = lines.indexOfLast { it.trimStart().startsWith("url:") }
            when (random.nextInt(3)) {
                0 -> {
                    // A stray character somewhere on or near the url line.
                    val at = (urlLine + random.nextInt(-1, 2)).coerceIn(0, lines.lastIndex)
                    val line = lines[at]
                    val pos = random.nextInt(line.length + 1)
                    lines[at] = line.substring(0, pos) + noise[random.nextInt(noise.length)] + line.substring(pos)
                }
                1 -> {
                    // A character of the line lost.
                    val line = lines[urlLine]
                    val pos = random.nextInt(line.length)
                    lines[urlLine] = line.removeRange(pos, pos + 1)
                }
                else -> {
                    // The line moved, at some indent, somewhere else in the file.
                    val moved = lines.removeAt(urlLine).trimStart()
                    val key = listOf("url", "1", "multiplier", "ban-duration", "duration", "max-deaths").random(random)
                    lines.add(random.nextInt(lines.size + 1), " ".repeat(2 * random.nextInt(3)) + moved.replaceFirst("url", key))
                }
            }
            val text = lines.joinToString("\n")
            val file = File(tempDir, "config.yml").apply { writeText(text) }
            val message =
                try {
                    requireValidYaml(file)
                    Settings(load(text))
                    null
                } catch (e: IllegalArgumentException) {
                    e.message
                } ?: return@repeat
            for (start in 0..TOKEN.length - 8) {
                val piece = TOKEN.substring(start, start + 8)
                if (piece in PREFIX) continue
                assertFalse(piece in message, "token piece '$piece' in: $message\nseed=$seed case=$case\n$text")
            }
        }
    }

    companion object {
        const val TOKEN = "Ab3dEfGhIjKlMnOpQrStUvWxYz0123456789-_AbCdEfGhIjKlMnOpQrStUvWxYz0123"
        const val PREFIX = "https://discord.com/api/webhooks/123456789012345678/"
        const val URL = "\"$PREFIX$TOKEN\""
        const val WEBHOOK_ON = "\ndiscord-webhook:\n  enabled: true\n  url: $URL\n"

        val BOOLEANS =
            listOf(
                "debug",
                "update-check",
                "metrics",
                "shared-lives.allow-teams",
                "rolling-window.enabled",
                "offense-reset.enabled",
                "grace-period.enabled",
                "discord-webhook.enabled",
                "discord-webhook.events.ban",
                "discord-webhook.events.expiry",
                "discord-webhook.events.pardon",
                "discord-webhook.events.shared-lives",
                "theme-sounds",
                "theme-particles",
            )
        val INTS = listOf("shared-lives.default-lives", "shared-lives.max-lives", "rolling-window.max-deaths")
        val LISTS = listOf("enabled-worlds", "disabled-worlds")
        val SECTIONS =
            listOf(
                "shared-lives",
                "rolling-window",
                "offense-reset",
                "grace-period",
                "discord-webhook",
                "discord-webhook.events",
                "ban-durations",
            )
    }
}
