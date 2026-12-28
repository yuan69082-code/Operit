package com.ai.assistance.operit.core.memory

import com.ai.assistance.operit.core.chronology.MemoryYearText

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import com.ai.assistance.operit.data.db.AppDatabase
import com.ai.assistance.operit.data.model.CloudEmbeddingConfig
import com.ai.assistance.operit.data.model.Memory
import com.ai.assistance.operit.data.preferences.MemorySearchSettingsPreferences
import com.ai.assistance.operit.data.repository.MemoryHistory
import com.ai.assistance.operit.services.CloudEmbeddingService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.Normalizer
import java.util.Locale
import java.util.PriorityQueue
import kotlin.math.sqrt

/** Rebuildable projection, not a second authority. Reads join the acknowledged
 * record version. No all-record ObjectBox/HNSW load is needed for daily recall. */
internal class DailyMemoryIndex(private val db: SupportSQLiteDatabase) {
    constructor(context: Context) : this(AppDatabase.getDatabase(context).openHelper.writableDatabase)
    private val store = DailyMemoryStore(db)
    companion object {
        const val VECTOR_DIMENSIONS = 8192
        val relations = setOf("about", "participant", "experience", "part_of", "updates", "contradicts", "causes", "related")
        fun install(db: SupportSQLiteDatabase) {
            db.execSQL("CREATE TABLE IF NOT EXISTS dm_vector_job(actor TEXT NOT NULL,uuid TEXT NOT NULL,version INTEGER NOT NULL,model TEXT NOT NULL,attempts INTEGER NOT NULL DEFAULT 0,retry_at INTEGER NOT NULL DEFAULT 0,error TEXT NOT NULL DEFAULT '',PRIMARY KEY(actor,uuid))")
            db.execSQL("CREATE TABLE IF NOT EXISTS dm_search (id INTEGER PRIMARY KEY, actor TEXT NOT NULL, uuid TEXT NOT NULL, version INTEGER NOT NULL, title TEXT NOT NULL, body TEXT NOT NULL, tags TEXT NOT NULL, kind TEXT NOT NULL, at INTEGER NOT NULL, recorded INTEGER NOT NULL, model TEXT NOT NULL, vector BLOB, UNIQUE(actor,uuid))")
            db.execSQL("CREATE INDEX IF NOT EXISTS dm_search_actor ON dm_search(actor,uuid,version)")
            db.execSQL("CREATE VIRTUAL TABLE IF NOT EXISTS dm_fts USING fts4(terms)")
            db.execSQL("CREATE TABLE IF NOT EXISTS dm_edge (actor TEXT NOT NULL, source TEXT NOT NULL, target TEXT NOT NULL, type TEXT NOT NULL, description TEXT NOT NULL, version INTEGER NOT NULL, PRIMARY KEY(actor,source,target,type))")
            db.execSQL("CREATE INDEX IF NOT EXISTS dm_edge_target ON dm_edge(actor,target,type,source)")
            db.execSQL("CREATE TABLE IF NOT EXISTS dm_binding (actor TEXT NOT NULL, uuid TEXT NOT NULL, refs TEXT NOT NULL, PRIMARY KEY(actor,uuid))")
        }
        fun fingerprint(config: CloudEmbeddingConfig): String = DailyMemoryContract.hash(
            config.normalized().let { "${it.endpoint}|${it.model}" }) // Never persist the credential.

        /** CJK bigrams allow 牛奶/乳糖 to match inside unspaced Chinese sentences.
         * ASCII tokens remain whole words; raw user text never becomes FTS syntax. */
        fun tokens(text: String): List<String> {
            val normalized = Normalizer.normalize(text.take(6000), Normalizer.Form.NFKC).lowercase(Locale.ROOT)
            return Regex("[\\p{IsHan}]+|[\\p{L}\\p{N}]+").findAll(normalized).flatMap { match ->
                val word = match.value
                if (word.first().code in 0x3400..0x9fff && word.length > 1)
                    (sequenceOf(word.take(80)) + word.windowed(2).asSequence())
                else sequenceOf(word.take(80))
            }.distinct().take(2400).toList()
        }
        private fun encode(vector: FloatArray?): ByteArray? {
            if (vector == null || vector.isEmpty()) return null
            require(vector.size <= VECTOR_DIMENSIONS && vector.all { it.isFinite() }) { "向量维度或数值超出当前资源预算，正文仍保留待建索引" }
            return ByteBuffer.allocate(vector.size * 4).order(ByteOrder.LITTLE_ENDIAN).apply { vector.forEach { putFloat(it) } }.array()
        }
        private fun cosine(query: FloatArray, bytes: ByteArray): Double {
            if (bytes.size != query.size * 4) return -1.0
            val input = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            var dot = 0.0; var a = 0.0; var b = 0.0
            query.forEach { x -> val y = input.float; dot += x.toDouble() * y; a += x.toDouble() * x; b += y.toDouble() * y }
            return if (a > 0 && b > 0) dot / sqrt(a * b) else -1.0
        }
    }

