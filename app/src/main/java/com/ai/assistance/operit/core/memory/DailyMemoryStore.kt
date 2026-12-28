package com.ai.assistance.operit.core.memory

import com.ai.assistance.operit.core.chronology.MemoryYearText

import android.content.Context
import android.database.Cursor
import androidx.sqlite.db.SupportSQLiteDatabase
import com.ai.assistance.operit.data.db.AppDatabase
import org.json.JSONArray
import org.json.JSONObject
import java.time.ZoneId

/** Technical inbox/receipts share the durable chat DB. Formal content remains in ObjectBox.
 * No query here loads the full inbox or a whole assistant's history into memory. */
internal class DailyMemoryStore(private val db: SupportSQLiteDatabase) {
    constructor(context: Context) : this(AppDatabase.getDatabase(context).openHelper.writableDatabase)

    companion object {
        fun install(db: SupportSQLiteDatabase) {
            // Idempotent additions: do not change Room's existing entities or migrations.
            val statements = listOf(
                "CREATE TABLE IF NOT EXISTS dm_config (actor TEXT PRIMARY KEY, profile TEXT NOT NULL UNIQUE, zone TEXT NOT NULL, enabled INTEGER NOT NULL, activated INTEGER NOT NULL, hour INTEGER NOT NULL DEFAULT 1, next_collect INTEGER NOT NULL DEFAULT 0, last_error TEXT NOT NULL DEFAULT '', source_floor INTEGER NOT NULL DEFAULT 0, legacy_profile TEXT NOT NULL DEFAULT '')",
                "CREATE TABLE IF NOT EXISTS dm_dirty (actor TEXT NOT NULL, message INTEGER NOT NULL, generation INTEGER NOT NULL, changed INTEGER NOT NULL, captured INTEGER NOT NULL DEFAULT 0, position INTEGER NOT NULL DEFAULT 0, parser TEXT NOT NULL DEFAULT '', retry_at INTEGER NOT NULL DEFAULT 0, error TEXT NOT NULL DEFAULT '', PRIMARY KEY(actor,message))",
                "CREATE TABLE IF NOT EXISTS dm_source (id TEXT PRIMARY KEY, actor TEXT NOT NULL, chat TEXT NOT NULL, message INTEGER NOT NULL, generation INTEGER NOT NULL, variant INTEGER NOT NULL, author TEXT NOT NULL, at INTEGER NOT NULL, day TEXT NOT NULL, start INTEGER NOT NULL, text TEXT NOT NULL, digest TEXT NOT NULL, status TEXT NOT NULL DEFAULT 'pending', batch TEXT)",
                "CREATE INDEX IF NOT EXISTS dm_source_queue ON dm_source(actor,status,day,at,id)",
                "CREATE TABLE IF NOT EXISTS dm_batch (id TEXT PRIMARY KEY, actor TEXT NOT NULL, day TEXT NOT NULL, sources TEXT NOT NULL, state TEXT NOT NULL, attempts INTEGER NOT NULL DEFAULT 0, retry_at INTEGER NOT NULL DEFAULT 0, error TEXT NOT NULL DEFAULT '')",
                "CREATE INDEX IF NOT EXISTS dm_batch_queue ON dm_batch(actor,state,retry_at,day)",
                "CREATE TABLE IF NOT EXISTS dm_draft (id TEXT PRIMARY KEY, actor TEXT NOT NULL, batch TEXT NOT NULL, day TEXT NOT NULL, payload TEXT NOT NULL, version INTEGER NOT NULL, state TEXT NOT NULL, review_after INTEGER NOT NULL DEFAULT 0, result TEXT NOT NULL DEFAULT '')",
                "CREATE INDEX IF NOT EXISTS dm_draft_queue ON dm_draft(actor,state,day,id)",
                "CREATE TABLE IF NOT EXISTS dm_operation (actor TEXT NOT NULL, id TEXT NOT NULL, request_hash TEXT NOT NULL, request TEXT NOT NULL, state TEXT NOT NULL, result TEXT NOT NULL DEFAULT '', PRIMARY KEY(actor,id))",
                "CREATE TABLE IF NOT EXISTS dm_point (actor TEXT NOT NULL, source TEXT NOT NULL, point TEXT NOT NULL, start INTEGER NOT NULL, end INTEGER NOT NULL, quote TEXT NOT NULL, uuid TEXT NOT NULL, version INTEGER NOT NULL, receipt TEXT NOT NULL, PRIMARY KEY(actor,point,uuid))",
                "CREATE INDEX IF NOT EXISTS dm_point_source ON dm_point(actor,source)",
                "CREATE INDEX IF NOT EXISTS dm_point_memory ON dm_point(actor,uuid,point)",
                "CREATE TABLE IF NOT EXISTS dm_record (actor TEXT NOT NULL, uuid TEXT NOT NULL, version INTEGER NOT NULL, kind TEXT NOT NULL, layer INTEGER NOT NULL, importance REAL NOT NULL, protected INTEGER NOT NULL, state TEXT NOT NULL, source_at INTEGER NOT NULL, recorded_at INTEGER NOT NULL, reviewed_day INTEGER NOT NULL, review_after INTEGER NOT NULL, title TEXT NOT NULL, receipt TEXT NOT NULL, PRIMARY KEY(actor,uuid))",
                "CREATE INDEX IF NOT EXISTS dm_record_review ON dm_record(actor,state,review_after)",
                "CREATE TABLE IF NOT EXISTS dm_interaction (actor TEXT NOT NULL, day TEXT NOT NULL, PRIMARY KEY(actor,day))",
                "CREATE TABLE IF NOT EXISTS dm_review (actor TEXT NOT NULL, day TEXT NOT NULL, state TEXT NOT NULL, sequence INTEGER NOT NULL DEFAULT 0, retry_at INTEGER NOT NULL DEFAULT 0, error TEXT NOT NULL DEFAULT '', PRIMARY KEY(actor,day))",
                "CREATE TABLE IF NOT EXISTS dm_draft_history (actor TEXT NOT NULL, id TEXT NOT NULL, version INTEGER NOT NULL, payload TEXT NOT NULL, state TEXT NOT NULL, result TEXT NOT NULL, reason TEXT NOT NULL, at INTEGER NOT NULL, PRIMARY KEY(actor,id,version))",
                "CREATE TABLE IF NOT EXISTS dm_summary (chat TEXT NOT NULL, at INTEGER NOT NULL, source_start INTEGER NOT NULL, digest TEXT NOT NULL, PRIMARY KEY(chat,at))",
                "CREATE TABLE IF NOT EXISTS dm_index (actor TEXT NOT NULL, operation TEXT NOT NULL, receipt TEXT NOT NULL, PRIMARY KEY(actor,operation))"
            )
            db.beginTransaction()
            try {
                statements.forEach { db.execSQL(it) }
                val indexColumns = db.query("PRAGMA table_info(dm_index)").use { c -> buildSet { while(c.moveToNext()) add(c.getString(1)) } }
                mapOf("attempts" to "INTEGER NOT NULL DEFAULT 0", "retry_at" to "INTEGER NOT NULL DEFAULT 0", "error" to "TEXT NOT NULL DEFAULT ''").forEach { (name, type) ->
                    if (name !in indexColumns) db.execSQL("ALTER TABLE dm_index ADD COLUMN $name $type")
                }
                DailyMemoryRevisionReview.install(db)
                DailyMemoryIndex.install(db)
                MemoryTurnLedger.install(db)
                DailyMemoryMaintenance.install(db)
                DailyMemoryCloud.install(db)
                DailyMemoryTransfer.install(db)
                DailyMemoryThreads.install(db)
                DailyMemoryBackup.install(db)
                DailyMemoryReview.install(db)
                DailyMemoryCapture.install(db)
                db.setTransactionSuccessful()
            }
            finally { db.endTransaction() }
        }
        private fun row(c: Cursor): JSONObject = JSONObject().apply {
            c.columnNames.forEachIndexed { i, key -> put(key, when (c.getType(i)) {
                Cursor.FIELD_TYPE_NULL -> JSONObject.NULL
                Cursor.FIELD_TYPE_INTEGER -> c.getLong(i)
                Cursor.FIELD_TYPE_FLOAT -> c.getDouble(i)
                else -> c.getString(i)
            }) }
        }
    }

