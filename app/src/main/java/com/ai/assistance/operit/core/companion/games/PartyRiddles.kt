package com.ai.assistance.operit.core.companion.games

import org.json.JSONArray
import org.json.JSONObject

/** The host judges natural-language guesses. No third-party model gets the answer. */
internal object PartyRiddle : PartyGame {
    private val soups = listOf(
        "小乐收到一封已经撕开的信，没有读一个字就立刻订了回家的车票。她高兴极了。" to
            "父亲手术后手指一直不灵活。他答应第一次能亲手撕开信封时，就把那个空信封寄给女儿。她要回家庆祝。",
        "店主每天准时把店门口的钟拨慢十分钟。今天钟分秒不差，常客却转身走了。" to
            "店在码头，钟面朝着过河的乘客。店主和熟客约好，慢十分钟代表最后一锅面还能赶上返航，准点代表今天的面已售空。",
        "小满每晚把一张车票贴在窗户上。列车停运那天，她贴了两张。" to
            "她用废车票遮住对面车站广告屏照进卧室的光。停运通知把黑底屏换成了白底，平常一张车票的厚度不够遮光。",
        "一场雨过后，摄影师把相机留下，抱着一把空椅子跑出了门，成功拍到了想要的照片。" to
            "他已在屋里架好相机并启动间隔拍摄。窗外水洼能倒映彩虹，他想拍自己坐在彩虹上的倒影，缺的正是椅子。",
        "奶奶把织了一整个冬天的围巾拆了，孙子却说这是一场完美的演出。" to
            "孙子在拍定格动画，逐帧拍下了拆线的过程。倒放照片，毛线就会自己织成围巾。奶奶知道拍摄计划。"
    )
    private val people = listOf("李白", "苏轼", "屈原", "张衡", "李清照", "杜甫", "鲁班", "蔡伦")
    private val objects = listOf("风筝", "温度计", "手电筒", "拉链", "收音机", "雨伞", "指南针", "水壶")
    private val words = listOf("晚霞", "口袋", "纸船", "闹钟", "月饼", "落叶", "蒲公英", "回声", "泡泡", "脚印")

    override fun start(s: JSONObject) {
        s.put("phase", "set").put("count", 0).put("notes", JSONArray())
    }

    private fun draw(kind: String): Pair<String, String> = when (kind) {
        "soup" -> soups.random()
        "who" -> "猜一位古人" to people.random()
        "words" -> "猜生活中的词语" to words.random()
        "questions" -> "猜一样常见物品" to objects.random()
        else -> error("未知题型")
    }

    override fun move(s: JSONObject, seat: Int, action: String): String {
        val host = s.firstSeat
        val notes = s.getJSONArray("notes")
        when (s.getString("phase")) {
            "set" -> {
                val (prompt, secret) = if (action == "抽题") draw(s.kind) else {
                    val parts = action.partyAnswer("自拟", 790).split('|', '｜', limit = 2).map(String::trim)
                    require(parts.size == 2 && parts[0].length in 1..300 && parts[1].isNotEmpty()) {
                        "请按「自拟 题面｜答案」出题"
                    }
                    parts[0] to parts[1]
                }
                s.put("prompt", prompt).put("secret", secret)
                if (s.kind == "words") s.put("phase", "hint") else s.put("phase", "ask").passTurn()
                return "已出题 · $prompt"
            }
            "hint" -> {
                val hint = action.partyAnswer("提示")
                require(!hint.contains(s.getString("secret"), ignoreCase = true)) { "提示中不能有答案" }
                notes.put("提示 · $hint")
                if (notes.length() > 5) notes.remove(0)
                s.put("phase", "ask").passTurn()
                return notes.getString(notes.length() - 1)
            }
            "ask" -> {
                val isGuess = action.startsWith("猜")
                require(isGuess || s.kind != "words") { "请用「猜 词语」提交猜测" }
                val body = action.partyAnswer(if (isGuess) "猜" else "问", 400)
                val count = s.getInt("count") + 1
                s.put("count", count)
                val line = (if (isGuess) "猜 · " else "问 · ") + body
                notes.put(line)
                if (notes.length() > 5) notes.remove(0)
                if (isGuess && body.equals(s.getString("secret"), ignoreCase = true)) {
                    s.put("winner", seat)
                    return "$line，猜中！"
                }
                s.put("phase", if (isGuess) "judge" else "reply").passTurn()
                return line
            }
            "judge", "reply" -> {
                val judge = s.getString("phase") == "judge"
                require(action in replies(judge)) { "请根据底牌选择回答" }
                val solved = action == "猜对了"
                val limit = limit(s.kind)
                if (solved || limit != null && s.getInt("count") >= limit) {
                    s.put("winner", if (solved) 1 - host else host)
                    return "$action · 答案已揭晓"
                }
                val i = notes.length() - 1
                notes.put(i, notes.getString(i) + " → " + action)
                if (s.kind == "words") s.put("phase", "hint") else s.put("phase", "ask").passTurn()
                return action
            }
            else -> error("未知答题进度")
        }
    }

