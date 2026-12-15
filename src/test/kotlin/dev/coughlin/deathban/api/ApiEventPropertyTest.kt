package dev.coughlin.deathban.api

import dev.coughlin.deathban.testutils.ApiHarness
import io.mockk.clearAllMocks
import org.bukkit.event.EventPriority
import org.bukkit.event.entity.EntityDamageEvent
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.Duration
import java.time.Instant
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Seeded property test, the pattern of DeathCausePropertyTest: random API listeners that
 * cancel, restore or change the length of bans, over random death sequences in individual
 * and shared mode, with random `death-causes` rules. Each case runs through the real
 * listener, managers, pool, player files and Bukkit's dispatch rules (priorities,
 * ignoreCancelled), and is compared with a small model of the documented behaviour. It
 * also checks, at each event, that PreBan comes before anything is saved and Ban after,
 * that a cancelled ban costs no offense, life or history, that the Ban event and the
 * saved ban have the length the listeners left, and that every event is on the server
 * thread. The seed and case are in every failure message.
 */
class ApiEventPropertyTest {
    @TempDir
    lateinit var tempDir: File

    private enum class Action { CANCEL, RESTORE, SET, SCALE, OBSERVE }

    private data class Spec(
        val priority: EventPriority,
        val ignoreCancelled: Boolean,
        val action: Action,
        val length: Duration,
        val factor: Long,
        // Whether the action applies at each death, by index.
        val acts: List<Boolean>,
    )

    private data class Death(
        val type: String,
        val legacy: EntityDamageEvent.DamageCause,
        // When this death bans, the ban ends before the next death.
        val banEndsAfter: Boolean,
    )

    private data class Scenario(
        val shared: Boolean,
        val maxDeaths: Int,
        val lives: Int,
        val fallRule: String?,
        val lavaRule: String?,
        val listeners: List<Spec>,
        val deaths: List<Death>,
    ) {
        fun yaml(): String =
            buildString {
                appendLine("mode: ${if (shared) "shared" else "individual"}")
                appendLine("rolling-window:\n  max-deaths: $maxDeaths")
                appendLine("shared-lives:\n  empty-pool-ban: 1h")
                if (fallRule != null || lavaRule != null) {
                    appendLine("death-causes:\n  types:")
                    fallRule?.let { appendLine("    fall: $it") }
                    lavaRule?.let { appendLine("    lava: $it") }
                }
            }
    }

    private val types =
        listOf(
            "fall" to EntityDamageEvent.DamageCause.FALL,
            "lava" to EntityDamageEvent.DamageCause.LAVA,
            "drown" to EntityDamageEvent.DamageCause.DROWNING,
        )

    private val levels = listOf(1L, 6L, 24L, 72L, 168L).map(Duration::ofHours)

    private fun scenario(random: Random): Scenario {
        val deaths =
            List(random.nextInt(1, 20)) {
                val (type, legacy) = types[random.nextInt(types.size)]
                Death(type, legacy, banEndsAfter = random.nextInt(4) != 0)
            }
        val listeners =
            List(random.nextInt(0, 5)) {
                Spec(
                    priority = EventPriority.entries[random.nextInt(EventPriority.entries.size)],
                    ignoreCancelled = random.nextBoolean(),
                    action = Action.entries[random.nextInt(Action.entries.size)],
                    length = Duration.ofSeconds(listOf(1L, 45L, 600L, 7200L, 864_000L)[random.nextInt(5)]),
                    factor = listOf(2L, 3L, 1_000_000_000L)[random.nextInt(3)],
                    acts = List(deaths.size) { random.nextInt(3) != 0 },
                )
            }
        return Scenario(
            shared = random.nextBoolean(),
            maxDeaths = random.nextInt(1, 4),
            lives = random.nextInt(0, 4),
            fallRule = listOf(null, "ignore", "{multiplier: 2}")[random.nextInt(3)],
            lavaRule = listOf(null, "ignore", "{ban-duration: 10m}")[random.nextInt(3)],
            listeners = listeners,
            deaths = deaths,
        )
    }

