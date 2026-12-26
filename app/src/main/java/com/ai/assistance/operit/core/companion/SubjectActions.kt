package com.ai.assistance.operit.core.companion

import android.content.Context
import com.ai.assistance.operit.data.model.AITool
import com.ai.assistance.operit.data.model.ToolResult
import com.ai.assistance.operit.core.tools.StringResultData
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.serialization.json.Json
import kotlinx.serialization.decodeFromString
import com.ai.assistance.operit.core.tools.ToolResultData

/** Durable objective facts, separate from adopted subjective understanding.
 * No recovery path replays an unconfirmed external operation. */
internal class SubjectActions(private val context: Context, val frame: InternalStateFrame) {
    private val store = CompanionStore(context)

    data class Claim(val id: String, val execute: Boolean, val replay: ToolResult?)

    suspend fun claim(id: String, tool: AITool, declaration: String?, activityId: String? = null,
                      protectUncertainQuery: Boolean = false): Claim = withContext(Dispatchers.IO) {
        val state = InternalStateStore(context)
        check(state.enabled(frame.roleId)) { "指定主体内部状态已关闭" }
        val parent = if (state.requireRecipient(frame.roleId, frame.chatId)) "group:${frame.chatId}" else "private"
        val parameters = JSONArray(tool.parameters.map { JSONObject().put("name", it.name).put("value", it.value) })
        val request = JSONObject().put("tool", tool.name).put("parameters", parameters)
        if (tool.name == "companion_life" && tool.parameters.firstOrNull { it.name == "action" }?.value == "ack") {
            val ids = SubjectLife.acknowledgementIds(SubjectContracts.parseObject(
                tool.parameters.firstOrNull { it.name == "details" }?.value.orEmpty(), "details"))
            SubjectContracts.expect(ids.all { id -> frame.materialSources.values.any { raw ->
                val source = JSONObject(raw)
                source.optString("owner") == frame.roleId && source.optJSONObject("locator")?.let {
                    it.optString("kind") == "life_event" && it.optString("id") == id
                } == true
            } }, "details.ids", "SOURCE_NOT_DELIVERED", "先实际读取暂存事件材料，再标记处理；仅有触发索引不等于已读")
        }
        val declared = declaration?.let { parseDeclaration(it, frame) }
        val operation = tool.parameters.firstOrNull { it.name == "action" }?.value
        val read = isReadOnly(tool.name, operation, tool.parameters.firstOrNull { it.name == "level" }?.value) ||
            // Preserve how non-companion executors signal their own query actions.
            (!tool.name.startsWith("companion_") && operation in readActions)
        val digest = InnerStructure.hash(JSONObject().put("request", request).put("declaration", declared ?: JSONObject.NULL))
        // Retain distinct step identities without keeping the private request in action history.
        if (SurprisePrivacy.privateRequest(tool)) {
            declared?.remove("decision")
            declared?.optJSONObject("capability")?.put("target", SurprisePrivacy.NOTE)
            request.put("sealed", true).put("parameters", JSONArray()
                .put(JSONObject().put("name", "private_digest").put("value", digest)))
        }
        var fresh = false
        val register: (JSONObject?) -> JSONObject = { old ->
            if (old != null) {
                require(old.getString("request_hash") == digest && old.getString("source_chat") == frame.chatId) {
                    "同一操作标识的请求内容或窗口发生冲突"
                }
                old
            } else {
                fresh = true
                JSONObject().put("schema", 1).put("id", id).put("version", 1).put("owner", frame.roleId).put("parent", parent)
                    .put("source_chat", frame.chatId).put("frame_id", frame.id).put("state_version", frame.stateVersion)
                    .put("semantic_revision", frame.revision).put("trigger_sources", JSONArray(frame.eventIds.toList()))
                    .put("request", request).put("request_hash", digest)
                    .put("declaration", declared ?: JSONObject.NULL).put("declaration_authority", "model_request_not_adopted_experience")
                    .apply {
                        if (parent == "private" && declared != null && !read) {
                            val links = SubjectOrigins.actionLinks(frame, declared)
                            if (links.length() > 0) put("storage_kind", "action").put("origins", links)
                        }
                    }
                    .put("status", "requested").put("at", System.currentTimeMillis())
            }
        }
        // The request frame changes on resume. Bind a mutating step to its original
        // receipt in the same transaction as the claim, before any executor runs.
        val track = activityId != null && parent == "private" && (!read || protectUncertainQuery) &&
            !(tool.name == "companion_life" && operation == "activity")
        val row = if (!track) store.actionWrite(frame.roleId, id, register)
        else store.activityTransaction(frame.roleId) { archive ->
            val activity = archive.categoryRow("life_activity", requireNotNull(activityId))
                ?: return@activityTransaction archive.actionWrite(id, register)
            ActivityCheckpoint.requireWindow(activity, frame.roleId, frame.chatId)
            val step = InnerStructure.hash(ActivityCheckpoint.requestKey(request))
            val prior = ActivityCheckpoint.previous(activity, step, declared?.optString("retry_of")) {
                archive.find("action_history", it)
            }
            // An external tool owns the meaning of its action argument. A query-shaped
            // call may have written before returning an error. Keep its uncertain receipt,
            // while allowing a successful query to obtain a fresh result on a later run.
            val completedQuery = read && prior?.optString("status") == "completed" &&
                prior.optJSONObject("receipt")?.optBoolean("success") == true
            if (prior != null && prior.getString("id") != id && !completedQuery) {
                val existing = archive.find("action_history", id)
                if (existing != null) return@activityTransaction register(existing)
                return@activityTransaction prior
            }
            archive.actionWrite(id) { old ->
                register(old).apply {
                    if (fresh) {
                        put("activity_id", activityId).put("activity_step", step).put("activity_run", activity.optInt("resume_count"))
                        archive.activityWrite("life_activity", activity.getString("id"), activity.getString("parent")) {
                            requireNotNull(it).also { row -> ActivityCheckpoint.bind(row, step, id) }
                        }
                    }
                }
            }
        }
        if (row.getString("id") != id) return@withContext Claim(row.getString("id"), false, replay(row))
        if (!fresh && (!row.has("receipt") || row.optString("status") == "unknown") && tool.name == "companion_software" &&
            tool.parameters.firstOrNull { it.name == "action" }?.value == "build") {
            try {
                fun arg(name: String) = tool.parameters.firstOrNull { it.name == name }?.value
                val verified = SoftwareCapabilityArtifacts(context, frame.roleId, frame.chatId).recoverBuild(
                    requireNotNull(arg("id")), requireNotNull(arg("source")), arg("previous_version"), id)
                if (verified != null) {
                    val result = ToolResult(tool.name, true, StringResultData(verified.toString()))
                    // Resolve uncertainty from this exact immutable output. The old unknown
                    // receipt remains in incremental history, never overwritten in place.
                    store.actionWrite(frame.roleId, id) { old ->
                        val current = requireNotNull(old)
                        if (!current.has("receipt") || current.optString("status") == "unknown") {
                            val receipt = receipt(result)
                            current.put("status", "completed").put("receipt", receipt)
                                .put("receipt_hash", InnerStructure.hash(receipt))
                                .put("version", current.getInt("version") + 1)
                                .put("finished_at", System.currentTimeMillis())
                                .put("verified_artifact", verified.getString("version"))
                        }
                        current
                    }.let { return@withContext Claim(id, false, replay(it)) }
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (failure: Exception) {
                com.ai.assistance.operit.util.AppLogger.e("SubjectActions", "本地产物不能证实原操作，保留未知且不重放", failure)
            }
        }
        Claim(id, fresh, if (fresh) null else replay(row))
    }

    suspend fun started(id: String) = withContext(Dispatchers.IO) {
        store.actionWrite(frame.roleId, id) { old ->
            val row = requireNotNull(old)
            check(row.getString("status") == "requested")
            row.put("status", "started").put("version", row.getInt("version") + 1)
                .put("started_at", System.currentTimeMillis())
        }
    }

    suspend fun finish(id: String, result: ToolResult, status: String): ToolResult = withContext(Dispatchers.IO) {
        require(status in setOf("completed", "failed", "partial", "cancelled", "unknown", "denied"))
        val executionStatus = when (val data = result.result) {
            is com.ai.assistance.operit.core.tools.TerminalCommandResultData -> if (data.timedOut) "unknown" else if (data.exitCode != 0) "failed" else status
            is com.ai.assistance.operit.core.tools.HiddenTerminalCommandResultData -> if (data.timedOut) "unknown" else if (data.exitCode != 0) "failed" else status
            else -> status
        }
        store.actionWrite(frame.roleId, id) { old ->
            val row = requireNotNull(old)
            val receipt = receipt(if (row.getJSONObject("request").optBoolean("sealed")) SurprisePrivacy.masked(result)
                else SurprisePrivacy.retained(result))
            if (row.has("receipt")) {
                check(row.getJSONObject("receipt").toString() == receipt.toString() && row.getString("status") == executionStatus) {
                    "已有回执不能被另一结果覆盖"
                }
                row
            } else row.put("status", executionStatus).put("receipt", receipt).put("receipt_hash", InnerStructure.hash(receipt))
                .put("version", row.getInt("version") + 1).put("finished_at", System.currentTimeMillis())
        }
        result.copy(subjectActionId = id, executionStatus = executionStatus)
    }

    private fun receipt(result: ToolResult) = JSONObject().put("success", result.success).put("text", result.result.toString())
        .put("error", result.error ?: JSONObject.NULL).put("tool", result.toolName)
        .put("data", result.result.toJson()).put("scope", "single_tool_request_not_downstream_goal")
        // The history head shortens text to 600 characters. Record the audience before
        // that projection, independent of JSON field order.
        .apply { if (StudyAuthorNotes.privateResult(result.toolName, getString("text"))) put("writer_only", true) }

    private fun replay(row: JSONObject): ToolResult {
        val receipt = row.optJSONObject("receipt")
        // A live duplicate and a process-interrupted request are both ineligible for replay.
        // Neither elapsed time nor lack of a final report proves that no side effect happened.
        if (receipt == null) return ToolResult(row.getJSONObject("request").getString("tool"), false,
            StringResultData("操作已登记，尚无持久回执。可能处理中或已中断；结果未知，未再次执行。"),
            "UNKNOWN_RESULT", row.getString("id"), "unknown")
        val data = Json { ignoreUnknownKeys = true; classDiscriminator = "__type" }
            .decodeFromString<ToolResultData>(receipt.getString("data"))
        return ToolResult(receipt.getString("tool"), receipt.getBoolean("success"), data,
            if (receipt.isNull("error")) null else receipt.getString("error"), row.getString("id"), row.getString("status"))
    }

    companion object {
        const val DECLARATION = "__operit_action"

        // Both resumed steps and review receipts need the same distinction. In
        // particular thought saves a row, while thoughts only lists existing rows.
        private val readTools = setOf("read_file", "read_file_part", "list_files", "search", "web_search",
            "query_memory", "get_memory_by_title", "query_memory_links", "companion_capabilities")
        private val readActions = setOf("get", "list", "read", "form", "help", "contract", "search", "status",
            "history", "sources", "queue", "retained", "versions", "notes", "events", "activities", "free_status",
            "essence_get", "thoughts", "story", "timeline", "source", "links", "thread_get")
        private val otherReads = mapOf(
            "companion_life" to setOf("runtime_status", "runtime_logs", "free_history", "free_repeat_status", "free_comments", "free_recovery"),
            "companion_library" to setOf("categories", "themes"),
            "companion_study" to setOf("activity", "note", "continue", "author_notes"),
            "companion_room" to setOf("message", "quote_read", "aliases", "summary_address"),
            "companion_play" to setOf("coupons", "coupon", "items", "item", "notices", "preferences",
                "game_catalog", "game_status", "game_history", "game_replay", "game_archives"),
            "companion_memory" to setOf("pool", "pool_item", "receipt", "operations", "batches", "thread_list",
                "review_status", "review_batch", "maintenance_status", "maintenance_item", "revision_reviews",
                "revision_review", "revision_dependencies", "imports", "import_items", "import_original", "import_metadata", "backup_rows"),
            WalletContract.name to setOf("period", "receipt"),
            SurpriseTool.NAME to setOf("attachment")
        )

        fun isReadOnly(tool: String, action: String?, level: String? = null): Boolean {
            if (tool == "human_thought_chain") return action == "status"
            if (tool == "phone_awareness" || tool == "software_awareness") return action != "gear" || level.isNullOrBlank()
            return tool in readTools || tool.startsWith("companion_") && (action in readActions || action in otherReads[tool].orEmpty())
        }

        /** Only host validation before claim may be corrected. Never echo arguments,
         * especially for private mail or sealed calendar entries. */
        fun registrationRejection(name: String, failure: Exception): ToolResult {
            val correctable = failure is InternalStateReportIssue &&
                (failure.stage == "input" || failure.stage == "action" && failure.path == DECLARATION)
            return ToolResult(name, false, StringResultData(if (correctable) "登记校验未通过，修正所指字段后再提交。" else ""),
                "当前操作未执行：${failure.message}", executionStatus = if (correctable) "failed" else "denied",
                correctableInput = correctable)
        }

        fun parseDeclaration(raw: String, frame: InternalStateFrame): JSONObject {
            SubjectContracts.expect(raw.length <= SubjectContracts.JSON_CHARS, DECLARATION, "INPUT_SIZE",
                "行动关联JSON最多16384个UTF-16字符；详情可引用已保存决定。")
            val declaration = try { JSONObject(raw) } catch (_: org.json.JSONException) {
                throw InternalStateReportIssue("action", DECLARATION, "JSON_SHAPE", "需要JSON对象字符串；先检查引号、括号和逗号。")
            }
            validateDeclaration(declaration, frame)
            return declaration
        }

        fun validateDeclaration(d: JSONObject, frame: InternalStateFrame, prefix: String = DECLARATION) {
            fun path(key: String) = if (prefix.isEmpty()) key else "$prefix.$key"
            SubjectContracts.fields(d, setOf("decision", "intention_refs", "evidence", "retry_of", "capability"), prefix.ifEmpty { "$" })
            SubjectContracts.jsonSize(d, prefix.ifEmpty { "$" })
            if (d.has("decision")) SubjectContracts.text(d, "decision", empty = true, path = path("decision"))
            val refs = if (d.has("intention_refs")) SubjectContracts.array(d, "intention_refs", path("intention_refs")) else JSONArray()
            for (i in 0 until refs.length()) {
                val p = path("intention_refs[$i]")
                val raw = refs.opt(i)
                SubjectContracts.expect(raw is JSONObject, p, "EXPECTED_OBJECT", "需要{kind,id,version}对象。")
                val ref = raw as JSONObject
                SubjectContracts.fields(ref, setOf("kind", "id", "version"), p)
                val kind = SubjectContracts.text(ref, "kind", path = "$p.kind")
                val id = SubjectContracts.text(ref, "id", path = "$p.id")
                val version = SubjectContracts.integer(ref, "version", "$p.version")
                val providedDecision = kind in (setOf("decision", "feedback", "thought") + LifeUnderstandings.kinds) && frame.materialSources.values.any { text ->
                    val source = JSONObject(text)
                    val locator = source.optJSONObject("locator")
                    source.optString("owner") == frame.roleId && (kind != "thought" || source.optString("type") == "subject_thought") &&
                        source.optString("type") in setOf("adopted_$kind", "subject_$kind") && locator != null &&
                        locator.optString("kind") == kind && locator.optString("id") == id &&
                        locator.optInt("version") == version
                }
                SubjectContracts.expect(providedDecision || frame.interactionMembers["$kind:$id"] == version,
                    p, "MEMBER_NOT_DELIVERED", "先通过get读取该成员的当前版本；没有关联时可以省略intention_refs或使用[]。")
            }
            val evidence = if (d.has("evidence")) SubjectContracts.array(d, "evidence", path("evidence")) else JSONArray()
            SubjectContracts.strings(evidence, path = path("evidence")).forEachIndexed { i, ref ->
                SubjectContracts.expect(ref in frame.eventIds || ref in frame.materialSources,
                    path("evidence[$i]"), "SOURCE_NOT_DELIVERED", "引用本轮已提供的来源ID，或先按需读取来源；不能猜造。")
            }
            if (d.has("retry_of")) {
                val id = SubjectContracts.text(d, "retry_of", path = path("retry_of"))
                SubjectContracts.expect(frame.materialSources.values.any {
                    JSONObject(it).optJSONObject("locator")?.optString("action_id") == id
                }, path("retry_of"), "RECEIPT_NOT_DELIVERED", "明确再试须先读取原操作的实际回执或未知状态。")
            }
            if (d.has("capability")) {
                val raw = d.opt("capability")
                SubjectContracts.expect(raw is JSONObject, path("capability"), "EXPECTED_OBJECT", "提供{id,version,stage,target}对象；普通工具查询可省略整个capability。")
                val c = raw as JSONObject
                SubjectContracts.fields(c, setOf("id", "version", "stage", "target"), path("capability"))
                for (key in listOf("id", "target"))
                    SubjectContracts.text(c, key, 500, path = path("capability.$key"))
                // Capability versions are descriptive labels, not state-version CAS tokens.
                // Preserve numeric labels as supplied; rejecting 1 while accepting "1" blocked
                // otherwise valid calls without protecting any downstream invariant.
                val version = c.opt("version")
                if (version is String) SubjectContracts.text(c, "version", 500, path = path("capability.version"))
                else SubjectContracts.expect(version is Number && version.toDouble().isFinite() && version.toDouble() >= 0,
                    path("capability.version"), "CAPABILITY_VERSION", "能力版本可以是非空字符串或非负有限数字；不能是对象、数组、布尔值或null。")
                SubjectContracts.choice(c, "stage", setOf("build", "configure", "run", "adjust"), path("capability.stage"))
            }
        }

        fun read(context: Context, role: String, chat: String, id: String?, offset: Int): JSONObject {
            val group = InternalStateStore(context).recipientScope(role, chat)
            val parent = if (group) "group:$chat" else "private"
            val store = CompanionStore(context)
            if (id != null) {
                val row = store.actionRead(role, id)
                require(row == null || row.getString("parent") == parent) { "操作不在当前会话的可读范围" }
                return JSONObject().put("item", row ?: JSONObject.NULL)
            }
            val rows = store.actionPage(role, parent, offset)
            return JSONObject().put("items", JSONArray(rows.take(8)))
                .put("next_offset", if (rows.size > 8) offset + 8 else JSONObject.NULL)
        }

        fun material(row: JSONObject): JSONObject {
            val id = row.getString("id")
            val receipt = row.optJSONObject("receipt")
            return JSONObject().put("id", "material:action:$id:${row.getInt("version")}")
                .put("type", "actual_operation").put("owner", row.getString("owner")).put("author", "host_executor")
                .put("at", row.optLong("finished_at", row.getLong("at"))).put("status", "retrieved")
                .put("not_new_occurrence", true).put("understanding", "not_inferred")
                .put("text", JSONObject().put("tool", row.getJSONObject("request").getString("tool"))
                    .put("execution", if (receipt == null) "unknown_or_in_progress" else row.getString("status"))
                    .put("result_excerpt", if (receipt?.optBoolean("writer_only") == true)
                        "创作手记仅在本人续写时按书目查询" else receipt?.getString("text")?.take(600) ?: JSONObject.NULL)
                    .put("error", receipt?.opt("error") ?: JSONObject.NULL)
                    .put("declared", row.opt("declaration") ?: JSONObject.NULL).toString())
                .put("locator", JSONObject().put("tool", "companion_internal_state get section=action")
                    .put("action_id", id).put("version", row.getInt("version"))
                    .put("parent", row.getString("parent"))
                    .put("receipt_hash", row.opt("receipt_hash") ?: JSONObject.NULL))
        }

        fun materials(context: Context, role: String, chat: String, daily: Boolean = false): List<JSONObject> {
            val rows = read(context, role, chat, null, 0).getJSONArray("items")
            return (0 until rows.length()).map { index ->
                val saved = rows.getJSONObject(index)
                val row = material(saved)
                // A successful memory read was temporary. The receipt remains addressable
                // by action_id, but it cannot re-inject an old draft into every later frame.
                if (daily && saved.optString("status") == "completed" &&
                    saved.getJSONObject("request").getString("tool") in setOf("companion_memory", "query_memory",
                        "get_memory_by_title", "query_memory_links")) {
                    val text = JSONObject(row.getString("text"))
                    text.remove("result_excerpt")
                    row.put("text", text.put("read_by_action_id", true).toString())
                }
                row
            }
        }
    }
}
