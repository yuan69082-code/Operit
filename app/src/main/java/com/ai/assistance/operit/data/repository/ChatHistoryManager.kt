package com.ai.assistance.operit.data.repository

import android.content.Context
import android.net.Uri
import androidx.room.withTransaction
import com.ai.assistance.operit.core.companion.ContactLedger
import com.ai.assistance.operit.core.companion.ActivityNotes
import com.ai.assistance.operit.util.AppLogger
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import com.ai.assistance.operit.data.preferences.observedPreferencesDataStore as preferencesDataStore
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.backup.OperitBackupDirs
import com.ai.assistance.operit.data.db.AppDatabase
import com.ai.assistance.operit.data.model.ChatEntity
import com.ai.assistance.operit.data.model.ChatContentMatch
import com.ai.assistance.operit.data.model.ChatHistory
import com.ai.assistance.operit.data.model.ActivePrompt
import com.ai.assistance.operit.data.model.ChatOwnership
import com.ai.assistance.operit.data.preferences.CharacterCardManager
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.data.model.ChatMessageLocatorPreview
import com.ai.assistance.operit.data.model.CharacterCardChatStats
import com.ai.assistance.operit.data.model.CharacterGroupChatStats
import com.ai.assistance.operit.data.model.MessageEntity
import com.ai.assistance.operit.data.model.MessageVariantEntity
import com.ai.assistance.operit.data.model.OperitArchivedChat
import com.ai.assistance.operit.data.model.OperitArchivedMessage
import com.ai.assistance.operit.data.model.OperitArchivedMessageVariant
import com.ai.assistance.operit.data.model.OperitChatArchive
import com.ai.assistance.operit.data.model.WorkspaceRenameResult
import com.ai.assistance.operit.util.LocaleUtils
import com.ai.assistance.operit.data.converter.*
import com.ai.assistance.operit.data.exporter.*
import com.google.gson.GsonBuilder
import com.google.gson.internal.Streams
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.google.gson.reflect.TypeToken
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Date
import java.util.Locale
import java.io.BufferedWriter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.io.InputStream
import java.io.InputStreamReader
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

// 仅保留这个DataStore用于存储当前聊天ID
private val Context.currentChatIdDataStore by preferencesDataStore(name = "current_chat_id")

data class ChatExportProgress(
    val isLongText: Boolean,
    val progress: Float,
    val processedCharacters: Long,
    val totalCharacters: Long,
)

data class ChatExportResult(
    val filePath: String,
    val chatCount: Int,
)

data class AddedMessageVariant(
    val selectedVariantIndex: Int,
    val message: ChatMessage,
)

class ChatHistoryManager private constructor(private val context: Context) {
    enum class TurnWrite { MESSAGE, METRICS, INTERRUPTED }

    companion object {
        private const val TAG = "ChatHistoryManager"
        private const val LOCATOR_PREVIEW_CHAR_COUNT = 48
        private const val TEXT_EXPORT_STREAMING_THRESHOLD_CHARACTER_COUNT = 4_000_000L
        private const val TEXT_EXPORT_WRITER_BUFFER_SIZE = 64 * 1024
        private const val TEXT_EXPORT_PROGRESS_UPDATE_CHARACTER_COUNT = 256 * 1024L

        @Volatile
        private var INSTANCE: ChatHistoryManager? = null

        fun getInstance(context: Context): ChatHistoryManager {
            return INSTANCE
                ?: synchronized(this) {
                    INSTANCE ?: ChatHistoryManager(context.applicationContext).also { INSTANCE = it }
                }
        }
    }

    // 使用Room数据库
    private val database = AppDatabase.getDatabase(context)
    private val chatDao = database.chatDao()
    private val messageDao = database.messageDao()
    private val contentSearch = ChatContentSearch(messageDao)
    private val messageVariantDao = database.messageVariantDao()
    private val chatContentDao = database.chatContentDao()
    private val operitArchiveJson =
        Json {
            prettyPrint = true
            encodeDefaults = true
            ignoreUnknownKeys = true
            isLenient = true
        }

    private data class ImportCounters(
        var newCount: Int = 0,
        var updatedCount: Int = 0,
        var skippedCount: Int = 0,
    )

    private sealed interface StreamImportedChat {
        data class Archive(val chat: OperitArchivedChat) : StreamImportedChat

        data class Legacy(val history: ChatHistory) : StreamImportedChat
    }

    private fun hydrateMessages(
        messageEntities: List<MessageEntity>,
        variants: List<MessageVariantEntity>,
    ): List<ChatMessage> {
        val variantsByTimestamp = variants.groupBy { it.messageTimestamp }
        return messageEntities.map { messageEntity ->
            val baseMessage = messageEntity.toChatMessage()
            val messageVariants = variantsByTimestamp[messageEntity.timestamp].orEmpty()
            val variantCount = messageVariants.size + 1
            if (messageEntity.selectedVariantIndex == 0) {
                baseMessage.copy(
                    selectedVariantIndex = 0,
                    variantCount = variantCount,
                )
            } else {
                val selectedVariant =
                    messageVariants.first { it.variantIndex == messageEntity.selectedVariantIndex }
                selectedVariant.applyTo(baseMessage, variantCount)
            }
        }
    }

    private suspend fun hydrateMessages(
        chatId: String,
        messageEntities: List<MessageEntity>,
    ): List<ChatMessage> {
        if (messageEntities.isEmpty()) {
            return emptyList()
        }
        val visibleTimestamps = messageEntities.map { it.timestamp }
        val variants = chatContentDao.getVariantsForMessages(chatId, visibleTimestamps)
        val messages = hydrateMessages(messageEntities, variants)
        if (getChatMetadata(chatId)?.characterGroupId.isNullOrBlank()) return messages
        // Non-destructive compatibility cleanup for the old generated source header.
        return messages.map { if (it.sender == "ai") it.copy(content =
            com.ai.assistance.operit.core.group.GroupTurnPolicy.cleanLegacyPrefix(it.content)) else it }
    }

    private suspend fun loadDisplayHistory(chatHistory: ChatHistory): ChatHistory {
        val messages = loadChatMessages(chatHistory.id)
        return chatHistory.copy(messages = messages)
    }

    private suspend fun loadDisplayHistories(chatHistories: List<ChatHistory>): List<ChatHistory> {
        val completeHistories = mutableListOf<ChatHistory>()
        for (chatHistory in chatHistories) {
            completeHistories.add(loadDisplayHistory(chatHistory))
        }
        return completeHistories
    }

    private suspend fun buildOperitArchivedChat(chatHistory: ChatHistory): OperitArchivedChat {
        val messageEntities = chatContentDao.getMessagesForChat(chatHistory.id)
        val variantsByTimestamp =
            chatContentDao.getVariantsForChat(chatHistory.id).groupBy { it.messageTimestamp }
        val archivedMessages =
            messageEntities.map { messageEntity ->
                val messageVariants = variantsByTimestamp[messageEntity.timestamp].orEmpty()
                OperitArchivedMessage(
                    baseMessage =
                        messageEntity.toChatMessage().copy(
                            variantCount = messageVariants.size + 1,
                        ),
                    variants = messageVariants.map(OperitArchivedMessageVariant::fromEntity),
                )
            }
        return OperitArchivedChat.fromChatHistory(chatHistory, archivedMessages)
    }

    private suspend fun exportOperitArchiveJsonStream(
        file: File,
        chatHistories: List<ChatHistory>,
    ) {
        AppLogger.d(TAG, "开始流式导出 Operit 聊天记录，共 ${chatHistories.size} 个会话，目标=${file.absolutePath}")
        BufferedWriter(
            OutputStreamWriter(FileOutputStream(file), StandardCharsets.UTF_8),
        ).use { writer ->
            writer.append("{\n")
            writer.append("  \"archiveType\": ")
            writer.append(operitArchiveJson.encodeToString(OperitChatArchive.ARCHIVE_TYPE))
            writer.append(",\n")
            writer.append("  \"formatVersion\": ${OperitChatArchive.CURRENT_FORMAT_VERSION},\n")
            writer.append("  \"exportedAt\": ${System.currentTimeMillis()},\n")
            writer.append("  \"chats\": [")

            chatHistories.forEachIndexed { index, chatHistory ->
                val archivedChat = buildOperitArchivedChat(chatHistory)
                if (index == 0) {
                    writer.append('\n')
                } else {
                    writer.append(",\n")
                }
                writer.append(operitArchiveJson.encodeToString(archivedChat))
                writer.flush()
                if ((index + 1) % 20 == 0 || index == chatHistories.lastIndex) {
                    AppLogger.d(
                        TAG,
                        "流式导出进度: ${index + 1}/${chatHistories.size}，chatId=${archivedChat.id}，messages=${archivedChat.messages.size}",
                    )
                }
            }

            if (chatHistories.isNotEmpty()) {
                writer.append('\n')
            }
            writer.append("  ]\n")
            writer.append("}\n")
        }
        AppLogger.d(TAG, "流式导出 Operit 聊天记录完成，共 ${chatHistories.size} 个会话，目标=${file.absolutePath}")
    }

    private suspend fun exportOperitArchiveCsvStream(
        file: File,
        chatHistories: List<ChatHistory>,
    ) {
        AppLogger.d(TAG, "开始导出 Operit CSV 聊天记录，共 ${chatHistories.size} 个会话，目标=${file.absolutePath}")
        BufferedWriter(
            OutputStreamWriter(FileOutputStream(file), StandardCharsets.UTF_8),
        ).use { writer ->
            ChatHistoryCsv.writeHeader(writer)
            chatHistories.forEachIndexed { index, chatHistory ->
                val archivedChat = buildOperitArchivedChat(chatHistory)
                ChatHistoryCsv.writeChat(writer, archivedChat)
                archivedChat.messages.forEachIndexed { messageIndex, archivedMessage ->
                    ChatHistoryCsv.writeMessage(
                        writer = writer,
                        chatId = archivedChat.id,
                        orderIndex = messageIndex,
                        message = archivedMessage.baseMessage,
                    )
                    archivedMessage.variants.forEach { variant ->
                        ChatHistoryCsv.writeVariant(
                            writer = writer,
                            chatId = archivedChat.id,
                            messageTimestamp = archivedMessage.baseMessage.timestamp,
                            variant = variant,
                        )
                    }
                }
                writer.flush()
                if ((index + 1) % 20 == 0 || index == chatHistories.lastIndex) {
                    AppLogger.d(
                        TAG,
                        "CSV 导出进度: ${index + 1}/${chatHistories.size}，chatId=${archivedChat.id}，messages=${archivedChat.messages.size}",
                    )
                }
            }
        }
        AppLogger.d(TAG, "CSV 导出 Operit 聊天记录完成，共 ${chatHistories.size} 个会话，目标=${file.absolutePath}")
    }

    private fun <T> decodeStreamElement(
        reader: JsonReader,
        decode: (String) -> T,
    ): T {
        val element = Streams.parse(reader)
        return decode(element.toString())
    }

    private suspend fun consumeImportedChat(
        imported: StreamImportedChat,
        existingIds: MutableSet<String>,
        counters: ImportCounters,
        importedIndex: Int,
    ) {
        when (imported) {
            is StreamImportedChat.Archive -> {
                val archivedChat = imported.chat
                if (archivedChat.messages.isEmpty()) {
                    counters.skippedCount++
                    AppLogger.w(TAG, "流式导入跳过空归档会话: index=$importedIndex, chatId=${archivedChat.id}")
                    return
                }

                val existed = existingIds.contains(archivedChat.id)
                if (existed) {
                    counters.updatedCount++
                } else {
                    counters.newCount++
                    existingIds.add(archivedChat.id)
                }

                saveArchivedChat(archivedChat)

                if (importedIndex % 20 == 0) {
                    AppLogger.d(
                        TAG,
                        "流式导入进度: index=$importedIndex, archive chatId=${archivedChat.id}, messages=${archivedChat.messages.size}, new=${counters.newCount}, updated=${counters.updatedCount}, skipped=${counters.skippedCount}",
                    )
                }
            }

            is StreamImportedChat.Legacy -> {
                val chatHistory = imported.history
                if (chatHistory.messages.isEmpty()) {
                    counters.skippedCount++
                    AppLogger.w(TAG, "流式导入跳过空会话: index=$importedIndex, chatId=${chatHistory.id}")
                    return
                }

                val existed = existingIds.contains(chatHistory.id)
                if (existed) {
                    counters.updatedCount++
                } else {
                    counters.newCount++
                    existingIds.add(chatHistory.id)
                }

                saveChatHistory(chatHistory)

                if (importedIndex % 20 == 0) {
                    AppLogger.d(
                        TAG,
                        "流式导入进度: index=$importedIndex, legacy chatId=${chatHistory.id}, messages=${chatHistory.messages.size}, new=${counters.newCount}, updated=${counters.updatedCount}, skipped=${counters.skippedCount}",
                    )
                }
            }
        }
    }

    private suspend fun importOperitChatHistoriesStream(
        inputStream: InputStream,
        existingIds: MutableSet<String>,
    ): ChatImportResult {
        val counters = ImportCounters()
        var importedIndex = 0

        JsonReader(InputStreamReader(inputStream, StandardCharsets.UTF_8)).use { reader ->
            reader.isLenient = true
            when (reader.peek()) {
                JsonToken.END_DOCUMENT -> {
                    throw Exception(context.getString(R.string.chat_history_imported_file_empty))
                }

                JsonToken.BEGIN_OBJECT -> {
                    AppLogger.d(TAG, "检测到 Operit 归档对象，开始流式导入")
                    reader.beginObject()
                    while (reader.hasNext()) {
                        when (reader.nextName()) {
                            "chats" -> {
                                reader.beginArray()
                                while (reader.hasNext()) {
                                    importedIndex++
                                    val archivedChat =
                                        decodeStreamElement(reader) {
                                            operitArchiveJson.decodeFromString<OperitArchivedChat>(it)
                                        }
                                    consumeImportedChat(
                                        StreamImportedChat.Archive(archivedChat),
                                        existingIds,
                                        counters,
                                        importedIndex,
                                    )
                                }
                                reader.endArray()
                            }

                            else -> reader.skipValue()
                        }
                    }
                    reader.endObject()
                }

                JsonToken.BEGIN_ARRAY -> {
                    AppLogger.d(TAG, "检测到旧版聊天数组，开始流式导入")
                    reader.beginArray()
                    while (reader.hasNext()) {
                        importedIndex++
                        val chatHistory =
                            decodeStreamElement(reader) {
                                operitArchiveJson.decodeFromString<ChatHistory>(it)
                            }
                        consumeImportedChat(
                            StreamImportedChat.Legacy(chatHistory),
                            existingIds,
                            counters,
                            importedIndex,
                        )
                    }
                    reader.endArray()
                }

                else -> {
                    throw Exception(context.getString(R.string.chat_history_parse_backup_failed, "unexpected json token"))
                }
            }
        }

        AppLogger.d(
            TAG,
            "流式导入完成: total=$importedIndex, new=${counters.newCount}, updated=${counters.updatedCount}, skipped=${counters.skippedCount}",
        )
        return ChatImportResult(counters.newCount, counters.updatedCount, counters.skippedCount)
    }

    init {
        // 确保数据库被初始化
        AppLogger.d(TAG, "ChatHistoryManager初始化，预加载数据库")
        // 使用独立的协程作用域触发数据库初始化
        CoroutineScope(Dispatchers.IO).launch {
            try {
                // 预先尝试执行一个简单查询
                val chats = chatDao.getAllChats().first()
                AppLogger.d(TAG, "数据库预加载完成，现有聊天数：${chats.size}")
            } catch (e: Exception) {
                AppLogger.e(TAG, "数据库预加载失败", e)
            }
        }
    }

    // 互斥锁用于同步操作
    private val globalMutex = Mutex()
    private val chatMutexes = ConcurrentHashMap<String, Mutex>()

    private fun chatMutex(chatId: String): Mutex {
        return chatMutexes.getOrPut(chatId) { Mutex() }
    }

    // DataStore键
    private object PreferencesKeys {
        val CURRENT_CHAT_ID = stringPreferencesKey("current_chat_id")
    }

