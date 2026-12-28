package com.ai.assistance.operit.core.chat

import com.ai.assistance.operit.api.chat.EnhancedAIService
import com.ai.assistance.operit.core.chat.hooks.PromptTurn
import com.ai.assistance.operit.core.chat.hooks.PromptTurnKind
import com.ai.assistance.operit.core.config.SummaryFidelityPrompts
import com.ai.assistance.operit.core.chronology.CalendarYears
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.data.model.FunctionType
import com.ai.assistance.operit.util.ChatMarkupRegex
import com.ai.assistance.operit.util.ChatUtils
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * 附加在原有压缩摘要后面的"窗口段落"。原摘要照旧生成；这里只额外记：
 * 每件事几点开始几点结束（没结束写悬着）、内容、值不值得回顾，以及 AI 聊天时自己记下的感受。
 * 已结束的事件保留精华；每段带 chat_id 与起止消息时间戳，可回原窗口读原文。
 */
internal object SegmentedSummary {
    const val HEADER = "【窗口段落】"
    const val END = "──段落完──"
    private const val KEEP_FULL = 12
    private val fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
    private val rangeHeader = Regex("""^§\s*起#(\d+)\s*止#(\d+)(?:\s+续接=(@?\d+))?\s*[｜|]\s*(.*)$""")
    // Some models append the continuation index after the event title instead of
    // between the message numbers and the separator.
    private val trailingContinuation = Regex("""\s+续接=(@?\d+)\s*$""")
    private val indexLine = Regex("""^索引：chat_id=(\S+)\s+from=(\d+)\s+to=(\d+)""")

    data class Parsed(val closed: List<String>, val open: List<String>)
    data class Feeling(val at: Long, val text: String)
    data class Index(val chatId: String, val from: Long, val to: Long)

    fun isOpen(block: String): Boolean {
        val state = block.lineSequence().first().removePrefix("§").trim().substringBefore('｜').substringBefore('|')
        return state.contains("悬着") && !state.contains("已结束")
    }

    fun index(block: String): Index? = block.lineSequence().firstNotNullOfOrNull { line ->
        indexLine.find(line.trim())?.let { match ->
            Index(match.groupValues[1], match.groupValues[2].toLong(), match.groupValues[3].toLong())
        }
    }

    fun time(ts: Long): String = fmt.format(Instant.ofEpochMilli(ts).atZone(ZoneId.systemDefault()))

    fun hasBlock(summary: String?): Boolean = summary?.contains(HEADER) == true && summary.contains(END)

    /** 去掉段落块，剩下的是原来那份摘要，交给原有压缩流程继承。 */
    fun stripBlock(summary: String): String {
        if (!hasBlock(summary)) return summary
        val start = summary.indexOf(HEADER)
        val end = summary.indexOf(END, start) + END.length
        return (summary.substring(0, start) + summary.substring(end)).trim()
    }

    fun parse(previous: String?): Parsed {
        if (previous.isNullOrBlank() || !hasBlock(previous)) return Parsed(emptyList(), emptyList())
        val body = previous.substringAfter(HEADER).substringBefore(END)
        val blocks = mutableListOf<String>()
        var current: StringBuilder? = null
        body.lines().forEach { line ->
            if (line.startsWith("§")) {
                current?.let { if (it.isNotBlank()) blocks += it.toString().trim() }
                current = StringBuilder()
            }
            current?.appendLine(line)
        }
        current?.let { if (it.isNotBlank()) blocks += it.toString().trim() }
        val (open, closed) = blocks.partition(::isOpen)
        return Parsed(closed, open)
    }

    /** 送给模型的正文：去掉设备快照、记忆标签和思考，工具记录只留开头，编号旁标时间。 */
    fun source(messages: List<ChatMessage>, userAddress: String = ""): String = buildString {
        messages.forEachIndexed { index, message ->
            val text = ChatUtils.removeThinkingContent(message.content)
                .replace(Regex("<memory>.*?</memory>", RegexOption.DOT_MATCHES_ALL), "")
                .replace(ChatMarkupRegex.attachmentTag, "")
                .replace(ChatMarkupRegex.toolOrToolResultBlock) { it.value.take(200) + "…" }
                .trim()
            if (text.isBlank()) return@forEachIndexed
            val who = if (message.sender == "summary") "旧摘要（原文待核对）" else SummaryAddress.speaker(message.sender, userAddress)
            append("#${index + 1} [${time(message.timestamp)}] $who：${text.take(4000)}\n\n")
        }
    }

