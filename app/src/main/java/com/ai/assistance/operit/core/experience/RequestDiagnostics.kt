package com.ai.assistance.operit.core.experience

import android.content.Context
import com.ai.assistance.operit.data.model.ToolResult
import com.ai.assistance.operit.util.AppLogger
import org.json.JSONArray
import org.json.JSONObject

/** Sidecar telemetry only: never changes tool results, retrieval or model input. */
class RequestDiagnostics(context: Context) {
    private val store = RequestEvidenceStore(context, RequestEvidenceStore.DIAGNOSTICS)
    fun begin(chat: String, sentAt: Long, role: String?) = guarded {
        val key = "$chat:$sentAt:${role.orEmpty()}"
        store.putAll(mapOf("active:$chat:${role.orEmpty()}" to key,
            key to JSONObject().put("role", role).put("events", JSONArray()).toString()))
    }
    fun active(chat: String?, role: String?): String? {
        if (chat == null) return null
        return synchronized(lock) {
            // Receipt migration/read failures must not stop the model request that
            // this optional diagnostic describes. The original files remain retryable.
            try { store.get("active:$chat:${role.orEmpty()}") }
            catch (e: Exception) {
                AppLogger.e("RequestDiagnostics", "Cannot read active request evidence", e)
                null
            }
        }
    }
    fun append(key: String?, stage: String, detail: String) = guarded {
        if (key != null) {
            store.update(key) { current ->
                val doc = JSONObject(requireNotNull(current))
                val rows = doc.getJSONArray("events")
                rows.put(JSONObject().put("time", System.currentTimeMillis()).put("stage", stage).put("detail", detail.take(60000) + if (detail.length > 60000) "\n[显示已截断，完整结果见原消息工具记录]" else ""))
                doc.toString()
            }
        }
    }
    fun tool(key: String?, result: ToolResult) {
        append(key, "工具执行", "${result.toolName}：${if (result.success) "成功" else "失败"}\n${result.error.orEmpty()}")
        if (result.toolName in setOf("query_memory", "get_memory_by_title", "search_memory", "memory_query")) {
            append(key, "实际记忆返回", result.result.toString())
        }
    }
    fun read(chat: String, sentAt: Long, role: String? = null): String? {
        val prefix = "$chat:$sentAt:"
        val documents = if (role == null) store.valuesWithPrefix(prefix) else listOfNotNull(store.get(prefix + role))
        if (documents.isEmpty()) return null
        return documents.joinToString("\n\n") { text ->
            val rows = JSONObject(text).getJSONArray("events")
            (0 until rows.length()).joinToString("\n\n") { i ->
                val row = rows.getJSONObject(i)
                java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date(row.getLong("time"))) +
                    " · " + row.getString("stage") + "\n" + row.getString("detail")
            }
        }
    }
    private fun guarded(block: () -> Unit) { synchronized(lock) {
        try { block() } catch (e: Exception) { AppLogger.e("RequestDiagnostics", "Cannot persist request evidence", e) }
    } }
    companion object {
        private val lock = Any()
        /** Background memory extraction is chat-scoped; no memory text is copied into receipts. */
        fun append(context: Context, chat: String, stage: String, detail: String) {
            val trace = RequestDiagnostics(context)
            trace.guarded {
                val keys = trace.store.valuesWithPrefix("active:$chat:").distinct()
                keys.forEach { trace.append(it, stage, detail) }
            }
        }
    }
}
