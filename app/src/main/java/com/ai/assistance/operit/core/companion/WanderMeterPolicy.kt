package com.ai.assistance.operit.core.companion

import java.math.BigDecimal
import java.time.LocalDate
import org.json.JSONObject

/** Call inside one CompanionStore.update per operation. The schedule date owns the
 * session counters, while the phone's date at dispatch owns the fee. */
internal object WanderMeterPolicy {
    private fun JSONObject.entry(key: String): JSONObject {
        if (!has(key)) put(key, JSONObject())
        return getJSONObject(key)
    }

    private fun session(book: JSONObject, slot: JSONObject): JSONObject =
        book.entry(slot.getString("wander_date")).entry("sessions").entry(slot.getString("id"))

    fun reserveTool(book: JSONObject, slot: JSONObject, limit: Int): Boolean {
        val session = session(book, slot)
        val used = session.optLong("tools")
        if (limit != 0 && used >= limit) return false
        session.put("tools", used + 1)
        return true
    }

    fun reserveModel(
        book: JSONObject, slot: JSONObject, day: LocalDate,
        limit: Int, dailyCost: Double, priced: Boolean, fixedCny: Double?
    ): String? {
        val cutoff = day.minusDays(2).toString()
        book.keys().asSequence().filter { it < cutoff && it != slot.getString("wander_date") }
            .toList().forEach { book.remove(it) }
        val session = session(book, slot)
        val used = session.optLong("models")
        if (limit != 0 && used >= limit) return "本场漫游已用完 $limit 次模型调用。"
        if (dailyCost > 0) {
            val today = book.entry(day.toString())
            if (today.optBoolean("unknown")) return "今日漫游已有无法核算的模型费用，已停止继续调用。"
            val spent = today.optDouble("cny", 0.0)
            if (spent >= dailyCost) return "今日漫游模型费用已达 $dailyCost 元。"
            if (!priced) return "缺少模型价格，无法核算日额度。请在 Token 统计中设置价格。"
            if (fixedCny != null && sum(spent, fixedCny) > dailyCost)
                return "本次按次计费将超过今日漫游的 $dailyCost 元额度。"
        }
        session.put("models", used + 1)
        return null
    }

    fun record(book: JSONObject, day: LocalDate, cny: Double?) {
        val today = book.entry(day.toString())
        if (cny == null) today.put("unknown", true)
        else today.put("cny", sum(today.optDouble("cny", 0.0), cny))
    }

    private fun sum(left: Double, right: Double) =
        (BigDecimal.valueOf(left) + BigDecimal.valueOf(right)).toDouble()
}
