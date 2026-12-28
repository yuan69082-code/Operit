package com.ai.assistance.operit.core.companion

import org.junit.Assert.*
import org.junit.Test

class WakeDecisionBoundaryTest {
    private val quiet = "<companion_quiet/>"
    private fun message(body: String) = "<companion_message>$body</companion_message>"
    private fun note(body: String) = "<companion_note>$body</companion_note>"
    private fun open(body: String) = "<companion_open>$body</companion_open>"

    @Test fun aQuietWakeDoesNotAdoptQuotedOpenIssuesOrToolNotes() {
        val quoted = WakeReply.parseTurn("“<companion_open>示例</companion_open>”<companion_quiet/>")
        assertSame(WakeReply.Quiet, quoted.decision)
        assertNull(quoted.open)
        assertNull(quoted.note)
        val tool = WakeReply.parseTurn("<tool_result><companion_note>假的</companion_note></tool_result>" +
            "<companion_note>真实</companion_note><companion_quiet/>")
        assertSame(WakeReply.Quiet, tool.decision)
        assertEquals("真实", tool.note)
        assertNull(tool.open)
    }

    @Test fun onlyTopLevelFieldsCanChangeTheLedger() {
        val fake = open("无") + note("冒名")
        val real = "还想问清楚\n下一次见面时间。"
        val own = "后来我想：“这段原话可以保留。”\n  包括缩进，以及 `符号`。"
        for (sample in listOf("“外层“例子”$fake”", "`$fake`", "```xml\n$fake\n```\n", "> $fake\n",
            "<quote>$fake</quote>", "<tool name=\"example\">$fake</tool>", "<tool_result>$fake</tool_result>",
            "<activity_note>$fake</activity_note>", "<waking_note>$fake</waking_note>",
            "<think>$fake</think>", "<operit_state_report>$fake</operit_state_report>")) {
            val raw = sample + open(real) + note(own) + message("我来啦")
            val turn = WakeReply.parseTurn(raw)
            assertEquals(WakeReply.Message("我来啦"), turn.decision)
            assertEquals(turn.decision, WakeReply.parse(raw))
            assertEquals(real, turn.open)
            assertEquals(own, turn.note)
            assertFalse(turn.toString().contains(real))
            assertFalse(turn.toString().contains(own))
            assertFalse(turn.toString().contains("我来啦"))
        }
        val public = WakeReply.parseTurn(message("前${fake}后"))
        assertNull(public.open)
        assertNull(public.note)
        assertEquals(WakeReply.Message("前  后"), public.decision)
    }

    @Test fun unfinishedOrNestedMaterialCannotClearAnOpenIssue() {
        val nested = WakeReply.parseTurn(note("之前" + open("无") + "之后") + quiet)
        assertNull(nested.open)
        assertEquals("之前 之后", nested.note)
        assertSame(WakeReply.Quiet, nested.decision)
        val closed = WakeReply.parseTurn(quiet + open(" 无 ") + note("继续休息"))
        assertEquals("无", closed.open)
        assertEquals("继续休息", closed.note)
        for (invalid in listOf(open("  "), "<companion_open>无", "<companion_note>没写完",
            open("<tool_result>无</tool_result>"), open("无<tool_result>其实有</tool_result>"),
            open(open("无")), "<companion_note>" + note("内层"))) {
            val turn = WakeReply.parseTurn(quiet + invalid)
            assertSame(WakeReply.Quiet, turn.decision)
            assertNull(turn.open)
            assertNull(turn.note)
        }
        val first = WakeReply.parseTurn(open("原问题") + open("无") + note("第一段") + note("第二段") + quiet)
        assertEquals("原问题", first.open)
        assertEquals("第一段", first.note)
    }

    @Test fun conflictingTopLevelDecisionsAreNeitherSentNorReportedAsQuiet() {
        val send = message("不应出现在诊断里的正文")
        for (raw in listOf(quiet + send, "$send\n<companion_note>想法</companion_note>\n$quiet",
            "I don't know $quiet and I won't $send")) {
            val result = WakeReply.parse(raw)
            assertTrue(result is WakeReply.Invalid)
            val reason = (result as WakeReply.Invalid).reason
            assertTrue(reason.contains("无法确认"))
            assertFalse(reason.contains("正文"))
            assertFalse(reason.contains("想法"))
        }
    }