    fun <T> transaction(block: () -> T): T {
        db.beginTransaction()
        try { val value = block(); db.setTransactionSuccessful(); return value }
        finally { db.endTransaction() }
    }
    private fun one(sql: String, vararg args: Any): JSONObject? = db.query(sql, args).use { if (it.moveToFirst()) row(it) else null }
    private fun rows(sql: String, vararg args: Any): List<JSONObject> = db.query(sql, args).use { c ->
        buildList { while (c.moveToNext()) add(row(c)) }
    }
    private fun count(sql: String, vararg args: Any): Int = db.query(sql, args).use { it.moveToFirst(); it.getInt(0) }
    fun config(actor: String) = one("SELECT * FROM dm_config WHERE actor=?", actor)
    fun enabled(actor: String) = config(actor)?.getInt("enabled") == 1
    fun poolEnabled(actor: String) = config(actor)?.getInt("pool_enabled") == 1

    /** Only stop draft production. The review queue, drafts and formal memory share the same route. */
    fun setPool(actor: String, enabled: Boolean, changedAt: Long) = transaction {
        val current = requireNotNull(config(actor)) { "请先启用当日记忆库" }
        require(changedAt > 0)
        if (changedAt < current.getLong("pool_changed_at")) return@transaction
        db.execSQL("UPDATE dm_config SET pool_enabled=?,pool_changed_at=?,next_collect=0 WHERE actor=?",
            arrayOf<Any>(if (enabled) 1 else 0, changedAt, actor))
    }
    fun identityScope(actor: String): String = one("SELECT subject FROM dm_cloud WHERE actor=?", actor)?.getString("subject") ?: actor
    fun profile(actor: String): String = requireNotNull(config(actor)) { "尚未启用当日记忆" }.getString("profile")
    fun actorForProfile(profile: String): String? = one("SELECT actor FROM dm_config WHERE profile=?", profile)?.getString("actor")
    fun activate(actor: String, zone: String, now: Long, legacyProfile: String = "", enabled: Boolean = true, pool: JSONObject? = null) = transaction {
        require(actor.isNotBlank() && actor.length <= 200 && !actor.startsWith("group:")) { "需要具体助手身份，群聊单独保留" }
        ZoneId.of(zone)
        val old = config(actor)
        if (old == null) db.execSQL("INSERT INTO dm_config(actor,profile,zone,enabled,activated) VALUES(?,?,?,?,?)",
            arrayOf<Any>(actor, DailyMemoryContract.profile(actor), zone, if (enabled) 1 else 0, now))
        else db.execSQL("UPDATE dm_config SET enabled=? WHERE actor=?", arrayOf<Any>(if (enabled) 1 else 0, actor))
        // A newly paired phone must see the pool choice before seeding today's messages.
        if (pool != null) setPool(actor, pool.getBoolean("enabled"), pool.getLong("changed_at"))
        if (old == null) {
            val floor = java.time.Instant.ofEpochMilli(now).atZone(ZoneId.of(zone)).toLocalDate()
                .atStartOfDay(ZoneId.of(zone)).toInstant().toEpochMilli()
            db.execSQL("UPDATE dm_config SET source_floor=?,legacy_profile=? WHERE actor=?", arrayOf<Any>(floor, legacyProfile, actor))
            DailyMemoryCapture(db).seed(actor, floor, now)
        } else DailyMemoryCapture(db).seed(actor, old.getLong("source_floor"), now)
        requireNotNull(config(actor))
    }
    fun configure(actor: String, hour: Int, enabled: Boolean) {
        require(hour in 0..23)
        requireNotNull(config(actor))
        db.execSQL("UPDATE dm_config SET hour=?,enabled=? WHERE actor=?", arrayOf<Any>(hour, if (enabled) 1 else 0, actor))
    }
    fun actors(offset: Int = 0): List<JSONObject> {
        require(offset >= 0)
        return rows("SELECT * FROM dm_config WHERE enabled=1 ORDER BY actor LIMIT 12 OFFSET ?", offset)
    }
    fun collectionResult(actor: String, next: Long, error: String = "") = db.execSQL(
        "UPDATE dm_config SET next_collect=?,last_error=? WHERE actor=?", arrayOf<Any>(next, error.take(1000), actor))

