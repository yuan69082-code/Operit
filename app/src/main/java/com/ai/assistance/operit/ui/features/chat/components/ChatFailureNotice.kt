package com.ai.assistance.operit.ui.features.chat.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.ui.features.chat.viewmodel.ChatFailureFeedback
import com.ai.assistance.operit.ui.features.chat.viewmodel.ChatFailureKind
import com.ai.assistance.operit.util.BugNotebook

@Composable
internal fun ChatFailureNotice(chatId: String, feedback: ChatFailureFeedback) {
    var expanded by remember(chatId, feedback) { mutableStateOf(false) }
    val title = stringResource(when (feedback.kind) {
        ChatFailureKind.REPLY -> R.string.chat_feedback_reply_failed
        ChatFailureKind.GROUP_MEMBER -> R.string.chat_feedback_group_member_failed
        ChatFailureKind.SEND -> R.string.chat_feedback_send_incomplete
        ChatFailureKind.WORKSPACE -> R.string.chat_feedback_workspace_failed
        ChatFailureKind.SUMMARY -> R.string.chat_feedback_summary_failed
        ChatFailureKind.ACTION -> R.string.chat_feedback_action_incomplete
    })
    OutlinedCard(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = title,
                    modifier = Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.error,
                )
                if (feedback.detail.isNotBlank()) {
                    TextButton(onClick = { expanded = !expanded }) {
                        Text(stringResource(if (expanded) R.string.chat_feedback_hide_detail else R.string.chat_feedback_show_detail))
                    }
                }
            }
            if (expanded) {
                val detail = remember(feedback.detail) { BugNotebook.redact(feedback.detail) }
                SelectionContainer {
                    Text(
                        text = detail,
                        modifier = Modifier.fillMaxWidth().heightIn(max = 128.dp)
                            .verticalScroll(rememberScrollState()).padding(bottom = 12.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}
