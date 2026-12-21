package com.ai.assistance.operit.core.companion

import org.json.JSONArray
import org.json.JSONObject

/** A specific situation belongs to one existing experience. Only explicit classifications
 * of verified occurrences count. The bounded examples are locators, not a second journal. */
internal object ExperienceSituation {
    private val bearings = setOf("similar", "contrast", "other", "duplicate")
    private val counted = setOf("similar", "contrast")
    private const val KEY = "situation_summary"

    // Another device may have received only the current version. The bounded examples
    // are still evidence of these particular occurrences, never of an omitted one.
    fun example(content: JSONObject, eventId: String): JSONObject? {
        val summary = content.optJSONObject(KEY) ?: return null
        for (key in counted) {
            val rows = summary.optJSONArray(key + "_examples") ?: continue
            for (i in 0 until rows.length()) {
                val row = rows.getJSONObject(i)
                if (row.getString("event_id") == eventId) return row
            }
        }
        return null
    }

    fun apply(data: JSONObject, old: JSONObject?, action: JSONObject, content: JSONObject) {
        val prior = old?.optJSONObject("content")
        val change = action.optJSONObject("development")
        val previous = prior?.optJSONObject(KEY)
        if (previous == null && !action.has("situation") && !action.has("expectation") &&
            !action.has("cues") && change?.has("bearing") != true) return

        SubjectContracts.expect(action.getString("kind") == "experience", "situation",
            "EXPERIENCE_REQUIRED", "具体情境与预期写到experience；方向用related关联。")
        val summary = previous?.let { JSONObject(it.toString()) } ?: JSONObject()
            .put("similar", 0).put("contrast", 0)
        if (action.has("situation")) {
            val scope = SubjectContracts.text(action, "situation", 200)
            SubjectContracts.expect(previous == null || previous.getString("situation") == scope,
                "situation", "SITUATION_CHANGED", "同一记录沿用原情境，可省略situation。不同情境另建经历并关联原记录。")
            summary.put("situation", scope)
        }
        SubjectContracts.expect(summary.has("situation"), "situation", "SITUATION_REQUIRED",
            "首次提供situation，写清谁在什么情况下做了什么。不能直接使用整个人的经历总次数。")
        val version = (old?.getInt("version") ?: 0) + 1
        val kind = change?.optString("kind")
        if (change != null && change.has("bearing")) {
            val bearing = SubjectContracts.choice(change, "bearing", bearings, "development.bearing")
            SubjectContracts.expect(kind == "correction" || kind == "occurrence" && bearing != "duplicate",
                "development.bearing", "CLASSIFY_OCCURRENCE", "仅独立发生可分类，错归或重复用correction加原event_id。想起或担心不算发生。")
            SubjectContracts.expect(content.optString("reality") == "SOURCE_BOUND_INTERPRETATION",
                "development.bearing", "PRIVATE_IS_NOT_OCCURRENCE", "不能用梦境、模拟或想象修改现实次数。")
            val event = change.getString("event_id")
            val previousEvent = if (kind == "correction") {
                val archive = requireNotNull((data as? InternalStateDocument)?.history)
                val found = archive.experienceClassification(action.getString("id"), event)
                SubjectContracts.expect(found != null, "development.event_id", "OCCURRENCE_NOT_FOUND",
                    "修正须先核对本经历已记录的真实事件ID，找不到时保留不确定，不能新增次数。")
                requireNotNull(found)
            } else null
            // A correction can target an event outside the examples. Consult its last
            // classification, not the original one, so repeated corrections remain exact.
            val before = previousEvent?.optString("bearing")
            if (before != null && before in counted) {
                val key = before
                require(summary.getInt(key) > 0) { "情境次数与历史不一致，先核对原经历版本" }
                summary.put(key, summary.getInt(key) - 1)
            }
            if (bearing in counted) summary.put(bearing, Math.addExact(summary.getInt(bearing), 1))
            if (before == "duplicate" || bearing == "duplicate") {
                val adjust = (if (before == "duplicate") 1 else 0) - (if (bearing == "duplicate") 1 else 0)
                val total = Math.addExact(content.getInt("recorded_occurrences"), adjust)
                require(total >= 0) { "不能重复撤销同一经历" }
                content.put("recorded_occurrences", total)
            }
            val point = JSONObject().put("event_id", event).put("bearing", bearing).put("version", version)
                .put("observation", change.getString("observation").take(140))
            val fingerprint = if (previousEvent == null) content.getString("event_fingerprint")
                else previousEvent.optString("event_fingerprint")
            if (fingerprint.isNotEmpty()) point.put("event_fingerprint", fingerprint)
            if (change.has("happened_at")) point.put("happened_at", change.getLong("happened_at"))
            else if (previousEvent?.has("happened_at") == true)
                point.put("happened_at", previousEvent.getLong("happened_at"))
            content.put("situation_change", point)
            for (key in counted) {
                val rows = summary.optJSONArray(key + "_examples") ?: JSONArray()
                val examples = (0 until rows.length()).map { rows.getJSONObject(it) }
                    .filterNot { it.getString("event_id") == event }.toMutableList()
                if (bearing == key) examples.add(point)
                // Undated material can support an impression, never chronological claims.
                val dated = examples.filter { it.has("happened_at") }.sortedByDescending { it.getLong("happened_at") }
                val unknown = examples.filterNot { it.has("happened_at") }.takeLast(3)
                summary.put(key + "_examples", JSONArray(dated.take(3) + unknown))
            }
        }
        if (kind == "repair" || kind == "correction" || kind == "explanation") {
            summary.put("last_review", JSONObject().put("kind", kind).put("version", version)
                .put("observation", requireNotNull(change).getString("observation").take(140)))
        }
        if (action.has("expectation")) {
            val next = SubjectContracts.text(action, "expectation", 600, empty = true)
            if (next.isBlank()) summary.remove("expectation")
            else summary.put("expectation", next)
            summary.put("expectation_version", version).remove("review_needed")
        } else if (summary.has("expectation") && (kind in setOf("correction", "repair", "explanation") ||
                change?.optString("bearing") == "contrast")) {
            summary.put("review_needed", true)
        }
        // The existing local index searches this summary. Cues have no independent
        // lifetime, emotion, or authority to classify a new event.
        val confirmed = counted.any { summary.getInt(it) > 0 }
        if (!confirmed) summary.remove("cues")
        if (action.has("cues")) {
            val cues = SubjectContracts.strings(SubjectContracts.array(action, "cues"), 6, "cues")
            SubjectContracts.expect(cues.all { it.length <= 32 }, "cues", "TEXT_LENGTH", "每个情境线索最多32字符。")
            SubjectContracts.expect(cues.isEmpty() || confirmed && kind != "uncertain" &&
                content.optString("reality") == "SOURCE_BOUND_INTERPRETATION", "cues", "CONFIRMED_SITUATION_REQUIRED",
                "先核实具体情境中的同类或反例。称呼、猜测或梦不能单独建立线索。")
            if (cues.isEmpty()) summary.remove("cues") else summary.put("cues", JSONArray(cues))
        }
        // Store one validated host view. Never re-accept a model-supplied count or old digest.
        content.remove("situation")
        content.remove("expectation")
        content.remove("cues")
        content.put(KEY, summary)
    }

