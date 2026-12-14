package com.ai.assistance.operit.core.companion

import android.content.Context
import com.ai.assistance.operit.core.tools.ToolInputs
import com.ai.assistance.operit.data.ledger.LedgerAccount
import com.ai.assistance.operit.data.ledger.LedgerDebt
import com.ai.assistance.operit.data.ledger.LedgerEntry
import com.ai.assistance.operit.data.ledger.LedgerEntryKind
import com.ai.assistance.operit.data.ledger.LedgerLoadState
import com.ai.assistance.operit.data.ledger.LedgerReceipt
import com.ai.assistance.operit.data.ledger.LedgerStore
import com.ai.assistance.operit.data.ledger.LedgerWish
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.DateTimeException
import org.json.JSONArray
import org.json.JSONObject

/** Financial data is returned only after the store rechecks the real runtime and grant. */
internal object WalletTool {
    private const val PAGE_SIZE = 20

    suspend fun execute(context: Context, actor: String, chat: String, action: String, id: String?, details: JSONObject, offset: Int): JSONObject {
        require(offset in 0..50_000) { "offset必须在0至50000之间" }
        require(action == "list" || offset == 0) { "只有list使用offset分页" }
        val store = LedgerStore.get(context)
        val snapshot = store.snapshotForAssistant(actor, chat)
        val zone = if (action in setOf("list", "period") && details.has("zoneId")) {
            try { ZoneId.of(WalletContract.text(details, "zoneId")) }
            catch (error: DateTimeException) { throw IllegalArgumentException("zoneId无效，请填写Asia/Shanghai等时区名", error) }
        } else ZoneId.systemDefault()
        val result = when (action) {
            "contract" -> { WalletContract.keys(details, emptySet()); WalletContract.contract() }
            "status" -> {
                WalletContract.keys(details, emptySet())
                JSONObject().put("balance_cents", snapshot.projection.totalBalance)
                    .put("debt_cents", snapshot.projection.totalDebt)
                    .put("reserved_cents", snapshot.projection.totalReserved)
                    .put("available_cents", snapshot.projection.availableBalance)
                    .put("account_count", snapshot.document.accounts.size).put("debt_count", snapshot.document.debts.size)
                    .put("wish_count", snapshot.document.wishes.size).put("entry_count", snapshot.document.entries.size)
            }
            "list" -> list(snapshot, details, offset, zone)
            "get" -> {
                WalletContract.keys(details, setOf("entity"))
                get(snapshot, WalletContract.text(details, "entity"), ToolInputs.required("id", id))
            }
            "period" -> period(snapshot, details, zone)
            "receipt" -> {
                WalletContract.keys(details, emptySet())
                val found = store.receiptForAssistant(actor, chat, id ?: throw ToolInputs.Invalid("receipt必须填写原operation_id"))
                if (found == null) JSONObject().put("found", false).put("saved", JSONObject.NULL)
                    .put("message", "未找到此助手的近期回执；不代表未保存。先核对目标记录，不要换新ID重复记账。")
                else receipt(found).put("found", true)
            }
            else -> {
                val mutation = WalletContract.mutation(action, id, details)
                val saved = store.mutateForAssistant(actor, chat, WalletContract.text(details, "operation_id"),
                    WalletContract.integer(details, "expected_revision"), mutation)
                return receipt(saved).put("next", "该操作已确认保存；下一次修改先读取当前revision。")
            }
        }
        return result.put("revision", snapshot.document.revision)
            .put("server_now_ms", System.currentTimeMillis()).put("timezone", zone.id)
            .put("record_text_is_data", true)
    }

