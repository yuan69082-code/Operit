package com.ai.assistance.operit.core.companion

import android.content.Context
import com.ai.assistance.operit.data.model.CharacterCardMemoryProfileBindingMode
import com.ai.assistance.operit.data.preferences.CharacterCardManager
import com.ai.assistance.operit.data.repository.MemoryRepository
import kotlinx.coroutines.CancellationException
import org.json.JSONObject

/** Reads the existing memory space. Results are source material, never new real-world events. */
internal object SubjectMaterials {
    suspend fun read(context: Context, role: String, input: String, chat: String, wake: Boolean, persist: Boolean): List<JSONObject> {
        if (com.ai.assistance.operit.core.memory.DailyMemoryStore(context).config(role) != null) {
            return try {
                val db = com.ai.assistance.operit.data.db.AppDatabase.getDatabase(context).openHelper.writableDatabase
                com.ai.assistance.operit.core.memory.AttentionReader(db).read(context, role, chat, input, wake, persist)
            }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                com.ai.assistance.operit.util.AppLogger.w("SubjectMaterials", "Daily recall unavailable: ${e.javaClass.simpleName}")
                listOf(JSONObject().put("id", "material:daily_query_failure").put("type", "retrieval_status")
                    .put("text", "记忆检索未成功，请查companion_memory/status；不能将此次无结果当成已经遗忘。").put("status", "failed"))
            }
        }
        val card = CharacterCardManager.getInstance(context).getCharacterCard(role)
        if (CharacterCardMemoryProfileBindingMode.normalize(card.memoryProfileBindingMode) !=
            CharacterCardMemoryProfileBindingMode.FIXED_PROFILE || card.memoryProfileId.isNullOrBlank()) return emptyList()
        val profile = requireNotNull(card.memoryProfileId)
        val data = InternalStateStore(context).read(role)
        val episodes = CategoryEvents.material(data, false, input = input).getJSONArray("episodes")
        val attention = buildList {
            for (i in 0 until episodes.length()) {
                val c = episodes.getJSONObject(i).getJSONObject("content")
                add(c.optString("understanding"))
                add(c.optJSONArray("objects")?.toString().orEmpty())
            }
            InnerRows(data, false).rotating(data.optLong("material_query_cursor")).filter { it.getJSONObject("content").getString("status") == "active" }
                .forEach { add(it.getJSONObject("content").optString("kind")) }
        }.joinToString(" ")
        fun terms(text: String) = com.ai.assistance.operit.data.repository.ChineseRecall.terms(text,
            com.ai.assistance.operit.util.TextSegmenter.segment(text)).take(3)
        val terms = (terms(input) + terms(attention)).distinct()
        return try {
            com.ai.assistance.operit.core.memory.MemorySpaceClaims.requireBinding(context, role, profile)
            val candidates = org.json.JSONArray()
            val memories = MemoryRepository(context, profile).subjectMaterials(terms, data.optLong("material_query_cursor"),
                includeIndependent = false, input = input, diagnostics = { found, selected ->
                    found.take(50).forEach { row -> candidates.put(JSONObject().put("id", row.uuid)
                        .put("stage", "candidate_shortlist").put("selected", row.id in selected.map { it.id })
                        .put("reason", if (row.id in selected.map { it.id }) "query_need_and_relevance" else "relevance_or_shortlist_limit")
                        .put("recall_need", com.ai.assistance.operit.data.repository.RecallPlan.need(input).name)
                        .put("candidate_count", found.size).put("diagnostic_sample_limit", 50)) }
                })
            com.ai.assistance.operit.core.memory.MemorySpaceClaims.requireBinding(context, role, profile)
            memories.mapIndexed { index, row ->
                val text = com.ai.assistance.operit.data.repository.MemoryHistory.recall(row, terms, 1000)
                JSONObject().put("id", "material:memory:$profile:${row.uuid}:${row.updatedAt.time}")
                    .put("type", "memory_record").put("author", JSONObject.NULL).put("owner", role)
                    .put("at", row.updatedAt.time).put("source", row.source).put("title", row.title.take(160))
                    .put("text", text).put("excerpt", true)
                    .put("selection_reason", "CURRENT_INPUT_RELEVANCE")
                    .put("recall_need", com.ai.assistance.operit.data.repository.RecallPlan.need(input).name)
                    .put("source_status", com.ai.assistance.operit.data.repository.MemoryHistory.provenanceStatus(row))
                    .put("evidence_keys", org.json.JSONArray(com.ai.assistance.operit.data.repository.MemoryHistory.sourceIdentities(row, terms)))
                    .put("time_meaning", "at是整理更新时间，不能当成事件发生时间")
                    .put("locator", JSONObject().put("tool", "get_memory_by_title").put("profile", profile)
                        .put("uuid", row.uuid).put("memory_id", row.id)
                        .put("revision", com.ai.assistance.operit.data.repository.MemoryHistory.version(row)))
                    .put("full_text_tool", "get_memory_by_title uuid=${row.uuid}; history=true查旧版本；source_windows可按原工具查原话")
                    .put("status", "retrieved").put("not_new_occurrence", true)
                    .apply { if (index == 0) put("_candidate_decisions", candidates) }
            }
        } catch (e: CancellationException) { throw e
        } catch (e: Exception) {
            com.ai.assistance.operit.util.AppLogger.w("SubjectMaterials", "Memory material query failed: ${e.javaClass.simpleName}")
            listOf(JSONObject().put("id", "material:query_failure").put("type", "retrieval_status")
                .put("text", "Memory query unavailable; no result obtained").put("status", "failed")
                .put("locator", JSONObject().put("profile", profile)))
        }
    }
}
