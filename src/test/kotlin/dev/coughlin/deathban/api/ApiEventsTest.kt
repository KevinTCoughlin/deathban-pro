package dev.coughlin.deathban.api

import dev.coughlin.deathban.manager.EventCaller
import dev.coughlin.deathban.manager.addLifeFrom
import dev.coughlin.deathban.testutils.ApiHarness
import dev.coughlin.deathban.testutils.TestEvents
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import net.kyori.adventure.title.Title
import org.bukkit.Server
import org.bukkit.event.EventPriority
import org.bukkit.event.entity.EntityDamageEvent
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Each API event through the real listener and managers, with Bukkit's dispatch rules. */
class ApiEventsTest {
    @TempDir
    lateinit var tempDir: File

    private val harnesses = mutableListOf<ApiHarness>()

    private fun harness(
        yaml: String = "rolling-window:\n  max-deaths: 1\n",
        lives: Int = 10,
    ) = ApiHarness(File(tempDir, "h${harnesses.size}"), yaml, lives).also { harnesses += it }

    private fun shared(lives: Int) = harness("mode: shared\nshared-lives:\n  default-lives: $lives\n  empty-pool-ban: 2h\n", lives)

    @AfterEach
    fun tearDown() {
        harnesses.forEach { it.close() }
    }

    @Test
    fun `a ban fires PreBan before anything is saved, then Ban once it is saved and posted`() {
        val h = harness()
        val steve = h.player("Steve")
        val seen = mutableListOf<String>()
        h.events.listen<DeathBanPreBanEvent> { event ->
            val disk = h.onDisk(steve.uniqueId)
            seen += "pre: saved ban=${disk?.currentBan != null}, history=${disk?.history?.size ?: 0}"
            verify(exactly = 0) { h.webhook.banned(any(), any(), any()) }
            assertSame(steve, event.player)
            assertEquals("FALL", event.cause)
            assertEquals("minecraft:fall", event.damageType)
            assertEquals(1, event.offenseLevel)
            assertNull(event.poolId)
            assertFalse(event.isShared)
            assertEquals(Duration.ofHours(1), event.computedDuration)
            assertEquals(Duration.ofHours(1), event.duration)
        }
        h.events.listen<DeathBanBanEvent> { event ->
            val disk = h.onDisk(steve.uniqueId)!!
            seen += "ban: saved ban=${disk.currentBan != null}, history=${disk.history.map { it.action }}"
            val id = steve.uniqueId
            verify(exactly = 1) { h.webhook.banned(id, "Steve", disk.currentBan!!) }
            assertEquals(disk.currentBan!!.endTime, event.ban.end)
            assertEquals(Duration.ofHours(1), event.ban.duration)
            assertEquals(1, event.ban.offenseLevel)
            assertEquals("FALL", event.ban.cause)
            assertEquals("minecraft:fall", event.ban.damageType)
            assertNull(event.ban.poolId)
            assertTrue(h.kicks.size == 1, "the kick is scheduled before the event")
        }

        h.die(steve)

        assertEquals(listOf("pre: saved ban=false, history=0", "ban: saved ban=true, history=[BANNED]"), seen)
        assertEquals(listOf(DeathBanPreBanEvent::class, DeathBanBanEvent::class), h.events.fired.map { it::class })
    }

    @Test
    fun `cancelling in individual mode bans no one and is no offense, and the death is kept`() {
        val h = harness("rolling-window:\n  max-deaths: 2\n")
        val steve = h.player("Steve")
        var cancel = true
        val levels = mutableListOf<Int>()
        h.events.listen<DeathBanPreBanEvent> {
            levels += it.offenseLevel
            it.isCancelled = cancel
        }

        h.die(steve)
        assertTrue(h.events.fired.isEmpty(), "one death of two fires nothing")
        h.die(steve)
        var disk = h.onDisk(steve.uniqueId)!!
        assertEquals(0, disk.offenseLevel)
        assertNull(disk.currentBan)
        assertEquals(2, disk.deaths.size, "both deaths stay in the window")
        assertNotNull(disk.lastDeathTime)
        assertTrue(disk.history.isEmpty())
        verify(exactly = 0) { h.webhook.banned(any(), any(), any()) }
        verify(exactly = 0) { steve.showTitle(any<Title>()) }
        assertTrue(h.kicks.isEmpty())
        assertTrue(h.events.firedOf<DeathBanBanEvent>().isEmpty())

        // The next death is at the threshold again, at the same offense level.
        h.die(steve)
        assertEquals(3, h.onDisk(steve.uniqueId)!!.deaths.size)

        cancel = false
        h.die(steve)
        disk = h.onDisk(steve.uniqueId)!!
        assertEquals(1, disk.offenseLevel)
        assertNotNull(disk.currentBan)
        assertEquals(1, disk.currentBan!!.offenseLevel)
        assertTrue(disk.deaths.isEmpty())
        assertEquals(listOf(1, 1, 1), levels)
        assertEquals(1, h.events.firedOf<DeathBanBanEvent>().size)
    }

