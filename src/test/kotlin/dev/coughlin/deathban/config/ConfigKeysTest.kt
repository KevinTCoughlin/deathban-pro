package dev.coughlin.deathban.config

import org.bukkit.configuration.file.YamlConfiguration
import org.junit.jupiter.api.Test
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Settings that silently did nothing: a key DeathBan Pro does not read, and a world name
 * that does not match the world as Bukkit names it. The property tests are seeded, as in
 * ConfigFuzzTest; the seed and case are in each failure.
 */
class ConfigKeysTest {
    private val shippedText = javaClass.getResource("/config.yml")!!.readText()
    private val shipped = YamlConfiguration().apply { loadFromString(shippedText) }
    private val cases = System.getenv("DEATHBAN_FUZZ_CASES")?.toIntOrNull() ?: 2_000

    // As JavaPlugin.getConfig reads it: the server's file, the shipped one as defaults.
    private fun load(text: String): YamlConfiguration =
        YamlConfiguration().apply {
            loadFromString(text)
            setDefaults(YamlConfiguration().apply { loadFromString(shippedText) })
        }

    private fun unknown(text: String) = ConfigKeys.unknown(load(text), shipped)

    @Test
    fun `the shipped file, an empty file and a partial file have no unknown keys`() {
        assertEquals(emptyList(), unknown(shippedText))
        assertEquals(emptyList(), unknown(""))
        assertEquals(emptyList(), unknown("rolling-window:\n  max-deaths: 5\n"))
    }

    @Test
    fun `a misspelled key is named, with the key it was meant to be`() {
        val warnings = unknown("rolling-window:\n  max-death: 1\n")
        assertEquals(1, warnings.size, warnings.toString())
        assertTrue("'rolling-window.max-death'" in warnings[0], warnings[0])
        assertTrue("Did you mean 'rolling-window.max-deaths'?" in warnings[0], warnings[0])
    }

    @Test
    fun `a world list with a missing s, a case slip and a key at the wrong level all get a hint`() {
        val warnings = unknown("enabled-world: [hardcore]\nGrace_Period:\n  enabled: true\nmax-deaths: 2\n")
        assertEquals(3, warnings.size, warnings.toString())
        assertTrue(warnings.any { "'enabled-world'" in it && "Did you mean 'enabled-worlds'?" in it }, warnings.toString())
        assertTrue(warnings.any { "'Grace_Period'" in it && "Did you mean 'grace-period'?" in it }, warnings.toString())
        assertTrue(warnings.any { "'max-deaths'" in it && "Did you mean 'rolling-window.max-deaths'?" in it }, warnings.toString())
    }

    @Test
    fun `keys under ban-durations and death-causes are not checked here`() {
        assertEquals(emptyList(), unknown("ban-durations:\n  7: 2w\ndeath-causes:\n  types:\n    lava: ignore\n"))
    }

    @Test
    fun `a key with no near match is named without a hint`() {
        val warnings = unknown("discord-webhook:\n  avatar: x\n")
        assertEquals(listOf("config.yml: 'discord-webhook.avatar' is not a setting, so it is ignored."), warnings)
    }

    @Test
    fun `a webhook url written as a key is not quoted with its token`() {
        val token = "Ab_cD-eF0123456789ghijklmnopqrstuvwxyzABCDEFGH"
        val warnings = unknown("discord-webhook:\n  https://discord.com/api/webhooks/123456/$token: x\n")
        assertTrue(warnings.isNotEmpty())
        warnings.forEach { warning ->
            assertFalse(token.windowed(8).any { it in warning }, warning)
        }
    }

    @Test
    fun `Levenshtein distance`() {
        assertEquals(0, ConfigKeys.distance("abc", "abc"))
        assertEquals(1, ConfigKeys.distance("maxdeath", "maxdeaths"))
        assertEquals(2, ConfigKeys.distance("ab", "ba"))
        assertEquals(3, ConfigKeys.distance("", "abc"))
    }

