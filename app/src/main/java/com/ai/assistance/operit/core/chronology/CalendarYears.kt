package com.ai.assistance.operit.core.chronology

import java.time.LocalDate
import java.time.YearMonth

/** Calendar mentions in editable prose. Offsets refer to the exact, unmodified UTF-16 text. */
internal object CalendarYears {
    enum class Source { PROSE, MARKDOWN, FICTION, ORIGINAL }

    /** Only an attested event or a decision for this particular occurrence belongs here.
     * A database timestamp, file mtime or a month/day lookup table is not such an event. */
    data class Evidence(val offset: Int, val literal: String, val event: LocalDate, val sourceId: String)
    data class Context(
        val source: Source,
        val authoredOn: LocalDate? = null,
        val evidence: List<Evidence> = emptyList()
    )

    data class Mention(
        val range: IntRange, val literal: String, val month: Int, val day: Int?,
        val year: Int?, val reason: String, val calendarDate: Boolean,
        val inferable: Boolean = false
    ) {
        fun replacement(selectedYear: Int): String {
            require(valid(selectedYear, month, day)) { "这个年份与日期不符，请核对。" }
            val value = literal.replaceFirst(relative, "")
            return when {
                numeric.matches(value) -> "%04d-%02d-%02d".format(java.util.Locale.ROOT, selectedYear, month, day)
                day == null && (value.endsWith("份") || relative.containsMatchIn(literal)) -> "$selectedYear" + "年" + month + "月份"
                else -> "$selectedYear" + "年" + value
            }
        }
    }

    class Preview internal constructor(private val text: String, val mentions: List<Mention>) {
        val automatic get() = mentions.filter { it.year != null }
        val pending get() = mentions.filter { it.year == null }

        val suggestions get() = automatic.associate { it.range.first to checkNotNull(it.year) }

        fun replacementEnd(mention: Mention): Int {
            val end = mention.range.last + 1
            return if (text.startsWith(UNCONFIRMED, end)) end + UNCONFIRMED.length else end
        }

        // No-argument rendering is for new narration. A submitted map is an exact
        // selection, never an instruction to also apply other suggestions.
        fun render(confirmed: Map<Int, Int> = suggestions): String {
            val allowed = mentions.associateBy { it.range.first }
            require(confirmed.all { (key, year) ->
                val item = allowed[key] ?: return@all false
                item.year == null || item.year == year
            })
            return buildString {
                var start = 0
                for (mention in mentions) {
                    val year = confirmed[mention.range.first] ?: continue
                    append(text, start, mention.range.first)
                    append(mention.replacement(year))
                    start = replacementEnd(mention)
                }
                append(text, start, text.length)
            }
        }

        fun audit(confirmed: Map<Int, Int> = suggestions) = mentions.mapNotNull { item ->
            val year = confirmed[item.range.first] ?: return@mapNotNull null
            val why = if (item.year == null) "逐项确认" else item.reason
            "${item.range.first}..${item.range.last} → $year 年（$why）"
        }.joinToString("\n")
    }

