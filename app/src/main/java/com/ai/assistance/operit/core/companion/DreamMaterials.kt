package com.ai.assistance.operit.core.companion

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import kotlin.random.Random

/** Automatic waking text comes only from published memory. Appraisals and
 * concerns contribute closed-vocabulary cues, never the waking record. */
internal object DreamMaterials {
    suspend fun opening(context: Context, role: String, chat: String, design: JSONObject, random: Random,
                        used: Set<String> = emptySet()): List<JSONObject> {
        val anchor = design.optJSONObject("anchor")
        val kinds = anchor?.optJSONArray("source_kinds")
        if (kinds != null && (0 until kinds.length()).none { kinds.getString(it) == "memory" }) return emptyList()
        if (anchor?.optJSONArray("selected").objects().any { it.optString("kind") == "memory" }) return emptyList()
        check(!InternalStateStore(context).requireRecipient(role, chat)) { "梦境素材只能取自本助手私域" }
        return DreamMaterialCatalog(context, role).sample(setOf("memory"), random, used)
    }

    private fun visible(row: JSONObject, role: String, chat: String) =
        row.optString("owner") == role && row.optString("source_chat") == chat &&
            row.optString("local_chat") in setOf("", chat)

    fun recent(store: CompanionStore, role: String, chat: String): List<JSONObject> =
        store.dreamArchivePage(role, 0).filter {
            visible(it, role, chat) && (it.optInt("next_step") > 0 || it.optString("storage_kind") == "dream")
        }.sortedByDescending { it.optLong("at") }

    fun recentThemes(recent: List<JSONObject>): Set<String> = recent.take(3).flatMap { row ->
        val themes = row.optJSONObject("design")?.optJSONArray("themes") ?: return@flatMap emptyList()
        (0 until themes.length()).map { themes.getString(it) }
    }.toSet()

    private fun usedBySequel(row: JSONObject, recent: List<JSONObject>, now: Long) =
        recent.withIndex().any { (index, other) ->
            val link = other.optJSONObject("cross_night") ?: return@any false
            link.optString("kind") == row.getString("storage_kind") && link.optString("id") == row.getString("id") &&
                link.optInt("version") == row.getInt("version") && (index == 0 || DreamShelf.archived(other, now) ||
                other.optJSONObject("dream_review")?.optString("recurrence") in setOf("pause", "release"))
        }

    /** Take a single draw across eligible dreams. More saved dreams must not
     * eventually make a cross-night continuation certain. */
    private fun priorDream(context: Context, role: String, chat: String, session: String, now: Long,
                           recent: List<JSONObject>, active: List<JSONObject>, data: JSONObject, random: Random): JSONObject? {
        val links = active.flatMap { it.optJSONArray("origins").objects() }.flatMap { ref ->
            if (ref.optString("kind") != "dream_understanding") listOf(ref) else {
                val interpretation = CategoryEvents.row(data, "dream_understanding", ref.getString("id"))
                if (interpretation != null && visible(interpretation, role, chat) &&
                    interpretation.getInt("version") == ref.getInt("version"))
                    interpretation.optJSONArray("origins").objects() else emptyList()
            }
        }.filter { it.optString("owner") == role && it.optString("kind") in setOf("dream", "dream_process") }
            .map { it.getString("kind") to it.getString("id") }.distinct().take(8)
        val linked = links.mapNotNull { (kind, id) -> CategoryEvents.row(data, kind, id) }
        val candidates = (recent + linked).distinctBy { it.getString("storage_kind") to it.getString("id") }
            .mapNotNull { row ->
                val kind = row.getString("storage_kind")
                val id = row.getString("id")
                val related = (kind to id) in links
                val mode = DreamInspiration.eligible(row, role, chat, session, now, related) ?: return@mapNotNull null
                // A sequel just used this revision, or the sequel itself was put
                // aside. An explicit new review can make the original eligible again.
                if (usedBySequel(row, recent, now)) return@mapNotNull null
                Triple(row, mode, related)
            }
        val chosen = candidates.filter { it.second != "auto" }.ifEmpty { candidates }.randomOrNull(random) ?: return null
        val row = chosen.first
        val mode = DreamInspiration.recurrence(row, role, chat, session, now, chosen.third, random) ?: return null
        val archive = DreamArchive(context)
        val count = if (row.getString("storage_kind") == "dream") 1 else archive.completedEnd(role, row)
        val start = if (mode == "continue") maxOf(0, count - 2) else random.nextInt(count)
        val text = archive.segments(role, row, start, if (mode == "continue") 2 else 1).joinToString("\n") {
            it.text.takeLast(180).dropWhile(Char::isLowSurrogate)
        }
        if (text.isBlank()) return null
        return JSONObject().put("kind", "prior_dream").put("excerpt", true)
            .put("text", (if (mode == "continue") "接续已发生的结尾。\n" else "重遇梦中意象。\n") + text)
            .put("locator", requireNotNull(SubjectOrigins.record(row)).put("mode", mode))
    }