    private fun prompt(open: List<String>, userAddress: String): String = """
        你在替这个窗口里的 AI 记分段笔记。${SummaryAddress.rule(userAddress)}这是软件内部步骤，不要继续聊天，不调用工具。
        把新消息按"一件事"切成段，每段格式严格如下（不加代码围栏，不写别的）：
        § 起#a 止#b｜已结束 或 悬着｜标题（20字内，直接说是什么事，比如"你和我文字做爱""改压缩方案"）
        起止时间由软件根据编号写入，不另填时间栏。正文中的具体公历日期要按原文写明年份，无法确认时在日期后标注“（年份待核对）”。
        内容：只写事件精华，发生了什么、结果或未决点，通常80字以内，近期具体事实可到160字。保留谁在何时做了什么、具体对象、数量、结果及明确纠正；吃过什么、何时吃完等已说清的事实不能只剩“聊吃饭”。不相干的生活事实单独成段，不埋进另一件事的经过。不要复述对话来回或写详细分析；其余细节按索引回原文。
        值不值得回顾：值得/一般/不必，加半句理由，总共不超过25字。
        规则：
        - #a #b 是消息编号，时间照编号旁边标的写。不相干的事不要硬凑一段，一段可以很短。
        - 是否结束以实际进展为准；暂停或换话题不等于解决，标题状态与时间栏必须一致。
        - 先逐项对照上次悬着的事件与本次原话，按人物、对象、时间、目标和实际结果认领，识别代词、改口和不同说法。例如“待取快递”与“刚从驿站把那个包裹拿回来了”是同件事。仅同主题、换话题、计划、假设、到期、无回复、对象不清均不能算解决。
        - 同一件事只输出一条最新进展，写 续接=@序号（如 § 起#0 止#3 续接=@1｜已结束｜取包裹），止指能证明结果的真实新消息。已解决的旧事不能另起一件让原事继续悬着。若同一条新消息还含其他独立事情，另外分段。
        - 不写我的感受，那一栏由软件填我自己记下的原话。
        - ${if (open.isEmpty()) "没有上次悬着的段。" else "下面是上次悬着的段。只有新消息推进了它，才更新该事件：起写 #0，止写本次消息编号，在止#b后标注对应的续接=@序号。没有进展就不要重复输出，软件会保留。只有原文确认解决或结束才改已结束；暂停不算结束。多个悬着事件分别续接，禁止合成一件。"}
        - 已结束的旧段落软件会保留，不要重复。
        ${open.mapIndexed { i, block -> "待核对 @${i + 1}\n$block" }.takeIf { it.isNotEmpty() }?.joinToString("\n\n", prefix = "上次悬着的段：\n") ?: ""}
    """.trimIndent() + "\n\n" + SummaryFidelityPrompts.ZH.trimIndent()

    suspend fun build(
        service: EnhancedAIService,
        chatId: String,
        messages: List<ChatMessage>,
        previous: String?,
        feelings: List<Feeling>,
        userAddress: String = ""
    ): String? {
        val parsed = parse(previous)
        val text = source(messages, userAddress)
        if (text.isBlank()) return null
        val output = service.callFunctionModel(
            FunctionType.SUMMARY,
            listOf(
                PromptTurn(kind = PromptTurnKind.SYSTEM, content = prompt(parsed.open, userAddress)),
                PromptTurn(kind = PromptTurnKind.USER, content = "新消息：\n$text")
            )
        )
        val raw = ChatUtils.removeThinkingContent(output).trim()
        // Two independent topics can start in one message. Track the selected
        // event by its prompt position, never by its timestamp alone.
        val continuations = mutableMapOf<Int, Int>()
        val fresh = segments(raw, chatId, messages, parsed.open, continuations)
        if (fresh.isEmpty()) return null
        // 未被新消息接上的未决事件仍未解决，不能因沉默自动结束。
        val updated = continuations.values.toSet()
        val carried = parsed.open.filterIndexed { i, _ -> i !in updated }
        val through = messages.maxOf { maxOf(it.timestamp, it.completedAt) }
        val withCurrentFeelings = withFeelings(fresh, feelings.filter { it.at <= through }).mapIndexed { i, block ->
            val old = continuations[i]?.let { parsed.open[it] }
            val previousFeeling = old?.lineSequence()?.firstOrNull { it.startsWith("我的感受：") }
            if (block.endsWith("我的感受：（我没记）") && previousFeeling != null)
                block.substringBeforeLast("我的感受：") + previousFeeling else block
        }
        return render(parsed.closed + carried, withCurrentFeelings)
    }

