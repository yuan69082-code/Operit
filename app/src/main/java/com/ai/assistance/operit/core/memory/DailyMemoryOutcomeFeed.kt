package com.ai.assistance.operit.core.memory

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import com.ai.assistance.operit.core.companion.CompanionStore
import org.json.JSONArray
import org.json.JSONObject

/** A small transactional outbox beside the existing action receipt. It contains
 * locators and objective status, never credentials, executor requests or executable
 * commands. Consuming it creates source material, not a second action runner. */
internal object DailyMemoryOutcomeFeed {
    fun install(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS memory_feed_config(scope TEXT PRIMARY KEY,enabled INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE IF NOT EXISTS memory_feed(scope TEXT NOT NULL,id TEXT NOT NULL,payload TEXT NOT NULL,PRIMARY KEY(scope,id))")
    }
    fun enabled(db: SQLiteDatabase, scope: String, enabled: Boolean) = db.execSQL(
        "INSERT OR REPLACE INTO memory_feed_config(scope,enabled) VALUES(?,?)", arrayOf<Any>(scope, if (enabled) 1 else 0))

    fun record(db: SQLiteDatabase, scope: String, row: JSONObject) {
        if (!row.has("receipt") || row.optString("parent") != "private") return
        if (!db.rawQuery("SELECT 1 FROM memory_feed_config WHERE scope=? AND enabled=1", arrayOf(scope)).use { it.moveToFirst() }) return
        val tool = row.getJSONObject("request").getString("tool")
        // Reading or maintaining memory must never manufacture further experiences.
        if (tool.contains("memory") || tool in setOf("companion_internal_state", "companion_life", "companion_internal_state_get")) return
        val id = "outcome:" + DailyMemoryContract.hash("$scope:${row.getString("id")}:${row.getInt("version")}:${row.optString("receipt_hash")}")
        val declaration = row.optJSONObject("declaration")
        val refs = declaration?.optJSONArray("intention_refs") ?: JSONArray()
        val body = JSONObject().put("action_id", row.getString("id")).put("version", row.getInt("version"))
            .put("tool", tool.take(160)).put("status", row.getString("status"))
            .put("success", row.getJSONObject("receipt").getBoolean("success"))
            .put("decision", declaration?.optString("decision")?.take(200) ?: JSONObject.NULL)
            .put("intention_refs", JSONArray((0 until minOf(8, refs.length())).map { refs.getJSONObject(it).let { ref ->
                JSONObject().put("kind", ref.optString("kind").take(64)).put("id", ref.optString("id").take(200)).put("version", ref.optInt("version"))
            } }))
            .put("receipt_locator", JSONObject().put("tool", "companion_internal_state").put("action", "get").put("section", "action").put("id", row.getString("id")))
            .put("meaning", "原工具调用的真实回执状态；不等于整个目标完成。未知或失败结果不可当成功；回顾此记录不得再次执行动作。")
        require(body.toString().length <= DailyMemoryContract.SOURCE_CHARS)
        val payload = JSONObject().put("id", id).put("chat", row.getString("source_chat")).put("message", 0)
            .put("generation", row.getInt("version")).put("variant", 0).put("author", "tool_result")
            .put("at", row.getLong("finished_at")).put("start", 0).put("text", body.toString())
        db.execSQL("INSERT OR IGNORE INTO memory_feed(scope,id,payload) VALUES(?,?,?)", arrayOf(scope, id, payload.toString()))
    }
    fun page(db: SQLiteDatabase, scope: String): List<JSONObject> = db.rawQuery(
        "SELECT payload FROM memory_feed WHERE scope=? ORDER BY rowid LIMIT 8", arrayOf(scope)).use { c -> buildList {
        while (c.moveToNext()) add(JSONObject(c.getString(0)))
    } }
    fun acknowledge(db: SQLiteDatabase, scope: String, id: String) = db.execSQL("DELETE FROM memory_feed WHERE scope=? AND id=?", arrayOf(scope, id))

    fun capture(context: Context, actor: String) {
        val memory = DailyMemoryStore(context)
        if (!memory.enabled(actor) || !memory.poolEnabled(actor)) return
        val host = CompanionStore(context)
        for (source in host.memoryFeedPage(actor)) {
            memory.putSource(actor, source) // Immutable ID makes a crash before acknowledgement replay-safe.
            host.memoryFeedAcknowledge(actor, source.getString("id"))
        }
    }
}
