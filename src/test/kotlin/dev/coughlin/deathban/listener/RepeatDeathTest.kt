package dev.coughlin.deathban.listener

import dev.coughlin.deathban.config.Messages
import dev.coughlin.deathban.config.Settings
import dev.coughlin.deathban.data.BanRecord
import dev.coughlin.deathban.data.HistoryRecord
import dev.coughlin.deathban.data.PlayerData
import dev.coughlin.deathban.data.PlayerDataManager
import dev.coughlin.deathban.manager.BanManager
import dev.coughlin.deathban.manager.OffenseManager
import dev.coughlin.deathban.manager.SharedLivesManager
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.spyk
import io.mockk.verify
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.entity.Player
import org.bukkit.event.entity.EntityDamageEvent
import org.bukkit.event.entity.PlayerDeathEvent
import org.bukkit.event.player.PlayerRespawnEvent
import org.bukkit.plugin.Plugin
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.Instant
import java.util.UUID
import java.util.logging.Logger
import kotlin.test.assertEquals
import kotlin.test.assertSame

class RepeatDeathTest {
    @TempDir
    lateinit var tempDir: File

    @Test
    fun `duplicate event is ignored but immediate death after respawn consumes another life`() {
        val player = mockk<Player>(relaxed = true)
        val uuid = UUID.randomUUID()
        every { player.uniqueId } returns uuid
        every { player.hasPermission(any<String>()) } returns false
        every { player.world.name } returns "world"
        val event = mockk<PlayerDeathEvent>(relaxed = true)
        every { event.entity } returns player
        val respawn = mockk<PlayerRespawnEvent>()
        every { respawn.player } returns player
        val config = YamlConfiguration().also { it.set("mode", "shared") }
        val manager = mockk<SharedLivesManager>(relaxed = true)
        every { manager.consumeLife(uuid) } returns true
        val dataManager = mockk<PlayerDataManager>()
        every { dataManager.get(uuid) } returns null
        val listener =
            DeathListener(
                mockk<Plugin>(relaxed = true),
                Settings(config),
                mockk<Messages>(relaxed = true),
                dataManager,
                mockk(),
                mockk(),
                manager,
            )
        listener.onPlayerDeath(event)
        listener.onPlayerDeath(event)
        verify(exactly = 1) { manager.consumeLife(uuid) }
        listener.onRespawn(respawn)
        listener.onPlayerDeath(event)
        verify(exactly = 2) { manager.consumeLife(uuid) }
    }

    @Test
    fun `active individual ban ignores a death after respawn`() {
        val uuid = UUID.randomUUID()
        val player = player(uuid)
        val data = playerData(uuid, Instant.now().plusSeconds(3_600))
        val ban = data.currentBan
        val dataManager = dataManager(uuid, data)
        val banManager = mockk<BanManager>(relaxed = true)
        val listener = listener(individualSettings(), dataManager, banManager, shared = null)

        listener.onRespawn(respawn(player))
        listener.onPlayerDeath(death(player))

        verify(exactly = 0) { banManager.applyBan(any(), any(), any(), any(), any()) }
        assertEquals(1, data.offenseLevel)
        assertEquals(listOf("BANNED"), data.history.map { it.action })
        assertSame(ban, data.currentBan)
    }

    @Test
    fun `active shared ban ignores a death after respawn`() {
        val uuid = UUID.randomUUID()
        val player = player(uuid)
        val data = playerData(uuid, Instant.now().plusSeconds(3_600))
        val ban = data.currentBan
        val dataManager = dataManager(uuid, data)
        val banManager = mockk<BanManager>(relaxed = true)
        val shared = spyk(SharedLivesManager(tempDir, Logger.getLogger("RepeatDeathTest"), 0, 10))
        val pool = shared.getGlobalPool()
        val livesBefore = pool.lives
        val listener = listener(sharedSettings(), dataManager, banManager, shared)

        listener.onRespawn(respawn(player))
        listener.onPlayerDeath(death(player))

        verify(exactly = 0) { shared.consumeLife(any()) }
        verify(exactly = 0) { banManager.applySharedBan(any(), any(), any(), any()) }
        assertEquals(livesBefore, pool.lives)
        assertEquals(listOf("BANNED"), data.history.map { it.action })
        assertSame(ban, data.currentBan)
    }

    @Test
    fun `expired ban still allows a new ban after respawn`() {
        val uuid = UUID.randomUUID()
        val player = player(uuid)
        val data = playerData(uuid, Instant.now().minusSeconds(60))
        val dataManager = dataManager(uuid, data)
        val banManager = mockk<BanManager>(relaxed = true)
        val listener = listener(individualSettings(), dataManager, banManager, shared = null)

        listener.onRespawn(respawn(player))
        listener.onPlayerDeath(death(player))

        val recorded = slot<PlayerData>()
        verify(exactly = 1) { banManager.applyBan(player, capture(recorded), "LAVA", any(), any()) }
        assertEquals(2, recorded.captured.offenseLevel)
        assertEquals(listOf("LAVA"), recorded.captured.deaths.map { it.cause })
    }

    private fun listener(
        settings: Settings,
        dataManager: PlayerDataManager,
        banManager: BanManager,
        shared: SharedLivesManager?,
    ): DeathListener =
        DeathListener(
            mockk<Plugin>(relaxed = true),
            settings,
            mockk<Messages>(relaxed = true),
            dataManager,
            OffenseManager(settings),
            banManager,
            shared,
        )

    private fun individualSettings(): Settings =
        Settings(
            YamlConfiguration().also {
                it.set("mode", "individual")
                it.set("rolling-window.enabled", false)
                it.set("rolling-window.max-deaths", 1)
            },
        )

    private fun sharedSettings(): Settings = Settings(YamlConfiguration().also { it.set("mode", "shared") })

    private fun dataManager(
        uuid: UUID,
        data: PlayerData,
    ): PlayerDataManager {
        val dataManager = mockk<PlayerDataManager>()
        every { dataManager.get(uuid) } returns data
        every { dataManager.getOrCreate(uuid) } returns data
        return dataManager
    }

    private fun playerData(
        uuid: UUID,
        banEnd: Instant,
    ): PlayerData {
        val start = banEnd.minusSeconds(3_600)
        val ban =
            BanRecord(
                startTime = start,
                endTime = banEnd,
                offenseLevel = 1,
                deathCause = "FALL",
            )
        return PlayerData(
            uuid = uuid,
            offenseLevel = 1,
            lastDeathTime = start,
            currentBan = ban,
            history = mutableListOf(HistoryRecord(start, "BANNED", ban)),
        )
    }

    private fun player(uuid: UUID): Player {
        val player = mockk<Player>(relaxed = true)
        val world = mockk<World>(relaxed = true)
        val location = mockk<Location>(relaxed = true)
        val damage = mockk<EntityDamageEvent>(relaxed = true)
        every { player.uniqueId } returns uuid
        every { player.hasPermission(any<String>()) } returns false
        every { player.world } returns world
        every { world.name } returns "world"
        every { player.location } returns location
        every { location.x } returns 1.0
        every { location.y } returns 64.0
        every { location.z } returns 2.0
        every { damage.cause } returns EntityDamageEvent.DamageCause.LAVA
        every { player.lastDamageCause } returns damage
        return player
    }

    private fun death(player: Player): PlayerDeathEvent {
        val death = mockk<PlayerDeathEvent>(relaxed = true)
        every { death.entity } returns player
        return death
    }

    private fun respawn(player: Player): PlayerRespawnEvent {
        val respawn = mockk<PlayerRespawnEvent>()
        every { respawn.player } returns player
        return respawn
    }
}
