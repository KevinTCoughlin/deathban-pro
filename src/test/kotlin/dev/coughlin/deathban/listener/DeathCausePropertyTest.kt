package dev.coughlin.deathban.listener

import dev.coughlin.deathban.DeathBanPlugin
import dev.coughlin.deathban.config.CauseRule
import dev.coughlin.deathban.config.DeathCause
import dev.coughlin.deathban.config.Messages
import dev.coughlin.deathban.config.Settings
import dev.coughlin.deathban.data.PlayerDataManager
import dev.coughlin.deathban.manager.BanManager
import dev.coughlin.deathban.manager.OffenseManager
import dev.coughlin.deathban.manager.SharedLivesManager
import dev.coughlin.deathban.theme.DefaultTheme
import io.mockk.clearAllMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.NamespacedKey
import org.bukkit.World
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.damage.DamageSource
import org.bukkit.damage.DamageType
import org.bukkit.entity.Player
import org.bukkit.event.entity.EntityDamageEvent
import org.bukkit.event.entity.PlayerDeathEvent
import org.bukkit.event.player.PlayerRespawnEvent
import org.bukkit.scheduler.BukkitScheduler
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.logging.Level
import java.util.logging.Logger
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/**
 * Seeded property test: random `death-causes` configs and death sequences run through
 * the real listener, offense and ban managers, shared pool and player files, against a
 * small model of the rules. Checks that an ignored cause never bans, records a death,
 * costs a life or raises the offense level; that each ban has the length its rule gives;
 * and that no section, an empty one, or one of only `count` rules behaves as before.
 * The seed and case are in every failure message.
 */
class DeathCausePropertyTest {
    @TempDir
    lateinit var tempDir: File

    private val logger = Logger.getLogger("DeathCausePropertyTest").apply { level = Level.OFF }

    @BeforeEach
    fun setUp() {
        mockkStatic(Bukkit::class)
        val scheduler = mockk<BukkitScheduler>(relaxed = true)
        every { Bukkit.getScheduler() } returns scheduler
        every { Bukkit.getPlayer(any<UUID>()) } returns null
    }

    @AfterEach
    fun tearDown() {
        unmockkStatic(Bukkit::class)
    }

    private data class Death(
        val type: String,
        val legacy: EntityDamageEvent.DamageCause,
        val byPlayer: Boolean,
        // When this death bans, the ban ends before the next death. Otherwise the next
        // death comes while still banned and must change nothing.
        val banEndsAfter: Boolean,
    )

    private data class Scenario(
        val shared: Boolean,
        val maxDeaths: Int,
        val lives: Int,
        val byType: Map<String, CauseRule>,
        val killedByPlayer: CauseRule?,
        val environment: CauseRule?,
        val deaths: List<Death>,
    ) {
        fun rule(death: Death): CauseRule? = byType["minecraft:${death.type}"] ?: if (death.byPlayer) killedByPlayer else environment

        fun yaml(): String =
            buildString {
                appendLine("mode: ${if (shared) "shared" else "individual"}")
                appendLine("rolling-window:\n  max-deaths: $maxDeaths")
                appendLine("shared-lives:\n  default-lives: $lives")
                appendLine("theme-sounds: false\ntheme-particles: false")
                if (byType.isEmpty() && killedByPlayer == null && environment == null) return@buildString
                appendLine("death-causes:")
                appendLine("  types:${if (byType.isEmpty()) " {}" else ""}")
                for ((type, rule) in byType) appendLine("    ${type.removePrefix("minecraft:")}: ${yaml(rule)}")
                killedByPlayer?.let { appendLine("  killed-by-player: ${yaml(it)}") }
                environment?.let { appendLine("  environment: ${yaml(it)}") }
            }

        private fun yaml(rule: CauseRule): String =
            when (rule) {
                CauseRule.Ignore -> "ignore"
                CauseRule.Count -> "count"
                is CauseRule.Multiply -> "{multiplier: ${rule.factor}}"
                is CauseRule.Fixed -> "{ban-duration: ${rule.duration.toMinutes()}m}"
            }
    }

    private val types =
        listOf(
            "out_of_world" to EntityDamageEvent.DamageCause.VOID,
            "generic_kill" to EntityDamageEvent.DamageCause.KILL,
            "fall" to EntityDamageEvent.DamageCause.FALL,
            "lava" to EntityDamageEvent.DamageCause.LAVA,
            "player_attack" to EntityDamageEvent.DamageCause.ENTITY_ATTACK,
            "mob_attack" to EntityDamageEvent.DamageCause.ENTITY_ATTACK,
            "arrow" to EntityDamageEvent.DamageCause.PROJECTILE,
            "drown" to EntityDamageEvent.DamageCause.DROWNING,
        )

