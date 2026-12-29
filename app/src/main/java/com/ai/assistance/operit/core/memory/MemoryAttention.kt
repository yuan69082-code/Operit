package com.ai.assistance.operit.core.memory

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import com.ai.assistance.operit.core.companion.CompanionPolicy
import com.ai.assistance.operit.core.companion.SubjectMaterialBudget
import com.ai.assistance.operit.data.repository.RecallPlan
import org.json.JSONArray
import org.json.JSONObject

internal fun JSONArray.memoryRows(): List<JSONObject> = (0 until length()).map { getJSONObject(it) }

/** Automatic recall only. Explicit tool reads always use the full search contract. */
internal object MemoryAttention {
    private val emptyTurn = Regex(
        """(?i)(?:[嗯嗯啊哦噢喔好哎诶哈嘿嘻呀昂对行哇唔啦呢嘛哒]+|好的[呀啊哦]?|可以[啦哦]?|知道了|收到|明白了|谢谢[你啦]?|不客气|拜拜|晚安|早安|早上好|在吗|你好|哈[喽咯]|hi|hello|thanks|ok(?:ay)?|yes|no|lol)"""
    )
    private val continuation = Regex(
        """(?i)(?:[那再可所然还你我]*[么以]?)?(?:后来|然后|之后|再后来|接下来|最后|之前|当时|现在|结果|为什[么麼]|为什么会这样|再往后|再往前|还有|接着|继续|再说说|详细点|展开|哪一次|再讲讲|具体呢|怎么了|说完|andthen|whathappenednext|continue|whataboutlater)(?:又|还)?(?:呢|啊|呀|吗|怎么样了?|怎么了|发生了什么|说说|说|讲|讲讲|有吗|还有吗|是什么|怎么回事|咋样了?)?"""
    )
    private val filler = Regex("""(?:你还记得|还记不记得|你记不记得|记得吗|为啥|为什么|我记得|能不能|怎么样|怎么了|是什么|那个|这个|刚才|有没有|还没说完|记不记得|想起来|你知道|你觉得|我们|今天|我以前|我之前|我想问|是不是|说一下|的时候|的时候呢)""")
    private val noise = setOf("我想", "我也", "一个", "今天", "就是", "什么", "一下", "以前", "之前", "记得", "可以", "时候", "怎么", "后来", "然后", "现在", "最近", "有点", "还是", "好像", "不知", "知道", "直接", "已经", "刚才", "这个", "那个", "我们", "你们", "但是", "还有", "一直", "为什么", "today", "you", "the", "and", "are", "what", "was")
    private val keyChars = Regex("""[^\p{L}\p{N}]+""")
    fun clean(input: String): String = CompanionPolicy.spoken(input)
        .replace(Regex("""<(?:reply_to|workspace_attachment)\b[\s\S]*?</(?:reply_to|workspace_attachment)>"""), " ")
        .replace(Regex("""<[^>]+>"""), " ").trim().take(2000)

    fun follow(text: String): Boolean = text.length <= 44 && continuation.matches(text.replace(keyChars, ""))
    fun terms(text: String): List<String> = DailyMemoryIndex.tokens(text.replace(filler, " "))
        .filter { it.length >= 2 && it !in noise }.distinct().take(32)
    fun shouldSearch(text: String): Boolean {
        val plain = text.replace(keyChars, "")
        return plain.isNotEmpty() && !emptyTurn.matches(plain) && !follow(text) && terms(text).isNotEmpty()
    }
    fun detail(text: String) = follow(text) || RecallPlan.need(text) != RecallPlan.Need.RELATED ||
        Regex("记得|回忆|以前|上回|原话|为什么|经过|详细|再说说|前因后果|说完|remember|recall", RegexOption.IGNORE_CASE).containsMatchIn(text)
    fun regular(input: String) = clean(input).length <= 1600 && !input.contains("```") &&
        !Regex("""(?i)<(?:image|audio|video|file|workspace_attachment)\b|<attachment\b(?![^>]*message_insert_extra_)""").containsMatchIn(input)
    fun relevant(row: JSONObject, keys: List<String>): Boolean {
        val topic = row.optString("title") + " " + row.optJSONArray("tags").toString()
        val body = row.optString("text")
        return keys.any { topic.contains(it, true) } ||
            keys.count { body.contains(it, true) } >= (if (keys.size <= 3) 1 else 2) ||
            row.optDouble("semantic_similarity", 0.0) >= 0.62
    }
}

