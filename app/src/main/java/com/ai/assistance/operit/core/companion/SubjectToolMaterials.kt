package com.ai.assistance.operit.core.companion

import com.ai.assistance.operit.core.chat.CurrentRequestContext
import com.ai.assistance.operit.core.chat.hooks.PromptTurn
import com.ai.assistance.operit.core.chat.hooks.PromptTurnKind
import org.json.JSONObject
import org.json.JSONArray
import com.ai.assistance.operit.data.model.ToolResult
import com.ai.assistance.operit.core.tools.InternalStateReadResultData

/** Bind the normalized result actually sent on a tool continuation, including on-demand MCP
 * memory and library reads. The result already occupies the tool part of the full window;
 * do not duplicate its body in the subject material block or claim an unexecuted read.
 */
internal object SubjectToolMaterials {
    suspend fun delivered(context: android.content.Context, frame: InternalStateFrame, history: List<PromptTurn>): Unit =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            // An earlier tool call may have been removed by compression. No tool
            // text enters the local history index.
            val present = history.filter { it.kind == PromptTurnKind.TOOL_RESULT }
                .mapNotNull { it.metadata["subject_material_id"] as? String }.toSet()
            val supplied = frame.materialSources.filterValues { raw ->
                val source = JSONObject(raw)
                !source.has("_tool_material") || source.getString("_tool_material") in present
            }
            val events = SubjectOrigins.delivered(frame.copy(materialSources = supplied), System.currentTimeMillis())
            if (events.isNotEmpty() && !InternalStateStore(context).requireRecipient(frame.roleId, frame.chatId)) {
                try {
                    CompanionStore(context).activityTransaction(frame.roleId) { it.recordRecall(frame.chatId, events) }
                } catch (failure: android.database.sqlite.SQLiteException) {
                    // This observation must not cancel the existing read-progress or
                    // dream receipts, or cause another execution of a completed action.
                    com.ai.assistance.operit.util.AppLogger.e("SubjectRecall", "本轮回想历程未能写入", failure)
                }
            }
        }

    /** These details already occupy the thoughts/episodes lanes. Bind only their
     * own words after final budgeting, never a nested copy of earlier evidence. */
    fun detail(row: JSONObject): JSONObject {
        val kind = row.getString("storage_kind")
        val text = when (kind) {
            "thought" -> row.getString("text")
            "episode" -> row.getJSONObject("content").getString("understanding")
            else -> error("Unsupported detail")
        }
        val key = row.getString("id")
        val version = row.getInt("version")
        return JSONObject().put("id", "material:$kind:$key:$version").put("type", "subject_$kind")
            .put("owner", row.getString("owner")).put("status", "retrieved").put("subject_private_material", true)
            .put("text", text.take(600)).put("excerpt", text.length > 600).put("not_new_occurrence", true)
            .put("at", row.opt(if (kind == "thought") "updated" else "at"))
            .put("selection_reason", row.optString("selection_reason", "ROTATION"))
            .put("surface_reason", row.opt("surface_reason"))
            .put("locator", JSONObject().put("kind", kind).put("id", key).put("version", version))
    }

    fun attach(turns: List<PromptTurn>, at: Long, results: List<ToolResult> = emptyList(),
               context: android.content.Context? = null): List<PromptTurn> {
        val frame = CurrentRequestContext.internalStateFrame(turns) ?: return turns
        val index = turns.indexOfLast { it.kind == PromptTurnKind.TOOL_RESULT }
        if (index < 0) return turns
        val turn = turns[index]
        if (turn.metadata["subject_material_id"] != null) return turns
        val hash = InnerStructure.hash(turn.content)
        val privateRead = turn.toolName == SurpriseTool.NAME || results.any { SurprisePrivacy.retained(it) !== it }
        val snapshotText = if (privateRead) SurprisePrivacy.NOTE else turn.content
        // Identical return text from distinct calls is not the same occurrence. Retried
        // projection retains the metadata receipt; identity is scoped to this turn/result.
        val id = "material:tool:" + InnerStructure.hash("${frame.id}:$index:${turn.toolName}:$hash")
        val material = JSONObject().put("id", id).put("type", "tool_result")
            .put("author", turn.toolName ?: JSONObject.NULL).put("owner", frame.roleId)
            .put("at", at).put("text", snapshotText.take(1200)).put("excerpt", snapshotText.length > 1200)
            .put("status", "retrieved").put("not_new_occurrence", true)
            .put("locator", JSONObject().put("chat_id", frame.chatId).put("frame_id", frame.id)
                .put("tool", turn.toolName ?: JSONObject.NULL).put("normalized_result_hash", hash))
        // Bounded per request, without an unbounded process-global registry. Older results
        // remain in normal tool history; an unbound result cannot claim a receipt here.
        val sources = (frame.materialSources + (id to material.toString())).toMutableMap()
        val actionIds = mutableListOf<String>()
        if (context != null) results.forEach { result ->
            val action = result.subjectActionId ?: return@forEach
            val row = SubjectActions.read(context, frame.roleId, frame.chatId, action, 0).optJSONObject("item")
                ?: return@forEach
            val receipt = row.optJSONObject("receipt") ?: return@forEach
            if (receipt.getString("text") != result.result.toString() ||
                !turn.content.contains(result.result.toString())) return@forEach
            val source = SubjectActions.material(row).put("_write_receipt", true)
            sources[source.getString("id")] = source.toString()
            actionIds.add(source.getString("id"))
        }
        val members = frame.interactionMembers.toMutableMap()
        val foundations = frame.foundationVersions.toMutableMap()
        val innerVersions = frame.innerVersions.toMutableMap()
        val pendingBindings = frame.innerPending.toMutableMap()
        val readParts = frame.innerReadParts.toMutableMap()
        results.filter { it.success && it.executionStatus in setOf(null, "completed") &&
            it.toolName in setOf("companion_internal_state", "companion_life", "companion_todo") }.forEach { result ->
            val receipt = result.result as? InternalStateReadResultData ?: return@forEach
            // Only complete, actually delivered native reads establish member/version proof.
            // A truncated, transformed, foreign or historical result remains ordinary material.
            if (!receipt.privateContext || receipt.owner != frame.roleId || receipt.chatId != frame.chatId ||
                !turn.content.contains(receipt.value)) return@forEach
            val body = JSONObject(receipt.value)
            fun supply(source: JSONObject, opened: Boolean = body.optJSONObject("item") != null) {
                if (source.optString("owner") != frame.roleId || source.optString("local_chat") !in setOf("", frame.chatId)) return
                // Saving, listing, and opening a specific item have different receipts.
                source.put("_tool_material", id)
                if (opened && result.toolName != "companion_todo" && !body.optBoolean("index_only"))
                    source.put("_opened_by", result.subjectActionId ?: id)
                if (result.toolName == "companion_todo" && receipt.section == "thought") source.put("_write_receipt", true)
                val ref = source.getString("id")
                sources.remove(ref)
                sources[ref] = source.toString()
                actionIds.add(ref)
            }
            if (receipt.section in setOf("thought", "thoughts", "episode")) {
                val rows = if (receipt.section == "thoughts") body.optJSONObject("page")?.optJSONArray("items")
                    else body.optJSONArray("items")
                val details = listOfNotNull(body.optJSONObject("item"), body.optJSONObject("saved")) +
                    (0 until (rows?.length() ?: 0)).map { requireNotNull(rows).getJSONObject(it) }
                details.filter { it.optString("storage_kind") in setOf("thought", "episode") &&
                    it.optString("owner") == frame.roleId && it.optString("local_chat") in setOf("", frame.chatId) }
                    .forEach { supply(detail(it)) }
            }
            if (receipt.section in setOf("life_event", "life_activity", "dream_process", "dream_step")) {
                val rows = body.optJSONObject("item")?.let { JSONArray().put(it) } ?: body.optJSONArray("items")
                if (rows != null) for (i in 0 until rows.length()) {
                    val source = if (receipt.section == "dream_process" && body.optBoolean("index_only")) DreamShelf.index(rows.getJSONObject(i))
                        else SubjectLife.material(requireNotNull(receipt.section), rows.getJSONObject(i)).apply {
                            if (receipt.section == "dream_process") put("type", "dream_not_reality")
                        }
                    supply(source, body.optJSONObject("item") != null || receipt.section == "dream_step")
                }
            }
            if (receipt.section == "inner_record_chunk") body.optJSONObject("fragment")?.let {
                readParts["record:" + it.getString("record_id")] = it.toString()
            }
            if (receipt.section == "inner_chunk") body.optJSONObject("fragment")?.let {
                readParts[it.getString("candidate_id")] = it.toString()
            }
            fun candidates(values: JSONArray?) {
                if (values == null) return
                for (i in 0 until values.length()) {
                    val row = values.getJSONObject(i)
                    pendingBindings[row.getString("id")] = InnerStructure.hash(row)
                }
            }
            when (receipt.section) {
                null -> candidates(body.optJSONObject("inner")?.optJSONArray("pending"))
                "inner" -> candidates(body.optJSONArray("pending"))
                "inner_pending" -> candidates(body.optJSONObject("item")?.let { JSONArray().put(it) } ?: body.optJSONArray("items"))
            }
            if (receipt.section in setOf("activity_part", "waking_note")) {
                val rows = body.optJSONObject("item")?.let { JSONArray().put(it) } ?: body.optJSONArray("items")
                if (rows != null) for (i in 0 until rows.length()) {
                    val row = rows.getJSONObject(i)
                    if (!row.optBoolean("withdrawn") && row.optString("kind") in setOf("note", "waking", "message")) {
                        supply(ActivityNotes.material(row))
                    }
                }
            }
            if (receipt.section in SubjectRestDreams.kinds) {
                val rows = body.optJSONObject("item")?.let { JSONArray().put(it) } ?: body.optJSONArray("items")
                if (rows != null) for (i in 0 until rows.length()) {
                    val source = if (receipt.section == "dream" && body.optBoolean("index_only")) DreamShelf.index(rows.getJSONObject(i))
                        else SubjectRestDreams.material(rows.getJSONObject(i))
                    supply(source)
                }
            }
            if (receipt.section in LifeUnderstandings.kinds || (receipt.section == "concerns" && !body.optBoolean("index_only"))) {
                val rows = body.optJSONObject("item")?.let { JSONArray().put(it) } ?: body.optJSONArray("items")
                if (rows != null) for (i in 0 until rows.length()) {
                    val source = LifeUnderstandings.material(rows.getJSONObject(i), detail = true)
                    supply(source)
                }
            }
            if (receipt.section == "action") {
                val rows = body.optJSONObject("item")?.let { JSONArray().put(it) } ?: body.optJSONArray("items")
                if (rows != null) for (i in 0 until rows.length()) {
                    val source = SubjectActions.material(rows.getJSONObject(i))
                    supply(source)
                }
            }
            fun rows(kind: String, values: JSONArray?) {
                if (values == null) return
                for (i in 0 until values.length()) {
                    val row = values.getJSONObject(i)
                    members["$kind:${row.getString("id")}"] = row.getInt("version")
                    if (kind == "inner") innerVersions[row.getString("id")] = row.getInt("version")
                    if (kind == "foundation" && (row.has("current_value") || row.getString("id") == "foundation:need:survival"))
                        foundations[row.getString("id")] = row.getInt("version")
                }
            }
            when (receipt.section) {
                null -> {
                    rows("inner", body.optJSONObject("inner")?.optJSONArray("records"))
                    rows("episode", body.optJSONObject("psychological_events")?.optJSONArray("items"))
                    rows("state", body.optJSONArray("states"))
                }
                "inner", "inner_family", "state", "episode", "decision", "feedback", "foundation", "union" -> {
                    val one = body.optJSONObject("item")
                    rows(if (receipt.section == "inner_family") "inner" else receipt.section, if (one != null) JSONArray().put(one)
                        else body.optJSONArray(if (receipt.section in setOf("inner", "inner_family")) "records" else "items"))
                }
            }
        }
        val reads = if (frame.dailyMemory) com.ai.assistance.operit.core.memory.MemoryToolTrace.reads(results, turn.content) else emptyList()
        // A successful native get names the exact revision. Searches and title lists
        // remain discovery receipts, never proof of opening every result on the page.
        for (raw in reads) {
            val read = JSONObject(raw)
            if (read.optString("why") != "get" || read.optInt("revision") <= 0 || !read.has("uuid")) continue
            val uuid = read.getString("uuid")
            val version = read.getInt("revision")
            val ref = "material:memory_read:$uuid:$version"
            val locator = JSONObject().put("tool", "companion_memory").put("uuid", uuid).put("revision", version)
            val source = JSONObject().put("id", ref).put("type", "memory_record").put("owner", frame.roleId)
                .put("status", "retrieved").put("subject_private_material", true).put("not_new_occurrence", true)
                .put("locator", locator).put("at", at).put("_opened_by", id).put("_tool_material", id)
                .put("text", read.getString("title")).put("excerpt", true)
            sources.remove(ref)
            sources[ref] = source.toString()
            actionIds.add(ref)
        }
        // Tool results rotate independently of the budgeted request. Otherwise a
        // long tool chain evicts even a standing concern still shown in the prompt.
        // A full read can shadow its compact card only while that read is retained.
        val initial = frame.initialMaterialSources
        val recent = sources.entries.filter { initial[it.key] != it.value }
            .takeLast(24).associate { it.key to it.value }
        val supplied = (initial - recent.keys) + recent
        val bound = CurrentRequestContext.bindInternalStateFrame(turns, frame.copy(
            memoryReads = (frame.memoryReads + reads).takeLast(48),
            innerVersions = innerVersions, innerPending = pendingBindings, innerReadParts = readParts,
            foundationVersions = foundations,
            materialSources = supplied, interactionMembers = members))
        return bound.mapIndexed { i, row ->
            if (i != index) row else row.copy(content = row.content +
                "\n[宿主来源ID:$id；实际操作来源:${actionIds.filter { it in recent }.joinToString(",")}；仅指上述实际工具返回，成功或失败以上述结果为准，不表示新亲历。]",
                metadata = row.metadata + ("subject_material_id" to id))
        }
    }
}
