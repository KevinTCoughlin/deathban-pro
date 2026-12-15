package dev.coughlin.deathban.listener

import dev.coughlin.deathban.config.Messages
import dev.coughlin.deathban.config.Settings
import dev.coughlin.deathban.data.PlayerDataManager
import dev.coughlin.deathban.manager.BanManager
import dev.coughlin.deathban.manager.OffenseManager
import dev.coughlin.deathban.manager.SharedLivesManager
import dev.coughlin.deathban.webhook.WebhookNotifier
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.entity.Player
import org.bukkit.event.entity.EntityDamageEvent
import org.bukkit.event.entity.PlayerDeathEvent
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.event.player.PlayerRespawnEvent
import org.bukkit.plugin.Plugin
import org.bukkit.scheduler.BukkitScheduler
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.logging.Logger
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class GracePeriodTest {
    @TempDir
    lateinit var tempDir: File

    private val uuid = UUID.randomUUID()
    private val sent = mutableListOf<Component>()

    private fun settings(
        mode: String,
        grace: String?,
    ) = Settings(
        YamlConfiguration().apply {
            set("mode", mode)
            set("rolling-window.max-deaths", 1)
            if (grace != null) {
                set("grace-period.enabled", true)
                set("grace-period.duration", grace)
            }
        },
    )

    private fun messages(): Messages {
        val file = File(tempDir, "messages.yml")
        file.writeText(javaClass.getResource("/messages.yml")!!.readText())
        return Messages(file)
    }

    private fun player(firstPlayed: Instant): Player {
        val player = mockk<Player>(relaxed = true)
        val world = mockk<World>(relaxed = true)
        every { player.uniqueId } returns uuid
        every { player.name } returns "Newbie"
        every { player.hasPermission(any<String>()) } returns false
        every { player.world } returns world
        every { world.name } returns "world"
        every { player.location } returns mockk<Location>(relaxed = true)
        every { player.firstPlayed } returns firstPlayed.toEpochMilli()
        val damage = mockk<EntityDamageEvent>(relaxed = true)
        every { damage.cause } returns EntityDamageEvent.DamageCause.FALL
        every { player.lastDamageCause } returns damage
        every { player.sendMessage(any<Component>()) } answers { sent += firstArg<Component>() }
        return player
    }

    private fun die(
        listener: DeathListener,
        player: Player,
    ) {
        val death = mockk<PlayerDeathEvent>(relaxed = true)
        every { death.entity } returns player
        listener.onPlayerDeath(death)
        val respawn = mockk<PlayerRespawnEvent>()
        every { respawn.player } returns player
        listener.onRespawn(respawn)
    }

    private fun plain(component: Component) = PlainTextComponentSerializer.plainText().serialize(component)

    @Test
    fun `a death in the grace period is not recorded and does not ban`() {
        val settings = settings("individual", "1h")
        val dataManager = PlayerDataManager(tempDir, Logger.getLogger("grace"))
        val banManager = mockk<BanManager>(relaxed = true)
        val listener =
            DeathListener(mockk<Plugin>(relaxed = true), settings, messages(), dataManager, OffenseManager(settings), banManager, null)

        die(listener, player(Instant.now().minus(Duration.ofMinutes(10))))

        verify(exactly = 0) { banManager.applyBan(any(), any(), any(), any(), any()) }
        assertEquals(null, dataManager.get(uuid))
        val message = plain(sent.single())
        assertTrue(message.contains("this death did not count"), message)
        assertTrue(message.contains("49m") || message.contains("50m"), message)
    }

    @Test
    fun `after the grace period the same death bans as before`() {
        val settings = settings("individual", "1h")
        val dataManager = PlayerDataManager(tempDir, Logger.getLogger("grace-after"))
        val banManager = mockk<BanManager>(relaxed = true)
        val listener =
            DeathListener(mockk<Plugin>(relaxed = true), settings, messages(), dataManager, OffenseManager(settings), banManager, null)

        die(listener, player(Instant.now().minus(Duration.ofHours(2))))

        verify(exactly = 1) { banManager.applyBan(any(), any(), "FALL", any(), any()) }
    }

    @Test
    fun `with grace off a brand-new player is banned as before`() {
        val settings = settings("individual", null)
        val dataManager = PlayerDataManager(tempDir, Logger.getLogger("grace-off"))
        val banManager = mockk<BanManager>(relaxed = true)
        val listener =
            DeathListener(mockk<Plugin>(relaxed = true), settings, messages(), dataManager, OffenseManager(settings), banManager, null)

        die(listener, player(Instant.now()))

        verify(exactly = 1) { banManager.applyBan(any(), any(), "FALL", any(), any()) }
    }

    @Test
    fun `a shared-mode death in the grace period costs no life and posts nothing`() {
        val settings = settings("shared", "1h")
        val shared = SharedLivesManager(tempDir, Logger.getLogger("grace-shared"), 5, 10)
        val webhook = mockk<WebhookNotifier>(relaxed = true)
        val dataManager = mockk<PlayerDataManager>()
        every { dataManager.get(uuid) } returns null
        val listener =
            DeathListener(
                mockk<Plugin>(relaxed = true),
                settings,
                messages(),
                dataManager,
                mockk(),
                mockk(relaxed = true),
                shared,
                webhook,
            )

        die(listener, player(Instant.now()))
        assertEquals(5, shared.getGlobalPool().lives)
        verify(exactly = 0) { webhook.lifeLost(any(), any(), any(), any(), any(), any()) }

        // Past it, the death takes a life and is posted.
        die(listener, player(Instant.now().minus(Duration.ofDays(1))))
        assertEquals(4, shared.getGlobalPool().lives)
        verify(exactly = 1) { webhook.lifeLost("Newbie", "FALL", "global", 4, 10, any()) }
    }

    @Test
    fun `joining in the grace period says so`() {
        val tasks = mutableListOf<Runnable>()
        val scheduler = mockk<BukkitScheduler>(relaxed = true)
        val plugin = mockk<Plugin>(relaxed = true)
        every { plugin.server.scheduler } returns scheduler
        every { scheduler.runTaskLater(plugin, any<Runnable>(), any<Long>()) } answers {
            tasks += secondArg<Runnable>()
            mockk(relaxed = true)
        }
        val player = player(Instant.now())
        every { plugin.server.getPlayer(uuid) } returns player
        val dataManager = PlayerDataManager(tempDir, Logger.getLogger("grace-join"))
        val listener = JoinListener(plugin, messages(), dataManager, settings = settings("individual", "2h"))
        val join = mockk<PlayerJoinEvent>(relaxed = true)
        every { join.player } returns player

        listener.onPlayerJoin(join)
        tasks.forEach { it.run() }

        val message = plain(sent.single())
        assertTrue(message.contains("new-player grace period"), message)
    }
}
