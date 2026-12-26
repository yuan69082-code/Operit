package com.ai.assistance.operit.core.companion

import com.ai.assistance.operit.core.memory.DailyMemoryContract
import org.json.JSONObject

/** Only evidence of a new change needs this check. Old records remain available as historical sources. */
internal class ReviewEvidence(
    private val role: String,
    private val row: (String, String) -> JSONObject?,
    private val request: (String, String) -> JSONObject?,
    private val memories: Map<String, JSONObject> = emptyMap(),
    private val memoryScope: String = role
) {
    private fun activities(slot: JSONObject, match: (String, String) -> Boolean): Boolean {
        val ids = slot.optJSONArray("activity_ids") ?: return false
        for (i in ids.length() - 1 downTo 0) {
            val id = ids.getString(i)
            val head = row("activity", id) ?: continue
            val chat = head.optString("source_chat")
            if (head.optString("parent") == "private" && head.optString("owner") == role &&
                head.optString("id") == id && chat.isNotBlank() && match(id, chat)) return true
        }
        return false
    }

    private fun JSONObject.belongsTo(activity: String, chat: String) = optString("owner") == role &&
        optString("source_chat") == chat && optString("parent") == activity && optString("activity_id") == activity

    fun checkAction(slot: JSONObject, target: String, id: String, action: JSONObject) {
        require(action.optString("id") == id && action.optString("owner") == role && action.optString("parent") == "private" &&
            activities(slot) { activity, chat ->
                if (action.optString("source_chat") != chat) return@activities false
                // SubjectActions binds mutating steps before execution. A replay may have no new activity part.
                if (action.has("activity_id")) {
                    if (action.getString("activity_id") != activity) return@activities false
                    val life = row("life_activity", activity) ?: return@activities false
                    val step = action.optString("activity_step")
                    val refs = life.optJSONArray("operation_refs") ?: return@activities false
                    return@activities life.optString("id") == activity && life.optString("owner") == role && life.optString("source_chat") == chat &&
                        step == InnerStructure.hash(ActivityCheckpoint.requestKey(action.getJSONObject("request"))) &&
                        (0 until refs.length()).any { index ->
                            val ref = refs.getJSONObject(index)
                            ref.optString("action_id") == id && ref.optString("step") == step
                        }
                }
                val part = row("activity_part", "$activity:tool:$id:completed") ?: return@activities false
                val content = part.optJSONObject("content") ?: return@activities false
                part.belongsTo(activity, chat) && part.optString("kind") == "operation" &&
                    content.optString("status") == "completed" && content.optString("action_id") == id
            }) { "该操作不属于这次整理的私域活动。旧回执仍可作为历史依据，不能登记为本次改动。" }
        require(effect(action) == target) {
            "回执未证明本次对 $target 的改动。请按原活动核对实际工具、对象及保存结果，未确认时保留进度，不重复执行。"
        }
    }

    /** Use the host's resolved request, never a declaration, title or similarity of wording. */
    private fun effect(action: JSONObject): String? {
        val request = action.getJSONObject("request")
        val tool = request.getString("tool")
        val parameters = request.getJSONArray("parameters")
        fun arg(name: String, exact: Boolean = false): String? {
            for (i in 0 until parameters.length()) {
                val p = parameters.getJSONObject(i)
                if (p.optString("name") == name) {
                    val value = p.optString("value")
                    return (if (exact) value else value.trim()).takeIf { it.isNotBlank() }
                }
            }
            return null
        }
        val op = arg("action")
        val id = arg("id")
        val receipt = action.getJSONObject("receipt")
        if (tool in fileTools) {
            // FileOperationData.toString() is localized prose. Only use the structured host receipt.
            val data = json(receipt.optString("data")) ?: return null
            val file = when (data.optString("__type").substringAfterLast('.')) {
                "FileOperationData" -> data
                "FileApplyResultData" -> data.optJSONObject("operation") ?: return null
                else -> return null
            }
            val expected = when (tool) {
                "write_file" -> if (arg("append") == "true") "append" else "write"
                "write_file_binary" -> "write_binary"
                "delete_file" -> "delete"
                "move_file", "copy_file" -> tool.removeSuffix("_file")
                "create_file" -> "create"
                "apply_file" -> if (arg("type") == "create") "create" else "apply"
                else -> "apply"
            }
            if (file.opt("changed") == false) return null
            val path = if (tool == "move_file" || tool == "copy_file") {
                val from = arg("source", exact = true) ?: return null
                val to = arg("destination", exact = true) ?: return null
                // Older source-only receipts remain readable but cannot prove which target changed.
                if (from == to || file.opt("destination") != to || file.opt("changed") != true) return null
                from
            } else arg("path")
            return "files".takeIf { path != null && file.optBoolean("successful") &&
                file.optString("path") == path && file.optString("operation") == expected }
        }
        val result = json(receipt.optString("text")) ?: return null
        if (result.optBoolean("unchanged") || result.optBoolean("replayed") || result.opt("saved") == false) return null
        val details = arg("details")?.let(::json)
        fun same(item: JSONObject) = item.optString("id").isNotBlank() && (id == null || item.optString("id") == id)
        fun current(at: Long) = at > 0 && at in action.optLong("at")..action.optLong("finished_at")
        return when (tool) {
            "companion_todo" -> {
                val item = result.optJSONObject("saved_item") ?: return null
                if (!item.optBoolean("saved") || !same(item)) return null
                "todos".takeIf {
                    when (op) {
                        "save", "comment" -> item.optInt("version") > 0 && current(item.optLong("updated")) &&
                            (details == null || details.isNull("expected_version") ||
                                item.optInt("version") == details.optInt("expected_version") + 1)
                        // Submission changes dispatch, not the task version or the completion of its goal.
                        "submit" -> item.optJSONObject("dispatch")?.let { dispatch ->
                            dispatch.optString("state") == "pending" && dispatch.optString("by") == role ||
                                dispatch.optString("state") == "running" && dispatch.optString("followup_by") == role
                        } == true
                        else -> false
                    }
                }
            }
            "companion_diary" -> "diary".takeIf {
                op == "save" && same(result) && result.optString("owner") == role && result.optString("edited_by") == role &&
                    result.optLong("version") == (arg("expected_version")?.toLongOrNull() ?: 0L) + 1 &&
                    result.optString("date") == arg("date") && current(result.optLong("updated"))
            }
            "companion_study" -> "reading".takeIf {
                if (op == "create") same(result)
                else result.optBoolean("saved") && id != null && result.optString("book") == id && details != null &&
                    when (op) {
                        "write" -> result.optString("chapter").isNotBlank() && (details.isNull("chapter") ||
                            details.getString("chapter") == result.optString("chapter")) &&
                            result.optString("version").isNotBlank() && result.optString("version") != details.optString("expected_version")
                        "author_note" -> current(result.optLong("at")) && result.optString("operation_id") == details.optString("operation_id")
                        "annotate", "reply", "review" -> result.optString("author") == role && current(result.optLong("saved_at")) &&
                            result.optString("operation_id").isNotBlank() && result.optString("operation_id") == details.optString("operation_id") &&
                            (op != "annotate" || result.optString("version") == details.optString("version")) &&
                            (op != "reply" || result.optString("reply_to") == details.optString("reply_to"))
                        else -> false
                    }
            }
            "companion_reading" -> "reading".takeIf {
                when (op) {
                    "skip" -> id != null && result.optBoolean("skipped")
                    "save_source" -> same(result) && details != null && result.optString("address") == details.optString("address")
                    "progress" -> same(result) && current(result.optLong("progress_at"))
                    "note" -> same(result) && current(result.optLong("ai_note_at"))
                    // ReadingRoom normalizes a URL, and returns the original row for an existing entry.
                    "add" -> same(result) && result.optString("owner") == role && result.optString("url").isNotBlank() &&
                        arg("url") != null && current(result.optLong("added"))
                    else -> false
                }
            }
            "companion_library" -> "files".takeIf {
                op == "save" && same(result) && result.optString("category") == arg("category") && result.optString("kind") == arg("kind") ||
                    op == "delete" && id != null && result.optBoolean("deleted")
            }
            "companion_memory" -> "memory".takeIf {
                when (op) {
                    "thread_save" -> result.optBoolean("saved") && id != null && same(result) && details != null &&
                        result.optInt("version") == details.optInt("expected_version") + 1
                    "save", "retry", "maintenance_decision" -> {
                        val memory = memories[result.optString("uuid")] ?: return@takeIf false
                        val operation = when {
                            op == "retry" -> id
                            op == "maintenance_decision" && id != null -> "maint:" + DailyMemoryContract.hash("$memoryScope:$id")
                            details?.has("quote") == true -> result.optJSONArray("already_saved_points")?.let { points ->
                                if (points.length() == 1) "quote:" + points.getString(0) else null
                            }
                            else -> details?.optString("operation_id")
                        }
                        result.optBoolean("saved") && !operation.isNullOrBlank() && result.optString("receipt") == operation &&
                            memory.optString("receipt") == operation && memory.optInt("version") == result.optInt("version") &&
                            current(memory.optLong("recorded_at")) &&
                            (details == null || details.isNull("expected_version") || result.optInt("version") == details.optInt("expected_version") + 1) &&
                            (details == null || details.isNull("target_uuid") || details.optString("target_uuid") == result.optString("uuid"))
                    }
                    else -> false
                }
            }
            "companion_life" -> "essence".takeIf { op in setOf("essence_save", "essence_confirm") &&
                result.optBoolean("saved") && details != null && result.optInt("version") == details.optInt("expected_version") + 1 &&
                result.optBoolean("confirmed") == (op == "essence_confirm") }
            else -> null
        }
    }

    fun checkRecord(slot: JSONObject, target: String, ref: JSONObject) {
        val kind = ref.getString("kind")
        val id = ref.getString("id")
        require(kind in setOf("inner", "episode", "experience", "direction", "union", "dream_understanding")) { "record_refs.kind未知" }
        val record = requireNotNull(row(if (kind == "inner") "inner_record" else kind, id)) { "record_refs引用的已采用内部变更不存在" }
        val adopted = if (kind == "inner") record.getJSONObject("value") else record
        require(adopted.getInt("version") == ref.getInt("version")) { "record_refs版本已变化，先读取当前版本" }
        val frame = record.optString("frame_id")
        require(adopted.optString("id") == id && adopted.optString("owner") == role && frame.isNotBlank() &&
            activities(slot) { activity, chat ->
                val part = request(activity, frame) ?: return@activities false
                (kind == "inner" || adopted.optString("source_chat") == chat) && part.belongsTo(activity, chat) &&
                    part.optString("kind") == "request" && part.optJSONObject("content")?.optString("frame_id") == frame
            }) { "该版本不是本次整理活动中采用的记录。旧版本可作为历史依据。" }
        val content = adopted.getJSONObject("content")
        val area = when (kind) {
            "inner" -> when (content.optString("family")) {
                "personality", "self_knowledge", "value", "stance", "preference" -> "personality"
                "relation" -> "relationships"
                "drive", "need", "desire", "emotion", "sentiment", "feeling" -> "internal_state"
                else -> null
            }
            "direction" -> "directions"
            "dream_understanding" -> "dreams"
            "episode", "union" -> "internal_state"
            "experience" -> "context".takeIf {
                val origins = adopted.optJSONArray("origins")
                adopted.has("user_input_evidence") || origins != null && (0 until origins.length()).any { i ->
                    val source = origins.getJSONObject(i)
                    source.optString("owner") == role && source.optString("kind") == "message"
                }
            }
            else -> null
        }
        require(area == target) { "已采用记录与整理范围 $target 不匹配，请核对原件和版本。" }
    }

    companion object {
        private val fileTools = setOf("write_file", "write_file_binary", "delete_file", "move_file", "copy_file",
            "apply_file", "create_file", "edit_file")

        private fun json(raw: String): JSONObject? = if (raw.trimStart().startsWith("{"))
            try { JSONObject(raw) } catch (_: org.json.JSONException) { null } else null

        fun memoryId(action: JSONObject): String? {
            val request = action.optJSONObject("request") ?: return null
            val receipt = action.optJSONObject("receipt") ?: return null
            if (request.optString("tool") != "companion_memory" || action.optString("parent") != "private" ||
                action.optString("status") != "completed" || !receipt.optBoolean("success")) return null
            return json(receipt.optString("text"))?.optString("uuid")?.takeIf { it.isNotBlank() }
        }
    }
}
