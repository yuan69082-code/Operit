package com.ai.assistance.operit.core.companion

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import com.ai.assistance.operit.core.memory.DailyMemoryCloud
import com.ai.assistance.operit.core.memory.DailyMemoryStore
import com.ai.assistance.operit.core.tasks.TaskBoard
import com.ai.assistance.operit.core.tasks.TaskRecords
import com.ai.assistance.operit.data.db.AppDatabase
import com.ai.assistance.operit.util.BugNotebook
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Two opportunities, one provenance key. No model request, execution, dispatch or wake. */
internal object DecisionCapture {
    const val collectionInstructions = "助手确实在说自己的事时，按后文核对有无改变，单独用原有事件格式，evidence只引该助手完整原句。明确尚要做的决定用commitment且tags含本人决定，尚有兴趣或疑问用self_experience且tags含本人兴趣或本人疑问。条件不清用本人待核。引用、代写、假设、玩笑、已完成或已撤销的事不要加这些标记。标记只帮助定位原文，不能指挥执行。"
    private val hints = mapOf("本人决定" to "decision", "本人兴趣" to "interest", "本人疑问" to "question", "本人待核" to "uncertain")

    fun onReply(context: Context, actor: String, chat: String, at: Long, text: String) =
        attempt(context, actor, chat) { db ->
            val group = DecisionTurn.read(db, actor, chat, at) ?: return@attempt
            if (group.message.raw != text) return@attempt
            group.markLocal(db, actor)
            apply(context, actor, group, null, null)
        }

    fun onBatch(context: Context, actor: String, batch: String, count: Int) =
        attempt(context, actor, "") { db -> applyBatch(context, actor, db, batch, count) }

    internal fun applyBatch(context: Context, actor: String, db: SupportSQLiteDatabase, batch: String, count: Int) {
        val store = DailyMemoryStore(db)
        if (!store.enabled(actor)) return
        for (index in 0 until count) {
            val draft = store.draft(actor, "$batch:$index")
            if (draft.getString("batch") != batch || draft.getString("state") != "pending") continue
            val item = draft.getJSONObject("payload")
            if (item.optJSONObject("continuation")?.optString("state") == "ended") continue
            val tags = item.getJSONArray("tags")
            val hint = (0 until tags.length()).mapNotNull { hints[tags.getString(it)] }.singleOrNull() ?: continue
            if (item.getString("kind") != (if (hint == "decision") "commitment" else "self_experience")) continue
            val points = item.getJSONArray("evidence")
            if (points.length() != 1) continue
            val point = points.getJSONObject(0)
            if (point.getString("author") !in setOf("ai","assistant")) continue
            val source = store.source(actor, point.getString("source"))
            val group = DecisionTurn.read(db, actor, source.getString("chat"), source.getLong("at")) ?: continue
            if (!group.message.verifies(source)) continue
            apply(context, actor, group, hint, point.getString("quote"))
        }
    }

    private inline fun attempt(context: Context, actor: String, chat: String, block: (SupportSQLiteDatabase) -> Unit) {
        try {
            if (!InternalStateStore(context).enabled(actor)) return
            SubjectStateBoundary.authorize(actor, com.ai.assistance.operit.data.preferences.AssistantScope.callerId())
            val db = AppDatabase.getDatabase(context).openHelper.writableDatabase
            if (DailyMemoryCloud.mayWork(db, actor)) block(db)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            BugNotebook.capture(context, "DecisionCapture", "未能核对聊天中的个人意向", role = actor, chat = chat,
                detail = e.javaClass.simpleName, guidance = "先查原话、已有待办与预约回执；只补尚未保存的决定，不重做已经完成的行动。")
        }
    }

