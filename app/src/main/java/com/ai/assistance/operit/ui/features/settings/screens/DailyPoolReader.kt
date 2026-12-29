package com.ai.assistance.operit.ui.features.settings.screens

import android.database.Cursor
import androidx.sqlite.db.SupportSQLiteDatabase
import com.ai.assistance.operit.core.memory.MemorySpaceClaims
import org.json.JSONException
import org.json.JSONObject
import java.time.LocalDate
import java.time.ZoneId

internal const val POOL_PAGE = 12

internal data class PoolRows(val items: List<JSONObject>, val more: Boolean)

/** Read one assistant at a time. Filter in SQLite before counting a page, including failures. */
internal class DailyPoolReader(private val db: SupportSQLiteDatabase, private val actor: String) {
    init { require(actor.isNotBlank()) }

    private fun rows(sql: String, vararg args: Any): List<JSONObject> =
        db.query(sql, args).use { c ->
            buildList {
                while (c.moveToNext()) add(JSONObject().apply {
                    c.columnNames.forEachIndexed { index, name ->
                        when (c.getType(index)) {
                            Cursor.FIELD_TYPE_INTEGER -> put(name, c.getLong(index))
                            Cursor.FIELD_TYPE_NULL -> put(name, JSONObject.NULL)
                            else -> put(name, c.getString(index))
                        }
                    }
                })
            }
        }

    private fun page(sql: String, offset: Int, vararg args: Any): PoolRows {
        require(offset >= 0)
        val result = rows("$sql LIMIT ? OFFSET ?", *args, POOL_PAGE + 1, offset)
        return PoolRows(result.take(POOL_PAGE), result.size > POOL_PAGE)
    }

    val zone: ZoneId = run {
        val config = rows("SELECT zone FROM dm_config WHERE actor=?", actor).singleOrNull()
        ZoneId.of(requireNotNull(config) { "尚未配置此助手的记忆时区" }.getString("zone"))
    }

    fun today(): String = LocalDate.now(zone).toString()

    private data class DraftSlice(val ids: List<String>, val lastDay: String, val more: Boolean)

    /** The date and id of a draft are fixed. Changes to earlier rows must not move the next page. */
    inner class DraftPages(day: String?, state: String) {
        private val query = """SELECT id,day,state,payload,result,version,review_after,batch FROM dm_draft
            WHERE actor=? AND (?='' OR day=?) AND (?='' OR state=?)"""
        private val args = arrayOf(actor, day.orEmpty(), day.orEmpty(), state, state)
        private val pages = mutableListOf<DraftSlice>()

        @Synchronized
        fun read(offset: Int): PoolRows {
            val index = offset / POOL_PAGE
            require(offset >= 0 && offset % POOL_PAGE == 0 && index <= pages.size)
            // Keep only identities. Re-read live versions and recheck the filter on the way back.
            if (index < pages.size) {
                val slice = pages[index]
                val marks = slice.ids.joinToString { "?" }
                val items = rows("$query AND id IN ($marks) ORDER BY day DESC,id", *args, *slice.ids.toTypedArray())
                return PoolRows(items, slice.more)
            }
            val last = pages.lastOrNull()
            val order = "ORDER BY day DESC,id LIMIT ?"
            val items = if (last == null) rows("$query $order", *args, POOL_PAGE + 1)
            else rows("$query AND (day<? OR (day=? AND id>?)) $order",
                *args, last.lastDay, last.lastDay, last.ids.last(), POOL_PAGE + 1)
            val page = items.take(POOL_PAGE)
            val more = items.size > POOL_PAGE
            if (page.isNotEmpty()) {
                pages.add(DraftSlice(page.map { it.getString("id") }, page.last().getString("day"), more))
            }
            return PoolRows(page, more)
        }
    }

    fun effectiveDays() = rows("SELECT count(*) AS days FROM dm_interaction WHERE actor=?", actor)
        .single().getInt("days")

    fun threads(day: String?, state: String, offset: Int) = page(
        """SELECT id,version,payload,review_date,state,carry_date FROM dm_thread
            WHERE actor=? AND state!='closed' AND (?='' OR review_date=?) AND (?='' OR state=?)
            ORDER BY review_date,id""", offset, actor, day.orEmpty(), day.orEmpty(), state, state)

