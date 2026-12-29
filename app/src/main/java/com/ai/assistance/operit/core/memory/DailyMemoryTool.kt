package com.ai.assistance.operit.core.memory

import com.ai.assistance.operit.core.chronology.CalendarYears
import com.ai.assistance.operit.core.chronology.MemoryYearText

import android.content.Context
import org.json.JSONObject

/** Actor/chat are supplied by the host's authenticated private tool context. */
internal object DailyMemoryTool {
    internal fun discardRequests(details: JSONObject): List<JSONObject> {
        DailyMemoryContract.keys(details, setOf("draft_ids", "decision", "reason"))
        if (details.opt("decision") != "discard")
            throw DailyMemoryContract.Issue("decision", "批量处理仅支持 discard，其他决定请按单条草稿提交")
        val reason = DailyMemoryContract.text(details, "reason", 800)
        val ids = DailyMemoryContract.array(details, "draft_ids", 1, 100)
        val seen = mutableSetOf<String>()
        return (0 until ids.length()).map { i ->
            val path = "draft_ids[$i]"
            val row = when (val entry = ids.get(i)) {
                is String -> JSONObject().put("draft_id", entry).put("expected_version", 1)
                is JSONObject -> entry
                else -> throw DailyMemoryContract.Issue(path, "填草稿编号，或含 draft_id、expected_version 的对象")
            }
            val draftId = try {
                DailyMemoryContract.keys(row, setOf("draft_id", "expected_version"))
                DailyMemoryContract.integer(row, "expected_version", 1, Int.MAX_VALUE.toLong())
                DailyMemoryContract.text(row, "draft_id", 200)
            } catch (issue: DailyMemoryContract.Issue) {
                throw DailyMemoryContract.Issue("$path.${issue.field}", issue.rule)
            }
            if (!seen.add(draftId))
                throw DailyMemoryContract.Issue(path, "此草稿编号在本批已出现，保留一项后再提交")
            JSONObject(row.toString()).put("decision", "discard").put("reason", reason)
        }
    }

    private fun quickSave(context: Context, actor: String, chat: String, details: JSONObject): JSONObject {
        DailyMemoryContract.keys(details, setOf("quote", "title", "text", "kind", "tags", "layer", "importance", "protected", "reason"))
        val quote = DailyMemoryContract.text(details, "quote", 1000)
        val evidence = DailyMemoryCapture(context).currentQuote(actor, chat, quote)
        val kind = details.optString("kind", "event")
        val memory = JSONObject().put("title", details.optString("title", quote.take(60)))
            .put("text", details.optString("text", "用户原话：$quote")).put("kind", kind)
            .put("tags", details.opt("tags") ?: org.json.JSONArray()).put("layer", details.opt("layer") ?: 2)
            .put("importance", details.opt("importance") ?: 0.7).put("state", "active")
            .put("protected", details.opt("protected") ?: (kind in setOf("account", "commitment")))
        for (key in listOf("title", "text")) if (details.has(key))
            memory.put(key, CalendarYears.generatedNarrative(memory.getString(key)))
        val point = DailyMemoryContract.Point(evidence.getString("source"), evidence.getInt("start"), quote)
        return JSONObject().put("operation_id", "quote:" + point.id).put("memory", memory)
            .put("change", "development").put("reason", details.optString("reason", "对话中即时记录用户原话"))
            .put("evidence", org.json.JSONArray().put(evidence))
    }

