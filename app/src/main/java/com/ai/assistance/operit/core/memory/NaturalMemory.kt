package com.ai.assistance.operit.core.memory

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import com.ai.assistance.operit.core.companion.InnerFoundations
import com.ai.assistance.operit.core.companion.InternalStateEngine
import com.ai.assistance.operit.core.companion.ActivityNotes
import com.ai.assistance.operit.core.companion.CompanionRuntime
import com.ai.assistance.operit.data.db.AppDatabase
import com.ai.assistance.operit.util.AppLogger
import com.ai.assistance.operit.core.companion.SubjectConcerns
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import kotlin.math.abs
import kotlin.random.Random

/** Local cues never leave this device as a search query. No weather fetch, wake,
 * model call or synthetic emotion is caused by this selector. */
internal class NaturalMemory(private val db: SupportSQLiteDatabase) {
    companion object {
        const val DAY = 86_400_000L
        const val PAUSE = 3 * 60 * 60 * 1000L
        const val REPEAT = 7 * DAY
        private val weather = Regex("""(?:【当前天气】|\[Current Weather\])([^<【\[]{0,380})""")
        private val automaticWeather = Regex(
            """<attachment\b[^>]*\sid\s*=\s*["']message_insert_extra_(?:bundle|weather)_[^>]*>([\s\S]*?)</attachment>""",
            RegexOption.IGNORE_CASE
        )
        // Keep the existing root cues for rain/raining and snow/snowy without
        // treating a substring such as "rain" in "brain" as a weather word.
        private val englishWeather = Regex("""\b(?:(?:rain|snow)(?=(?:s|y|ed|ing)?\b)|sunny\b)""", RegexOption.IGNORE_CASE)
        private val conditions = Regex("下雨|雨天|大雨|小雨|暴雨|晴天|晴朗|阴天|下雪|雨夜|多云|下雨天|${englishWeather.pattern}", RegexOption.IGNORE_CASE)
        /** Only existing free time or an ordinary chat turn. Reuse the projected
         * state here, without reopening the archive or advancing another cursor. */
        fun offer(context: Context, actor: String, chat: String, input: String, wake: Boolean,
                  now: Long, data: JSONObject, payload: JSONObject) {
            val idle = wake && ActivityNotes.current(chat)?.takeIf { it.role == actor }?.opportunity?.let {
                it.goal == null && !CompanionRuntime.isDailyPlanning(chat)
            } == true
            if (wake && !idle || Random.nextInt(8) != 0) return
            val text = if (idle) "" else MemoryAttention.clean(input)
            if (!idle && (!MemoryAttention.regular(input) || MemoryAttention.detail(text) ||
                    !MemoryAttention.shouldSearch(text))) return
            val settings = SubjectConcerns.config(data)
            if (settings.getInt("old") == 0) return
            try {
                val db = AppDatabase.getDatabase(context).openHelper.writableDatabase
                if (!MemoryTurnLedger(db).canSurface(actor, now)) return
                val materials = payload.getJSONArray("retrieved_materials")
                val exclude = materials.memoryRows().mapNotNull { it.optJSONObject("locator")?.optString("uuid") }.toSet()
                val words = cues(data, chat, if (idle) "" else input, payload)
                val row = NaturalMemory(db).choose(actor, now, words, exclude, Random.Default, settings.getString("mode")) ?: return
                materials.put(AttentionReader(db).material(actor, row, "natural", row.getString("cue"), 96))
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (failure: Exception) {
                // An optional old memory must not cancel the private turn or the report.
                AppLogger.w("NaturalMemory", "自然浮现未完成 " + failure.javaClass.simpleName)
            }
        }
        fun cues(data: JSONObject, chat: String, input: String, payload: JSONObject = JSONObject()): Map<String, String> {
            val words = linkedMapOf<String, String>()
            fun add(raw: String, reason: String, size: Int) {
                MemoryAttention.terms(raw).take(size).forEach { words.putIfAbsent(it, reason) }
            }
            val text = MemoryAttention.clean(input)
            // Dialogue can be historical, hypothetical or negated. Only attribute an
            // attachment cue to its own weather section, never assert actual conditions.
            val mentioned = conditions.find(text)?.value
            val condition = mentioned ?: automaticWeather.findAll(input).firstNotNullOfOrNull { attachment ->
                val section = weather.find(attachment.groupValues[1]) ?: return@firstNotNullOfOrNull null
                conditions.find(section.groupValues[1])?.value
            }
            if (condition != null) {
                val reason = if (mentioned != null) "聊天中提到的天气" else "本轮附件中的天气"
                add(condition, reason, 2)
                if ('雨' in condition || condition.equals("rain", true)) add("雨天 下雨 雨夜", reason, 3)
            }
            val episodes = payload.optJSONObject("category_events")?.optJSONArray("episodes")?.memoryRows().orEmpty()
            for (episode in episodes) {
                val content = episode.optJSONObject("content") ?: continue
                if (content.optString("status") == "resolved" || content.optString("attention") == "aside") continue
                val strength = episode.optJSONObject("time_projection")?.optDouble("intensity", content.optDouble("intensity"))
                    ?: content.optDouble("intensity")
                if (!strength.isFinite() || strength <= 0.01) continue
                val family = InnerFoundations.find(content.optString("category_ref"))
                if (family != null) add(family.name, "当前的情绪、驱力或需要", 1)
                add(content.optJSONArray("objects")?.optString(0).orEmpty(), "正在关注的对象", 1)
                if (words.size >= 8) break
            }
            val active = InternalStateEngine.rows(data, "instances").filter { it.optString("scope") in setOf("global", chat) }
                .associateBy { it.optString("dimension") }
            InternalStateEngine.rows(data, "definitions").filter { it.optBoolean("active") }.mapNotNull { def ->
                val state = active[def.optString("id")] ?: return@mapNotNull null
                val delta = abs(state.optDouble("value") - def.optDouble("baseline"))
                if (delta < 0.15 * (def.optDouble("max") - def.optDouble("min"))) null else def.optString("name")
            }.take(3).forEach { add(it, "参与中的状态", 2) }
            val drives = data.optJSONObject("foundation_state")?.optJSONObject("drives")
            InnerFoundations.drives.filter { (drives?.optJSONObject(it.id)?.optDouble("value") ?: 0.0) >= 0.5 }
                .take(2).forEach { add(it.name, "当前驱力", 2) }
            payload.optJSONArray("thoughts")?.memoryRows()?.take(2)?.forEach { add(it.optString("text"), "正在关注的念头", 2) }
            // Keep the final noun of the main CJK phrase within the same six cue
            // slots, even when its overlapping bigrams exhaust the prefix.
            val topic = MemoryAttention.terms(text)
            val tail = topic.maxByOrNull { it.length }?.takeLast(2)
            val chosen = if (topic.size > 6 && tail != null && tail in topic && tail !in topic.take(6))
                topic.take(5) + tail else topic.take(6)
            chosen.forEach { words.putIfAbsent(it, "眼前的话题或事物") }
            return words
        }
    }

    fun choose(actor: String, now: Long, cues: Map<String, String>, exclude: Set<String>, random: Random,
               mode: String = "mixed"): JSONObject? {
        val zone = ZoneId.of(requireNotNull(DailyMemoryStore(db).config(actor)).getString("zone"))
        val today = Instant.ofEpochMilli(now).atZone(zone)
        val keys = cues.keys.take(18)
        val candidates = linkedSetOf<String>()
        if (keys.isNotEmpty()) {
            val match = keys.joinToString(" OR ") { "\"$it\"" }
            db.query("""SELECT s.uuid FROM dm_fts CROSS JOIN dm_search s ON s.id=dm_fts.docid
                WHERE dm_fts MATCH ? AND s.actor=? AND s.at<? LIMIT 24""",
                arrayOf<Any>(match, actor, now - DAY)).use { c -> while (c.moveToNext()) candidates.add(c.getString(0)) }
        }
        // A bounded seek gives a chance to old and self-authored records with no shared word.
        val range = db.query("""SELECT (SELECT min(id) FROM dm_search WHERE actor=?),
            (SELECT max(id) FROM dm_search WHERE actor=?)""", arrayOf<Any>(actor, actor)).use { c ->
            c.moveToFirst()
            if (c.isNull(0)) return null
            c.getLong(0) to c.getLong(1)
        }
        val pivot = random.nextLong(range.first, range.second + 1)
        for (forward in listOf(true, false)) {
            val order = if (forward) "id>=? ORDER BY id" else "id<? ORDER BY id DESC"
            db.query("SELECT uuid FROM dm_search WHERE actor=? AND $order LIMIT 8", arrayOf<Any>(actor, pivot)).use { c ->
                while (c.moveToNext()) candidates.add(c.getString(0))
            }
        }
        val seen = MemoryTurnLedger(db).recentIds(actor, now)
        val index = DailyMemoryIndex(db)
        var best: JSONObject? = null
        var score = Double.NEGATIVE_INFINITY
        for (id in candidates - exclude - seen) {
            val row = index.row(actor, id) ?: continue
            val at = row.getLong("source_at")
            if (at < 0 || at > now - DAY || row.getString("retention") == "cold") continue
            val text = row.getString("title") + " " + row.getJSONArray("tags") + " " + row.getString("text")
            val hits = keys.filter { word ->
                text.contains(word, true) && (!englishWeather.matches(word) ||
                    englishWeather.findAll(text).any { it.value.equals(word, true) })
            }
            if (mode == "relevant" && hits.isEmpty()) continue
            // Previous imports may lack a timestamp. Only offer an older verified
            // import against a real cue. Its registration date is not the event date.
            if (at == 0L && (hits.isEmpty() || row.getLong("recorded_at") !in 1..(now - DAY) ||
                !db.query("""SELECT 1 FROM dm_point p JOIN dm_source s ON s.actor=p.actor AND s.id=p.source
                    WHERE p.actor=? AND p.uuid=? AND p.version=? AND s.author='legacy_record' LIMIT 1""",
                    arrayOf<Any>(actor, id, row.getInt("version"))).use { it.moveToFirst() })) continue
            val reasons = hits.map { cues.getValue(it) }.distinct().take(2).toMutableList()
            if (mode == "rotation") return row.put("cue", "轮换到近期未浮现的旧事")
            if (mode == "random") {
                val draw = random.nextDouble()
                if (draw > score) { score = draw; best = row.put("cue", "随机想起近期未浮现的旧事") }
                continue
            }
            var value = hits.size.coerceAtMost(3) * 1.2 + random.nextDouble() * 1.5
            if (at > 0L) {
                val past = Instant.ofEpochMilli(at).atZone(zone)
                // On a 25-hour day the elapsed-time check can admit this same civil date.
                if (past.year < today.year && past.month == today.month && past.dayOfMonth == today.dayOfMonth) {
                    value += 2.5
                    reasons.add("往年同日")
                } else if ((past.monthValue % 12) / 3 == (today.monthValue % 12) / 3) {
                    value += 0.6
                    reasons.add("相近季节")
                }
                val distance = abs(today.hour - past.hour)
                val dayOnly = row.getString("text").substringBefore('\n').contains("原文仅记日期，时刻不详；")
                if (!dayOnly && (distance <= 1 || distance >= 23)) {
                    value += 0.5
                    reasons.add("相近时段")
                }
            }
            if (row.getString("kind") == "self_experience" && row.getDouble("importance") >= 0.75) {
                value += 0.9
                reasons.add("重要的自身体验")
            }
            if (value > score) {
                score = value
                best = row.put("cue", reasons.ifEmpty { listOf("近期未浮现的旧事") }.joinToString("、"))
            }
        }
        return best
    }
}
