package com.ai.assistance.operit.core.companion

import android.content.Context
import com.ai.assistance.operit.api.chat.EnhancedAIService
import com.ai.assistance.operit.core.chat.hooks.PromptTurn
import com.ai.assistance.operit.core.chat.hooks.PromptTurnKind
import com.ai.assistance.operit.data.model.CharacterCardChatModelBindingMode
import com.ai.assistance.operit.data.model.FunctionType
import com.ai.assistance.operit.data.preferences.CharacterCardManager
import com.ai.assistance.operit.data.preferences.DisplayPreferencesManager
import com.ai.assistance.operit.data.preferences.FunctionalConfigManager
import com.ai.assistance.operit.data.preferences.ModelConfigManager
import com.ai.assistance.operit.util.ChatUtils
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.json.JSONObject

/** Only tool-free function-model calls. Even model-emitted tool syntax is inert dream text. */
internal class ParticipatoryDreams(private val context: Context) {
    fun interface Model {
        suspend fun generate(system: String, input: String, savePartial: suspend (String) -> Unit): String
    }
    private val store = CompanionStore(context)

    suspend fun run(work: SubjectLife.Work, model: Model? = null, environmentModel: Model? = null,
                    random: kotlin.random.Random = kotlin.random.Random.Default,
                    clock: () -> Long = System::currentTimeMillis) {
        val role = work.role
        val rest = requireNotNull(SubjectLife(context).rest(role))
        check(rest.getJSONObject("content").getString("state") == "resting")
        check(!InternalStateStore(context).requireRecipient(role, work.chat)) { "梦境只能在本助手私域运行" }
        val previous = store.activityRead(role, "dream_process", work.id)
        check(previous == null || previous.optString("status") in setOf("resume_authorized", "resume_claimed")) {
            "此梦已开始；只能从已排队的续接断点继续"
        }
        check(previous == null || DreamContinuation.sameSleep(previous, rest.getJSONObject("content"))) { "旧梦不能在另一场睡眠中继续" }
        val plan = previous?.getJSONObject("plan") ?: JSONObject(work.text)
        val steps = plan.optInt("steps", 6)
        val sleepSession = rest.getJSONObject("content").getString("session_id")
        fun saveProcess(status: String, next: Int, reason: String? = null) = store.activityWrite(role, "dream_process", work.id, "pending") { old ->
            (old ?: JSONObject().put("id", work.id).put("owner", role).put("source_chat", work.chat)
                .put("at", clock()).put("plan", plan).put("rest_version", rest.getInt("version"))
                .put("design_version", 4)
                .put("rest_session", rest.getJSONObject("content").optString("session_id"))
                .put("reality", "DREAM_NOT_REALITY")).put("status", status).put("next_step", next)
                .put("parent", "pending").apply {
                    remove("next_retry_at")
                    if (reason != null) put("end_reason", reason)
                    if (status == "completed") remove("last_error")
                }
        }
        var cursor = previous?.optInt("next_step") ?: 0
        saveProcess("running", cursor)
        SubjectLife.started(role, "梦境活动")
        val keys = mutableSetOf<String>()
        var failureStatus = "failed"
        try {
            // Persist the process before reading model/state configuration so failures
            // there also receive the same retry receipt.
            val ownState = InternalStateStore(context).read(role).let { snapshot ->
                InternalStateStore(context).readRestMaterials(role).apply {
                    put("material_budget_tokens", snapshot.optInt("material_budget_tokens", SubjectMaterialBudget.DEFAULT_TOKENS))
                    snapshot.optJSONObject("foundation_state")?.let { clock ->
                        put("foundation_state", JSONObject().apply {
                            listOf("paused_elapsed", "paused_at").forEach { key -> if (clock.has(key)) put(key, clock.get(key)) }
                        })
                    }
                }
            }
            val budget = ownState.getInt("material_budget_tokens")
            val card = CharacterCardManager.getInstance(context).getCharacterCard(role)
            val cards = CharacterCardManager.getInstance(context)
            val people = cards.getAllCharacterCards().filter { it.id != role }.associate { it.id to it.name } +
                ("user" to DisplayPreferencesManager.getInstance(context).globalUserName.first().orEmpty())
            val subjectContext = DreamSubjectContext(ownState,
                cards.combinePrompts(role, labelInitialConfiguration = false), people, work.chat)
            val subjectBinding = if (card.chatModelBindingMode == CharacterCardChatModelBindingMode.FIXED_CONFIG)
                DreamSettings.Binding(requireNotNull(card.chatModelConfigId), card.chatModelIndex)
            else FunctionalConfigManager(context).getConfigMappingForFunction(FunctionType.CHAT).let { DreamSettings.Binding(it.configId, it.modelIndex) }
            val selectedEnvironment = DreamSettings(context).read(role)
            val environmentBinding = if (selectedEnvironment == null) subjectBinding else selectedEnvironment
            suspend fun channel(binding: DreamSettings.Binding, actor: String): Model {
                val selected = requireNotNull(ModelConfigManager(context).getModelConfig(binding.configId)) { "梦境所选模型配置不存在，请重新选择" }
                require(binding.index in com.ai.assistance.operit.data.model.getModelList(selected.modelName).indices) { "梦境所选模型编号已失效，请重新选择" }
                val key = "dream:$role:${work.id}:$actor"
                keys += key
                val service = EnhancedAIService.getChatInstance(context, key)
                return Model { system, input, partial ->
                    check(SubjectMaterialBudget.estimate(system + input) + selected.maxTokens <= (selected.contextLength * 1024).toLong()) {
                        "梦境请求超出所选模型窗口，未发送；已有片段仍保留"
                    }
                    service.callFunctionModel(FunctionType.CHAT,
                        listOf(PromptTurn(PromptTurnKind.SYSTEM, system), PromptTurn(PromptTurnKind.USER, input)),
                        chatModelConfigIdOverride = binding.configId, chatModelIndexOverride = binding.index,
                        stream = true, maximumOutputCharacters = 12000, onOutput = partial)
                }
            }
            val participant = model ?: channel(subjectBinding, "subject")
            val environment = environmentModel ?: model ?: channel(environmentBinding, "environment")
            var session = requireNotNull(store.activityRead(role, "dream_process", work.id))
            // Persist each draw before gathering material. A crash cannot secretly reroll it.
            if (!session.has("design")) {
                val design = if (session.optInt("design_version") >= 3) DreamDesign.draw(plan, random,
                    DreamNightPreset(context).claim(role, work.id, rest.getJSONObject("content").getLong("started_at"))) else JSONObject()
                    .put("version", 0).put("legacy_continuation", true).put("basis", "inner_state")
                    .put("themes", org.json.JSONArray(listOf(plan.optString("theme"), plan.optString("tone")).filter { it.isNotBlank() }))
                    .put("may_change_during_dream", true).put("not_a_sequence", true)
                session = store.activityWrite(role, "dream_process", work.id, "pending") { requireNotNull(it).put("design", design) }
            }
            val design = session.getJSONObject("design")
            val interactions = design.optInt("interactions", steps)
            require(interactions in 1..Int.MAX_VALUE / 2)
            fun endedBy(completed: JSONObject): String? {
                val outcome = if (completed.has("outcome")) completed.getString("outcome")
                    else if (completed.has("raw_response")) JSONObject(completed.getString("raw_response")).optString("outcome") else "continue"
                return if (outcome == "end" && (completed.optString("actor") == "subject" || design.optInt("version") < 3))
                    "${completed.getString("actor")}_ended" else null
            }
            if (cursor > 0) store.activityRead(role, "dream_step", "${work.id}:${cursor - 1}")?.let { completed ->
                if (completed.optString("status") == "completed") endedBy(completed)?.let {
                    saveProcess("completed", cursor, it)
                    return
                }
            }
            // A process can die between committing a step and advancing its cursor.
            // Reconcile saved success first; never replay it or lose an explicit end.
            while (cursor < interactions * 2) {
                val completed = store.activityRead(role, "dream_step", "${work.id}:$cursor") ?: break
                if (completed.optString("status") != "completed") break
                cursor++
                saveProcess("running", cursor)
                endedBy(completed)?.let {
                    saveProcess("completed", cursor, it)
                    return
                }
            }
            if (cursor == interactions * 2) {
                saveProcess("completed", cursor, "planned_turns_reached")
                return
            }
            for (index in 0 until cursor) store.activityRead(role, "dream_step", "${work.id}:$index")?.let {
                if (it.optString("status") == "completed") subjectContext.observeScene(it.getString("text"))
            }
            if (!session.has("ingredients")) {
                val sections = InnerStructureContext.prepare(context, role, work.chat, false, true, input = "梦境当前状态")
                val seed = JSONObject(sections.state.substringAfter("\n[Internal State 本轮名录与选择]\n"))
                val materials = DreamMaterials.sample(context, role, work.chat, random,
                    design.optJSONObject("anchor")?.optJSONArray("source_kinds")?.let { a ->
                        (0 until a.length()).map { a.getString(it) }.toSet()
                    } ?: DreamMaterialCatalog.kinds.keys)
                val restContent = rest.getJSONObject("content")
                val actions = SubjectActions.materials(context, role, work.chat).filter { it.optLong("at") <= restContent.optLong("started_at", Long.MAX_VALUE) }
                    .take(2).map { row ->
                        DreamDesign.excerpt(row.getString("id"), "prior_action", row.getString("text"), row.getJSONObject("locator"), 280)
                    }
                val ingredients = DreamDesign.select(design, seed, materials + actions, (budget - 512).coerceAtLeast(256),
                    random, restContent.optJSONObject("dream_stimulus"))
                session = store.activityWrite(role, "dream_process", work.id, "pending") {
                    requireNotNull(it).put("ingredients", ingredients).put("materials_selected_at", clock())
                }
            }
            val ingredients = session.getJSONObject("ingredients")
            var last = if (cursor > 0) requireNotNull(store.activityRead(role, "dream_step", "${work.id}:${cursor - 1}")).getString("text") else ""
            val scheduledEnd = rest.getJSONObject("content").optLong("until")
            var endReason = "planned_turns_reached"
            suspend fun executeSteps() {
                while (cursor < interactions * 2) {
                    currentCoroutineContext().ensureActive()
                    SubjectLife(context).dreamStopReason(role, sleepSession, clock())?.let {
                        throw CancellationException(DreamContinuation.reasonLabel(it))
                    }
                    val isEnvironment = cursor % 2 == 0
                    val actor = if (isEnvironment) "environment" else "subject"
                    val input = JSONObject().put("previous_fragment", last).put("turn", cursor / 2 + 1)
                    // Presets are scenery directions, not knowledge or obligations of the subject.
                    if (isEnvironment) {
                        input.put("dream_design", DreamProjection.design(design, cursor / 2 + 1)).put("total_turns", interactions)
                        if (design.has("pace") || design.has("pace_seed")) input.put("pace", DreamDesign.pace(design, cursor / 2))
                        input.put("interlude_themes", DreamDesign.interludes(design, cursor / 2))
                    }
                    if (cursor >= 2) input.put("previous_own_fragment",
                        requireNotNull(store.activityRead(role, "dream_step", "${work.id}:${cursor - 2}")).getString("text"))
                    val progress = org.json.JSONArray()
                    // Keep the complete archive; only the recent plot ledger travels
                    // with each call, so a large count cannot grow every request forever.
                    for (index in maxOf(0, cursor - 20) until cursor) {
                        val completed = store.activityRead(role, "dream_step", "${work.id}:$index") ?: continue
                        if (completed.optString("status") != "completed") continue
                        if (!isEnvironment) subjectContext.observeScene(completed.getString("text"))
                        // Original excerpts also support already-published three-field responses.
                        val note = JSONObject().put("actual_excerpt", completed.getString("text").takeLast(120))
                        if (isEnvironment) completed.optJSONObject("continuity")?.let { ledger ->
                            note.put("happened", ledger.getString("happened").take(120))
                            if (index >= cursor - 2) note.put("unresolved", ledger.getString("unresolved"))
                                .put("next", ledger.getString("next"))
                        }
                        progress.put(JSONObject().put("step", index).put("actor", completed.getString("actor")).put("progress", note))
                    }
                    input.put("story_so_far", progress)
                    // Detailed live scenes need their own bounded narrative allowance;
                    // source selection still shares the existing material budget. The
                    // actual provider window/output reservation is checked before sending.
                    // Fixed excerpts and the bounded plot ledger have their own allowance;
                    // they must not be silently dropped by the random-material lane.
                    val contextBudget = budget + 8192 + SubjectMaterialBudget.estimate(input.optJSONObject("dream_design")?.toString().orEmpty()).toInt() +
                        SubjectMaterialBudget.estimate(progress.toString()).toInt()
                    val available = minOf(budget, contextBudget - SubjectMaterialBudget.estimate(input.toString()).toInt() - 96)
                    require(available > 0) { "梦境片段已占满上下文预算，保留原文等待明确续接" }
                    val selected = if (isEnvironment) DreamDesign.fit(ingredients, available) else JSONObject()
                    if (isEnvironment) input.put("dream_ingredients", DreamProjection.ingredients(selected))
                    else input.put("subject_name", card.name).put("subject_material", subjectContext.material(
                        last + "\n" + progress.toString(), available, clock(),
                        rest.getJSONObject("content").optJSONObject("dream_stimulus")))
                    val sourceRegions = if (isEnvironment) DreamProjection.regions(design, selected)
                        else org.json.JSONArray(listOf("自身状态", "梦中已发生场景"))
                    check(SubjectMaterialBudget.estimate(input.toString()) <= contextBudget) { "梦境超出上下文预算，原文保留，未发送" }
                    val stepId = "${work.id}:$cursor"
                    val oldStep = store.activityRead(role, "dream_step", stepId)
                    check(oldStep == null || oldStep.optString("status") != "completed") { "已完成步骤不能重放" }
                    fun saveStep(text: String, status: String, raw: String? = null, continuity: JSONObject? = null, outcome: String? = null) = store.activityWrite(role, "dream_step", stepId, work.id) { old ->
                        (old ?: JSONObject().put("id", stepId).put("parent", work.id).put("owner", role)
                            .put("at", clock()).put("actor", actor).put("step", cursor)
                            .put("reality", "DREAM_NOT_REALITY")).put("input_hash", InnerStructure.hash(input)).put("input", input)
                            .put("protocol_version", 1).put("model_binding", (if (isEnvironment) environmentBinding else subjectBinding).json())
                            .put("text", text).put("status", status).put("source_regions", sourceRegions).apply {
                                if (continuity != null) put("continuity", continuity)
                                if (outcome != null) put("outcome", outcome)
                                if (status == "requested") put("attempts", (old?.optInt("attempts") ?: 0) + 1)
                                if (raw != null) put("raw_response", raw) else if (status == "requested") remove("raw_response")
                            }
                    }
                    saveStep("", "requested")
                    var latest = ""
                    var checkpoint = 0
                    val output = try {
                        (if (isEnvironment) environment else participant).generate(
                            DreamResponse.instruction(isEnvironment, card.name, DreamRoundDirections.enabled(design)), input.toString()) { partial ->
                            latest = ChatUtils.removeThinkingContent(partial)
                            if (latest.length - checkpoint >= 512) withContext(NonCancellable + Dispatchers.IO) {
                                saveStep("", "partial", latest); checkpoint = latest.length
                            }
                        }
                    } catch (failure: Throwable) {
                        if (latest.isNotEmpty()) withContext(NonCancellable + Dispatchers.IO) { saveStep("", "partial", latest) }
                        throw failure
                    }
                    val visible = ChatUtils.removeThinkingContent(output).trim()
                    val response = try { DreamResponse.parse(visible, actor) } catch (failure: DreamResponse.Invalid) {
                        failureStatus = "invalid_response"; saveStep("", failureStatus, visible); throw failure
                    }
                    if (response.outcome == "unavailable") {
                        failureStatus = "refused"; saveStep("", failureStatus, visible)
                        throw IllegalStateException("梦境模型未参与本步；原始说明已保存，未计作梦境完成")
                    }
                    saveStep(response.text, "completed", visible, response.continuity, response.outcome)
                    subjectContext.observeScene(response.text)
                    store.activityWrite(role, "dream_process", work.id, "pending") {
                        requireNotNull(it).put("index_text", response.text.take(120))
                    }
                    cursor++
                    saveProcess("running", cursor)
                    last = response.text
                    // The environment ends a scene, not the participant's whole dream.
                    // Preserve old in-progress semantics and the subject's explicit exit.
                    if (response.outcome == "end" && (!isEnvironment || design.optInt("version") < 3)) {
                        endReason = "${actor}_ended"; break
                    }
                }
            }
            // Only the actual sleep deadline bounds the whole dream. Per-request
            // provider timeouts still report errors and may be retried from this step.
            if (scheduledEnd > 0) withTimeout((scheduledEnd - clock()).coerceAtLeast(1)) { executeSteps() }
            else executeSteps()
            saveProcess("completed", cursor, endReason)
        } catch (failure: Throwable) {
            withContext(NonCancellable + Dispatchers.IO) {
                val now = clock()
                val stop = SubjectLife(context).dreamStopReason(role, sleepSession, now)
                val technical = failure !is CancellationException || failure is TimeoutCancellationException
                val reason = stop ?: when {
                    failureStatus == "refused" -> "model_unavailable"
                    failureStatus == "invalid_response" -> "invalid_response"
                    technical -> "model_error"
                    else -> "interrupted"
                }
                saveProcess(if (failure is CancellationException) "interrupted" else failureStatus, cursor, reason)
                store.activityWrite(role, "dream_process", work.id, "pending") {
                    requireNotNull(it).put("stopped_at", now).apply {
                        if (technical && stop == null) {
                            put("last_error", "${failure.javaClass.simpleName}: ${failure.message.orEmpty()}".take(1000))
                            put("next_retry_at", now + DreamContinuation.RETRY_DELAY)
                        }
                    }
                }
            }
            throw failure
        } finally {
            SubjectLife.stopped(role)
            keys.forEach { EnhancedAIService.releaseChatInstance(it) }
        }
    }

    companion object {
        fun materials(context: Context, role: String, input: String = "", chat: String = ""): List<JSONObject> {
            // Selection only needs the committed archive and rotation cursor, not
            // another copy of unrelated state history before the main request read.
            val data = InternalStateStore(context).readRestMaterials(role)
            return SubjectRecall.selected(data, "dream_process", input, chat, data.optLong("material_query_cursor") * 2)
                .take(2).map { DreamShelf.index(it) }
        }
    }
}