    // 辅助函数：将ChatEntity转换为ChatHistory
    private fun ChatEntity.toChatHistory(): ChatHistory {
        val createdAt = Instant.ofEpochMilli(this.createdAt)
            .atZone(ZoneId.systemDefault())
            .toLocalDateTime()

        val updatedAt = Instant.ofEpochMilli(this.updatedAt)
            .atZone(ZoneId.systemDefault())
            .toLocalDateTime()

        return ChatHistory(
            id = this.id,
            title = this.title,
            messages = emptyList(), // 关键改动：不加载完整消息，以提高侧边栏性能
            createdAt = createdAt,
            updatedAt = updatedAt,
            inputTokens = this.inputTokens,
            outputTokens = this.outputTokens,
            currentWindowSize = this.currentWindowSize,
            group = this.group, // 映射group字段
            displayOrder = this.displayOrder,
            workspace = this.workspace, // 映射workspace字段
            workspaceEnv = this.workspaceEnv, // 映射workspaceEnv字段
            parentChatId = this.parentChatId, // 映射parentChatId字段
            characterCardName = this.characterCardName, // 映射characterCardName字段
            characterCardId = this.characterCardId,
            characterGroupId = this.characterGroupId, // 映射characterGroupId字段
            locked = this.locked,
            pinned = this.pinned
        )
    }

    // 获取所有聊天历史（转换为UI层需要的ChatHistory对象）
    private val _chatHistoriesFlow: Flow<List<ChatHistory>> =
        // 使用原始的Flow方式，这样可以确保数据库变化时会自动刷新
        chatDao.getAllChats().map { chatEntities ->
            // AppLogger.d(TAG, "加载聊天列表，共 ${chatEntities.size} 个聊天")

            // 使用withContext将处理移至IO线程
            kotlinx.coroutines.withContext(Dispatchers.IO) {
                val cards = CharacterCardManager.getInstance(context).getAllCharacterCards()
                chatEntities.map { resolveLegacyOwner(it, cards).toChatHistory() }
            }
        }

    // 转换为StateFlow以便共享
    val chatHistoriesFlow =
        _chatHistoriesFlow.stateIn(
            CoroutineScope(Dispatchers.IO + SupervisorJob()),
            SharingStarted.Lazily,
            emptyList()
        )

    private val selectionMutex = Mutex()

    private suspend fun resolveLegacyOwner(chat: ChatEntity, cards: List<com.ai.assistance.operit.data.model.CharacterCard>): ChatEntity {
        if (chat.characterCardId != null || !chat.characterGroupId.isNullOrBlank()) return chat
        // Pin legacy names once, before another assistant can reuse a name. Unknown owners
        // remain available in All Chats, but are never silently assigned to another assistant.
        val id = ChatOwnership.legacyCardId(chat.characterCardName, cards) ?: "unassigned:${chat.id}"
        chatDao.pinLegacyCharacterCardId(chat.id, id)
        return chatDao.getChatById(chat.id) ?: chat.copy(characterCardId = id)
    }

    suspend fun pinLegacyChatOwners() {
        val cards = CharacterCardManager.getInstance(context).getAllCharacterCards()
        chatDao.getAllChatsDirectly().forEach { resolveLegacyOwner(it, cards) }
    }

    suspend fun getChatMetadata(chatId: String): ChatHistory? {
        val chat = chatDao.getChatById(chatId) ?: return null
        val cards = CharacterCardManager.getInstance(context).getAllCharacterCards()
        return resolveLegacyOwner(chat, cards).toChatHistory()
    }

    suspend fun getAllChatMetadata(): List<ChatHistory> {
        pinLegacyChatOwners()
        return chatDao.getAllChatsDirectly().map { it.toChatHistory() }
    }

    suspend fun activateChatForPrompt(prompt: ActivePrompt) = selectionMutex.withLock {
        pinLegacyChatOwners()
        val histories = chatDao.getAllChatsDirectly().map { it.toChatHistory() }
        val current = getSelectedChatId()
        val selected = histories.firstOrNull { it.id == current && ChatOwnership.belongsTo(it, prompt) }
            ?: histories.filter { ChatOwnership.belongsTo(it, prompt) }.maxByOrNull { it.updatedAt }
        val target = selected ?: when (prompt) {
            is ActivePrompt.CharacterCard -> {
                val card = CharacterCardManager.getInstance(context).getCharacterCard(prompt.id)
                createNewChat(characterCardName = card.name, characterCardId = card.id, setAsCurrentChat = false)
            }
            is ActivePrompt.CharacterGroup -> createNewChat(characterGroupId = prompt.id, setAsCurrentChat = false)
        }
        setCurrentChatId(target.id)
    }

    suspend fun renameCharacterById(cardId: String, name: String) = chatDao.renameCharacterById(cardId, name)

    suspend fun getTotalChatCount(): Int {
        return withContext(Dispatchers.IO) { chatDao.getTotalChatCount() }
    }

    suspend fun getTotalMessageCount(): Int {
        return withContext(Dispatchers.IO) { messageDao.getTotalMessageCount() }
    }

    suspend fun getMessageCountsByChatId(): Map<String, Int> {
        return withContext(Dispatchers.IO) {
            try {
                messageDao.getMessageCountsByChatId().associate { it.chatId to it.count }
            } catch (e: Exception) {
                AppLogger.e(TAG, "Failed to get message counts by chatId", e)
                emptyMap()
            }
        }
    }

    // 角色卡聊天统计
    val characterCardStatsFlow: Flow<List<CharacterCardChatStats>> =
        chatDao.getCharacterCardChatStats()
    val characterGroupStatsFlow: Flow<List<CharacterGroupChatStats>> =
        chatDao.getCharacterGroupChatStats()

    /**
     * 根据角色卡过滤聊天历史
     * @param characterCardName 角色卡名称
     * @param isDefault 是否为默认角色卡
     * @return 过滤后的聊天历史Flow
     */
    fun getChatHistoriesByCharacterCard(
        characterCardName: String,
        isDefault: Boolean
    ): Flow<List<ChatHistory>> {
        val sourceFlow = if (isDefault) {
            // 默认角色卡：显示该角色卡名称的对话 + 所有characterCardName为null的对话
            chatDao.getChatsByCharacterCardOrNull(characterCardName)
        } else {
            // 非默认角色卡：只显示该角色卡名称的对话
            chatDao.getChatsByCharacterCard(characterCardName)
        }

        return sourceFlow.map { chatEntities ->
            kotlinx.coroutines.withContext(Dispatchers.IO) {
                chatEntities.map { it.toChatHistory() }
            }
        }
    }

    // 获取当前聊天ID
    private val _currentChatIdFlow: Flow<String?> =
        context.currentChatIdDataStore.data
            .catch { exception ->
                if (exception is IOException) {
                    emit(emptyPreferences())
                } else {
                    throw exception
                }
            }
            .map { preferences -> preferences[PreferencesKeys.CURRENT_CHAT_ID] }

    // 转换为StateFlow以便共享
    val currentChatIdFlow =
        _currentChatIdFlow.stateIn(
            CoroutineScope(Dispatchers.IO + SupervisorJob()),
            SharingStarted.Lazily,
            null
        )

    private fun validateArchivedMessageVariants(
        message: ChatMessage,
        variants: List<OperitArchivedMessageVariant>,
    ) {
        if (variants.isEmpty()) {
            return
        }

        require(message.sender == "ai") {
            "Only AI messages can contain archived variants"
        }
        require(message.selectedVariantIndex >= 0) {
            "Selected variant index must not be negative for message ${message.timestamp}"
        }

        val variantIndices = variants.map { it.variantIndex }
        require(variantIndices.all { it > 0 }) {
            "Variant indices must be positive for message ${message.timestamp}"
        }
        require(variantIndices.distinct().size == variantIndices.size) {
            "Duplicate variant indices found for message ${message.timestamp}"
        }
        require(
            message.selectedVariantIndex == 0 ||
                variantIndices.contains(message.selectedVariantIndex),
        ) {
            "Selected variant ${message.selectedVariantIndex} is missing for message ${message.timestamp}"
        }
    }

    private suspend fun saveChatHistoryInternal(
        history: ChatHistory,
        variantsByTimestamp: Map<Long, List<OperitArchivedMessageVariant>> = emptyMap(),
    ) {
        chatMutex(history.id).withLock {
            try {
                // 创建聊天实体
                val chatEntity = ChatEntity.fromChatHistory(history)

                // 保存聊天实体
                chatDao.insertChat(chatEntity)

                // 先删除该聊天的所有现有消息
                messageDao.deleteAllMessagesForChat(chatEntity.id)
                messageVariantDao.deleteAllVariantsForChat(chatEntity.id)

                // 批量插入所有消息
                val messageEntities =
                    history.messages.mapIndexed { index, message ->
                        val archivedVariants =
                            variantsByTimestamp[message.timestamp]
                                .orEmpty()
                                .sortedBy { it.variantIndex }
                        if (archivedVariants.isNotEmpty()) {
                            validateArchivedMessageVariants(message, archivedVariants)
                        }
                        MessageEntity.fromChatMessage(
                            chatEntity.id,
                            if (archivedVariants.isEmpty()) {
                                message.copy(selectedVariantIndex = 0, variantCount = 1)
                            } else {
                                message.copy(variantCount = archivedVariants.size + 1)
                            },
                            index,
                        )
                    }
                messageDao.insertMessages(messageEntities)

                val variantEntities =
                    history.messages.flatMap { message ->
                        variantsByTimestamp[message.timestamp]
                            .orEmpty()
                            .sortedBy { it.variantIndex }
                            .map { variant ->
                                variant.toEntity(
                                    chatId = chatEntity.id,
                                    messageTimestamp = message.timestamp,
                                )
                            }
                    }
                if (variantEntities.isNotEmpty()) {
                    messageVariantDao.insertVariants(variantEntities)
                }
            } catch (e: Exception) {
                throw e
            }
        }
    }

    // 保存聊天历史
    suspend fun saveChatHistory(history: ChatHistory) {
        saveChatHistoryInternal(history)
    }

    private suspend fun saveArchivedChat(history: OperitArchivedChat) {
        val variantsByTimestamp =
            history.messages.associate { archivedMessage ->
                archivedMessage.baseMessage.timestamp to archivedMessage.variants
            }
        saveChatHistoryInternal(history.toChatHistory(), variantsByTimestamp)
    }

    /** 更新聊天锁定状态 */
    suspend fun updateChatLocked(chatId: String, locked: Boolean) {
        chatMutex(chatId).withLock {
            try {
                chatDao.updateChatLocked(chatId, locked)
            } catch (e: Exception) {
                AppLogger.e(TAG, "Failed to update chat locked state for chat $chatId", e)
                throw e
            }
        }
    }

    /** 更新聊天置顶状态 */
    suspend fun updateChatPinned(chatId: String, pinned: Boolean) {
        chatMutex(chatId).withLock {
            try {
                chatDao.updateChatPinned(chatId, pinned)
            } catch (e: Exception) {
                AppLogger.e(TAG, "Failed to update chat pinned state for chat $chatId", e)
                throw e
            }
        }
    }

    private suspend fun persistMessageLocked(
        chatId: String,
        messageToPersist: ChatMessage,
        liveInput: Boolean = false,
        interrupted: Boolean = false,
        onCommittedOwner: ((String) -> Unit)? = null,
        onInserted: ((Long) -> Unit)? = null,
    ): ChatMessage {
        val nextOrderIndex = (messageDao.getMaxOrderIndex(chatId) ?: -1) + 1
        val messageEntity =
            MessageEntity.fromChatMessage(
                chatId = chatId,
                message = messageToPersist,
                orderIndex = nextOrderIndex,
            )
        // Only a new visible user row is an answer. Neither the selected UI
        // window nor a historical insertion determines the recipient.
        val caller = com.ai.assistance.operit.data.preferences.AssistantScope.callerId()
        val user = messageToPersist.sender == "user"
        val assistant = messageToPersist.sender == "ai" || messageToPersist.sender == "assistant"
        val live = liveInput && (user || assistant) && !messageToPersist.isVariantPreview &&
            messageToPersist.displayMode == com.ai.assistance.operit.data.model.ChatMessageDisplayMode.NORMAL
        var recipient: String? = null
        val rowId = if (!live) messageDao.insertMessage(messageEntity) else database.withTransaction {
            // Bulk reassignment takes the database write lock, not this chat's
            // mutex. Resolve the recipient only after taking the same lock.
            val owner = chatDao.getChatById(chatId)
            val inserted = messageDao.insertMessage(messageEntity)
            val current = chatDao.getChatById(chatId)
            val role = owner?.characterCardId
            val group = owner?.characterGroupId
            if (!group.isNullOrBlank() && current?.characterGroupId == group) {
                recipient = "group:$group"
            } else if (group.isNullOrBlank() && !role.isNullOrBlank() && !role.startsWith("group:") &&
                !role.startsWith("unassigned:") && ((user && caller == null) || caller == role) &&
                current?.characterCardId == role && current.characterGroupId.isNullOrBlank()) {
                val db = database.openHelper.writableDatabase
                recipient = role
                if (user) {
                    ContactLedger.recordInsert(db, role, chatId, messageToPersist.timestamp, null)
                } else {
                    ContactLedger.recordAuthor(db, role, chatId, inserted, messageToPersist.timestamp,
                        streaming = messageToPersist.contentStream != null)
                }
            }
            if (user) ContactLedger.recordRecipient(database.openHelper.writableDatabase, chatId, inserted,
                messageToPersist.timestamp, recipient)
            inserted
        }
        recipient?.let { target ->
            if (user && !target.startsWith("group:")) {
                ContactLedger.committed(context, target, chatId)
                com.ai.assistance.operit.core.companion.SubjectInteractionClock(context)
                    .record(target, "user", messageToPersist.timestamp)
            } else if (assistant && !target.startsWith("group:") && messageToPersist.content.isNotBlank()) {
                val clock = com.ai.assistance.operit.core.companion.SubjectInteractionClock(context)
                clock.record(target, "assistant", messageToPersist.timestamp)
                if (!interrupted && messageToPersist.contentStream == null && latestVisibleMessageAt(target, true) != null)
                    clock.record(target, "exchange", messageToPersist.timestamp)
            }
            if (!interrupted) onCommittedOwner?.invoke(target)
        }
        onInserted?.invoke(rowId)

        chatDao.getChatById(chatId)?.let { chat ->
            chatDao.updateChatMetadata(
                chatId = chatId,
                title = chat.title,
                timestamp = System.currentTimeMillis(),
                inputTokens = chat.inputTokens,
                outputTokens = chat.outputTokens,
                currentWindowSize = chat.currentWindowSize
            )
        }

        return if (liveInput) messageToPersist.copy(persistedMessageId = rowId) else messageToPersist
    }

