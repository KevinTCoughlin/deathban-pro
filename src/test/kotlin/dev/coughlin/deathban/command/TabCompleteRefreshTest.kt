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
import org.bukkit.command.CommandSender
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.UUID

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
}
