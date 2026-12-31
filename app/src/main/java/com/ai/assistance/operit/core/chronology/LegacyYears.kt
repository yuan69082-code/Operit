package com.ai.assistance.operit.core.chronology

import com.ai.assistance.operit.core.chronology.CalendarYears.Context
import com.ai.assistance.operit.core.chronology.CalendarYears.Mention
import com.ai.assistance.operit.core.chronology.CalendarYears.Preview
import com.ai.assistance.operit.core.chronology.CalendarYears.Source
import java.time.LocalDate

/** One scan, one authorized owner. Never pool a year on the strength of a month/day alone. */
internal class LegacyYears {
    private val events = HashMap<String, Int>()
    private val conflict = 0

    private fun key(text: String, m: Mention): String? {
        val left = left(text, m, 26).trimEnd(' ', '【', '（', '(', '[').takeLastWhile { it !in boundaries }.takeLast(16)
        val right = right(text, m, 26).trimStart(' ', '】', '）', ')', ']').takeWhile { it !in boundaries }.take(16)
        val detail = left + right
        if (notAnEvent.containsMatchIn(detail) || ambiguous.containsMatchIn(detail)) return null
        // Narrative viewpoint can change ("我/他") between an original and
        // an abstract. Match a substantial, identical event description only.
        val prefix = if (right.count { it.isLetter() } >= 7 && !otherTime.containsMatchIn(right)) "" else left
        if ((prefix + right).count { it.isLetter() } < 5) return null
        return "${m.month}/${m.day}:$prefix|$right"
    }

    private fun record(text: String, m: Mention) {
        val year = m.year ?: return
        val id = key(text, m) ?: return
        val previous = events[id]
        events[id] = if (previous == null || previous == year) year else conflict
    }

    /** Input is already stripped of protected spans. No raw chat becomes a write target. */
    fun index(visible: String, context: Context, plan: Preview) {
        if (context.source == Source.FICTION || context.source == Source.ORIGINAL) return
        CalendarYears.explicitDates(visible) { record(visible, it) }
        for (m in plan.mentions) if (m.year != null) record(visible, m)
    }

    fun chat(text: String, day: LocalDate) {
        val context = Context(Source.PROSE, day)
        val visible = CalendarYears.visible(text)
        index(visible, context, local(visible, context))
    }

    fun linked(text: String, plan: Preview): Preview {
        if (events.isEmpty()) return plan
        val visible = CalendarYears.visible(text)
        return Preview(text, plan.mentions.map { m ->
            if (!eligible(m)) return@map m
            val event = events[key(visible, m)] ?: return@map m
            when {
                event == conflict || m.year != null && m.year != event ->
                    m.copy(year = null, inferable = false, reason = "同一事件有不同年份，保留原文")
                m.year != null -> m
                else -> m.copy(year = event, reason = "同一日期及事件原文有一致的年份依据")
            }
        })
    }

