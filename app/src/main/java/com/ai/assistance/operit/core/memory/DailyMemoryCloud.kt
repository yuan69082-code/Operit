package com.ai.assistance.operit.core.memory

import android.content.Context
import android.os.SystemClock
import androidx.sqlite.db.SupportSQLiteDatabase
import com.ai.assistance.operit.data.db.AppDatabase
import com.ai.assistance.operit.data.preferences.AssistantScope
import com.ai.assistance.operit.data.sync.CloudChatSync
import com.ai.assistance.operit.data.sync.SyncHttpError
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Data-only replication over the existing private connection. The server fence
 * is checked for every canonical commit; a cached lease never authorizes an offline
 * publication. Tokens are process-local and excluded from every backup. */
internal class DailyMemoryCloud(private val context: Context) {
    private val db get() = AppDatabase.getDatabase(context).openHelper.writableDatabase
    private val store get() = DailyMemoryStore(db)
    private val sync get() = CloudChatSync.get(context)
    companion object {
        private data class Lease(val fence: JSONObject, val until: Long)
        private val leases = ConcurrentHashMap<String, Lease>()
        private fun Lease.matches(fence: JSONObject) =
            this.fence.getLong("generation") == fence.getLong("generation") &&
                this.fence.getString("token") == fence.getString("token")
        private val taskFence = ThreadLocal<String?>()
        // Immutable at request start. A stale response must never borrow a renewed generation.
        fun capture(actor: String?): String? = actor?.let { id -> JSONObject().put("actor", id)
            .put("fence", leases[id]?.fence ?: JSONObject.NULL).toString() }
        fun executionContext(actor: String) = taskFence.asContextElement(capture(actor))
        private fun capturedFence(actor: String): JSONObject {
            val raw = com.ai.assistance.operit.api.chat.enhance.ToolExecutionManager.currentToolRuntimeContext()?.memoryFence
                ?: taskFence.get() ?: error("memory_turn_fence_missing")
            val value = JSONObject(raw)
            require(value.getString("actor") == actor) { "memory_turn_owner_mismatch" }
            return value.optJSONObject("fence") ?: error("本轮开始时没有写入资格；请在接手后开启新一轮，旧输出不能继续提交")
        }
        private val syncLocks = ConcurrentHashMap<String, Mutex>()
        private val commitLocks = ConcurrentHashMap<String, Mutex>()
        fun install(db: SupportSQLiteDatabase) {
            db.execSQL("CREATE TABLE IF NOT EXISTS dm_cloud(actor TEXT PRIMARY KEY,subject TEXT NOT NULL,device TEXT NOT NULL,cursor INTEGER NOT NULL DEFAULT 0,state TEXT NOT NULL DEFAULT 'connecting',error TEXT NOT NULL DEFAULT '',last_sync INTEGER NOT NULL DEFAULT 0)")
            db.execSQL("CREATE TABLE IF NOT EXISTS dm_cloud_record(actor TEXT NOT NULL,kind TEXT NOT NULL,key TEXT NOT NULL,revision INTEGER NOT NULL,PRIMARY KEY(actor,kind,key))")
            db.execSQL("CREATE TABLE IF NOT EXISTS dm_cloud_operation(actor TEXT NOT NULL,id TEXT NOT NULL,request TEXT NOT NULL,result TEXT NOT NULL DEFAULT '',PRIMARY KEY(actor,id))")
        }
        fun mayWork(db: SupportSQLiteDatabase, actor: String): Boolean {
            val state = db.query("SELECT state FROM dm_cloud WHERE actor=?", arrayOf<Any>(actor)).use { if (it.moveToFirst()) it.getString(0) else null }
            if (state == null) return true
            return state == "writer" && (leases[actor]?.until ?: 0L) > SystemClock.elapsedRealtime()
        }
        fun mayWork(context: Context, actor: String) = mayWork(AppDatabase.getDatabase(context).openHelper.writableDatabase, actor)
        private fun key(kind: String, id: String) = DailyMemoryContract.hash("$kind:$id")
        internal fun source(value: JSONObject): JSONObject = JSONObject().apply {
            for (name in listOf("id", "chat", "message", "generation", "variant", "author", "at", "start", "text", "day"))
                if (value.has(name)) put(name, value.get(name))
        }
    }
    private fun config(actor: String): JSONObject? = db.query("SELECT * FROM dm_cloud WHERE actor=?", arrayOf<Any>(actor)).use { c ->
        if (!c.moveToFirst()) null else JSONObject().apply { c.columnNames.forEachIndexed { i, name ->
            put(name, if (c.getType(i) == android.database.Cursor.FIELD_TYPE_INTEGER) c.getLong(i) else c.getString(i))
        } }
    }
    fun status(actor: String): JSONObject {
        val row = config(actor) ?: return JSONObject().put("state", "local")
        if (row.optString("state") == "writer" && !mayWork(db, actor)) row.put("state", "waiting")
        return row
    }

