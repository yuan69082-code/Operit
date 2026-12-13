package com.ai.assistance.operit.core.companion.games

import org.json.JSONArray
import org.json.JSONObject

/** Open-ended prompts remain between the two participants. A refusal is a normal move. */
internal object PartyTruth : PartyGame {
    private val prompts = mapOf(
        "真心话" to listOf("最近最想让我问你的一件事是什么？", "你什么时候发现自己猜错了我的想法？",
            "哪句话让你记了很久？", "有没有一个忍着没笑的瞬间？", "想和我养一只什么样的宠物？",
            "哪一次你明明想赢却让我了？", "你想给我们哪一天加一个书签？"),
        "大冒险" to listOf("用四句押韵的话介绍对方。", "用天气预报告诉我你现在的心情。", "假装刚学会人话的猫，跟我打个招呼。",
            "用五个表情讲一个小故事。", "给我们的游戏屋起一个店名，再吆喝两句。", "写一首不带月字的赏月小诗。")
    )

    override fun start(s: JSONObject) { s.put("phase", "pick").put("round", 1) }

    override fun move(s: JSONObject, seat: Int, action: String): String {
        val phase = s.getString("phase")
        if (phase == "pick") {
            require(action in prompts) { "请选择真心话或大冒险" }
            s.put("choice", action).put("phase", "question").passTurn()
            return "选择了$action"
        }
        if (phase == "question") {
            val prompt = if (action == "抽题") prompts.getValue(s.getString("choice")).random()
                else action.partyAnswer("出题")
            s.put("task", prompt).put("phase", "answer").passTurn()
            return prompt
        }
        val response = if (action == "跳过") "跳过" else action.partyAnswer("回应", 650)
        val round = s.getInt("round")
        if (round == 6) s.put("winner", 2)
        else s.put("phase", "pick").put("round", round + 1).passTurn()
        return response
    }

    override fun show(s: JSONObject, seat: Int): JSONObject {
        val round = "第 ${s.getInt("round")} / 6 轮 · 每人轮流接受 3 个挑战"
        return when (s.getString("phase")) {
            "pick" -> partyView(round, "选择挑战类型，请对方出题。", "真心话", "大冒险")
            "question" -> partyView(round + "\n" + s.getString("choice"), "输入「出题 内容」或抽题。", "抽题")
            else -> partyView(round + "\n" + s.getString("task"), "输入「回应 内容」或直接跳过该轮。", "跳过")
        }
    }
}

internal object PartyChoice : PartyGame {
    private val questions = listOf(
        "一起旅行时最想做什么？|沿海骑车|逛夜市|找旧书店|窝在旅馆",
        "闲下来的第一件事？|发呆|找人聊天|听歌|开一局游戏",
        "夜里最容易被哪种声音吸引？|雨点|风铃|海浪|猫叫",
        "哪样东西最想一直留着？|合影|手写便条|小礼物|车票",
        "遇到小误会更喜欢怎么和好？|先聊清楚|先抱一下|冷静一会儿|一起吃饭",
        "突然多出一天假会怎么过？|睡到自然醒|去野餐|看展|学件新东西",
        "如果能住进一处风景？|林间木屋|灯塔|山顶小镇|江边小院",
        "如果共同经营一家店？|花店|书店|咖啡馆|杂货铺",
        "想留住哪个时刻？|日出|正午|黄昏|深夜",
        "一封来信里最想看到什么？|趣事|想念|未来的计划|小秘密"
    )
    override fun start(s: JSONObject) {
        s.put("deck", JSONArray(questions.shuffled().take(6))).put("round", 0).put("score", JSONArray(listOf(0, 0)))
            .put("locked", "")
    }

    override fun move(s: JSONObject, seat: Int, action: String): String {
        val r = s.getInt("round")
        val fields = s.getJSONArray("deck").getString(r).split('|')
        require(action in fields.drop(1)) { "请选择题目中的一项" }
        val locked = s.getString("locked")
        if (locked.isEmpty()) {
            s.put("locked", action).passTurn()
            return "已封存选择"
        }
        val know = s.kind == "know"
        val hit = action == locked
        val score = s.getJSONArray("score")
        if (hit) score.put(seat, score.getInt(seat) + 1)
        s.put("locked", "")
        if (r == 5) {
            val winner = when {
                !know -> 2
                score.getInt(0) == score.getInt(1) -> -1
                score.getInt(0) > score.getInt(1) -> 0
                else -> 1
            }
            s.put("winner", winner)
        } else {
            // Whoever just guessed is the person to answer first next round.
            s.put("round", r + 1)
        }
        return "${fields.first()} 先选「$locked」，后选「$action」 · " + if (hit) "相同" else "不同"
    }

    override fun show(s: JSONObject, seat: Int): JSONObject {
        val r = s.getInt("round")
        val fields = s.getJSONArray("deck").getString(r).split('|')
        val score = s.getJSONArray("score")
        val know = s.kind == "know"
        val locked = s.getString("locked")
        val leader = s.firstSeat xor (r % 2)
        val tally = if (know) "猜中次数 · 你 ${score.getInt(seat)}，对方 ${score.getInt(1 - seat)}"
            else "默契 ${score.getInt(0) + score.getInt(1)} / 6"
        val guide = when {
            !know -> "各自选择最喜欢的选项，两人都选完才揭晓。"
            seat == leader -> "这一轮请选出自己的偏好，等对方猜。"
            else -> "猜对方会选哪一项。"
        }
        val mine = if (locked.isNotEmpty() && seat == leader) "\n你锁定了 $locked" else ""
        return partyView("$tally\n第 ${r + 1} 题 · ${fields.first()}$mine", guide, *fields.drop(1).toTypedArray())
    }
}
