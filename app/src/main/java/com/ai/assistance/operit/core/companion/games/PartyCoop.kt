package com.ai.assistance.operit.core.companion.games

import org.json.JSONArray
import org.json.JSONObject

/** Each lock can only be read using the other room's legend. Stage two needs both halves. */
internal object PartyEscape : PartyGame {
    private val symbols = listOf("船", "星", "雨", "灯", "叶", "花")
    override fun start(s: JSONObject) {
        val rooms = JSONArray()
        for (i in 0..1) rooms.put(JSONObject()
            .put("key", (0..9).shuffled().take(6).joinToString(""))
            .put("order", JSONArray(symbols.shuffled().take(4)))
            .put("signal", (1..9).shuffled().take(3).joinToString("")))
        s.put("rooms", rooms).put("stage", 1).put("tries", 6).put("opened", -1)
    }

    private fun key(room: JSONObject, other: JSONObject): String {
        val map = other.getString("key")
        return room.getJSONArray("order").partyRows().joinToString("") { map[symbols.indexOf(it)].toString() }
    }

    override fun move(s: JSONObject, seat: Int, action: String): String {
        val rooms = s.getJSONArray("rooms")
        val mine = rooms.getJSONObject(seat)
        val other = rooms.getJSONObject(1 - seat)
        val stage = s.getInt("stage")
        val target = if (stage == 1) key(mine, other) else {
            val a = mine.getString("signal")
            val b = other.getString("signal")
            a.indices.joinToString("") { ((a[it].digitToInt() + b[it].digitToInt()) % 10).toString() }
        }
        require(action.length == target.length && action.all { it in '0'..'9' }) {
            "请提交 ${target.length} 位数字。可先在对话里交换线索。"
        }
        if (action != target) {
            val left = s.getInt("tries") - 1
            s.put("tries", left)
            if (left == 0) s.put("winner", 3) else if (s.getInt("opened") < 0) s.passTurn()
            return "密码错误，剩余 $left 次"
        }
        if (stage == 2) {
            s.put("winner", 2)
            return "灯塔亮了，最后一班渡船掉头来接你们！"
        }
        if (s.getInt("opened") < 0) {
            s.put("opened", seat).passTurn()
            return "一道舱门开启，另一间还需要密码"
        }
        s.put("stage", 2).put("tries", 4).put("opened", -1).passTurn()
        return "舱门全部开启，你们各找到了半张信号纸"
    }

    override fun show(s: JSONObject, seat: Int): JSONObject {
        val room = s.getJSONArray("rooms").getJSONObject(seat)
        val place = if (seat == 0) "潮汐室" else "望远镜室"
        val title = "迷雾灯塔 · 你在$place · 还可错 ${s.getInt("tries")} 次"
        if (s.getInt("stage") == 2) return partyView(
            "$title\n第二关 · 你的半张信号纸写着 ${room.getString("signal")}。",
            "交换三位数，逐位相加只取个位。任意一人轮到时输入合成的三位数，点亮灯塔。")
        val key = room.getString("key")
        val card = symbols.mapIndexed { i, mark -> "$mark=${key[i]}" }.joinToString("  ")
        val lock = room.getJSONArray("order").partyRows().joinToString(" · ")
        val done = if (s.getInt("opened") == seat) "已开启" else "未开启"
        return partyView("$title\n第一关 · 渡船快开了！你门上的锁为 $lock（$done）\n墙上写着对方的对照表\n$card",
            "先聊天交换对照表，按自己门上的图案顺序输入四位数。你手里的表只能开对方的门，两边都打开才通过。")
    }
}

internal object PartyInvestigation : PartyGame {
    private data class Script(
        val story: String,
        val suspects: List<String>,
        val answer: String,
        val roles: List<String>,
        val clues: List<List<String>>,
        val ending: String
    )