    fun routesChat(chat: String) = one("SELECT c.actor FROM dm_config c JOIN chats h ON h.characterCardId=c.actor WHERE h.id=? AND h.characterGroupId IS NULL", chat)?.getString("actor")
    fun legacyRetired(profile: String) = count("SELECT COUNT(*) FROM dm_config WHERE legacy_profile=? OR profile=?", profile, profile) > 0

    fun source(actor: String, id: String): JSONObject = (one("SELECT * FROM dm_source WHERE actor=? AND id=?", actor, id)
        ?: throw DailyMemoryContract.Issue("source", "来源不属于当前助手或不存在。用 get 查记忆 uuid 取 evidence[].source，或从 capture_current / sources 取 items[].id。不要猜原话或用消息号、材料号、point_id、回执代替。"))
        .put("parent_offset_unit", "unicode_code_points").put("evidence_offset_unit", "utf16")
        .put("already_saved", JSONArray(rows("SELECT point,start,end,substr(quote,1,160) AS quote_excerpt,uuid,version,receipt FROM dm_point WHERE actor=? AND source=? ORDER BY point LIMIT 24", actor, id)))

    fun pointMarkers(actor: String, point: String) = JSONArray(rows(
        "SELECT point,uuid,version,receipt FROM dm_point WHERE actor=? AND point=? ORDER BY uuid LIMIT 12", actor, point))

    fun evidenceMarkers(actor: String, source: String, start: Int, end: Int) = JSONArray(rows(
        "SELECT point,start,end,uuid,version,receipt FROM dm_point WHERE actor=? AND source=? AND start<? AND end>? ORDER BY start,point LIMIT 12",
        actor, source, end, start))

    fun sources(actor: String, day: String?, offset: Int): JSONObject {
        require(offset >= 0)
        val items = rows("SELECT id,day,author,at,start,length(text) AS characters,status FROM dm_source WHERE actor=? AND (?='' OR day=?) ORDER BY at,id LIMIT 13 OFFSET ?",
            actor, day.orEmpty(), day.orEmpty(), offset)
        return page(items, offset)
    }
    private fun page(items: List<JSONObject>, offset: Int) = JSONObject().put("items", JSONArray(items.take(12)))
        .put("next_offset", if (items.size > 12) offset + 12 else JSONObject.NULL)

    /** A caller must have read the exact source; unchanged IDs cannot replace saved bytes. */
    fun putSource(actor: String, input: JSONObject) {
        val text = DailyMemoryContract.text(input, "text", DailyMemoryContract.SOURCE_CHARS)
        val id = DailyMemoryContract.text(input, "id", 200)
        val old = one("SELECT digest FROM dm_source WHERE actor=? AND id=?", actor, id)
        val digest = DailyMemoryContract.hash(text)
        if (old != null) { check(old.getString("digest") == digest) { "来源ID对应不同版本" }; return }
        val c = requireNotNull(config(actor))
        val at = input.getLong("at")
        // Explicit saves, replicated evidence and late tool receipts remain usable as sources.
        // Decide eligibility in the INSERT, so concurrent toggles cannot queue them for backfill.
        db.execSQL("""INSERT INTO dm_source(id,actor,chat,message,generation,variant,author,at,day,start,text,digest,status)
            SELECT ?,?,?,?,?,?,?,?,?,?,?,?,CASE WHEN pool_enabled=1 AND ?>=pool_changed_at THEN 'pending' ELSE 'outside_pool' END
            FROM dm_config WHERE actor=?""", arrayOf<Any>(
            id, actor, input.getString("chat"), input.getLong("message"), input.getLong("generation"), input.getInt("variant"),
            input.getString("author"), at, input.optString("day").takeIf { it.isNotBlank() }?.also { java.time.LocalDate.parse(it) }
                ?: DailyMemoryContract.day(at, c.getString("zone")), input.getInt("start"), text, digest, at, actor))
    }

