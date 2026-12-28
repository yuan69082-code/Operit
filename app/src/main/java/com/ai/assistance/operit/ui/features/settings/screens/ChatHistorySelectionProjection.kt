package com.ai.assistance.operit.ui.features.settings.screens

internal data class ChatHistorySelectionProjection(
    val selectedIds: Set<String>,
    val removedIds: Set<String>,
    val matchingCount: Int,
    val matchingSelectedCount: Int,
) {
    val outsideFilterCount get() = selectedIds.size - matchingSelectedCount
}

internal fun projectChatHistorySelection(
    availableIds: Set<String>?,
    matchingIds: Set<String>,
    selectedIds: Set<String>,
): ChatHistorySelectionProjection {
    // The catalog is unknown during startup. A search result alone cannot invalidate a selection.
    if (availableIds == null) return ChatHistorySelectionProjection(emptySet(), emptySet(), 0, 0)
    val presentSelections = selectedIds intersect availableIds
    return ChatHistorySelectionProjection(
        selectedIds = presentSelections,
        removedIds = selectedIds - presentSelections,
        matchingCount = matchingIds.size,
        matchingSelectedCount = presentSelections.count { it in matchingIds },
    )
}