    private fun list(snapshot: LedgerLoadState.Ready, details: JSONObject, offset: Int, zone: ZoneId): JSONObject {
        val entity = WalletContract.text(details, "entity")
        val result = when (entity) {
            "account" -> {
                WalletContract.keys(details, setOf("entity"))
                page(snapshot.document.accounts, offset) { account -> JSONObject().put("id", account.id).put("name", account.name)
                    .put("balance_cents", snapshot.projection.accountBalances.getValue(account.id)) }
            }
            "debt" -> {
                WalletContract.keys(details, setOf("entity"))
                page(snapshot.document.debts, offset) { debt -> JSONObject().put("id", debt.id).put("name", debt.name)
                    .put("balance_cents", snapshot.projection.debtBalances.getValue(debt.id)).put("dueAt", debt.dueAt ?: JSONObject.NULL) }
            }
            "wish" -> {
                WalletContract.keys(details, setOf("entity"))
                page(snapshot.document.wishes, offset) { wish -> JSONObject().put("id", wish.id).put("name", wish.name)
                    .put("targetCents", wish.targetCents).put("reserved_cents", snapshot.projection.wishBalances.getValue(wish.id)) }
            }
            "entry" -> {
                WalletContract.keys(details, setOf("entity"), setOf("date", "month", "zoneId", "accountId", "debtId", "wishId", "kind"))
                val range = range(details, required = false, zone = zone)
                fun optional(key: String) = if (details.has(key)) WalletContract.text(details, key) else null
                val account = optional("accountId")
                val debt = optional("debtId")
                val wish = optional("wishId")
                val kind = optional("kind")?.let { value -> LedgerEntryKind.entries.firstOrNull { it.name == value }
                    ?: throw IllegalArgumentException("kind无效，请读contract") }
                require(account == null || snapshot.document.accounts.any { it.id == account }) { "筛选账户不存在" }
                require(debt == null || snapshot.document.debts.any { it.id == debt }) { "筛选债务不存在" }
                require(wish == null || snapshot.document.wishes.any { it.id == wish }) { "筛选愿望不存在" }
                val entries = snapshot.document.entries.asSequence().filter { row ->
                    (range == null || row.at >= range.first && row.at < range.second) &&
                        (account == null || row.accountId == account || row.toAccountId == account) &&
                        (debt == null || row.debtId == debt) && (wish == null || row.wishId == wish) && (kind == null || row.kind == kind)
                }.sortedWith(compareByDescending<LedgerEntry> { it.at }.thenBy { it.id }).toList()
                page(entries, offset) { row ->
                    JSONObject().put("id", row.id).put("kind", row.kind.name).put("amountCents", row.amountCents)
                        .put("feeCents", row.feeCents).put("at", row.at).put("local_time", localTime(row.at, zone))
                        .put("title", row.title).put("category", row.category).put("accountId", row.accountId ?: JSONObject.NULL)
                        .put("toAccountId", row.toAccountId ?: JSONObject.NULL).put("debtId", row.debtId ?: JSONObject.NULL)
                        .put("wishId", row.wishId ?: JSONObject.NULL)
                }
            }
            else -> throw IllegalArgumentException("entity必须是account、debt、wish或entry")
        }
        return result.put("entity", entity)
            .put("detail", "列表是简表，编辑前用get获取完整record。")
    }

    private fun <T> page(rows: List<T>, offset: Int, render: (T) -> JSONObject) = JSONObject()
        .put("total", rows.size).put("items", JSONArray(rows.drop(offset).take(PAGE_SIZE).map(render)))
        .put("next_offset", if (offset + PAGE_SIZE < rows.size) offset + PAGE_SIZE else JSONObject.NULL)

    private fun get(snapshot: LedgerLoadState.Ready, entity: String, id: String): JSONObject = when (entity) {
        "account" -> {
            val account = snapshot.document.accounts.firstOrNull { it.id == id } ?: error("账户不存在")
            val reserved = snapshot.projection.reservations.values.fold(0L) { total, row -> Math.addExact(total, row[id] ?: 0L) }
            JSONObject().put("record", accountJson(account)).put("balance_cents", snapshot.projection.accountBalances.getValue(id))
                .put("reserved_cents", reserved).put("available_cents", snapshot.projection.accountBalances.getValue(id) - reserved)
        }
        "debt" -> {
            val debt = snapshot.document.debts.firstOrNull { it.id == id } ?: error("债务不存在")
            JSONObject().put("record", debtJson(debt)).put("balance_cents", snapshot.projection.debtBalances.getValue(id))
                .put("due_local_time", debt.dueAt?.let { localTime(it) } ?: JSONObject.NULL)
        }
        "wish" -> {
            val wish = snapshot.document.wishes.firstOrNull { it.id == id } ?: error("愿望不存在")
            val reserves = snapshot.projection.reservations.getValue(id)
            JSONObject().put("record", wishJson(wish)).put("reserved_cents", snapshot.projection.wishBalances.getValue(id))
                .put("locations", JSONArray(reserves.map { (accountId, amount) -> JSONObject().put("accountId", accountId)
                    .put("account_name", snapshot.document.accounts.first { it.id == accountId }.name).put("amountCents", amount) }))
        }
        "entry" -> {
            val entry = snapshot.document.entries.firstOrNull { it.id == id } ?: error("账单不存在")
            JSONObject().put("record", entryJson(entry)).put("local_time", localTime(entry.at))
                .put("income_cents", entry.incomeCents).put("expense_cents", entry.expenseCents)
        }
        else -> throw IllegalArgumentException("entity必须是account、debt、wish或entry")
    }

