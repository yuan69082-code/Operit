package com.ai.assistance.operit.core.companion

import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.round
import kotlin.math.sqrt

/** A read-only view over current, adopted episodes. Never a source, union member or new episode. */
internal object EpisodeResidue {
    private const val RECENT = 32
    private const val ROTATING = 32
    private val families = setOf("emotion", "sentiment", "feeling")

    fun material(data: JSONObject, now: Long, chat: String): JSONArray =
        (data as InternalStateDocument).history.episodeResidue(data, now, chat)

    // Select rowids before touching the (occasionally very large) snapshots. A fixed recent
    // range and an older rotating range are independent of the normal relevance/detail page.
    // Read the adopted time rules in the same query rather than reopening the DB per episode.
    fun read(db: SQLiteDatabase, scope: String, data: JSONObject, now: Long, chat: String): JSONArray {
        val owner = SubjectStateBoundary.owner(scope) ?: return JSONArray()
        if (data.optJSONObject(SubjectStateBoundary.FIELD)?.optString("owner") != owner) return JSONArray()
        val total = DatabaseUtils.longForQuery(db,
            "SELECT COUNT(*) FROM category_current WHERE scope=? AND kind='episode'", arrayOf(scope))
        if (total == 0L) return JSONArray()
        val cursor = data.optLong("material_query_cursor").coerceAtLeast(0)
        val partial = total > RECENT + ROTATING
        val samples = mutableListOf<Sample>()
        fun page(start: Long, size: Int) {
            if (size == 0) return
            val sql = """
                SELECT e.rowid, CASE WHEN length(CAST(e.payload AS BLOB))<=131072 THEN e.payload END,
                       t.rowid, CASE WHEN length(CAST(t.payload AS BLOB))<=131072 THEN t.payload END
                FROM (SELECT rowid AS seq FROM category_current
                      WHERE scope=? AND kind='episode' ORDER BY rowid DESC LIMIT ? OFFSET ?) selected
                JOIN category_current e ON e.rowid=selected.seq
                LEFT JOIN category_current t ON t.scope=e.scope AND t.kind='inner_time' AND t.id='episode:'||e.id
                ORDER BY selected.seq DESC
            """.trimIndent()
            db.rawQuery(sql, arrayOf(scope, size.toString(), start.toString())).use { rows ->
                fun payload(column: Int): JSONObject {
                    val text = if (rows.isNull(column + 1)) DatabaseUtils.stringForQuery(db,
                        "SELECT payload FROM category_current WHERE scope=? AND rowid=?",
                        arrayOf(scope, rows.getString(column))) else rows.getString(column + 1)
                    return JSONObject(requireNotNull(text))
                }
                while (rows.moveToNext()) {
                    val row = payload(0)
                    if (row.optString("owner") != owner) continue
                    val item = sample(data, row, now, chat) {
                        if (rows.isNull(2)) null else payload(2).takeIf { it.optString("owner") == owner }
                    }
                    if (item != null) samples.add(item)
                }
            }
        }
        if (!partial) page(0L, total.toInt()) else {
            page(0L, RECENT)
            val older = total - RECENT
            val offset = (cursor % older) * ROTATING % older
            val first = minOf(ROTATING.toLong(), older - offset).toInt()
            page(RECENT + offset, first)
            page(RECENT.toLong(), ROTATING - first)
        }
        return summarize(samples, partial, cursor)
    }

    private data class Sample(
        val category: String, val id: String, val origin: String, val related: List<String>,
        val target: List<String>, val at: Long, val anchor: Double?, val current: Double?
    )

