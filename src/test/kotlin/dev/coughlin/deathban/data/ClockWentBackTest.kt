package dev.coughlin.deathban.data

import org.bukkit.configuration.file.YamlConfiguration
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.logging.Level
import java.util.logging.Logger
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Records saved while the server clock was ahead, read after it went back, and
 * player files with a standard YAML tag on a bad value.
 */
class ClockWentBackTest {
    @TempDir
    lateinit var tempDir: File

    private val logger = Logger.getLogger("ClockWentBackTest").apply { level = Level.OFF }

    private fun writeBan(
        uuid: UUID,
        start: Instant,
        end: Instant,
        deaths: List<Instant> = emptyList(),
        lastDeath: Instant? = null,
    ) {
        File(tempDir, "players").mkdirs()
        val config = YamlConfiguration()
        config.set("offense-level", 1)
        config.set("last-death-time", lastDeath?.toString())
        config.set("current-ban.start-time", start.toString())
        config.set("current-ban.end-time", end.toString())
        config.set("current-ban.offense-level", 1)
        config.set("current-ban.death-cause", "FALL")
        config.set(
            "deaths",
            deaths.map {
                mapOf(
                    "timestamp" to it.toString(),
                    "world" to "world",
                    "cause" to "FALL",
                    "location" to mapOf("x" to 0.0, "y" to 0.0, "z" to 0.0),
                )
            },
        )
        config.save(File(tempDir, "players/$uuid.yml"))
    }

    @Test
    fun `a ban started at a clock a year ahead lasts its own length from now`() {
        val uuid = UUID.randomUUID()
        val ahead = Instant.now().plus(Duration.ofDays(365))
        writeBan(uuid, ahead, ahead.plus(Duration.ofHours(1)))

        val before = Instant.now()
        val ban = assertNotNull(PlayerDataManager(tempDir, logger).get(uuid)?.currentBan)
        val after = Instant.now()

        assertEquals(Duration.ofHours(1), Duration.between(ban.startTime, ban.endTime))
        assertTrue(!ban.endTime.isBefore(before.plus(Duration.ofHours(1))), "ended at ${ban.endTime}")
        assertTrue(!ban.endTime.isAfter(after.plus(Duration.ofHours(1))), "a 1h ban now ends at ${ban.endTime}")
    }

    @Test
    fun `the corrected ban is saved, so it is not restarted on every load`() {
        val uuid = UUID.randomUUID()
        val ahead = Instant.now().plus(Duration.ofDays(30))
        writeBan(uuid, ahead, ahead.plus(Duration.ofHours(6)))

        val manager = PlayerDataManager(tempDir, logger)
        val first = assertNotNull(manager.get(uuid)?.currentBan)
        manager.saveAll()

        val reread = assertNotNull(PlayerDataManager(tempDir, logger).get(uuid)?.currentBan)
        assertEquals(first, reread)
    }

    @Test
    fun `deaths saved at a clock ahead count from now`() {
        val uuid = UUID.randomUUID()
        val now = Instant.now()
        val ahead = now.plus(Duration.ofDays(10))
        writeBan(uuid, now.minusSeconds(7200), now.minusSeconds(3600), deaths = listOf(ahead, now.minusSeconds(60)), lastDeath = ahead)

        val data = assertNotNull(PlayerDataManager(tempDir, logger).get(uuid))
        val later = Instant.now()
        assertTrue(data.deaths.all { !it.timestamp.isAfter(later) }, data.deaths.toString())
        assertTrue(!data.lastDeathTime!!.isAfter(later), "${data.lastDeathTime}")
        // An ordinary past ban is left exactly as saved.
        assertEquals(now.minusSeconds(3600).toString(), data.currentBan!!.endTime.toString())
    }

    @Test
    fun `a standard tag on a bad value is an unreadable file, kept aside, not an exception`() {
        val uuid = UUID.randomUUID()
        val now = Instant.now()
        writeBan(uuid, now, now.plus(Duration.ofHours(1)))
        val file = File(tempDir, "players/$uuid.yml")
        file.writeText(file.readText().replace("offense-level: 1", "offense-level: !!int abc"))

        assertNull(PlayerDataManager(tempDir, logger).get(uuid))
        assertTrue(
            File(tempDir, "players").listFiles()!!.any { it.name.startsWith("$uuid.yml.corrupt-") },
            "no copy kept aside",
        )
    }
}