    @Test
    fun `cancelling in shared mode leaves the empty pool and records nothing`() {
        val h = shared(lives = 1)
        val sent = mutableListOf<String>()
        val steve = h.player("Steve", sent = sent)
        h.events.listen<DeathBanPreBanEvent> { it.isCancelled = true }

        h.die(steve)
        assertEquals(0, h.shared!!.getGlobalPool().lives)
        assertEquals(listOf(DeathBanPoolChangeEvent::class), h.events.fired.map { it::class })

        sent.clear()
        h.die(steve)
        val pre = h.events.firedOf<DeathBanPreBanEvent>().single()
        assertEquals(0, pre.offenseLevel)
        assertEquals("global", pre.poolId)
        assertTrue(pre.isShared)
        assertEquals(Duration.ofHours(2), pre.computedDuration)
        assertEquals(0, h.shared.getGlobalPool().lives)
        assertNull(h.onDisk(steve.uniqueId)?.currentBan)
        assertTrue(
            h
                .onDisk(steve.uniqueId)
                ?.history
                .orEmpty()
                .isEmpty(),
        )
        assertTrue(sent.none { it.contains("empty", ignoreCase = true) }, "$sent")
        assertEquals(1, h.events.firedOf<DeathBanPoolChangeEvent>().size)
        assertTrue(h.events.firedOf<DeathBanBanEvent>().isEmpty())
        assertTrue(h.kicks.isEmpty())
    }

    @Test
    fun `a listener's duration is the ban's length in the file, history, webhook and Ban event`() {
        val h = harness("rolling-window:\n  max-deaths: 1\ndeath-causes:\n  types:\n    lava:\n      multiplier: 3\n")
        val steve = h.player("Steve")
        val monitored = mutableListOf<Duration>()
        h.events.listen<DeathBanPreBanEvent> { it.duration = Duration.ofSeconds(90) }
        h.events.listen<DeathBanPreBanEvent>(EventPriority.MONITOR) { monitored += it.duration }

        h.die(steve, "lava", EntityDamageEvent.DamageCause.LAVA)

        val pre = h.events.firedOf<DeathBanPreBanEvent>().single()
        assertEquals(Duration.ofHours(3), pre.computedDuration, "the death-causes multiplier is already in it")
        assertEquals(listOf(Duration.ofSeconds(90)), monitored)
        val ban = h.onDisk(steve.uniqueId)!!.currentBan!!
        assertEquals(Duration.ofSeconds(90), Duration.between(ban.startTime, ban.endTime))
        assertEquals(
            ban,
            h
                .onDisk(steve.uniqueId)!!
                .history
                .single()
                .ban,
        )
        val id = steve.uniqueId
        verify(exactly = 1) { h.webhook.banned(id, "Steve", ban) }
        assertEquals(
            Duration.ofSeconds(90),
            h.events
                .firedOf<DeathBanBanEvent>()
                .single()
                .ban.duration,
        )
    }

    @Test
    fun `a duration outside one second to the config maximum is refused`() {
        val event = DeathBanPreBanEvent(mockk(relaxed = true), "FALL", null, 1, null, Duration.ofHours(1))
        for (bad in listOf(Duration.ZERO, Duration.ofMillis(999), Duration.ofSeconds(-5), DeathBanPreBanEvent.MAX_DURATION.plusMillis(1))) {
            assertFailsWith<IllegalArgumentException>("$bad") { event.duration = bad }
            assertEquals(Duration.ofHours(1), event.duration)
        }
        event.duration = DeathBanPreBanEvent.MIN_DURATION
        assertEquals(Duration.ofSeconds(1), event.duration)
        event.duration = DeathBanPreBanEvent.MAX_DURATION
        assertEquals(DeathBanPreBanEvent.MAX_DURATION, event.duration)
    }

    @Test
    fun `priorities and ignoreCancelled follow Bukkit - a later listener can restore a ban`() {
        val h = harness()
        val steve = h.player("Steve")
        val order = mutableListOf<String>()
        h.events.listen<DeathBanPreBanEvent>(EventPriority.HIGH) {
            order += "high"
            it.isCancelled = false
        }
        h.events.listen<DeathBanPreBanEvent>(EventPriority.LOW) {
            order += "low"
            it.isCancelled = true
        }
        h.events.listen<DeathBanPreBanEvent>(EventPriority.NORMAL, ignoreCancelled = true) { order += "normal, skipped" }
        h.events.listen<DeathBanPreBanEvent>(EventPriority.MONITOR, ignoreCancelled = true) { order += "monitor" }

        h.die(steve)

        assertEquals(listOf("low", "high", "monitor"), order)
        assertNotNull(h.onDisk(steve.uniqueId)!!.currentBan)
        assertEquals(1, h.events.firedOf<DeathBanBanEvent>().size)
    }

