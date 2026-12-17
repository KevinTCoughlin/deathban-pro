package dev.coughlin.deathban.data

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.UUID
import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * An unreadable player file is never cached, so it was read, copied aside and logged on
 * every look: three times a login, and every 30 seconds from tab completion and the
 * expiry scans, each time a new `.corrupt-` file and a new SEVERE line.
 */
class CorruptFileOnceTest {
    @TempDir
    lateinit var tempDir: File

    private val severe = mutableListOf<String>()
    private val logger =
        Logger.getLogger("CorruptFileOnceTest-${UUID.randomUUID()}").apply {
            useParentHandlers = false
            addHandler(
                object : Handler() {
                    override fun publish(record: LogRecord) {
                        if (record.level == Level.SEVERE) severe += record.message
                    }

                    override fun flush() {}

                    override fun close() {}
                },
            )
        }

    private fun copies(uuid: UUID) = File(tempDir, "players").listFiles()!!.count { it.name.startsWith("$uuid.yml.corrupt-") }

    @Test
    fun `an unreadable player file is copied aside and logged once, however often it is read`() {
        val uuid = UUID.randomUUID()
        val manager = PlayerDataManager(tempDir, logger)
        val file = File(tempDir, "players/$uuid.yml")
        file.writeText("offense-level: [unclosed\n")

        repeat(5) {
            assertNull(manager.get(uuid))
            manager.getActiveBans()
            // Copies are named by the millisecond; make sure each read could add one.
            Thread.sleep(2)
        }

        assertEquals(1, copies(uuid))
        assertEquals(1, severe.size, severe.toString())
    }

    @Test
    fun `a file broken again after a fix is copied and logged again`() {
        val uuid = UUID.randomUUID()
        val manager = PlayerDataManager(tempDir, logger)
        val file = File(tempDir, "players/$uuid.yml")
        file.writeText("offense-level: [unclosed\n")
        assertNull(manager.get(uuid))

        file.writeText("offense-level: 2\n")
        assertNotNull(PlayerDataManager(tempDir, logger).get(uuid))

        Thread.sleep(2)
        file.writeText("offense-level: {unclosed\n")
        assertNull(PlayerDataManager(tempDir, logger).get(uuid))

        assertEquals(2, copies(uuid))
        assertEquals(2, severe.size, severe.toString())
    }
}
