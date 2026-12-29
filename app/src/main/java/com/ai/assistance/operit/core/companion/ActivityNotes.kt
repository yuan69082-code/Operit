package com.ai.assistance.operit.core.companion

import android.content.Context
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.data.model.ChatMessageDisplayMode
import com.ai.assistance.operit.data.model.ToolResult
import com.ai.assistance.operit.util.takeCodePoints
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/** Explicit display notes and objective receipts. Old private companion_note is never imported. */
internal object ActivityNotes {
    val kinds = setOf("activity", "activity_part", "waking_note")
    data class Ref(val role: String, val chat: String, val id: String) {
        internal val released = kotlinx.coroutines.CompletableDeferred<Unit>()
        internal var ownerCompletion: kotlinx.coroutines.DisposableHandle? = null
        @Volatile internal var opportunity: AutonomousChoiceMaterials.Opportunity? = null

        // Stream snapshots may precede a final update. Remember only rows inserted by
        // this lease, including background upserts. A historical edit has no such claim.
        private val inserted = ConcurrentHashMap<Long, Long>()
        fun insertedMessage(rowId: Long, message: ChatMessage) {
            if (message.isPublicAssistant()) inserted[rowId] = message.timestamp
        }

        fun ownsMessage(rowId: Long, timestamp: Long, contact: () -> JSONObject?): Boolean {
            if (inserted[rowId] == timestamp) return true
            // A resumed activity or explicit wake can already have a durable contact.
            val saved = contact() ?: return false
            return saved.optString("owner") == role && saved.optString("activity_id") == id &&
                saved.optString("parent") == id && saved.optString("source_chat") == chat &&
                saved.optString("chat") == chat && saved.optLong("timestamp") == timestamp &&
                if (saved.has("message_id")) saved.optLong("message_id") == rowId else rowId < 0
        }
    }
    private val active = ConcurrentHashMap<String, Ref>()
    fun current(chat: String?): Ref? = chat?.let { active[it] }
    suspend fun awaitAvailable(chat: String) {
        while (true) { (current(chat) ?: return).released.await() }
    }
    /** Reuse the durable original trigger on resume. Dispatch instructions are not the
     * research question; this read creates no event and grants no adoption rights. */
    fun selectionInput(context: Context, role: String, chat: String): String? {
        val ref = current(chat)?.takeIf { it.role == role } ?: return null
        return CompanionStore(context).activityRead(role, "activity", ref.id)?.optString("source")
            ?.takeIf { it.isNotBlank() }
    }
    fun release(ref: Ref) {
        // A retried trigger can have the same data as its predecessor. Only the actual
        // owner may release the lease, including from a cancelled turn's late finally.
        active.computeIfPresent(ref.chat) { _, current -> if (current === ref) null else current }
        ref.ownerCompletion?.dispose()
        ref.released.complete(Unit)
    }

    internal suspend fun acquire(ref: Ref, persist: suspend () -> Unit): Ref {
        currentCoroutineContext().ensureActive()
        check(active.putIfAbsent(ref.chat, ref) == null) { "此窗口已有活动" }
        // Bind the lease to its actual coroutine, including failures before a caller's
        // local variable receives the ref. Never clear a different turn's ownership.
        ref.ownerCompletion = currentCoroutineContext()[kotlinx.coroutines.Job]?.invokeOnCompletion { release(ref) }
        try {
            persist()
            currentCoroutineContext().ensureActive()
            return ref
        } catch (failure: Throwable) {
            release(ref)
            throw failure
        }
    }

    fun scheduledId(role: String, trigger: String) = "activity-" + InnerStructure.hash("$role:$trigger")

    suspend fun begin(context: Context, role: String, chat: String, trigger: String, source: String, resumeId: String? = null): Ref {
        val ref = Ref(role, chat, resumeId ?: scheduledId(role, trigger))
        return acquire(ref) {
            withContext(Dispatchers.IO) {
                check(!InternalStateStore(context).recipientScope(role, chat)) { "活动随记仅在本助手私域保存" }
                CompanionStore(context).activityWrite(role, "activity", ref.id, "private") { old ->
                    if (resumeId != null) check(old != null) { "原活动不存在" }
                    if (old != null) ActivityCheckpoint.requireWindow(old, role, chat)
                    old ?: base(ref, "activity", ref.id, "private").put("trigger", trigger).put("source", source)
                        .put("status", "received").put("message_count", 0)
                }
            }
        }
    }

