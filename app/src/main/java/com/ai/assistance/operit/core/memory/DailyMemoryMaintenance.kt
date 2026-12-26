package com.ai.assistance.operit.core.memory

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import com.ai.assistance.operit.core.companion.SubjectLife
import com.ai.assistance.operit.data.db.AppDatabase
import org.json.JSONArray
import org.json.JSONObject

/** The conveyor advances on real interaction days. A wall-clock timeout may retry
 * a job, but can never age, resolve or delete a memory. */
internal class DailyMemoryMaintenance(private val db: SupportSQLiteDatabase) {
    constructor(context: Context) : this(AppDatabase.getDatabase(context).openHelper.writableDatabase)
    private val store = DailyMemoryStore(db)
    companion object {
        const val PREFIX = "memory-maintenance:"
        const val decisionGuide = "先用 maintenance_item 读取任务。取表用 action=form operation=maintenance_decision，顶层 id 用任务 id（不是记忆 uuid）。提交用 action=maintenance_decision 和同一顶层 id，details 只填 expected_version（任务 version）、decision（keep|promote|demote|archive）、reason（1..800 字）。任务与正文版本不同不能改版本硬交；中断后只续交原决定。"
        fun install(db: SupportSQLiteDatabase) {
            val columns = db.query("PRAGMA table_info(dm_record)").use { c -> buildSet { while (c.moveToNext()) add(c.getString(1)) } }
            if ("retention" !in columns) db.execSQL("ALTER TABLE dm_record ADD COLUMN retention TEXT NOT NULL DEFAULT 'active'")
            db.execSQL("CREATE TABLE IF NOT EXISTS dm_maintenance (actor TEXT NOT NULL,id TEXT NOT NULL,uuid TEXT NOT NULL,version INTEGER NOT NULL,effective_day INTEGER NOT NULL,state TEXT NOT NULL,ticket TEXT NOT NULL DEFAULT '',attempts INTEGER NOT NULL DEFAULT 0,retry_at INTEGER NOT NULL DEFAULT 0,choice TEXT NOT NULL DEFAULT '',result TEXT NOT NULL DEFAULT '',PRIMARY KEY(actor,id))")
            db.execSQL("CREATE INDEX IF NOT EXISTS dm_maintenance_queue ON dm_maintenance(actor,state,retry_at,effective_day)")
        }
        val rules = """[分层回顾]
            这次回顾按真实互动日到期，断联的十天、半月甚至更久不会计算遗忘。先maintenance_item读取本次一条完整记忆和原模块关联，再maintenance_decision。
            L1为近期零碎、L2为持续有用的经历、L3为长期重要记忆。没有新依据可keep；形成持续意义可promote；确实变得不重要可demote；轻微旧事可archive沉底，但原话、版本和索引仍保留。不能按物理时间或重复回想次数机械减重要性。
            重要记忆、未解决的约定账目、仍被关注/目标需要的记忆不许沉底或降层。日期到了只代表需要核对，不证明钱已到账、问题解决或动作完成。
            目标、关系、人格、便签和安排继续走现有内部状态/生活工具；记忆只关联，不替它们存第二份当前值。内在提交与记忆发布各查自身回执；已成功部分不重放。一次只处理一条，字段可持续修正，断网或执行结果不明时保留待核对。
        """.trimIndent() + "\n" + decisionGuide
    }
    private fun job(actor: String, id: String): JSONObject? = db.query("SELECT * FROM dm_maintenance WHERE actor=? AND id=?", arrayOf<Any>(actor, id)).use { c ->
        if (!c.moveToFirst()) null else JSONObject().apply { c.columnNames.forEachIndexed { i, key ->
            put(key, if (c.getType(i) == android.database.Cursor.FIELD_TYPE_INTEGER) c.getLong(i) else c.getString(i))
        } }
    }
    private fun task(actor: String, id: String) = job(actor, id)
        ?: throw DailyMemoryContract.Issue("id", "先查 maintenance_status，顶层 id 用本助手的回顾任务编号，不是正式记忆 uuid")

    internal fun requireBlocked(actor: String, id: String) {
        if (task(actor, id).getString("state") != "blocked")
            throw DailyMemoryContract.Issue("id", "maintenance_resume 只能恢复 maintenance_status 中状态为 blocked 的回顾任务")
    }

