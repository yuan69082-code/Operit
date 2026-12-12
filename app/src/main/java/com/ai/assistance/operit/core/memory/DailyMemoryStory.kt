package com.ai.assistance.operit.core.memory

import androidx.sqlite.db.SupportSQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject

/** A read-only, one-hop view. A branch is itself addressable by UUID, so even a cycle
 * never builds a recursive graph or merges two equally named subjects. */
internal class DailyMemoryStory(private val db: SupportSQLiteDatabase) {
    private val index = DailyMemoryIndex(db)

    // Resolve BOTH endpoints at acknowledged versions. A half-published correction
    // must neither appear as the latest development nor keep an old outgoing link.
    private val neighbors = """
        WITH neighbors(id,relation,note,direction) AS (
          SELECT e.source,e.type,e.description,'in' FROM dm_edge e
            JOIN dm_record a ON a.actor=e.actor AND a.uuid=e.source AND a.version=e.version
            WHERE e.actor=? AND e.target=?
          UNION ALL
          SELECT e.target,e.type,e.description,'out' FROM dm_edge e
            WHERE e.actor=? AND e.source=? AND e.version=?
        )
    """.trimIndent()
    private val visible = """
        FROM neighbors n JOIN dm_record r ON r.actor=? AND r.uuid=n.id
        JOIN dm_search s ON s.actor=r.actor AND s.uuid=r.uuid AND s.version=r.version
    """.trimIndent()

    fun page(actor: String, id: String, offset: Int, size: Int = 12): JSONObject {
        require(offset >= 0 && size in 1..12)
        val center = requireNotNull(index.row(actor, id)) { "请先查询当前助手已确认的记忆编号" }
        val args = arrayOf<Any>(actor, id, actor, id, center.getInt("version"), actor)
        val count = db.query("$neighbors SELECT count(DISTINCT n.id) $visible", args).use { c ->
            c.moveToFirst()
            c.getInt(0)
        }
        val rows = db.query("""$neighbors
            SELECT n.id, r.version, r.kind, r.title, r.state, r.source_at, substr(s.body,1,140),
                   n.relation, n.direction, substr(n.note,1,100)
            $visible
            ORDER BY r.source_at DESC, n.id, n.direction, n.relation LIMIT ? OFFSET ?""",
            arrayOf<Any>(*args, size + 1, offset)).use { c -> buildList {
                while (c.moveToNext()) add(JSONObject().put("uuid", c.getString(0)).put("version", c.getInt(1))
                    .put("kind", c.getString(2)).put("title", c.getString(3)).put("state", c.getString(4))
                    .put("source_at", c.getLong(5)).put("excerpt", c.getString(6))
                    .put("relation", c.getString(7)).put("direction", c.getString(8)).put("basis", c.getString(9)))
            } }
        val items = rows.take(size)
        val latest = db.query("""$neighbors SELECT n.id $visible
            WHERE n.direction='in' AND n.relation='updates' ORDER BY r.source_at DESC, n.id LIMIT 1""", args)
            .use { if (it.moveToFirst()) it.getString(0) else null }
        // A shared source is a pointer to check, never a claim that the entire conversation is about this object.
        val threads = db.query("""SELECT DISTINCT t.id,t.version,t.state,t.review_date FROM dm_point p
            JOIN dm_thread_source x ON x.actor=p.actor AND x.kind='source' AND x.target=p.source
            JOIN dm_thread t ON t.actor=x.actor AND t.id=x.thread
            WHERE p.actor=? AND p.uuid=? AND t.state!='closed' ORDER BY t.review_date,t.id LIMIT 6""",
            arrayOf<Any>(actor, id)).use { c -> JSONArray().apply {
                while (c.moveToNext()) put(JSONObject().put("id", c.getString(0)).put("version", c.getInt(1))
                    .put("state", c.getString(2)).put("review_date", c.getString(3)))
            } }
        val unresolved = (listOf(center) + items).filter { it.getString("state") == "uncertain" ||
            it.getString("kind") == "commitment" && it.getString("state") != "resolved" }
        val branches = JSONObject()
        for (row in items) {
            val key = when {
                row.getString("relation") == "contradicts" -> "分歧"
                row.getString("relation") == "updates" -> "发展"
                row.getString("relation") == "part_of" -> "分支"
                else -> when (row.getString("kind")) {
                    "person" -> "相关人物"
                    "interpretation" -> "理解"
                    "self_experience" -> "自身体验"
                    "event" -> "经历"
                    "commitment" -> "约定"
                    "topic", "place", "object" -> "相关主题"
                    else -> "资料与陈述"
                }
            }
            if (!branches.has(key)) branches.put(key, JSONArray())
            branches.getJSONArray(key).put(row.getString("uuid"))
        }
        return JSONObject().put("uuid", id).put("version", center.getInt("version"))
            .put("title", center.getString("title")).put("kind", center.getString("kind"))
            .put("tags", center.getJSONArray("tags")).put("state", center.getString("state"))
            .put("source_at", center.getLong("source_at")).put("excerpt", center.getString("text").take(200))
            .put("related_count", count).put("branches", branches).put("items", JSONArray(items))
            .put("latest_update", latest ?: JSONObject.NULL)
            .put("open_threads_sharing_source", threads)
            .put("unsettled_on_page", JSONArray(unresolved.map { it.getString("uuid") }.distinct()))
            .put("state_refs", index.bindings(actor, id))
            .put("next_offset", if (rows.size > size) offset + size else JSONObject.NULL)
            .put("not_new_occurrence", true)
            .put("guide", "每页按原发生时间排列。in 指该条指向中心，out 指中心指向该条。新近陈述、理解和分歧须分别看待。沿分支用 story，原话用 get/source，旧版用 history。共用来源的未结事项用 thread_get 另行核对。")
    }
}
