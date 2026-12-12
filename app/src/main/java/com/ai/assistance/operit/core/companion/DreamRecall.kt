package com.ai.assistance.operit.core.companion

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

internal class DreamRecall(private val context: Context) {
    private val store = CompanionStore(context)

    fun pending(role: String, rest: JSONObject?): JSONObject? {
        val content = rest?.optJSONObject("content") ?: return null
        if (content.optString("state") != "awake" || !content.has("previous_rest_version")) return null
        val session = content.getString("previous_rest").takeIf { it.isNotBlank() } ?: return null
        val delivery = store.activityRead(role, "life_run", receipt(session))
        if (delivery != null && delivery.optString("status") != "partial") return null
        val archive = DreamArchive(context)
        val process = store.activityRead(role, "dream_process", "dream:$session")
        // Awake is the boundary. A timeout/crash or queued retry can leave an old
        // process status behind; that must not hide its committed dream fragments.
        // Read only the segments needed on this request. Dream length is
        // configurable; never materialize a long archive for every page.
        val processSize = process?.let { archive.completedEnd(role, it) } ?: 0
        val dream = process?.takeIf { processSize > 0 }
            ?: store.activityPage(role, "dream", null, 0).firstOrNull { row ->
                val record = row.getJSONObject("content")
                if (record.optString("rest_session").isNotBlank()) record.getString("rest_session") == session
                else record.optInt("rest_version") == content.getInt("previous_rest_version")
            } ?: return null
        val count = if (dream === process) processSize else 1
        val id = dream.getString("id")
        val kind = dream.getString("storage_kind")
        val version = dream.getInt("version")
        val material = JSONObject().put("id", "material:waking_recall:$kind:$id:$version")
            .put("type", "dream_not_reality").put("owner", role).put("author", role).put("at", content.getLong("actual_end"))
            .put("status", "retrieved").put("not_new_occurrence", true).put("subject_private_material", true)
            .put("waking_recall", true).put("rest_session", session)
            .put("locator", JSONObject().put("kind", kind).put("id", id).put("version", version))
            .put("retrieval", if (kind == "dream_process") "companion_internal_state get section=dream_step id=$id offset=0"
                else "companion_internal_state get section=dream id=$id")
        val digest = InnerStructure.hash(session)
        // A forced awakening delivers the whole committed transcript, including an
        // unfinished dream. Oversized transcripts advance only on actual delivery.
        if (dream.optString("end_reason") in DreamResponse.awakenings) {
            val start = delivery?.optInt("next_offset") ?: 0
            val step = delivery?.optInt("next_step") ?: 0
            val within = delivery?.optInt("within_step") ?: 0
            val chunks = mutableListOf<String>()
            var size = 0
            for (i in step until count) {
                val segment = archive.segments(role, dream, i, 1).singleOrNull() ?: return null
                val chunk = (if (i == 0) "[" else ",") + segment.json().toString() + (if (i == count - 1) "]" else "")
                chunks += if (i == step) chunk.substring(within) else chunk
                size += chunks.last().length
                if (size >= 24000 || chunks.size >= 32) break
            }
            val page = page(chunks.joinToString(""), 0)
            var remaining = page.length
            var next = step
            for (chunk in chunks) {
                if (remaining < chunk.length) break
                remaining -= chunk.length
                next++
            }
            return material.put("recall_mode", "full").put("wake_reason", dream.getString("end_reason"))
                .put("page_start", start).put("next_offset", start + page.length)
                .put("next_step", next).put("within_step", remaining + if (next == step) within else 0)
                .put("more", next < count).put("text", page)
                .put("source_notice", "完整梦境按原顺序浮现，more=true时后续自动衔接；仅是梦，不是现实。")
        }
        if (digest.first().digitToInt(16) % 2 == 0 && count <= 32) {
            val segments = archive.segments(role, dream, 0, count)
            val full = JSONArray(segments.map { it.json() }).toString()
            if (SubjectMaterialBudget.estimate(full) <= 300) return material.put("recall_mode", "full").put("text", full)
                .put("source_regions", JSONArray(segments.flatMap { it.regions }.distinct()))
                .put("source_notice", "只提示取材区块，可自行搜索；梦中情节不是现实记录或待办完成凭据")
        }
        val chosen = archive.segments(role, dream, digest.takeLast(4).toInt(16) % count, 1).singleOrNull() ?: return null
        val length = minOf(160, chosen.text.length)
        val end = if (length > 0 && Character.isHighSurrogate(chosen.text[length - 1])) length - 1 else length
        return material.put("recall_mode", "fragment").put("text", chosen.text.take(end))
            .put("source_regions", JSONArray(chosen.regions))
            .put("source_notice", "本段使用过这些取材区块，可自行搜索；不表示每一句都有现实原型，梦境原创素材不是历史记录")
    }

    fun delivered(frame: InternalStateFrame) {
        val recall = frame.materialSources.entries.firstOrNull { it.key.startsWith("material:waking_recall:") } ?: return
        val row = JSONObject(recall.value)
        if (!row.optBoolean("waking_recall") || row.optString("owner") != frame.roleId) return
        val id = receipt(row.getString("rest_session"))
        store.activityWrite(frame.roleId, "life_run", id, "dream_recall") { old ->
            if (old != null && (old.optString("status") != "partial" ||
                    old.optInt("next_offset") != row.optInt("page_start"))) old
            else JSONObject().put("id", id).put("owner", frame.roleId).put("parent", "dream_recall")
                .put("next_offset", row.optInt("next_offset"))
                .put("next_step", row.optInt("next_step")).put("within_step", row.optInt("within_step"))
                .put("status", if (row.optBoolean("more")) "partial" else "delivered").put("at", System.currentTimeMillis())
        }
    }

    internal companion object {
        fun page(full: String, start: Int): String {
            require(start in full.indices)
            var size = minOf(24000, full.length - start)
            while (true) {
                if (Character.isHighSurrogate(full[start + size - 1]) && size > 1) size--
                val text = full.substring(start, start + size)
                if (SubjectMaterialBudget.estimate(JSONObject.quote(text)) <= 8000) return text
                size /= 2
            }
        }
    }

    private fun receipt(session: String) = "dream-recall-delivery:$session"
}
