package com.ai.assistance.operit.core.memory

import android.content.Context
import com.ai.assistance.operit.api.chat.library.MemoryLibrary
import com.ai.assistance.operit.core.companion.CompanionStore
import com.ai.assistance.operit.data.db.AppDatabase
import com.ai.assistance.operit.data.model.CharacterCardMemoryProfileBindingMode
import com.ai.assistance.operit.data.preferences.CharacterCardManager
import com.ai.assistance.operit.data.preferences.MemorySearchSettingsPreferences
import com.ai.assistance.operit.data.preferences.MemorySpaceProfileDocumentRepository
import com.ai.assistance.operit.data.preferences.UserPreferencesManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.time.ZoneId

internal class DailyMemorySettings(private val context: Context) {
    companion object {
        val poolChanges = MutableStateFlow(0L)
    }
    private val store = DailyMemoryStore(context)
    private val db get() = AppDatabase.getDatabase(context).openHelper.writableDatabase

    /** Same mutex as the old automatic writer: its complete transaction finishes
     * before this route changes. Repeated activation resumes the existing identity. */
    suspend fun enable(actor: String, hour: Int) = activate(actor, hour, true, true)

    suspend fun setPool(actor: String, enabled: Boolean, remoteAt: Long? = null) = withContext(Dispatchers.IO) {
        DailyMemoryCollector.withPoolLock(actor) {
            val current = requireNotNull(store.config(actor))
            val previous = current.getLong("pool_changed_at")
            if (remoteAt != null && remoteAt <= previous) return@withPoolLock
            if (remoteAt == null && store.poolEnabled(actor) == enabled) return@withPoolLock
            val changedAt = remoteAt ?: maxOf(previous + 1, System.currentTimeMillis())
            store.setPool(actor, enabled, changedAt)
            poolChanges.update { it + 1 }
            CompanionStore(context).memoryFeedEnabled(actor, enabled && store.enabled(actor))
        }
    }

    suspend fun attachReplica(actor: String, hour: Int, enabled: Boolean, pool: JSONObject?) {
        val current = store.config(actor)
        if (current == null || current.getInt("hour") != hour || (current.getInt("enabled") == 1) != enabled)
            activate(actor, hour, enabled, false, pool)
        else if (pool != null) setPool(actor, pool.getBoolean("enabled"), pool.getLong("changed_at"))
    }

    private suspend fun activate(actor: String, hour: Int, enabled: Boolean, grantTool: Boolean, pool: JSONObject? = null) = withContext(Dispatchers.IO) {
        require(hour in 0..23 && !actor.startsWith("group:"))
        MemoryLibrary.changeAutomaticMemoryRoute {
            DailyMemoryCloud(context).prepare(actor)
            val manager = CharacterCardManager.getInstance(context)
            manager.ensureIndependentSettings(actor)
            val card = manager.getCharacterCard(actor)
            val previous = store.config(actor)
            val oldProfile = previous?.getString("legacy_profile") ?: requireNotNull(card.memoryProfileId)
            val profile = DailyMemoryContract.profile(actor)
            UserPreferencesManager.getInstance(context).ensureDailyMemorySpace(profile, "${card.name} · 当日记忆")
            if (previous == null) {
                MemorySpaceClaims.refresh(context).requireOwner(actor, oldProfile)
                val old = MemorySearchSettingsPreferences(context, oldProfile)
                val current = MemorySearchSettingsPreferences(context, profile)
                current.saveCloudEmbedding(old.loadCloudEmbedding())
                current.saveAutoSaveIntervalMinutes(old.loadAutoSaveIntervalMinutes())
                val documents = MemorySpaceProfileDocumentRepository.getInstance(context)
                documents.save(profile, documents.load(oldProfile))
            }
            DailyMemoryCollector.withPoolLock(actor) {
                manager.activateProfile(actor, requireNotNull(card.memoryProfileId)) {
                    store.activate(actor, ZoneId.systemDefault().id, System.currentTimeMillis(), oldProfile, enabled = false, pool = pool)
                }
                CompanionStore(context).memoryFeedEnabled(actor, enabled && store.poolEnabled(actor))
                manager.updateCharacterCard(card.copy(memoryProfileBindingMode = CharacterCardMemoryProfileBindingMode.FIXED_PROFILE,
                    memoryProfileId = profile, toolAccessConfig = if (!grantTool) card.toolAccessConfig else card.toolAccessConfig.copy(enabled = true,
                        allowedBuiltinTools = (card.toolAccessConfig.allowedBuiltinTools + "companion_memory").distinct())))
                store.configure(actor, hour, enabled)
                poolChanges.update { it + 1 }
            }
            DailyMemoryCloud(context).tick(actor)
        }
    }
    suspend fun pause(actor: String) = withContext(Dispatchers.IO) {
        MemoryLibrary.changeAutomaticMemoryRoute {
            val config = requireNotNull(store.config(actor))
            DailyMemoryCollector.withPoolLock(actor) {
                store.configure(actor, config.getInt("hour"), false)
                CompanionStore(context).memoryFeedEnabled(actor, false)
            }
        }
    }