    private val mystery = listOf(
        Script("《缺页的节目单》\n演出前，唯一的手写终曲从谱架上消失。请还原谁拿走了它。",
            listOf("领唱", "调音师", "服装师"), "服装师",
            listOf("你是编曲。你怕终曲太长曾想把它删掉，今晚却决定保留。", "你是舞台监督。你擅自换了节目顺序，想给演员一个惊喜。"),
            listOf(listOf("你 19:10 刚把终曲夹上谱架，19:13 回来看它已经不见了。", "领唱从 19:08 到 19:14 都与你在玻璃房里对口型。"),
                listOf("监控里三人都曾单独进场，领唱 19:06，调音师 19:16，服装师 19:12。", "谱架下有半张裁衣纸，标着给主唱改袖口的尺寸。")),
            "服装师在 19:12 收走散落的裁衣纸，顺手把终曲也夹进了纸袋。"),
        Script("《退回的蓝信封》\n开幕式上，本要寄出的蓝信封回到了展柜。谁把它放回去的？",
            listOf("策展人", "信差", "画师"), "信差",
            listOf("你是邮局学徒。你误写过收信地址，想查清是否是自己的错。", "你是看展的记者。你不想公开自己偷看信封的事。"),
            listOf(listOf("原地址今早已改正，蓝信封上有邮局收件章。", "收件章是 16:00 以后才盖的，展柜 16:15 锁死。"),
                listOf("画师和信差都去过展柜。策展人整天下乡。", "展柜录像里画师 15:58 离开，信差 16:11 离开。此后无人靠近。")),
            "信差认出这封信是展品，趁 16:11 离开前把它放回展柜。")
    )
    private val cases = listOf(
        Script("《深夜的提货单》\n有一件保温箱送错了仓库。两位调查员要找到箱子在哪。", listOf("东仓", "西仓", "北仓"), "西仓",
            listOf("你负责核对送货记录。", "你负责检查仓库。"),
            listOf(listOf("只有这批保温箱用黄色封条，本次一共送了三个仓库。", "装错的那只箱子最重，称重为 18 千克。"),
                listOf("东仓只有白色封条，北仓和西仓都有黄色封条。", "东仓和西仓分别收到了 18 千克的箱子，北仓最重只有 12 千克。")),
            "只有西仓同时收到黄色封条和重达 18 千克的箱子。"),
        Script("《月台上的空琴盒》\n谁把琴盒落在了车站？", listOf("园丁", "老师", "学生"), "老师",
            listOf("你找到了站台的刷卡记录。", "你在失物招领处接电话。"),
            listOf(listOf("失主乘坐的车只查到老师和学生两张票。", "园丁曾替人拎箱子，出站前已经还给对方。"),
                listOf("琴盒内衬有雨水痕迹，园丁和老师带了淋湿的东西来。", "学生的琴盒还在学校，没有带走。")),
            "淋湿的琴盒属于老师。园丁帮忙把琴盒送到了站台。")
    )

    private fun deck(s: JSONObject) = if (s.kind == "mystery") mystery else cases
    private fun script(s: JSONObject) = deck(s)[s.getInt("story")]
    override fun start(s: JSONObject) {
        s.put("story", deck(s).indices.random()).put("step", 0).put("votes", JSONArray(listOf("", "")))
    }

    override fun move(s: JSONObject, seat: Int, action: String): String {
        val step = s.getInt("step")
        val script = script(s)
        val result = when {
            step < 2 -> {
                require(action == "调查") { "请先调查自己的线索" }
                "已拿到第二条私人线索"
            }
            step < 4 -> "给出证词 · " + action.partyAnswer("证词", 350)
            else -> {
                require(action in script.suspects) { "请从候选中选出答案" }
                val votes = s.getJSONArray("votes").put(seat, action)
                if (step == 4) "已密封自己的推断"
                else {
                    val guesses = votes.partyRows()
                    s.put("winner", if (guesses.all { it == script.answer }) 2 else 3)
                    "两份推断 · " + guesses.joinToString("、") + "。真相 · " + script.ending
                }
            }
        }
        s.put("step", step + 1).passTurn()
        return result
    }