    fun contract() = JSONObject().put("rules", DailyMemoryContract.instructions)
        .put("device", "双机整理归用户手动指定。先查status的sync_state与organizer。writer表示本机可整理，reader表示由另一台整理，unassigned为用户尚未指定或已取消。waiting和connecting先等待联网确认，不抢占、不循环提交。暂停或换机后可继续读，接手前的旧一轮不能借新权限。")
        .put("how_to_read", DailyMemoryContract.readingGuide).put("how_to_write", DailyMemoryContract.writingGuide + "\n" + DailyMemoryReflection.rules)
        .put("revision_review",DailyMemoryRevisionReview.rules)
        .put("actions", "form|revision_reviews|revision_review|revision_dependencies|revision_decision|thread_list|thread_get|thread_save|imports|import_items|import_original|import_metadata|backup_rows|status|capture_current|sources|source|pool|pool_item|get|history|search|story|links|timeline|batches|retry_collection|operations|receipt|retry|repair_index|save|review_status|review_batch|review_decision|review_resume|edit_draft|maintenance_status|maintenance_item|maintenance_decision|maintenance_resume|contract")
        .put("form", DailyMemoryContract.formGuide).put("form_operations", org.json.JSONArray(DailyMemoryContract.formOperations))
        .put("threads", DailyMemoryThreads.rules + "\nthread_save: id=稳定话题编号，details={expected_version:首次0或当前版本,title,summary,kind:conversation|affair,state:open|waiting|ready|closed,horizon:short|long,review_date:YYYY-MM-DD,carry_today:true或false,state_refs:[],source_ids:[],draft_ids:[],reason}。来源关联追加保留；不覆盖旧日期片段。")
        .put("migration", "imports分页看历史迁移任务；import_items用id=任务ID读进度；import_original用id=条目ID按next_offset读原始字段；import_metadata用同一id、details.category=properties|links|mapping分页读旧字段、旧关系、旧条目到正式UUID的对照。旧关系是历史线索，核对两端映射后再按当前版本save.links，不猜测人格关系。backup_rows用id=已验证备份ID、details.table=dm_source/dm_draft/dm_operation等读历史资料，列表取得row后，加details.row和offset=0逐片读取完整行。迁入不属于今天池，不增加互动次数，不执行旧计划、旧付款或恢复旧权限；缺失原话明确标记摘要。正文已保存时只补关系/索引/进度。")
        .put("maintenance", "maintenance_status 分页查回顾。" + DailyMemoryMaintenance.decisionGuide + "archive 只是沉底不删原话。失败保留原任务，maintenance_resume 用顶层 id 和 details.reason 恢复暂停；断联天数不算遗忘。save.memory 可选 retention:active|cold。长期/短期目标沿用既有 concerns 便签和生活安排。save 可选 state_refs:[{kind:${DailyMemoryBindings.kinds.joinToString("|")},id,version}] 关联真实采用的原记录，最多8条；省略保留原关联。")
        .put("story", "用 story id=UUID 查看此事物的独立档案、分支及相关陈述。tags 可写有依据的别名和暗号，人物与主题分开，分支用 part_of。用同一稳定对象 UUID 连起多段经历，名称相同不代表同一对象。按来源时间核对最新进展，uncertain 仍待核实，未结看 thread_list 和原便签。")
        .put("associations", "search用details:{query:关键词或自然语言}检索已发布记忆；links/timeline用id=正式记忆UUID分页读取关系/最新经历。kind另支持topic/person/object/place作为独立节点；不是重造人格或人物关系状态。save可选links:[{target_uuid:另一条已发布UUID,type:about|participant|experience|part_of|updates|contradicts|causes|related,description:联系与依据}]最多8条；省略保留原关系，空数组明确清除本条出向关系。每段经历独立保存并关联主题；重要发展用updates连接旧记录，分歧用contradicts，不用一次新体验盖掉旧史。阿屿自己的理解/体验用interpretation/self_experience，不能写成用户原话或客观事实。")
        .put("read", "sources/pool: details={day?:YYYY-MM-DD}, offset按next_offset续读；source/pool_item/receipt: id指定当前助手记录。get/history: id为正式记忆UUID，get返回当前版本及分页来源，history分页旧版本。列表为节选，原文按ID读取。")
        .put("evidence", "[{source:来源ID,start:重复原话时指定本片段内UTF-16位置,quote:逐字原文；唯一原话由宿主计算位置}]；已入库标记按point_id，不按整条消息。")
        .put("current", "即时新建可直接save details={quote:当前用户唯一原话}，可选title,text,kind,tags,layer,importance,protected,reason。宿主定位、生成操作ID，原话默认按事件归档。更新或其他来源用完整格式。capture_current取得当前窗口最近用户消息的来源索引；details.message_at可指定本窗口已保存消息的时间戳。长文有capture_pending时可续分；sources/source读取原文再save。成功后系统把已入库标记挂在具体引用点，辅助模型仍会归拢本次来源，凌晨核对该标记。")
        .put("save", "details={operation_id:本次唯一ID,memory:{title:标题,text:正文,kind:event|fact|interpretation|commitment|account|self_experience|topic|object|person|place,tags:[主题词],importance:0..1,layer:1..3,protected:true或false,state:active|resolved|uncertain},evidence:[{source,start,quote}],reason:原因,change:development|correction|explanation|repair|recall|uncertain}。修订另加target_uuid和expected_version。不同日期事件分开保存，不能仅因主题相同覆盖。约定、账目、重要转折和未完成目标应保护；当前状态仍由原模块持有。保存后核对receipt，未提交成功才能改同一operation_id的内容。")
        .put("recovery", "operations分页尚未确认的提交；receipt用id核对；retry用id按持久请求继续原操作，不重写原请求。repair_index须给details.reason说明已排除什么问题，每次仅补一条待建索引，索引未成功不重存正文。失败仍保留待处理，已完成的不重放。")
        .put("collection_recovery", "status 中 config.pool_enabled=0 表示用户已关闭今日池自动新增，不补收或重试，仍可整理已有草稿、直接保存记忆。action=batches 用 offset 分页，items 列出批次 id、state、attempts、retry_at、error；按 next_offset 续查。字段当轮纠正，本轮最近${DailyMemoryCollector.REPEAT_WINDOW}次答复中同一无效内容出现${DailyMemoryCollector.REPEAT_LIMIT}次，或后${DailyMemoryCollector.REPEAT_LIMIT}次全部重复前面的错稿，则保留原批次稍后重试。同一批次的一次收集中，若连续${DailyMemoryCollector.REPEAT_WINDOW}份答复都重交旧稿，且每份的校验错误与上次退回时相同，也会暂缓原批次。新稿仍可当轮纠正。连续3轮未能收集会暂停该批自动请求、保留原话。核对原因后，action=retry_collection 顶层 id 填 state 为 retry 或 blocked 的批次id。它将原批次排回重试并返回记忆状态摘要（含 collection_blocked），稍后可用 batches 查待处理批次、pool 查已生成的草稿。")
        .put("review", "review_status查每日进度；review_batch用details:{day:YYYY-MM-DD}普通读取最多3条，compact=true读取精简列表。discard可用draft_ids:[未改过的ID或{draft_id,expected_version}]和reason批量舍弃，只改草稿，保留原话。review_decision用details:{draft_id,expected_version,decision:publish|link|discard|defer,reason,operations:[真实保存操作ID]}；defer另给after_days:1..30有效互动日。publish/link只补池进度，不再写正文；回执须覆盖每个point_id。edit_draft用id及details:{expected_version,payload:{title,text,kind,tags,evidence},reason}修正辅助归拢，旧版本保留。review_resume用details:{day,reason}恢复已暂停的日期。")
        .put("review_retry", DailyMemoryReview.retryGuide)
        .put("limits", JSONObject().put("page", DailyMemoryContract.PAGE).put("source_chars", DailyMemoryContract.SOURCE_CHARS)
            .put("batch_input_chars", DailyMemoryContract.INPUT_CHARS).put("response_chars", DailyMemoryContract.RESPONSE_CHARS)
            .put("correction_attempts", "while_progressing").put("repeat_window", DailyMemoryCollector.REPEAT_WINDOW)
            .put("repeated_invalid_limit", DailyMemoryCollector.REPEAT_LIMIT))