    fun publish(row: Memory, model: String) {
        fun property(key: String) = row.properties.firstOrNull { it.key == "daily:$key" }?.value
        val actor = requireNotNull(property("actor"))
        val links = JSONArray(property("links") ?: "[]")
        val version = MemoryHistory.version(row)
        val at = requireNotNull(property("source_at")).toLong()
        put(actor, row.uuid, version, row.title, row.content, row.tags.map { it.name }, requireNotNull(property("kind")),
            at, row.updatedAt.time, model, row.embedding?.vector, links, JSONArray(property("state_refs") ?: "[]"))
    }

    internal fun put(actor: String, uuid: String, version: Int, title: String, body: String, tags: List<String>, kind: String,
                     at: Long, recorded: Long, model: String, vector: FloatArray?, links: JSONArray, refs: JSONArray = JSONArray()) = store.transaction {
        require(title.length <= 160 && body.length <= 2400 && tags.size <= 8 && links.length() <= 8)
        val old = db.query("SELECT id,version FROM dm_search WHERE actor=? AND uuid=?", arrayOf<Any>(actor, uuid)).use {
            if (it.moveToFirst()) it.getLong(0) to it.getInt(1) else null
        }
        if (old != null && old.second > version) return@transaction
        if(version>1 && (old==null || old.second<version)) {
            val combined=linkedMapOf<String,JSONObject>()
            for(array in listOf(bindings(actor,uuid),refs)) for(i in 0 until array.length()) {
                val r=array.getJSONObject(i); val key=r.getString("kind")+":"+r.getString("id")
                if(key !in combined || combined.getValue(key).getInt("version")<r.getInt("version")) combined[key]=r
            }
            val priorLinks=db.query("SELECT target,type,description FROM dm_edge WHERE actor=? AND source=? LIMIT 8",arrayOf<Any>(actor,uuid)).use { c ->
                JSONArray().apply { while(c.moveToNext()) put(JSONObject().put("target_uuid",c.getString(0)).put("type",c.getString(1)).put("description",c.getString(2))) }
            }
            DailyMemoryRevisionReview(db).enqueue(actor,uuid,version,JSONArray(combined.values.toList()),priorLinks)
        }
        db.execSQL("INSERT OR REPLACE INTO dm_binding(actor,uuid,refs) VALUES(?,?,?)", arrayOf<Any>(actor, uuid, refs.toString()))
        val bytes = encode(vector)
        if (old == null) db.execSQL("INSERT INTO dm_search(actor,uuid,version,title,body,tags,kind,at,recorded,model,vector) VALUES(?,?,?,?,?,?,?,?,?,?,?)",
            arrayOf(actor, uuid, version, title, body, JSONArray(tags).toString(), kind, at, recorded, model, bytes))
        else db.execSQL("UPDATE dm_search SET version=?,title=?,body=?,tags=?,kind=?,at=?,recorded=?,model=?,vector=? WHERE id=?",
            arrayOf(version, title, body, JSONArray(tags).toString(), kind, at, recorded, model, bytes, old.first))
        val id = db.query("SELECT id FROM dm_search WHERE actor=? AND uuid=?", arrayOf<Any>(actor, uuid)).use { it.moveToFirst(); it.getLong(0) }
        db.execSQL("DELETE FROM dm_fts WHERE rowid=?", arrayOf<Any>(id))
        db.execSQL("INSERT INTO dm_fts(rowid,terms) VALUES(?,?)", arrayOf<Any>(id, tokens("$title ${tags.joinToString(" ")} $body").joinToString(" ")))
        db.execSQL("DELETE FROM dm_edge WHERE actor=? AND source=?", arrayOf<Any>(actor, uuid))
        for (i in 0 until links.length()) {
            val edge = links.getJSONObject(i)
            db.execSQL("INSERT INTO dm_edge(actor,source,target,type,description,version) VALUES(?,?,?,?,?,?)",
                arrayOf<Any>(actor, uuid, edge.getString("target_uuid"), edge.getString("type"), edge.getString("description"), version))
        }
    }