    /**
     * Every known leaf key, slightly misspelled (a letter dropped, doubled or changed, its
     * case or separators changed), is named once and pointed back at the key it came from.
     * Every known key written correctly, with a value of its type, gives no warning.
     */
    @Test
    fun `property - a near miss of any known key is warned with that key, a known key never is`() {
        val seed = System.nanoTime()
        val random = Random(seed)
        val leaves =
            shipped.getKeys(true).filter {
                !shipped.isConfigurationSection(it) && !it.startsWith("death-causes") && !it.startsWith("ban-durations")
            }
        val sectioned = leaves.filter { '.' in it }
        repeat(cases) { case ->
            val key = leaves.random(random)
            val leaf = key.substringAfterLast('.')
            val typo = misspell(leaf, random)
            val path = if ('.' in key) key.substringBeforeLast('.') + "." + typo else typo
            if (typo == leaf || shipped.contains(path)) return@repeat
            val config = YamlConfiguration().apply { set(path, shipped.get(key)) }
            val warnings = ConfigKeys.unknown(load(config.saveToString()), shipped)
            val where = "seed $seed, case $case: $key as $path"
            if (warnings.size != 1) fail("$where: $warnings")
            if ("'$path'" !in warnings[0]) fail("$where: ${warnings[0]}")
            val hint = Regex("Did you mean '([^']+)'\\?").find(warnings[0])?.groupValues?.get(1)
            // The hint can be another key as close as the one changed, never an unrelated one.
            if (hint == null || ConfigKeys.distance(loose(hint), loose(key)) > 2) fail("$where: ${warnings[0]}")

            val good = sectioned.random(random)
            val clean = YamlConfiguration().apply { set(good, shipped.get(good)) }
            val none = ConfigKeys.unknown(load(clean.saveToString()), shipped)
            if (none.isNotEmpty()) fail("seed $seed, case $case: $good: $none")
        }
    }

    @Test
    fun `world names match without regard to case, as Bukkit's getWorld does`() {
        val settings = Settings(load("disabled-worlds: [World_Lobby]\n"))
        assertFalse(settings.isWorldEnabled("world_lobby"))
        assertTrue(settings.isWorldEnabled("world"))

        val only = Settings(load("enabled-worlds: [Hardcore]\ndisabled-worlds: []\n"))
        assertTrue(only.isWorldEnabled("hardcore"))
        assertFalse(only.isWorldEnabled("world"))
    }

    @Test
    fun `property - a world's case never changes whether deaths count in it`() {
        val seed = System.nanoTime()
        val random = Random(seed)
        val names = listOf("world", "world_nether", "world_the_end", "hardcore", "lobby", "Survival-2")
        repeat(cases / 4) { case ->
            val enabled = names.filter { random.nextInt(3) == 0 }
            val disabled = names.filter { random.nextInt(3) == 0 }
            val settings =
                Settings(
                    YamlConfiguration().apply {
                        set("enabled-worlds", enabled.map { scramble(it, random) })
                        set("disabled-worlds", disabled.map { scramble(it, random) })
                    },
                )
            for (name in names) {
                val expected = name !in disabled && (enabled.isEmpty() || name in enabled)
                val actual = settings.isWorldEnabled(scramble(name, random))
                if (actual != expected) fail("seed $seed, case $case: $name, enabled $enabled, disabled $disabled")
            }
        }
    }

    @Test
    fun `an enabled world that is not loaded is named, a disabled one only when it is close to a loaded one`() {
        val loaded = listOf("world", "world_nether", "hardcore")
        val warnings =
            ConfigKeys.unknownWorlds(
                Settings(load("enabled-worlds: [hardcor, HARDCORE, arena]\ndisabled-worlds: [world_lobby, world_nethr]\n")),
                loaded,
            )
        assertEquals(3, warnings.size, warnings.toString())
        assertTrue(warnings.any { "enabled-worlds names 'hardcor'" in it && "Did you mean 'hardcore'?" in it }, warnings.toString())
        assertTrue(warnings.any { "enabled-worlds names 'arena'" in it && "Did you mean" !in it }, warnings.toString())
        assertTrue(
            warnings.any { "disabled-worlds names 'world_nethr'" in it && "Did you mean 'world_nether'?" in it },
            warnings.toString(),
        )

        // The shipped file names world_lobby, absent on most servers: no warning for it.
        assertEquals(emptyList(), ConfigKeys.unknownWorlds(Settings(load("")), loaded))
    }

    private fun loose(key: String) = key.lowercase().filter { it.isLetterOrDigit() || it == '.' }

    private fun scramble(
        name: String,
        random: Random,
    ): String = name.map { if (random.nextBoolean()) it.uppercaseChar() else it.lowercaseChar() }.joinToString("")

    private fun misspell(
        leaf: String,
        random: Random,
    ): String {
        val i = random.nextInt(leaf.length)
        return when (random.nextInt(5)) {
            0 -> leaf.removeRange(i, i + 1)
            1 -> leaf.substring(0, i) + leaf[i] + leaf.substring(i)
            2 -> leaf.substring(0, i) + ('a' + random.nextInt(26)) + leaf.substring(i + 1)
            3 -> scramble(leaf, random).let { if (it == leaf) leaf.uppercase() else it }
            else -> leaf.replace('-', '_').let { if (it == leaf) leaf + "s" else it }
        }
    }
}
