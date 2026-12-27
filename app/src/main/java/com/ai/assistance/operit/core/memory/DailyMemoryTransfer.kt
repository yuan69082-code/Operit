package com.ai.assistance.operit.core.memory

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import com.ai.assistance.operit.data.db.AppDatabase
import com.ai.assistance.operit.data.preferences.AssistantScope
import com.ai.assistance.operit.data.repository.MemoryRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap

/** History migration is a separate resumable queue. It never enters today's pool,
 * increases the interaction clock, updates personality, or replays an old action. */
internal class DailyMemoryTransfer(private val context: Context) {
    private val db get() = AppDatabase.getDatabase(context).openHelper.writableDatabase
    private val store get() = DailyMemoryStore(db)
    companion object {
        const val RAW_LIMIT = 256 * 1024
        // File readers run in the app process. A process restart leaves an unfinished
        // staging row but no live reader. Do not use a timeout to evict a slow reader.
        private class Staging(var completed: Int = 0, var held: Int = 0)
        private val readers = ConcurrentHashMap<Pair<String, String>, Staging>()
        fun install(db: SupportSQLiteDatabase) {
            MemorySpaceClaims.install(db)
            db.execSQL("CREATE TABLE IF NOT EXISTS dm_transfer_job(actor TEXT NOT NULL,id TEXT NOT NULL,source TEXT NOT NULL,state TEXT NOT NULL,created INTEGER NOT NULL,error TEXT NOT NULL DEFAULT '',archive TEXT NOT NULL DEFAULT '',PRIMARY KEY(actor,id))")
            db.execSQL("CREATE TABLE IF NOT EXISTS dm_transfer_item(actor TEXT NOT NULL,id TEXT NOT NULL,job TEXT NOT NULL,origin TEXT NOT NULL,digest TEXT NOT NULL,raw TEXT NOT NULL,title TEXT NOT NULL,body TEXT NOT NULL,at INTEGER NOT NULL,importance REAL NOT NULL,protected INTEGER NOT NULL,tags TEXT NOT NULL,state TEXT NOT NULL DEFAULT 'pending',position INTEGER NOT NULL DEFAULT 0,attempts INTEGER NOT NULL DEFAULT 0,retry_at INTEGER NOT NULL DEFAULT 0,error TEXT NOT NULL DEFAULT '',PRIMARY KEY(actor,id))")
            db.execSQL("CREATE TABLE IF NOT EXISTS dm_transfer_extra(actor TEXT NOT NULL,item TEXT NOT NULL,category TEXT NOT NULL,seq INTEGER NOT NULL,raw TEXT NOT NULL,PRIMARY KEY(actor,item,category,seq))")
            db.execSQL("CREATE TABLE IF NOT EXISTS dm_transfer_content(actor TEXT NOT NULL,item TEXT NOT NULL,category TEXT NOT NULL,seq INTEGER NOT NULL,raw TEXT NOT NULL,origin TEXT NOT NULL,digest TEXT NOT NULL,last INTEGER NOT NULL DEFAULT 0,acked INTEGER NOT NULL DEFAULT 0,PRIMARY KEY(actor,item,category,seq))")
            db.execSQL("CREATE TABLE IF NOT EXISTS dm_archive_chunk(actor TEXT NOT NULL,digest TEXT NOT NULL,seq INTEGER NOT NULL,body TEXT NOT NULL,PRIMARY KEY(actor,digest,seq))")
            db.execSQL("CREATE INDEX IF NOT EXISTS dm_transfer_queue ON dm_transfer_item(actor,job,state,retry_at,id)")
            db.execSQL("CREATE TABLE IF NOT EXISTS dm_transfer_part(actor TEXT NOT NULL,item TEXT NOT NULL,start INTEGER NOT NULL,end INTEGER NOT NULL,uuid TEXT NOT NULL,receipt TEXT NOT NULL,PRIMARY KEY(actor,item,start))")
        }
        private fun timestamp(text: String, zone: String): Long = try { Instant.parse(text).toEpochMilli() }
            catch (_: Exception) { try { LocalDateTime.parse(text).atZone(ZoneId.of(zone)).toInstant().toEpochMilli() } catch (_: Exception) { 0L } }
        /** Only scalar fields are interpreted; the complete Markdown, including all
         * unknown YAML fields, is preserved. Ambiguous dates stay explicitly unknown. */
        fun obRecord(path: String, markdown: String, zone: String): JSONObject {
            require(markdown.length <= RAW_LIMIT)
            val normalized = markdown.replace("\r\n", "\n")
            val end = if (normalized.startsWith("---\n")) normalized.indexOf("\n---", 4) else -1
            val meta = if (end >= 0) normalized.substring(4, end) else ""
            fun field(name: String): String = Regex("(?m)^" + Regex.escape(name) + ":\\s*([^\\n]*)$").find(meta)?.groupValues?.get(1)?.trim()?.removeSurrounding("\"")?.removeSurrounding("'").orEmpty()
            val body = if (end >= 0) normalized.substring(end + 4).trimStart('\n') else normalized
            val metadataTime = field("created_at").ifBlank { field("created") }
            val day = if (metadataTime.length == 10) {
                try { LocalDate.parse(metadataTime) } catch (_: java.time.format.DateTimeParseException) { null }
            } else null
            val created = if (day == null) timestamp(metadataTime, zone)
                else day.atStartOfDay(ZoneId.of(zone)).toInstant().toEpochMilli()
            return JSONObject().put("id", field("id").ifBlank { path }).put("title", field("title").ifBlank { path.substringAfterLast('/').removeSuffix(".md") })
                .put("content", body).put("createdAt", created).put("importance", ((field("importance").toDoubleOrNull() ?: 5.0) / 10.0).coerceIn(0.0, 1.0))
                .put("protected", field("pinned") == "true" || field("protected") == "true").put("tags", JSONArray())
                .put("original_path", path).put("original_markdown", markdown).put("source_status", "legacy_summary_not_verified_user_quote")
                .apply { if (day != null) put("date_precision", "day") }
        }
    }
    private fun row(c: android.database.Cursor): JSONObject = JSONObject().apply { c.columnNames.forEachIndexed { i, key -> put(key,
        when(c.getType(i)) { android.database.Cursor.FIELD_TYPE_INTEGER -> c.getLong(i); android.database.Cursor.FIELD_TYPE_FLOAT -> c.getDouble(i); else -> c.getString(i) }) } }
    fun begin(actor: String, source: String, archive: String = ""): String {
        require(store.config(actor) != null && source.length in 1..200)
        val id = java.util.UUID.randomUUID().toString()
        readers[actor to id] = Staging()
        try {
            db.execSQL("INSERT INTO dm_transfer_job(actor,id,source,state,created,archive) VALUES(?,?,?,'staging',?,?)", arrayOf<Any>(actor, id, source, System.currentTimeMillis(), archive))
        } catch (e: Exception) {
            readers.remove(actor to id)
            throw e
        }
        return id
    }
    fun stage(actor: String, job: String, source: String, raw: JSONObject): String {
        // Day precision is a projection only. Preserve the old archive bytes, digest,
        // fragment IDs and cloud receipts even when an old ZIP is read again.
        val dayOnly = source.startsWith("ob:") && raw.has("original_markdown") && raw.optString("date_precision") == "day"
        val archived = if (dayOnly) JSONObject().apply {
            raw.keys().forEach { if (it != "date_precision") put(it, raw.get(it)) }
            put("createdAt", 0L)
        } else raw
        val at = raw.optLong("createdAt", raw.optLong("source_at", 0))
        val encoded = archived.toString(); require(encoded.length <= RAW_LIMIT) { "旧记录超出单条搬运预算，原文件保留；需要先按原文范围拆分，不能截断" }
        val origin = raw.optString("uuid").ifBlank { raw.getString("id") }
        val digest = DailyMemoryContract.hash(store.canonical(archived))
        val id = DailyMemoryContract.hash("$source:$origin:$digest")
        val body = raw.optString("content", raw.optString("text"))
        require(body.isNotBlank()) { "旧记录正文为空，保留待核对" }
        val importance = raw.optDouble("importance", .5); require(importance.isFinite() && importance in 0.0..1.0)
        store.transaction {
            val reader = requireNotNull(readers[actor to job])
            require(db.query("SELECT 1 FROM dm_transfer_job WHERE actor=? AND id=? AND source=? AND state='staging'",
                arrayOf<Any>(actor, job, source)).use { it.moveToFirst() })
            val prior = db.query("""SELECT i.job,i.state,i.origin,i.digest,j.state AS owner_state,j.source FROM dm_transfer_item i
                JOIN dm_transfer_job j ON j.actor=i.actor AND j.id=i.job WHERE i.actor=? AND i.id=?""",
                arrayOf<Any>(actor, id)).use { if (it.moveToFirst()) row(it) else null }
            val original = if (prior == null) {
                db.execSQL("INSERT INTO dm_transfer_item(actor,id,job,origin,digest,raw,title,body,at,importance,protected,tags) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",
                    arrayOf<Any>(actor, id, job, origin, digest, encoded, raw.optString("title", origin), body, at, importance,
                        if(raw.optBoolean("protected") || raw.optBoolean("pinned")) 1 else 0, (raw.optJSONArray("tags") ?: raw.optJSONArray("tagNames") ?: JSONArray()).toString()))
                encoded
            } else {
                val previous = prior.getString("job")
                if (previous == job) return@transaction
                require(prior.getString("source") == source && prior.getString("origin") == origin && prior.getString("digest") == digest)
                val state = prior.getString("owner_state")
                if (prior.getString("state") == "done") { reader.completed++; return@transaction }
                val interrupted = state == "staging" && !readers.containsKey(actor to previous)
                if (prior.getString("state") != "pending" || (state != "failed" && !interrupted)) {
                    reader.held++
                    return@transaction
                }
                // Only the item verified in this pass changes hands. Keep its checkpoint,
                // previously published fragments, original pages and acknowledgement bits.
                db.execSQL("""UPDATE dm_transfer_item SET job=?,at=CASE WHEN position=0 AND at=0
                    AND NOT EXISTS(SELECT 1 FROM dm_operation WHERE actor=? AND id=?) THEN ? ELSE at END
                    WHERE actor=? AND id=? AND job=? AND state='pending'""",
                    arrayOf<Any>(job, actor, "import:$id:0", at, actor, id, previous))
                if (state == "staging") failed(actor, previous, "上次读取中断，本次只接续重新核对的记录")
                // Equivalent JSON may serialize in another key order. Complete missing pages
                // from the previously saved bytes so earlier pages still concatenate exactly.
                db.query("SELECT raw FROM dm_transfer_item WHERE actor=? AND id=?", arrayOf<Any>(actor, id))
                    .use { check(it.moveToFirst()); it.getString(0) }
            }
            content(actor,id,"original",original,origin,digest)
        }
        return id
    }
    private fun content(actor: String,id: String,category: String,raw: String,origin: String,digest: String,first: Int=0): Int {
        var start=0; var seq=first
        while(start<raw.length) {
            var end=minOf(start+4000,raw.length); if(end<raw.length && raw[end-1].isHighSurrogate()) end--
            val previous=db.query("SELECT raw FROM dm_transfer_content WHERE actor=? AND item=? AND category=? AND seq=?",arrayOf<Any>(actor,id,category,seq)).use { if(it.moveToFirst()) it.getString(0) else null }
            require(previous==null || previous==raw.substring(start,end)) { "同一旧记录的附加字段发生变化，保留本批待核对；请为新的历史快照使用独立来源实例" }
            db.execSQL("INSERT OR IGNORE INTO dm_transfer_content(actor,item,category,seq,raw,origin,digest,last) VALUES(?,?,?,?,?,?,?,?)",arrayOf<Any>(actor,id,category,seq++,raw.substring(start,end),origin,digest,if(end==raw.length) 1 else 0))
            start=end
        }
        return seq
    }
    fun receive(actor: String, packet: JSONObject) {
        require(packet.getString("type")=="legacy")
        val id=DailyMemoryContract.text(packet,"item",64); val category=DailyMemoryContract.choice(packet,"category",setOf("original","properties","links","mapping"))
        val seq=DailyMemoryContract.integer(packet,"seq",0,Int.MAX_VALUE.toLong()).toInt()
        val raw=DailyMemoryContract.text(packet,"raw",4000,empty=true)
        val origin=DailyMemoryContract.text(packet,"origin",4000,empty=true); val digest=DailyMemoryContract.text(packet,"digest",64)
        val previous=db.query("SELECT raw FROM dm_transfer_content WHERE actor=? AND item=? AND category=? AND seq=?",arrayOf<Any>(actor,id,category,seq)).use { if(it.moveToFirst()) it.getString(0) else null }
        require(previous==null || previous==raw) { "历史分片冲突，保留同步断点，不能覆盖原资料" }
        db.execSQL("INSERT OR IGNORE INTO dm_transfer_content(actor,item,category,seq,raw,origin,digest,last,acked) VALUES(?,?,?,?,?,?,?,?,1)",arrayOf<Any>(actor,id,category,seq,raw,origin,digest,DailyMemoryContract.integer(packet,"last",0,1)))
    }
    // Skip a mixed library without blocking unrelated OB batches behind it.
    private val unambiguous = """NOT EXISTS (SELECT 1 FROM dm_legacy_conflict x
        WHERE j.source='operit:'||x.profile)"""

