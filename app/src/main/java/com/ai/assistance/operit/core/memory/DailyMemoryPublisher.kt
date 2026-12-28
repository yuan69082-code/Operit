package com.ai.assistance.operit.core.memory

import com.ai.assistance.operit.core.chronology.MemoryYearText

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
    companion object {
        private val locks = ConcurrentHashMap<String, Mutex>()
        suspend fun <T> exclusive(actor: String, block: suspend () -> T): T = locks.computeIfAbsent(actor) { Mutex() }.withLock { block() }
    }

    suspend fun save(actor: String, request: JSONObject, chat: String? = null): JSONObject {
        DailyMemoryCloud(context).ensureWriter(actor)
        return saveLocal(actor, request, null, chat)
    }

    suspend fun saveRecordedRequest(actor: String, request: JSONObject): JSONObject = try {
        save(actor, request)
    } catch (issue: DailyMemoryContract.Issue) {
        // Retry and maintenance use retained data that the caller cannot edit in this invocation.
        throw IllegalStateException("这次提交沿用已登记的内容，请核对原任务和 receipt，再决定是否处理。", issue)
    }

    internal suspend fun receive(actor: String, packet: JSONObject): JSONObject {
        val store = DailyMemoryStore(context)
        val sources = packet.getJSONArray("sources")
        require(sources.length() <= 12)
        for (i in 0 until sources.length()) {
            val source=sources.getJSONObject(i)
            store.putSource(actor,source)
            if(source.getString("author")=="legacy_record") store.markHistoricalSource(actor,source.getString("id"))
        }
        return saveLocal(actor, packet.getJSONObject("request"), packet)
    }

    private suspend fun saveLocal(actor: String, submitted: JSONObject, replica: JSONObject?, chat: String? = null): JSONObject = locks.computeIfAbsent(actor) { Mutex() }.withLock {
        DailyMemoryResources.requireSpace(context)
        val store = DailyMemoryStore(context)
        require(if (replica == null) store.enabled(actor) else store.config(actor) != null) { "本助手尚未启用当日记忆" }
        val op = DailyMemoryContract.text(submitted, "operation_id", 160)
        try {
            publish(actor, op, submitted, replica, chat, store)
        } catch (issue: DailyMemoryContract.Issue) {
            // An invalid changed payload may reuse an operation that committed before this call.
            // Keep this check under the publication lock, alongside prepare and finish.
            val receipt = store.receipt(actor, op)
            if (receipt.optString("status") == "not_prepared" || receipt.optString("state") == "failed_uncommitted") throw issue
            throw IllegalStateException("该 operation_id 已有记录，请先用 receipt 核对原操作和当前状态，保留已提交内容。", issue)
        }
    }

    private suspend fun publish(actor: String, op: String, submitted: JSONObject, replica: JSONObject?,
                                chat: String?, store: DailyMemoryStore): JSONObject {
        val e = DailyMemoryContract.array(submitted, "evidence", 1)
        val sources = (0 until e.length()).map { index ->
            val point = e.optJSONObject(index) ?: throw DailyMemoryContract.Issue("evidence[$index]", "需要对象")
            DailyMemoryContract.text(point, "source", 200)
        }.distinct().associateWith { store.source(actor, it) }
        val reflecting = submitted.has("reflection")
        val replay = reflecting && store.receipt(actor, op).optString("state") in setOf("saved", "prepared", "needs_review")
        val request = if (reflecting) {
            // Normalize once, before preparing the existing publication. Recovery,
            // replication and backups continue to use the ordinary memory protocol.
            require(replica == null) { "不能从同步内容重新发起跨经历整理" }
            val window = chat ?: sources.values.first().getString("chat")
            require(sources.values.all { it.getString("chat") == window }) { "只能对照当前私聊的原话与回执" }
            val edges = submitted.optJSONArray("links") ?: JSONArray()
            val versions = (0 until edges.length()).associate { index ->
                val edge = edges.getJSONObject(index)
                val id = DailyMemoryContract.text(edge, "target_uuid", 160)
                // Replays still have to match the complete persisted request hash.
                id to if (replay) edge.optInt("expected_version") else
                    requireNotNull(store.reflectionVersion(actor, window, id)) { "须先核对本窗口关联记忆的来源和版本" }
            }
            if (!replay && submitted.optString("target_uuid").isNotBlank()) {
                val id = submitted.getString("target_uuid")
                require(store.reflectionVersion(actor, window, id) == submitted.optInt("expected_version") &&
                    store.record(actor, id)?.optString("kind") == "interpretation") { "只能修订当前窗口已复核版本的理解，原经历另存" }
            }
            DailyMemoryReflection.prepare(submitted, sources, versions)
        } else submitted
        DailyMemoryContract.keys(request, setOf("operation_id", "memory", "evidence", "target_uuid", "expected_version", "reason", "change", "links", "state_refs"))
        val reason = DailyMemoryContract.text(request, "reason", 800)
        val change = DailyMemoryContract.choice(request, "change", setOf("development", "correction", "explanation", "repair", "recall", "uncertain"))
        val memory = request.optJSONObject("memory") ?: throw DailyMemoryContract.Issue("memory", "需要固定格式对象，先读contract")
        DailyMemoryContract.keys(memory, setOf("title", "text", "kind", "tags", "importance", "layer", "protected", "state", "retention"))
        val title = DailyMemoryContract.text(memory, "title", 160)
        val text = DailyMemoryContract.text(memory, "text", 2400)
        val kind = DailyMemoryContract.choice(memory, "kind", DailyMemoryContract.kinds)
        val layer = DailyMemoryContract.integer(memory, "layer", 1, 3)
        val weight = memory.opt("importance")
        if (weight !is Number || !weight.toDouble().isFinite() || weight.toDouble() !in 0.0..1.0)
            throw DailyMemoryContract.Issue("memory.importance", "需要0..1的数字")
        if (memory.opt("protected") !is Boolean)
            throw DailyMemoryContract.Issue("memory.protected", "需要true或false")
        DailyMemoryContract.choice(memory, "state", setOf("active", "resolved", "uncertain"))
        if (!memory.getBoolean("protected") && (kind == "account" || kind == "commitment" && memory.getString("state") != "resolved"))
            throw DailyMemoryContract.Issue("memory.protected", "账目与未确认解决的约定须保护；到期不等于已经解决")
        val tagItems = memory.optJSONArray("tags")
        if (tagItems == null || tagItems.length() > 8) throw DailyMemoryContract.Issue("memory.tags", "需要最多8个主题词组成的数组")
        val tags = (0 until tagItems.length()).map { index ->
            val tag = tagItems.opt(index)
            if (tag !is String || tag.isBlank() || tag.length > 40)
                throw DailyMemoryContract.Issue("memory.tags[$index]", "需要1..40字符的主题词")
            tag
        }
        val points = DailyMemoryContract.points(DailyMemoryContract.array(request, "evidence", 1), sources)
        if (reflecting && !replay) store.unchangedReflection(actor, points.first().id, request)?.let { return it }
        val receiptKey = "daily:" + DailyMemoryContract.hash("$actor:$op")
        val repository = MemoryRepository(context, store.profile(actor))
        // A successful retry must work even if its target has since acquired a newer version.
        val prepared = store.prepare(actor, op, request)
        if (prepared.getString("state") == "saved") return JSONObject(prepared.getString("result"))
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
                val retention = if (memory.has("retention")) DailyMemoryContract.choice(memory, "retention", setOf("active", "cold"))
                    else target?.properties?.firstOrNull { it.key == "daily:retention" }?.value ?: "active"
                val refs = if (request.has("state_refs")) DailyMemoryContract.array(request, "state_refs", max = 8).also {
                    if (replica == null) DailyMemoryBindings(context).validate(actor, it)
                }
                    else JSONArray(target?.properties?.firstOrNull { it.key == "daily:state_refs" }?.value ?: "[]")
                require(replica != null || retention != "cold" || !memory.getBoolean("protected") && weight.toDouble() < 0.8 && !DailyMemoryBindings(context).needsProtection(actor, refs)) {
                    "受保护、重要记忆或仍关联未解决关注的记忆不可沉底；日期到达不代表问题解决"
                }
                val properties = linkedMapOf("daily:actor" to actor, "daily:kind" to kind, "daily:layer" to layer.toString(),
                    "daily:protected" to memory.getBoolean("protected").toString(), "daily:state" to memory.getString("state"),
                    "daily:source_at" to (target?.properties?.firstOrNull { it.key == "daily:source_at" }?.value ?: sources.values.minOf { it.getLong("at") }.toString()),
                    "daily:retention" to retention, "daily:state_refs" to refs.toString())
                if (request.has("links")) {
                    val links = DailyMemoryContract.array(request, "links", max = 8)
                    val identities = mutableSetOf<String>()
                    for (i in 0 until links.length()) {
                        val edge = links.getJSONObject(i)
                        DailyMemoryContract.keys(edge, setOf("target_uuid", "type", "description"))
                        val to = DailyMemoryContract.text(edge, "target_uuid", 160)
                        val type = DailyMemoryContract.choice(edge, "type", DailyMemoryIndex.relations)
                        DailyMemoryContract.text(edge, "description", 400)
                        require(to != target?.uuid && identities.add("$to:$type")) { "不能重复或自关联" }
                        requireNotNull(store.record(actor, to)) { "关系另一端须先在本助手库内正式发布，不能串到其他助手" }
                    }
                    properties["daily:links"] = links.toString()
                }
                points.forEach { p -> properties["daily:source:${p.id}"] = p.json()
                    .put("author", sources.getValue(p.source).getString("author"))
                    .put("at", sources.getValue(p.source).getLong("at")).toString() }
                val packet = replica ?: DailyMemoryCloud(context).publication(actor, request, target?.uuid,
                    target?.let { MemoryHistory.version(it) } ?: 0, sources.values.toList())
                repository.applyExtraction(MemoryChangePlan(listOf(MemoryChangePlan.Node(title, text, tags,
                    folder = "daily/$kind", replaceTitles = target?.let { listOf(it.title) }.orEmpty(), reason = reason,
                    change = change, importance = weight.toFloat(), dailyProperties = properties,
                    dailyUuid = packet?.getString("uuid"), dailyVersion = packet?.getInt("version"), recordedAt = packet?.optLong("committed_at")?.takeIf { it > 0 })), emptyList(),
                    target?.let { mapOf(it.uuid to MemoryHistory.version(it)) }.orEmpty(), receiptKey, boundedDailyIndex = true,
                    replica = replica != null, yearRevision = MemoryYearText.yearPublication(request)), null)
            } else repository.finishExtractionIndexes(receiptKey)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) {
            if (!repository.extractionApplied(receiptKey)) {
                if (DailyMemoryCloud(context).hasOperation(actor, "publication", op)) store.recoveryNeedsReview(actor, op, error.message.orEmpty())
                else store.failedUncommitted(actor, op, error.message.orEmpty())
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
                store.registerRecord(actor, row.uuid, version, JSONObject(memory.toString()).put("retention", row.properties.firstOrNull { it.key == "daily:retention" }?.value ?: "active"),
                    row.properties.firstOrNull { it.key == "daily:source_at" }?.value?.toLong() ?: sources.values.minOf { it.getLong("at") }, op, receipt.getLong("committed_at"), MemoryYearText.yearPublication(request))
            store.finish(actor, op, row.uuid, version, points, result)
            if (!receipt.getBoolean("index_ready")) store.queueIndex(actor, op, receiptKey)
        }
        return result
    }

    suspend fun repairNextIndex(actor: String) {
        val store = DailyMemoryStore(context)
        val job = store.nextIndex(actor) ?: return
        try {
            DailyMemoryResources.requireSpace(context)
            MemoryRepository(context, store.profile(actor)).finishExtractionIndexes(job.getString("receipt"))
            store.indexed(actor, job.getString("operation"))
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (e: Exception) { store.indexFailed(actor, job.getString("operation"), e.message.orEmpty()) }

    }
}
