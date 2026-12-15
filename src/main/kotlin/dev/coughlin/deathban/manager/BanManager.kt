package dev.coughlin.deathban.manager

import dev.coughlin.deathban.DeathBanPlugin
import dev.coughlin.deathban.api.DeathBanBanEvent
import dev.coughlin.deathban.api.DeathBanPardonEvent
import dev.coughlin.deathban.api.DeathBanPreBanEvent
import dev.coughlin.deathban.config.CauseRule
import dev.coughlin.deathban.config.Messages
import dev.coughlin.deathban.config.Settings
import dev.coughlin.deathban.data.BanRecord
import dev.coughlin.deathban.data.PlayerData
import dev.coughlin.deathban.data.PlayerDataManager
import dev.coughlin.deathban.theme.BanContext
import dev.coughlin.deathban.util.ColorUtil
import dev.coughlin.deathban.util.TimeUtil
import net.kyori.adventure.text.Component
import org.bukkit.Bukkit
import org.bukkit.entity.Player
import org.bukkit.event.player.PlayerKickEvent
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

class BanManager(
    private val plugin: DeathBanPlugin,
    private val settings: Settings,
    private val messages: Messages,
    private val dataManager: PlayerDataManager,
) {
    private val totalBansIssued = AtomicInteger(0)

    /**
     * Bans [player] at [data]'s offense level. [rule] is the `death-causes` rule for the
     * death of [damageType] that triggered it, which can change the ban's length. A
     * [DeathBanPreBanEvent] listener can change it too, or cancel the ban: then nothing
     * is saved and this returns null.
     */
    fun applyBan(
        player: Player,
        data: PlayerData,
        deathCause: String,
        damageType: String? = null,
        rule: CauseRule? = null,
    ): BanRecord? {
        val computed = CauseRule.banDuration(rule, settings.getBanDuration(data.offenseLevel))
        val duration = approve(player, deathCause, damageType, data.offenseLevel, null, computed) ?: return null
        val now = Instant.now()

        val ban =
            BanRecord(
                startTime = now,
                endTime = now.plus(duration),
                offenseLevel = data.offenseLevel,
                deathCause = deathCause,
                damageType = damageType,
            )

        // The ban spends the deaths that reached the threshold. Left in place they would
        // still be in the window when a short ban ends, and the next death would ban again.
        // The offense level is what escalates repeat bans; history keeps the cause.
        val committed =
            data.snapshot().also {
                it.clearExpiredBan()
                it.currentBan = ban
                it.recordHistory("BANNED", ban)
                it.deaths.clear()
            }
        dataManager.save(committed)
        data.currentBan = ban
        data.deaths.clear()
        totalBansIssued.incrementAndGet()

        val theme = plugin.themeManager.getActiveTheme()

        // Show title
        player.showTitle(
            ColorUtil.title(
                messages.editedBanTitle() ?: ColorUtil.component(theme.getBanTitle()),
                messages.editedBanSubtitle(duration)
                    ?: ColorUtil.component(theme.getBanSubtitle(TimeUtil.formatDuration(duration))),
            ),
        )

        // Play sound if enabled
        if (settings.themeSoundsEnabled) {
            theme.getDeathSound()?.let { sound ->
                player.playSound(player.location, sound, 1.0f, 1.0f)
            }
        }

        // Show particles if enabled
        if (settings.themeParticlesEnabled) {
            theme.getDeathParticle()?.let { particle ->
                player.world.spawnParticle(particle, player.location, 30, 0.5, 1.0, 0.5)
            }
        }

        val context =
            BanContext(
                playerName = player.name,
                duration = TimeUtil.formatDuration(duration),
                offenseLevel = data.offenseLevel,
                deathCause = deathCause,
                returnTime = TimeUtil.formatInstant(ban.endTime),
            )

        // Resolve the player again after the respawn delay. The death-screen entity can be gone.
        scheduleKick(
            player.uniqueId,
            ban,
            messages.editedKickMessage(ban) ?: ColorUtil.component(theme.getKickMessage(context)),
        )

        plugin.logger.info("Banned ${player.name} for ${TimeUtil.formatDuration(duration)} (offense level ${data.offenseLevel})")
        banned(player, ban)
        return ban
    }

    /**
     * Bans [player] for dying with their pool empty. [rule] is as for [applyBan], and so
     * is the [DeathBanPreBanEvent]: null when a listener cancelled the ban.
     */
    fun applySharedBan(
        player: Player,
        deathCause: String,
        damageType: String? = null,
        rule: CauseRule? = null,
    ): BanRecord? {
        // The pool that ran out: the player's team, or the global pool, as consumeLife chose.
        val pool = plugin.sharedLivesManager?.let { it.getPoolForPlayer(player.uniqueId) ?: it.getGlobalPool() }
        val computed = CauseRule.banDuration(rule, settings.sharedLivesEmptyPoolBan)
        val duration = approve(player, deathCause, damageType, 0, pool?.id ?: "global", computed) ?: return null
        val now = Instant.now()

        val ban =
            BanRecord(
                startTime = now,
                endTime = now.plus(duration),
                offenseLevel = 0, // Not used in shared mode
                poolId = pool?.id ?: "global",
                deathCause = deathCause,
                damageType = damageType,
            )

        val data = dataManager.getOrCreate(player.uniqueId)
        val committed =
            data.snapshot().also {
                it.clearExpiredBan()
                it.currentBan = ban
                it.recordHistory("BANNED", ban)
            }
        dataManager.save(committed)
        totalBansIssued.incrementAndGet()

        val theme = plugin.themeManager.getActiveTheme()

        // Show title
        player.showTitle(
            ColorUtil.title(
                messages.editedBanTitle() ?: ColorUtil.component(theme.getBanTitle()),
                messages.editedBanSubtitle(duration)
                    ?: ColorUtil.component(theme.getBanSubtitle(TimeUtil.formatDuration(duration))),
            ),
        )

        // Play sound if enabled
        if (settings.themeSoundsEnabled) {
            theme.getDeathSound()?.let { sound ->
                player.playSound(player.location, sound, 1.0f, 1.0f)
            }
        }

        // Show particles if enabled
        if (settings.themeParticlesEnabled) {
            theme.getDeathParticle()?.let { particle ->
                player.world.spawnParticle(particle, player.location, 30, 0.5, 1.0, 0.5)
            }
        }

        // Build context for kick message
        val context =
            BanContext(
                playerName = player.name,
                duration = TimeUtil.formatDuration(duration),
                offenseLevel = 0,
                deathCause = deathCause,
                returnTime = TimeUtil.formatInstant(ban.endTime),
                isSharedMode = true,
                poolLives = pool?.lives ?: 0,
                poolMax = pool?.maxLives ?: 0,
            )

        scheduleKick(
            player.uniqueId,
            ban,
            messages.editedSharedLivesKickMessage(duration, context.returnTime)
                ?: ColorUtil.component(theme.getKickMessage(context)),
        )

        plugin.logger.info("Banned ${player.name} for ${TimeUtil.formatDuration(duration)} (shared pool empty)")
        banned(player, ban)
        return ban
    }

    /**
     * Fires [DeathBanPreBanEvent] for a ban of [computed] length. Returns the length a
     * listener left it at, or null when one cancelled the ban.
     */
    private fun approve(
        player: Player,
        deathCause: String,
        damageType: String?,
        offenseLevel: Int,
        poolId: String?,
        computed: Duration,
    ): Duration? {
        val event = DeathBanPreBanEvent(player, deathCause, damageType, offenseLevel, poolId, computed)
        plugin.events.call(event)
        if (event.isCancelled) {
            plugin.logger.info("A plugin cancelled the death ban of ${player.name}")
            return null
        }
        return event.duration
    }

    /** After a ban is saved: Discord, the expiry watch, and [DeathBanBanEvent]. */
    private fun banned(
        player: Player,
        ban: BanRecord,
    ) {
        plugin.webhook.banned(player.uniqueId, player.name, ban)
        plugin.expiries.watch(player.uniqueId, ban)
        plugin.events.call(DeathBanBanEvent(player, BanView(ban)))
    }

    private fun scheduleKick(
        playerId: UUID,
        ban: BanRecord,
        message: Component,
    ) {
        Bukkit.getScheduler().runTaskLater(
            plugin,
            Runnable {
                val online = Bukkit.getPlayer(playerId) ?: return@Runnable
                val current = dataManager.get(playerId) ?: return@Runnable
                if (current.currentBan == ban && current.isBanned()) {
                    online.kick(message, PlayerKickEvent.Cause.PLUGIN)
                }
            },
            60L,
        )
    }

    fun pardon(
        uuid: UUID,
        actor: String? = null,
        playerName: String? = null,
    ): Boolean {
        val data = dataManager.get(uuid) ?: return false
        if (!data.isBanned()) return false
        val ban = data.currentBan ?: return false

        val committed =
            data.snapshot().also {
                it.recordHistory("PARDONED", actor = actor)
                it.currentBan = null
            }

        // If player is offline, mark for notification on join
        val player = Bukkit.getPlayer(uuid)
        if (player == null) {
            committed.pendingPardon = true
        }

        dataManager.save(committed)
        plugin.webhook.pardoned(uuid, playerName ?: uuid.toString(), actor ?: "an admin")
        plugin.events.call(DeathBanPardonEvent(uuid, playerName, actor, BanView(ban)))
        return true
    }

    fun reset(
        uuid: UUID,
        actor: String? = null,
    ): Boolean {
        val data = dataManager.get(uuid) ?: return false

        val committed = data.snapshot()
        committed.clearExpiredBan()
        committed.recordHistory("RESET", actor = actor)
        committed.offenseLevel = 0
        committed.deaths.clear()
        committed.currentBan = null
        committed.lastDeathTime = null
        committed.pendingPardon = false

        dataManager.save(committed)
        return true
    }

    fun getActiveBans(): List<UUID> = dataManager.getActiveBans()

    fun getTotalBansIssued(): Int = totalBansIssued.get()
}