    suspend fun execute(context: Context, actor: String, chat: String, action: String, id: String?, details: JSONObject, offset: Int): JSONObject {
        if (action == "contract") return when (id) {
            "read" -> JSONObject().put("guide", DailyMemoryContract.readingGuide)
            "write" -> JSONObject().put("guide", DailyMemoryContract.writingGuide + "\n" + DailyMemoryReflection.rules)
            else -> contract()
        }
        fun requiredId() = id?.takeIf { it.isNotBlank() } ?: throw DailyMemoryContract.Issue("id",
            if (action.startsWith("maintenance_")) "先查 maintenance_status 和 maintenance_item，顶层 id 用回顾任务编号，不是记忆 uuid。"
            else "先分页查询取得当前助手的记录ID")
        // Refuse an ambiguous destination before writer verification or preparing
        // any operation. An id on save must never silently create a new memory.
        if (action == "save" && !id.isNullOrBlank() && id != details.optString("target_uuid"))
            throw DailyMemoryContract.Issue("id", "新建不填顶层 id；修订请取 operation=update 表，按原 uuid 和版本填 details.target_uuid、expected_version。")
        if (action == "review_decision" && !id.isNullOrBlank() && id != details.optString("draft_id"))
            throw DailyMemoryContract.Issue("id", "请核对 details.draft_id，批量舍弃用 details.draft_ids，不填顶层 id。")
        when (action) {
            "maintenance_decision", "maintenance_resume", "revision_decision", "retry_collection",
            "edit_draft", "thread_save", "retry" -> requiredId()
        }
        val store = DailyMemoryStore(context)
        if (action == "status") {
            val sync = DailyMemoryCloud(context).status(actor)
            return store.status(actor).put("sync_state", sync.getString("state"))
                .put("organizer", sync.getString("owner"))
                .put("sync_note", "organizer 是用户上次指定的设备，只有用户能转交或取消。双机仅 sync_state=writer 的本机可整理，reader 表示另一台负责，unassigned 表示还未指定。waiting 时等联网核对。config.last_error 是上次收集结果。接手后从新一轮开始。")
        }
        require(store.config(actor) != null) { "本助手尚未启用当日记忆，先在记忆设置查看接管状态" }
        if (action in setOf("import_items", "import_original", "import_metadata")) MemorySpaceClaims.refresh(context)
        if (action !in setOf("revision_reviews", "revision_review", "revision_dependencies", "thread_list", "thread_get", "imports", "import_items", "import_original", "import_metadata", "backup_rows", "sources", "source", "pool", "pool_item", "get", "history", "search", "story", "links", "timeline", "batches", "operations", "receipt", "review_status", "review_batch", "maintenance_status", "maintenance_item"))
            require(store.enabled(actor)) { "记忆整理已暂停，仍可查阅。恢复整理后再提交；旧自动入库不会重新开启。" }
        // Local actions have no server commit to check the choice again. Verify
        // them immediately, so a recent handover cannot reuse a cached proof.
        when (action) {
            "revision_decision", "retry_collection", "review_resume", "maintenance_resume", "capture_current", "repair_index" ->
                DailyMemoryCloud(context).ensureWriter(actor, verifyNow = true)
            "review_decision", "edit_draft", "maintenance_decision", "save", "retry", "thread_save" ->
                DailyMemoryCloud(context).ensureWriter(actor)
        }
        return when (action) {
            "revision_reviews" -> DailyMemoryRevisionReview(context).page(actor,offset)
            "revision_dependencies" -> DailyMemoryRevisionReview(context).dependencies(context,actor,requiredId(),offset)
            "revision_review" -> DailyMemoryRevisionReview(context).get(actor,requiredId(),chat)
            "revision_decision" -> DailyMemoryRevisionReview(context).decide(context,actor,requiredId(),details)
            "capture_current" -> DailyMemoryCapture(context).current(actor, chat,
                if (details.has("message_at")) DailyMemoryContract.integer(details, "message_at", 1, Long.MAX_VALUE) else null, offset)
            "sources" -> store.sources(actor, details.optString("day").ifBlank { null }, offset)
            "source" -> store.source(actor, requiredId()).also { source ->
                if (source.optString("author") == "legacy_record")
                    MemorySpaceClaims.requireOrigins(context, actor, listOf(source.optString("chat")))
            }
            "pool" -> store.pool(actor, details.optString("day").ifBlank { null }, offset)
            "search" -> DailyMemoryIndex(context).recall(context, actor, DailyMemoryContract.text(details, "query", 2000))
            "story" -> DailyMemoryStory(com.ai.assistance.operit.data.db.AppDatabase.getDatabase(context)
                .openHelper.writableDatabase).page(actor, requiredId(), offset)
            "links" -> DailyMemoryIndex(context).edges(actor, requiredId(), offset)
            "timeline" -> DailyMemoryIndex(context).timeline(actor, requiredId(), offset)
            "pool_item" -> store.draft(actor, requiredId()).also { item ->
                val evidence = item.getJSONObject("payload").getJSONArray("evidence")
                val markers = org.json.JSONArray()
                for (i in 0 until evidence.length()) {
                    val point = evidence.getJSONObject(i)
                    markers.put(JSONObject().put("point_id", point.getString("point_id"))
                        .put("overlapping_saved_points", store.evidenceMarkers(actor, point.getString("source"), point.getInt("start"),
                            point.getInt("start") + point.getString("quote").length))
                        .put("meaning", "片段重叠提示核对；不是宣布整段或整条消息已经保存"))
                }
                item.put("markers", markers)
            }
            "receipt" -> store.receipt(actor, requiredId())
            "operations" -> store.pendingOperations(actor, offset)
            "batches" -> store.batches(actor, offset)
            "retry_collection" -> { store.retryBatch(actor, requiredId()); store.status(actor) }
            "imports" -> DailyMemoryTransfer(context).status(actor, offset)
            "import_items" -> DailyMemoryTransfer(context).items(actor, requiredId(), offset)
            "import_metadata" -> DailyMemoryTransfer(context).extras(actor, requiredId(), DailyMemoryContract.text(details,"category",40),offset)
            "import_original" -> DailyMemoryTransfer(context).original(actor, requiredId(), offset)
            "backup_rows" -> DailyMemoryBackup(context).rows(actor, requiredId(), DailyMemoryContract.text(details, "table", 40), offset, if(details.has("row")) DailyMemoryContract.integer(details,"row",0,Int.MAX_VALUE.toLong()).toInt() else null)
            "thread_list" -> DailyMemoryThreads(context).list(actor,offset)
            "thread_get" -> DailyMemoryThreads(context).get(actor,requiredId(),offset)
            "thread_save" -> DailyMemoryThreads(context).save(context,actor,requiredId(),details)
            "review_status" -> DailyMemoryReview(context).status(actor, offset)
            "maintenance_status" -> DailyMemoryMaintenance(context).status(actor, offset)
            "maintenance_item" -> DailyMemoryMaintenance(context).item(context, actor, requiredId())
            "maintenance_decision" -> DailyMemoryMaintenance(context).decide(context, actor, requiredId(), details)
            "maintenance_resume" -> {
                DailyMemoryContract.keys(details, setOf("reason"))
                DailyMemoryContract.text(details, "reason", 800)
                DailyMemoryMaintenance(context).resume(actor, requiredId())
                DailyMemoryMaintenance(context).status(actor, 0)
            }
            "review_batch" -> DailyMemoryReview(context).batch(actor, DailyMemoryContract.date(details, "day"), details.optBoolean("compact"), chat)
            "review_decision" -> {
                val cloud = DailyMemoryCloud(context)
                DailyMemoryReview(context).submit(actor, details, { key -> cloud.originalPayload(actor, "draft", key) }) { item ->
                    cloud.draft(actor, "review", item.getString("draft_id"), item)
                }
            }
            "review_resume" -> {
                DailyMemoryContract.keys(details, setOf("day", "reason"))
                DailyMemoryContract.text(details, "reason", 800)
                DailyMemoryReview(context).resume(actor, DailyMemoryContract.date(details, "day"))
                DailyMemoryReview(context).status(actor, 0)
            }
            "edit_draft" -> {
                DailyMemoryContract.keys(details, setOf("expected_version", "payload", "reason"))
                val version = DailyMemoryContract.integer(details, "expected_version", 1, Int.MAX_VALUE.toLong()).toInt()
                val reason = DailyMemoryContract.text(details, "reason", 800)
                val payload = details.optJSONObject("payload") ?: throw DailyMemoryContract.Issue("payload", "请填 edit_draft 表中的草稿对象")
                if (reason.startsWith(MemoryYearText.REASON + " year:"))
                    throw DailyMemoryContract.Issue("reason", "该原因只用于用户的日期校对")
                MemoryYearText.generated(payload)
                val checked = store.amendDraft(actor, requiredId(), version, payload, reason, validateOnly = true)
                if (checked.optBoolean("unchanged")) return checked
                DailyMemoryCloud(context).draft(actor, "edit", requiredId(), details)
                store.amendDraft(actor, requiredId(), version, payload, reason)
            }
            "retry" -> DailyMemoryPublisher(context).saveRecordedRequest(actor, store.operationRequest(actor, requiredId()))
            "repair_index" -> {
                DailyMemoryContract.keys(details, setOf("reason"))
                DailyMemoryContract.text(details, "reason", 800)
                store.retryIndexes(actor)
                DailyMemoryIndex(context).resumeVectors(actor)
                DailyMemoryPublisher(context).repairNextIndex(actor)
                store.status(actor)
            }
            "save" -> {
                val input = if (details.has("quote")) quickSave(context, actor, chat, details) else {
                    if (details.optString("operation_id").startsWith("year:"))
                        throw DailyMemoryContract.Issue("operation_id", "请使用本次表格的操作号")
                    val fresh = JSONObject(details.toString())
                    fresh.optJSONObject("memory")?.let(MemoryYearText::generated)
                    fresh
                }
                DailyMemoryPublisher(context).save(actor, input, chat)
            }
            "get", "history" -> {
                require(offset >= 0)
                if (action == "get") return DailyMemoryIndex(context).detail(actor, requiredId(), offset).also {
                    it.put("current_bindings", DailyMemoryBindings(context).preview(actor, it.getJSONArray("state_refs")))
                }
                val row = requireNotNull(com.ai.assistance.operit.data.repository.MemoryRepository(context, store.profile(actor)).findMemoryByUuid(requiredId())) { "正式记忆不存在" }
                require(row.properties.any { it.key == "daily:actor" && it.value == actor }) { "此记录归属尚未核对，须先迁移确认" }
                if (action == "history") com.ai.assistance.operit.data.repository.MemoryRepository(context, store.profile(actor)).dailyHistory(row.uuid, offset,
                    if (details.has("revision")) DailyMemoryContract.integer(details, "revision", 1, Int.MAX_VALUE.toLong()).toInt() else null)
                else {
                    val sources = row.properties.filter { it.key.startsWith("daily:source:") }
                    JSONObject().put("uuid", row.uuid).put("version", com.ai.assistance.operit.data.repository.MemoryHistory.version(row))
                        .put("title", row.title).put("text", row.content).put("importance", row.importance)
                        .put("metadata", store.record(actor, row.uuid) ?: JSONObject.NULL)
                        .put("evidence", org.json.JSONArray(sources.drop(offset).take(12).map { JSONObject(it.value) }))
                        .put("next_offset", if (sources.size > offset + 12) offset + 12 else JSONObject.NULL)
                        .put("not_new_occurrence", true)
                }
            }
            else -> throw DailyMemoryContract.Issue("action", "未知操作；先读 contract")
        }
    }
}