    suspend fun prepare(actor: String): Boolean {
        val binding = sync.memoryBinding(actor)
        val old = config(actor)
        if (binding == null) {
            require(old == null) { "记忆已有云端归属，连接缺失时不能擅自改成独立写入" }
            return false
        }
        require(binding.getBoolean("enabled")) { "双机连接已暂停；记忆仍可查阅，暂不发布或推进整理" }
        if (old != null) {
            require(old.getString("subject") == binding.getString("subject")) { "记忆的云端主体不匹配，不能串库" }
            if (old.getString("device") != binding.getString("device")) {
                leases.remove(actor)
                db.execSQL("UPDATE dm_cloud SET device=?,state='connecting' WHERE actor=?", arrayOf<Any>(binding.getString("device"), actor))
            }
            return true
        }
        require(sync.memoryRequest(actor, "/v1/health").optInt("memory_protocol") == 1) { "同步服务尚未升级记忆协议；先升级服务，原聊天与旧记忆均保留" }
        val existing = db.query("SELECT count(*) FROM dm_record WHERE actor=?", arrayOf<Any>(actor)).use { it.moveToFirst(); it.getLong(0) }
        require(existing == 0L) { "此本地库已有记忆，请先通过迁移流程建立云端初始副本，不能直接覆盖云库" }
        db.execSQL("INSERT INTO dm_cloud(actor,subject,device) VALUES(?,?,?)", arrayOf<Any>(actor, binding.getString("subject"), binding.getString("device")))
        return true
    }
    suspend fun ensureWriter(actor: String) {
        if (!prepare(actor)) return
        if (!mayWork(db, actor)) tick(actor)
        require(mayWork(db, actor)) { "本机当前没有记忆整理资格：${status(actor).optString("error")}. 可继续聊天/查阅，或在记忆设置选择本机接手；未确认的提交保留。" }
    }
    suspend fun beforeRestore(actor: String) {
        if (!prepare(actor)) return
        syncLocks.computeIfAbsent(actor) { Mutex() }.withLock {
            pull(actor)
            claim(actor, true) // Invalidates every pre-restore in-flight result on the server.
        }
    }
    suspend fun takeover(actor: String) {
        require(prepare(actor)) { "本助手是本地库，无需双机接手" }
        syncLocks.computeIfAbsent(actor) { Mutex() }.withLock {
            pull(actor)
            claim(actor, true)
        }
    }
    private suspend fun claim(actor: String, takeover: Boolean) {
        val current = requireNotNull(config(actor))
        // A renewal may have reached the server even when its reply was lost. Only
        // the server can reject that token; local expiry still blocks publication.
        val prior = if (takeover) null else leases[actor]
        val start = SystemClock.elapsedRealtime()
        val result = try {
            sync.memoryRequest(actor, "/v1/memory/lease", JSONObject().put("device", current.getString("device"))
                .put("takeover", takeover).put("fence", prior?.fence ?: JSONObject.NULL))
        } catch (e: SyncHttpError) {
            if (prior != null && e.code == "stale_memory_executor") leases.remove(actor, prior)
            throw e
        }
        val fence = JSONObject().put("generation", result.getLong("generation")).put("token", result.getString("token"))
        leases[actor] = Lease(fence, start + result.getLong("valid_for_seconds") * 1000 - 2000)
        db.execSQL("UPDATE dm_cloud SET state='writer',error='' WHERE actor=?", arrayOf<Any>(actor))
    }
    suspend fun tick(actor: String) = withContext(Dispatchers.IO) {
        if (store.config(actor) == null) return@withContext
        syncLocks.computeIfAbsent(actor) { Mutex() }.withLock {
            try {
                if (!prepare(actor)) return@withLock
                if (!store.enabled(actor)) {
                    leases.remove(actor)
                    pull(actor)
                    db.execSQL("UPDATE dm_cloud SET state='paused',error='' WHERE actor=?", arrayOf<Any>(actor))
                    return@withLock
                }
                // Renew independently of the model/helper turn, then apply bounded data pages.
                if (mayWork(db, actor)) claim(actor, false)
                pull(actor)
                if (!mayWork(db, actor)) claim(actor, false)
                withContext(executionContext(actor)) { flushInteractions(actor) }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (e: Exception) {
                val message = e.message.orEmpty().take(600)
                db.execSQL("UPDATE dm_cloud SET state=?,error=? WHERE actor=?",
                    arrayOf<Any>(if (message.contains("memory_executor_elsewhere")) "reader" else "waiting", message, actor))
                val code = (e as? SyncHttpError)?.code?.takeIf { it.matches(Regex("memory_[a-z_]+|stale_memory_executor")) }
                com.ai.assistance.operit.util.AppLogger.w("DailyMemoryCloud", "Memory transfer waiting: ${code ?: e.javaClass.simpleName}")
            }
        }
    }
    private suspend fun pull(actor: String) {
        repeat(4) {
            val cursor = requireNotNull(config(actor)).getLong("cursor")
            val page = sync.memoryRequest(actor, "/v1/memory/changes?after=$cursor")
            val records = page.getJSONArray("records")
            require(records.length() <= 12)
            for (i in 0 until records.length()) {
                val record = records.getJSONObject(i)
                require(record.getLong("revision") > requireNotNull(config(actor)).getLong("cursor"))
                withContext(AssistantScope.executionContext(actor)) { receive(actor, record) }
                store.transaction {
                    remember(actor, record)
                    db.execSQL("UPDATE dm_cloud SET cursor=?,last_sync=? WHERE actor=?", arrayOf<Any>(record.getLong("revision"), System.currentTimeMillis(), actor))
                }
            }
            if (!page.getBoolean("more")) return
        }
        error("memory_catchup_pending")
    }
    private fun remember(actor: String, result: JSONObject) = db.execSQL(
        "INSERT OR REPLACE INTO dm_cloud_record(actor,kind,key,revision) VALUES(?,?,?,?)",
        arrayOf<Any>(actor, result.getString("kind"), result.getString("key"), result.getLong("revision")))

    private suspend fun receive(actor: String, record: JSONObject) {
        val packet = record.getJSONObject("payload")
        when (record.getString("kind")) {
            "batch" -> store.receiveBatch(actor, packet)
            "publication" -> DailyMemoryPublisher(context).receive(actor, packet)
            "draft" -> {
                val known=db.query("SELECT revision FROM dm_cloud_record WHERE actor=? AND kind='draft' AND key=?",arrayOf<Any>(actor,record.getString("key"))).use { if(it.moveToFirst()) it.getLong(0) else 0L }
                val expected=packet.getJSONObject("details").getInt("expected_version")
                if(known>=record.getLong("revision") && store.draft(actor,packet.getString("id")).getInt("version")>expected) return
                if (packet.getString("action") == "review") DailyMemoryReview(context).decide(actor, packet.getJSONObject("details"))
                else store.amendDraft(actor, packet.getString("id"), packet.getJSONObject("details").getInt("expected_version"),
                    packet.getJSONObject("details").getJSONObject("payload"), packet.getJSONObject("details").getString("reason"))
            }
            "day" -> DailyMemoryReview(context).seal(actor, packet.getString("day"))
            "maintenance" -> DailyMemoryMaintenance(context).receive(actor, packet)
            "import" -> {
                when(packet.getString("type")) {
                    "thread" -> DailyMemoryThreads(db).receive(actor,packet)
                    "legacy" -> DailyMemoryTransfer(context).receive(actor,packet)
                    else -> error("未知的历史数据类型")
                }
            }
            "interaction" -> {
                val day = packet.getString("day"); java.time.LocalDate.parse(day)
                db.execSQL("INSERT OR IGNORE INTO dm_interaction(actor,day) VALUES(?,?)", arrayOf<Any>(actor, day))
            }
            else -> error("不支持的记忆同步内容，保留游标等待兼容更新")
        }
    }
    fun originalPayload(actor: String, kind: String, id: String): JSONObject? = db.query(
        "SELECT request FROM dm_cloud_operation WHERE actor=? AND id=?", arrayOf<Any>(actor, key(kind, id))).use {
        if (it.moveToFirst()) JSONObject(it.getString(0)).getJSONObject("payload") else null
    }
    fun hasOperation(actor: String, kind: String, id: String): Boolean = db.query(
        "SELECT 1 FROM dm_cloud_operation WHERE actor=? AND id=?", arrayOf<Any>(actor, key(kind, id))).use { it.moveToFirst() }

    internal suspend fun commit(actor: String, kind: String, id: String, payload: JSONObject): JSONObject? {
        val config = config(actor) ?: return null
        return commitLocks.computeIfAbsent(actor) { Mutex() }.withLock {
            val operationId = key(kind, id)
            val existing = db.query("SELECT request,result FROM dm_cloud_operation WHERE actor=? AND id=?", arrayOf<Any>(actor, operationId)).use {
                if (it.moveToFirst()) it.getString(0) to it.getString(1) else null
            }
            if (existing != null) require(store.canonical(JSONObject(existing.first).getJSONObject("payload")) == store.canonical(payload)) {
                "memory_operation_changed：同一操作的原始内容已固定，先同步或续接原提交"
            }
            if (existing?.second?.isNotBlank() == true) return@withLock JSONObject(existing.second)
            // Do not freeze an unsubmitted operation under an absent or obsolete
            // turn credential. A replay of an already saved receipt above is safe.
            val fence = capturedFence(actor)
            val lease = leases[actor]
            require(lease != null && lease.matches(fence) && lease.until > SystemClock.elapsedRealtime()) {
                "本轮记忆写入资格已过期或已换机；先检查同步状态，再用新一轮核对原进度"
            }
            val request = if (existing != null) JSONObject(existing.first) else {
                val base = db.query("SELECT revision FROM dm_cloud_record WHERE actor=? AND kind=? AND key=?", arrayOf<Any>(actor, kind, operationId)).use { if (it.moveToFirst()) it.getLong(0) else 0L }
                JSONObject().put("id", operationId).put("kind", kind).put("key", operationId).put("base", base).put("payload", payload).also {
                    require(it.toString().toByteArray(Charsets.UTF_8).size <= 384 * 1024)
                    db.execSQL("INSERT INTO dm_cloud_operation(actor,id,request) VALUES(?,?,?)", arrayOf<Any>(actor, operationId, it.toString()))
                }
            }
            try {
                val result = sync.memoryRequest(actor, "/v1/memory/commit", JSONObject().put("device", config.getString("device"))
                    .put("fence", fence).put("operation", request))
                require(result.getBoolean("saved") && result.getString("kind") == kind && result.getString("key") == operationId)
                store.transaction {
                    db.execSQL("UPDATE dm_cloud_operation SET result=? WHERE actor=? AND id=?", arrayOf<Any>(result.toString(), actor, operationId))
                    remember(actor, result)
                }
                result
            } catch (e: SyncHttpError) {
                // A late old-turn error must never evict a newly acquired lease.
                // Network failures and version conflicts say nothing about ownership.
                if (e.code == "stale_memory_executor") leases.remove(actor, lease)
                throw e
            }
        }
    }
    suspend fun publication(actor: String, request: JSONObject, target: String?, expected: Int, sources: List<JSONObject>): JSONObject? {
        if (config(actor) == null) return null
        val op = request.getString("operation_id")
        val uuid = target ?: UUID.nameUUIDFromBytes("${store.identityScope(actor)}:$op".toByteArray(Charsets.UTF_8)).toString()
        val packet = JSONObject().put("uuid", uuid).put("version", expected + 1).put("expected_version", expected)
            .put("request", request).put("sources", JSONArray(sources.map(::source)))
        return requireNotNull(commit(actor, "publication", op, packet)).getJSONObject("payload")
    }
    suspend fun collection(actor: String, batch: JSONObject, reply: JSONObject): JSONObject {
        if (config(actor) == null) return reply
        val packet = JSONObject().put("id", batch.getString("id")).put("day", batch.getString("day"))
            .put("sources", JSONArray(store.batchSources(actor, batch).values.map(::source))).put("reply", reply)
        return requireNotNull(commit(actor, "batch", batch.getString("id"), packet)).getJSONObject("payload").getJSONObject("reply")
    }
    suspend fun draft(actor: String, action: String, id: String, details: JSONObject) {
        commit(actor, "draft", "$id:${details.getInt("expected_version")}", JSONObject().put("action", action).put("id", id).put("details", details))
    }
    private suspend fun flushInteractions(actor: String) {
        val days = db.query("SELECT day FROM dm_interaction WHERE actor=? ORDER BY day", arrayOf<Any>(actor)).use { c -> buildList {
            // This cursor scans identifiers only; never materialize the complete day history.
            while (c.moveToNext() && size < 4) {
                val day = c.getString(0)
                val present = db.query("SELECT 1 FROM dm_cloud_record WHERE actor=? AND kind='interaction' AND key=?", arrayOf<Any>(actor, key("interaction", day))).use { it.moveToFirst() }
                if (!present) add(day)
            }
        } }
        for (day in days) commit(actor, "interaction", day, JSONObject().put("day", day))
    }
}