    private suspend fun syncOriginals(actor: String): Boolean {
        val rows=db.query("SELECT c.* FROM dm_transfer_content c JOIN dm_transfer_item i ON i.actor=c.actor AND i.id=c.item JOIN dm_transfer_job j ON j.actor=i.actor AND j.id=i.job WHERE c.actor=? AND c.acked=0 AND $unambiguous AND j.state IN ('importing','done') ORDER BY j.created,c.item,c.category,c.seq LIMIT 4",arrayOf<Any>(actor)).use { c -> buildList { while(c.moveToNext()) add(row(c)) } }
        for(value in rows) {
            val packet=JSONObject(value.toString()); packet.remove("actor"); packet.remove("acked"); packet.put("type","legacy")
            val op="legacy:"+DailyMemoryContract.hash(store.canonical(packet))
            withContext(AssistantScope.executionContext(actor)+DailyMemoryCloud.executionContext(actor)) { DailyMemoryCloud(context).commit(actor,"import",op,packet) }
            if(DailyMemoryCloud(context).status(actor).optString("state")!="local") db.execSQL("UPDATE dm_transfer_content SET acked=1 WHERE actor=? AND item=? AND category=? AND seq=?",arrayOf<Any>(actor,value.getString("item"),value.getString("category"),value.getInt("seq")))
        }
        return rows.isNotEmpty()
    }
    fun ready(actor: String, job: String) {
        val reader = requireNotNull(readers[actor to job])
        val hasItems = db.query("SELECT 1 FROM dm_transfer_item WHERE actor=? AND job=? LIMIT 1",
            arrayOf<Any>(actor, job)).use { it.moveToFirst() }
        val state = when {
            hasItems -> "ready"
            reader.held > 0 -> "in_previous_batch"
            reader.completed > 0 -> "already_imported"
            else -> "empty"
        }
        val note = when {
            reader.held + reader.completed > 0 -> "已迁入 ${reader.completed} 条，仍属其他批次 ${reader.held} 条。原批次的进度和暂停状态保留。"
            !hasItems -> "未找到可搬运的历史条目"
            else -> ""
        }
        db.execSQL("UPDATE dm_transfer_job SET state=?,error=? WHERE actor=? AND id=? AND state='staging'", arrayOf<Any>(state, note, actor, job))
        readers.remove(actor to job)
    }
    fun failed(actor: String, job: String, error: String) {
        readers.remove(actor to job)
        db.execSQL("UPDATE dm_transfer_job SET state='failed',error=? WHERE actor=? AND id=? AND state='staging'", arrayOf<Any>(error.take(800), actor, job))
    }
    fun adopt(actor: String, job: String) {
        MemorySpaceClaims.requireJob(db, actor, job)
        val state = db.query("SELECT state FROM dm_transfer_job WHERE actor=? AND id=?", arrayOf<Any>(actor, job)).use { require(it.moveToFirst()); it.getString(0) }
        if (state in setOf("already_imported", "in_previous_batch", "empty")) return
        require(state in setOf("ready","paused","importing"))
        db.execSQL("UPDATE dm_transfer_job SET state='importing' WHERE actor=? AND id=?", arrayOf<Any>(actor, job))
        db.execSQL("UPDATE dm_transfer_item SET attempts=0,retry_at=0,error='' WHERE actor=? AND job=? AND state='pending'", arrayOf<Any>(actor, job))
    }
    fun pause(actor: String, job: String) = db.execSQL("UPDATE dm_transfer_job SET state='paused' WHERE actor=? AND id=? AND state='importing'", arrayOf<Any>(actor, job))
    suspend fun stageLegacy(actor: String): String = withContext(Dispatchers.IO) {
        val profile = requireNotNull(store.config(actor)).getString("legacy_profile")
        require(profile.isNotBlank() && profile != store.profile(actor))
        MemorySpaceClaims.refresh(context).requireOwner(actor, profile)
        val source = "operit:$profile"; val job = begin(actor, source)
        try {
            var offset = 0
            while(true) {
                DailyMemoryResources.requireSpace(context)
                val repository=MemoryRepository(context, profile)
                val records = repository.legacyTransferPage(offset)
                for (item in records) {
                    val id=stage(actor, job, source, item)
                    if (!db.query("SELECT 1 FROM dm_transfer_item WHERE actor=? AND id=? AND job=?",
                            arrayOf<Any>(actor, id, job)).use { it.moveToFirst() }) continue
                    for(category in listOf("properties","links")) {
                        var page=0; var seq=0
                        while(true) {
                            val extras=repository.legacyExtraPage(item.getString("uuid"),category,page)
                            for(extra in extras) {
                                val raw=extra.toString()
                                content(actor,id,category,raw,item.getString("uuid"),DailyMemoryContract.hash(raw),seq)
                                var begin=0
                                while(begin<raw.length) {
                                    var end=minOf(begin+4000,raw.length); if(end<raw.length && raw[end-1].isHighSurrogate()) end--
                                    db.execSQL("INSERT OR IGNORE INTO dm_transfer_extra(actor,item,category,seq,raw) VALUES(?,?,?,?,?)",arrayOf<Any>(actor,id,category,seq++,raw.substring(begin,end)))
                                    begin=end
                                }
                            }
                            if(extras.size<4) break
                            page+=extras.size
                        }
                    }
                }
                if(records.size < 8) break
                offset += records.size
            }
            MemorySpaceClaims.refresh(context).requireOwner(actor, profile)
            ready(actor, job); job
        } catch(e: Exception) { failed(actor, job, e.message.orEmpty()); throw e }
    }
    fun status(actor: String, offset: Int = 0): JSONObject {
        require(offset >= 0)
        val jobs = db.query("SELECT j.*, (SELECT count(*) FROM dm_transfer_item i WHERE i.actor=j.actor AND i.job=j.id) AS total, (SELECT count(*) FROM dm_transfer_item i WHERE i.actor=j.actor AND i.job=j.id AND i.state='done') AS completed FROM dm_transfer_job j WHERE actor=? ORDER BY created DESC LIMIT 13 OFFSET ?", arrayOf<Any>(actor, offset)).use { c -> buildList { while(c.moveToNext()) add(row(c)) } }
        return JSONObject().put("items", JSONArray(jobs.take(12))).put("next_offset", if(jobs.size > 12) offset+12 else JSONObject.NULL)
    }
    fun items(actor: String, job: String, offset: Int): JSONObject {
        MemorySpaceClaims.requireJob(db, actor, job)
        require(offset >= 0)
        val items = db.query("SELECT id,origin,title,at,state,position,attempts,error FROM dm_transfer_item WHERE actor=? AND job=? ORDER BY id LIMIT 13 OFFSET ?", arrayOf<Any>(actor, job, offset)).use { c -> buildList { while(c.moveToNext()) add(row(c)) } }
        return JSONObject().put("items", JSONArray(items.take(12))).put("next_offset", if(items.size > 12) offset+12 else JSONObject.NULL)
    }
    fun extras(actor: String, id: String, category: String, offset: Int): JSONObject {
        require(category in setOf("properties","links","mapping") && offset>=0)
        MemorySpaceClaims.requireItem(db, actor, id)
        return fragments(actor,id,category,offset)
    }
    private fun fragments(actor: String,id: String,category: String,offset: Int): JSONObject {
        require(offset>=0)
        val parts=db.query("SELECT seq,raw,origin,digest FROM dm_transfer_content WHERE actor=? AND item=? AND category=? AND seq>=? ORDER BY seq LIMIT 4",arrayOf<Any>(actor,id,category,offset)).use { c -> buildList { while(c.moveToNext()) add(JSONObject().put("part",c.getInt(0)).put("fragment",c.getString(1)).put("origin",c.getString(2)).put("digest",c.getString(3))) } }
        return JSONObject().put("items",JSONArray(parts.take(3))).put("next_offset",if(parts.size>3) parts[3].getInt("part") else JSONObject.NULL).put("historical_not_current_authority",true)
    }
    fun original(actor: String, id: String, offset: Int): JSONObject {
        MemorySpaceClaims.requireItem(db, actor, id)
        require(offset>=0)
        return db.query("SELECT raw,origin,digest,last FROM dm_transfer_content WHERE actor=? AND item=? AND category='original' AND seq=?",arrayOf<Any>(actor,id,offset)).use { c ->
            require(c.moveToFirst()) { "原始资料分片尚未到达，查看同步进度；不能把缺失片段当成空记录" }
            JSONObject().put("original_fragment",c.getString(0)).put("origin",c.getString(1)).put("digest",c.getString(2)).put("next_offset",if(c.getInt(3)==0) offset+1 else JSONObject.NULL).put("not_new_occurrence",true)
        }
    }
    /** Bounded sequential batches retain the exact fragment IDs/checkpoints used by old builds. */
    suspend fun runBatch(actor: String): Int = DailyMemoryTransferBatch.run { tick(actor) }