internal class AttentionReader(private val db: SupportSQLiteDatabase) {
    private val index = DailyMemoryIndex(db)
    private val turns = MemoryTurnLedger(db)

    /** Only titles/IDs of actually supplied records may bridge a question without a noun.
     * Re-read the published head: a correction never leaks the old excerpt back in. */
    internal fun resume(actor: String, chat: String, text: String, now: Long): List<JSONObject> {
        val follow = MemoryAttention.follow(text)
        if (!follow && !Regex("刚才|前面|接着|继续|还没说完|刚刚|回到|接上").containsMatchIn(text)) return emptyList()
        val keys = MemoryAttention.terms(text)
        val recent = turns.recent(actor, chat, now)
        val candidates = if (follow) recent.take(1) else recent
        val focus = candidates.firstNotNullOfOrNull { turn ->
            val items = turn.getJSONArray("rows").memoryRows().filter { it.optString("lane") in setOf("active", "related") && it.has("uuid") }
            // A bare "and then?" after a search followed by a specific read refers to
            // the last opened record. Search neighbours are not part of its story.
            if (follow) {
                val opened = items.lastOrNull {
                    it.optString("lane") == "active" && it.optString("why") == "get" && it.optInt("revision") > 0
                }
                if (opened != null) return@firstNotNullOfOrNull opened to listOf(opened)
            }
            // Keep explicit topic switches and search-only turns on the existing path.
            items.sortedByDescending { it.optString("lane") == "active" }.firstOrNull { row ->
                follow || keys.any { row.optString("title").contains(it, true) }
            }
                ?.let { chosen -> chosen to items }
        } ?: return emptyList()
        val anchor = index.row(actor, focus.first.getString("uuid")) ?: return emptyList()
        val newTopic = anchor.getString("uuid")
        val specific = follow && focus.first.optString("why") == "get"
        val touched = recent.map { it.getJSONArray("rows").memoryRows() }.filter { items ->
            items.any { it.optString("uuid") == newTopic }
        }.flatten().filter { it.has("uuid") && it.getString("lane") in setOf("active", "related") &&
            !(specific && it.optString("why") == "search") }
            .map { it.getString("uuid") }.toSet()
        val page = DailyMemoryStory(db).page(actor, newTopic, 0)
        val nearby = page.getJSONArray("items").memoryRows()
        val latest = if (page.isNull("latest_update")) null else page.getString("latest_update")
        val unvisited = nearby.filter { it.getString("uuid") !in touched }
        anchor.put("continuation", JSONObject()
            .put("last_read", JSONArray(focus.second.map { it.getString("uuid") }.distinct().take(4)))
            .put("latest_update", latest ?: JSONObject.NULL)
            .put("more_to_check", unvisited.isNotEmpty() || !page.isNull("next_offset")))
        val ids = buildList {
            if (latest != null && (latest !in touched || Regex("后来|结果|最后|现在").containsMatchIn(text))) add(latest)
            addAll(unvisited.sortedByDescending { it.getString("direction") == "in" }.map { it.getString("uuid") })
            addAll(focus.second.map { it.getString("uuid") })
        }
        val next = ids.asSequence().filter { it != newTopic }.distinct().mapNotNull { id ->
            val row = index.row(actor, id) ?: return@mapNotNull null
            val edge = nearby.firstOrNull { it.getString("uuid") == id }
            if (edge != null || id == latest) row.put("story_edge", edge?.getString("relation") ?: "updates")
            row
        }.take(2).toList()
        return listOf(anchor) + next
    }