    fun markHistoricalSource(actor: String,id: String) = db.execSQL("UPDATE dm_source SET status='collected' WHERE actor=? AND id=? AND author='legacy_record'",arrayOf<Any>(actor,id))

    fun nextBatch(actor: String, now: Long): JSONObject? = transaction {
        if (!poolEnabled(actor)) return@transaction null
        // Old clients blocked exact, unique quotes solely on model arithmetic.
        // Reopen only that obsolete failure once; clearing it makes subsequent
        // real failures keep their normal bounded retry/blocked lifecycle.
        db.execSQL("UPDATE dm_batch SET state='retry',attempts=0,retry_at=0,error='' WHERE actor=? AND state IN ('retry','blocked') AND error LIKE ?",
            arrayOf<Any>(actor, "evidence[%]: quote在该来源唯一匹配的位置为start=%（UTF-16），请修正start"))
        one("SELECT * FROM dm_batch WHERE actor=? AND state IN ('pending','retry') AND retry_at<=? ORDER BY day,id LIMIT 1", actor, now)?.let { return@transaction it }
        val first = one("SELECT day FROM dm_source WHERE actor=? AND status='pending' ORDER BY day,at,id LIMIT 1", actor) ?: return@transaction null
        val day = first.getString("day")
        val available = rows("SELECT id,length(text) AS characters FROM dm_source WHERE actor=? AND day=? AND status='pending' ORDER BY at,id LIMIT 4", actor, day)
        var budget = DailyMemoryContract.INPUT_CHARS
        val ids = available.takeWhile { budget -= source(actor, it.getString("id")).toString().length; budget >= 0 }.map { it.getString("id") }
        check(ids.isNotEmpty())
        val id = DailyMemoryContract.hash("${identityScope(actor)}:${ids.joinToString("|")}")
        db.execSQL("INSERT INTO dm_batch(id,actor,day,sources,state) VALUES(?,?,?,?,'pending')", arrayOf<Any>(id, actor, day, JSONArray(ids).toString()))
        ids.forEach { db.execSQL("UPDATE dm_source SET status='batched',batch=? WHERE actor=? AND id=? AND status='pending'", arrayOf<Any>(id, actor, it)) }
        requireNotNull(one("SELECT * FROM dm_batch WHERE actor=? AND id=?", actor, id))
    }
    fun batchSources(actor: String, batch: JSONObject): Map<String, JSONObject> {
        require(batch.getString("actor") == actor)
        val ids = JSONArray(batch.getString("sources"))
        return (0 until ids.length()).associate { ids.getString(it).let { id -> id to source(actor, id) } }
    }

    /** Entire helper reply is validated before any coverage moves. Every source is accounted for. */
    fun collect(actor: String, batchId: String, reply: JSONObject, validateOnly: Boolean = false, replica: Boolean = false): JSONObject = transaction {
        // A remote receipt is a previously committed draft. Later edits and formal saves depend on it.
        if (!replica && !poolEnabled(actor)) return@transaction JSONObject().put("saved", false).put("paused", true)
        require(if (replica) config(actor) != null else enabled(actor)) { "本助手当日记忆收集已关闭，批次保留待处理" }
        val batch = requireNotNull(one("SELECT * FROM dm_batch WHERE actor=? AND id=?", actor, batchId))
        if (batch.getString("state") == "collected") return@transaction JSONObject().put("saved", true).put("batch", batchId).put("replayed", true)
        DailyMemoryContract.keys(reply, setOf("events", "empty_sources"))
        val available = batchSources(actor, batch)
        val a = DailyMemoryContract.array(reply, "events")
        val drafts = (0 until a.length()).map { DailyMemoryContract.draft(a.getJSONObject(it), available) }
        val empty = DailyMemoryContract.array(reply, "empty_sources", max = 4)
        val covered = drafts.flatMap { draft -> draft.getJSONArray("evidence").let { e -> (0 until e.length()).map { e.getJSONObject(it).getString("source") } } }.toMutableSet()
        for (i in 0 until empty.length()) {
            val e = empty.getJSONObject(i)
            DailyMemoryContract.keys(e, setOf("source", "reason"))
            val id = DailyMemoryContract.text(e, "source", 200)
            require(id in available && id !in covered) { "empty_sources 必须指向本批独立来源" }
            val source = available.getValue(id)
            require(source.getString("text").isBlank() || DailyMemorySourceFilter.mechanical(source.getString("author"), source.getString("text"))) { "有文字的来源必须保留至少一条事件，轻重留待主模型判断" }
            DailyMemoryContract.text(e, "reason", 200); covered.add(id)
        }
        require(covered == available.keys) { "以下来源仍缺少事件引用：${(available.keys - covered).joinToString()}，请逐一核对原话" }
        if (validateOnly) return@transaction JSONObject().put("saved", false).put("validated", true)
        drafts.forEachIndexed { i, draft ->
            val id = "$batchId:$i"
            db.execSQL("INSERT INTO dm_draft(id,actor,batch,day,payload,version,state) VALUES(?,?,?,?,?,1,'pending')",
                arrayOf<Any>(id, actor, batchId, batch.getString("day"), draft.toString()))
        }
        db.execSQL("UPDATE dm_source SET status='collected' WHERE actor=? AND batch=?", arrayOf<Any>(actor, batchId))
        db.execSQL("UPDATE dm_batch SET state='collected',error='' WHERE actor=? AND id=?", arrayOf<Any>(actor, batchId))
        JSONObject().put("saved", true).put("batch", batchId).put("draft_count", drafts.size)
    }
    internal fun receiveBatch(actor: String, packet: JSONObject) = transaction {
        val id = packet.getString("id")
        val input = packet.getJSONArray("sources")
        require(input.length() in 1..4)
        val ids = (0 until input.length()).map { i -> input.getJSONObject(i).also { putSource(actor, it) }.getString("id") }
        for (sourceId in ids) {
            val previous = one("SELECT batch FROM dm_source WHERE actor=? AND id=?", actor, sourceId)?.optString("batch").orEmpty()
            if (previous.isNotBlank() && previous != id) {
                db.execSQL("UPDATE dm_batch SET state='superseded' WHERE actor=? AND id=? AND state!='collected'", arrayOf<Any>(actor, previous))
                db.execSQL("UPDATE dm_source SET status='pending',batch='' WHERE actor=? AND batch=? AND status!='collected'", arrayOf<Any>(actor, previous))
            }
        }
        db.execSQL("INSERT OR IGNORE INTO dm_batch(id,actor,day,sources,state) VALUES(?,?,?,?,'pending')",
            arrayOf<Any>(id, actor, packet.getString("day"), JSONArray(ids).toString()))
        db.execSQL("UPDATE dm_source SET batch=? WHERE actor=? AND id IN (${ids.joinToString(",") { "?" }})", (listOf<Any>(id, actor) + ids).toTypedArray())
        collect(actor, id, packet.getJSONObject("reply"), replica = true)
    }
    fun failBatch(actor: String, batchId: String, error: String, now: Long) = db.execSQL(
        "UPDATE dm_batch SET state=CASE WHEN attempts>=2 THEN 'blocked' ELSE 'retry' END,attempts=attempts+1,retry_at=?,error=? WHERE actor=? AND id=? AND state IN ('pending','retry')",
        arrayOf<Any>(now + 30 * 60_000L, error.take(1000), actor, batchId))

