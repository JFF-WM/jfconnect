package app.jfconnect

/**
 * Typed characters to the key names VirtualInput.press_key understands ("KEY_A", "S-KEY_1").
 * Assumes a US layout on the PC, like the web UI did; a character with no key is skipped.
 */
object Keys {
    private val plain = mapOf(
        ' ' to "KEY_SPACE",
        '\n' to "KEY_ENTER",
        '\t' to "KEY_TAB",
        '`' to "KEY_GRAVE",
        '-' to "KEY_MINUS",
        '=' to "KEY_EQUAL",
        '[' to "KEY_LEFTBRACE",
        ']' to "KEY_RIGHTBRACE",
        '\\' to "KEY_BACKSLASH",
        ';' to "KEY_SEMICOLON",
        '\'' to "KEY_APOSTROPHE",
        ',' to "KEY_COMMA",
        '.' to "KEY_DOT",
        '/' to "KEY_SLASH",
    )

    private val shifted = mapOf(
        '~' to "KEY_GRAVE",
        '!' to "KEY_1",
        '@' to "KEY_2",
        '#' to "KEY_3",
        '$' to "KEY_4",
        '%' to "KEY_5",
        '^' to "KEY_6",
        '&' to "KEY_7",
        '*' to "KEY_8",
        '(' to "KEY_9",
        ')' to "KEY_0",
        '_' to "KEY_MINUS",
        '+' to "KEY_EQUAL",
        '{' to "KEY_LEFTBRACE",
        '}' to "KEY_RIGHTBRACE",
        '|' to "KEY_BACKSLASH",
        ':' to "KEY_SEMICOLON",
        '"' to "KEY_APOSTROPHE",
        '<' to "KEY_COMMA",
        '>' to "KEY_DOT",
        '?' to "KEY_SLASH",
    )

    fun forChar(c: Char): String? = when (c) {
        in 'a'..'z' -> "KEY_${c.uppercaseChar()}"
        in 'A'..'Z' -> "S-KEY_$c"
        in '0'..'9' -> "KEY_$c"
        else -> plain[c] ?: shifted[c]?.let { "S-$it" }
    }

    /** True when every character has a key; otherwise the text has to be pasted on the PC (type_text). */
    fun canType(text: String): Boolean = text.all { forChar(it) != null }
}
