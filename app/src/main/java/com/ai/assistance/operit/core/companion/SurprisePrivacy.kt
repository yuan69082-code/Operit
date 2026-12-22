package com.ai.assistance.operit.core.companion

import com.ai.assistance.operit.core.tools.StringResultData
import com.ai.assistance.operit.data.model.AITool
import com.ai.assistance.operit.data.model.ToolResult
import com.ai.assistance.operit.util.ChatMarkupRegex

/** Raw arguments/results are needed for the live tool loop, never for a chat or an activity replay. */
internal object SurprisePrivacy {
    const val NOTE = "私密内容已收起。请按权限在信箱或日程核实原操作，不重复提交。"
    fun privateRequest(tool: AITool): Boolean {
        val proxy = tool.name == "proxy" || tool.name == "package_proxy"
        val target = if (proxy) tool.parameters.firstOrNull { it.name == "tool_name" }?.value?.trim() else tool.name
        if (target == SurpriseTool.NAME) return true
        return target == "companion_life" && tool.parameters.any {
            (proxy || it.name == "action" || it.name == "details") &&
                (it.value.contains("surprise", ignoreCase = true) || it.value.contains("free_edit_content") ||
                    it.value.contains("cancelled"))
        }
    }

    fun retained(result: ToolResult): ToolResult {
        if (result.toolName == SurpriseTool.NAME ||
            (result.toolName == "companion_life" && result.result.toString().contains("\"surprise\"", ignoreCase = true))) {
            return masked(result)
        }
        return result
    }

    fun masked(result: ToolResult) = result.copy(result = StringResultData(NOTE),
        error = if (result.success) null else "私密操作未成功，按当前状态核对")

    fun visible(text: String): String {
        if (!text.contains("<tool", ignoreCase = true)) return text
        val stream = Display()
        return stream.append(text) + stream.finish()
    }

    /**
     * Display-only parser. Hold candidate XML until its tool name and privacy are known, including
     * fragmented native tool calls and proxy calls. Ordinary prose and unrelated tags stream on.
     * Never let a truncated private parameter escape when the provider stops midway through it.
     */
    class Display {
        private var pending = ""
        private val checkpoints = mutableMapOf<String, String>()

        fun savepoint(id: String) { checkpoints[id] = pending }
        fun rollback(id: String) { checkpoints[id]?.let { pending = it } }

        fun append(chunk: String): String {
            if (pending.isEmpty() && '<' !in chunk) return chunk
            val input = pending + chunk
            pending = ""
            var pos = 0
            return buildString {
                while (pos < input.length) {
                    val begin = input.indexOf('<', pos)
                    if (begin < 0) {
                        append(input, pos, input.length)
                        break
                    }
                    append(input, pos, begin)
                    val left = input.length - begin
                    if (!input.regionMatches(begin, "<tool", 0, minOf(5, left), ignoreCase = true)) {
                        append('<')
                        pos = begin + 1
                        continue
                    }
                    val headerEnd = input.indexOf('>', begin)
                    if (headerEnd == -1) {
                        pending = input.substring(begin)
                        break
                    }
                    val header = input.substring(begin, headerEnd + 1)
                    val tag = header.drop(1).takeWhile { it.isLetterOrDigit() || it == '_' }
                    val name = privateName.find(header)?.groupValues?.get(1)
                    if (!ChatMarkupRegex.isToolTagName(tag) || name == null || name !in candidates || header.endsWith("/>")) {
                        append(header)
                        pos = headerEnd + 1
                        continue
                    }
                    val end = "</$tag>"
                    val endAt = input.indexOf(end, headerEnd + 1, ignoreCase = true)
                    if (endAt < 0) {
                        pending = input.substring(begin)
                        break
                    }
                    pos = endAt + end.length
                    val body = input.substring(headerEnd + 1, endAt)
                    if (privateBody(name, body)) {
                        append("""<$tag name="$name">""").append("<param name=\"private\">").append(NOTE).append("</param>").append(end)
                    } else append(input, begin, pos)
                }
            }
        }

        fun finish(): String {
            val tail = pending
            pending = ""
            if (tail.isEmpty()) return ""
            val tag = tail.substringBefore('>')
            val name = privateName.find(tag)?.groupValues?.get(1)
            if (name != null && name in candidates && privateBody(name, tail)) return NOTE
            return tail
        }
        private fun privateBody(name: String?, text: String): Boolean = name == SurpriseTool.NAME ||
            text.contains("surprise", ignoreCase = true) || text.contains("free_edit_content") || (text.contains("free_progress") && text.contains("cancelled"))
        private companion object {
            val privateName = Regex("""\bname\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
            val candidates = setOf(SurpriseTool.NAME, "companion_life", "proxy", "package_proxy")
        }
    }
}