    private const val digits = "0-9零〇一二三四五六七八九十两"
    private const val md = """[$digits]{1,3}月(?:[$digits]{1,3}[日号]|份)?"""
    private const val short = """(?:0?[1-9]|1[012])[-/](?:0?[1-9]|[12]\d|3[01])"""
    private const val whenYear = """(?:今年|明年|去年|后年|前年)(?:的)?[ \t]*"""
    private val relative = Regex("^$whenYear")
    private val numeric = Regex(short)
    private val dates = Regex("""(?<![$digits])(?:$whenYear)?(?:$md|$short(?![\d/-]))""")
    private val chineseDate = Regex("""([$digits]{1,3})月(?:([$digits]{1,3})[日号]|份)?""")
    private val hasYear = Regex("""(?:[$digits]{2,4}|元|同|那|这|每|次|本|来|当|上|下)[ \t]*年(?:度)?(?:的)?[ \t]*$|(?:\d{4}[-/.])$""")
    private val trailingYear = Regex("""^\s*[（(【\[][^）)】\]\r\n]{0,12}?[$digits]{4}\s*(?:年|[-/.]\d{1,2}[-/.]\d{1,2})""")
    private val reported = Regex("""写道|说道|说过|曾说|曾写|写着|转述|转发|转载|引用|原话|原文|摘自|当时|回忆起|那年|旧文|旧信|旧日记|[说写道][：:]""")
    private val yearInClause = Regex("""(?:[$digits]{4}\s*年|\d{4}[-/.]\d{1,2}[-/.]\d{1,2})""")
    private val pendingMarker = Regex("""^[ \t]*[（(【\[]\s*(?:年份?)?(?:待核对|待确认|不确定|未知)\s*[）)】\]]""")
    private val datedHeading = Regex("""^\s*(?:#{1,6}\s+)?([12]\d{3})年[：:]\s*$""")
    private val historical = Regex("""公元|民国|农历|阴历|纪元|纪年|年号|年间|王朝|朝代|虚构|架空|历史上|每逢|每到|每年的?""")
    private val excluded = Regex(
        """(?ms)^(?:我的感受[：:]|索引[：:]chat_id=|原话[：:]|逐字引文[：:])[^\n]*|^[ \t]*```.*?(?:^[ \t]*```[^\n]*|\z)|^[ \t]*~~~.*?(?:^[ \t]*~~~[^\n]*|\z)""" +
            """|^[ \t]*>[^\n]*|^(?: {4}|\t)[^\n]*|<!--.*?(?:-->|\z)|`+[^`\n]*(?:`+|$)""" +
            """|\{\{.*?(?:\}\}|\z)|\$\{[^}]*\}|(?i:<(?:code|pre|script)\b[^>]*>.*?(?:</(?:code|pre|script)>|\z))|<[^>\n]+>|\[[^\]\n]*]\([^\n)]*\)""" +
            """|(?:https?://|www\.|file:|[A-Za-z]:[\\/]|(?<![0-9])/)[^\s，。！？；]+""" +
            """|(?:^|(?<=[\s，。！？；/\\]))[^\s，。！？；/\\]{0,240}\.[a-zA-Z0-9]{1,10}\b""" +
            """|‘[^’]*(?:’|\z)|(?<![A-Za-z])'[^'\n]*'(?![A-Za-z])|“[^”]*(?:”|\z)|「[^」]*(?:」|\z)|『[^』]*(?:』|\z)|《[^》]*(?:》|\z)|"[^"\n]*" """
                .trimEnd()
    )

    // The index and optional model see no code, quotations or marked-up originals.
    fun visible(text: String): String {
        var copy: StringBuilder? = null
        for (span in excluded.findAll(text)) {
            val out = copy ?: StringBuilder(text).also { copy = it }
            for (i in span.range) out.set(i, '\n')
        }
        return copy?.toString() ?: text
    }

    private val fullDate = Regex("""(?<![$digits])([12]\d{3})(?:\s*年\s*([$digits]{1,3})月(?:([$digits]{1,3})[日号]|份|(?![$digits]))|[-/.](\d{1,2})[-/.](\d{1,2})(?!\d))""")

    fun explicitDates(visible: String, use: (Mention) -> Unit) {
        for (match in fullDate.findAll(visible)) {
            val parts = match.groupValues
            val year = parts[1].toInt()
            val month = number(parts[2] + parts[4]) ?: continue
            val raw = parts[3] + parts[5]
            val day = if (raw.isEmpty()) null else number(raw) ?: continue
            val start = match.range.first
            val end = match.range.last + 1
            val around = visible.substring(maxOf(0, start - 44), start).substringAfterLast('\n') +
                visible.substring(end, minOf(visible.length, end + 24)).substringBefore('\n')
            if (valid(year, month, day) && !historical.containsMatchIn(around) && !reported.containsMatchIn(around))
                use(Mention(match.range, match.value, month, day, year, "原文完整日期", day != null))
        }
    }

    private fun number(s: String): Int? {
        s.toIntOrNull()?.let { return it }
        val digits = "零一二三四五六七八九"
        if (s == "两") return 2
        if (s.length == 1 && s != "十") return digits.indexOf(s.single()).takeIf { it >= 0 }
        val tens = s.split('十')
        if (tens.size != 2 || tens.any { it.length > 1 }) return null
        val a = if (tens.first().isEmpty()) 1 else digits.indexOf(tens.first().single())
        val b = if (tens.last().isEmpty()) 0 else digits.indexOf(tens.last().single())
        return if (a in 1..3 && b >= 0) a * 10 + b else null
    }

    fun valid(year: Int, month: Int, day: Int?) =
        year in 1000..9999 && month in 1..12 && (day == null || day in 1..YearMonth.of(year, month).lengthOfMonth())

