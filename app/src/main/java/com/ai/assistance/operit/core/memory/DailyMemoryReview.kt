package com.ai.assistance.operit.core.memory

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import com.ai.assistance.operit.core.companion.SubjectLife
import com.ai.assistance.operit.data.db.AppDatabase
import com.ai.assistance.operit.data.sync.SyncHttpError
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** A work item in the existing subject dispatcher, not an independent model runner. */
internal class DailyMemoryReview(private val db: SupportSQLiteDatabase) {
    constructor(context: Context) : this(AppDatabase.getDatabase(context).openHelper.writableDatabase)
    private val store = DailyMemoryStore(db)
    companion object {
        const val PREFIX = "memory-review:"
        const val retryGuide = "review_decision按草稿ID和版本逐条确认。retry_key仅是报错标识。仅改理由会沿用原提交，已舍弃的跳过。批量结果中count为已确认数，含skipped；resumed为续接数。conflicts.at和unconfirmed_from从1开始。冲突只查对应pool_item，不能盲改版本。断线或失权先停，恢复后先同步并核对未确认项，不重做成功项。"
        fun install(db: SupportSQLiteDatabase) {
            val columns = db.query("PRAGMA table_info(dm_review)").use { c -> buildSet {
                while (c.moveToNext()) add(c.getString(c.getColumnIndexOrThrow("name")))
            } }
            mapOf("ticket" to "TEXT NOT NULL DEFAULT ''", "started_at" to "INTEGER NOT NULL DEFAULT 0",
                "attempts" to "INTEGER NOT NULL DEFAULT 0", "before_count" to "INTEGER NOT NULL DEFAULT 0",
                "start_at" to "INTEGER NOT NULL DEFAULT 0", "end_at" to "INTEGER NOT NULL DEFAULT 0",
                "handed_off" to "INTEGER NOT NULL DEFAULT 0").forEach { (key, type) ->
                if (key !in columns) db.execSQL("ALTER TABLE dm_review ADD COLUMN $key $type")
            }
            db.execSQL("CREATE TRIGGER IF NOT EXISTS dm_summary_changed AFTER UPDATE OF content ON messages WHEN OLD.content IS NOT NEW.content BEGIN DELETE FROM dm_summary WHERE chat=OLD.chatId AND at=OLD.timestamp; END")
            db.execSQL("CREATE TRIGGER IF NOT EXISTS dm_summary_deleted AFTER DELETE ON messages BEGIN DELETE FROM dm_summary WHERE chat=OLD.chatId AND at=OLD.timestamp; END")
        }
        val instructions = """[每日整理]
            先revision_reviews查看最多3个待核对的记忆修订，按revision_review和原模块复核关联理解、便签与精华；不能直接重写人格。
            这是整理旧经历的活动，不是今天新发生的事。先companion_memory contract，再review_batch读取本次少量池条目；核对来源和already_saved/markers。
            辅助模型只归拢，不替你定论。可用edit_draft修正归因、分类、合并拆分后的说明；原话永不改写。相同主题的不同经历分别保留，历史判断与最新进展区分。
            comparison只列本次待审条目的相关索引，不表示经历相同或推测成立。可对照不同经历和反例，核实失败尝试与下次调整。确有新认识、问题或修正时才用save附reflection，规则见contract id=write。无新内容不重写；相同提交沿用原receipt，不因检索次数改变感情。
            有持续意义的事物先 search 和 story 核对已有主题。按原话给 topic/person/object/place 留别名 tags，细分用 part_of，独立经历用 about，后续发展用 updates，分歧用 contradicts。自己的理解和感受分别保存，核对已有便签的 state_refs。处理完的牵挂按原模块关结，保留历史。不得为凑齐档案编造或合并经历。
            continuation只是辅助模型的未结线索。先核对thread_list及同窗口后续原话；跨日继续的用同一thread_id追加来源/池ID。尚未结束则defer并登记未结卡，结束后联读两日片段再筛选；事情未解决但话已说完，应按affair关联原便签或目标，不阻止已经讲清的经历入库。
            保存用save的固定格式和稳定operation_id。已经成功的只查receipt；失败当场修字段，不限制修正次数，断网或结果不明则保留待处理。若中断在保存后，直接用原receipt补review_decision，不再次写正文。
            unfinished_publications若非空，先查receipt/retry核对前次提交，再处理对应池条目；不能给中断的同一提交另造operation_id。
            review_decision按draft_id/expected_version填写publish|link|discard|defer、reason和operations。publish/link必须引用真实保存回执，且覆盖该条目每个来源记忆点；不是一句“已记住”就完成。已入库但引用片段不同，可按旧UUID/当前version修订补上准确来源后link，不能重复造一段经历。
            不重要的可discard，原来源仍可查；尚不能核实的可defer并给after_days（有效互动日），或保存为uncertain。约定、账目和未完成目标保持保护，不以日期或断联自动结案。
            当前人格、关系、情绪、关注和安排仍用既有工具；记忆入库不表示这些操作已经成功。不同模块分别查回执，只续接失败部分，不重复外部动作。普通整理每批最多3条。纯碎片用review_batch加compact=true读取精简列表，再用review_decision传decision=discard、draft_ids和reason批量舍弃，不受3条限制。已编辑条目用{draft_id,expected_version}，只舍弃已核对的草稿。留出正常收尾；不要把整个池复制进聊天。
        """.trimIndent() + "\n" + retryGuide
    }
    private fun one(sql: String, vararg args: Any): JSONObject? = db.query(sql, args).use { c ->
        if (!c.moveToFirst()) null else JSONObject().apply { c.columnNames.forEachIndexed { i, key ->
            put(key, if (c.getType(i) == android.database.Cursor.FIELD_TYPE_INTEGER) c.getLong(i) else c.getString(i))
        } }
    }
    private fun count(sql: String, vararg args: Any) = db.query(sql, args).use { it.moveToFirst(); it.getInt(0) }
    private fun unfinished(actor: String, day: String) = count("SELECT count(*) FROM dm_draft WHERE actor=? AND day=? AND state='pending'", actor, day)
    private fun bounds(actor: String, day: String): Pair<Long, Long> {
        val zone = ZoneId.of(requireNotNull(store.config(actor)).getString("zone"))
        val date = LocalDate.parse(day)
        return date.atStartOfDay(zone).toInstant().toEpochMilli() to date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
    }
    private fun uncovered(actor: String, day: String): Boolean {
        val (start, end) = bounds(actor, day)
        // A frozen helper queue must not keep a finished day open.
        if (!store.poolEnabled(actor)) return false
        return count("SELECT count(*) FROM dm_source WHERE actor=? AND day=? AND status IN ('pending','batched')", actor, day) > 0 ||
            count("SELECT count(*) FROM dm_dirty d JOIN messages m ON m.messageId=d.message WHERE d.actor=? AND d.captured<d.generation AND m.timestamp>=? AND m.timestamp<?", actor, start, end) > 0
    }

