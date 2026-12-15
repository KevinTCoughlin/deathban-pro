package dev.coughlin.deathban.manager

import dev.coughlin.deathban.DeathBanPlugin
import dev.coughlin.deathban.api.BanInfo
import dev.coughlin.deathban.api.DeathBanApi
import dev.coughlin.deathban.api.DeathBanMode
import dev.coughlin.deathban.api.HistoryEntry
import dev.coughlin.deathban.api.PoolInfo
import dev.coughlin.deathban.config.BanMode
import org.bukkit.OfflinePlayer
import org.bukkit.plugin.ServicePriority
import org.bukkit.plugin.ServicesManager
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * [DeathBanApi], registered with Bukkit's services manager. It reads the plugin's
 * managers on each call, so it stays valid across `/deathban reload`, which rebuilds them.
 * Actions go through the same manager calls as the commands, so history, the Discord
 * webhook and events stay the same whichever way a pardon or life comes in.
 */
class DeathBanService(
    private val plugin: DeathBanPlugin,
) : DeathBanApi {
    override val apiVersion: Int get() = DeathBanApi.API_VERSION

    override val mode: DeathBanMode
        get() =
            onServerThread {
                when (plugin.settings.mode) {
                    BanMode.INDIVIDUAL -> DeathBanMode.INDIVIDUAL
                    BanMode.SHARED -> DeathBanMode.SHARED
                }
            }

    override fun isBanned(playerId: UUID): Boolean = getActiveBan(playerId) != null

    override fun getActiveBan(playerId: UUID): BanInfo? =
        onServerThread {
            plugin.dataManager
                .get(playerId)
                ?.takeIf { it.isBanned() }
                ?.currentBan
                ?.let(::BanView)
        }

    override fun getBanEnd(playerId: UUID): Instant? = getActiveBan(playerId)?.end

    override fun getOffenseLevel(playerId: UUID): Int = onServerThread { plugin.dataManager.get(playerId)?.offenseLevel ?: 0 }

    override fun getHistory(playerId: UUID): List<HistoryEntry> =
        onServerThread {
            plugin.dataManager
                .get(playerId)
                ?.history
                ?.asReversed()
                ?.mapNotNull(HistoryView::of)
                .orEmpty()
        }

    override fun getPool(playerId: UUID): PoolInfo? =
        onServerThread {
            val manager = plugin.sharedLivesManager ?: return@onServerThread null
            // The pool a death takes a life from, as SharedLivesManager.consumeLife picks it.
            PoolView.of(manager.getPoolForPlayer(playerId) ?: manager.getGlobalPool())
        }

    override fun getGraceRemaining(player: OfflinePlayer): Duration? = onServerThread { plugin.settings.graceRemaining(player.firstPlayed) }

    override fun pardon(
        playerId: UUID,
        actor: String,
    ): Boolean =
        onServerThread {
            plugin.banManager.pardon(playerId, actor, plugin.server.getOfflinePlayer(playerId).name)
        }

    override fun addLife(playerId: UUID): Boolean =
        onServerThread {
            val manager = plugin.sharedLivesManager ?: return@onServerThread false
            val name = plugin.server.getOfflinePlayer(playerId).name ?: playerId.toString()
            manager.addLifeFrom(playerId, name, plugin.webhook) != null
        }

    private inline fun <T> onServerThread(action: () -> T): T {
        check(plugin.server.isPrimaryThread) { "DeathBanApi must be called on the server thread" }
        return action()
    }

    companion object {
        /**
         * Registers the API for [plugin] with [services]. Bukkit unregisters it when the
         * plugin is disabled; onDisable also does so itself.
         */
        fun register(
            services: ServicesManager,
            plugin: DeathBanPlugin,
        ): DeathBanService = DeathBanService(plugin).also { services.register(DeathBanApi::class.java, it, plugin, ServicePriority.Normal) }
    }
}