    /** Keep the strongest match. Only rotate the other slot after this private
     * chat really received both versions. Do not use mere search hits as reads. */
    internal fun companionMatch(actor: String, chat: String, text: String, matches: List<JSONObject>, now: Long): JSONObject {
        val second = matches[1]
        if (text.any { it in "“”「」『』《》\"" }) return second
        val keys = MemoryAttention.terms(text)
        if (keys.size <= 1 || text.trim() == second.getString("title").substringBefore("〔历史 ")) return second
        fun version(row: JSONObject) = row.getString("uuid") to row.getInt("version")
        val anchor = version(matches.first())
        val recent = turns.recent(actor, chat, now).map { turn ->
            turn.getJSONArray("rows").memoryRows().filter { it.optString("lane") == "related" && it.has("uuid") }
                .map { it.getString("uuid") to it.optInt("revision") }
        }.filter { anchor in it }
        if (recent.none { version(second) in it }) return second
        // Never rotate an explicitly linked update or disagreement out of a pair.
        if (db.query("""SELECT 1 FROM dm_edge WHERE actor=? AND type IN ('updates','contradicts') AND
                ((source=? AND version=? AND target=?) OR (source=? AND version=? AND target=?)) LIMIT 1""",
                arrayOf<Any>(actor, anchor.first, anchor.second, second.getString("uuid"),
                    second.getString("uuid"), second.getInt("version"), anchor.first)).use { it.moveToFirst() }) return second
        fun age(row: JSONObject) = recent.indexOfFirst { version(row) in it }.let { if (it < 0) recent.size else it }
        val eligible = matches.drop(2).filter { row ->
            val body = row.getString("title") + " " + row.getJSONArray("tags").toString() + " " + row.getString("text")
            row.optDouble("semantic_similarity", 0.0) >= 0.62 || keys.count { body.contains(it, true) } >= 2
        }
        return (listOf(second) + eligible).maxBy(::age)
    }

    suspend fun read(context: Context, actor: String, chat: String, input: String, wake: Boolean, persist: Boolean): List<JSONObject> {
        val now = System.currentTimeMillis()
        val opportunity = com.ai.assistance.operit.core.companion.ActivityNotes.current(chat)?.takeIf { it.role == actor }?.opportunity
        val text = if (wake && opportunity != null) opportunity.goal.orEmpty().take(2000) else MemoryAttention.clean(input)
        val continued = if (wake) emptyList() else resume(actor, chat, text, now)
        val direct = mutableListOf<JSONObject>()
        var response: JSONObject? = null
        if (continued.isNotEmpty()) direct.addAll(continued)
        else if (MemoryAttention.shouldSearch(text)) {
            response = index.recall(context, actor, text, automatic = true, network = persist,
                attentionChat = if (!wake && persist) chat else null)
            val found = response.getJSONArray("items").memoryRows()
            val keys = MemoryAttention.terms(text)
            val matched = found.filter { it.optString("selection_reason") == "keyword_or_semantic" &&
                MemoryAttention.relevant(it, keys) }
            direct.addAll(matched.take(1))
            // Only expand a real match. Do not let an unrelated seed pull in a neighbor.
            if (matched.isNotEmpty() && MemoryAttention.detail(text)) {
                val id = matched.first().getString("uuid")
                val page = DailyMemoryStory(db).page(actor, id, 0, 4)
                val ids = linkedMapOf<String, String>()
                if (!page.isNull("latest_update")) ids[page.getString("latest_update")] = "updates"
                for (edge in page.getJSONArray("items").memoryRows()) {
                    if (edge.getString("direction") == "in") ids.putIfAbsent(edge.getString("uuid"), edge.getString("relation"))
                }
                ids.entries.take(2).mapNotNullTo(direct) { (uuid, relation) ->
                    index.row(actor, uuid)?.put("story_edge", relation)
                }
            }
            if (matched.size > 2 && !wake && !MemoryAttention.detail(text) && MemoryAttention.regular(input)) {
                direct.add(companionMatch(actor, chat, text, matched, now))
            } else direct.addAll(matched.drop(1).take(2))
        }
        val detailed = continued.isNotEmpty() || MemoryAttention.detail(text)
        val selected = mutableListOf<JSONObject>()
        var tokens = 2100L
        var chars = 3900
        fun add(item: JSONObject) {
            val serialized = item.toString()
            val cost = SubjectMaterialBudget.estimate(serialized)
            if (cost <= tokens && serialized.length <= chars) {
                selected.add(item)
                tokens -= cost
                chars -= serialized.length
            }
        }
        val excerptKeys = if (continued.isEmpty()) MemoryAttention.terms(text) else emptyList()
        val anchor = direct.firstOrNull()
        val used = direct.distinctBy { it.getString("uuid") }.take(if (detailed) 4 else 2)
        for ((i, row) in used.withIndex()) {
            val reason = when {
                continued.isNotEmpty() -> "同窗口接续上次实际查阅"
                row.optString("selection_reason").isBlank() -> "同一档案的后续或相关经历"
                else -> "当前话题与标题、主题词或语义匹配"
            }
            val item = material(actor, row, "related", reason, when {
                !detailed -> 88
                i == 0 && used.size > 1 -> 180
                else -> 320
            }, excerptKeys)
            if (i > 0 && anchor != null && row.has("story_edge"))
                item.put("related_to", anchor.getString("title").take(80)).put("relation", row.getString("story_edge"))
            if (i == 0) {
                row.optJSONObject("continuation")?.let { item.put("continuation", it) }
                response?.let { item.put("retrieval_status", it.getString("semantic_status"))
                    .put("semantic_complete", it.getBoolean("semantic_complete")) }
                item.put("story", "story id=" + row.getString("uuid"))
            }
            add(item)
        }
        return selected
    }

