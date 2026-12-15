package dev.coughlin.deathban.manager

import dev.coughlin.deathban.api.DeathBanExpireEvent
import dev.coughlin.deathban.data.BanRecord
import dev.coughlin.deathban.data.PlayerDataManager
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Fires [DeathBanExpireEvent] for bans that end while the server runs. A ban's end is not
 * an action in the plugin, so bans are watched: each one applied, and the active bans on
 * disk once some plugin listens for the event. [check] runs every ten seconds on the
 * server thread and fires for each watched ban whose end has passed and that ended on
 * its own: still the player's ban, or recorded as EXPIRED. A pardoned or reset ban does
 * not fire.
 *
 * The Discord expiry post keeps its own watch list (WebhookNotifier), which exists only
 * while the webhook is on.
 */
class ExpiryWatcher(
    private val dataManager: PlayerDataManager,
    private val events: EventCaller,
    // Runs the scan of every player file off the server thread.
    private val runAsync: (Runnable) -> Unit = Runnable::run,
    private val hasListeners: () -> Boolean = { DeathBanExpireEvent.getHandlerList().registeredListeners.isNotEmpty() },
) {
    private data class Watched(
        val playerId: UUID,
        val ban: BanRecord,
    )

    private val watched = ConcurrentHashMap.newKeySet<Watched>()
    private val scanned = AtomicBoolean(false)

    /** Watches [ban], just applied to [playerId]. */
    fun watch(
        playerId: UUID,
        ban: BanRecord,
    ) {
        watched.add(Watched(playerId, ban))
    }

    /** Fires the event for watched bans that have ended. Call on the server thread. */
    fun check(now: Instant = Instant.now()) {
        // Reading every player file costs something, so only once a plugin listens.
        val listening = hasListeners()
        if (listening && scanned.compareAndSet(false, true)) {
            runAsync(
                Runnable {
                    for (playerId in dataManager.getActiveBans()) {
                        dataManager.get(playerId)?.currentBan?.let { watched.add(Watched(playerId, it)) }
                    }
                },
            )
        }
        for (entry in watched.toList()) {
            if (now.isBefore(entry.ban.endTime)) continue
            if (!watched.remove(entry) || !listening) continue
            val data = dataManager.get(entry.playerId) ?: continue
            val ended =
                data.currentBan == entry.ban ||
                    data.history.any { it.action == "EXPIRED" && it.ban == entry.ban }
            if (ended) events.call(DeathBanExpireEvent(entry.playerId, BanView(entry.ban)))
        }
    }

    /** How many bans are watched, for tests. */
    internal val size: Int get() = watched.size
}
