package dev.coughlin.deathban.webhook

import dev.coughlin.deathban.config.Messages
import dev.coughlin.deathban.config.WebhookEvents
import dev.coughlin.deathban.config.WebhookSettings
import dev.coughlin.deathban.config.WebhookUrl
import dev.coughlin.deathban.data.BanRecord
import dev.coughlin.deathban.data.PlayerDataManager
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.logging.Logger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WebhookNotifierTest {
    @TempDir
    lateinit var tempDir: File

    private val posted = mutableListOf<String>()
    private val client =
        mockk<DiscordWebhookClient>(relaxed = true).also { client ->
            every { client.offer(any(), any()) } answers {
                posted += firstArg<String>()
                true
            }
        }
    private val url = WebhookUrl.parse("https://discord.com/api/webhooks/1/token")
    private val logger = Logger.getLogger("WebhookNotifierTest")
    private val dataManager by lazy { PlayerDataManager(tempDir, logger) }

    // The shipped messages.yml: no file on disk, so every value is the bundled default.
    private val messages by lazy { Messages(File(tempDir, "messages.yml")) }

    private fun notifier(events: WebhookEvents = WebhookEvents()) =
        WebhookNotifier(null, logger, messages, dataManager) { client }.also {
            it.configure(WebhookSettings(url, events))
        }

    private fun ban(
        end: Instant = Instant.now().plus(Duration.ofHours(1)),
        pool: String? = null,
    ) = BanRecord(end.minus(Duration.ofHours(1)), end, 2, "ENTITY_ATTACK", pool)

    @Test
    fun `a ban is posted from the messages yml template with the name escaped`() {
        val b = ban()
        notifier().banned(UUID.randomUUID(), "Evil_**@everyone**", b)

        assertEquals(
            "**Evil\\_\\*\\*\\@everyone\\*\\*** was death-banned for 1h (offense 2, entity attack). " +
                "Back <t:${b.endTime.epochSecond}:R>.",
            posted.single(),
        )
    }

    @Test
    fun `a shared-pool ban uses the shared template`() {
        notifier().banned(UUID.randomUUID(), "Alex", ban(pool = "red-team"))
        assertTrue(posted.single().startsWith("**Alex** died with the red\\-team pool empty"), posted.single())
    }

    @Test
    fun `switched-off events and an empty template post nothing`() {
        val notifier = notifier(WebhookEvents(ban = false, expiry = false, pardon = false, sharedLives = false))
        notifier.banned(UUID.randomUUID(), "A", ban())
        notifier.pardoned(UUID.randomUUID(), "A", "Admin")
        notifier.lifeLost("A", "FALL", "global", 3, 10)
        notifier.lifeAdded("A", "global", 4, 10)
        notifier.livesSet("Admin", "global", 5, 10)
        assertTrue(posted.isEmpty())

        File(tempDir, "messages.yml").writeText("discord:\n  pardon: ''\n")
        messages.reload()
        notifier().pardoned(UUID.randomUUID(), "A", "Admin")
        assertTrue(posted.isEmpty())
    }

    @Test
    fun `shared-lives changes are posted`() {
        val notifier = notifier()
        notifier.lifeLost("Steve", "LAVA", "global", 3, 10)
        notifier.lifeAdded("Steve", "global", 4, 10)
        notifier.livesSet("Admin", "global", 10, 10)
        assertEquals(
            listOf(
                "Steve died (lava). The global pool has 3/10 lives left.",
                "Steve added a life to the global pool: 4/10.",
                "Admin set the global pool to 10/10 lives.",
            ),
            posted,
        )
    }

    @Test
    fun `a cause named in messages yml is posted by that name, escaped`() {
        File(tempDir, "messages.yml").writeText(
            "death-causes:\n  names:\n    player_attack: '**another** player'\n" +
                "discord:\n  expiry: '{player} ({cause}) is back.'\n",
        )
        messages.reload()
        val notifier = notifier()
        val end = Instant.now().plusSeconds(60)
        val named = BanRecord(end.minusSeconds(3600), end, 1, "ENTITY_ATTACK", damageType = "minecraft:player_attack")
        val id = UUID.randomUUID()
        dataManager.getOrCreate(id).let {
            it.currentBan = named
            dataManager.save(it)
        }
        notifier.banned(id, "Alex", named)
        notifier.lifeLost("Steve", "ENTITY_ATTACK", "global", 3, 10, "minecraft:player_attack")
        // Unnamed types, and bans recorded before the type was stored, read as before.
        notifier.lifeLost("Steve", "FIRE_TICK", "global", 2, 10, "minecraft:on_fire")
        notifier.lifeLost("Steve", "FALL", "global", 1, 10)
        notifier.checkExpiries(end.plusSeconds(1))

        assertEquals(
            listOf(
                "**Alex** was death-banned for 1h (offense 1, \\*\\*another\\*\\* player). Back <t:${end.epochSecond}:R>.",
                "Steve died (\\*\\*another\\*\\* player). The global pool has 3/10 lives left.",
                "Steve died (fire tick). The global pool has 2/10 lives left.",
                "Steve died (fall). The global pool has 1/10 lives left.",
                "Alex (\\*\\*another\\*\\* player) is back.",
            ),
            posted,
        )
    }

    @Test
    fun `an ended ban is posted once, a pardoned one is not`() {
        val notifier = notifier()
        val expiring = UUID.randomUUID()
        val pardoned = UUID.randomUUID()
        val end = Instant.now().plusSeconds(60)
        for (id in listOf(expiring, pardoned)) {
            val data = dataManager.getOrCreate(id)
            data.currentBan = ban(end)
            dataManager.save(data)
            notifier.banned(id, if (id == expiring) "Ender" else "Lucky", ban(end))
        }
        posted.clear()

        notifier.checkExpiries(end.minusSeconds(1))
        assertTrue(posted.isEmpty(), "not ended yet")

        // The admin pardons one before the end time.
        dataManager.getOrCreate(pardoned).let {
            it.currentBan = null
            dataManager.save(it)
        }
        notifier.pardoned(pardoned, "Lucky", "Admin")
        posted.clear()

        notifier.checkExpiries(end.plusSeconds(1))
        notifier.checkExpiries(end.plusSeconds(20))
        assertEquals(listOf("**Ender**'s death ban has ended."), posted)
    }

    @Test
    fun `a ban replaced by a reset is not announced as ended`() {
        val notifier = notifier()
        val id = UUID.randomUUID()
        val end = Instant.now().plusSeconds(60)
        notifier.banned(id, "Reset", ban(end))
        dataManager.getOrCreate(id).let {
            it.currentBan = null
            dataManager.save(it)
        }
        posted.clear()
        notifier.checkExpiries(end.plusSeconds(1))
        assertTrue(posted.isEmpty())
    }

    @Test
    fun `active bans on disk are watched when the webhook is turned on`() {
        val id = UUID.randomUUID()
        val end = Instant.now().plusSeconds(60)
        dataManager.getOrCreate(id).let {
            it.currentBan = ban(end)
            dataManager.save(it)
        }
        val notifier = notifier()
        notifier.checkExpiries(end.plusSeconds(1))
        assertEquals(1, posted.size)
        assertTrue(posted.single().contains(DiscordMarkdown.escape(id.toString())), "no plugin to look the name up: the UUID")
    }

    @Test
    fun `the test message is sent regardless of event switches`() {
        val notifier = notifier(WebhookEvents(false, false, false, false))
        assertTrue(notifier.test("Admin_1") {})
        verify { client.offer("DeathBan Pro webhook test from Admin\\_1.", any()) }
    }

    @Test
    fun `off means no client, no posts, and a false test`() {
        val notifier = WebhookNotifier(null, logger, messages, dataManager) { client }
        notifier.configure(WebhookSettings.DISABLED)
        notifier.banned(UUID.randomUUID(), "A", ban())
        assertFalse(notifier.enabled)
        assertFalse(notifier.test("A") {})
        assertTrue(posted.isEmpty())
        assertEquals(null, notifier.status().url)
    }

    @Test
    fun `reconfiguring to a new URL shuts the old client down, and shutdown stops it`() {
        val first = mockk<DiscordWebhookClient>(relaxed = true)
        val second = mockk<DiscordWebhookClient>(relaxed = true)
        val clients = ArrayDeque(listOf(first, second))
        val notifier = WebhookNotifier(null, logger, messages, dataManager) { clients.removeFirst() }
        notifier.configure(WebhookSettings(url, WebhookEvents()))
        // Same URL, other switches: the client stays.
        notifier.configure(WebhookSettings(url, WebhookEvents(ban = false)))
        verify(exactly = 0) { first.shutdown(any()) }

        notifier.configure(WebhookSettings(WebhookUrl.parse("https://discord.com/api/webhooks/2/other"), WebhookEvents()))
        verify(exactly = 1) { first.shutdown(Duration.ZERO) }
        assertEquals("https://discord.com/api/webhooks/2/****", notifier.status().url)

        notifier.shutdown(Duration.ofSeconds(2))
        verify(exactly = 1) { second.shutdown(Duration.ofSeconds(2)) }
        assertFalse(notifier.enabled)
    }
}
