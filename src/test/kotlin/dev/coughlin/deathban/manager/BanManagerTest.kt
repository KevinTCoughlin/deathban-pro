package dev.coughlin.deathban.manager

import dev.coughlin.deathban.DeathBanPlugin
import dev.coughlin.deathban.config.CauseRule
import dev.coughlin.deathban.config.Messages
import dev.coughlin.deathban.config.Settings
import dev.coughlin.deathban.data.DeathRecord
import dev.coughlin.deathban.data.LocationData
import dev.coughlin.deathban.data.PlayerDataManager
import dev.coughlin.deathban.theme.BanContext
import dev.coughlin.deathban.theme.DefaultTheme
import dev.coughlin.deathban.webhook.WebhookNotifier
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.spyk
import io.mockk.unmockkStatic
import io.mockk.verify
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import net.kyori.adventure.title.Title
import org.bukkit.Bukkit
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.entity.Player
import org.bukkit.event.player.PlayerKickEvent
import org.bukkit.scheduler.BukkitScheduler
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.logging.Logger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BanManagerTest {
    @TempDir
    lateinit var tempDir: File

    private lateinit var manager: BanManager
    private lateinit var plugin: DeathBanPlugin
    private lateinit var dataManager: PlayerDataManager
    private lateinit var player: Player
    private lateinit var kick: Runnable

    @BeforeEach
    fun setUp() {
        mockkStatic(Bukkit::class)
        val scheduler = mockk<BukkitScheduler>(relaxed = true)
        every { Bukkit.getScheduler() } returns scheduler
        every { scheduler.runTaskLater(any(), any<Runnable>(), 60L) } answers {
            assertTrue(PlayerDataManager(tempDir, Logger.getLogger("ReloadTest")).get(player.uniqueId)!!.isBanned())
            kick = secondArg()
            mockk(relaxed = true)
        }
        plugin = mockk(relaxed = true)
        every { plugin.themeManager.getActiveTheme() } returns DefaultTheme()
        val config = YamlConfiguration()
        config.set("theme-sounds", false)
        config.set("theme-particles", false)
        dataManager = PlayerDataManager(tempDir, Logger.getLogger("BanManagerTest"))
        // messages.yml as shipped: nothing edited, so the theme supplies the ban text.
        val messages = mockk<Messages>(relaxed = true)
        every { messages.editedBanTitle() } returns null
        every { messages.editedBanSubtitle(any()) } returns null
        every { messages.editedKickMessage(any()) } returns null
        every { messages.editedSharedLivesKickMessage(any(), any()) } returns null
        manager = BanManager(plugin, Settings(config), messages, dataManager)
        player = mockk(relaxed = true)
        every { player.uniqueId } returns UUID.randomUUID()
        every { player.isOnline } returns true
        every { Bukkit.getPlayer(player.uniqueId) } returns player
    }

    @AfterEach
    fun tearDown() {
        unmockkStatic(Bukkit::class)
    }

    @Test
    fun `ban pardon and reset history commits together and survives restart`() {
        every { Bukkit.getPlayer(player.uniqueId) } returns player
        val data = dataManager.getOrCreate(player.uniqueId)
        data.offenseLevel = 1
        manager.applyBan(player, data, "FALL")
        manager.pardon(player.uniqueId, "Moderator")
        manager.reset(player.uniqueId, "Owner")
        val reloaded = PlayerDataManager(tempDir, Logger.getAnonymousLogger()).get(player.uniqueId)!!
        kotlin.test.assertEquals(listOf("BANNED", "PARDONED", "RESET"), reloaded.history.map { it.action })
        kotlin.test.assertEquals(
            "FALL",
            reloaded.history
                .first()
                .ban!!
                .deathCause,
        )
        kotlin.test.assertEquals("Moderator", reloaded.history[1].actor)
        kotlin.test.assertEquals("Owner", reloaded.history[2].actor)
        assertNull(reloaded.currentBan)
    }

    @Test
    fun `ban and pardon are handed to the Discord webhook`() {
        every { Bukkit.getPlayer(player.uniqueId) } returns player
        every { player.name } returns "Steve"
        val webhook = mockk<WebhookNotifier>(relaxed = true)
        every { plugin.webhook } returns webhook
        val id = player.uniqueId
        val data = dataManager.getOrCreate(id)
        data.offenseLevel = 1
        manager.applyBan(player, data, "FALL")
        val ban = dataManager.get(id)!!.currentBan!!
        verify(exactly = 1) { webhook.banned(id, "Steve", ban) }

        manager.pardon(id, "Moderator", "Steve")
        verify(exactly = 1) { webhook.pardoned(id, "Steve", "Moderator") }

        // Not banned: nothing to pardon, nothing posted.
        manager.pardon(id, "Moderator", "Steve")
        verify(exactly = 1) { webhook.pardoned(any(), any(), any()) }
    }

    @Test
    fun `delayed kick does nothing when the player is offline`() {
        every { Bukkit.getPlayer(player.uniqueId) } returns null
        val data = dataManager.getOrCreate(player.uniqueId)
        data.offenseLevel = 1
        manager.applyBan(player, data, "FALL")

        kick.run()

        verify(exactly = 0) { player.kick(any<Component>(), any<PlayerKickEvent.Cause>()) }
    }

    @Test
    fun `active individual ban kicks after delay`() {
        val data = dataManager.getOrCreate(player.uniqueId)
        data.offenseLevel = 1
        manager.applyBan(player, data, "FALL")

        kick.run()

        val shown = slot<Title>()
        verify(exactly = 1) { player.showTitle(capture(shown)) }
        val times = shown.captured.times()
        assertEquals(Duration.ofMillis(500), times?.fadeIn())
        assertEquals(Duration.ofMillis(3_500), times?.stay())
        assertEquals(Duration.ofMillis(1_000), times?.fadeOut())
        val reason = slot<Component>()
        verify(exactly = 1) { player.kick(capture(reason), PlayerKickEvent.Cause.PLUGIN) }
        assertTrue(PlainTextComponentSerializer.plainText().serialize(reason.captured).contains("Death Ban"))
    }

    @Test
    fun `retained player reference cannot clear committed ban when saved again`() {
        val retained = dataManager.getOrCreate(player.uniqueId)
        retained.offenseLevel = 1
        manager.applyBan(player, retained, "FALL")

        assertTrue(retained.isBanned())
        dataManager.saveAsync(retained)

        assertTrue(PlayerDataManager(tempDir, Logger.getLogger("ReloadTest")).get(player.uniqueId)!!.isBanned())
    }

    @Test
    fun `retained player reference cannot restore pardoned or reset ban`() {
        every { Bukkit.getPlayer(player.uniqueId) } returns player
        val retained = dataManager.getOrCreate(player.uniqueId)
        retained.offenseLevel = 1
        manager.applyBan(player, retained, "FALL")
        manager.pardon(player.uniqueId)
        assertFalse(retained.isBanned())
        dataManager.saveAsync(retained)
        assertFalse(PlayerDataManager(tempDir, Logger.getLogger("ReloadTest")).get(player.uniqueId)!!.isBanned())

        manager.applyBan(player, retained, "FALL")
        manager.reset(player.uniqueId)
        assertFalse(retained.isBanned())
        dataManager.saveAsync(retained)
        assertFalse(PlayerDataManager(tempDir, Logger.getLogger("ReloadTest")).get(player.uniqueId)!!.isBanned())
    }

    @Test
    fun `reset before delayed individual kick keeps player connected`() {
        val data = dataManager.getOrCreate(player.uniqueId)
        data.offenseLevel = 1
        manager.applyBan(player, data, "FALL")
        manager.reset(player.uniqueId)

        kick.run()

        verify(exactly = 0) { player.kick(any<Component>(), any<PlayerKickEvent.Cause>()) }
    }

    @Test
    fun `older scheduled kick does not enforce a replacement ban`() {
        val data = dataManager.getOrCreate(player.uniqueId)
        data.offenseLevel = 1
        manager.applyBan(player, data, "FALL")
        val current = dataManager.get(player.uniqueId)!!
        current.currentBan = current.currentBan!!.copy(endTime = Instant.now().plusSeconds(7200))

        kick.run()

        verify(exactly = 0) { player.kick(any<Component>(), any<PlayerKickEvent.Cause>()) }
    }

    @Test
    fun `pardon before delayed shared kick keeps player connected`() {
        every { Bukkit.getPlayer(player.uniqueId) } returns player
        manager.applySharedBan(player, "FALL")
        manager.pardon(player.uniqueId)

        kick.run()

        verify(exactly = 0) { player.kick(any<Component>(), any<PlayerKickEvent.Cause>()) }
    }

    @Test
    fun `failed ban write leaves player unbanned without title or scheduled kick`() {
        val data = dataManager.getOrCreate(player.uniqueId)
        data.offenseLevel = 1
        blockRecordWrite()

        assertFailsWith<IOException> { manager.applyBan(player, data, "FALL") }

        assertNull(dataManager.get(player.uniqueId)!!.currentBan)
        verify(exactly = 0) { player.showTitle(any<Title>()) }
        assertTrue(!this::kick.isInitialized)
    }

    @Test
    fun `failed pardon or reset write preserves active cached ban`() {
        every { Bukkit.getPlayer(player.uniqueId) } returns player
        manager.applySharedBan(player, "FALL")
        blockRecordWrite()

        assertFailsWith<IOException> { manager.pardon(player.uniqueId) }
        assertTrue(dataManager.get(player.uniqueId)!!.isBanned())
        assertFailsWith<IOException> { manager.reset(player.uniqueId) }
        assertTrue(dataManager.get(player.uniqueId)!!.isBanned())
    }

    @Test
    fun `ban spends the deaths that triggered it`() {
        val data = dataManager.getOrCreate(player.uniqueId)
        repeat(3) {
            data.deaths.add(DeathRecord(Instant.now(), "world", "LAVA", location = LocationData(0.0, 64.0, 0.0)))
        }
        data.offenseLevel = 1

        manager.applyBan(player, data, "LAVA")

        // Left in place, these three would still be in the 24h window when a one-hour
        // ban ends, and the player's next death would ban them again.
        val reloaded = PlayerDataManager(tempDir, Logger.getAnonymousLogger()).get(player.uniqueId)!!
        assertTrue(data.deaths.isEmpty())
        assertTrue(reloaded.deaths.isEmpty())
        assertEquals(3, OffenseManager(Settings(YamlConfiguration())).getRemainingLives(reloaded))
        assertEquals(1, reloaded.offenseLevel)
        assertEquals(
            "LAVA",
            reloaded.history
                .single()
                .ban!!
                .deathCause,
        )
    }

    @Test
    fun `shared ban kick message counts the player's own pool`() {
        val shared = SharedLivesManager(File(tempDir, "shared"), Logger.getAnonymousLogger(), 5, 10)
        shared.createTeamPool("red", player.uniqueId)
        shared.setLives("red", 0)
        every { plugin.sharedLivesManager } returns shared
        val theme = spyk(DefaultTheme())
        every { plugin.themeManager.getActiveTheme() } returns theme

        manager.applySharedBan(player, "FALL")

        val context = slot<BanContext>()
        verify(exactly = 1) { theme.getKickMessage(capture(context)) }
        assertEquals(0, context.captured.poolLives)
        assertEquals(10, context.captured.poolMax)
        assertEquals(5, shared.getGlobalPool().lives)
        assertEquals("red", dataManager.get(player.uniqueId)!!.currentBan!!.poolId)
    }

    @Test
    fun `a cause rule sets the ban's length and the damage type is kept`() {
        val data = dataManager.getOrCreate(player.uniqueId)
        data.offenseLevel = 2

        // Offense 2 is 6h by default; a player kill doubles it.
        manager.applyBan(player, data, "ENTITY_ATTACK", "minecraft:player_attack", CauseRule.Multiply(2.0))

        val ban = dataManager.get(player.uniqueId)!!.currentBan!!
        assertEquals(Duration.ofHours(12), Duration.between(ban.startTime, ban.endTime))
        assertEquals(2, ban.offenseLevel)
        val reloaded = PlayerDataManager(tempDir, Logger.getAnonymousLogger()).get(player.uniqueId)!!
        assertEquals(ban, reloaded.currentBan)
        assertEquals(
            "minecraft:player_attack",
            reloaded.history
                .single()
                .ban!!
                .damageType,
        )
        assertEquals(
            "ENTITY_ATTACK",
            reloaded.history
                .single()
                .ban!!
                .deathCause,
        )
    }

    @Test
    fun `a fixed ban-duration replaces the offense level's length`() {
        val data = dataManager.getOrCreate(player.uniqueId)
        data.offenseLevel = 5

        manager.applyBan(player, data, "LAVA", "minecraft:lava", CauseRule.Fixed(Duration.ofMinutes(10)))

        val ban = dataManager.get(player.uniqueId)!!.currentBan!!
        assertEquals(Duration.ofMinutes(10), Duration.between(ban.startTime, ban.endTime))
        assertEquals(5, ban.offenseLevel)
    }

    @Test
    fun `a shared ban follows the cause rule too`() {
        every { plugin.sharedLivesManager } returns null
        manager.applySharedBan(player, "LAVA", "minecraft:lava", CauseRule.Multiply(0.5))
        var ban = dataManager.get(player.uniqueId)!!.currentBan!!
        // empty-pool-ban is 1h by default.
        assertEquals(Duration.ofMinutes(30), Duration.between(ban.startTime, ban.endTime))
        assertEquals("minecraft:lava", ban.damageType)

        manager.pardon(player.uniqueId)
        manager.applySharedBan(player, "LAVA", "minecraft:lava", CauseRule.Fixed(Duration.ofHours(3)))
        ban = dataManager.get(player.uniqueId)!!.currentBan!!
        assertEquals(Duration.ofHours(3), Duration.between(ban.startTime, ban.endTime))
    }

    @Test
    fun `without a rule the ban is as long as before and old records load without a damage type`() {
        val data = dataManager.getOrCreate(player.uniqueId)
        data.offenseLevel = 1
        manager.applyBan(player, data, "FALL")
        val ban = dataManager.get(player.uniqueId)!!.currentBan!!
        assertEquals(Duration.ofHours(1), Duration.between(ban.startTime, ban.endTime))
        assertNull(ban.damageType)
        val file = File(tempDir, "players/${player.uniqueId}.yml")
        assertFalse(file.readText().contains("damage-type"), file.readText())
    }

    private fun blockRecordWrite() {
        val record = File(tempDir, "players/${player.uniqueId}.yml")
        record.delete()
        record.mkdirs()
        File(record, "sentinel").writeText("keep")
    }
}