    suspend fun repairNextVector(context: Context, actor: String) {
        val config=MemorySearchSettingsPreferences(context,store.profile(actor)).loadCloudEmbedding()
        if(!config.isReady()) return
        val model=fingerprint(config)
        val pending=db.query("SELECT s.uuid,s.version FROM dm_search s JOIN dm_record r ON r.actor=s.actor AND r.uuid=s.uuid AND r.version=s.version LEFT JOIN dm_vector_job j ON j.actor=s.actor AND j.uuid=s.uuid WHERE s.actor=? AND s.model!=? AND (s.vector IS NULL OR s.model!=?) AND (j.uuid IS NULL OR j.version!=s.version OR j.model!=? OR (j.attempts<3 AND j.retry_at<=?)) ORDER BY s.uuid LIMIT 1",arrayOf<Any>(actor,MemoryYearText.LOCAL_INDEX,model,model,System.currentTimeMillis())).use { if(it.moveToFirst()) it.getString(0) to it.getInt(1) else null } ?: return
        try {
            DailyMemoryResources.requireSpace(context)
            com.ai.assistance.operit.data.repository.MemoryRepository(context,store.profile(actor)).repairDailyEmbedding(actor,pending.first)
            db.execSQL("DELETE FROM dm_vector_job WHERE actor=? AND uuid=?",arrayOf<Any>(actor,pending.first))
        } catch(cancelled: CancellationException) { throw cancelled }
        catch(e: Exception) {
            val previous=db.query("SELECT attempts FROM dm_vector_job WHERE actor=? AND uuid=? AND version=? AND model=?",arrayOf<Any>(actor,pending.first,pending.second,model)).use { if(it.moveToFirst()) it.getInt(0) else 0 }
            db.execSQL("INSERT OR REPLACE INTO dm_vector_job(actor,uuid,version,model,attempts,retry_at,error) VALUES(?,?,?,?,?,?,?)",arrayOf<Any>(actor,pending.first,pending.second,model,previous+1,System.currentTimeMillis()+30*60_000L,e.message.orEmpty().take(800)))
        }
    }
    fun resumeVectors(actor: String) = db.execSQL("DELETE FROM dm_vector_job WHERE actor=?",arrayOf<Any>(actor))

    private val visible = "s JOIN dm_record r ON r.actor=s.actor AND r.uuid=s.uuid AND r.version=s.version"

    /** A small local index lookup for a pending draft or a revised version.
     * It grants no evidence rights and never invokes an embedding service. */
    internal fun comparison(actor: String, chat: String?, item: JSONObject): JSONArray {
        val result = JSONArray()
        val uuid = item.optString("uuid")
        val sources = item.optJSONArray("evidence")
        val window = if (uuid.isNotBlank()) {
            if (chat == null || store.reflectionVersion(actor, chat, uuid) != item.optInt("version")) return result
            chat
        } else {
            if (sources == null || sources.length() == 0) return result
            val ids = (0 until sources.length()).map { sources.getJSONObject(it).getString("source") }.distinct()
            val slots = ids.joinToString(",") { "?" }
            db.query("""SELECT chat FROM dm_source WHERE actor=? AND id IN ($slots)
                AND author IN ('user','ai','assistant','tool_result') GROUP BY chat HAVING count(*)=?""",
                arrayOf<Any>(actor, *ids.toTypedArray(), ids.size)).use { c ->
                if (!c.moveToFirst()) return result
                c.getString(0)
            }
        }
        if (window.isBlank() || chat != null && chat != window) return result
        val terms = tokens(item.optString("tags") + " " + item.optString("title") + " " + item.optString("text")).take(16)
        if (terms.isEmpty()) return result
        val match = terms.joinToString(" OR ") { "\"$it\"" }
        val cards = db.query("""SELECT s.uuid,s.version,s.title,r.kind,r.state,r.source_at FROM dm_search $visible
            JOIN dm_fts ON s.id=dm_fts.rowid WHERE dm_fts MATCH ? AND s.actor=? AND s.uuid<>?
            ORDER BY s.at DESC,s.uuid LIMIT 12""", arrayOf<Any>(match, actor, uuid)).use { c ->
            buildList {
                while (c.moveToNext()) add(JSONObject().put("uuid", c.getString(0)).put("version", c.getInt(1))
                    .put("title", c.getString(2)).put("kind", c.getString(3)).put("state", c.getString(4))
                    .put("source_at", c.getLong(5)))
            }
        }
        for (card in cards) {
            if (store.reflectionVersion(actor, window, card.getString("uuid")) != card.getInt("version")) continue
            result.put(card)
            if (result.length() == 3) break
        }
        return result
    }