    private suspend fun resolveAnchoredMessageLocked(
        chatId: String,
        message: ChatMessage,
        beforeTimestamp: Long?,
        afterTimestamp: Long?,
    ): ChatMessage? {
        if (beforeTimestamp == null && afterTimestamp == null) {
            val hasAnyMessages = messageDao.existsAnyMessage(chatId)
            return if (hasAnyMessages) {
                AppLogger.w(TAG, "缺少插入锚点，拒绝在非空聊天中插入消息: chatId=$chatId")
                null
            } else {
                message
            }
        }

        val beforeMessage =
            when {
                beforeTimestamp != null -> chatContentDao.getMessageByTimestamp(chatId, beforeTimestamp)
                afterTimestamp != null ->
                    chatContentDao
                        .getMessagesForChatBeforeTimestampExclusiveDesc(
                            chatId,
                            afterTimestamp,
                            1,
                        ).firstOrNull()

                else -> null
            }
        val afterMessage =
            when {
                beforeTimestamp != null && afterTimestamp == null ->
                    chatContentDao
                        .getMessagesForChatAfterTimestampExclusiveAsc(
                            chatId,
                            beforeTimestamp,
                            1,
                        ).firstOrNull()
                afterTimestamp != null -> chatContentDao.getMessageByTimestamp(chatId, afterTimestamp)
                else -> null
            }

        if (beforeTimestamp != null && beforeMessage == null) {
            AppLogger.w(
                TAG,
                "插入消息失败，未找到前置锚点: chatId=$chatId, beforeTimestamp=$beforeTimestamp",
            )
            return null
        }
        if (afterTimestamp != null && afterMessage == null) {
            AppLogger.w(
                TAG,
                "插入消息失败，未找到后置锚点: chatId=$chatId, afterTimestamp=$afterTimestamp",
            )
            return null
        }

        val actualBeforeTimestamp = beforeMessage?.timestamp
        val actualAfterTimestamp = afterMessage?.timestamp

        if (
            actualBeforeTimestamp != null &&
            actualAfterTimestamp != null &&
            actualBeforeTimestamp >= actualAfterTimestamp
        ) {
            AppLogger.w(
                TAG,
                "插入消息失败，前后锚点顺序非法: chatId=$chatId, before=$actualBeforeTimestamp, after=$actualAfterTimestamp",
            )
            return null
        }

        return when {
            actualBeforeTimestamp != null && actualAfterTimestamp != null -> {
                if (actualAfterTimestamp - actualBeforeTimestamp <= 1L) {
                    AppLogger.w(
                        TAG,
                        "插入消息失败，前后锚点时间戳间隔不足: chatId=$chatId, before=$actualBeforeTimestamp, after=$actualAfterTimestamp",
                    )
                    null
                } else {
                    message.copy(
                        timestamp =
                            actualBeforeTimestamp +
                                (actualAfterTimestamp - actualBeforeTimestamp) / 2L,
                    )
                }
            }

            actualBeforeTimestamp != null -> {
                message.copy(timestamp = actualBeforeTimestamp + 1L)
            }

            actualAfterTimestamp != null -> {
                message.copy(timestamp = actualAfterTimestamp - 1L)
            }

            else -> message
        }
    }

    suspend fun addSummaryMessageBetweenSliceNeighbors(
        chatId: String,
        message: ChatMessage,
        beforeTimestamp: Long?,
        afterTimestamp: Long?,
        expectedSource: List<ChatMessage>? = null,
    ): ChatMessage? {
        chatMutex(chatId).withLock {
            try {
                // Check and insert under the same chat write lock. A stale/edited prefix must
                // never move the marker past content that was not actually summarized.
                if (expectedSource != null) {
                    val boundary = requireNotNull(beforeTimestamp)
                    // Verify the exact reviewed timestamp window, not a potentially
                    // different "latest summary" window selected by a second query.
                    val first = expectedSource.minOfOrNull { it.timestamp }
                        ?: error(context.getString(R.string.conversation_summary_source_changed))
                    val rowsInWindow = hydrateRuntimeMessages(
                        chatId, chatContentDao.getMessagesForChatWindowAsc(chatId, first, boundary)
                    )
                    // The last summary marker starts the active window. Rows with the
                    // same timestamp but ordered before that marker were already
                    // compressed, so the validator must use the same logical window
                    // as summary planning. Newly added rows *after* it still fail.
                    val dailyContext = com.ai.assistance.operit.core.memory.DailyMemoryContext(context)
                    val currentSource = com.ai.assistance.operit.core.chat.SummaryContextSlice.activeHistory(
                        dailyContext.filter(chatId, rowsInWindow, dailyContext.boundary(chatId)?.let { cut -> minOf(cut, expectedSource.minOfOrNull { it.timestamp } ?: cut) }))
                    val mismatch = com.ai.assistance.operit.core.chat.SummaryReview.commitMismatchReason(
                        expectedSource, currentSource, boundary, afterTimestamp
                    )
                    if (mismatch != null) {
                        AppLogger.w(TAG,
                            "Summary source verification rejected: chatId=$chatId, reason=$mismatch, " +
                            "expected=${expectedSource.size}, actual=${currentSource.size}, " +
                            "before=$boundary, after=$afterTimestamp"
                        )
                        error(context.getString(R.string.conversation_summary_source_changed))
                    }
                }
                val beforeMessage =
                    when {
                        beforeTimestamp != null -> chatContentDao.getMessageByTimestamp(chatId, beforeTimestamp)
                        afterTimestamp != null ->
                            chatContentDao
                                .getMessagesForChatBeforeTimestampExclusiveDesc(
                                    chatId,
                                    afterTimestamp,
                                    1,
                                ).firstOrNull()
                        else -> null
                    }
                val afterMessage =
                    when {
                        beforeTimestamp != null && afterTimestamp == null ->
                            chatContentDao
                                .getMessagesForChatAfterTimestampExclusiveAsc(
                                    chatId,
                                    beforeTimestamp,
                                    1,
                                ).firstOrNull()
                        afterTimestamp != null -> chatContentDao.getMessageByTimestamp(chatId, afterTimestamp)
                        else -> null
                    }

                if (beforeMessage?.sender == "summary" || afterMessage?.sender == "summary") {
                    AppLogger.w(
                        TAG,
                        "相邻消息已是 summary，取消插入: chatId=$chatId, before=${beforeMessage?.timestamp}, after=${afterMessage?.timestamp}",
                    )
                    return null
                }

                val messageToPersist =
                    resolveAnchoredMessageLocked(
                        chatId = chatId,
                        message = message,
                        beforeTimestamp = beforeTimestamp,
                        afterTimestamp = afterTimestamp,
                    ) ?: return null
                val saved = persistMessageLocked(chatId, messageToPersist)
                com.ai.assistance.operit.core.memory.DailyMemoryContext(context).summary(chatId, saved, expectedSource)
                return saved
            } catch (e: Exception) {
                AppLogger.e(TAG, "Failed to add summary message between slice neighbors for chat $chatId", e)
                throw e
            }
        }
    }

    // 添加单条消息，并返回最终持久化的消息
    suspend fun addMessage(chatId: String, message: ChatMessage, onCommittedOwner: ((String) -> Unit)? = null): ChatMessage {
        val activity = ActivityNotes.current(chatId)
        var rowId: Long? = null
        val saved = chatMutex(chatId).withLock {
            try {
                persistMessageLocked(chatId, message, liveInput = true, onCommittedOwner = onCommittedOwner) { id ->
                    rowId = id
                    activity?.insertedMessage(id, message)
                }
            } catch (e: Exception) {
                AppLogger.e(TAG, "Failed to add message for chat $chatId", e)
                throw e
            }
        }
        if (activity != null) rowId?.let { ActivityNotes.savedMessage(context, activity, saved, it) }
        return saved
    }

    /** Stable trigger identity uses a reserved negative primary key, not text similarity.
     * Timestamp allocation and insertion share the existing chat lock; no model call holds it.
     */
    data class WakeMessageReceipt(val message: ChatMessage, val newlySaved: Boolean)

    suspend fun persistWakeMessage(chatId: String, role: String, trigger: String, message: ChatMessage): WakeMessageReceipt =
        withContext(Dispatchers.IO) {
            require(trigger.isNotBlank() && message.sender == "ai" && message.contentStream == null && !message.isVariantPreview)
            chatMutex(chatId).withLock {
                val receipt = database.withTransaction {
                    val metadata = requireNotNull(chatDao.getChatById(chatId))
                    require(metadata.characterCardId == role && metadata.characterGroupId.isNullOrBlank())
                    com.ai.assistance.operit.core.companion.SubjectStateBoundary.authorize(role,
                        com.ai.assistance.operit.data.preferences.AssistantScope.callerId())
                    val id = ContactLedger.wakeMessageId(role, trigger)
                    val prior = chatContentDao.activityMessage(id)
                    if (prior != null) {
                        check(prior.chatId == chatId && prior.sender == "ai" && prior.content == message.content && prior.displayMode == message.displayMode.name) {
                            "同一触发已有不同的已保存表达，禁止重复发送"
                        }
                        return@withTransaction WakeMessageReceipt(prior.toChatMessage(), false)
                    }
                    val latest = chatContentDao.getMessagesForChatDesc(chatId, 1).firstOrNull()?.timestamp ?: 0L
                    val saved = message.copy(timestamp = com.ai.assistance.operit.data.model.ChatMessageTimestampAllocator.next(
                        maxOf(System.currentTimeMillis(), Math.addExact(latest, 1L))), completedAt = System.currentTimeMillis())
                    val entity = MessageEntity.fromChatMessage(chatId, saved, (messageDao.getMaxOrderIndex(chatId) ?: -1) + 1, id)
                    messageDao.insertMessage(entity)
                    val confirmed = chatDao.getChatById(chatId)
                    check(confirmed?.characterCardId == role && confirmed.characterGroupId.isNullOrBlank()) {
                        "主动消息保存期间私聊归属已改变"
                    }
                    val db = database.openHelper.writableDatabase
                    ContactLedger.recordAuthor(db, role, chatId, id, saved.timestamp)
                    if (saved.displayMode == com.ai.assistance.operit.data.model.ChatMessageDisplayMode.NORMAL) {
                        ContactLedger.recordInsert(db, role, chatId, saved.timestamp, saved.content)
                    }
                    chatDao.updateChatMetadata(chatId, metadata.title, System.currentTimeMillis(), metadata.inputTokens, metadata.outputTokens, metadata.currentWindowSize)
                    WakeMessageReceipt(saved, true)
                }
                if (receipt.message.displayMode == com.ai.assistance.operit.data.model.ChatMessageDisplayMode.NORMAL) {
                    ContactLedger.committed(context, role, chatId)
                }
                receipt
            }
        }

    suspend fun assistantActivityDetail(role: String, id: Long, offset: Int) = withContext(Dispatchers.IO) {
        require(offset >= 0)
        com.ai.assistance.operit.core.companion.SubjectStateBoundary.authorize(role,
            com.ai.assistance.operit.data.preferences.AssistantScope.callerId())
        requireNotNull(chatContentDao.assistantActivityDetail(role, id, offset)) { "消息不存在或不属于该助手的私聊" }
    }

    suspend fun latestVisibleMessageAt(role: String, user: Boolean) = withContext(Dispatchers.IO) {
        com.ai.assistance.operit.core.companion.SubjectStateBoundary.authorize(role,
            com.ai.assistance.operit.data.preferences.AssistantScope.callerId())
        ContactLedger.latestInteraction(database.openHelper.writableDatabase, role, user)
    }

    suspend fun recentAssistantActivity(role: String) = withContext(Dispatchers.IO) {
        com.ai.assistance.operit.core.companion.SubjectStateBoundary.authorize(role,
            com.ai.assistance.operit.data.preferences.AssistantScope.callerId())
        chatContentDao.recentAssistantActivity(role)
    }

    suspend fun dreamMaterialPage(role: String, summary: Boolean, query: String, from: Long, until: Long, offset: Int, limit: Int = 12) = withContext(Dispatchers.IO) {
        com.ai.assistance.operit.core.companion.SubjectStateBoundary.authorize(role,
            com.ai.assistance.operit.data.preferences.AssistantScope.callerId())
        require(offset >= 0 && limit in 1..12)
        chatContentDao.dreamCount(role, summary, query, from, until) to
            chatContentDao.dreamPage(role, summary, query, from, until, offset, limit)
    }

    suspend fun dreamMaterialFragment(role: String, summary: Boolean, id: Long, start: Int) = withContext(Dispatchers.IO) {
        com.ai.assistance.operit.core.companion.SubjectStateBoundary.authorize(role,
            com.ai.assistance.operit.data.preferences.AssistantScope.callerId())
        require(start >= 0)
        requireNotNull(chatContentDao.dreamFragment(role, summary, "", 0L, Long.MAX_VALUE, id, start)) { "原文已删除或不属于此助手" }
    }

    suspend fun recallAssistantActivity(role: String, input: String) = withContext(Dispatchers.IO) {
        com.ai.assistance.operit.core.companion.SubjectStateBoundary.authorize(role,
            com.ai.assistance.operit.data.preferences.AssistantScope.callerId())
        val plainInput = input.replace(Regex("<attachment\\b[\\s\\S]*?</attachment>", RegexOption.IGNORE_CASE), " ")
        val terms = ChineseRecall.terms(plainInput, com.ai.assistance.operit.util.TextSegmenter.segment(plainInput)).take(4)
        val candidates = terms.flatMap { clue ->
            chatContentDao.searchAssistantUserActivity(role, clue, true) + chatContentDao.searchAssistantUserActivity(role, clue, false)
        }.distinctBy { it.messageId }
        val byId = candidates.associateBy { it.messageId }
        val ranked = ChineseRecall.rank(candidates.map { ChineseRecall.Document(it.messageId, "", it.content) }, terms)
        val relevant = RecallPlan.choose(ranked.filter { it.score >= (ranked.firstOrNull()?.score ?: 0.0) * 0.5 }
            .map { byId.getValue(it.id) }, plainInput, 3) { it.timestamp }
        val recent = if (plainInput.isBlank() || RecallPlan.need(plainInput) == RecallPlan.Need.PROGRESS)
            chatContentDao.recentAssistantActivity(role) else emptyList()
        (relevant + recent).distinctBy { it.messageId }.take(8)
    }

    /**
     * 批量更新聊天记录的顺序和分组
     * @param updatedHistories 包含更新信息的ChatHistory列表
     */
    suspend fun updateChatOrderAndGroup(updatedHistories: List<ChatHistory>) {
        globalMutex.withLock {
            try {
                val timestamp = System.currentTimeMillis()
                val entitiesToUpdate = updatedHistories.map { history ->
                    // Find the original entity to keep other fields intact
                    val originalEntity = chatDao.getChatById(history.id)
                    originalEntity?.copy(
                        displayOrder = history.displayOrder,
                        group = history.group,
                        updatedAt = timestamp
                    ) ?: ChatEntity.fromChatHistory(history.copy(updatedAt = LocalDateTime.now()))
                }
                chatDao.updateChats(entitiesToUpdate)
            } catch (e: Exception) {
                AppLogger.e(TAG, "Failed to update chat order and group", e)
                throw e
            }
        }
    }

    /**
     * 重命名分组
     * @param oldName 旧的分组名称
     * @param newName 新的分组名称
     * @param characterCardName 角色卡名称，如果为null则更新所有同名分组
     */
    suspend fun updateGroupName(oldName: String, newName: String, characterCardName: String?) {
        globalMutex.withLock {
            try {
                if (characterCardName != null) {
                    // 只更新指定角色卡下的分组（使用 SQL 批量操作）
                    chatDao.updateGroupNameForCharacter(oldName, newName, characterCardName)
                } else {
                    // 更新所有同名分组
                    chatDao.updateGroupName(oldName, newName)
                }
            } catch (e: Exception) {
                AppLogger.e(
                    TAG,
                    "Failed to rename group from $oldName to $newName (character: $characterCardName)",
                    e
                )
                throw e
            }
        }
    }

    /**
     * 删除分组
     * @param groupName 要删除的分组名称
     * @param deleteChats 是否同时删除分组下的聊天记录
     * @param characterCardName 角色卡名称，如果为null则删除所有同名分组
     */
    suspend fun deleteGroup(groupName: String, deleteChats: Boolean, characterCardName: String?) {
        globalMutex.withLock {
            try {
                if (characterCardName != null) {
                    // 只删除指定角色卡下的分组（使用 SQL 批量操作）
                    if (deleteChats) {
                        chatDao.deleteChatsInGroupForCharacter(groupName, characterCardName)
                        // 保留被锁定的聊天：仅清除锁定聊天的分组
                        chatDao.removeGroupFromLockedChatsForCharacter(groupName, characterCardName)
                    } else {
                        chatDao.removeGroupFromChatsForCharacter(groupName, characterCardName)
                    }
                } else {
                    // 删除所有同名分组
                    if (deleteChats) {
                        chatDao.deleteChatsInGroup(groupName)
                        // 保留被锁定的聊天：仅清除锁定聊天的分组
                        chatDao.removeGroupFromLockedChats(groupName)
                    } else {
                        chatDao.removeGroupFromChats(groupName)
                    }
                }
            } catch (e: Exception) {
                AppLogger.e(
                    TAG,
                    "Failed to delete group $groupName (deleteChats: $deleteChats, character: $characterCardName)",
                    e
                )
                throw e
            }
        }
    }

