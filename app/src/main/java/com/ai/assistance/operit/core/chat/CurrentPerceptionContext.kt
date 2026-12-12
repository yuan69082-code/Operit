package com.ai.assistance.operit.core.chat

import com.ai.assistance.operit.core.chat.hooks.PromptTurn
import com.ai.assistance.operit.core.chat.hooks.PromptTurnKind

/** Automatic device observations are current context, not a growing screen transcript. */
internal object CurrentPerceptionContext {
    private val attachment = Regex(
        """<attachment\b([^>]*)>([\s\S]*?)</attachment>""",
        RegexOption.IGNORE_CASE
    )
    private val automaticId = Regex(
        """(?:^|\s)id\s*=\s*["']message_insert_extra_(?:bundle|time|battery|weather|location|notifications)_""",
        RegexOption.IGNORE_CASE
    )
    private val memorySection = Regex("""(?:^|\r?\n)(?:【相关记忆】|\[Related Memories\])""")
    private val sizeAttribute = Regex("""\s+size\s*=\s*(?:"[^"]*"|'[^']*')""", RegexOption.IGNORE_CASE)

    fun retainLatest(turns: List<PromptTurn>): List<PromptTurn> {
        // A new input with sensing disabled must not revive a previous screen observation.
        // Tool continuations have no new USER turn, so the current wake's snapshot stays available.
        val latest = turns.indexOfLast { it.kind == PromptTurnKind.USER }
        if (latest < 0) return turns
        val seen = mutableSetOf<String>()
        val result = turns.toMutableList()
        for (index in latest downTo 0) {
            val turn = turns[index]
            if (turn.kind != PromptTurnKind.USER) continue
            val content = attachment.replace(turn.content) { match ->
                val attributes = match.groupValues[1]
                if (!automaticId.containsMatchIn(attributes)) return@replace match.value
                val body = match.groupValues[2]
                val memory = memorySection.findAll(body).lastOrNull()
                val memories = if (memory == null) "" else
                    MemoryRequestSelection.uniqueEntries(body.substring(memory.range.last + 1), seen)
                when {
                    index == latest -> match.value
                    turn.metadata[SavedHistoryBudget.DAILY] == true -> ""
                    memory == null || memories.isBlank() -> ""
                    else -> "<attachment" + sizeAttribute.replace(attributes, "") + ">" +
                        memory.value.trimStart() + memories + "</attachment>"
                }
            }
            if (index != latest && content != turn.content) result[index] = turn.copy(content = content)
        }
        return result
    }
}
