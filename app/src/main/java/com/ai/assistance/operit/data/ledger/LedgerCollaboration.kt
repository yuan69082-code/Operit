package com.ai.assistance.operit.data.ledger

import java.security.MessageDigest
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/** An explicit user grant; selecting another assistant does not change this grant. */
data class LedgerParticipation(val assistantId: String? = null, val notifyChanges: Boolean = true)

data class LedgerReceipt(
    val assistantId: String,
    val operationId: String,
    val requestHash: String,
    val revision: Long,
    val action: String,
    val entityId: String,
    val savedAt: Long,
    val replayed: Boolean = false
)

data class LedgerNotice(
    val assistantId: String,
    val batchId: String,
    val changeCount: Int,
    val fromRevision: Long,
    val toRevision: Long,
    val body: String
)

/** The same transformations serve the user's UI and the authenticated assistant tools. */
sealed interface LedgerMutation {
    data class SaveAccount(val record: LedgerAccount) : LedgerMutation
    data class SaveDebt(val record: LedgerDebt) : LedgerMutation
    data class SaveWish(val record: LedgerWish) : LedgerMutation
    data class SaveEntry(val record: LedgerEntry) : LedgerMutation
    data class DeleteAccount(val id: String) : LedgerMutation
    data class DeleteDebt(val id: String) : LedgerMutation
    data class DeleteWish(val id: String) : LedgerMutation
    data class DeleteEntry(val id: String) : LedgerMutation

    val action: String get() = when (this) {
        is SaveAccount -> "save_account"; is SaveDebt -> "save_debt"; is SaveWish -> "save_wish"; is SaveEntry -> "save_entry"
        is DeleteAccount -> "delete_account"; is DeleteDebt -> "delete_debt"; is DeleteWish -> "delete_wish"; is DeleteEntry -> "delete_entry"
    }
    val entityId: String get() = when (this) {
        is SaveAccount -> record.id; is SaveDebt -> record.id; is SaveWish -> record.id; is SaveEntry -> record.id
        is DeleteAccount -> id; is DeleteDebt -> id; is DeleteWish -> id; is DeleteEntry -> id
    }
}

internal fun LedgerMutation.applyTo(document: LedgerDocument): LedgerDocument = when (this) {
    is LedgerMutation.SaveAccount -> document.copy(accounts = replaceLedgerRow(document.accounts, record) { it.id })
    is LedgerMutation.SaveDebt -> document.copy(debts = replaceLedgerRow(document.debts, record) { it.id })
    is LedgerMutation.SaveWish -> document.copy(wishes = replaceLedgerRow(document.wishes, record) { it.id })
    is LedgerMutation.SaveEntry -> {
        LedgerRules.validateEntryTime(record)
        document.copy(entries = replaceLedgerRow(document.entries, record) { it.id })
    }
    is LedgerMutation.DeleteAccount -> {
        require(document.accounts.any { it.id == id }) { "账户不存在" }
        require(document.entries.none { it.accountId == id || it.toAccountId == id }) { "账户已有账单，请先处理关联账单后再删除" }
        document.copy(accounts = document.accounts.filterNot { it.id == id })
    }
    is LedgerMutation.DeleteDebt -> {
        require(document.debts.any { it.id == id }) { "债务不存在" }
        require(document.entries.none { it.debtId == id }) { "债务已有借还记录，请先处理关联账单后再删除" }
        document.copy(debts = document.debts.filterNot { it.id == id })
    }
    is LedgerMutation.DeleteWish -> {
        require(document.wishes.any { it.id == id }) { "愿望不存在" }
        require(document.entries.none { it.wishId == id }) { "愿望已有存取记录，请先处理关联记录后再删除" }
        document.copy(wishes = document.wishes.filterNot { it.id == id })
    }
    is LedgerMutation.DeleteEntry -> {
        require(document.entries.any { it.id == id }) { "账单不存在" }
        document.copy(entries = document.entries.filterNot { it.id == id })
    }
}

private fun <T> replaceLedgerRow(rows: List<T>, value: T, id: (T) -> String): List<T> {
    val index = rows.indexOfFirst { id(it) == id(value) }
    return if (index < 0) rows + value else rows.toMutableList().apply { this[index] = value }
}

internal fun LedgerMutation.requestHash(expectedRevision: Long): String {
    val payloadDocument = when (this) {
        is LedgerMutation.SaveAccount -> LedgerDocument(accounts = listOf(record))
        is LedgerMutation.SaveDebt -> LedgerDocument(debts = listOf(record))
        is LedgerMutation.SaveWish -> LedgerDocument(wishes = listOf(record))
        is LedgerMutation.SaveEntry -> LedgerDocument(entries = listOf(record))
        else -> LedgerDocument()
    }
    val canonical = "$expectedRevision\n$action\n$entityId\n${LedgerCodec.encode(payloadDocument)}"
    return MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }
}

