package dev.coughlin.deathban.data

import io.mockk.every
import io.mockk.mockk
import org.bukkit.plugin.Plugin
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.logging.Level
import java.util.logging.Logger
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Player files under random records, hand edits, damage and concurrent saves. Seeded:
 * the seed and case are in each failure. `DEATHBAN_FUZZ_CASES` runs more cases.
 */
class PlayerDataFuzzTest {
    @TempDir
    lateinit var tempDir: File

    private val logger = Logger.getLogger("PlayerDataFuzzTest").apply { level = Level.OFF }
    private val cases = System.getenv("DEATHBAN_FUZZ_CASES")?.toIntOrNull() ?: 400

    // YAML-significant text, quotes, unicode and line breaks: names and causes come from the server.
    private val pieces =
        listOf(
            "a",
            "Z",
            "0",
            "_",
            " ",
            ":",
            ": ",
            "#",
            " #",
            "'",
            "\"",
            "\\",
            "\n",
            "\t",
            "-",
            "- ",
            "!",
            "&",
            "*",
            "%",
            "@",
            "`",
            "|",
            ">",
            "{",
            "}",
            "[",
            "]",
            ",",
            "?",
            "~",
            "null",
            "true",
            "yes",
            "1e3",
            "0x1F",
            "2026-12-20",
            "é",
            "名",
            "😀",
            "\u2028",
        )

    // Not U+0085 (NEL): YAML reads it as a line break. No name or cause the server gives has one.

    private fun Random.text(max: Int = 8): String = buildString { repeat(nextInt(1, max)) { append(pieces[nextInt(pieces.size)]) } }

    private fun Random.instant(): Instant =
        when (nextInt(5)) {
            0 -> Instant.EPOCH
            1 -> Instant.ofEpochSecond(nextLong(0, 4_102_444_800L), nextLong(0, 1_000_000_000L))
            // TimeUtil's longest ban, 100,000 years from now.
            2 -> Instant.now().plusSeconds(nextLong(0, 3_155_695_200_000L))
            3 -> Instant.now()
            else -> Instant.ofEpochMilli(nextLong(-62_135_596_800_000L, 0))
        }

    // A ban start, death or last death after now is read back as now: only a clock that
    // went back saves one (ClockWentBackTest). Those are generated up to now.
    private fun Random.pastInstant(): Instant = instant().let { if (it.isAfter(Instant.now())) Instant.now() else it }

    private fun Random.ban(): BanRecord =
        BanRecord(
            startTime = pastInstant(),
            endTime = instant(),
            offenseLevel = nextInt(0, 1000),
            deathCause = text(),
            poolId = if (nextBoolean()) text() else null,
            damageType = if (nextBoolean()) "minecraft:${text()}" else null,
        )

    private fun Random.record(uuid: UUID): PlayerData =
        PlayerData(
            uuid = uuid,
            offenseLevel = nextInt(0, Int.MAX_VALUE),
            lastDeathTime = if (nextBoolean()) pastInstant() else null,
            deaths =
                MutableList(nextInt(0, 6)) {
                    DeathRecord(
                        timestamp = pastInstant(),
                        world = text(),
                        cause = text(),
                        killer = if (nextBoolean()) UUID(nextLong(), nextLong()) else null,
                        location = LocationData(nextDouble(-3e7, 3e7), nextDouble(-64.0, 320.0), -0.0),
                    )
                },
            currentBan = if (nextBoolean()) ban() else null,
            pendingPardon = nextBoolean(),
            history =
                MutableList(nextInt(0, 8)) {
                    HistoryRecord(instant(), text(), if (nextBoolean()) ban() else null, if (nextBoolean()) text() else null)
                },
        )

    @Test
    fun `random records survive a save and a fresh load unchanged`() {
        val seed = 20261215L
        val random = Random(seed)
        repeat(cases) { case ->
            val uuid = UUID(random.nextLong(), random.nextLong())
            val original = random.record(uuid)
            PlayerDataManager(tempDir, logger).save(original.snapshot())
            val loaded = PlayerDataManager(tempDir, logger).get(uuid)
            assertEquals(original, loaded, "seed=$seed case=$case\n${File(tempDir, "players/$uuid.yml").readText()}")
        }
        assertTrue(File(tempDir, "players").listFiles()!!.all { it.name.endsWith(".yml") }, "temporary or corrupt files left")
    }