    /** Use the same publication boundary as row(). Dream browsing never needs vectors or evidence. */
    internal fun dreamPage(actor: String, query: String, from: Long, until: Long, offset: Int, limit: Int): Pair<Long, List<JSONObject>> {
        require(offset >= 0 && limit in 1..12 && from < until)
        val args = mutableListOf<Any>(actor, from, until)
        val filter = buildString {
            append("FROM dm_search $visible WHERE s.actor=? AND s.at>=? AND s.at<?")
            if (query.isNotBlank()) {
                append(" AND (instr(lower(s.title),lower(?))>0 OR instr(lower(s.body),lower(?))>0)")
                args.add(query)
                args.add(query)
            }
        }
        val total = db.query("SELECT count(*) $filter", args.toTypedArray()).use { it.moveToFirst(); it.getLong(0) }
        val rows = db.query("SELECT s.uuid,s.title,s.at,substr(s.body,1,180) $filter ORDER BY s.at DESC,s.uuid LIMIT ? OFFSET ?",
            (args + listOf(limit, offset)).toTypedArray()).use { c -> buildList {
            while (c.moveToNext()) add(JSONObject().put("id", c.getString(0)).put("title", c.getString(1))
                .put("at", c.getLong(2)).put("preview", c.getString(3)))
        } }
        return total to rows
    }

