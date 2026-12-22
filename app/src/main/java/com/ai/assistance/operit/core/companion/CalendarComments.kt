package com.ai.assistance.operit.core.companion

import android.content.Context
import com.ai.assistance.operit.data.preferences.AssistantScope
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** User-authored annotations have immutable text anchors, separate from the assistant's plan. */
internal class CalendarComments(private val context: Context) {
    private val store = CompanionStore(context)
    fun add(role: String, date: String, slot: String, expected: Int, start: Int, end: Int, quote: String, text: String): JSONObject =
        synchronized(PrivateTime::class.java) {
            check(AssistantScope.callerId() == null) { "此入口只保存用户自己的留言" }
            require(text.isNotBlank() && text.length <= 2000) { "留言需为1至2000字" }
            val note = store.activityTransaction(role) { archive ->
                val plan = requireNotNull(archive.categoryRow("private_time_plan", date)) { "安排不存在" }
                require(plan.getInt("version") == expected) { "安排已变化，请重新划线；留言草稿已保留" }
                val item = StudyAnnotations.rows(plan.getJSONArray("items")).first { it.getString("id") == slot }
                require(!CalendarSurprises.locked(item)) { "请等惊喜揭晓后再留言" }
                require(item.optString("author") != "user") { "自己的安排可以直接编辑" }
                StudyPolicy.anchor(item.getString("goal"), start, end, quote)
                val thread = item.optString("annotation_thread").ifBlank { "$date:$slot" }
                val id = UUID.randomUUID().toString()
                val saved = archive.activityWrite("calendar_comment", id, thread) {
                    JSONObject().put("id", id).put("parent", thread).put("date", date).put("slot_id", slot)
                        .put("author", "user").put("source_text", item.getString("goal")).put("start", start).put("end", end)
                        .put("quote", quote).put("text", text).put("at", System.currentTimeMillis())
                }
                archive.activityWrite("calendar_comment_pending", id, "pending") {
                    JSONObject().put("id", id).put("parent", "pending").put("date", date).put("slot_id", slot)
                }
                archive.activityWrite("private_time_plan", date, "calendar") {
                    item.put("annotation_thread", thread).put("user_comment_count", item.optInt("user_comment_count") + 1)
                    plan
                }
                saved
            }
            PrivateTime(context).invalidate(role, date)
            note
        }

    fun page(role: String, date: String, slot: String, offset: Int, readByAssistant: Boolean = false): JSONObject {
        SubjectStateBoundary.authorize(role, AssistantScope.callerId())
        require(offset >= 0)
        val thread = PrivateTime(context).planItem(role, date, slot)?.optString("annotation_thread").orEmpty().ifBlank { "$date:$slot" }
        val rows = store.activityPage(role, "calendar_comment", thread, offset)
        val selected = rows.take(8)
        if (readByAssistant) for (note in selected) store.activityWrite(role, "calendar_comment_pending", note.getString("id"), "read") { old ->
            requireNotNull(old).put("parent", "read")
        }
        return JSONObject().put("items", JSONArray(selected)).put("next_offset", if (rows.size > 8) offset + 8 else JSONObject.NULL)
    }

    fun reminder(role: String): String = store.activityPage(role, "calendar_comment_pending", "pending", 0).take(2).joinToString("\n") { row ->
        "用户在你安排的事件上留下了划线留言：${row.getString("date")} / ${row.getString("slot_id")}。用free_comments读取署名留言和原文，再决定是否调整安排。"
    }
}
