package com.ai.assistance.operit.core.tools

import com.ai.assistance.operit.data.model.AITool
import com.ai.assistance.operit.data.model.ToolResult

/** Only use at an input boundary, before the requested operation can have taken effect.
 * Never infer this from exception text, a package payload or a failed write. */
internal object ToolInputs {
    // An in-process consistency check from the editor. Never a routing key or an authorization.
    const val WORKSPACE_LINUX_SOURCE = "__operit_workspace_linux_source"
    const val WORKSPACE_SAF_SOURCE = "__operit_workspace_saf_source"

    class Invalid(message: String) : IllegalArgumentException(message)

    fun rejected(tool: AITool, error: String) =
        ToolResult(tool.name, false, StringResultData(""), error, correctableInput = true)

    // An explicit empty value creates or clears a file. Omitting the field authorizes no write.
    fun missingWriteContent(tool: AITool, field: String) =
        if (tool.parameters.count { it.name == field } > 1) duplicateField(tool, field)
        else rejected(tool, "缺少必填参数 $field，未写入文件。需要空文件时请明确传入空字符串。")

    private fun duplicateField(tool: AITool, field: String) =
        rejected(tool, "参数 $field 只能传一次。请核对后再提交，文件未写入。")

    // XML keeps repeated arguments. Do not let an earlier empty element override
    // the actual payload or silently pick one of two destinations.
    private val fileFields = mapOf(
        "write_file" to setOf("path", "environment", "content", "append", "create_only"),
        "write_file_binary" to setOf("path", "environment", "base64Content"),
        "create_file" to setOf("path", "environment", "new"),
        "edit_file" to setOf("path", "environment", "old", "new"),
        "apply_file" to setOf("path", "environment", "type", "old", "new"),
        "copy_file" to setOf("source", "destination", "environment", "source_environment", "dest_environment", "recursive")
    )

    // A misspelled backend must never mean permission to operate on the Android
    // file with the same path. Only missing and blank values default to Android.
    fun fileEnvironmentName(raw: String?): String {
        val value = raw.orEmpty().trim()
        return when {
            value.isEmpty() || value.equals("android", true) -> "android"
            value.equals("linux", true) -> "linux"
            value.equals("repo", true) -> "repo"
            value.startsWith("repo:", true) -> "repo:" + value.substringAfter(':').trim()
            else -> value
        }
    }

    fun fileEnvironment(tool: AITool, allowRepository: Boolean = true): String? {
        var raw: String? = null
        for (param in tool.parameters) {
            if (param.name != "environment") continue
            if (raw != null) return null
            raw = param.value
        }
        val env = fileEnvironmentName(raw)
        if (env == "android" || env == "linux") return env
        if (!allowRepository) return null
        if (env.startsWith("repo:") && env.length > 5) return env
        // A direct document URI already specifies its repository.
        if ((env == "repo" || env == "repo:") && tool.parameters.any {
            (it.name == "path" || it.name == "source" || it.name == "destination") &&
                it.value.startsWith("content://", true)
        }) return env
        return null
    }

    fun invalidFileEnvironment(tool: AITool) = rejected(tool,
        "无法确定 ${tool.name} 的文件环境，未执行操作。environment 只传一次，请用 android、linux，支持仓库的操作也可用 repo:<仓库名>。")

    /** An empty per-end argument means the shared environment. The cloud URI plus
     * local absolute path form predates per-end fields and keeps its local endpoint. */
    fun copyEnvironments(tool: AITool): Pair<String, String> {
        fun field(name: String) = tool.parameters.firstOrNull { it.name == name }?.value?.takeUnless { it.isBlank() }
        val common = fileEnvironmentName(field("environment"))
        val from = field("source_environment")?.let(::fileEnvironmentName)
        val to = field("dest_environment")?.let(::fileEnvironmentName)
        if (from == null && to == null && (common == "repo" || common.startsWith("repo:"))) {
            val sourceUri = field("source")?.startsWith("content://", true) == true
            val destinationUri = field("destination")?.startsWith("content://", true) == true
            if (sourceUri != destinationUri) return if (sourceUri) common to "android" else "android" to common
        }
        return (from ?: common) to (to ?: common)
    }

    // String.toBoolean() maps every typo to false, which means overwrite here.
    private fun flag(tool: AITool, key: String): Boolean? {
        val values = tool.parameters.filter { it.name == key }
        if (values.isEmpty()) return false
        return values.singleOrNull()?.value?.trim()?.lowercase()?.toBooleanStrictOrNull()
    }

    fun append(tool: AITool) = flag(tool, "append")
    fun createOnly(tool: AITool) = flag(tool, "create_only")
    fun invalidAppend(tool: AITool) = rejected(tool, "append 只能传一次，值为 true 或 false。文件未写入。")
    fun invalidCreateOnly(tool: AITool) = rejected(tool, "create_only 只能传一次，值为 true 或 false。文件未写入。")

