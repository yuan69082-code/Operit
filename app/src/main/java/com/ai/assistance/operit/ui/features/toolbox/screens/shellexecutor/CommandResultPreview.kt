package com.ai.assistance.operit.ui.features.toolbox.screens.shellexecutor

/** Use a small prefix for the overview. Leave the captured output intact in the detail. */
internal fun commandResultPreview(stdout: String, stderr: String): String {
    val source = stdout.ifBlank { stderr }
    val length = minOf(source.length, 360)
    val end = if (length > 0 && length < source.length && source[length - 1].isHighSurrogate()) length - 1 else length
    val lines = source.take(end).lineSequence().iterator()
    val summary = buildList {
        repeat(3) { if (lines.hasNext()) add(lines.next()) }
    }.joinToString("\n").trimEnd()
    val hasMore = end <= source.indexOfLast { !it.isWhitespace() } || lines.asSequence().any(String::isNotBlank)
    return if (hasMore) "$summary…" else summary
}