internal data class LedgerNoticeBatch(
    val assistantId: String,
    val batchId: String = UUID.randomUUID().toString(),
    val changeCount: Int,
    val fromRevision: Long,
    val toRevision: Long,
    val dueAt: Long
) {
    fun notice() = LedgerNotice(assistantId, batchId, changeCount, fromRevision, toRevision,
        "用户调整了钱包，共 $changeCount 处变动（账本版本 $fromRevision 至 $toRevision）。" +
            "可用 companion_wallet action=status 查看当前余额，再按需查明细。" +
            "这只是合并提醒，是否查看或联系用户由你决定；不代表收付款指令，不要重复记账。")
}

/** One atomic file owns money, the local grant, successful receipts and pending notices. */
internal data class LedgerStorage(
    val ledger: LedgerDocument = LedgerDocument(),
    val participation: LedgerParticipation = LedgerParticipation(),
    val receipts: List<LedgerReceipt> = emptyList(),
    val pending: LedgerNoticeBatch? = null,
    val delivering: LedgerNoticeBatch? = null
) {
    fun afterUserChange(next: LedgerDocument, now: Long): LedgerStorage {
        val owner = participation.assistantId
        if (owner == null || !participation.notifyChanges) return copy(ledger = next)
        val previous = pending
        val batch = if (previous == null) LedgerNoticeBatch(
            assistantId = owner, changeCount = 1, fromRevision = next.revision,
            toRevision = next.revision, dueAt = Math.addExact(now, 30_000L)
        ) else previous.copy(changeCount = Math.addExact(previous.changeCount, 1),
            toRevision = next.revision, dueAt = Math.addExact(now, 30_000L))
        return copy(ledger = next, pending = batch)
    }
}

internal data class LedgerAssistantUpdate(val storage: LedgerStorage, val receipt: LedgerReceipt)

/** Called only after runtime/chat authorization inside the store lock. Keeping this
 * transformation pure lets revision, idempotence and money rules be verified together. */
internal fun LedgerStorage.applyAssistantMutation(
    actor: String, operationId: String, expectedRevision: Long, mutation: LedgerMutation, now: Long
): LedgerAssistantUpdate {
    require(participation.assistantId == actor) { "这位助手未获钱包参与授权" }
    LedgerStorageCodec.identity(operationId)
    LedgerStorageCodec.identity(mutation.entityId)
    val hash = mutation.requestHash(expectedRevision)
    val prior = receipts.firstOrNull { it.assistantId == actor && it.operationId == operationId }
    if (prior != null) {
        require(prior.requestHash == hash) { "operation_id 已经成功使用，不能换内容；先查 receipt，新的修改使用新操作 ID" }
        return LedgerAssistantUpdate(this, prior.copy(replayed = true))
    }
    check(ledger.revision == expectedRevision) { "账本已更新，请重新读取当前版本并核对后再保存，不要直接重放旧修改" }
    val next = mutation.applyTo(ledger).copy(revision = Math.addExact(ledger.revision, 1))
    LedgerRules.project(next)
    val receipt = LedgerReceipt(actor, operationId, hash, next.revision, mutation.action, mutation.entityId, now)
    return LedgerAssistantUpdate(copy(ledger = next, receipts = (receipts + receipt).takeLast(LedgerStorageCodec.RECEIPT_LIMIT)), receipt)
}

/** Local envelope only. The user-facing import/export format remains the published v1. */
internal object LedgerStorageCodec {
    const val RECEIPT_LIMIT = 1_024

    fun encode(storage: LedgerStorage): String {
        validate(storage)
        return JSONObject().put("storageVersion", 1)
            .put("ledger", JSONObject(LedgerCodec.encode(storage.ledger)))
            .put("participation", JSONObject().put("assistantId", storage.participation.assistantId ?: JSONObject.NULL)
                .put("notifyChanges", storage.participation.notifyChanges))
            .put("receipts", JSONArray(storage.receipts.map { receipt -> JSONObject()
                .put("assistantId", receipt.assistantId).put("operationId", receipt.operationId)
                .put("requestHash", receipt.requestHash).put("revision", receipt.revision)
                .put("action", receipt.action).put("entityId", receipt.entityId).put("savedAt", receipt.savedAt) }))
            .put("pending", storage.pending?.let(::batchJson) ?: JSONObject.NULL)
            .put("delivering", storage.delivering?.let(::batchJson) ?: JSONObject.NULL)
            .toString(2).also { require(it.toByteArray(Charsets.UTF_8).size <= LedgerCodec.MAX_IMPORT_BYTES) { "账本及操作回执不能超过 8 MiB" } }
    }