    // Android Base64.DEFAULT skips even punctuation. Accept line-wrapped Base64, but only
    // a genuinely empty argument means an intentional zero-byte write.
    fun decodeBinary(value: String): ByteArray? {
        val encoded = value.filterNot { it == ' ' || it == '\t' || it == '\n' || it == '\r' }
        if (value.isNotEmpty() && encoded.isEmpty()) return null
        return try {
            java.util.Base64.getDecoder().decode(encoded)
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    fun invalidBinary(tool: AITool) = rejected(tool, "base64Content 编码无效，未写入文件。空文件请明确传入空字符串。")

    fun expect(valid: Boolean, message: String) {
        if (!valid) throw Invalid(message)
    }

    fun required(field: String, value: String?): String =
        value?.takeIf { it.isNotBlank() } ?: throw Invalid("缺少参数 $field")

    fun field(data: org.json.JSONObject, key: String): String =
        required("details.$key", if (data.isNull(key)) null else data.optString(key))

    fun json(raw: String, name: String = "details"): org.json.JSONObject = try {
        org.json.JSONObject(raw)
    } catch (_: org.json.JSONException) {
        throw Invalid("$name 需要 JSON 对象，请检查引号、括号和逗号")
    }

    fun integer(field: String, raw: String, range: IntRange = 0..Int.MAX_VALUE): Int =
        raw.toIntOrNull()?.takeIf { it in range }
            ?: throw Invalid("$field 须为 ${range.first} 至 ${range.last} 的整数")

    fun long(field: String, raw: String): Long =
        raw.toLongOrNull() ?: throw Invalid("$field 须为整数")

    // Only these read filters have a defined meaning when absent. Never strip blank
    // message bodies, clear operations, identity fields, plugin arguments or write targets.
    private val filters = mapOf(
        "group_chat/events" to setOf("status", "from", "end", "chat_id", "offset"),
        "group_chat/windows" to setOf("offset"),
        "group_chat/history" to setOf("before", "after", "end"),
        "group_chat/history_message" to setOf("part", "offset"),
        "group_chat/feelings" to setOf("offset"),
        "group_chat/tasks" to setOf("offset"),
        "group_chat/get_task" to setOf("offset"),
        "phone_photos/list" to setOf("album", "offset", "limit"),
        "phone_photos/archive_list" to setOf("offset"),
        "stickers/list" to setOf("category", "offset"),
        "assistant_admin/assistants" to setOf("offset", "limit"),
        "assistant_admin/chats" to setOf("offset", "limit"),
        "assistant_admin/activity" to setOf("offset", "limit"),
        "query_memory" to setOf("start_time", "end_time", "threshold", "limit", "snapshot_id"),
        "get_memory_by_title" to setOf("offset", "limit", "revision", "chunk_index", "chunk_range"),
        "query_memory_links" to setOf("link_type", "limit", "offset"),
        "list_chats" to setOf("limit", "sort_by", "sort_order", "match"),
        "find_chat" to setOf("index", "match"),
        "get_chat_messages" to setOf("limit", "order"),
        "get_chat_messages_range" to setOf("order"),
        "get_app_usage_time" to setOf("since_hours", "limit"),
        "get_notifications" to setOf("limit"),
        "read_file" to setOf("start_page", "end_page"),
        "read_file_part" to setOf("start_line", "end_line", "start_page", "end_page", "start_column"),
        "find_files" to setOf("max_depth"),
        "grep_code" to setOf("file_pattern", "context_lines", "max_results"),
        "grep_context" to setOf("file_pattern", "max_results")
    )

    fun normalize(tool: AITool): AITool {
        if (tool.parameters.none { it.value.isBlank() }) return tool
        val action = tool.parameters.firstOrNull { it.name == "action" }?.value?.trim()
        val keys = filters[if (action == null) tool.name else "${tool.name}/$action"] ?: return tool
        val kept = tool.parameters.filterNot { it.value.isBlank() && it.name in keys }
        return if (kept.size == tool.parameters.size) tool else tool.copy(parameters = kept)
    }

    // Shared by foreground, scheduled, streamed and proxied calls. An executor
    // rejection here precedes invoke(), including for MCP and package tools.
    fun rejection(tool: AITool, executor: ToolExecutor): ToolResult? {
        fileFields[tool.name]?.let { singular ->
            val seen = mutableSetOf<String>()
            for ((name, _) in tool.parameters) {
                if (name in singular && !seen.add(name)) return duplicateField(tool, name)
            }
        }
        val payload = when (tool.name) {
            "write_file" -> "content"
            "write_file_binary" -> "base64Content"
            else -> null
        }
        if (payload != null && tool.parameters.none { it.name == payload }) return missingWriteContent(tool, payload)
        val validation = executor.validateParameters(tool)
        if (!validation.valid) return rejected(tool, "Invalid parameters: ${validation.errorMessage}")
        return null
    }
}
