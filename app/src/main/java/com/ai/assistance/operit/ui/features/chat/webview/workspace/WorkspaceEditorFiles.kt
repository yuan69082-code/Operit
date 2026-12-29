package com.ai.assistance.operit.ui.features.chat.webview.workspace

import com.ai.assistance.operit.core.tools.ToolInputs
import com.ai.assistance.operit.data.model.AITool
import com.ai.assistance.operit.data.model.ToolParameter
import com.ai.assistance.operit.data.model.ToolResult
import java.io.File
import kotlinx.serialization.Serializable

@Serializable
data class OpenFileInfo(
    val path: String,
    val content: String,
    val lastModified: Long,
    val name: String = File(path).name,
    val mimeType: String = "",
    val environment: String? = null,
    @kotlinx.serialization.Transient val linuxSource: String? = null,
    @kotlinx.serialization.Transient val safSource: String? = null
) {
    internal val location: WorkspaceFileLocation
        get() = WorkspaceFileLocation(path, environment?.takeUnless { it.isBlank() || it == "android" }, linuxSource, safSource)
}

internal data class WorkspaceFileLocation(
    val path: String,
    val environment: String?,
    val linuxSource: String? = null,
    val safSource: String? = null
) {
    fun tool(name: String, vararg options: ToolParameter): AITool {
        val parameters = buildList {
            add(ToolParameter("path", path))
            addAll(options)
            if (!environment.isNullOrBlank()) add(ToolParameter("environment", environment))
            safSource?.let { add(ToolParameter(ToolInputs.WORKSPACE_SAF_SOURCE, it)) }
            linuxSource?.let { add(ToolParameter(ToolInputs.WORKSPACE_LINUX_SOURCE, it)) }
        }
        return AITool(name, parameters)
    }

    fun cacheId(): String = java.util.UUID.nameUUIDFromBytes(
        "${environment.orEmpty()}\u0000${linuxSource.orEmpty()}\u0000${safSource.orEmpty()}\u0000$path".toByteArray()
    ).toString()

    fun readText() = tool("read_file_full", ToolParameter("text_only", "true"))
    fun createFile() = tool("write_file", ToolParameter("content", ""), ToolParameter("create_only", "true"))
}

internal data class WorkspaceEditorTabs(
    val files: List<OpenFileInfo> = emptyList(),
    val active: Int = -1,
    val dirty: Set<WorkspaceFileLocation> = emptySet()
) {
    fun open(file: OpenFileInfo): WorkspaceEditorTabs {
        val index = files.indexOfFirst { it.location == file.location }
        return if (index >= 0) copy(active = index) else copy(files = files + file, active = files.size)
    }

    fun edit(location: WorkspaceFileLocation, text: String): WorkspaceEditorTabs {
        val index = files.indexOfFirst { it.location == location }
        if (index < 0 || files[index].content == text) return this
        val updated = files.toMutableList()
        updated[index] = files[index].copy(content = text)
        return copy(files = updated, dirty = dirty + location)
    }

    fun close(location: WorkspaceFileLocation): WorkspaceEditorTabs {
        val index = files.indexOfFirst { it.location == location }
        if (index < 0) return this
        val remaining = files.toMutableList().apply { removeAt(index) }
        val selected = when {
            active < index -> active
            active > index -> active - 1
            else -> index.coerceAtMost(remaining.lastIndex)
        }
        return copy(files = remaining, active = selected, dirty = dirty - location)
    }

    // An edit or a close-and-reopen produces a different immutable instance, even at the same path.
    fun afterSave(snapshot: OpenFileInfo, result: ToolResult, close: Boolean): WorkspaceEditorTabs {
        if (!result.success || files.none { it === snapshot }) return this
        return if (close) close(snapshot.location) else copy(dirty = dirty - snapshot.location)
    }
}

internal fun OpenFileInfo.writeEditedText() =
    WorkspaceFileLocation(path, environment, linuxSource, safSource).tool("write_file", ToolParameter("content", content))