    fun batches(actor: String, offset: Int): JSONObject {
        require(offset >= 0)
        return page(rows("SELECT id,day,state,attempts,retry_at,error FROM dm_batch WHERE actor=? AND state!='collected' ORDER BY day,id LIMIT 13 OFFSET ?", actor, offset), offset)
    }
    fun retryBatch(actor: String, id: String): Unit = transaction {
        require(poolEnabled(actor)) { "今日池已关闭自动新增，仍可整理已有草稿。请勿重复请求收集。" }
        requireNotNull(one("SELECT id FROM dm_batch WHERE actor=? AND id=? AND state IN ('retry','blocked')", actor, id)) { "没有本助手可重试的批次" }
        db.execSQL("UPDATE dm_batch SET state='retry',attempts=0,retry_at=0 WHERE actor=? AND id=?", arrayOf<Any>(actor, id))
        collectionResult(actor, 0)
    }

    fun pool(actor: String, day: String?, offset: Int): JSONObject {
        require(offset >= 0)
        val items = rows("SELECT * FROM dm_draft WHERE actor=? AND (?='' OR day=?) ORDER BY day,id LIMIT 13 OFFSET ?", actor, day.orEmpty(), day.orEmpty(), offset)
        items.forEach { item ->
            val payload = JSONObject(item.getString("payload"))
            item.remove("payload"); item.remove("result")
            item.put("title", payload.getString("title")).put("kind", payload.getString("kind"))
                .put("excerpt", payload.getString("text").take(240)).put("detail", "companion_memory action=pool_item id=${item.getString("id")}")
        }
        return page(items, offset)
    }
    fun draft(actor: String, id: String): JSONObject = (one("SELECT * FROM dm_draft WHERE actor=? AND id=?", actor, id)
        ?: throw DailyMemoryContract.Issue("id", "池条目不存在或不属于当前助手，先用 review_batch 或 pool 核对"))
        .apply { put("payload", JSONObject(getString("payload"))) }

    /** Persist intent before crossing into ObjectBox. Retrying a saved operation returns its receipt. */
    fun prepare(actor: String, id: String, request: JSONObject): JSONObject = transaction {
        require(id.isNotBlank() && id.length <= 160)
        require(request.toString().length <= DailyMemoryContract.RESPONSE_CHARS)
        // Hash the persisted JSON representation. JSONObject writes 1.0 as 1; a
        // restart must not mistake that normalization for a changed operation.
        val digest = DailyMemoryContract.hash(canonical(JSONObject(request.toString())))
        val previous = one("SELECT * FROM dm_operation WHERE actor=? AND id=?", actor, id)
        if (previous != null) {
            if (previous.getString("state") == "failed_uncommitted") {
                db.execSQL("UPDATE dm_operation SET request_hash=?,request=?,state='prepared',result='' WHERE actor=? AND id=?",
                    arrayOf<Any>(digest, request.toString(), actor, id))
                return@transaction requireNotNull(one("SELECT * FROM dm_operation WHERE actor=? AND id=?", actor, id))
            }
            require(previous.getString("request_hash") == digest) { "operation_id 已被占用；已准备/成功的操作不可换内容，先查 receipt；修订需新ID" }
            return@transaction previous
        }
        db.execSQL("INSERT INTO dm_operation(actor,id,request_hash,request,state) VALUES(?,?,?,?,'prepared')", arrayOf<Any>(actor, id, digest, request.toString()))
        requireNotNull(one("SELECT * FROM dm_operation WHERE actor=? AND id=?", actor, id))
    }
    fun receipt(actor: String, id: String) = one("SELECT id,state,result FROM dm_operation WHERE actor=? AND id=?", actor, id)?.apply {
        if (getString("result").isNotBlank()) put("result", JSONObject(getString("result")))
    } ?: JSONObject().put("saved", false).put("status", "not_prepared")