    private fun randomRule(random: Random): CauseRule =
        when (random.nextInt(4)) {
            0 -> CauseRule.Ignore
            1 -> CauseRule.Count
            2 -> CauseRule.Multiply(listOf(0.5, 2.0, 3.0, 10.0)[random.nextInt(4)])
            else -> CauseRule.Fixed(Duration.ofMinutes(listOf(5L, 90L, 600L)[random.nextInt(3)]))
        }

    private fun scenario(random: Random): Scenario {
        val byType = linkedMapOf<String, CauseRule>()
        for ((type, _) in types) if (random.nextInt(3) == 0) byType["minecraft:$type"] = randomRule(random)
        return Scenario(
            shared = random.nextBoolean(),
            maxDeaths = random.nextInt(1, 4),
            lives = random.nextInt(0, 4),
            byType = byType,
            killedByPlayer = if (random.nextInt(3) == 0) randomRule(random) else null,
            environment = if (random.nextInt(4) == 0) randomRule(random) else null,
            deaths =
                List(random.nextInt(1, 30)) {
                    val (type, legacy) = types[random.nextInt(types.size)]
                    Death(type, legacy, byPlayer = random.nextInt(3) == 0, banEndsAfter = random.nextInt(4) != 0)
                },
        )
    }

    /**
     * What each death does, from the rules as documented: "-" for nothing, "death n" or
     * "life n" for a counted death, "ban offense length" for a ban.
     */
    private fun model(scenario: Scenario): List<String> {
        val levels = listOf(1L, 6L, 24L, 72L, 168L).map(Duration::ofHours)
        var deaths = 0
        var offense = 0
        var lives = scenario.lives
        var banned = false
        return scenario.deaths.map { death ->
            val rule = scenario.rule(death)
            val outcome =
                when {
                    banned || rule == CauseRule.Ignore -> "-"
                    scenario.shared && lives > 0 -> "life ${--lives}"
                    scenario.shared -> "ban 0 ${length(rule, Duration.ofHours(1)).toMillis()}".also { banned = true }
                    ++deaths < scenario.maxDeaths -> "death $deaths"
                    else -> {
                        offense++
                        deaths = 0
                        banned = true
                        "ban $offense ${length(rule, levels[minOf(offense, levels.size) - 1]).toMillis()}"
                    }
                }
            if (banned && death.banEndsAfter) banned = false
            outcome
        }
    }

    private fun length(
        rule: CauseRule?,
        base: Duration,
    ): Duration =
        when (rule) {
            is CauseRule.Multiply -> Duration.ofMillis(Math.round(base.toMillis() * rule.factor))
            is CauseRule.Fixed -> rule.duration
            else -> base
        }