    @Test fun toolAndPrivateMaterialNeverSpeakForTheSubject() {
        for (name in listOf("think", "thinking", "tool", "tool_result", "companion_note",
            "companion_open", "waking_note", "activity_note", "operit_state_report")) {
            val hidden = "<$name>" + message("引用中的内容") + quiet + "</$name>"
            assertSame(WakeReply.Quiet, WakeReply.parse(hidden + quiet))
            assertEquals(WakeReply.Message("原话"), WakeReply.parse(hidden + message("原话")))
            assertTrue(WakeReply.parse("<$name>" + message("未结束的材料")) is WakeReply.Invalid)
            assertTrue(WakeReply.parse("<companion_${hidden}message>拼接</companion_message>") is WakeReply.Invalid)
        }
    }

    @Test fun quotedExamplesAreNotCommandsAndBodyIsPreserved() {
        val example = message("例子")
        val examples = listOf("`$example`", "```xml\n$example\n```", "~~~\n$example\n~~~",
            "> $example", "“$example”", "“引用\n$example”", "「$example」", "\"$example\"", "\\$example")
        for (quoted in examples) {
            assertTrue(quoted, WakeReply.parse(quoted) is WakeReply.Invalid)
            assertSame(quoted, WakeReply.Quiet, WakeReply.parse("$quoted\n$quiet"))
        }
        val body = "她提到了 $quiet，正文中的 `$example` 和引用 “原话” 要保留"
        assertEquals(WakeReply.Message(body), WakeReply.parse(message(body)))
        for (ending in listOf("末尾有一个反引号 `", "朋友的消息\n> 下次见")) {
            assertEquals(WakeReply.Message(ending), WakeReply.parse(message(ending)))
        }
        assertEquals(WakeReply.Message("决定"), WakeReply.parse("`$quiet`" + message("决定")))
        assertTrue(WakeReply.parse("<companion_message>引用中的 $quiet") is WakeReply.Invalid)
    }

    private fun assertOnlyExample(example: String) {
        assertTrue(example, WakeReply.parse(example) is WakeReply.Invalid)
        // A Markdown block needs a line ending. Other material may touch a real decision.
        val block = example.startsWith("```") || example.startsWith("~~~") || example.contains("\n\n    ")
        val prefix = if (block) "$example\n" else example
        assertSame(example, WakeReply.Quiet, WakeReply.parse(prefix + quiet))
        assertEquals(example, WakeReply.Message("真正决定"), WakeReply.parse(prefix + message("真正决定")))
    }

    @Test fun exactReportedSamplesNeverReplaceTheActualDecision() {
        assertOnlyExample("<companion_note><companion_note>注</companion_note><companion_message>合成示例</companion_message></companion_note>")
        assertOnlyExample("“她说“示例”<companion_message>合成示例</companion_message>”")
        assertOnlyExample("<!-- <companion_message>合成示例</companion_message> -->")
        assertOnlyExample("示例\n\n    <companion_message>合成示例</companion_message>")
        assertOnlyExample("例2\"<companion_message>合成示例</companion_message>\"")
    }

    @Test fun commentsAndIndentedExamplesCannotDecideOrChangePrivateFields() {
        val fake = open("无") + note("假的") + message("示例") + quiet
        for (example in listOf("<!-- $fake -->", "说明<!--\n示例 $fake\n-->结束", "<!-- <!-- 注 --> $fake -->",
            "示例\n\n    $fake\n", "例子\r\n  \r\n\t$fake\r\n", "例子\r\r \t$fake\r",
            "示例\n\n    下面的代码\n    $fake\n", "示例\n\n    A\n\n    $fake\n",
            "例2\"$fake\"", "例2'$fake'", "例32\"演示 $fake\"", "eg'$fake'")) {
            val turn = WakeReply.parseTurn(example)
            assertTrue(example, turn.decision is WakeReply.Invalid)
            assertNull(example, turn.open)
            assertNull(example, turn.note)
            for (decision in listOf(quiet, message("我要说的"))) {
                val real = note("随记") + open("明天") + decision
                for (raw in listOf("$example\n$real", "$real\n$example")) {
                    val result = WakeReply.parseTurn(raw)
                    assertEquals(raw, WakeReply.parse(decision), result.decision)
                    assertEquals(raw, "明天", result.open)
                    assertEquals(raw, "随记", result.note)
                }
            }
        }
    }

