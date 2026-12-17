package dev.coughlin.deathban.util

import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

object TimeUtil {
    private val durationPattern = Regex("([1-9]\\d*)([smhdw])")

    // Durations are added to the current time, and Instant ends at year 1e9:
    // 400000000000d parsed, then every ban that used it threw. 100,000 years
    // still allows "effectively permanent" values such as 999999h.
    private val maxDuration = Duration.ofDays(36_524_250)

    // With the zone: a return time in the server's zone read as the player's own, and in
    // the hour a DST change repeats, "1:30 AM" named two times an hour apart.
    private val formatter = DateTimeFormatter.ofPattern("MMM d, yyyy h:mm a z")

    fun parseDuration(input: String): Duration {
        val trimmed = input.trim().lowercase()
        val match =
            durationPattern.matchEntire(trimmed)
                ?: throw IllegalArgumentException("Invalid duration '$input'; expected a positive value such as 30m, 24h, or 7d")
        val number =
            match.groupValues[1].toLongOrNull()
                ?: throw IllegalArgumentException("Duration is too large: $input")

        val duration =
            try {
                when (match.groupValues[2][0]) {
                    's' -> Duration.ofSeconds(number)
                    'm' -> Duration.ofMinutes(number)
                    'h' -> Duration.ofHours(number)
                    'd' -> Duration.ofDays(number)
                    'w' -> Duration.ofDays(Math.multiplyExact(number, 7))
                    else -> error("Unreachable duration unit")
                }
            } catch (e: ArithmeticException) {
                throw IllegalArgumentException("Duration is too large: $input", e)
            }
        require(duration <= maxDuration) { "Duration is too large: $input; the limit is 100000 years" }
        return duration
    }

    fun formatDuration(duration: Duration): String {
        val totalSeconds = duration.seconds
        if (totalSeconds < 0) return "0s"

        val days = totalSeconds / 86400
        val hours = (totalSeconds % 86400) / 3600
        val minutes = (totalSeconds % 3600) / 60
        val seconds = totalSeconds % 60

        return buildString {
            if (days > 0) append("${days}d ")
            if (hours > 0) append("${hours}h ")
            if (minutes > 0) append("${minutes}m ")
            if (seconds > 0 && days == 0L && hours == 0L) append("${seconds}s")
        }.trim().ifEmpty { "0s" }
    }

    /** [instant] as a date and time in [zone] (the server's), with the zone's name. */
    fun formatInstant(
        instant: Instant,
        zone: ZoneId = ZoneId.systemDefault(),
    ): String = formatter.withZone(zone).format(instant)

    fun durationUntil(instant: Instant): Duration = Duration.between(Instant.now(), instant)
}