    fun linkedThreads(draft: String, offset: Int) = page(
        """SELECT t.id,t.version,t.payload,t.review_date,t.state,t.carry_date
            FROM dm_thread_source s JOIN dm_thread t ON t.actor=s.actor AND t.id=s.thread
            WHERE s.actor=? AND s.kind='draft' AND s.target=? ORDER BY t.review_date,t.id""",
        offset, actor, draft)

    fun references(thread: String, offset: Int) = page(
        """SELECT s.kind,s.target,d.id,d.day,d.state,d.payload,d.result,d.version,d.review_after,d.batch
            FROM dm_thread_source s LEFT JOIN dm_draft d
            ON s.kind='draft' AND d.actor=s.actor AND d.id=s.target
            WHERE s.actor=? AND s.thread=? ORDER BY s.kind,s.target""", offset, actor, thread)

    fun source(id: String): JSONObject? {
        // Resolve the owner before opening an imported body. Pin the same locator in
        // the second read, even if a concurrent restore replaces a source.
        val locator = rows("SELECT author,chat FROM dm_source WHERE actor=? AND id=?", actor, id)
            .singleOrNull() ?: return null
        val chat = locator.getString("chat")
        val author = locator.getString("author")
        if (author == "legacy_record" && chat.startsWith("history:")) {
            val item = chat.removePrefix("history:")
            if (item.isNotBlank()) MemorySpaceClaims.requireItem(db, actor, item)
        }
        return rows(
            """SELECT d.id,d.author,d.at,d.day,d.text,d.chat,d.digest,c.id AS current_private_chat
                FROM dm_source d LEFT JOIN chats c
                ON c.id=d.chat AND c.characterCardId=d.actor AND c.characterGroupId IS NULL
                WHERE d.actor=? AND d.id=? AND d.chat=? AND d.author=?""", actor, id, chat, author)
            .singleOrNull()
    }

    fun history(id: String, thread: Boolean, offset: Int): PoolRows =
        if (thread) page("SELECT id,version,payload FROM dm_thread_history WHERE actor=? AND id=? ORDER BY version DESC",
            offset, actor, id)
        else page("SELECT id,version,payload,state,result,reason,at FROM dm_draft_history WHERE actor=? AND id=? ORDER BY version DESC",
            offset, actor, id)

    // A nearby quote or a newer revision does not establish that this receipt is readable.
    fun published(key: JournalKey): String? = rows(
        """SELECT r.title FROM dm_record r JOIN dm_search s
            ON r.actor=s.actor AND r.uuid=s.uuid AND r.version=s.version
            WHERE r.actor=? AND r.uuid=? AND r.version=?""", actor, key.uuid, key.version)
        .singleOrNull()?.getString("title")

    fun failures(day: String?, state: String, offset: Int) = page(
        """SELECT * FROM (
            SELECT 'batch' AS kind,id,day,state,attempts,retry_at,error,sources FROM dm_batch
            WHERE actor=? AND state IN ('retry','blocked')
            UNION ALL
            SELECT 'review',day,day,state,attempts,retry_at,error,'[]' FROM dm_review
            WHERE actor=? AND (state='blocked' OR (state='pending' AND error!=''))
            ) WHERE (?='' OR day=?) AND (?='' OR kind=?) ORDER BY day DESC,kind,id""",
        offset, actor, actor, day.orEmpty(), day.orEmpty(), state, state)

    fun jobs(failedOnly: Boolean, offset: Int) = page(
        """SELECT * FROM (
            SELECT j.id,j.source,j.state,j.created,j.error,
                (SELECT count(*) FROM dm_transfer_item i WHERE i.actor=j.actor AND i.job=j.id) AS total,
                (SELECT count(*) FROM dm_transfer_item i WHERE i.actor=j.actor AND i.job=j.id AND i.state='done') AS completed,
                (SELECT count(*) FROM dm_transfer_item i WHERE i.actor=j.actor AND i.job=j.id AND (i.error!='' OR i.attempts>0)) AS failed
            FROM dm_transfer_job j WHERE j.actor=?
            ) WHERE ?=0 OR state='failed' OR failed>0 ORDER BY created DESC,id""",
        offset, actor, if (failedOnly) 1 else 0)