    @Test
    fun `no event fires for bypass, a disabled world, grace, an ignored cause, or a player already banned`() {
        val h =
            harness(
                "rolling-window:\n  max-deaths: 1\ndisabled-worlds: [lobby]\ngrace-period:\n  enabled: true\n  duration: 1h\n" +
                    "death-causes:\n  types:\n    out_of_world: ignore\n",
            )
        val bypass = h.player("Bypass")
        every { bypass.hasPermission("deathban.bypass") } returns true
        h.die(bypass)
        val lobby = h.player("Lobby")
        every { lobby.world.name } returns "lobby"
        h.die(lobby)
        val newcomer = h.player("Newcomer")
        every { newcomer.firstPlayed } returns Instant.now().toEpochMilli()
        h.die(newcomer)
        val steve = h.player("Steve")
        h.die(steve, "out_of_world", EntityDamageEvent.DamageCause.VOID)
        assertTrue(h.events.fired.isEmpty(), "${h.events.fired}")

        h.die(steve)
        assertEquals(2, h.events.fired.size)
        h.die(steve)
        assertEquals(2, h.events.fired.size, "a death while banned changes nothing")
    }

    @Test
    fun `events fire on the server thread, and never from another thread`() {
        val h = shared(lives = 1)
        val steve = h.player("Steve")
        val threads = mutableSetOf<Thread>()
        for (type in listOf(DeathBanPreBanEvent::class.java, DeathBanBanEvent::class.java, DeathBanPoolChangeEvent::class.java)) {
            h.events.listen(type, EventPriority.NORMAL, false) { threads += Thread.currentThread() }
        }
        h.events.listen<DeathBanPardonEvent> { threads += Thread.currentThread() }
        h.die(steve)
        h.die(steve)
        h.banManager.pardon(steve.uniqueId, "Mod", "Steve")
        assertEquals(setOf(Thread.currentThread()), threads)
        assertEquals(4, h.events.fired.size)

        // The plugin's caller refuses another thread before dispatching anything.
        val server = mockk<Server>(relaxed = true)
        every { server.isPrimaryThread } returns false
        var failure: Throwable? = null
        thread {
            failure =
                runCatching { EventCaller.bukkit { server }.call(DeathBanExpireEvent(UUID.randomUUID(), mockk())) }.exceptionOrNull()
        }.join()
        assertTrue(failure is IllegalStateException, "$failure")
        verify(exactly = 0) { server.pluginManager.callEvent(any()) }
    }

    @Test
    fun `a pardon fires once it is saved, and only for a banned player`() {
        val h = harness()
        val steve = h.player("Steve")
        h.die(steve)
        val ban = h.onDisk(steve.uniqueId)!!.currentBan!!
        val id = steve.uniqueId
        h.events.listen<DeathBanPardonEvent> {
            val disk = h.onDisk(id)!!
            assertNull(disk.currentBan)
            assertEquals("PARDONED", disk.history.last().action)
            verify(exactly = 1) { h.webhook.pardoned(id, "Steve", "Mod") }
        }

        assertTrue(h.banManager.pardon(steve.uniqueId, "Mod", "Steve"))
        val event = h.events.firedOf<DeathBanPardonEvent>().single()
        assertEquals(steve.uniqueId, event.playerId)
        assertEquals("Steve", event.playerName)
        assertEquals("Mod", event.actor)
        assertEquals(ban.endTime, event.ban.end)

        assertFalse(h.banManager.pardon(steve.uniqueId, "Mod", "Steve"))
        assertFalse(h.banManager.pardon(UUID.randomUUID(), "Mod", null))
        assertEquals(1, h.events.firedOf<DeathBanPardonEvent>().size)
        assertTrue(h.banManager.reset(steve.uniqueId, "Owner"))
        assertEquals(1, h.events.firedOf<DeathBanPardonEvent>().size, "a reset fires no event")
    }

    @Test
    fun `expiry fires once for a ban that ended on its own, and not for a pardoned one`() {
        val h = harness()
        h.events.listen<DeathBanExpireEvent> { }
        val steve = h.player("Steve")
        val alex = h.player("Alex")
        h.die(steve)
        h.die(alex)
        val ban = h.onDisk(steve.uniqueId)!!.currentBan!!
        h.banManager.pardon(alex.uniqueId, "Mod", "Alex")

        h.expiries.check(ban.endTime.minusSeconds(1))
        assertTrue(h.events.firedOf<DeathBanExpireEvent>().isEmpty())
        h.expiries.check(ban.endTime.plusSeconds(60))
        val expired = h.events.firedOf<DeathBanExpireEvent>().single()
        assertEquals(steve.uniqueId, expired.playerId)
        assertEquals(ban.endTime, expired.ban.end)
        h.expiries.check(ban.endTime.plusSeconds(120))
        assertEquals(1, h.events.firedOf<DeathBanExpireEvent>().size)
        assertEquals(0, h.expiries.size)
    }

