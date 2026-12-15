package dev.coughlin.deathban.manager

import dev.coughlin.deathban.data.SharedLivesPool
import dev.coughlin.deathban.webhook.WebhookNotifier
import java.util.UUID

/**
 * Adds one life to [playerId]'s pool, credited to them, and posts it to Discord.
 * `/deathban lives add` and [dev.coughlin.deathban.api.DeathBanApi.addLife] both come
 * here. Returns the pool after the change, or null when it was full.
 */
fun SharedLivesManager.addLifeFrom(
    playerId: UUID,
    playerName: String,
    webhook: WebhookNotifier,
): SharedLivesPool? {
    if (!addLife(playerId)) return null
    val pool = getPoolForPlayer(playerId) ?: getGlobalPool()
    webhook.lifeAdded(playerName, pool.id, pool.lives, pool.maxLives)
    return pool
}
