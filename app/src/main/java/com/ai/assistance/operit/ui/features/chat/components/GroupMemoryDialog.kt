package com.ai.assistance.operit.ui.features.chat.components

import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.ai.assistance.operit.core.memory.GroupMemoryDelivery
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.util.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun GroupMemoryDialog(
    chat: String, group: String, messages: List<ChatMessage>, onDismiss: () -> Unit
) = key(chat, group, messages) {
    val context = LocalContext.current
    val delivery = remember { GroupMemoryDelivery(context.applicationContext) }
    val scope = rememberCoroutineScope()
    var targets by remember { mutableStateOf<List<GroupMemoryDelivery.Target>?>(null) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        try {
            targets = delivery.targets(chat, group)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            AppLogger.e("GroupMemory", "读取群成员记忆库失败", failure)
            error = "没有读到可用的记忆库，请稍后重新打开。"
        }
    }
    AlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        title = { Text("交给哪位助手整理？") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("请选一位群成员，接收你选中的 ${messages.size} 条用户发言，等待整理。")
                if (targets.orEmpty().any { !it.daily }) {
                    Text("队列只整理所选版本。原话改了，这条会留在队列里。要用新版，请重新选择。")
                }
                when {
                    error != null -> Text(error.orEmpty())
                    targets == null -> Text("正在核对群成员和记忆库…")
                    targets.isNullOrEmpty() -> Text("没有可用的记忆库，请先核对群成员的角色设置。")
                    else -> targets.orEmpty().forEachIndexed { index, target ->
                        val destination = if (target.daily) "今日池" else "记忆整理队列"
                        val name = when {
                            target.name.isBlank() -> "成员 ${index + 1}"
                            targets.orEmpty().count { it.name == target.name } > 1 ->
                                "${target.name}（列表第 ${index + 1} 位）"
                            else -> target.name
                        }
                        TextButton(
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !saving,
                            onClick = {
                                if (!saving) {
                                    saving = true
                                    scope.launch {
                                        try {
                                            val count = delivery.deliver(target, messages)
                                            val result = when {
                                                count == 0 -> "这些发言已在${name}的${destination}中，没有重复添加。"
                                                target.daily -> "已为${name}的今日池新增 $count 条发言，等待整理。"
                                                else -> "已将 $count 条发言加入${name}的记忆整理队列。"
                                            }
                                            Toast.makeText(context, result, Toast.LENGTH_LONG).show()
                                            onDismiss()
                                        } catch (cancelled: CancellationException) {
                                            throw cancelled
                                        } catch (failure: Exception) {
                                            AppLogger.e("GroupMemory", "提交群内多选记忆失败", failure)
                                            error = if (failure is IllegalArgumentException) failure.message else "提交未完成，请重新核对记忆库。"
                                        } finally {
                                            saving = false
                                        }
                                    }
                                }
                            }
                        ) { Text("$name · $destination") }
                    }
                }
            }
        },
        confirmButton = { TextButton(enabled = !saving, onClick = onDismiss) { Text(if (error == null) "取消" else "关闭") } }
    )
}