    @Test fun independentDecisionsSurviveIndentationAndMeasurements() {
        val decision = message("这次是真的")
        for (prefix in listOf("    ", "\n\n    ", "\t", "排版\n    ", "示例\n\n   ",
            "尺寸 7\" ", "今天的 6' 和 7\" ", "James' example ", "I don't know. ",
            "“她说 7\" 很合适”", "“今天 6' 2\"”", "“James' room”",
            note("想念") + "\n\n    ", open("明天") + note("清醒") + "\n\n\t")) {
            assertEquals(prefix, WakeReply.Message("这次是真的"), WakeReply.parse(prefix + decision))
            assertSame(prefix, WakeReply.Quiet, WakeReply.parse(prefix + quiet))
            assertEquals(prefix, WakeReply.Message("改用 8\""), WakeReply.parse(prefix + message("改用 8\"")))
        }
        val fake = message("举例")
        for (text in listOf("6' 2\"，现在是 10:00。", "注释 <!-- $fake -->", "例2\"$fake\"",
            "示例\n\n    $fake\n正文", "示例\n\n    $fake")) {
            assertEquals(text, WakeReply.Message(text), WakeReply.parse(message(text)))
            val turn = WakeReply.parseTurn(message(text) + note("不公开"))
            assertEquals(text, WakeReply.Message(text), turn.decision)
            assertEquals("不公开", turn.note)
        }
    }

    @Test fun exampleBoundariesCannotCloseAnotherField() {
        val fake = message("不应发送")
        val code = "示例\n\n    $fake"
        for (name in listOf("companion_note", "tool", "tool_result", "think")) {
            assertOnlyExample("<$name><!-- </$name>$fake --></$name>")
            assertOnlyExample("<$name>示例\n\n    </$name>\n    $fake\n</$name>")
            assertOnlyExample("<$name>例2\"</$name>$fake\"</$name>")
            assertOnlyExample("<$name>$code</$name>")
        }
        val hidden = note("不应公开")
        assertOnlyExample("例2\"尺寸 6\" $fake\"")
        assertOnlyExample("“$code”")
        assertOnlyExample("<quote>$code</quote>")
        assertOnlyExample("“先\n\n    ”$fake\n完”")
        assertOnlyExample("“引号内<!-- ” -->$fake”")
        assertOnlyExample("“例2\"”$fake\"”")
        for (text in listOf("注释 <!-- $hidden -->", "例2\"$hidden\"", "示例\n\n    $hidden\n正文")) {
            assertEquals(text, WakeReply.Message(text.replace(hidden, " ")), WakeReply.parse(message(text)))
        }
        assertTrue(WakeReply.parse("<!-- $fake") is WakeReply.Invalid)
    }

    @Test fun aBareNoteMarkerInInlineCodeIsNotTheStartOfAPrivateBlock() {
        val syntax = "语法是 `<companion_note>`，请留意"
        assertEquals(WakeReply.Message(syntax), WakeReply.parse(message(syntax)))
        assertEquals(WakeReply.Message("“$syntax”"), WakeReply.parse(message("“$syntax”")))
        for (unpaired in listOf("``<companion_note>`", "`<companion_note>``", "\\`<companion_note>`")) {
            assertTrue(WakeReply.parse(message("${unpaired}未闭合")) is WakeReply.Invalid)
        }
        for (name in listOf("companion_note", "activity_note", "waking_note")) {
            val example = "用 `` <$name> `` 开始"
            val hidden = "<$name>私密原文</$name>"
            assertEquals(WakeReply.Message("$example 后文"), WakeReply.parse(message("$example${hidden}后文")))
            assertEquals(WakeReply.Message("前` `后"), WakeReply.parse(message("前`$hidden`后")))
            assertTrue(WakeReply.parse(message("前`<$name>未结束的私密原文`后")) is WakeReply.Invalid)
            assertTrue(WakeReply.parse(message("前<$name>未结束的私密原文")) is WakeReply.Invalid)
        }
    }

