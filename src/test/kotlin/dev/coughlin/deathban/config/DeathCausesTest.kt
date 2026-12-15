package dev.coughlin.deathban.config

import org.bukkit.configuration.file.YamlConfiguration
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class DeathCausesTest {
    private fun settings(
        yaml: String,
        damageTypes: Set<String> = DamageTypes.API,
    ) = Settings(YamlConfiguration().apply { loadFromString(yaml) }, damageTypes)

    private fun error(yaml: String): String = assertThrows<IllegalArgumentException> { settings(yaml) }.message!!

    private fun death(
        type: String?,
        byPlayer: Boolean = false,
    ) = DeathCause("X", type?.let { "minecraft:$it" }, byPlayer)

    @Test
    fun `the Paper API's vanilla damage types are known without a server`() {
        for (type in listOf("out_of_world", "player_attack", "generic_kill", "fall", "lava", "arrow", "mob_attack")) {
            assertTrue("minecraft:$type" in DamageTypes.API, type)
        }
        assertTrue(DamageTypes.API.size > 40, "${DamageTypes.API.size}")
    }

    @Test
    fun `an absent or empty section changes nothing`() {
        for (yaml in listOf("", "death-causes:\n", "death-causes: {}\n", "death-causes:\n  types: {}\n")) {
            val rules = settings(yaml).deathCauses
            assertTrue(rules.isEmpty, yaml)
            assertNull(rules.ruleFor(death("out_of_world")), yaml)
            assertNull(rules.ruleFor(death("player_attack", byPlayer = true)), yaml)
        }
        assertSame(DeathCauseRules.NONE, settings("").deathCauses)
    }

    @Test
    fun `the shipped config yml has no rules`() {
        val shipped = javaClass.getResource("/config.yml")!!.readText()
        assertTrue(settings(shipped).deathCauses.isEmpty)
    }

    @Test
    fun `each rule type parses`() {
        val rules =
            settings(
                """
                death-causes:
                  types:
                    out_of_world: ignore
                    LAVA: Count
                    minecraft:player_attack:
                      multiplier: 2
                    fall:
                      multiplier: '0.5'
                    drown:
                      ban-duration: 30m
                  killed-by-player:
                    multiplier: 3
                  environment: ignore
                """.trimIndent(),
            ).deathCauses
        assertEquals(
            mapOf(
                "minecraft:out_of_world" to CauseRule.Ignore,
                "minecraft:lava" to CauseRule.Count,
                "minecraft:player_attack" to CauseRule.Multiply(2.0),
                "minecraft:fall" to CauseRule.Multiply(0.5),
                "minecraft:drown" to CauseRule.Fixed(Duration.ofMinutes(30)),
            ),
            rules.byType,
        )
        assertEquals(CauseRule.Multiply(3.0), rules.killedByPlayer)
        assertEquals(CauseRule.Ignore, rules.environment)
    }

    @Test
    fun `a type rule wins over the killed-by-player and environment rules`() {
        val rules =
            settings(
                """
                death-causes:
                  types:
                    out_of_world: ignore
                    lava: count
                  killed-by-player:
                    multiplier: 2
                  environment:
                    ban-duration: 5m
                """.trimIndent(),
            ).deathCauses
        // Knocked into the void by a player: the void rule.
        assertEquals(CauseRule.Ignore, rules.ruleFor(death("out_of_world", byPlayer = true)))
        assertEquals(CauseRule.Count, rules.ruleFor(death("lava", byPlayer = true)))
        assertEquals(CauseRule.Count, rules.ruleFor(death("lava")))
        assertEquals(CauseRule.Multiply(2.0), rules.ruleFor(death("arrow", byPlayer = true)))
        assertEquals(CauseRule.Fixed(Duration.ofMinutes(5)), rules.ruleFor(death("fall")))
        // No damage type at all still gets the killer rules.
        assertEquals(CauseRule.Fixed(Duration.ofMinutes(5)), rules.ruleFor(death(null)))
        assertTrue(rules.isIgnored(death("out_of_world")))
    }

    @Test
    fun `without a killer rule only the listed types change`() {
        val rules = settings("death-causes:\n  types:\n    out_of_world: ignore\n").deathCauses
        assertNull(rules.ruleFor(death("fall")))
        assertNull(rules.ruleFor(death("player_attack", byPlayer = true)))
    }

    @Test
    fun `ban lengths follow the rule`() {
        val hour = Duration.ofHours(1)
        assertEquals(hour, CauseRule.banDuration(null, hour))
        assertEquals(hour, CauseRule.banDuration(CauseRule.Count, hour))
        assertEquals(Duration.ofHours(2), CauseRule.banDuration(CauseRule.Multiply(2.0), hour))
        assertEquals(Duration.ofMinutes(15), CauseRule.banDuration(CauseRule.Multiply(0.25), hour))
        assertEquals(Duration.ofMinutes(30), CauseRule.banDuration(CauseRule.Fixed(Duration.ofMinutes(30)), hour))
        // Never shorter than a second, so a ban is never already over.
        assertEquals(Duration.ofSeconds(1), CauseRule.banDuration(CauseRule.Multiply(0.001), Duration.ofSeconds(2)))
        // The largest ban TimeUtil accepts, times the largest multiplier, does not overflow.
        val longest = Duration.ofDays(36_524_250)
        assertEquals(longest.multipliedBy(100), CauseRule.banDuration(CauseRule.Multiply(100.0), longest))
    }

    @Test
    fun `an unknown damage type is refused with a clear error`() {
        val message = error("death-causes:\n  types:\n    voidd: ignore\n")
        assertTrue(message.startsWith("Invalid configuration:"), message)
        assertTrue(message.contains("death-causes.types.voidd: unknown damage type 'voidd'"), message)
        assertTrue(message.contains("out_of_world"), message)
    }

    @Test
    fun `an old DamageCause name is refused with the damage type to use`() {
        val message = error("death-causes:\n  types:\n    VOID: ignore\n    ENTITY_ATTACK:\n      multiplier: 2\n")
        assertTrue(message.contains("'VOID' is a DamageCause name; use out_of_world"), message)
        assertTrue(message.contains("'ENTITY_ATTACK' is a DamageCause name; use player_attack or mob_attack"), message)
    }

    @Test
    fun `a datapack damage type is accepted when the server knows it`() {
        val known = DamageTypes.API + "mypack:spikes"
        val rules = settings("death-causes:\n  types:\n    mypack:spikes: ignore\n", known).deathCauses
        assertEquals(CauseRule.Ignore, rules.byType["mypack:spikes"])
        assertThrows<IllegalArgumentException> { settings("death-causes:\n  types:\n    mypack:spikes: ignore\n") }
    }

    @Test
    fun `bad rules are refused and every problem is named in one error`() {
        val message =
            error(
                """
                death-causes:
                  out_of_world: ignore
                  killed-by-palyer: ignore
                  types:
                    fall: skip
                    lava:
                      multiplier: 0
                    drown:
                      multiplier: 101
                    arrow:
                      multiplier: lots
                    cactus:
                      ban-duration: soon
                    magic:
                      multiplier: 2
                      ban-duration: 1h
                    starve:
                      double: true
                    in_wall: {}
                    wither: 3
                  environment: maybe
                mode: teams
                """.trimIndent(),
            )
        for (want in listOf(
            "death-causes.out_of_world is not a setting: use types, killed-by-player or environment; damage types go under death-causes.types",
            "death-causes.killed-by-palyer is not a setting",
            "death-causes.types.fall must be ignore, count, or a section with multiplier or ban-duration, not 'skip'",
            "death-causes.types.lava.multiplier must be a number above 0 and at most 100, not '0'",
            "death-causes.types.drown.multiplier must be a number above 0 and at most 100, not '101'",
            "death-causes.types.arrow.multiplier must be a number above 0 and at most 100, not 'lots'",
            "death-causes.types.cactus.ban-duration: Invalid duration 'soon'",
            "death-causes.types.magic must have exactly one of multiplier or ban-duration",
            "death-causes.types.starve: unknown setting double; use multiplier or ban-duration",
            "death-causes.types.in_wall must have exactly one of multiplier or ban-duration",
            "death-causes.types.wither must be ignore, count, or a section with multiplier or ban-duration",
            "death-causes.environment must be ignore, count, or a section with multiplier or ban-duration, not 'maybe'",
            "mode must be 'individual' or 'shared'",
        )) {
            assertTrue(message.contains(want), "missing <$want> in:\n$message")
        }
    }

    @Test
    fun `the same type twice is refused`() {
        val message = error("death-causes:\n  types:\n    out_of_world: ignore\n    minecraft:OUT_OF_WORLD: count\n")
        assertTrue(message.contains("minecraft:out_of_world has more than one rule"), message)
    }

    @Test
    fun `a death-causes value that is not a section is refused`() {
        assertTrue(error("death-causes: ignore\n").contains("death-causes must be a section"))
        assertTrue(error("death-causes:\n  types: ignore\n").contains("death-causes.types must be a list"))
    }

    @Test
    fun `a refused reload keeps the previous rules`() {
        var current = YamlConfiguration().apply { loadFromString("death-causes:\n  types:\n    out_of_world: ignore\n") }
        val before = Settings(current)
        assertThrows<IllegalArgumentException> {
            reloadSettings({ current }, DamageTypes.API) {
                current = YamlConfiguration().apply { loadFromString("death-causes:\n  types:\n    VOID: ignore\n") }
            }
        }
        assertEquals(CauseRule.Ignore, before.deathCauses.byType["minecraft:out_of_world"])
        assertEquals(CauseRule.Ignore, Settings(current).deathCauses.byType["minecraft:out_of_world"])
    }

    @Test
    fun `normalize adds the minecraft namespace and lower-cases`() {
        assertEquals("minecraft:out_of_world", DamageTypes.normalize(" OUT_OF_WORLD "))
        assertEquals("mypack:spikes", DamageTypes.normalize("MyPack:Spikes"))
    }
}
