package com.ai.assistance.operit.core.companion.games

import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/** Pure transitions on copies. A delayed model response cannot mutate a saved
 * position. Each event keeps an exact snapshot, including the original deal. */
internal object GameRound {
    val sections = linkedMapOf(
        "棋类" to linkedMapOf("gomoku" to "五子棋", "xiangqi" to "中国象棋", "go" to "九路围棋",
            "halma" to "跳棋", "chess" to "国际象棋", "jungle" to "斗兽棋", "reversi" to "黑白棋"),
        "牌类" to linkedMapOf("mahjong" to "双人麻将", "runfast" to "跑得快", "landlord" to "双人斗地主",
            "oldmaid" to "抽乌龟", "climb" to "争上游", "bluff" to "吹牛扑克"),
        "推理" to linkedMapOf("soup" to "海龟汤", "bulls" to "猜数字", "who" to "猜人物", "questions" to "二十问", "mystery" to "双人剧本杀"),
        "休闲" to linkedMapOf("flight" to "飞行棋", "dots" to "点格棋", "tictactoe" to "井字棋", "match" to "翻牌配对", "idiom" to "成语接龙", "words" to "猜词"),
        "互动" to linkedMapOf("truth" to "真心话大冒险", "sync" to "默契挑战", "draw" to "你画我猜", "know" to "谁更了解对方"),
        "合作" to linkedMapOf("escape" to "双人密室逃脱", "adventure" to "文字冒险", "case" to "共同破案")
    )
    val catalog = sections.values.flatMap { it.entries }.associate { it.toPair() }
    private fun rules(kind: String): GameRules = when (kind) {
        in sections.getValue("棋类") -> BoardRules
        in sections.getValue("牌类") -> CardRules
        else -> PartyRules
    }
    fun empty(minutes: Int = 3) = JSONObject().put("id","").put("title","").put("kind","")
        .put("revision",0L).put("status","idle").put("minutes",minutes).put("creator",-1).put("result","")
        .put("step",0).put("undoBy",-1).put("drawBy",-1).put("at",0L).put("pending","").put("due",0L)
    fun turn(s: JSONObject) = s.optJSONObject("position")?.optInt("turn",-1) ?: -1

    /** Ordinary tool receipts can be read from either side of the chat.
     * A model-only projection must never escape through a visible tool call. */
    fun publicView(s: JSONObject): JSONObject {
        if (s.getString("kind") in sections.getValue("棋类")) return view(s,1,JSONArray())
        val visible = JSONObject().put("turn",turn(s))
        for (key in listOf("id","kind","title","revision","creator","status","step","minutes","result","undoBy","drawBy"))
            visible.put(key,s.get(key))
        return visible.put("guide","主聊天只展示公开进度。暗牌、谜底和各自的操作请在局内查看。")
    }

    fun view(s: JSONObject, seat: Int, events: JSONArray): JSONObject {
        require(seat in 0..1)
        val view = JSONObject()
        for (key in listOf("id","title","kind","revision","status","minutes","creator","result","step","undoBy","drawBy","at"))
            view.put(key,s.get(key))
        val pos = s.optJSONObject("position")
        val scene = if (pos == null) JSONObject().put("text","").put("guide","")
            else rules(s.getString("kind")).view(pos,seat)
        val active = s.getString("status") == "playing" && s.getInt("undoBy") < 0 && s.getInt("drawBy") < 0
        return view.put("turn", turn(s)).put("scene",scene).put("events",events).put("busy",false)
            .put("first",s.optInt("first",-1)).put("canAct",active && turn(s) == seat && scene.optBoolean("canAct",true))
            .put("canUndo",active && s.has("lastMove") && s.getString("kind") in sections.getValue("棋类"))
            .put("error","")
    }

    fun due(s: JSONObject, now: Long): String {
        val trigger = s.getString("pending")
        if (trigger.isNotEmpty()) return trigger
        if (s.getString("status") != "playing" || now < s.getLong("due")) return ""
        if (s.getInt("undoBy") >= 0 || s.getInt("drawBy") >= 0) return ""
        return if (turn(s) == 1) "turn" else "idle"
    }

