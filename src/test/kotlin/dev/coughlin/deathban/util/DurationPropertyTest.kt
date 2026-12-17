package dev.coughlin.deathban.util

import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Seeded property tests of duration parsing, the format of every ban length and rolling
 * window in config.yml, and of the return time shown to a banned player. The seed and
 * case are in each failure. `DEATHBAN_FUZZ_CASES` runs more cases.
 */
class DurationPropertyTest {
    private val cases = System.getenv("DEATHBAN_FUZZ_CASES")?.toIntOrNull() ?: 5_000
    private val units = mapOf('s' to 1L, 'm' to 60L, 'h' to 3_600L, 'd' to 86_400L, 'w' to 604_800L)
    private val limit = Duration.ofDays(36_524_250)

    @Test
    fun `property - a number and a unit parse to exactly that many seconds, in any case and padding`() {
        val seed = System.nanoTime()
        val random = Random(seed)
        repeat(cases) { case ->
            val unit = units.keys.random(random)
            // Mostly small values, sometimes near the 100,000-year limit.
            val maxNumber = limit.seconds / units.getValue(unit)
            val number = if (random.nextInt(10) == 0) random.nextLong(1, maxNumber + 1) else random.nextLong(1, 10_000)
            val unitText = if (random.nextBoolean()) unit.uppercase() else unit.toString()
            val pad = " ".repeat(random.nextInt(3))
            val input = "$pad$number$unitText$pad"
            val parsed =
                runCatching { TimeUtil.parseDuration(input) }.getOrElse { fail("seed $seed, case $case: '$input' threw $it") }
            assertEquals(Duration.ofSeconds(number * units.getValue(unit)), parsed, "seed $seed, case $case: '$input'")
            // Every parsed length can be added to now and shown, as each ban does.
            val end = Instant.now().plus(parsed)
            assertTrue(TimeUtil.formatInstant(end, ZoneId.of("UTC")).isNotBlank())
            assertTrue(TimeUtil.formatDuration(parsed).isNotBlank())
        }
    }

    @Test
    fun `property - any other text is refused with IllegalArgumentException, never another exception`() {
        val seed = System.nanoTime()
        val random = Random(seed)
        val alphabet = "0123456789smhdwSMHDWyx.-+_ \t:,e٠١１"
        repeat(cases) { case ->
            val input = (0 until random.nextInt(0, 12)).map { alphabet[random.nextInt(alphabet.length)] }.joinToString("")
            val valid = Regex("\\s*[1-9][0-9]*[smhdwSMHDW]\\s*").matches(input)
            val result = runCatching { TimeUtil.parseDuration(input) }
            result.exceptionOrNull()?.let { error ->
                if (error !is IllegalArgumentException) fail("seed $seed, case $case: '$input' threw $error")
                // A refused value that looks valid must be refused for its size.
                if (valid && "too large" !in error.message.orEmpty()) fail("seed $seed, case $case: '$input' was refused: $error")
            }
            result.getOrNull()?.let { parsed ->
                if (!valid) fail("seed $seed, case $case: '$input' parsed as $parsed")
                if (parsed.isNegative || parsed.isZero || parsed > limit) fail("seed $seed, case $case: '$input' parsed as $parsed")
            }
        }
    }

    @Test
    fun `property - formatDuration never shows more than the length, and is within a minute of it`() {
        val seed = System.nanoTime()
        val random = Random(seed)
        val part = Regex("(\\d+)([dhms])")
        repeat(cases) { case ->
            val duration = Duration.ofSeconds(random.nextLong(0, 400L * 86_400))
            val text = TimeUtil.formatDuration(duration)
            val shown = part.findAll(text).sumOf { it.groupValues[1].toLong() * units.getValue(it.groupValues[2][0]) }
            val where = "seed $seed, case $case: $duration as '$text'"
            if (shown > duration.seconds) fail(where)
            if (duration.seconds - shown >= 60) fail(where)
        }
    }

    @Test
    fun `the return time names its zone, so the hour a DST change repeats is not ambiguous`() {
        val zone = ZoneId.of("America/Los_Angeles")
        // 2026-11-01: 1:30 AM happens twice, in PDT and then in PST.
        val daylight = TimeUtil.formatInstant(Instant.parse("2026-11-01T08:30:00Z"), zone)
        val standard = TimeUtil.formatInstant(Instant.parse("2026-11-01T09:30:00Z"), zone)
        assertTrue("1:30" in daylight && "1:30" in standard, "$daylight / $standard")
        assertNotEquals(daylight, standard)
        assertTrue("UTC" in TimeUtil.formatInstant(Instant.parse("2026-11-01T09:30:00Z"), ZoneId.of("UTC")))
    }
}
