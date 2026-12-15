package dev.coughlin.deathban.api

import dev.coughlin.deathban.DeathBanPlugin
import dev.coughlin.deathban.manager.DeathBanService
import dev.coughlin.deathban.testutils.ApiHarness
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import org.bukkit.Bukkit
import org.bukkit.OfflinePlayer
import org.bukkit.plugin.ServicePriority
import org.bukkit.plugin.SimpleServicesManager
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** The services-manager registration, and each [DeathBanApi] method over the real managers. */
class DeathBanServiceTest {
    @TempDir
    lateinit var tempDir: File

    private val harnesses = mutableListOf<ApiHarness>()

    private fun harness(
        yaml: String = "rolling-window:\n  max-deaths: 1\n",
        lives: Int = 10,
    ) = ApiHarness(File(tempDir, "h${harnesses.size}"), yaml, lives).also { harnesses += it }

    @AfterEach
    fun tearDown() {
        harnesses.forEach { it.close() }
    }

    @Test
    fun `the service is registered under DeathBanApi for the plugin, and unregistered with it`() {
        mockkStatic(Bukkit::class)
        try {
            every { Bukkit.getServer() } returns mockk(relaxed = true)
            every { Bukkit.isPrimaryThread() } returns true
            val services = SimpleServicesManager()
            val plugin = mockk<DeathBanPlugin>(relaxed = true)
            assertNull(services.load(DeathBanApi::class.java))

            val service = DeathBanService.register(services, plugin)

            assertSame(service, services.load(DeathBanApi::class.java))
            val registration = services.getRegistration(DeathBanApi::class.java)!!
            assertSame(plugin, registration.plugin)
            assertEquals(ServicePriority.Normal, registration.priority)
            assertEquals(DeathBanApi.API_VERSION, services.load(DeathBanApi::class.java)!!.apiVersion)

            services.unregisterAll(plugin)
            assertNull(services.load(DeathBanApi::class.java))
        } finally {
            unmockkStatic(Bukkit::class)
        }
    }

    @Test
    fun `the API is interfaces and events, with no internal type in a signature`() {
        val types =
            listOf(
                DeathBanApi::class.java,
                BanInfo::class.java,
                HistoryEntry::class.java,
                PoolInfo::class.java,
            )
        assertTrue(types.all { it.isInterface })
        val events =
            listOf(
                DeathBanPreBanEvent::class.java,
                DeathBanBanEvent::class.java,
                DeathBanPardonEvent::class.java,
                DeathBanExpireEvent::class.java,
                DeathBanPoolChangeEvent::class.java,
            )
        for (type in types + events) {
            for (method in type.declaredMethods.filter {
                java.lang.reflect.Modifier
                    .isPublic(it.modifiers)
            }) {
                for (used in method.parameterTypes.toList() + method.returnType) {
                    val name = used.name
                    assertFalse(
                        name.startsWith("dev.coughlin.deathban.") && !name.startsWith("dev.coughlin.deathban.api."),
                        "${type.simpleName}.${method.name} uses $name",
                    )
                }
            }
        }
    }

    @Test
    fun `queries - ban, end, offense level and history, newest first`() {
        val h = harness()
        val steve = h.player("Steve")
        val api = h.api
        assertEquals(DeathBanApi.API_VERSION, api.apiVersion)
        assertEquals(DeathBanMode.INDIVIDUAL, api.mode)
        assertFalse(api.isBanned(steve.uniqueId))
        assertNull(api.getActiveBan(steve.uniqueId))
        assertNull(api.getBanEnd(steve.uniqueId))
        assertEquals(0, api.getOffenseLevel(steve.uniqueId))
        assertTrue(api.getHistory(steve.uniqueId).isEmpty())

        h.die(steve)
        val ban = h.onDisk(steve.uniqueId)!!.currentBan!!
        assertTrue(api.isBanned(steve.uniqueId))
        assertEquals(ban.endTime, api.getBanEnd(steve.uniqueId))
        val active = api.getActiveBan(steve.uniqueId)!!
        assertEquals(ban.startTime, active.start)
        assertEquals(Duration.ofHours(1), active.duration)
        assertEquals(1, active.offenseLevel)
        assertEquals("FALL", active.cause)
        assertEquals("minecraft:fall", active.damageType)
        assertNull(active.poolId)
        assertEquals(1, api.getOffenseLevel(steve.uniqueId))

        h.banManager.pardon(steve.uniqueId, "Mod", "Steve")
        h.banManager.reset(steve.uniqueId, "Owner")
        val history = api.getHistory(steve.uniqueId)
        assertEquals(listOf(HistoryAction.RESET, HistoryAction.PARDONED, HistoryAction.BANNED), history.map { it.action })
        assertEquals(listOf("Owner", "Mod", null), history.map { it.actor })
        assertEquals(ban.endTime, history[2].ban!!.end)
        assertNull(history[0].ban)
        assertFalse(api.isBanned(steve.uniqueId))
        assertEquals(0, api.getOffenseLevel(steve.uniqueId))

        // An ended ban is not active, though it is still the stored one.
        val data = h.dataManager.get(steve.uniqueId)!!
        data.currentBan = ban.copy(endTime = Instant.now().minusSeconds(1))
        assertFalse(api.isBanned(steve.uniqueId))
        assertNull(api.getBanEnd(steve.uniqueId))
    }

