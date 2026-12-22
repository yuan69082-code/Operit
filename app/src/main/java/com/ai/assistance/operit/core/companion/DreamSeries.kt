package com.ai.assistance.operit.core.companion

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import kotlin.random.Random

/** One cursor per sleep, stored alongside existing life_run receipts. No timer survives the sleep. */
internal class DreamSeries(private val context: Context) {
    private val store = CompanionStore(context)
    data class Question(val session: String, val number: Int, val version: Int, val askedAt: Long)
    private fun key(session: String) = "dream-series:$session"
    fun read(role: String, session: String) = store.activityRead(role, "life_run", key(session))

    fun latest(role: String, session: String) = processId(session, number(read(role, session)))

    fun reserve(role: String, chat: String, rest: JSONObject, process: JSONObject, state: JSONObject?, now: Long): SubjectLife.Work? {
        // Older completed dreams recorded their finish time on the existing run receipt.
        if (process.optString("status") == "completed" && !process.has("stopped_at")) {
            val finished = store.activityRead(role, "life_run", process.getString("id"))?.optLong("finished_at") ?: return null
            process.put("stopped_at", finished)
        }
        if (!canAsk(rest, process, state, now)) return null
        val session = rest.getString("session_id")
        val question = Question(session, number(state), process.getInt("version"), now)
        var claimed = false
        // Reserve before calling the model. A restart cannot send duplicate invitations.
        store.activityWrite(role, "life_run", key(session), "dream_series") { old ->
            val row = old ?: JSONObject().put("id", key(session)).put("owner", role)
                .put("parent", "dream_series").put("at", now).put("number", 1)
            if (number(row) == question.number && canAsk(rest, process, row, now)) {
                row.put("asked_at", now).put("ask_after", now + INTERVAL)
                claimed = true
            }
            row
        }
        if (!claimed) return null
        return SubjectLife.Work(role, chat, "dream-question:$session:$now", "", dream = true, question = question)
    }

    fun current(role: String, q: Question, now: Long): JSONObject? {
        val life = SubjectLife(context)
        val rest = life.rest(role)?.getJSONObject("content") ?: return null
        if (!hasTime(rest, now) || life.dreamStopReason(role, q.session, now) != null) return null
        val process = store.activityRead(role, "dream_process", processId(q.session, q.number)) ?: return null
        if (process.optInt("version") != q.version || !DreamContinuation.sameSleep(process, rest)) return null
        val state = read(role, q.session) ?: return null
        return process.takeIf { matches(state, q) }
    }

    private fun matches(state: JSONObject, q: Question) = number(state) == q.number &&
        !state.optBoolean("declined") && state.optLong("asked_at") == q.askedAt

    fun answer(role: String, q: Question, answer: String, now: Long) {
        val process = current(role, q, now) ?: return
        val mayContinue = DreamArchive(context).completedEnd(role, process) > 0
        store.activityWrite(role, "life_run", key(q.session), "dream_series") { old ->
            val row = requireNotNull(old)
            if (!matches(row, q)) return@activityWrite row
            row.remove("asked_at")
            row.put("ask_after", now + INTERVAL)
            when (answer.trim().uppercase()) {
                "STOP" -> row.put("declined", true)
                "NEW" -> row.put("number", q.number + 1).put("choice", "new")
                "CONTINUE" -> if (mayContinue) row.put("number", q.number + 1).put("choice", "continue")
            }
            row
        }
    }

    /** Only the last lived exchange travels to the next scene. Never pass an unused preset or raw response. */
    fun ending(role: String, prior: JSONObject): JSONArray {
        val archive = DreamArchive(context)
        val count = archive.completedEnd(role, prior)
        return JSONArray(archive.segments(role, prior, maxOf(0, count - 2), 2).map {
            val start = (it.text.length - 900).coerceAtLeast(0)
            val offset = if (start > 0 && it.text[start].isLowSurrogate()) start + 1 else start
            JSONObject().put("actor", it.actor).put("text", it.text.substring(offset))
        })
    }

    companion object {
        const val INTERVAL = 600_000L
        const val QUESTION_TIMEOUT = 120_000L
        fun processId(session: String, number: Int) = if (number == 1) "dream:$session" else "dream:$session:part$number"
        fun number(state: JSONObject?) = state?.optInt("number", 1) ?: 1

        fun hasTime(rest: JSONObject, now: Long) = rest.optString("state") == "resting" &&
            rest.optString("mode") == "sleep" && rest.optLong("until") - now > INTERVAL

        fun canAsk(rest: JSONObject, process: JSONObject, state: JSONObject?, now: Long): Boolean {
            if (state?.optBoolean("replica_only") == true || !hasTime(rest, now) || !DreamContinuation.sameSleep(process, rest) ||
                state?.optBoolean("declined") == true || process.optString("end_reason") in DreamResponse.awakenings ||
                process.optString("status") !in DreamContinuation.paused + "completed" ||
                DreamContinuation.hasRetry(process)) return false
            val stopped = process.optLong("stopped_at")
            return stopped > 0 && now - stopped >= INTERVAL && now >= (state?.optLong("ask_after") ?: 0)
        }

        fun plan(state: JSONObject, session: String) = JSONObject().put("steps", 6).put("theme_mode", "random")
            .put("episode", number(state)).apply {
                if (state.getString("choice") == "continue") put("continue_from", processId(session, number(state) - 1))
            }

        fun continuationDesign(previous: JSONObject, random: Random): JSONObject {
            // Keep the setting and tone, but never restart an old turn-by-turn script.
            val design = DreamDesign.draw(JSONObject().put("theme_mode", "single"), random)
            for (field in listOf("themes", "theme_mode", "intensity", "basis")) {
                if (previous.has(field)) design.put(field, previous.get(field))
            }
            return design.put("continuation", true)
        }
    }
}
