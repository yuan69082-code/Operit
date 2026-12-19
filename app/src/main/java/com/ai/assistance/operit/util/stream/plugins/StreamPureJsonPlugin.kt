package com.ai.assistance.operit.util.stream.plugins

/**
 * A stream processing plugin to identify JSON structures and extract only their content, filtering
 * out all structural characters (`{}[]",:`).
 *
 * This plugin intelligently parses a JSON object or array and emits only the meaningful content
 * (keys and values) as a stream of characters.
 */
class StreamPureJsonPlugin : BaseJsonPlugin() {
    private var escapedContent = false

    override fun reset() {
        super.reset()
        escapedContent = false
    }

    /**
     * Determines whether a character should be emitted based on whether it is part of the JSON
     * content or a structural character.
     * @return `true` for content characters, `false` for structural characters.
     */
    override fun shouldEmit(c: Char): Boolean {
        // The parser has already toggled inString for a delimiter. Filter both
        // delimiters, but emit a quoted character (including a literal slash) once.
        if (escapedContent) {
            escapedContent = false
            return true
        }
        if (c == '"') return false
        if (inString) {
            escapedContent = c == '\\'
            return !escapedContent
        }
        return c !in "{}[]:," && !c.isWhitespace()
    }
}
