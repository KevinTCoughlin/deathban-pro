package dev.coughlin.deathban.config

import org.bukkit.configuration.file.YamlConfiguration
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Duration
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WebhookSettingsTest {
    private val token = "AbC-123_secretTOKEN"

    @Test
    fun `accepts Discord webhook URLs`() {
        for (raw in listOf(
            "https://discord.com/api/webhooks/123456789012345678/$token",
            "https://discordapp.com/api/webhooks/1/$token",
            "https://ptb.discord.com/api/webhooks/1/$token/",
            "https://canary.discord.com/api/v10/webhooks/1/$token",
            "https://discord.com/api/webhooks/1/$token?thread_id=99",
            "  https://DISCORD.com/api/webhooks/1/$token  ",
        )) {
            WebhookUrl.parse(raw)
        }
    }

    @Test
    fun `refuses anything else without echoing the URL`() {
        for (raw in listOf(
            "http://discord.com/api/webhooks/1/$token",
            "https://discord.com.evil.example/api/webhooks/1/$token",
            "https://evil.example/api/webhooks/1/$token",
            "https://user:pass@discord.com/api/webhooks/1/$token",
            "https://discord.com:8443/api/webhooks/1/$token",
            "https://discord.com/api/webhooks/1/$token#frag",
            "https://discord.com/api/webhooks/abc/$token",
            "https://discord.com/api/webhooks/1/$token/extra",
            "https://discord.com/api/webhooks/1/$token?wait=true&x=$token",
            "https://discord.com/api/channels/1/$token",
            "file:///etc/passwd/$token",
            "discord.com/api/webhooks/1/$token",
            "https://discord.com/api/webhooks/1/$token with space",
            "not a url $token",
        )) {
            val error = assertThrows<IllegalArgumentException>(raw) { WebhookUrl.parse(raw) }
            assertFalse(error.message!!.contains(token), "error for '$raw' echoed the token: ${error.message}")
            assertTrue(error.message!!.startsWith("discord-webhook.url"), error.message)
        }
    }

    @Test
    fun `masked form and toString hide the token`() {
        val url = WebhookUrl.parse("https://discord.com/api/webhooks/42/$token?thread_id=7")
        assertEquals("https://discord.com/api/webhooks/42/****", url.masked)
        assertEquals(url.masked, url.toString())
        assertFalse("$url".contains(token))
    }

    @Test
    fun `redact removes tokens from arbitrary text`() {
        val text = "java.net.ConnectException: https://discord.com/api/webhooks/42/$token failed; also /api/v10/webhooks/9/$token"
        val redacted = WebhookUrl.redact(text)
        assertFalse(redacted.contains(token), redacted)
        assertTrue(redacted.contains("/webhooks/42/****"))
    }

    private fun settings(yaml: String) = Settings(YamlConfiguration().apply { loadFromString(yaml) })

    @Test
    fun `webhook is off by default and with enabled false a bad URL is ignored`() {
        assertFalse(settings("").webhook.enabled)
        assertFalse(settings("discord-webhook:\n  enabled: false\n  url: 'http://nope/$token'\n").webhook.enabled)
    }

    @Test
    fun `an enabled webhook needs a valid URL, and the config error does not contain it`() {
        val missing = assertThrows<IllegalArgumentException> { settings("discord-webhook:\n  enabled: true\n") }
        assertTrue(missing.message!!.contains("discord-webhook.url is required"))

        val bad =
            assertThrows<IllegalArgumentException> {
                settings("discord-webhook:\n  enabled: true\n  url: 'https://evil.example/api/webhooks/1/$token'\n")
            }
        assertTrue(bad.message!!.contains("discord-webhook.url must be a Discord webhook"))
        assertFalse(bad.message!!.contains(token))
    }

    @Test
    fun `event switches default on and can be turned off`() {
        val webhook =
            settings(
                """
                discord-webhook:
                  enabled: true
                  url: https://discord.com/api/webhooks/1/$token
                  events:
                    ban: false
                    shared-lives: false
                """.trimIndent(),
            ).webhook
        assertTrue(webhook.enabled)
        assertEquals(WebhookEvents(ban = false, expiry = true, pardon = true, sharedLives = false), webhook.events)
    }

    @Test
    fun `grace period is off by default and counts from the first join`() {
        val now = Instant.parse("2026-12-14T12:00:00Z")
        assertNull(settings("").graceRemaining(now.toEpochMilli(), now))

        val grace = settings("grace-period:\n  enabled: true\n  duration: 2h\n")
        assertEquals(Duration.ofHours(2), grace.gracePeriod)
        val firstJoin = now.minus(Duration.ofMinutes(30)).toEpochMilli()
        assertEquals(Duration.ofMinutes(90), grace.graceRemaining(firstJoin, now))
        // Ended, exactly at the end, and an unknown first join.
        assertNull(grace.graceRemaining(now.minus(Duration.ofHours(3)).toEpochMilli(), now))
        assertNull(grace.graceRemaining(now.minus(Duration.ofHours(2)).toEpochMilli(), now))
        assertNull(grace.graceRemaining(0, now))
    }

    @Test
    fun `grace period refuses an unusable duration`() {
        val error = assertThrows<IllegalArgumentException> { settings("grace-period:\n  enabled: true\n  duration: forever\n") }
        assertTrue(error.message!!.contains("grace-period.duration"))
    }
}