    /** 把模型写的"起#a 止#b"换成真正的时间戳索引。 */
    fun segments(text: String, chatId: String, messages: List<ChatMessage>, open: List<String>,
                 continuations: MutableMap<Int, Int> = mutableMapOf()): List<String> {
        val blocks = mutableListOf<String>()
        var current: StringBuilder? = null
        text.lines().forEach { raw ->
            val line = raw.trim()
            val match = rangeHeader.find(line)
            if (match != null) {
                current?.let { blocks += it.toString().trim() }
                val (a, b, continuation, rest) = match.destructured
                val trailing = trailingContinuation.find(rest)
                val continuationIndex = continuation.ifBlank { trailing?.groupValues?.get(1).orEmpty() }
                val cleanTitle = if (trailing != null) rest.removeRange(trailing.range).trim() else rest
                // A model may number the new evidence as the start even when it
                // explicitly selected the prior event. Keep the original locator.
                val previous = if (a == "0" || continuationIndex.isNotBlank()) {
                    val selected = when {
                        continuationIndex.startsWith("@") -> continuationIndex.drop(1).toIntOrNull()?.minus(1)
                        continuationIndex.isNotBlank() -> open.indices.singleOrNull { index(open[it])?.from == continuationIndex.toLongOrNull() }
                        else -> open.indices.singleOrNull()
                    }
                    require(selected != null && selected in open.indices && selected !in continuations.values) { "续接须唯一且不可重复" }
                    continuations[blocks.size] = selected
                    requireNotNull(index(open[selected])?.takeIf { it.chatId == chatId }) { "续接必须指向本窗口明确的悬着事件" }
                } else null
                val from = previous?.from ?: requireNotNull(messages.getOrNull(a.toInt() - 1)?.timestamp) { "事件起点编号越界" }
                val to = if (b == "0") requireNotNull(previous?.to) { "事件终点缺失" }
                    else requireNotNull(messages.getOrNull(b.toInt() - 1)?.timestamp) { "事件终点编号越界" }
                require(to >= from) { "事件终点早于起点" }
                if (previous != null) {
                    require(b != "0" && to >= previous.to) { "续接必须引用较新的实际进展" }
                }
                val title = "§ " + CalendarYears.generatedNarrative(cleanTitle)
                val until = if (isOpen(title)) " 开始，悬着未结束" else " 到 " + time(to)
                // Only the conversation interval comes from message ids. Narrated events
                // can refer to another year, and verbatim feelings are added separately.
                current = StringBuilder().appendLine(title).appendLine("索引：chat_id=$chatId from=$from to=$to")
                    .appendLine("时间：" + time(from) + until)
            } else if (current != null && line.isNotBlank() && !line.startsWith("索引：") && !line.startsWith("我的感受")
                && !line.startsWith("时间：") && !line.startsWith("时间:")) {
                current!!.appendLine(CalendarYears.generatedNarrative(line))
            }
        }
        current?.let { blocks += it.toString().trim() }
        return blocks
    }

    /** 感受只用我聊天时自己记下的原话，按时间归到对应的段；没记就空着。 */
    fun withFeelings(blocks: List<String>, feelings: List<Feeling>): List<String> {
        if (blocks.isEmpty()) return blocks
        val starts = blocks.map { b -> b.lines().firstNotNullOfOrNull { indexLine.find(it)?.groupValues?.get(2)?.toLongOrNull() } ?: 0L }
        val first = starts.first()
        val grouped = feelings.filter { it.at >= first }.groupBy { f -> starts.indexOfLast { it <= f.at }.coerceAtLeast(0) }
        return blocks.mapIndexed { i, b ->
            val mine = grouped[i].orEmpty()
            b + "\n我的感受：" + if (mine.isEmpty()) "（我没记）" else mine.joinToString(" / ") { "[${time(it.at)}] ${it.text}" }
        }
    }

    fun render(kept: List<String>, fresh: List<String>): String {
        // 数据库存全部事件精华；发送时另作投影，不能把旧事件从存档丢掉。
        val shown = (kept + fresh).distinct().sortedBy { index(it)?.from ?: 0L }.map(::compact)
        return buildString {
            appendLine("$HEADER 事件精华。group_chat events 检索本窗口或跨窗口事件；history 用 chat_id、after=from、end=to 读原文，长消息用 history_message 续读。")
            shown.forEach { appendLine(it).appendLine() }
            append(END)
        }.trim()
    }

    private fun excerpt(text: String, limit: Int): String {
        val marker = "…〔节选，完整记录可回查〕"
        val clean = text.removeSuffix(marker)
        if (clean.length <= limit) return text
        val prefix = clean.take(limit)
        val stop = prefix.indexOfLast { it in "。！？；" }
        return (if (stop >= limit / 2) prefix.take(stop + 1) else prefix) + marker
    }