    fun next(actor: String, chat: String, now: Long): SubjectLife.Work? = store.transaction {
        val config = store.config(actor) ?: return@transaction null
        if (config.getInt("enabled") != 1 || !DailyMemoryCloud.mayWork(db, actor)) return@transaction null
        val local = Instant.ofEpochMilli(now).atZone(ZoneId.of(config.getString("zone")))
        // Before the configured hour, today's preceding day waits; older backlog
        // can resume. Physical days schedule review, never calculate forgetting.
        val beforeDay = local.toLocalDate().minusDays(if (local.hour < config.getInt("hour")) 1 else 0).toString()
        val day = one("""SELECT d.day FROM dm_draft d LEFT JOIN dm_review r ON r.actor=d.actor AND r.day=d.day
            WHERE d.actor=? AND d.day<? AND (d.state='pending' OR (d.state='deferred' AND d.review_after<=?))
            AND (r.day IS NULL OR (r.state NOT IN ('running','blocked') AND r.retry_at<=?))
            ORDER BY d.day LIMIT 1""", actor, beforeDay, store.effectiveDays(actor), now)?.getString("day") ?: return@transaction null
        db.execSQL("INSERT OR IGNORE INTO dm_review(actor,day,state) VALUES(?,?,'pending')", arrayOf<Any>(actor, day))
        db.execSQL("UPDATE dm_draft SET state='pending' WHERE actor=? AND day=? AND state='deferred' AND review_after<=?", arrayOf<Any>(actor, day, store.effectiveDays(actor)))
        val old = requireNotNull(one("SELECT sequence FROM dm_review WHERE actor=? AND day=?", actor, day))
        val sequence = old.getLong("sequence") + 1
        val ticket = "$PREFIX$day:$sequence"
        val (start, end) = bounds(actor, day)
        db.execSQL("UPDATE dm_review SET state='running',sequence=?,ticket=?,started_at=?,before_count=?,start_at=?,end_at=?,error='' WHERE actor=? AND day=?",
            arrayOf<Any>(sequence, ticket, now, unfinished(actor, day), start, end, actor, day))
        SubjectLife.Work(actor, chat, ticket, instructions + "\n本次日期：$day；review_batch用details.day=$day，按条目返回的version和ID处理。")
    }