    /**
     * 删除单条消息.
     * @param chatId 聊天ID
     * @param timestamp 消息时间戳
     */
    suspend fun deleteMessage(chatId: String, timestamp: Long, messageId: Long? = null): Boolean {
        return chatMutex(chatId).withLock {
            database.withTransaction {
                val db = database.openHelper.writableDatabase
                // Live messages may not have been reloaded from Room. A bare
                // timestamp identifies a row only if it is unique in this chat.
                val id = messageId ?: db.query("SELECT messageId FROM messages WHERE chatId=? AND timestamp=? LIMIT 2",
                    arrayOf<Any>(chatId, timestamp)).use { rows ->
                    if (!rows.moveToFirst()) return@withTransaction false
                    val only = rows.getLong(0)
                    if (rows.moveToNext()) return@withTransaction false
                    only
                }
                val key = arrayOf<Any>(chatId, timestamp, id)
                val isAssistant = db.query("SELECT sender FROM messages WHERE chatId=? AND timestamp=? AND messageId=?", key).use {
                    if (!it.moveToFirst()) return@withTransaction false
                    it.getString(0) == "ai"
                }
                db.execSQL("DELETE FROM messages WHERE chatId=? AND timestamp=? AND messageId=?", key)
                // Variant rows predate persistent display IDs. Do not orphan a
                // surviving assistant at the same instant by deleting its choices.
                if (isAssistant && !db.query("SELECT 1 FROM messages WHERE chatId=? AND timestamp=? AND sender='ai' LIMIT 1",
                        arrayOf<Any>(chatId, timestamp)).use { it.moveToFirst() }) {
                    messageVariantDao.deleteVariantsForMessage(chatId, timestamp)
                }
                chatDao.getChatById(chatId)?.let { chat ->
                    chatDao.updateChatMetadata(
                        chatId = chatId,
                        title = chat.title,
                        timestamp = System.currentTimeMillis(),
                        inputTokens = chat.inputTokens,
                        outputTokens = chat.outputTokens,
                        currentWindowSize = chat.currentWindowSize
                    )
                }
                true
            }
        }
    }

    suspend fun deleteMessageVariant(
        chatId: String,
        messageTimestamp: Long,
        variantIndex: Int,
    ) {
        chatMutex(chatId).withLock {
            try {
                database.withTransaction {
                    val baseMessage =
                        chatContentDao.getMessageByTimestamp(chatId, messageTimestamp)
                            ?: throw IllegalArgumentException(
                                "Message $messageTimestamp does not exist in chat $chatId",
                            )
                    if (baseMessage.sender != "ai") {
                        throw IllegalArgumentException("Only AI messages can delete variants")
                    }

                    val variants =
                        chatContentDao.getVariantsForMessage(chatId, messageTimestamp)
                            .sortedBy { it.variantIndex }
                    if (variants.isEmpty()) {
                        throw IllegalStateException("Message $messageTimestamp has no deletable variants")
                    }

                    if (variantIndex == 0) {
                        val replacementVariant =
                            variants.firstOrNull()
                                ?: throw IllegalStateException(
                                    "Message $messageTimestamp has no replacement variant",
                                )
                        val promotedBaseMessage =
                            baseMessage.copy(
                                content = replacementVariant.content,
                                roleName = replacementVariant.roleName.ifBlank { baseMessage.roleName },
                                selectedVariantIndex = 0,
                                provider = replacementVariant.provider,
                                modelName = replacementVariant.modelName,
                                inputTokens = replacementVariant.inputTokens,
                                outputTokens = replacementVariant.outputTokens,
                                cachedInputTokens = replacementVariant.cachedInputTokens,
                                sentAt = replacementVariant.sentAt,
                                outputDurationMs = replacementVariant.outputDurationMs,
                                waitDurationMs = replacementVariant.waitDurationMs,
                                completedAt = replacementVariant.completedAt,
                            )
                        ContactLedger.replacedOriginal(database.openHelper.writableDatabase, baseMessage.messageId)
                        messageDao.updateMessage(promotedBaseMessage)
                        messageVariantDao.deleteVariant(
                            chatId = chatId,
                            messageTimestamp = messageTimestamp,
                            variantIndex = replacementVariant.variantIndex,
                        )
                        variants
                            .asSequence()
                            .filter { it.variantIndex > replacementVariant.variantIndex }
                            .forEach { variant ->
                                messageVariantDao.updateVariant(
                                    variant.copy(variantIndex = variant.variantIndex - 1),
                                )
                            }
                    } else {
                        val targetVariant =
                            variants.firstOrNull { it.variantIndex == variantIndex }
                                ?: throw IllegalArgumentException(
                                    "Variant $variantIndex does not exist for message $messageTimestamp",
                                )
                        messageVariantDao.deleteVariant(
                            chatId = chatId,
                            messageTimestamp = messageTimestamp,
                            variantIndex = targetVariant.variantIndex,
                        )
                        variants
                            .asSequence()
                            .filter { it.variantIndex > targetVariant.variantIndex }
                            .forEach { variant ->
                                messageVariantDao.updateVariant(
                                    variant.copy(variantIndex = variant.variantIndex - 1),
                                )
                            }
                        val newSelectedVariantIndex =
                            when {
                                variants.any { it.variantIndex > targetVariant.variantIndex } -> targetVariant.variantIndex
                                else -> (targetVariant.variantIndex - 1).coerceAtLeast(0)
                            }
                        messageDao.updateSelectedVariantIndex(
                            chatId = chatId,
                            timestamp = messageTimestamp,
                            selectedVariantIndex = newSelectedVariantIndex,
                        )
                    }

                    chatDao.getChatById(chatId)?.let { chat ->
                        chatDao.updateChatMetadata(
                            chatId = chatId,
                            title = chat.title,
                            timestamp = System.currentTimeMillis(),
                            inputTokens = chat.inputTokens,
                            outputTokens = chat.outputTokens,
                            currentWindowSize = chat.currentWindowSize,
                        )
                    }
                }
            } catch (e: Exception) {
                AppLogger.e(
                    TAG,
                    "Failed to delete variant $variantIndex for message $messageTimestamp in chat $chatId",
                    e,
                )
                throw e
            }
        }
    }

    /** Manual edits never upsert. Verify the selected version and its original
     * text under the write lock, then change only that version's body. */
    suspend fun editMessage(chatId: String, original: ChatMessage, edited: ChatMessage): ChatMessage {
        require(original.timestamp == edited.timestamp && original.sender == edited.sender &&
            original.persistedMessageId == edited.persistedMessageId &&
            original.selectedVariantIndex == edited.selectedVariantIndex) { "编辑目标已变化" }
        return chatMutex(chatId).withLock {
            database.withTransaction {
                val db = database.openHelper.writableDatabase
                val id = original.persistedMessageId ?: db.query(
                    "SELECT messageId FROM messages WHERE chatId=? AND timestamp=? LIMIT 2",
                    arrayOf<Any>(chatId, original.timestamp)
                ).use { rows ->
                    check(rows.moveToFirst()) { "原消息不存在" }
                    val only = rows.getLong(0)
                    check(!rows.moveToNext()) { "同一时间有多条消息，请重新打开后选择" }
                    only
                }
                val row = checkNotNull(chatContentDao.activityMessage(id)) { "原消息不存在" }
                check(row.chatId == chatId && row.timestamp == original.timestamp && row.sender == original.sender &&
                    row.selectedVariantIndex == original.selectedVariantIndex) { "原消息或所选版本已变化" }
                val variant = if (row.selectedVariantIndex == 0) null else checkNotNull(
                    chatContentDao.getVariantForMessage(chatId, row.timestamp, row.selectedVariantIndex)
                ) { "原版本已不存在" }
                val body = variant?.content ?: row.content
                check(body == original.content || (row.sender == "ai" &&
                    !chatDao.getChatById(chatId)?.characterGroupId.isNullOrBlank() &&
                    com.ai.assistance.operit.core.group.GroupTurnPolicy.cleanLegacyPrefix(body) == original.content)) {
                    "原消息已修改，请重新打开"
                }
                if (variant == null) {
                    if (row.sender == "ai" || row.sender == "assistant") ContactLedger.prepareEdit(db)
                    messageDao.updateMessage(row.copy(content = edited.content))
                } else messageVariantDao.updateVariant(variant.copy(content = edited.content))
                original.copy(content = edited.content, contentStream = null, persistedMessageId = id)
            }
        }
    }

    /** A usage callback owns only the metrics of its committed row. An edit,
     * deletion or window change must not turn that callback into a new input. */
    private suspend fun updateTurnMetrics(chatId: String, message: ChatMessage): ChatMessage? {
        val id = message.persistedMessageId ?: return null
        return chatMutex(chatId).withLock {
            database.withTransaction {
                val row = chatContentDao.activityMessage(id) ?: return@withTransaction null
                if (row.chatId != chatId || row.sender != message.sender || row.timestamp != message.timestamp ||
                    row.selectedVariantIndex != 0 || message.sentAt <= 0L ||
                    (row.sentAt != 0L && row.sentAt != message.sentAt)) return@withTransaction null
                val saved = row.copy(
                    inputTokens = message.inputTokens,
                    outputTokens = message.outputTokens,
                    cachedInputTokens = message.cachedInputTokens,
                    sentAt = message.sentAt,
                    waitDurationMs = message.waitDurationMs,
                    outputDurationMs = message.outputDurationMs,
                    completedAt = if (row.sender == "user") row.completedAt else message.completedAt,
                )
                if (row == saved) return@withTransaction null
                messageDao.updateMessage(saved)
                saved.toChatMessage()
            }
        }
    }

    // 更新现有消息
    suspend fun updateMessage(chatId: String, message: ChatMessage, write: TurnWrite = TurnWrite.MESSAGE,
                              onCommittedOwner: ((String) -> Unit)? = null): ChatMessage? {
        if (write == TurnWrite.METRICS) return updateTurnMetrics(chatId, message)
        val interrupted = write == TurnWrite.INTERRUPTED
        val activity = ActivityNotes.current(chatId)
        var rowId: Long? = null
        chatMutex(chatId).withLock {
            try {
                // 找到相应的消息实体
                val target = message.persistedMessageId
                val existingMessage = if (target == null) chatContentDao.getMessageByTimestamp(chatId, message.timestamp)
                    else chatContentDao.activityMessage(target)?.takeIf {
                        it.chatId == chatId && it.timestamp == message.timestamp && it.sender == message.sender &&
                            it.selectedVariantIndex == message.selectedVariantIndex
                    } ?: return@withLock

                if (existingMessage != null) {
                    rowId = existingMessage.messageId
                    if (message.selectedVariantIndex > 0) {
                        val existingVariant =
                            chatContentDao.getVariantForMessage(
                                chatId,
                                message.timestamp,
                                message.selectedVariantIndex,
                            ) ?: throw IllegalStateException(
                                "Missing variant ${message.selectedVariantIndex} for message ${message.timestamp}",
                            )
                        messageVariantDao.updateVariant(
                            MessageVariantEntity.fromChatMessage(
                                chatId = chatId,
                                messageTimestamp = message.timestamp,
                                variantIndex = message.selectedVariantIndex,
                                message = message,
                                variantId = existingVariant.variantId,
                            )
                        )
                        messageDao.updateSelectedVariantIndex(
                            chatId,
                            message.timestamp,
                            message.selectedVariantIndex,
                        )
                        chatDao.getChatById(chatId)?.let { chat ->
                            chatDao.updateChatMetadata(
                                chatId = chatId,
                                title = chat.title,
                                timestamp = System.currentTimeMillis(),
                                inputTokens = chat.inputTokens,
                                outputTokens = chat.outputTokens,
                                currentWindowSize = chat.currentWindowSize
                            )
                        }
                        return@withLock
                    }

                    val shouldUpdateChatMetadata =
                        message.contentStream == null ||
                            (existingMessage.content.isEmpty() && message.content.isNotEmpty())
                    val updatedMessageEntity =
                        MessageEntity.fromChatMessage(
                            chatId = chatId,
                            message = message,
                            orderIndex = existingMessage.orderIndex,
                            messageId = existingMessage.messageId
                        )
                    val writer = com.ai.assistance.operit.data.preferences.AssistantScope.callerId()
                    if (existingMessage.sender == "ai" || existingMessage.sender == "assistant") {
                        val owner = database.withTransaction {
                            val db = database.openHelper.writableDatabase
                            val id = existingMessage.messageId
                            ContactLedger.prepareEdit(db)
                            val streamWriter = writer?.takeIf {
                                existingMessage.sender == message.sender &&
                                    message.displayMode == com.ai.assistance.operit.data.model.ChatMessageDisplayMode.NORMAL &&
                                    (interrupted || message.contentStream != null || message.completedAt > 0) &&
                                    ContactLedger.ownsStream(db, it, chatId, id, message.timestamp)
                            }
                            // Retire the marker before a changed body clears its old
                            // author, including the first chunk after a transfer.
                            if (streamWriter == null && writer != null && target != null &&
                                (message.contentStream != null || interrupted || message.completedAt > 0L)) {
                                ContactLedger.closeStream(db, id, writer, chatId, message.timestamp)
                            }
                            messageDao.updateMessage(updatedMessageEntity)
                            if (streamWriter != null) ContactLedger.advanceStream(db, id, streamWriter, message.contentStream != null)
                            // Group replies have their own author proof in GroupProvenance.
                            streamWriter ?: if (message.contentStream == null)
                                chatDao.getChatById(chatId)?.characterGroupId?.takeIf { it.isNotBlank() }?.let { "group:$it" }
                            else null
                        }
                        if (!interrupted && owner != null && message.contentStream == null) {
                            if (!owner.startsWith("group:") && message.content.isNotBlank() &&
                                latestVisibleMessageAt(owner, true) != null) {
                                com.ai.assistance.operit.core.companion.SubjectInteractionClock(context)
                                    .record(owner, "exchange", message.timestamp)
                            }
                            onCommittedOwner?.invoke(owner)
                        }
                    } else {
                        messageDao.updateMessage(updatedMessageEntity)
                    }

                    if (shouldUpdateChatMetadata) {
                        // 更新聊天元数据时间戳
                        val chat = chatDao.getChatById(chatId)
                        if (chat != null) {
                            chatDao.updateChatMetadata(
                                chatId = chatId,
                                title = chat.title,
                                timestamp = System.currentTimeMillis(),
                                inputTokens = chat.inputTokens,
                                outputTokens = chat.outputTokens,
                                currentWindowSize = chat.currentWindowSize
                            )
                        }
                    }
                } else {
                    persistMessageLocked(chatId, message, liveInput = true, interrupted = interrupted,
                        onCommittedOwner = onCommittedOwner) { id ->
                        rowId = id
                        activity?.insertedMessage(id, message)
                    }
                }
            } catch (e: Exception) {
                throw e
            }
        }
        if (!interrupted && activity != null) rowId?.let { ActivityNotes.savedMessage(context, activity, message, it) }
        return rowId?.let { message.copy(persistedMessageId = it) }
    }

    suspend fun setMessageFavorite(chatId: String, timestamp: Long, isFavorite: Boolean) {
        chatMutex(chatId).withLock {
            try {
                val existingMessage =
                    chatContentDao.getMessageByTimestamp(chatId, timestamp) ?: return@withLock
                if (existingMessage.isFavorite == isFavorite) {
                    return@withLock
                }
                messageDao.updateMessageFavorite(chatId, timestamp, isFavorite)
            } catch (e: Exception) {
                AppLogger.e(
                    TAG,
                    "Failed to update favorite state for message $timestamp in chat $chatId",
                    e,
                )
                throw e
            }
        }
    }

