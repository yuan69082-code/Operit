package com.ai.assistance.operit.data.repository

/** Local selection hints, not a semantic assertion about the user or an extra model call. */
internal object RecallPlan {
    enum class Need { DETAIL, PERSON, HISTORY, PROGRESS, RELATED }
    fun need(input: String): Need = when {
        Regex("(以前.*现在|从.*到现在|这[一几半].*[年月]|一直以来|变化过程|怎么变|如何变|历程|这些年|long.term|over time|history of)", RegexOption.IGNORE_CASE).containsMatchIn(input) -> Need.HISTORY
        Regex("(进展|进度|做到哪|接着做|继续.*项目|约定.*怎样|ongoing|progress|where.*left off|^(继续|接着|然后呢|continue)$)", RegexOption.IGNORE_CASE).containsMatchIn(input.trim()) -> Need.PROGRESS
        Regex("(还记得.{1,24}[吗不？?]|认识.{1,24}[吗不？?]|这个人|她是谁|他是谁|who is|remember.{1,24}[?])", RegexOption.IGNORE_CASE).containsMatchIn(input) -> Need.PERSON
        Regex("(几点|哪天|什么时候|那次|上次|加了什么|绕路|what time|last time)", RegexOption.IGNORE_CASE).containsMatchIn(input) -> Need.DETAIL
        else -> Need.RELATED
    }

    /** Candidates must already be relevant. Only broad queries reserve useful temporal variety.
     * No fixed age quota: unknown dates and unrelated items never manufacture a timeline. */
    fun <T> choose(ranked: List<T>, input: String, limit: Int, at: (T) -> Long): List<T> {
        require(limit > 0)
        if (need(input) == Need.PROGRESS) return ranked.sortedByDescending(at).take(limit)
        if (ranked.size <= limit || need(input) !in setOf(Need.HISTORY, Need.PERSON)) return ranked.take(limit)
        val dated = ranked.filter { at(it) > 0 }
        val start = dated.minByOrNull(at)
        val end = dated.maxByOrNull(at)
        val diverse = (listOf(ranked.first()) + listOfNotNull(start, end) + ranked).distinct().take(limit)
        return diverse
    }

    fun memoryTime(memory: com.ai.assistance.operit.data.model.Memory): Long =
        memory.properties.filter { it.key.startsWith(MemoryHistory.MESSAGE) }
            .minOfOrNull { org.json.JSONObject(it.value).getLong("message_at") } ?: memory.createdAt.time
}