    internal fun row(actor: String, uuid: String): JSONObject? = db.query(
        "SELECT s.uuid,s.version,s.title,s.body,s.kind,s.at,s.recorded,r.layer,r.importance,r.protected,r.state,s.tags,r.retention FROM dm_search $visible WHERE s.actor=? AND s.uuid=?", arrayOf<Any>(actor, uuid)).use { c ->
        if (!c.moveToFirst()) null else JSONObject().put("uuid", c.getString(0)).put("version", c.getInt(1)).put("title", c.getString(2))
            .put("text", c.getString(3)).put("kind", c.getString(4)).put("source_at", c.getLong(5)).put("recorded_at", c.getLong(6))
            .put("layer", c.getInt(7)).put("importance", c.getDouble(8)).put("protected", c.getInt(9) == 1).put("state", c.getString(10))
            .put("tags", JSONArray(c.getString(11))).put("retention", c.getString(12))
    }
    fun detail(actor: String, uuid: String, offset: Int, currentEvidenceOnly: Boolean = false): JSONObject {
        require(offset >= 0)
        val result = row(actor, uuid) ?: throw DailyMemoryContract.Issue("id", "没有本助手已确认发布的此条记忆；先核对 operations 和索引状态")
        // History retains old quotes. A maintenance write must not promote those quotes
        // into citations for this revision merely because they sort onto the first page.
        val version = if (currentEvidenceOnly) result.getInt("version") else 0
        val evidence = db.query("SELECT source,point,start,quote,version FROM dm_point WHERE actor=? AND uuid=? AND (?=0 OR version=?) ORDER BY point LIMIT 13 OFFSET ?",
            arrayOf<Any>(actor, uuid, version, version, offset)).use { c -> buildList {
                while (c.moveToNext()) add(JSONObject().put("source", c.getString(0)).put("point_id", c.getString(1)).put("start", c.getInt(2))
                    .put("quote", c.getString(3)).put("saved_version", c.getInt(4)))
            } }
        return result.put("evidence", JSONArray(evidence.take(12))).put("next_offset", if (evidence.size > 12) offset + 12 else JSONObject.NULL)
            .put("not_new_occurrence", true).put("state_refs", bindings(actor, uuid)).put("links", edges(actor, uuid, 0))
    }
    fun bindings(actor: String, uuid: String): JSONArray = db.query("SELECT refs FROM dm_binding WHERE actor=? AND uuid=?", arrayOf<Any>(actor, uuid)).use {
        if (it.moveToFirst()) JSONArray(it.getString(0)) else JSONArray()
    }
    fun edges(actor: String, uuid: String, offset: Int): JSONObject {
        require(offset >= 0)
        val head = requireNotNull(row(actor, uuid)) { "请先读取当前助手的已发布记忆" }
        val items = db.query("""SELECT e.source,e.target,e.type,e.description FROM dm_edge e
            JOIN dm_record a ON a.actor=e.actor AND a.uuid=e.source AND a.version=e.version
            JOIN dm_record b ON b.actor=e.actor AND b.uuid=e.target
            WHERE e.actor=? AND (e.source=? OR e.target=?) ORDER BY e.source,e.target,e.type LIMIT 13 OFFSET ?""",
            arrayOf<Any>(actor, uuid, uuid, offset)).use { c -> buildList {
                while (c.moveToNext()) add(JSONObject().put("source", c.getString(0)).put("target", c.getString(1)).put("type", c.getString(2)).put("description", c.getString(3)))
            } }
        return JSONObject().put("uuid", uuid).put("version", head.getInt("version")).put("items", JSONArray(items.take(12))).put("next_offset", if (items.size > 12) offset + 12 else JSONObject.NULL)
    }
    fun timeline(actor: String, topic: String, offset: Int): JSONObject {
        require(offset >= 0 && row(actor, topic) != null)
        val ids = db.query("""SELECT DISTINCT s.uuid FROM dm_search $visible JOIN dm_edge e ON e.actor=s.actor AND e.source=s.uuid AND e.version=s.version
            WHERE s.actor=? AND e.target=? ORDER BY s.at DESC,s.uuid LIMIT 13 OFFSET ?""", arrayOf<Any>(actor, topic, offset)).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
        return JSONObject().put("topic", topic).put("items", JSONArray(ids.take(12).mapNotNull { row(actor, it) }))
            .put("next_offset", if (ids.size > 12) offset + 12 else JSONObject.NULL)
            .put("meaning", "按来源时间展示各自经历；最新自述不抹除旧经历，updates/contradicts表示明确发展或分歧，不自动作医学或事实确认。")
    }

    /** Read only row identifiers until the bounded shortlist is settled. FTS4 must
     * drive the join, otherwise SQLite can repeat MATCH for every row of an actor. */
    private fun lexical(actor: String, terms: List<String>, from: Long, until: Long, automatic: Boolean,
                        scores: MutableMap<String, Double>): Boolean {
        if (terms.isEmpty()) return false
        fun ids(match: String, limit: Int) = db.query("""
            SELECT s.id FROM dm_fts CROSS JOIN dm_search s ON s.id=dm_fts.docid
            CROSS JOIN dm_record r ON r.actor=s.actor AND r.uuid=s.uuid AND r.version=s.version
            WHERE dm_fts MATCH ? AND s.actor=? AND s.at BETWEEN ? AND ?
            ORDER BY s.at DESC,s.id DESC LIMIT ?
        """, arrayOf<Any>(match, actor, from, until, limit)).use { c ->
            buildList { while (c.moveToNext()) add(c.getLong(0)) }
        }
        val recent = ids(terms.joinToString(" OR ") { "\"$it\"" }, 97)
        if (recent.isEmpty()) return false
        val limited = recent.size > 96
        // A common word can bury the exact subject before scoring. Intersect the
        // indexed words of the main phrase, keeping at least 84 recent slots.
        val focused = if (automatic && limited && terms.size > 1) {
            val phrase = terms.maxBy { it.length }
            val parts = terms.filter { it.length == 2 && phrase.contains(it) }
            val keys = if (parts.size >= 2) parts else terms
            ids(keys.joinToString(" ") { "\"$it\"" }, 12)
        } else emptyList()
        val chosen = (focused + recent).distinct().take(96)
        val marks = chosen.joinToString { "?" }
        db.query("""SELECT s.uuid,s.title,s.body,r.retention,s.tags FROM dm_search $visible
            WHERE s.actor=? AND s.id IN ($marks) AND s.at BETWEEN ? AND ? ORDER BY s.at DESC,s.id DESC""",
            arrayOf<Any>(actor, *chosen.toTypedArray(), from, until)).use { c ->
            while (c.moveToNext()) {
                val title = c.getString(1)
                val body = c.getString(2)
                val tags = c.getString(4)
                val score = 2.0 * terms.count { title.contains(it, true) || tags.contains(it, true) } +
                    terms.count { body.contains(it, true) }
                scores[c.getString(0)] = score * if (c.getString(3) == "cold") 0.2 else 1.0
            }
        }
        return limited
    }

