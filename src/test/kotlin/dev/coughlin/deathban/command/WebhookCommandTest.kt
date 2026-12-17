package dev.coughlin.deathban.command

import dev.coughlin.deathban.DeathBanPlugin
import dev.coughlin.deathban.config.Messages
import dev.coughlin.deathban.config.Settings
import dev.coughlin.deathban.data.PlayerDataManager
import dev.coughlin.deathban.manager.BanManager
import dev.coughlin.deathban.manager.OffenseManager
import dev.coughlin.deathban.webhook.DiscordWebhookClient
import dev.coughlin.deathban.webhook.WebhookNotifier
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.Bukkit
import org.bukkit.OfflinePlayer
import org.bukkit.command.Command
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.entity.Player
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.logging.Logger
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class WebhookCommandTest {
    @TempDir
    lateinit var tempDir: File

    private val plugin = mockk<DeathBanPlugin>(relaxed = true)
    private val webhook = mockk<WebhookNotifier>(relaxed = true)
    private val sender = mockk<Player>(relaxed = true)
    private val sent = mutableListOf<String>()

    private fun messages(): Messages {
        val file = File(tempDir, "messages.yml")
        file.writeText(javaClass.getResource("/messages.yml")!!.readText())
        return Messages(file)
    }

    private fun run(
        vararg args: String,
        permissions: Set<String> = setOf("deathban.use", "deathban.admin", "deathban.check", "deathban.check.others"),
        settings: Settings = Settings(YamlConfiguration()),
        dataManager: PlayerDataManager = mockk(relaxed = true),
    ) {
        every { plugin.webhook } returns webhook
        every { plugin.settings } returns settings
        every { sender.name } returns "Admin"
        every { sender.hasPermission(any<String>()) } answers { firstArg<String>() in permissions }
        every { sender.sendMessage(any<Component>()) } answers {
            sent += PlainTextComponentSerializer.plainText().serialize(firstArg<Component>())
        }
        DeathBanCommand(plugin, messages(), dataManager, OffenseManager(settings), mockk<BanManager>(relaxed = true))
            .onCommand(sender, mockk<Command>(), "deathban", arrayOf(*args))
    }

    @AfterEach
    fun tearDown() {
        unmockkStatic(Bukkit::class)
    }

    @Test
    fun `reload shows its config warnings, as plain text, up to eight and a count`() {
        val components = mutableListOf<Component>()
        val warnings = listOf("config.yml: '<click:run_command:/op x>hi' is not a setting") + (1..9).map { "w$it" }
        every { plugin.reload() } returns warnings
        every { sender.sendMessage(any<Component>()) } answers { components += firstArg<Component>() }
        every { sender.hasPermission(any<String>()) } returns true
        DeathBanCommand(plugin, messages(), mockk(relaxed = true), OffenseManager(Settings(YamlConfiguration())), mockk(relaxed = true))
            .onCommand(sender, mockk<Command>(), "deathban", arrayOf("reload"))

        val lines = components.map { PlainTextComponentSerializer.plainText().serialize(it) }
        assertEquals(10, lines.size, lines.toString())
        assertTrue(lines[0].contains("Configuration reloaded"), lines[0])
        assertEquals(warnings[0], lines[1])
        assertEquals("...and 2 more in the console", lines[9])
        assertTrue(components.none { it.clickEvent() != null || it.children().any { child -> child.clickEvent() != null } })
    }

    @Test
    fun `webhook test needs deathban admin`() {
        run("webhook", "test", permissions = setOf("deathban.use"))
        verify(exactly = 0) { webhook.test(any(), any()) }
        assertTrue(sent.single().contains("permission"), sent.single())
    }

    @Test
    fun `webhook test queues a message and reports the outcome`() {
        every { webhook.status() } returns WebhookNotifier.Status("https://discord.com/api/webhooks/1/****", 0, 0, 0, 0)
        every { webhook.test("Admin", any()) } answers {
            secondArg<(DiscordWebhookClient.Outcome) -> Unit>()(DiscordWebhookClient.Outcome.Sent(204))
            true
        }

        run("webhook", "test")

        assertEquals(
            listOf(
                "[DeathBan] Discord accepted the test message (HTTP 204).",
                "[DeathBan] Test message queued for https://discord.com/api/webhooks/1/****.",
            ),
            sent,
        )
    }

    @Test
    fun `webhook status shows the masked URL and counters, and says when it is off`() {
        every { webhook.status() } returns WebhookNotifier.Status("https://discord.com/api/webhooks/1/****", 2, 10, 3, 1)
        run("webhook")
        assertEquals(
            "[DeathBan] Discord webhook https://discord.com/api/webhooks/1/****: queued 2, sent 10, dropped 3, failed 1",
            sent.single(),
        )

        sent.clear()
        every { webhook.status() } returns WebhookNotifier.Status(null, 0, 0, 0, 0)
        run("webhook", "test")
        verify(exactly = 0) { webhook.test(any(), any()) }
        assertTrue(sent.single().contains("webhook is off"), sent.single())
    }

    @Test
    fun `check shows an admin the grace period of another player`() {
        mockkStatic(Bukkit::class)
        val target = mockk<OfflinePlayer>(relaxed = true)
        every { target.uniqueId } returns UUID.randomUUID()
        every { target.hasPlayedBefore() } returns true
        every { target.firstPlayed } returns Instant.now().minus(Duration.ofMinutes(30)).toEpochMilli()
        @Suppress("DEPRECATION")
        every { Bukkit.getOfflinePlayer("Newbie") } returns target
        val settings =
            Settings(
                YamlConfiguration().apply {
                    set("grace-period.enabled", true)
                    set("grace-period.duration", "1h")
                },
            )

        run("check", "Newbie", settings = settings, dataManager = PlayerDataManager(tempDir, Logger.getLogger("check")))

        assertEquals(2, sent.size, sent.toString())
        assertTrue(sent[1].startsWith("[DeathBan] Newbie is in the new-player grace period: 29m"), sent[1])
    }

    @Test
    fun `check shows a player their own grace period`() {
        every { sender.uniqueId } returns UUID.randomUUID()
        every { sender.firstPlayed } returns Instant.now().toEpochMilli()
        val settings =
            Settings(
                YamlConfiguration().apply {
                    set("grace-period.enabled", true)
                    set("grace-period.duration", "2h")
                },
            )

        run("check", settings = settings, dataManager = PlayerDataManager(tempDir, Logger.getLogger("check-self")))

        assertEquals(2, sent.size, sent.toString())
        assertTrue(sent[1].contains("New-player grace: 1h 59m"), sent[1])
    }
}
