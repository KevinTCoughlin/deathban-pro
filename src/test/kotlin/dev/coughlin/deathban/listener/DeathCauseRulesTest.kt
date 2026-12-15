package dev.coughlin.deathban.listener

import dev.coughlin.deathban.config.CauseRule
import dev.coughlin.deathban.config.Messages
import dev.coughlin.deathban.config.Settings
import dev.coughlin.deathban.data.PlayerData
import dev.coughlin.deathban.data.PlayerDataManager
import dev.coughlin.deathban.manager.BanManager
import dev.coughlin.deathban.manager.OffenseManager
import dev.coughlin.deathban.manager.SharedLivesManager
import dev.coughlin.deathban.webhook.WebhookNotifier
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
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
import org.bukkit.plugin.Plugin
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.logging.Logger
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** How `death-causes` rules meet the listener: ignored deaths, ban rules, grace, shared lives. */
class DeathCauseRulesTest {
    @TempDir
    lateinit var tempDir: File

    private val uuid = UUID.randomUUID()
    private val sent = mutableListOf<Component>()

    private val rules =
        """
        death-causes:
          types:
            out_of_world: ignore
            generic_kill: ignore
            lava:
              ban-duration: 10m
          killed-by-player:
            multiplier: 2
        """.trimIndent()

    private fun settings(
        mode: String = "individual",
        maxDeaths: Int = 1,
        extra: String = rules,
    ) = Settings(
        YamlConfiguration().apply {
            loadFromString(extra)
            set("mode", mode)
            set("rolling-window.max-deaths", maxDeaths)
        },
    )

    private fun messages(yaml: String = "death-causes:\n  names:\n    out_of_world: the void\n"): Messages {
        val file = File(tempDir, "messages.yml")
        file.writeText(yaml)
        return Messages(file)
    }

    private val player: Player =
        mockk<Player>(relaxed = true).also { player ->
            val world = mockk<World>(relaxed = true)
            every { player.uniqueId } returns uuid
            every { player.name } returns "Steve"
            every { player.hasPermission(any<String>()) } returns false
            every { player.world } returns world
            every { world.name } returns "world"
            every { player.location } returns mockk<Location>(relaxed = true)
            every { player.firstPlayed } returns Instant.now().minus(Duration.ofDays(30)).toEpochMilli()
            every { player.sendMessage(any<Component>()) } answers { sent += firstArg<Component>() }
        }

    /** A death of damage [type] (recorded as [legacy]), killed by a player or not. */
    private fun die(
        listener: DeathListener,
        type: String,
        legacy: EntityDamageEvent.DamageCause,
        byPlayer: Boolean = false,
    ) {
        val damage = mockk<EntityDamageEvent>(relaxed = true)
        every { damage.cause } returns legacy
        every { player.lastDamageCause } returns damage
        every { player.killer } returns if (byPlayer) mockk<Player>(relaxed = true) else null
        val damageType = mockk<DamageType>()
        every { damageType.key } returns NamespacedKey.minecraft(type)
        val source = mockk<DamageSource>()
        every { source.damageType } returns damageType
        val death = mockk<PlayerDeathEvent>(relaxed = true)
        every { death.entity } returns player
        every { death.damageSource } returns source
        listener.onPlayerDeath(death)
        val respawn = mockk<PlayerRespawnEvent>()
        every { respawn.player } returns player
        listener.onRespawn(respawn)
    }

    private fun plain(component: Component) = PlainTextComponentSerializer.plainText().serialize(component)

    private fun individual(
        settings: Settings,
        dataManager: PlayerDataManager,
        banManager: BanManager,
        messages: Messages = messages(),
    ) = DeathListener(mockk<Plugin>(relaxed = true), settings, messages, dataManager, OffenseManager(settings), banManager, null)

    @Test
    fun `an ignored death is not recorded, does not ban, and the player is told with the cause's name`() {
        val dataManager = PlayerDataManager(tempDir, Logger.getLogger("ignored"))
        val banManager = mockk<BanManager>(relaxed = true)
        val listener = individual(settings(), dataManager, banManager)

        die(listener, "out_of_world", EntityDamageEvent.DamageCause.VOID)
        die(listener, "generic_kill", EntityDamageEvent.DamageCause.KILL)

        verify(exactly = 0) { banManager.applyBan(any(), any(), any(), any(), any()) }
        assertNull(dataManager.get(uuid))
        assertEquals(
            listOf("[DeathBan] That death (the void) did not count.", "[DeathBan] That death (kill) did not count."),
            sent.map(::plain),
        )
    }

    @Test
    fun `an ignored death is no offense and leaves the offense-reset clock alone`() {
        val dataManager = PlayerDataManager(tempDir, Logger.getLogger("offense"))
        val lastDeath = Instant.now().minus(Duration.ofHours(3))
        dataManager.save(PlayerData(uuid, offenseLevel = 2, lastDeathTime = lastDeath))
        val banManager = mockk<BanManager>(relaxed = true)
        val listener = individual(settings(maxDeaths = 2), dataManager, banManager)

        repeat(5) { die(listener, "out_of_world", EntityDamageEvent.DamageCause.VOID) }

        val data = dataManager.get(uuid)!!
        assertEquals(2, data.offenseLevel)
        assertEquals(lastDeath, data.lastDeathTime)
        assertTrue(data.deaths.isEmpty())
        verify(exactly = 0) { banManager.applyBan(any(), any(), any(), any(), any()) }

        // Two counted deaths reach max-deaths 2: the ban is offense 3, not 3 + 5.
        die(listener, "fall", EntityDamageEvent.DamageCause.FALL)
        die(listener, "fall", EntityDamageEvent.DamageCause.FALL)
        val banned = slot<PlayerData>()
        verify(exactly = 1) { banManager.applyBan(player, capture(banned), "FALL", "minecraft:fall", null) }
        assertEquals(3, banned.captured.offenseLevel)
        assertEquals(listOf("FALL", "FALL"), banned.captured.deaths.map { it.cause })
    }