    fun batch(actor: String, day: String, compact: Boolean = false, chat: String? = null): JSONObject {
        LocalDate.parse(day)
        if (compact) {
            val items = JSONArray()
            var budget = DailyMemoryContract.RESPONSE_CHARS - 1000
            db.query("SELECT id,version,payload FROM dm_draft WHERE actor=? AND day=? AND state='pending' ORDER BY id LIMIT 100", arrayOf<Any>(actor, day)).use { cursor ->
                while (cursor.moveToNext()) {
                    val data = JSONObject(cursor.getString(2))
                    val text = data.getString("text")
                    val evidence = data.getJSONArray("evidence")
                    val savedOverlap = (0 until evidence.length()).any { i ->
                        val point = evidence.getJSONObject(i)
                        val start = point.getInt("start")
                        store.evidenceMarkers(actor, point.getString("source"), start, start + point.getString("quote").length).length() > 0
                    }
                    val row = JSONObject().put("draft_id", cursor.getString(0)).put("expected_version", cursor.getInt(1))
                        .put("title", data.getString("title")).put("kind", data.getString("kind"))
                        .put("text", text.take(120)).put("truncated", text.length > 120)
                        .put("overlaps_saved", savedOverlap)
                    budget -= row.toString().length + 1
                    if (budget < 0) break
                    items.put(row)
                }
            }
            return JSONObject().put("items", items).put("remaining", unfinished(actor, day))
                .put("rule", "overlaps_saved表示和已入库原话重叠，不代表整条已保存。重叠、截断或不确定时用pool_item与source核实，不能批量发布。decision=discard可传draft_ids和共同reason。")
        }
        val ids = db.query("SELECT id FROM dm_draft WHERE actor=? AND day=? AND state='pending' ORDER BY id LIMIT 3", arrayOf<Any>(actor, day)).use { c -> buildList {
            while (c.moveToNext()) add(c.getString(0))
        } }
        val prepared = ids.map { store.draft(actor, it) }
        prepared.forEach { item ->
            val evidence = item.getJSONObject("payload").getJSONArray("evidence")
            item.put("markers", JSONArray((0 until evidence.length()).map { i -> evidence.getJSONObject(i).let { p ->
                val matches = store.evidenceMarkers(actor, p.getString("source"), p.getInt("start"), p.getInt("start") + p.getString("quote").length)
                JSONObject().put("point_id", p.getString("point_id")).put("overlapping_saved_points",
                    JSONArray((0 until minOf(3, matches.length())).map { matches.getJSONObject(it) }))
                    .put("more_markers", matches.length() > 3)
            } }))
        }
        val unfinishedPublications = store.pendingOperations(actor, 0)
        val threads = DailyMemoryThreads(db).list(actor,0,true).let { page ->
            val all=page.getJSONArray("items")
            JSONObject().put("items",JSONArray((0 until minOf(3,all.length())).map { all.getJSONObject(it) }))
                .put("more",all.length()>3 || !page.isNull("next_offset")).put("lookup","thread_list")
        }
        var budget = DailyMemoryContract.RESPONSE_CHARS - instructions.length - unfinishedPublications.toString().length - threads.toString().length - DailyMemoryThreads.rules.length - 1000
        val items = prepared.takeWhile { budget -= it.toString().length; budget >= 0 }
        require(ids.isEmpty() || items.isNotEmpty()) { "单条池内容超出整理预算，先按ID查阅" }
        val result = JSONObject().put("day", day).put("items", JSONArray(items)).put("remaining", unfinished(actor, day))
            .put("unfinished_threads", threads).put("thread_rules", DailyMemoryThreads.rules).put("source_collection_pending", uncovered(actor, day)).put("unfinished_publications", unfinishedPublications).put("rules", instructions)
        // Optional pointers use only the remaining space, after all existing
        // handoffs, interrupted publications, exact evidence and review receipts.
        val comparison = JSONArray()
        result.put("comparison", comparison)
        var space = DailyMemoryContract.RESPONSE_CHARS - result.toString().length
        val index = DailyMemoryIndex(db)
        for (item in items) {
            if (space <= 0) break
            val matches = index.comparison(actor, chat, item.getJSONObject("payload"))
            if (matches.length() == 0) continue
            val row = JSONObject().put("draft_id", item.getString("id")).put("version", item.getInt("version"))
                .put("candidates", matches)
            val cost = row.toString().length + 1
            if (cost <= space) {
                comparison.put(row)
                space -= cost
            }
        }
        return result
    }

