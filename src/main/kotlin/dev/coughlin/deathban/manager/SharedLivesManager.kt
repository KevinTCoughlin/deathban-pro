package dev.coughlin.deathban.manager

import dev.coughlin.deathban.api.DeathBanPoolChangeEvent
import dev.coughlin.deathban.api.PoolChangeReason
import dev.coughlin.deathban.data.AtomicFileWriter
import dev.coughlin.deathban.data.SharedLivesPool
import dev.coughlin.deathban.data.YamlFiles
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.plugin.Plugin
import java.io.File
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import java.util.logging.Logger

class SharedLivesManager(
    private val dataFolder: File,
    private val logger: Logger,
    private val defaultLives: Int,
    private val maxLives: Int,
    private val plugin: Plugin? = null,
    private val events: EventCaller = EventCaller.NONE,
) {
    private val poolsFile = File(dataFolder, "shared-lives.yml")
    private val pools = mutableMapOf<String, SharedLivesPool>()
    private val saveRevision = AtomicLong()
    private val saveLock = Any()

    @Volatile private var dirty = false

    init {
        load()
    }

    fun getGlobalPool(): SharedLivesPool = getOrCreatePool(SharedLivesPool.GLOBAL_POOL_ID)

    fun getOrCreatePool(id: String): SharedLivesPool {
        pools[id]?.let { return it }
        require(id == SharedLivesPool.GLOBAL_POOL_ID || isValidTeamId(id)) { "Invalid pool ID: $id" }
        val pool = SharedLivesPool(id = id, lives = defaultLives, maxLives = maxLives)
        return commit {
            pools[id] = pool
            pool
        }
    }

    fun getPool(id: String): SharedLivesPool? = pools[id]

    fun getPoolForPlayer(uuid: UUID): SharedLivesPool? {
        // First check team pools
        pools.values.find { it.id != SharedLivesPool.GLOBAL_POOL_ID && it.isMember(uuid) }?.let {
            return it
        }
        // Fall back to global pool if player is a member
        val global = pools[SharedLivesPool.GLOBAL_POOL_ID]
        if (global?.isMember(uuid) == true) return global
        return null
    }

    fun consumeLife(uuid: UUID): Boolean {
        val pool = getPoolForPlayer(uuid) ?: getGlobalPool()
        if (pool.isEmpty()) return false
        val before = pool.lives
        commit {
            pool.removeLife()
        }
        logger.info("Life consumed from pool '${pool.id}'. Remaining: ${pool.lives}/${pool.maxLives}")
        changed(pool, before, PoolChangeReason.DEATH, uuid)
        return true
    }

    fun addLife(
        uuid: UUID,
        poolId: String? = null,
    ): Boolean {
        val pool = poolId?.let { getOrCreatePool(it) } ?: getPoolForPlayer(uuid) ?: getGlobalPool()
        if (pool.isFull()) return false
        val before = pool.lives
        commit {
            pool.addLife(uuid)
        }
        logger.info("Life added to pool '${pool.id}' by $uuid. Total: ${pool.lives}/${pool.maxLives}")
        changed(pool, before, PoolChangeReason.ADD, uuid)
        return true
    }

    fun joinPool(
        uuid: UUID,
        poolId: String,
    ): Boolean {
        val pool = getOrCreatePool(poolId)
        return commit {
            pools.values.forEach { it.removeMember(uuid) }
            pool.addMember(uuid)
        }
    }

    fun leavePool(uuid: UUID): Boolean {
        if (pools.values.none { it.isMember(uuid) }) return false
        return commit {
            pools.values.forEach { it.removeMember(uuid) }
            true
        }
    }

    fun createTeamPool(
        id: String,
        creator: UUID,
    ): SharedLivesPool? {
        if (!isValidTeamId(id)) return null
        if (pools.containsKey(id)) return null

        return commit {
            pools.values.forEach { it.removeMember(creator) }
            val pool = SharedLivesPool(id = id, lives = defaultLives, maxLives = maxLives)
            pool.addMember(creator)
            pools[id] = pool
            pool
        }
    }

    fun deletePool(id: String): Boolean {
        if (id == SharedLivesPool.GLOBAL_POOL_ID) return false
        if (!pools.containsKey(id)) return false
        return commit { pools.remove(id) != null }
    }

    fun setLives(
        poolId: String,
        amount: Int,
    ) {
        val pool = getOrCreatePool(poolId)
        val before = pool.lives
        commit {
            pool.lives = amount.coerceIn(0, pool.maxLives)
            pool.lastModified = Instant.now()
        }
        logger.info("Pool '${pool.id}' lives set to ${pool.lives}/${pool.maxLives}")
        if (pool.lives != before) changed(pool, before, PoolChangeReason.SET, null)
    }

    /** Fires [DeathBanPoolChangeEvent] once [pool]'s change is saved. */
    private fun changed(
        pool: SharedLivesPool,
        before: Int,
        reason: PoolChangeReason,
        playerId: UUID?,
    ) {
        events.call(DeathBanPoolChangeEvent(PoolView.of(pool), before, reason, playerId))
    }

    fun getAllPools(): List<SharedLivesPool> = pools.values.toList()

    private fun <T> commit(change: () -> T): T {
        val before = pools.toMap()
        val snapshots = snapshotPools()
        try {
            val result = change()
            save()
            return result
        } catch (e: Exception) {
            pools.clear()
            pools.putAll(before)
            snapshots.forEach { snapshot ->
                val pool = pools.getValue(snapshot.id)
                pool.lives = snapshot.lives
                pool.maxLives = snapshot.maxLives
                pool.members.clear()
                pool.members.addAll(snapshot.members)
                pool.contributions.clear()
                pool.contributions.putAll(snapshot.contributions)
                pool.lastModified = snapshot.lastModified
            }
            throw e
        }
    }

    /**
     * Schedule an async write. The in-memory state is always authoritative;
     * this just persists a snapshot to disk off the main thread.
     */
    fun saveAsync() {
        dirty = true
        val revision = saveRevision.incrementAndGet()

        // Snapshot all pool data on the calling thread for thread safety
        val snapshot = snapshotPools()

        plugin?.let { p ->
            p.server.scheduler.runTaskAsynchronously(
                p,
                Runnable {
                    try {
                        persistSnapshot(revision, snapshot)
                    } catch (e: Exception) {
                        logger.severe("Failed to async-save shared lives: ${e.message}")
                    }
                },
            )
        } ?: run {
            persistSnapshot(revision, snapshot)
        }
    }

    /**
     * Synchronous flush — call from onDisable() to guarantee persistence.
     */
    fun saveAll() {
        if (dirty) {
            val revision = saveRevision.incrementAndGet()
            persistSnapshot(revision, snapshotPools())
            logger.info("Flushed shared lives pools to disk")
        }
    }

    fun save() {
        val revision = saveRevision.incrementAndGet()
        persistSnapshot(revision, snapshotPools())
    }

    private fun persistSnapshot(
        revision: Long,
        snapshot: List<PoolSnapshot>,
    ) {
        synchronized(saveLock) {
            if (saveRevision.get() != revision) return
            writeToDisk(snapshot)
            if (saveRevision.get() == revision) {
                dirty = false
            }
        }
    }

    /**
     * Captures an immutable snapshot of all pool data safe for off-thread serialization.
     */
    private fun snapshotPools(): List<PoolSnapshot> =
        pools.map { (id, pool) ->
            PoolSnapshot(
                id = id,
                lives = pool.lives,
                maxLives = pool.maxLives,
                members = pool.members.toList(),
                lastModified = pool.lastModified,
                contributions = pool.contributions.toMap(),
            )
        }

    private data class PoolSnapshot(
        val id: String,
        val lives: Int,
        val maxLives: Int,
        val members: List<UUID>,
        val lastModified: Instant,
        val contributions: Map<UUID, Int>,
    )

    private fun writeToDisk(snapshot: List<PoolSnapshot>) {
        val config = YamlConfiguration()

        snapshot.forEach { pool ->
            config.set("${pool.id}.lives", pool.lives)
            config.set("${pool.id}.max-lives", pool.maxLives)
            config.set("${pool.id}.members", pool.members.map { it.toString() })
            config.set("${pool.id}.last-modified", pool.lastModified.toString())

            val contribs =
                pool.contributions.map { (uuid, count) ->
                    mapOf("uuid" to uuid.toString(), "count" to count)
                }
            config.set("${pool.id}.contributions", contribs)
        }

        AtomicFileWriter.write(poolsFile, config.saveToString())
    }

    private fun load() {
        val config = if (poolsFile.exists()) YamlFiles.read(poolsFile, logger) else null
        if (config == null) {
            // Create default global pool
            pools[SharedLivesPool.GLOBAL_POOL_ID] =
                SharedLivesPool(
                    id = SharedLivesPool.GLOBAL_POOL_ID,
                    lives = defaultLives,
                    maxLives = maxLives,
                )
            save()
            return
        }

        config.getKeys(false).forEach { id ->
            // The configured maximum, not the one saved with the pool: it is
            // saved for reference only, and a changed max-lives must apply.
            val pool =
                SharedLivesPool(
                    id = id,
                    lives = config.getInt("$id.lives", defaultLives).coerceIn(0, maxOf(maxLives, 0)),
                    maxLives = maxLives,
                )

            config.getStringList("$id.members").forEach { uuidStr ->
                runCatching { UUID.fromString(uuidStr) }.getOrNull()?.let {
                    pool.members.add(it)
                }
            }

            config.getString("$id.last-modified")?.let {
                runCatching { Instant.parse(it) }.getOrNull()?.let { instant ->
                    pool.lastModified = instant
                }
            }

            val contribs = config.getMapList("$id.contributions")
            contribs.forEach { contrib ->
                val uuid =
                    (contrib["uuid"] as? String)?.let {
                        runCatching { UUID.fromString(it) }.getOrNull()
                    }
                val count = (contrib["count"] as? Number)?.toInt() ?: 0
                if (uuid != null) {
                    pool.contributions[uuid] = count
                }
            }

            pools[id] = pool
        }

        logger.info("Loaded ${pools.size} shared lives pool(s)")
    }

    fun reload() {
        saveAll()
        pools.clear()
        load()
    }

    companion object {
        private val TEAM_ID_PATTERN = Regex("[a-z0-9_-]{1,32}")

        fun isValidTeamId(id: String): Boolean = id != SharedLivesPool.GLOBAL_POOL_ID && TEAM_ID_PATTERN.matches(id)
    }
}