    suspend fun addMessageVariant(
        chatId: String,
        messageTimestamp: Long,
        message: ChatMessage,
    ): AddedMessageVariant {
        return chatMutex(chatId).withLock {
            val baseMessage =
                chatContentDao.getMessageByTimestamp(chatId, messageTimestamp)
                    ?: throw IllegalArgumentException("Message $messageTimestamp does not exist in chat $chatId")
            if (baseMessage.sender != "ai") {
                throw IllegalArgumentException("Only AI messages can have regenerated variants")
            }
            val nextVariantIndex =
                chatContentDao.getVariantsForMessage(chatId, messageTimestamp).size + 1
            val variant =
                MessageVariantEntity.fromChatMessage(
                    chatId = chatId,
                    messageTimestamp = messageTimestamp,
                    variantIndex = nextVariantIndex,
                    message = message.copy(selectedVariantIndex = nextVariantIndex, variantCount = nextVariantIndex),
                )
            messageVariantDao.insertVariant(variant)
            val persistedMessage = variant.applyTo(baseMessage.toChatMessage(), nextVariantIndex)
            messageDao.updateSelectedVariantIndex(chatId, messageTimestamp, nextVariantIndex)
            chatDao.getChatById(chatId)?.let { chat ->
                chatDao.updateChatMetadata(
                    chatId = chatId,
                    title = chat.title,
                    timestamp = System.currentTimeMillis(),
                    inputTokens = chat.inputTokens,
                    outputTokens = chat.outputTokens,
                    currentWindowSize = chat.currentWindowSize
                )
            }
            AddedMessageVariant(
                selectedVariantIndex = nextVariantIndex,
                message = persistedMessage,
            )
        }
    }

    suspend fun selectMessageVariant(
        chatId: String,
        messageTimestamp: Long,
        selectedVariantIndex: Int,
    ) {
        chatMutex(chatId).withLock {
            chatContentDao.getMessageByTimestamp(chatId, messageTimestamp)
                ?: throw IllegalArgumentException("Message $messageTimestamp does not exist in chat $chatId")
            if (selectedVariantIndex > 0) {
                chatContentDao.getVariantForMessage(chatId, messageTimestamp, selectedVariantIndex)
                    ?: throw IllegalArgumentException(
                        "Variant $selectedVariantIndex does not exist for message $messageTimestamp",
                    )
            }
            messageDao.updateSelectedVariantIndex(chatId, messageTimestamp, selectedVariantIndex)
        }
    }

    /**
     * 从数据库中删除指定时间戳之后的所有消息。 这需要您在MessageDao中添加相应的@Query。
     *
     * 示例:
     * ```
     * @Query("DELETE FROM messages WHERE chatId = :chatId AND timestamp >= :timestamp")
     * suspend fun deleteMessagesFrom(chatId: String, timestamp: Long)
     * ```
     */
    suspend fun deleteMessagesFrom(chatId: String, timestamp: Long) {
        chatMutex(chatId).withLock {
            try {
                AppLogger.d(TAG, "正在从数据库删除消息. ChatId: $chatId, Timestamp >=: $timestamp")
                messageVariantDao.deleteVariantsFrom(chatId, timestamp)
                messageDao.deleteMessagesFrom(chatId, timestamp)
                AppLogger.d(TAG, "后续消息从数据库删除成功.")
                // 更新聊天元数据时间戳
                chatDao.getChatById(chatId)?.let { chat ->
                    chatDao.updateChatMetadata(
                        chatId = chatId,
                        title = chat.title,
                        timestamp = System.currentTimeMillis(),
                        inputTokens = chat.inputTokens,
                        outputTokens = chat.outputTokens,
                        currentWindowSize = chat.currentWindowSize
                    )
                }
            } catch (e: Exception) {
                AppLogger.e(TAG, "从 $timestamp 开始为聊天 $chatId 删除消息失败", e)
                throw e
            }
        }
    }

    /**
     * 清除一个聊天中的所有消息，但保留聊天本身。
     *
     * 这需要您在MessageDao中添加相应的@Query。
     * ```
     * @Query("DELETE FROM messages WHERE chatId = :chatId")
     * suspend fun deleteAllMessagesForChat(chatId: String)
     * ```
     */
    suspend fun clearChatMessages(chatId: String) {
        chatMutex(chatId).withLock {
            try {
                messageVariantDao.deleteAllVariantsForChat(chatId)
                messageDao.deleteAllMessagesForChat(chatId)
                // 更新聊天元数据
                chatDao.getChatById(chatId)?.let { chat ->
                    chatDao.updateChatMetadata(
                        chatId = chatId,
                        title = chat.title,
                        timestamp = System.currentTimeMillis(),
                        inputTokens = 0,
                        outputTokens = 0,
                        currentWindowSize = 0
                    )
                }
            } catch (e: Exception) {
                AppLogger.e(TAG, "为聊天 $chatId 清除消息失败", e)
                throw e
            }
        }
    }

    // 更新聊天标题
    suspend fun updateChatTitle(chatId: String, title: String) {
        chatMutex(chatId).withLock {
            try {
                chatDao.updateChatTitle(chatId, title)
            } catch (e: Exception) {
                AppLogger.e(TAG, "Failed to update chat title for chat $chatId", e)
                throw e
            }
        }
    }

    // 更新聊天绑定的角色卡
    suspend fun updateChatCharacterCardName(chatId: String, characterCardName: String?) {
        chatMutex(chatId).withLock {
            try {
                val owner = ChatOwnership.legacyCardId(characterCardName, CharacterCardManager.getInstance(context).getAllCharacterCards())
                requireNotNull(owner) { "请选择唯一的助手" }
                chatDao.setChatOwner(chatId, characterCardName, owner, null)
            } catch (e: Exception) {
                AppLogger.e(TAG, "Failed to update chat character card for chat $chatId", e)
                throw e
            }
        }
    }

    // 更新聊天的token计数
    suspend fun updateChatTokenCounts(
        chatId: String,
        inputTokens: Long,
        outputTokens: Long,
        currentWindowSize: Long
    ) {
        chatMutex(chatId).withLock {
            try {
                val chat = chatDao.getChatById(chatId)
                if (chat != null) {
                    chatDao.updateChatMetadata(
                        chatId = chatId,
                        title = chat.title,
                        timestamp = System.currentTimeMillis(),
                        inputTokens = inputTokens,
                        outputTokens = outputTokens,
                        currentWindowSize = currentWindowSize
                    )
                }
            } catch (e: Exception) {
                throw e
            }
        }
    }

    // 设置当前聊天ID
    suspend fun getSelectedChatId(): String? =
        context.currentChatIdDataStore.data.first()[PreferencesKeys.CURRENT_CHAT_ID]

    suspend fun setCurrentChatId(chatId: String) {
        getChatMetadata(chatId)?.let { com.ai.assistance.operit.core.companion.AssistantWindowRouter.selected(context, it) }
        context.currentChatIdDataStore.edit { preferences ->
            preferences[PreferencesKeys.CURRENT_CHAT_ID] = chatId
        }
    }

    // 清除当前聊天ID
    suspend fun clearCurrentChatId() {
        context.currentChatIdDataStore.edit { preferences ->
            preferences.remove(PreferencesKeys.CURRENT_CHAT_ID)
        }
    }

    // 检查聊天是否存在
    suspend fun chatExists(chatId: String): Boolean {
        return kotlinx.coroutines.withContext(Dispatchers.IO) {
            try {
                chatDao.getChatById(chatId) != null
            } catch (e: Exception) {
                AppLogger.e(TAG, "Failed to check chat existence for chat $chatId", e)
                false
            }
        }
    }

    suspend fun canDeleteChatHistory(chatId: String): Boolean {
        return withContext(Dispatchers.IO) {
            try {
                val chat = chatDao.getChatById(chatId)
                chat != null && chat.locked != true
            } catch (e: Exception) {
                AppLogger.e(TAG, "Failed to check whether chat $chatId can be deleted", e)
                false
            }
        }
    }

    // 删除聊天历史
    suspend fun deleteChatHistory(chatId: String): Boolean {
        chatMutex(chatId).withLock {
            try {
                val chat = chatDao.getChatById(chatId)
                if (chat?.locked == true) {
                    AppLogger.w(TAG, "Chat $chatId is locked; skip deletion")
                    return false
                }
                if (chat == null) {
                    return false
                }
                // 删除聊天实体（级联删除所有消息）
                chatDao.deleteChat(chatId)
                com.ai.assistance.operit.core.companion.AssistantWindowRouter.removed(context, chat.toChatHistory())

                // 如果删除的是当前聊天，清除当前聊天ID
                val currentChatId = currentChatIdFlow.first()
                if (currentChatId == chatId) {
                    context.currentChatIdDataStore.edit { preferences ->
                        preferences.remove(PreferencesKeys.CURRENT_CHAT_ID)
                    }
                }
                return true
            } catch (e: Exception) {
                throw e
            }
        }
    }

    // 创建新对话
    suspend fun createNewChat(
        group: String? = null,
        inheritGroupFromChatId: String? = null,
        characterCardName: String? = null,
        characterGroupId: String? = null,
        setAsCurrentChat: Boolean = true,
        characterCardId: String? = null
    ): ChatHistory {
        val dateTime = LocalDateTime.now()
        val formattedTime =
            "${dateTime.hour}:${
                dateTime.minute.toString().padStart(2, '0')
            }:${dateTime.second.toString().padStart(2, '0')}"

        val localizedContext = LocaleUtils.getLocalizedContext(context)

        // 确定新对话的分组
        val finalGroup = when {
            // 如果显式指定了分组，使用指定的分组
            group != null -> group
            // 如果要继承分组，尝试从指定的对话获取分组
            inheritGroupFromChatId != null -> {
                chatDao.getChatById(inheritGroupFromChatId)?.group
            }
            // 默认为空分组（不分组）
            else -> null
        }

        val newHistory =
            ChatHistory(
                title = "${localizedContext.getString(R.string.new_conversation)} $formattedTime",
                messages = listOf<ChatMessage>(),
                inputTokens = 0,
                outputTokens = 0,
                group = finalGroup,
                characterCardName = characterCardName, // 使用传入的角色卡名称，如果为null则不绑定
                characterGroupId = characterGroupId,
                characterCardId = if (characterGroupId != null) null else {
                    characterCardId ?: requireNotNull(ChatOwnership.legacyCardId(characterCardName, CharacterCardManager.getInstance(context).getAllCharacterCards())) { "请选择唯一的助手" }
                }
            )

        // 保存新聊天
        val chatEntity = ChatEntity.fromChatHistory(newHistory)
        chatDao.insertChat(chatEntity)

        // 设置为当前聊天
        if (setAsCurrentChat) {
            setCurrentChatId(newHistory.id)
        }

