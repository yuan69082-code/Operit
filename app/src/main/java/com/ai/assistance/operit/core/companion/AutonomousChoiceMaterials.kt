package com.ai.assistance.operit.core.companion

import android.content.Context
import com.ai.assistance.operit.core.tasks.TaskRecords
import org.json.JSONObject

/** One optional look at a changed item during an existing opportunity. No new timers,
 * task writes or psychological state. Offer history lives on the original activity. */
internal object AutonomousChoiceMaterials {
    const val REASON = "AUTONOMOUS_CHOICE"
    private enum class Kind { RESULT, CONTINUE, DISCOVER }
    private class Candidate(val kind: Kind, val row: JSONObject, val text: String, val at: Long,
                            val eligible: () -> Boolean = { true }) {
        // Progress and an actual new result can re-enter. Being shown, rescored or
        // moved to a different page cannot make the same fact new.
        val key by lazy(LazyThreadSafetyMode.NONE) { kind.name + ":" + InnerStructure.hash(row.getString("id") + ":" + text) }
    }

    class Opportunity(val goal: String?) {
        private data class Prepared(val frame: String, val id: String, val key: String)
        @Volatile private var proposed: Prepared? = null
        @Volatile var shown: String? = null
            private set
        fun propose(frame: String, id: String, key: String) { proposed = Prepared(frame, id, key) }
        fun delivered(frame: InternalStateFrame) {
            val proposal = proposed?.takeIf { it.frame == frame.id } ?: return
            if (frame.materialDecisions.any { raw -> raw.contains(REASON) && JSONObject(raw).let {
                    it.optBoolean("selected") && it.optString("selection_reason") == REASON && it.optString("id") == proposal.id
                } }) shown = proposal.key
        }
    }

    /** A clock reservation for idle time is dispatched as free:..., not idle:....
     * A named exploration can only retrieve its own subject. Paused/resumed work
     * uses its existing checkpoint, never a new invitation. */
    fun opportunity(trigger: String, slot: JSONObject?, purpose: String?, resume: Boolean,
                    occupiedByOther: Boolean, now: Long): Opportunity? {
        if (resume || occupiedByOther) return null
        if (slot != null) {
            if (!trigger.startsWith("free:") || !trigger.endsWith(":start") ||
                now !in slot.getLong("start") until slot.getLong("end") ||
                slot.optString("status") !in setOf("planned", "working")) return null
            if (slot.optString("activity") == "wander") return Opportunity(null)
            if (slot.optString("author") == "user") return null
            if (slot.optString("reservation_source") == "idle" && slot.optString("activity") == "other") {
                // A subject-specified runtime_wait has a purpose of its own.
                return Opportunity(if (slot.getString("id").startsWith("idle:")) null else slot.getString("goal"))
            }
            if (slot.optString("activity") == "explore" && slot.optString("goal").isNotBlank())
                return Opportunity(slot.getString("goal"))
            return null
        }
        return when {
            trigger.startsWith("idle:") || trigger.startsWith("daily-plan:") -> Opportunity(null)
            trigger.startsWith("explore:") && !purpose.isNullOrBlank() -> Opportunity(purpose)
            else -> null
        }
    }

    fun connect(context: Context, actor: String, chat: String, data: JSONObject, payload: JSONObject, now: Long) {
        val opportunity = ActivityNotes.current(chat)?.takeIf { it.role == actor }?.opportunity ?: return
        if (!payload.has("frame_id") || opportunity.shown != null) return
        val history = (data as InternalStateDocument).history
        val recent = history.categoryPage("activity", 0, 9, "private").mapNotNull {
            it.optString("choice_shown").takeIf(String::isNotBlank)
        }
        // Only titles from the still-active queue. Reading a title is not reading
        // the item. Ignore entries from a feed the subject has stopped following.
        val queue = if (!ExplorationStore(context).enabled(actor)) emptyList() else CompanionStore(context).withResearch(actor) { archive ->
            archive.researchPage("entry", 0, 8, state = "queue").objects("items").filter { entry ->
                val source = entry.optString("source")
                source in setOf("manual", ReadingRoom.FORUM) || archive.researchRow("source", source)?.optBoolean("enabled") == true
            }
        }
        val lookedUp = mutableMapOf<Pair<String, String>, JSONObject>()
        choose(opportunity, actor, payload, now, recent, queue) { kind, id ->
            lookedUp[kind to id] ?: CategoryEvents.row(data, kind, id)?.optJSONObject("content")
                ?.also { lookedUp[kind to id] = it }
        }
    }

