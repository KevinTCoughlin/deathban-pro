package dev.coughlin.deathban.api

import org.bukkit.OfflinePlayer
import org.jetbrains.annotations.ApiStatus
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * DeathBan Pro's API for other plugins. Get it from Bukkit's services manager once
 * DeathBan Pro is enabled (declare `depend: [DeathBanPro]` or `softdepend` in plugin.yml):
 *
 * ```java
 * DeathBanApi api = Bukkit.getServicesManager().load(DeathBanApi.class);
 * ```
 *
 * The same instance stays registered across `/deathban reload` and always reads the
 * current configuration. It is unregistered when DeathBan Pro is disabled.
 *
 * Every method must be called on the server thread and throws [IllegalStateException]
 * from any other thread. Queries for a player who is not cached read their file.
 * Returned objects are snapshots: they do not change when the plugin's state does.
 *
 * Experimental: names and behaviour can change in a minor release while
 * [API_VERSION] is below 2. Check [apiVersion] at runtime against the
 * [API_VERSION] you compiled with.
 */
@ApiStatus.Experimental
interface DeathBanApi {
    /** The running plugin's API version. Compare it with [API_VERSION] from compile time. */
    val apiVersion: Int

    /** The configured mode: per-player offenses, or shared pools of lives. */
    val mode: DeathBanMode

    /** True while [playerId] has a death ban that has not ended. */
    fun isBanned(playerId: UUID): Boolean

    /** [playerId]'s death ban while it lasts, or null when they are not banned. */
    fun getActiveBan(playerId: UUID): BanInfo?

    /** When [playerId]'s death ban ends, or null when they are not banned. */
    fun getBanEnd(playerId: UUID): Instant?

    /**
     * [playerId]'s stored offense level, 0 for none. In individual mode each ban raises it
     * by one, and the next ban's length comes from it. An `offense-reset` clean period
     * that has passed is applied at the player's next death, as PlaceholderAPI's
     * `%deathban_offense_level%` shows it. Shared-mode bans do not change it.
     */
    fun getOffenseLevel(playerId: UUID): Int

    /**
     * [playerId]'s ban history, newest first: at most the latest 100 bans, expiries,
     * pardons and resets, as `/deathban history` shows them. An ended ban is in it as
     * [HistoryAction.EXPIRED] once the plugin has recorded that (on login, a history
     * lookup, or the next ban or reset).
     */
    fun getHistory(playerId: UUID): List<HistoryEntry>

    /**
     * The shared pool [playerId]'s deaths take lives from: their team's, or the global
     * pool. Null in individual mode.
     */
    fun getPool(playerId: UUID): PoolInfo?

    /**
     * How long [player]'s new-player grace period has left, or null when it is off or
     * over. Deaths in it do not count. It runs from the server's first-played time.
     */
    fun getGraceRemaining(player: OfflinePlayer): Duration?

    /**
     * Ends [playerId]'s death ban, as `/deathban pardon` does: the pardon is recorded in
     * their history under [actor], posted to the Discord webhook, and a
     * [DeathBanPardonEvent] is fired. An offline player is told when they next join.
     * Returns false when they are not banned. The caller checks permissions.
     */
    fun pardon(
        playerId: UUID,
        actor: String,
    ): Boolean

    /**
     * Adds one life to [playerId]'s pool, credited to them, as `/deathban lives add` does
     * for that player: posted to the Discord webhook, and a [DeathBanPoolChangeEvent] is
     * fired. Returns false in individual mode or when the pool is full. The caller checks
     * permissions; `deathban.lives.add` is not checked here.
     */
    fun addLife(playerId: UUID): Boolean

    /** Holds [API_VERSION]. */
    companion object {
        /**
         * The API version this was compiled with. Raised when the API changes; a plugin
         * built against an older version should check [apiVersion] before using newer
         * methods.
         */
        const val API_VERSION: Int = 1
    }
}

/** DeathBan Pro's `mode` in config.yml. */
@ApiStatus.Experimental
enum class DeathBanMode {
    /** Each player has an offense level and a rolling window of deaths. */
    INDIVIDUAL,

    /** Players share pools of lives; a death with the pool empty bans. */
    SHARED,
}

/** A death ban. */
@ApiStatus.Experimental
interface BanInfo {
    /** When the ban started. */
    val start: Instant

    /** When the ban ends. */
    val end: Instant

    /** The ban's length, from [start] to [end]. */
    val duration: Duration

    /** The offense level the ban was for; 0 for a shared-pool ban. */
    val offenseLevel: Int

    /**
     * The recorded cause, Bukkit's damage cause name (`FALL`, `VOID`, `ENTITY_ATTACK`),
     * as in `/deathban history`. `UNKNOWN` when none was known.
     */
    val cause: String

    /** The Minecraft damage type (`minecraft:fall`), or null for bans recorded before it was stored. */
    val damageType: String?

    /** The shared pool that was empty, for a shared-mode ban; null in individual mode. */
    val poolId: String?
}

/** What happened in one [HistoryEntry]. */
@ApiStatus.Experimental
enum class HistoryAction {
    /** A death ban started. */
    BANNED,

    /** A death ban ended on its own. */
    EXPIRED,

    /** An admin or plugin ended a death ban early. */
    PARDONED,

    /** An admin reset the player's offense data, ending any ban. */
    RESET,
}

/** One event in a player's ban history. */
@ApiStatus.Experimental
interface HistoryEntry {
    /** When it happened. For [HistoryAction.EXPIRED], the ban's end. */
    val time: Instant

    /** What happened. */
    val action: HistoryAction

    /** The ban it concerns, or null for a reset with no ban. */
    val ban: BanInfo?

    /** Who pardoned or reset, when known. */
    val actor: String?
}

/** A shared pool of lives, as it was when it was read. */
@ApiStatus.Experimental
interface PoolInfo {
    /** `global`, or a team name. */
    val id: String

    /** Lives left to spend. A death with none left bans. */
    val lives: Int

    /** The most lives the pool can hold. */
    val maxLives: Int

    /** The players in the pool. Players in no team draw from `global` without being listed. */
    val members: Set<UUID>

    /** True for the server-wide pool. */
    val isGlobal: Boolean
}
