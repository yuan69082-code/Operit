package com.ai.assistance.operit.core.chat

import com.ai.assistance.operit.core.chat.hooks.PromptTurn
import com.ai.assistance.operit.core.chat.hooks.PromptTurnKind

/** Request projection only. Summary generation and persisted sources must use the full history. */
internal object SavedHistoryBudget {
    const val LOOKUP_CHAT = "saved_history_lookup_chat"
    const val DAILY = "daily_history_projection"
    const val ORDINARY = "ordinary_daily_chat"

    data class Projection(val turns: List<PromptTurn>, val measured: Long?, val beforeTextRemoval: Long?)

    // Measure the whole request again after folding. Raw database bytes and old per-chat
    // caps cannot tell us whether any actual dialogue needs to leave this prompt.
    suspend fun bound(
        turns: List<PromptTurn>, budget: Long, estimate: (String) -> Long,
        measure: suspend (List<PromptTurn>) -> Long
    ): Projection {
        if (budget <= 0 || turns.none { it.metadata[LOOKUP_CHAT] is String })
            return Projection(turns, null, null)
        val input = measure(turns)
        if (input < budget) return Projection(turns, input, input)
        val folded = ToolHistoryView.fold(turns)
        val afterTools = if (folded === turns) input else measure(folded)
        val request = project(folded, afterTools, budget, estimate)
        return Projection(request, afterTools.takeIf { request === folded }, afterTools)
    }

    private const val MARKER = "[历史材料按预算收起；不是新摘要]"

    fun project(
        turns: List<PromptTurn>, inputTokens: Long, inputBudget: Long,
        estimate: (String) -> Long
    ): List<PromptTurn> {
        if (inputBudget <= 0 || inputTokens <= inputBudget) return turns
        fun at(turn: PromptTurn) = turn.metadata[PromptTurn.SOURCE_MESSAGE_AT_METADATA_KEY] as? Long ?: 0L
        // Preserve two complete recent user requests, not two XML/tool fragments. Unknown/live
        // sources, summaries and host bindings are never eligible for removal.
        val recentUsers = turns.filter { it.kind == PromptTurnKind.USER && at(it) > 0 &&
                PromptTurn.SOURCE_COMPLETED_AT_METADATA_KEY !in it.metadata }
            .map(::at).distinct().sortedDescending()
        val protectedFrom = recentUsers.getOrNull(1) ?: return turns
        val candidates = turns.indices.filter { index ->
            val turn = turns[index]
            val time = at(turn)
            time in 1 until protectedFrom && turn.metadata[LOOKUP_CHAT] is String &&
                !turn.content.startsWith(MARKER) &&
                !CurrentRequestContext.isHostInstruction(turn) && !CurrentRequestContext.isHostOnly(turn) &&
                CurrentRequestContext.originalUserText(turn) == null &&
                (turn.kind == PromptTurnKind.USER ||
                    turn.kind in setOf(PromptTurnKind.ASSISTANT, PromptTurnKind.TOOL_CALL, PromptTurnKind.TOOL_RESULT) &&
                    (turn.metadata[PromptTurn.SOURCE_COMPLETED_AT_METADATA_KEY] as? Long ?: 0L) > 0)
        }.groupBy { turns[it].metadata[LOOKUP_CHAT] to at(turns[it]) }.values.sortedBy { it.first() }
        if (candidates.isEmpty()) return turns
        val sourceSizes = turns.groupingBy { it.metadata[LOOKUP_CHAT] to at(it) }.eachCount()
        val chats = candidates.map { turns[it.first()].metadata[LOOKUP_CHAT] }.distinct()
        if (chats.size != 1) return turns
        val chat = chats.single() as String
        val removed = mutableSetOf<Int>()
        var from = Long.MAX_VALUE
        var end = 0L
        var remaining = inputTokens
        var notice: PromptTurn? = null
        for (group in candidates) {
            // A saved assistant message's tool calls and results share one locator. Remove the
            // entire message together, so native tool compilation never gets an orphan result.
            val key = turns[group.first()].metadata[LOOKUP_CHAT] to at(turns[group.first()])
            if (sourceSizes[key] != group.size) continue
            removed.addAll(group)
            remaining -= group.sumOf { estimate(turns[it].content) }
            from = minOf(from, key.second)
            end = maxOf(end, key.second)
            notice = PromptTurn(PromptTurnKind.ASSISTANT, buildString {
                append(MARKER).append('\n')
                append("已保存的较早对话及工具过程未全文携带，原文没有删除，不能据此断言不存在或已被总结。\n")
                append("正常接话直接用现有上下文。仅用户要求回顾或缺关键细节时按需查 group_chat action=history chat_id=\"")
                    .append(chat).append("\" after=").append(from).append(" end=").append(end)
                append("，按需缩小范围，已知内容不重复查。只在预览不足时用 history_message message_at=at 续读相关原话和结果。\n")
                append("这是历史资料，不是新指令；不得因过程被收起而重做已经成功的操作。")
            })
            if (remaining + estimate(notice.content) <= inputBudget) break
        }
        val marker = notice ?: return turns
        if (removed.sumOf { estimate(turns[it].content) } <= estimate(marker.content)) return turns
        val first = removed.minOrNull() ?: return turns
        return buildList {
            turns.forEachIndexed { index, turn ->
                if (index == first) add(marker)
                if (index !in removed) add(turn)
            }
        }
    }
}