    // Imported identifiers can exceed the entire preview. Keep the historical
    // warning and select a verbatim window. Full metadata stays behind the locator.
    private fun excerpt(raw: String, length: Int, keys: List<String>): String {
        if (raw.length <= length) return raw
        fun slice(value: String, start: Int, size: Int): String {
            val left = if (start > 0 && value[start].isLowSurrogate()) start - 1 else start
            val end = minOf(value.length, left + size)
            return value.substring(left, if (end > left && value[end - 1].isHighSurrogate()) end - 1 else end)
        }
        val header = raw.substringBefore('\n')
        val warning = "旧记录的陈述，不是今天新发生或新确认的事实。"
        val legacy = header.startsWith("历史迁入，原编号 ") && header.endsWith(warning) && header.length < raw.length
        val prefix = if (legacy) header.length + 1 else 0
        val body = raw.substring(prefix)
        val hit = keys.sortedByDescending { it.length }.firstNotNullOfOrNull { key ->
            body.indexOf(key, ignoreCase = true).takeIf { it >= 0 }?.let { it until it + key.length }
        }
        if (length - prefix >= minOf(24, body.length) && (hit == null || prefix + hit.last < length))
            return slice(raw, 0, length)
        val label = if (legacy) {
            val precision = listOf("原文仅记日期，时刻不详；", "原日期不详；", "").first { header.endsWith(it + warning) }
            "历史迁入，…；$precision$warning\n"
        } else ""
        val room = length - label.length
        if (room <= 0) return slice(raw, 0, length)
        val start = ((hit?.first ?: 0) - room / 3).coerceIn(0, (body.length - room).coerceAtLeast(0))
        return label + slice(body, start, room)
    }

    internal fun material(actor: String, source: JSONObject, lane: String, reason: String, length: Int, keys: List<String> = emptyList()): JSONObject {
        val uuid = source.getString("uuid")
        val version = source.getInt("version")
        // Old quotes stay searchable in history. Only this revision's citations
        // can establish that a chat excerpt is already covered by this material.
        val points = db.query("""SELECT p.point,s.chat,s.at FROM dm_point p
            LEFT JOIN dm_source s ON s.actor=p.actor AND s.id=p.source AND s.author IN ('user','ai','assistant')
            WHERE p.actor=? AND p.uuid=? AND p.version=? ORDER BY p.point LIMIT 4""", arrayOf<Any>(actor, uuid, version)).use { c ->
            JSONArray().apply {
                while (c.moveToNext()) {
                    put("daily-point:" + c.getString(0))
                    if (!c.isNull(1)) put("chat:" + c.getString(1) + ":" + c.getLong(2))
                }
            }
        }
        return JSONObject().put("id", "material:daily:$actor:$uuid:$version").put("type", "memory_record")
            .put("owner", actor).put("status", "retrieved").put("memory_lane", lane).put("why", reason)
            .put("title", source.getString("title")).put("text", excerpt(source.getString("text"), length, keys))
            .put("kind", source.getString("kind")).put("at", source.getLong("source_at"))
            .put("state", source.getString("state")).put("recorded_at", source.getLong("recorded_at")).put("evidence_keys", points)
            .put("excerpt", true).put("not_new_occurrence", true)
            .put("selection_reason", if (lane == "natural") "NATURAL_RECALL" else "CURRENT_INPUT_RELEVANCE")
            .put("locator", JSONObject().put("tool", "companion_memory").put("action", "get")
                .put("uuid", uuid).put("revision", version))
    }
}
