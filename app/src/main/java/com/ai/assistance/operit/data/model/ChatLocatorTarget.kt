package com.ai.assistance.operit.data.model

/** Copied branches may have identical timestamps. Resolve only inside the source window. */
class ChatLocatorTarget(val chatId: String, val preview: ChatMessageLocatorPreview) {
    fun indexIn(displayedChatId: String, messages: List<ChatMessage>): Int {
        if (chatId != displayedChatId) return -1
        // A display page can begin halfway through a group of equal timestamps. Let the
        // delegate load the entire timestamp range before treating an occurrence as local.
        val first = messages.indexOfFirst { it.timestamp == preview.timestamp }
        if (first < 0 || preview.timestampOccurrence !in 0 until preview.timestampCount) return -1
        val end = first + preview.timestampCount
        if (messages.getOrNull(end - 1)?.timestamp != preview.timestamp ||
            messages.getOrNull(end)?.timestamp == preview.timestamp) return -1
        val index = first + preview.timestampOccurrence
        val message = messages[index]
        if (message.timestamp != preview.timestamp || message.sender != preview.sender ||
            message.displayMode.name != preview.displayMode ||
            message.selectedVariantIndex != preview.selectedVariantIndex) return -1
        if (preview.sourceHash != null && preview.sourceHash != sourceHash(message.content)) return -1
        return index
    }

    companion object {
        // Compare the persisted and displayed versions without retaining whole messages in results.
        internal fun sourceHash(text: String): Int =
            if ("历史发言来源" in text) com.ai.assistance.operit.core.group.GroupTurnPolicy.cleanLegacyPrefix(text).hashCode()
            else text.hashCode()
    }
}
