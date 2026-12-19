package com.ai.assistance.operit.core.companion

import kotlin.random.Random
import org.json.JSONObject

/** Only closed vocabulary crosses from a waking appraisal into scenery.
 * Never echo an object name, custom category, quote or evidence snapshot. */
internal object DreamInspiration {
    fun stimulus(stimulus: JSONObject, strong: Boolean = true): JSONObject {
        val tone = when (stimulus.optString("category_ref")) {
            "foundation:emotion:joy", "foundation:emotion:delight" -> "喜悦"
            "foundation:emotion:sadness" -> "悲伤"
            "foundation:emotion:fear" -> "恐惧"
            "foundation:emotion:anger" -> "愤怒"
            "foundation:emotion:disgust" -> "排斥"
            "foundation:emotion:boredom" -> "无聊"
            "foundation:emotion:helplessness" -> "无助"
            "foundation:emotion:surprise" -> "惊讶"
            "foundation:sentiment:missing" -> "思念"
            "foundation:sentiment:attachment" -> "依恋"
            "foundation:sentiment:love", "foundation:sentiment:fondness" -> "爱意"
            else -> when (stimulus.optString("category_family")) {
                "desire" -> "愿望"
                "drive", "need" -> "需要"
                "sentiment" -> "牵挂"
                else -> "感受"
            }
        }
        val situation = when {
            stimulus.optString("status") == "unresolved" -> "一件悬而未决的事"
            stimulus.optBoolean("involves_others") -> "一件与某个对象有关的事"
            stimulus.optBoolean("has_goal") -> "一个目标"
            else -> "一件事"
        }
        val strength = if (strong) "强烈的" else ""
        return JSONObject().put("kind", if (strong) "stimulus" else "feeling").put("excerpt", true)
            .put("text", "${situation}留下了$strength$tone。")
    }

    fun preferFresh(rows: List<JSONObject>, used: Set<String>, random: Random): JSONObject? {
        val fresh = rows.filter { it.optString("record_id", it.optString("id")) !in used }
        if (fresh.isNotEmpty()) return fresh.random(random)
        // A small library can rest for a turn. Never resample in an unbounded loop.
        return if (rows.isNotEmpty() && random.nextInt(4) == 0) rows.random(random) else null
    }

    fun themes(drawn: List<String>, all: List<String>, recent: Set<String>, random: Random): List<String> {
        if (recent.isEmpty() || drawn.none { it in recent }) return drawn
        val alternatives = (all - recent - drawn.toSet()).shuffled(random).iterator()
        return drawn.map {
            if (it in recent && alternatives.hasNext() && random.nextInt(4) != 0) alternatives.next() else it
        }
    }

    /** The old process never runs again. Its current review may allow one fragment
     * to seed a new story in another sleep, within the same private conversation. */
    fun recurrence(row: JSONObject, role: String, chat: String, session: String, now: Long,
                   linked: Boolean, random: Random): String? {
        val mode = eligible(row, role, chat, session, now, linked) ?: return null
        val chances = if (mode == "auto") 1 else 2
        if (random.nextInt(4) >= chances) return null
        return if (mode == "auto") (if (random.nextBoolean()) "revisit" else "continue") else mode
    }

    fun eligible(row: JSONObject, role: String, chat: String, session: String, now: Long,
                 linked: Boolean): String? {
        if (role.isBlank() || chat.isBlank() || session.isBlank() ||
            row.optString("owner") != role || row.optString("source_chat") != chat ||
            row.optString("local_chat") !in setOf("", chat) || row.optLong("at") > now ||
            row.optString("id").isBlank() || row.optInt("version") <= 0) return null
        val prior = when (row.optString("storage_kind")) {
            "dream_process" -> row.takeIf { it.optInt("next_step") > 0 }
            "dream" -> row.optJSONObject("content")?.takeIf { it.optString("content").isNotBlank() }
            else -> null
        } ?: return null
        if (prior.optString("rest_session") in setOf("", session)) return null
        val review = row.optJSONObject("dream_review")
        val until = review?.optLong("retain_until") ?: 0L
        if (review?.optString("retention") == "archive" || until in 1..now) return null
        return when (val mode = review?.optString("recurrence", "auto") ?: "auto") {
            "revisit", "continue" -> mode
            "auto" -> if (linked) mode else null
            else -> null
        }
    }
}