    fun operationRequest(actor: String, id: String): JSONObject = JSONObject(requireNotNull(
        one("SELECT request FROM dm_operation WHERE actor=? AND id=?", actor, id)) { "未找到当前助手的操作" }.getString("request"))

    fun interruptedOperation(actor: String): String? = one("SELECT id FROM dm_operation WHERE actor=? AND state='prepared' ORDER BY id LIMIT 1", actor)?.getString("id")
    fun recoveryNeedsReview(actor: String, id: String, error: String) = db.execSQL(
        "UPDATE dm_operation SET state='needs_review',result=? WHERE actor=? AND id=? AND state='prepared'",
        arrayOf<Any>(JSONObject().put("saved", false).put("reason", error.take(800)).put("next", "先核对原回执与来源，再retry原操作；不要另建重复记录").toString(), actor, id))

    fun pendingOperations(actor: String, offset: Int): JSONObject {
        require(offset >= 0)
        return page(rows("SELECT id,state FROM dm_operation WHERE actor=? AND state!='saved' ORDER BY id LIMIT 13 OFFSET ?", actor, offset), offset)
    }

    fun failedUncommitted(actor: String, id: String, reason: String) = db.execSQL(
        "UPDATE dm_operation SET state='failed_uncommitted',result=? WHERE actor=? AND id=? AND state IN ('prepared','needs_review')",
        arrayOf<Any>(JSONObject().put("saved", false).put("reason", reason.take(1000)).toString(), actor, id))

    fun record(actor: String, uuid: String) = one("SELECT * FROM dm_record WHERE actor=? AND uuid=?", actor, uuid)

    /** Check every retained source, including points added before the latest revision. */
    fun reflectionVersion(actor: String, chat: String, uuid: String): Int? = one("""
        SELECT r.version FROM dm_record r JOIN dm_point p ON p.actor=r.actor AND p.uuid=r.uuid
        LEFT JOIN dm_source s ON s.actor=p.actor AND s.id=p.source
        WHERE r.actor=? AND r.uuid=? GROUP BY r.version
        HAVING count(*)=sum(CASE WHEN s.chat=? AND s.author IN ('user','ai','assistant','tool_result') THEN 1 ELSE 0 END)
    """, actor, uuid, chat)?.getInt("version")

    /** An unchanged interpretation reuses the original acknowledged operation.
     * Candidate lookup starts from one exact point, never a title or fuzzy match. */
    fun unchangedReflection(actor: String, point: String, request: JSONObject): JSONObject? {
        val target = request.optString("target_uuid")
        db.query("""SELECT r.uuid,r.version,o.request,o.result FROM dm_point p
            JOIN dm_record r ON r.actor=p.actor AND r.uuid=p.uuid AND r.kind='interpretation'
            JOIN dm_operation o ON o.actor=r.actor AND o.id=r.receipt AND o.state='saved'
            WHERE p.actor=? AND p.point=? AND (?='' OR r.uuid=?)""", arrayOf<Any>(actor, point, target, target)).use { c ->
            while (c.moveToNext()) {
                val previous = JSONObject(c.getString(2))
                // Compare against the actual current target. The prior command may
                // have created this same record, or updated its preceding revision.
                if (target.isNotEmpty()) {
                    previous.put("target_uuid", c.getString(0)).put("expected_version", c.getInt(1))
                } else {
                    previous.remove("target_uuid")
                    previous.remove("expected_version")
                }
                if (!DailyMemoryReflection.samePublication(previous, request)) continue
                val receipt = JSONObject(c.getString(3))
                if (receipt.optBoolean("saved") && receipt.optString("uuid") == c.getString(0) &&
                    receipt.optInt("version") == c.getInt(1)) return receipt.put("unchanged", true)
            }
        }
        return null
    }
    fun registerRecord(actor: String, uuid: String, version: Int, memory: JSONObject, sourceAt: Long, receipt: String, now: Long, yearRevision: Boolean = false) {
        if (yearRevision && version > 1 && record(actor, uuid) != null) {
            // A date correction is not a new review, interaction or change of protection.
            db.execSQL("UPDATE dm_record SET version=?,title=?,receipt=? WHERE actor=? AND uuid=?",
                arrayOf<Any>(version, memory.getString("title"), receipt, actor, uuid))
            return
        }
        val day = effectiveDays(actor)
        val layer = memory.getInt("layer")
        val interval = when (layer) { 1 -> 3; 2 -> 14; else -> 60 }
        db.execSQL("INSERT OR REPLACE INTO dm_record(actor,uuid,version,kind,layer,importance,protected,state,source_at,recorded_at,reviewed_day,review_after,title,receipt,retention) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
            arrayOf<Any>(actor, uuid, version, memory.getString("kind"), layer, memory.getDouble("importance"),
                if (memory.getBoolean("protected")) 1 else 0, memory.getString("state"), sourceAt, now, day, day + interval, memory.getString("title"), receipt, memory.optString("retention", "active")))
    }

