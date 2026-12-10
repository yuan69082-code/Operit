package com.ai.assistance.operit.data.ledger

import org.json.JSONArray
import org.json.JSONObject

/** The versioned export is also the stored document; monetary values are integer cents. */
object LedgerCodec {
    const val MAX_IMPORT_BYTES = 8 * 1024 * 1024

    fun encode(document: LedgerDocument): String = JSONObject().apply {
        put("schemaVersion", document.schemaVersion)
        put("revision", document.revision)
        put("accounts", JSONArray(document.accounts.map { account -> JSONObject().apply {
            put("id", account.id); put("name", account.name); put("openingCents", account.openingCents)
        } }))
        put("debts", JSONArray(document.debts.map { debt -> JSONObject().apply {
            put("id", debt.id); put("name", debt.name); put("openingCents", debt.openingCents)
            put("dueAt", debt.dueAt ?: JSONObject.NULL); put("note", debt.note)
        } }))
        put("wishes", JSONArray(document.wishes.map { wish -> JSONObject().apply {
            put("id", wish.id); put("name", wish.name); put("targetCents", wish.targetCents); put("note", wish.note)
        } }))
        put("entries", JSONArray(document.entries.map { entry -> JSONObject().apply {
            put("id", entry.id); put("kind", entry.kind.name); put("amountCents", entry.amountCents); put("at", entry.at)
            put("accountId", entry.accountId ?: JSONObject.NULL); put("toAccountId", entry.toAccountId ?: JSONObject.NULL)
            put("debtId", entry.debtId ?: JSONObject.NULL); put("wishId", entry.wishId ?: JSONObject.NULL)
            put("category", entry.category); put("title", entry.title); put("counterparty", entry.counterparty)
            put("method", entry.method); put("note", entry.note); put("feeCents", entry.feeCents)
        } }))
    }.toString(2).also { require(it.toByteArray(Charsets.UTF_8).size <= MAX_IMPORT_BYTES) { "账本文件超过 8 MiB，请减少过长备注后再保存" } }

    fun decode(json: String): LedgerDocument {
        require(json.toByteArray(Charsets.UTF_8).size <= MAX_IMPORT_BYTES) { "账本文件不能超过 8 MiB" }
        val root = JSONObject(json)
        exact(root, setOf("schemaVersion", "revision", "accounts", "debts", "wishes", "entries"))
        val schemaVersion = integer(root, "schemaVersion")
        require(schemaVersion == 1L) { "此账本版本暂不支持，请更新软件后再打开" }
        return LedgerDocument(
            schemaVersion = 1,
            revision = integer(root, "revision"),
            accounts = rows(root, "accounts").map { row ->
                exact(row, setOf("id", "name", "openingCents"))
                LedgerAccount(text(row, "id"), text(row, "name"), integer(row, "openingCents"))
            },
            debts = rows(root, "debts").map { row ->
                exact(row, setOf("id", "name", "openingCents", "dueAt", "note"))
                LedgerDebt(text(row, "id"), text(row, "name"), integer(row, "openingCents"),
                    if (row.isNull("dueAt")) null else integer(row, "dueAt"), text(row, "note"))
            },
            wishes = rows(root, "wishes").map { row ->
                exact(row, setOf("id", "name", "targetCents", "note"))
                LedgerWish(text(row, "id"), text(row, "name"), integer(row, "targetCents"), text(row, "note"))
            },
            entries = rows(root, "entries").map { row ->
                exact(row, setOf("id", "kind", "amountCents", "at", "accountId", "toAccountId", "debtId", "wishId",
                    "category", "title", "counterparty", "method", "note", "feeCents"))
                LedgerEntry(
                    id = text(row, "id"), kind = LedgerEntryKind.valueOf(text(row, "kind")),
                    amountCents = integer(row, "amountCents"), at = integer(row, "at"),
                    accountId = optionalText(row, "accountId"), toAccountId = optionalText(row, "toAccountId"),
                    debtId = optionalText(row, "debtId"), wishId = optionalText(row, "wishId"),
                    category = text(row, "category"), title = text(row, "title"), counterparty = text(row, "counterparty"),
                    method = text(row, "method"), note = text(row, "note"), feeCents = integer(row, "feeCents")
                )
            }
        ).also { LedgerRules.project(it) }
    }

    private fun rows(root: JSONObject, key: String): List<JSONObject> {
        val values = root.getJSONArray(key)
        return (0 until values.length()).map { values.getJSONObject(it) }
    }

    private fun exact(value: JSONObject, expected: Set<String>) {
        require(value.keys().asSequence().toSet() == expected) { "账本字段不完整或含有不支持的字段" }
    }

    private fun text(value: JSONObject, key: String): String {
        val field = value.get(key)
        require(field is String) { "账本文字字段格式错误" }
        return field
    }

    private fun optionalText(value: JSONObject, key: String): String? = if (value.isNull(key)) null else text(value, key)

    private fun integer(value: JSONObject, key: String): Long {
        val field = value.get(key)
        require(field is Int || field is Long) { "账本金额和时间必须使用整数，不能使用小数或文字" }
        return (field as Number).toLong()
    }
}