    internal fun decisionTemplate(actor: String, id: String): JSONObject {
        val row = task(actor, id)
        if (row.getString("state") == "done")
            throw DailyMemoryContract.Issue("id", "该回顾已结束，请用 maintenance_item 核对结果，不重做。")
        if (row.getString("state") == "blocked")
            throw DailyMemoryContract.Issue("id", "回顾已暂停，核对原因后用 maintenance_resume 恢复。")
        val version = row.getInt("version")
        val template = JSONObject().put("expected_version", version)
        val frozen = row.getString("choice")
        if (frozen.isNotBlank()) {
            // A publication can already have advanced the memory. Resuming its
            // original receipt must never upgrade the job to the new version.
            val parts = frozen.split(':', limit = 3)
            check(parts.size == 3 && parts.first() == version.toString()) { "原回顾提交记录异常，请核对回执" }
            return template.put("decision", parts[1]).put("reason", parts[2])
        }
        if (store.record(actor, row.getString("uuid"))?.getInt("version") != version)
            throw DailyMemoryContract.Issue("id", "原回顾任务已过期，先查 maintenance_status 和最新记忆，不覆盖新版本。")
        return template.put("decision", JSONObject.NULL).put("reason", JSONObject.NULL)
    }
    fun next(actor: String, chat: String, now: Long): SubjectLife.Work? = store.transaction {
        if (!store.enabled(actor) || !DailyMemoryCloud.mayWork(db, actor)) return@transaction null
        val running = db.query("SELECT 1 FROM dm_maintenance WHERE actor=? AND state='running' LIMIT 1", arrayOf<Any>(actor)).use { it.moveToFirst() }
        if (running) return@transaction null
        var id = db.query("SELECT id FROM dm_maintenance WHERE actor=? AND state='pending' AND retry_at<=? ORDER BY effective_day,id LIMIT 1", arrayOf<Any>(actor, now)).use {
            if (it.moveToFirst()) it.getString(0) else null
        }
        if (id == null) {
            val day = store.effectiveDays(actor)
            val count = db.query("SELECT count(*) FROM dm_maintenance WHERE actor=? AND effective_day=?", arrayOf<Any>(actor, day)).use { it.moveToFirst(); it.getInt(0) }
            if (count >= 3) return@transaction null
            val record = db.query("""SELECT uuid,version FROM dm_record r WHERE actor=? AND review_after<=?
                AND NOT EXISTS(SELECT 1 FROM dm_maintenance j WHERE j.actor=r.actor AND j.uuid=r.uuid AND j.version=r.version AND j.state!='done')
                ORDER BY review_after,uuid LIMIT 1""", arrayOf<Any>(actor, day)).use { if (it.moveToFirst()) it.getString(0) to it.getInt(1) else null }
                ?: return@transaction null
            id = "${record.first}:${record.second}:$day"
            db.execSQL("INSERT OR IGNORE INTO dm_maintenance(actor,id,uuid,version,effective_day,state) VALUES(?,?,?,?,?,'pending')",
                arrayOf<Any>(actor, id, record.first, record.second, day))
        }
        val selected = requireNotNull(job(actor, id))
        if (store.record(actor, selected.getString("uuid"))?.getInt("version") != selected.getInt("version") && selected.getString("choice").isBlank()) {
            db.execSQL("UPDATE dm_maintenance SET state='done',result=? WHERE actor=? AND id=?",
                arrayOf<Any>(JSONObject().put("saved", false).put("status", "superseded_by_new_memory_version").toString(), actor, id))
            return@transaction null
        }
        val ticket = PREFIX + java.util.UUID.randomUUID()
        db.execSQL("UPDATE dm_maintenance SET state='running',ticket=?,attempts=attempts+1 WHERE actor=? AND id=?", arrayOf<Any>(ticket, actor, id))
        SubjectLife.Work(actor, chat, ticket, rules + "\n本次id=$id；companion_memory action=maintenance_item id=$id，随后maintenance_decision用同一id。")
    }
    fun item(context: Context, actor: String, id: String): JSONObject {
        val result = task(actor, id)
        val detail = DailyMemoryIndex(db).detail(actor, result.getString("uuid"), 0, currentEvidenceOnly = true)
        return result.put("memory", detail).put("current_bindings", DailyMemoryBindings(context).preview(actor, detail.getJSONArray("state_refs")))
            .put("rules", rules)
    }
    suspend fun decide(context: Context, actor: String, id: String, input: JSONObject): JSONObject {
        DailyMemoryContract.keys(input, setOf("expected_version", "decision", "reason"))
        val choice = DailyMemoryContract.choice(input, "decision", setOf("keep", "promote", "demote", "archive"))
        val reason = DailyMemoryContract.text(input, "reason", 800)
        val expected = DailyMemoryContract.integer(input, "expected_version", 1, Int.MAX_VALUE.toLong()).toInt()
        val request = "$expected:$choice:$reason"
        val original = task(actor, id)
        if (original.getString("choice").isNotBlank() && original.getString("choice") != request)
            throw DailyMemoryContract.Issue("decision", "已有回顾提交，请核对原回执，不改变中断操作")
        if (original.getString("state") == "done") return JSONObject(original.getString("result"))
        if (original.getString("state") == "blocked")
            throw DailyMemoryContract.Issue("id", "该任务已暂停，核对原因后用 maintenance_resume 恢复。")
        if (original.getInt("version") != expected)
            throw DailyMemoryContract.Issue("expected_version", "先用 maintenance_item 核对任务及正文版本，不改版本硬交。")
        val uuid = original.getString("uuid")
        val operation = "maint:" + DailyMemoryContract.hash("${store.identityScope(actor)}:$id")
        val receipt = store.receipt(actor, operation)
        if (receipt.optString("state") == "saved") return complete(context, actor, id, request, receipt.getJSONObject("result"))
        if (original.getString("choice").isNotBlank() && receipt.optString("status") != "not_prepared") {
            val result = DailyMemoryPublisher(context).saveRecordedRequest(actor, store.operationRequest(actor, operation))
            return complete(context, actor, id, request, result)
        }
        val current = DailyMemoryIndex(db).detail(actor, uuid, 0, currentEvidenceOnly = true)
        if (current.getInt("version") != expected)
            throw DailyMemoryContract.Issue("id", "记忆已更新，先重读；过期回顾不能覆盖新进展")
        val refs = current.getJSONArray("state_refs")
        val protected = current.getBoolean("protected") || current.getDouble("importance") >= 0.8 ||
            current.getString("kind") == "account" || current.getString("kind") == "commitment" && current.getString("state") != "resolved" ||
            DailyMemoryBindings(context).needsProtection(actor, refs)
        if (choice in setOf("demote", "archive") && protected)
            throw DailyMemoryContract.Issue("decision", "这条记忆仍受保护或关联未解决的事；只能保持或升层，不能按时间降掉")
        val layer = current.getInt("layer")
        if (choice == "promote" && layer == 3) throw DailyMemoryContract.Issue("decision", "已在第三层，请核对后决定是否 keep")
        if (choice == "demote" && layer == 1) throw DailyMemoryContract.Issue("decision", "已在第一层；可 keep 或明确 archive")
        if (choice == "keep") return complete(context, actor, id, request, JSONObject().put("saved", true).put("uuid", uuid).put("version", expected).put("decision", choice))
        val evidence = current.getJSONArray("evidence")
        if (evidence.length() == 0 || !current.isNull("next_offset"))
            throw DailyMemoryContract.Issue("decision", "当前版本没有完整可核对的来源，不能改层或沉底；请核对原记忆，不凭空造原话。")
        val points = JSONArray((0 until evidence.length()).map { i -> evidence.getJSONObject(i).let {
            JSONObject().put("source", it.getString("source")).put("start", it.getInt("start")).put("quote", it.getString("quote"))
        } })
        val memory = JSONObject().put("title", current.getString("title")).put("text", current.getString("text"))
            .put("kind", current.getString("kind")).put("tags", current.getJSONArray("tags")).put("importance", current.getDouble("importance"))
            .put("protected", current.getBoolean("protected")).put("state", current.getString("state"))
            .put("layer", when (choice) { "promote" -> layer + 1; "demote" -> layer - 1; else -> layer })
            .put("retention", if (choice == "archive") "cold" else "active")
        db.execSQL("UPDATE dm_maintenance SET choice=? WHERE actor=? AND id=?", arrayOf<Any>(request, actor, id))
        val saved = DailyMemoryPublisher(context).saveRecordedRequest(actor, JSONObject().put("operation_id", operation).put("memory", memory)
            .put("evidence", points).put("target_uuid", uuid).put("expected_version", expected).put("reason", reason).put("change", "explanation"))
        return complete(context, actor, id, request, saved)
    }
    private suspend fun complete(context: Context, actor: String, id: String, choice: String, result: JSONObject): JSONObject {
        val old = requireNotNull(job(actor, id))
        if (old.getString("state") == "done") return JSONObject(old.getString("result"))
        val record = requireNotNull(store.record(actor, old.getString("uuid")))
        val interval = when (record.getInt("layer")) { 1 -> 3; 2 -> 14; else -> 60 }
        val day = old.getInt("effective_day")
        val packet = JSONObject().put("job", old).put("choice", choice).put("result", result)
            .put("version", result.getInt("version")).put("reviewed_day", day).put("review_after", day + interval)
        val cloud = DailyMemoryCloud(context)
        val frozen = cloud.originalPayload(actor, "maintenance", id) ?: packet
        val accepted = cloud.commit(actor, "maintenance", id, frozen)?.getJSONObject("payload") ?: frozen
        receive(actor, accepted)
        return accepted.getJSONObject("result")
    }
    fun receive(actor: String, packet: JSONObject) = store.transaction {
        val old = packet.getJSONObject("job")
        val uuid = old.getString("uuid")
        // A historical review never rewrites a more recent memory or executes its actions.
        val result = packet.getJSONObject("result")
        if (result.getString("uuid") == uuid && result.getInt("version") == packet.getInt("version"))
            db.execSQL("UPDATE dm_record SET reviewed_day=MAX(reviewed_day,?),review_after=MAX(review_after,?) WHERE actor=? AND uuid=? AND version=?",
                arrayOf<Any>(packet.getInt("reviewed_day"), packet.getInt("review_after"), actor, uuid, packet.getInt("version")))
        db.execSQL("INSERT OR IGNORE INTO dm_maintenance(actor,id,uuid,version,effective_day,state) VALUES(?,?,?,?,?,'done')",
            arrayOf<Any>(actor, old.getString("id"), uuid, old.getInt("version"), old.getInt("effective_day")))
        db.execSQL("UPDATE dm_maintenance SET state='done',choice=?,result=? WHERE actor=? AND id=?",
            arrayOf<Any>(packet.getString("choice"), packet.getJSONObject("result").toString(), actor, old.getString("id")))
    }
    fun finish(actor: String, ticket: String, outcome: String, now: Long = System.currentTimeMillis()) = db.execSQL(
        "UPDATE dm_maintenance SET state=CASE WHEN attempts>=3 THEN 'blocked' ELSE 'pending' END,retry_at=?,result=? WHERE actor=? AND ticket=? AND state='running'",
        arrayOf<Any>(now + 30 * 60_000L, JSONObject().put("saved", false).put("outcome", outcome).put("next", "未收到成功回执，保留原任务核对").toString(), actor, ticket))
    fun recover(actor: String) = db.execSQL("UPDATE dm_maintenance SET state='pending',ticket='' WHERE actor=? AND state='running'", arrayOf<Any>(actor))
    fun resume(actor: String, id: String) = store.transaction {
        requireBlocked(actor, id)
        db.execSQL("UPDATE dm_maintenance SET state='pending',attempts=0,retry_at=0 WHERE actor=? AND id=? AND state='blocked'", arrayOf<Any>(actor, id))
    }
    fun status(actor: String, offset: Int): JSONObject {
        require(offset >= 0)
        val rows = db.query("SELECT id,uuid,version,effective_day,state,attempts FROM dm_maintenance WHERE actor=? ORDER BY effective_day DESC,id LIMIT 13 OFFSET ?", arrayOf<Any>(actor, offset)).use { c -> buildList {
            while (c.moveToNext()) add(JSONObject().put("id", c.getString(0)).put("uuid", c.getString(1)).put("version", c.getInt(2))
                .put("effective_day", c.getInt(3)).put("state", c.getString(4)).put("attempts", c.getInt(5)))
        } }
        return JSONObject().put("items", JSONArray(rows.take(12))).put("next_offset", if (rows.size > 12) offset + 12 else JSONObject.NULL)
    }
}