    /** Bukkit's dispatch of one PreBan over [specs] at death [index]: (cancelled, length). */
    private fun dispatch(
        specs: List<Spec>,
        index: Int,
        computed: Duration,
    ): Pair<Boolean, Duration> {
        var cancelled = false
        var length = computed
        // Stable by priority: same-priority listeners run in registration order.
        for (spec in specs.sortedBy { it.priority.slot }) {
            if (spec.ignoreCancelled && cancelled) continue
            if (!spec.acts[index]) continue
            when (spec.action) {
                Action.CANCEL -> cancelled = true
                Action.RESTORE -> cancelled = false
                Action.SET -> length = spec.length
                Action.SCALE -> length = scaled(length, spec.factor)
                Action.OBSERVE -> Unit
            }
        }
        return cancelled to length
    }

    private fun scaled(
        length: Duration,
        factor: Long,
    ): Duration {
        val max = DeathBanPreBanEvent.MAX_DURATION
        return if (length > max.dividedBy(factor)) max else length.multipliedBy(factor)
    }

    private fun rule(
        scenario: Scenario,
        death: Death,
    ): String? =
        when (death.type) {
            "fall" -> scenario.fallRule
            "lava" -> scenario.lavaRule
            else -> null
        }

    private fun computed(
        rule: String?,
        base: Duration,
    ): Duration =
        when (rule) {
            "{multiplier: 2}" -> base.multipliedBy(2)
            "{ban-duration: 10m}" -> Duration.ofMinutes(10)
            else -> base
        }

    /**
     * What each death does, from the documented rules: "-" for nothing, "death n" or
     * "life n" for a counted death, "cancel offense" for a cancelled ban, and
     * "ban offense millis" for a ban.
     */
    private fun model(scenario: Scenario): List<String> {
        var deaths = 0
        var offense = 0
        var lives = scenario.lives
        var banned = false
        return scenario.deaths.mapIndexed { index, death ->
            val rule = rule(scenario, death)
            val outcome =
                when {
                    banned || rule == "ignore" -> "-"
                    scenario.shared && lives > 0 -> "life ${--lives}"
                    scenario.shared -> {
                        val (cancelled, length) = dispatch(scenario.listeners, index, computed(rule, Duration.ofHours(1)))
                        if (cancelled) {
                            "cancel 0"
                        } else {
                            banned = true
                            "ban 0 ${length.toMillis()}"
                        }
                    }
                    ++deaths < scenario.maxDeaths -> "death $deaths"
                    else -> {
                        val level = offense + 1
                        val base = levels[minOf(level, levels.size) - 1]
                        val (cancelled, length) = dispatch(scenario.listeners, index, computed(rule, base))
                        if (cancelled) {
                            // No offense, and the death stays in the window.
                            "cancel $level"
                        } else {
                            offense = level
                            deaths = 0
                            banned = true
                            "ban $level ${length.toMillis()}"
                        }
                    }
                }
            if (banned && death.banEndsAfter) banned = false
            outcome
        }
    }

