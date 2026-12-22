package com.ai.assistance.operit.core.companion

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

internal class DreamRecall(private val context: Context) {
    private val store = CompanionStore(context)

    fun pending(role: String, rest: JSONObject?) = pendingBatch(role, rest).firstOrNull()

    fun pendingBatch(role: String, rest: JSONObject?): List<JSONObject> {
        val content = rest?.optJSONObject("content") ?: return emptyList()
        if (content.optString("state") != "awake" || !content.has("previous_rest_version")) return emptyList()
        val session = content.getString("previous_rest").takeIf { it.isNotBlank() } ?: return emptyList()
        val delivered = store.activityRead(role, "life_run", receipt(session))
        val count = DreamSeries.number(DreamSeries(context).read(role, session))
        val batch = mutableListOf<JSONObject>()
        // Offer the last (possibly interrupted) dream first. Each fragment keeps its own
        // locator so a waking interpretation never cites another dream as its source.
        for (episode in count downTo 1) {
            val cursor = if (episode == 1) delivered else delivered?.optJSONObject("episodes")?.optJSONObject(episode.toString())
            if (cursor?.optString("status") == "delivered") continue
            val row = material(role, content, session, episode, cursor) ?: continue
            batch += row.put("episode", episode)
            if (row.has("page_start") || batch.size == 4) break
        }
        return batch
    }

    private fun material(role: String, content: JSONObject, session: String, episode: Int, delivery: JSONObject?): JSONObject? {
        val archive = DreamArchive(context)
        val process = store.activityRead(role, "dream_process", DreamSeries.processId(session, episode))
        // Mirroring a dream is not another awakening. The original handset owns delivery.
        if (process?.optBoolean("replica_only") == true) return null
        // Awake is the boundary. A timeout/crash or queued retry can leave an old
        // process status behind; that must not hide its committed dream fragments.
        // Read only the segments needed on this request. Dream length is
        // configurable; never materialize a long archive for every page.
        val processSize = process?.let { archive.completedEnd(role, it) } ?: 0
        if (episode > 1 && processSize == 0) return null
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
        val outcome = if (dream === process) {
            material.put("process_status", dream.optString("status"))
                .put("cross_night", dream.opt("cross_night"))
                .put("was_resumed", DreamContinuation.resumed(dream))
                .put("end_reason", dream.optString("end_reason"))
            DreamContinuation.outcome(dream)
        } else ""
        val digest = InnerStructure.hash(if (episode == 1) session else id)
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
                .put("source_notice", outcome + "完整梦境按原顺序浮现，more=true时后续自动衔接；仅是梦，不是现实。")
        }
        if (digest.first().digitToInt(16) % 2 == 0 && count <= 32) {
            val segments = archive.segments(role, dream, 0, count)
            val full = JSONArray(segments.map { it.json() }).toString()
            if (SubjectMaterialBudget.estimate(full) <= 300) return material.put("recall_mode", "full").put("text", full)
                .put("source_regions", JSONArray(segments.flatMap { it.regions }.distinct()))
                .put("source_notice", outcome + "只提示取材区块，可自行搜索；梦中情节不是现实记录或待办完成凭据")
        }
        val chosen = archive.segments(role, dream, digest.takeLast(4).toInt(16) % count, 1).singleOrNull() ?: return null
        val length = minOf(160, chosen.text.length)
        val end = if (length > 0 && Character.isHighSurrogate(chosen.text[length - 1])) length - 1 else length
        return material.put("recall_mode", "fragment").put("text", chosen.text.take(end))
            .put("source_regions", JSONArray(chosen.regions))
            .put("source_notice", outcome + "本段使用过这些取材区块，可自行搜索；不表示每一句都有现实原型，梦境原创素材不是历史记录")
    }

    fun delivered(frame: InternalStateFrame) {
        val rows = frame.materialSources.filterKeys { it.startsWith("material:waking_recall:") }.values
            .map { JSONObject(it) }.filter { it.optBoolean("waking_recall") && it.optString("owner") == frame.roleId }
        if (rows.isEmpty()) return
        val id = receipt(rows.first().getString("rest_session"))
        store.activityWrite(frame.roleId, "life_run", id, "dream_recall") { old ->
            // The first dream keeps the published cursor. Only mark fragments actually sent.
            val delivery = old ?: JSONObject().put("id", id).put("owner", frame.roleId).put("parent", "dream_recall")
            for (row in rows) {
                val episode = row.optInt("episode", 1)
                val cursor = if (episode == 1) delivery else {
                    val parts = delivery.optJSONObject("episodes") ?: JSONObject().also { delivery.put("episodes", it) }
                    parts.optJSONObject(episode.toString()) ?: JSONObject().also { parts.put(episode.toString(), it) }
                }
                if (cursor.optString("status") == "delivered" || cursor.optInt("next_offset") != row.optInt("page_start")) continue
                cursor.put("next_offset", row.optInt("next_offset"))
                    .put("next_step", row.optInt("next_step")).put("within_step", row.optInt("within_step"))
                    .put("status", if (row.optBoolean("more")) "partial" else "delivered")
                delivery.put("at", System.currentTimeMillis())
            }
            delivery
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
