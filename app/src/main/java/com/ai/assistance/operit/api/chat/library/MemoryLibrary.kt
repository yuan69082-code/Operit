package com.ai.assistance.operit.api.chat.library

import com.ai.assistance.operit.core.chronology.CalendarYears

import android.content.Context
import com.ai.assistance.operit.util.AppLogger
import com.ai.assistance.operit.util.ChatMarkupRegex
import com.ai.assistance.operit.R
import com.ai.assistance.operit.api.chat.llmprovider.AIService
import com.ai.assistance.operit.core.tools.AIToolHandler
import com.ai.assistance.operit.data.model.Memory
import com.ai.assistance.operit.data.preferences.ApiPreferences
import com.ai.assistance.operit.data.preferences.MemorySearchSettingsPreferences
import com.ai.assistance.operit.data.preferences.MemorySpaceProfileDocumentRepository
import com.ai.assistance.operit.data.preferences.preferencesManager
import com.ai.assistance.operit.data.repository.MemoryRepository
import com.ai.assistance.operit.data.repository.MemoryHistory
import com.ai.assistance.operit.data.repository.MemoryChangePlan
import com.ai.assistance.operit.util.ChatUtils
import com.ai.assistance.operit.core.chat.hooks.toPromptTurns
import com.ai.assistance.operit.core.config.FunctionalPrompts
import com.ai.assistance.operit.util.LocaleUtils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * 记忆库管理类 - 提供分析对话内容并存储为结构化记忆图谱的功能。
 */
object MemoryLibrary {
    private const val TAG = "MemoryLibrary"
    private const val DEFAULT_ANALYSIS_HISTORY_MESSAGE_COUNT = 10
    private val coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var apiPreferences: ApiPreferences? = null
    private val mutex = Mutex()

    /** Activation waits for the old writer's complete graph/profile transaction;
     * subsequent attempts must pass requireLegacyRoute before any model call. */
    internal suspend fun <T> changeAutomaticMemoryRoute(change: suspend () -> T): T = mutex.withLock { change() }

    @Volatile private var isInitialized = false

    internal data class ParsedLink(
        val sourceTitle: String,
        val targetTitle: String,
        val type: String,
        val description: String,
        val weight: Float
    )

    internal data class ParsedEntity(
        val title: String,
        val content: String,
        val tags: List<String>,
        val aliasFor: String?,
        val folderPath: String,
        val evidence: List<String> = emptyList()
    )

    internal data class ParsedUpdate(
        val titleToUpdate: String,
        val newContent: String,
        val reason: String,
        val newCredibility: Float?,
        val newImportance: Float?,
        val change: String = "development",
        val evidence: List<String> = emptyList()
    )

    internal data class ParsedMerge(
        val sourceTitles: List<String>,
        val newTitle: String,
        val newContent: String,
        val newTags: List<String>,
        val folderPath: String,
        val reason: String,
        val evidence: List<String> = emptyList()
    )

    internal data class ParsedAnalysis(
        val mainProblem: ParsedEntity?,
        val extractedEntities: List<ParsedEntity> = emptyList(),
        val links: List<ParsedLink> = emptyList(),
        val updatedEntities: List<ParsedUpdate> = emptyList(),
        val mergedEntities: List<ParsedMerge> = emptyList(),
        val profileMarkdown: String? = null,
        val observedVersions: Map<String, Int> = emptyMap()
    )


    fun initialize(context: Context) {
        synchronized(MemoryLibrary::class.java) {
            if (isInitialized) return
            AppLogger.d(TAG, "正在初始化 MemoryLibrary")
            apiPreferences = ApiPreferences.getInstance(context.applicationContext)
            isInitialized = true
            AppLogger.d(TAG, "MemoryLibrary 初始化完成")
        }
    }

    /**
     * 自动为未分类的记忆分配文件夹路径
     * 在后台异步执行，不阻塞主线程
     */
    fun autoCategorizeMemoriesAsync(context: Context, aiService: AIService) {
        ensureInitialized(context)
        
        coroutineScope.launch {
            try {
                autoCategorizeMemories(context, aiService)
            } catch (e: Exception) {
                AppLogger.e(TAG, "自动分类记忆失败", e)
            }
        }
    }

