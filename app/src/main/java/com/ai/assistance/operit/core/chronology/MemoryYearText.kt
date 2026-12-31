package com.ai.assistance.operit.core.chronology

import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate

/** A title and its prose share one version. Keep the separator distinct from stored line endings. */
internal object MemoryYearText {
    const val REASON = "核对日期年份，保留原始依据"
    const val LOCAL_INDEX = "year:local-keywords"
    val operation = Regex("year:[0-9a-f]{64}")

    fun join(title: String, text: String) = title + "\n" + text

    fun split(oldTitle: String, oldText: String, replacement: String): Pair<String, String> {
        val old = join(oldTitle, oldText)
        require(old.filter { it == '\n' || it == '\r' } == replacement.filter { it == '\n' || it == '\r' })
        var separator = -1
        repeat(oldTitle.count { it == '\n' } + 1) { separator = replacement.indexOf('\n', separator + 1) }
        require(separator >= 0)
        return replacement.substring(0, separator) to replacement.substring(separator + 1)
    }

    fun isProse(type: String) = type.substringBefore(';').trim().lowercase() in
        setOf("text/plain", "text/markdown", "text", "markdown")

    fun forSave(text: String): String = CalendarYears.forSave(text, CalendarYears.Context(CalendarYears.Source.MARKDOWN))

    fun edited(before: String, after: String): String = CalendarYears.edited(before, after)

    /** Old snapshots, copied quotations, evidence and replicated packets never pass this gate. */
    fun generated(row: JSONObject) {
        for (key in listOf("title", "text")) {
            val value = row.opt(key) as? String ?: continue
            row.put(key, CalendarYears.generatedNarrative(value))
        }
    }

    /** Detect the newest revision of this exact UUID, excluding merged-in histories. */
    fun isLatestCorrection(row: JSONObject?): Boolean {
        val uuid = row?.optString("uuid")?.takeIf { it.isNotBlank() } ?: return false
        val properties = row.optJSONArray("properties") ?: return false
        val stem = "continuity:revision:$uuid:"
        val newest = (0 until properties.length()).mapNotNull { i ->
            val item = properties.optJSONObject(i) ?: return@mapNotNull null
            val key = item.optString("key")
            if (!key.startsWith(stem)) return@mapNotNull null
            val version = key.removePrefix(stem).toIntOrNull() ?: return@mapNotNull null
            version to item
        }.maxByOrNull { it.first } ?: return false
        val saved = JSONObject(newest.second.getString("value"))
        return saved.optString("uuid") == uuid && saved.optInt("version") == newest.first &&
            saved.optString("reason") == REASON && saved.optString("replaced_by_kind") == "repair"
    }

    fun yearPublication(request: JSONObject): Boolean =
        operation.matches(request.optString("operation_id")) && request.optString("reason") == REASON &&
            request.optString("change") == "repair" && request.optString("target_uuid").isNotBlank()

    // A message can contain an undelimited excerpt of a much older entry. Its
    // recording day can anchor "明年" only when the speaker is speaking directly.
    private val relativeYears = mapOf("前年" to -2, "去年" to -1, "今年" to 0, "明年" to 1, "后年" to 2)
    private val otherFrame = Regex(
        """(?:[12][0-9]{3}|[一二][〇零一二三四五六七八九]{3})\s*(?:年|[-/.])""" +
            """|转述|转发|转载|摘录|摘自|引用|原文|原话|旧文|旧信|旧日记|旧消息|旧记录|当年|那年|当时|彼时""" +
            """|写道|写着|写过|说过|提过|曾说|曾写|记录于|日记里|信中|[说写道][：:]|[‘’]"""
    )

    /** A cropped quote alone cannot tell if the date was in a quotation, code or history.
     * Match the evidence point in its source before borrowing an explicit or relative year. */
    class Quote(val day: LocalDate, val quote: String, val source: String = quote, val start: Int = 0) {
        private val dates by lazy {
            CalendarYears.preview(source, CalendarYears.Context(CalendarYears.Source.MARKDOWN, day)).automatic
        }

        fun year(literal: String): Int? {
            val offset = quote.indexOf(literal)
            if (start < 0 || !source.startsWith(quote, start) || offset < 0 || offset != quote.lastIndexOf(literal)) return null
            val shift = relativeYears[literal.take(2)]
            if (shift != null && otherFrame.containsMatchIn(source)) return null
            val year = dates.singleOrNull { it.literal == literal && it.range.first == start + offset }?.year
            return year?.takeIf { shift == null || it == day.year + shift }
        }
    }

    fun context(body: String, quotes: List<Quote>, legacy: Boolean = false): CalendarYears.Context {
        val plain = CalendarYears.Context(CalendarYears.Source.MARKDOWN)
        if (quotes.isEmpty()) return plain
        val mentions = CalendarYears.preview(body, plain, legacy).mentions
        val counts = mentions.groupingBy { it.literal }.eachCount()
        val reported = otherFrame.containsMatchIn(body)
        val proof = mentions.mapNotNull { m ->
            if (reported && m.literal.take(2) in relativeYears) return@mapNotNull null
            if (counts[m.literal] != 1) return@mapNotNull null
            val matches = quotes.filter { m.literal in it.quote }
            val year = matches.map { it.year(m.literal) }.distinct().singleOrNull() ?: return@mapNotNull null
            val reason = "原始发言 " + matches.map { it.day }.distinct().joinToString()
            CalendarYears.Evidence(m.range.first, m.literal, LocalDate.of(year, m.month, m.day ?: 1), reason)
        }
        // An imported record, a clipped original, or a story spanning days has no
        // single reference day. Never substitute the day of publication.
        val day = if (legacy && !reported && quotes.all {
            it.start >= 0 && it.source.startsWith(it.quote, it.start) && !otherFrame.containsMatchIn(it.source) &&
                CalendarYears.visible(it.source).startsWith(it.quote, it.start)
        }) quotes.map { it.day }.distinct().singleOrNull() else null
        return plain.copy(authoredOn = day, evidence = proof)
    }

    /** Strip host annotations only on the wire. The contract revalidates every exact UTF-16 quote. */
    fun draftInput(old: JSONObject, replacement: String): JSONObject {
        val copy = JSONObject(old.toString())
        val (title, text) = split(old.getString("title"), old.getString("text"), replacement)
        val evidence = copy.getJSONArray("evidence")
        return copy.put("title", title).put("text", text).put("evidence", JSONArray(
            (0 until evidence.length()).map { i ->
                val p = evidence.getJSONObject(i)
                JSONObject().put("source", p.getString("source")).put("start", p.getInt("start")).put("quote", p.getString("quote"))
            }))
    }

    fun sameEvidence(before: JSONObject, after: JSONObject, canonical: (Any?) -> String): Boolean {
        fun fixed(row: JSONObject) = JSONObject(row.toString()).apply { remove("title"); remove("text") }
        return canonical(fixed(before)) == canonical(fixed(after))
    }
}
