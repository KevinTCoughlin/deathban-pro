package dev.coughlin.deathban.config

import io.mockk.every
import io.mockk.mockk
import org.bukkit.configuration.ConfigurationSection
import org.bukkit.configuration.file.FileConfiguration
import org.bukkit.configuration.file.YamlConfiguration
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SettingsTest {
    @TempDir
    lateinit var tempDir: File

    private fun createMockConfig(
        mode: String? = "individual",
        rollingWindowEnabled: Boolean = true,
        rollingWindowDuration: String = "24h",
        maxDeaths: Int = 3,
        sharedLivesDefault: Int = 10,
        sharedLivesMax: Int = 20,
        offenseResetEnabled: Boolean = true,
        offenseResetPeriod: String = "168h",
        enabledWorlds: List<String> = emptyList(),
        disabledWorlds: List<String> = emptyList(),
        banDurations: Map<String, String>? = null,
    ): FileConfiguration {
        val config = mockk<FileConfiguration>(relaxed = true)
        val banSection = mockk<ConfigurationSection>(relaxed = true)

        every { config.getBoolean("debug", false) } returns false
        every { config.getBoolean("update-check", true) } returns true
        every { config.getBoolean("metrics", true) } returns true
        every { config.getString("mode") } returns mode
        every { config.getInt("shared-lives.default-lives", 10) } returns sharedLivesDefault
        every { config.getInt("shared-lives.max-lives", 20) } returns sharedLivesMax
        every { config.getBoolean("shared-lives.allow-teams", true) } returns true
        every { config.getString("shared-lives.empty-pool-ban") } returns "1h"
        every { config.getBoolean("rolling-window.enabled", true) } returns rollingWindowEnabled
        every { config.getString("rolling-window.duration") } returns rollingWindowDuration
        every { config.getInt("rolling-window.max-deaths", 3) } returns maxDeaths
        every { config.getBoolean("offense-reset.enabled", true) } returns offenseResetEnabled
        every { config.getString("offense-reset.clean-period") } returns offenseResetPeriod
        every { config.getStringList("enabled-worlds") } returns enabledWorlds
        every { config.getStringList("disabled-worlds") } returns disabledWorlds
        every { config.getString("bypass-permission") } returns "deathban.bypass"
        every { config.getString("theme") } returns "default"
        every { config.getBoolean("theme-sounds", true) } returns true
        every { config.getBoolean("theme-particles", true) } returns true

        every { config.contains("ban-durations", true) } returns (banDurations != null)
        if (banDurations != null) {
            every { config.getConfigurationSection("ban-durations") } returns banSection
            every { banSection.getKeys(false) } returns banDurations.keys
            banDurations.forEach { (key, value) ->
                every { banSection.getString(key) } returns value
            }
        } else {
            every { config.getConfigurationSection("ban-durations") } returns null
        }

        return config
    }

    @Test
    fun `getBanDuration returns correct duration for offense level`() {
        val config =
            createMockConfig(
                banDurations = mapOf("1" to "1h", "2" to "6h", "3" to "24h"),
            )
        val settings = Settings(config)

        assertEquals(1, settings.getBanDuration(1).toHours())
        assertEquals(6, settings.getBanDuration(2).toHours())
        assertEquals(24, settings.getBanDuration(3).toHours())
    }

    @Test
    fun `getBanDuration returns max level duration for unknown level`() {
        val config =
            createMockConfig(
                banDurations = mapOf("1" to "1h", "2" to "6h", "3" to "24h"),
            )
        val settings = Settings(config)

        assertEquals(24, settings.getBanDuration(99).toHours())
    }

    @Test
    fun `getBanDuration falls back to highest lower level for sparse configs instead of max`() {
        val sparse =
            Settings(
                createMockConfig(
                    banDurations = mapOf("1" to "1h", "3" to "24h", "5" to "168h"),
                ),
            )

        assertEquals(Duration.ofHours(1), sparse.getBanDuration(1))
        assertEquals(Duration.ofHours(1), sparse.getBanDuration(2))
        assertEquals(Duration.ofHours(24), sparse.getBanDuration(3))
        assertEquals(Duration.ofHours(24), sparse.getBanDuration(4))
        assertEquals(Duration.ofHours(168), sparse.getBanDuration(5))
        assertEquals(Duration.ofHours(168), sparse.getBanDuration(9))

        val highStart =
            Settings(
                createMockConfig(
                    banDurations = mapOf("2" to "6h", "5" to "168h"),
                ),
            )
        assertEquals(Duration.ofHours(6), highStart.getBanDuration(1))
        assertEquals(Duration.ofHours(6), highStart.getBanDuration(0))
        assertEquals(Duration.ofHours(6), highStart.getBanDuration(3))
        assertEquals(Duration.ofHours(168), highStart.getBanDuration(5))
    }

    @Test
    fun `getBanDuration uses defaults when no config section`() {
        val config = createMockConfig()
        val settings = Settings(config)

        assertEquals(1, settings.getBanDuration(1).toHours())
        assertEquals(6, settings.getBanDuration(2).toHours())
        assertEquals(24, settings.getBanDuration(3).toHours())
        assertEquals(72, settings.getBanDuration(4).toHours())
        assertEquals(168, settings.getBanDuration(5).toHours())
    }

    @Test
    fun `isWorldEnabled returns true when no world filters`() {
        val config = createMockConfig()
        val settings = Settings(config)

        assertTrue(settings.isWorldEnabled("world"))
        assertTrue(settings.isWorldEnabled("world_nether"))
    }

    @Test
    fun `isWorldEnabled returns false for disabled world`() {
        val config = createMockConfig(disabledWorlds = listOf("world_nether"))
        val settings = Settings(config)

        assertFalse(settings.isWorldEnabled("world_nether"))
        assertTrue(settings.isWorldEnabled("world"))
    }

    @Test
    fun `isWorldEnabled returns true only for enabled worlds`() {
        val config = createMockConfig(enabledWorlds = listOf("world", "world_the_end"))
        val settings = Settings(config)

        assertTrue(settings.isWorldEnabled("world"))
        assertTrue(settings.isWorldEnabled("world_the_end"))
        assertFalse(settings.isWorldEnabled("world_nether"))
    }

    @Test
    fun `isWorldEnabled disabled takes priority over enabled`() {
        val config =
            createMockConfig(
                enabledWorlds = listOf("world", "world_nether"),
                disabledWorlds = listOf("world_nether"),
            )
        val settings = Settings(config)

        assertTrue(settings.isWorldEnabled("world"))
        assertFalse(settings.isWorldEnabled("world_nether"))
    }

    @Test
    fun `mode defaults to INDIVIDUAL`() {
        val config = createMockConfig(mode = null)
        val settings = Settings(config)

        assertEquals(BanMode.INDIVIDUAL, settings.mode)
    }

    @Test
    fun `mode parses shared correctly`() {
        val config = createMockConfig(mode = "shared")
        val settings = Settings(config)

        assertEquals(BanMode.SHARED, settings.mode)
    }

    @Test
    fun `mode is case insensitive`() {
        val config = createMockConfig(mode = "SHARED")
        val settings = Settings(config)

        assertEquals(BanMode.SHARED, settings.mode)
    }

    @Test
    fun `invalid mode is rejected`() {
        val error = assertThrows<IllegalArgumentException> { Settings(createMockConfig(mode = "typo")) }
        assertTrue(error.message!!.contains("individual"))
        assertTrue(error.message!!.contains("shared"))
    }

    @Test
    fun `failed reload keeps the previous configuration`() {
        val config = YamlConfiguration()
        config.set("mode", "shared")
        assertEquals(BanMode.SHARED, reloadSettings({ config }) { }.mode)

        val error =
            assertThrows<IllegalArgumentException> {
                reloadSettings({ config }) { config.set("mode", "typo") }
            }
        assertTrue(error.message!!.contains("individual"))
        assertEquals("shared", config.getString("mode"))
        assertEquals(BanMode.SHARED, Settings(config).mode)
    }

    // JavaPlugin.reloadConfig does not update the configuration object. It makes a new one.
    @Test
    fun `reload reads the configuration object the reload made`() {
        var current = YamlConfiguration().apply { set("mode", "individual") }
        val settings =
            reloadSettings({ current }) {
                current = YamlConfiguration().apply { set("mode", "shared") }
            }
        assertEquals(BanMode.SHARED, settings.mode)
    }

    @Test
    fun `failed reload restores the configuration object the reload made`() {
        var current = YamlConfiguration().apply { set("mode", "shared") }
        assertThrows<IllegalArgumentException> {
            reloadSettings({ current }) {
                current = YamlConfiguration().apply { set("mode", "typo") }
            }
        }
        assertEquals("shared", current.getString("mode"))
        assertEquals(BanMode.SHARED, reloadSettings({ current }) { }.mode)
    }

    // JavaPlugin.reloadConfig logs a file it cannot parse and loads it as empty, over the
    // shipped config.yml. That was refused only by accident, with a reply about
    // ban-durations (an empty section made from the defaults), not the YAML error.
    @Test
    fun `reload of a config_yml that is not YAML says so and keeps the previous configuration`() {
        val file = File(tempDir, "config.yml")
        val shipped = YamlConfiguration.loadConfiguration(javaClass.getResourceAsStream("/config.yml")!!.reader())

        fun reloadConfig(): YamlConfiguration {
            val loaded = YamlConfiguration()
            try {
                loaded.load(file)
            } catch (_: org.bukkit.configuration.InvalidConfigurationException) {
                // Bukkit logs "Cannot load config.yml" and goes on with the empty configuration.
            }
            return loaded.apply { setDefaults(shipped) }
        }

        file.writeText("mode: shared\nrolling-window:\n  max-deaths: 1\n")
        var current = reloadConfig()
        val reload = {
            requireValidYaml(file)
            current = reloadConfig()
        }
        assertEquals(1, reloadSettings({ current }, reload).maxDeathsInWindow)

        file.writeText("mode: shared\nrolling-window:\n  max-deaths: 1\n   ban: [\n")
        val error = assertThrows<IllegalArgumentException> { reloadSettings({ current }, reload) }
        assertTrue(error.message!!.startsWith("config.yml is not valid YAML"), error.message)
        assertFalse(error.message!!.contains("ban-durations"), error.message)
        assertEquals(1, Settings(current).maxDeathsInWindow)
        assertEquals(BanMode.SHARED, Settings(current).mode)
    }

    // Bukkit puts the shipped config.yml behind the file. getConfigurationSection then made an
    // empty ban-durations section for a file without one, and startup refused it.
    @Test
    fun `a config_yml without ban-durations uses the default durations`() {
        val shipped = YamlConfiguration.loadConfiguration(javaClass.getResourceAsStream("/config.yml")!!.reader())
        // The shared-mode example in docs/CONFIGURATION_EXAMPLES.md has no ban-durations.
        val config = YamlConfiguration()
        config.loadFromString("mode: shared\nshared-lives:\n  default-lives: 15\n  max-lives: 30\n")
        config.setDefaults(shipped)

        val settings = Settings(config)
        assertEquals(BanMode.SHARED, settings.mode)
        assertEquals(Duration.ofHours(1), settings.getBanDuration(1))
        assertEquals(Duration.ofHours(168), settings.getBanDuration(9))

        config.loadFromString("ban-durations: {}\n")
        val error = assertThrows<IllegalArgumentException> { Settings(config) }
        assertTrue(error.message!!.contains("ban-durations must contain at least one offense level"), error.message)
    }

    @Test
    fun `a config_yml that is not YAML is refused`() {
        val file = File(tempDir, "config.yml")
        for (bad in listOf("mode: [shared\n", "mode: shared\n\tmax-deaths: 1\n", "- just\n- a list\n", "key: \"open\n")) {
            file.writeText(bad)
            assertThrows<IllegalArgumentException>(bad) { requireValidYaml(file) }
        }
        for (good in listOf("", "# only a comment\n", "mode: shared\n")) {
            file.writeText(good)
            requireValidYaml(file)
        }
        requireValidYaml(File(tempDir, "missing.yml"))
    }

    // A YAML error quotes up to 36 characters either side of the problem, so a typo just
    // after the url put the end of the webhook token in the reload reply and the log.
    @Test
    fun `a YAML error on the webhook url line does not quote the token`(
        @TempDir tempDir: File,
    ) {
        val token = "AbCdEfGhIjKlMnOpQrStUvWxYz0123456789_-AbCdEfGhIjKlMnOpQrStUvWxYz0123"
        val url = "https://discord.com/api/webhooks/123456789012345678/$token"
        val file = File(tempDir, "config.yml")
        for (bad in listOf("  url: \"$url\"x\n", "  url: $url: x\n", "  url: \"$url\n")) {
            file.writeText("discord-webhook:\n  enabled: true\n$bad")
            val message = assertThrows<IllegalArgumentException>(bad) { requireValidYaml(file) }.message!!
            assertTrue(message.startsWith("config.yml is not valid YAML"), message)
            for (start in 0..token.length - 6) {
                assertFalse(message.contains(token.substring(start, start + 6)), message)
            }
        }
    }

    @Test
    fun `non-positive death threshold is rejected`() {
        assertThrows<IllegalArgumentException> { Settings(createMockConfig(maxDeaths = 0)) }
    }

    @Test
    fun `shared lives defaults must fit configured maximum`() {
        assertThrows<IllegalArgumentException> {
            Settings(createMockConfig(sharedLivesDefault = 11, sharedLivesMax = 10))
        }
    }

    @Test
    fun `invalid ban duration level is rejected`() {
        assertThrows<IllegalArgumentException> {
            Settings(createMockConfig(banDurations = mapOf("first" to "1h")))
        }
    }

    @Test
    fun `wrong-typed ban-durations section is rejected instead of silently using defaults`() {
        val shipped = YamlConfiguration.loadConfiguration(javaClass.getResourceAsStream("/config.yml")!!.reader())
        for (raw in listOf("ban-durations: 1h\n", "ban-durations: false\n", "ban-durations: [1h, 6h]\n")) {
            val config =
                YamlConfiguration().apply {
                    loadFromString(raw)
                    setDefaults(shipped)
                }
            val error = assertThrows<IllegalArgumentException>(raw) { Settings(config) }
            assertTrue(error.message!!.contains("ban-durations"), error.message)
        }
    }

    @Test
    fun `section or list values for string and duration settings are rejected instead of falling back to defaults`() {
        val shipped = YamlConfiguration.loadConfiguration(javaClass.getResourceAsStream("/config.yml")!!.reader())
        val cases =
            listOf(
                "mode:\n  value: shared\n" to "mode",
                "ban-durations:\n  1:\n    duration: 2h\n" to "ban-durations.1",
                "ban-durations:\n  6:\n    duration: 240h\n" to "ban-durations.6",
                "rolling-window:\n  duration:\n    hours: 12\n" to "rolling-window.duration",
                "shared-lives:\n  empty-pool-ban:\n    hours: 2\n" to "shared-lives.empty-pool-ban",
                "offense-reset:\n  clean-period:\n    days: 7\n" to "offense-reset.clean-period",
                "grace-period:\n  enabled: true\n  duration:\n    hours: 2\n" to "grace-period.duration",
                "theme:\n  id: halloween\n" to "theme",
                "theme: [halloween]\n" to "theme",
                "bypass-permission:\n  node: custom.bypass\n" to "bypass-permission",
                "bypass-permission: [custom.bypass]\n" to "bypass-permission",
            )
        for ((raw, expectedPath) in cases) {
            val config =
                YamlConfiguration().apply {
                    loadFromString(raw)
                    setDefaults(shipped)
                }
            val error = assertThrows<IllegalArgumentException>(raw) { Settings(config) }
            assertTrue(error.message!!.contains(expectedPath), "Expected '$expectedPath' in: ${error.message}")
        }
    }

    @Test
    fun `every invalid value is reported in one error`() {
        val config = YamlConfiguration()
        config.set("mode", "teams")
        config.set("rolling-window.max-deaths", 0)
        config.set("rolling-window.duration", "later")
        config.set("shared-lives.max-lives", -1)
        config.set("shared-lives.default-lives", 50)
        config.set("shared-lives.empty-pool-ban", "soon")
        config.set("offense-reset.clean-period", "0h")
        config.set("ban-durations.first", "1h")
        config.set("ban-durations.2", "later")

        val message = assertThrows<IllegalArgumentException> { Settings(config) }.message!!

        listOf(
            "mode must be 'individual' or 'shared'",
            "rolling-window.max-deaths must be greater than 0",
            "rolling-window.duration:",
            "shared-lives.max-lives must be greater than 0",
            "shared-lives.default-lives must be between 0 and -1",
            "shared-lives.empty-pool-ban:",
            "offense-reset.clean-period:",
            "ban-durations keys must be positive offense levels: 'first'",
            "ban-durations.2:",
        ).forEach { expected ->
            assertTrue(message.contains(expected), message)
        }
    }
}
