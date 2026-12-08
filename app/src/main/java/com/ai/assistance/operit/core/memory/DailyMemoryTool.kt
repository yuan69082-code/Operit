package com.ai.assistance.operit.core.memory

import android.content.Context
import org.json.JSONObject

/** Actor/chat are supplied by the host's authenticated private tool context. */
internal object DailyMemoryTool {
    fun contract() = JSONObject().put("rules", DailyMemoryContract.instructions)
        .put("actions", "status|sources|source|pool|pool_item|get|history|batches|retry_collection|operations|receipt|retry|repair_index|save|contract")
        .put("read", "sources/pool: details={day?:YYYY-MM-DD}, offset按next_offset续读；source/pool_item/receipt: id指定当前助手记录。get/history: id为正式记忆UUID，get返回当前版本及分页来源，history分页旧版本。列表为节选，原文按ID读取。")
        .put("evidence", "[{source:来源ID,start:本片段内UTF-16字符位置,quote:逐字原文}]；已入库标记按point_id，不按整条消息。")
        .put("save", "details={operation_id:本次唯一ID,memory:{title:标题,text:正文,kind:event|fact|interpretation|commitment|account|self_experience,tags:[主题词],importance:0..1,layer:1..3,protected:true或false,state:active|resolved|uncertain},evidence:[{source,start,quote}],reason:原因,change:development|correction|explanation|repair|recall|uncertain}。修订另加target_uuid和expected_version。不同日期事件分开保存，不能仅因主题相同覆盖。约定、账目、重要转折和未完成目标应保护；当前状态仍由原模块持有。保存后核对receipt，未提交成功才能改同一operation_id的内容。")
        .put("recovery", "operations分页尚未确认的提交；receipt用id核对；retry用id按持久请求继续原操作，不重写原请求。repair_index每次仅补一条待建索引，索引未成功不重存正文。失败仍保留待处理，已完成的不重放。")
        .put("collection_recovery", "batches分页查看辅助收集错误；每批当场最多修正3次，连续3轮仍失败会停止自动请求、保留原话。确认模型配置/所报原因后可用retry_collection和批次id恢复；不要无理由循环触发。")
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
                for (i in 0 until evidence.length()) {
                    val point = evidence.getJSONObject(i)
                    markers.put(JSONObject().put("point_id", point.getString("point_id"))
                        .put("overlapping_saved_points", store.evidenceMarkers(actor, point.getString("source"), point.getInt("start"),
                            point.getInt("start") + point.getString("quote").length))
                        .put("meaning", "片段重叠提示核对；不是宣布整段或整条消息已经保存"))
                }
                item.put("markers", markers)
            }
            "receipt" -> store.receipt(actor, requiredId())
            "operations" -> store.pendingOperations(actor, offset)
            "batches" -> store.batches(actor, offset)
            "retry_collection" -> { store.retryBatch(actor, requiredId()); store.status(actor) }
            "retry" -> DailyMemoryPublisher(context).save(actor, store.operationRequest(actor, requiredId()))
            "repair_index" -> {
                DailyMemoryPublisher(context).repairNextIndex(actor)
                store.status(actor)
            }
            "save" -> DailyMemoryPublisher(context).save(actor, details)
            "get", "history" -> {
                require(offset >= 0)
                val row = requireNotNull(com.ai.assistance.operit.data.repository.MemoryRepository(context, store.profile(actor)).findMemoryByUuid(requiredId())) { "正式记忆不存在" }
                require(row.properties.any { it.key == "daily:actor" && it.value == actor }) { "此记录归属尚未核对，须先迁移确认" }
                if (action == "history") com.ai.assistance.operit.data.repository.MemoryHistory.page(row, offset)
                else {
                    val sources = row.properties.filter { it.key.startsWith("daily:source:") }
                    JSONObject().put("uuid", row.uuid).put("version", com.ai.assistance.operit.data.repository.MemoryHistory.version(row))
                        .put("title", row.title).put("text", row.content).put("importance", row.importance)
                        .put("metadata", store.record(actor, row.uuid) ?: JSONObject.NULL)
                        .put("evidence", org.json.JSONArray(sources.drop(offset).take(12).map { JSONObject(it.value) }))
                        .put("next_offset", if (sources.size > offset + 12) offset + 12 else JSONObject.NULL)
                        .put("not_new_occurrence", true)
                }
            }
            else -> throw DailyMemoryContract.Issue("action", "未知操作；先读 contract")
        }
    }
}