    fun saveMemoryAsync(
            context: Context,
            toolHandler: AIToolHandler,
            conversationHistory: List<Pair<String, String>>,
            content: String,
            aiService: AIService,
            profileIdOverride: String? = null,
            onSuccess: (suspend () -> Unit)? = null,
            onError: (suspend (Exception) -> Unit)? = null,
            sourceWindow: MemoryHistory.SourceWindow? = null
    ) {
        ensureInitialized(context)

        coroutineScope.launch {
            try {
                saveMemoryNow(
                    context,
                    toolHandler,
                    conversationHistory,
                    content,
                    aiService,
                    profileIdOverride = profileIdOverride,
                    sourceWindow = sourceWindow
                )
                onSuccess?.invoke()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.e(TAG, "保存记忆失败", e)
                onError?.invoke(e)
            }
        }
    }

    suspend fun saveMemoryNow(
        context: Context,
        toolHandler: AIToolHandler,
        conversationHistory: List<Pair<String, String>>,
        content: String,
        aiService: AIService,
        profileIdOverride: String? = null,
        sourceWindow: MemoryHistory.SourceWindow? = null
    ) {
        saveMemory(
            context = context,
            toolHandler = toolHandler,
            conversationHistory = conversationHistory,
            content = content,
            aiService = aiService,
            profileIdOverride = profileIdOverride,
            analysisHistoryLimit = DEFAULT_ANALYSIS_HISTORY_MESSAGE_COUNT,
            sourceWindow = sourceWindow,
            propagateAnalysisFailure = true
        )
    }

    suspend fun saveMemoryWindowNow(
        context: Context,
        toolHandler: AIToolHandler,
        conversationHistory: List<Pair<String, String>>,
        content: String,
        aiService: AIService,
        profileIdOverride: String?,
        analysisHistoryLimit: Int,
        sourceWindow: MemoryHistory.SourceWindow? = null
    ) {
        require(analysisHistoryLimit > 0) { "Analysis history limit must be positive" }
        ensureInitialized(context)
        saveMemory(
            context = context,
            toolHandler = toolHandler,
            conversationHistory = conversationHistory,
            content = content,
            aiService = aiService,
            profileIdOverride = profileIdOverride,
            analysisHistoryLimit = analysisHistoryLimit,
            sourceWindow = sourceWindow,
            propagateAnalysisFailure = true
        )
    }

    private fun ensureInitialized(context: Context) {
        if (!isInitialized) {
            initialize(context)
        }
    }

    /**
     * 查询未分类记忆并批量调用 AI 进行分类
     */
    private suspend fun autoCategorizeMemories(context: Context, aiService: AIService) {
        mutex.withLock {
            val profileId = preferencesManager.activeMemorySpaceIdFlow.first()
            require(!com.ai.assistance.operit.core.memory.DailyMemoryStore(context).legacyRetired(profileId)) {
                "当日记忆已接管；分类由主模型审阅处理，旧自动分类已停用"
            }
            val memoryRepository = MemoryRepository(context, profileId)
            
            // 使用 searchMemories("") 获取所有记忆，然后过滤未分类的
            val allMemories = memoryRepository.searchMemories("")
            val uncategorizedMemories = allMemories.filter { memory ->
                memory.folderPath.isNullOrEmpty()
            }
            
            if (uncategorizedMemories.isEmpty()) {
                AppLogger.d(TAG, "没有未分类的记忆，跳过自动分类")
                return@withLock
            }
            
            AppLogger.d(TAG, "找到 ${uncategorizedMemories.size} 条未分类记忆，开始批量分类...")
            
            // 获取现有文件夹列表
            val existingFolders = memoryRepository.getAllFolderPaths()
            
            // 分批处理（每批10条）
            val batches = uncategorizedMemories.chunked(10)
            batches.forEachIndexed { batchIndex: Int, batch: List<Memory> ->
                try {
                    AppLogger.d(TAG, "处理第 ${batchIndex + 1} 批记忆（共 ${batch.size} 条）...")
                    categorizeBatch(context, batch, existingFolders, memoryRepository, aiService)
                } catch (e: Exception) {
                    AppLogger.e(TAG, "处理第 ${batchIndex + 1} 批记忆失败", e)
                }
            }
            
            AppLogger.d(TAG, "自动分类完成")
        }
    }

