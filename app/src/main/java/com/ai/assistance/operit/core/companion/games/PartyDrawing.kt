package com.ai.assistance.operit.core.companion.games

import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.roundToInt

/** One drawing submission, regardless of stroke count. The canvas sends a full raster.
 * The assistant draws the same 20×20 surface with one command of polylines. */
internal object PartyDrawing : PartyGame {
    private val subjects = listOf("雨伞", "帆船", "小猫", "台灯", "蛋糕", "蜗牛", "太阳", "蘑菇", "樱桃",
        "蝴蝶", "风筝", "雪人", "自行车", "眼镜", "仙人掌", "西瓜", "气球", "房子", "冰淇淋", "杯子")
    private const val SIDE = 20
    private val blank = "0".repeat(SIDE * SIDE)
    private const val CHANCES = 5
    private val coordinate = Regex("[A-Ta-t]([1-9]|1[0-9]|20)")

    override fun start(s: JSONObject) {
        s.put("secret", subjects.random()).put("ink", blank).put("count", 0)
    }

    private fun draw(canvas: CharArray, stroke: String) {
        var previous: Pair<Int, Int>? = null
        for (point in stroke.split('-')) {
            require(coordinate.matches(point)) { "画板坐标为 A1 至 T20，点用短横线连接，折线之间用空格" }
            val x = point.first().uppercaseChar() - 'A'
            val y = point.drop(1).toInt() - 1
            val from = previous
            canvas[x + y * SIDE] = '1'
            if (from != null) {
                val dx = x - from.first
                val dy = y - from.second
                val steps = maxOf(abs(dx), abs(dy))
                for (i in 1 until steps) {
                    val px = from.first + (dx.toDouble() * i / steps).roundToInt()
                    val py = from.second + (dy.toDouble() * i / steps).roundToInt()
                    canvas[px + py * SIDE] = '1'
                }
            }
            previous = x to y
        }
    }

    override fun move(s: JSONObject, seat: Int, action: String): String {
        val count = s.getInt("count")
        if (seat == s.firstSeat) {
            if (action == "猜对了") {
                require(count > 0) { "请对方先猜一次" }
                s.put("winner", 2)
                return "认可对方的回答，画的是「${s.getString("secret")}」！"
            }
            val overwrite = action.startsWith("重画")
            val raw = action.partyAnswer(if (overwrite) "重画" else "画", 780)
            val ink = if (raw.length == SIDE * SIDE && raw.all { it == '0' || it == '1' }) raw else {
                val canvas = (if (overwrite) blank else s.getString("ink")).toCharArray()
                for (stroke in raw.split(Regex("[\\s,，]+"))) draw(canvas, stroke)
                String(canvas)
            }
            require(ink != blank) { "画好后再提交" }
            s.put("ink", ink).passTurn()
            return if (count == 0) "画好了，请猜" else "补画好了，请再猜一次"
        }
        val guess = action.partyAnswer("猜", 60)
        s.put("count", count + 1)
        if (guess == s.getString("secret")) s.put("winner", 2)
        else if (count + 1 >= CHANCES) s.put("winner", 3)
        else s.passTurn()
        return if (s.has("winner")) "猜「$guess」，揭晓「${s.getString("secret")}」" else "猜「$guess」"
    }

    override fun show(s: JSONObject, seat: Int): JSONObject {
        val painter = seat == s.firstSeat
        val ink = s.getString("ink")
        val count = s.getInt("count")
        val text = buildString {
            append(if (painter) "你作画" else "你猜图").append(" · 已猜 $count / $CHANCES 次")
            if (painter || s.has("winner")) append("\n题目 · ").append(s.getString("secret"))
            // A line-oriented view lets the text model see the shape, not just a 400-digit number.
            if (seat == 1 && ink != blank) {
                append("\n当前画板（# 为墨）")
                for (line in ink.chunked(SIDE)) append("\n").append(line.replace('1', '#').replace('0', '.'))
            }
        }
        val guide = when {
            !painter -> "输入「猜 词语」，共有五次机会。"
            seat == 0 -> "画好一次提交，不能写答案。对方猜完可以补画，意思对也可点「猜对了」。"
            else -> "以 move 一次画完整幅，value 例如「画 C8-J2-Q8 C8-C17-Q17-Q8」。A1 左上，T20 右下，短横线连接折线，空格提笔。画为叠加，重画为清空重绘。不要写字。可用「猜对了」认可近义回答。"
        }
        val result = partyView(text, guide).put("ink", ink)
            .put("paint", painter && s.getInt("turn") == seat && !s.has("winner"))
        if (painter && count > 0) result.getJSONArray("moves").put("猜对了")
        return result
    }
}