    private class Conflict(val code: String) : IllegalArgumentException("草稿冲突 $code，请先同步并用 pool_item 核对原决定和版本")

    /** The wire unit is one draft version, never the entire discard list. An
     * interrupted request can resume with its original reason. All other
     * fields, including receipt IDs and deferral length, remain immutable. */
    private suspend fun submitOne(
        actor: String, input: JSONObject, original: (String) -> JSONObject?, write: suspend (JSONObject) -> Unit
    ): JSONObject {
        val id = DailyMemoryContract.text(input, "draft_id", 200)
        val version = DailyMemoryContract.integer(input, "expected_version", 1, Int.MAX_VALUE.toLong())
        DailyMemoryContract.text(input, "reason", 800)
        if (input.optString("decision") == "discard") {
            DailyMemoryContract.keys(input, setOf("draft_id", "expected_version", "decision", "reason", "operations", "after_days"))
            val row = one("SELECT day,version,state,result FROM dm_draft WHERE actor=? AND id=?", actor, id)
                ?: throw Conflict("not_found")
            val state = row.getString("state")
            val actual = row.getLong("version")
            if (state == "discarded" && actual in version..(version + 1) && row.getString("result").isNotBlank()) {
                // Never replace the reason or increment a finished draft's version.
                return JSONObject().put("saved", true).put("state", state).put("draft_id", id)
                    .put("skipped", true).put("remaining", unfinished(actor, row.getString("day")))
            }
            if (actual != version || state !in setOf("pending", "deferred")) throw Conflict("changed")
        }
        val frozen = original("$id:$version")
        val submission = if (frozen == null) input else {
            if (frozen.getString("action") != "review" || frozen.getString("id") != id)
                throw Conflict("different_action")
            val prior = frozen.getJSONObject("details")
            fun intent(value: JSONObject) = store.canonical(JSONObject(value.toString()).apply { remove("reason") })
            if (intent(input) != intent(prior)) throw Conflict("different_decision")
            prior
        }
        // Run all normal checks even on a resumed request. The same exact
        // details must reach the server and local draft after an interrupted ACK.
        decide(actor, submission, validateOnly = true)
        write(submission)
        return decide(actor, submission).put("resumed", frozen != null)
    }

