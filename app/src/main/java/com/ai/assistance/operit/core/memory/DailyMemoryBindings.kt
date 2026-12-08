package com.ai.assistance.operit.core.memory

import android.content.Context
import com.ai.assistance.operit.core.companion.CompanionStore
import org.json.JSONArray
import org.json.JSONObject

/** References only. The existing state, concern and action records remain the
 * authority; memory never owns their schedules, emotions or completion flags. */
internal class DailyMemoryBindings(private val context: Context) {
    companion object { val kinds = setOf("direction", "experience", "decision", "life_activity", "action", "inner", "episode", "union", "dream_understanding") }
    internal fun current(actor: String, kind: String, id: String): JSONObject? =
        if(kind=="inner") com.ai.assistance.operit.core.companion.InnerStructure.record(com.ai.assistance.operit.core.companion.InternalStateStore(context).read(actor),id)
        else CompanionStore(context).activityRead(actor, kind, id)
    fun validate(actor: String, refs: JSONArray): JSONArray {
        require(refs.length() <= 8)
        val seen = mutableSetOf<String>()
        for (i in 0 until refs.length()) {
            val ref = refs.getJSONObject(i)
            DailyMemoryContract.keys(ref, setOf("kind", "id", "version"))
            val kind = DailyMemoryContract.choice(ref, "kind", kinds)
            val id = DailyMemoryContract.text(ref, "id", 200)
            val version = DailyMemoryContract.integer(ref, "version", 1, Int.MAX_VALUE.toLong())
            require(seen.add("$kind:$id")) { "state_refs不能重复" }
            val row = requireNotNull(current(actor, kind, id)) { "state_refs需指向当前助手真实采用的记录，不代表提交已成功" }
            require(row.getLong("version") == version) { "state_refs版本已变化，请读取原模块最新记录" }
        }
        return refs
    }
    fun preview(actor: String, refs: JSONArray): JSONArray = JSONArray((0 until minOf(8, refs.length())).map { i ->
        val ref = refs.getJSONObject(i)
        val row = current(actor, ref.getString("kind"), ref.getString("id"))
        val body = row?.optJSONObject("content") ?: row
        JSONObject(ref.toString()).put("current_version", row?.optInt("version") ?: JSONObject.NULL)
            .put("current_status", body?.optString("status") ?: "missing")
            .put("attention", body?.optJSONObject("attention")?.optString("brief")?.take(160) ?: JSONObject.NULL)
            .put("meaning", "历史关联；当前目标、便签、权限与行动回执以原模块为准，不能从记忆恢复或重放")
    })
    fun needsProtection(actor: String, refs: JSONArray): Boolean = (0 until minOf(8, refs.length())).any { i ->
        val ref = refs.getJSONObject(i)
        val row = current(actor, ref.getString("kind"), ref.getString("id"))
        val body = row?.optJSONObject("content") ?: row
        val attention = body?.optJSONObject("attention")
        row == null || (ref.getString("kind") in setOf("direction", "decision", "life_activity") &&
            body?.optString("status", body.optString("phase", "")) !in setOf("resolved", "completed", "abandoned", "ended", "cancelled", "superseded")) ||
            attention?.optBoolean("protected") == true || attention?.optBoolean("pinned") == true
    }
}
