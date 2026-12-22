package com.ai.assistance.operit.data.ledger

import android.content.Context
import android.util.AtomicFile
import com.ai.assistance.operit.api.chat.enhance.ToolExecutionManager
import com.ai.assistance.operit.data.preferences.AssistantScope
import com.ai.assistance.operit.data.preferences.CharacterCardManager
import com.ai.assistance.operit.data.repository.ChatHistoryManager
import com.ai.assistance.operit.util.AppLogger
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** User-owned money. Only the explicitly bound assistant can read it through authenticated tools. */
class LedgerStore internal constructor(private val root: File, private val context: Context? = null) {
    private val source = AtomicFile(File(root, "ledger.json"))
    private val lock = locks.computeIfAbsent(root.absolutePath) { Mutex() }
    private val current = MutableStateFlow<LedgerLoadState>(LedgerLoadState.Loading)
    val state = current.asStateFlow()

    companion object {
        private const val TAG = "PersonalLedger"
        private val locks = ConcurrentHashMap<String, Mutex>()
        @Volatile private var instance: LedgerStore? = null

        fun get(context: Context): LedgerStore = instance ?: synchronized(this) {
            instance ?: LedgerStore(File(context.applicationContext.filesDir, "personal_ledger"), context.applicationContext).also { instance = it }
        }
    }

    suspend fun reload(): Unit = withContext(Dispatchers.IO) {
        lock.withLock {
            try {
                publish(read())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                recordReadFailure(error)
            }
        }
    }

    suspend fun saveAccount(account: LedgerAccount, expectedRevision: Long) = update(expectedRevision, LedgerMutation.SaveAccount(account))
    suspend fun saveDebt(debt: LedgerDebt, expectedRevision: Long) = update(expectedRevision, LedgerMutation.SaveDebt(debt))
    suspend fun saveWish(wish: LedgerWish, expectedRevision: Long) = update(expectedRevision, LedgerMutation.SaveWish(wish))
    suspend fun saveEntry(entry: LedgerEntry, expectedRevision: Long) = update(expectedRevision, LedgerMutation.SaveEntry(entry))
    suspend fun deleteAccount(id: String, expectedRevision: Long) = update(expectedRevision, LedgerMutation.DeleteAccount(id))
    suspend fun deleteDebt(id: String, expectedRevision: Long) = update(expectedRevision, LedgerMutation.DeleteDebt(id))
    suspend fun deleteWish(id: String, expectedRevision: Long) = update(expectedRevision, LedgerMutation.DeleteWish(id))
    suspend fun deleteEntry(id: String, expectedRevision: Long) = update(expectedRevision, LedgerMutation.DeleteEntry(id))

    suspend fun setParticipation(participation: LedgerParticipation, expectedRevision: Long) = withContext(Dispatchers.IO) {
        requireUserCall()
        lock.withLock {
            val previous = readChecked()
            checkRevision(previous, expectedRevision)
            participation.assistantId?.let { actor ->
                LedgerStorageCodec.actor(actor)
                context?.let { app ->
                    require(CharacterCardManager.getInstance(app).getAllCharacterCards().any { it.id == actor }) { "所选助手已不存在" }
                }
            }
            if (participation != previous.participation) {
                commit(previous.copy(ledger = previous.ledger.copy(revision = Math.addExact(previous.ledger.revision, 1)),
                    participation = participation, pending = null, delivering = null))
                context?.let(LedgerNotifications::participationChanged)
            } else publish(previous)
        }
        scheduleNotifications()
    }

    suspend fun snapshotForAssistant(actor: String, chat: String): LedgerLoadState.Ready = withContext(Dispatchers.IO) {
        lock.withLock {
            val storage = readChecked()
            requireAssistant(storage, actor, chat)
            publish(storage)
        }
    }

    suspend fun mutateForAssistant(
        actor: String,
        chat: String,
        operationId: String,
        expectedRevision: Long,
        mutation: LedgerMutation
    ): LedgerReceipt = withContext(Dispatchers.IO) {
        val result = lock.withLock {
            val previous = readChecked()
            requireAssistant(previous, actor, chat)
            publish(previous)
            val update = previous.applyAssistantMutation(actor, operationId, expectedRevision, mutation, System.currentTimeMillis())
            // The author and receipt commit with money. No notice is created for the
            // same assistant's own edit, including after process death or a lost reply.
            if (!update.receipt.replayed) commit(update.storage)
            update.receipt
        }
        scheduleNotifications()
        result
    }