    private fun base(ref: Ref, kind: String, id: String, parent: String) = JSONObject()
        .put("id", id).put("parent", parent).put("storage_kind", kind).put("owner", ref.role)
        .put("source_chat", ref.chat).put("activity_id", ref.id).put("version", 1)
        .put("at", System.currentTimeMillis()).put("visibility", "user_visible_private_domain")

    suspend fun part(context: Context, ref: Ref, key: String, kind: String, content: JSONObject, origins: JSONArray? = null) =
        withContext(Dispatchers.IO) {
            val id = ref.id + ":" + key
            CompanionStore(context).activityWrite(ref.role, "activity_part", id, ref.id) { old ->
                if (old != null) {
                    require(old.getJSONObject("content").toString() == content.toString()) { "活动片段重放内容不一致" }
                    if (old.optBoolean("withdrawn")) old.put("withdrawn", false).put("version", old.getInt("version") + 1) else old
                } else base(ref, "activity_part", id, ref.id).put("kind", kind).put("content", content).put("origins", origins)
            }
        }

    suspend fun note(context: Context, ref: Ref, key: String, text: String, waking: Boolean, frame: InternalStateFrame? = null) {
        if (text.isBlank()) return
        val content = JSONObject().put("text", text).put("origin", "explicit_model_display_note")
            .put("reality", if (waking) "WAKING_NOTE_NOT_EXTERNAL_FACT" else "SUBJECT_EXPRESSION_NOT_EXECUTION_PROOF")
        // These are the dreams actually presented together on waking. Preserve this
        // context without asserting which part the note describes or guessing from prose.
        val origins = if (waking && frame != null && frame.roleId == ref.role && frame.chatId == ref.chat) {
            val dreams = frame.materialSources.values.map { JSONObject(it) }
                .filter { it.optBoolean("waking_recall") && it.optString("type") == "dream_not_reality" }
                .mapNotNull { SubjectOrigins.origin(it, ref.role, ref.chat) }
            if (dreams.isEmpty()) null else JSONArray(dreams)
        } else null
        part(context, ref, key, if (waking) "waking" else "note", content, origins)
        withContext(Dispatchers.IO) {
            val store = CompanionStore(context)
            store.activityWrite(ref.role, "activity", ref.id, "private") { old ->
                requireNotNull(old).apply {
                    put("note_preview", text.takeCodePoints(240))
                    put("has_note", true)
                }
            }
            if (waking) {
                val rest = CategoryEvents.row(InternalStateStore(context).read(ref.role), "rest", "current")
                store.activityWrite(ref.role, "waking_note", ref.id + ":" + key, "private") { old ->
                    old?.put("withdrawn", false) ?: base(ref, "waking_note", ref.id + ":" + key, "private").put("kind", "waking").put("content", content)
                        .put("origins", origins)
                        .put("rest_version", rest?.opt("version") ?: JSONObject.NULL)
                        .put("rest_source", rest?.opt("frame_id") ?: JSONObject.NULL)
                        .put("rest_link_status", if (rest == null) "not_recorded" else "existing_adopted_rest")
                }
            }
        }
    }

    suspend fun withdraw(context: Context, ref: Ref, key: String) = withContext(Dispatchers.IO) {
        val id = ref.id + ":" + key
        CompanionStore(context).activityTransaction(ref.role) { archive ->
            val row = archive.activityWrite("activity_part", id, ref.id) { old ->
                requireNotNull(old).put("withdrawn", true)
            }
            if (row.optString("kind") == "waking" && archive.categoryRow("waking_note", id) != null) {
                archive.activityWrite("waking_note", id, "private") { old -> requireNotNull(old).put("withdrawn", true) }
            }
            if (archive.categoryRow("activity", ref.id) != null) {
                val preview = latestRetainedNote(archive, ref)?.takeCodePoints(240)
                archive.activityWrite("activity", ref.id, "private") { old ->
                    requireNotNull(old).apply {
                        if (preview == null) {
                            remove("note_preview")
                            remove("has_note")
                        } else {
                            put("note_preview", preview)
                            put("has_note", true)
                        }
                    }
                }
            }
            Unit
        }
        // Keep the original paragraph and mark a provider rollback; never present it as final.
    }