    @Test
    fun `queries - pools and grace`() {
        val individual = harness("grace-period:\n  enabled: true\n  duration: 2h\n")
        val newcomer = mockk<OfflinePlayer>()
        every { newcomer.firstPlayed } returns Instant.now().minus(Duration.ofMinutes(30)).toEpochMilli()
        val old = mockk<OfflinePlayer>()
        every { old.firstPlayed } returns Instant.now().minus(Duration.ofDays(3)).toEpochMilli()
        val never = mockk<OfflinePlayer>()
        every { never.firstPlayed } returns 0L
        val left = individual.api.getGraceRemaining(newcomer)!!
        assertTrue(left > Duration.ofMinutes(89) && left <= Duration.ofMinutes(90), "$left")
        assertNull(individual.api.getGraceRemaining(old))
        assertNull(individual.api.getGraceRemaining(never))
        assertNull(harness().api.getGraceRemaining(newcomer), "grace is off by default")
        assertNull(individual.api.getPool(UUID.randomUUID()))

        val h = harness("mode: shared\n", lives = 5)
        assertEquals(DeathBanMode.SHARED, h.api.mode)
        val loner = UUID.randomUUID()
        val member = UUID.randomUUID()
        h.shared!!.createTeamPool("red", member)
        val global = h.api.getPool(loner)!!
        assertEquals("global", global.id)
        assertTrue(global.isGlobal)
        assertEquals(5, global.lives)
        assertEquals(20, global.maxLives)
        val red = h.api.getPool(member)!!
        assertEquals("red", red.id)
        assertFalse(red.isGlobal)
        assertEquals(setOf(member), red.members)

        // A snapshot: it does not follow the pool.
        h.shared.consumeLife(member)
        assertEquals(5, red.lives)
        assertEquals(4, h.api.getPool(member)!!.lives)
    }

    @Test
    fun `pardon goes through the ban manager - history, webhook, event, pending notice`() {
        val h = harness()
        val steve = h.player("Steve")
        assertFalse(h.api.pardon(steve.uniqueId, "Plugin"))
        h.die(steve)

        assertTrue(h.api.pardon(steve.uniqueId, "Plugin"))

        val disk = h.onDisk(steve.uniqueId)!!
        assertNull(disk.currentBan)
        assertEquals("PARDONED", disk.history.last().action)
        assertEquals("Plugin", disk.history.last().actor)
        assertTrue(disk.pendingPardon, "offline players are told on joining")
        val id = steve.uniqueId
        verify(exactly = 1) { h.webhook.pardoned(id, "Steve", "Plugin") }
        val event = h.events.firedOf<DeathBanPardonEvent>().single()
        assertEquals("Steve", event.playerName)
        assertEquals("Plugin", event.actor)
        assertFalse(h.api.pardon(steve.uniqueId, "Plugin"))
    }

    @Test
    fun `addLife is lives add for that player - contribution, webhook, event, and the full and individual cases`() {
        val h = harness("mode: shared\n", lives = 19)
        val steve = h.player("Steve")
        assertTrue(h.api.addLife(steve.uniqueId))
        val pool = h.shared!!.getGlobalPool()
        assertEquals(20, pool.lives)
        assertEquals(1, pool.getContribution(steve.uniqueId))
        verify(exactly = 1) { h.webhook.lifeAdded("Steve", "global", 20, 20) }
        assertEquals(
            PoolChangeReason.ADD,
            h.events
                .firedOf<DeathBanPoolChangeEvent>()
                .single()
                .reason,
        )

        assertFalse(h.api.addLife(steve.uniqueId), "full")
        assertEquals(1, h.events.firedOf<DeathBanPoolChangeEvent>().size)
        assertFalse(harness().api.addLife(steve.uniqueId), "individual mode")
    }

    @Test
    fun `every method refuses another thread and changes nothing`() {
        val h = harness()
        val steve = h.player("Steve")
        h.die(steve)
        val offline = mockk<OfflinePlayer>(relaxed = true)
        val calls: List<Pair<String, () -> Any?>> =
            listOf(
                "mode" to { h.api.mode },
                "isBanned" to { h.api.isBanned(steve.uniqueId) },
                "getActiveBan" to { h.api.getActiveBan(steve.uniqueId) },
                "getBanEnd" to { h.api.getBanEnd(steve.uniqueId) },
                "getOffenseLevel" to { h.api.getOffenseLevel(steve.uniqueId) },
                "getHistory" to { h.api.getHistory(steve.uniqueId) },
                "getPool" to { h.api.getPool(steve.uniqueId) },
                "getGraceRemaining" to { h.api.getGraceRemaining(offline) },
                "pardon" to { h.api.pardon(steve.uniqueId, "Async") },
                "addLife" to { h.api.addLife(steve.uniqueId) },
            )
        for ((name, call) in calls) {
            var failure: Throwable? = null
            thread { failure = runCatching(call).exceptionOrNull() }.join()
            assertTrue(failure is IllegalStateException, "$name: $failure")
        }
        assertTrue(h.api.isBanned(steve.uniqueId))
        assertEquals(listOf("BANNED"), h.onDisk(steve.uniqueId)!!.history.map { it.action })
        assertTrue(h.events.firedOf<DeathBanPardonEvent>().isEmpty())
    }

    @Test
    fun `the service reads the plugin's current managers, so it survives a reload`() {
        val before = harness()
        val after = harness()
        val steve = after.player("Steve")
        after.die(steve)
        assertFalse(before.api.isBanned(steve.uniqueId))
        // What /deathban reload does to the plugin: new managers behind the same service.
        every { before.plugin.dataManager } returns after.dataManager
        every { before.plugin.banManager } returns after.banManager
        assertTrue(before.api.isBanned(steve.uniqueId))
        assertTrue(before.api.pardon(steve.uniqueId, "Mod"))
        assertFalse(after.api.isBanned(steve.uniqueId))
    }
}