    fun transition(old: JSONObject, actor: Int, action: String, value: String, say: String,
                   minutes: Int?, now: Long, previous: (Long) -> JSONObject): JSONObject {
        require(actor in 0..1 && say.length <= 1200 && value.length <= 1200) { "每次输入限 1200 字" }
        val rev = old.getLong("revision") + 1
        val oldStatus = old.getString("status")
        val statusActive = oldStatus == "playing"
        var s = JSONObject(old.toString())
        val msg = mutableListOf<String>()
        val other = 1 - actor
        var privateMove: String? = null
        val request = old.getInt("undoBy") >= 0 || old.getInt("drawBy") >= 0
        fun finish(winner: Int, reason: String) {
            val outcome = when(winner) {
                -1 -> "和局"
                0 -> "用户胜"
                1 -> "助手胜"
                2 -> "共同获胜"
                3 -> "挑战结束，未通过"
                else -> error("未知结果")
            }
            val text = listOf(reason,outcome).filter(String::isNotEmpty).joinToString(" · ")
            s.put("status","ended").put("result",text).put("drawBy",-1).put("undoBy",-1)
            msg.add(text)
        }
        fun waiting() = require(oldStatus == "invited" && old.getInt("creator") != actor) { "没有给你的待确认邀请" }
        fun playing() = require(statusActive) { "本局未进行，先确认邀请或继续游戏" }
        when (action) {
            "invite","again" -> {
                require(oldStatus in setOf("idle","ended")) { "已有对局，请先处理当前邀请或结束对局" }
                val again = action == "again"
                if (again) require(oldStatus == "ended" && old.has("position")) { "还没有可重开的对局" }
                val kind = if (again) old.getString("kind") else value.substringBefore(':')
                val first = if (again) 1 - old.getInt("first") else value.substringAfter(':',"0").toIntOrNull()
                require(first != null && first in 0..1 && kind in catalog) { "请从游戏屋选玩法和先手" }
                s = empty(old.getInt("minutes")).put("id",UUID.randomUUID().toString()).put("creator",actor)
                    .put("kind",kind).put("title",catalog.getValue(kind)).put("status","invited").put("first",first)
                msg.add((if (again) "再来一局" else "邀请") + " · " + catalog.getValue(kind) +
                    if (first == 0) "，用户先手" else "，助手先手")
            }
            "accept" -> {
                waiting()
                val kind = s.getString("kind")
                s.put("position", rules(kind).create(kind, s.getInt("first"))).put("status","playing")
                msg.add("接受邀请，开始游戏")
                val position = s.getJSONObject("position")
                if (position.has("winner")) finish(position.getInt("winner"),"")
            }
            "cancel","decline" -> {
                if (action == "cancel") require(oldStatus == "invited" && old.getInt("creator") == actor) { "仅邀请人可以撤回" }
                else waiting()
                val result = if (action == "cancel") "已撤回邀请" else "未接受邀请"
                s.put("status","ended").put("result",result)
                msg.add(result)
            }
            "dismiss" -> {
                require(oldStatus == "ended") { "对局尚未结束" }
                s = empty(old.getInt("minutes"))
            }
            "move" -> {
                playing()
                require(!request && turn(s) == actor) { "请先处理提议或等待己方回合" }
                val pos = s.getJSONObject("position")
                val rule = rules(s.getString("kind"))
                rule.play(pos,actor,value)
                privateMove = value
                msg.add(rule.describe(old.getJSONObject("position"),actor,value,pos))
                s.put("step",s.getInt("step")+1).put("lastMove",rev)
                if (pos.has("winner")) finish(pos.getInt("winner"),"")
            }
            "say" -> {
                require(oldStatus in setOf("paused","playing") && value.isNotBlank()) { "当前不能发送空消息" }
                msg.add(value)
            }
            "pause" -> { playing(); s.put("status","paused"); msg.add("暂停游戏") }
            "resume" -> { require(oldStatus == "paused") { "当前没有暂停" }; s.put("status","playing"); msg.add("继续游戏") }
            "resign" -> { require(statusActive || oldStatus == "paused") { "未开局" }; finish(other,"投降") }
            "undo","draw" -> {
                playing()
                require(!request) { "已有提议待答复" }
                if (action == "undo") {
                    // A face-down card or a puzzle answer cannot be unseen.
                    require(s.has("lastMove") && s.getString("kind") in sections.getValue("棋类")) { "仅棋类落子后可以申请悔棋" }
                    s.put("undoBy",actor); msg.add("申请撤回最近一步")
                } else { s.put("drawBy",actor); msg.add("提议和局") }
            }
            "approve","reject" -> {
                playing()
                require(s.getInt("undoBy") == other) { "对方尚未申请悔棋" }
                if (action == "approve") {
                    val before = previous(s.getLong("lastMove")-1L)
                    require(before.getString("id") == s.getString("id"))
                    s.put("position",before.getJSONObject("position")).put("step",before.getInt("step"))
                    s.put("lastMove",before.opt("lastMove")); msg.add("同意悔棋，已回到上一步")
                } else msg.add("拒绝悔棋")
                s.put("undoBy",-1)
            }
            "agreeDraw","denyDraw" -> {
                playing()
                require(s.getInt("drawBy") == other) { "对方尚未提议和局" }
                s.put("drawBy",-1)
                if (action == "agreeDraw") finish(-1,"同意求和") else msg.add("继续对局")
            }
            "minutes" -> require(minutes != null) { "请填写分钟数" }
            "none" -> require(actor == 1) { "无效操作" }
            else -> error("未知游戏操作")
        }
        if (say.isNotBlank()) msg.add(say)
        if (minutes != null) {
            require(minutes in 1..180) { "等待时间为 1 至 180 分钟" }
            s.put("minutes",minutes); msg.add("主动搭话间隔调为 $minutes 分钟")
        }
        val status = s.getString("status")
        val pending = when {
            action == "minutes" && actor == 0 -> old.getString("pending")
            status == "invited" && s.getInt("creator") == 0 -> "invite"
            status == "ended" && oldStatus != "ended" && s.has("position") && actor == 0 -> "result"
            status != "playing" -> ""
            s.getInt("undoBy") == 0 || s.getInt("drawBy") == 0 -> "undo"
            s.getInt("undoBy") == 1 || s.getInt("drawBy") == 1 -> ""
            actor == 0 && action == "say" -> "say"
            turn(s) == 1 && action !in setOf("none","minutes") -> "turn"
            else -> ""
        }
        s.put("at",now).put("revision",rev).put("pending",pending)
            .put("due",now + s.getInt("minutes") * 60_000L)
        val event = JSONObject().put("seq",rev).put("actor",actor).put("type",action).put("step",s.getInt("step"))
            .put("at",now).put("text",msg.joinToString("\n")).put("command",privateMove)
        return JSONObject().put("state",s).put("event",event)
    }
}
