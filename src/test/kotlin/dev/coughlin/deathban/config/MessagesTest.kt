package dev.coughlin.deathban.config

import dev.coughlin.deathban.data.BanRecord
import dev.coughlin.deathban.util.ColorUtil
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.Duration
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MessagesTest {
    @TempDir
    lateinit var tempDir: File

    private val plain = PlainTextComponentSerializer.plainText()
    private val legacy = LegacyComponentSerializer.legacySection()

    @Test
    fun `shipped legacy messages keep their wording and colors`() {
        val file = File(tempDir, "messages.yml")
        file.writeText(javaClass.getResource("/messages.yml")!!.readText())
        val messages = Messages(file)
        val ban =
            BanRecord(
                startTime = Instant.parse("2026-11-24T00:00:00Z"),
                endTime = Instant.parse("2026-11-24T01:30:00Z"),
                offenseLevel = 2,
                deathCause = "FALL",
            )

        assertEquals(ColorUtil.component("&c&lYOU DIED"), messages.getBanTitle())
        val kick = plain.serialize(messages.getKickMessage(ban))
        assertTrue(kick.contains("Death Ban"))
        assertTrue(kick.contains("You have been temporarily banned for dying."))
        assertTrue(kick.contains("Offense Level: 2"))
        assertFalse(kick.contains("{duration}"))
        assertFalse(kick.contains("&"))
        assertFalse(kick.contains("§"))
        assertTrue(legacy.serialize(messages.get("return.title")).contains("§a"))
    }

    @Test
    fun `minimessage is used when a value has no legacy codes`() {
        val messages = messages("ban:\n  title: \"<red><bold>YOU DIED\"\n")
        val title = messages.getBanTitle()
        assertEquals("YOU DIED", plain.serialize(title))
        assertEquals(NamedTextColor.RED, title.color())
    }

    @Test
    fun `placeholder values are inserted as plain text`() {
        val messages = messages("commands:\n  check-other: \"&7Name {player}\"\n")
        val rendered = messages.getCheckOther("<red>&cSteve", 1, 2, 3)
        assertTrue(plain.serialize(rendered).contains("<red>&cSteve"))
        assertFalse(legacy.serialize(rendered).contains("§cSteve"))
    }

    @Test
    fun `a component replacement keeps its own color`() {
        val messages = messages("theme:\n  list-item: \"&7{id}{active}\"\n")
        val rendered =
            messages.get(
                "theme.list-item",
                "id" to "default",
                "active" to ColorUtil.component(" &a(active)"),
            )
        assertEquals("default (active)", plain.serialize(rendered))
        assertTrue(legacy.serialize(rendered).contains("§a(active)"))
    }

    private fun messages(yaml: String): Messages {
        val file = File(tempDir, "messages.yml")
        file.writeText(yaml)
        return Messages(file)
    }

    @Test
    fun `unchanged ban text leaves the theme in charge`() {
        val file = File(tempDir, "messages.yml")
        file.writeText(javaClass.getResource("/messages.yml")!!.readText())
        val messages = Messages(file)
        val ban = BanRecord(Instant.now(), Instant.now().plusSeconds(3600), 1, deathCause = "FALL")

        assertEquals(null, messages.editedBanTitle())
        assertEquals(null, messages.editedBanSubtitle(Duration.ofHours(1)))
        assertEquals(null, messages.editedKickMessage(ban))
        assertEquals(null, messages.editedSharedLivesKickMessage(Duration.ofHours(1), "soon"))
    }

    @Test
    fun `a file without the ban keys leaves the theme in charge`() {
        val file = File(tempDir, "messages.yml")
        file.writeText("prefix: \"[DB] \"\n")
        val messages = Messages(file)

        assertEquals(null, messages.editedBanTitle())
        assertEquals(null, messages.editedBanSubtitle(Duration.ofHours(1)))
    }

    @Test
    fun `changed ban text replaces the theme's`() {
        val file = File(tempDir, "messages.yml")
        file.writeText(
            javaClass
                .getResource("/messages.yml")!!
                .readText()
                .replace("title: \"&c&lYOU DIED\"", "title: \"<gold><bold>GAME OVER\"")
                .replace("subtitle: \"&7Banned for &e{duration}\"", "subtitle: \"&7Out for &e{duration}\"")
                .replace("&7You have been temporarily banned for dying.", "&7Custom kick text."),
        )
        val messages = Messages(file)
        val ban = BanRecord(Instant.now(), Instant.now().plusSeconds(3600), 2, deathCause = "FALL")

        assertEquals(ColorUtil.component("<gold><bold>GAME OVER"), messages.editedBanTitle())
        assertEquals("Out for 1h 30m", plain.serialize(messages.editedBanSubtitle(Duration.ofMinutes(90))!!))
        val kick = plain.serialize(messages.editedKickMessage(ban)!!)
        assertTrue(kick.contains("Custom kick text."))
        assertTrue(kick.contains("Offense Level: 2"))
        assertEquals(null, messages.editedSharedLivesKickMessage(Duration.ofHours(1), "soon"))

        file.writeText(javaClass.getResource("/messages.yml")!!.readText())
        messages.reload()
        assertEquals(null, messages.editedBanTitle())
    }

    @Test
    fun `getKickMessage uses shared-lives kick message for shared pool bans`() {
        val file = File(tempDir, "messages.yml")
        file.writeText(javaClass.getResource("/messages.yml")!!.readText())
        val messages = Messages(file)
        val sharedBan =
            BanRecord(
                startTime = Instant.now(),
                endTime = Instant.now().plusSeconds(3600),
                offenseLevel = 0,
                deathCause = "FALL",
                poolId = "global",
            )

        val kick = plain.serialize(messages.getKickMessage(sharedBan))
        assertTrue(kick.contains("shared lives pool is empty"), kick)
        assertFalse(kick.contains("Offense Level"), kick)
    }

    @Test
    fun `editedKickMessage uses the ban duration rather than remaining wall-clock time`() {
        val file = File(tempDir, "messages.yml")
        file.writeText(
            javaClass
                .getResource("/messages.yml")!!
                .readText()
                .replace("&7You have been temporarily banned for dying.", "&7Custom kick text."),
        )
        val messages = Messages(file)
        val start = Instant.now().minusSeconds(1)
        val ban = BanRecord(start, start.plus(Duration.ofHours(1)), 1, deathCause = "FALL")

        val kick = plain.serialize(messages.editedKickMessage(ban)!!)
        assertTrue(kick.contains("Duration: 1h"), kick)
        assertFalse(kick.contains("59m"), kick)
    }

    @Test
    fun `placeholder literals inside replacement values are not expanded again`() {
        val messages =
            messages(
                "history:\n  entry: \"cause={cause} duration={duration} pool={pool} actor={actor}\"\n" +
                    "commands:\n  check-other: \"{player}: {offense_level} ({deaths}/{max})\"\n",
            )

        val history =
            plain.serialize(
                messages.get(
                    "history.entry",
                    "cause" to "{actor}",
                    "duration" to "1h",
                    "pool" to "global",
                    "actor" to "Admin",
                ),
            )
        assertEquals("cause={actor} duration=1h pool=global actor=Admin", history)

        val check = plain.serialize(messages.getCheckOther("{deaths}", 1, 2, 3))
        assertTrue(check.contains("{deaths}: 1 (2/3)"), check)
    }
}
