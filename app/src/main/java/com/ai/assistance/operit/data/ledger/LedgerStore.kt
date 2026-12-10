package com.ai.assistance.operit.data.ledger

import android.content.Context
import android.util.AtomicFile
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

/** User-owned local ledger. It never enters an assistant prompt or chat sync binding. */
class LedgerStore internal constructor(private val root: File) {
    private val source = AtomicFile(File(root, "ledger.json"))
    private val lock = locks.computeIfAbsent(root.absolutePath) { Mutex() }
    private val current = MutableStateFlow<LedgerLoadState>(LedgerLoadState.Loading)
    val state = current.asStateFlow()

    companion object {
        private const val TAG = "PersonalLedger"
        private val locks = ConcurrentHashMap<String, Mutex>()
        @Volatile private var instance: LedgerStore? = null

        fun get(context: Context): LedgerStore = instance ?: synchronized(this) {
            instance ?: LedgerStore(File(context.applicationContext.filesDir, "personal_ledger")).also { instance = it }
        }
    }

    suspend fun reload() = withContext(Dispatchers.IO) {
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

    suspend fun saveAccount(account: LedgerAccount, expectedRevision: Long) = update(expectedRevision) { document ->
        document.copy(accounts = replace(document.accounts, account, { it.id }))
    }

    suspend fun saveDebt(debt: LedgerDebt, expectedRevision: Long) = update(expectedRevision) { document ->
        document.copy(debts = replace(document.debts, debt, { it.id }))
    }

    suspend fun saveWish(wish: LedgerWish, expectedRevision: Long) = update(expectedRevision) { document ->
        document.copy(wishes = replace(document.wishes, wish, { it.id }))
    }

    suspend fun saveEntry(entry: LedgerEntry, expectedRevision: Long) = update(expectedRevision) { document ->
        LedgerRules.validateEntryTime(entry)
        document.copy(entries = replace(document.entries, entry, { it.id }))
    }

    suspend fun deleteAccount(id: String, expectedRevision: Long) = update(expectedRevision) { document ->
        require(document.accounts.any { it.id == id }) { "账户不存在" }
        require(document.entries.none { it.accountId == id || it.toAccountId == id }) { "账户已有账单，请先处理关联账单后再删除" }
        document.copy(accounts = document.accounts.filterNot { it.id == id })
    }

    suspend fun deleteDebt(id: String, expectedRevision: Long) = update(expectedRevision) { document ->
        require(document.debts.any { it.id == id }) { "债务不存在" }
        require(document.entries.none { it.debtId == id }) { "债务已有借还记录，请先处理关联账单后再删除" }
        document.copy(debts = document.debts.filterNot { it.id == id })
    }

    suspend fun deleteWish(id: String, expectedRevision: Long) = update(expectedRevision) { document ->
        require(document.wishes.any { it.id == id }) { "愿望不存在" }
        require(document.entries.none { it.wishId == id }) { "愿望已有存取记录，请先处理关联记录后再删除" }
        document.copy(wishes = document.wishes.filterNot { it.id == id })
    }

    suspend fun deleteEntry(id: String, expectedRevision: Long) = update(expectedRevision) { document ->
        require(document.entries.any { it.id == id }) { "账单不存在" }
        document.copy(entries = document.entries.filterNot { it.id == id })
    }

    suspend fun exportJson(): String = withContext(Dispatchers.IO) {
        lock.withLock {
            val document = readChecked()
            publish(document)
            LedgerCodec.encode(document)
        }
    }

    /** Caller confirms replacement first. Save the original document before changing it;
     * no merge, clearing of damaged input, or automatic restore is performed here. */
    suspend fun importJson(json: String, expectedRevision: Long) = withContext(Dispatchers.IO) {
        val imported = LedgerCodec.decode(json)
        val now = System.currentTimeMillis()
        imported.entries.forEach { LedgerRules.validateEntryTime(it, now) }
        lock.withLock {
            val previous = readChecked()
            checkRevision(previous, expectedRevision)
            val next = imported.copy(revision = Math.addExact(previous.revision, 1))
            val projection = LedgerRules.project(next)
            val encoded = LedgerCodec.encode(next)
            ensureDirectory(root)
            val history = File(root, "import_history")
            ensureDirectory(history)
            val archive = AtomicFile(File(history, "before-import-${UUID.randomUUID()}.json"))
            write(archive, LedgerCodec.encode(previous))
            write(source, encoded)
            current.value = LedgerLoadState.Ready(next, projection)
        }
    }

    private suspend fun update(expectedRevision: Long, transform: (LedgerDocument) -> LedgerDocument) = withContext(Dispatchers.IO) {
        lock.withLock {
            val previous = readChecked()
            checkRevision(previous, expectedRevision)
            val next = transform(previous).copy(revision = Math.addExact(previous.revision, 1))
            val projection = LedgerRules.project(next)
            val encoded = LedgerCodec.encode(next)
            ensureDirectory(root)
            write(source, encoded)
            current.value = LedgerLoadState.Ready(next, projection)
        }
    }

    private fun checkRevision(document: LedgerDocument, expectedRevision: Long) {
        if (document.revision != expectedRevision) {
            publish(document)
            throw IllegalStateException("账本已更新，请关闭编辑窗口后重新打开再保存")
        }
    }

    private fun readChecked(): LedgerDocument = try {
        read()
    } catch (error: Exception) {
        recordReadFailure(error)
        throw IOException("账本读取失败，原文件已保留；请重新载入或检查备份", error)
    }

    private fun read(): LedgerDocument {
        // Absence is a new ledger; an existing unreadable file is never an empty ledger.
        if (!source.baseFile.exists() && !File(source.baseFile.path + ".bak").exists()) return LedgerDocument()
        val bytes = readBytes(source)
        val text = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes)).toString()
        return LedgerCodec.decode(text)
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

    private fun publish(document: LedgerDocument) {
        current.value = LedgerLoadState.Ready(document, LedgerRules.project(document))
    }

    private fun recordReadFailure(error: Exception) {
        AppLogger.e(TAG, "Ledger read rejected: ${error.javaClass.simpleName}")
        current.value = LedgerLoadState.Failed("账本读取失败，原文件已保留。请重新载入，勿删除应用数据。")
    }

    private fun ensureDirectory(directory: File) {
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("无法创建账本保存目录")
    }

    private fun write(target: AtomicFile, json: String) {
        val bytes = json.toByteArray(Charsets.UTF_8)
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

    private fun <T> replace(rows: List<T>, value: T, id: (T) -> String): List<T> {
        val position = rows.indexOfFirst { id(it) == id(value) }
        if (position < 0) return rows + value
        return rows.toMutableList().apply { this[position] = value }
    }
}