    // Migration also recognises bare months. Keep the writing/validation path unchanged.
    fun preview(text: String, context: Context, legacy: Boolean = false): Preview {
        if (context.source == Source.ORIGINAL) return Preview(text, emptyList())
        val spans = excluded.findAll(text).iterator()
        var skip = if (spans.hasNext()) spans.next().range else null
        val proof = context.evidence.groupBy { it.offset }
        val mentions = mutableListOf<Mention>()
        for (match in dates.findAll(text)) {
            val start = match.range.first
            while (skip != null && skip.last < start) skip = if (spans.hasNext()) spans.next().range else null
            if (skip != null && skip.first <= match.range.last) continue
            val before = text.substring(maxOf(0, start - 80), start)
            val following = text.substring(match.range.last + 1, minOf(text.length, match.range.last + 25))
            if (hasYear.containsMatchIn(before) || following.startsWith("年") || trailingYear.containsMatchIn(following)) continue
            val prefix = relative.find(match.value)?.value.orEmpty()
            val value = match.value.removePrefix(prefix)
            val pair = chineseDate.matchEntire(value)
            val month: Int
            val day: Int?
            if (pair != null) {
                month = number(pair.groupValues[1]) ?: continue
                val date = pair.groupValues[2]
                day = if (date.isEmpty()) null else number(date) ?: continue
                if (day == null && !value.endsWith("份") && prefix.isEmpty() && proof[start] == null && !legacy) continue
                // “三月份一起去” starts a verb phrase, not an incomplete day number.
                if (day == null && following.firstOrNull()?.let { it in "0123456789一二三四五六七八九十" } == true &&
                    !(legacy && following.startsWith("一起"))) continue
            } else {
                if (before.endsWith('/') || before.endsWith('-') ||
                    before.lastOrNull()?.isLetterOrDigit() == true && before.last().code < 128 ||
                    following.firstOrNull()?.let { it in 'a'..'z' || it in 'A'..'Z' || it == '.' } == true) continue
                // A year heading does not prove that a ratio, range, score, identifier
                // or page number denotes a date. Only event-specific evidence or a
                // clear calendar cue makes a short numeric pair eligible for review.
                if (proof[start] == null && !Regex("""(?:日期|日程|时间|约|定于|截至|截止到|生日|纪念日)[：: ]*$""").containsMatchIn(before)) continue
                if (Regex("""^[ ]*(?:的|次|人|名|个|场|份|页|章|分|号楼|编号|比|%|％|倍|项|天|小时|周|岁|米|元|块|组|位|本|件)""").containsMatchIn(following)) continue
                val numbers = value.split('/', '-')
                month = numbers.first().toInt()
                day = numbers.last().toInt()
            }
            if (!valid(2000, month, day)) continue
            val clause = before.substringAfterLast('\n').substringAfterLast('。')
            val localContext = clause + following.substringBefore('\n').substringBefore('。')
            if (historical.containsMatchIn(localContext)) continue
            val facts = proof[start].orEmpty().filter {
                it.sourceId.isNotBlank() && it.literal == match.value && it.event.monthValue == month &&
                    (day == null || it.event.dayOfMonth == day)
            }
            val years = mutableSetOf<Int>()
            facts.forEach { years.add(it.event.year) }
            // The message date timestamps the report, not speech quoted from an old
            // diary. Even an exact offset does not give us the speaker's reference year.
            val relayed = reported.containsMatchIn(clause) ||
                (prefix.isNotEmpty() && yearInClause.containsMatchIn(clause))
            val pending = pendingMarker.containsMatchIn(following)
            val relativeYear = if (!relayed && prefix.isNotEmpty() && context.authoredOn != null) {
                context.authoredOn.year + when (prefix.take(2)) {
                    "今年" -> 0
                    "明年" -> 1
                    "去年" -> -1
                    "前年" -> -2
                    "后年" -> 2
                    else -> error("未知相对年份")
                }
            } else null
            if (relativeYear != null) years.add(relativeYear)
            val heading = datedHeading.matchEntire(clause)?.groupValues?.get(1)?.toInt()
            if (heading != null && day != null && pair != null && prefix.isEmpty()) years.add(heading)
            val conflict = years.size > 1 || proof[start].orEmpty().size != facts.size
            val proposed = years.singleOrNull()
            val fiction = context.source == Source.FICTION
            val year = proposed?.takeIf { !conflict && !fiction && !relayed && !pending && valid(it, month, day) }
            val why = when {
                fiction -> "创作中的时间，保留原叙述或逐项确认"
                pending -> "原文标明年份待核对"
                relayed -> "转述或原文时间需另行核对"
                conflict -> "时间依据不一致"
                year == null && proposed != null -> "年份与日历日期不符"
                year == null && day == null -> "月份所指年份待核对"
                year == null -> "缺少这处日期的年份依据"
                facts.isNotEmpty() -> "事件 " + facts.joinToString { it.sourceId }
                relativeYear != null -> "原作日期 " + context.authoredOn + " 和“" + prefix.trim() + "”"
                else -> "本句明示年份"
            }
            mentions.add(Mention(match.range, match.value, month, day, year, why,
                day != null && pair != null && !fiction && !relayed && !pending && prefix.isEmpty(),
                !fiction && !relayed && !pending && !conflict && proposed == null && prefix.isEmpty()))
        }
        return Preview(text, mentions)
    }

    const val INSTRUCTION = "写到具体公历日期时，请按原始事件或时间表写明年份（YYYY年M月D日）。" +
        "年份无法确认就明确标注待核对。保留原话、相对时间、虚构纪年和引用，不推测年份。"

