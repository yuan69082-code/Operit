package com.ai.assistance.operit.data.model

data class ChatMessageLocatorPreview(
    val messageIndex: Int? = null,
    val timestamp: Long,
    val sender: String,
    val previewContent: String,
    val contentLength: Int,
    val displayMode: String,
    val isFavorite: Boolean,
    /** Zero-based in the entire chat at this timestamp, including hidden rows and summaries. */
    val timestampOccurrence: Int = 0,
    val selectedVariantIndex: Int = 0,
    val timestampCount: Int = 1,
    val sourceHash: Int? = null,
) {
    val resolvedDisplayMode: ChatMessageDisplayMode
        get() =
            runCatching { ChatMessageDisplayMode.valueOf(displayMode) }
                .getOrDefault(ChatMessageDisplayMode.NORMAL)
}

data class ChatContentMatch(val count: Int, val preview: ChatMessageLocatorPreview)