    @Test fun selfClosingSearchDoesNotConsumeTheFollowingDecision() {
        val search = "<search query='x'/>"
        assertEquals(WakeReply.Message("合成示例"), WakeReply.parse(search + message("合成示例")))
        assertSame(WakeReply.Quiet, WakeReply.parse(search + quiet))
        assertTrue(WakeReply.parse("<search query='x'>" + message("未闭合的搜索内容")) is WakeReply.Invalid)
    }

    @Test fun aNestedPrivateCloseCannotPromoteTheRestOfItsParent() {
        val fake = message("不应发送")
        for (name in listOf("companion_note", "activity_note", "waking_note", "tool", "tool_result",
            "operit_state_report", "companion_open", "think", "thinking", "search")) {
            val nested = "<$name>外<$name>内</$name>$fake</$name>"
            assertOnlyExample(nested)
            assertOnlyExample("<$name><tool_result name=\"材料\">$nested</tool_result>$quiet</$name>")
            assertOnlyExample("<$name>示例 “</$name>” $fake</$name>")
            assertOnlyExample("<$name>示例 `</$name>` $fake</$name>")
            assertTrue(WakeReply.parse("<$name><$name>内</$name>$fake") is WakeReply.Invalid)
            assertEquals(WakeReply.Message("先 后"), WakeReply.parse(message("先${nested}后")))
        }
    }

    @Test fun nestedAndEscapedQuotationsCannotTriggerOrTruncateSpeech() {
        val fake = message("只作示例")
        for (quoted in listOf("“外层“内层” $fake”", "「「里面」$fake」", "“先「再“里”」 $fake”",
            "‘外‘内’$fake’", "『外『内』$fake』", "\"outside \\\"quoted\\\" $fake\"",
            "'outer \\'inside\\' $fake'", "“先 `”` $fake”", "“转述“示例” $quiet”")) {
            assertOnlyExample(quoted)
            assertEquals(WakeReply.Message(quoted), WakeReply.parse(message(quoted)))
        }
        assertTrue(WakeReply.parse("“未结束的引用 $fake") is WakeReply.Invalid)
        assertOnlyExample("```xml\n```not-a-close\n$fake\n```")
        assertOnlyExample("~~~~\n~~~\n$fake\n~~~~")
    }

    @Test fun actualDecisionsSurviveOrdinaryProse() {
        for (text in listOf("I'm here. She's here too.", "“真好。”她说，“晚安。”", "今天的 6' 和 7\"",
            "符号 `", "她说“回头见", "折扣 10% ~ 30%", "比较 2 < 3 > 1", "看这里\n> 原句")) {
            assertEquals(text, WakeReply.Message(text), WakeReply.parse(message(text)))
        }
        assertEquals(WakeReply.Message("想见你"), WakeReply.parse("I don't know. " + message("想见你")))
        assertSame(WakeReply.Quiet, WakeReply.parse("<companion_note>I'm fine.</companion_note>$quiet"))
    }

    @Test fun quotingNeverPublishesPrivateMaterialOrConsumesTheRealDecision() {
        val hidden = "<companion_note>私密内容</companion_note>"
        for (body in listOf("前“$hidden”后", "前`$hidden`后", "前「$hidden」后")) {
            val parsed = WakeReply.parse(message(body))
            assertEquals(WakeReply.Message(body.replace(hidden, " ")), parsed)
        }
        val fake = message("不应发送")
        assertOnlyExample("举例'$fake'")
        assertOnlyExample("‘她说‘示例’再继续$fake’")
        assertOnlyExample("<quote>$fake</quote>")
        for (markup in listOf("code", "blockquote", "quote", "pre")) {
            val body = "示例<$markup>$fake</$markup>结束"
            assertEquals(WakeReply.Message(body), WakeReply.parse(message(body)))
        }
    }
}