    /** The same deaths through the plugin, read back as [model] writes them. */
    private fun run(
        scenario: Scenario,
        yaml: String,
        dir: File,
        context: String,
    ): List<String> {
        dir.mkdirs()
        val settings = Settings(YamlConfiguration().apply { loadFromString(yaml) })
        val messages = Messages(File(dir, "messages.yml").apply { writeText("") })
        val dataManager = PlayerDataManager(dir, logger)
        val shared = if (scenario.shared) SharedLivesManager(File(dir, "shared"), logger, scenario.lives, 20) else null
        val plugin = mockk<DeathBanPlugin>(relaxed = true)
        every { plugin.themeManager.getActiveTheme() } returns DefaultTheme()
        every { plugin.sharedLivesManager } returns shared
        every { plugin.logger } returns logger
        val listener =
            DeathListener(
                plugin,
                settings,
                messages,
                dataManager,
                OffenseManager(settings),
                BanManager(plugin, settings, messages, dataManager),
                shared,
            )
        val uuid = UUID.randomUUID()
        val player = mockk<Player>(relaxed = true)
        val world = mockk<World>(relaxed = true)
        every { player.uniqueId } returns uuid
        every { player.name } returns "Prop"
        every { player.hasPermission(any<String>()) } returns false
        every { player.world } returns world
        every { world.name } returns "world"
        every { player.location } returns mockk<Location>(relaxed = true)
        every { player.firstPlayed } returns 1L

        // One set of mocks per run, answering for the current death: thousands of
        // mocks per test run out of the test JVM's heap.
        var current = scenario.deaths.first()
        val killer = mockk<Player>(relaxed = true)
        val damages =
            types.map { it.second }.distinct().associateWith { legacy ->
                mockk<EntityDamageEvent>().also { every { it.cause } returns legacy }
            }
        every { player.lastDamageCause } answers { damages.getValue(current.legacy) }
        every { player.killer } answers { if (current.byPlayer) killer else null }
        val events =
            types.associate { (name, _) ->
                val type = mockk<DamageType>()
                every { type.key } returns NamespacedKey.minecraft(name)
                val source = mockk<DamageSource>()
                every { source.damageType } returns type
                val event = mockk<PlayerDeathEvent>()
                every { event.entity } returns player
                every { event.damageSource } returns source
                name to event
            }
        val respawn = mockk<PlayerRespawnEvent>()
        every { respawn.player } returns player

        return scenario.deaths.mapIndexed { index, death ->
            val before = dataManager.get(uuid)?.snapshot()
            val livesBefore = shared?.getGlobalPool()?.lives
            current = death
            listener.onPlayerDeath(events.getValue(death.type))
            listener.onRespawn(respawn)

            val after = dataManager.get(uuid)
            val ban = after?.currentBan
            val outcome =
                when {
                    ban != null && ban != before?.currentBan -> {
                        val rule = scenario.rule(death)
                        assertNotEquals<CauseRule?>(CauseRule.Ignore, rule, "an ignored death banned: $context death=$index")
                        assertEquals("minecraft:${death.type}", ban.damageType, "$context death=$index")
                        assertEquals(death.legacy.name, ban.deathCause, "$context death=$index")
                        "ban ${ban.offenseLevel} ${Duration.between(ban.startTime, ban.endTime).toMillis()}"
                    }
                    shared != null && shared.getGlobalPool().lives != livesBefore -> "life ${shared.getGlobalPool().lives}"
                    after != null && after.deaths.size != (before?.deaths?.size ?: 0) -> "death ${after.deaths.size}"
                    else -> "-"
                }
            if (scenario.rule(death) == CauseRule.Ignore) {
                assertEquals("-", outcome, "an ignored death changed something: $context death=$index")
                assertEquals(before?.offenseLevel, after?.offenseLevel, "$context death=$index")
                assertEquals(before?.lastDeathTime, after?.lastDeathTime, "$context death=$index")
            }
            // A ban that ends before the next death; the model does the same.
            if (death.banEndsAfter && after?.isBanned() == true) {
                after.currentBan = after.currentBan!!.copy(endTime = Instant.now().minusMillis(1))
            }
            outcome
        }
    }

    @Test
    fun `random cause rules match the model, ignored causes never ban, and no rules is the old behaviour`() {
        val seed = 20261215L
        val random = Random(seed)
        repeat(200) { case ->
            val scenario = scenario(random)
            val context = "seed=$seed case=$case\n${scenario.yaml()}deaths=${scenario.deaths}"
            val dir = File(tempDir, "case-$case")
            // Drop the previous case's mocks and their recorded calls.
            clearAllMocks()
            unmockkStatic(Bukkit::class)
            setUp()

            assertEquals(model(scenario), run(scenario, scenario.yaml(), File(dir, "rules"), context), context)

            // Without rules, as before: no section, an empty one, and only count rules.
            val plain = scenario.copy(byType = emptyMap(), killedByPlayer = null, environment = null)
            val before = model(plain)
            val counted =
                scenario.copy(
                    byType = scenario.byType.mapValues { CauseRule.Count },
                    killedByPlayer = scenario.killedByPlayer?.let { CauseRule.Count },
                    environment = scenario.environment?.let { CauseRule.Count },
                )
            val empty = plain.yaml() + "death-causes:\n  types: {}\n"
            for ((label, yaml) in listOf("absent" to plain.yaml(), "empty" to empty, "count" to counted.yaml())) {
                assertEquals(before, run(plain, yaml, File(dir, label), "$context\n$label"), "$context\n$label")
            }
        }
    }

    @Test
    fun `the model agrees with ruleFor`() {
        // The model reads rules as the plugin's DeathCauseRules does; check that once.
        val random = Random(7)
        repeat(500) {
            val scenario = scenario(random)
            val rules = Settings(YamlConfiguration().apply { loadFromString(scenario.yaml()) }).deathCauses
            for (death in scenario.deaths) {
                assertEquals(
                    scenario.rule(death),
                    rules.ruleFor(DeathCause(death.legacy.name, "minecraft:${death.type}", death.byPlayer)),
                    scenario.yaml(),
                )
            }
        }
    }
}
