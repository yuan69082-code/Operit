package com.ai.assistance.operit.data.sync

import android.content.Context
import com.ai.assistance.operit.util.BugNotebook
import org.json.JSONObject

/** A passive notebook projection. Local correction drafts, delivery receipts and
 * instructions to retry a tool must never travel to another phone. */
internal class DiagnosticsReplica(context: Context, private val role: String) : CompanionSource {
    override val domain = "diagnostics"
    private val book = BugNotebook(context)
    private val pattern = Regex("bug:[a-f0-9]{64}")

    init { require(role.isNotBlank()) }

    override fun generation() = BugNotebook.replicaChanges.get()
    override fun keys() = book.replicaKeys(role)

    private fun id(key: String): String {
        require(pattern.matches(key))
        return key.substringAfter(':')
    }

    private fun belongs(row: JSONObject) = row.getString("role") == role ||
        row.getString("role").isEmpty() && row.getString("chat").isEmpty()

    private fun project(row: JSONObject): JSONObject {
        require(belongs(row))
        val status = row.getString("status")
        require(status == "open" || status == "resolved")
        val result = JSONObject().put("id", row.getString("id")).put("role", row.getString("role"))
            .put("chat", row.getString("chat")).put("status", status)
            .put("first_at", row.getLong("first_at")).put("last_at", row.getLong("last_at"))
            .put("count", row.getLong("count"))
        if (row.has("resolved_at")) result.put("resolved_at", row.getLong("resolved_at"))
        if (row.optBoolean("auto_repaired")) result.put("auto_repaired", true)
        for ((field, size) in visible) result.put(field, BugNotebook.redact(row.optString(field), size))
        return result
    }

    override fun read(key: String) = book.get(id(key))?.takeIf(::belongs)?.let(::project)

    override suspend fun unpack(key: String, row: JSONObject): JSONObject {
        require(row.getString("id") == id(key))
        return project(row)
    }

    override suspend fun apply(key: String, expected: String?, row: JSONObject?) {
        book.receiveReplica(id(key), expected, requireNotNull(row), ::project)
    }

    override fun merge(key: String, base: JSONObject?, local: JSONObject?, remote: JSONObject?): CompanionMerge.Result {
        if (local == null || remote == null) return CompanionMerge.merge(key, base, local, remote)
        // A later recurrence reopens a previously resolved report. A resolution for
        // the same occurrence wins over an older open copy from the other handset.
        val latest = compareBy<JSONObject> { it.getLong("last_at") }
            .thenBy { it.optLong("resolved_at") }.thenBy { it.getString("status") == "resolved" }
        val winner = if (latest.compare(local, remote) > 0) local else remote
        val out = JSONObject(winner.toString())
            .put("first_at", minOf(local.getLong("first_at"), remote.getLong("first_at")))
            .put("count", maxOf(local.getLong("count"), remote.getLong("count")))
        return CompanionMerge.Result(out, false)
    }

    private companion object {
        val visible = mapOf("source" to 240, "title" to 240, "detail" to 8000, "stack" to 24000,
            "event" to 500, "expected" to 3000, "steps" to 4000, "disposition" to 2000, "version" to 240)
    }
}