    override fun show(s: JSONObject, seat: Int): JSONObject {
        val step = s.getInt("step")
        val script = script(s)
        val mine = script.clues[seat]
        val text = buildString {
            append(script.story).append("\n候选 · ").append(script.suspects.joinToString("、"))
            append("\n仅你可见 · ").append(script.roles[seat]).append("\n").append(mine[0])
            if (step >= 2 || step == 1 && seat == s.firstSeat) append("\n").append(mine[1])
            val vote = s.getJSONArray("votes").getString(seat)
            if (vote.isNotEmpty()) append("\n你已提交 · $vote")
        }
        return when {
            step < 2 -> partyView(text, "点击调查获得另一条私有线索，随后双方可以交换信息。", "调查")
            step < 4 -> partyView(text, "扮演自己的角色，输入「证词 内容」。可在对话中多次追问。")
            else -> partyView(text, "双方分别选择答案，全部投完再揭晓。两人都正确即共同过关。", *script.suspects.toTypedArray())
        }
    }
}

/** The two explorers alternate choices. Only the visited path is exposed. */
internal object PartyAdventure : PartyGame {
    private data class Scene(val text: String, val choices: Map<String, String>)
    private val trail = mapOf(
        "start" to Scene("《雾岛电台》\n退潮后海面浮起一座小岛。你们听见电台里传来自己的求救声，时间却是明天。",
            mapOf("沿缆绳上岸" to "hut", "划向回声" to "buoy")),
        "hut" to Scene("窗台放着一盘旧磁带，屋后山谷里传来熟悉的交谈声。",
            mapOf("带走磁带" to "tape", "跟着人声" to "echo")),
        "buoy" to Scene("一只浮标正循环播放录音。浮标底下压着一张海图，上有三处红圈。",
            mapOf("记下坐标" to "map", "摘下浮标" to "fog")),
        "echo" to Scene("山谷尽头是座无人电台。麦克风亮着，播出的每一句话都和你们刚才说的一模一样。",
            mapOf("关掉话筒" to "quiet", "继续呼救" to "loop")),
        "tape" to Scene("磁带上写着「涨潮前倒放」。远方的海浪已漫过码头。",
            mapOf("倒放录音" to "map", "顺着放" to "loop")),
        "map" to Scene("三道闪光依次出现在远处的礁石上。海图描出一条安全通道。",
            mapOf("跟随闪光离岛" to "home", "逆着闪光寻找源头" to "echo")),
        "quiet" to Scene("话筒熄灭，雾散了。对岸的同伴挥手示意你们返回。你们从时间的缝隙里回了家。", emptyMap()),
        "home" to Scene("船刚离开，岛就沉回海里。电台里传来昨天的你们笑着说「收到，平安」。", emptyMap()),
        "loop" to Scene("再次睁眼，电台的日期跳到了明天。你们成了昨天那道求救声。", emptyMap()),
        "fog" to Scene("浮标沉默了，雾里失去了方向。等到天明，潮水已经吞没了小岛。", emptyMap())
    )

    override fun start(s: JSONObject) { s.put("scene", "start") }
    private fun scene(s: JSONObject) = trail.getValue(s.getString("scene"))
    override fun move(s: JSONObject, seat: Int, action: String): String {
        val next = requireNotNull(scene(s).choices[action]) { "选择当前场景中的一项" }
        s.put("scene", next).passTurn()
        if (scene(s).choices.isEmpty()) s.put("winner", if (next in setOf("home", "quiet")) 2 else 3)
        return action
    }

    override fun show(s: JSONObject, seat: Int) =
        partyView(scene(s).text, "轮流作决定，可在行动前商量。", *scene(s).choices.keys.toTypedArray())
}