    fun finish(actor: String, id: String, uuid: String, version: Int, points: List<DailyMemoryContract.Point>, result: JSONObject) = transaction {
        val operation = requireNotNull(one("SELECT * FROM dm_operation WHERE actor=? AND id=?", actor, id))
        if (operation.getString("state") == "saved") return@transaction
        require(result.getBoolean("saved") && result.getString("uuid") == uuid && version > 0)
        for (p in points) {
            source(actor, p.source) // Actor guard applies even on recovery.
            db.execSQL("UPDATE dm_point SET version=?,receipt=? WHERE actor=? AND point=? AND uuid=? AND version<?",
                arrayOf<Any>(version, id, actor, p.id, uuid, version))
            db.execSQL("INSERT INTO dm_point(actor,source,point,start,end,quote,uuid,version,receipt) SELECT ?,?,?,?,?,?,?,?,? WHERE NOT EXISTS(SELECT 1 FROM dm_point WHERE actor=? AND point=? AND uuid=?)",
                arrayOf<Any>(actor, p.source, p.id, p.start, p.start + p.quote.length, p.quote, uuid, version, id, actor, p.id, uuid))
        }
        db.execSQL("UPDATE dm_operation SET state='saved',result=? WHERE actor=? AND id=?", arrayOf<Any>(result.toString(), actor, id))
    }
    fun markDraft(actor: String, id: String, expected: Int, state: String, result: JSONObject, after: Int = 0) = transaction {
        require(state in setOf("published", "linked", "deferred", "discarded"))
        val row = draft(actor, id)
        if (row.getString("state") == state && row.getString("result").isNotBlank() &&
            canonical(JSONObject(row.getString("result"))) == canonical(result)) return@transaction
        require(row.getInt("version") == expected) { "池条目版本已变化，请重读后处理" }
        require(row.getString("state") in setOf("pending", "deferred")) { "此条已处理，先读取原回执" }
        if (state in setOf("published", "linked")) require(result.optBoolean("saved")) { "没有正式保存回执不能标已入库" }
        else require(result.optString("reason").isNotBlank()) { "暂存或舍弃须说明原因；原来源仍保留" }
        snapshotDraft(actor, row, result.optString("reason", state))
        db.execSQL("UPDATE dm_draft SET state=?,version=version+1,result=?,review_after=? WHERE actor=? AND id=?",
            arrayOf<Any>(state, result.toString(), after, actor, id))
    }

    private fun snapshotDraft(actor: String, row: JSONObject, reason: String) = db.execSQL(
        "INSERT OR IGNORE INTO dm_draft_history(actor,id,version,payload,state,result,reason,at) VALUES(?,?,?,?,?,?,?,?)",
        arrayOf<Any>(actor, row.getString("id"), row.getInt("version"), row.getJSONObject("payload").toString(),
            row.getString("state"), row.getString("result"), reason.take(800), System.currentTimeMillis()))


    /** Exclude withdrawn, consumed or discarded drafts. The formal body comes from its
     * acknowledged operation, never an older keyword or vector projection. */
    internal fun yearPage(actor: String, pool: Boolean, after: String): List<JSONObject> {
        val sql = if (pool) """SELECT id, version, payload FROM dm_draft
            WHERE actor=? AND id>? AND state IN ('pending','deferred') ORDER BY id LIMIT 48"""
        else """SELECT r.uuid AS id,r.version,o.request AS payload FROM dm_record r
            JOIN dm_operation o ON r.actor=o.actor AND r.receipt=o.id AND o.state='saved'
            WHERE r.actor=? AND r.uuid>? ORDER BY r.uuid LIMIT 48"""
        return rows(sql, actor, after).onEach { it.put("payload", JSONObject(it.getString("payload"))) }
    }

    internal fun yearSource(actor: String, id: String) = one(
        "SELECT day,chat,author,text,start FROM dm_source WHERE actor=? AND id=?", actor, id)

    internal fun yearDraft(actor: String, id: String): JSONObject? = one(
        "SELECT version,payload FROM dm_draft WHERE actor=? AND id=? AND state IN ('pending','deferred')", actor, id)
        ?.apply { put("payload", JSONObject(getString("payload"))) }

    // The history insert and draft update already share a transaction. A later real edit
    // cannot make an interrupted revision claim a different version.
    internal fun yearDraftCommitted(actor: String, id: String, expected: Int, reason: String) =
        one("SELECT reason FROM dm_draft_history WHERE actor=? AND id=? AND version=?", actor, id, expected)
            ?.getString("reason") == reason