    /** One durable fragment, or an original-data page. True means real progress, not a retry. */
    suspend fun tick(actor: String): Boolean {
        if(!store.enabled(actor) || !DailyMemoryCloud.mayWork(db, actor)) return false
        DailyMemoryResources.requireSpace(context)
        val syncing = DailyMemoryCloud(context).status(actor).optString("state") != "local"
        if (db.query("""SELECT 1 FROM dm_transfer_job j WHERE j.actor=? AND j.source GLOB 'operit:?*'
                AND (j.state='importing' OR (?=1 AND j.state='done' AND EXISTS (
                    SELECT 1 FROM dm_transfer_item i JOIN dm_transfer_content c ON i.actor=c.actor AND i.id=c.item
                    WHERE i.actor=j.actor AND i.job=j.id AND c.acked=0))) LIMIT 1""",
                arrayOf<Any>(actor, if (syncing) 1 else 0)).use { it.moveToFirst() }) MemorySpaceClaims.refresh(context)
        val synced = syncing && syncOriginals(actor)
        val item = db.query("SELECT i.* FROM dm_transfer_item i JOIN dm_transfer_job j ON j.actor=i.actor AND j.id=i.job WHERE i.actor=? AND $unambiguous AND j.state='importing' AND i.state='pending' AND i.attempts<3 AND i.retry_at<=? ORDER BY j.created,i.id LIMIT 1", arrayOf<Any>(actor, System.currentTimeMillis())).use { if(it.moveToFirst()) row(it) else null }
        if(item == null) {
            db.execSQL("""UPDATE dm_transfer_job SET state=CASE WHEN EXISTS(
                SELECT 1 FROM dm_transfer_item i WHERE i.actor=dm_transfer_job.actor AND i.job=dm_transfer_job.id
                ) THEN 'done' ELSE 'empty' END
                WHERE actor=? AND state='importing' AND NOT EXISTS(
                SELECT 1 FROM dm_transfer_item i WHERE i.actor=dm_transfer_job.actor AND i.job=dm_transfer_job.id AND i.state!='done')""",
                arrayOf<Any>(actor))
            return synced
        }
        try {
            DailyMemoryResources.requireSpace(context)
            val start = item.getInt("position"); val text = item.getString("body")
            var end = minOf(text.length, start+1800)
            if(end < text.length && text[end-1].isHighSurrogate()) end--
            val fragment = text.substring(start, end)
            val id = item.getString("id"); val op = "import:$id:$start"
            val sourceId = DailyMemoryContract.hash("${store.identityScope(actor)}:$op")
            // Do not let the concurrent draft collector see a pending history source.
            store.transaction {
                store.putSource(actor, JSONObject().put("id", sourceId).put("chat", "history:$id").put("message", 0).put("generation", 1)
                    .put("variant", 0).put("author", "legacy_record").put("at", item.getLong("at")).put("start", start).put("text", fragment))
                store.markHistoricalSource(actor, sourceId)
            }
            val raw = JSONObject(item.getString("raw"))
            val dateNote = when {
                item.getLong("at") == 0L -> "原日期不详；"
                raw.has("original_markdown") && raw.optLong("createdAt") == 0L -> "原文仅记日期，时刻不详；"
                else -> ""
            }
            val kind = raw.optString("kind").takeIf { it in DailyMemoryContract.kinds } ?: "fact"
            val tags = JSONArray(item.getString("tags")); val selectedTags = JSONArray((0 until minOf(8, tags.length())).map { tags.getString(it).take(40) }.filter { it.isNotBlank() })
            val memory = JSONObject().put("title", item.getString("title").take(100) + "〔历史 ${id.take(10)}:$start〕")
                .put("text", "历史迁入，原编号 ${item.getString("origin").take(160)}；${dateNote}旧记录的陈述，不是今天新发生或新确认的事实。\n" + fragment)
                .put("kind", kind).put("tags", selectedTags).put("importance", item.getDouble("importance"))
                .put("layer", raw.optInt("layer", 2).coerceIn(1,3)).put("protected", item.getInt("protected") == 1 || kind in setOf("commitment","account"))
                .put("state", "uncertain")
            val request = JSONObject().put("operation_id", op).put("memory", memory).put("evidence", JSONArray().put(JSONObject().put("source", sourceId).put("start",0).put("quote", fragment.take(if(fragment.length>1000 && fragment[999].isHighSurrogate()) 999 else 1000))))
                .put("reason", "搬运历史资料；原字段、版本与关系仍由import_original按条目${id}分页读取；不覆盖现有状态或执行旧行动")
                .put("change", "recall")
            val result = withContext(AssistantScope.executionContext(actor) + DailyMemoryCloud.executionContext(actor)) {
                val saved = store.receipt(actor, op)
                DailyMemoryPublisher(context).save(actor, if(saved.optString("status") == "not_prepared") request else store.operationRequest(actor, op))
            }
            store.transaction {
                db.execSQL("INSERT OR IGNORE INTO dm_transfer_part(actor,item,start,end,uuid,receipt) VALUES(?,?,?,?,?,?)", arrayOf<Any>(actor,id,start,end,result.getString("uuid"),op))
                content(actor,id,"mapping",JSONObject().put("start",start).put("end",end).put("uuid",result.getString("uuid")).put("receipt",op).toString(),item.getString("origin"),item.getString("digest"),start)
                db.execSQL("UPDATE dm_transfer_item SET position=?,state=?,attempts=0,error='' WHERE actor=? AND id=?", arrayOf<Any>(end, if(end == text.length) "done" else "pending", actor,id))
            }
            return true
        } catch(cancelled: CancellationException) { throw cancelled }
        catch(e: Exception) {
            db.execSQL("UPDATE dm_transfer_item SET attempts=attempts+1,retry_at=?,error=? WHERE actor=? AND id=?", arrayOf<Any>(System.currentTimeMillis()+30*60_000L,e.message.orEmpty().take(800),actor,item.getString("id")))
            return false
        }
    }
}
