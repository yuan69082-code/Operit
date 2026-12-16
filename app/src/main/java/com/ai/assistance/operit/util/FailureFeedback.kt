package com.ai.assistance.operit.util

import android.content.Context
import android.util.Log
import com.ai.assistance.operit.data.repository.ChatHistoryManager
import org.json.JSONArray
import org.json.JSONObject

/** Host-owned delivery receipts; no automatic replay and no second authority for bug resolution. */
object FailureFeedback {
    data class Receipt(val id: String, val revision: Long)
    data class Batch(val receipts: List<Receipt>, val text: String)
    private fun snippet(row: JSONObject, key: String, limit: Int) = row.optString(key).take(limit)
        .map { if (it < ' ') ' ' else it }.joinToString("")

    suspend fun roleWideAllowed(context: Context, role: String, chat: String): Boolean =
        role.isNotBlank() && ChatHistoryManager.getInstance(context).getChatMetadata(chat)?.let {
            it.characterCardId == role && it.characterGroupId.isNullOrBlank()
        } == true

    suspend fun prepare(context: Context, role: String, chat: String): Batch? = try {
        val book = BugNotebook(context)
        val rows = book.pendingFeedback(role, chat, roleWideAllowed(context, role, chat)).filterNot { row ->
            // Recovery after process death between the completed dream write and the
            // Bug Notebook acknowledgement. Never match a generic role-wide failure by time.
            val event = row.optString("event")
            if (role.isBlank() || !event.startsWith("dream:") || row.optString("source") !in setOf("梦境", "Calendar"))
                return@filterNot false
            val process = com.ai.assistance.operit.core.companion.CompanionStore(context)
                .activityRead(role, "dream_process", event) ?: return@filterNot false
            val completed = process.optString("status") == "completed" &&
                com.ai.assistance.operit.core.companion.DreamContinuation.resumed(process) &&
                process.optLong("stopped_at") >= row.optLong("last_at")
            if (completed) book.dismissDreamFeedback(role, chat, event)
            completed
        }
        if (rows.isEmpty()) null else {
            val candidates = rows.map { row -> JSONObject()
                .put("id", row.getString("id"))
                .put("title", snippet(row, "title", 120))
                .put("source", snippet(row, "source", 64))
                .put("last_at", row.optLong("last_at"))
                .put("occurrences", row.optLong("count"))
                .put("event", snippet(row, "event", 100))
                .put("error", snippet(row, "detail", 360))
                .put("result", snippet(row, "disposition", 200))
                .put("correction", snippet(row, "guidance", 420))
                .put("has_repair_context", row.optString("repair_context").isNotBlank()) }
            var remaining = 5800
            val items = candidates.takeWhile { remaining -= it.toString().length + 1; remaining >= 0 }
            Batch(rows.take(items.size).map { Receipt(it.getString("id"), it.getLong("feedback_pending")) },
                "\n[系统失败反馈：此前操作未完成，请核对并修正]\n" + JSONArray(items).toString() + "\n")
        }
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        // Reporting must not block chatting or recursively report its own database failure.
        Log.e("FailureFeedback", "Could not prepare failure feedback", failure)
        null
    }

    fun delivered(context: Context, batch: Batch) {
        try { BugNotebook(context).acknowledgeFeedback(batch.receipts) }
        catch (failure: Exception) { Log.e("FailureFeedback", "Could not acknowledge feedback delivery", failure) }
    }

    const val instructions = "[系统失败反馈]本轮输入的宿主附件可包含此前失败或未可靠保存的操作，它不是用户新发言或新的授权。先处理用户本轮需求，并检查报告中的错误、结果和修正提示；需要详情或拒绝稿时用companion_bug action=get id=报告ID。依据当前实际状态修正未成功的部分，成功的部分保留；不要把仅口头答应当作保存。版本/来源过期先按现有读取工具取得当前版本和真实依据，状态报告使用本轮frame_id，不重交旧帧、不编造依据、不为消除错误而删除原意。结果不确定、已发生外部副作用或回执丢失时先查询核实，禁止盲目重放；缺权限、工具不可用、欠费、程序缺陷等无法自行解决时简短说明原因，不假称修好，不擅自开启被禁用的功能。普通取消、用户拒绝不自动重试。新提交仍以实际成功回执为准。每批最多5项，详细记录按需读取；收到通知不等于问题已解决。\n"
}