    internal fun apply(context: Context, actor: String, group: DecisionTurn, hint: String?, exact: String?) {
        val store = CompanionStore(context)
        // Reuse an already adopted choice only when the actual sentence belongs to this
        // conversation and turn. A previous report or a matching word cannot create a task.
        val candidates = DecisionEvidence.decisionSentences(group.reply)
        val adopted = if (candidates.isEmpty()) null else store.syncLocked(SubjectStateBoundary.scope(actor, "internal-state")) {
            store.syncArchive(actor).use { it.recentPrivateDecisions() }
        }
            .firstOrNull { row ->
                row.optString("owner") == actor && row.optString("source_chat") == group.chat &&
                    row.optLong("at") >= maxOf(group.userAt, group.message.sent) &&
                    candidates.any { statement ->
                        val meaning = row.optJSONObject("content")?.optString("meaning")
                        statement.trimEnd('。', '！', '!') == meaning?.trim()?.trimEnd('。', '！', '!') &&
                            (exact == null || exact.trimEnd('。', '！', '!') == statement.trimEnd('。', '！', '!'))
                    }
            }
        val signal = if (adopted != null) {
            val content = adopted.getJSONObject("content")
            if (content.getString("status") != "chosen") return
            val original = candidates.singleOrNull {
                it.trimEnd('。', '！', '!') == content.getString("meaning").trim().trimEnd('。', '！', '!')
            } ?: return
            DecisionEvidence.signal(group.user, group.reply, group.later, "decision", original)
        } else DecisionEvidence.signal(group.user, group.reply, group.later, hint, exact)
        if (signal == null) {
            if (hint == null) DecisionEvidence.withdrawal(group.user, group.reply)?.let { topic ->
                store.withResearch(actor) { archive -> pause(archive, actor, group, topic) }
            }
            return
        }
        val part = group.parts.singleOrNull { it.visible.contains(signal.quote) } ?: return
        val source = JSONObject().put("chat", group.chat).put("at", part.at).put("variant", part.variant)
            .put("kind", signal.kind).put("quote", signal.quote).put("topic", signal.topic)
        if (adopted != null) source.put("decision_id", adopted.getString("id")).put("decision_version", adopted.getInt("version"))
        val id = UUID.nameUUIDFromBytes("assistant-chat-v1:$actor:${group.chat}:${part.at}:${part.variant}:${signal.quote.trimEnd('。', '!', '！')}".toByteArray()).toString()
        if (signal.kind != "decision") store.withThoughts(actor) { /* migrate before the shared atomic write */ }
        store.withResearch(actor) { archive ->
            val prior = archive.categoryRow("thought", id)
            // An immediate time intention can later be verified by the collector. Keep the
            // original version, retire only this untouched tentative thought, and never
            // promote a thought the assistant has already edited or put aside.
            val promote = signal.kind == "decision" && prior != null &&
                prior.optString("source") == "assistant_chat_capture" && prior.optString("interest_kind") == "uncertain" &&
                prior.optString("state") == "sink" && prior.optInt("version") == 1
            if (!promote && (prior != null || archive.researchRow("meta", "capture:$id") != null)) return@withResearch
            if (archive.researchRow("task", id) != null || archive.coversIntention(signal.topic, signal.kind != "decision"))
                return@withResearch
            // Tool receipts can be ambiguous or the saved title can be shorter than the original.
            // Only consider an operation on the same subject; other actions in the turn are independent.
            if (overlapsAction(archive, group, signal.topic)) return@withResearch
            archive.activityTransaction {
                if (signal.kind == "decision") {
                    val row = TaskRecords.save(JSONArray(), actor, null, DecisionEvidence.patch(actor, signal, source),
                        setOf(actor), part.at, incrementalHistory = true)
                    archive.researchWrite("task", row.put("id", id).put("chat_capture", source))
                    if (promote) archive.activityWrite("thought", id, "drop") { old ->
                        requireNotNull(old).put("state", "drop").put("parent", "drop")
                            .put("updated", System.currentTimeMillis()).put("superseded_by_task", id)
                            .apply { remove("surface_at") }
                    }
                } else {
                    val label = when (signal.kind) { "interest" -> "兴趣"; "question" -> "疑问"; else -> "待核实的意向" }
                    archive.activityWrite("thought", id, "sink") {
                        JSONObject().put("id",id).put("owner",actor).put("state","sink").put("parent","sink")
                            .put("storage_kind","thought").put("source","assistant_chat_capture").put("chat_capture",source)
                            .put("text","聊天里的${label}（未确认任务）· ${signal.quote}").put("interest_kind",signal.kind)
                            .put("created", part.at).put("updated", part.at)
                            .put("surface_at", if (hint == null) part.at else part.at + ThoughtPool.DEFAULT_SINK_MINUTES * 60_000L)
                    }
                }
                // A dismissed/deleted capture must not reappear when the delayed collector finishes.
                if (!promote) archive.researchWrite("meta", JSONObject().put("id", "capture:$id").put("owner", actor).put("at", part.at))
            }
            if (signal.kind == "decision") TaskBoard.revision.update { it + 1 }
        }
    }

    private fun overlapsAction(archive: InternalStateArchive, group: DecisionTurn, topic: String): Boolean {
        val terms = InnerMaterialSelection.terms(topic)
        return archive.actionPage("private", 0).any { row ->
            if (row.optString("source_chat") != group.chat || row.optLong("at") < group.userAt ||
                row.optJSONObject("request")?.optString("tool") !in setOf("companion_todo","companion_explore","companion_life","companion_schedule")) return@any false
            val operation = archive.find("action_history", row.getString("id")) ?: return@any false
            val args = operation.getJSONObject("request").getJSONArray("parameters")
            val parameters = (0 until args.length()).associate { args.getJSONObject(it).let { p -> p.getString("name") to p.getString("value") } }
            if (parameters["action"] !in setOf("save","schedule","set","free_plan","thought","submit")) return@any false
            val wording = parameters.filterKeys { it in setOf("title","purpose","content","detail","details","goal") }.values.joinToString(" ")
            val common = InnerMaterialSelection.terms(wording).intersect(terms)
            wording.contains(topic, true) || common.size >= 2 && common.size * 2 >= terms.size
        }
    }

    /** Only pause an untouched system capture of this exact matter, never a user-created or
     * edited task, and never interfere with a dispatch. Ambiguous changes stay for review. */
    private fun pause(archive: InternalStateArchive, actor: String, group: DecisionTurn, topic: String) {
        val rows = archive.researchPage("task", 0, limit = 2, query = topic)
        if (rows.getLong("total") != 1L) return
        val row = rows.getJSONArray("items").getJSONObject(0)
        val source = row.optJSONObject("chat_capture") ?: return
        if (source.optString("topic") != topic || row.getInt("version") != 1 || row.getString("author") != actor ||
            row.has("dispatch") || row.getString("status") != "open" || source.getString("chat") != group.chat ||
            source.getLong("at") >= group.message.at) return
        val patch = JSONObject().put("status","paused").put("expected_version",1).put("conclusion",
            "后来明确改口（${group.message.at}）· ${group.reply.take(240)}")
        val saved = TaskRecords.save(JSONArray().put(row), actor, row.getString("id"), patch,
            setOf(actor), group.message.at, incrementalHistory = true)
        archive.researchWrite("task", saved)
        TaskBoard.revision.update { it + 1 }
    }
}