    @Test
    fun `a ban written by hand without quotes is kept`() {
        val uuid = UUID.randomUUID()
        File(tempDir, "players/$uuid.yml").apply { parentFile.mkdirs() }.writeText(
            """
            offense-level: 2
            last-death-time: 2026-12-15T09:30:00Z
            current-ban:
              start-time: 2026-12-15T09:30:00Z
              end-time: 2099-12-20T00:00:00+01:00
              offense-level: 2
              death-cause: FALL
            deaths:
            - timestamp: 2026-12-15T09:00:00Z
              world: world
              cause: LAVA
              location: {x: 1.0, y: 2.0, z: 3.0}
            history:
            - timestamp: 2026-12-15 09:30:00
              action: BANNED
              start: 2026-12-15T09:30:00Z
              end: 2099-12-20
              offense: 2
              cause: FALL
            """.trimIndent(),
        )

        val data = PlayerDataManager(tempDir, logger).get(uuid)!!

        assertEquals(Instant.parse("2099-12-19T23:00:00Z"), data.currentBan?.endTime)
        assertTrue(data.isBanned())
        assertEquals(Instant.parse("2026-12-15T09:30:00Z"), data.lastDeathTime)
        assertEquals(Instant.parse("2026-12-15T09:00:00Z"), data.deaths.single().timestamp)
        assertEquals(
            Instant.parse("2099-12-20T00:00:00Z"),
            data.history
                .single()
                .ban
                ?.endTime,
        )
        assertEquals(Instant.parse("2026-12-15T09:30:00Z"), data.history.single().timestamp)
    }

    /** Cut, garbled and re-indented player files load as a record or as null, and never throw. */
    @Test
    fun `damaged player files never throw`() {
        val seed = 1215L
        val random = Random(seed)
        val noise = ":#'\"\t-{}[]!&*|>\n \u0000"
        repeat(cases) { case ->
            val uuid = UUID(random.nextLong(), random.nextLong())
            PlayerDataManager(tempDir, logger).save(random.record(uuid))
            val file = File(tempDir, "players/$uuid.yml")
            var text = file.readText()
            repeat(1 + random.nextInt(3)) {
                val at = random.nextInt(text.length + 1)
                text =
                    when (random.nextInt(4)) {
                        0 -> text.substring(0, at)
                        1 -> text.substring(0, at) + noise[random.nextInt(noise.length)] + text.substring(at)
                        2 -> if (at < text.length) text.removeRange(at, at + 1) else text
                        else -> text.lines().map { if (random.nextInt(8) == 0) it.trimStart() else it }.joinToString("\n")
                    }
            }
            file.writeText(text)
            try {
                PlayerDataManager(tempDir, logger).get(uuid)?.isBanned()
            } catch (e: Exception) {
                fail("seed=$seed case=$case: ${e.javaClass.name}: ${e.message}\n$text", e)
            }
        }
    }

    /**
     * The server thread saves records, some at once and some queued; the queued writes run
     * on eight threads in any order, while other threads read. Each file ends as the last
     * record saved for that player.
     */
    @Test
    fun `out-of-order async writes leave each file as the last record saved`() {
        val seed = 99L
        val random = Random(seed)
        val writers = Executors.newFixedThreadPool(8)
        val plugin = mockk<Plugin>(relaxed = true)
        every { plugin.server.scheduler.runTaskAsynchronously(any(), any<Runnable>()) } answers {
            writers.execute(secondArg<Runnable>())
            mockk(relaxed = true)
        }
        val manager = PlayerDataManager(tempDir, logger, plugin)
        val players = List(8) { UUID(random.nextLong(), random.nextLong()) }
        val last = mutableMapOf<UUID, PlayerData>()
        val readers = Executors.newFixedThreadPool(2)
        repeat(cases) {
            val record = random.record(players[random.nextInt(players.size)])
            last[record.uuid] = record.snapshot()
            if (random.nextInt(4) == 0) manager.save(record) else manager.saveAsync(record)
            readers.execute { manager.get(record.uuid) }
        }
        readers.shutdown()
        writers.shutdown()
        assertTrue(readers.awaitTermination(60, TimeUnit.SECONDS) && writers.awaitTermination(60, TimeUnit.SECONDS))
        manager.saveAll()

        val fresh = PlayerDataManager(tempDir, logger)
        for ((uuid, record) in last) {
            assertEquals(record, fresh.get(uuid), "seed=$seed player=$uuid")
        }
        assertTrue(File(tempDir, "players").listFiles()!!.all { it.name.endsWith(".yml") }, "temporary files left")
    }
}