    private const val UNCONFIRMED = "（年份待核对）"

    /** Only for new generated narration. Never annotate quotations, recordings or originals. */
    fun generatedNarrative(text: String): String {
        val context = Context(Source.PROSE)
        val normalized = preview(text, context).render()
        val unresolved = preview(normalized, context).pending.filter {
            it.calendarDate && !normalized.startsWith(UNCONFIRMED, it.range.last + 1)
        }
        return buildString {
            var start = 0
            for (mention in unresolved) {
                val end = mention.range.last + 1
                append(normalized, start, end)
                append(UNCONFIRMED)
                start = end
            }
            append(normalized, start, normalized.length)
        }
    }

    /** Check an actual date-only edit before carrying provenance or applying a replica.
     * Every other UTF-16 unit, including links, punctuation, line endings and quotation
     * marks, must match. A restored original is checked in the reverse direction. */
    fun addition(original: String, revised: String): Boolean {
        if (original == revised) return false
        val plan = preview(original, Context(Source.FICTION), legacy = true)
        var from = 0
        var to = 0
        var changed = false
        for (item in plan.mentions) {
            val size = item.range.first - from
            if (!revised.regionMatches(to, original, from, size)) return false
            to += size
            from = item.range.last + 1
            val year = revised.substring(to, minOf(to + 4, revised.length)).toIntOrNull()
            val rendered = if (year != null && valid(year, item.month, item.day)) item.replacement(year) else null
            if (rendered != null && revised.startsWith(rendered, to)) {
                to += rendered.length
                if (original.startsWith(UNCONFIRMED, from)) from += UNCONFIRMED.length
                changed = true
            } else {
                if (!revised.startsWith(item.literal, to)) return false
                to += item.literal.length
            }
        }
        return changed && revised.length - to == original.length - from &&
            revised.regionMatches(to, original, from, original.length - from)
    }

    /** Do not require unrelated edits to rewrite an imported document. Preserve
     * the unchanged prefix and suffix exactly, validate newly authored dates only. */
    fun edited(before: String, after: String, source: Source = Source.MARKDOWN): String {
        if (before == after) return after
        val start = before.commonPrefixWith(after).length
        val shared = minOf(before.commonSuffixWith(after).length, minOf(before.length, after.length) - start)
        val end = after.length - shared
        val plan = preview(after, Context(source))
        // Two edits can surround an intact historical sentence. Count occurrences
        // so copying that sentence an extra time cannot bypass verification.
        fun intact(text: String, item: Mention): String {
            val left = text.substring(maxOf(0, item.range.first - 24), item.range.first)
                .takeLastWhile { it !in "。！？；\r\n" }
            val endAt = item.range.last + 1
            val right = text.substring(endAt, minOf(text.length, endAt + 24))
                .takeWhile { it !in "。！？；\r\n" }
            return left + "\u0000" + item.literal + "\u0000" + right
        }
        val prior = preview(before, Context(source)).mentions.associateBy { it.range.first }.toMutableMap()
        // Reserve exact, unaffected spans first. A newly pasted copy at the front
        // cannot spend the same old occurrence as the untouched suffix.
        val middle = plan.mentions.filter { item ->
            val pos = item.range.first
            val previous = when {
                item.range.last < start -> pos
                pos >= end -> pos + before.length - after.length
                else -> return@filter true
            }
            val old = prior[previous]
            if (old != null && old.literal == item.literal && old.calendarDate == item.calendarDate) {
                prior.remove(previous)
                false
            } else true
        }
        val counts = prior.values.groupingBy { intact(before, it) to it.calendarDate }.eachCount().toMutableMap()
        val changed = middle.filter { item ->
            val key = intact(after, item) to item.calendarDate
            val remaining = counts[key] ?: 0
            if (remaining > 0) counts[key] = remaining - 1
            remaining == 0
        }
        if (changed.isEmpty()) return after
        require(changed.none { it.calendarDate && it.year == null &&
            !after.startsWith(UNCONFIRMED, it.range.last + 1) }) {
            "新增日期请写明年份，暂时不确定可在日期后加“（年份待核对）”。"
        }
        return Preview(after, changed).render()
    }

    /** New records only. Imports and sync keep originals, and are assessed in preview. */
    fun forSave(text: String, context: Context): String {
        val plan = preview(text, context)
        val unresolved = plan.pending.filter { it.calendarDate && !text.startsWith(UNCONFIRMED, it.range.last + 1) }
        require(unresolved.isEmpty()) {
            "有" + unresolved.size + "处具体日期缺少年份，请补上年份，暂时不确定可在日期后加“（年份待核对）”。"
        }
        return plan.render()
    }
}
