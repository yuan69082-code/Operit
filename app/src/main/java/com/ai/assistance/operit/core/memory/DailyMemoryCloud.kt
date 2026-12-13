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
        private val leases = ConcurrentHashMap<String, DailyMemoryOwner>()
        private val knownWriters = ConcurrentHashMap<String, String>()
        private val taskFence = ThreadLocal<String?>()
        fun capture(actor: String?): String? = actor?.let { id -> JSONObject().put("actor", id)
            .put("assignment", knownWriters[id] ?: JSONObject.NULL).toString() }
        fun executionContext(actor: String) = taskFence.asContextElement(capture(actor))
        private fun turnSnapshot() =
            com.ai.assistance.operit.api.chat.enhance.ToolExecutionManager.currentToolRuntimeContext()?.memoryFence
                ?: taskFence.get()

        private fun capturedLease(actor: String, raw: String): DailyMemoryOwner {
            val value = JSONObject(raw)
            require(value.getString("actor") == actor) { "memory_turn_owner_mismatch" }
            val current = leases[actor]
            check(current != null && current.accepts(value.optString("assignment"), SystemClock.elapsedRealtime())) {
                "本轮开始时的整理资格与当前不一致。请在已指定的手机上开启新一轮，先核对上次回执。"
            }
            return current
        }

        // Binding the phone and attaching its memory replica are separate steps.
        // A bound actor must never start local-only collection during that interval.
        private fun bound(db: SupportSQLiteDatabase, actor: String): Boolean =
            db.query("SELECT 1 FROM sqlite_master WHERE type='table' AND name='cloud_sync_state'").use { it.moveToFirst() } &&
                db.query("SELECT 1 FROM cloud_sync_state WHERE id=1 AND role=?", arrayOf<Any>(actor)).use { it.moveToFirst() }

        private val syncLocks = ConcurrentHashMap<String, Mutex>()
        private val commitLocks = ConcurrentHashMap<String, Mutex>()
        fun install(db: SupportSQLiteDatabase) {
            db.execSQL("CREATE TABLE IF NOT EXISTS dm_cloud(actor TEXT PRIMARY KEY,subject TEXT NOT NULL,device TEXT NOT NULL,cursor INTEGER NOT NULL DEFAULT 0,state TEXT NOT NULL DEFAULT 'connecting',error TEXT NOT NULL DEFAULT '',last_sync INTEGER NOT NULL DEFAULT 0)")
            db.execSQL("CREATE TABLE IF NOT EXISTS dm_cloud_owner(actor TEXT PRIMARY KEY,device TEXT NOT NULL,owner TEXT NOT NULL,generation INTEGER NOT NULL,fingerprint TEXT NOT NULL)")
            // A fingerprint identifies the turn's selection, never authorizes a write.
            // A cold launch must obtain a fresh proof from the server before committing.
            db.query("SELECT o.actor,o.fingerprint FROM dm_cloud_owner o JOIN dm_cloud c ON c.actor=o.actor AND c.device=o.device WHERE o.owner='this_device'").use {
                while (it.moveToNext()) knownWriters[it.getString(0)] = it.getString(1)
            }
            db.execSQL("CREATE TABLE IF NOT EXISTS dm_cloud_record(actor TEXT NOT NULL,kind TEXT NOT NULL,key TEXT NOT NULL,revision INTEGER NOT NULL,PRIMARY KEY(actor,kind,key))")
            db.execSQL("CREATE TABLE IF NOT EXISTS dm_cloud_operation(actor TEXT NOT NULL,id TEXT NOT NULL,request TEXT NOT NULL,result TEXT NOT NULL DEFAULT '',PRIMARY KEY(actor,id))")
        }
        fun mayWork(db: SupportSQLiteDatabase, actor: String): Boolean {
            db.query("SELECT c.state,d.enabled FROM dm_cloud c LEFT JOIN dm_config d ON d.actor=c.actor WHERE c.actor=?",
                arrayOf<Any>(actor)).use {
                if (it.moveToFirst()) return it.getString(0) == "writer" && it.getInt(1) == 1 &&
                    (leases[actor]?.until ?: 0L) > SystemClock.elapsedRealtime()
            }
            return !bound(db, actor)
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
        val row = config(actor) ?: return JSONObject().put("state", if (bound(db, actor)) "connecting" else "local")
            .put("owner", "unknown").put("generation", -1L)
        row.put("owner", "unknown").put("generation", -1L)
        db.query("SELECT owner,generation FROM dm_cloud_owner WHERE actor=? AND device=?",
            arrayOf<Any>(actor, row.getString("device"))).use {
            if (it.moveToFirst()) row.put("owner", it.getString(0)).put("generation", it.getLong(1))
        }
        if (!store.enabled(actor)) row.put("state", "paused")
        else if (row.optString("state") == "writer" && !mayWork(db, actor)) row.put("state", "waiting")
        return row
    }

    suspend fun prepare(actor: String): Boolean {
        val binding = sync.memoryBinding(actor)
        val old = config(actor)
        if (binding == null) {
            require(old == null && !bound(db, actor)) { "记忆已有云端归属，连接缺失时不能擅自改成独立写入" }
            return false
        }
        require(binding.getBoolean("enabled")) { "双机连接已暂停；记忆仍可查阅，暂不发布或推进整理" }
        if (old != null) {
            require(old.getString("subject") == binding.getString("subject")) { "记忆的云端主体不匹配，不能串库" }
            if (old.getString("device") != binding.getString("device")) {
                leases.remove(actor)
                knownWriters.remove(actor)
                db.execSQL("UPDATE dm_cloud SET device=?,state='connecting' WHERE actor=?", arrayOf<Any>(binding.getString("device"), actor))
            }
            return true
        }
        require(sync.memoryRequest(actor, "/v1/health").optInt("memory_protocol") == 2) { "同步服务尚未升级记忆协议；先升级服务，原聊天与旧记忆均保留" }
        val existing = db.query("SELECT count(*) FROM dm_record WHERE actor=?", arrayOf<Any>(actor)).use { it.moveToFirst(); it.getLong(0) }
        require(existing == 0L) { "此本地库已有记忆，请先通过迁移流程建立云端初始副本，不能直接覆盖云库" }
        db.execSQL("INSERT OR IGNORE INTO dm_cloud(actor,subject,device) VALUES(?,?,?)", arrayOf<Any>(actor, binding.getString("subject"), binding.getString("device")))
        return true
    }
    suspend fun ensureWriter(actor: String, verifyNow: Boolean = false) {
        if (!prepare(actor)) return
        if (verifyNow || !mayWork(db, actor)) tick(actor)
        check(mayWork(db, actor)) {
            val info = status(actor)
            when (info.getString("state")) {
                "unassigned" -> "尚未指定整理手机。请用户在当日记忆库选择由本机整理，当前可以查阅。"
                "reader" -> "另一台手机负责整理，本机可查阅。只有用户手动切换才能转交。"
                "paused" -> "已暂停记忆整理，原来的设备选择仍保留。"
                else -> "暂时无法确认整理资格，联网后自动核对，原选择不会自动转交。" + info.optString("error")
            }
        }
        turnSnapshot()?.let { capturedLease(actor, it) }
    }

    suspend fun refreshOwner(actor: String) = requestOwner(actor, "status")
    suspend fun takeover(actor: String, expectedGeneration: Long) = requestOwner(actor, "select", expectedGeneration)
    suspend fun release(actor: String, expectedGeneration: Long) = requestOwner(actor, "release", expectedGeneration)

    suspend fun beforeRestore(actor: String) {
        if (!prepare(actor)) return
        val prior = refreshOwner(actor)
        require(prior.getString("owner") == "this_device") { "请在已指定的整理手机恢复备份，恢复不会自动转交资格。" }
        requestOwner(actor, "rotate", prior.getLong("generation"))
    }

    private suspend fun requestOwner(actor: String, action: String, expected: Long? = null): JSONObject =
        syncLocks.computeIfAbsent(actor) { Mutex() }.withLock {
            try {
                if (!prepare(actor)) {
                    require(action == "status") { "本地独立库无需切换整理手机" }
                    return@withLock status(actor)
                }
                updateOwner(actor, action, expected)
                status(actor)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (e: Exception) { throw IllegalStateException(recordFailure(actor, e), e) }
        }

    private suspend fun updateOwner(actor: String, action: String, expected: Long?, polling: Boolean = false) {
        val device = requireNotNull(config(actor)).getString("device")
        val start = SystemClock.elapsedRealtime()
        val current = DailyMemoryOwner.read(sync.memoryRequest(actor, "/v1/memory/owner",
            DailyMemoryOwner.request(device, action, expected)), start)
        // The old phone can still commit until the server serializes a handover.
        // Keep the choice visible, but never open a new writer before pulling
        // everything committed up to that point, including on a manual refresh.
        val state = current.state(store.enabled(actor))
        val newWriter = state == "writer" && leases[actor]?.accepts(current.fingerprint, start) != true
        if (newWriter || state != "writer") leases.remove(actor)
        if (current.fence == null) knownWriters.remove(actor) else knownWriters[actor] = current.fingerprint
        persistOwner(actor, device, current, if (newWriter) "waiting" else state)
        if (polling || newWriter) pull(actor)
        if (newWriter) persistOwner(actor, device, current, state)
        if (state == "writer" && store.enabled(actor)) leases[actor] = current
    }

    private fun persistOwner(actor: String, device: String, current: DailyMemoryOwner, state: String) {
        val last = requireNotNull(config(actor))
        val matches = db.query("SELECT 1 FROM dm_cloud_owner WHERE actor=? AND device=? AND generation=? AND owner=? AND fingerprint=?",
            arrayOf<Any>(actor, device, current.generation, current.owner, current.fingerprint)).use { it.moveToFirst() }
        if (!matches || last.getString("state") != state || last.optString("error").isNotEmpty()) {
            store.transaction {
                db.execSQL("INSERT OR REPLACE INTO dm_cloud_owner(actor,device,owner,generation,fingerprint) VALUES(?,?,?,?,?)",
                    arrayOf<Any>(actor, device, current.owner, current.generation, current.fingerprint))
                db.execSQL("UPDATE dm_cloud SET state=?,error='' WHERE actor=? AND device=?", arrayOf<Any>(state, actor, device))
            }
        }
    }

    private fun recordFailure(actor: String, e: Exception): String {
        // Never infer that the other device took over because the network went away.
        // An unacknowledged user action is resolved by status, never repeated by a poll.
        val message = when ((e as? SyncHttpError)?.code) {
            "memory_owner_changed" -> "整理手机的选择已变化，请刷新后核对。"
            "memory_executor_elsewhere" -> "只有已指定的手机可以恢复记忆备份。"
            "not_found", "memory_manual_upgrade_required" -> "请先更新双机同步服务以支持手动指定整理手机。"
            else -> e.message?.takeIf { it.isNotBlank() }?.take(300) ?: "暂时无法核对整理设备，请在联网后刷新。"
        }
        leases.remove(actor)
        db.execSQL("UPDATE dm_cloud SET state='waiting',error=? WHERE actor=?", arrayOf<Any>(message, actor))
        return message
    }

    suspend fun tick(actor: String) = withContext(Dispatchers.IO) {
        if (store.config(actor) == null) return@withContext
        syncLocks.computeIfAbsent(actor) { Mutex() }.withLock {
            try {
                if (!prepare(actor)) return@withLock
                // Polls only check the existing choice. Both devices can receive data.
                updateOwner(actor, "status", null, polling = true)
                if (mayWork(db, actor)) withContext(executionContext(actor)) { flushInteractions(actor) }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (e: Exception) {
                recordFailure(actor, e)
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
        error("记忆还在分批同步，补齐后会按指定设备自动恢复，无需再次接手。")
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

    private fun isLocal(actor: String): Boolean {
        if (config(actor) != null) return false
        check(!bound(db, actor)) { "双机记忆正在连接，尚不能提交。" }
        return true
    }

    internal class OperationChanged : IllegalArgumentException(
        "memory_operation_changed：同一操作的原始内容已固定，先同步或续接原提交")

    internal suspend fun commit(actor: String, kind: String, id: String, payload: JSONObject): JSONObject? {
        if (isLocal(actor)) return null
        val config = requireNotNull(config(actor))
        return commitLocks.computeIfAbsent(actor) { Mutex() }.withLock {
            val operationId = key(kind, id)
            val existing = db.query("SELECT request,result FROM dm_cloud_operation WHERE actor=? AND id=?", arrayOf<Any>(actor, operationId)).use {
                if (it.moveToFirst()) it.getString(0) to it.getString(1) else null
            }
            if (existing != null && store.canonical(JSONObject(existing.first).getJSONObject("payload")) != store.canonical(payload))
                throw OperationChanged()
            if (existing?.second?.isNotBlank() == true) return@withLock JSONObject(existing.second)
            // Do not freeze an unsubmitted operation under an absent or obsolete
            // turn credential. A replay of an already saved receipt above is safe.
            require(store.enabled(actor)) { "整理已暂停，原来的设备选择仍保留。" }
            val lease = capturedLease(actor, turnSnapshot() ?: error("memory_turn_fence_missing"))
            val fence = requireNotNull(lease.fence)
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
        if (isLocal(actor)) return null
        val op = request.getString("operation_id")
        val uuid = target ?: UUID.nameUUIDFromBytes("${store.identityScope(actor)}:$op".toByteArray(Charsets.UTF_8)).toString()
        val packet = JSONObject().put("uuid", uuid).put("version", expected + 1).put("expected_version", expected)
            .put("request", request).put("sources", JSONArray(sources.map(::source)))
        return requireNotNull(commit(actor, "publication", op, packet)).getJSONObject("payload")
    }
    suspend fun collection(actor: String, batch: JSONObject, reply: JSONObject): JSONObject {
        if (isLocal(actor)) return reply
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
