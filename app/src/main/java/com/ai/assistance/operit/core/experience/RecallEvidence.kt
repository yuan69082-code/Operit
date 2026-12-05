package com.ai.assistance.operit.core.experience

import android.content.Context
import com.ai.assistance.operit.util.AppLogger
import org.json.JSONObject

/** Records the exact recall segment supplied to this request, never a later re-run of retrieval. */
class RecallEvidence(private val context: Context) {
    private val store = RequestEvidenceStore(context, RequestEvidenceStore.RECALL)
    fun save(chatId: String, sentAt: Long, roleId: String?, content: String) {
        RequestDiagnostics(context).begin(chatId, sentAt, roleId)
        try {
            store.put("$chatId:$sentAt:${roleId.orEmpty()}", JSONObject()
                .put("role", roleId).put("strategy", "旧日回声标题召回")
                .put("content", content).toString())
        } catch (e: Exception) { AppLogger.e("RecallEvidence", "Cannot persist recall evidence", e) }
    }

    /** Update the existing request receipt from actual selection; never re-run retrieval. */
    suspend fun selected(frame: com.ai.assistance.operit.core.companion.InternalStateFrame) = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val key = RequestDiagnostics(context).active(frame.chatId, frame.roleId) ?: return@withContext
        try {
            val content = org.json.JSONArray(frame.materialSources.values.map { JSONObject(it) }).toString()
            val decisions = org.json.JSONArray((frame.materialDecisions + frame.attachmentDecisions).map { JSONObject(it) })
            RequestDiagnostics(context).append(key, "memory_selection", decisions.toString())
            store.put(key, JSONObject().put("role", frame.roleId)
                .put("strategy", "主体统一预算材料；工具正文仍见原返回")
                .put("content", content + "\n选择与省略：\n" + decisions).put("frame_id", frame.id).toString())
        } catch (e: Exception) { AppLogger.e("RecallEvidence", "Cannot persist selected material evidence", e) }
    }
    fun read(chatId: String, sentAt: Long, roleId: String? = null): String? {
        val prefix = "$chatId:$sentAt:"
        val rows = if (roleId == null) store.valuesWithPrefix(prefix) else listOfNotNull(store.get(prefix + roleId))
        if (rows.isEmpty()) return null
        return rows.joinToString("\n\n") {
            val record = JSONObject(it)
            val content = record.getString("content")
            "方式：${record.getString("strategy")}\n" + if (content.isBlank()) "本次未注入旧日回声。" else content
        }
    }
}
