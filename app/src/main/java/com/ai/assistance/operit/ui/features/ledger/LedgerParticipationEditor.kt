package com.ai.assistance.operit.ui.features.ledger

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.data.ledger.LedgerLoadState
import com.ai.assistance.operit.data.ledger.LedgerParticipation
import com.ai.assistance.operit.data.ledger.LedgerStore
import com.ai.assistance.operit.data.preferences.AssistantScope
import com.ai.assistance.operit.data.preferences.CharacterCardManager
import com.ai.assistance.operit.util.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

private data class LedgerParticipantNames(
    val currentId: String,
    val currentName: String?,
    val boundName: String?,
)

/** Freeze both the wallet revision and the offered assistant when the user opens settings. */
@Composable
internal fun LedgerParticipationEditor(
    snapshot: LedgerLoadState.Ready,
    store: LedgerStore,
    actions: LedgerActions,
    onClose: () -> Unit,
) {
    val context = LocalContext.current.applicationContext
    val text = ledgerTexts()
    val original = snapshot.participation
    var assistantId by remember { mutableStateOf(original.assistantId) }
    var notifyChanges by remember { mutableStateOf(original.notifyChanges) }
    var names by remember { mutableStateOf<LedgerParticipantNames?>(null) }
    var loading by remember { mutableStateOf(true) }
    var namesError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(snapshot) {
        try {
            names = withContext(Dispatchers.IO) {
                val manager = CharacterCardManager.getInstance(context)
                val currentId = AssistantScope.currentId(context)
                val existing = manager.characterCardListFlow.first().toSet()
                val currentName = if (!AssistantScope.isGroup(currentId) && currentId in existing)
                    manager.getCharacterCard(currentId).name else null
                val boundName = original.assistantId?.let { id ->
                    if (id in existing) manager.getCharacterCard(id).name else null
                }
                LedgerParticipantNames(currentId, currentName, boundName)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            AppLogger.e("PersonalLedger", "Unable to read wallet participant: ${failure.javaClass.simpleName}")
            namesError = text.t("主体资料暂时无法读取，请重新打开设置。你仍可取消现有绑定。",
                "Assistant details could not be read. Reopen these settings to retry. You can still remove an existing binding.")
        } finally {
            loading = false
        }
    }

    val offered = names
    val selectionName = when {
        assistantId == null -> text.t("未绑定", "Not bound")
        loading -> text.t("正在读取名称…", "Reading name…")
        namesError != null -> text.t("已绑定主体（名称暂不可用）", "Bound assistant (name unavailable)")
        assistantId == offered?.currentId && offered?.currentName != null -> offered.currentName
        assistantId == original.assistantId && offered?.boundName != null -> offered.boundName
        else -> text.t("原绑定主体已不存在，请重新选择或取消绑定", "The bound assistant no longer exists. Choose another or remove the binding.")
    }
    val selectionExists = assistantId == null ||
        (assistantId == offered?.currentId && offered?.currentName != null) ||
        (assistantId == original.assistantId && offered?.boundName != null)
    val changed = assistantId != original.assistantId || notifyChanges != original.notifyChanges

    LedgerForm(text.t("主体参与", "Assistant participation"), actions, onClose,
        saveEnabled = !loading && selectionExists && changed,
        onSave = {
            actions.run(action = {
                store.setParticipation(LedgerParticipation(assistantId, notifyChanges), snapshot.document.revision)
            }, completed = {
                onClose()
                actions.inform(text.t("主体参与设置已保存。", "Assistant participation saved."))
            })
        }) {
        Text(text.t("参与主体：", "Participating assistant: ") + selectionName,
            style = MaterialTheme.typography.titleMedium)
        Text(text.t("保存后生效。绑定的主体可以通过钱包工具查看数据、协助记账；切换前台助手不会自动更换绑定。",
            "Changes take effect after saving. The bound assistant can use wallet tools to read records and help keep accounts. Switching assistants does not change this binding."),
            style = MaterialTheme.typography.bodySmall)
        if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        namesError?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        if (offered != null && offered.currentName != null) {
            OutlinedButton(enabled = !actions.busy && assistantId != offered.currentId,
                onClick = { assistantId = offered.currentId }) {
                Text(text.t("绑定当前主体：${offered.currentName}", "Bind current assistant: ${offered.currentName}"))
            }
        } else if (offered != null) {
            Text(if (AssistantScope.isGroup(offered.currentId))
                text.t("当前是群聊，请先切换到一个独立助手，再来绑定。", "A group is currently selected. Switch to an individual assistant before binding.")
                else text.t("当前助手已不可用，请切换到一个独立助手，再来绑定。", "The current assistant is unavailable. Select an individual assistant before binding."),
                style = MaterialTheme.typography.bodySmall)
        }
        if (assistantId != null) TextButton(enabled = !actions.busy, onClick = { assistantId = null }) {
            Text(text.t("取消绑定", "Remove binding"))
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f)) {
                Text(text.t("变动提醒", "Change reminders"), style = MaterialTheme.typography.titleSmall)
                Text(text.t("汇总后交给所绑定的主体", "Send a summary to the bound assistant"),
                    style = MaterialTheme.typography.bodySmall)
            }
            Switch(checked = notifyChanges, onCheckedChange = { notifyChanges = it },
                enabled = !actions.busy && !loading && assistantId != null)
        }
        Text(text.t("连续修改会合成一条，在最后一次保存满 30 秒且编辑窗口关闭后提醒。主体自己通过工具记账，不会重复叫醒自己。",
            "Consecutive changes become one summary after 30 seconds from the last save, once editing is closed. The assistant's own wallet changes do not wake it again."),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
