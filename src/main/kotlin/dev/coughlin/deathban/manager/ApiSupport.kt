package dev.coughlin.deathban.manager

import dev.coughlin.deathban.api.BanInfo
import dev.coughlin.deathban.api.HistoryAction
import dev.coughlin.deathban.api.HistoryEntry
import dev.coughlin.deathban.api.PoolInfo
import dev.coughlin.deathban.data.BanRecord
import dev.coughlin.deathban.data.HistoryRecord
import dev.coughlin.deathban.data.SharedLivesPool
import org.bukkit.Server
import org.bukkit.event.Event
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** Fires DeathBan Pro's API events (`dev.coughlin.deathban.api`). */
fun interface EventCaller {
    /** Runs every listener for [event] before returning. */
    fun call(event: Event)

    companion object {
        /** No listeners: for managers built without a server, as in tests. */
        val NONE = EventCaller { }

        /**
         * Bukkit's own dispatch, on the server thread only. Paper logs and swallows a
         * listener's exception, so a broken listener cannot stop a ban or a pardon.
         */
        fun bukkit(server: () -> Server) =
            EventCaller { event ->
                val current = server()
                check(current.isPrimaryThread) { "${event.eventName} must be fired on the server thread" }
                current.pluginManager.callEvent(event)
            }
    }
}

/** A [BanRecord] as the API shows it. */
internal class BanView(
    private val record: BanRecord,
) : BanInfo {
    override val start: Instant get() = record.startTime
    override val end: Instant get() = record.endTime
    override val duration: Duration get() = Duration.between(record.startTime, record.endTime)
    override val offenseLevel: Int get() = record.offenseLevel
    override val cause: String get() = record.deathCause
    override val damageType: String? get() = record.damageType
    override val poolId: String? get() = record.poolId

    override fun equals(other: Any?): Boolean = other is BanView && other.record == record

    override fun hashCode(): Int = record.hashCode()

    override fun toString(): String = "BanInfo(start=$start, end=$end, offenseLevel=$offenseLevel, cause=$cause, poolId=$poolId)"
}

/** A [HistoryRecord] as the API shows it. */
internal class HistoryView(
    override val time: Instant,
    override val action: HistoryAction,
    override val ban: BanInfo?,
    override val actor: String?,
) : HistoryEntry {
    override fun toString(): String = "HistoryEntry(time=$time, action=$action, ban=$ban, actor=$actor)"

    companion object {
        /** Null for an action the API does not know; the plugin writes only the four. */
        fun of(record: HistoryRecord): HistoryView? {
            val action = HistoryAction.entries.firstOrNull { it.name == record.action } ?: return null
            return HistoryView(record.timestamp, action, record.ban?.let(::BanView), record.actor)
        }
    }
}

/** A copy of a [SharedLivesPool] as the API shows it. */
internal class PoolView(
    override val id: String,
    override val lives: Int,
    override val maxLives: Int,
    override val members: Set<UUID>,
) : PoolInfo {
    override val isGlobal: Boolean get() = id == SharedLivesPool.GLOBAL_POOL_ID

    override fun toString(): String = "PoolInfo(id=$id, lives=$lives, maxLives=$maxLives, members=${members.size})"

    companion object {
        fun of(pool: SharedLivesPool) = PoolView(pool.id, pool.lives, pool.maxLives, pool.members.toSet())
    }
}
