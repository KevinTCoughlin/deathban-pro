package dev.coughlin.deathban.webhook

import dev.coughlin.deathban.config.Messages
import dev.coughlin.deathban.config.WebhookSettings
import dev.coughlin.deathban.config.WebhookUrl
import dev.coughlin.deathban.data.BanRecord
import dev.coughlin.deathban.data.PlayerDataManager
import dev.coughlin.deathban.util.TimeUtil
import org.bukkit.plugin.IllegalPluginAccessException
import org.bukkit.plugin.Plugin
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.logging.Logger

/**
 * Turns DeathBan events into Discord webhook posts. Text comes from the `discord`
 * section of messages.yml. Every method returns at once and is a no-op while the
 * webhook is off or the event is switched off in config.yml.
 *
 * Ban expiry is not an event in the plugin: a ban simply ends. Bans applied while the
 * webhook is on, and active bans found at startup or reload, are watched, and
 * [checkExpiries] posts the ones whose end time has passed and are still the
 * player's ban (not pardoned, reset or replaced).
 */
class WebhookNotifier(
    private val plugin: Plugin?,
    private val logger: Logger,
    private val messages: Messages,
    private val dataManager: PlayerDataManager,
    private val clientFactory: (WebhookUrl) -> DiscordWebhookClient = { url ->
        DiscordWebhookClient(url, logger, "DeathBanPro (https://github.com/KevinTCoughlin/deathban-pro)")
    },
) {
    private data class Watched(
        val name: String?,
        val ban: BanRecord,
    )

    data class Status(
        val url: String?,
        val queued: Int,
        val sent: Long,
        val dropped: Long,
        val failed: Long,
    )

    @Volatile private var settings: WebhookSettings = WebhookSettings.DISABLED

    @Volatile private var client: DiscordWebhookClient? = null
    private val watched = ConcurrentHashMap<UUID, Watched>()

    val enabled: Boolean get() = client != null

    /**
     * Applies config.yml's `discord-webhook` section. A changed URL replaces the client;
     * messages still queued for the old URL are dropped, not sent to the new one.
     */
    fun configure(next: WebhookSettings) {
        val previous = settings
        settings = next
        if (next.url != previous.url) {
            client?.shutdown()
            client = next.url?.let(clientFactory)
            next.url?.let { logger.info("Discord webhook enabled: ${it.masked}") }
        }
        if (!enabled || !next.events.expiry) {
            watched.clear()
        } else if (!previous.events.expiry || next.url != previous.url) {
            watchActiveBans()
        }
    }

    fun status(): Status {
        val current = client
        return Status(
            url = settings.url?.masked,
            queued = current?.queued ?: 0,
            sent = current?.sent ?: 0,
            dropped = current?.dropped ?: 0,
            failed = current?.failed ?: 0,
        )
    }

    /** A death ban, individual or shared ([BanRecord.poolId] set). */
    fun banned(
        playerId: UUID,
        player: String,
        ban: BanRecord,
    ) {
        if (!enabled) return
        if (settings.events.expiry) watched[playerId] = Watched(player, ban)
        if (!settings.events.ban) return
        post(
            if (ban.poolId != null) "shared-ban" else "ban",
            "player" to player,
            "duration" to TimeUtil.formatDuration(Duration.between(ban.startTime, ban.endTime)),
            "offense_level" to ban.offenseLevel.toString(),
            "cause" to messages.causeText(ban.deathCause, ban.damageType),
            "pool" to (ban.poolId ?: ""),
            "return_epoch" to ban.endTime.epochSecond.toString(),
        )
    }

    fun pardoned(
        playerId: UUID,
        player: String,
        actor: String,
    ) {
        watched.remove(playerId)
        if (!enabled || !settings.events.pardon) return
        post("pardon", "player" to player, "actor" to actor)
    }

    /** A death of [cause] ([damageType], when known) took a life from a shared pool. */
    fun lifeLost(
        player: String,
        cause: String,
        pool: String,
        lives: Int,
        max: Int,
        damageType: String? = null,
    ) = livesChanged(
        "lives-lost",
        "player" to player,
        "cause" to messages.causeText(cause, damageType),
        "pool" to pool,
        "lives" to "$lives",
        "max" to "$max",
    )

    /** A player added a life to a shared pool. */
    fun lifeAdded(
        player: String,
        pool: String,
        lives: Int,
        max: Int,
    ) = livesChanged("lives-added", "player" to player, "pool" to pool, "lives" to "$lives", "max" to "$max")

    /** An admin set a shared pool's lives. */
    fun livesSet(
        actor: String,
        pool: String,
        lives: Int,
        max: Int,
    ) = livesChanged("lives-set", "actor" to actor, "pool" to pool, "lives" to "$lives", "max" to "$max")

    private fun livesChanged(
        key: String,
        vararg values: Pair<String, String>,
    ) {
        if (!enabled || !settings.events.sharedLives) return
        post(key, *values)
    }

    /**
     * Posts the `discord.test` message whatever the event switches say, and reports the
     * outcome to [reply] on the server thread. Returns false when the webhook is off.
     */
    fun test(
        actor: String,
        reply: (DiscordWebhookClient.Outcome) -> Unit,
    ): Boolean {
        val current = client ?: return false
        val content = DiscordMarkdown.render(messages.discordTemplate("test"), mapOf("actor" to actor))
        current.offer(content.ifBlank { "DeathBan Pro webhook test" }) { outcome -> onServerThread { reply(outcome) } }
        return true
    }

    /** Posts the watched bans that have ended. Call on the server thread. */
    fun checkExpiries(now: Instant = Instant.now()) {
        if (watched.isEmpty()) return
        for ((playerId, entry) in watched.entries.toList()) {
            if (now.isBefore(entry.ban.endTime)) continue
            if (!watched.remove(playerId, entry)) continue
            val data = dataManager.get(playerId) ?: continue
            val ended =
                data.currentBan == entry.ban ||
                    data.history.any { it.action == "EXPIRED" && it.ban == entry.ban }
            if (!ended || !enabled || !settings.events.expiry) continue
            val name = entry.name ?: plugin?.server?.getOfflinePlayer(playerId)?.name ?: playerId.toString()
            post(
                "expiry",
                "player" to name,
                "cause" to messages.causeText(entry.ban.deathCause, entry.ban.damageType),
                "pool" to (entry.ban.poolId ?: ""),
            )
        }
    }

    /** Stops the webhook thread. Queued messages get up to [drain] to send. */
    fun shutdown(drain: Duration = Duration.ofSeconds(2)) {
        client?.shutdown(drain)
        client = null
        settings = WebhookSettings.DISABLED
        watched.clear()
    }

    private fun watchActiveBans() {
        val scan =
            Runnable {
                for (playerId in dataManager.getActiveBans()) {
                    val ban = dataManager.get(playerId)?.currentBan ?: continue
                    watched.putIfAbsent(playerId, Watched(null, ban))
                }
            }
        val owner = plugin
        if (owner == null) {
            scan.run()
        } else {
            // Reads every player file; keep it off the server thread.
            owner.server.scheduler.runTaskAsynchronously(owner, scan)
        }
    }

    private fun post(
        key: String,
        vararg values: Pair<String, String>,
    ) {
        val template = messages.discordTemplate(key)
        // An empty template turns that one message off.
        if (template.isBlank()) return
        client?.offer(DiscordMarkdown.render(template, values.toMap()))
    }

    private fun onServerThread(action: () -> Unit) {
        val owner = plugin
        if (owner == null) {
            action()
            return
        }
        if (!owner.isEnabled) return
        try {
            owner.server.scheduler.runTask(owner, Runnable(action))
        } catch (e: IllegalPluginAccessException) {
            // The plugin was disabled between the check and the call.
            logger.fine("Discord webhook reply skipped: ${e.message}")
        }
    }
}