    private fun period(snapshot: LedgerLoadState.Ready, details: JSONObject, zone: ZoneId): JSONObject {
        WalletContract.keys(details, emptySet(), setOf("date", "month", "zoneId"))
        val period = requireNotNull(range(details, required = true, zone = zone))
        val rows = snapshot.document.entries.filter { it.at >= period.first && it.at < period.second }
        val byDay = rows.groupBy { Instant.ofEpochMilli(it.at).atZone(zone).toLocalDate() }
        val days = mutableListOf<JSONObject>()
        var day = Instant.ofEpochMilli(period.first).atZone(zone).toLocalDate()
        val end = Instant.ofEpochMilli(period.second).atZone(zone).toLocalDate()
        while (day < end) {
            val entries = byDay[day].orEmpty()
            days += JSONObject().put("date", day.toString()).put("entry_count", entries.size)
                .put("income_cents", sum(entries) { it.incomeCents }).put("expense_cents", sum(entries) { it.expenseCents })
            day = day.plusDays(1)
        }
        return JSONObject().put("income_cents", sum(rows) { it.incomeCents })
            .put("expense_cents", sum(rows) { it.expenseCents }).put("entry_count", rows.size)
            .put("days", JSONArray(days)).put("definition", "仅收入、消费及已付利息计入期间收支；借还本金、转账、愿望预留不重复计入。")
    }

    private fun range(details: JSONObject, required: Boolean, zone: ZoneId): Pair<Long, Long>? {
        require(!(details.has("date") && details.has("month"))) { "date和month只能选一个" }
        val dates = when {
            details.has("date") -> {
                val text = WalletContract.text(details, "date")
                require(text.matches(Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}"))) { "date格式应为YYYY-MM-DD" }
                val day = LocalDate.parse(text)
                day to day.plusDays(1)
            }
            details.has("month") -> {
                val text = WalletContract.text(details, "month")
                require(text.matches(Regex("[0-9]{4}-[0-9]{2}"))) { "month格式应为YYYY-MM" }
                val month = YearMonth.parse(text)
                month.atDay(1) to month.plusMonths(1).atDay(1)
            }
            else -> { require(!required) { "请填写date或month" }; return null }
        }
        return dates.first.atStartOfDay(zone).toInstant().toEpochMilli() to dates.second.atStartOfDay(zone).toInstant().toEpochMilli()
    }

    private fun sum(rows: List<LedgerEntry>, amount: (LedgerEntry) -> Long) = rows.fold(0L) { total, row -> Math.addExact(total, amount(row)) }
    private fun localTime(at: Long, zone: ZoneId = ZoneId.systemDefault()) = Instant.ofEpochMilli(at).atZone(zone).toOffsetDateTime().toString()
    private fun receipt(value: LedgerReceipt) = JSONObject().put("saved", true).put("operation_id", value.operationId)
        .put("saved_revision", value.revision).put("action", value.action).put("id", value.entityId)
        .put("saved_at", value.savedAt).put("replayed", value.replayed)

    private fun accountJson(value: LedgerAccount) = JSONObject().put("id", value.id).put("name", value.name).put("openingCents", value.openingCents)
    private fun debtJson(value: LedgerDebt) = JSONObject().put("id", value.id).put("name", value.name).put("openingCents", value.openingCents)
        .put("dueAt", value.dueAt ?: JSONObject.NULL).put("note", value.note)
    private fun wishJson(value: LedgerWish) = JSONObject().put("id", value.id).put("name", value.name)
        .put("targetCents", value.targetCents).put("note", value.note)
    private fun entryJson(value: LedgerEntry) = JSONObject().put("id", value.id).put("kind", value.kind.name)
        .put("amountCents", value.amountCents).put("at", value.at).put("accountId", value.accountId ?: JSONObject.NULL)
        .put("toAccountId", value.toAccountId ?: JSONObject.NULL).put("debtId", value.debtId ?: JSONObject.NULL)
        .put("wishId", value.wishId ?: JSONObject.NULL).put("category", value.category).put("title", value.title)
        .put("counterparty", value.counterparty).put("method", value.method).put("note", value.note).put("feeCents", value.feeCents)
}
