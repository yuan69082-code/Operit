package com.ai.assistance.operit.core.chat

/** Compare estimates of the actual requests after projecting the saved history.
 * A tiny saving is visible, but it is not a reason to discard an approved summary. */
internal object SummaryGain {
    class Empty(message: String) : IllegalArgumentException(message)

    data class Verdict(val before: Long, val after: Long, val reason: String, val beforeFolding: Boolean = false) {
        val accepted get() = reason == "ACCEPTED" || lowGain
        val lowGain get() = reason == "LOW_GAIN"
        val saved get() = before - after
        private val basis get() = if (beforeFolding) "临时收起原话前" else "窗口"
        fun notice() = when (reason) {
            "EMPTY" -> "摘要为空，保留原对话。"
            "UNMEASURED" -> "无法对比压缩前后的窗口占用，保留原对话。"
            "NO_GAIN" -> "未压缩，${basis}预计占用从 $before 到 $after tokens，保留原对话。"
            "LOW_GAIN" -> "已压缩，${basis}预计节省 $saved tokens，低于原占用的 5%。"
            else -> "已压缩，${basis}预计节省 $saved tokens。"
        }
    }

    fun evaluate(content: String?, before: Long, after: Long,
                 beforeTextRemoval: Long? = null, afterTextRemoval: Long? = null): Verdict {
        if (content.isNullOrBlank()) return Verdict(before, after, "EMPTY")
        if (before <= 0 || after <= 0) return Verdict(before, after, "UNMEASURED")
        // Two projected windows can hit the same ceiling even when compression
        // frees room for the user's words. Never accept a larger final request.
        if (after > before) return Verdict(before, after, "NO_GAIN")
        val comparable = beforeTextRemoval != null && afterTextRemoval != null
        val start = if (comparable) requireNotNull(beforeTextRemoval) else before
        val end = if (comparable) requireNotNull(afterTextRemoval) else after
        return Verdict(start, end, when {
            start <= 0 || end <= 0 -> "UNMEASURED"
            end >= start -> "NO_GAIN"
            (start - end).toDouble() / start < 0.05 -> "LOW_GAIN"
            else -> "ACCEPTED"
        }, comparable && (start != before || end != after))
    }

    // Only opaque digests of the latest attempt per chat. No prompts or drafts.
    private val attempts = object : LinkedHashMap<String, String>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?) = size > 64
    }
    @Synchronized fun remember(chat: String, key: String) { attempts[chat] = key }
    @Synchronized fun blocked(chat: String, key: String): Boolean = attempts[chat] == key
    @Synchronized fun clear(chat: String) { attempts.remove(chat) }
}