    internal suspend fun search(actor: String, input: String, queryVector: FloatArray? = null, model: String = "",
                                semanticStatus: String = "not_configured", limit: Int = 6, from: Long = 0, until: Long = Long.MAX_VALUE,
                                automatic: Boolean = false, attentionChat: String? = null): JSONObject {
        require(input.length <= 2000 && limit in 1..12 && from <= until)
        require(queryVector == null || queryVector.size in 1..VECTOR_DIMENSIONS && queryVector.all { it.isFinite() })
        val terms = if (automatic) MemoryAttention.terms(input) else tokens(input).take(16)
        val similarity = mutableMapOf<String, Double>()
        val scores = linkedMapOf<String, Double>()
        val lexicalLimited = lexical(actor, terms, from, until, automatic, scores)
        var scanned = 0; var semanticComplete = true
        if (queryVector != null) {
            val top = PriorityQueue<Pair<String, Double>>(compareBy { it.second })
            val started = System.nanoTime()
            val key = if (automatic && !attentionChat.isNullOrBlank()) ScanKey(
                actor, attentionChat, model, queryVector.size, from, until, DailyMemoryContract.hash(input)
            ) else null
            val prior = key?.let { ScanWindows.read(db, it) }
            var after = prior?.after.orEmpty()
            val seeds = prior?.best.orEmpty()
            val marks = seeds.joinToString { "?" }
            val base = """SELECT s.uuid,s.vector,r.retention FROM dm_search $visible
                WHERE s.actor=? AND s.model=? AND s.vector IS NOT NULL AND s.at BETWEEN ? AND ?"""
            val args = arrayOf<Any>(actor, model, from, until, *seeds.toTypedArray())
            fun page(sql: String, params: Array<Any>, advance: Boolean): Int {
                val before = scanned
                db.query(sql, params).use { c ->
                    while (c.moveToNext()) {
                        scanned++
                        val id = c.getString(0)
                        if (advance) after = id
                        val value = cosine(queryVector, c.getBlob(1))
                        if (value >= 0.35) {
                            top.add(id to value * if (c.getString(2) == "cold") 0.2 else 1.0)
                            if (top.size > 16) top.remove()
                        }
                    }
                }
                return scanned - before
            }
            // Re-evaluate prior leaders against the current published heads. Their
            // reads count against the same 8192 vectors and 250 ms as the new pages.
            currentCoroutineContext().ensureActive()
            if (seeds.isNotEmpty()) page("$base AND s.uuid IN ($marks)", args, false)
            val skip = if (seeds.isEmpty()) "" else " AND s.uuid NOT IN ($marks)"
            val next = "$base$skip AND s.uuid>? ORDER BY s.uuid LIMIT ?"
            var reachedEnd = false
            var fromStart = after.isEmpty()
            while (scanned < 8192 && System.nanoTime() - started < 250_000_000L) {
                currentCoroutineContext().ensureActive()
                val size = minOf(64, 8192 - scanned)
                val read = page(next, args + after + size, true)
                if (read == 0 && !fromStart && after == prior?.after) {
                    after = ""
                    fromStart = true
                    continue
                }
                if (read < size) {
                    reachedEnd = true
                    break
                }
            }
            semanticComplete = reachedEnd && fromStart
            if (key != null) ScanWindows.update(db, key, if (semanticComplete) null else
                ScanWindow(if (reachedEnd) "" else after, top.map { it.first }, started))
            top.forEach { (id, score) ->
                similarity[id] = score
                scores[id] = (scores[id] ?: 0.0) + score * 3.0
            }
        }
        val direct = scores.entries.sortedByDescending { it.value }.take(12).map { it.key }
        // At most three seeds / one hop. Prefer latest related developments.
        if (!automatic) direct.take(3).forEach { seed ->
            val related = timeline(actor, seed, 0).getJSONArray("items")
            for (i in 0 until minOf(3, related.length())) scores.putIfAbsent(related.getJSONObject(i).getString("uuid"), 0.5)
            val outgoing = edges(actor, seed, 0).getJSONArray("items")
            for (i in 0 until minOf(3, outgoing.length())) {
                val e = outgoing.getJSONObject(i)
                val id = if (e.getString("source") == seed) e.getString("target") else e.getString("source")
                scores.putIfAbsent(id, 0.4)
            }
        }
        val ranked = scores.entries.sortedByDescending { it.value }
        val order = if (automatic) ranked else (ranked.filter { it.key in direct }.take((limit - 2).coerceAtLeast(1)) +
            ranked.filter { it.key !in direct }.take(2) + ranked).distinctBy { it.key }
        val chosen = order.asSequence().mapNotNull { (id, score) -> row(actor, id)?.takeIf { it.getLong("source_at") in from..until }?.put("score", score)
            ?.apply { similarity[id]?.let { put("semantic_similarity", it) } }
            ?.put("selection_reason", if (automatic || id in direct) "keyword_or_semantic" else "one_hop_association") }.take(limit).toList()
        val coverage = if (automatic) JSONObject.NULL else db.query("SELECT count(*),sum(CASE WHEN s.model=? AND s.vector IS NOT NULL THEN 1 ELSE 0 END) FROM dm_search $visible WHERE s.actor=?",
            arrayOf<Any>(model, actor)).use { it.moveToFirst(); JSONObject().put("published", it.getLong(0)).put("vectors_for_current_model", it.getLong(1)) }
        return JSONObject().put("items", JSONArray(chosen)).put("lexical_limited", lexicalLimited)
            .put("semantic_status", semanticStatus).put("semantic_scanned", scanned).put("semantic_complete", queryVector != null && semanticComplete)
            .put("semantic_coverage", coverage).put("candidate_budget", 96).put("graph_hops", if (automatic) 0 else 1).put("not_new_occurrence", true)
    }