    fun decode(text: String): LedgerStorage {
        require(text.toByteArray(Charsets.UTF_8).size <= LedgerCodec.MAX_IMPORT_BYTES) { "账本文件不能超过 8 MiB" }
        val value = JSONObject(text)
        // This is an explicit migration of the published financial document, not recovery
        // from invalid data. Any malformed version keeps failing without replacing it.
        if (!value.has("storageVersion")) return LedgerStorage(ledger = LedgerCodec.decode(text))
        exact(value, setOf("storageVersion", "ledger", "participation", "receipts", "pending", "delivering"))
        require(integer(value, "storageVersion") == 1L) { "钱包存储版本暂不支持" }
        val participation = value.getJSONObject("participation")
        exact(participation, setOf("assistantId", "notifyChanges"))
        val notify = participation.get("notifyChanges")
        require(notify is Boolean) { "钱包参与设置格式错误" }
        val receipts = value.getJSONArray("receipts")
        return LedgerStorage(
            ledger = LedgerCodec.decode(value.getJSONObject("ledger").toString()),
            participation = LedgerParticipation(if (participation.isNull("assistantId")) null else string(participation, "assistantId"), notify),
            receipts = (0 until receipts.length()).map { index ->
                val row = receipts.getJSONObject(index)
                exact(row, setOf("assistantId", "operationId", "requestHash", "revision", "action", "entityId", "savedAt"))
                LedgerReceipt(string(row, "assistantId"), string(row, "operationId"), string(row, "requestHash"),
                    integer(row, "revision"), string(row, "action"), string(row, "entityId"), integer(row, "savedAt"))
            },
            pending = if (value.isNull("pending")) null else batch(value.getJSONObject("pending")),
            delivering = if (value.isNull("delivering")) null else batch(value.getJSONObject("delivering"))
        ).also(::validate)
    }

    private fun batchJson(batch: LedgerNoticeBatch) = JSONObject().put("assistantId", batch.assistantId)
        .put("batchId", batch.batchId).put("changeCount", batch.changeCount)
        .put("fromRevision", batch.fromRevision).put("toRevision", batch.toRevision).put("dueAt", batch.dueAt)

    private fun batch(value: JSONObject): LedgerNoticeBatch {
        exact(value, setOf("assistantId", "batchId", "changeCount", "fromRevision", "toRevision", "dueAt"))
        val count = integer(value, "changeCount")
        require(count in 1..Int.MAX_VALUE.toLong()) { "钱包提醒计数无效" }
        return LedgerNoticeBatch(string(value, "assistantId"), string(value, "batchId"), count.toInt(),
            integer(value, "fromRevision"), integer(value, "toRevision"), integer(value, "dueAt"))
    }

    private fun validate(storage: LedgerStorage) {
        LedgerRules.project(storage.ledger)
        storage.participation.assistantId?.let(::actor)
        require(storage.receipts.map { it.assistantId to it.operationId }.distinct().size == storage.receipts.size) { "钱包存在重复的操作回执" }
        storage.receipts.forEach { receipt ->
            actor(receipt.assistantId)
            identity(receipt.operationId); identity(receipt.entityId)
            require(receipt.requestHash.matches(Regex("[a-f0-9]{64}")) && receipt.revision in 1..storage.ledger.revision && receipt.savedAt > 0) { "钱包操作回执无效" }
            require(receipt.action in setOf("save_account", "save_debt", "save_wish", "save_entry", "delete_account", "delete_debt", "delete_wish", "delete_entry")) { "钱包回执操作无效" }
        }
        listOfNotNull(storage.pending, storage.delivering).forEach { batch ->
            require(storage.participation.notifyChanges && storage.participation.assistantId == batch.assistantId) { "钱包提醒归属无效" }
            identity(batch.batchId)
            require(batch.changeCount > 0 && batch.fromRevision in 1..batch.toRevision && batch.toRevision <= storage.ledger.revision && batch.dueAt > 0) { "钱包提醒版本无效" }
        }
        require(storage.pending == null || storage.pending.batchId != storage.delivering?.batchId) { "钱包提醒批次重复" }
    }

    internal fun identity(value: String) {
        require(value.matches(Regex("[A-Za-z0-9._:-]{1,100}"))) { "记录或操作 ID 必须是 1 至 100 位字母、数字或 . _ : -" }
    }
    internal fun actor(value: String) {
        require(value.isNotBlank() && value.length <= 200 && !value.startsWith("group:")) { "钱包只能绑定一位独立助手" }
    }
    private fun exact(value: JSONObject, expected: Set<String>) {
        require(value.keys().asSequence().toSet() == expected) { "钱包本地字段不完整或含有不支持的字段" }
    }
    private fun string(value: JSONObject, key: String): String {
        val field = value.get(key)
        require(field is String) { "钱包字段 $key 必须是文字" }
        return field
    }
    private fun integer(value: JSONObject, key: String): Long {
        val field = value.get(key)
        require(field is Int || field is Long) { "钱包字段 $key 必须是整数" }
        return (field as Number).toLong()
    }
}