    fun preview(actor: String, query: String, order: String, filter: String, offset: Int): JSONObject {
        require(query.length <= 200 && offset >= 0)
        require(order in setOf("latest", "source", "importance") && filter in setOf("all", "protected", "cold"))
        val sorting = when (order) { "importance" -> "r.importance DESC,r.source_at DESC"; "source" -> "r.source_at DESC"; else -> "r.recorded_at DESC" }
        val clause = when (filter) { "protected" -> "AND r.protected=1"; "cold" -> "AND r.retention='cold'"; else -> "" }
        val rows = db.query("""SELECT r.uuid,r.version,r.title,substr(s.body,1,240),r.kind,r.layer,r.importance,r.protected,r.state,r.source_at,r.recorded_at,r.retention
            FROM dm_record r JOIN dm_search s ON s.actor=r.actor AND s.uuid=r.uuid AND s.version=r.version
            WHERE r.actor=? $clause AND (?='' OR instr(lower(r.title||' '||s.body||' '||s.tags),lower(?))>0)
            ORDER BY $sorting,r.uuid LIMIT 13 OFFSET ?""", arrayOf<Any>(actor, query, query, offset)).use { c -> buildList {
            while (c.moveToNext()) add(JSONObject().put("uuid", c.getString(0)).put("version", c.getInt(1)).put("title", c.getString(2))
                .put("excerpt", c.getString(3)).put("kind", c.getString(4)).put("layer", c.getInt(5)).put("importance", c.getDouble(6))
                .put("protected", c.getInt(7) == 1).put("state", c.getString(8)).put("source_at", c.getLong(9)).put("recorded_at", c.getLong(10)).put("retention", c.getString(11)))
        } }
        return JSONObject().put("items", JSONArray(rows.take(12))).put("next_offset", if (rows.size > 12) offset + 12 else JSONObject.NULL)
    }
    fun statistics(actor: String): JSONObject {
        val result = store.status(actor)
        val counts = JSONObject()
        for (table in listOf("dm_record", "dm_source", "dm_draft", "dm_operation")) {
            db.query("SELECT count(*) FROM $table WHERE actor=?", arrayOf<Any>(actor)).use { it.moveToFirst(); counts.put(table.removePrefix("dm_"), it.getLong(0)) }
        }
        val bytes = db.query("SELECT COALESCE(sum(length(CAST(text AS BLOB))),0) FROM dm_source WHERE actor=?", arrayOf<Any>(actor)).use { it.moveToFirst(); it.getLong(0) }
        val vectorBytes = db.query("SELECT COALESCE(sum(length(vector)),0) FROM dm_search WHERE actor=?", arrayOf<Any>(actor)).use { it.moveToFirst(); it.getLong(0) }
        val indexErrors = db.query("SELECT operation,error,attempts FROM dm_index WHERE actor=? ORDER BY attempts DESC LIMIT 3",arrayOf<Any>(actor)).use { c -> buildList { while(c.moveToNext()) add(JSONObject().put("operation",c.getString(0)).put("error",c.getString(1)).put("attempts",c.getInt(2))) } }
        val missingVectors = db.query("SELECT count(*) FROM dm_search WHERE actor=? AND vector IS NULL",arrayOf<Any>(actor)).use { it.moveToFirst(); it.getLong(0) }
        val transferPending=db.query("SELECT count(*) FROM dm_transfer_content WHERE actor=? AND acked=0",arrayOf<Any>(actor)).use { it.moveToFirst(); it.getLong(0) }
        val heap=Runtime.getRuntime().let { it.totalMemory()-it.freeMemory() }
        val archiveBytes=java.io.File(context.filesDir,"daily_memory_archives").listFiles()?.sumOf { if(it.isFile) it.length() else 0L } ?: 0L
        val databaseFile=java.io.File(db.path)
        val databaseBytes=listOf(databaseFile,java.io.File(db.path+"-wal"),java.io.File(db.path+"-shm")).sumOf { it.length() }
        return result.put("managed_heap_bytes",heap).put("archive_files_bytes",archiveBytes).put("shared_database_bytes",databaseBytes).put("legacy_fragments_waiting_sync",transferPending).put("sync_note","本地模式不上传；联机后原始资料分片与正文分别显示进度")
            .put("sync", DailyMemoryCloud(context).status(actor)).put("imports", DailyMemoryTransfer(context).status(actor))
            .put("automatic_backup",DailyMemoryBackupSchedule(context).status(actor)).put("backup", DailyMemoryBackup(context).state(actor)).put("index_errors", JSONArray(indexErrors)).put("vectors_missing", missingVectors)
            .put("reserve_bytes", DailyMemoryResources.reserve(context)).put("counts", counts).put("source_bytes", bytes).put("vector_bytes", vectorBytes)
            .put("free_bytes", context.filesDir.usableSpace).put("limits", "保存条数不设固定槽位；受设备存储容量约束。批量、索引、上下文和回顾均有资源预算；沉底不删除，满盘会暂停并保留未完成状态。")
            .put("quantization", "未启用有损向量量化；显示的是原始向量实际占用。")
    }
}
