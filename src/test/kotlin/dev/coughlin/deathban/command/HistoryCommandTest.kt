package dev.coughlin.deathban.command

import dev.coughlin.deathban.DeathBanPlugin
import dev.coughlin.deathban.config.Messages
import dev.coughlin.deathban.data.BanRecord
import dev.coughlin.deathban.data.PlayerDataManager
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.Bukkit
import org.bukkit.OfflinePlayer
import org.bukkit.command.CommandSender
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.Instant
import java.util.UUID
import java.util.logging.Logger
import kotlin.test.assertTrue

class HistoryCommandTest {
    @Test
    fun `unauthorized history and invalid pages never access player storage`() {
        val sender = mockk<CommandSender>(relaxed = true)
        val data = mockk<PlayerDataManager>()
        val messages = mockk<Messages>(relaxed = true)
        val command = DeathBanCommand(mockk<DeathBanPlugin>(), messages, data, mockk(), mockk())
        every { sender.hasPermission("deathban.admin") } returns false
        command.onCommand(sender, mockk(), "deathban", arrayOf("history", "player"))
        verify { messages.getNoPermission() }
        every { sender.hasPermission("deathban.admin") } returns true
        for (page in listOf("0", "-1", "2147483648", "abc")) {
            command.onCommand(sender, mockk(), "deathban", arrayOf("history", "player", page))
        }
        verify(exactly = 0) { data.get(any()) }
    }

    @TempDir
    lateinit var tempDir: File

    @Test
    fun `history shows a cause's configured name, and the recorded cause otherwise`() {
        val id = UUID.randomUUID()
        val dataManager = PlayerDataManager(tempDir, Logger.getLogger("HistoryCommandTest"))
        val start = Instant.now().minusSeconds(7200)
        dataManager.getOrCreate(id).let {
            it.recordHistory("BANNED", BanRecord(start, start.plusSeconds(60), 1, "VOID", damageType = "minecraft:out_of_world"))
            it.recordHistory("BANNED", BanRecord(start, start.plusSeconds(60), 2, "FALL", damageType = "minecraft:fall"))
            it.recordHistory("BANNED", BanRecord(start, start.plusSeconds(60), 3, "LAVA"))
            dataManager.save(it)
        }
        val messages = Messages(File(tempDir, "messages.yml").apply { writeText("death-causes:\n  names:\n    out_of_world: the void\n") })
        val sent = mutableListOf<String>()
        val sender = mockk<CommandSender>(relaxed = true)
        every { sender.hasPermission("deathban.admin") } returns true
        every { sender.sendMessage(any<Component>()) } answers { sent += PlainTextComponentSerializer.plainText().serialize(firstArg()) }
        val target = mockk<OfflinePlayer>()
        every { target.uniqueId } returns id
        mockkStatic(Bukkit::class)
        try {
            @Suppress("DEPRECATION")
            every { Bukkit.getOfflinePlayer("Steve") } returns target
            DeathBanCommand(mockk<DeathBanPlugin>(), messages, dataManager, mockk(), mockk())
                .onCommand(sender, mockk(), "deathban", arrayOf("history", "Steve"))
        } finally {
            unmockkStatic(Bukkit::class)
        }
        val causes = sent.mapNotNull { Regex("cause=(.+?) duration").find(it)?.groupValues?.get(1) }
        assertTrue(causes == listOf("LAVA", "FALL", "the void"), sent.toString())
    }
}