    /** Read the remaining text in the same archive transaction as the withdrawal. */
    private fun latestRetainedNote(archive: InternalStateArchive, ref: Ref): String? {
        val pageSize = 21
        var offset = 0
        while (true) {
            val page = archive.categoryPage("activity_part", offset, pageSize, ref.id)
            for (part in page) {
                if (part.optBoolean("withdrawn") || part.optString("owner") != ref.role ||
                    part.optString("source_chat") != ref.chat ||
                    part.optString("visibility") != "user_visible_private_domain" ||
                    part.optString("kind") !in setOf("note", "waking")) continue
                val text = part.optJSONObject("content")?.opt("text") as? String
                if (!text.isNullOrBlank()) return text
            }
            if (page.size < pageSize) return null
            offset += pageSize
        }
    }

    suspend fun operation(context: Context, ref: Ref, id: String, tool: String, result: ToolResult?, request: com.ai.assistance.operit.data.model.AITool? = null) {
        AutonomousJournal.progress(context, ref.chat, if (result == null) "正在调用工具" else if (result.success) "工具已返回成功" else "工具已返回失败", tool)
        val status = result?.executionStatus ?: if (result == null) "started" else if (result.success) "completed" else "failed"
        part(context, ref, "tool:$id:$status", "operation", JSONObject().put("tool", tool)
            .put("actual_tool", request?.name ?: tool)
            .put("private_section", request?.parameters?.firstOrNull { it.name == "section" }?.value ?: JSONObject.NULL)
            .put("status", status).put("action_id", result?.subjectActionId ?: JSONObject.NULL)
            .put("receipt", result?.let { CalendarActivityReceipt.operation(ref.role, it.toolName, it.result.toString()) } ?: JSONObject.NULL)
            .put("error", result?.error ?: JSONObject.NULL))
    }

    suspend fun message(context: Context, ref: Ref, timestamp: Long, text: String, rowId: Long? = null) {
        // A persisted edit is a new version of the same expression, not a replayed tool
        // or an extra contact. The archive retains the previous complete message.
        withContext(Dispatchers.IO) {
            val id = ref.id + ":message:" + timestamp
            CompanionStore(context).activityWrite(ref.role, "activity_part", id, ref.id) { old ->
                (old ?: base(ref, "activity_part", id, ref.id)).put("kind", "message").put("content",
                    JSONObject().put("timestamp", timestamp).put("chat", ref.chat).put("text", text)
                        .put("saved", true).put("read", JSONObject.NULL))
            }
        }
        withContext(Dispatchers.IO) {
            val store = CompanionStore(context)
            val id = ref.id + ":message:" + timestamp
            store.activityWrite(ref.role, "activity_contact", id, ref.id) { old ->
                old ?: base(ref, "activity_contact", id, ref.id).put("timestamp", timestamp).put("chat", ref.chat)
                    .put("message_id", rowId)
            }
            // Do not open a second SQLite connection inside the head's write transaction.
            val count = store.activityCount(ref.role, "activity_contact", ref.id)
            store.activityWrite(ref.role, "activity", ref.id, "private") { old ->
                requireNotNull(old).put("message_count", maxOf(old.optLong("message_count"), count))
            }
        }
    }

    private fun ChatMessage.isPublicAssistant() =
        sender == "ai" && !isVariantPreview && displayMode == ChatMessageDisplayMode.NORMAL

    /** The lease is captured before the chat write, never looked up on behalf of a later turn. */
    suspend fun savedMessage(context: Context, ref: Ref, message: ChatMessage, rowId: Long) {
        if (!message.isPublicAssistant() || message.contentStream != null || message.content.isBlank()) return
        val chat = ref.chat
        if (current(chat) !== ref) return
        try {
            val metadata = com.ai.assistance.operit.data.repository.ChatHistoryManager.getInstance(context).getChatMetadata(chat)
            if (metadata?.characterCardId != ref.role || !metadata.characterGroupId.isNullOrBlank()) return
            val owned = withContext(Dispatchers.IO) {
                ref.ownsMessage(rowId, message.timestamp) {
                    CompanionStore(context).activityRead(ref.role, "activity_contact", "${ref.id}:message:${message.timestamp}")
                }
            }
            if (owned) ActivityNotes.message(context, ref, message.timestamp, message.content, rowId)
        } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
        catch (failure: Exception) {
            com.ai.assistance.operit.util.AppLogger.e("ActivityNotes", "消息已保存，活动索引未写入；不能重发消息", failure)
        }
    }