    @Test
    fun `the triggering death's rule goes to the ban`() {
        val banManager = mockk<BanManager>(relaxed = true)
        val listener = individual(settings(), PlayerDataManager(tempDir, Logger.getLogger("rule")), banManager)

        die(listener, "lava", EntityDamageEvent.DamageCause.LAVA)

        verify(exactly = 1) {
            banManager.applyBan(player, any(), "LAVA", "minecraft:lava", CauseRule.Fixed(Duration.ofMinutes(10)))
        }
    }

    @Test
    fun `killed by a player uses that rule unless the damage type has its own`() {
        val dataManager = PlayerDataManager(tempDir, Logger.getLogger("pvp"))
        // The mocked ban saves nothing, so every death below starts from no deaths and bans.
        val banManager = mockk<BanManager>(relaxed = true)
        val listener = individual(settings(), dataManager, banManager)

        die(listener, "player_attack", EntityDamageEvent.DamageCause.ENTITY_ATTACK, byPlayer = true)
        verify(exactly = 1) {
            banManager.applyBan(player, any(), "ENTITY_ATTACK", "minecraft:player_attack", CauseRule.Multiply(2.0))
        }

        // Shot by a player: still a player kill.
        die(listener, "arrow", EntityDamageEvent.DamageCause.PROJECTILE, byPlayer = true)
        verify(exactly = 1) { banManager.applyBan(player, any(), "PROJECTILE", "minecraft:arrow", CauseRule.Multiply(2.0)) }

        // Knocked into lava by a player: the lava rule wins.
        die(listener, "lava", EntityDamageEvent.DamageCause.LAVA, byPlayer = true)
        verify(exactly = 1) { banManager.applyBan(player, any(), "LAVA", "minecraft:lava", CauseRule.Fixed(Duration.ofMinutes(10))) }

        // Into the void by a player: ignored, the void rule wins.
        die(listener, "out_of_world", EntityDamageEvent.DamageCause.VOID, byPlayer = true)
        verify(exactly = 3) { banManager.applyBan(any(), any(), any(), any(), any()) }

        // A mob: no killer, no environment rule, a plain ban.
        die(listener, "mob_attack", EntityDamageEvent.DamageCause.ENTITY_ATTACK)
        verify(exactly = 1) { banManager.applyBan(player, any(), "ENTITY_ATTACK", "minecraft:mob_attack", null) }
    }

    @Test
    fun `the grace period wins over a cause rule`() {
        every { player.firstPlayed } returns Instant.now().toEpochMilli()
        val dataManager = PlayerDataManager(tempDir, Logger.getLogger("grace"))
        val banManager = mockk<BanManager>(relaxed = true)
        val settings = settings(extra = "$rules\ngrace-period:\n  enabled: true\n  duration: 1h\n")
        val listener = individual(settings, dataManager, banManager)

        die(listener, "out_of_world", EntityDamageEvent.DamageCause.VOID)
        die(listener, "lava", EntityDamageEvent.DamageCause.LAVA)

        verify(exactly = 0) { banManager.applyBan(any(), any(), any(), any(), any()) }
        assertNull(dataManager.get(uuid))
        assertEquals(2, sent.size)
        assertTrue(sent.map(::plain).all { it.contains("New-player grace period") }, sent.map(::plain).toString())
    }

    @Test
    fun `an empty ignored message says nothing`() {
        val banManager = mockk<BanManager>(relaxed = true)
        val listener =
            individual(
                settings(),
                PlayerDataManager(tempDir, Logger.getLogger("quiet")),
                banManager,
                messages("death-causes:\n  ignored: ''\n"),
            )

        die(listener, "out_of_world", EntityDamageEvent.DamageCause.VOID)

        assertTrue(sent.isEmpty())
        verify(exactly = 0) { banManager.applyBan(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `shared lives - an ignored death costs no life and posts nothing, a counted one posts the cause's type`() {
        val shared = SharedLivesManager(tempDir, Logger.getLogger("shared"), 1, 10)
        val webhook = mockk<WebhookNotifier>(relaxed = true)
        val banManager = mockk<BanManager>(relaxed = true)
        val dataManager = PlayerDataManager(tempDir, Logger.getLogger("shared-data"))
        val settings = settings(mode = "shared")
        val listener =
            DeathListener(mockk<Plugin>(relaxed = true), settings, messages(), dataManager, mockk(), banManager, shared, webhook)

        die(listener, "out_of_world", EntityDamageEvent.DamageCause.VOID)
        assertEquals(1, shared.getGlobalPool().lives)
        verify(exactly = 0) { webhook.lifeLost(any(), any(), any(), any(), any(), any()) }

        die(listener, "fall", EntityDamageEvent.DamageCause.FALL)
        assertEquals(0, shared.getGlobalPool().lives)
        verify(exactly = 1) { webhook.lifeLost("Steve", "FALL", "global", 0, 10, "minecraft:fall") }

        // Empty pool: an ignored death still costs nothing and bans no one.
        die(listener, "generic_kill", EntityDamageEvent.DamageCause.KILL)
        verify(exactly = 0) { banManager.applySharedBan(any(), any(), any(), any()) }

        // A counted one bans, with its rule.
        die(listener, "lava", EntityDamageEvent.DamageCause.LAVA)
        verify(exactly = 1) {
            banManager.applySharedBan(player, "LAVA", "minecraft:lava", CauseRule.Fixed(Duration.ofMinutes(10)))
        }
    }
}
