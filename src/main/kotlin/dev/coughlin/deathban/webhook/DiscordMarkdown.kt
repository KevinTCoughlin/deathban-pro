package dev.coughlin.deathban.webhook

/**
 * Text for a Discord message `content`. Values such as player names, team names and
 * admin names are escaped before they go into an owner-written template, so they cannot
 * add formatting, links, headings, quotes or mention syntax.
 */
object DiscordMarkdown {
    /** Discord's limit for a message's content. */
    const val MAX_CONTENT = 2000

    /** Longest single inserted value, before escaping. */
    const val MAX_VALUE = 128

    private val PLACEHOLDER = Regex("\\{([a-z_]+)\\}")

    /**
     * Discord's markdown (simple-markdown) treats a backslash before any character that is
     * not a letter, digit or whitespace as an escape, and shows that character as itself.
     * Escaping all ASCII punctuation therefore renders the value unchanged while none of
     * it can start bold, italics, spoilers, code, quotes, headings, lists, masked links,
     * `<@id>` / `<#id>` / `<t:...>` tags or emoji.
     * Line breaks and other control characters become spaces, so a value cannot start a
     * new line in the template (a `> quote`, `# heading` or `-# subtext`).
     */
    fun escape(value: String): String {
        val limited =
            when {
                value.length <= MAX_VALUE -> value
                Character.isHighSurrogate(value[MAX_VALUE - 1]) -> value.take(MAX_VALUE - 1)
                else -> value.take(MAX_VALUE)
            }
        val out = StringBuilder(limited.length * 2)
        for (ch in limited) {
            when {
                ch.isISOControl() || ch == '\u2028' || ch == '\u2029' -> out.append(' ')
                isAsciiPunctuation(ch) -> out.append('\\').append(ch)
                else -> out.append(ch)
            }
        }
        return out.toString()
    }

    internal fun isAsciiPunctuation(ch: Char): Boolean = ch in '!'..'/' || ch in ':'..'@' || ch in '['..'`' || ch in '{'..'~'

    /**
     * Fills `{name}` placeholders in [template] with escaped [values] in one pass, so a
     * value that looks like a placeholder is not expanded again. Unknown placeholders are
     * left as they are. The result is cut to [MAX_CONTENT].
     */
    fun render(
        template: String,
        values: Map<String, String>,
    ): String {
        val filled =
            PLACEHOLDER.replace(template) { match ->
                values[match.groupValues[1]]?.let(::escape) ?: match.value
            }
        return truncate(filled)
    }

    /** Cuts [text] to [MAX_CONTENT] without leaving a dangling escape or half a surrogate pair. */
    fun truncate(text: String): String {
        if (text.length <= MAX_CONTENT) return text
        var cut = MAX_CONTENT - 1
        if (Character.isHighSurrogate(text[cut - 1])) cut--
        var head = text.substring(0, cut)
        // An odd run of trailing backslashes would escape the ellipsis.
        val trailing = head.length - head.trimEnd('\\').length
        if (trailing % 2 == 1) head = head.dropLast(1)
        return "$head…"
    }

    /** A JSON string literal for [text]. */
    fun jsonString(text: String): String {
        val out = StringBuilder(text.length + 2).append('"')
        for (ch in text) {
            when (ch) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                else ->
                    if (ch < ' ' || ch == '\u2028' || ch == '\u2029') {
                        out.append("\\u").append(ch.code.toString(16).padStart(4, '0'))
                    } else {
                        out.append(ch)
                    }
            }
        }
        return out.append('"').toString()
    }

    /**
     * The webhook request body. `allowed_mentions.parse` is empty, so nothing in the
     * message, including an owner's template, can ping @everyone, @here, a role or a user.
     */
    fun payload(content: String): String = """{"content":${jsonString(content)},"allowed_mentions":{"parse":[]}}"""
}
