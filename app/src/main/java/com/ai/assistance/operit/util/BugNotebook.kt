package com.ai.assistance.operit.util

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.util.Log
import com.ai.assistance.operit.BuildConfig
import java.io.Writer
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import org.json.JSONObject

/** Diagnostic records are independent of chat history and psychological state. */
class BugNotebook(context: Context) {
    private val app = context.applicationContext
    private class Database(context: Context) : SQLiteOpenHelper(context, "bug-notebook.db", null, 2) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE bugs (id TEXT PRIMARY KEY, role TEXT NOT NULL, chat TEXT NOT NULL, updated INTEGER NOT NULL, status TEXT NOT NULL, data TEXT NOT NULL, feedback INTEGER NOT NULL DEFAULT 0)")
            db.execSQL("CREATE INDEX bugs_updated ON bugs(updated DESC, id)")
            db.execSQL("CREATE INDEX bugs_owner ON bugs(role, chat, updated DESC)")
            db.execSQL("CREATE INDEX bugs_feedback ON bugs(role, chat, feedback, updated)")
        }
        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            if (oldVersion < 2) {
                db.execSQL("ALTER TABLE bugs ADD COLUMN feedback INTEGER NOT NULL DEFAULT 0")
                db.execSQL("CREATE INDEX bugs_feedback ON bugs(role, chat, feedback, updated)")
            }
        }
    }

    private fun <T> database(block: (SQLiteDatabase) -> T): T = synchronized(lock) {
        // Older Android helpers expose close() without implementing AutoCloseable.
        // Kotlin's use() inserts a cast that fails there before any record can be read.
        val helper = Database(app)
        try { block(helper.writableDatabase) } finally { helper.close() }
    }

    fun report(source: String, title: String, detail: String, role: String = "", chat: String = "",
        event: String = "", stack: String = "", expected: String = "", steps: String = "",
        disposition: String = "已记录，执行结果以原事件回执为准", version: String = BuildConfig.VERSION_NAME,
        now: Long = System.currentTimeMillis(), feedback: Boolean = false,
        guidance: String = "", repairContext: String = ""): JSONObject {
        require(title.isNotBlank() && detail.isNotBlank()) { "请填写实际问题标题与现象" }
        val safeTitle = redact(title, 240)
        val safeDetail = redact(detail, 8000)
        val safeStack = redact(stack, 24000)
        // Equal generic messages at different throw sites are separate bugs, not repeats.
        val throwSite = safeStack.lineSequence().take(3).joinToString("\n")
        // Two frames can fail the same field concurrently. Keep one pending draft per
        // frame so accepting either cannot close or overwrite the other's feedback.
        val identity = listOf(role, chat, source, version, safeTitle, safeDetail, throwSite)
        val scoped = if ((source in reportSources && event.isNotBlank()) ||
            (source in dreamSources && event.startsWith("dream:"))) identity + event else identity
        val id = MessageDigest.getInstance("SHA-256").digest(
            scoped.joinToString("\u0000").toByteArray()
        ).joinToString("") { "%02x".format(it) }
        return database { db ->
            db.beginTransaction()
            try {
                val old = read(db, id)
                val row = JSONObject().put("id", id).put("role", role).put("chat", chat)
                    .put("source", source).put("title", safeTitle).put("detail", safeDetail)
                    .put("event", redact(event, 500)).put("stack", safeStack)
                    .put("expected", redact(expected, 3000)).put("steps", redact(steps, 4000))
                    .put("disposition", disposition).put("version", version).put("status", "open")
                    .put("first_at", old?.optLong("first_at") ?: now).put("last_at", now)
                    .put("count", (old?.optLong("count") ?: 0) + 1)
                    .put("feedback_pending", old?.optLong("feedback_pending") ?: 0)
                    .put("guidance", redact(guidance, 2000))
                    .put("repair_context", redact(repairContext, 18000))
                // Unowned process diagnostics must not leak into an arbitrary assistant's chat.
                if (feedback && (role.isNotBlank() || chat.isNotBlank()))
                    row.put("feedback_pending", row.getLong("count"))
                if (old?.has("resolved_at") == true) row.put("resolved_at", old.getLong("resolved_at"))
                save(db, row)
                db.setTransactionSuccessful()
                row
            } finally { db.endTransaction() }
        }
    }

    fun page(offset: Int = 0, openOnly: Boolean = false, role: String? = null, chat: String? = null): List<JSONObject> {
        require(offset >= 0)
        return database { db ->
            val conditions = mutableListOf<String>()
            val args = mutableListOf<String>()
            if (openOnly) conditions.add("status = 'open'")
            if (role != null) { conditions.add("role = ?"); args.add(role) }
            if (chat != null) { conditions.add("chat = ?"); args.add(chat) }
            // Android's query builder validates this argument before SQLite sees it;
            // use the supported offset,count form so older devices can open every page.
            db.query("bugs", arrayOf("data"), conditions.takeIf { it.isNotEmpty() }?.joinToString(" AND "),
                args.toTypedArray(), null, null, "updated DESC, id", "$offset,20").use { cursor ->
                buildList { while (cursor.moveToNext()) add(JSONObject(cursor.getString(0))) }
            }
        }
    }

    fun get(id: String, role: String? = null, chat: String? = null): JSONObject? = database { db ->
        read(db, id)?.takeIf { (role == null || it.optString("role") == role) && (chat == null || it.optString("chat") == chat) }
    }

    fun resolve(id: String, resolved: Boolean) = database { db ->
        val row = requireNotNull(read(db, id)) { "问题记录不存在" }
        row.put("status", if (resolved) "resolved" else "open")
        row.remove("auto_repaired")
        if (resolved) row.put("resolved_at", System.currentTimeMillis()).put("feedback_pending", 0)
        save(db, row)
    }

    /** Read a bounded page only. Preparing/estimating a request never consumes notifications. */
    internal fun pendingFeedback(role: String, chat: String, includeRoleWide: Boolean): List<JSONObject> {
        require(chat.isNotBlank())
        return database { db ->
            val scope = if (includeRoleWide && role.isNotBlank()) "(chat = ? OR chat = '')" else "chat = ?"
            db.query("bugs", arrayOf("data"), "role = ? AND $scope AND feedback > 0 AND status = 'open'",
                arrayOf(role, chat), null, null, "updated ASC, id", "5").use { cursor ->
                buildList { while (cursor.moveToNext()) add(JSONObject(cursor.getString(0))) }
            }
        }
    }

    internal fun acknowledgeFeedback(items: List<FailureFeedback.Receipt>) = database { db ->
        db.beginTransaction()
        try {
            for (item in items) {
                val row = read(db, item.id) ?: continue
                // A new occurrence while the model was replying belongs to the next turn.
                if (row.optLong("feedback_pending") <= item.revision) {
                    row.put("feedback_pending", 0)
                    save(db, row)
                }
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    internal fun dismissStateFeedback(role: String, chat: String, event: String) =
        dismissFeedback(role, chat, event, reportSources, "本次报告已在同轮修正并采用，无需重交。")

    internal fun dismissDreamFeedback(role: String, chat: String, event: String) {
        if (!event.startsWith("dream:") || role.isBlank() || chat.isBlank()) return
        dismissFeedback(role, chat, event, dreamSources, "同一场梦已续接并结束，保留原故障记录，无需重做。")
    }

    private fun dismissFeedback(role: String, chat: String, event: String, sources: Set<String>, result: String) = database { db ->
        db.query("bugs", arrayOf("data"), "role = ? AND chat = ? AND feedback > 0",
            arrayOf(role, chat), null, null, null).use { cursor ->
            while (cursor.moveToNext()) {
                val row = JSONObject(cursor.getString(0))
                if (event.isNotBlank() && row.optString("event") == event && row.optString("source") in sources) {
                    row.put("feedback_pending", 0).put("status", "resolved")
                        .put("auto_repaired", true).put("resolved_at", System.currentTimeMillis())
                        .put("disposition", result)
                    save(db, row)
                }
            }
        }
    }

    /** Role-wide failures can be inspected only in that assistant's own private window. */
    internal fun feedbackDetail(id: String, role: String, chat: String, includeRoleWide: Boolean): JSONObject? = database { db ->
        read(db, id)?.takeIf { it.optString("role") == role &&
            (it.optString("chat") == chat || includeRoleWide && role.isNotBlank() && it.optString("chat").isBlank()) }
    }

    fun export(writer: Writer) = database { db ->
        writer.write("{\"format\":\"operit-bugs-v1\",\"items\":[")
        db.query("bugs", arrayOf("data"), null, null, null, null, "updated DESC, id").use { cursor ->
            var first = true
            while (cursor.moveToNext()) {
                if (!first) writer.write(",\n")
                writer.write(cursor.getString(0)); first = false
            }
        }
        writer.write("]}")
    }

    private fun read(db: SQLiteDatabase, id: String): JSONObject? =
        db.query("bugs", arrayOf("data"), "id = ?", arrayOf(id), null, null, null).use {
            if (it.moveToFirst()) JSONObject(it.getString(0)) else null
        }

    /** Share visible diagnostics only. A chat without a known owner isn't a process failure. */
    internal fun replicaKeys(role: String): List<String> = database { db ->
        require(role.isNotBlank())
        db.rawQuery("SELECT id FROM bugs WHERE role=? OR (role='' AND chat='') ORDER BY updated DESC,id",
            arrayOf(role)).use { c -> buildList { while (c.moveToNext()) add("bug:" + c.getString(0)) } }
    }

    /** Compare and install under the same lock as report, resolve and feedback acknowledgement.
     * No call to report(), which would reopen the item and create another occurrence. */
    internal fun receiveReplica(id: String, expected: String?, incoming: JSONObject,
        project: (JSONObject) -> JSONObject) = database { db ->
        val current = read(db, id)
        check(current?.let(project)?.toString() == expected) { "companion_changed_locally" }
        val row = project(incoming)
        require(row.getString("id") == id)
        if (current != null) require(row.getString("role") == current.getString("role") &&
            row.getString("chat") == current.getString("chat"))
        val open = row.getString("status") == "open"
        row.put("feedback_pending", if (open) current?.optLong("feedback_pending") ?: 0L else 0L)
        for (field in listOf("guidance", "repair_context")) row.put(field, current?.optString(field).orEmpty())
        save(db, row)
    }

    private fun save(db: SQLiteDatabase, row: JSONObject) {
        val values = ContentValues().apply {
            put("id", row.getString("id")); put("role", row.getString("role")); put("chat", row.getString("chat"))
            put("updated", row.getLong("last_at")); put("status", row.getString("status")); put("data", row.toString())
            put("feedback", row.optLong("feedback_pending"))
        }
        check(db.insertWithOnConflict("bugs", null, values, SQLiteDatabase.CONFLICT_REPLACE) != -1L) { "Bug 本写入失败" }
        replicaChanges.incrementAndGet()
    }

    companion object {
        internal val replicaChanges = java.util.concurrent.atomic.AtomicLong()
        private val dreamSources = setOf("梦境", "Calendar")
        private val lock = Any()
        private val reportSources = setOf("internal_state_report", "state_report_stream")
        private val credential = Regex("(?i)([\\\"']?(?:authorization|(?:x[-_]goog[-_]|x[-_])?api[_-]?key|access[_-]?token|refresh[_-]?token|token|password|cookie|(?:client[_-])?secret)[\\\"']?\\s*[:=]\\s*)(?:[\\\"][^\\\"]*[\\\"]|'[^']*'|[^\\s,;}&]+)")
        private val header = Regex("(?im)^\\s*(?:cookie|set-cookie|authorization)\\s*:[^\\r\\n]*")
        private val bearer = Regex("(?i)Bearer\\s+[^\\s,;\\\"']+")
        private val key = Regex("(?:sk-[A-Za-z0-9_-]{12,}|AIza[A-Za-z0-9_-]{20,})")
        internal fun redact(text: String, limit: Int = 8000): String {
            val bounded = header.replace(text.take(64000)) { "${it.value.substringBefore(':')}: [REDACTED]" }
            val clean = key.replace(credential.replace(bearer.replace(bounded, "Bearer [REDACTED]")) { "${it.groupValues[1]}[REDACTED]" }, "[REDACTED]")
            return if (clean.length <= limit && text.length <= 64000) clean else clean.take(limit) + "\n[内容过长，已截断]"
        }

        /** Error recording must never throw another application error, or recurse into AppLogger. */
        fun capture(context: Context, source: String, title: String, failure: Throwable? = null,
            detail: String = failure?.message ?: title, role: String = "", chat: String = "", event: String = "",
            disposition: String = "当前事件失败，其他独立事件可继续",
            guidance: String = "", repairContext: String = "", feedback: Boolean = true): String? {
            if (failure is CancellationException && failure !is TimeoutCancellationException) return null
            return try {
                BugNotebook(context).report(source, title, detail.ifBlank { failure?.javaClass?.name ?: title }, role, chat,
                    event, failure?.let { ThrowableTextFormatter.format(it) }.orEmpty(), disposition = disposition,
                    feedback = feedback, guidance = guidance, repairContext = repairContext).getString("id")
            } catch (save: Exception) {
                Log.e("BugNotebook", "Could not save diagnostic record", save)
                null
            }
        }

        const val instructions = "[Bug 本]遇到真实报错、功能失常或预期与实际不符，主动用 companion_bug report 记录标题、实际现象、预期、复现步骤和已有事件/回执ID。区分观察与猜测，不编造原因，不写密钥或完整私人对话。系统记录过的问题可补充语境。报告成功才说已登记；失败时简短告知，不递归报告报告工具自己的故障。出错事件保留已完成步骤和回执，跳过失败步骤，继续无依赖的下一件事；依赖失败结果的步骤不执行，不把失败当成功，不自动重放可能产生副作用的操作。普通取消、用户拒绝、睡眠或权限拦截不算Bug。同轮修正并采用的报告由宿主标记已自动修正。其他问题由用户核验后标记处理。"
    }
}
