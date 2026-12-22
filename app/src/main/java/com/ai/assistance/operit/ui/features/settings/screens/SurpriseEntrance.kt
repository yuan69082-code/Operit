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
    var allowed by remember { mutableStateOf<Boolean?>(null) }
    var error by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    LaunchedEffect(role) {
        try {
            CharacterCardManager.getInstance(context).getCharacterCardFlow(role).collect { card ->
                val config = card.toolAccessConfig
                allowed = !config.enabled || SurpriseTool.NAME in config.allowedBuiltinTools
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = "无法读取助手的工具权限" }
    }
    if (allowed == false) {
        Text("这位助手还不能使用信箱。开启后可在自己的私聊中主动写信、拆信和准备惊喜。")
        OutlinedButton(enabled = !busy, onClick = {
            busy = true
            scope.launch {
                try {
                    CharacterCardManager.getInstance(context).setToolSelected(role, "builtin", SurpriseTool.NAME, true)
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { error = "未能开启，请在助手的内置工具中选择 companion_surprise" }
                finally { busy = false }
            }
        }) { Text("开启信箱工具") }
    }
    if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
}
