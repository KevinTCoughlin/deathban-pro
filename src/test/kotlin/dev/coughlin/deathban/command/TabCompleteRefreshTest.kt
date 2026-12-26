package dev.coughlin.deathban.command

import dev.coughlin.deathban.DeathBanPlugin
import dev.coughlin.deathban.data.PlayerDataManager
import dev.coughlin.deathban.manager.BanManager
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import org.bukkit.Bukkit
import org.bukkit.OfflinePlayer
import org.bukkit.command.CommandSender
import org.bukkit.entity.Player
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals

/** The stored-name cache behind `/deathban reset <player>` tab completion. */
class TabCompleteRefreshTest {
    private val plugin = mockk<DeathBanPlugin>(relaxed = true)
    private val sender = mockk<CommandSender>(relaxed = true)
    private var clock = 0L

    @BeforeEach
    fun setUp() {
        mockkStatic(Bukkit::class)
        every { Bukkit.getOnlinePlayers() } returns emptyList()
        every { Bukkit.getPlayer(any<String>()) } returns null
        every { Bukkit.getPlayer(any<UUID>()) } returns null
        every { plugin.isEnabled } returns true
        every { sender.hasPermission(any<String>()) } returns true
    }

    @AfterEach
    fun tearDown() {
        unmockkStatic(Bukkit::class)
    }

    private fun complete(completer: DeathBanTabCompleter) {
        completer.onTabComplete(sender, mockk(), "deathban", arrayOf("reset", ""))
    }

    private fun refreshes(times: Int) {
        verify(exactly = times) { plugin.server.scheduler.runTaskAsynchronously(plugin, any<Runnable>()) }
    }

    @Test
    fun `names refresh at most every 30 seconds of elapsed time`() {
        val completer = DeathBanTabCompleter(plugin, mockk<PlayerDataManager>(relaxed = true), mockk<BanManager>(relaxed = true)) { clock }
        clock = -5_000_000_000L // nanoTime may be negative; the first call still refreshes
        complete(completer)
        refreshes(1)
        clock += 29_000_000_000L
        complete(completer)
        refreshes(1)
        clock += 2_000_000_000L
        complete(completer)
        refreshes(2)
    }

    @Test
    fun `offline stored player whose name prefixes an online player is still suggested without duplicates`() {
        val onlinePlayer = mockk<Player>(relaxed = true) { every { name } returns "Alexander" }
        val alexId = UUID.randomUUID()
        val alexDuplicateId = UUID.randomUUID()
        val alexanderId = UUID.randomUUID()
        val alexOffline = mockk<OfflinePlayer>(relaxed = true) { every { name } returns "Alex" }
        val alexDuplicateOffline = mockk<OfflinePlayer>(relaxed = true) { every { name } returns "Alex" }
        val alexanderOffline = mockk<OfflinePlayer>(relaxed = true) { every { name } returns "alexander" }

        every { Bukkit.getOnlinePlayers() } returns listOf(onlinePlayer)
        every { Bukkit.getPlayer(any<String>()) } answers {
            val prefix = firstArg<String>()
            listOf(onlinePlayer).firstOrNull { it.name.startsWith(prefix, ignoreCase = true) }
        }
        every { Bukkit.getOfflinePlayer(alexId) } returns alexOffline
        every { Bukkit.getOfflinePlayer(alexDuplicateId) } returns alexDuplicateOffline
        every { Bukkit.getOfflinePlayer(alexanderId) } returns alexanderOffline

        val dataManager =
            mockk<PlayerDataManager>(relaxed = true) {
                every { getAllStoredPlayers() } returns listOf(alexId, alexDuplicateId, alexanderId)
            }
        every { plugin.server.scheduler.runTaskAsynchronously(plugin, any<Runnable>()) } answers {
            secondArg<Runnable>().run()
            mockk(relaxed = true)
        }
        every { plugin.server.scheduler.runTask(plugin, any<Runnable>()) } answers {
            secondArg<Runnable>().run()
            mockk(relaxed = true)
        }

        val completer = DeathBanTabCompleter(plugin, dataManager, mockk<BanManager>(relaxed = true)) { clock }
        for (subcommand in listOf("check", "reset", "history")) {
            val suggestions = completer.onTabComplete(sender, mockk(), "deathban", arrayOf(subcommand, "Al"))
            assertEquals(listOf("Alexander", "Alex"), suggestions, "subcommand=$subcommand")
        }
    }
}