    @Test
    fun `expiry also fires for a ban whose end a login already recorded`() {
        val h = harness()
        h.events.listen<DeathBanExpireEvent> { }
        val steve = h.player("Steve")
        h.die(steve)
        val data = h.dataManager.get(steve.uniqueId)!!
        val ban = data.currentBan!!.copy(endTime = Instant.now().minusSeconds(1))
        // The ban as applied ended early, and a login moved it to history.
        h.expiries.watch(steve.uniqueId, ban)
        data.currentBan = ban
        data.clearExpiredBan()
        h.dataManager.save(data)

        h.expiries.check()
        assertEquals(
            ban.endTime,
            h.events
                .firedOf<DeathBanExpireEvent>()
                .single()
                .ban.end,
        )
    }

    @Test
    fun `expiry reads no files until a plugin listens, then scans the active bans once`() {
        val h = harness()
        val steve = h.player("Steve")
        h.die(steve)
        val ban = h.onDisk(steve.uniqueId)!!.currentBan!!
        h.expiries.check(ban.endTime.plusSeconds(1))
        assertEquals(0, h.scans)
        assertEquals(0, h.expiries.size, "an ended ban is dropped unheard")
        assertTrue(h.events.firedOf<DeathBanExpireEvent>().isEmpty())

        // A ban on disk from before this run: the scan finds it.
        val alex = h.player("Alex")
        h.die(alex)
        val restarted = harness()
        restarted.dataManager.save(h.onDisk(alex.uniqueId)!!)
        restarted.events.listen<DeathBanExpireEvent> { }
        val alexBan = restarted.onDisk(alex.uniqueId)!!.currentBan!!
        restarted.expiries.check(alexBan.endTime.minusSeconds(1))
        restarted.expiries.check(alexBan.endTime.minusSeconds(1))
        assertEquals(1, restarted.scans)
        assertEquals(1, restarted.expiries.size)
        restarted.expiries.check(alexBan.endTime.plusSeconds(1))
        assertEquals(
            alex.uniqueId,
            restarted.events
                .firedOf<DeathBanExpireEvent>()
                .single()
                .playerId,
        )
    }

    @Test
    fun `pool changes fire for a death, an added life and a set, and not when nothing changed`() {
        val h = shared(lives = 2)
        val steve = h.player("Steve")
        h.die(steve)
        h.shared!!.addLifeFrom(steve.uniqueId, "Steve", h.webhook)
        h.shared.setLives("global", 2)
        h.shared.setLives("global", 20)
        assertNull(h.shared.addLifeFrom(steve.uniqueId, "Steve", h.webhook), "full")

        val changes = h.events.firedOf<DeathBanPoolChangeEvent>()
        assertEquals(
            listOf(
                Triple(PoolChangeReason.DEATH, 2, 1),
                Triple(PoolChangeReason.ADD, 1, 2),
                Triple(PoolChangeReason.SET, 2, 20),
            ),
            changes.map { Triple(it.reason, it.previousLives, it.pool.lives) },
        )
        assertEquals(listOf(steve.uniqueId, steve.uniqueId, null), changes.map { it.playerId })
        assertTrue(changes.all { it.pool.id == "global" && it.pool.isGlobal && it.pool.maxLives == 20 })
        verify(exactly = 1) { h.webhook.lifeAdded("Steve", "global", 2, 20) }
        verify(exactly = 1) { h.webhook.lifeLost("Steve", "FALL", "global", 1, 20, "minecraft:fall") }
    }

    @Test
    fun `the handler lists are Bukkit's static ones`() {
        for (type in listOf(
            DeathBanPreBanEvent::class.java,
            DeathBanBanEvent::class.java,
            DeathBanPardonEvent::class.java,
            DeathBanExpireEvent::class.java,
            DeathBanPoolChangeEvent::class.java,
        )) {
            val method = type.getMethod("getHandlerList")
            assertTrue(
                java.lang.reflect.Modifier
                    .isStatic(method.modifiers),
                type.simpleName,
            )
            assertSame(method.invoke(null), method.invoke(null))
        }
        val events = TestEvents()
        try {
            events.listen<DeathBanExpireEvent> { }
            assertEquals(1, DeathBanExpireEvent.getHandlerList().registeredListeners.size)
        } finally {
            events.clear()
        }
        assertEquals(0, DeathBanExpireEvent.getHandlerList().registeredListeners.size)
    }
}
