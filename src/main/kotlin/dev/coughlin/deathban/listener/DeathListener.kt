package dev.coughlin.deathban.listener

import dev.coughlin.deathban.config.BanMode
import dev.coughlin.deathban.config.DeathCause
import dev.coughlin.deathban.config.Messages
import dev.coughlin.deathban.config.Settings
import dev.coughlin.deathban.data.DeathRecord
import dev.coughlin.deathban.data.LocationData
import dev.coughlin.deathban.data.PlayerDataManager
import dev.coughlin.deathban.manager.BanManager
import dev.coughlin.deathban.manager.OffenseManager
import dev.coughlin.deathban.manager.SharedLivesManager
import dev.coughlin.deathban.webhook.WebhookNotifier
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.entity.PlayerDeathEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.event.player.PlayerRespawnEvent
import org.bukkit.plugin.Plugin
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class DeathListener(
    private val plugin: Plugin,
    private val settings: Settings,
    private val messages: Messages,
    private val dataManager: PlayerDataManager,
    private val offenseManager: OffenseManager,
    private val banManager: BanManager,
    private val sharedLivesManager: SharedLivesManager?,
    private val webhook: WebhookNotifier? = null,
) : Listener {
    private val processingDeaths = ConcurrentHashMap.newKeySet<UUID>()

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onPlayerDeath(event: PlayerDeathEvent) {
        val player = event.entity

        // Check bypass permission
        if (player.hasPermission(settings.bypassPermission)) {
            debug("${player.name} has bypass permission, skipping")
            return
        }

        // Check world
        if (!settings.isWorldEnabled(player.world.name)) {
            debug("World ${player.world.name} is disabled, skipping")
            return
        }

        // New-player grace period: the death is not recorded and costs no shared life.
        settings.graceRemaining(player.firstPlayed)?.let { remaining ->
            debug("${player.name} is in the grace period (${remaining.seconds}s left), skipping")
            player.sendMessage(messages.getGraceDeath(remaining))
            return
        }

        // An ignored cause, like grace: not recorded, no shared life, no ban, no offense.
        // The offense-reset clock is untouched too, since lastDeathTime is not set.
        val cause = causeOf(event)
        if (settings.deathCauses.isIgnored(cause)) {
            debug("${player.name} died of ${cause.damageType ?: cause.legacyCause}, an ignored cause, skipping")
            messages.getCauseIgnored(messages.causeText(cause.legacyCause, cause.damageType))?.let(player::sendMessage)
            return
        }

        // Prevent concurrent processing
        if (!processingDeaths.add(player.uniqueId)) {
            plugin.logger.warning("Skipping duplicate death event for ${player.name}")
            return
        }

        try {
            processDeath(player, event, cause)
        } catch (e: Exception) {
            processingDeaths.remove(player.uniqueId)
            throw e
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onRespawn(event: PlayerRespawnEvent) {
        // Build 233 chooses the full respawn-radius square when no bed or anchor is valid.
        // Leave that location, and any location another plugin already chose, unchanged.
        processingDeaths.remove(event.player.uniqueId)
    }

    @EventHandler
    fun onQuit(event: PlayerQuitEvent) {
        processingDeaths.remove(event.player.uniqueId)
    }

    /**
     * The death's cause. The recorded name is still the DamageCause name (FALL), as in
     * existing history and messages. Rules and display names use the damage type from
     * Paper's DamageSource, the API that replaces DamageCause.
     */
    private fun causeOf(event: PlayerDeathEvent): DeathCause {
        // Penalties run only from this death event. Build 228 reports in-fire damage as a
        // block damage event, which is still just lastDamageCause on the one death.
        // A second damage listener would charge that same fatal hit again.
        val legacy =
            event.entity.lastDamageCause
                ?.cause
                ?.name ?: "UNKNOWN"
        val damageType =
            event.damageSource.damageType.key
                .asString()
                .takeIf { it.isNotEmpty() }
        return DeathCause(legacy, damageType, killedByPlayer = event.entity.killer != null)
    }

    private fun processDeath(
        player: Player,
        event: PlayerDeathEvent,
        cause: DeathCause,
    ) {
        // The kick for this ban is still pending. Another death in that delay, such as
        // instant respawn into the same hazard, must not raise the offense, debit a shared
        // life, restart the window, or append history. Leaving currentBan unchanged keeps
        // the scheduled kick. An expired ban is not active, so that death is scored normally.
        if (dataManager.get(player.uniqueId)?.isBanned() == true) {
            debug("${player.name} already has an active ban, skipping")
            return
        }

        when (settings.mode) {
            BanMode.INDIVIDUAL -> processIndividualDeath(player, event, cause)
            BanMode.SHARED -> processSharedDeath(player, cause)
        }
    }

    private fun processIndividualDeath(
        player: Player,
        event: PlayerDeathEvent,
        cause: DeathCause,
    ) {
        val deathCause = cause.legacyCause
        val data = dataManager.getOrCreate(player.uniqueId).snapshot()

        // Check for offense reset before processing
        if (offenseManager.checkOffenseReset(data)) {
            debug("Reset offense level for ${player.name} due to clean period")
        }

        // Prune old deaths outside rolling window
        offenseManager.pruneOldDeaths(data)

        val killer = event.entity.killer?.uniqueId

        // Record death
        val deathRecord =
            DeathRecord(
                timestamp = Instant.now(),
                world = player.world.name,
                cause = deathCause,
                killer = killer,
                location = LocationData.from(player.location),
            )
        data.deaths.add(deathRecord)
        data.lastDeathTime = Instant.now()

        debug("Recorded death for ${player.name}: $deathCause in ${player.world.name}")

        // Check if ban should be triggered
        if (offenseManager.shouldTriggerBan(data)) {
            data.offenseLevel++
            if (banManager.applyBan(player, data, deathCause, cause.damageType, settings.deathCauses.ruleFor(cause)) == null) {
                // A plugin cancelled the ban (DeathBanPreBanEvent). That is no offense: the
                // level goes back, and the death is kept, as one below the threshold is.
                data.offenseLevel--
                dataManager.save(data)
            }
        } else {
            // Persist the death before displaying the resulting remaining lives.
            dataManager.save(data)

            // Warn player about remaining lives
            val remaining = offenseManager.getRemainingLives(data)
            if (remaining == 1) {
                player.sendMessage(messages.getWarningFinalLife())
            } else if (remaining <= 2) {
                player.sendMessage(messages.getWarningNearLimit(remaining))
            }
        }
    }

    private fun processSharedDeath(
        player: Player,
        cause: DeathCause,
    ) {
        val manager = sharedLivesManager ?: return
        val deathCause = cause.legacyCause

        // Try to consume a life from the pool
        if (manager.consumeLife(player.uniqueId)) {
            val pool = manager.getPoolForPlayer(player.uniqueId) ?: manager.getGlobalPool()
            player.sendMessage(messages.getLifeConsumed(pool.lives, pool.maxLives))
            webhook?.lifeLost(player.name, deathCause, pool.id, pool.lives, pool.maxLives, cause.damageType)

            // Warn if pool is getting low. The pool counts lives still to spend, and a
            // death bans only once it is empty, so an empty pool is the final life.
            if (pool.lives == 0) {
                player.sendMessage(messages.getWarningFinalLife())
            } else if (pool.lives <= 3) {
                player.sendMessage(messages.getWarningNearLimit(pool.lives))
            }

            debug("Shared life consumed for ${player.name}. Pool: ${pool.lives}/${pool.maxLives}")
        } else {
            // Pool is empty - apply ban, unless a plugin cancels it (DeathBanPreBanEvent).
            if (banManager.applySharedBan(player, deathCause, cause.damageType, settings.deathCauses.ruleFor(cause)) != null) {
                player.sendMessage(messages.getPoolEmpty())
                debug("Shared pool empty - banning ${player.name}")
            }
        }
    }

    private fun debug(message: String) {
        if (settings.debug) {
            plugin.logger.info("[DEBUG] $message")
        }
    }
}