    fun items(job: String, failedOnly: Boolean, offset: Int): PoolRows {
        MemorySpaceClaims.requireJob(db, actor, job)
        return page(
            """SELECT id,title,origin,at,state,position,attempts,retry_at,error,
                substr(body,1,160) AS excerpt FROM dm_transfer_item
                WHERE actor=? AND job=? AND (?=0 OR error!='' OR attempts>0) ORDER BY id""",
            offset, actor, job, if (failedOnly) 1 else 0)
    }

    // An import may span many registrations. A part records the original receipt.
    // Only matching live heads can be described as currently searchable on this device.
    fun registrations(item: String, offset: Int): PoolRows {
        MemorySpaceClaims.requireItem(db, actor, item)
        return page(
            """SELECT p.start,p.uuid,p.receipt,o.result,s.version AS published,
                    CASE WHEN s.vector IS NULL THEN 0 ELSE 1 END AS vector_present
                FROM dm_transfer_part p
                LEFT JOIN dm_operation o ON o.actor=p.actor AND o.id=p.receipt AND o.state='saved'
                LEFT JOIN dm_record r ON r.actor=p.actor AND r.uuid=p.uuid
                LEFT JOIN dm_search s ON s.actor=r.actor AND s.uuid=r.uuid AND s.version=r.version
                WHERE p.actor=? AND p.item=? ORDER BY p.start""",
            offset, actor, item)
    }

    // Fixed-size slices use SQLite character offsets. Import progress uses UTF-16 instead.
    fun body(item: String, part: Int): JSONObject? {
        MemorySpaceClaims.requireItem(db, actor, item)
        return rows(
            """SELECT substr(body,?,1600) AS body,length(body)>? AS more
                FROM dm_transfer_item WHERE actor=? AND id=?""",
            part * 1600 + 1, (part + 1) * 1600, actor, item).singleOrNull()
    }

    fun original(item: String, part: Int): JSONObject? {
        MemorySpaceClaims.requireItem(db, actor, item)
        return rows(
            """SELECT raw,origin,digest,last FROM dm_transfer_content
                WHERE actor=? AND item=? AND category='original' AND seq=?""", actor, item, part).singleOrNull()
    }
}

internal fun JSONObject.poolArray(key: String): List<JSONObject> {
    val values = optJSONArray(key) ?: return emptyList()
    return (0 until values.length()).map { values.getJSONObject(it) }
}

internal fun JSONObject.poolResult(): JSONObject? = optString("result").takeIf { it.isNotBlank() }?.let { JSONObject(it) }

internal fun JSONObject.poolReceipts(): List<JournalKey> {
    if (optString("state") !in setOf("published", "linked")) return emptyList()
    val result = poolResult()?.takeIf { it.opt("saved") == true } ?: return emptyList()
    return result.poolArray("receipts").mapNotNull {
        val uuid = it.opt("uuid") as? String ?: return@mapNotNull null
        val number = it.opt("version") as? Number ?: return@mapNotNull null
        val version = number.toInt()
        if (it.opt("saved") == true && uuid.isNotBlank() && version > 0 && number.toDouble() == version.toDouble())
            JournalKey(uuid, version) else null
    }.distinct()
}

internal fun JSONObject.poolRegistration(): JournalKey? {
    val raw = opt("result") as? String ?: return null
    val uuid = opt("uuid") as? String ?: return null
    val receipt = opt("receipt") as? String ?: return null
    if (raw.isBlank() || uuid.isBlank() || receipt.isBlank()) return null
    // A damaged or missing operation is not evidence of a successful registration.
    val result = try { JSONObject(raw) } catch (_: JSONException) { return null }
    val revision = result.opt("version") as? Number ?: return null
    val version = revision.toInt()
    if (result.opt("uuid") != uuid || result.opt("saved") != true || result.opt("receipt") != receipt ||
        version <= 0 || revision.toDouble() != version.toDouble()) return null
    return JournalKey(uuid, version)
}