    private fun sample(data: JSONObject, row: JSONObject, now: Long, chat: String,
                       profile: (String) -> JSONObject?): Sample? {
        if (row.optString("local_chat").let { it.isNotEmpty() && it != chat }) return null
        val body = row.optJSONObject("content") ?: return null
        val category = body.optString("category_ref")
        val family = row.optString("category_family", InnerFoundations.find(category)?.family.orEmpty())
        if (family !in families || SubjectRestDreams.privateProvenance(row)) return null
        val original = body.optJSONObject("original_sources") ?: return null
        if (original.length() == 0) return null
        // Bind to the original facts, even after a later reappraisal or a different excerpt
        // of a chat message. No evidence, source snapshots or object names leave this view.
        val origin = original.keys().asSequence().map { key ->
            val binding = original.getJSONObject(key)
            val locator = binding.optJSONObject("locator")
            val snapshot = binding.optJSONObject("snapshot")
            if (locator != null && locator.has("chat_id") && snapshot?.has("at") == true)
                "chat:" + locator.getString("chat_id") + ":" + snapshot.getLong("at")
            else binding.optString("message_key", binding.optString("hash", key))
        }.distinct().sorted().joinToString("\u0000")
        val links = body.optJSONArray("related")
        val related = (0 until (links?.length() ?: 0)).mapNotNull { i ->
            val link = requireNotNull(links).getJSONObject(i)
            if (link.optString("relation") in setOf("same_matter", "corrects", "merged_from"))
                link.optString("id") else null
        }
        val objects = body.optJSONArray("objects")
        // Enduring sentiments about different people must not be totalled into one relationship.
        val target = if (family == "sentiment" && objects != null)
            (0 until objects.length()).map { objects.getString(it) }.distinct().sorted() else emptyList()
        val anchor = (body.opt("intensity") as? Number)?.toDouble()
        // Copy only the inputs required by timeView; source snapshots can be much larger.
        val stub = JSONObject().put("id", row.getString("id")).put("version", row.getInt("version"))
            .put("at", row.getLong("at")).put("category_family", family)
            .put("paused_elapsed", row.opt("paused_elapsed"))
            .put("category_time_rule", row.optJSONObject("category_time_rule"))
            .put("content", JSONObject().put("category_ref", category).put("intensity", body.opt("intensity")))
        val view = CategoryEvents.timeView(data, stub, now, profile)
        val current = view.optJSONObject("time_projection")?.getDouble("intensity") ?: anchor
        return Sample(category, row.getString("id"), origin, related, target, row.getLong("at"), anchor, current)
    }

    // Collapse linked revisions and repeat descriptions within each category, keeping the
    // newest appraisal even when it calmed to zero. Never let an older value resurface.
    private fun distinctOrigins(rows: List<Sample>): List<Sample> {
        val parents = mutableMapOf<String, String>()
        fun root(key: String): String {
            var id = key
            while (parents.containsKey(id)) id = parents.getValue(id)
            return id
        }
        for (row in rows) {
            val id = root("id:" + row.id)
            for (other in row.related.map { "id:" + it } + ("origin:" + row.origin)) {
                val otherRoot = root(other)
                if (otherRoot != id) parents[otherRoot] = id
            }
        }
        return rows.sortedByDescending { it.at }.distinctBy { root("id:" + it.id) }
    }

    // A category can use any nonnegative scale. Compare a value only to its own anchor;
    // round below the display resolution so an exponential tail cannot inflate the count forever.
    private fun fraction(row: Sample): Double? {
        val value = row.current ?: return null
        val anchor = row.anchor ?: return null
        if (anchor <= 0) return null
        return round((value / anchor).coerceIn(0.0, 1.0) * 1000.0) / 1000.0
    }

    private fun summarize(samples: List<Sample>, partial: Boolean, cursor: Long): JSONArray {
        val groups = samples.groupBy { it.category to it.target }.values.mapNotNull { group ->
            val rows = distinctOrigins(group).filter { it.current != 0.0 && fraction(it) != 0.0 }
            if (rows.isEmpty()) return@mapNotNull null
            val fractions = rows.mapNotNull(::fraction)
            val overlap = round(sqrt(fractions.sumOf { it * it }) * 1000.0) / 1000.0
            JSONObject().put("category_ref", rows.first().category).put("excerpt", true)
                .put("sources", rows.size).put("unknown", rows.count { it.current == null })
                .put("overlap", if (fractions.isEmpty()) JSONObject.NULL else overlap)
                .put("sample", JSONArray(rows.take(3).map { JSONArray().put(it.id).put(it.current ?: JSONObject.NULL) }))
                .apply { if (partial) put("partial", true) }
        }
        // A single contribution already has the normal detail lane. Do not displace that
        // record (or its read permission) with a redundant summary.
        if (groups.sumOf { it.getInt("sources") } < 2) return JSONArray()
        val start = (cursor % groups.size).toInt()
        return JSONArray((groups.drop(start) + groups.take(start)).take(6))
    }
}