    suspend fun schedule(context: Context, ref: Ref, saved: JSONObject) {
        val receipt = CalendarActivityReceipt.content(ref.role, saved)
        val version = saved.optString("generation").ifBlank {
            InnerStructure.hash(if (receipt.has("reservation")) receipt else saved)
        }
        part(context, ref, "schedule:$version", "schedule", receipt)
    }

    suspend fun finish(context: Context, ref: Ref, status: String) = withContext(Dispatchers.IO) {
        CompanionStore(context).activityWrite(ref.role, "activity", ref.id, "private") { old ->
            requireNotNull(old).put("status", status).put("finished_at", System.currentTimeMillis())
                .apply { ref.opportunity?.shown?.let { put("choice_shown", it) } }
        }
    }

    suspend fun started(context: Context, ref: Ref) = withContext(Dispatchers.IO) {
        AutonomousJournal.progress(context, ref.chat, "正在等待或处理模型回复")
        CompanionStore(context).activityWrite(ref.role, "activity", ref.id, "private") { old ->
            requireNotNull(old).put("status", "started")
        }
    }

    fun page(context: Context, role: String, kind: String, id: String?, offset: Int): JSONObject {
        require(kind in kinds && offset >= 0)
        if (kind != "activity_part" && id != null) return JSONObject().put("item",
            CompanionStore(context).activityRead(role, kind, id) ?: JSONObject.NULL)
        val rows = CompanionStore(context).activityPage(role, kind, if (kind == "activity_part") requireNotNull(id) else "private", offset)
        val page = if (kind == "activity_part" && com.ai.assistance.operit.data.preferences.AssistantScope.callerId() == null)
            rows.take(8).map { CalendarActivityReceipt.present(role, it) } else rows.take(8)
        return JSONObject().put("items", JSONArray(page)).put("next_offset", if (rows.size > 8) offset + 8 else JSONObject.NULL)
    }

    fun materials(context: Context, role: String): List<JSONObject> =
        CompanionStore(context).activityPage(role, "activity", "private", 0).take(3).flatMap { activity ->
            CompanionStore(context).activityPage(role, "activity_part", activity.getString("id"), 0).take(8)
                .filter { !it.optBoolean("withdrawn") && it.getString("kind") in setOf("note", "waking", "message") }
                .map(::material)
        }

    fun material(row: JSONObject): JSONObject {
        val text = row.getJSONObject("content").getString("text")
        // A streaming paragraph key includes frame and activity IDs and may exceed
        // evidence's 180 characters. Keep the unabridged key in the locator.
        return JSONObject().put("id", "material:activity:" + InnerStructure.hash(row.getString("id")) + ":" + row.getInt("version"))
                        .put("type", if (row.getString("kind") == "waking") "waking_note_not_reality" else "activity_expression")
                        .put("owner", row.getString("owner")).put("author", row.getString("owner")).put("at", row.getLong("at"))
                        .put("source_chat", row.opt("source_chat"))
                        .put("text", text.take(600)).put("excerpt", text.length > 600)
                        .put("status", "retrieved").put("not_new_occurrence", true).put("subject_private_material", true)
                        .put("retrieval", "companion_internal_state get section=activity_part id=${row.getString("activity_id")} offset=0")
                        .put("locator", JSONObject().put("kind", "activity_part").put("id", row.getString("id"))
                            .put("activity_id", row.getString("activity_id")).put("version", row.getInt("version")))
    }

    val instructions = """
        [活动随记的可见范围]
        在正常活动中，用 <activity_note>…</activity_note> 留下当时愿意让园园在活动卡片看到的第一人称随记。
        可以在使用工具前后分别留下几段，也可以没有工具、没有消息；只写此刻实际想表达的关注、感受和想法，不重构隐藏推理，不替工具宣告成功。
        用完整闭合段落，已完成段落会及时保存；自然表达，不必写工作汇报，不强制安排或联系。决定不公开时可写 <activity_private/>，不要把保密正文放进公开标签。
        以前的 companion_note 仍只给自己看，既有内容不会被公开。没有可见随记会如实显示未留存，不自动当作保密。
        在与休息/醒来相关的正常活动中，可另用 <waking_note>…</waking_note> 写园园可在私域查看的梦醒随记。
        可以只有印象或感觉，也可以没有梦；不需要生成完整梦境，不补故事，不把梦中情节当现实。想分享不等于发过消息。
        这些是本次明确写下的随记，不自动改写内在状态；后续理解仍走已有候选采用流程。
    """.trimIndent()
}