    companion object {
        private const val boundaries = "，,。！？；;!?\r\n"
        private val notAnEvent = Regex("每年|每月|农历|阴历|纪念日|生日|每逢|例行|周期|每到|每次|逢年|示例|格式|模板|公元|年年")
        private val differentFrame = Regex("""旧信|旧文|转述|摘录|那年|当年|当时|往年|多年前|几年前|多年后|几年后|曾经|原话|写道|说过|提过|[12]\d{3}\s*年|[12]\d{3}[-/.]\d""")
        private val futureBefore = Regex("""(?:计划|准备|打算|预计|预定|约定|定于|定在|安排在|等到|等|要到|将于|推迟到|盼着|期待|将会在|下一个)(?:在|到|于)?$""")
        private val futureAfter = Regex("""^(?:我们|他们|她们|你们|你|我|他|她)?(?:即将|将要|将会|就要|就能|才能|再去|再来|再见面|要去|要来|要开始|准备|打算|计划|预计|会去|会来|去.+?好不好)""")
        private val completed = Regex("""^(?:我|他|她|我们|他们|她们|你|你们)?[^，。！？；,\d月]{0,9}(?:见面了|领证了|求婚了|见到了|相遇了|结束了|认识了|写了|告白了|收到了|发生了|去了|做了|聊了|一起去了)""")
        private val pastBefore = Regex("""(?:回想起|回顾|回忆|还记得|记得|上次|刚过去的|刚过的|过去的|追溯到|自从|(?<!来)自|继|早在|之前的|之前在|上一个)$""")
        private val pastAfter = Regex("""^(?:那天|那次|那晚|那一晚|那时候|那会儿|的时候|已经|曾经?|发生了|去了|见了|见到过|收到了|写了|说过|聊过|做过|做了|认识了|相识了|过后|以来|至今|到现在)""")
        private val otherTime = Regex("""(?:明年|今年|去年|前年|后年|[一二三四五六七八九十\d]+月|[12]\d{3}年)""")
        private val temporal = Regex("""(?:今天|今日|昨天|昨日|前天|明天|后天)[是为，, ]*$""")
        private val timeline = Regex("""^(?:#{1,6}\s*|[-*•]\s*)?(?:【|\[|（)?$""")
        private val clock = Regex("""^[】\]）\s]*(?:星期[一二三四五六日天]|周[一二三四五六日天]|[012]?\d[:：][0-5]\d|[上中下]午|晚上|凌晨|早上)""")
        private val ambiguous = Regex("""不确定|不知道|记不清|不记得|好像|可能是|大概是|也许是|假如|假设|如果是|举例|哪年|哪一年|还是|或许|原本|原计划|本来|曾计划|曾打算|当初""")

        fun eligible(m: Mention) = m.year != null || m.inferable

        fun left(text: String, m: Mention, size: Int) =
            text.substring(maxOf(0, m.range.first - size), m.range.first).substringAfterLast('\n')
        fun right(text: String, m: Mention, size: Int) =
            text.substring(m.range.last + 1, minOf(text.length, m.range.last + 1 + size)).substringBefore('\n')

        fun nearest(day: LocalDate, m: Mention, direction: Int): Int? {
            val delta = m.month.compareTo(day.monthValue).takeIf { it != 0 }
                ?: (m.day?.compareTo(day.dayOfMonth) ?: 0)
            val year = when {
                direction > 0 && delta < 0 -> day.year + 1
                direction < 0 && delta > 0 -> day.year - 1
                else -> day.year
            }
            return year.takeIf { CalendarYears.valid(it, m.month, m.day) }
        }

        fun safeFrame(before: String, after: String) = !differentFrame.containsMatchIn(before) &&
            !notAnEvent.containsMatchIn(before + after) && !ambiguous.containsMatchIn(before + after)

        private fun infer(text: String, m: Mention, day: LocalDate): Mention {
            if (!m.inferable || m.year != null) return m
            val before = left(text, m, 60).takeLastWhile { it !in "。！？；!?" }
            val after = right(text, m, 40).takeWhile { it !in "。！？；!?" }
            val l = before.takeLastWhile { it !in "，," }.trimEnd(' ', '【', '（', '[', '(')
            val r = after.trimStart(' ', '】', '）', ']', ')')
            if (!safeFrame(before, after) || otherTime.containsMatchIn(l) ||
                (m.day == null && r.startsWith("初") && r.length > 1 && r[1] in "一二三四五六七八九十")) return m
            val word = temporal.find(l)?.value?.take(2)
            val future = futureBefore.containsMatchIn(l) || futureAfter.containsMatchIn(r)
            val past = pastBefore.containsMatchIn(l) || pastAfter.containsMatchIn(r) || completed.containsMatchIn(r)
            val (year, reason) = when {
                word != null -> {
                    val date = day.plusDays(when (word) {
                        "昨日", "昨天" -> -1L
                        "前天" -> -2L
                        "明天" -> 1L
                        "后天" -> 2L
                        else -> 0L
                    })
                    if (date.monthValue != m.month || m.day != null && date.dayOfMonth != m.day) return m
                    date.year to word
                }
                future && past -> return m.copy(inferable = false, reason = "计划和回顾线索冲突，保留原文")
                future -> nearest(day, m, 1) to "将来的安排"
                past -> nearest(day, m, -1) to "已发生的事情"
                m.month == day.monthValue && m.day == day.dayOfMonth -> day.year to "与原记录同日"
                m.day != null && timeline.matches(before.trim()) && clock.containsMatchIn(after) -> {
                    val y = nearest(day, m, -1) ?: return m
                    if (LocalDate.of(y, m.month, m.day).isBefore(day.minusDays(31))) return m
                    y to "近期时间记录"
                }
                else -> return m
            }
            return if (year != null) m.copy(year = year, reason = "原记录 $day · $reason")
                else m.copy(inferable = false, reason = "年份与日历日期不符")
        }

        fun local(text: String, context: Context): Preview {
            val plan = CalendarYears.preview(text, context, legacy = true)
            val date = context.authoredOn ?: return plan
            if (context.source == Source.FICTION || plan.mentions.isEmpty()) return plan
            val visible = CalendarYears.visible(text)
            return Preview(text, plan.mentions.map { infer(visible, it, date) })
        }
    }
}
