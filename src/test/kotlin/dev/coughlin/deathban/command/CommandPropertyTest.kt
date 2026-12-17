package dev.coughlin.deathban.command

import dev.coughlin.deathban.DeathBanPlugin
import dev.coughlin.deathban.config.Messages
import dev.coughlin.deathban.config.Settings
import dev.coughlin.deathban.data.PlayerDataManager
import dev.coughlin.deathban.data.SharedLivesPool
import dev.coughlin.deathban.manager.BanManager
import dev.coughlin.deathban.manager.OffenseManager
import dev.coughlin.deathban.manager.SharedLivesManager
import dev.coughlin.deathban.theme.ThemeManager
import dev.coughlin.deathban.webhook.WebhookNotifier
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.Bukkit
import org.bukkit.OfflinePlayer
import org.bukkit.command.Command
import org.bukkit.command.CommandSender
import org.bukkit.command.ConsoleCommandSender
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.entity.Player
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.Instant
import java.util.UUID
import java.util.logging.Level
import java.util.logging.Logger
import kotlin.random.Random
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Seeded property test of `/deathban` and its tab completion: random senders (players and
 * the console, with random permissions) run random arguments. Nothing throws; every
 * change (reset, pardon, reload, lives, teams, theme, webhook test) happens only with
 * its permissions; and nothing tab completion offers answers "no permission".
 * `DEATHBAN_FUZZ_CASES` runs more cases.
 */
class CommandPropertyTest {
    @TempDir
    lateinit var tempDir: File

    private val cases = System.getenv("DEATHBAN_FUZZ_CASES")?.toIntOrNull() ?: 3_000
    private val plain = PlainTextComponentSerializer.plainText()

    private val permissions =
        listOf(
            "deathban.use",
            "deathban.check",
            "deathban.check.others",
            "deathban.admin",
            "deathban.lives.add",
            "deathban.team.manage",
            "deathban.bypass",
        )
    private val words =
        listOf(
            "help",
            "check",
            "history",
            "reset",
            "pardon",
            "lives",
            "team",
            "theme",
            "reload",
            "webhook",
            "HELP",
            "Check",
            "add",
            "set",
            "create",
            "join",
            "leave",
            "list",
            "preview",
            "status",
            "test",
            "default",
            "halloween",
            "global",
            "red",
            "Steve",
            "steve",
            "Notch",
            ".BedrockPlayer",
            "İnci",
            "<red>x",
            "&cx",
            "§ax",
            "@everyone",
            "a".repeat(40),
            "",
            " ",
            "-1",
            "0",
            "1",
            "5",
            "2147483648",
            "abc",
            "1e3",
            "\u0000",
        )

    private lateinit var plugin: DeathBanPlugin
    private lateinit var messages: Messages
    private lateinit var noPermission: String
    private val calls = mutableListOf<String>()

    @BeforeEach
    fun setUp() {
        mockkStatic(Bukkit::class)
        every { Bukkit.getOnlinePlayers() } returns emptyList()
        every { Bukkit.getPlayer(any<UUID>()) } returns null
        every { Bukkit.getPlayer(any<String>()) } returns null
        @Suppress("DEPRECATION")
        every { Bukkit.getOfflinePlayer(any<String>()) } answers {
            val name = firstArg<String>()
            mockk<OfflinePlayer>(relaxed = true) {
                every { uniqueId } returns UUID.nameUUIDFromBytes("OfflinePlayer:$name".toByteArray())
                every { hasPlayedBefore() } returns (name.length % 2 == 0)
                every { this@mockk.name } returns name
                every { firstPlayed } returns Instant.now().minusSeconds(60).toEpochMilli()
            }
        }
        File(tempDir, "messages.yml").writeText(javaClass.getResource("/messages.yml")!!.readText())
        messages = Messages(File(tempDir, "messages.yml"))
        noPermission = plain.serialize(messages.getNoPermission())
    }

    @AfterEach
    fun tearDown() {
        unmockkStatic(Bukkit::class)
    }

    private fun plugin(shared: Boolean): DeathBanPlugin {
        val lives =
            if (shared) {
                val pool = SharedLivesPool("global", 3, 10)
                mockk<SharedLivesManager>(relaxed = true) {
                    every { getGlobalPool() } returns pool
                    every { getPool(any()) } answers { if (firstArg<String>() == "red") SharedLivesPool("red", 1, 10) else null }
                    every { getAllPools() } returns listOf(pool, SharedLivesPool("red", 1, 10))
                    every { setLives(any(), any()) } answers { calls += "setLives" }
                    every { addLife(any()) } answers {
                        calls += "addLife"
                        true
                    }
                    every { createTeamPool(any(), any()) } answers {
                        calls += "createTeamPool"
                        null
                    }
                    every { joinPool(any(), any()) } answers {
                        calls += "joinPool"
                        true
                    }
                    every { leavePool(any()) } answers {
                        calls += "leavePool"
                        true
                    }
                }
            } else {
                null
            }
        return mockk<DeathBanPlugin>(relaxed = true) {
            every { settings } returns Settings(YamlConfiguration())
            every { sharedLivesManager } returns lives
            every { logger } returns Logger.getLogger("CommandPropertyTest").apply { level = Level.OFF }
            every { reload() } answers {
                calls += "reload"
                emptyList()
            }
            every { themeManager } returns
                mockk<ThemeManager>(relaxed = true) {
                    every { getAvailableThemeIds() } returns listOf("default", "halloween")
                    every { setActiveTheme(any()) } answers {
                        calls += "setActiveTheme"
                        true
                    }
                }
            every { webhook } returns
                mockk<WebhookNotifier>(relaxed = true) {
                    every { status() } returns WebhookNotifier.Status("https://discord.com/api/webhooks/1/****", 0, 0, 0, 0)
                    every { test(any(), any()) } answers {
                        calls += "webhookTest"
                        true
                    }
                }
        }
    }

