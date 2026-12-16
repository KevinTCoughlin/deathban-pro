package dev.coughlin.deathban.config

import java.net.URI
import java.net.URISyntaxException

/** Which events are posted to the Discord webhook. */
data class WebhookEvents(
    val ban: Boolean = true,
    val expiry: Boolean = true,
    val pardon: Boolean = true,
    val sharedLives: Boolean = true,
)

/**
 * The `discord-webhook` section of config.yml. [url] is null when the webhook is off.
 * There is deliberately no toString that could print the URL: the token in it lets
 * anyone post to the channel.
 */
class WebhookSettings(
    val url: WebhookUrl?,
    val events: WebhookEvents,
) {
    val enabled: Boolean get() = url != null

    companion object {
        val DISABLED = WebhookSettings(null, WebhookEvents())
    }
}

/**
 * A validated Discord webhook URL. Only https, a Discord host, the default port and
 * the `/api/webhooks/<id>/<token>` path are accepted, so the token cannot be sent to
 * another server by a typo or an edited config.
 */
class WebhookUrl private constructor(
    val uri: URI,
    private val id: String,
) {
    /** Safe to log: the host and webhook id, never the token or query. */
    val masked: String get() = "https://${uri.host}/api/webhooks/$id/****"

    override fun toString(): String = masked

    override fun equals(other: Any?): Boolean = other is WebhookUrl && other.uri == uri

    override fun hashCode(): Int = uri.hashCode()

    companion object {
        private val HOSTS = setOf("discord.com", "discordapp.com", "ptb.discord.com", "canary.discord.com")
        private val PATH = Regex("/api(?:/v\\d{1,2})?/webhooks/(\\d{1,25})/([A-Za-z0-9_-]{1,100})/?")
        private val QUERY = Regex("thread_id=\\d{1,25}")

        // A webhook token wherever it appears in text, for redacting log lines and errors.
        private val TOKEN_IN_TEXT = Regex("(/webhooks/\\d{1,25}/)[A-Za-z0-9_-]+")

        /**
         * Parses [raw] or throws [IllegalArgumentException]. The message never contains
         * [raw] itself, since it is logged and sent to whoever ran /deathban reload.
         */
        fun parse(raw: String): WebhookUrl {
            val uri =
                try {
                    URI(raw.trim())
                } catch (e: URISyntaxException) {
                    throw IllegalArgumentException("discord-webhook.url is not a valid URL")
                }
            require(uri.scheme?.lowercase() == "https") { "discord-webhook.url must start with https://" }
            require(uri.rawUserInfo == null) { "discord-webhook.url must not contain a user name or password" }
            require(uri.host?.lowercase() in HOSTS) {
                "discord-webhook.url must be a Discord webhook (discord.com/api/webhooks/...)"
            }
            require(uri.port == -1 || uri.port == 443) { "discord-webhook.url must use the default https port" }
            require(uri.rawFragment == null) { "discord-webhook.url must not contain a #fragment" }
            val match =
                PATH.matchEntire(uri.rawPath ?: "")
                    ?: throw IllegalArgumentException(
                        "discord-webhook.url must be a Discord webhook (discord.com/api/webhooks/<id>/<token>)",
                    )
            require(uri.rawQuery == null || QUERY.matches(uri.rawQuery)) {
                "discord-webhook.url may only have a thread_id query"
            }
            return WebhookUrl(uri, match.groupValues[1])
        }

        /** Replaces any webhook token in [text] with asterisks. */
        fun redact(text: String): String = TOKEN_IN_TEXT.replace(text) { "${it.groupValues[1]}****" }

        private val TOKEN_TAIL = Regex("webhooks([^\\r\\n]*)")
        private val LONG_RUN = Regex("[A-Za-z0-9_-]{32,}")

        // Runs of token characters long enough to be worth hiding.
        private val TOKEN_CHARS = Regex("[A-Za-z0-9_-]{6,}")

        /**
         * [redact], and also hides any part of a webhook token in [source] that [text]
         * quotes without its `/webhooks/<id>/` prefix, such as a YAML error's snippet of
         * the url line (`... TokenTail": x`).
         */
        fun redactQuoted(
            text: String,
            source: String,
        ): String {
            // A stray quote can cut the token, or the id, in two; TOKEN_IN_TEXT then misses
            // what follows and the error quotes it. So: every run of token characters after
            // `webhooks` on its line, and every run long enough to be a token anywhere.
            val tokens =
                (
                    TOKEN_TAIL.findAll(source).flatMap { tail -> TOKEN_CHARS.findAll(tail.groupValues[1]).map { it.value } } +
                        LONG_RUN.findAll(source).map { it.value }
                ).toList()
                    // SnakeYAML's !!int and !!float drop every `_` before quoting the value
                    // in a NumberFormatException, so the token also appears without them.
                    .flatMap { listOf(it, it.replace("_", "")) }
            val partial =
                if (tokens.isEmpty()) {
                    text
                } else {
                    TOKEN_CHARS.replace(text) { run -> if (tokens.any { run.value in it }) "****" else run.value }
                }
            return redact(partial)
        }
    }
}