    suspend fun submit(
        actor: String, details: JSONObject, original: (String) -> JSONObject?, write: suspend (JSONObject) -> Unit
    ): JSONObject {
        if (!details.has("draft_ids")) return submitOne(actor, details, original, write)
        val items = DailyMemoryTool.discardRequests(details)
        val conflicts = JSONArray()
        var applied = 0
        var skipped = 0
        var resumed = 0
        val result = JSONObject()
        for ((index, item) in items.withIndex()) {
            try {
                val receipt = submitOne(actor, item, original, write)
                if (receipt.optBoolean("skipped")) skipped++ else applied++
                if (receipt.optBoolean("resumed")) resumed++
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                // Only conflicts confined to one draft let us continue. A network
                // break, revoked owner or uncertain ACK stops all further writes.
                val code = when (failure) {
                    is Conflict -> failure.code
                    is DailyMemoryCloud.OperationChanged -> "different_decision"
                    is SyncHttpError -> failure.code.takeIf { it in setOf("memory_operation_changed", "memory_version_changed",
                        "memory_draft_version_changed", "memory_draft_already_handled") }
                    else -> null
                }
                if (code == null) {
                    result.put("unconfirmed_from", index + 1)
                        .put("failure", if (failure is SyncHttpError) failure.code else failure.javaClass.simpleName)
                    break
                }
                conflicts.put(JSONObject().put("at", index + 1).put("code", code).apply {
                    if (conflicts.length() < DailyMemoryContract.PAGE) put("draft_id", item.getString("draft_id"))
                })
            }
        }
        val confirmed = applied + skipped
        val done = confirmed == items.size
        return result.put("saved", done).put("state", if (done) "discarded" else "incomplete")
            .put("count", confirmed).put("applied", applied).put("skipped", skipped).put("resumed", resumed)
            .put("conflicts", conflicts).put("remaining", items.size - confirmed).apply {
                if (!done) put("stop_repair", has("unconfirmed_from")).put("next", retryGuide)
            }
    }

    fun decide(actor: String, input: JSONObject, validateOnly: Boolean = false): JSONObject = store.transaction {
        DailyMemoryContract.keys(input, setOf("draft_id", "expected_version", "decision", "reason", "operations", "after_days"))
        val id = DailyMemoryContract.text(input, "draft_id", 200)
        val version = DailyMemoryContract.integer(input, "expected_version", 1, Int.MAX_VALUE.toLong()).toInt()
        val decision = DailyMemoryContract.choice(input, "decision", setOf("publish", "link", "discard", "defer"))
        val reason = DailyMemoryContract.text(input, "reason", 800)
        val draft = store.draft(actor, id)
        val result = JSONObject().put("reason", reason)
        var after = 0
        if (decision == "publish" || decision == "link") {
            val operations = DailyMemoryContract.array(input, "operations", 1)
            val receipts = (0 until operations.length()).map { i ->
                val op = operations.getString(i)
                require(op.length in 1..160)
                val receipt = store.receipt(actor, op)
                require(receipt.optString("state") == "saved") { "操作 $op 尚无成功回执，先核对或续接原操作" }
                receipt.getJSONObject("result").also { saved ->
                    require(saved.getBoolean("saved") && store.record(actor, saved.getString("uuid")) != null) { "正式记录尚未核实，不能推进池进度" }
                }
            }
            val covered = receipts.flatMap { saved -> saved.getJSONArray("already_saved_points").let { points ->
                (0 until points.length()).map { points.getString(it) }
            } }.toSet()
            val evidence = draft.getJSONObject("payload").getJSONArray("evidence")
            require((0 until evidence.length()).all { evidence.getJSONObject(it).getString("point_id") in covered }) {
                "保存回执尚未覆盖本条所有记忆点；重叠标记仅供核对，不能据此宣布整条已入库"
            }
            result.put("saved", true).put("operations", operations).put("receipts", JSONArray(receipts))
        } else if (decision == "defer") {
            after = store.effectiveDays(actor) + DailyMemoryContract.integer(input, "after_days", 1, 30).toInt()
        }
        val state = mapOf("publish" to "published", "link" to "linked", "discard" to "discarded", "defer" to "deferred").getValue(decision)
        if (validateOnly || decision == "discard") {
            // A replica may advance between validation and acknowledgement.
            // Classify this draft alone while still inside the local transaction.
            val current = draft.getInt("version") == version && draft.getString("state") in setOf("pending", "deferred")
            val replay = draft.getString("state") == state && draft.getString("result").isNotBlank() &&
                store.canonical(JSONObject(draft.getString("result"))) == store.canonical(result)
            if (!current && !replay) throw Conflict("changed")
            if (validateOnly) return@transaction JSONObject().put("validated", true)
        }
        store.markDraft(actor, id, version, state, result, after)
        seal(actor, draft.getString("day"))
        JSONObject().put("saved", true).put("draft_id", id).put("state", state).put("remaining", unfinished(actor, draft.getString("day")))
    }

