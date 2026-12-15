package dev.coughlin.deathban.listener

import dev.coughlin.deathban.config.Messages
import dev.coughlin.deathban.config.Settings
import dev.coughlin.deathban.data.PlayerDataManager
import dev.coughlin.deathban.manager.BanManager
import dev.coughlin.deathban.manager.SharedLivesManager
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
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
import java.util.UUID
import java.util.logging.Logger
import kotlin.test.assertEquals

class SharedLifeWarningTest {
    @TempDir
    lateinit var tempDir: File

    @Test
    fun `final-life warning comes when the pool is empty, the death before the ban`() {
        val uuid = UUID.randomUUID()
        val player = player(uuid)
        val messages = mockk<Messages>(relaxed = true)
        val banManager = mockk<BanManager>(relaxed = true)
        val shared = SharedLivesManager(tempDir, Logger.getLogger("SharedLifeWarningTest"), 2, 10)
        val listener = listener(messages, banManager, shared, uuid)

        // 2 -> 1: one life left in the pool, so the next death is not a ban.
        die(listener, player)
        assertEquals(1, shared.getGlobalPool().lives)
        verify(exactly = 0) { messages.getWarningFinalLife() }
        verify(exactly = 1) { messages.getWarningNearLimit(1) }
        clearMocks(messages, answers = false)

        // 1 -> 0: the pool is empty, so the next death bans.
        die(listener, player)
        assertEquals(0, shared.getGlobalPool().lives)
        verify(exactly = 1) { messages.getWarningFinalLife() }
        verify(exactly = 0) { messages.getWarningNearLimit(any()) }
        verify(exactly = 0) { banManager.applySharedBan(any(), any(), any(), any()) }

        // Empty pool: this death is the ban the warning promised.
        die(listener, player)
        verify(exactly = 1) { banManager.applySharedBan(player, "LAVA", any(), any()) }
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

    private fun listener(
        messages: Messages,
        banManager: BanManager,
        shared: SharedLivesManager,
        uuid: UUID,
    ): DeathListener {
        val dataManager = mockk<PlayerDataManager>()
        every { dataManager.get(uuid) } returns null
        return DeathListener(
            mockk<Plugin>(relaxed = true),
            Settings(YamlConfiguration().also { it.set("mode", "shared") }),
            messages,
            dataManager,
            mockk(),
            banManager,
            shared,
        )
    }

    private fun player(uuid: UUID): Player {
        val player = mockk<Player>(relaxed = true)
        val world = mockk<World>(relaxed = true)
        val location = mockk<Location>(relaxed = true)
        every { player.uniqueId } returns uuid
        every { player.hasPermission(any<String>()) } returns false
        every { player.world } returns world
        every { world.name } returns "world"
        every { player.location } returns location
        val damage = mockk<EntityDamageEvent>(relaxed = true)
        every { damage.cause } returns EntityDamageEvent.DamageCause.LAVA
        every { player.lastDamageCause } returns damage
        return player
    }
}
