package dev.coughlin.deathban.api

import org.bukkit.entity.Player
import org.bukkit.event.Cancellable
import org.bukkit.event.Event
import org.bukkit.event.HandlerList
import org.bukkit.event.player.PlayerEvent
import org.jetbrains.annotations.ApiStatus
import java.time.Duration
import java.util.UUID

/*
 * DeathBan Pro's events. All are fired on the server thread, after the plugin's own
 * checks. Only DeathBan Pro constructs them.
 */

/**
 * Fired when a death is about to ban [getPlayer], before anything about the ban is saved.
 *
 * It fires only for a death that bans: never for a player with the bypass permission, in
 * a disabled world, in the new-player grace period, already banned, dying of a cause
 * whose `death-causes` rule is `ignore`, or (shared mode) whose pool still had a life.
 *
 * Cancelling it means the death bans no one and is no offense:
 * - **Individual mode:** the offense level is not raised. The death itself is still
 *   recorded: it stays in the rolling window and restarts the `offense-reset` clean
 *   period, like a death below `max-deaths`. The player's next counted death therefore
 *   reaches the threshold again and fires this event again, at the same offense level.
 * - **Shared mode:** the pool is already empty and stays so. Nothing is recorded.
 * - No BANNED history entry, Discord post, title, kick, or [DeathBanBanEvent].
 *
 * Otherwise the ban lasts [duration], which a listener may change. It starts as
 * [computedDuration]: the `ban-durations` length for [offenseLevel] (or `empty-pool-ban`),
 * after any `death-causes` multiplier or fixed length. The ban's title, kick, history and
 * Discord post all show the final duration.
 */
@ApiStatus.Experimental
class DeathBanPreBanEvent
    @ApiStatus.Internal
    constructor(
        player: Player,
        /** The recorded cause: Bukkit's damage cause name, such as `FALL`. */
        val cause: String,
        /** The Minecraft damage type, such as `minecraft:fall`, when known. */
        val damageType: String?,
        /** The offense level the ban is for (already raised for it); 0 in shared mode. */
        val offenseLevel: Int,
        /** The empty shared pool, in shared mode; null in individual mode. */
        val poolId: String?,
        /** The length DeathBan Pro worked out, before any listener changed it. */
        val computedDuration: Duration,
    ) : PlayerEvent(player),
        Cancellable {
        private var cancelled = false

        /**
         * How long the ban lasts. Must be at least [MIN_DURATION] and at most
         * [MAX_DURATION]; anything else throws [IllegalArgumentException].
         */
        var duration: Duration = computedDuration
            set(value) {
                require(value >= MIN_DURATION && value <= MAX_DURATION) {
                    "A death ban must last from $MIN_DURATION to $MAX_DURATION, not $value"
                }
                field = value
            }

        /** True for a shared-mode ban, which has a [poolId]. */
        val isShared: Boolean get() = poolId != null

        /** True when a listener cancelled the ban. */
        override fun isCancelled(): Boolean = cancelled

        /** Cancels the ban, or restores it. See the class description for what a cancel means. */
        override fun setCancelled(cancel: Boolean) {
            cancelled = cancel
        }

        /** Bukkit's handler list. */
        override fun getHandlers(): HandlerList = HANDLERS

        /** Bukkit's handler list and the duration bounds. */
        companion object {
            private val HANDLERS = HandlerList()

            /** The shortest ban a listener may set: one second. */
            @JvmField
            val MIN_DURATION: Duration = Duration.ofSeconds(1)

            /** The longest ban a listener may set, the same bound as config.yml durations. */
            @JvmField
            val MAX_DURATION: Duration = Duration.ofDays(36_524_250)

            /** Bukkit's handler list. */
            @JvmStatic
            fun getHandlerList(): HandlerList = HANDLERS
        }
    }

/**
 * Fired after [getPlayer] was death-banned: the ban is saved, in their history and posted
 * to Discord. The kick follows about three seconds later. Not cancellable; use
 * [DeathBanPreBanEvent], or [DeathBanApi.pardon] to end it.
 */
@ApiStatus.Experimental
class DeathBanBanEvent
    @ApiStatus.Internal
    constructor(
        player: Player,
        /** The ban that was applied. */
        val ban: BanInfo,
    ) : PlayerEvent(player) {
        /** Bukkit's handler list. */
        override fun getHandlers(): HandlerList = HANDLERS

        /** Bukkit's handler list. */
        companion object {
            private val HANDLERS = HandlerList()

            /** Bukkit's handler list. */
            @JvmStatic
            fun getHandlerList(): HandlerList = HANDLERS
        }
    }

/**
 * Fired after a death ban was pardoned, by `/deathban pardon` or [DeathBanApi.pardon]: the
 * pardon is saved, in the player's history and posted to Discord. The player may be offline.
 * `/deathban reset` fires no event.
 */
@ApiStatus.Experimental
class DeathBanPardonEvent
    @ApiStatus.Internal
    constructor(
        /** The pardoned player. */
        val playerId: UUID,
        /** Their name, when known. */
        val playerName: String?,
        /** Who pardoned them, as given to the command or the API; null when not given. */
        val actor: String?,
        /** The ban that was ended. */
        val ban: BanInfo,
    ) : Event() {
        /** Bukkit's handler list. */
        override fun getHandlers(): HandlerList = HANDLERS

        /** Bukkit's handler list. */
        companion object {
            private val HANDLERS = HandlerList()

            /** Bukkit's handler list. */
            @JvmStatic
            fun getHandlerList(): HandlerList = HANDLERS
        }
    }

/**
 * Fired when a death ban has ended on its own, within about ten seconds of its end, while
 * the server is running. Not fired for a pardoned or reset ban, or for a ban that ended
 * while the server was off. The player may be offline.
 */
@ApiStatus.Experimental
class DeathBanExpireEvent
    @ApiStatus.Internal
    constructor(
        /** The player whose ban ended. */
        val playerId: UUID,
        /** The ban that ended. */
        val ban: BanInfo,
    ) : Event() {
        /** Bukkit's handler list. */
        override fun getHandlers(): HandlerList = HANDLERS

        /** Bukkit's handler list. */
        companion object {
            private val HANDLERS = HandlerList()

            /** Bukkit's handler list. */
            @JvmStatic
            fun getHandlerList(): HandlerList = HANDLERS
        }
    }

/** Why a shared pool's lives changed. */
@ApiStatus.Experimental
enum class PoolChangeReason {
    /** A member died and the death took a life. */
    DEATH,

    /** A life was added, by `/deathban lives add` or [DeathBanApi.addLife]. */
    ADD,

    /** An admin set the pool's lives with `/deathban lives set`. */
    SET,
}

/**
 * Fired after a shared pool's lives changed and were saved. Not fired when nothing
 * changed (a full pool, or `lives set` to the same number), or for a new team's pool.
 */
@ApiStatus.Experimental
class DeathBanPoolChangeEvent
    @ApiStatus.Internal
    constructor(
        /** The pool after the change. */
        val pool: PoolInfo,
        /** Its lives before the change. */
        val previousLives: Int,
        /** What changed it. */
        val reason: PoolChangeReason,
        /** The player who died or added the life; null for [PoolChangeReason.SET]. */
        val playerId: UUID?,
    ) : Event() {
        /** Bukkit's handler list. */
        override fun getHandlers(): HandlerList = HANDLERS

        /** Bukkit's handler list. */
        companion object {
            private val HANDLERS = HandlerList()

            /** Bukkit's handler list. */
            @JvmStatic
            fun getHandlerList(): HandlerList = HANDLERS
        }
    }