    /**
     * 使用 AI 为一批记忆分类
     */
    private suspend fun categorizeBatch(
        context: Context,
        memories: List<Memory>,
        existingFolders: List<String>,
        repository: MemoryRepository,
        aiService: AIService
    ) {
        val useEnglish = !LocaleUtils.usesChineseContent(context)
        val memoriesDigest = memories.joinToString("\n") { "- title: ${it.title}, content: ${it.content.take(100)}..." }
        val systemPrompt = FunctionalPrompts.buildMemoryAutoCategorizePrompt(
            existingFolders = existingFolders,
            memoriesDigest = memoriesDigest,
            useEnglish = useEnglish
        )

        val userMessage = FunctionalPrompts.memoryAutoCategorizeUserMessage(useEnglish)
            val messages = listOf(Pair("system", systemPrompt), Pair("user", userMessage)).toPromptTurns()
        val result = StringBuilder()
        
        withContext(Dispatchers.IO) {
            val stream =
                aiService.sendMessage(
                    context = context,
                    chatHistory = messages,
                )
            stream.collect { content -> result.append(content) }
        }

        // 解析 AI 返回的 JSON 并更新记忆
        parseAndApplyCategorization(result.toString(), memories, repository)
    }

    /**
     * 解析 AI 返回的分类结果并更新记忆
     */
    private suspend fun parseAndApplyCategorization(
        jsonString: String,
        memories: List<Memory>,
        repository: MemoryRepository
    ) {
        try {
            val cleanJson = ChatUtils.extractJsonArray(jsonString)
            if (cleanJson.isEmpty() || !cleanJson.startsWith("[")) return
            
            val jsonArray = JSONArray(cleanJson)
            val titleToFolderMap = mutableMapOf<String, String>()
            
            for (i in 0 until jsonArray.length()) {
                val obj = jsonArray.getJSONObject(i)
                val title = obj.getString("title")
                val folder = obj.getString("folder")
                titleToFolderMap[title] = folder
            }
            
            // 为每个记忆更新分类和重新生成 embedding
            memories.forEach { memory ->
                val newFolder = titleToFolderMap[memory.title]
                if (newFolder != null) {
                    AppLogger.d(TAG, "更新记忆 '${memory.title}' 的分类为: $newFolder")
                    
                    // 直接调用 updateMemory，它会自动重新生成 embedding
                    repository.updateMemory(
                        memory = memory,
                        newTitle = memory.title,
                        newContent = memory.content,
                        newFolderPath = newFolder
                    )
                }
            }
        } catch (e: Exception) {
            AppLogger.e(TAG, "解析分类结果失败: $jsonString", e)
        }
    }

