package com.ai.assistance.operit.core.chat

import com.ai.assistance.operit.core.companion.InternalStateFrame

/** Keep host instructions separate from changing observations without omitting either. */
data class RuntimeContextSections(
    val instructions: String = "",
    val state: String = "",
    val internalStateFrame: InternalStateFrame? = null,
    val failureFeedback: com.ai.assistance.operit.util.FailureFeedback.Batch? = null,
    val noticeDelivery: com.ai.assistance.operit.core.companion.NoticeDelivery? = null,
) {
    fun asText(): String = instructions + state

    /** Apply exactly the same replacements to visible notices and their host receipts. */
    internal fun renderText(render: (String) -> String) = copy(
        instructions = render(instructions),
        state = render(state),
        failureFeedback = failureFeedback?.let { it.copy(text = render(it.text)) },
        noticeDelivery = noticeDelivery?.let {
            com.ai.assistance.operit.core.companion.NoticeDelivery(it.role, it.entries, render(it.text), it.playIds)
        }
    )
}