    /** The same deaths through the plugin, with checks at every event. */
    private fun run(
        scenario: Scenario,
        dir: File,
        context: String,
    ): List<String> {
        ApiHarness(dir, scenario.yaml(), scenario.lives).use { h ->
            val main = Thread.currentThread()
            var index = 0
            val steve = h.player("Steve")
            val id = steve.uniqueId
            for (spec in scenario.listeners) {
                h.events.listen<DeathBanPreBanEvent>(spec.priority, spec.ignoreCancelled) { event ->
                    assertTrue(Thread.currentThread() == main, context)
                    if (!spec.acts[index]) return@listen
                    when (spec.action) {
                        Action.CANCEL -> event.isCancelled = true
                        Action.RESTORE -> event.isCancelled = false
                        Action.SET -> event.duration = spec.length
                        Action.SCALE -> event.duration = scaled(event.duration, spec.factor)
                        Action.OBSERVE -> Unit
                    }
                }
            }
            var savedBefore: Pair<Int?, Any?> = null to null
            h.events.listen<DeathBanPreBanEvent>(EventPriority.LOWEST) {
                // Nothing about this ban is saved yet.
                val disk = h.onDisk(id)
                assertEquals(savedBefore, disk?.history?.size to disk?.currentBan, "PreBan after a save: $context death=$index")
            }
            h.events.listen<DeathBanBanEvent>(EventPriority.MONITOR) { event ->
                assertTrue(Thread.currentThread() == main, context)
                val saved = h.onDisk(id)!!.currentBan!!
                assertEquals(saved.endTime, event.ban.end, "$context death=$index")
                assertEquals(
                    "BANNED",
                    h
                        .onDisk(id)!!
                        .history
                        .last()
                        .action,
                    "$context death=$index",
                )
            }
            h.events.listen<DeathBanPoolChangeEvent> { assertTrue(Thread.currentThread() == main, context) }

            return scenario.deaths.mapIndexed { i, death ->
                index = i
                val before = h.dataManager.get(id)?.snapshot()
                savedBefore = h.onDisk(id).let { it?.history?.size to it?.currentBan }
                val livesBefore = h.shared?.getGlobalPool()?.lives
                val firedBefore = h.events.fired.size
                h.die(steve, death.type, death.legacy)
                val fired = h.events.fired.drop(firedBefore)
                val after = h.dataManager.get(id)
                val pre = fired.filterIsInstance<DeathBanPreBanEvent>()
                val ban = fired.filterIsInstance<DeathBanBanEvent>()
                val where = "$context death=$index"
                assertTrue(pre.size <= 1 && ban.size <= pre.size, "$where fired=$fired")

                val outcome =
                    when {
                        pre.isNotEmpty() && pre[0].isCancelled -> {
                            assertTrue(ban.isEmpty(), where)
                            assertEquals(before?.offenseLevel ?: 0, after?.offenseLevel ?: 0, "a cancel raised the offense: $where")
                            assertEquals(before?.history?.size ?: 0, after?.history?.size ?: 0, "a cancel wrote history: $where")
                            assertEquals(livesBefore, h.shared?.getGlobalPool()?.lives, "a cancel cost a life: $where")
                            assertEquals(before?.currentBan, after?.currentBan, where)
                            "cancel ${pre[0].offenseLevel}"
                        }
                        pre.isNotEmpty() -> {
                            val saved = after!!.currentBan!!
                            val length = Duration.between(saved.startTime, saved.endTime)
                            assertEquals(pre[0].duration, length, "the saved ban is not the listeners' length: $where")
                            assertEquals(length, ban.single().ban.duration, where)
                            assertEquals(pre[0].offenseLevel, saved.offenseLevel, where)
                            assertEquals(saved, after.history.last().ban, where)
                            "ban ${saved.offenseLevel} ${length.toMillis()}"
                        }
                        h.shared != null && h.shared.getGlobalPool().lives != livesBefore -> {
                            val change = fired.filterIsInstance<DeathBanPoolChangeEvent>().single()
                            assertEquals(PoolChangeReason.DEATH, change.reason, where)
                            assertEquals(livesBefore, change.previousLives, where)
                            "life ${h.shared.getGlobalPool().lives}"
                        }
                        after != null && after.deaths.size != (before?.deaths?.size ?: 0) -> "death ${after.deaths.size}"
                        else -> "-"
                    }
                if (outcome == "-" || outcome.startsWith("death")) assertTrue(fired.isEmpty(), "$where fired=$fired")
                if (rule(scenario, death) == "ignore") assertEquals("-", outcome, "an ignored death did something: $where")
                if (!scenario.shared) {
                    val bans = after?.history?.count { it.action == "BANNED" } ?: 0
                    assertEquals(bans, after?.offenseLevel ?: 0, "the offense level is not the number of bans: $where")
                }
                assertTrue((h.shared?.getGlobalPool()?.lives ?: 0) >= 0, where)
                // A ban that ends before the next death; the model does the same.
                if (death.banEndsAfter && after?.isBanned() == true) {
                    after.currentBan = after.currentBan!!.copy(endTime = Instant.now().minusMillis(1))
                }
                outcome
            }
        }
    }

    @Test
    fun `random listeners over random deaths match the model, and a cancelled ban is never an offense`() {
        val seed = 20261214L
        val random = Random(seed)
        var cancels = 0
        var changed = 0
        repeat(200) { case ->
            val scenario = scenario(random)
            val context = "seed=$seed case=$case\n${scenario.yaml()}listeners=${scenario.listeners}\ndeaths=${scenario.deaths}"
            // Drop the previous case's mocks and their recorded calls.
            clearAllMocks()
            val expected = model(scenario)
            assertEquals(expected, run(scenario, File(tempDir, "case-$case"), context), context)
            cancels += expected.count { it.startsWith("cancel") }
            changed += scenario.listeners.count { it.action == Action.SET || it.action == Action.SCALE }
        }
        // The generator must reach the interesting cases.
        assertTrue(cancels > 50, "only $cancels cancelled bans")
        assertTrue(changed > 50, "only $changed duration listeners")
    }
}