    /** Seal only after durable collection and explicit decisions. Deferred items
     * keep exact locators in a bounded handoff; they are never declared facts. */
    fun seal(actor: String, day: String): Boolean {
        if (unfinished(actor, day) > 0 || uncovered(actor, day)) return false
        val (start, end) = bounds(actor, day)
        db.execSQL("INSERT OR IGNORE INTO dm_review(actor,day,state,start_at,end_at) VALUES(?,?,'published',?,?)", arrayOf<Any>(actor, day, start, end))
        db.execSQL("UPDATE dm_review SET state='published',handed_off=1,start_at=?,end_at=?,error='' WHERE actor=? AND day=?", arrayOf<Any>(start, end, actor, day))
        return true
    }
    fun finish(actor: String, ticket: String, outcome: String, now: Long = System.currentTimeMillis()) = store.transaction {
        val row = one("SELECT * FROM dm_review WHERE actor=? AND ticket=?", actor, ticket) ?: return@transaction
        val day = row.getString("day")
        if (row.getString("state") == "published" || seal(actor, day)) return@transaction
        val progressed = unfinished(actor, day) < row.getInt("before_count")
        val attempts = if (progressed) 0 else row.getInt("attempts") + 1
        db.execSQL("UPDATE dm_review SET state=?,attempts=?,retry_at=?,error=? WHERE actor=? AND ticket=?",
            arrayOf<Any>(if (attempts >= 3) "blocked" else "pending", attempts,
                now + if (progressed) 60_000L else 30 * 60_000L,
                if (progressed) "" else "本轮未推进整理：$outcome；已保存回执仍有效，勿重复执行", actor, ticket))
    }
    fun sealReady(actor: String) {
        val days = db.query("SELECT DISTINCT day FROM dm_draft WHERE actor=? AND state!='pending' AND NOT EXISTS(SELECT 1 FROM dm_review r WHERE r.actor=dm_draft.actor AND r.day=dm_draft.day AND r.handed_off=1) ORDER BY day LIMIT 4", arrayOf<Any>(actor)).use { c -> buildList { while(c.moveToNext()) add(c.getString(0)) } }
        days.forEach { seal(actor, it) }
    }
    fun recover(actor: String) = db.execSQL("UPDATE dm_review SET state='pending',retry_at=0,error='上次整理中断，先核对真实回执' WHERE actor=? AND state='running'", arrayOf<Any>(actor))
    fun resume(actor: String, day: String) {
        LocalDate.parse(day)
        requireNotNull(one("SELECT day FROM dm_review WHERE actor=? AND day=? AND state='blocked'", actor, day)) { "没有当前助手此日期的暂停整理" }
        db.execSQL("UPDATE dm_review SET state='pending',attempts=0,retry_at=0 WHERE actor=? AND day=? AND state='blocked'", arrayOf<Any>(actor, day))
    }
    fun status(actor: String, offset: Int): JSONObject {
        require(offset >= 0)
        val items = db.query("SELECT day,state,sequence,retry_at,error,attempts FROM dm_review WHERE actor=? ORDER BY day DESC LIMIT 13 OFFSET ?", arrayOf<Any>(actor, offset)).use { c -> buildList {
            while (c.moveToNext()) add(JSONObject().put("day", c.getString(0)).put("state", c.getString(1))
                .put("sequence", c.getLong(2)).put("retry_at", c.getLong(3)).put("error", c.getString(4)).put("attempts", c.getInt(5)))
        } }
        return JSONObject().put("items", JSONArray(items.take(12))).put("next_offset", if (items.size > 12) offset + 12 else JSONObject.NULL)
    }
}