        return newHistory
    }

    /** 更新聊天工作区 */
    suspend fun updateChatWorkspace(chatId: String, workspace: String?, workspaceEnv: String?) {
        chatMutex(chatId).withLock {
            try {
                chatDao.updateChatWorkspace(chatId, workspace, workspaceEnv)
            } catch (e: Exception) {
                AppLogger.e(TAG, "Failed to update chat workspace for chat $chatId", e)
                throw e
            }
        }
    }

    suspend fun renameManagedWorkspace(
        chatId: String,
        newWorkspaceName: String
    ): WorkspaceRenameResult {
        chatMutex(chatId).withLock {
            val trimmedName = newWorkspaceName.trim()
            if (trimmedName.isEmpty()) {
                throw IllegalArgumentException(context.getString(R.string.workspace_rename_name_empty))
            }
            if (
                trimmedName == "." ||
                trimmedName == ".." ||
                trimmedName.contains('/') ||
                trimmedName.contains('\\')
            ) {
                throw IllegalArgumentException(context.getString(R.string.workspace_rename_name_invalid))
            }

            val chat = chatDao.getChatById(chatId)
                ?: throw IllegalStateException(context.getString(R.string.workspace_rename_chat_missing))
            val workspacePath = chat.workspace
                ?: throw IllegalStateException(context.getString(R.string.chat_not_bound_to_workspace))
            if (!chat.workspaceEnv.isNullOrBlank()) {
                throw IllegalStateException(
                    context.getString(R.string.workspace_rename_only_managed_supported)
                )
            }

            val workspaceRoot = File(context.filesDir, "workspace").apply { mkdirs() }.canonicalFile
            val sourceDir = File(workspacePath).canonicalFile
            if (!sourceDir.exists() || !sourceDir.isDirectory) {
                throw IllegalStateException(context.getString(R.string.workspace_directory_invalid))
            }
            if (sourceDir.parentFile?.canonicalFile != workspaceRoot) {
                throw IllegalStateException(
                    context.getString(R.string.workspace_rename_only_managed_supported)
                )
            }

            val targetDir = File(workspaceRoot, trimmedName).canonicalFile
            if (targetDir.parentFile?.canonicalFile != workspaceRoot) {
                throw IllegalArgumentException(context.getString(R.string.workspace_rename_name_invalid))
            }
            if (targetDir != sourceDir && targetDir.exists()) {
                throw IllegalArgumentException(context.getString(R.string.workspace_rename_name_exists))
            }

            if (targetDir != sourceDir && !sourceDir.renameTo(targetDir)) {
                throw IOException(context.getString(R.string.workspace_rename_failed))
            }

            chatDao.updateChatTitleAndWorkspace(
                chatId = chatId,
                title = trimmedName,
                workspace = targetDir.absolutePath,
                workspaceEnv = chat.workspaceEnv
            )

            return WorkspaceRenameResult(
                workspacePath = targetDir.absolutePath,
                workspaceEnv = chat.workspaceEnv,
                workspaceName = trimmedName
            )
        }
    }

    // 更新聊天分组
    suspend fun updateChatGroup(chatId: String, group: String?) {
        chatMutex(chatId).withLock {
            try {
                chatDao.updateChatGroup(chatId, group)
            } catch (e: Exception) {
                AppLogger.e(TAG, "Failed to update chat group for chat $chatId", e)
                throw e
            }
        }
    }

    suspend fun getChatTitle(chatId: String): String? {
        return kotlinx.coroutines.withContext(Dispatchers.IO) {
            try {
                chatDao.getChatById(chatId)?.title
            } catch (e: Exception) {
                AppLogger.e(TAG, "Failed to get chat title for chat $chatId", e)
                null
            }
        }
    }

    // 直接加载聊天消息
    suspend fun loadChatMessages(chatId: String): List<ChatMessage> {
        return kotlinx.coroutines.withContext(Dispatchers.IO) {
            try {
                // AppLogger.d(TAG, "直接从数据库加载聊天 $chatId 的消息")
                val messageEntities = chatContentDao.getMessagesForChat(chatId)
                // AppLogger.d(TAG, "聊天 $chatId 共加载 ${messages.size} 条消息")
                hydrateMessages(chatId, messageEntities)
            } catch (e: Exception) {
                AppLogger.e(TAG, "加载聊天消息失败", e)
                emptyList()
            }
        }
    }

    suspend fun loadChatMessages(
        chatId: String,
        order: String? = null,
        limit: Int? = null
    ): List<ChatMessage> {
        return kotlinx.coroutines.withContext(Dispatchers.IO) {
            try {
                val normalizedOrder = order?.trim()?.lowercase()
                val effectiveLimit = limit?.coerceAtLeast(1)

                val messageEntities = when (normalizedOrder) {
                    "desc" -> {
                        if (effectiveLimit != null) {
                            chatContentDao.getMessagesForChatDesc(chatId, effectiveLimit)
                        } else {
                            chatContentDao.getMessagesForChat(chatId).asReversed()
                        }
                    }

                    else -> {
                        if (effectiveLimit != null) {
                            chatContentDao.getMessagesForChatAsc(chatId, effectiveLimit)
                        } else {
                            chatContentDao.getMessagesForChat(chatId)
                        }
                    }
                }

                hydrateMessages(chatId, messageEntities)
            } catch (e: Exception) {
                AppLogger.e(TAG, "加载聊天消息失败", e)
                emptyList()
            }
        }
    }

    suspend fun loadChatMessagesRange(
        chatId: String,
        order: String? = null,
        start: Int,
        end: Int,
    ): List<ChatMessage> {
        return kotlinx.coroutines.withContext(Dispatchers.IO) {
            try {
                val normalizedOrder = order?.trim()?.lowercase()
                val limit = end - start + 1

                val messageEntities = when (normalizedOrder) {
                    "desc" -> chatContentDao.getMessagesForChatDescRange(chatId, start, limit)
                    else -> chatContentDao.getMessagesForChatAscRange(chatId, start, limit)
                }

                hydrateMessages(chatId, messageEntities)
            } catch (e: Exception) {
                AppLogger.e(TAG, "按区间加载聊天消息失败", e)
                emptyList()
            }
        }
    }

    suspend fun searchChatContent(query: String): Map<String, ChatContentMatch> =
        withContext(Dispatchers.IO) { contentSearch.acrossChats(query) }

    suspend fun searchChatIdsByContent(query: String): Set<String> = searchChatContent(query).keys

    /**
     * 创建对话分支
     * @param parentChatId 父对话ID
     * @param upToMessageTimestamp 复制消息到指定时间戳（包含该时间戳的消息）
     * @return 新创建的分支对话
     */
    suspend fun createBranch(
        parentChatId: String,
        upToMessageTimestamp: Long? = null
    ): ChatHistory {
        return globalMutex.withLock {
            try {
                // 获取父对话
                val parentChat = getChatMetadata(parentChatId)
                    ?: throw IllegalArgumentException(context.getString(R.string.chat_history_parent_not_exist, parentChatId))

                val branchEntity =
                    ChatEntity(
                        title = parentChat.title,
                        inputTokens = parentChat.inputTokens,
                        outputTokens = parentChat.outputTokens,
                        currentWindowSize = parentChat.currentWindowSize,
                        group = parentChat.group,
                        workspace = parentChat.workspace,
                        workspaceEnv = parentChat.workspaceEnv,
                        parentChatId = parentChatId,
                        characterCardName = parentChat.characterCardName,
                        characterCardId = parentChat.characterCardId,
                        characterGroupId = parentChat.characterGroupId,
                        locked = false,
                        pinned = false,
                    )

                chatDao.insertChat(branchEntity)

                val copiedMessageCount =
                    messageDao.countMessagesForChatUpToTimestamp(parentChatId, upToMessageTimestamp)
                if (copiedMessageCount > 0) {
                    messageDao.copyMessagesToChat(
                        sourceChatId = parentChatId,
                        targetChatId = branchEntity.id,
                        upToTimestampInclusive = upToMessageTimestamp,
                    )
                    messageVariantDao.copyVariantsToChat(
                        sourceChatId = parentChatId,
                        targetChatId = branchEntity.id,
                        upToTimestampInclusive = upToMessageTimestamp,
                    )
                }

                val branchHistory = branchEntity.toChatHistory(emptyList())

                // 设置为当前聊天
                setCurrentChatId(branchHistory.id)

                AppLogger.d(
                    TAG,
                    "创建分支对话: ${branchHistory.id}, 父对话: $parentChatId, 消息数: $copiedMessageCount"
                )
                branchHistory
            } catch (e: Exception) {
                AppLogger.e(TAG, "创建分支对话失败", e)
                throw e
            }
        }
    }

    /**
     * 获取指定对话的所有分支
     * @param parentChatId 父对话ID
     * @return 分支对话列表
     */
    suspend fun getBranches(parentChatId: String): List<ChatHistory> {
        return kotlinx.coroutines.withContext(Dispatchers.IO) {
            try {
                val branchEntities = chatDao.getBranchesByParentId(parentChatId)
                branchEntities.map { entity ->
                    val createdAt = Instant.ofEpochMilli(entity.createdAt)
                        .atZone(ZoneId.systemDefault())
                        .toLocalDateTime()
                    val updatedAt = Instant.ofEpochMilli(entity.updatedAt)
                        .atZone(ZoneId.systemDefault())
                        .toLocalDateTime()

                    ChatHistory(
                        id = entity.id,
                        title = entity.title,
                        messages = emptyList(), // 不加载消息以提高性能
                        createdAt = createdAt,
                        updatedAt = updatedAt,
                        inputTokens = entity.inputTokens,
                        outputTokens = entity.outputTokens,
                        currentWindowSize = entity.currentWindowSize,
                        group = entity.group,
                        displayOrder = entity.displayOrder,
                        workspace = entity.workspace,
                        parentChatId = entity.parentChatId,
                        characterCardName = entity.characterCardName,
                        characterGroupId = entity.characterGroupId,
                        locked = entity.locked,
                        pinned = entity.pinned
                    )
                }
            } catch (e: Exception) {
                AppLogger.e(TAG, "获取分支对话失败: $parentChatId", e)
                emptyList()
            }
        }
    }

    /**
     * 获取指定对话的所有分支（Flow版本）
     * @param parentChatId 父对话ID
     * @return 分支对话Flow
     */
    fun getBranchesFlow(parentChatId: String): Flow<List<ChatHistory>> {
        return chatDao.getBranchesByParentIdFlow(parentChatId).map { branchEntities ->
            branchEntities.map { entity ->
                val createdAt = Instant.ofEpochMilli(entity.createdAt)
                    .atZone(ZoneId.systemDefault())
                    .toLocalDateTime()
                val updatedAt = Instant.ofEpochMilli(entity.updatedAt)
                    .atZone(ZoneId.systemDefault())
                    .toLocalDateTime()

                ChatHistory(
                    id = entity.id,
                    title = entity.title,
                    messages = emptyList(), // 不加载消息以提高性能
                    createdAt = createdAt,
                    updatedAt = updatedAt,
                    inputTokens = entity.inputTokens,
                    outputTokens = entity.outputTokens,
                    currentWindowSize = entity.currentWindowSize,
                    group = entity.group,
                    displayOrder = entity.displayOrder,
                    workspace = entity.workspace,
                    parentChatId = entity.parentChatId,
                    characterCardName = entity.characterCardName,
                    characterGroupId = entity.characterGroupId,
                    locked = entity.locked,
                    pinned = entity.pinned
                )
            }
        }
    }

    /**
     * 导出指定聊天记录到「下载/Operit」目录。
     * @param selectedChatIds 要导出的聊天记录 ID，不能为空
     * @param format 导出格式
     * @param onProgress 超长文本导出进度回调
     * @return 导出结果，失败时返回null
     */
    suspend fun exportChatHistoriesToDownloads(
        selectedChatIds: Set<String>,
        format: ExportFormat,
        onProgress: ((ChatExportProgress) -> Unit)?,
    ): ChatExportResult? =
        withContext(Dispatchers.IO) {
            var pendingExportFile: File? = null
            try {
                require(selectedChatIds.isNotEmpty()) { "At least one chat must be selected for export." }
                val chatHistoriesBasic = chatHistoriesFlow.first().filter { it.id in selectedChatIds }
                if (chatHistoriesBasic.isEmpty()) {
                    AppLogger.w(TAG, "所选聊天记录已不存在，取消导出")
                    return@withContext null
                }
                val exportedChatIds = chatHistoriesBasic.map { it.id }.toSet()
                val isTextExportFormat = format == ExportFormat.HTML || format == ExportFormat.TXT
                val textCharacterCountsByChat = if (isTextExportFormat) {
                    chatContentDao.getSelectedContentCharacterCountsByChat().filter {
                        it.chatId in exportedChatIds
                    }
                } else {
                    emptyList()
                }
                val totalTextCharacters = textCharacterCountsByChat.sumOf { it.contentCharacterCount }
                val useStreamingTextExport =
                    isTextExportFormat &&
                        totalTextCharacters >= TEXT_EXPORT_STREAMING_THRESHOLD_CHARACTER_COUNT
                val totalMessageCount = if (useStreamingTextExport) {
                    messageDao.getMessageCountsByChatId()
                        .filter { it.chatId in exportedChatIds }
                        .sumOf { it.count }
                } else {
                    0
                }

                if (useStreamingTextExport) {
                    onProgress?.invoke(
                        ChatExportProgress(
                            isLongText = true,
                            progress = 0f,
                            processedCharacters = 0L,
                            totalCharacters = totalTextCharacters,
                        )
                    )
                }

                val exportDir = OperitBackupDirs.chatDir()

                val dateFormat = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.getDefault())
                val timestamp = dateFormat.format(Date())

                val exportFile = when (format) {
                    ExportFormat.MARKDOWN -> {
                        val completeHistories = loadDisplayHistories(chatHistoriesBasic)
                        val zipFile = File(exportDir, "chat_backup_$timestamp.zip")
                        pendingExportFile = zipFile
                        val usedNames = HashSet<String>()
                        ZipOutputStream(BufferedOutputStream(FileOutputStream(zipFile))).use { zos ->
                            for (history in completeHistories) {
                                val content = MarkdownExporter.exportSingle(context, history)
                                // 处理文件名中的非法字符
                                var safeTitle = history.title.replace(Regex("[\\\\/:*?\"<>|]"), "_")
                                // 避免文件名过长
                                if (safeTitle.length > 50) {
                                    safeTitle = safeTitle.substring(0, 50)
                                }
                                safeTitle = safeTitle.trim()
                                
                                // 确保文件名唯一
                                var baseName = "$safeTitle.md"
                                var counter = 1
                                while (usedNames.contains(baseName)) {
                                    baseName = "$safeTitle ($counter).md"
                                    counter++
                                }
                                usedNames.add(baseName)

                                zos.putNextEntry(ZipEntry(baseName))
                                zos.write(content.toByteArray())
                                zos.closeEntry()
                            }
                        }
                        zipFile
                    }

                    ExportFormat.JSON -> {
                        val file = File(exportDir, "chat_backup_$timestamp.json")
                        pendingExportFile = file
                        exportOperitArchiveJsonStream(file, chatHistoriesBasic)
                        file
                    }

                    ExportFormat.HTML -> {
                        val file = File(exportDir, "chat_backup_$timestamp.html")
                        pendingExportFile = file
                        if (useStreamingTextExport) {
                            exportLongTextHistories(
                                file = file,
                                format = format,
                                chatHistories = chatHistoriesBasic,
                                totalMessageCount = totalMessageCount,
                                totalTextCharacters = totalTextCharacters,
                                onProgress = onProgress,
                            )
                        } else {
                            val completeHistories = loadDisplayHistories(chatHistoriesBasic)
                            file.writeText(HtmlExporter.exportMultiple(context, completeHistories))
                        }
                        file
                    }

                    ExportFormat.TXT -> {
                        val file = File(exportDir, "chat_backup_$timestamp.txt")
                        pendingExportFile = file
                        if (useStreamingTextExport) {
                            exportLongTextHistories(
                                file = file,
                                format = format,
                                chatHistories = chatHistoriesBasic,
                                totalMessageCount = totalMessageCount,
                                totalTextCharacters = totalTextCharacters,
                                onProgress = onProgress,
                            )
                        } else {
                            val completeHistories = loadDisplayHistories(chatHistoriesBasic)
                            file.writeText(TextExporter.exportMultiple(context, completeHistories))
                        }
                        file
                    }

                    ExportFormat.CSV -> {
                        val file = File(exportDir, "chat_backup_$timestamp.csv")
                        pendingExportFile = file
                        exportOperitArchiveCsvStream(file, chatHistoriesBasic)
                        file
                    }
                }

                pendingExportFile = null
                ChatExportResult(
                    filePath = exportFile.absolutePath,
                    chatCount = chatHistoriesBasic.size,
                )
            } catch (e: Exception) {
                pendingExportFile?.let { incompleteFile ->
                    if (incompleteFile.exists() && !incompleteFile.delete()) {
                        AppLogger.w(TAG, "无法删除未完成的聊天导出文件: ${incompleteFile.absolutePath}")
                    }
                }
                AppLogger.e(TAG, "导出聊天记录失败", e)
                null
            }
        }

    private suspend fun exportLongTextHistories(
        file: File,
        format: ExportFormat,
        chatHistories: List<ChatHistory>,
        totalMessageCount: Int,
        totalTextCharacters: Long,
        onProgress: ((ChatExportProgress) -> Unit)?,
    ) {
        check(format == ExportFormat.HTML || format == ExportFormat.TXT)

        var processedCharacters = 0L
        var lastReportedCharacters = 0L

        fun reportProgress(force: Boolean = false) {
            val clampedProcessedCharacters = processedCharacters.coerceAtMost(totalTextCharacters)
            val shouldReport =
                force ||
                    clampedProcessedCharacters - lastReportedCharacters >=
                        TEXT_EXPORT_PROGRESS_UPDATE_CHARACTER_COUNT
            if (!shouldReport) {
                return
            }

            lastReportedCharacters = clampedProcessedCharacters
            val progress = if (totalTextCharacters == 0L) {
                1f
            } else {
                clampedProcessedCharacters.toFloat() / totalTextCharacters.toFloat()
            }
            onProgress?.invoke(
                ChatExportProgress(
                    isLongText = true,
                    progress = progress.coerceIn(0f, 1f),
                    processedCharacters = clampedProcessedCharacters,
                    totalCharacters = totalTextCharacters,
                )
            )
        }

        BufferedWriter(
            OutputStreamWriter(FileOutputStream(file), StandardCharsets.UTF_8),
            TEXT_EXPORT_WRITER_BUFFER_SIZE,
        ).use { writer ->
            when (format) {
                ExportFormat.HTML ->
                    HtmlExporter.writeMultipleHeader(
                        context = context,
                        chatHistories = chatHistories,
                        totalMessageCount = totalMessageCount,
                        writer = writer,
                    )

                ExportFormat.TXT ->
                    TextExporter.writeMultipleHeader(
                        context = context,
                        chatHistories = chatHistories,
                        totalMessageCount = totalMessageCount,
                        writer = writer,
                    )

                ExportFormat.JSON, ExportFormat.MARKDOWN, ExportFormat.CSV -> check(false)
            }

            chatHistories.forEachIndexed { index, chatHistoryBasic ->
                when (format) {
                    ExportFormat.HTML -> HtmlExporter.writeConversationSeparator(writer, index)
                    ExportFormat.TXT -> TextExporter.writeConversationSeparator(writer, index)
                    ExportFormat.JSON, ExportFormat.MARKDOWN, ExportFormat.CSV -> check(false)
                }

                val completeHistory = loadDisplayHistory(chatHistoryBasic)
                val onContentCharactersWritten: (Long) -> Unit = { characterCount ->
                    processedCharacters += characterCount
                    reportProgress()
                }
                when (format) {
                    ExportFormat.HTML ->
                        HtmlExporter.writeConversationToWriter(
                            context = context,
                            writer = writer,
                            chatHistory = completeHistory,
                            onContentCharactersWritten = onContentCharactersWritten,
                        )

                    ExportFormat.TXT ->
                        TextExporter.writeSingleToWriter(
                            context = context,
                            chatHistory = completeHistory,
                            writer = writer,
                            onContentCharactersWritten = onContentCharactersWritten,
                        )

                    ExportFormat.JSON, ExportFormat.MARKDOWN, ExportFormat.CSV -> check(false)
                }
                writer.flush()
                reportProgress(force = true)
                yield()
            }

            when (format) {
                ExportFormat.HTML -> HtmlExporter.writeMultipleFooter(context, writer)
                ExportFormat.TXT -> TextExporter.writeMultipleFooter(context, writer)
                ExportFormat.JSON, ExportFormat.MARKDOWN, ExportFormat.CSV -> check(false)
            }
        }

        processedCharacters = totalTextCharacters
        reportProgress(force = true)
    }

    /**
     * 从指定URI导入聊天记录（指定格式）
     * @param uri 备份文件URI
     * @param format 指定的格式
     * @return 导入结果统计
     */
    suspend fun importChatHistoriesFromUri(uri: Uri, format: ChatFormat): ChatImportResult =
        withContext(Dispatchers.IO) {
            try {
                val chatHistories = mutableListOf<ChatHistory>()
                var isZipProcessed = false

                // 如果是 Markdown 格式，尝试作为 Zip 处理
                if (format == ChatFormat.MARKDOWN) {
                    try {
                        context.contentResolver.openInputStream(uri)?.use { fis ->
                            // 尝试作为 Zip 读取
                            // 注意：ZipInputStream 可能会消耗流，如果不是 Zip，后续重读需要重新 openInputStream
                            ZipInputStream(fis).use { zipStream ->
                                var entry = zipStream.nextEntry
                                if (entry != null) {
                                    // 确实是 Zip 文件
                                    do {
                                        if (!entry.isDirectory && entry.name.lowercase().endsWith(".md")) {
                                            val buffer = ByteArrayOutputStream()
                                            val data = ByteArray(4096)
                                            var count: Int
                                            while (zipStream.read(data).also { count = it } != -1) {
                                                buffer.write(data, 0, count)
                                            }
                                            val content = buffer.toString("UTF-8")
                                            if (content.isNotBlank()) {
                                                chatHistories.addAll(convertToOperitFormat(content, ChatFormat.MARKDOWN))
                                            }
                                        }
                                        zipStream.closeEntry()
                                        entry = zipStream.nextEntry
                                    } while (entry != null)
                                    isZipProcessed = true
                                }
                            }
                        }
                    } catch (e: Exception) {
                        AppLogger.w(TAG, "尝试解析 Zip 失败，将尝试作为普通文件读取: ${e.message}")
                    }
                }

                if (!isZipProcessed) {
                    AppLogger.d(TAG, "使用指定格式导入: $format")
                    if (format == ChatFormat.OPERIT) {
                        val existingIds = chatHistoriesFlow.first().map { it.id }.toMutableSet()
                        val inputStream =
                            context.contentResolver.openInputStream(uri)
                                ?: return@withContext ChatImportResult(0, 0, 0)
                        inputStream.use { stream ->
                            AppLogger.d(TAG, "开始流式导入 Operit JSON: uri=$uri")
                            return@withContext importOperitChatHistoriesStream(stream, existingIds)
                        }
                    } else {
                        val inputStream = context.contentResolver.openInputStream(uri)
                            ?: return@withContext ChatImportResult(0, 0, 0)
                        val content = inputStream.bufferedReader().use { it.readText() }

                        if (content.isBlank()) {
                            throw Exception(context.getString(R.string.chat_history_imported_file_empty))
                        }

                        // 转换为 ChatHistory 列表
                        chatHistories.addAll(convertToOperitFormat(content, format))
                    }
                }

                if (chatHistories.isEmpty()) {
                    return@withContext ChatImportResult(0, 0, 0)
                }

                // 保存导入的对话
                val existingIds = chatHistoriesFlow.first().map { it.id }.toMutableSet()

                var newCount = 0
                var updatedCount = 0
                var skippedCount = 0

                for (chatHistory in chatHistories) {
                    if (chatHistory.messages.isEmpty()) {
                        skippedCount++
                        continue
                    }

                    if (existingIds.contains(chatHistory.id)) {
                        updatedCount++
                    } else {
                        newCount++
                        existingIds.add(chatHistory.id)
                    }

                    saveChatHistory(chatHistory)
                }

                AppLogger.d(TAG, "导入完成: 新增=$newCount, 更新=$updatedCount, 跳过=$skippedCount")
                ChatImportResult(newCount, updatedCount, skippedCount)
            } catch (e: Exception) {
                AppLogger.e(TAG, "导入聊天记录失败", e)
                throw e
            }
        }

    private fun parseLegacyOperitChatHistories(content: String): List<ChatHistory> {
        try {
            return operitArchiveJson.decodeFromString<List<ChatHistory>>(content)
        } catch (e: Exception) {
            val gson =
                GsonBuilder()
                    .setDateFormat("yyyy-MM-dd'T'HH:mm:ss")
                    .create()
            val type = object : TypeToken<List<ChatHistory>>() {}.type
            return gson.fromJson<List<ChatHistory>>(content, type)
        }
    }

    private fun convertToOperitFormat(content: String, format: ChatFormat): List<ChatHistory> {
        return try {
            when (format) {
                ChatFormat.OPERIT -> {
                    parseLegacyOperitChatHistories(content)
                }
                
                ChatFormat.CHATGPT -> {
                    AppLogger.d(TAG, "使用 ChatGPT 转换器")
                    ChatGPTConverter().convert(content)
                }
                
                ChatFormat.CHATBOX -> {
                    AppLogger.d(TAG, "使用 ChatBox 转换器")
                    ChatBoxConverter(context).convert(content)
                }
                
                ChatFormat.MARKDOWN -> {
                    AppLogger.d(TAG, "使用 Markdown 转换器")
                    MarkdownConverter(context).convert(content)
                }
                
                ChatFormat.GENERIC_JSON -> {
                    AppLogger.d(TAG, "使用通用 JSON 转换器")
                    GenericJsonConverter().convert(content)
                }
                
                ChatFormat.CLAUDE -> {
                    // Claude 格式暂不支持，回退到通用 JSON
                    AppLogger.d(TAG, "Claude 格式回退到通用 JSON 转换器")
                    GenericJsonConverter().convert(content)
                }
                
                else -> {
                    throw ConversionException(context.getString(R.string.chat_history_unsupported_format, format))
                }
            }
        } catch (e: ConversionException) {
            throw Exception(context.getString(R.string.chat_history_convert_format_failed, e.message ?: ""), e)
        } catch (e: Exception) {
            throw Exception(context.getString(R.string.chat_history_parse_backup_failed, e.message ?: ""), e)
        }
    }

    /**
     * 清理绑定已删除角色卡的对话（将characterCardName设为null）
     * @param characterCardName 已删除的角色卡名称
     */
    suspend fun clearCharacterCardBinding(characterCardName: String) {
        try {
            withContext(Dispatchers.IO) {
                chatDao.clearCharacterCardBinding(characterCardName)
                AppLogger.d(TAG, "已清理绑定角色卡 '$characterCardName' 的对话")
            }
        } catch (e: Exception) {
            AppLogger.e(TAG, "清理角色卡绑定失败: $characterCardName", e)
        }
    }

    /**
     * 将指定角色卡或未绑定的对话转移到新的角色卡
     * @return 受影响的对话数量
     */
    suspend fun reassignChatsToCharacterCard(
            sourceCharacterCardName: String?,
            targetCharacterCardName: String
    ): Int {
        return withContext(Dispatchers.IO) {
            try {
                val ids = chatDao.getAllChatsDirectly().filter {
                    it.characterGroupId == null && it.characterCardName == sourceCharacterCardName
                }.map { it.id }
                val updated = assignCharacterCardToChats(ids, targetCharacterCardName)
                AppLogger.d(
                        TAG,
                        "角色卡聊天重分配: ${sourceCharacterCardName ?: "未绑定"} -> $targetCharacterCardName, 更新 $updated 条记录"
                )
                updated
            } catch (e: Exception) {
                AppLogger.e(
                        TAG,
                        "重命名角色卡绑定失败: ${sourceCharacterCardName ?: "未绑定"} -> $targetCharacterCardName",
                        e
                )
                throw e
            }
        }
    }

    suspend fun getLatestSummaryTimestamp(chatId: String): Long? {
        return withContext(Dispatchers.IO) {
            try {
                messageDao.getLatestSummaryTimestamp(chatId)
            } catch (e: Exception) {
                AppLogger.e(TAG, "获取最新 summary 时间戳失败", e)
                null
            }
        }
    }

    suspend fun loadMessagesAfterLatestSummaryInRange(
        chatId: String,
        beforeTimestampExclusive: Long? = null,
        upToTimestampInclusive: Long? = null,
    ): List<ChatMessage> {
        return withContext(Dispatchers.IO) {
            try {
                val latestSummaryTimestamp =
                    when {
                        beforeTimestampExclusive != null ->
                            messageDao.getLatestSummaryTimestampBefore(
                                chatId,
                                beforeTimestampExclusive,
                            )
                        upToTimestampInclusive != null ->
                            messageDao.getLatestSummaryTimestampUpTo(
                                chatId,
                                upToTimestampInclusive,
                            )
                        else -> messageDao.getLatestSummaryTimestamp(chatId)
                    }
                // Read the summary marker and every row at its timestamp in one query.
                // Previously the exclusive lower bound skipped same-millisecond rows,
                // while the commit check correctly saw them (31 expected vs 32 actual).
                // Do not fetch the marker separately by timestamp: timestamps aren't unique.
                val messageEntities =
                    chatContentDao.getMessagesForChatInRangeAsc(
                        chatId = chatId,
                        afterTimestampExclusive = latestSummaryTimestamp?.let { Math.subtractExact(it, 1L) },
                        beforeTimestampExclusive = beforeTimestampExclusive,
                        upToTimestampInclusive = upToTimestampInclusive,
                    )
                hydrateRuntimeMessages(chatId, messageEntities)
            } catch (e: Exception) {
                AppLogger.e(TAG, "按总结窗口加载聊天消息失败", e)
                emptyList()
            }
        }
    }

    /** Only an opening created by this path is replaceable. Unmarked assistant
     * messages include quiet wakes and imported history, even with no model name. */
    suspend fun syncOpeningStatement(chatId: String, role: String, roleName: String, opening: String): Boolean {
        return chatMutex(chatId).withLock {
            database.withTransaction {
                val owner = chatDao.getChatById(chatId)
                if (owner?.characterCardId != role || !owner.characterGroupId.isNullOrBlank()) return@withTransaction false
                val db = database.openHelper.writableDatabase
                val chat = arrayOf<Any>(chatId)
                if (db.query("SELECT 1 FROM messages WHERE chatId=? AND sender='user' LIMIT 1", chat)
                        .use { it.moveToFirst() }) return@withTransaction false
                val marked = db.query("SELECT 1 FROM sqlite_master WHERE type='table' AND name='local_chat_openings'")
                    .use { it.moveToFirst() }
                val id = if (!marked) null else db.query(
                    "SELECT m.messageId, (m.content=? AND m.roleName=?) FROM local_chat_openings o " +
                        "JOIN messages m ON m.messageId=o.message AND m.chatId=o.chat AND m.timestamp=o.at " +
                        "WHERE o.chat=? AND m.sender='ai' AND m.displayMode='NORMAL' AND m.selectedVariantIndex=0 " +
                        "AND NOT EXISTS(SELECT 1 FROM message_variants v WHERE v.chatId=m.chatId AND v.messageTimestamp=m.timestamp)",
                    arrayOf<Any>(opening, roleName, chatId)
                ).use { rows ->
                    if (!rows.moveToFirst()) null else {
                        if (rows.getLong(1) == 1L && opening.isNotBlank()) return@withTransaction false
                        rows.getLong(0)
                    }
                }
                if (id == null) {
                    if (opening.isBlank() || db.query(
                            "SELECT 1 FROM messages WHERE chatId=? AND sender IN ('ai','assistant') LIMIT 1", chat
                        ).use { it.moveToFirst() }) return@withTransaction false
                    db.execSQL("CREATE TABLE IF NOT EXISTS local_chat_openings (" +
                        "message INTEGER PRIMARY KEY REFERENCES messages(messageId) ON DELETE CASCADE, " +
                        "chat TEXT NOT NULL UNIQUE, at INTEGER NOT NULL)")
                    // A manual edit turns the opening into user-maintained history.
                    db.execSQL("CREATE TRIGGER IF NOT EXISTS detach_edited_opening AFTER UPDATE OF content,roleName,sender,displayMode ON messages " +
                        "WHEN NEW.content IS NOT OLD.content OR NEW.roleName IS NOT OLD.roleName OR NEW.sender IS NOT OLD.sender " +
                        "OR NEW.displayMode IS NOT OLD.displayMode BEGIN DELETE FROM local_chat_openings WHERE message=OLD.messageId; END")
                    val message = ChatMessage(sender = "ai", content = opening, roleName = roleName,
                        timestamp = com.ai.assistance.operit.data.model.ChatMessageTimestampAllocator.next())
                    val inserted = messageDao.insertMessage(MessageEntity.fromChatMessage(
                        chatId, message, (messageDao.getMaxOrderIndex(chatId) ?: -1) + 1))
                    db.execSQL("INSERT INTO local_chat_openings(message,chat,at) VALUES(?,?,?)",
                        arrayOf<Any>(inserted, chatId, message.timestamp))
                } else if (opening.isBlank()) {
                    db.execSQL("DELETE FROM messages WHERE messageId=? AND chatId=?", arrayOf<Any>(id, chatId))
                } else {
                    db.execSQL("UPDATE messages SET content=?, roleName=? WHERE messageId=? AND chatId=?",
                        arrayOf<Any>(opening, roleName, id, chatId))
                    db.execSQL("INSERT OR REPLACE INTO local_chat_openings(message,chat,at) " +
                        "SELECT messageId,chatId,timestamp FROM messages WHERE messageId=? AND chatId=?", arrayOf<Any>(id, chatId))
                }
                true
            }
        }
    }

    suspend fun hasUserMessage(chatId: String): Boolean {
        return withContext(Dispatchers.IO) {
            try {
                messageDao.existsUserMessage(chatId)
            } catch (e: Exception) {
                AppLogger.e(TAG, "检查聊天是否存在用户消息失败", e)
                false
            }
        }
    }

    // An old wake did not store its author with the chat row. Only its original
    // private activity in the same window can establish the deterministic note ID.
    private fun legacyNoteIds(role: String, chat: String, missing: Set<Long>): Set<Long> {
        if (missing.isEmpty()) return emptySet()
        val store = com.ai.assistance.operit.core.companion.CompanionStore(context)
        val scope = com.ai.assistance.operit.core.companion.SubjectStateBoundary.scope(role, "internal-state")
        return store.syncLocked(scope) {
            store.syncArchive(role).use { archive ->
                val verified = mutableSetOf<Long>()
                var offset = 0
                while (verified.size < missing.size) {
                    val page = archive.categoryPage("activity", offset, 21, "private")
                    for (row in page) {
                        if (row.opt("owner") != role || row.opt("source_chat") != chat ||
                            row.opt("parent") != "private" || row.opt("storage_kind") != "activity") continue
                        val trigger = row.opt("trigger") as? String ?: continue
                        if (!trigger.startsWith("wake:")) continue
                        val id = ContactLedger.wakeMessageId(role, "$trigger:note")
                        if (id in missing && row.opt("id") == ActivityNotes.scheduledId(role, trigger)) verified.add(id)
                    }
                    if (page.size < 21) break
                    offset += page.size
                }
                // A continuation reuses the first activity without changing its
                // trigger. Only the actual claimed ticket identifies its own note.
                offset = 0
                while (verified.size < missing.size) {
                    val page = archive.categoryPage("life_run", offset, 21, "technical")
                    for (run in page) {
                        if (run.opt("owner") != role || run.opt("source_chat") != chat ||
                            run.opt("parent") != "technical" || run.opt("storage_kind") != "life_run" ||
                            run.optBoolean("replica_only") || run.optBoolean("dream")) continue
                        val ticket = run.opt("id") as? String ?: continue
                        val activity = run.opt("activity") as? String ?: continue
                        val version = ticket.substringAfterLast(':').toIntOrNull() ?: continue
                        if (version < 1 || ticket != "resume:$activity:$version") continue
                        val id = ContactLedger.wakeMessageId(role, "wake:$ticket:note")
                        if (id !in missing) continue
                        val origin = archive.categoryRow("activity", activity) ?: continue
                        val trigger = origin.opt("trigger") as? String ?: continue
                        if (origin.opt("owner") == role && origin.opt("source_chat") == chat &&
                            origin.opt("storage_kind") == "activity" && origin.opt("parent") == "private" &&
                            origin.opt("id") == activity && trigger.startsWith("wake:") &&
                            activity == ActivityNotes.scheduledId(role, trigger)) verified.add(id)
                    }
                    if (page.size < 21) break
                    offset += page.size
                }
                verified
            }
        }
    }

    private suspend fun hydrateRuntimeMessages(chatId: String, rows: List<MessageEntity>): List<ChatMessage> {
        fun isNote(row: MessageEntity) = row.sender == "ai" && row.displayMode == "HIDDEN_PLACEHOLDER"
        val notes = rows.filter(::isNote)
        if (notes.isEmpty()) return hydrateMessages(chatId, rows)
        val owner = chatDao.getChatById(chatId)
        val role = owner?.characterCardId
        val caller = com.ai.assistance.operit.data.preferences.AssistantScope.callerId()
        if (role.isNullOrBlank() || !owner.characterGroupId.isNullOrBlank() ||
            role.startsWith("group:") || role.startsWith("unassigned:") || (caller != null && caller != role)) {
            return hydrateMessages(chatId, rows.filterNot(::isNote))
        }
        val originals = notes.filter { it.chatId == chatId && it.selectedVariantIndex == 0 }
            .associate { it.messageId to it.timestamp }
        val authors = ContactLedger.noteAuthors(database.openHelper.writableDatabase, chatId, originals)
        val legacy = legacyNoteIds(role, chatId, originals.keys.filterTo(mutableSetOf()) { it < 0 && it !in authors })
        val selected = rows.filter { !isNote(it) ||
            (it.messageId in originals && (authors[it.messageId] == role || it.messageId in legacy)) }
        val result = hydrateMessages(chatId, selected)
        val confirmed = chatDao.getChatById(chatId)
        if (confirmed?.characterCardId == role && confirmed.characterGroupId.isNullOrBlank()) return result
        return result.filterIndexed { index, _ -> !isNote(selected[index]) }
    }

    suspend fun loadRuntimeChatMessages(chatId: String): List<ChatMessage> {
        return withContext(Dispatchers.IO) {
            try {
                val daily = com.ai.assistance.operit.core.memory.DailyMemoryContext(context)
                val cut = daily.boundary(chatId)
                val latestSummaryTimestamp = if (cut == null) messageDao.getLatestSummaryTimestamp(chatId)
                    else daily.latestSummary(chatId, cut)
                val messageEntities =
                    if (latestSummaryTimestamp != null) {
                        chatContentDao.getMessagesForChatFromTimestampAsc(chatId, latestSummaryTimestamp)
                    } else if (cut != null) {
                        chatContentDao.getMessagesForChatFromTimestampAsc(chatId, cut)
                    } else {
                        chatContentDao.getMessagesForChat(chatId)
                    }
                daily.filter(chatId, hydrateRuntimeMessages(chatId, messageEntities), cut)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                // A newer chat refresh supersedes this read. Keep cancellation distinct from I/O failure.
                throw cancelled
            } catch (e: Exception) {
                AppLogger.e(TAG, "加载运行态聊天消息失败", e)
                // A failed read is not an empty conversation. Abort this request instead of
                // sending a reply without the user's preceding conversation.
                throw e
            }
        }
    }

    suspend fun loadRuntimeChatMessagesUpTo(
        chatId: String,
        upToTimestampInclusive: Long
    ): List<ChatMessage> {
        return withContext(Dispatchers.IO) {
            val daily = com.ai.assistance.operit.core.memory.DailyMemoryContext(context)
            val cut = daily.boundary(chatId, minOf(System.currentTimeMillis(), upToTimestampInclusive))
            val latestSummaryTimestamp =
                if (cut == null) messageDao.getLatestSummaryTimestampUpTo(chatId, upToTimestampInclusive)
                else daily.latestSummary(chatId, cut, upToTimestampInclusive)
            val messageEntities =
                if (latestSummaryTimestamp != null) {
                    chatContentDao.getMessagesForChatWindowAsc(
                        chatId = chatId,
                        startTimestampInclusive = latestSummaryTimestamp,
                        endTimestampInclusive = upToTimestampInclusive
                    )
                } else if (cut != null) {
                    chatContentDao.getMessagesForChatWindowAsc(chatId, cut, upToTimestampInclusive)
                } else {
                    chatContentDao.getMessagesForChatInRangeAsc(
                        chatId = chatId,
                        afterTimestampExclusive = null,
                        beforeTimestampExclusive = null,
                        upToTimestampInclusive = upToTimestampInclusive
                    )
                }
            daily.filter(chatId, hydrateRuntimeMessages(chatId, messageEntities), cut)
        }
    }

    suspend fun loadChatMessageLocatorPreviews(
        chatId: String,
        query: String = "",
    ): List<ChatMessageLocatorPreview> {
        return withContext(Dispatchers.IO) {
            if (query.isNotBlank()) return@withContext contentSearch.inChat(chatId, query)
            // Paging uses every row, including summaries and hidden placeholders.
            try {
                messageDao.getLocatorPreviewsForChat(chatId, LOCATOR_PREVIEW_CHAR_COUNT)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                AppLogger.e(TAG, "加载聊天定位轻量预览失败", e)
                emptyList()
            }
        }
    }

    suspend fun loadChatMessagesFromTimestamp(
        chatId: String,
        startTimestampInclusive: Long,
    ): List<ChatMessage> {
        return withContext(Dispatchers.IO) {
            try {
                val messageEntities =
                    chatContentDao.getMessagesForChatFromTimestampAsc(chatId, startTimestampInclusive)
                hydrateMessages(chatId, messageEntities)
            } catch (e: Exception) {
                AppLogger.e(TAG, "按起始时间加载聊天消息失败", e)
                emptyList()
            }
        }
    }

    suspend fun loadChatMessagesWindow(
        chatId: String,
        startTimestampInclusive: Long,
        endTimestampInclusive: Long,
    ): List<ChatMessage> {
        return withContext(Dispatchers.IO) {
            try {
                val messageEntities =
                    chatContentDao.getMessagesForChatWindowAsc(
                        chatId = chatId,
                        startTimestampInclusive = startTimestampInclusive,
                        endTimestampInclusive = endTimestampInclusive,
                    )
                hydrateMessages(chatId, messageEntities)
            } catch (e: Exception) {
                AppLogger.e(TAG, "按时间窗口加载聊天消息失败", e)
                emptyList()
            }
        }
    }

    suspend fun loadChatMessagesAscAfter(
        chatId: String,
        afterTimestampExclusive: Long,
        limit: Int,
    ): List<ChatMessage> {
        return withContext(Dispatchers.IO) {
            try {
                val messageEntities =
                    chatContentDao.getMessagesForChatAfterTimestampExclusiveAsc(
                        chatId,
                        afterTimestampExclusive,
                        limit,
                    )
                hydrateMessages(chatId, messageEntities)
            } catch (e: Exception) {
                AppLogger.e(TAG, "按起始时间后分页加载聊天消息失败", e)
                emptyList()
            }
        }
    }

    suspend fun loadOlderChatMessages(
        chatId: String,
        beforeTimestampExclusive: Long,
        limit: Int,
    ): List<ChatMessage> {
        return withContext(Dispatchers.IO) {
            try {
                val messageEntities =
                    chatContentDao
                        .getMessagesForChatBeforeTimestampExclusiveDesc(
                            chatId,
                            beforeTimestampExclusive,
                            limit,
                        ).asReversed()
                hydrateMessages(chatId, messageEntities)
            } catch (e: Exception) {
                AppLogger.e(TAG, "加载更早聊天消息失败", e)
                emptyList()
            }
        }
    }

    suspend fun hasMessagesBefore(
        chatId: String,
        beforeTimestampExclusive: Long,
    ): Boolean {
        return withContext(Dispatchers.IO) {
            try {
                messageDao.existsMessagesBeforeTimestamp(chatId, beforeTimestampExclusive)
            } catch (e: Exception) {
                AppLogger.e(TAG, "检查是否存在更早聊天消息失败", e)
                false
            }
        }
    }

    suspend fun hasMessagesAfter(
        chatId: String,
        afterTimestampExclusive: Long,
    ): Boolean {
        return withContext(Dispatchers.IO) {
            try {
                messageDao.existsMessagesAfterTimestamp(chatId, afterTimestampExclusive)
            } catch (e: Exception) {
                AppLogger.e(TAG, "检查是否存在更新聊天消息失败", e)
                false
            }
        }
    }

    suspend fun loadChatMessagesDesc(
        chatId: String,
        limit: Int,
        beforeTimestampExclusive: Long? = null,
    ): List<ChatMessage> {
        return withContext(Dispatchers.IO) {
            try {
                val messageEntities =
                    if (beforeTimestampExclusive != null) {
                        chatContentDao.getMessagesForChatBeforeTimestampExclusiveDesc(
                            chatId,
                            beforeTimestampExclusive,
                            limit,
                        )
                    } else {
                        chatContentDao.getMessagesForChatDesc(chatId, limit)
                    }
                hydrateMessages(chatId, messageEntities)
            } catch (e: Exception) {
                AppLogger.e(TAG, "按倒序分页加载聊天消息失败", e)
                emptyList()
            }
        }
    }

    suspend fun loadChatMessagesDescUpTo(
        chatId: String,
        maxTimestampInclusive: Long,
        limit: Int,
    ): List<ChatMessage> {
        return withContext(Dispatchers.IO) {
            try {
                val messageEntities =
                    chatContentDao.getMessagesForChatBeforeTimestampDesc(
                        chatId,
                        maxTimestampInclusive,
                        limit,
                    )
                hydrateMessages(chatId, messageEntities)
            } catch (e: Exception) {
                AppLogger.e(TAG, "按截止时间倒序分页加载聊天消息失败", e)
                emptyList()
            }
        }
    }

    /**
     * 将指定角色群组下的对话转移到新的角色群组
     * @return 受影响的对话数量
     */
    suspend fun reassignChatsToCharacterGroup(
        sourceCharacterGroupId: String?,
        targetCharacterGroupId: String
    ): Int {
        return withContext(Dispatchers.IO) {
            try {
                val updated = if (sourceCharacterGroupId == null) {
                    chatDao.assignCharacterGroupToUnbound(targetCharacterGroupId)
                } else {
                    chatDao.renameCharacterGroupBinding(sourceCharacterGroupId, targetCharacterGroupId)
                }
                AppLogger.d(
                    TAG,
                    "角色群组聊天重分配: ${sourceCharacterGroupId ?: "未绑定"} -> $targetCharacterGroupId, 更新 $updated 条记录"
                )
                updated
            } catch (e: Exception) {
                AppLogger.e(
                    TAG,
                    "重命名角色群组绑定失败: ${sourceCharacterGroupId ?: "未绑定"} -> $targetCharacterGroupId",
                    e
                )
                throw e
            }
        }
    }

    // 更新聊天绑定的群组角色卡
    suspend fun updateChatCharacterGroupId(chatId: String, characterGroupId: String?) {
        chatMutex(chatId).withLock {
            try {
                chatDao.setChatOwner(chatId, null, if (characterGroupId == null) "unassigned:$chatId" else null, characterGroupId)
            } catch (e: Exception) {
                AppLogger.e(TAG, "Failed to update chat character group for chat $chatId", e)
                throw e
            }
        }
    }

    // 同时更新聊天绑定的角色卡与群组
    suspend fun updateChatCharacterBinding(
        chatId: String,
        characterCardName: String?,
        characterGroupId: String?,
        characterCardId: String? = null
    ) {
        chatMutex(chatId).withLock {
            try {
                val owner = if (characterGroupId != null) null else {
                    characterCardId ?: requireNotNull(ChatOwnership.legacyCardId(characterCardName, CharacterCardManager.getInstance(context).getAllCharacterCards())) { "请选择唯一的助手" }
                }
                chatDao.setChatOwner(chatId, if (characterGroupId == null) characterCardName else null, owner, characterGroupId)
            } catch (e: Exception) {
                AppLogger.e(TAG, "Failed to update chat character binding for chat $chatId", e)
                throw e
            }
        }
    }

    /**
     * 清理绑定已删除角色群组的对话（将characterGroupId设为null）
     * @return 受影响的对话数量
     */
    suspend fun clearCharacterGroupBinding(characterGroupId: String): Int {
        return withContext(Dispatchers.IO) {
            try {
                val updated = chatDao.clearCharacterGroupBinding(characterGroupId)
                AppLogger.d(TAG, "已清理绑定角色群组 '$characterGroupId' 的对话: $updated")
                updated
            } catch (e: Exception) {
                AppLogger.e(TAG, "清理角色群组绑定失败: $characterGroupId", e)
                throw e
            }
        }
    }

    /**
     * 批量删除绑定到缺失角色卡（或未绑定）的未锁定对话
     * @return 实际删除的对话数量
     */
    suspend fun deleteChatsByCharacterCardBinding(sourceCharacterCardName: String?): Int {
        return withContext(Dispatchers.IO) {
            try {
                val currentChatId = currentChatIdFlow.first()
                val currentChat = currentChatId?.let { chatDao.getChatById(it) }

                val deletedCount = if (sourceCharacterCardName == null) {
                    chatDao.deleteUnlockedUnboundChats()
                } else {
                    chatDao.deleteUnlockedChatsByCharacterCardName(sourceCharacterCardName)
                }

                val currentChatShouldBeCleared =
                    currentChat != null &&
                        !currentChat.locked &&
                        (
                            if (sourceCharacterCardName == null) {
                                currentChat.characterCardName == null && currentChat.characterGroupId == null
                            } else {
                                currentChat.characterCardName == sourceCharacterCardName
                            }
                        )

                if (currentChatShouldBeCleared) {
                    context.currentChatIdDataStore.edit { preferences ->
                        preferences.remove(PreferencesKeys.CURRENT_CHAT_ID)
                    }
                }

                AppLogger.d(
                    TAG,
                    "删除缺失角色卡残留对话: ${sourceCharacterCardName ?: "未绑定"}, 删除 $deletedCount 条"
                )
                deletedCount
            } catch (e: Exception) {
                AppLogger.e(TAG, "删除缺失角色卡残留对话失败: ${sourceCharacterCardName ?: "未绑定"}", e)
                throw e
            }
        }
    }

    /**
     * 批量为特定聊天更新角色卡绑定
     * @return 受影响的对话数量
     */
    suspend fun assignCharacterCardToChats(
        chatIds: List<String>,
        targetCharacterCardName: String?
    ): Int {
        if (chatIds.isEmpty()) {
            return 0
        }
        return withContext(Dispatchers.IO) {
            try {
                val owner = requireNotNull(ChatOwnership.legacyCardId(targetCharacterCardName, CharacterCardManager.getInstance(context).getAllCharacterCards())) { "请选择唯一的助手" }
                chatDao.updateCharacterCardForChats(chatIds, targetCharacterCardName, owner)
            } catch (e: Exception) {
                AppLogger.e(TAG, "批量更新聊天角色卡失败: $targetCharacterCardName, chatIds=$chatIds", e)
                throw e
            }
        }
    }

    /**
     * 批量为特定聊天更新角色群组绑定
     * @return 受影响的对话数量
     */
    suspend fun assignCharacterGroupToChats(
        chatIds: List<String>,
        targetCharacterGroupId: String?
    ): Int {
        if (chatIds.isEmpty()) {
            return 0
        }
        return withContext(Dispatchers.IO) {
            try {
                chatDao.updateCharacterGroupForChats(chatIds, targetCharacterGroupId)
            } catch (e: Exception) {
                AppLogger.e(TAG, "批量更新聊天角色群组失败: $targetCharacterGroupId, chatIds=$chatIds", e)
                throw e
            }
        }
    }

    /**
     * 批量为特定聊天移除角色群组绑定
     * @return 受影响的对话数量
     */
    suspend fun clearCharacterGroupBindingForChats(
        chatIds: List<String>
    ): Int {
        if (chatIds.isEmpty()) {
            return 0
        }
        return withContext(Dispatchers.IO) {
            try {
                chatDao.clearCharacterGroupForChats(chatIds)
            } catch (e: Exception) {
                AppLogger.e(TAG, "批量清理聊天角色群组失败: chatIds=$chatIds", e)
                throw e
            }
        }
    }

    /**
     * 批量为特定聊天更新分组
     * @return 受影响的对话数量
     */
    suspend fun assignGroupToChats(
        chatIds: List<String>,
        groupName: String?
    ): Int {
        if (chatIds.isEmpty()) {
            return 0
        }
        return withContext(Dispatchers.IO) {
            try {
                chatDao.updateGroupForChats(chatIds, groupName)
            } catch (e: Exception) {
                AppLogger.e(TAG, "批量更新聊天分组失败: $groupName, chatIds=$chatIds", e)
                throw e
            }
        }
    }

    /**
     * 批量重命名对话中绑定的角色卡名称
     * @return 受影响的对话数量
     */
    suspend fun renameCharacterCardInChats(oldName: String, newName: String): Int {
        return withContext(Dispatchers.IO) {
            try {
                chatDao.renameCharacterCardBinding(oldName, newName)
            } catch (e: Exception) {
                AppLogger.e(TAG, "批量重命名对话绑定角色卡失败: $oldName -> $newName", e)
                throw e
            }
        }
    }

    /**
     * 批量重命名消息中的角色名称
     * @return 受影响的消息数量
     */
    suspend fun renameRoleNameInMessages(oldName: String, newName: String): Int {
        return withContext(Dispatchers.IO) {
            try {
                messageDao.renameRoleName(oldName, newName)
            } catch (e: Exception) {
                AppLogger.e(TAG, "批量重命名消息中的角色名失败: $oldName -> $newName", e)
                throw e
            }
        }
    }
}

data class ChatImportResult(
    val new: Int,
    val updated: Int,
    val skipped: Int
) {
    val total: Int
        get() = new + updated
}
