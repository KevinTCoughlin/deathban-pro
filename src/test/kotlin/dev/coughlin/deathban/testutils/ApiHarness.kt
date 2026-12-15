package dev.coughlin.deathban.testutils

import dev.coughlin.deathban.DeathBanPlugin
import dev.coughlin.deathban.config.BanMode
import dev.coughlin.deathban.config.Messages
import dev.coughlin.deathban.config.Settings
import dev.coughlin.deathban.data.PlayerDataManager
import dev.coughlin.deathban.listener.DeathListener
import dev.coughlin.deathban.manager.BanManager
import dev.coughlin.deathban.manager.DeathBanService
import dev.coughlin.deathban.manager.ExpiryWatcher
import dev.coughlin.deathban.manager.OffenseManager
import dev.coughlin.deathban.manager.SharedLivesManager
import dev.coughlin.deathban.theme.DefaultTheme
import dev.coughlin.deathban.webhook.WebhookNotifier
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.NamespacedKey
import org.bukkit.OfflinePlayer
import org.bukkit.World
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.damage.DamageSource
import org.bukkit.damage.DamageType
import org.bukkit.entity.Player
import org.bukkit.event.entity.EntityDamageEvent
import org.bukkit.event.entity.PlayerDeathEvent
import org.bukkit.event.player.PlayerRespawnEvent
import org.bukkit.scheduler.BukkitScheduler
import java.io.File
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.logging.Level
import java.util.logging.Logger

/**
 * The real listener, ban and offense managers, shared pool, player files, expiry watcher
 * and API service, with Bukkit's event dispatch from [TestEvents]. Only the server,
 * the scheduler, the theme and the Discord webhook are mocks. Call [close] after use.
 */
class ApiHarness(
    dir: File,
    yaml: String,
    sharedLives: Int = 10,
) : AutoCloseable {
    private val logger = Logger.getLogger("ApiHarness").apply { level = Level.OFF }
    private val folder = dir

    val events = TestEvents()
    val settings = Settings(YamlConfiguration().apply { loadFromString("theme-sounds: false\ntheme-particles: false\n$yaml") })
    val messages = Messages(File(dir.apply { mkdirs() }, "messages.yml").apply { if (!exists()) writeText("") })
    val dataManager = PlayerDataManager(dir, logger)
    val webhook = mockk<WebhookNotifier>(relaxed = true)
    val shared: SharedLivesManager? =
        if (settings.mode == BanMode.SHARED) {
            SharedLivesManager(File(dir, "shared"), logger, sharedLives, 20, events = events.caller)
        } else {
            null
        }

    /** Kicks scheduled for 60 ticks after a ban. */
    val kicks = mutableListOf<Runnable>()

    /** Scans of every player file the expiry watcher started. */
    var scans = 0
        private set

    val expiries =
        ExpiryWatcher(dataManager, events.caller, runAsync = {
            scans++
            it.run()
        })
    private val names = mutableMapOf<UUID, String>()

    val plugin: DeathBanPlugin =
        mockk(relaxed = true) {
            every { themeManager.getActiveTheme() } returns DefaultTheme()
            every { sharedLivesManager } returns shared
            every { logger } returns this@ApiHarness.logger
            every { webhook } returns this@ApiHarness.webhook
            every { events } returns this@ApiHarness.events.caller
            every { expiries } returns this@ApiHarness.expiries
            every { server } returns this@ApiHarness.events.server
            every { settings } returns this@ApiHarness.settings
            every { dataManager } returns this@ApiHarness.dataManager
        }
    val banManager = BanManager(plugin, settings, messages, dataManager)
    val listener = DeathListener(plugin, settings, messages, dataManager, OffenseManager(settings), banManager, shared, webhook)
    val api = DeathBanService(plugin)

    init {
        every { plugin.banManager } returns banManager
        every { events.server.getOfflinePlayer(any<UUID>()) } answers {
            val id = firstArg<UUID>()
            mockk<OfflinePlayer>(relaxed = true).also { every { it.name } returns names[id] }
        }
        mockkStatic(Bukkit::class)
        val scheduler = mockk<BukkitScheduler>(relaxed = true)
        every { Bukkit.getScheduler() } returns scheduler
        every { Bukkit.getPlayer(any<UUID>()) } returns null
        every { scheduler.runTaskLater(any(), any<Runnable>(), any<Long>()) } answers {
            kicks += secondArg<Runnable>()
            mockk(relaxed = true)
        }
    }

    /** A player who first joined a month ago, out of any grace period. */
    fun player(
        name: String,
        id: UUID = UUID.randomUUID(),
        sent: MutableList<String> = mutableListOf(),
    ): Player {
        names[id] = name
        val world = mockk<World>(relaxed = true)
        every { world.name } returns "world"
        return mockk<Player>(relaxed = true).also { player ->
            every { player.uniqueId } returns id
            every { player.name } returns name
            every { player.hasPermission(any<String>()) } returns false
            every { player.world } returns world
            every { player.location } returns mockk<Location>(relaxed = true)
            every { player.firstPlayed } returns Instant.now().minus(Duration.ofDays(30)).toEpochMilli()
            every { player.lastDamageCause } answers { lastDamage[id] }
            every { player.killer } returns null
            every { player.sendMessage(any<Component>()) } answers {
                sent += PlainTextComponentSerializer.plainText().serialize(firstArg<Component>())
            }
        }
    }

    private val lastDamage = mutableMapOf<UUID, EntityDamageEvent>()
    private val deaths = mutableMapOf<Pair<UUID, String>, PlayerDeathEvent>()
    private val damages = mutableMapOf<Pair<UUID, String>, EntityDamageEvent>()
    private val respawns = mutableMapOf<UUID, PlayerRespawnEvent>()

    /**
     * [player] dies of damage [type] (recorded as [legacy]), then respawns. The mocks are
     * made once per player and type: property tests die thousands of times.
     */
    fun die(
        player: Player,
        type: String = "fall",
        legacy: EntityDamageEvent.DamageCause = EntityDamageEvent.DamageCause.FALL,
    ) {
        val key = player.uniqueId to type
        val death =
            deaths.getOrPut(key) {
                damages[key] = mockk<EntityDamageEvent>(relaxed = true).also { every { it.cause } returns legacy }
                val damageType = mockk<DamageType>()
                every { damageType.key } returns NamespacedKey.minecraft(type)
                val source = mockk<DamageSource>()
                every { source.damageType } returns damageType
                mockk<PlayerDeathEvent>(relaxed = true).also {
                    every { it.entity } returns player
                    every { it.damageSource } returns source
                }
            }
        lastDamage[player.uniqueId] = damages.getValue(key)
        listener.onPlayerDeath(death)
        val respawn =
            respawns.getOrPut(player.uniqueId) {
                mockk<PlayerRespawnEvent>().also { every { it.player } returns player }
            }
        listener.onRespawn(respawn)
    }

    /** [playerId]'s data as a fresh read of their file shows it. */
    fun onDisk(playerId: UUID) = PlayerDataManager(folder, logger).get(playerId)

    override fun close() {
        events.clear()
        unmockkStatic(Bukkit::class)
    }
}