    /**
     * Analyzes conversation and saves it as a structured Memory graph.
     */
    private suspend fun saveMemory(
            context: Context,
            toolHandler: AIToolHandler,
            conversationHistory: List<Pair<String, String>>,
            content: String,
            aiService: AIService,
            profileIdOverride: String? = null,
            analysisHistoryLimit: Int,
            propagateAnalysisFailure: Boolean = false,
            sourceWindow: MemoryHistory.SourceWindow? = null
    ) {
        mutex.withLock {
            val profileId = profileIdOverride ?: preferencesManager.activeMemorySpaceIdFlow.first()
            suspend fun requireLegacyRoute() {
                sourceWindow?.checkBinding(context, profileId)
                val daily = com.ai.assistance.operit.core.memory.DailyMemoryStore(context)
                // A rebound chat can still target another assistant's retired library.
                // Check both ends before analysis and again before writing its result.
                val switched = daily.legacyRetired(profileId) ||
                    (sourceWindow != null && daily.routesChat(sourceWindow.chatId) != null)
                require(!switched) { "此助手已改用当日记忆池。原话由系统收集；请用记忆设置查看进度或让助手用 companion_memory 整理，旧自动入库已停用。" }
            }
            requireLegacyRoute()
            val memoryRepository = MemoryRepository(context, profileId)

            // Tool output and assistant reasoning are execution traces, not durable facts.
            // Keeping them here makes long windows repeat noise and obscures the actual outcome.
            val prunedContent =
                ChatUtils.removeThinkingContent(
                    ChatUtils.stripGeminiThoughtSignatureMeta(
                        pruneToolResultContent(context, content)
                    )
                )

            // Process conversation history: remove system messages and clean user messages
            val processedHistory = conversationHistory
                .filter { it.first != "system" }
                .map { (role, msgContent) ->
                    val cleanedContent = if (role == "user") {
                        msgContent.replace(Regex("<memory>.*?</memory>", RegexOption.DOT_MATCHES_ALL), "").trim()
                    } else {
                        msgContent
                    }
                    role to ChatUtils.removeThinkingContent(
                        ChatUtils.stripGeminiThoughtSignatureMeta(
                            pruneToolResultContent(context, cleanedContent)
                        )
                    )
                }

            if (processedHistory.isEmpty()) {
                AppLogger.w(TAG, "处理后的会話历史为空，跳过保存记忆")
                return@withLock
            }

            val userWindow = sourceWindow?.messages?.let { rows -> rows.isNotEmpty() && rows.all { it.role == "user" } } == true
            val query = processedHistory.lastOrNull { it.first == "user" && (!userWindow || it.second.isNotBlank()) }?.second ?: ""
            if (query.isEmpty()) {
                require(!userWindow) { "选中的发言没有可整理的用户正文，尚未送入分析。" }
                AppLogger.w(TAG, "未找到用户查询消息，跳过保存")
                return@withLock
            }

            val presentedSource = sourceWindow?.copy(messages = sourceWindow.messages.takeLast(analysisHistoryLimit))
            val receipt = MemoryHistory.digest("extraction-v2\n" +
                presentedSource?.let { "${it.chatId}:${it.from}:${it.to}\n" }.orEmpty() +
                (if (presentedSource?.messages?.isNotEmpty() == true) presentedSource.messages.joinToString("\n") { it.key(presentedSource.chatId) }
                else processedHistory.toString()) + "\n" + prunedContent)
            if (memoryRepository.extractionApplied(receipt)) {
                memoryRepository.finishExtractionIndexes(receipt)
                return@withLock
            }

            // Generate the graph analysis from the conversation
            requireLegacyRoute()
            val analysis = generateAnalysis(
                context = context,
                aiService = aiService,
                query = query,
                solution = prunedContent,
                conversationHistory = processedHistory,
                memoryRepository = memoryRepository,
                profileId = profileId,
                analysisHistoryLimit = analysisHistoryLimit,
                propagateFailure = propagateAnalysisFailure,
                sourceWindow = presentedSource
            )

            requireLegacyRoute()
            val nodes = mutableListOf<MemoryChangePlan.Node>()
            analysis.mergedEntities.forEach { merge -> nodes.add(MemoryChangePlan.Node(
                merge.newTitle, merge.newContent, merge.newTags, merge.folderPath, merge.sourceTitles,
                reason = merge.reason, evidence = merge.evidence)) }
            analysis.updatedEntities.forEach { update -> nodes.add(MemoryChangePlan.Node(
                update.titleToUpdate, update.newContent, replaceTitles = listOf(update.titleToUpdate),
                reason = update.reason, change = update.change, evidence = update.evidence,
                credibility = update.newCredibility, importance = update.newImportance)) }
            analysis.mainProblem?.let { main ->
                val existing = memoryRepository.findMemoriesByTitle(main.title)
                require(existing.size <= 1) { "同名主要事件不唯一，需明确身份" }
                nodes.add(MemoryChangePlan.Node(main.title, main.content, main.tags, main.folderPath,
                    replaceTitles = existing.map { it.title }, reason = "本次对话的主要事件与后续发展",
                    evidence = main.evidence, importance = 0.8f))
            }
            analysis.extractedEntities.forEach { entity -> nodes.add(MemoryChangePlan.Node(
                entity.title, entity.content, entity.tags, entity.folderPath, alias = entity.aliasFor,
                reason = "本次对话提取", evidence = entity.evidence)) }
            // Existing lookup titles and exact evidence keys must remain resolvable.
            val names = nodes.associate { node -> node.title to
                if (node.title in node.replaceTitles) node.title else CalendarYears.generatedNarrative(node.title) }
            fun name(raw: String) = names[raw] ?: raw
            val revised = nodes.map { node -> node.copy(title = name(node.title),
                alias = node.alias?.let(::name), content = CalendarYears.generatedNarrative(node.content)) }
            val plan = MemoryChangePlan(revised, analysis.links.map {
                MemoryChangePlan.Link(name(it.sourceTitle), name(it.targetTitle), it.type,
                    CalendarYears.generatedNarrative(it.description), it.weight)
            }, analysis.observedVersions, receipt)
            try {
                requireLegacyRoute()
                val saved = memoryRepository.applyExtraction(plan, presentedSource)
                sourceWindow?.let { source -> com.ai.assistance.operit.core.experience.RequestDiagnostics.append(
                    context, source.chatId, "memory_writeback", JSONObject().put("status", "committed")
                        .put("receipt", receipt).put("records", JSONArray(saved.map { it.uuid })).toString()) }
                // The profile document has its own atomic writer, outside the graph transaction.
                analysis.profileMarkdown?.let { markdown ->
                    try {
                        val documents = MemorySpaceProfileDocumentRepository.getInstance(context)
                        val savedProfile = if (sourceWindow != null) sourceWindow.commitBound(context, profileId) {
                            documents.saveAutomatic(profileId, markdown)
                        } else documents.saveAutomatic(profileId, markdown)
                        sourceWindow?.let { source -> com.ai.assistance.operit.core.experience.RequestDiagnostics.append(
                            context, source.chatId, "memory_profile_writeback", "saved=$savedProfile") }
                    } catch (error: CancellationException) { throw error
                    } catch (error: Exception) {
                        AppLogger.e(TAG, "记忆图谱已提交，但独立资料文档未更新", error)
                        sourceWindow?.let { source -> com.ai.assistance.operit.core.experience.RequestDiagnostics.append(
                            context, source.chatId, "memory_profile_writeback", "status=failed; graph=committed; reason=" + error.message) }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.e(TAG, "记忆整理未完成", e)
                sourceWindow?.let { source -> com.ai.assistance.operit.core.experience.RequestDiagnostics.append(
                    context, source.chatId, "memory_writeback", "status=failed; reason=" + e.message) }
                if (propagateAnalysisFailure) throw e
            }
        }
    }

    /**
     * Generates a structured analysis of the conversation for graph creation.
     */
    private suspend fun generateAnalysis(
        context: Context,
        aiService: AIService,
        query: String,
        solution: String,
        conversationHistory: List<Pair<String, String>>,
        memoryRepository: MemoryRepository,
        profileId: String,
        analysisHistoryLimit: Int,
        propagateFailure: Boolean,
        sourceWindow: MemoryHistory.SourceWindow? = null
    ): ParsedAnalysis {
        try {
            val useEnglish = !LocaleUtils.usesChineseContent(context)
            val profileDocumentRepository =
                MemorySpaceProfileDocumentRepository.getInstance(context)
            profileDocumentRepository.initialize()
            val memorySpace = preferencesManager.getMemorySpaceFlow(profileId).first()
            val profileUpdateEnabled =
                memorySpace.profileAutoUpdateEnabled && !memorySpace.profileAutoUpdateLocked
            sourceWindow?.checkBinding(context, profileId)
            val profileDocument =
                if (profileUpdateEnabled) profileDocumentRepository.load(profileId) else ""
            // --- Hybrid Strategy: Local rough search + LLM final decision ---
            // 1. Use a compact search query (question-focused) for rough candidate selection.
            val contextQuery = buildCandidateSearchQuery(query, solution, conversationHistory)
            val memorySearchSettings = MemorySearchSettingsPreferences(context, profileId)
            val searchConfig = memorySearchSettings.load()
            val memoryExtractionCustomRules =
                memorySearchSettings.loadMemoryExtractionCustomRules()
            val candidateMemories = memoryRepository.searchMemories(
                query = contextQuery,
                scoreMode = searchConfig.scoreMode,
                keywordWeight = searchConfig.keywordWeight,
                tagWeight = searchConfig.tagWeight,
                semanticWeight = searchConfig.vectorWeight,
                edgeWeight = searchConfig.edgeWeight
            ).take(15)

            sourceWindow?.commitBound(context, profileId) {
                memoryRepository.backfillVerifiedSources(candidateMemories, sourceWindow)
            }

            AppLogger.d(
                TAG,
                "候选记忆检索完成: count=${candidateMemories.size}, " +
                    "mode=${searchConfig.scoreMode}, " +
                    "keywordWeight=${searchConfig.keywordWeight}, tagWeight=${searchConfig.tagWeight}, vectorWeight=${searchConfig.vectorWeight}, edgeWeight=${searchConfig.edgeWeight}, " +
                    "searchQueryLen=${contextQuery.length}"
            )
            AppLogger.d(TAG, "候选检索查询（截断）: ${contextQuery.take(220)}")
            if (candidateMemories.isEmpty()) {
                AppLogger.d(TAG, "候选记忆列表为空（通过阈值过滤后无结果）。")
            } else {
                candidateMemories.forEachIndexed { index, memory ->
                    val preview = memory.content
                        .replace("\r\n", " ")
                        .replace("\n", " ")
                        .replace(Regex("\\s+"), " ")
                        .trim()
                        .take(120)
                    AppLogger.d(
                        TAG,
                        "候选记忆[$index] id=${memory.id}, title='${memory.title}', " +
                            "folder='${memory.folderPath ?: ""}', importance=${String.format("%.2f", memory.importance)}, " +
                            "credibility=${String.format("%.2f", memory.credibility)}, preview='$preview'"
                    )
                }
            }

            // 2. Proactively find duplicates among candidates and instruct LLM to merge them
            val duplicatesPromptPart = findAndDescribeDuplicates(candidateMemories, memoryRepository, useEnglish)

            val candidateSelection = MemoryExtractionGuard.select(candidateMemories.map {
                MemoryExtractionGuard.Snapshot(it.uuid, MemoryHistory.version(it), it.title, it.content)
            })
            val existingMemoriesPrompt = if (candidateMemories.isNotEmpty()) {
                FunctionalPrompts.knowledgeGraphExistingMemoriesPrefix(useEnglish) +
                    candidateSelection.prompt
            } else {
                FunctionalPrompts.knowledgeGraphNoExistingMemoriesMessage(useEnglish)
            }

            // 获取现有文件夹列表
            val existingFolders = memoryRepository.getAllFolderPaths()
            val existingFoldersPrompt = FunctionalPrompts.knowledgeGraphExistingFoldersPrompt(
                existingFolders = existingFolders,
                useEnglish = useEnglish
            )

            val systemPrompt = FunctionalPrompts.buildKnowledgeGraphExtractionPrompt(
                duplicatesPromptPart = duplicatesPromptPart,
                existingMemoriesPrompt = existingMemoriesPrompt,
                existingFoldersPrompt = existingFoldersPrompt,
                useEnglish = useEnglish,
                profileDocument = profileDocument,
                profileUpdateEnabled = profileUpdateEnabled,
                memoryExtractionCustomRules = memoryExtractionCustomRules
            ) + "\n" + MemoryExtractionGuard.instructions + "\n" + CalendarYears.INSTRUCTION

            val analysisMessage = buildAnalysisMessage(
                context = context,
                query = query,
                solution = solution,
                conversationHistory = conversationHistory,
                useEnglish = useEnglish,
                historyLimit = analysisHistoryLimit,
                sourceWindow = sourceWindow
            )
            val messages = listOf(Pair("system", systemPrompt), Pair("user", analysisMessage)).toPromptTurns()
            val result = StringBuilder()

            withContext(Dispatchers.IO) {
                sourceWindow?.checkBinding(context, profileId)
                val stream =
                    aiService.sendMessage(
                        context = context,
                        chatHistory = messages,
                    )
                stream.collect { content -> result.append(content) }
            }

            return parseAnalysisResult(ChatUtils.removeThinkingContent(result.toString())).copy(observedVersions = candidateSelection.versions)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.e(TAG, "生成分析失败", e)
            if (propagateFailure) {
                throw e
            }
            return ParsedAnalysis(null)
        }
    }

    private fun buildCandidateSearchQuery(
        query: String,
        solution: String,
        conversationHistory: List<Pair<String, String>>
    ): String {
        val coreQuestion = extractCoreQuestionText(query)
        val fallbackQuestion = normalizeCandidateSearchText(query, maxLen = 800)

        val selectedQuestion = if (coreQuestion.isNotBlank()) coreQuestion else fallbackQuestion
        val conciseSolution = normalizeCandidateSearchText(solution, maxLen = 180)
        val recentWindowContext =
            normalizeCandidateSearchText(
                raw = conversationHistory.takeLast(12).joinToString("\n") { (_, content) -> content },
                maxLen = 1200
            )

        // A short final question such as "try ls" lacks the subject of the window.
        // Include a bounded recent context so retrieval can distinguish SSH facts from unrelated tools.
        return listOf(selectedQuestion, conciseSolution, recentWindowContext)
            .filter(String::isNotBlank)
            .joinToString("\n")
    }

    private fun extractCoreQuestionText(rawQuery: String): String {
        val compact = rawQuery.replace("\r\n", "\n")

        val cn = Regex("(?s)问题\\s*[：:]\\s*(.+?)(?:\\n\\s*解决方案\\s*[：:]|\\z)")
            .find(compact)
            ?.groupValues
            ?.getOrNull(1)
            ?.trim()

        val en = Regex("(?s)Question\\s*:\\s*(.+?)(?:\\n\\s*Solution\\s*:|\\z)")
            .find(compact)
            ?.groupValues
            ?.getOrNull(1)
            ?.trim()

        val selected = when {
            !cn.isNullOrBlank() -> cn
            !en.isNullOrBlank() -> en
            else -> compact
        }

        val filtered = selected
            .lineSequence()
            .filterNot { it.trimStart().startsWith("历史记录:") }
            .filterNot { it.trimStart().startsWith("History:") }
            .joinToString("\n")

        return normalizeCandidateSearchText(filtered, maxLen = 500)
    }

    private fun normalizeCandidateSearchText(raw: String, maxLen: Int): String {
        return raw
            .replace(ChatMarkupRegex.toolTag, " ")
            .replace(ChatMarkupRegex.toolSelfClosingTag, " ")
            .replace(ChatMarkupRegex.toolResultTag, " ")
            .replace(ChatMarkupRegex.toolResultSelfClosingTag, " ")
            .replace(ChatMarkupRegex.statusTag, " ")
            .replace(ChatMarkupRegex.statusSelfClosingTag, " ")
            .replace(ChatMarkupRegex.thinkTag, " ")
            .replace(ChatMarkupRegex.thinkSelfClosingTag, " ")
            .replace(ChatMarkupRegex.searchTag, " ")
            .replace(ChatMarkupRegex.searchSelfClosingTag, " ")
            .replace(Regex("https?://\\S+"), " ")
            .replace(Regex("[`*_#>]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(maxLen)
    }

    /**
     * Finds duplicates within a list of candidate memories and creates a prompt instruction for the LLM.
     */
    private suspend fun findAndDescribeDuplicates(candidateMemories: List<Memory>, memoryRepository: MemoryRepository, useEnglish: Boolean): String {
        val titles = candidateMemories.map { it.title }.distinct()
        val duplicatesFound = mutableListOf<String>()

        for (title in titles) {
            val memoriesWithSameTitle = memoryRepository.findMemoriesByTitle(title)
            if (memoriesWithSameTitle.size > 1) {
                duplicatesFound.add(
                    FunctionalPrompts.knowledgeGraphDuplicateTitleInstruction(
                        title = title,
                        count = memoriesWithSameTitle.size,
                        useEnglish = useEnglish
                    )
                )
            }
        }

        return if (duplicatesFound.isNotEmpty()) {
            FunctionalPrompts.knowledgeGraphDuplicateHeader(useEnglish) + duplicatesFound.joinToString("\n") + "\n"
        } else {
            ""
        }
    }

    private fun buildAnalysisMessage(
            context: Context,
            query: String,
            solution: String,
            conversationHistory: List<Pair<String, String>>,
            useEnglish: Boolean,
            historyLimit: Int,
            sourceWindow: MemoryHistory.SourceWindow? = null
    ): String {
        val messageBuilder = StringBuilder()
        if (sourceWindow?.messages?.isNotEmpty() != true && useEnglish) {
            messageBuilder.appendLine("Question:")
            messageBuilder.appendLine(query)
            messageBuilder.appendLine()
            messageBuilder.appendLine("Solution:")
            messageBuilder.appendLine(solution.take(3000))
            messageBuilder.appendLine()
        } else if (sourceWindow?.messages?.isNotEmpty() != true) {
            messageBuilder.appendLine(context.getString(R.string.memory_analysis_question))
            messageBuilder.appendLine(query)
            messageBuilder.appendLine()
            messageBuilder.appendLine(context.getString(R.string.memory_analysis_solution))
            messageBuilder.appendLine(solution.take(3000))
            messageBuilder.appendLine()
        }
        if (sourceWindow != null && sourceWindow.messages.isNotEmpty()) {
            messageBuilder.appendLine("Source message versions (quote keys in evidence_keys; model replies are interpretations, not user facts):")
            sourceWindow.messages.forEach { message ->
                val visible = MemoryHistory.visibleText(message.text)
                messageBuilder.appendLine(JSONObject().put("source_key", message.key(sourceWindow.chatId))
                    .put("role", message.role).put("recorded_at", message.at)
                    .put("excerpt", visible.length > 4000).put("text", visible.take(4000)))
            }
            return messageBuilder.toString()
        }
        val recentHistory = conversationHistory.takeLast(historyLimit)
        if (recentHistory.isNotEmpty()) {
            messageBuilder.appendLine(if (useEnglish) "History:" else context.getString(R.string.memory_analysis_history))
            recentHistory.forEachIndexed { index, (role, content) ->
                messageBuilder.appendLine("#${index + 1} $role: ${content.take(4000)}")
            }
        }
        return messageBuilder.toString()
    }

    /** Parses the object-based memory graph protocol returned by the AI. */
    internal fun parseAnalysisResult(jsonString: String): ParsedAnalysis {
        val cleanJson = ChatUtils.extractJson(jsonString)
        require(cleanJson.isNotEmpty() && cleanJson.startsWith("{")) {
            "Memory analysis must return a JSON object"
        }
        if (cleanJson == "{}") return ParsedAnalysis(null)

        val json = JSONObject(cleanJson)
        AppLogger.d(TAG, "AI 返回的完整 JSON 指令:\n${json.toString(2)}")

        return ParsedAnalysis(
            mainProblem = json.requiredNullableObject("main")?.toParsedEntity("main", aliasAllowed = false),
            extractedEntities = json.requiredObjectArray("new").mapIndexed { index, entity ->
                entity.toParsedEntity("new[$index]", aliasAllowed = true)
            },
            updatedEntities = json.requiredObjectArray("update").mapIndexed { index, update ->
                update.toParsedUpdate("update[$index]")
            },
            mergedEntities = json.requiredObjectArray("merge").mapIndexed { index, merge ->
                merge.toParsedMerge("merge[$index]")
            },
            links = json.requiredObjectArray("links").mapIndexed { index, link ->
                link.toParsedLink("links[$index]")
            },
            profileMarkdown = json.optionalString("profile_markdown")
        )
    }

    private fun JSONObject.requiredNullableObject(key: String): JSONObject? = when {
        !has(key) -> throw IllegalArgumentException("Missing required field: $key")
        isNull(key) -> null
        else -> getJSONObject(key)
    }

    private fun JSONObject.requiredObjectArray(key: String): List<JSONObject> {
        require(has(key)) { "Missing required field: $key" }
        val values = getJSONArray(key)
        return List(values.length()) { index -> values.getJSONObject(index) }
    }

    private fun JSONObject.optionalString(key: String): String? = when {
        !has(key) || isNull(key) -> null
        else -> getString(key).takeIf { it.isNotBlank() }
    }

    private fun JSONObject.requiredString(key: String, context: String): String =
        getString(key).takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("$context.$key must not be blank")

    private fun JSONObject.requiredStringArray(key: String, context: String): List<String> {
        val values = getJSONArray(key)
        return List(values.length()) { index ->
            values.getString(index).takeIf { it.isNotBlank() }
                ?: throw IllegalArgumentException("$context.$key[$index] must not be blank")
        }
    }

    private fun JSONObject.optionalUnitFloat(key: String, context: String): Float? {
        if (!has(key) || isNull(key)) return null
        val value = getDouble(key).toFloat()
        require(value in 0f..1f) { "$context.$key must be between 0.0 and 1.0" }
        return value
    }

    private fun JSONObject.evidenceKeys(): List<String> {
        val values = optJSONArray("evidence_keys") ?: return emptyList()
        return List(values.length()) { values.getString(it) }
    }

    private fun JSONObject.toParsedEntity(context: String, aliasAllowed: Boolean): ParsedEntity =
        ParsedEntity(
            title = requiredString("title", context),
            content = requiredString("content", context),
            tags = requiredStringArray("tags", context),
            aliasFor =
                if (aliasAllowed) optionalString("alias_for") else null,
            folderPath = requiredString("folder_path", context),
            evidence = evidenceKeys()
        )

    private fun JSONObject.toParsedUpdate(context: String): ParsedUpdate =
        ParsedUpdate(
            titleToUpdate = requiredString("title", context),
            newContent = requiredString("content", context),
            reason = requiredString("reason", context),
            newCredibility = optionalUnitFloat("credibility", context),
            newImportance = optionalUnitFloat("importance", context),
            change = optionalString("change_kind") ?: "development",
            evidence = evidenceKeys()
        )

    private fun JSONObject.toParsedMerge(context: String): ParsedMerge =
        ParsedMerge(
            sourceTitles = requiredStringArray("source_titles", context),
            newTitle = requiredString("title", context),
            newContent = requiredString("content", context),
            newTags = requiredStringArray("tags", context),
            folderPath = requiredString("folder_path", context),
            reason = requiredString("reason", context),
            evidence = evidenceKeys()
        )

    private fun JSONObject.toParsedLink(context: String): ParsedLink =
        ParsedLink(
            sourceTitle = requiredString("source", context),
            targetTitle = requiredString("target", context),
            type = requiredString("type", context),
            description = requiredString("description", context),
            weight = requireNotNull(optionalUnitFloat("weight", context)) {
                "$context.weight is required"
            }
        )

    /**
     * Replaces the content of <tool_result> tags with a placeholder to reduce token count.
     */
    private fun pruneToolResultContent(context: Context, message: String): String {
        return ChatMarkupRegex.pruneToolResultContentPattern.replace(message) { matchResult ->
            val attributes = matchResult.groupValues[1]
            context.getString(R.string.memory_tool_result_pruned, attributes)
        }
    }

}
