package com.ai.assistance.operit.core.memory

import androidx.sqlite.db.SupportSQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.ZoneId

/** User browsing shares the same publication boundary as daily recall. No tool
 * receipts, model calls, memory exposures or archive state changes on this path. */
internal class MemoryJournal(private val db: SupportSQLiteDatabase) {
    /** Keep only identities already paged through. A sync can move a not-yet-read
     * record ahead of the old offset. Revisit the sorted prefix and pick unseen IDs.
     * Re-reading a page always checks the live publication boundary and filter. */
    class Window {
        private var scope: List<Any?>? = null
        private val seen = linkedSetOf<String>()
        private var more = true

        @Synchronized
        fun select(key: List<Any?>, offset: Int, scan: (Int, (String) -> Boolean) -> Unit): Pair<List<String>, Boolean> {
            require(scope == null || scope == key) { "查看范围已改变，请重新读取。" }
            scope = key
            val end = Math.addExact(offset, 12)
            if (more && seen.size < end) {
                var extra = false
                scan(Math.addExact(end, 1)) { id ->
                    if (id !in seen && seen.size == end) extra = true else seen.add(id)
                    !extra
                }
                more = extra
            }
            return seen.asSequence().drop(offset).take(12).toList() to (seen.size > end || more)
        }
    }

    fun page(actor: String, query: String, order: String, filter: String, offset: Int,
             section: String, day: String?, zone: ZoneId, window: Window = Window()): JSONObject {
        require(actor.isNotBlank() && query.length <= 200 && offset >= 0)
        val sort = when (order) {
            "source" -> "r.source_at DESC"
            "latest" -> "r.recorded_at DESC"
            "importance" -> "r.importance DESC,r.source_at DESC"
            else -> error("未知排列方式")
        }
        val kind = when (section) {
            "all" -> ""
            "ledger" -> " AND r.kind IN ('commitment','account')"
            else -> error("未知记忆分区")
        }
        val condition = when (filter) {
            "all" -> ""
            "protected" -> " AND r.protected=1"
            "cold" -> " AND r.retention='cold'"
            "event" -> " AND r.kind='event'"
            "commitment", "account" -> " AND r.kind='$filter'"
            "active", "resolved", "uncertain" -> " AND r.state='$filter'"
            "undated" -> " AND r.source_at<=0"
            "legacy" -> """ AND EXISTS(SELECT 1 FROM dm_point p JOIN dm_source d
                ON d.actor=p.actor AND d.id=p.source WHERE p.actor=r.actor AND p.uuid=r.uuid
                AND p.version=r.version AND d.author='legacy_record')"""
            else -> error("未知记忆分类")
        }
        val args = mutableListOf<Any>(actor, query, query)
        val dates = if (day == null) "" else {
            val date = LocalDate.parse(day)
            args.add(date.atStartOfDay(zone).toInstant().toEpochMilli())
            args.add(date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli())
            " AND r.source_at>0 AND r.source_at>=? AND r.source_at<?"
        }
        val from = """FROM dm_record r JOIN dm_search s ON s.actor=r.actor AND s.uuid=r.uuid AND s.version=r.version
            WHERE r.actor=? AND (?='' OR instr(lower(r.title||' '||s.body||' '||s.tags),lower(?))>0)
                $kind $condition $dates"""
        val (ids, more) = window.select(listOf(actor, query, order, filter, section, day, zone), offset) { limit, accept ->
            db.query("SELECT r.uuid $from ORDER BY $sort,r.uuid LIMIT ?", (args + limit).toTypedArray()).use { c ->
                while (c.moveToNext()) if (!accept(c.getString(0))) break
            }
        }
        val marks = ids.joinToString { "?" }
        val rows = if (ids.isEmpty()) emptyList() else db.query("""SELECT r.uuid,r.version,r.title,substr(s.body,1,520),r.kind,r.layer,r.importance,
                r.protected,r.state,r.source_at,r.recorded_at,r.retention $from AND r.uuid IN ($marks)""",
            (args + ids).toTypedArray()).use { c -> buildList {
            while (c.moveToNext()) add(JSONObject().put("uuid", c.getString(0)).put("version", c.getInt(1)).put("title", c.getString(2))
                .put("excerpt", c.getString(3)).put("kind", c.getString(4)).put("layer", c.getInt(5)).put("importance", c.getDouble(6))
                .put("protected", c.getInt(7) == 1).put("state", c.getString(8)).put("source_at", c.getLong(9))
                .put("recorded_at", c.getLong(10)).put("retention", c.getString(11)))
        } }
        val items = rows.sortedBy { ids.indexOf(it.getString("uuid")) }
        if (items.isNotEmpty()) addQuotes(actor, items)
        return JSONObject().put("items", JSONArray(items)).put("next_offset", if (more) offset + 12 else JSONObject.NULL)
    }

    // A migrated statement, assistant reply, previous revision or repeated text
    // at another offset must never become a first-person quotation on the shelf.
    private fun addQuotes(actor: String, items: List<JSONObject>) {
        val byId = items.associateBy { it.getString("uuid") }
        val marks = byId.keys.joinToString { "?" }
        db.query("""SELECT p.uuid,p.version,p.start,p.quote,d.text,d.author,c.id
            FROM dm_point p JOIN dm_source d ON d.actor=p.actor AND d.id=p.source
            JOIN dm_record r ON r.actor=p.actor AND r.uuid=p.uuid AND r.version=p.version
            LEFT JOIN chats c ON c.id=d.chat AND c.characterCardId=d.actor AND c.characterGroupId IS NULL
            WHERE p.actor=? AND p.uuid IN ($marks) AND d.author IN ('user','legacy_record')
            ORDER BY p.uuid,p.point""", arrayOf<Any>(actor, *byId.keys.toTypedArray())).use { c ->
            while (c.moveToNext()) {
                val row = byId[c.getString(0)] ?: continue
                if (row.getInt("version") != c.getInt(1)) continue
                if (c.getString(5) == "legacy_record") row.put("legacy", true)
                else if (!row.has("verified_quote") && !c.isNull(6) &&
                    exact(c.getString(4), c.getInt(2), c.getString(3))) row.put("verified_quote", c.getString(3))
            }
        }
    }

    fun proof(actor: String, point: JSONObject): JSONObject? {
        val id = point.optString("source")
        if (actor.isBlank() || id.isBlank()) return null
        return db.query("""SELECT d.author,d.at,d.text,d.chat,c.id FROM dm_source d
            LEFT JOIN chats c ON c.id=d.chat AND c.characterCardId=d.actor AND c.characterGroupId IS NULL
            WHERE d.actor=? AND d.id=?""", arrayOf<Any>(actor, id)).use { c ->
            if (!c.moveToFirst() || !exact(c.getString(2), point.optInt("start", -1), point.optString("quote"))) null
            else JSONObject().put("author", c.getString(0)).put("at", c.getLong(1)).put("text", c.getString(2))
                .put("chat", c.getString(3)).put("verified_user", c.getString(0) == "user" && !c.isNull(4))
        }
    }

    private fun exact(text: String, start: Int, quote: String) =
        quote.isNotBlank() && start >= 0 && start <= text.length - quote.length &&
            text.regionMatches(start, quote, 0, quote.length)
}
