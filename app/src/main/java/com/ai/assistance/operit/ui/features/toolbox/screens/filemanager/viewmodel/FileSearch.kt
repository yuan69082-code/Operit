package com.ai.assistance.operit.ui.features.toolbox.screens.filemanager.viewmodel

import com.ai.assistance.operit.data.model.AITool
import com.ai.assistance.operit.data.model.ToolParameter

internal fun fileSearchTool(
    path: String,
    environment: String?,
    query: String,
    useWildcard: Boolean,
    caseSensitive: Boolean
): AITool = AITool("find_files", buildList {
    add(ToolParameter("path", path))
    add(ToolParameter("pattern", if (useWildcard) "*$query*" else query))
    // The dialog asks for sensitivity, while the tool's option requests the opposite.
    add(ToolParameter("case_insensitive", (!caseSensitive).toString()))
    if (!environment.isNullOrBlank()) add(ToolParameter("environment", environment))
})