    fun amendDraft(actor: String, id: String, expected: Int, payload: JSONObject, reason: String, validateOnly: Boolean = false): JSONObject = transaction {
        require(reason.isNotBlank() && reason.length <= 800)
        val old = draft(actor, id)

        val evidence = DailyMemoryContract.array(payload, "evidence", 1)
        val sources = (0 until evidence.length()).map { evidence.getJSONObject(it).getString("source") }.distinct().associateWith { source(actor, it) }
        val clean = DailyMemoryContract.draft(payload, sources)
        val dateOnly = reason.startsWith(MemoryYearText.REASON + " ") &&
            MemoryYearText.operation.matches(reason.removePrefix(MemoryYearText.REASON + " "))
        if (dateOnly) require(MemoryYearText.sameEvidence(old.getJSONObject("payload"), clean, ::canonical)) {
            "补年不能修改原始依据或草稿属性"
        }
        if (old.getInt("version") == expected + 1 && canonical(clean) == canonical(old.getJSONObject("payload"))) return@transaction old
        require(old.getInt("version") == expected && old.getString("state") in setOf("pending", "deferred")) { "池条目已变化或已处理，先重读当前版本" }
        if (validateOnly && DailyMemoryReflection.samePublication(clean, old.getJSONObject("payload")))
            return@transaction old.put("unchanged", true)
        val original = old.getJSONObject("payload").getJSONArray("evidence")
        require((0 until original.length()).any { original.getJSONObject(it).getString("source") in sources }) { "修订须保留与原条目的来源联系；新事件单独保存" }
        if (validateOnly) return@transaction JSONObject().put("validated", true)
        snapshotDraft(actor, old, reason)
        if (dateOnly) db.execSQL("UPDATE dm_draft SET payload=?,version=version+1 WHERE actor=? AND id=?",
            arrayOf<Any>(clean.toString(), actor, id))
        else db.execSQL("UPDATE dm_draft SET payload=?,version=version+1,state='pending',result='',review_after=0 WHERE actor=? AND id=?",
            arrayOf<Any>(clean.toString(), actor, id))
        draft(actor, id)
    }

    fun queueIndex(actor: String, operation: String, receipt: String) = db.execSQL(
        "INSERT OR IGNORE INTO dm_index(actor,operation,receipt) VALUES(?,?,?)", arrayOf<Any>(actor, operation, receipt))
    fun nextIndex(actor: String) = one("SELECT * FROM dm_index WHERE actor=? AND attempts<3 AND retry_at<=? ORDER BY operation LIMIT 1", actor, System.currentTimeMillis())
    fun indexFailed(actor: String, operation: String, error: String) = db.execSQL("UPDATE dm_index SET attempts=attempts+1,retry_at=?,error=? WHERE actor=? AND operation=?",
        arrayOf<Any>(System.currentTimeMillis() + 30 * 60_000L, error.take(800), actor, operation))
    fun retryIndexes(actor: String) = db.execSQL("UPDATE dm_index SET attempts=0,retry_at=0 WHERE actor=?", arrayOf<Any>(actor))
    fun indexed(actor: String, operation: String) = transaction {
        val current = one("SELECT result FROM dm_operation WHERE actor=? AND id=? AND state='saved'", actor, operation)
        if (current != null) {
            val result = JSONObject(current.getString("result")).put("index_ready", true).put("publication", "searchable")
            db.execSQL("UPDATE dm_operation SET result=? WHERE actor=? AND id=?", arrayOf<Any>(result.toString(), actor, operation))
        }
        db.execSQL("DELETE FROM dm_index WHERE actor=? AND operation=?", arrayOf<Any>(actor, operation))
    }

    fun interaction(actor: String, at: Long) {
        val c = requireNotNull(config(actor))
        db.execSQL("INSERT OR IGNORE INTO dm_interaction(actor,day) VALUES(?,?)", arrayOf<Any>(actor, DailyMemoryContract.day(at, c.getString("zone"))))
    }
    fun effectiveDays(actor: String) = count("SELECT count(*) FROM dm_interaction WHERE actor=?", actor)
    fun status(actor: String): JSONObject = JSONObject().put("config", config(actor) ?: JSONObject.NULL)
        .put("dirty_messages", count("SELECT count(*) FROM dm_dirty WHERE actor=? AND captured<generation", actor))
        .put("capture_errors", count("SELECT count(*) FROM dm_dirty WHERE actor=? AND error!=''", actor))
        .put("collection_blocked", count("SELECT count(*) FROM dm_batch WHERE actor=? AND state='blocked'", actor))
        .put("uncollected_segments", count("SELECT count(*) FROM dm_source WHERE actor=? AND status IN ('pending','batched')", actor))
        .put("pool_pending", count("SELECT count(*) FROM dm_draft WHERE actor=? AND state IN ('pending','deferred')", actor))
        .put("publication_pending", count("SELECT count(*) FROM dm_operation WHERE actor=? AND state!='saved'", actor))
        .put("revision_reviews_pending",count("SELECT count(*) FROM dm_revision_review q JOIN dm_record r ON r.actor=q.actor AND r.uuid=q.uuid AND r.version>=q.version WHERE q.actor=? AND q.state='pending'",actor))
        .put("vector_index_pending", count("SELECT count(*) FROM dm_index WHERE actor=?", actor))
        .put("effective_interaction_days", effectiveDays(actor))
        .put("rules", DailyMemoryContract.instructions)

    internal fun canonical(value: Any?): String = when (value) {
        is JSONObject -> value.keys().asSequence().toList().sorted().joinToString(prefix = "{", postfix = "}") { JSONObject.quote(it) + ":" + canonical(value.get(it)) }
        is JSONArray -> (0 until value.length()).joinToString(prefix = "[", postfix = "]") { canonical(value.get(it)) }
        is String -> JSONObject.quote(value)
        else -> value.toString()
    }
}