    suspend fun recall(context: Context, actor: String, input: String, limit: Int = 6, from: Long = 0, until: Long = Long.MAX_VALUE,
                       automatic: Boolean = false, network: Boolean = true, attentionChat: String? = null): JSONObject = withContext(Dispatchers.IO) {
        val config = MemorySearchSettingsPreferences(context, store.profile(actor)).loadCloudEmbedding()
        var status = "not_configured"
        val vector = if (!network || !config.isReady() || input.isBlank()) null else try {
            CloudEmbeddingService(context).generateEmbeddingOrThrow(config, input.take(2000)).vector.also { status = "ready" }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (e: Exception) {
            com.ai.assistance.operit.util.AppLogger.w("DailyMemory", "Query embedding unavailable: ${e.javaClass.simpleName}")
            status = "unavailable_keyword_only"; null
        }
        search(actor, input.take(2000), vector, fingerprint(config), status, limit, from, until, automatic, attentionChat)
    }
}

// A cursor is only a hint for repeated ordinary requests in this process. Never
// persist a query, a vector, a score or a read receipt for an unfinished scan.
private data class ScanKey(val actor: String, val chat: String, val model: String, val dimensions: Int,
                           val from: Long, val until: Long, val digest: String)
private data class ScanWindow(val after: String, val best: List<String>, val started: Long)
private object ScanWindows {
    private val cursors = java.util.WeakHashMap<SupportSQLiteDatabase, LinkedHashMap<ScanKey, ScanWindow>>()
    @Synchronized fun read(db: SupportSQLiteDatabase, key: ScanKey) = cursors[db]?.get(key)
        ?.takeIf { System.nanoTime() - it.started < 86_400_000_000_000L }
    @Synchronized fun update(db: SupportSQLiteDatabase, key: ScanKey, window: ScanWindow?) {
        val rows = cursors.getOrPut(db) { linkedMapOf() }
        rows.remove(key)
        if (window != null) rows[key] = window
        if (rows.size > 8) rows.remove(rows.keys.first())
    }
}