    suspend fun receiptForAssistant(actor: String, chat: String, operationId: String): LedgerReceipt? = withContext(Dispatchers.IO) {
        lock.withLock {
            val storage = readChecked()
            requireAssistant(storage, actor, chat)
            LedgerStorageCodec.identity(operationId)
            storage.receipts.firstOrNull { it.assistantId == actor && it.operationId == operationId }
        }
    }

    suspend fun nextNoticeDueAt(): Long? = withContext(Dispatchers.IO) {
        lock.withLock {
            val storage = readChecked()
            publish(storage)
            storage.delivering?.dueAt ?: storage.pending?.dueAt
        }
    }

    /** The synchronous publisher must deduplicate batchId and must not call LedgerStore.
     * The lock serializes binding changes with publication, and the frozen batch is durable
     * before publication. A publisher/ack failure retains that same batch for the next call. */
    suspend fun deliverNotice(now: Long, publish: (LedgerNotice) -> Unit): Boolean = withContext(Dispatchers.IO) {
        lock.withLock {
            var storage = readChecked()
            val batch = storage.delivering ?: storage.pending?.takeIf { it.dueAt <= now } ?: return@withLock false
            check(storage.participation.notifyChanges && storage.participation.assistantId == batch.assistantId) { "钱包提醒授权已变更" }
            if (storage.delivering == null) {
                storage = storage.copy(pending = null, delivering = batch)
                commit(storage)
            }
            publish(batch.notice())
            commit(storage.copy(delivering = null))
            true
        }
    }

    suspend fun exportJson(): String = withContext(Dispatchers.IO) {
        lock.withLock {
            requireUserCall()
            val storage = readChecked()
            publish(storage)
            LedgerCodec.encode(storage.ledger)
        }
    }

    /** Caller confirms replacement first. Save the original document before changing it;
     * no merge, clearing of damaged input, or automatic restore is performed here. */
    suspend fun importJson(json: String, expectedRevision: Long) = withContext(Dispatchers.IO) {
        requireUserCall()
        val imported = LedgerCodec.decode(json)
        val now = System.currentTimeMillis()
        imported.entries.forEach { LedgerRules.validateEntryTime(it, now) }
        lock.withLock {
            val previous = readChecked()
            checkRevision(previous, expectedRevision)
            val next = imported.copy(revision = Math.addExact(previous.ledger.revision, 1))
            val storage = previous.afterUserChange(next, now)
            val encoded = LedgerStorageCodec.encode(storage)
            ensureDirectory(root)
            val history = File(root, "import_history")
            ensureDirectory(history)
            val archive = AtomicFile(File(history, "before-import-${UUID.randomUUID()}.json"))
            write(archive, LedgerCodec.encode(previous.ledger))
            write(source, encoded)
            replicaChanges.incrementAndGet()
            publish(storage)
        }
        scheduleNotifications()
    }

    private suspend fun update(expectedRevision: Long, mutation: LedgerMutation) = withContext(Dispatchers.IO) {
        requireUserCall()
        lock.withLock {
            val previous = readChecked()
            checkRevision(previous, expectedRevision)
            val next = mutation.applyTo(previous.ledger).copy(revision = Math.addExact(previous.ledger.revision, 1))
            commit(previous.afterUserChange(next, System.currentTimeMillis()))
        }
        scheduleNotifications()
    }

    private fun checkRevision(storage: LedgerStorage, expectedRevision: Long) {
        if (storage.ledger.revision != expectedRevision) {
            publish(storage)
            throw IllegalStateException("账本已更新，请重新读取当前版本并核对后再保存，不要直接重放旧修改")
        }
    }

    private fun requireUserCall() {
        require(ToolExecutionManager.currentToolRuntimeContext() == null && AssistantScope.callerId() == null) { "助手必须通过已授权的钱包工具操作，不能修改用户参与设置或整本导入导出" }
    }

    private suspend fun requireAssistant(storage: LedgerStorage, actor: String, chat: String) {
        val runtime = ToolExecutionManager.currentToolRuntimeContext()
        require(runtime != null && runtime.callerCardId == actor && runtime.callerChatId == chat) { "钱包身份必须由当前执行请求绑定" }
        LedgerStorageCodec.actor(actor)
        val app = requireNotNull(context) { "钱包工具缺少应用上下文" }
        val metadata = ChatHistoryManager.getInstance(app).getChatMetadata(chat) ?: error("会话不存在")
        require(metadata.characterGroupId.isNullOrBlank() && metadata.characterCardId == actor) { "钱包只能在所属助手的私聊中使用，群聊不可访问" }
        require(CharacterCardManager.getInstance(app).getAllCharacterCards().any { it.id == actor }) { "助手已不存在" }
        require(storage.participation.assistantId == actor) { "用户尚未在钱包中允许这位助手参与，不能读取或改动账本" }
    }