    private fun replies(judge: Boolean) =
        if (judge) listOf("猜对了", "还不对") else listOf("是", "否", "无关", "部分正确", "换个问法")
    private fun limit(kind: String): Int? = when (kind) {
        "questions" -> 20
        "words" -> 8
        else -> null
    }

    override fun show(s: JSONObject, seat: Int): JSONObject {
        val host = seat == s.firstSeat
        val phase = s.getString("phase")
        val lead = if (host) "你出题" else "你猜题"
        if (phase == "set") return partyView(lead, if (host)
            "可抽题或输入「自拟 题面｜答案」。分隔符后的内容只有你能看到，终局才揭晓。"
            else "等待对方出题。", "抽题")
        val cap = limit(s.kind)
        val text = buildString {
            append(lead).append(" · 已问 ").append(s.getInt("count"))
            if (cap != null) append(" / ").append(cap).append(" 次，猜答案也计一次")
            append("\n").append(s.getString("prompt"))
            if (host || s.has("winner")) append("\n").append(if (s.has("winner")) "揭晓" else "仅你可见的答案")
                .append(" · ").append(s.getString("secret"))
            val notes = s.getJSONArray("notes")
            for (i in maxOf(0, notes.length() - 5) until notes.length()) append("\n").append(notes.getString(i))
        }
        val guide = when {
            phase == "hint" -> "出题方输入「提示 一句描述」，不能直接说出答案。"
            phase == "ask" && s.kind == "words" -> "猜题方输入「猜 词语」。"
            phase == "ask" -> "猜题方输入「问 一个能回答是或否的问题」或「猜 完整答案」。"
            phase == "reply" -> "请出题方根据答案如实回答，不泄露谜底。"
            else -> "请出题方判断对方的猜测是否答中要点。"
        }
        val moves = if (phase == "reply" || phase == "judge") replies(phase == "judge") else emptyList()
        return partyView(text, guide, *moves.toTypedArray())
    }
}

internal object PartyBulls : PartyGame {
    override fun start(s: JSONObject) {
        s.put("codes", JSONArray(listOf("", ""))).put("history", JSONArray())
    }

    override fun move(s: JSONObject, seat: Int, action: String): String {
        require(Regex("[0-9]{4}").matches(action) && action.toSet().size == 4) { "输入四位互不相同的数字，可用 0 开头" }
        val codes = s.getJSONArray("codes")
        if (codes.getString(seat).isEmpty()) {
            codes.put(seat, action)
            s.passTurn()
            return "已封存自己的四位数"
        }
        val secret = codes.getString(1 - seat)
        val a = action.indices.count { action[it] == secret[it] }
        val b = action.count { it in secret } - a
        val line = "$action · ${a}A${b}B"
        val log = s.getJSONArray("history").put(line)
        // Earlier turns live in the shared ledger. Drop pairs to maintain seat parity.
        if (log.length() > 12) repeat(2) { log.remove(0) }
        if (a == 4) s.put("winner", seat) else s.passTurn()
        return line
    }

    override fun show(s: JSONObject, seat: Int): JSONObject {
        val codes = s.getJSONArray("codes")
        val own = codes.getString(seat)
        val setting = own.isEmpty() || codes.getString(1 - seat).isEmpty()
        val history = s.getJSONArray("history").partyRows()
        val text = buildString {
            if (own.isNotEmpty()) append("你的数 · $own")
            if (s.has("winner")) append("\n对方的数 · ").append(codes.getString(1 - seat))
            if (setting) append(if (own.isEmpty()) "请先设定你的秘密数字" else "，等待另一方设定")
            for (i in maxOf(0, history.size - 12) until history.size) {
                append(if (i % 2 == (seat xor s.firstSeat)) "\n你猜 " else "\n对方猜 ").append(history[i])
            }
        }
        return partyView(text, "输入四位不重复数字。第一轮各自设数，此后轮流猜对方的数。A 为数字和位置都对，B 为数字对但位置错，先 4A 胜。")
    }
}

internal object PartyIdiom : PartyGame {
    override fun start(s: JSONObject) { s.put("chain", JSONArray()) }

    override fun move(s: JSONObject, seat: Int, action: String): String {
        val chain = s.getJSONArray("chain")
        val n = chain.length()
        if (action == "请换一个") {
            require(n > 0) { "还没有词可质疑" }
            val old = chain.remove(n - 1)
            s.passTurn()
            return "提出异议，请替换「$old」"
        }
        require(action.length == 4 && action.all { it in '一'..'鿿' }) { "请输入四个汉字" }
        require(n == 0 || chain.getString(n - 1).last() == action.first()) { "首字须与上一个成语尾字相同" }
        require(action !in chain.partyRows()) { "这个词已经用过了" }
        chain.put(action)
        s.passTurn()
        return action
    }

    override fun show(s: JSONObject, seat: Int): JSONObject {
        val chain = s.getJSONArray("chain").partyRows()
        val view = partyView("已接 ${chain.size} 个 · " + chain.takeLast(6).joinToString(" → "),
            "输入四字成语，首尾同字，不能重复。双方判断是否为成语，可提出异议，接不上可认输。")
        if (chain.isNotEmpty()) view.getJSONArray("moves").put("请换一个")
        return view
    }
}
