package com.ai.assistance.operit.core.companion

import org.json.JSONObject

/** Eligibility for *remembering* a private utterance. Never a tool request or a calendar event.
 * A collector hint cannot promote a quote on its own, even if the source contains instructions. */
internal object DecisionEvidence {
    data class Signal(val kind: String, val quote: String, val topic: String)

    private val quoteOrExample = Regex("""[“”‘’「」『』"'<>\x60]|举例|比如|假设|例如|比方|开玩笑|逗你|玩笑话|[他她你]说[过的：:，,]|[他她]说|[他她你]讲|示范|台词|转述|译文|假如|假装|角色扮演""")
    private val actingForOthers = Regex("""翻译|代[回写答]|扮演|配音|举个?例|示范|假设|假如|复述|模仿|重复一下|照着说|跟我[说读]|帮我写|帮我[回说]|替我[写说回]|以.{0,12}(?:口吻|身份)|小说|剧本|写[段个句]|造句|台词|人设|translate|roleplay|repeat after""", RegexOption.IGNORE_CASE)
    private val withdrawn = Regex("""不打算|不再|不想.{0,12}了|不准备|不做了|不用.{0,12}了|先不了|改[了变]主意|改口|放弃|取消|撤[销回]|算了|作罢|作废|说着玩|说笑|当我没说|开玩笑|不继续|暂[停缓]|已经.{0,12}(?:了|完成)|做完了|完成了|搞定了|已(?:安排|预约|登记|经|完成)|不学了|我决定.{0,10}(?:不|改为|改成)|我改(?:成|为)""")
    private val conditional = Regex("""如果|要是|有空|有时间|看情况|也许|或许|大概|可能|暂时|有机会|改天再说|说不定|本来|以前|曾经|原来|当时|之前|想过|要不|[?？]|的话|[吧吗呢]$""")
    private const val near = """(?:今[天晚夜]|明[天晚早]|后天|下周|等会儿?|稍后|一会儿?|周[一二三四五六日天]|\d{1,2}点)"""
    private val command = Regex("""^我(?:决定(?:了)?|下定决心|决心)(?:要|去)?[，,、：:\s]*([^。！？!?\n]{3,148})[。！!]?$""")
    private val classifiedCommand = Regex("""^我(?:决定(?:了)?|下定决心|决心|打算|准备|计划|会|要|$near(?:会|要))([^。！？!?\n]{3,148})[。！!]?$""")
    private val timeIntent = Regex("""^我(?:$near(?:想|打算|准备|计划|要|会)|(?:想|打算|准备|计划|要|会)$near)[^。！？!?\n]{2,140}[。！!]?$""")
    private val negative = Regex("""不|没|别再|停止|拒绝|免得|放下|撤回|忘了|作罢|取消|放弃|改成|改为|算了|先别|到此为止|已(?:经|做|看|听|读|写)""")
    private val completedOrAbstract = Regex("""^(?:不|没|再也不|要不要|是不是|这[就么样]|那[就么样]|了|好[了的]|的|过|还没|只[是有]|跟你说|给你说|还是不|不了)|[呢吗吧]$|(?:而已|罢了)$""")
    private val action = Regex("""[听读写看试练找学查画做跑拍收存买订送帮问弄算去改测记探追吃喝寄换借还教回办约修玩]|研究|整理|比较|对照|观察|准备|尝试|分析|调查|联系|了解|阅读|继续|验证|学习|完成|设计|创作|制作|公开|参加|探索|保存|确认|安排|解决|练习|复盘|思考|散步|旅行|锻炼|计划""")
    private val temporal = Regex("""^(?:今天|今晚|今夜|明天|明晚|明早|后天|下周|等会儿?|稍后|一会儿?|周[一二三四五六日天]|\d{1,2}点|接下来|以后|下次|现在|再|先|去|要|把|试着|开始|继续)+""")
    private val shortPrefix = Regex("""^我(?:还想|一直想|想|准备|打算|计划|好奇)""")
    private val sentence = Regex("""[^。！？!?\n]+[。！？!?]?""")