    fun compact(block: String): String {
        val lines = block.lines()
        val first = lines.first()
        val open = isOpen(block)
        return lines.mapNotNull { line -> when {
            line.startsWith("§") -> line
            line.startsWith("索引：") -> line
            line.startsWith("时间：") -> if (!open && line.contains("悬着")) {
                // 已结束事件的终点取实际索引，避免旧模板残留的“悬着”自相矛盾。
                val end = lines.firstNotNullOfOrNull { indexLine.find(it)?.groupValues?.get(3)?.toLongOrNull() }
                if (end != null) "时间：${line.substringAfter("时间：").substringBefore(" 开始")} 至 ${time(end)}" else line
            } else line
            line.startsWith("内容：") -> "内容：" + excerpt(line.substringAfter("内容："), 160)
            line.startsWith("值不值得回顾：") -> "值不值得回顾：" + excerpt(line.substringAfter("值不值得回顾："), 30)
            line.startsWith("我的感受：") -> "我的感受：" + excerpt(line.substringAfter("我的感受："), 80)
            else -> null
        } }.joinToString("\n")
    }

    /** 只收短实际模型输入，不修改数据库摘要或原聊天。 */
    fun forPrompt(summary: String, budget: Int = SummaryPromptBudget.MAX_CHARS, query: String = ""): String {
        if (!hasBlock(summary)) return SummaryPromptBudget.project(summary, budget)
        val parsed = parse(summary)
        val all = (parsed.closed + parsed.open).sortedBy { block ->
            index(block)?.to ?: 0L
        }
        val recent = all.takeLast(KEEP_FULL).toSet()
        val oldHeader = summary.substringAfter(HEADER).substringBefore('\n')
        val total = Regex("存档事件共(\\d+)件").find(oldHeader)?.groupValues?.get(1)?.toInt() ?: all.size
        fun display(blocks: List<String>) = render(emptyList(), blocks).replaceFirst(HEADER,
            "$HEADER 存档事件共${total}件，本次显示${blocks.size}件；其余用 group_chat events 查询，status=悬着 可查未决事项。未显示不代表已结束。")
        // Recent activity gets detail first (including old events that were just continued).
        // Unresolved events cannot bypass the total budget and grow every request forever.
        val terms = com.ai.assistance.operit.data.repository.ChineseRecall.terms(query,
            query.split(Regex("[\\s，。！？、]+")))
        val relevant = com.ai.assistance.operit.data.repository.ChineseRecall.rank(
            all.mapIndexed { i, block -> com.ai.assistance.operit.data.repository.ChineseRecall.Document(
                i.toLong(), block.lineSequence().first(), block.lineSequence().filter { it.startsWith("内容：") }.joinToString("\n")) }, terms
        ).take(2).map { all[it.id.toInt()] }
        val eventBudget = minOf(SummaryPromptBudget.EVENT_CHARS, budget - 514)
        val prioritized = (relevant + all.takeLast(4).asReversed() + parsed.open.sortedByDescending { index(it)?.to ?: 0L } +
            all.filter { it in recent }.asReversed()).distinct()
        val selected = mutableListOf<String>()
        val abbreviated = mutableListOf<String>()
        for (block in prioritized) {
            val candidate = compact(block)
            if (display(selected + candidate).length <= eventBudget - minOf(600, eventBudget / 5)) selected += candidate
            else abbreviated += block
        }
        for (block in abbreviated) {
            // Keep complete identifiers; never cut an index into an unusable tool argument.
            val directoryEntry = brief(block).joinToString("\n")
            if (display(selected + directoryEntry).length <= eventBudget) selected += directoryEntry
        }
        val replacement = display(selected)
        val body = SummaryPromptBudget.project(stripBlock(summary), budget - replacement.length - 2)
        return if (body.isBlank()) replacement else "$body\n\n$replacement"
    }

    fun promptTurns(turns: List<PromptTurn>): List<PromptTurn> {
        val query = turns.lastOrNull { it.kind == PromptTurnKind.USER }?.content.orEmpty()
            .replace(Regex("<operit_request_context>.*?</operit_request_context>", RegexOption.DOT_MATCHES_ALL), "")
            .replace(ChatMarkupRegex.attachmentTag, "").take(2000)
        return turns.map { turn ->
        if (turn.kind == PromptTurnKind.SUMMARY) {
            val content = turn.content.removePrefix(SummaryFidelityPrompts.READING_BOUNDARY).trimStart()
            val budget = if (turn.metadata[SavedHistoryBudget.ORDINARY] == true) 1480 else SummaryPromptBudget.MAX_CHARS
            turn.copy(content = SummaryFidelityPrompts.forReading(forPrompt(content,
                budget - SummaryFidelityPrompts.READING_BOUNDARY.length - 1, query)))
        } else turn
        }
    }

    private fun brief(block: String) = block.lines().filter { it.startsWith("§") || it.startsWith("时间：") || it.startsWith("索引：") }

    /** 给其他窗口做目录：每段一行。 */
    fun directory(summary: String): List<String> {
        val p = parse(summary)
        return (p.closed + p.open).map { brief(it).joinToString(" ") }
    }
}
