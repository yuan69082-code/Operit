package com.ai.assistance.operit.core.memory

import android.content.Context
import com.ai.assistance.operit.data.repository.MemoryChangePlan
import com.ai.assistance.operit.data.repository.MemoryHistory
import com.ai.assistance.operit.data.repository.MemoryRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/** Reuses the graph's transaction/receipt. A crash between stores only leaves acknowledgement
 * pending; the exact ObjectBox receipt prevents duplicate formal writes on recovery. */
internal class DailyMemoryPublisher(private val context: Context) {
    companion object { private val locks = ConcurrentHashMap<String, Mutex>() }

    suspend fun save(actor: String, request: JSONObject): JSONObject = locks.computeIfAbsent(actor) { Mutex() }.withLock {
        val store = DailyMemoryStore(context)
        require(store.enabled(actor)) { "本助手尚未启用当日记忆" }
        DailyMemoryContract.keys(request, setOf("operation_id", "memory", "evidence", "target_uuid", "expected_version", "reason", "change"))
        val op = DailyMemoryContract.text(request, "operation_id", 160)
        val reason = DailyMemoryContract.text(request, "reason", 800)
        val change = DailyMemoryContract.choice(request, "change", setOf("development", "correction", "explanation", "repair", "recall", "uncertain"))
        val memory = request.optJSONObject("memory") ?: throw DailyMemoryContract.Issue("memory", "需要固定格式对象，先读contract")
        DailyMemoryContract.keys(memory, setOf("title", "text", "kind", "tags", "importance", "layer", "protected", "state"))
        val title = DailyMemoryContract.text(memory, "title", 160)
        val text = DailyMemoryContract.text(memory, "text", 2400)
        val kind = DailyMemoryContract.choice(memory, "kind", DailyMemoryContract.kinds)
        val layer = DailyMemoryContract.integer(memory, "layer", 1, 3)
        val weight = memory.opt("importance")
        require(weight is Number && weight.toDouble().isFinite() && weight.toDouble() in 0.0..1.0) { "memory.importance 需要0..1的数字" }
        require(memory.opt("protected") is Boolean) { "memory.protected 需要true或false" }
        DailyMemoryContract.choice(memory, "state", setOf("active", "resolved", "uncertain"))
        require(memory.getBoolean("protected") || kind != "account" && (kind != "commitment" || memory.getString("state") == "resolved")) {
            "memory.protected：账目与未确认解决的约定须保护；到期不等于已经解决"
        }
        val tags = DailyMemoryContract.array(memory, "tags", max = 8).let { a -> (0 until a.length()).map {
            val tag = a.opt(it); require(tag is String && tag.isNotBlank() && tag.length <= 40) { "memory.tags 须为最多8个短主题词" }; tag
        } }
        val e = DailyMemoryContract.array(request, "evidence", 1)
        val sources = (0 until e.length()).map { DailyMemoryContract.text(e.getJSONObject(it), "source", 200) }.distinct()
            .associateWith { store.source(actor, it) }
        val points = DailyMemoryContract.points(e, sources)
        val receiptKey = "daily:" + DailyMemoryContract.hash("$actor:$op")
        val repository = MemoryRepository(context, store.profile(actor))
        // A successful retry must work even if its target has since acquired a newer version.
        val prepared = store.prepare(actor, op, request)
        if (prepared.getString("state") == "saved") return@withLock JSONObject(prepared.getString("result"))
        try {
            if (!repository.extractionApplied(receiptKey)) {
                val target = request.optString("target_uuid").takeIf { it.isNotBlank() }?.let { id ->
                    requireNotNull(repository.findMemoryByUuid(id)) { "目标记忆不存在；不能用标题猜另一条" }
                }
                if (target != null) {
                    require(target.properties.any { it.key == "daily:actor" && it.value == actor }) { "只能修订当前助手的记忆" }
                    require(DailyMemoryContract.integer(request, "expected_version", 1, Int.MAX_VALUE.toLong()).toInt() == MemoryHistory.version(target)) {
                        "expected_version 已过期，先读取当前记忆再修订"
                    }
                } else require(!request.has("expected_version")) { "新建记忆不填写expected_version" }
                val properties = linkedMapOf("daily:actor" to actor, "daily:kind" to kind, "daily:layer" to layer.toString(),
                    "daily:protected" to memory.getBoolean("protected").toString(), "daily:state" to memory.getString("state"),
                    "daily:source_at" to sources.values.minOf { it.getLong("at") }.toString())
                points.forEach { p -> properties["daily:source:${p.id}"] = p.json()
                    .put("author", sources.getValue(p.source).getString("author"))
                    .put("at", sources.getValue(p.source).getLong("at")).toString() }
                repository.applyExtraction(MemoryChangePlan(listOf(MemoryChangePlan.Node(title, text, tags,
                    folder = "daily/$kind", replaceTitles = target?.let { listOf(it.title) }.orEmpty(), reason = reason,
                    change = change, importance = weight.toFloat(), dailyProperties = properties)), emptyList(),
                    target?.let { mapOf(it.uuid to MemoryHistory.version(it)) }.orEmpty(), receiptKey), null)
            } else repository.finishExtractionIndexes(receiptKey)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) {
            if (!repository.extractionApplied(receiptKey)) {
                store.failedUncommitted(actor, op, error.message.orEmpty())
                throw error
            }
            // Formal commit succeeded; an index failure must not replay the write.
        }
        val receipt = requireNotNull(repository.extractionReceipt(receiptKey)) { "尚无正式写入回执" }
        val ids = receipt.getJSONArray("records")
        check(ids.length() == 1) { "本次操作应对应一个正式记忆" }
        val row = requireNotNull(repository.findMemoryByUuid(ids.getString(0))) { "正式写入记录未能查回，保留待核实" }
        val version = receipt.getJSONObject("record_versions").getInt(row.uuid)
        val result = JSONObject().put("saved", true).put("uuid", row.uuid).put("version", version)
            .put("receipt", op).put("index_ready", receipt.getBoolean("index_ready"))
            .put("publication", if (receipt.getBoolean("index_ready")) "searchable" else "keyword_ready_vector_pending")
            .put("already_saved_points", JSONArray(points.map { it.id }))
            .put("meaning", "正式记忆及来源已保存；不代表内部状态已采用、目标已执行或用户已读。")
        store.transaction {
            if ((store.record(actor, row.uuid)?.getInt("version") ?: 0) <= version)
                store.registerRecord(actor, row.uuid, version, memory, sources.values.minOf { it.getLong("at") }, op, receipt.getLong("committed_at"))
            store.finish(actor, op, row.uuid, version, points, result)
            if (!receipt.getBoolean("index_ready")) store.queueIndex(actor, op, receiptKey)
        }
        result
    }

    suspend fun repairNextIndex(actor: String) {
        val store = DailyMemoryStore(context)
        val job = store.nextIndex(actor) ?: return
        MemoryRepository(context, store.profile(actor)).finishExtractionIndexes(job.getString("receipt"))
        store.indexed(actor, job.getString("operation"))
    }
}