    /** Only previous environment summaries of completed scenes, never an
     * unfinished script, a private response, or the ledger's proposed next step. */
    private fun avoid(store: CompanionStore, role: String, recent: List<JSONObject>, now: Long): JSONObject? {
        val examples = recent.filter { it.optString("storage_kind") == "dream_process" && !usedBySequel(it, recent, now) &&
            !DreamShelf.archived(it, now) && it.optJSONObject("dream_review")?.optString("recurrence") !in setOf("pause", "release")
        }.take(2).mapNotNull { row ->
            val last = (row.getInt("next_step") - 1) / 2 * 2
            setOf(0, last).mapNotNull { step ->
                store.activityRead(role, "dream_step", "${row.getString("id")}:$step")
                    ?.takeIf { it.optString("actor") == "environment" && it.optString("status") == "completed" }
                    ?.optJSONObject("continuity")?.optString("happened")?.take(56)?.dropLastWhile(Char::isHighSurrogate)
                    ?.takeIf(String::isNotBlank)
            }.joinToString(" → ").takeIf(String::isNotBlank)
        }
        if (examples.isEmpty()) return null
        return JSONObject().put("kind", "avoid").put("text", examples.joinToString("\n")).put("excerpt", true)
    }

    suspend fun snapshot(context: Context, role: String, chat: String, data: JSONObject, sleep: JSONObject,
                         design: JSONObject, recent: List<JSONObject>, redraw: Boolean, now: Long, random: Random): JSONObject {
        val store = CompanionStore(context)
        val inner = JSONArray()
        val automatic = !design.has("anchor")
        if (automatic && !redraw) {
            val trigger = sleep.optJSONObject("dream_stimulus")?.takeIf {
                sleep.optString("dream_trigger") == DreamTrigger.STIMULUS.name && visible(it, role, chat)
            }
            if (trigger != null) inner.put(DreamInspiration.stimulus(trigger)
                .put("locator", JSONObject().put("kind", "episode").put("owner", role)
                    .put("id", trigger.getString("id")).put("version", trigger.getInt("version"))))
            val cursor = data.optLong("material_query_cursor")
            val episodes = SubjectRecall.selected(data, "episode", "", chat, cursor).filter { visible(it, role, chat) }
            val cues = SubjectConcerns.cues(JSONArray(episodes))
            val feelings = episodes.filter { it.getString("id") in cues }
            val concerns = SubjectConcerns.selected(data) { remaining ->
                store.withThoughts(role) { archive ->
                    archive.recentCandidates(SubjectConcerns.INDEX, "short_term:rotating", chat, "", now, cursor, remaining, cues)
                }
            }.filter { visible(it, role, chat) && it.getJSONObject("content").getJSONObject("attention").getString("horizon") == "short_term" }
            priorDream(context, role, chat, sleep.getString("session_id"), now, recent, feelings + concerns, data, random)?.let(inner::put)
            if (random.nextBoolean()) concerns.randomOrNull(random)?.let { row ->
                val content = row.getJSONObject("content")
                val text = when {
                    content.getJSONObject("attention").optString("waiting").isNotBlank() -> "有件事在等一个条件。"
                    content.optString("status") in setOf("uncertain", "considering") -> "一件挂心的事还没想明白。"
                    row.getString("storage_kind") == "direction" -> "有一个还想继续的方向。"
                    else -> "一段经历仍让人挂心。"
                }
                inner.put(JSONObject().put("kind", "concern").put("text", text).put("locator", SubjectOrigins.record(row)))
            }
            if (random.nextBoolean()) feelings.filter { it.getString("id") != trigger?.optString("id") }.randomOrNull(random)?.let { row ->
                val feeling = JSONObject().put("category_family", row.opt("category_family"))
                val content = row.getJSONObject("content")
                for (field in listOf("category_ref", "status")) feeling.put(field, content.opt(field))
                inner.put(DreamInspiration.stimulus(feeling, strong = false).put("locator", SubjectOrigins.record(row)))
            }
        }
        val used = if (automatic) recent.take(3).flatMap { row ->
            row.optJSONObject("ingredients")?.optJSONArray("materials").objects() +
                row.optJSONObject("design")?.optJSONObject("anchor")?.optJSONArray("selected").objects()
        }.filter { it.optString("kind") == "memory" }.map { it.optString("record_id") }.toSet() else emptySet()
        val imagine = automatic && inner.length() == 0 && recent.isNotEmpty() && random.nextInt(4) == 0
        val drawn = if (imagine) emptyList() else opening(context, role, chat, design, random, used)
        if (automatic && inner.objects().none { it.optString("kind") == "prior_dream" })
            avoid(store, role, recent, now)?.let(inner::put)
        return JSONObject().put("materials", JSONArray(drawn)).put("inner_state", inner)
    }
}