    private fun sender(
        random: Random,
        granted: Set<String>,
        replies: MutableList<String>,
    ): CommandSender {
        val sender: CommandSender =
            if (random.nextInt(4) == 0) {
                mockk<ConsoleCommandSender>(relaxed = true)
            } else {
                mockk<Player>(relaxed = true) {
                    every { uniqueId } returns UUID.randomUUID()
                    every { firstPlayed } returns 0L
                }
            }
        every { sender.name } returns "Sender"
        every { sender.hasPermission(any<String>()) } answers { firstArg<String>() in granted }
        every { sender.sendMessage(any<Component>()) } answers { replies += plain.serialize(firstArg<Component>()) }
        return sender
    }

    private fun required(
        call: String,
        sender: CommandSender,
    ): Set<String> =
        when (call) {
            "reset", "pardon", "reload", "webhookTest" -> setOf("deathban.admin")
            "setLives", "setActiveTheme" -> setOf("deathban.use", "deathban.admin")
            "addLife" -> setOf("deathban.use", "deathban.lives.add")
            else -> setOf("deathban.use", "deathban.team.manage")
        } + if (call in PLAYER_ONLY && sender !is Player) setOf("<a player>") else emptySet()

    @Test
    fun `random senders and arguments change only what their permissions allow`() {
        val seed = 20261215L
        val random = Random(seed)
        val dataManager = PlayerDataManager(tempDir, Logger.getLogger("CommandPropertyTest").apply { level = Level.OFF })
        repeat(cases) { case ->
            calls.clear()
            val plugin = plugin(shared = random.nextBoolean())
            val banManager =
                mockk<BanManager>(relaxed = true) {
                    every { reset(any(), any()) } answers {
                        calls += "reset"
                        true
                    }
                    every { pardon(any(), any(), any()) } answers {
                        calls += "pardon"
                        true
                    }
                }
            val granted = permissions.filter { random.nextBoolean() }.toSet()
            val replies = mutableListOf<String>()
            val sender = sender(random, granted, replies)
            val args = Array(random.nextInt(0, 5)) { words[random.nextInt(words.size)] }
            val context = "seed=$seed case=$case sender=${sender.javaClass.simpleName} granted=$granted args=${args.toList()}"
            val settings = plugin.settings
            val command = DeathBanCommand(plugin, messages, dataManager, OffenseManager(settings), banManager)
            val handled =
                try {
                    command.onCommand(sender, mockk<Command>(), "deathban", args)
                } catch (e: Exception) {
                    fail("${e.javaClass.name}: ${e.message} $context", e)
                }
            assertTrue(handled, context)
            assertTrue(replies.isNotEmpty(), "no reply: $context")
            for (call in calls) {
                val missing = required(call, sender) - granted
                assertTrue(missing.isEmpty(), "$call without $missing: $context")
            }
        }
    }

    @Test
    fun `tab completion offers nothing that answers no permission`() {
        val seed = 1215L
        val random = Random(seed)
        val dataManager = PlayerDataManager(tempDir, Logger.getLogger("CommandPropertyTest").apply { level = Level.OFF })
        val wrong = mutableSetOf<String>()
        repeat(cases / 10) {
            val plugin = plugin(shared = random.nextBoolean())
            val banManager = mockk<BanManager>(relaxed = true)
            val granted = permissions.filter { random.nextBoolean() }.toSet()
            val replies = mutableListOf<String>()
            val sender = sender(random, granted, replies)
            val completer = DeathBanTabCompleter(plugin, dataManager, banManager)
            val command = DeathBanCommand(plugin, messages, dataManager, OffenseManager(plugin.settings), banManager)
            val who = "${if (sender is Player) "player" else "console"} $granted"

            fun offered(vararg typed: String): List<String> = completer.onTabComplete(sender, mockk(), "deathban", arrayOf(*typed))

            fun check(vararg args: String) {
                replies.clear()
                calls.clear()
                command.onCommand(sender, mockk(), "deathban", arrayOf(*args))
                if (noPermission in replies) wrong += "${args.joinToString(" ")} for $who"
            }
            for (first in offered("")) {
                check(first)
                for (second in offered(first, "")) {
                    check(first, second, "x")
                    for (third in offered(first, second, "")) check(first, second, third)
                }
            }
        }
        assertTrue(wrong.isEmpty(), "tab completion offered (seed=$seed):\n${wrong.sorted().joinToString("\n")}")
    }

    private companion object {
        val PLAYER_ONLY = setOf("addLife", "createTeamPool", "joinPool", "leavePool")
    }
}
