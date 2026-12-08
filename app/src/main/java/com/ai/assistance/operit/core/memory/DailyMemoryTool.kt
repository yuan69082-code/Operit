package com.ai.assistance.operit.core.memory

import android.content.Context
import org.json.JSONObject

/** Actor/chat are supplied by the host's authenticated private tool context. */
internal object DailyMemoryTool {
    fun contract() = JSONObject().put("rules", DailyMemoryContract.instructions)
        .put("actions", "status|sources|source|pool|pool_item|receipt|contract")
        .put("read", "sources/pool: details={day?:YYYY-MM-DD}, offset按next_offset续读；source/pool_item/receipt: id指定当前助手记录。列表为节选，原文按ID读取。")
        .put("evidence", "[{source:来源ID,start:本片段内UTF-16字符位置,quote:逐字原文}]；已入库标记按point_id，不按整条消息。")
        .put("limits", JSONObject().put("page", DailyMemoryContract.PAGE).put("source_chars", DailyMemoryContract.SOURCE_CHARS)
            .put("batch_input_chars", DailyMemoryContract.INPUT_CHARS).put("response_chars", DailyMemoryContract.RESPONSE_CHARS)
            .put("correction_attempts", DailyMemoryContract.MAX_ATTEMPTS))

    suspend fun execute(context: Context, actor: String, action: String, id: String?, details: JSONObject, offset: Int): JSONObject {
        if (action == "contract") return contract()
        val store = DailyMemoryStore(context)
        if (action == "status") return store.status(actor)
        require(store.enabled(actor)) { "本助手尚未启用当日记忆，先在记忆设置查看接管状态" }
        fun requiredId() = requireNotNull(id?.takeIf { it.isNotBlank() }) { "需要 id；先分页查询取得当前助手的ID" }
        return when (action) {
            "sources" -> store.sources(actor, details.optString("day").ifBlank { null }, offset)
            "source" -> store.source(actor, requiredId())
            "pool" -> store.pool(actor, details.optString("day").ifBlank { null }, offset)
            "pool_item" -> store.draft(actor, requiredId()).also { item ->
                val evidence = item.getJSONObject("payload").getJSONArray("evidence")
                val markers = org.json.JSONArray()
                (0 until evidence.length()).map { evidence.getJSONObject(it).getString("point_id") }.distinct().forEach { point ->
                    markers.put(JSONObject().put("point_id", point).put("already_saved", store.pointMarkers(actor, point)))
                }
                item.put("markers", markers)
            }
            "receipt" -> store.receipt(actor, requiredId())
            else -> throw DailyMemoryContract.Issue("action", "未知操作；先读 contract")
        }
    }
}