    internal val replicaChanges = java.util.concurrent.atomic.AtomicLong()

    private fun replicaText(document: LedgerDocument): String? =
        if (document == LedgerDocument()) null else org.json.JSONObject(LedgerCodec.encode(document)).toString()

    // Cloud IO runs off the main thread. Share the document, never the grants, receipts or outbox.
    internal fun replicaRead(): String? = kotlinx.coroutines.runBlocking {
        lock.withLock { replicaText(readChecked().ledger) }
    }

    internal suspend fun replicaApply(expected: String?, text: String) {
        val incoming = LedgerCodec.decode(text)
        lock.withLock {
            val old = readChecked()
            check(replicaText(old.ledger) == expected) { "companion_changed_locally" }
            if (incoming == old.ledger) return@withLock
            // Keep optimistic checks in an already open editor effective across remote edits.
            val next = if (incoming.revision > old.ledger.revision) incoming else
                incoming.copy(revision = Math.addExact(old.ledger.revision, 1L))
            commit(old.copy(ledger = next))
        }
    }

    private fun commit(storage: LedgerStorage) {
        val encoded = LedgerStorageCodec.encode(storage)
        ensureDirectory(root)
        write(source, encoded)
        replicaChanges.incrementAndGet()
        publish(storage)
    }

    private fun scheduleNotifications() {
        val app = context ?: return
        try {
            LedgerNotifications.schedule(app)
        } catch (error: Exception) {
            // Money is already durable. A notification scheduling error cannot report
            // the successful financial edit as failed and invite a duplicate edit.
            AppLogger.e(TAG, "Ledger notice scheduling failed: ${error.javaClass.simpleName}")
        }
    }

    private fun readChecked(): LedgerStorage = try {
        read()
    } catch (error: Exception) {
        recordReadFailure(error)
        throw IOException("账本读取失败，原文件已保留；请重新载入或检查备份", error)
    }

    private fun read(): LedgerStorage {
        // Absence is a new ledger; an existing unreadable file is never an empty ledger.
        if (!source.baseFile.exists() && !File(source.baseFile.path + ".bak").exists()) return LedgerStorage()
        val bytes = readBytes(source)
        val text = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes)).toString()
        return LedgerStorageCodec.decode(text)
    }

    private fun readBytes(target: AtomicFile): ByteArray = target.openRead().use { input ->
        val buffer = ByteArray(16_384)
        val output = ByteArrayOutputStream()
        while (true) {
            val count = input.read(buffer)
            if (count == -1) break
            require(output.size() + count <= LedgerCodec.MAX_IMPORT_BYTES) { "账本文件不能超过 8 MiB" }
            output.write(buffer, 0, count)
        }
        output.toByteArray()
    }

    private fun publish(storage: LedgerStorage): LedgerLoadState.Ready =
        LedgerLoadState.Ready(storage.ledger, LedgerRules.project(storage.ledger), storage.participation).also { current.value = it }

    private fun recordReadFailure(error: Exception) {
        AppLogger.e(TAG, "Ledger read rejected: ${error.javaClass.simpleName}")
        current.value = LedgerLoadState.Failed("账本读取失败，原文件已保留。请重新载入，勿删除应用数据。")
    }

    private fun ensureDirectory(directory: File) {
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("无法创建账本保存目录")
    }

    private fun write(target: AtomicFile, json: String) {
        val bytes = json.toByteArray(Charsets.UTF_8)
        require(bytes.size <= LedgerCodec.MAX_IMPORT_BYTES) { "账本文件不能超过 8 MiB" }
        val stream = target.startWrite()
        var finished = false
        try {
            stream.write(bytes)
            stream.fd.sync()
            target.finishWrite(stream)
            finished = true
            // Some Android AtomicFile implementations only log rename/sync failure.
            // The published snapshot must be supported by the actual committed bytes.
            if (!readBytes(target).contentEquals(bytes)) throw IOException("账本写入核对失败")
        } catch (error: Exception) {
            if (!finished) target.failWrite(stream)
            AppLogger.e(TAG, "Ledger write failed: ${error.javaClass.simpleName}")
            throw IOException("账本保存未确认成功，请重新载入核对后再操作", error)
        }
    }

}