    fun decisionSentences(reply: String): List<String> = sentence.findAll(reply).map { it.value.trim() }
        .filter { classifiedCommand.matches(it) || command.matches(it) }.toList()

    fun settledReply(user: String, reply: String, later: List<String>): Boolean =
        user.isNotBlank() && !actingForOthers.containsMatchIn(user) &&
            !quoteOrExample.containsMatchIn(reply) && !withdrawn.containsMatchIn(reply) &&
            later.none(withdrawn::containsMatchIn)

    /** Unannotated chat is limited to a single explicit declaration or time intention.
     * The collector and adopted decisions must point at a whole, unique, visible sentence. */
    fun signal(user: String, reply: String, later: List<String>, hint: String? = null, exact: String? = null): Signal? {
        if (!settledReply(user, reply, later)) return null
        if ((hint == null) != (exact == null)) return null
        val quote = if (exact != null) exact.trim() else sentence.findAll(reply)
            .map { it.value.trim() }.filter { command.matches(it) || timeIntent.matches(it) }
            .singleOrNull() ?: return null
        if (quote.length !in 3..160 || user.contains(quote.trimEnd('。', '！', '!', '？', '?'))) return null
        if (exact != null) {
            val i = reply.indexOf(quote)
            if (i < 0 || reply.indexOf(quote, i + 1) >= 0) return null
            val before = reply.take(i).trimEnd(' ', '\t', '\r')
            val after = reply.drop(i + quote.length).trimStart(' ', '\t', '\r')
            if (before.isNotEmpty() && before.last() !in "。！？!?\n") return null
            if (after.isNotEmpty() && quote.last() !in "。！？!?\n" && after.first() !in "。！？!?\n") return null
        }
        val body = (if (hint == "decision") classifiedCommand else command)
            .matchEntire(quote)?.groupValues?.get(1)?.trim()
        if (body != null && (hint == null || hint == "decision")) {
            if (completedOrAbstract.containsMatchIn(body) || !action.containsMatchIn(body) ||
                conditional.containsMatchIn(reply) || negative.containsMatchIn(body) ||
                topic(body).length < 3) return null
            return Signal("decision", quote, topic(body))
        }
        if (hint == "decision") return null
        if (hint == null && (!timeIntent.matches(quote) || !action.containsMatchIn(quote) ||
            negative.containsMatchIn(quote))) return null
        if (hint != null && hint !in setOf("question", "interest", "uncertain")) return null
        return Signal(hint ?: "uncertain", quote, topic(quote.replaceFirst(shortPrefix, "")))
    }

    fun topic(text: String): String = text.trim().trimEnd('。', '！', '!', '？', '?')
        .replaceFirst(temporal, "").ifBlank { text.trim() }

    /** Only an unambiguous, explicit change of mind may pause an untouched host capture. */
    fun withdrawal(user: String, reply: String): String? {
        if (user.isBlank() || actingForOthers.containsMatchIn(user) || quoteOrExample.containsMatchIn(reply)) return null
        val match = Regex("""^(?:算了[，, ]*)?我(?:现在)?(?:决定)?(?:不再|不打算|不想|取消|放弃)(?:继续)?([^。！？!?\n，,]{3,146}?)(?:了)?[。！!]?$""")
            .matchEntire(reply.trim()) ?: return null
        val target = topic(match.groupValues[1])
        return target.takeIf { it.length >= 3 && !user.contains(reply.trim()) && !conditional.containsMatchIn(reply) }
    }

    fun patch(actor: String, signal: Signal, source: JSONObject): JSONObject {
        require(signal.kind == "decision")
        return JSONObject().put("title", signal.quote.trimEnd('。', '！', '!')).put("detail", signal.quote)
            .put("origin", "系统补记本人决定 · " + source.getString("chat") + " · " + source.getLong("at"))
            .put("assignee", actor).put("status", "open").put("evidence", signal.quote)
    }
}
