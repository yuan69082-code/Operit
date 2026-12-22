package com.ai.assistance.operit.ui.features.settings.screens

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Mail
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.ai.assistance.operit.core.companion.SurpriseSide
import com.ai.assistance.operit.core.companion.SurpriseStore
import com.ai.assistance.operit.core.companion.SurpriseTool
import com.ai.assistance.operit.data.model.ActivePrompt
import com.ai.assistance.operit.data.preferences.ActivePromptManager
import com.ai.assistance.operit.data.preferences.CharacterCardManager
import com.ai.assistance.operit.data.preferences.AssistantScope
import com.ai.assistance.operit.data.preferences.ApiPreferences
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

@Composable
internal fun SurpriseEntrance() {
    val context = LocalContext.current
    var role by rememberSaveable { mutableStateOf<String?>(null) }
    var show by rememberSaveable { mutableStateOf(false) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val ids by CharacterCardManager.getInstance(context).characterCardListFlow.collectAsState(initial = emptyList())
    val currentRole = role?.takeIf { it in ids }
    var hint by remember(currentRole) { mutableStateOf("") }
    LaunchedEffect(context) {
        val active = ActivePromptManager.getInstance(context).activePromptFlow.first()
        if (role == null) role = (active as? ActivePrompt.CharacterCard)?.id
    }
    LaunchedEffect(show, currentRole, lifecycle) {
        val selected = currentRole ?: return@LaunchedEffect
        if (show) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (isActive) {
                try {
                    hint = withContext(Dispatchers.IO) {
                        SurpriseStore(context).hint(selected, SurpriseSide.USER)
                            .replace(Regex("（最近 id=[^）]*）"), "")
                    }
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { hint = "无法读取信箱，请打开查看"; break }
                delay(30_000L)
            }
        }
    }
    SpaceLinkCard("藏着的心意", hint.ifEmpty { "信箱、时间胶囊、双盲问答和生活彩蛋" },
        Icons.Default.Mail, onClick = { show = true })
    if (show) AutonomySheet("藏着的心意", onClose = { show = false }, scrollKey = role) {
        AssistantTargetPicker(role, true, showExplanation = false, compact = true) { role = it }
        val selected = currentRole
        if (selected.isNullOrBlank()) {
            Text("请选择一位助手。每位助手和你都有独立的信箱。")
        } else key(selected) {
            MailboxPermission(selected)
            SurprisePanel(selected)
        }
    }
}

@Composable
private fun MailboxPermission(role: String) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var access by remember(role) { mutableStateOf<Pair<Boolean, Boolean>?>(null) }
    var error by remember(role) { mutableStateOf("") }
    var busy by remember(role) { mutableStateOf(false) }
    val preferences = remember(context) { ApiPreferences.getInstance(context) }
    LaunchedEffect(role) {
        try {
            // The mailbox picker can point at a different card than the foreground chat.
            // Use the two scoped switches used to construct that assistant’s actual request.
            withContext(AssistantScope.executionContext(role)) {
                combine(preferences.enableToolsFlow, preferences.toolPromptVisibilityFlow) { enabled, tools ->
                    enabled to (tools[SurpriseTool.NAME] == true)
                }.collect { access = it }
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = "无法读取本机工具权限，请稍后重新打开信箱。" }
    }
    fun change(master: Boolean) {
        busy = true
        error = ""
        scope.launch {
            try {
                if (master) withContext(AssistantScope.executionContext(role)) {
                    preferences.saveEnableTools(true)
                } else CharacterCardManager.getInstance(context).setToolSelected(role, "builtin", SurpriseTool.NAME, true)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = "未能开启，请检查这位助手的工具总开关和内置工具 companion_surprise。" }
            finally { busy = false }
        }
    }
    access?.let { (enabled, mailbox) ->
        Text("本机 · 工具总开关 ${if (enabled) "已开" else "已关"}  ·  信箱工具 ${if (mailbox) "已开" else "已关"}",
            style = MaterialTheme.typography.bodySmall)
        if (!enabled || !mailbox) {
            Text("两台手机各自授权。助手能收到有信提醒，两个开关都打开后才可在下一轮私聊中写信、拆信。")
            if (!mailbox) OutlinedButton(enabled = !busy, onClick = { change(false) }) { Text("开启信箱工具") }
            if (!enabled) {
                Text("总开关也会启用这位助手已勾选的其他工具。", style = MaterialTheme.typography.bodySmall)
                OutlinedButton(enabled = !busy, onClick = { change(true) }) { Text("开启这位助手的工具总开关") }
            }
        }
    }
    if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
}
