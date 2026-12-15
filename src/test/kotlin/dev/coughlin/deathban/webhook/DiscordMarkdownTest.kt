package dev.coughlin.deathban.webhook

import com.google.gson.JsonParser
import org.junit.jupiter.api.Test
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DiscordMarkdownTest {
    @Test
    fun `mentions, links, formatting and new lines in a value are inert`() {
        assertEquals("\\@everyone", DiscordMarkdown.escape("@everyone"))
        assertEquals("\\<\\@\\&123\\>", DiscordMarkdown.escape("<@&123>"))
        assertEquals("\\*\\*bold\\*\\* \\_x\\_ \\~\\~s\\~\\~ \\|\\|spoiler\\|\\|", DiscordMarkdown.escape("**bold** _x_ ~~s~~ ||spoiler||"))
        assertEquals("\\[click\\]\\(https\\:\\/\\/evil\\.example\\)", DiscordMarkdown.escape("[click](https://evil.example)"))
        assertEquals("a \\> quote \\# heading", DiscordMarkdown.escape("a\n> quote\r\n# heading").replace("  ", " "))
        assertEquals("\\`code\\`", DiscordMarkdown.escape("`code`"))
        assertEquals("Steve\\_123", DiscordMarkdown.escape("Steve_123"))
        assertEquals("Ünïcödé 名前", DiscordMarkdown.escape("Ünïcödé 名前"))
    }

    @Test
    fun `values are capped in length`() {
        assertEquals(DiscordMarkdown.MAX_VALUE, DiscordMarkdown.escape("a".repeat(1000)).length)
        // A surrogate pair is not split at the cap.
        val emoji = "a".repeat(DiscordMarkdown.MAX_VALUE - 1) + "😀"
        assertEquals("a".repeat(DiscordMarkdown.MAX_VALUE - 1), DiscordMarkdown.escape(emoji))
    }

    @Test
    fun `render fills placeholders once and escapes only the values`() {
        val rendered =
            DiscordMarkdown.render(
                "**{player}** by {actor} {unknown}",
                mapOf("player" to "{actor}", "actor" to "@here"),
            )
        assertEquals("**\\{actor\\}** by \\@here {unknown}", rendered)
    }

    @Test
    fun `content is cut to Discord's limit without a dangling escape`() {
        val long = "x".repeat(DiscordMarkdown.MAX_CONTENT - 2) + "\\*" + "y".repeat(50)
        val cut = DiscordMarkdown.truncate(long)
        assertEquals(DiscordMarkdown.MAX_CONTENT - 1, cut.length)
        assertTrue(cut.endsWith("x…"), cut.takeLast(5))
        assertEquals("short", DiscordMarkdown.truncate("short"))
    }

    @Test
    fun `payload suppresses every mention type`() {
        val json = JsonParser.parseString(DiscordMarkdown.payload("@everyone \"quoted\" \\ \u0001 \u2028")).asJsonObject
        assertEquals("@everyone \"quoted\" \\ \u0001 \u2028", json["content"].asString)
        val parse = json["allowed_mentions"].asJsonObject["parse"].asJsonArray
        assertEquals(0, parse.size())
        assertEquals(setOf("content", "allowed_mentions"), json.keySet())
    }

    /**
     * Property test over random strings biased towards markdown and mention syntax.
     * Seeded, so a failure reproduces; the seed is in the message.
     */
    @Test
    fun `escape renders every value as itself and leaves no live markdown`() {
        val seed = 20261214L
        val random = Random(seed)
        val alphabet = "*_~`|>#-+.!:@&<>[]()\\/{}=\"' \n\r\tabcXYZ019\u0000\u001f\u2028é名😀"
        repeat(20_000) { case ->
            val length = random.nextInt(0, 200)
            val input =
                buildString {
                    repeat(length) {
                        if (random.nextInt(10) == 0) {
                            append(random.nextInt(0, 0xFFFF).toChar())
                        } else {
                            append(alphabet[random.nextInt(alphabet.length)])
                        }
                    }
                }
            val escaped = DiscordMarkdown.escape(input)
            val context = "seed=$seed case=$case input=${input.map { it.code }}"

            // Discord's escape rule drops a backslash before any non-alphanumeric,
            // non-whitespace character. Reading the output that way:
            val shown = StringBuilder()
            var i = 0
            while (i < escaped.length) {
                val ch = escaped[i]
                if (ch == '\\') {
                    assertTrue(i + 1 < escaped.length, "dangling backslash: $context")
                    val next = escaped[i + 1]
                    assertFalse(next.isLetterOrDigit() || next.isWhitespace(), "backslash shown literally: $context")
                    shown.append(next)
                    i += 2
                    continue
                }
                // Anything not escaped is plain text: no markdown or mention character, no line break.
                assertFalse(DiscordMarkdown.isAsciiPunctuation(ch), "unescaped '$ch': $context")
                assertFalse(ch == '\n' || ch == '\r' || ch.isISOControl(), "line break or control: $context")
                shown.append(ch)
                i++
            }

            // ...shows the input, with control characters and line separators as spaces, cut to the cap.
            var expectedInput = input
            if (expectedInput.length > DiscordMarkdown.MAX_VALUE) {
                val keep =
                    if (Character.isHighSurrogate(
                            input[DiscordMarkdown.MAX_VALUE - 1],
                        )
                    ) {
                        DiscordMarkdown.MAX_VALUE - 1
                    } else {
                        DiscordMarkdown.MAX_VALUE
                    }
                expectedInput = input.take(keep)
            }
            val expected =
                expectedInput
                    .map { if (it.isISOControl() || it == '\u2028' || it == '\u2029') ' ' else it }
                    .joinToString("")
            assertEquals(expected, shown.toString(), context)

            // And it survives the JSON body unchanged.
            val body = JsonParser.parseString(DiscordMarkdown.payload(escaped)).asJsonObject
            if (escaped.none { Character.isSurrogate(it) }) {
                assertEquals(escaped, body["content"].asString, context)
            }
        }
    }

    @Test
    fun `truncate never exceeds the limit or ends in a lone escape`() {
        val random = Random(7)
        repeat(2_000) {
            val text =
                buildString {
                    repeat(random.nextInt(1_900, 2_200)) { append(if (random.nextBoolean()) '\\' else 'a') }
                }
            val cut = DiscordMarkdown.truncate(text)
            assertTrue(cut.length <= DiscordMarkdown.MAX_CONTENT)
            if (cut != text) {
                val body = cut.dropLast(1)
                val trailing = body.length - body.trimEnd('\\').length
                assertEquals(0, trailing % 2, "odd trailing backslashes")
            }
        }
    }
}