    private fun JSONObject.objects(field: String): List<JSONObject> {
        val array = optJSONArray(field) ?: return emptyList()
        return (0 until array.length()).map { array.getJSONObject(it) }
    }

    fun availableTask(row: JSONObject, actor: String): Boolean =
        row.optString("status") in TaskRecords.statuses &&
            row.optString("status") !in TaskRecords.inactiveStatuses + setOf("waiting_effect", "waiting_evidence") &&
            row.optString("assignee") in setOf("", actor) && !row.optBoolean("has_decision") &&
            row.optString("needs_decision").isBlank() && row.optString("blocker").isBlank() && !row.optBoolean("blocked") &&
            row.optString("dispatch_state") !in setOf("pending", "running") &&
            row.optJSONObject("dispatch")?.optString("state") !in setOf("pending", "running")

    /** Work from the normal bounded selector, not a second history scan. Only
     * added rows are queue titles. Existing records keep IDs and evidence rights. */
    internal fun choose(opportunity: Opportunity, actor: String, payload: JSONObject, now: Long,
                        recent: List<String>, queue: List<JSONObject>,
                        current: (String, String) -> JSONObject?) {
        val available = mutableListOf<Candidate>()
        val materials = payload.objects("retrieved_materials").filter { it.optString("owner") == actor }
        val receipts = materials.filter { it.optString("type") == "actual_operation" &&
            it.optJSONObject("locator")?.optString("parent") == "private" }
            .associateBy { it.getJSONObject("locator").getString("action_id") }
        val operations = receipts.mapValues { JSONObject(it.value.getString("text")) }
        val retried = operations.values.mapNotNull { it.optJSONObject("declared")?.optString("retry_of") }
            .filter(String::isNotBlank).toSet()
        val candidates = payload.objects("candidates").filter { it.optBoolean("subject_private_material") &&
            (!it.has("owner") || it.optString("owner") == actor) }
        val captured = candidates.mapNotNull { it.optJSONObject("chat_capture")?.optString("decision_id") }
            .filter(String::isNotBlank).toSet()
        val feedback = materials.filter { it.optString("type") == "adopted_feedback" }
            .map { it to JSONObject(it.getString("text")) }
        val understood = feedback.map { it.second.getString("action_id") }.toSet()
        fun active(content: JSONObject) = content.optString("status") in setOf("active", "considering", "chosen", "uncertain") &&
            content.optLong("review_at") <= now && content.optJSONObject("attention")?.optString("waiting").isNullOrBlank()
        fun eligible(refs: List<JSONObject>): Boolean = refs.all { ref ->
            val kind = ref.optString("kind")
            if (kind !in setOf("experience", "decision", "direction")) return@all true
            val c = current(kind, ref.getString("id")) ?: return@all false
            active(c)
        }
        for ((row, text) in feedback) {
            val action = text.getString("action_id")
            if (action in retried) continue
            val declaration = operations[action]?.optJSONObject("declared")
            available += Candidate(Kind.RESULT, row, text.optString("meaning"), row.optLong("at")) {
                eligible(text.objects("historical_intention_refs")) && eligible(declaration?.objects("intention_refs").orEmpty())
            }
        }
        for ((id, row) in receipts) {
            val text = operations.getValue(id)
            val declaration = text.optJSONObject("declared") ?: continue
            val refs = declaration.objects("intention_refs")
            if (id in retried || id in understood ||
                (refs.isEmpty() && declaration.optString("decision").isBlank() && !declaration.has("retry_of"))) continue
            available += Candidate(Kind.RESULT, row, declaration.optString("decision") + " " +
                text.optString("result_excerpt").take(240), row.optLong("at")) { eligible(refs) }
        }
        for (row in materials) {
            val text = row.optString("text")
            if (text.isBlank()) continue
            when (row.optString("type")) {
                "subject_direction", "subject_experience" -> {
                    if (row.optString("selection_reason") in setOf("STANDING_CONCERN", "CONCERN_LINK")) continue
                    val ref = row.getJSONObject("locator")
                    available += Candidate(Kind.CONTINUE, row, text, row.optLong("at")) {
                        val content = current(ref.getString("kind"), ref.getString("id"))
                        content != null && active(content) && (ref.getString("kind") == "direction" ||
                            content.has("review_at") || content.optString("status") in setOf("considering", "uncertain"))
                    }
                }
                "adopted_decision" -> {
                    val decision = JSONObject(text)
                    if (decision.optString("id") !in captured && decision.optString("status") in setOf("considering", "chosen"))
                        available += Candidate(Kind.CONTINUE, row, decision.optString("meaning"), row.optLong("at")) {
                            eligible(decision.objects("historical_intention_refs"))
                        }
                }
                "saved_study_note", "saved_study_reply", "saved_chat_excerpt" -> if (row.optLong("at") in (now - 3 * 86_400_000L)..now)
                    available += Candidate(Kind.DISCOVER, row, text, row.optLong("at"))
            }
        }
        payload.objects("thoughts").filter {
            it.optString("owner") == actor && it.optString("state") == "sink" && it.optLong("surface_at") <= now
        }.forEach { row ->
            available += Candidate(Kind.CONTINUE, row, row.optString("text"), row.optLong("updated"))
        }
        for (row in candidates) {
            if (!row.optBoolean("available")) continue
            when (row.optString("action")) {
                "todo" -> {
                    if (!availableTask(row, actor)) continue
                    val linked = row.optJSONObject("chat_capture")?.optString("decision_id")
                    available += Candidate(Kind.CONTINUE, row, listOf("title", "goal", "next", "conclusion", "latest_note")
                        .joinToString(" ") { row.optString(it) }, row.optLong("updated")) {
                        linked.isNullOrBlank() || current("decision", linked)?.optString("status") == "chosen"
                    }
                }
                "explore" -> if (row.optBoolean("enabled"))
                    available += Candidate(if (row.optString("progress").isBlank()) Kind.DISCOVER else Kind.CONTINUE,
                        row, row.optString("title") + " " + row.optString("progress"), row.optLong("progress_at"))
            }
        }
        for (entry in queue) {
            if (entry.optString("owner") != actor || entry.optString("state") != "queued" || entry.optLong("expires") <= now) continue
            val id = entry.getString("id")
            val title = entry.optString("title").take(160)
            if (title.isBlank()) continue
            val row = JSONObject().put("id", "material:reading-title:$id").put("owner", actor)
                .put("author", JSONObject.NULL).put("type", "title_index_only").put("status", "retrieved")
                .put("subject_private_material", true).put("not_new_occurrence", true).put("body_read", false)
                .put("at", entry.optLong("added")).put("text", title)
                .put("locator", JSONObject().put("tool", "companion_reading get").put("from", "reading").put("id", id))
            available += Candidate(Kind.DISCOVER, row, title, row.optLong("at"))
        }

        val kinds = Kind.values()
        val start = (kinds.indexOfFirst { it.name == recent.firstOrNull()?.substringBefore(':') } + 1) % kinds.size
        val terms = opportunity.goal?.let { InnerMaterialSelection.terms(it) }
        // Only check the live status of candidates that could actually be offered.
        val selected = available.asSequence()
            .filter { terms == null || InnerMaterialSelection.terms(it.text).any(terms::contains) }
            .sortedWith(compareBy<Candidate> { (it.kind.ordinal + kinds.size - start) % kinds.size }
                .thenByDescending { it.at })
            .firstOrNull { it.key !in recent && it.eligible() } ?: return
        val row = selected.row
        if (row.optString("type") == "title_index_only") payload.getJSONArray("retrieved_materials").put(row)
        if (row.optString("type") == "adopted_feedback") {
            val action = JSONObject(row.getString("text")).getString("action_id")
            val check = JSONObject().put("tool", "companion_internal_state get section=action").put("id", action)
            receipts[action]?.let { receipt ->
                val technical = operations.getValue(action)
                check.put("version", receipt.getJSONObject("locator").getInt("version"))
                    .put("execution", technical.getString("execution"))
                technical.optJSONObject("declared")?.let { if (it.has("retry_of")) check.put("retry_of", it.getString("retry_of")) }
            }
            row.put("check_action", check)
        }
        row.put("selection_reason", REASON).put("choice_kind", selected.kind.name)
        opportunity.propose(payload.getString("frame_id"), row.getString("id"), selected.key)
    }
}