    fun brief(content: JSONObject): String {
        val summary = content.optJSONObject(KEY) ?: return ""
        return buildString {
            append("情境 ").append(summary.getString("situation").take(100))
            append("；已归类同类 ").append(summary.getInt("similar")).append(" 次，反例 ")
                .append(summary.getInt("contrast")).append(" 次。")
            summary.optJSONArray("cues")?.let {
                append("线索仅供联想，须核对语境 ").append(it.join("、")).append("。")
            }
            if (summary.has("expectation")) {
                append(if (summary.optBoolean("review_needed")) "旧预期待复核" else "可能的预期")
                append("（非事实）").append(summary.getString("expectation").take(120))
            }
            summary.optJSONObject("last_review")?.let { append("；复看 v").append(it.getInt("version"))
                .append(" ").append(it.getString("observation").take(65)) }
            for (key in counted) {
                val items = summary.optJSONArray(key + "_examples") ?: continue
                for (i in 0 until minOf(items.length(), if (key == "similar") 3 else 1)) {
                    val p = items.getJSONObject(i)
                    append("\n").append(if (key == "similar") "同类" else "反例")
                    append(" v").append(p.getInt("version")).append(" ")
                    append(p.opt("happened_at") ?: "时间未明").append(" ").append(p.getString("observation").take(60))
                }
            }
        }
    }

    const val instructions = "用operation=life.experience、details={situation:true}取情境表。回忆或不做分类时省略bearing。experience可填situation（首次写明具体对象、情境及行为，最多200字符，以后沿用），expectation（可能的预期，最多600字符，空串撤销，省略保留）。每个情境用稳定的经历ID，用related联系人物。development.bearing可为similar同类、contrast反例、other无关；仅在有原始依据的occurrence或更正原event_id的correction中提供。误记为两次时用correction和duplicate撤销多计的一次。再次谈起、回避、梦、担心和猜测均不算发生。仅凭同词、同人或相同心情不能认定同类。situation_summary只统计明确分类，例子按有据的发生时间或时间未明展示，缺失时查category_versions和原文。解释、履约、道歉、反例都可以修正预期，review_needed表示须重看旧判断。预期可影响后续选择，不能替对方断言动机。"
}
